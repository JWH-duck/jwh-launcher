package com.jwh.launcher.plugin;

import java.nio.file.Path;

/**
 * 开发自测用：把「自动指令」悬浮窗挂到已经在跑的游戏上，可选地展开面板、输入文字、点一个按钮，
 * 保持若干秒后自动退出。
 *
 * <pre>
 * java -cp JWH-Launcher.jar com.jwh.launcher.plugin.OverlayProbe &lt;进程号&gt; &lt;存活毫秒&gt; [动作...]
 *
 * 动作：
 *   --collapsed          只显示收起的悬浮球
 *   focus:&lt;输入框id&gt;      点进输入框（name / x / y / z / time / rate）
 *   type:&lt;id&gt;=&lt;文字&gt;     往输入框里敲字（跳过系统键盘）
 *   其它（如 tp.to）      当成点按钮，可以写多个，按顺序执行
 * </pre>
 */
public final class OverlayProbe {

    private OverlayProbe() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length >= 2 && "--roster".equals(args[0])) {
            PlayerRoster r = new PlayerRoster(Path.of(args[1]));
            r.start();
            Thread.sleep(3000);
            System.out.println("file=" + r.snapshot());
            r.acceptLine("[09:27:03] [Server thread/INFO] [minecraft/PlayerList]: Steve[local:E:1238f889] logged in with entity id 7 at (1.0, 2.0, 3.0)");
            r.acceptLine("[09:27:04] [Server thread/INFO] [minecraft/MinecraftServer]: alex加入了游戏");
            r.acceptLine("[09:27:05] [Server thread/INFO] [minecraft/MinecraftServer]: Steve lost connection: Disconnected");
            System.out.println("live=" + r.snapshot());
            // 房间成员名单补名字：合法名字进候选表，带空格/怪字符的必须被丢掉
            r.addKnown(java.util.List.of("Notch", "a b", "Herobrine", "x".repeat(17)));
            System.out.println("known=" + r.snapshot());
            r.stop();
            return;
        }
        if (args.length >= 2 && "--geom".equals(args[0])) {
            long pid = Long.parseLong(args[1]);
            long hwnd = Win32.findMainWindow(pid);
            System.out.println("pid=" + pid + " hwnd=" + hwnd);
            if (hwnd == 0L) {
                return;
            }
            com.sun.jna.platform.win32.WinDef.HWND h =
                    new com.sun.jna.platform.win32.WinDef.HWND(com.sun.jna.Pointer.createConstant(hwnd));
            com.sun.jna.platform.win32.WinDef.RECT wr = new com.sun.jna.platform.win32.WinDef.RECT();
            com.sun.jna.platform.win32.User32.INSTANCE.GetWindowRect(h, wr);
            com.sun.jna.platform.win32.WinDef.RECT cr = new com.sun.jna.platform.win32.WinDef.RECT();
            com.sun.jna.platform.win32.User32.INSTANCE.GetClientRect(h, cr);
            System.out.println("windowRect=" + wr.left + "," + wr.top + "," + wr.right + "," + wr.bottom
                    + " (" + (wr.right - wr.left) + "x" + (wr.bottom - wr.top) + ")");
            System.out.println("clientRect=" + cr.left + "," + cr.top + "," + cr.right + "," + cr.bottom
                    + " (" + (cr.right - cr.left) + "x" + (cr.bottom - cr.top) + ")");
            int[] on = Win32.clientRectOnScreen(hwnd);
            System.out.println("clientOnScreen=" + (on == null ? "null" : on[0] + "," + on[1] + " " + on[2] + "x" + on[3]));
            double sc = 1.0;
            try {
                sc = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getDefaultScreenDevice().getDefaultConfiguration()
                        .getDefaultTransform().getScaleX();
            } catch (Throwable t) {
                // 取不到缩放就按 1.0
            }
            System.out.println("javaScale=" + sc);
            if (on != null) {
                int cx = (int) Math.round(on[0] / sc);
                int cy = (int) Math.round(on[1] / sc);
                int cw = (int) Math.round(on[2] / sc);
                int ch = (int) Math.round(on[3] / sc);
                System.out.println("logical=" + cx + "," + cy + " " + cw + "x" + ch);
                System.out.println("dockBottomY(edge=8,tab=64)=" + (cy + ch - 64 - 8)
                        + " dockPos788Y=" + (cy + 788));
            }
            return;
        }
        if (args.length >= 2 && "--win".equals(args[0])) {
            // 强制显示悬浮窗并打印落位：核对悬浮球/面板有没有探出游戏窗口
            long pid = Long.parseLong(args[1]);
            long hold = args.length > 2 ? Long.parseLong(args[2]) : 4000L;
            boolean expand = has(args, "--expand");
            AutoCommandOverlay.attach(pid, 0, 788, null);
            AutoCommandOverlay.probeForceShow();
            System.out.println("ball " + AutoCommandOverlay.probeGeom());
            if (expand) {
                AutoCommandOverlay.probeExpand();
                AutoCommandOverlay.probePin();
                AutoCommandOverlay.probeForceShow();
                Thread.sleep(600);
                System.out.println("panel " + AutoCommandOverlay.probeGeom());
            }
            Thread.sleep(hold);
            AutoCommandOverlay.detach();
            System.out.println("detached");
            return;
        }
        if (args.length < 2) {
            System.out.println("用法: OverlayProbe <进程号> <存活毫秒> [动作...] / --roster <游戏目录> / --geom <进程号>");
            return;
        }
        long pid = Long.parseLong(args[0]);
        long hold = Long.parseLong(args[1]);
        String gd = System.getenv("JWH_OVERLAY_GAMEDIR");
        AutoCommandOverlay.attach(pid, 3, -1, gd == null || gd.isBlank() ? null : Path.of(gd));
        System.out.println("attached pid=" + pid + " running=" + AutoCommandOverlay.isRunning());
        boolean collapsed = args.length > 2 && "--collapsed".equals(args[2]);
        if (!collapsed) {
            AutoCommandOverlay.probeExpand();
            if (has(args, "--keep")) {
                AutoCommandOverlay.probePin();
            }
        }
        Thread.sleep(2500);
        for (int i = 2; i < args.length; i++) {
            String a = args[i];
            if ("--collapsed".equals(a) || "--keep".equals(a)) {
                continue;
            }
            if (a.startsWith("focus:")) {
                String id = a.substring(6);
                System.out.println("focus=" + id);
                AutoCommandOverlay.probeFocus(id);
                Thread.sleep(700);
            } else if (a.startsWith("type:")) {
                String body = a.substring(5);
                int eq = body.indexOf('=');
                if (eq <= 0) {
                    System.out.println("bad type action: " + a);
                    continue;
                }
                String id = body.substring(0, eq);
                String text = body.substring(eq + 1);
                System.out.println("type=" + id + " " + text);
                AutoCommandOverlay.probeType(id, text);
                Thread.sleep(700);
            } else {
                System.out.println("click=" + a);
                AutoCommandOverlay.probeClick(a);
                Thread.sleep(1400);
            }
        }
        Thread.sleep(hold);
        AutoCommandOverlay.detach();
        System.out.println("detached");
    }

    private static boolean has(String[] args, String key) {
        for (String a : args) {
            if (key.equals(a)) {
                return true;
            }
        }
        return false;
    }
}
