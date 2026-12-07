package com.jwh.launcher.download;

import com.jwh.launcher.util.RoomEnv;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * 给房间环境清单补「这是源里的哪个项目、哪一版、从哪儿下」。
 *
 * <p>房主本地只有一个 jar 文件，清单本身只知道文件名 + 大小 + SHA-1；房客要靠这三样在公开内容源
 * 里大海捞针，命中率不高。建房时把每个 jar 的 SHA-1 拿去内容源反查一次，把项目标识、版本号、
 * 下载地址写进清单，房客点「确定」就能照着地址一路下完，不用再反查。</p>
 *
 * <p>反查是尽力而为：查不到就原样保留（房客端还有 SHA-1 反查与房主直传两条兜底），
 * 一个 Mod 失败不影响其余，也不阻塞建房。</p>
 */
public final class RoomEnvEnricher {

    private static final RoomEnvEnricher INSTANCE = new RoomEnvEnricher();

    /** @param progress 第 i 个 / 共 n 个，可为 null */
    public static RoomEnv enrich(RoomEnv env, BiConsumer<Integer, Integer> progress) {
        return INSTANCE.doEnrich(env, progress);
    }

    private RoomEnv doEnrich(RoomEnv env, BiConsumer<Integer, Integer> progress) {
        if (env == null || env.mods.isEmpty()) return env;
        ModrinthApi api = new ModrinthApi();
        List<RoomEnv.ModFile> out = new ArrayList<>(env.mods.size());
        int i = 0;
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
            } catch (Exception e) {
                out.add(m);
            }
        }
        return env.withMods(out);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
