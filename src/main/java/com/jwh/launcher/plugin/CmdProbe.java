package com.jwh.launcher.plugin;

/**
 * 开发自测用的小入口：不打开启动器界面，直接把一条指令送进已经在跑的游戏。
 *
 * <pre>
 * java -cp JWH-Launcher.jar com.jwh.launcher.plugin.CmdProbe &lt;进程号&gt; &lt;指令&gt;
 * </pre>
 *
 * 用来验证「投递式按键」这条链路本身通不通，和悬浮窗 UI 无关。
 */
public final class CmdProbe {

    private CmdProbe() {
    }

    public static void main(String[] args) {
        if (args.length < 2) {
            System.out.println("用法: CmdProbe <进程号> <指令>");
            return;
        }
        long pid = Long.parseLong(args[0]);
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i < args.length; i++) {
            if (i > 1) {
                sb.append(' ');
            }
            sb.append(args[i]);
        }
        long hwnd = Win32.findMainWindow(pid);
        System.out.println("pid=" + pid + " hwnd=" + hwnd);
        if (hwnd == 0L) {
            System.out.println("没找到游戏窗口");
            return;
        }
        System.out.println("client=" + java.util.Arrays.toString(Win32.clientRectOnScreen(hwnd)));
        System.out.println("state: alive=" + Win32.isAlive(hwnd) + " cursorVisible=" + Win32.cursorVisible()
                + " foreground=" + Win32.foreground() + " isForeground=" + (Win32.foreground() == hwnd));
        if (sb.length() > 0 && sb.charAt(0) == '@') {
            // 自测用：@T / @ESC / @E 只投递单键，方便分开验证每个环节
            String key = sb.substring(1).trim().toUpperCase(java.util.Locale.ROOT);
            if ("TCHAT".equals(key)) {
                System.out.println("tchat=" + Win32.tapPost(hwnd, Win32.VK_T));
                return;
            }
            int vk = switch (key) {
                case "T" -> Win32.VK_T;
                case "E" -> Win32.VK_E;
                case "ESC" -> Win32.VK_ESCAPE;
                case "ENTER" -> Win32.VK_RETURN;
                default -> -1;
            };
            if (vk < 0) {
                System.out.println("不认识的键: " + key);
                return;
            }
            System.out.println("tap=" + key + " ok=" + Win32.tapPost(hwnd, vk));
            return;
        }
        boolean ok = Win32.sendCommand(hwnd, sb.toString());
        System.out.println("send=" + ok);
    }
}
