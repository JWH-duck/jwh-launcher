import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.game.GameLauncher;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;

/**
 * 回归检查：联机房间实例（room-<mc>-neoforge-<ver>-<hash>）必须被识别成 NeoForge 派生实例，
 * 走官方引导（BootstrapLauncher + 模块路径），而不是原版 -cp 启动。
 *
 * 用法：java -cp target/classes;<依赖> verify/NeoForgeDispatchCheck.java <沙箱minecraft目录>
 * 沙箱目录里只需要假的 json / 清单 / 空库文件，不需要真游戏。
 */
public class NeoForgeDispatchCheck {
    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        Path mc = Path.of(args[0]).toAbsolutePath();
        String javaExe = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();

        String id = "room-1.21.1-neoforge-21.1.268-dda959";
        JSONObject v = new JSONObject("""
                {"id":"room-1.21.1-neoforge-21.1.268-dda959","inheritsFrom":"1.21.1",
                 "type":"release","mainClass":"cpw.mods.bootstraplauncher.BootstrapLauncher"}
                """);

        LauncherConfig config = new LauncherConfig();
        config.minecraftDir = mc.toString();
        config.versionIsolation = true;
        config.minMemory = 1024;
        config.maxMemory = 2048;
        GameLauncher launcher = new GameLauncher(config);

        Method loaderVer = GameLauncher.class.getDeclaredMethod("neoForgeLoaderVersion", String.class, JSONObject.class);
        loaderVer.setAccessible(true);

        // 1) 房间实例：带 neoforge-args.txt 时以 fml.neoForgeVersion 为准
        eq("room 实例 loader 版本（args 文件）", "21.1.268",
                loaderVer.invoke(launcher, id, v));

        // 2) 缺 args 文件时按目录名解析
        String idNoArgs = "room-1.21.1-neoforge-21.1.268-noargs01";
        JSONObject vNoArgs = new JSONObject("{\"id\":\"" + idNoArgs + "\",\"mainClass\":\"cpw.mods.bootstraplauncher.BootstrapLauncher\"}");
        eq("room 实例 loader 版本（目录名回退）", "21.1.268", loaderVer.invoke(launcher, idNoArgs, vNoArgs));

        // 3) 普通官方 NeoForge 实例仍按前缀解析
        eq("neoforge- 前缀实例", "21.1.252",
                loaderVer.invoke(launcher, "neoforge-21.1.252",
                        new JSONObject("{\"id\":\"neoforge-21.1.252\"}")));

        // 4) 原版实例不该被当成 NeoForge
        eq("原版 1.21.1 判为非 NeoForge", "", loaderVer.invoke(launcher, "1.21.1",
                new JSONObject("{\"id\":\"1.21.1\",\"mainClass\":\"net.minecraft.client.main.Main\"}")));

        // 5) 整合包实例自带 libraries/arguments：保持它自己的 json 走法，不被兜底改道
        JSONObject packJson = new JSONObject("""
                {"id":"my-pack-1.21.1-neoforge-21.1.268","mainClass":"cpw.mods.bootstraplauncher.BootstrapLauncher",
                 "libraries":[{"name":"net.neoforged:neoforge:21.1.268"}],"arguments":{"game":[],"jvm":[]}}
                """);
        eq("自带启动元数据的整合包实例不改道", "",
                loaderVer.invoke(launcher, "my-pack-1.21.1-neoforge-21.1.268", packJson));

        // 6) 整条启动命令：房间实例必须带模块路径与 BootstrapLauncher
        LauncherConfig.Account acc = new LauncherConfig.Account();
        acc.type = LauncherConfig.Account.Type.OFFLINE;
        acc.userName = "Verify";
        acc.uuid = java.util.UUID.nameUUIDFromBytes("OfflinePlayer:Verify".getBytes(StandardCharsets.UTF_8)).toString();
        GameLauncher.LaunchCommand lc = launcher.buildCommand(id, acc, Path.of(javaExe), null);
        List<String> cmd = lc.command();
        String joined = String.join("\n", cmd);
        has("room 实例走模块路径 -p", joined, "\n-p\n");
        has("room 实例带 --add-modules ALL-MODULE-PATH", joined, "ALL-MODULE-PATH");
        has("room 实例主类为 BootstrapLauncher", joined, "cpw.mods.bootstraplauncher.BootstrapLauncher");
        has("room 实例带 legacyClassPath", joined, "-DlegacyClassPath=");
        has("room 实例带 libraryDirectory", joined, "-DlibraryDirectory=");
        no("room 实例不再只挂原版 classpath", joined, "versions\\" + id + "\\" + id + ".jar");

        System.out.println("\n结果：通过 " + pass + " 项，失败 " + fail + " 项");
        System.out.println("---- 生成命令 ----");
        for (String s : cmd) System.out.println("  " + s);
        if (fail > 0) System.exit(1);
    }

    private static void eq(String name, Object expect, Object actual) {
        boolean ok = String.valueOf(expect).equals(String.valueOf(actual));
        report(ok, name, ok ? "= " + actual : "期望 " + expect + "，实际 " + actual);
    }

    private static void has(String name, String text, String needle) {
        report(text.contains(needle), name, text.contains(needle) ? "包含 " + needle : "缺少 " + needle);
    }

    private static void no(String name, String text, String needle) {
        report(!text.contains(needle), name, !text.contains(needle) ? "不含 " + needle : "仍包含 " + needle);
    }

    private static void report(boolean ok, String name, String detail) {
        if (ok) pass++; else fail++;
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name + " —— " + detail);
    }
}
