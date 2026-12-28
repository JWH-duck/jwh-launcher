package com.jwh.launcher.plugin;

import javax.swing.JPanel;
import javax.swing.JWindow;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.AlphaComposite;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.geom.RoundRectangle2D;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 指令悬浮窗（启动器侧实现，不碰游戏文件、不依赖任何加载器）：
 *
 * 做法是启动器开一个「置顶 + 不抢焦点」的小窗口，贴在游戏窗口客户区的边缘。
 * 收起态是一颗悬浮球，展开态是深色指令面板。
 * 玩家点按钮时，启动器把按键和字符直接投递进游戏窗口（WM_KEYDOWN / WM_CHAR）：
 * 先投 T 等聊天框真的被创建，再在同一瞬间把文字和回车塞进去，让「开→输入→关」
 * 压在同一帧里完成，屏幕上不会停下任何聊天框。
 *
 * 已知限制（原版客户端绕不过）：
 * 1) 按键投递要求游戏窗口是前台窗口，所以点之前游戏必须在最前面；
 * 2) 系统窗口盖不住独占全屏，全屏请用窗口化 / 无边框；
 * 3) 原版只有聊天栏这一条输入通道，改时间/天气这类指令的反馈行仍会照常出现在聊天记录里。
 */
public final class AutoCommandOverlay {

    // ---------- 尺寸（设计像素；面板绘制时整体乘 PANEL_SCALE） ----------
    private static final int PANEL_W = 272;
    private static final int PANEL_H = 300;
    /** 面板放大倍数：字号、圆角、间距一起等比放大，避免在大窗口里显得太小。 */
    private static final float PANEL_SCALE = 1.6f;
    /** 收起态是一颗悬浮球（直径，真实像素）。 */
    private static final int TAB_W = 64;
    private static final int TAB_H = 64;
    private static final int EDGE = 8;
    private static final int PAD = 9;
    private static final int TITLE_H = 26;
    /** 面板圆角（设计像素）。 */
    private static final int PANEL_RADIUS = 6;
    private static final int CHIP_H = 17;
    /** 输入框高度（设计像素）。 */
    private static final int FH = 20;

    /** 面板实际窗口宽高（设计尺寸 × 放大倍数）。 */
    private int pw() {
        return Math.round(PANEL_W * panelScale);
    }

    private int ph() {
        return Math.round(panelH * panelScale);
    }

    /**
     * 面板字号能有多大：只看游戏窗口的宽度，保证面板左右不出窗口。
     * 高度不够时不再压缩字号（压到 0.5 倍就看不清了），改成把面板截短、内容用滚动条看。
     */
    private static float fitScale(int cw) {
        float byW = (cw - EDGE * 2f - 2f) / PANEL_W;
        float s = Math.min(PANEL_SCALE, byW);
        return Math.max(0.85f, s);
    }

    private static final String WINDOW_TITLE = "JWH-AutoCommand-Overlay";

    private static AutoCommandOverlay active;

    public static synchronized void attach(long gamePid) {
        attach(gamePid, 0, -1);
    }

    public static synchronized void attach(long gamePid, int dockSide, int dockPos) {
        attach(gamePid, dockSide, dockPos, null);
    }

    public static synchronized void attach(long gamePid, int dockSide, int dockPos, java.nio.file.Path gameDir) {
        detach();
        try {
            AutoCommandOverlay o = new AutoCommandOverlay(gamePid);
            o.dockSide = Math.max(0, Math.min(3, dockSide));
            o.dockPos = dockPos;
            o.roster = new PlayerRoster(gameDir);
            o.start();
            active = o;
        } catch (Throwable t) {
            System.err.println("[JWH] 自动指令悬浮窗启动失败：" + t);
        }
    }

    /** 停靠位置变化时的回调（由插件层写回配置）。 */
    static volatile java.util.function.BiConsumer<Integer, Integer> dockSaver;

    /**
     * 房间成员名单来源（联机大厅的房间后台）。
     *
     * <p>房客端的客户端不会为「已经在线的人」打进服日志，只靠日志这一栏是空的；
     * 房主本来就正常，并进来只是去重。不在房间里时这个来源返回空表，行为跟以前一样。</p>
     */
    static volatile java.util.function.Supplier<java.util.List<String>> memberSource;
    /** 自己的游戏名（传送候选里剔掉，点了等于原地传送）。 */
    static volatile String selfName = "";

    /** 上次从房间名单补名字的时间（不用每帧都问）。 */
    private long lastMemberPull;

    public static synchronized void detach() {
        if (active != null) {
            active.stop();
            active = null;
        }
    }

    public static synchronized boolean isRunning() {
        return active != null;
    }

    /** 启动器读到游戏 stdout 的一行时调用：把这行交给当前这一局的玩家名单。 */
    static void feedGameLine(long gamePid, String line) {
        AutoCommandOverlay o = active;
        if (o == null || o.gamePid != gamePid || o.roster == null) {
            return;
        }
        o.roster.acceptLine(line);
    }

    /** 自测用：直接走一遍「把指令敲进游戏」的流程，不经过界面点击。 */
    static void probeSend(String command) {
        AutoCommandOverlay o = active;
        if (o != null) {
            o.send(command);
        }
    }

    /** 自测用：等价于点了一下面板里的某个按钮。 */
    static void probeClick(String id) {
        AutoCommandOverlay o = active;
        if (o != null) {
            o.testClick(id);
        }
    }

    /** 自测用：展开面板看渲染效果。 */
    static void probeExpand() {
        AutoCommandOverlay o = active;
        if (o != null) {
            o.testExpand(true);
        }
    }

    /** 自测用：忽略「游戏在前台」的判定，固定把悬浮窗摆出来（截图核对用）。 */
    static void probeForceShow() {
        AutoCommandOverlay o = active;
        if (o != null) {
            o.forceShow = true;
            o.layoutWindow();
        }
    }

    /** 自测用：打印当前窗口实际落位与期望落位，核对有没有探出游戏窗口。 */
    static String probeGeom() {
        AutoCommandOverlay o = active;
        if (o == null) {
            return "no-overlay";
        }
        int[] cr = o.clientRectLogical();
        if (cr == null) {
            return "no-client";
        }
        java.awt.Rectangle b = o.window.getBounds();
        int w = o.winW();
        int h = o.winH();
        int[] real = Win32.windowRect(o.overlayHwnd);
        int[] phys = Win32.clientRectOnScreen(o.gameHwnd);
        boolean insidePhys = false;
        if (real != null && phys != null) {
            insidePhys = real[0] >= phys[0] - 1 && real[1] >= phys[1] - 1
                    && real[0] + real[2] <= phys[0] + phys[2] + 1
                    && real[1] + real[3] <= phys[1] + phys[3] + 1;
        }
        return "expanded=" + o.expanded + " scale=" + o.panelScale + " logicalClient=" + cr[0] + "," + cr[1] + " " + cr[2] + "x" + cr[3]
                + " target=" + o.logicalX + "," + o.logicalY
                + " bounds=" + b.x + "," + b.y + " " + b.width + "x" + b.height
                + " want=" + w + "x" + h
                + " insideX=" + (b.x >= cr[0] && b.x + b.width <= cr[0] + cr[2])
                + " insideY=" + (b.y >= cr[1] && b.y + b.height <= cr[1] + cr[3])
                + " nativeRect=" + (real == null ? "null" : real[0] + "," + real[1] + " " + real[2] + "x" + real[3])
                + " physClient=" + (phys == null ? "null" : phys[0] + "," + phys[1] + " " + phys[2] + "x" + phys[3])
                + " insidePhys=" + insidePhys;
    }

    /** 自测用：等价于点进某个输入框并把文字敲进去（不经过系统键盘）。 */
    static void probeType(String id, String text) {
        AutoCommandOverlay o = active;
        if (o != null) {
            o.testType(id, text);
        }
    }

    /** 自测用：点进输入框但不输入，用来看编辑态的样子。 */
    static void probeFocus(String id) {
        AutoCommandOverlay o = active;
        if (o != null) {
            o.testFocus(id);
        }
    }

    /** 自测用：钉住面板，不让它因为鼠标离开而自动收起。 */
    static void probePin() {
        AutoCommandOverlay o = active;
        if (o != null) {
            o.pinned = true;
            o.leaveSince = -1;
        }
    }

    // ---------- 状态 ----------
    private final long gamePid;
    private long gameHwnd;
    private long overlayHwnd;

    private final JWindow window;
    private final Canvas canvas;

    private boolean expanded;
    /** 自测专用：忽略前台判定强行显示（正常运行时永远 false）。 */
    private boolean forceShow;
    /** 悬浮窗目标位置（逻辑像素）——这是唯一真源，AWT 自己的位置不可信（小数缩放会摆偏）。 */
    private int logicalX;
    private int logicalY;
    /** 拖动时鼠标在窗口内的物理像素偏移（配合原生 SetWindowPos 拖动）。 */
    private int dragOffPhysX;
    private int dragOffPhysY;
    private int dockSide;
    private int dockPos = -1;
    /** 当前放大倍数：窗口够大时是 PANEL_SCALE，窗口变窄会自动缩下来保证左右不溢出。 */
    private float panelScale = PANEL_SCALE;
    /** 面板实际设计高度：窗口矮的时候截短（内容靠滚动），字号不变。 */
    private int panelH = PANEL_H;
    private int scroll;
    private int contentH;
    private int viewH;
    private int viewTop;

    private boolean dragging;
    private boolean pendingDrag;
    private int pressX;
    private int pressY;
    private int dragOffX;
    private int dragOffY;

    private int mx = -1000;
    private int my = -1000;

    private long leaveSince = -1;
    private String flash;
    private long flashUntil;

    /** 面板里可以直接改的输入框：好友名、坐标 x/y/z、自定义时间、自定义速率。 */
    private final Map<String, String> vals = new LinkedHashMap<>();
    /** 玩家名单（从游戏日志里读），点名字就等于选目标，不用手打 ID。 */
    private PlayerRoster roster;
    /** 正在编辑的输入框 id（null = 没在输入）。 */
    private String editId;
    private final StringBuilder editBuf = new StringBuilder();
    /** 编辑状态开始的时间，超时自动收掉，避免钩子挂太久。 */
    private long editSince;
    /** 自测时把面板钉住（不自动收起），正常使用恒为 false。 */
    private boolean pinned;
    /** 游戏掉出前台的起始时间（用于过滤窗口切换瞬间的抖动）。 */
    private long fgLostSince = -1;

    /**
     * 需要点两次才执行的操作（目前只有「清除掉落物」）。
     * 清掉落物是不可逆的，误触一次背包前的箱子掉落就全没了，所以先武装、再执行。
     */
    private static final long CONFIRM_MS = 3000;
    private String confirmId;
    private long confirmAt;

    private final List<Hit> hits = new ArrayList<>();
    private final Timer ticker;

    private double scale = 1.0;

    private AutoCommandOverlay(long gamePid) {
        this.gamePid = gamePid;
        this.window = new JWindow();
        this.canvas = new Canvas();
        this.ticker = new Timer(80, e -> tick());
        vals.put("name", "");
        vals.put("x", "");
        vals.put("y", "");
        vals.put("z", "");
        vals.put("time", "");
        vals.put("rate", "");

        window.setType(java.awt.Window.Type.UTILITY);
        window.setAlwaysOnTop(true);
        window.setAutoRequestFocus(false);
        window.setFocusableWindowState(false);
        window.setBackground(new Color(0, 0, 0, 0));
        window.setContentPane(canvas);
        canvas.setOpaque(false);

        canvas.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                onPress(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                onRelease(e);
            }

            @Override
            public void mouseEntered(MouseEvent e) {
                leaveSince = -1;
            }

            @Override
            public void mouseExited(MouseEvent e) {
                if (expanded && !dragging) {
                    leaveSince = System.currentTimeMillis();
                }
            }
        });
        canvas.addMouseMotionListener(new MouseAdapter() {
            @Override
            public void mouseMoved(MouseEvent e) {
                mx = dx(e.getX());
                my = dx(e.getY());
                canvas.repaint();
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                onDrag(e);
            }
        });
        canvas.addMouseWheelListener(this::onWheel);
    }

    private void start() {
        gameHwnd = Win32.findMainWindow(gamePid);
        if (gameHwnd == 0L) {
            System.err.println("[JWH] 自动指令：还没找到游戏窗口，稍后自动重试");
        }
        computeScale();
        layoutWindow();
        window.setVisible(true);
        try {
            overlayHwnd = com.sun.jna.Pointer.nativeValue(com.sun.jna.Native.getWindowPointer(window));
        } catch (Throwable t) {
            overlayHwnd = Win32.findByTitle(WINDOW_TITLE);
        }
        if (overlayHwnd != 0L) {
            Win32.makeOverlay(overlayHwnd);
            Win32.clipOverlay(overlayHwnd, cornerRadius());
        }
        if (roster != null) {
            roster.start();
        }
        ticker.start();
        tick();
    }

    private void stop() {
        endEdit(false);
        cancelCapture();
        if (roster != null) {
            roster.stop();
            roster = null;
        }
        ticker.stop();
        window.setVisible(false);
        window.dispose();
    }

    private void computeScale() {
        try {
            GraphicsDevice gd = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice();
            GraphicsConfiguration gc = gd.getDefaultConfiguration();
            scale = gc.getDefaultTransform().getScaleX();
            if (scale <= 0.1) {
                scale = 1.0;
            }
        } catch (Throwable t) {
            scale = 1.0;
        }
    }

    // ---------- 跟随游戏窗口 ----------

    private int[] clientRectLogical() {
        int[] cr = Win32.clientRectOnScreen(gameHwnd);
        if (cr == null) {
            return null;
        }
        return new int[] {
            (int) Math.round(cr[0] / scale),
            (int) Math.round(cr[1] / scale),
            (int) Math.round(cr[2] / scale),
            (int) Math.round(cr[3] / scale)
        };
    }

    /**
     * 前台窗口是不是游戏（或我们自己的悬浮窗）。
     *
     * <p>判 pid 而不是判标题：启动器窗口标题里也带 Minecraft，靠标题会误判。
     * 前台取不到（极少数瞬间）时按「在游戏里」处理，别闪一下把球藏了。</p>
     */
    private boolean gameInFront() {
        long fg = Win32.foreground();
        if (fg == 0L) {
            return true;
        }
        if (fg == overlayHwnd || fg == gameHwnd) {
            return true;
        }
        int fgPid = Win32.windowPid(fg);
        return fgPid != 0 && fgPid == (int) gamePid;
    }

    /** 裁外圈时要留的圆角半径（物理像素）：面板跟着缩放走，球态是整个椭圆。 */
    private int cornerRadius() {
        return expanded ? Math.max(6, Math.round(PANEL_RADIUS * panelScale) + 2) : 999;
    }

    private int winW() {
        return expanded ? pw() : TAB_W;
    }

    private int winH() {
        return expanded ? ph() : TAB_H;
    }

    private void layoutWindow() {
        if (gameHwnd == 0L) {
            gameHwnd = Win32.findMainWindow(gamePid);
        }
        if (gameHwnd == 0L || !Win32.isAlive(gameHwnd) || Win32.isMinimized(gameHwnd)) {
            if (window.isVisible()) {
                window.setVisible(false);
            }
            return;
        }
        // 只有游戏自己在最前面才显示悬浮球：切到启动器 / 别的程序立刻藏起来，
        // 否则球会浮在启动器界面上（玩家看到的应该是「进了游戏才有球」）。
        if (!forceShow && !gameInFront()) {
            if (window.isVisible()) {
                window.setVisible(false);
            }
            return;
        }
        if (!window.isVisible()) {
            window.setVisible(true);
            // 重新显示时系统可能给窗口套回普通样式：再抹一次，保证点它不抢游戏激活
            restyleOverlay();
        }
        if (dragging) {
            return;
        }
        int[] cr = clientRectLogical();
        if (cr == null) {
            return;
        }
        int cx = cr[0];
        int cy = cr[1];
        int cw = cr[2];
        int ch = cr[3];
        // 面板尺寸跟着游戏窗口走：小窗口时不许探出游戏窗口外面
        if (expanded) {
            float fit = fitScale(cw);
            boolean changed = false;
            if (Math.abs(fit - panelScale) > 0.001f) {
                panelScale = fit;
                changed = true;
            }
            // 高度不够就把面板截短：字号保持不变，多出来的内容交给滚动条
            int avail = Math.round((ch - EDGE * 2f - 2f) / panelScale);
            int hNew = Math.min(PANEL_H, Math.max(70, avail));
            if (hNew != panelH) {
                panelH = hNew;
                changed = true;
            }
            if (changed) {
                repaintAll();
            }
        }
        int w = winW();
        int h = winH();
        int x;
        int y;
        switch (dockSide) {
            case 0 -> {
                x = cx + EDGE;
                y = dockPos < 0 ? cy + ch - h - EDGE : cy + dockPos;
            }
            case 1 -> {
                x = cx + cw - w - EDGE;
                y = dockPos < 0 ? cy + ch - h - EDGE : cy + dockPos;
            }
            case 2 -> {
                x = cx + (dockPos < 0 ? EDGE : dockPos);
                y = cy + EDGE;
            }
            default -> {
                x = cx + (dockPos < 0 ? EDGE : dockPos);
                y = cy + ch - h - EDGE;
            }
        }
        x = Math.max(cx + 2, Math.min(x, cx + cw - w - 2));
        y = Math.max(cy + 2, Math.min(y, cy + ch - h - 2));
        if (window.getWidth() != w || window.getHeight() != h) {
            window.setSize(w, h);
            canvas.setSize(w, h);
        }
        logicalX = x;
        logicalY = y;
        pinNative();
    }

    /**
     * 把窗口按「物理像素」钉到目标逻辑坐标该在的位置。
     *
     * <p>实测（副屏原点为负 + 109% 小数缩放）AWT 会把窗口整体摆偏上百像素，
     * 悬浮球/面板因此跑到游戏窗口外面去，而且 setBounds 之后 AWT 还会按错误映射把模型位置改回来。
     * 所以这里不再依赖 AWT 的位置：位置只认 {@link #logicalX}/{@link #logicalY}，
     * 用 SetWindowPos 按物理像素钉；摆得正的时候什么都不做，100% 缩放的单屏不受影响。</p>
     */
    private void pinNative() {
        if (overlayHwnd == 0L) {
            return;
        }
        int[] real = Win32.windowRect(overlayHwnd);
        if (real == null) {
            return;
        }
        double s = scale <= 0.0 ? 1.0 : scale;
        int wantX = (int) Math.round(logicalX * s);
        int wantY = (int) Math.round(logicalY * s);
        int wantW = (int) Math.round(window.getWidth() * s);
        int wantH = (int) Math.round(window.getHeight() * s);
        if (Math.abs(real[0] - wantX) <= 1 && Math.abs(real[1] - wantY) <= 1
                && Math.abs(real[2] - wantW) <= 1 && Math.abs(real[3] - wantH) <= 1) {
            return;
        }
        Win32.setWindowRect(overlayHwnd, wantX, wantY, wantW, wantH);
    }

    private void tick() {
        if (gameHwnd == 0L) {
            gameHwnd = Win32.findMainWindow(gamePid);
        }
        if (gameHwnd != 0L && !Win32.isAlive(gameHwnd)) {
            gameHwnd = 0L;
        }
        layoutWindow();
        // 房客端补玩家名：房间后台知道这一屋子都有谁，日志里没有已在线玩家的进服行
        if (roster != null) {
            long nowMs = System.currentTimeMillis();
            if (selfName != null && !selfName.isBlank()) roster.setSelf(selfName);
            if (nowMs - lastMemberPull > 2000L) {
                lastMemberPull = nowMs;
                java.util.function.Supplier<java.util.List<String>> src = memberSource;
                if (src != null) {
                    try {
                        // 整体替换房间名单：退房的人必须从传送列表里消失，
                        // 只并进不剔除的话，列表里会永远挂着早就不在房的人。
                        roster.setRoomMembers(src.get());
                    } catch (Throwable ignored) {
                        // 房间后台连不上就继续用日志里的名字
                    }
                }
            }
        }
        if (editId != null) {
            // 输入期间游戏必须还在前台，否则键会被我们吞掉、玩家在别的窗口就打不了字。
            // 只认「持续」离开前台：窗口切换的瞬间闪一下不该把正在敲的内容清掉。
            long fg = Win32.foreground();
            if (fg != 0L && gameHwnd != 0L && fg != gameHwnd && fg != overlayHwnd) {
                if (fgLostSince < 0) {
                    fgLostSince = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - fgLostSince > 300) {
                    System.err.println("[JWH] 自动指令：游戏不在前台，结束输入");
                    endEdit(false);
                }
            } else {
                fgLostSince = -1;
            }
            if (editId != null && System.currentTimeMillis() - editSince > 120000L) {
                endEdit(false);
            } else {
                canvas.repaint();
            }
        }
        if (expanded && !dragging && editId == null && !pinned && leaveSince > 0
                && System.currentTimeMillis() - leaveSince > 420) {
            PointerInfo pi = MouseInfo.getPointerInfo();
            if (pi != null) {
                Point p = pi.getLocation();
                java.awt.Rectangle b = window.getBounds();
                if (!b.contains(p)) {
                    collapse();
                }
            }
            leaveSince = -1;
        }
        if (flash != null && System.currentTimeMillis() > flashUntil) {
            flash = null;
            canvas.repaint();
        } else if (flash != null) {
            canvas.repaint();
        }
    }

    private void collapse() {
        endEdit(false);
        expanded = false;
        scroll = 0;
        resize(TAB_W, TAB_H);
        layoutWindow();
        repaintAll();
    }

    private void expand() {
        expanded = true;
        leaveSince = -1;
        // 先按游戏窗口算好这次的缩放比，再决定窗口开多大，免得先按 1.6 倍撑开又溢出
        layoutWindow();
        resize(pw(), ph());
        layoutWindow();
        repaintAll();
    }

    /** 改窗口尺寸：立刻同步内容面板尺寸并整块重绘，避免 GL 窗口上留下未重绘的透明残片。 */
    private void resize(int w, int h) {
        window.setSize(w, h);
        canvas.setSize(w, h);
        window.validate();
        // 缩放后系统会给窗口重新套上 1 像素边框，这里再抹一次（否则球边上会冒细线）
        restyleOverlay();
    }

    /** 去边框 + 圆角裁切 + WS_EX_NOACTIVATE（点了不夺走游戏的激活，鼠标不会被顶到屏幕中间）。 */
    private void restyleOverlay() {
        if (overlayHwnd == 0L) {
            return;
        }
        try {
            Win32.makeOverlay(overlayHwnd);
            Win32.clipOverlay(overlayHwnd, cornerRadius());
        } catch (Throwable ignored) {
            // 窗口还没建好/正在销毁：下一帧再来
        }
        pinNative();
    }

    private void repaintAll() {
        canvas.repaint();
        SwingUtilities.invokeLater(() -> {
            canvas.revalidate();
            canvas.repaint(0, 0, canvas.getWidth(), canvas.getHeight());
        });
    }

    // ---------- 鼠标 ----------

    /** 窗口像素 → 面板设计像素（收起的悬浮球是 1:1）。 */
    private int dx(int px) {
        return expanded ? Math.round(px / panelScale) : px;
    }

    private void onPress(MouseEvent e) {
        if (e.getButton() != MouseEvent.BUTTON1) {
            return;
        }
        int px = e.getX();
        int py = e.getY();
        mx = dx(px);
        my = dx(py);
        if (!expanded) {
            // 悬浮球：按住拖动可以换位置，原地松开才算「点开面板」
            pendingDrag = true;
            pressX = px;
            pressY = py;
            dragOffX = px;
            dragOffY = py;
            return;
        }
        for (int i = hits.size() - 1; i >= 0; i--) {
            Hit h = hits.get(i);
            if (h.contains(mx, my)) {
                // 点到别的地方：先把正在输入的内容存下来，再执行这一下
                if (editId != null && !("field." + editId).equals(h.id)) {
                    endEdit(true);
                }
                click(h.id);
                return;
            }
        }
        if (editId != null) {
            endEdit(true);
        }
        if (my <= TITLE_H) {
            dragging = true;
            dragOffX = px;
            dragOffY = py;
        }
    }

    private void onDrag(MouseEvent e) {
        if (pendingDrag && !dragging) {
            if (Math.abs(e.getX() - pressX) + Math.abs(e.getY() - pressY) > 3) {
                dragging = true;
                int[] cur0 = Win32.cursorPos();
                int[] real0 = Win32.windowRect(overlayHwnd);
                if (cur0 != null && real0 != null) {
                    dragOffPhysX = cur0[0] - real0[0];
                    dragOffPhysY = cur0[1] - real0[1];
                } else {
                    dragOffPhysX = Math.round(e.getX() * (float) scale);
                    dragOffPhysY = Math.round(e.getY() * (float) scale);
                }
            }
        }
        if (!dragging) {
            return;
        }
        // 位置只按物理像素算：AWT 在小数缩放下会把窗口摆偏，跟着它有偏移感
        int[] cur = Win32.cursorPos();
        if (cur == null) {
            return;
        }
        double s = scale <= 0.0 ? 1.0 : scale;
        logicalX = (int) Math.round((cur[0] - dragOffPhysX) / s);
        logicalY = (int) Math.round((cur[1] - dragOffPhysY) / s);
        pinNative();
        canvas.repaint();
    }

    private void onRelease(MouseEvent e) {
        if (pendingDrag && !dragging) {
            pendingDrag = false;
            if (!expanded) {
                expand();
            }
            return;
        }
        pendingDrag = false;
        if (!dragging) {
            return;
        }
        dragging = false;
        int[] cr = clientRectLogical();
        if (cr == null) {
            return;
        }
        java.awt.Rectangle b = window.getBounds();
        int[] real = Win32.windowRect(overlayHwnd);
        if (real != null) {
            double s = scale <= 0.0 ? 1.0 : scale;
            b = new java.awt.Rectangle((int) Math.round(real[0] / s), (int) Math.round(real[1] / s),
                    (int) Math.round(real[2] / s), (int) Math.round(real[3] / s));
        }
        int left = b.x - cr[0];
        int right = (cr[0] + cr[2]) - (b.x + b.width);
        int top = b.y - cr[1];
        int bottom = (cr[1] + cr[3]) - (b.y + b.height);
        int min = Math.min(Math.min(left, right), Math.min(top, bottom));
        int w = winW();
        int h = winH();
        if (min == left) {
            dockSide = 0;
            dockPos = b.y - cr[1];
        } else if (min == right) {
            dockSide = 1;
            dockPos = b.y - cr[1];
        } else if (min == top) {
            dockSide = 2;
            dockPos = b.x - cr[0];
        } else {
            dockSide = 3;
            dockPos = b.x - cr[0];
        }
        dockPos = Math.max(2, dockPos);
        layoutWindow();
        canvas.repaint();
        java.util.function.BiConsumer<Integer, Integer> saver = dockSaver;
        if (saver != null) {
            saver.accept(dockSide, dockPos);
        }
    }

    private void onWheel(MouseWheelEvent e) {
        if (!expanded) {
            return;
        }
        int max = Math.max(0, contentH - viewH);
        scroll = Math.max(0, Math.min(max, scroll + (int) Math.round(e.getPreciseWheelRotation() * 20)));
        canvas.repaint();
    }

    // ---------- 点击 ----------

    /** 开发自测用：等价于点了一下对应的按钮（跳过鼠标命中判定）。 */
    void testClick(String id) {
        click(id);
    }

    /** 开发自测用：展开 / 收起面板，方便截图核对。 */
    void testExpand(boolean on) {
        if (on) {
            expand();
        } else {
            collapse();
        }
    }

    /** 开发自测用：把文字直接塞进某个输入框（跳过系统键盘）。 */
    void testType(String id, String text) {
        beginEdit(id);
        for (int i = 0; i < text.length(); i++) {
            onChar(text.charAt(i));
        }
        endEdit(true);
    }

    /** 开发自测用：进入编辑态但不输入，截图看光标和边框。 */
    void testFocus(String id) {
        beginEdit(id);
        canvas.repaint();
    }

    private void click(String id) {
        if (id.startsWith("field.")) {
            beginEdit(id.substring(6));
            return;
        }
        if (id.startsWith("pick:")) {
            String nm = id.substring(5);
            vals.put("name", nm);
            warn("目标玩家：" + nm);
            canvas.repaint();
            return;
        }
        switch (id) {
            case "close" -> collapse();
            case "tp.to" -> {
                String n = name();
                if (n == null) {
                    return;
                }
                send("tp @s " + n);
            }
            case "tp.here" -> {
                String n = name();
                if (n == null) {
                    return;
                }
                send("tp " + n + " ~ ~ ~");
            }
            case "tp.all" -> send("tp @a ~ ~ ~");
            case "tp.coord" -> {
                String cx = coord("x");
                String cy = coord("y");
                String cz = coord("z");
                if (cx == null || cy == null || cz == null) {
                    return;
                }
                send("tp @s " + cx + " " + cy + " " + cz);
            }
            case "time.day" -> send("time set day");
            case "time.noon" -> send("time set noon");
            case "time.night" -> send("time set night");
            case "time.midnight" -> send("time set midnight");
            case "time.apply" -> {
                String v = intIn("time", 0, 24000, "时间要填 0–24000 的整数");
                if (v == null) {
                    return;
                }
                send("time set " + v);
            }
            case "weather.clear" -> send("weather clear");
            case "weather.rain" -> send("weather rain");
            case "weather.thunder" -> send("weather thunder");
            case "tick.20" -> send("tick rate 20");
            case "tick.40" -> send("tick rate 40");
            case "tick.60" -> send("tick rate 60");
            case "tick.120" -> send("tick rate 120");
            case "tick.apply" -> {
                String v = intIn("rate", 1, 10000, "速率要填 1–10000 的整数");
                if (v == null) {
                    return;
                }
                send("tick rate " + v);
            }
            case "keep.on" -> send("gamerule keepInventory true");
            case "keep.off" -> send("gamerule keepInventory false");
            case "spawn.self" -> send("spawnpoint @s");
            case "spawn.all" -> send("execute as @a at @s run spawnpoint @s ~ ~ ~");
            // 永久固定当前时间：关掉昼夜循环，时间就停在这一刻；存档里持久，重进游戏仍然固定
            case "time.freeze" -> send("gamerule doDaylightCycle false");
            case "time.unfreeze" -> send("gamerule doDaylightCycle true");
            case "drop.clear" -> {
                if (confirmNow("drop.clear")) {
                    confirmId = null;
                    send("kill @e[type=item]");
                } else {
                    confirmId = "drop.clear";
                    confirmAt = System.currentTimeMillis();
                    warn("再点一次「清除掉落物」确认");
                }
            }
            default -> {
            }
        }
    }

    /** 这个操作是不是正处在「已武装、等第二次点击」的窗口里。 */
    private boolean confirmNow(String id) {
        return id.equals(confirmId) && System.currentTimeMillis() - confirmAt <= CONFIRM_MS;
    }

    /** 面板角标只显示主次版本，如 1.1.0 → v1.1，避免小面板里挤一长串。 */
    private static String shortVersion() {
        String v = AutoCommandPlugin.VERSION;
        int i = v.indexOf('.');
        int j = i < 0 ? -1 : v.indexOf('.', i + 1);
        return j > 0 ? v.substring(0, j) : v;
    }

    // ---------- 输入框 ----------

    /** 进入编辑：挂上键盘钩子，把玩家敲的键收进面板。 */
    private void beginEdit(String id) {
        if (id.equals(editId)) {
            return;
        }
        if (editId != null) {
            endEdit(true);
        }
        cancelCapture();
        String cur = vals.getOrDefault(id, "");
        // 「~」这类默认值直接清掉，玩家一按就是新内容
        if ("~".equals(cur)) {
            cur = "";
        }
        editId = id;
        editBuf.setLength(0);
        editBuf.append(cur);
        editSince = System.currentTimeMillis();
        boolean ok = KeyCapture.start(new KeyCapture.Listener() {
            @Override
            public void typed(char c) {
                onChar(c);
            }

            @Override
            public void backspace() {
                if (editBuf.length() > 0) {
                    editBuf.setLength(editBuf.length() - 1);
                    canvas.repaint();
                }
            }

            @Override
            public void commit() {
                endEdit(true);
            }

            @Override
            public void cancel() {
                endEdit(false);
            }
        });
        if (!ok) {
            // 钩子装不上：退化成「用剪贴板」的老办法不合适，直接提示玩家
            editId = null;
            warn("键盘接管失败，请关掉面板重开一次");
            return;
        }
        canvas.repaint();
    }

    private void cancelCapture() {
        KeyCapture.stop();
    }

    private void endEdit(boolean save) {
        String id = editId;
        if (id == null) {
            cancelCapture();
            return;
        }
        if (save) {
            vals.put(id, limit(id, editBuf.toString()));
        }
        editId = null;
        editBuf.setLength(0);
        cancelCapture();
        canvas.repaint();
    }

    private void onChar(char c) {
        String id = editId;
        if (id == null) {
            return;
        }
        if (!accept(id, c)) {
            return;
        }
        if (editBuf.length() >= maxLen(id)) {
            return;
        }
        editBuf.append(c);
        canvas.repaint();
    }

    /** 每个输入框允许哪些字符。 */
    private static boolean accept(String id, char c) {
        if ("name".equals(id)) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
        }
        if ("x".equals(id) || "y".equals(id) || "z".equals(id)) {
            return (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '~';
        }
        return c >= '0' && c <= '9';
    }

    private static int maxLen(String id) {
        return switch (id) {
            case "name" -> 16;
            case "x", "y", "z" -> 12;
            default -> 5;
        };
    }

    private static String limit(String id, String s) {
        String v = s.trim();
        return v.length() > maxLen(id) ? v.substring(0, maxLen(id)) : v;
    }

    /** 好友名（空 → 提示并把光标放进名字框）。 */
    private String name() {
        String n = vals.getOrDefault("name", "").trim();
        if (n.isEmpty()) {
            warn("先在最上面的输入框里填好友的游戏名");
            beginEdit("name");
            return null;
        }
        return n;
    }

    /** 坐标：允许 ~、~3、12.5、-7 这些写法；留空按 ~ 处理。 */
    private String coord(String id) {
        String v = vals.getOrDefault(id, "").trim();
        if (v.isEmpty() || v.equals("~")) {
            return "~";
        }
        if (!v.matches("~?[-+]?\\d+(\\.\\d+)?")) {
            warn("坐标格式不对：可以填 12.5、-7、~ 或 ~3");
            beginEdit(id);
            return null;
        }
        return v;
    }

    private String intIn(String id, int min, int max, String msg) {
        String v = vals.getOrDefault(id, "").trim();
        try {
            int n = Integer.parseInt(v);
            if (n < min || n > max) {
                warn(msg);
                beginEdit(id);
                return null;
            }
            return Integer.toString(n);
        } catch (NumberFormatException e) {
            warn(msg);
            beginEdit(id);
            return null;
        }
    }

    /**
     * 把指令送进游戏：关掉挡着的界面 → 开聊天 → 逐字投递 → 回车。
     *
     * <p>按键和字符全部走「投递消息」（WM_KEYDOWN/WM_CHAR），不依赖游戏在前台、
     * 不经过输入法，所以能后台执行、原版客户端一样收得到。</p>
     */
    private void send(String command) {
        final String cmd = command.startsWith("/") ? command.substring(1) : command;
        new Thread(() -> {
            try {
                if (gameHwnd == 0L || !Win32.isAlive(gameHwnd)) {
                    warn("没找到游戏窗口");
                    return;
                }
                // 投递式按键不要求前台。这里绝不去「切前台」：
                // 抢一次前台会让游戏丢掉鼠标抓取，玩家看到的就是指针卡在屏幕正中、视角转不动。
                if (!Win32.sendCommand(gameHwnd, cmd)) {
                    warn("这条指令没送进游戏，切回游戏窗口再点一次");
                    return;
                }
                flash = "已执行 /" + cmd;
                flashUntil = System.currentTimeMillis() + 2600;
                SwingUtilities.invokeLater(canvas::repaint);
            } catch (Throwable t) {
                System.err.println("[JWH] 自动指令发送失败：" + t);
                warn("发送失败：" + t.getMessage());
            }
        }, "jwh-autocmd-send").start();
    }

    private void warn(String msg) {
        flash = msg;
        flashUntil = System.currentTimeMillis() + 4200;
        canvas.repaint();
    }

    // ---------- 绘制 ----------

    private static final Color C_BG = new Color(20, 16, 32, 232);
    private static final Color C_BORDER = new Color(169, 139, 255, 150);
    private static final Color C_ACCENT = new Color(183, 156, 255);
    private static final Color C_TEXT = new Color(237, 232, 250);
    private static final Color C_DIM = new Color(156, 147, 184);
    private static final Color C_CHIP = new Color(36, 28, 58);
    private static final Color C_CHIP_HI = new Color(51, 40, 79);
    private static final Color C_WARN = new Color(255, 184, 107);
    private static final Color C_PRIMARY = new Color(46, 36, 80);

    // ---------- 悬浮球图标 ----------

    /** 收起态悬浮球用的图标（src/main/resources/ball.png，透明圆形 PNG）。 */
    private static Image ballIcon;
    private static boolean ballIconLoaded;

    /** 读一次就缓存；读不到（资源缺失）返回 null，由绘制端退回手绘球。 */
    private static synchronized Image ballIcon() {
        if (!ballIconLoaded) {
            ballIconLoaded = true;
            try (java.io.InputStream in = AutoCommandOverlay.class.getResourceAsStream("/ball.png")) {
                if (in != null) {
                    ballIcon = javax.imageio.ImageIO.read(in);
                }
            } catch (Throwable t) {
                System.err.println("[JWH] 悬浮球图标读取失败：" + t);
            }
        }
        return ballIcon;
    }

    private final class Canvas extends JPanel {
        private Font base = new Font("Microsoft YaHei UI", Font.PLAIN, 12);
        private Font small = new Font("Microsoft YaHei UI", Font.PLAIN, 11);

        @Override
        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            if (base.getFamily().equalsIgnoreCase("Microsoft YaHei UI")) {
                base = new Font("Microsoft YaHei UI", Font.PLAIN, 12);
            }
            hits.clear();
            if (expanded) {
                // 面板按设计尺寸绘制，再整体放大；字号、圆角跟着一起变大
                g.scale(panelScale, panelScale);
                paintPanel(g);
            } else {
                paintTab(g);
            }
            g.dispose();
        }

        private void paintTab(Graphics2D g) {
            int d = TAB_W;
            int cx = d / 2;
            int cy = d / 2;
            // 图标是满幅圆形：内缩 4px，外面留一圈发光，贴到游戏画面上才看得清
            int r = d / 2 - 4;
            boolean hover = mx >= 0 && my >= 0 && mx <= d && my <= d;

            // 外发光圈：让球在花花绿绿的游戏画面上也能一眼看到（跟着图标用蓝色）
            g.setPaint(new java.awt.RadialGradientPaint(new java.awt.geom.Point2D.Float(cx, cy), r + 4f,
                    new float[] {0.86f, 1f},
                    new Color[] {new Color(46, 102, 177, hover ? 170 : 108), new Color(46, 102, 177, 0)}));
            g.fillOval(cx - r - 4, cy - r - 4, (r + 4) * 2, (r + 4) * 2);

            Image icon = ballIcon();
            if (icon != null) {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.drawImage(icon, cx - r, cy - r, r * 2, r * 2, null);
                if (hover) {
                    // hover：内侧描一圈浅蓝高光，当作「可以点」的反馈
                    g.setStroke(new BasicStroke(1.5f));
                    g.setColor(new Color(214, 232, 255, 140));
                    g.drawOval(cx - r + 1, cy - r + 1, (r - 1) * 2, (r - 1) * 2);
                }
            } else {
                // 图标读不到时的兜底：还是原来那颗手绘紫球，功能不受影响
                g.setPaint(new java.awt.GradientPaint(0, 2,
                        hover ? new Color(84, 62, 140, 248) : new Color(64, 47, 108, 245),
                        0, d,
                        hover ? new Color(38, 28, 64, 248) : new Color(26, 19, 44, 245)));
                g.fillOval(cx - r, cy - r, r * 2, r * 2);

                g.setStroke(new BasicStroke(hover ? 2.2f : 1.7f));
                g.setColor(hover ? new Color(203, 181, 255) : new Color(169, 139, 255, 216));
                g.drawOval(cx - r, cy - r, r * 2, r * 2);

                g.setStroke(new BasicStroke(1f));
                g.setColor(new Color(255, 255, 255, hover ? 46 : 26));
                g.drawOval(cx - r + 3, cy - r + 3, (r - 3) * 2, (r - 3) * 2);

                Font f = new Font("Microsoft YaHei UI", Font.BOLD, 14);
                g.setFont(f);
                FontMetrics fmF = g.getFontMetrics(f);
                String label = "指令";
                int tw = fmF.stringWidth(label);
                g.setColor(hover ? Color.WHITE : new Color(240, 235, 255));
                g.drawString(label, cx - tw / 2, cy + 1);

                g.setColor(new Color(186, 160, 255, hover ? 255 : 220));
                int ay = cy + 13;
                g.fillPolygon(new int[] {cx - 4, cx + 4, cx}, new int[] {ay, ay, ay + 4}, 3);
            }

            hits.add(new Hit(0, 0, d, d, "expand"));
        }

        private void paintPanel(Graphics2D g) {
            int W = PANEL_W;
            int H = panelH;
            roundRect(g, 0, 0, W, H, C_BG, C_BORDER, 6);
            g.setColor(new Color(0, 0, 0, 60));
            g.fillRect(1, 1, W - 2, TITLE_H - 1);
            g.setColor(new Color(169, 139, 255, 60));
            g.fillRect(1, TITLE_H - 1, W - 2, 1);

            g.setColor(C_ACCENT);
            g.fillRect(PAD, 10, 3, 9);
            g.setFont(base);
            g.setColor(C_ACCENT);
            g.drawString("指令", PAD + 8, 18);
            g.setFont(small);
            String ver = "v" + shortVersion();
            g.setColor(new Color(110, 102, 136));
            g.drawString(ver, W - PAD - fm(small, ver), 18);

            String close = "—";
            int closeX = W - PAD - fm(base, close);
            boolean hovClose = mx >= closeX - 6 && mx <= closeX + 14 && my >= 4 && my <= 22;
            g.setColor(hovClose ? C_TEXT : C_DIM);
            g.setFont(base);
            g.drawString(close, closeX, 18);
            hits.add(new Hit(closeX - 6, 4, closeX + 14, 22, "close"));

            int ix = PAD;
            int iw = W - PAD * 2 - 7;
            int iy = TITLE_H + 6;
            viewTop = iy;
            viewH = H - 20 - iy;

            Shape clip = g.getClip();
            g.setClip(ix, iy, iw, viewH);
            int y = iy - scroll;
            y = sections(g, ix, iw, y);
            contentH = y - (iy - scroll);
            g.setClip(clip);

            int max = Math.max(0, contentH - viewH);
            if (scroll > max) {
                scroll = max;
            }
            int trackX = W - PAD - 3;
            g.setColor(new Color(255, 255, 255, 38));
            g.fillRect(trackX, iy, 3, viewH);
            if (max > 0) {
                int thumb = Math.max(16, (int) ((double) viewH * viewH / Math.max(1, contentH)));
                int ty = iy + (int) ((double) (viewH - thumb) * scroll / max);
                g.setColor(new Color(183, 156, 255, 150));
                g.fillRect(trackX, ty, 3, thumb);
            }

            g.setFont(small);
            String status;
            Color color;
            if (flash != null) {
                status = flash;
                color = C_WARN;
            } else if (editId != null) {
                status = "输入中：Enter 存下 / Esc 取消";
                color = C_ACCENT;
            } else {
                status = "";
                color = C_DIM;
            }
            if (!status.isEmpty()) {
                g.setColor(color);
                g.drawString(status, PAD, H - 7);
            }
        }

        private int sections(Graphics2D g, int x, int w, int y) {
            // 传送：好友名 + 三种互传 + 自定义坐标
            y = head(g, x, y, "传送", null);
            g.setFont(small);
            g.setColor(C_DIM);
            g.drawString("好友", x, y + 14);
            fieldBox(g, "name", "选玩家", x + 26, w - 26, y);
            y += FH + 4;
            // 玩家名直接点：等同原版 /tp 后面弹出的名字补全，不用手打
            java.util.List<String> names = roster == null ? java.util.List.of() : roster.snapshot();
            if (names.isEmpty()) {
                y = note(g, x, y, "暂无玩家名");
            } else {
                String cur = vals.getOrDefault("name", "");
                int cx = x;
                int shown = 0;
                for (String nm : names) {
                    int cw = fm(small, nm) + 16;
                    if (cx > x && cx + cw > x + w) {
                        cx = x;
                        y += CHIP_H + 4;
                    }
                    if (shown >= 8) {
                        break;
                    }
                    chip(g, nm, cx, y, "pick:" + nm, nm.equals(cur));
                    cx += cw + 5;
                    shown++;
                }
                y += CHIP_H + 5;
            }
            y = row(g, x, w, y, "我去找 TA", "tp.to", "叫 TA 过来", "tp.here") + 3;
            y = row(g, x, w, y, "所有人过来", "tp.all") + 6;

            int gap = 5;
            int fw = (w - gap * 2) / 3;
            fieldBox(g, "x", "X", x, fw, y);
            fieldBox(g, "y", "Y", x + fw + gap, fw, y);
            fieldBox(g, "z", "Z", x + (fw + gap) * 2, fw, y);
            y += FH + 4;
            y = row(g, x, w, y, "传送到该坐标", "tp.coord") + 3;
            y = note(g, x, y, "留空 = 当前位置");

            // 时间
            y = sep(g, x, w, y);
            y = head(g, x, y, "时间", null);
            y = row(g, x, w, y, "白天", "time.day", "正午", "time.noon",
                    "夜晚", "time.night", "午夜", "time.midnight") + 5;
            g.setFont(small);
            g.setColor(C_DIM);
            g.drawString("自定义", x, y + 14);
            fieldBox(g, "time", "0–24000", x + 36, 76, y);
            chip(g, "应用", x + 36 + 76 + 5, y, "time.apply", false);
            y += FH + 4;
            // 冻结昼夜循环：时间停在点下去的那一刻，gamerule 存在世界数据里，重进游戏也保持
            y = row(g, x, w, y, "固定当前时间", "time.freeze", "恢复流逝", "time.unfreeze") + 6;

            // 天气
            y = sep(g, x, w, y);
            y = head(g, x, y, "天气", null);
            y = row(g, x, w, y, "晴天", "weather.clear", "下雨", "weather.rain",
                    "雷暴", "weather.thunder") + 7;

            // 时间速率
            y = sep(g, x, w, y);
            y = head(g, x, y, "时间速率", null);
            y = row(g, x, w, y, "20 原速", "tick.20", "40", "tick.40", "60", "tick.60",
                    "120", "tick.120") + 5;
            g.setFont(small);
            g.setColor(C_DIM);
            g.drawString("自定义", x, y + 14);
            fieldBox(g, "rate", "1–10000", x + 36, 76, y);
            chip(g, "应用", x + 36 + 76 + 5, y, "tick.apply", false);
            y += FH + 3;
            y = note(g, x, y, "需 1.20.3+");

            // 死亡不掉落
            y = sep(g, x, w, y);
            y = head(g, x, y, "死亡不掉落", null);
            y = row(g, x, w, y, "开启", "keep.on", "关闭", "keep.off") + 7;

            // 重生点
            y = sep(g, x, w, y);
            y = head(g, x, y, "重生点", null);
            y = row(g, x, w, y, "设我为重生点", "spawn.self",
                    "所有玩家各自位置", "spawn.all") + 6;

            // 清理
            y = sep(g, x, w, y);
            y = head(g, x, y, "清理", null);
            y = row(g, x, w, y, confirmNow("drop.clear") ? "再点确认" : "清除掉落物", "drop.clear") + 6;
            return y;
        }

        /** 板块之间的分隔线：一条淡紫细下划线。 */
        private int sep(Graphics2D g, int x, int w, int y) {
            int ly = y + 5;
            g.setColor(new Color(169, 139, 255, 52));
            g.drawLine(x, ly, x + w, ly);
            g.setColor(new Color(255, 255, 255, 14));
            g.drawLine(x, ly + 1, x + w, ly + 1);
            return ly + 6;
        }

        /** 一行灰字提示。 */
        private int note(Graphics2D g, int x, int y, String text) {
            g.setFont(small);
            g.setColor(new Color(110, 102, 136));
            g.drawString(text, x, y + 10);
            return y + 14;
        }

        /**
         * 可以直接打字的输入框：点一下进入编辑（这时键盘钩子把键收进面板），
         * Enter 存下、Esc 取消。
         *
         * @return 输入框底部的 y
         */
        private int fieldBox(Graphics2D g, String id, String hint, int x, int w, int y) {
            boolean editing = id.equals(editId);
            boolean hover = mx >= x && mx <= x + w && my >= y && my <= y + FH;
            Color fill = editing ? new Color(30, 23, 50) : C_CHIP;
            Color border = editing ? C_ACCENT
                    : (hover ? new Color(139, 111, 216) : new Color(169, 139, 255, 60));
            roundRect(g, x, y, w, FH, fill, border, 4);

            String v = vals.getOrDefault(id, "");
            boolean empty = v == null || v.isEmpty();
            String text = editing ? editBuf.toString() : (empty ? hint : v);
            Color color = editing || !empty ? C_TEXT : new Color(110, 102, 136);

            g.setFont(small);
            int maxW = w - 10;
            while (text.length() > 1 && fm(small, text) > maxW) {
                text = text.substring(1);
            }
            g.setColor(color);
            g.drawString(text, x + 5, y + 14);

            if (editing) {
                int caret = x + 6 + fm(small, text);
                g.setColor(C_ACCENT);
                g.drawLine(caret, y + 4, caret, y + FH - 4);
            }
            hits.add(new Hit(x, y, x + w, y + FH, "field." + id));
            return y + FH;
        }

        /**
         * 一行按钮：依次放「文案, 按钮 id」，放不下就自动换到下一行，
         * 长文案（比如「自定义（读剪贴板）」）不会被面板边缘裁掉。
         *
         * @return 这一行（或几行）底部的 y
         */
        private int row(Graphics2D g, int x, int w, int y, String... items) {
            int cx = x;
            for (int i = 0; i + 1 < items.length; i += 2) {
                String label = items[i];
                String id = items[i + 1];
                int cw = fm(small, label) + 16;
                if (cx > x && cx + cw > x + w) {
                    cx = x;
                    y += CHIP_H + 5;
                }
                chip(g, label, cx, y, id, "tp".equals(id));
                cx += cw + 5;
            }
            return y + CHIP_H;
        }

        private int head(Graphics2D g, int x, int y, String label, String hint) {
            y += 3;
            g.setColor(C_ACCENT);
            g.fillRect(x, y + 3, 3, 8);
            g.setFont(base);
            g.setColor(C_TEXT);
            g.drawString(label, x + 7, y + 11);
            if (hint != null) {
                g.setFont(small);
                g.setColor(new Color(110, 102, 136));
                g.drawString(hint, x + 12 + fm(base, label), y + 11);
            }
            return y + 15;
        }

        private int chip(Graphics2D g, String label, int x, int y, String id, boolean primary) {
            g.setFont(small);
            int w = fm(small, label) + 16;
            boolean hover = mx >= x && mx <= x + w && my >= y && my <= y + CHIP_H;
            Color fill = primary ? (hover ? new Color(61, 46, 102) : C_PRIMARY)
                    : (hover ? C_CHIP_HI : C_CHIP);
            Color border = hover ? new Color(139, 111, 216) : new Color(169, 139, 255, 60);
            roundRect(g, x, y, w, CHIP_H, fill, border, 4);
            g.setColor(primary || hover ? C_TEXT : C_DIM);
            g.drawString(label, x + 8, y + 12);
            hits.add(new Hit(x, y, x + w, y + CHIP_H, id));
            return x + w + 5;
        }

        private int fm(Font f, String s) {
            FontMetrics m = getFontMetrics(f);
            return m.stringWidth(s);
        }

        private void roundRect(Graphics2D g, int x, int y, int w, int h, Color fill, Color border, int r) {
            RoundRectangle2D rr = new RoundRectangle2D.Float(x, y, w, h, r * 2f, r * 2f);
            g.setColor(fill);
            g.fill(rr);
            g.setColor(border);
            g.setStroke(new BasicStroke(1f));
            g.draw(rr);
        }
    }

    private record Hit(int x1, int y1, int x2, int y2, String id) {
        boolean contains(int x, int y) {
            return x >= x1 && x <= x2 && y >= y1 && y <= y2;
        }
    }
}
