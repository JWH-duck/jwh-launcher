package com.jwh.launcher.util;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 启动期兜底：把「启动器一声不吭就没了」变成「留日志 + 弹一句人话」。
 *
 * <p>背景：界面层（JavaFX）一旦在初始化阶段失败，进程会直接退出，玩家看到的只是
 * 双击没反应 / 闪一下就没，很容易被描述成「不支持我这个系统」。这里做三件事：
 * <ol>
 *   <li>启动即把系统与运行环境写进 {@code %APPDATA%\JWH-Launcher\logs\launcher.log}；</li>
 *   <li>接管未捕获异常，线程挂掉也留栈；</li>
 *   <li>守护线程盯着：超过 {@link #WATCHDOG_MS} 还没有任何窗口出现，就用系统原生
 *       对话框（PowerShell + WScript.Shell.Popup，不依赖 JavaFX/AWT）告诉玩家常见原因和日志位置。</li>
 * </ol>
 *
 * <p>原生弹窗刻意不走 Java 图形栈：图形初始化失败时，JavaFX 和 Swing 都不可靠。
 */
public final class BootGuard {

    /** 多久没有任何窗口出现就判定启动失败。正常机器 3~6 秒就能看到加载页。 */
    private static final long WATCHDOG_MS = 25_000L;
    /** 日志超过这个大小就轮转一份 .old，避免长期累积。 */
    private static final long LOG_MAX_BYTES = 2L * 1024 * 1024;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private static volatile Path logFile;
    private static volatile Path stateFile;
    private static volatile boolean windowShown;
    private static volatile boolean exitReported;
    private static volatile boolean alertShown;
    private static volatile boolean installed;
    private static volatile boolean safeMode;

    private BootGuard() {
    }

    /** 进程启动第一行调用：记录环境、挂异常处理与守护线程。可重复调用，只有第一次生效。 */
    public static void install() {
        if (installed) return;
        installed = true;

        logFile = resolveLogFile();
        stateFile = logFile.getParent().resolve("boot-state.txt");

        // 上一次启动若停在「starting」没走到窗口出现，说明它中途死了（崩溃 / 被安全软件掐掉 /
        // 图形初始化失败）。这次自动降级为强制软件渲染，先保证界面画得出来。
        if (isUnfinishedLastBoot()) {
            safeMode = true;
            System.setProperty("prism.order", "sw");
            log("boot", "上次启动未走到窗口出现，本次进入安全模式：强制软件渲染（prism.order=sw）。");
        }
        writeState("starting");

        log("boot", "==== 启动 ====");
        log("boot", "系统=" + osName() + " " + osVersion()
                + " | 架构=" + arch() + " | 远程会话=" + remoteSession());
        log("boot", "Java=" + System.getProperty("java.version", "?")
                + " (" + System.getProperty("java.vm.name", "?") + ")"
                + " | java.home=" + System.getProperty("java.home", "?"));
        log("boot", "启动器目录=" + appDir());
        if (isArm64()) {
            log("boot", "注意：当前为 ARM64 架构 Windows，安装包内置的是 x64 运行环境（靠系统模拟运行）。");
        }

        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            log("uncaught", "线程「" + t.getName() + "」抛出异常：" + stack(e));
            // JavaFX 启动线程挂掉时会连窗口都不会出现，这种情况要说话
            if (!windowShown) fatal("启动线程异常退出", e);
        });

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (!windowShown && !exitReported) {
                log("boot", "进程退出，但自始至终没有任何窗口出现（疑似启动失败）");
            }
        }, "jwh-bootguard-hook"));

        startWatchdog();
    }

    /** 任何窗口真的显示出来之后调用，用来关掉「启动失败」判定。 */
    public static void markWindowShown(String which) {
        if (windowShown) return;
        windowShown = true;
        writeState("ok");
        log("boot", "窗口已出现（" + which + "），启动判定为正常");
    }

    /** 本次是否以安全模式启动（软件渲染 + 不透明窗口）。 */
    public static boolean safeMode() {
        return safeMode;
    }

    /**
     * 启动彻底失败：写日志 + 弹原生对话框。
     * 同一进程只弹一次，重复调用只追加日志。
     */
    public static void fatal(String what, Throwable error) {
        String detail = diagnose();
        log("fatal", what + (error == null ? "" : "\n" + stack(error)) + "\n" + detail);
        if (exitReported) return;
        exitReported = true;
        showNativeAlert(
                "JWH 启动器没能打开",
                "启动器在 " + what + " 这一步停住了。\n\n"
                        + "最常见的原因（按出现频率排）：\n"
                        + "1. 安全软件拦截：360 / 腾讯电脑管家 / 火绒 / Windows 智能应用控制会直接阻止未签名的程序，"
                        + "请把整个启动器目录加入白名单，或在「Windows 安全中心 → 应用和浏览器控制 → 智能应用控制」里关闭后重试。\n"
                        + "2. 显卡驱动过旧，或正在用远程桌面 / 虚拟机：图形初始化失败。更新显卡驱动后重试。\n"
                        + "3. 系统是「S 模式」：只允许微软商店的应用，请退出 S 模式。\n\n"
                        + detail + "\n\n完整日志：" + logFile
                        + "\n把这段日志发给开发者即可定位。");
    }

    /** 一段可粘给开发者的环境信息。 */
    public static String diagnose() {
        StringBuilder sb = new StringBuilder();
        sb.append("系统：").append(osName()).append(' ').append(osVersion())
                .append("（架构 ").append(arch()).append("）\n");
        sb.append("Java：").append(System.getProperty("java.version", "?"))
                .append(" / ").append(System.getProperty("java.vm.name", "?"))
                .append("\n");
        sb.append("程序目录：").append(appDir()).append("\n");
        sb.append("显示：").append(System.getenv().getOrDefault("SESSIONNAME", "-"))
                .append("（Console 表示本机屏幕，RDP-* 表示远程桌面）\n");
        sb.append("渲染：prism.order=")
                .append(System.getProperty("prism.order", "默认"))
                .append("，软件渲染=").append(System.getProperty("prism.forceGPU", "未指定"));
        return sb.toString();
    }

    // ---------------- 内部实现 ----------------

    private static void startWatchdog() {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(WATCHDOG_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (windowShown || exitReported) return;
            fatal("等待窗口出现超时（" + (WATCHDOG_MS / 1000) + " 秒）", null);
        }, "jwh-bootguard-watchdog");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 系统原生信息框：写一个临时 .ps1，用 WScript.Shell.Popup 显示。
     * 不依赖 JavaFX、不依赖 AWT，图形栈挂掉时也能弹。
     */
    private static void showNativeAlert(String title, String message) {
        if (alertShown) return;
        alertShown = true;
        // Popup 正文有长度上限，超了会被截断；这里主动截到 900 字，日志里保留全文
        String body = message.length() > 900 ? message.substring(0, 900) + "…" : message;
        StringBuilder ps = new StringBuilder();
        ps.append("$ws = New-Object -ComObject WScript.Shell\r\n");
        ps.append("$ws.Popup('").append(psEscape(body)).append("', 180, '")
                .append(psEscape(title)).append("', 48) | Out-Null\r\n");
        try {
            Path dir = logFile.getParent();
            Path script = dir.resolve("boot-alert.ps1");
            // 无 BOM 的 UTF-8 会被 Windows PowerShell 按 ANSI 读，中文会乱码；这里带上 BOM
            Files.writeString(script, "\uFEFF" + ps, StandardCharsets.UTF_8);
            new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass", "-File", script.toString())
                    .redirectErrorStream(true)
                    .start();
            log("alert", "已弹出原生提示框");
        } catch (Throwable t) {
            log("alert", "原生提示框失败（不影响日志）：" + t);
        }
    }

    /** PowerShell 单引号字符串里，单引号要写成两个；换行保留真实换行（脚本文件里可以直接断行）。 */
    private static String psEscape(String s) {
        return s == null ? "" : s.replace("'", "''").replace("\r", "");
    }

    private static synchronized void log(String tag, String msg) {
        Path f = logFile;
        if (f == null) return;
        String line = "[" + LocalDateTime.now().format(TS) + "] [" + tag + "] " + msg + System.lineSeparator();
        try {
            Files.createDirectories(f.getParent());
            rotateIfNeeded(f);
            Files.writeString(f, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // 日志写不进去也不能反过来把启动搞崩
        }
    }

    private static void rotateIfNeeded(Path f) {
        try {
            if (Files.exists(f) && Files.size(f) > LOG_MAX_BYTES) {
                Files.move(f, f.resolveSibling(f.getFileName() + ".old"),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
        }
    }

    static Path resolveLogFile() {
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isBlank()) {
            return Path.of(appData, "JWH-Launcher", "logs", "launcher.log");
        }
        return appDir().resolve("logs").resolve("launcher.log");
    }

    /** 上次启动是否没走到「窗口出现」就结束了。 */
    private static boolean isUnfinishedLastBoot() {
        try {
            Path f = stateFile;
            if (f == null || !Files.exists(f)) return false;
            String s = Files.readString(f, StandardCharsets.UTF_8).trim();
            return "starting".equals(s);
        } catch (Exception e) {
            return false;
        }
    }

    private static void writeState(String value) {
        try {
            Path f = stateFile;
            if (f == null) return;
            Files.createDirectories(f.getParent());
            Files.writeString(f, value, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    /** 与 {@code LauncherApp.appDir()} 同一口径：jpackage 打包后用 exe 所在目录。 */
    static Path appDir() {
        String exe = System.getProperty("jpackage.app-path");
        if (exe != null && !exe.isBlank()) {
            Path p = Path.of(exe).toAbsolutePath();
            if (Files.isRegularFile(p)) return p.getParent();
        }
        return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath();
    }

    private static String osName() {
        return System.getProperty("os.name", "未知");
    }

    private static String osVersion() {
        return System.getProperty("os.version", "未知");
    }

    private static String arch() {
        return System.getProperty("os.arch", "未知");
    }

    private static boolean isArm64() {
        String a = arch().toLowerCase();
        return a.contains("aarch64") || a.contains("arm64");
    }

    private static String remoteSession() {
        String s = System.getenv("SESSIONNAME");
        return s == null || s.isBlank() ? "本机" : s;
    }

    private static String stack(Throwable e) {
        if (e == null) return "";
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }
}
