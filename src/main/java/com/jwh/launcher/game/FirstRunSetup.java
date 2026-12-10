package com.jwh.launcher.game;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 首次启动准备：让一个新版本第一次打开就直接进主菜单，且默认简体中文。
 *
 * <p>背景：Minecraft 1.20 起，实例第一次启动会先弹「选择语言」再弹辅助功能说明页，
 * 必须点「继续」才进得到「单人游戏 / 多人游戏」。这一整段引导的开关写在游戏目录
 * {@code options.txt} 的 {@code onboardAccessibility} 键上：
 * 缺省 / {@code true} = 没走过引导，下次启动仍会弹；{@code false} = 已走过，不再弹。
 * 语言则由同一文件的 {@code lang} 键决定，简体中文取值 {@code zh_cn}。
 *
 * <p>本类只在真正启动游戏前调用，规则刻意保守：
 * <ul>
 *   <li>{@code options.txt} 不存在（新版本 / 新实例的常态）：写入 {@code lang:zh_cn}
 *       与 {@code onboardAccessibility:false}，游戏读到后直接跳过引导、界面为中文；
 *       其余设置由游戏自己按默认值补齐并写回。</li>
 *   <li>{@code options.txt} 已存在：把「还没走过引导」的标记改成已完成；若这个实例
 *       还没走过引导（等于玩家从没在游戏里设置过），顺手把语言落成中文；若引导已完成
 *       （玩家自己点过「继续」、可能已选过语言），<b>语言一律不动</b>。</li>
 * </ul>
 *
 * <p>低版本（1.18 / 1.19 等）没有 {@code onboardAccessibility} 这个键，游戏解析时
 * 会忽略未知键，保存设置时会把该行丢弃，因此写入无副作用。整个过程失败不抛出，
 * 只返回「是否改动了文件」，绝不阻塞启动。
 */
public final class FirstRunSetup {

    /** 简体中文语言代码（Minecraft 语言文件名即 zh_cn.json）。 */
    public static final String LANG_ZH_CN = "zh_cn";

    /** 引导完成标记键名。 */
    static final String KEY_ONBOARD = "onboardAccessibility";
    /** 语言键名。 */
    static final String KEY_LANG = "lang";

    private FirstRunSetup() {
    }

    /**
     * 对新实例的游戏目录做一次首次启动准备。
     *
     * @param gameDir 该版本的独立游戏目录（隔离模式下为 versions/&lt;id&gt;，否则为 .minecraft 根）
     * @return true 表示本次改动了 options.txt；false 表示无需改动或失败
     */
    public static boolean apply(Path gameDir) {
        if (gameDir == null) {
            return false;
        }
        try {
            Files.createDirectories(gameDir);
            Path opt = gameDir.resolve("options.txt");
            if (!Files.isRegularFile(opt)) {
                return writeFresh(opt);
            }
            return patchExisting(opt);
        } catch (Exception e) {
            return false;
        }
    }

    /** 全新文件：只写两个键，其余交给游戏用默认值补齐。 */
    private static boolean writeFresh(Path opt) throws IOException {
        String body = KEY_LANG + ":" + LANG_ZH_CN + "\n" + KEY_ONBOARD + ":false\n";
        try {
            Files.writeString(opt, body, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            return true;
        } catch (java.nio.file.FileAlreadyExistsException race) {
            // 极小概率被别的进程抢先创建，退回补丁路径
            return patchExisting(opt);
        }
    }

    /** 已有文件：只补/改必要键，其余逐行原样保留。 */
    private static boolean patchExisting(Path opt) throws IOException {
        List<String> lines = new ArrayList<>(Files.readAllLines(opt, StandardCharsets.UTF_8));
        int langIdx = -1;
        int onboardIdx = -1;
        String langVal = null;
        String onboardVal = null;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            int c = line.indexOf(':');
            if (c <= 0) {
                continue;
            }
            String key = line.substring(0, c).trim();
            String val = line.substring(c + 1).trim();
            if (KEY_LANG.equals(key)) {
                langIdx = i;
                langVal = val;
            } else if (KEY_ONBOARD.equals(key)) {
                onboardIdx = i;
                onboardVal = val;
            }
        }
        //「还没走过引导」= 这个实例从没被玩家在游戏里设置过，语言可以安全地落成中文；
        // 已经走过引导（玩家自己点过「继续」、可能顺手改过语言）则一律不动语言。
        boolean neverOnboarded = onboardIdx < 0 || !"false".equalsIgnoreCase(onboardVal);
        boolean changed = false;
        if (langIdx < 0) {
            lines.add(KEY_LANG + ":" + LANG_ZH_CN);
            changed = true;
        } else if (neverOnboarded && !LANG_ZH_CN.equalsIgnoreCase(langVal)) {
            lines.set(langIdx, KEY_LANG + ":" + LANG_ZH_CN);
            changed = true;
        }
        if (onboardIdx < 0) {
            lines.add(KEY_ONBOARD + ":false");
            changed = true;
        } else if (!"false".equalsIgnoreCase(onboardVal)) {
            lines.set(onboardIdx, KEY_ONBOARD + ":false");
            changed = true;
        }
        if (!changed) {
            return false;
        }
        writeAtomic(opt, lines);
        return true;
    }

    /** 先写同目录临时文件再替换，避免游戏读到写了一半的 options.txt。 */
    private static void writeAtomic(Path opt, List<String> lines) throws IOException {
        Path dir = opt.getParent();
        Path tmp = dir.resolve("options.txt.jwh-tmp");
        Files.writeString(tmp, String.join("\n", lines) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        try {
            Files.move(tmp, opt, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, opt, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
