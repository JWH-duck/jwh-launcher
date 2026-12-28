package com.jwh.launcher.download;

import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.net.RoomEnvClient;
import com.jwh.launcher.util.Http;
import com.jwh.launcher.util.RoomEnv;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * 按房间的内容清单装一份同款实例：游戏版本 + 加载器 + Mod 全部对齐。
 *
 * <p>版本与加载器复用 {@link ModpackInstaller#createInstance}（原版 → 加载器 → 复制成独立实例），
 * Mod 按清单逐项下载：清单带了内容源地址就直接下，没带就用 SHA-1 反查，都拿不到时才回落房主的
 * 本地共享（虚拟网内直传）。</p>
 *
 * <p>实例按「环境指纹」命名（room-1.21.1-fabric-0.16.10-ab12cd）：同一环境第二次进房直接复用，
 * 只补差量；环境不同的两间房互不污染。</p>
 */
public final class RoomEnvInstaller {

    public interface Progress {
        /** @param step 阶段描述；fraction 为 -1 表示不确定进度 */
        void step(String text);

        void fraction(double v);

        void modBytes(long done, long total, String name);
    }

    /** 安装结果；{@code missing} 是自动重试后仍然没取到的 Mod 文件名（空表表示完全对齐）。 */
    public record Result(String versionId, int downloaded, int skipped, int movedOut, boolean reused,
                         List<String> missing) {
        public String missingText() {
            if (missing == null || missing.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            int shown = Math.min(missing.size(), 3);
            for (int i = 0; i < shown; i++) {
                if (i > 0) sb.append("、");
                sb.append(missing.get(i));
            }
            if (missing.size() > shown) sb.append(" 等 ").append(missing.size()).append(" 个");
            return sb.toString();
        }
    }

    private RoomEnvInstaller() {
    }

    /**
     * 安装（阻塞，需在后台线程调用）。
     *
     * @param probe     房主环境 + 取文件基地址
     * @param cancelled 取消检查；返回 true 时尽快中止
     */
    public static Result install(LauncherConfig config, RoomEnvClient.Probe probe, Progress p,
                                 BooleanSupplier cancelled) throws Exception {
        RoomEnv env = probe.env();
        String packId = env.suggestInstanceId();
        Path vd = config.versionsPath().resolve(packId);
        boolean reused = Files.isRegularFile(vd.resolve(packId + ".json"));
        if (p != null) p.step("准备实例 " + packId);
        if (!reused) {
            ModpackInstaller.LoaderKind kind = switch (env.loader) {
                case "FABRIC" -> ModpackInstaller.LoaderKind.FABRIC;
                case "QUILT" -> ModpackInstaller.LoaderKind.QUILT;
                case "FORGE" -> ModpackInstaller.LoaderKind.FORGE;
                case "NEOFORGE" -> ModpackInstaller.LoaderKind.NEOFORGE;
                default -> ModpackInstaller.LoaderKind.VANILLA;
            };
            ModpackInstaller.Instance inst = new ModpackInstaller(config).createInstance(
                    env.mcVersion, kind, env.loaderVersion, packId,
                    new ModpackInstaller.Listener() {
                        @Override
                        public void onProgress(String step, int done, int total) {
                            if (p == null) return;
                            p.step(step);
                            p.fraction(total > 0 ? (double) done / total : -1);
                        }

                        @Override
                        public void onBytes(String step, long done, long total) {
                            if (p == null) return;
                            p.step(step);
                            p.fraction(total > 0 ? (double) done / total : -1);
                        }
                    });
            // 装出来的基础加载器版本（fabric-loader-… / forge-…）只是复制实例用的模板：
            // 留着会让实例列表里多出一份「空的同款实例」，玩家看到的就是「两个重复实例，
            // 一个带房主的 Mod、一个是空的」。整合包安装走的是同一套清理，这里以前漏了。
            if (!inst.baseExisted()) {
                deleteDir(config.versionsPath().resolve(inst.baseId()));
            }
        }
        if (cancelled.getAsBoolean()) throw new Canceled();

        // room- 前缀实例恒为独立目录（见 LauncherConfig#gameDirFor），mods 就放在实例自己身上
        Path modsDir = config.gameDirFor(packId).resolve("mods");
        Files.createDirectories(modsDir);

        // 1) 房主没有的 Mod 先挪走（.disabled 目录里留着，不删）：版本/加载器对齐但多装一个 Mod，
        //    最常见的结果就是一进游戏直接崩在加载界面。
        int movedOut = 0;
        Path disabled = vd.resolve("mods-disabled");
        Map<String, String> want = new LinkedHashMap<>();
        java.util.Set<String> wantedHashes = new java.util.HashSet<>();
        for (RoomEnv.ModFile m : env.mods) {
            want.put(m.name(), m.sha1());
            String h = m.sha1() == null ? "" : m.sha1().trim().toLowerCase(java.util.Locale.ROOT);
            if (h.length() == 40) wantedHashes.add(h);
        }
        // 名字对不上、内容却正是房主要的某个文件：留着给下面改名，别再下载一遍
        Map<String, Path> aliasByHash = new LinkedHashMap<>();
        List<Path> extra = new ArrayList<>();
        try (var s = Files.list(modsDir)) {
            s.filter(Files::isRegularFile)
                    .filter(f -> f.getFileName().toString().toLowerCase().endsWith(".jar"))
                    .forEach(f -> {
                        String n = f.getFileName().toString();
                        if (RoomEnv.isSkinMod(n)) return;          // 启动器自己的皮肤模组不参与对齐
                        if (want.containsKey(n)) return;
                        if (!wantedHashes.isEmpty()) {
                            try {
                                String h = RoomEnv.sha1Hex(f).toLowerCase(java.util.Locale.ROOT);
                                if (wantedHashes.contains(h) && !aliasByHash.containsKey(h)) {
                                    aliasByHash.put(h, f);
                                    return;
                                }
                            } catch (Exception ignored) {
                            }
                        }
                        extra.add(f);
                    });
        }
        for (Path f : extra) {
            try {
                Files.createDirectories(disabled);
                Path dst = disabled.resolve(f.getFileName());
                int i = 1;
                while (Files.exists(dst)) {
                    dst = disabled.resolve(stripExt(f.getFileName().toString()) + "-" + (i++) + ".jar");
                }
                Files.move(f, dst, StandardCopyOption.REPLACE_EXISTING);
                movedOut++;
            } catch (Exception ignored) {
            }
        }

        // 2) 逐个对齐清单里的 Mod
        // 房主只往房间后台传清单、不传 jar，所以「清单地址为空」时原来根本没有房主直传这条路。
        // 房主端的房间环境服务本来就在虚拟网 10.144.144.1 上开着，这里探一次拿到真实地址，
        // 只发在群里 / 自己改过的 Mod 才能像以前设计的那样直接从房主机器上拉。探不到就算了。
        String hostBase = probe == null ? "" : probe.baseUrl();
        if (hostBase.isBlank()) hostBase = probeHostShare();
        int downloaded = 0;
        int skipped = 0;
        List<RoomEnv.ModFile> pending = new ArrayList<>();
        for (int i = 0; i < env.mods.size(); i++) {
            if (cancelled.getAsBoolean()) throw new Canceled();
            RoomEnv.ModFile m = env.mods.get(i);
            Path dst = modsDir.resolve(m.name());
            boolean ok = Files.isRegularFile(dst)
                    && sha1Equals(dst, m.sha1()) && RoomEnvClient.sizeOk(dst, m);
            if (ok) {
                skipped++;
                continue;
            }
            // 玩家把一个同内容的文件改了名（xxx (1).jar 之类）：直接改名过来，不重复下载
            if (m.sha1() != null && m.sha1().length() == 40) {
                Path alias = aliasByHash.remove(m.sha1().trim().toLowerCase(java.util.Locale.ROOT));
                if (alias != null && Files.isRegularFile(alias)) {
                    try {
                        Files.move(alias, dst, StandardCopyOption.REPLACE_EXISTING);
                        if (sha1Equals(dst, m.sha1()) && RoomEnvClient.sizeOk(dst, m)) {
                            skipped++;
                            continue;
                        }
                        Files.deleteIfExists(dst);
                    } catch (Exception ignored) {
                    }
                }
            }
            if (p != null) p.step("下载 Mod " + (i + 1) + "/" + env.mods.size() + "：" + m.name());
            if (fetchOne(m, dst, p, cancelled, env, hostBase)) {
                downloaded++;
            } else {
                // 单个 Mod 这一轮没拿到：先记下来继续装别的，末尾自动重试一次
                pending.add(m);
            }
        }

        // 房主共享服务刚起来、内容站刚好限流、CDN 回了个半截文件……这些「再点一次就好」的失败
        // 以前要靠玩家自己反复点「对齐环境」才过得去，现在在这里自己重试一轮，装完就是对齐的。
        if (!pending.isEmpty() && !cancelled.getAsBoolean()) {
            if (p != null) p.step("重试 " + pending.size() + " 个还没取到的 Mod");
            try {
                Thread.sleep(900L);
            } catch (InterruptedException ignored) {
            }
            String again = probeHostShare();
            if (!again.isBlank()) hostBase = again;
            List<RoomEnv.ModFile> still = new ArrayList<>();
            for (RoomEnv.ModFile m : pending) {
                if (cancelled.getAsBoolean()) throw new Canceled();
                Path dst = modsDir.resolve(m.name());
                if (fetchOne(m, dst, p, cancelled, env, hostBase)) downloaded++;
                else still.add(m);
            }
            pending = still;
        }

        // 3) 记录来源房间：下次进同一间房不必重新比对
        JSONObject meta = new JSONObject();
        meta.put("room", probe == null ? "" : probe.baseUrl());
        meta.put("env", env.toJson());
        meta.put("missing", new org.json.JSONArray(pending.stream().map(RoomEnv.ModFile::name).toList()));
        Files.writeString(vd.resolve("room-env.json"), meta.toString(2), StandardCharsets.UTF_8);
        return new Result(packId, downloaded, skipped, movedOut, reused,
                pending.stream().map(RoomEnv.ModFile::name).toList());
    }

    /** 取一个 Mod：先删掉同名旧文件，再走「清单地址 → 哈希反查 → 内容站按名找 → 房主直传」，落地后校验哈希。 */
    private static boolean fetchOne(RoomEnv.ModFile m, Path dst, Progress p, BooleanSupplier cancelled,
                                    RoomEnv env, String hostBase) {
        try {
            Files.deleteIfExists(dst);
        } catch (Exception ignored) {
        }
        boolean done = fromSource(m, dst, p, cancelled, env.mcVersion, env.loader);
        if (cancelled.getAsBoolean()) return false;
        if (!done && !hostBase.isBlank()) {
            done = fromHost(hostBase, m, dst, p);
        }
        if (!done) return false;
        boolean ok = sha1Equals(dst, m.sha1()) && RoomEnvClient.sizeOk(dst, m);
        if (!ok) {
            // 拿到了但内容不对（半截文件 / 站点换了包）：删掉，交给重试轮
            try {
                Files.deleteIfExists(dst);
            } catch (Exception ignored) {
            }
        }
        return ok;
    }

    /** 递归删目录（尽力而为，失败不抛）：用于清理复制实例时留下的基础加载器空壳。 */
    private static void deleteDir(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(x -> {
                try {
                    Files.deleteIfExists(x);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    /**
     * 按内容清单取同款文件：清单自带源地址就直接下，没有地址先用 SHA-1 反查内容源，反查不到再按文件名
     * 去公开内容站找同名文件（CurseForge / Modrinth）。
     *
     * <p>只认哈希完全一致的文件：同一版 Mod 在不同发布渠道可能有不同打包，字节不一致就等于
     * 房客和房主装的不是同一个东西，宁可回落房主直传，也不拿相似版本凑数。</p>
     *
     * @return 文件已落盘且哈希匹配时 true；源不可达、未收录、哈希不符均返回 false（不抛异常）
     */
    static boolean fromSource(RoomEnv.ModFile m, Path dst, Progress p, BooleanSupplier cancelled,
                              String mcVersion, String loader) {
        if (m.sha1() == null || m.sha1().length() != 40) return false;
        Path part = dst.resolveSibling(dst.getFileName() + ".part");
        try {
            List<String> cands = new ArrayList<>();
            long declared = m.size();
            boolean webTried = false;
            if (m.hasUrl()) cands.add(m.url());
            else {
                try {
                    ModrinthApi.File f = new ModrinthApi().versionByHash(m.sha1()).primaryFile();
                    if (f != null && f.url() != null && !f.url().isBlank()) {
                        cands.add(f.url());
                        if (f.size() > 0) declared = f.size();
                    }
                } catch (Exception ignored) {
                    // 哈希没收录（只发在 CurseForge / 被重新打包过）：往下走去内容站按文件名找
                }
                if (cands.isEmpty()) {
                    webTried = true;
                    declared = addWebCandidates(m, p, mcVersion, loader, cands, declared);
                }
            }
            long total = declared;
            if (!cands.isEmpty() && tryCandidates(m, dst, part, p, cancelled, cands, total)) return true;
            // 清单里带的地址（旧房间 / 已经失效的 CDN 入口）下不动时，仍按文件名去公开内容站找一次，
            // 不让房客停在一句「下载失败」上。
            if (!webTried) {
                cands.clear();
                long d2 = addWebCandidates(m, p, mcVersion, loader, cands, m.size());
                if (!cands.isEmpty() && tryCandidates(m, dst, part, p, cancelled, cands, d2)) return true;
            }
            return false;
        } catch (Exception e) {
            try {
                Files.deleteIfExists(part);
            } catch (Exception ignored) {
            }
            return false;
        }
    }

    /** 去公开内容站按文件名找同名文件，命中就把入口（首选 + 备用）塞进 cands，返回用于进度的总字节。 */
    private static long addWebCandidates(RoomEnv.ModFile m, Progress p, String mcVersion, String loader,
                                         List<String> cands, long declared) {
        if (p != null) p.step("查找内容源 " + m.name());
        ModWebFallback.Hit hit = ModWebFallback.resolve(m.name(), m.size(), mcVersion, loader);
        if (hit == null) return declared;
        if (hit.url() != null && !hit.url().isBlank()) cands.add(hit.url());
        if (hit.altUrl() != null && !hit.altUrl().isBlank()) cands.add(hit.altUrl());
        return hit.size() > 0 ? hit.size() : declared;
    }

    /** 逐个入口试着下；任意一个拿到哈希对得上的文件就落盘返回 true。 */
    private static boolean tryCandidates(RoomEnv.ModFile m, Path dst, Path part, Progress p,
                                         BooleanSupplier cancelled, List<String> cands, long total) {
        for (String url : cands) {
            if (cancelled.getAsBoolean()) return false;
            if (p != null) p.step("下载 " + m.name() + (m.version().isBlank() ? "" : " " + m.version()));
            boolean ok = Http.download(url, part, new Http.DownloadControl() {
                @Override
                public void onBytes(long bytes) {
                    if (p != null) p.modBytes(bytes, total, m.name());
                }

                @Override
                public boolean isCancelled() {
                    return cancelled.getAsBoolean();
                }
            });
            if (ok && !cancelled.getAsBoolean()
                    && sha1Equals(part, m.sha1()) && RoomEnvClient.sizeOk(part, m)) {
                try {
                    Files.move(part, dst, StandardCopyOption.REPLACE_EXISTING);
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }
            // 这个入口给的不是这一份文件（404 / 内容不符）：换下一个入口
            try {
                Files.deleteIfExists(part);
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    /** 探房主的房间环境服务（虚拟网内 10.144.144.1:25599–25604），拿不到返回空串。 */
    private static String probeHostShare() {
        try {
            com.jwh.launcher.net.RelayService.State s = com.jwh.launcher.net.RelayService.state();
            if (s == null || !s.isGuest()) return "";
            RoomEnvClient.Probe pr = RoomEnvClient.probe(com.jwh.launcher.net.RelayService.HOST_IP, 1500);
            return pr == null || pr.baseUrl() == null ? "" : pr.baseUrl();
        } catch (Exception e) {
            return "";
        }
    }

    /** 从房主机器上直传一个 Mod（只发在群里 / 自己改过的 Mod 只能走这条）。 */
    private static boolean fromHost(String base, RoomEnv.ModFile m, Path dst, Progress p) {
        try {
            Files.deleteIfExists(dst);
        } catch (Exception ignored) {
        }
        try {
            RoomEnvClient.download(base, m, dst, (b, total, name) -> {
                if (p != null) p.modBytes(b, total, name);
            });
            return sha1Equals(dst, m.sha1()) && RoomEnvClient.sizeOk(dst, m);
        } catch (Exception e) {
            return false;
        }
    }

    /** 装完仍有 Mod 没拿到时的说明（写进安装结果提示，不再当错误弹窗）。 */
    private static String failedNotice(List<String> failed) {
        StringBuilder sb = new StringBuilder();
        int shown = Math.min(failed.size(), 3);
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append("、");
            sb.append(failed.get(i));
        }
        if (failed.size() > shown) sb.append(" 等 ").append(failed.size()).append(" 个");
        else sb.append(" 这 ").append(failed.size()).append(" 个");
        return "还有 " + sb + " 没取到：公开内容源里没有这一版，房主那边也没开着共享。"
                + "它们不影响已经下好的部分，请让房主停在房间页（不要退出联机），再点一次「对齐环境」重试；"
                + "仍然不行就让房主把文件单独发给你。";
    }

    private static boolean sha1Equals(Path p, String expect) {
        if (expect == null || expect.isBlank()) return true;
        try {
            return expect.equalsIgnoreCase(RoomEnv.sha1Hex(p));
        } catch (Exception e) {
            return false;
        }
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /** 用户点了取消：与真实失败区分，界面不弹错误。 */
    public static final class Canceled extends Exception {
        public Canceled() {
            super("已取消");
        }
    }
}
