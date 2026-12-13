package com.jwh.launcher.download;

import com.jwh.launcher.util.Http;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 唯一的单文件下载入口。所有下载都必须经过这里，调用点不再自行决定源顺序与完成判定。
 *
 * <p>这里只做四件事：选源（{@link SourceRouter}）、传输（{@link Http}）、
 * 校验（{@link ArtifactProbe}）、留痕（{@link DownloadLog}）。
 * 之前同一套问题在五个实现里轮流发作，根因就是这四件事分散在调用点各自实现。
 */
public final class Downloader {

    /** 单文件下载策略。readTimeoutSec<=0 表示按产物大小自动分级；budgetSec 为该文件的总时间预算。 */
    public record Policy(int readTimeoutSec, int budgetSec) {
        public static final Policy DEFAULT = new Policy(0, 300);

        public static Policy of(int readTimeoutSec, int budgetSec) {
            return new Policy(readTimeoutSec, budgetSec);
        }
    }

    private Downloader() {
    }

    /** 下载到 target，多个候选源由路由排序。返回 true 表示文件已通过结构校验。 */
    public static boolean fetch(Path target, long expectedSize, ArtifactProbe.Kind kind,
                                String label, Http.DownloadControl ctl, String... urls) {
        return fetch(target, expectedSize, kind, label, ctl, Policy.DEFAULT, urls);
    }

    public static boolean fetch(Path target, long expectedSize, ArtifactProbe.Kind kind,
                                String label, Http.DownloadControl ctl, Policy policy, String... urls) {
        return fetch(target, expectedSize, kind, label, ctl, policy, true, urls);
    }

    /**
     * @param allowRelay 是否允许把 Modrinth 链接展开成自有中继。本地整合包原地安装走玩家自己的
     *                   网络，必须传 false——玩家没让流量绕道中继，就不该绕。
     */
    public static boolean fetch(Path target, long expectedSize, ArtifactProbe.Kind kind,
                                String label, Http.DownloadControl ctl, Policy policy,
                                boolean allowRelay, String... urls) {
        // 任何未预料的运行时异常都必须变成“这个文件失败”，不能穿透到下载队列：
        // 旧实现里一个 NPE 会让 Future 直接结束，failed 列表为空，整批反而显示成功。
        String tag = label != null ? label
                : target != null && target.getFileName() != null ? target.getFileName().toString()
                : "download";
        try {
            return fetchInternal(target, expectedSize, kind, label, ctl, policy, allowRelay, urls);
        } catch (Throwable e) {
            DownloadLog.fail(tag, java.util.Arrays.asList(urls),
                    "exception:" + e.getClass().getSimpleName() + ":" + e.getMessage());
            return false;
        }
    }

    private static boolean fetchInternal(Path target, long expectedSize, ArtifactProbe.Kind kind,
                                         String label, Http.DownloadControl ctl, Policy policy,
                                         boolean allowRelay, String... urls) {
        if (target == null || urls == null || urls.length == 0) return false;
        String tag = label == null ? target.getFileName().toString() : label;
        try {
            if (target.getParent() != null) Files.createDirectories(target.getParent());
        } catch (Exception ignored) {
        }

        // 1) 缓存命中：只有通过结构校验才算"已下载"。坏包在这里被清掉并重下，
        //    不再出现"文件在、大小对、启动才报 corrupt"。
        if (Files.isRegularFile(target)) {
            ArtifactProbe.Verdict cached = ArtifactProbe.check(target, kind, expectedSize);
            if (cached.ok()) {
                DownloadLog.skip(tag);
                return true;
            }
            DownloadLog.bad(tag, "", 0, "stale:" + cached.reason());
            ArtifactProbe.purge(target);
        }

        // 2) 候选源展开：Modrinth CDN 的链接自动追加自有中继（国内直连 CDN 只有 15KB/s，
        //    这是「整合包/mod 下载失败」的主因），非 Modrinth 链接原样通过；
        //    allowRelay=false 时只留官方原始链接，不把流量导到中继上
        List<String> candidates = candidatesOf(allowRelay, urls);
        // 3) 源排序：自有中继与官方源按本机真实表现排序，连续失败会被反超
        List<String> ordered = SourceRouter.order(candidates.toArray(new String[0]));
        // 大文件先实测每个候选源的真实吞吐，再决定先走谁；小文件测速的固定开销不划算。
        if (expectedSize >= 4L * 1024 * 1024 && ordered.size() > 1) {
            ordered = SourceRouter.preferFastest(ordered, 512 * 1024, 2000);
        }
        if (ordered.isEmpty()) return false;
        int sources = ordered.size();
        long budgetMs = Math.max(10_000L, (long) (policy.budgetSec() > 0 ? policy.budgetSec() : 300) * 1000L);
        // 每源预算按「最多两份」切分：候选源变多（官方 + 两级中继）时不要把 30MB 大文件的
        // 单源时间切成三份，否则慢速但可用的源永远下不完就被换掉
        long perSource = Math.max(20_000L, sources <= 1 ? budgetMs : budgetMs / Math.min(sources, 2));
        // 大文件靠多轮断点续传累计字节：慢速源单轮跑不完不算失败，只要还在推进就继续
        int attempts = expectedSize >= 24L * 1024 * 1024 ? 8
                : expectedSize >= 8L * 1024 * 1024 ? 6 : 2;
        long deadline = System.currentTimeMillis() + budgetMs;

        boolean hasMirror = false;
        for (String u : ordered) {
            if (u.contains("bangbang93.com")) hasMirror = true;
        }
        // BMCLAPI 的 302 后端节点是轮换的（实测同一个文件一次 404、一次 200），
        // 所以所有源都失败后再整轮重试一次，命中可用节点的概率明显提高
        int rounds = hasMirror ? 2 : 1;
        StringBuilder failureSummary = new StringBuilder();
        for (int round = 0; round < rounds; round++) {
        boolean roundAllHard = true;
        for (int i = 0; i < sources; i++) {
            if (isCancelled(ctl)) {
                ArtifactProbe.purge(target);
                return false;
            }
            if (System.currentTimeMillis() > deadline) break;
            String url = ordered.get(i);
            // 换源不再清残片：同一 Modrinth 版本的文件在各源上是同一份字节，单连接遇到 200 会
            // 从头重写（不会拼接错位），遇到 206 才追加；分段残片按段独立续传。清掉残片的后果是
            // 每换一次源就把已下的几十 MB 归零，慢速中继上大包永远下不完。
            long sourceDeadline = Math.min(deadline, System.currentTimeMillis() + perSource);
            for (int attempt = 0; attempt < attempts; attempt++) {
                if (isCancelled(ctl)) {
                    ArtifactProbe.purge(target);
                    return false;
                }
                if (System.currentTimeMillis() > sourceDeadline) break;
                long t0 = System.currentTimeMillis();
                long before = partialBytes(target);
                boolean transferred = Http.download(url, target, ctl,
                        readTimeout(kind, expectedSize, policy), expectedSize);
                long ms = System.currentTimeMillis() - t0;
                long after = partialBytes(target);
                if (isCancelled(ctl)) {
                    ArtifactProbe.purge(target);
                    return false;
                }
                ArtifactProbe.Verdict v = ArtifactProbe.check(target, kind, expectedSize);
                if (v.ok()) {
                    SourceRouter.success(url, ms);
                    DownloadLog.ok(tag, url, ms);
                    return true;
                }
                Http.Failure f = Http.lastFailure();
                if (transferred) {
                    // 传输跑完但产物不成立：这是坏包（如镜像 404 返回的 HTML），
                    // 同一源重试只会再拿到同一个坏包，直接删掉换源。
                    SourceRouter.fail(url, ms, v.reason());
                    DownloadLog.bad(tag, url, ms, v.reason());
                    ArtifactProbe.purge(target);
                    failureSummary.append(SourceRouter.hostOf(url)).append("=bad-body;");
                    roundAllHard = false;
                    break;
                }
                // 「没下完」和「这个源坏了」是两件事：慢速源单轮超时但字节在推进，
                // 不能记成一整轮失败（否则国内慢速但可用的中继会被连续 8 轮打成最差源）
                if (after > before) {
                    SourceRouter.success(url, ms);
                    DownloadLog.io(tag, url, ms, f.describe());
                    roundAllHard = false;
                } else {
                    String reason = f.none() ? "io/no-bytes" : f.describe();
                    SourceRouter.fail(url, ms, reason);
                    DownloadLog.io(tag, url, ms, reason);
                    failureSummary.append(SourceRouter.hostOf(url)).append('=').append(reason).append(';');
                    if (f.hardClient() || f.kind() == Http.FailureKind.EMPTY) {
                        // 404/403/410 与空 body 都是这个源的确定性答案：同源再试只会白等
                        break;
                    }
                    if (f.kind() == Http.FailureKind.TIMEOUT || f.kind() == Http.FailureKind.CONNECT) {
                        // 超时/连接失败给一次同源重试机会；第二次仍无字节就换源，避免占死线程
                        if (attempt >= 1) break;
                    } else {
                        break;
                    }
                }
                // 慢源让位：一条连接被运营商/CF 限到 150KB/s 以下时，磨到预算耗尽也只是
                // 「能下完但极慢」。跑满 20 秒仍达不到这个速率、且后面还有别的源没试，
                // 就保留残片换源（分块残片按字节区间独立，换源可续，不会归零）。
                double kbps = (after - before) * 1000.0 / Math.max(1, ms) / 1024.0;
                if ((after - before) > 0 && ms >= 20_000L && kbps < 150.0 && i + 1 < sources) {
                    DownloadLog.io(tag, url, ms, "slow:" + String.format(java.util.Locale.ROOT, "%.1fKB/s", kbps));
                    break;
                }
                // 12 秒内就失败且一字节未进的源基本都是 404/403/TCP 连不上这类硬失败，
                // 同一源再试一次只是白等，直接换源
                if (ms < 12000L && after <= before) break;
            }
        }
        // 第一轮所有候选源都是 404/403 这类确定性缺失时，镜像轮换也救不回来；
        // 直接结束并留下明确原因，别让整批在“每个源都 404”上空转到预算耗尽。
        if (round == 0 && roundAllHard) break;
        }
        ArtifactProbe.purge(target);
        DownloadLog.fail(tag, ordered,
                failureSummary.length() == 0 ? "budget-exhausted" : failureSummary.toString());
        return false;
    }

    /** 读超时按产物类型与大小分级：小素材快速踢出坏节点，大文件留给断点续传。 */
    private static int readTimeout(ArtifactProbe.Kind kind, long expectedSize, Policy policy) {
        int rt = policy.readTimeoutSec() > 0 ? policy.readTimeoutSec() : 150;
        if (kind == ArtifactProbe.Kind.JSON) return Math.max(10, Math.min(rt, 40));
        if (expectedSize > 0) {
            if (expectedSize < 1024 * 1024) {
                rt = Math.min(rt, 20);
            } else if (expectedSize < 10L * 1024 * 1024) {
                rt = Math.min(rt, 60);
            }
        }
        return Math.max(10, rt);
    }

    /**
     * 候选源列表：允许中继时把 Modrinth CDN 链接展开成「自有中继 + 官方 CDN」多条；
     * 不允许时只有调用方给的原始链接。
     */
    static List<String> candidatesOf(boolean allowRelay, String... urls) {
        List<String> candidates = new java.util.ArrayList<>();
        for (String u : urls) {
            if (!allowRelay) {
                if (u != null && !u.isBlank() && !candidates.contains(u)) candidates.add(u);
                continue;
            }
            for (String c : ModrinthRelay.expand(u)) {
                if (c != null && !c.isBlank() && !candidates.contains(c)) candidates.add(c);
            }
        }
        return candidates;
    }

    private static boolean isCancelled(Http.DownloadControl ctl) {
        return ctl != null && ctl.isCancelled();
    }

    /** 目标文件及断点残片（.part / 全部 .segN）当前总字节，用来判断这轮是否真的推进了。 */
    private static long partialBytes(Path target) {
        long n = 0;
        try {
            if (Files.exists(target)) n += Files.size(target);
        } catch (Exception ignored) {
        }
        try {
            Path part = target.resolveSibling(target.getFileName() + ".part");
            if (Files.exists(part)) n += Files.size(part);
        } catch (Exception ignored) {
        }
        // 分段可能切到 32 块；旧实现只数 .seg0–.seg7，后面的块推进时会被误判为“没进度”。
        Path dir = target.getParent();
        if (dir == null) return n;
        String prefix = target.getFileName() + ".seg";
        try (var s = Files.list(dir)) {
            n += s.filter(p -> {
                String fn = p.getFileName().toString();
                if (!fn.startsWith(prefix)) return false;
                String rest = fn.substring(prefix.length());
                if (rest.isEmpty()) return false;
                for (int i = 0; i < rest.length(); i++) {
                    if (!Character.isDigit(rest.charAt(i))) return false;
                }
                return true;
            }).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (Exception e) {
                    return 0L;
                }
            }).sum();
        } catch (Exception ignore) {
        }
        return n;
    }
}
