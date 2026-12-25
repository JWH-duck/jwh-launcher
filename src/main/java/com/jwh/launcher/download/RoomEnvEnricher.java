package com.jwh.launcher.download;

import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.util.RoomEnv;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * 给房间环境清单补「这是源里的哪个项目、哪一版、从哪儿下」。
 *
 * <p>房主本地只有一个 jar 文件，清单本身只知道文件名 + 大小 + SHA-1；房客要靠这三样在公开内容源
 * 里大海捞针，命中率不高。建房时就把这几样拿去内容源认一遍，把项目标识、版本号、下载地址写进清单，
 * 房客点「确定」就能照着地址一路下完，不用再反查。</p>
 *
 * <p>认的顺序：先按 SHA-1 反查 Modrinth（准、快）；查不到的去公开内容站按「jar 里的 Mod id + 文件名」
 * 找同名文件（只发在 CurseForge 的 Mod 全在这一档）。房主手上有 jar，能读到 mod id，
 * 比房客端只能靠文件名猜准得多——这一步跑通，房客那边就变成「照着地址直下」，一次都不用猜。</p>
 *
 * <p>反查是尽力而为：查不到就原样保留（房客端还有 SHA-1 反查、按文件名找、房主直传三条兜底），
 * 一个 Mod 失败不影响其余，也不阻塞建房。为了不让建房变慢，需要联网猜的那一档有次数与单次时长上限。</p>
 */
public final class RoomEnvEnricher {

    private static final RoomEnvEnricher INSTANCE = new RoomEnvEnricher();

    /** 单次「按文件名找」的时间上限：建房是后台任务，但不能让几十个 Mod 各等 20 秒。 */
    private static final long WEB_BUDGET_MS = 6_000L;

    /** 一次建房最多联网猜这么多个 Mod，超出的留给房客端去猜。 */
    private static final int WEB_LOOKUPS = 24;

    /** @param progress 第 i 个 / 共 n 个，可为 null */
    public static RoomEnv enrich(RoomEnv env, BiConsumer<Integer, Integer> progress) {
        return INSTANCE.doEnrich(null, env, progress);
    }

    /**
     * 同上，但要能定位到房主的 jar（用 jar 里的 Mod id 提高命中率）。
     *
     * @param config 用来从实例名推出 mods 目录；传 null 则只做 SHA-1 反查
     */
    public static RoomEnv enrich(LauncherConfig config, RoomEnv env, BiConsumer<Integer, Integer> progress) {
        return INSTANCE.doEnrich(config, env, progress);
    }

    private RoomEnv doEnrich(LauncherConfig config, RoomEnv env, BiConsumer<Integer, Integer> progress) {
        if (env == null || env.mods.isEmpty()) return env;
        ModrinthApi api = new ModrinthApi();
        Path modsDir = resolveModsDir(config, env);
        List<RoomEnv.ModFile> out = new ArrayList<>(env.mods.size());
        int i = 0;
        int webUsed = 0;
        for (RoomEnv.ModFile m : env.mods) {
            i++;
            if (progress != null) {
                try {
                    progress.accept(i, env.mods.size());
                } catch (Exception ignored) {
                }
            }
            if (m.hasUrl() || m.sha1() == null || m.sha1().length() != 40) {
                out.add(m);
                continue;
            }
            try {
                ModrinthApi.Version v = api.versionByHash(m.sha1());
                ModrinthApi.File f = v.primaryFile();
                out.add(new RoomEnv.ModFile(m.name(), m.size(), m.sha1(),
                        nz(v.projectId()), nz(v.versionNumber()), f == null ? "" : nz(f.url())));
                continue;
            } catch (Exception ignored) {
                // Modrinth 没有这一版：往下走去公开内容站认
            }
            if (modsDir != null && webUsed < WEB_LOOKUPS) {
                webUsed++;
                try {
                    String modId = ModJarInfo.modId(modsDir.resolve(m.name()));
                    ModWebFallback.Hit hit = ModWebFallback.resolve(m.name(), m.size(), env.mcVersion,
                            env.loader, modId, WEB_BUDGET_MS);
                    if (hit != null && hit.url() != null && !hit.url().isBlank()) {
                        out.add(new RoomEnv.ModFile(m.name(), m.size(), m.sha1(),
                                nz(hit.projectId()), nz(hit.version()), hit.url()));
                        continue;
                    }
                } catch (Exception ignored) {
                }
            }
            out.add(m);
        }
        return env.withMods(out);
    }

    /** 房主端的 mods 目录；定位不到（老清单没带实例名 / 目录不在）返回 null。 */
    private static Path resolveModsDir(LauncherConfig config, RoomEnv env) {
        if (config == null || env.versionId == null || env.versionId.isBlank()) return null;
        try {
            Path dir = config.gameDirFor(env.versionId).resolve("mods");
            return Files.isDirectory(dir) ? dir : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
