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
            r.stop();
            return;
        }
        if (args.length < 2) {
            System.out.println("用法: OverlayProbe <进程号> <存活毫秒> [动作...]");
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
