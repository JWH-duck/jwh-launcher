package com.jwh.launcher.auth;

import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.util.Http;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * LittleSkin 皮肤 / 披风同步：把皮肤站上该角色当前的材质下载到本地皮肤库，
 * 文件名固定为「皮肤站-&lt;角色名&gt;.png」「皮肤站-&lt;角色名&gt;-cape.png」。
 *
 * <p>同步是「以站点为准」的：站点换了皮肤，本地库和「当前生效皮肤」副本
 * （{@code skins/<uuid 去横线>.png}）都会跟着更新；站点把皮肤撤掉，本地残留的
 * 旧图也会被清掉，不会出现「站点已经没这张皮肤，启动器还挂着旧图」。
 * 用户在皮肤库里手动选过本地图（{@code skinSource=local}）时只更新库里的
 * 皮肤站卡片，不抢用户的选择。
 *
 * <p>同一次运行里不再「一辈子只拉一次」：{@link #claim} 带
 * {@value #TTL_MS} 毫秒的保鲜期，过期后进皮肤库页会再拉一次，
 * 所以换完皮肤回到启动器刷新一下就能看到新的，不用重启。
 */
public final class LittleSkinSync {

    private LittleSkinSync() {
    }

    /** 同一个账号两次联网同步之间的最短间隔。 */
    private static final long TTL_MS = 60_000L;

    /** key = uuid@apiRoot；value = 上次开始同步的时间戳，起到「正在同步」的锁作用。 */
    private static final Map<String, Long> LAST = new ConcurrentHashMap<>();

    /** 账号的同步唯一键：同一账号 + 同一站点。 */
    public static String keyOf(LauncherConfig.Account acc) {
        if (acc == null || acc.uuid == null || acc.uuid.isBlank()) {
            return "";
        }
        String api = (acc.lsApiRoot == null || acc.lsApiRoot.isBlank())
                ? LittleSkinAuth.DEFAULT_API : acc.lsApiRoot;
        return acc.uuid.trim().toLowerCase(java.util.Locale.ROOT) + "@" + api;
    }

    /**
     * 认领同步任务：距上次同步超过保鲜期返回 true（由调用方去联网），否则返回 false。
     * 线程安全，重复点击 / 两个入口同时触发也只会拉一次。
     */
    public static boolean claim(LauncherConfig.Account acc) {
        String key = keyOf(acc);
        if (key.isEmpty()) {
            return false;
        }
        long now = System.currentTimeMillis();
        Long prev = LAST.get(key);
        if (prev != null && now - prev < TTL_MS) {
            return false;
        }
        LAST.put(key, now);
        return true;
    }

    /** 强制下一次 {@link #claim} 放行（用户手动点刷新时用）。 */
    public static void force(LauncherConfig.Account acc) {
        String key = keyOf(acc);
        if (!key.isEmpty()) {
            LAST.remove(key);
        }
    }

    /**
     * 真正干活：拉 textures → 下载皮肤/披风 PNG → 写回账号字段（不落盘配置，由调用方决定）。
     * 阻塞方法，必须在后台线程调用。
     *
     * @return 账号字段或本地文件是否有变化
     */
    public static boolean applyTo(LauncherConfig config, LauncherConfig.Account acc) throws Exception {
        if (config == null || acc == null || acc.uuid == null || acc.uuid.isBlank()) {
            return false;
        }
        String api = (acc.lsApiRoot == null || acc.lsApiRoot.isBlank())
                ? LittleSkinAuth.DEFAULT_API : acc.lsApiRoot;
        String name = (acc.displayName == null || acc.displayName.isBlank()) ? "player" : acc.displayName;
        Path skinsDir = Path.of(config.minecraftDir).resolve("skins");
        Path lib = skinsDir.resolve("library");
        Files.createDirectories(lib);

        // 用户在皮肤库里手动选过本地图时不抢他的选择；其余情况以皮肤站为准
        boolean siteOwned = !"local".equals(acc.skinSource);
        String libSkinName = "皮肤站-" + name + ".png";
        String libCapeName = "皮肤站-" + name + "-cape.png";

        LittleSkinAuth.Textures tex = LittleSkinAuth.fetchTexturesFresh(api, acc.uuid);
        if (tex == null) {
            return false;
        }
        boolean changed = false;

        if (tex.hasSkin()) {
            byte[] png = Http.getBytesFresh(tex.skinUrl);
            if (png != null && png.length > 100) {
                changed |= writeIfChanged(lib.resolve(libSkinName), png);
                if (siteOwned) {
                    if (!libSkinName.equals(acc.skinFile)) {
                        acc.skinFile = libSkinName;
                        changed = true;
                    }
                    if (!Boolean.valueOf(tex.slim).equals(acc.skinSlim)) {
                        acc.skinSlim = tex.slim;
                        changed = true;
                    }
                    if (!"littleskin".equals(acc.skinSource)) {
                        acc.skinSource = "littleskin";
                        changed = true;
                    }
                    // 「当前生效皮肤」副本一起换，主页小人 / 账号卡才不会停在旧图
                    changed |= writeIfChanged(skinsDir.resolve(flatUuid(acc.uuid) + ".png"), png);
                }
            }
        } else {
            // 站点已经没有皮肤：清掉同步产物，避免旧图继续挂着
            changed |= deleteIfExists(lib.resolve(libSkinName));
            if (siteOwned) {
                if (acc.skinFile != null && acc.skinFile.startsWith("皮肤站-")) {
                    acc.skinFile = "";
                    changed = true;
                }
                if (!"littleskin".equals(acc.skinSource)) {
                    acc.skinSource = "littleskin";
                    changed = true;
                }
                changed |= deleteIfExists(skinsDir.resolve(flatUuid(acc.uuid) + ".png"));
            }
        }

        if (tex.hasCape()) {
            byte[] png = Http.getBytesFresh(tex.capeUrl);
            if (png != null && png.length > 100) {
                changed |= writeIfChanged(lib.resolve(libCapeName), png);
                if (siteOwned && !libCapeName.equals(acc.capeFile)) {
                    acc.capeFile = libCapeName;
                    changed = true;
                }
            }
        } else if (siteOwned && libCapeName.equals(acc.capeFile)) {
            changed |= deleteIfExists(lib.resolve(libCapeName));
            acc.capeFile = "";
            changed = true;
        }
        return changed;
    }

    /**
     * 启动加载页用：把所有 LittleSkin 账号的皮肤/披风同步一遍。
     * 阻塞方法，必须在后台线程调用；失败静默（站点连不上不该影响启动）。
     *
     * @return 是否有账号字段被更新
     */
    public static boolean prefetch(LauncherConfig config) {
        if (config == null || config.accounts == null) {
            return false;
        }
        boolean changed = false;
        for (LauncherConfig.Account acc : new ArrayList<>(config.accounts)) {
            if (acc == null || acc.type != LauncherConfig.Account.Type.LITTLESKIN) {
                continue;
            }
            if (!claim(acc)) {
                continue;
            }
            try {
                if (applyTo(config, acc)) {
                    changed = true;
                }
            } catch (Exception ignored) {
                // 站点超时 / 角色没设材质：静默跳过，进皮肤库页还能再拉
            }
        }
        return changed;
    }

    /** 内容不同才写，避免同样的图反复落盘触发界面重绘。 */
    private static boolean writeIfChanged(Path target, byte[] data) throws Exception {
        try {
            if (Files.isRegularFile(target) && Arrays.equals(Files.readAllBytes(target), data)) {
                return false;
            }
        } catch (Exception ignored) {
            // 读不动就当作要重写
        }
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, data);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return true;
    }

    private static boolean deleteIfExists(Path p) {
        try {
            return Files.deleteIfExists(p);
        } catch (Exception e) {
            return false;
        }
    }

    private static String flatUuid(String uuid) {
        return uuid == null ? "" : uuid.replace("-", "");
    }
}
