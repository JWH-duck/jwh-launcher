package com.jwh.launcher.plugin;

import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinUser;

import javax.swing.SwingUtilities;

/**
 * 面板里直接打字用：临时挂一个全局低级键盘钩子，把玩家敲的键「截下来」交给面板。
 *
 * <p>悬浮窗不能抢焦点（抢了游戏就会失去焦点、单人会暂停），所以没有正常的键盘焦点可用。
 * 这里改成在输入框进入编辑状态时挂钩子：按键被截住后不再下发给游戏，人物不会跟着乱走，
 * 同时面板能拿到字符。退出编辑立刻摘掉钩子——只在打字这几秒里存在。</p>
 *
 * <p>安全兜底：钩子在独立线程里跑自己的消息循环，摘钩子时先 unhook 再给该线程投 WM_QUIT，
 * 即使消息循环卡住也不会把玩家键盘锁死。</p>
 */
public final class KeyCapture {

    /** 输入回调（都在 Swing 线程上被调用）。 */
    public interface Listener {
        void typed(char c);

        void backspace();

        void commit();

        void cancel();
    }

    private static final int WH_KEYBOARD_LL = 13;
    private static final int WM_KEYDOWN = 0x0100;
    private static final int WM_SYSKEYDOWN = 0x0104;
    private static final int WM_KEYUP = 0x0101;
    private static final int WM_SYSKEYUP = 0x0105;
    private static final int WM_QUIT = 0x0012;

    private static final int VK_BACK = 0x08;
    private static final int VK_TAB = 0x09;
    private static final int VK_RETURN = 0x0D;
    private static final int VK_SHIFT = 0x10;
    private static final int VK_CONTROL = 0x11;
    private static final int VK_MENU = 0x12;
    private static final int VK_ESCAPE = 0x1B;
    private static final int VK_CAPITAL = 0x14;
    private static final int VK_LSHIFT = 0xA0;
    private static final int VK_RSHIFT = 0xA1;
    private static final int VK_LCONTROL = 0xA2;
    private static final int VK_RCONTROL = 0xA3;
    private static final int VK_LMENU = 0xA4;
    private static final int VK_RMENU = 0xA5;
    private static final int VK_LWIN = 0x5B;
    private static final int VK_RWIN = 0x5C;

    private static volatile Listener listener;
    private static volatile boolean running;
    private static volatile WinUser.HHOOK hook;
    private static volatile int threadId;

    /** 回调对象必须被强引用，否则被 GC 后钩子还在、回调却没了，键盘就卡死。 */
    private static final WinUser.LowLevelKeyboardProc PROC = KeyCapture::onKey;

    private KeyCapture() {
    }

    /** 开始截取按键；返回 false 表示钩子没装上（调用方应退回普通行为）。 */
    public static synchronized boolean start(Listener l) {
        stop();
        listener = l;
        running = true;
        Thread t = new Thread(KeyCapture::loop, "jwh-keycapture");
        t.setDaemon(true);
        t.start();
        for (int i = 0; i < 40 && hook == null && running; i++) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return hook != null;
    }

    /** 停止截取（幂等）。 */
    public static synchronized void stop() {
        listener = null;
        running = false;
        WinUser.HHOOK h = hook;
        hook = null;
        if (h != null) {
            try {
                User32.INSTANCE.UnhookWindowsHookEx(h);
            } catch (Throwable ignored) {
                // 已经摘掉就无所谓
            }
        }
        int id = threadId;
        if (id > 0) {
            try {
                User32.INSTANCE.PostThreadMessage(id, WM_QUIT, new WinDef.WPARAM(0), new WinDef.LPARAM(0));
            } catch (Throwable ignored) {
                // 线程已退出
            }
        }
        threadId = 0;
    }

    public static boolean active() {
        return hook != null && listener != null;
    }

    private static void loop() {
        WinUser.HHOOK h;
        try {
            threadId = Kernel32.INSTANCE.GetCurrentThreadId();
            h = User32.INSTANCE.SetWindowsHookEx(WH_KEYBOARD_LL, PROC, null, 0);
        } catch (Throwable t) {
            running = false;
            return;
        }
        if (h == null) {
            running = false;
            return;
        }
        hook = h;
        WinUser.MSG msg = new WinUser.MSG();
        while (running) {
            int r;
            try {
                r = User32.INSTANCE.GetMessage(msg, null, 0, 0);
            } catch (Throwable t) {
                break;
            }
            if (r == 0 || r == -1) {
                break;
            }
            try {
                User32.INSTANCE.TranslateMessage(msg);
                User32.INSTANCE.DispatchMessage(msg);
            } catch (Throwable ignored) {
                // 单条消息处理失败不影响整体
            }
        }
        WinUser.HHOOK cur = hook;
        hook = null;
        if (cur != null) {
            try {
                User32.INSTANCE.UnhookWindowsHookEx(cur);
            } catch (Throwable ignored) {
                // 已摘掉
            }
        }
        threadId = 0;
    }

    private static WinDef.LRESULT onKey(int nCode, WinDef.WPARAM wParam, WinUser.KBDLLHOOKSTRUCT info) {
        Listener l = listener;
        WinDef.LPARAM raw = new WinDef.LPARAM(Pointer.nativeValue(info.getPointer()));
        if (nCode < 0 || l == null || info == null) {
            return User32.INSTANCE.CallNextHookEx(null, nCode, wParam, raw);
        }
        int msg = wParam.intValue() & 0xFFFF;
        int vk = info.vkCode;
        if (msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN) {
            switch (vk) {
                case VK_ESCAPE -> {
                    post(l::cancel);
                    return swallow();
                }
                case VK_RETURN, VK_TAB -> {
                    post(l::commit);
                    return swallow();
                }
                case VK_BACK -> {
                    post(l::backspace);
                    return swallow();
                }
                case VK_SHIFT, VK_LSHIFT, VK_RSHIFT, VK_CONTROL, VK_LCONTROL, VK_RCONTROL,
                        VK_MENU, VK_LMENU, VK_RMENU, VK_CAPITAL, VK_LWIN, VK_RWIN -> {
                    return swallow();
                }
                default -> {
                    char c = toChar(vk, info.scanCode);
                    if (c > 0) {
                        final char cc = c;
                        post(() -> l.typed(cc));
                    }
                    return swallow();
                }
            }
        }
        if (msg == WM_KEYUP || msg == WM_SYSKEYUP) {
            // 按下被吃掉了，抬起也一起吃掉，避免游戏收到「只有抬起」的怪状态
            return swallow();
        }
        return User32.INSTANCE.CallNextHookEx(null, nCode, wParam, raw);
    }

    private static WinDef.LRESULT swallow() {
        return new WinDef.LRESULT(1);
    }

    private static void post(Runnable r) {
        SwingUtilities.invokeLater(() -> {
            try {
                r.run();
            } catch (Throwable ignored) {
                // 面板已关闭等情况忽略
            }
        });
    }

    /** 虚拟键 → 字符：走系统布局表，Shift/Caps 状态按当前真实按键状态算。 */
    private static char toChar(int vk, int scan) {
        try {
            byte[] state = new byte[256];
            boolean shift = (User32.INSTANCE.GetAsyncKeyState(VK_SHIFT) & 0x8000) != 0;
            if (shift) {
                state[VK_SHIFT] = (byte) 0x80;
            }
            if ((User32.INSTANCE.GetAsyncKeyState(VK_CAPITAL) & 1) != 0) {
                state[VK_CAPITAL] = 1;
            }
            char[] buf = new char[8];
            WinDef.HKL layout = User32.INSTANCE.GetKeyboardLayout(0);
            int n = User32.INSTANCE.ToUnicodeEx(vk, scan, state, buf, buf.length, 0, layout);
            if (n == 1 && buf[0] >= 32) {
                return buf[0];
            }
        } catch (Throwable ignored) {
            // 取不到字符就当没按
        }
        return 0;
    }
}
