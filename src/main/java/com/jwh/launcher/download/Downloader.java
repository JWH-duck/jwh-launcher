package com.jwh.launcher.download;

import com.jwh.launcher.util.Http;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 唯一的单文件下载入口。所有下载都必须经过这里，调用点不再自行决定源顺序与完成判定。
 *
 * <p>这里只做四件事：选源（{@link SourceRouter}）、传输（{@link Http}）、
 * 校验（{@link ArtifactProbe}）、留痕（{@link DownloadLog}）。
 * 之前同一套问题在五个实现里轮流发作，根因就是这四件事分散在调用点各自实现。
 */
public final class Downloader {

    /** 单文件下载策略。readTimeoutSec<=0 表示按产物大小自动分级；
     *  budgetSec<=0 表示不设单文件总预算（下完为止，靠读超时与轮次上限兜底）。 */
    public record Policy(int readTimeoutSec, int budgetSec) {
        public static final Policy DEFAULT = new Policy(0, 0);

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
        // budgetSec<=0 表示「不设单文件总预算」：与主流启动器一致，下完为止。
        // 旧行为是整批共享 40s，慢源上的大包到点就判失败，表现就是卡在 99% 后回退重来。
        long budgetMs = policy.budgetSec() > 0 ? (long) policy.budgetSec() * 1000L : 0L;
        // 每源预算按「最多两份」切分：候选源变多（官方 + 两级中继）时不要把 30MB 大文件的
        // 单源时间切成三份，否则慢速但可用的源永远下不完就被换掉。
        // 无总预算时给单源 3 分钟上限：慢源不能无限霸占，但也不必像 40s 那样一刀切死。
        long perSource = budgetMs > 0
                ? Math.max(20_000L, sources <= 1 ? budgetMs : budgetMs / Math.min(sources, 2))
                : 180_000L;
        // 大文件靠多轮断点续传累计字节：慢速源单轮跑不完不算失败，只要还在推进就继续
        int attempts = expectedSize >= 24L * 1024 * 1024 ? 24
                : expectedSize >= 8L * 1024 * 1024 ? 12 : 3;
        long deadline = budgetMs > 0 ? System.currentTimeMillis() + budgetMs : Long.MAX_VALUE;

        boolean hasMirror = false;
        for (String u : ordered) {
            if (u.contains("bangbang93.com")) hasMirror = true;
        }
        // 轮次不再固定 2 次：每一轮结束后只要还有字节推进就继续（上限 8 轮兜底防死循环）。
        // 主流启动器没有单文件时间预算，是靠「失败后换源/重试直到完成」收敛的；
        // 固定 2 轮在 100KB/s 的中继上下不完 500MB 的包。
        int maxRounds = hasMirror ? 8 : 6;
        StringBuilder failureSummary = new StringBuilder();
        for (int round = 0; round < maxRounds; round++) {
        boolean roundAllHard = true;
        long sweepBefore = partialBytes(target);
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
            //
            // 无总预算时，一个还能推进的源不该被固定窗口切走：慢速但可用的源每 3 分钟被换一次，
            // 只会反复付出握手 + 断点续传的代价。这里改成「窗口到期看增益」——增益够就继续用它，
            // 增益不够（真推不动）才换下一个源。
            int windows = 0;
            int rateLimitRetries = 0;
            while (true) {
            windows++;
            long winStart = partialBytes(target);
            long sourceDeadline = Math.min(deadline, System.currentTimeMillis() + perSource);
            boolean sourceDone = false;
            for (int attempt = 0; attempt < attempts; attempt++) {
                if (isCancelled(ctl)) {
                    ArtifactProbe.purge(target);
                    return false;
                }
                if (System.currentTimeMillis() > sourceDeadline) break;
                long t0 = System.currentTimeMillis();
                long before = partialBytes(target);
                String host = SourceRouter.hostOf(url);
                java.util.concurrent.Semaphore slot = hostSlot(host);
                boolean transferred;
                try {
                    try {
                        slot.acquire();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        ArtifactProbe.purge(target);
                        return false;
                    }
                    try {
                        long cool = cooldownLeft(host);
                        if (cool > 0) {
                            DownloadLog.io(tag, url, 0, "host-cooldown:" + (cool / 1000) + "s");
                            sleepQuietly(cool);
                        }
                        transferred = Http.download(url, target, ctl,
                                readTimeout(kind, expectedSize, policy), expectedSize);
                    } finally {
                        slot.release();
                    }
                } catch (Throwable e) {
                    // Http.download 内部已把网络异常转成 Failure；这里只兜住意外运行时异常
                    DownloadLog.io(tag, url, System.currentTimeMillis() - t0,
                            "exception:" + e.getClass().getSimpleName());
                    transferred = false;
                }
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
                    sourceDone = true;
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
                    // 429/408/425：镜像限流不是"这个仓库没有这个坐标"，也不是源坏了。
                    // 旧实现把它归进 hardClient → 记成 missing 并立刻换源，实测后果是
                    // BMCLAPI 一限流，加载器 jar 就整批失败、回退到内置旧版本。
                    if (f.retryableStatus()) {
                        rateLimitRetries++;
                        // 429 不是单个文件的问题：同一个 host 上的其它 worker 继续打只会
                        // 把限流窗口一直续期。给这个 host 挂 6 秒冷却，全局一起让一让。
                        cooldown(host, 6_000L);
                        DownloadLog.io(tag, url, ms, "rate-limit(" + f.status() + ")/" + rateLimitRetries);
                        if (rateLimitRetries <= 6) {
                            sleepQuietly(1500L * rateLimitRetries);
                            attempt--; // 限流等待不计入本源的失败次数
                            continue;
                        }
                        failureSummary.append(SourceRouter.hostOf(url)).append("=rate-limit;");
                        break;
                    }
                    // 404/403 只代表「这个仓库没有这个坐标」，不代表源坏了：Maven 库按组分布在不同仓库，
                    // aliyun 缺 neoforged 的包是常态。这类结果不降权，否则一批库下完，
                    // 本来最快的镜像会在其它包上被人为排序压后。
                    if (f.hardClient()) {
                        SourceRouter.missing(url, ms);
                    } else {
                        SourceRouter.fail(url, ms, reason);
                    }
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
            // —— 本窗口结算：还能推进就继续用这个源，推不动才换 ——
            if (sourceDone) break;
            if (budgetMs > 0) break;
            if (windows >= 12) break;
            long gain = partialBytes(target) - winStart;
            if (gain < 512 * 1024) break;
            if (isCancelled(ctl)) {
                ArtifactProbe.purge(target);
                return false;
            }
            DownloadLog.io(tag, url, 0, "keep-src:" + windows);
            }
        }
        // 所有候选源都是 404/403 这类确定性缺失时，镜像轮换也救不回来；
        // 直接结束并留下明确原因，别让整批在“每个源都 404”上空转。
        if (roundAllHard) break;
        // 一整轮跑完字节没有推进 → 再换源也是同一结果；有推进则继续下一轮，直到完成或轮次用尽。
        if (partialBytes(target) <= sweepBefore) break;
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

    /** 限流退避用：最长 5 秒，被打断就交还线程（外层下一轮会看到取消标志）。 */
    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(Math.min(5000L, Math.max(0L, ms)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 单 host 并发闸门。BMCLAPI 的短时限流是 10 次/60 秒（响应头
     * X-RateLimit-Limit-short），依赖库阶段一次 64 路并发就会整批 429；
     * 实测一个加载器 jar 因此反复失败并回退到内置旧版本。
     * 别的源不限流，闸门给 64（等于不分段场景下 64 条在飞，够用）。
     */
    private static final Map<String, java.util.concurrent.Semaphore> HOST_SLOTS =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 429 之后该 host 的全局冷却截止时间（毫秒时间戳）。 */
    private static final Map<String, Long> HOST_COOLDOWN = new java.util.concurrent.ConcurrentHashMap<>();

    private static java.util.concurrent.Semaphore hostSlot(String host) {
        return HOST_SLOTS.computeIfAbsent(host, h -> new java.util.concurrent.Semaphore(
                h.contains("bangbang93") ? 6 : 64, true));
    }

    private static void cooldown(String host, long ms) {
        HOST_COOLDOWN.merge(host, System.currentTimeMillis() + ms, Math::max);
    }

    private static long cooldownLeft(String host) {
        Long until = HOST_COOLDOWN.get(host);
        if (until == null) return 0L;
        long left = until - System.currentTimeMillis();
        return left <= 0 ? 0L : Math.min(10_000L, left);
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
