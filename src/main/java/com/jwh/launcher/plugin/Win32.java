package com.jwh.launcher.plugin;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.platform.win32.BaseTSD;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;

import java.util.List;

/**
 * 自动指令悬浮窗用到的 Win32 调用：
 * 找到游戏窗口、读客户区位置、把悬浮窗设成「置顶且不抢焦点」、以及模拟按键。
 * 只用 user32 的公开 API，不需要在游戏里装任何东西，原版客户端一样能用。
 */
public final class Win32 {

    /** user32 里 jna-platform 没封装的几个函数 */
    public interface Api extends StdCallLibrary {
        Api INSTANCE = Native.load("user32", Api.class, W32APIOptions.DEFAULT_OPTIONS);

        boolean ClientToScreen(WinDef.HWND hWnd, WinDef.POINT point);

        boolean GetCursorInfo(CursorInfo info);

        boolean IsIconic(WinDef.HWND hWnd);

        boolean AttachThreadInput(int idAttach, int idAttachTo, boolean fAttach);

        WinDef.HWND SetFocus(WinDef.HWND hWnd);

        boolean PostMessageW(WinDef.HWND hWnd, int msg, WinDef.WPARAM wParam, WinDef.LPARAM lParam);

        void keybd_event(byte vk, byte scan, int flags, BaseTSD.ULONG_PTR extra);
    }

    /** gdi32 里只用到「建一个圆角矩形区域」这一个函数 */
    public interface GdiApi extends StdCallLibrary {
        GdiApi INSTANCE = Native.load("gdi32", GdiApi.class, W32APIOptions.DEFAULT_OPTIONS);

        WinDef.HRGN CreateRoundRectRgn(int x1, int y1, int x2, int y2, int w, int h);
    }

    /** dwmapi 里去掉窗口边框/圆角/阴影的那几个属性 */
    public interface DwmApi extends StdCallLibrary {
        DwmApi INSTANCE = Native.load("dwmapi", DwmApi.class, W32APIOptions.DEFAULT_OPTIONS);

        int DwmSetWindowAttribute(Pointer hwnd, int attribute, Pointer value, int size);

        int DwmExtendFrameIntoClientArea(Pointer hwnd, Margins margins);
    }

    /** DWM 的 MARGINS：四个方向都给 -1 表示整块窗口都当客户区，系统不再画边框和阴影。 */
    public static class Margins extends Structure {
        public int left = -1;
        public int right = -1;
        public int top = -1;
        public int bottom = -1;

        @Override
        protected List<String> getFieldOrder() {
            return List.of("left", "right", "top", "bottom");
        }
    }

    /** CURSORINFO（x64 下 24 字节；x86 下 20 字节，按 JNA 对齐规则自动算） */
    public static class CursorInfo extends Structure {
        public int cbSize;
        public int flags;
        public Pointer hCursor;
        public WinDef.POINT ptScreenPos;

        @Override
        protected List<String> getFieldOrder() {
            return List.of("cbSize", "flags", "hCursor", "ptScreenPos");
        }
    }

    public static final int GWL_EXSTYLE = -20;
    public static final int GWL_STYLE = -16;
    public static final int WS_CAPTION = 0x00C00000;
    public static final int WS_THICKFRAME = 0x00040000;
    public static final int WS_BORDER = 0x00800000;
    public static final int WS_DLGFRAME = 0x00400000;
    public static final int WS_EX_TOOLWINDOW = 0x00000080;
    public static final int WS_EX_TOPMOST = 0x00000008;
    public static final int WS_EX_NOACTIVATE = 0x08000000;

    public static final int SWP_NOSIZE = 0x0001;
    public static final int SWP_NOMOVE = 0x0002;
    public static final int SWP_NOZORDER = 0x0004;
    public static final int SWP_NOOWNERZORDER = 0x0200;
    public static final int SWP_NOACTIVATE = 0x0010;
    public static final int SWP_FRAMECHANGED = 0x0020;

    public static final int SW_RESTORE = 9;
    public static final int CURSOR_SHOWING = 0x0001;

    public static final int KEYEVENTF_KEYUP = 0x0002;

    public static final int WM_KEYDOWN = 0x0100;
    public static final int WM_KEYUP = 0x0101;

    public static final int VK_TAB = 0x09;
    public static final int VK_RETURN = 0x0D;
    public static final int VK_SHIFT = 0x10;
    public static final int VK_CONTROL = 0x11;
    public static final int VK_ESCAPE = 0x1B;
    public static final int VK_A = 0x41;
    public static final int VK_E = 0x45;
    public static final int VK_T = 0x54;
    public static final int VK_V = 0x56;

    private Win32() {
    }

    public static boolean available() {
        try {
            return Native.POINTER_SIZE > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------- 窗口查找 ----------------

    /** 按进程 id 找它最大的可见窗口（游戏主窗口）。找不到返回 0。 */
    public static long findMainWindow(long pid) {
        try {
            Finder f = new Finder((int) pid);
            User32.INSTANCE.EnumWindows(f, null);
            return f.best;
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** 按标题找窗口（给悬浮窗自己用）。 */
    public static long findByTitle(String title) {
        try {
            WinDef.HWND h = User32.INSTANCE.FindWindow(null, title);
            return h == null ? 0L : Pointer.nativeValue(h.getPointer());
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static final class Finder implements WinUser.WNDENUMPROC {
        private final int pid;
        private long best;
        private long bestArea;

        private Finder(int pid) {
            this.pid = pid;
        }

        @Override
        public boolean callback(WinDef.HWND hwnd, Pointer data) {
            try {
                if (!User32.INSTANCE.IsWindowVisible(hwnd)) {
                    return true;
                }
                IntByReference p = new IntByReference();
                User32.INSTANCE.GetWindowThreadProcessId(hwnd, p);
                if (p.getValue() != pid) {
                    return true;
                }
                WinDef.RECT r = new WinDef.RECT();
                if (!User32.INSTANCE.GetWindowRect(hwnd, r)) {
                    return true;
                }
                int w = r.right - r.left;
                int h = r.bottom - r.top;
                if (w < 320 || h < 240) {
                    return true;
                }
                long area = (long) w * h;
                if (area > bestArea) {
                    bestArea = area;
                    best = Pointer.nativeValue(hwnd.getPointer());
                }
            } catch (Throwable ignored) {
            }
            return true;
        }
    }

    /** 游戏窗口客户区在屏幕上的位置（物理像素）：{x, y, w, h}；失败返回 null。 */
    public static int[] clientRectOnScreen(long hwnd) {
        if (hwnd == 0L) {
            return null;
        }
        try {
            WinDef.HWND h = new WinDef.HWND(Pointer.createConstant(hwnd));
            WinDef.RECT rc = new WinDef.RECT();
            if (!User32.INSTANCE.GetClientRect(h, rc)) {
                return null;
            }
            WinDef.POINT pt = new WinDef.POINT(0, 0);
            if (!Api.INSTANCE.ClientToScreen(h, pt)) {
                return null;
            }
            int w = rc.right - rc.left;
            int hh = rc.bottom - rc.top;
            if (w <= 0 || hh <= 0) {
                return null;
            }
            return new int[] {pt.x, pt.y, w, hh};
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean isAlive(long hwnd) {
        if (hwnd == 0L) {
            return false;
        }
        try {
            return User32.INSTANCE.IsWindowVisible(new WinDef.HWND(Pointer.createConstant(hwnd)));
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isMinimized(long hwnd) {
        if (hwnd == 0L) {
            return true;
        }
        try {
            return Api.INSTANCE.IsIconic(new WinDef.HWND(Pointer.createConstant(hwnd)));
        } catch (Throwable t) {
            return true;
        }
    }

    // ---------------- 悬浮窗样式 ----------------

    /** 读窗口当前在屏幕上的物理像素矩形（左、上、宽、高）。 */
    public static int[] windowRect(long hwnd) {
        if (hwnd == 0L) {
            return null;
        }
        try {
            WinDef.HWND h = new WinDef.HWND(Pointer.createConstant(hwnd));
            WinDef.RECT rc = new WinDef.RECT();
            if (!User32.INSTANCE.GetWindowRect(h, rc)) {
                return null;
            }
            return new int[] {rc.left, rc.top, rc.right - rc.left, rc.bottom - rc.top};
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 按物理像素直接摆窗口。
     *
     * <p>AWT 在「副屏原点为负 + 小数缩放」的机器上会把 setBounds 摆偏（实测偏出上百像素，
     * 悬浮球就跑到游戏窗口外面去了）。这里用 SetWindowPos 按真实像素钉一次，不动层级也不抢焦点。</p>
     */
    public static boolean setWindowRect(long hwnd, int x, int y, int w, int hh) {
        if (hwnd == 0L) {
            return false;
        }
        try {
            WinDef.HWND win = new WinDef.HWND(Pointer.createConstant(hwnd));
            return User32.INSTANCE.SetWindowPos(win, null, x, y, w, hh,
                    SWP_NOZORDER | SWP_NOACTIVATE | SWP_NOOWNERZORDER);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 读鼠标当前位置（物理像素）。 */
    public static int[] cursorPos() {
        try {
            WinDef.POINT p = new WinDef.POINT();
            if (!User32.INSTANCE.GetCursorPos(p)) {
                return null;
            }
            return new int[] {p.x, p.y};
        } catch (Throwable t) {
            return null;
        }
    }

    /** 让窗口置顶、不出现在任务栏、点击不抢焦点（游戏保持焦点，才能往里敲字）。 */
    public static void makeOverlay(long hwnd) {
        if (hwnd == 0L) {
            return;
        }
        try {
            WinDef.HWND h = new WinDef.HWND(Pointer.createConstant(hwnd));
            int ex = User32.INSTANCE.GetWindowLong(h, GWL_EXSTYLE);
            ex |= WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW;
            User32.INSTANCE.SetWindowLong(h, GWL_EXSTYLE, ex);
            stripDwmFrame(hwnd);
            User32.INSTANCE.SetWindowPos(h, hwndTopmost(), 0, 0, 0, 0,
                    SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_FRAMECHANGED);
        } catch (Throwable t) {
            System.err.println("[JWH] 悬浮窗样式设置失败：" + t);
        }
    }

    /**
     * 去掉 Windows 11 给顶层窗口自带的 1 像素边框、圆角和阴影。
     *
     * <p>不去掉的话，悬浮球周围会隐隐出现一圈方框线——那是系统画的窗口边框，
     * 不是我们自己绘制的像素。</p>
     */
    private static void stripDwmFrame(long hwnd) {
        Pointer h = Pointer.createConstant(hwnd);
        // 先把窗口样式里的边框/标题栏位清掉（只清这几位，其余保持原样）
        try {
            WinDef.HWND w = new WinDef.HWND(h);
            int style = User32.INSTANCE.GetWindowLong(w, GWL_STYLE);
            int cleared = style & ~(WS_CAPTION | WS_THICKFRAME | WS_BORDER | WS_DLGFRAME);
            if (cleared != style) {
                User32.INSTANCE.SetWindowLong(w, GWL_STYLE, cleared);
            }
        } catch (Throwable ignored) {
            // 样式改不动就只靠下面的 DWM 属性
        }
        // 整块窗口当客户区处理，系统不画边框、不画阴影
        try {
            DwmApi.INSTANCE.DwmExtendFrameIntoClientArea(h, new Margins());
        } catch (Throwable ignored) {
            // 老系统没这个函数就只靠下面几条属性
        }
        // 非客户区不渲染（DWMNCRP_DISABLED）
        dwmAttr(h, 2, 1);
        // 边框颜色 = 无（DWMWA_COLOR_NONE）
        dwmAttr(h, 34, 0xFFFFFFFE);
        // 不做圆角（DWMWCP_DONOTROUND）
        dwmAttr(h, 33, 1);
        // 关掉过渡动画，避免出现/隐藏时闪一下
        dwmAttr(h, 3, 1);
    }

    /**
     * 按圆角矩形裁剪窗口形状，把最外圈 2 像素整圈切掉。
     *
     * <p>Windows 11 会给每个顶层窗口画一圈 1 像素亮边（这是合成器画的，
     * DWMWA_BORDER_COLOR 在部分版本上关不掉，最小也只能到 1px）。
     * 把窗口形状本身裁小 2px，这条边就落在窗口之外，悬浮球边上那两条「线」随之消失。</p>
     *
     * @param radius 圆角半径（真实像素）；传一个大于尺寸的数就是椭圆裁剪，给悬浮球用
     */
    public static void clipOverlay(long hwnd, int radius) {
        if (hwnd == 0L) {
            return;
        }
        try {
            WinDef.HWND h = new WinDef.HWND(Pointer.createConstant(hwnd));
            WinDef.RECT rc = new WinDef.RECT();
            if (!User32.INSTANCE.GetClientRect(h, rc)) {
                return;
            }
            int w = rc.right - rc.left;
            int hh = rc.bottom - rc.top;
            if (w < 10 || hh < 10) {
                return;
            }
            int r = Math.max(0, Math.min(radius, Math.min(w, hh)));
            WinDef.HRGN rgn = GdiApi.INSTANCE.CreateRoundRectRgn(2, 2, w - 1, hh - 1, r * 2, r * 2);
            if (rgn == null) {
                return;
            }
            // SetWindowRgn 成功后区域归系统所有，不能再自己 DeleteObject
            User32.INSTANCE.SetWindowRgn(h, rgn, true);
        } catch (Throwable t) {
            System.err.println("[JWH] 悬浮窗形状裁剪失败：" + t);
        }
    }

    private static void dwmAttr(Pointer hwnd, int attribute, int value) {        try {
            com.sun.jna.Memory mem = new com.sun.jna.Memory(4);
            mem.setInt(0, value);
            DwmApi.INSTANCE.DwmSetWindowAttribute(hwnd, attribute, mem, 4);
        } catch (Throwable ignored) {
            // 老系统没有这个属性就跳过，不影响功能
        }
    }

    public static WinDef.HWND hwndTopmost() {
        return new WinDef.HWND(Pointer.createConstant(-1));
    }

    // ---------------- 焦点 / 光标 ----------------

    public static long foreground() {
        try {
            WinDef.HWND h = User32.INSTANCE.GetForegroundWindow();
            return h == null ? 0L : Pointer.nativeValue(h.getPointer());
        } catch (Throwable t) {
            return 0L;
        }
    }

    /**
     * 窗口属于哪个进程；拿不到返回 0。
     *
     * <p>自动指令悬浮窗靠它判断「现在前台是不是游戏」——启动器自己的页面在前台时，
     * 悬浮球必须藏起来，不许盖到启动器界面上。</p>
     */
    public static int windowPid(long hwnd) {
        if (hwnd == 0L) {
            return 0;
        }
        try {
            WinDef.HWND h = new WinDef.HWND(Pointer.createConstant(hwnd));
            IntByReference p = new IntByReference();
            User32.INSTANCE.GetWindowThreadProcessId(h, p);
            return p.getValue();
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 切到目标窗口。
     *
     * <p>后台进程直接调 SetForegroundWindow 会被 Windows 拦掉（焦点不会变），
     * 所以先把当前前台窗口的输入队列和自己的线程挂上，切完再摘掉——
     * 这是让「点悬浮窗 → 按键进游戏」稳定成立的关键一步。</p>
     */
    public static void focus(long hwnd) {
        if (hwnd == 0L) {
            return;
        }
        try {
            WinDef.HWND h = new WinDef.HWND(Pointer.createConstant(hwnd));
            if (Api.INSTANCE.IsIconic(h)) {
                User32.INSTANCE.ShowWindow(h, SW_RESTORE);
            }
            WinDef.HWND fg = User32.INSTANCE.GetForegroundWindow();
            int ourThread = com.sun.jna.platform.win32.Kernel32.INSTANCE.GetCurrentThreadId();
            int fgThread = 0;
            if (fg != null) {
                fgThread = User32.INSTANCE.GetWindowThreadProcessId(fg, null);
            }
            boolean attached = false;
            if (fgThread != 0 && fgThread != ourThread) {
                attached = Api.INSTANCE.AttachThreadInput(ourThread, fgThread, true);
            }
            User32.INSTANCE.BringWindowToTop(h);            User32.INSTANCE.SetForegroundWindow(h);
            Api.INSTANCE.SetFocus(h);
            if (attached) {
                Api.INSTANCE.AttachThreadInput(ourThread, fgThread, false);
            }
        } catch (Throwable t) {
            System.err.println("[JWH] 切换游戏窗口焦点失败：" + t);
        }
    }

    /**
     * 光标是否在系统层面上可见。
     * 游戏里鼠标被锁住时鼠标指针是隐藏的；一旦打开背包/聊天/暂停菜单，指针就露出来。
     * 用它来判断「现在有没有界面盖在游戏上」。
     */
    public static boolean cursorVisible() {
        try {
            CursorInfo ci = new CursorInfo();
            ci.cbSize = ci.size();
            if (!Api.INSTANCE.GetCursorInfo(ci)) {
                return true;
            }
            return (ci.flags & CURSOR_SHOWING) != 0;
        } catch (Throwable t) {
            return true;
        }
    }

    // ---------------- 按键 ----------------

    public static void keyDown(int vk) {
        try {
            Api.INSTANCE.keybd_event((byte) vk, (byte) 0, 0, new BaseTSD.ULONG_PTR(0));
        } catch (Throwable ignored) {
        }
    }

    public static void keyUp(int vk) {
        try {
            Api.INSTANCE.keybd_event((byte) vk, (byte) 0, KEYEVENTF_KEYUP, new BaseTSD.ULONG_PTR(0));
        } catch (Throwable ignored) {
        }
    }

    public static void tap(int vk) {
        keyDown(vk);
        sleep(8);
        keyUp(vk);
    }

    /**
     * 「投递式」按键：直接把 WM_KEYDOWN / WM_KEYUP 消息塞进游戏窗口的消息队列。
     *
     * <p>比 keybd_event 稳得多——不要求游戏窗口当前是前台、不被输入法吃掉，
     * 游戏在后台也能收到，正好对上「后台执行」这个要求。</p>
     *
     * <p>关键点：lParam 里的扫描码必须填对。游戏（GLFW）是拿 lParam 的
     * bit16-23 当物理扫描码去反查按键的，扫描码填错就会被当成别的键
     * （比如全填同一个值，Esc/回车会被认成 A 键，什么都不会发生）。</p>
     */
    public static boolean postKey(long hwnd, int vk, boolean down) {
        if (hwnd == 0L) {
            return false;
        }
        try {
            WinDef.HWND h = new WinDef.HWND(Pointer.createConstant(hwnd));
            int scan = scancodeOf(vk);
            int lp = 1 | (scan << 16);
            if (!down) {
                lp |= 0xC0000000;
            }
            return Api.INSTANCE.PostMessageW(h, down ? WM_KEYDOWN : WM_KEYUP,
                    new WinDef.WPARAM(vk), new WinDef.LPARAM(lp));
        } catch (Throwable t) {
            return false;
        }
    }

    /** 投递一次完整的按下 + 抬起。 */
    public static boolean tapPost(long hwnd, int vk) {
        boolean a = postKey(hwnd, vk, true);
        sleep(8);
        boolean b = postKey(hwnd, vk, false);
        return a && b;
    }

    /** 常用键的硬件扫描码（Set 1 / make code）。 */
    public static int scancodeOf(int vk) {
        switch (vk) {
            case 0x1B: return 0x01; // Esc
            case 0x0D: return 0x1C; // Enter
            case 0x09: return 0x0F; // Tab
            case 0x20: return 0x39; // Space
            case 0x14: return 0x3A; // CapsLock
            case 0x10: return 0x2A; // Shift
            case 0x11: return 0x1D; // Ctrl
            case 0x12: return 0x38; // Alt
            case 0x25: return 0x4B; // ←
            case 0x26: return 0x48; // ↑
            case 0x27: return 0x4D; // →
            case 0x28: return 0x50; // ↓
            default: break;
        }
        if (vk >= 0x30 && vk <= 0x39) {          // 0-9
            return new int[] {0x0B, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A}[vk - 0x30];
        }
        if (vk >= 0x41 && vk <= 0x5A) {          // A-Z
            int[] row1 = {0x1E, 0x30, 0x2E, 0x20, 0x12, 0x21, 0x22, 0x23, 0x17, 0x24, 0x25, 0x26, 0x32};
            int[] row2 = {0x31, 0x18, 0x19, 0x10, 0x13, 0x1F, 0x14, 0x16, 0x2F, 0x11, 0x2D, 0x15, 0x2C};
            int i = vk - 0x41;
            return i < 13 ? row1[i] : row2[i - 13];
        }
        return 0;
    }

    // ---------------- 往游戏里送一条指令 ----------------

    /**
     * 后台把一条指令送进游戏：可选先 Esc 关掉挡着的界面 → T 开聊天框 →
     * 文字 + 回车。全部走消息投递，不经过输入法。
     *
     * <p>让玩家看不见聊天框的关键在时序：T 之后**先等聊天框真的被创建**
     * （原版按键生效会延到下一帧/下一 tick），一检测到就把整句文字和回车
     * 一次性塞进消息队列。这样「开聊天→输入→回车关闭」都发生在同一帧的
     * 消息处理里，聊天界面没有被画出来的机会。</p>
     *
     * @return 关键按键是否都投递成功
     */
    public static boolean sendCommand(long hwnd, String command) {
        if (hwnd == 0L || !isAlive(hwnd)) {
            return false;
        }
        String cmd = command.startsWith("/") ? command.substring(1) : command;
        String full = "/" + cmd;
        boolean front = foreground() == hwnd;
        // 界面（物品栏/背包/菜单）开着时 T 是打不开聊天框的，先 Esc 关掉。
        if (front && cursorVisible()) {
            tapPost(hwnd, VK_ESCAPE);
            // 等界面真的关掉、游戏把鼠标抓回去再按 T：大整合包一帧上百毫秒，
            // 固定等 110ms 会抢在关闭动画里按键，T 被界面吃掉。
            waitCursorVisible(false, 600);
        }
        boolean posted = postKey(hwnd, VK_T, true) & postKey(hwnd, VK_T, false);
        if (!posted) {
            // 退路：老的手动路径（要求窗口在前台）
            tap(VK_T);
            sleep(120);
            typeText(hwnd, full);
            tap(VK_RETURN);
            return true;
        }
        // 聊天框是「按键→下一帧才打开」的，所以先等它真的打开（最多 400ms），
        // 一打开就立刻把文字和回车一起塞进去：打开→输入→关闭压在最少帧里，
        // 玩家最多看到一两帧的残影，而不是盯着聊天框自己打一串字。
        if (front) {
            waitCursorVisible(true, 400);
        } else {
            sleep(150);
        }
        for (int i = 0; i < full.length(); i++) {
            postChar(hwnd, full.charAt(i));
        }
        postKey(hwnd, VK_RETURN, true);
        postKey(hwnd, VK_RETURN, false);
        // 兜底：万一游戏没吞掉这组按键、聊天框还赖在屏幕上，补一个 Esc 关掉。
        //
        // 这里必须「等鼠标被游戏收回去」再判断，不能像以前那样固定等 80ms：
        // 帧率一低，回车之后鼠标还没被抓回去，这一下 Esc 就会把暂停菜单顶开——
        // 玩家看到的就是「操作完了鼠标指针卡在屏幕正中间、视角也转不动」。
        if (front && !waitCursorVisible(false, 900)) {
            tapPost(hwnd, VK_ESCAPE);
        }
        return true;
    }

    /**
     * 等鼠标状态变成「游戏抓回去了（隐藏）」或「有界面挡着（显示）」。
     *
     * @return 是否等到了想要的状态；超时返回 false，调用方自己决定兜底
     */
    public static boolean waitCursorVisible(boolean visible, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            if (cursorVisible() == visible) {
                return true;
            }
            sleep(6);
        }
        return cursorVisible() == visible;
    }

    // ---------------- 文本投递 ----------------

    public static final int WM_CHAR = 0x0102;

    /**
     * 往窗口直接投递一个字符（WM_CHAR）。
     *
     * <p>比 Ctrl+V 稳：不依赖剪贴板、不依赖 Ctrl 组合键、也不受输入法影响，
     * 游戏窗口拿到消息就跟玩家自己敲了同一个字符一样。</p>
     */
    public static boolean postChar(long hwnd, char c) {
        try {
            WinDef.HWND h = new WinDef.HWND(Pointer.createConstant(hwnd));
            return Api.INSTANCE.PostMessageW(h, WM_CHAR, new WinDef.WPARAM(c), new WinDef.LPARAM(0));
        } catch (Throwable t) {
            return false;
        }
    }

    /** 逐字投递一段文本，每字之间留一点点间隔，避免消息队列被一次性灌满。 */
    public static void typeText(long hwnd, String text) {
        for (int i = 0; i < text.length(); i++) {
            postChar(hwnd, text.charAt(i));
            sleep(6);
        }
    }

    public static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
