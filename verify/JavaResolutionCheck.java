import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.game.GameLauncher;
import com.jwh.launcher.util.ModCheck;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 回归检查：Java 需求判定 + mod 的 java 依赖判定。
 *
 * <p>覆盖玩家反馈的现象：整合包导入后启动日志说「Java 17 不够、要用 21」，换成 21 能进游戏，
 * 紧接着又提示「需要 Java 17」。这里要保证：</p>
 * <ol>
 *   <li>沿 inheritsFrom 继承链读官方 javaVersion，整合包实例判定与基础版本一致；</li>
 *   <li>json 里没有 javaVersion 时按游戏主类 class 文件版本判定，而不是拿包名里的数字瞎猜；</li>
 *   <li>mod 的 java 依赖按「最低版本」解释，Java 21 上不会再误报需要 Java 17。</li>
 * </ol>
 *
 * 用法：java -cp "target\classes;target\JWH-Launcher.jar" verify\JavaResolutionCheck.java &lt;沙箱目录&gt;
 */
public class JavaResolutionCheck {
    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        Path mc = Path.of(args[0]).toAbsolutePath();
        Files.createDirectories(mc);

        // ---- 假实例 ----
        writeJson(mc, "1.21.1", "{\"id\":\"1.21.1\",\"mainClass\":\"net.minecraft.client.main.Main\","
                + "\"javaVersion\":{\"component\":\"java-runtime-delta\",\"majorVersion\":21}}");
        writeJson(mc, "1.20.1", "{\"id\":\"1.20.1\",\"mainClass\":\"net.minecraft.client.main.Main\","
                + "\"javaVersion\":{\"component\":\"java-runtime-gamma\",\"majorVersion\":17}}");
        writeJson(mc, "pack-21", "{\"id\":\"pack-21\",\"inheritsFrom\":\"1.21.1\","
                + "\"mainClass\":\"cpw.mods.bootstraplauncher.BootstrapLauncher\"}");
        writeJson(mc, "pack-17", "{\"id\":\"pack-17\",\"inheritsFrom\":\"1.20.1\"}");
        // 包名里带数字、json 又是被裁剪过的（没有 javaVersion / inheritsFrom）：以前会解析成 Java 25
        writeJson(mc, "zombie-invade-100-days", "{\"id\":\"zombie-invade-100-days\",\"mainClass\":\"x\"}");
        // json 什么都不给，只能看 jar：class 文件 61 → Java 17
        writeJson(mc, "jar17pack", "{\"id\":\"jar17pack\",\"mainClass\":\"x\"}");
        makeClassJar(mc.resolve("jar17pack").resolve("jar17pack.jar"), 61);

        LauncherConfig cfg = new LauncherConfig();
        cfg.minecraftDir = mc.toString();
        GameLauncher gl = new GameLauncher(cfg);

        eq("原版 1.21.1 → Java 21", 21, gl.requiredJavaMajor("1.21.1"));
        eq("原版 1.20.1 → Java 17", 17, gl.requiredJavaMajor("1.20.1"));
        eq("1.21.1 整合包（继承链）→ Java 21", 21, gl.requiredJavaMajor("pack-21"));
        eq("1.20.1 整合包（继承链）→ Java 17", 17, gl.requiredJavaMajor("pack-17"));
        eq("包名含 100 的实例不再误判成 Java 25", 17, gl.requiredJavaMajor("zombie-invade-100-days"));
        eq("json 无 javaVersion 时按 class 文件判定 → Java 17", 17, gl.requiredJavaMajor("jar17pack"));

        // ---- mod 的 java 依赖 ----
        Path mods = mc.resolve("mods");
        Files.createDirectories(mods);
        makeModJar(mods.resolve("modjava17.jar"), "modjava17", "17");
        makeModJar(mods.resolve("modjava25.jar"), "modjava25", ">=25");

        List<ModCheck.Issue> on21 = ModCheck.check(mods, "1.21.1", null, 21);
        eq("Java 21 上不再误报「需要 Java 17」", false, hasIssueFor(on21, "modjava17.jar"));
        eq("确实要求 Java 25 的 mod 仍然会提示", true, hasIssueFor(on21, "modjava25.jar"));

        List<ModCheck.Issue> on17 = ModCheck.check(mods, "1.21.1", null, 17);
        eq("Java 17 上要求 25 的 mod 会提示", true, hasIssueFor(on17, "modjava25.jar"));

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) System.exit(1);
    }

    private static boolean hasIssueFor(List<ModCheck.Issue> list, String file) {
        for (ModCheck.Issue i : list) if (file.equals(i.modFile())) return true;
        return false;
    }

    private static void writeJson(Path mc, String id, String json) throws Exception {
        Path dir = mc.resolve("versions").resolve(id);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(id + ".json"), json, StandardCharsets.UTF_8);
    }

    /** 造一个只有 Main.class 头部的 jar，class 文件主版本 = major（61 = Java 17，65 = Java 21）。 */
    private static void makeClassJar(Path jar, int major) throws Exception {
        Files.createDirectories(jar.getParent());
        byte[] head = {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE,
                0, 0, (byte) (major >> 8), (byte) major};
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(jar))) {
            zos.putNextEntry(new ZipEntry("net/minecraft/client/main/Main.class"));
            zos.write(head);
            zos.closeEntry();
        }
    }

    private static void makeModJar(Path jar, String id, String javaRange) throws Exception {
        String json = "{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"1.0.0\","
                + "\"depends\":{\"java\":\"" + javaRange + "\"}}";
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(jar))) {
            zos.putNextEntry(new ZipEntry("fabric.mod.json"));
            zos.write(json.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
    }

    private static void eq(String name, Object expect, Object actual) {
        boolean ok = String.valueOf(expect).equals(String.valueOf(actual));
        if (ok) pass++;
        else fail++;
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name + "  期望=" + expect + "  实际=" + actual);
    }
}
