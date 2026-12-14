package com.jwh.launcher.game;

import com.jwh.launcher.util.Resources;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * NeoForge 补丁层（client-&lt;mc&gt;-&lt;neoform&gt;-srg.jar）与加载器 universal jar 的同代一致性守卫。
 *
 * <p>补丁层是 NeoForm 按「当前补丁集」build 出来的产物，maven 坐标只带 MC 版本与构建时间戳，
 * 所有 21.1.x 实例共享同一份文件；加载器 universal jar 却按加载器版本各自一份。补丁集更新后
 * 重新拉到的补丁层会比实例里的旧加载器「超前」：例如新补丁集的 {@code ApplyBonusCount} 会调用
 * {@code EventHooks.getBlockLootEnchantmentLevel}（21.1.264 起才加进 universal），而 21.1.250
 * 的 universal 里没有该方法，于是进世界后水流冲掉方块、触发掉落表的瞬间：
 * {@code NoSuchMethodError: EventHooks.getBlockLootEnchantmentLevel} → 世界 tick 崩溃、游戏退出 -1。</p>
 *
 * <p>判定只看两个事实：补丁层里是否引用了这两个新钩子名、加载器 universal 的 EventHooks 里是否
 * 真的声明了它们。两者相反即为错配。修复方式是把共享补丁层换回启动器内置的同代产物（内置层
 * 不引用新钩子，可与任意 21.1.x 加载器共存）。</p>
 */
public final class NeoForgePatchGuard {

    /** 补丁层内引用附魔掉落钩子的两个类（补丁集新增事件时由 NeoForm 改写）。 */
    private static final String[] PATCH_CLASSES = {
            "net/minecraft/world/level/storage/loot/functions/ApplyBonusCount.class",
            "net/minecraft/world/level/storage/loot/functions/EnchantedCountIncreaseFunction.class"
    };

    /** 新补丁集才会引用的钩子方法名。 */
    private static final String[] HOOK_NAMES = {
            "getBlockLootEnchantmentLevel",
            "getEntityLootEnchantmentLevel"
    };

    private static final String EVENT_HOOKS_CLASS = "net/neoforged/neoforge/event/EventHooks.class";

    private NeoForgePatchGuard() {
    }

    /** 补丁层是否引用「附魔掉落」新钩子（读不到或结构异常时按「不引用」处理，避免误改）。 */
    public static boolean patchNeedsEnchantedLootHooks(Path srgJar) {
        for (String cls : PATCH_CLASSES) {
            if (entryContainsAny(srgJar, cls, HOOK_NAMES)) return true;
        }
        return false;
    }

    /** 加载器 universal 的 EventHooks 是否声明了这两个钩子。 */
    public static boolean loaderProvidesEnchantedLootHooks(Path universalJar) {
        return entryContainsAny(universalJar, EVENT_HOOKS_CLASS, HOOK_NAMES);
    }

    /** 补丁层引用新钩子、加载器却不提供 → 一旦触发方块/实体掉落表必崩。 */
    public static boolean isInconsistent(Path srgJar, Path universalJar) {
        if (!Files.isRegularFile(srgJar) || !Files.isRegularFile(universalJar)) return false;
        return patchNeedsEnchantedLootHooks(srgJar) && !loaderProvidesEnchantedLootHooks(universalJar);
    }

    /** 实例里共享补丁层的路径。 */
    public static Path srgPath(Path libs, String key) {
        return libs.resolve("net/minecraft/client/" + key).resolve("client-" + key + "-srg.jar");
    }

    /** 实例里加载器 universal jar 的路径。 */
    public static Path universalPath(Path libs, String loaderVersion) {
        return libs.resolve("net/neoforged/neoforge/" + loaderVersion)
                .resolve("neoforge-" + loaderVersion + "-universal.jar");
    }

    /**
     * 安装/启动前自愈：命中错配时用内置同代补丁层覆盖共享 srg，并同步刷新 minecraft.jar。
     *
     * @return true 表示本次确实做了替换
     * @throws IOException 错配存在但无法用内置产物修复（需要升级加载器）
     */
    public static boolean repair(Path libs, String key, String loaderVersion) throws IOException {
        Path srg = srgPath(libs, key);
        Path universal = universalPath(libs, loaderVersion);
        if (!isInconsistent(srg, universal)) return false;

        // 内置同代补丁层必须先自身不依赖新钩子，否则覆盖过去照样缺方法
        Path tmp = srg.resolveSibling(srg.getFileName() + ".jwhfix");
        try (InputStream in = Resources.open("neoform-" + key + "-srg.jar")) {
            if (in == null) {
                throw new IOException("NeoForge " + loaderVersion + " 的补丁层与加载器版本不匹配"
                        + "（缺 EventHooks 附魔掉落钩子），且启动器没有 " + key
                        + " 的内置补丁层。请在下载中心把加载器升级到 21.1.264 或更新版本后重试。");
            }
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
        }
        try {
            if (patchNeedsEnchantedLootHooks(tmp)) {
                throw new IOException("NeoForge " + loaderVersion + " 的加载器缺少 EventHooks 附魔掉落钩子，"
                        + "内置补丁层也无法与之匹配。请在下载中心把加载器升级到 21.1.264 或更新版本后重试。");
            }
            Files.move(tmp, srg, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 临时文件清理失败不影响修复结果
            }
        }

        // minecraft 模块是 srg 的副本，必须一起换掉，否则模块系统仍加载旧类
        Path mcModule = srg.resolveSibling("minecraft.jar");
        try {
            Files.copy(srg, mcModule, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // minecraft.jar 缺失时启动流程会再补一次
        }
        return true;
    }

    /** 在 jar 的某个条目里做 ASCII 常量池名匹配（class 常量池的 UTF-8 串按字面存放）。 */
    private static boolean entryContainsAny(Path jar, String entryName, String[] needles) {
        if (jar == null || !Files.isRegularFile(jar)) return false;
        try (JarFile jf = new JarFile(jar.toFile())) {
            JarEntry e = jf.getJarEntry(entryName);
            if (e == null) return false;
            byte[] bytes;
            try (InputStream in = jf.getInputStream(e)) {
                bytes = in.readAllBytes();
            }
            String text = new String(bytes, StandardCharsets.ISO_8859_1);
            for (String needle : needles) {
                if (text.contains(needle)) return true;
            }
            return false;
        } catch (Exception ex) {
            return false;
        }
    }
}
