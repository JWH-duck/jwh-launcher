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

    /** 安装结果。 */
    public record Result(String versionId, int downloaded, int skipped, int movedOut, boolean reused) {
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
            new ModpackInstaller(config).createInstance(env.mcVersion, kind, env.loaderVersion, packId,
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
        int downloaded = 0;
        int skipped = 0;
        for (int i = 0; i < env.mods.size(); i++) {
            if (cancelled.getAsBoolean()) throw new Canceled();
            RoomEnv.ModFile m = env.mods.get(i);
            Path dst = modsDir.resolve(m.name());
            boolean ok = false;
            if (Files.isRegularFile(dst)) {
                ok = sha1Equals(dst, m.sha1()) && RoomEnvClient.sizeOk(dst, m);
            }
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
            // 目标里已有同名但内容不同的文件：先删，避免 .part 改名时被占用
            try {
                Files.deleteIfExists(dst);
            } catch (Exception ignored) {
            }
            // 按内容清单下载：清单里带了源地址就直接下（房主传到房间后台的那一份），
            // 没带就用 SHA-1 反查；两者都拿不到时，房主如果恰好开着本地共享再试一次。全部静默。
            boolean done = fromSource(m, dst, p, cancelled);
            if (cancelled.getAsBoolean()) throw new Canceled();
            if (!done && probe != null && !probe.baseUrl().isBlank()) {
                try {
                    Files.deleteIfExists(dst);
                } catch (Exception ignored) {
                }
                try {
                    RoomEnvClient.download(probe.baseUrl(), m, dst, (b, total, name) -> {
                        if (p != null) p.modBytes(b, total, name);
                    });
                    done = sha1Equals(dst, m.sha1()) && RoomEnvClient.sizeOk(dst, m);
                } catch (Exception e) {
                    done = false;
                }
            }
            if (!done) {
                if (cancelled.getAsBoolean()) throw new Canceled();
                throw new IOException("Mod「" + m.name() + "」下载失败：内容源里没有这一版，请让房主把它发给你。");
            }
            if (!sha1Equals(dst, m.sha1()) || !RoomEnvClient.sizeOk(dst, m)) {
                throw new IOException("Mod「" + m.name() + "」下载不完整，请重试。");
            }
            downloaded++;
        }

        // 3) 记录来源房间：下次进同一间房不必重新比对
        JSONObject meta = new JSONObject();
        meta.put("room", probe == null ? "" : probe.baseUrl());
        meta.put("env", env.toJson());
        Files.writeString(vd.resolve("room-env.json"), meta.toString(2), StandardCharsets.UTF_8);
        return new Result(packId, downloaded, skipped, movedOut, reused);
    }

    /**
     * 按内容清单取同款文件：清单自带源地址就直接下，没有地址再用 SHA-1 反查内容源。
     *
     * <p>只认哈希完全一致的文件：同一版 Mod 在不同发布渠道可能有不同打包，字节不一致就等于
     * 房客和房主装的不是同一个东西，宁可回落房主直传，也不拿相似版本凑数。</p>
     *
     * @return 文件已落盘且哈希匹配时 true；源不可达、未收录、哈希不符均返回 false（不抛异常）
     */
    private static boolean fromSource(RoomEnv.ModFile m, Path dst, Progress p, BooleanSupplier cancelled) {
        if (m.sha1() == null || m.sha1().length() != 40) return false;
        Path part = dst.resolveSibling(dst.getFileName() + ".part");
        try {
            String resolved = m.hasUrl() ? m.url() : null;
            long declared = m.size();
            if (resolved == null) {
                ModrinthApi.File f = new ModrinthApi().versionByHash(m.sha1()).primaryFile();
                if (f == null || f.url() == null || f.url().isBlank()) return false;
                resolved = f.url();
                declared = f.size() > 0 ? f.size() : m.size();
            }
            final String url = resolved;
            final long total = declared;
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
            if (!ok || cancelled.getAsBoolean()) {
                Files.deleteIfExists(part);
                return false;
            }
            if (!sha1Equals(part, m.sha1()) || !RoomEnvClient.sizeOk(part, m)) {
                Files.deleteIfExists(part);
                return false;
            }
            Files.move(part, dst, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (Exception e) {
            try {
                Files.deleteIfExists(part);
            } catch (Exception ignored) {
            }
            return false;
        }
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
