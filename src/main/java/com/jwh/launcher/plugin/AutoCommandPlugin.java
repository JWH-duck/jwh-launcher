package com.jwh.launcher.plugin;

import com.jwh.launcher.config.LauncherConfig;

/**
 * 「自动指令」插件的门面：安装状态、开关、跟随游戏进程起停。
 *
 * 这个插件全部跑在启动器进程里，不往游戏目录写任何东西，
 * 也不依赖 Forge/Fabric/Quilt/NeoForge，原版客户端一样能用。
 */
public final class AutoCommandPlugin {

    public static final String NAME = "自动指令";
    public static final String VERSION = "1.1.0";

    private AutoCommandPlugin() {
    }

    /** 装了且开着才挂悬浮窗 */
    public static boolean active(LauncherConfig cfg) {
        return cfg != null && cfg.autoCmdInstalled && cfg.autoCmdEnabled;
    }

    public static void onGameStarted(long pid, LauncherConfig cfg) {
        onGameStarted(pid, cfg, null);
    }

    public static void onGameStarted(long pid, LauncherConfig cfg, java.nio.file.Path gameDir) {
        if (!active(cfg)) {
            System.err.println("[JWH] 自动指令：未启用，跳过");
            return;
        }
        if (!Win32.available()) {
            System.err.println("[JWH] 自动指令：当前系统不支持 Win32 调用，跳过");
            return;
        }
        System.err.println("[JWH] 自动指令：挂到游戏进程 " + pid);
        AutoCommandOverlay.dockSaver = (side, pos) -> {
            if (cfg == null) {
                return;
            }
            cfg.autoCmdDockSide = side;
            cfg.autoCmdDockPos = pos;
            com.jwh.launcher.config.ConfigManager.save(cfg);
        };
        // 房客端靠房间成员名单补玩家名：它的客户端不会为「已经在线的人」打进服日志，
        // 只靠日志/聊天行那一栏永远是空的。房主端本来就正常，并进来只是去重。
        AutoCommandOverlay.memberSource = com.jwh.launcher.net.RoomCodeService::memberNames;
        // 自己的名字也告诉名单：传送候选里要剔掉自己
        AutoCommandOverlay.selfName = selfGameName(cfg);
        AutoCommandOverlay.attach(pid, cfg.autoCmdDockSide, cfg.autoCmdDockPos, gameDir);
    }

    /** 当前账号在游戏里的名字（离线/皮肤站就是账号名；拿不到返回空串）。 */
    private static String selfGameName(LauncherConfig cfg) {
        try {
            if (cfg == null || cfg.accounts == null
                    || cfg.selectedAccount < 0 || cfg.selectedAccount >= cfg.accounts.size()) return "";
            LauncherConfig.Account a = cfg.accounts.get(cfg.selectedAccount);
            if (a == null) return "";
            if (a.displayName != null && !a.displayName.isBlank()) return a.displayName.trim();
            if (a.userName != null && !a.userName.isBlank()) return a.userName.trim();
        } catch (Exception ignored) {
        }
        return "";
    }

    public static void onGameExited() {
        AutoCommandOverlay.memberSource = null;
        AutoCommandOverlay.selfName = "";
        AutoCommandOverlay.detach();
    }

    /** 启动器读游戏 stdout 时顺手喂一行：玩家进出世界的名字从这儿实时进名单。 */
    public static void onGameOutput(long pid, String line) {
        AutoCommandOverlay.feedGameLine(pid, line);
    }

    public static boolean running() {
        return AutoCommandOverlay.isRunning();
    }

    // ---------- 安装目录 ----------

    /** %APPDATA%\JWH-Launcher\plugins\auto-commands */
    public static java.nio.file.Path dir() {
        java.nio.file.Path cfg = com.jwh.launcher.config.ConfigManager.configPath();
        java.nio.file.Path parent = cfg.getParent();
        if (parent == null) {
            parent = java.nio.file.Path.of(System.getProperty("user.home"));
        }
        return parent.resolve("plugins").resolve("auto-commands");
    }

    public static java.nio.file.Path manifest() {
        return dir().resolve("plugin.json");
    }

    public static boolean installed() {
        return java.nio.file.Files.isRegularFile(manifest());
    }

    /** 把插件登记到本地插件目录（启动器自带的实现，写入即生效）。 */
    public static void install() throws java.io.IOException {
        java.nio.file.Path d = dir();
        java.nio.file.Files.createDirectories(d);
        String json = "{\n"
                + "  \"id\": \"auto-commands\",\n"
                + "  \"name\": \"" + NAME + "\",\n"
                + "  \"version\": \"" + VERSION + "\",\n"
                + "  \"type\": \"builtin-overlay\",\n"
                + "  \"installedAt\": \"" + java.time.LocalDateTime.now() + "\"\n"
                + "}\n";
        java.nio.file.Files.writeString(manifest(), json, java.nio.charset.StandardCharsets.UTF_8);
    }

    public static void uninstall() throws java.io.IOException {
        java.nio.file.Path d = dir();
        if (java.nio.file.Files.isDirectory(d)) {
            try (var s = java.nio.file.Files.list(d)) {
                for (java.nio.file.Path p : s.toList()) {
                    java.nio.file.Files.deleteIfExists(p);
                }
            }
            java.nio.file.Files.deleteIfExists(d);
        }
    }
}
