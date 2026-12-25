package com.jwh.launcher.ui;

import javafx.animation.AnimationTimer;
import javafx.scene.Scene;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.scene.transform.Scale;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.Stop;
import javafx.stage.Stage;
import javafx.stage.Window;

/**
 * 官网 jwhl.top 首屏那片「会起伏的紫色地砖」的 JavaFX 复刻。
 *
 * <p>参数全部取自官网首页 AcidSquares 组件的实参（我的设置.txt）：
 * color #270326 / accent #ff4fb8 / secondary #4b00c0、tileSize 0.45、gap 0、roundness 0、
 * rotation 41、waves 0.15、pulse 1、lighting backlit、tilt 0.7、softness 0.12、bulge 0.2、
 * gloss 0.3、waveScale 2.15、pulseSpacing 0.85、pulseWidth 1.9、brightness 0.95、
 * depth 8.5、opacity 0.3。</p>
 *
 * <p>算法照 AcidSquares 的顶点/片元着色器逐段搬：
 * 三路正弦叠成缓慢起伏的高度场 + 周期性从原点扩散的方形脉冲波；每块砖按 41° 旋转切格，
 * 格内用「穹顶(bulge) + 边沿(bevel/edge)」把法线掰开，再吃两盏 backlit 灯的漫反射、高光、
 * sheen 与 rim，最后做 1-exp(-x*1.1) 色调映射。砖块整层以 opacity 0.3 半透明叠在
 * body 背景 + 顶部 CSS 紫光之上——「上亮下暗」来自那层紫光，不是砖自己的颜色。</p>
 *
 * <p>性能：可见砖在尺寸变化时缓存一次；每帧每砖只算 4 个角 + 1 个中心的地面高度，
 * 砖内网格用双线性插值取屏幕坐标，颜色按格中心算 shader。远处的小砖退化成单色一块。</p>
 */
public final class TileWaveBackground extends Region {

    // ---------------------------------------------------------------- 官网实参

    // uTile = 1.2 * tileSize。官网窗口更宽、视场更窄，同样的 0.54 在这里看着偏细，
    // 放到 0.66 让单块砖的屏幕尺寸和官网对齐。
    private static final double TILE = 1.2 * 0.55;
    private static final double ANGLE = 41.0 * Math.PI / 180.0;    // 官网 rotation * DEG
    private static final double GAP = 0.0;
    private static final double ROUND = 0.0;
    private static final double SOFTNESS = 0.12;
    private static final double BULGE = 0.2;
    private static final double GLOSS = 0.3;
    private static final double WAVES = 0.15;
    private static final double WAVE_SCALE = 2.15;
    private static final double SPEED = 0.6;
    private static final double PULSE_SPEED = 0.45;
    private static final double PULSE_SPACING = 0.85;
    private static final double PULSE_WIDTH = 1.9;
    private static final double TILT = 0.7;
    private static final double ZOOM = 1.0;
    private static final double DEPTH = 8.5;
    private static final double OPACITY = 0.3;
    // 官网 brightness 0.95，但那边窗口更宽、相机更高，同一区域落在画面里更亮；
    // 这里按归一化坐标逐点比对后补到 1.45，砖面亮度才与官网对齐。
    private static final double BRIGHTNESS = 1.45;

    // 派生的着色器常量
    private static final double HALF = (0.5 - GAP * 0.5);                       // half_ = 0.5
    private static final double BEVEL_W = (0.04 + 0.38 * SOFTNESS) * HALF;      // 0.0428
    private static final double THETA_SCALE = 0.7 + 0.65 * SOFTNESS;            // 0.778
    private static final double SHINE = 10.0 + 80.0 * GLOSS;                    // 34
    private static final double SHINE_NORM = (SHINE + 8.0) / 60.0;              // 0.7
    private static final double SWELL_AMP = 1.3 * WAVES;                        // 0.195
    private static final double SWELL_FREQ = 1.9 / WAVE_SCALE;                  // 0.8837
    private static final double WAVE_AMP = 0.55;                                // uWave.x
    private static final double WAVE_SPEED = 3.0 * Math.max(PULSE_SPEED, 0.05) + 1.2;   // 2.55
    private static final double WAVE_WIDTH = 1.6 * PULSE_WIDTH;                 // 3.04
    private static final double WAVE_LIFE = 46.0;
    private static final double RIPPLE_INTERVAL = 10.0 * PULSE_SPACING / WAVE_SPEED;    // 3.33 s
    private static final double RIPPLE_LIFETIME = WAVE_LIFE / WAVE_SPEED + 1.0;         // 19.0 s

    // 相机
    private static final double FOV = 0.8;
    private static final double CAM_DIST = 8.0 / ZOOM;
    private static final double PITCH = 1.5 - TILT * 1.26;      // 0.618 rad ≈ 35.4° 俯角
    private static final double TARGET_X = 0.0, TARGET_Z = -3.0;

    // 距离淡出：far = min(depth*3.2*reach, AREA.z*0.62) = 27.2
    private static final double RANGE_NEAR = 13.6, RANGE_FAR = 27.2;

    // 配色
    private static final Color BASE = Color.web("#150d1e");
    private static final double C_R = 0x27 / 255.0, C_G = 0x03 / 255.0, C_B = 0x26 / 255.0;
    private static final double AR = 0xFF / 255.0, AG = 0x4F / 255.0, AB = 0xB8 / 255.0;
    private static final double SR = 0x4B / 255.0, SG = 0x00 / 255.0, SB = 0xC0 / 255.0;

    // 波动本身很慢，15fps 已经看不出顿感；压到 15fps 是为了把渲染线程让给 UI 交互。
    private static final double FRAME_MS = 33;

    /** 背景按逻辑尺寸的多少倍栅格化。0.72 既省近一半像素，渐变上看不出模糊。 */
    private static final double RENDER_SCALE = 1.0;

    // ---------------------------------------------------------------- 节点

    private final Canvas canvas = new Canvas();
    private final GraphicsContext gc = canvas.getGraphicsContext2D();

    private final double eyeY, eyeZ, cosP, sinP, focal;
    /** body 里 0.65*luma + 0.35*color + 0.02 的砖体基色，只跟常量有关，预先算好。 */
    private final double bodyR, bodyG, bodyB;

    // 可见砖缓存
    private volatile double[] tCx = new double[0];
    private volatile double[] tCz = new double[0];
    private volatile double[] tVx = new double[0];
    private volatile double[] tVz = new double[0];
    private volatile int tileCount;
    private int drawnTiles;
    private long fxLast;
    private long fxGapSum;
    private long fxGapMax;
    private long blitSum;
    private long blitMax;
    private int fxN;
    private long frameNanos;
    private int frameN;

    // 静态紫光层预渲染缓存
    private WritableImage glowImg;
    private double glowW = -1, glowH = -1;
    // 是否已经画出过至少一帧（失焦暂停的兜底条件）
    private boolean painted;
    private Scale backScale;
    private long layoutCalls;
    private long lastDrawNanos;
    private long gapNanosSum;
    private long gapNanosMax;

    // 画布裁切：区域比画布小时把多出来的部分切掉，避免壁纸溢出到导航栏/页面外
    private final javafx.scene.shape.Rectangle clip = new javafx.scene.shape.Rectangle();

    /**
     * 已经光栅化好的尺寸（只增不减，除非区域缩得很厉害）。
     *
     * <p>导航栏悬停展开会把内容区从 937 一路挤到 811（每帧 13px，持续 160ms）。若每步都重算
     * 整屏，UI 线程每帧要花 7~25ms，导航动画自己就被拖卡了——这一页「一 hover 就卡」的根因就在这。
     * 砖地的画面只跟 viewH 有关（横向只是多露出几块砖），所以固定按见过的最宽尺寸渲染一次，
     * 变窄时直接裁掉右边多出来的部分：砖缝宽度、明暗、紫光全都纹丝不动，过渡期零重算。</p>
     */
    private double renderW = -1, renderH = -1;

    // 软件光栅缓冲：砖全部自己画进 int[]，每帧只做一次 drawImage。
    // JavaFX 的 Canvas 每个 fillPolygon/LinearGradient 都要走 Marlin 逐形状光栅化，
    // 700+ 块砖一帧就把渲染线程占满（gap 卡在 99ms），UI 脉冲跟着一起被拖慢。
    private int[] buf;
    private int bufW, bufH;
    private WritableImage bufImg;
    private final int[] cc = new int[4];

    // 渲染线程与 UI 线程的交接：渲染线程把整张砖地画进 int[]，UI 线程只做一次 setPixels + drawImage。
    // 这样无论砖地多贵，都不会占用 JavaFX 应用线程——导航栏、按钮、滚动的响应就回到 60fps。
    private final Object frameLock = new Object();
    private final Object wake = new Object();
    private final Object renderLock = new Object();
    private final double[] tw0 = new double[4];
    private final double[] tw1 = new double[4];
    private int[] backBuf;      // 渲染线程独占
    private int[] pendingBuf;   // 已画好、等 UI 线程贴
    private int[] spareBuf;     // UI 贴完还回来的空缓冲
    private int pendW, pendH;
    private volatile double viewW = 1, viewH = 1;
    private volatile boolean windowHidden;
    private volatile boolean running;
    private Thread worker;

    // 每帧复用的临时缓冲
    private final double[] sx = new double[4], sy = new double[4];
    private final double[] gxs = new double[4], gzs = new double[4];
    private final double[] ph = new double[4];
    private final double[] qx = new double[4], qy = new double[4];

    // 脉冲波（最多 8 个，与官网 MAX_RIPPLES 一致）
    private final double[] ripX = new double[8], ripZ = new double[8];
    private final double[] ripStart = new double[8], ripStrength = new double[8];
    private final double[] ripTmpX = new double[8], ripTmpZ = new double[8];
    private final double[] ripTmpS = new double[8], ripTmpT = new double[8];
    private int rippleCount;
    private double nextRipple = 1.2;
    private double clock;

    // 波场求值结果
    private double fh, fgx, fgz;

    private AnimationTimer timer;
    private volatile long startNanos;
    private long lastFrameNanos;
    private long lastWarnMs = -1;
    private double lastT = -1;

    public TileWaveBackground() {
        getChildren().add(canvas);
        // canvas 自己管尺寸：若它参与父节点首选尺寸计算，setWidth 会反过来把父节点标脏，
        // 一步接一步地触发 layout → 又 setWidth……页面宽度就在几个数之间来回跳。
        canvas.setManaged(false);
        // 裁切挂在区域上（画布坐标已按 RENDER_SCALE 缩过，共用同一个矩形反而会切错）。
        setClip(clip);
        setMouseTransparent(true);

        eyeY = Math.sin(PITCH) * CAM_DIST;
        eyeZ = TARGET_Z + Math.cos(PITCH) * CAM_DIST;
        cosP = Math.cos(PITCH);
        sinP = Math.sin(PITCH);
        focal = 1.0 / Math.tan(FOV * 0.5);

        double luma = 0.299 * C_R + 0.587 * C_G + 0.114 * C_B;
        bodyR = luma + (C_R - luma) * 0.35 + 0.02;
        bodyG = luma + (C_G - luma) * 0.35 + 0.02;
        bodyB = luma + (C_B - luma) * 0.35 + 0.02;

        sceneProperty().addListener((o, ov, nv) -> syncRunning());
        visibleProperty().addListener((o, ov, nv) -> syncRunning());
    }

    @Override
    protected void layoutChildren() {
        layoutCalls++;
        double w = Math.max(1, getWidth());
        double h = Math.max(1, getHeight());
        canvas.relocate(0, 0);
        // 画布尺寸只在「区域比已渲染的更大」或「缩得太多（拖窗口）」时改，
        // 导航展开这类十几~一百多像素的挤压一律靠 clip 裁切，绝不重算像素。
        clip.setWidth(w);
        clip.setHeight(h);

        boolean grow = renderW < 0 || w > renderW + 0.5 || h > renderH + 0.5;
        boolean shrinkALot = renderW > 0 && (w < renderW * 0.7 || h < renderH * 0.7);
        if (grow || shrinkALot) {
            resized(w, h);
        }
    }

    /** 按给定逻辑尺寸重建画布与砖地缓存，并当场出一帧（避免 setWidth 清空后出现空帧）。 */
    private void resized(double w, double h) {
        renderW = w;
        renderH = h;
        double cw = Math.max(1, w * RENDER_SCALE);
        double ch = Math.max(1, h * RENDER_SCALE);
        if (Math.abs(canvas.getWidth() - cw) > 0.01 || Math.abs(canvas.getHeight() - ch) > 0.01) {
            canvas.setWidth(cw);
            canvas.setHeight(ch);
            if (backScale == null) {
                // 绕左上角放大回逻辑尺寸，否则默认以中心为轴，画面会整体偏移
                backScale = new Scale(1.0 / RENDER_SCALE, 1.0 / RENDER_SCALE, 0, 0);
                canvas.getTransforms().setAll(backScale);
            }
        }
        viewW = w;
        viewH = h;
        rebuild();
        // 页面切换时画布尺寸会变，JavaFX 重设 Canvas 内容会清空。
        // 这里同步先算一帧贴上去，页面出现时背景就是完整的——既不闪白也不拉伸。
        renderNowOnFx();
    }

    // ---------------------------------------------------------------- 运行控制

    private void syncRunning() {
        boolean on = getScene() != null && isVisible();
        if (on) {
            if (timer == null) {
                if (startNanos == 0L) startNanos = System.nanoTime();
                // UI 线程：只贴图，不做任何几何/像素计算
                timer = new AnimationTimer() {
                    @Override
                    public void handle(long now) {
                        windowHidden = isWindowHidden();
                        if (windowHidden) return;
                        long a = System.nanoTime();
                        if (fxLast != 0L) {
                            long g = a - fxLast;
                            fxGapSum += g;
                            if (g > fxGapMax) fxGapMax = g;
                        }
                        fxLast = a;
                        blitFrame();
                        long d = System.nanoTime() - a;
                        blitSum += d;
                        if (d > blitMax) blitMax = d;
                        fxN++;
                        if (fxN >= 30) {
                            String line = "[fx] n=" + fxN
                                    + " gap=" + String.format("%.1f", fxGapSum / 1_000_000.0 / Math.max(1, fxN - 1)) + "ms"
                                    + " gapMax=" + String.format("%.1f", fxGapMax / 1_000_000.0) + "ms"
                                    + " blit=" + String.format("%.2f", blitSum / 1_000_000.0 / fxN) + "ms"
                                    + " blitMax=" + String.format("%.1f", blitMax / 1_000_000.0) + "ms";
                            try {
                                java.nio.file.Files.writeString(
                                        java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "jwh-tile-fx.log"),
                                        line);
                            } catch (Exception ignored) {
                            }
                            fxGapSum = 0;
                            fxGapMax = 0;
                            blitSum = 0;
                            blitMax = 0;
                            fxN = 0;
                        }
                    }
                };
                timer.start();
            }
            startWorker();
        } else {
            stopWorker();
            if (timer != null) {
                timer.stop();
                timer = null;
            }
        }
    }

    private void startWorker() {
        if (running) return;
        running = true;
        worker = new Thread(this::workerLoop, "jwh-tile-bg");
        worker.setDaemon(true);
        worker.setPriority(Thread.NORM_PRIORITY - 1);
        worker.start();
        requestFrame();
    }

    private void stopWorker() {
        running = false;
        Thread t = worker;
        worker = null;
        if (t != null) t.interrupt();
    }

    private void workerLoop() {
        while (running) {
            long t0 = System.nanoTime();
            if (startNanos == 0L) startNanos = t0;
            double w = viewW, h = viewH;
            if (w >= 4 && h >= 4 && !windowHidden) {
                if (lastDrawNanos != 0L) {
                    long gap = t0 - lastDrawNanos;
                    gapNanosSum += gap;
                    if (gap > gapNanosMax) gapNanosMax = gap;
                }
                lastDrawNanos = t0;
                try {
                    synchronized (renderLock) {
                        step((t0 - startNanos) / 1e9);
                        render((t0 - startNanos) / 1e9);
                        publishFrame();
                    }
                } catch (RuntimeException ignored) {
                    // 单帧异常不影响后续帧
                }
            }
            long spent = System.nanoTime() - t0;
            long sleep = (long) (FRAME_MS * 1_000_000L) - spent;
            synchronized (wake) {
                if (running && sleep > 1_000_000L) {
                    try {
                        // 尺寸变化时由 UI 线程 notify，立刻重出一帧，避免旧尺寸画面被拉伸
                        wake.wait(sleep / 1_000_000L, (int) (sleep % 1_000_000L));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
            if (sleep <= 1_000_000L) Thread.yield();
        }
    }

    /** 在当前线程（UI）立刻算一帧并贴上画布，用于尺寸刚变化时消除空帧。 */
    private void renderNowOnFx() {
        if (viewW < 4 || viewH < 4) return;
        long t0 = System.nanoTime();
        if (startNanos == 0L) startNanos = t0;
        double t = (t0 - startNanos) / 1e9;
        synchronized (renderLock) {
            try {
                step(t);
                render(t);
            } catch (RuntimeException e) {
                return;
            }
            publishFrame();
        }
        blitFrame();
    }
    private void publishFrame() {
        synchronized (frameLock) {
            pendingBuf = backBuf;
            pendW = bufW;
            pendH = bufH;
            backBuf = spareBuf;
            spareBuf = null;
        }
    }

    /** UI 线程：把最新一帧贴上画布（一次像素上传 + 一次 drawImage）。 */
    private void blitFrame() {
        int[] got;
        int gw, gh;
        synchronized (frameLock) {
            got = pendingBuf;
            if (got == null) return;
            gw = pendW;
            gh = pendH;
            pendingBuf = null;
        }
        if (gw < 2 || gh < 2) return;

        // 画布尺寸刚变过时，后台线程手里这帧还是旧尺寸。贴进新尺寸画布会被拉伸成
        // 一眼可见的"撕裂/抽搐"，而且此时贴着旧分辨率也糊。丢掉这一帧，等新尺寸那帧。
        // 基准用 canvas 像素：canvas 本身已被 layoutChildren 压到 RENDER_SCALE 倍，
        // 所以缓冲尺寸与 canvas 尺寸本就是 1:1。
        double cw = canvas.getWidth(), ch = canvas.getHeight();
        double dw = Math.abs(gw - cw), dh = Math.abs(gh - ch);
        if (dw > 1.5 || dh > 1.5) {
            synchronized (frameLock) {
                if (spareBuf == null) spareBuf = got;
            }
            // 不填底色、不拉伸、不缩放：把旧尺寸的帧铺到新尺寸画布上会让砖缝宽度跟着变
            // （用户看到的"缝隙在跳"）。画布内容保持原样，等尺寸正确的那帧盖上来。
            requestFrame();
            return;
        }

        if (bufImg == null || (int) bufImg.getWidth() != gw || (int) bufImg.getHeight() != gh) {
            bufImg = new WritableImage(gw, gh);
        }
        bufImg.getPixelWriter().setPixels(0, 0, gw, gh,
                PixelFormat.getIntArgbInstance(), got, 0, gw);
        gc.drawImage(bufImg, 0, 0, gw, gh);
        topGlow(cw, ch);
        painted = true;
        synchronized (frameLock) {
            if (spareBuf == null) spareBuf = got;
        }
    }

    /** 让后台线程立刻出一帧（不等 FRAME_MS 的睡眠走完）。 */
    private void requestFrame() {
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    private boolean isWindowHidden() {
        Scene sc = getScene();
        if (sc == null) return true;
        Window win = sc.getWindow();
        if (win == null) return false;
        // 只在最小化时停。
        // 之前试过"窗口失焦就暂停"，结果用户在副屏看着启动器、焦点却在别的程序上，
        // 背景就定格不动了——看得见的东西不动，比省那点 CPU 难受得多，已撤掉。
        return win instanceof Stage st && st.isIconified();
    }

    /** 推进脉冲波时间线（等价官网 frame() 里的 ripple 维护）。 */
    private void step(double t) {
        if (lastT < 0) {
            lastT = t;
            clock = 0;
            return;
        }
        double dt = Math.min(0.1, t - lastT);
        lastT = t;
        clock += dt;

        while (clock >= nextRipple) {
            spawnRipple(clock - nextRipple);
            nextRipple += RIPPLE_INTERVAL;
        }
        // 掉帧后可能一次补出多个，直接跳过积压的那些，避免瞬间一堆波
        if (clock - nextRipple > RIPPLE_INTERVAL) nextRipple = clock + RIPPLE_INTERVAL;

        int n = 0;
        for (int i = 0; i < rippleCount; i++) {
            if (t - ripStart[i] < RIPPLE_LIFETIME) {
                ripTmpX[n] = ripX[i];
                ripTmpZ[n] = ripZ[i];
                ripTmpT[n] = ripStart[i];
                ripTmpS[n] = ripStrength[i];
                n++;
            }
        }
        rippleCount = n;
        for (int i = 0; i < n; i++) {
            ripX[i] = ripTmpX[i];
            ripZ[i] = ripTmpZ[i];
            ripStart[i] = ripTmpT[i];
            ripStrength[i] = ripTmpS[i];
        }
    }

    private void spawnRipple(double startedAt) {
        if (rippleCount >= ripX.length) {
            for (int i = 1; i < rippleCount; i++) {
                ripX[i - 1] = ripX[i];
                ripZ[i - 1] = ripZ[i];
                ripStart[i - 1] = ripStart[i];
                ripStrength[i - 1] = ripStrength[i];
            }
            rippleCount--;
        }
        ripX[rippleCount] = TARGET_X;
        ripZ[rippleCount] = TARGET_Z;
        ripStart[rippleCount] = startedAt;
        ripStrength[rippleCount] = 1.0;
        rippleCount++;
    }

    // ---------------------------------------------------------------- 砖网格

    private void rebuild() {
        // 必须用逻辑视口尺寸：projectX/Y 输出的是逻辑坐标。
        // 早先这里用 canvas 尺寸（已被压到 RENDER_SCALE 倍），裁剪阈值就比投影小了一圈，
        // 结果地砖只铺满视口的一半。
        double w = viewW, h = viewH;
        if (w < 4 || h < 4) {
            tileCount = 0;
            return;
        }
        double aspect = w / h;
        double c = Math.cos(ANGLE), s = Math.sin(ANGLE);

        // 覆盖整个视锥的地面范围，再放余量。z 往远处多留，俯角一变也不会露白。
        double gx0 = -34, gx1 = 34, gz0 = -52, gz1 = 12;

        double qminx = Double.MAX_VALUE, qmaxx = -Double.MAX_VALUE;
        double qminy = Double.MAX_VALUE, qmaxy = -Double.MAX_VALUE;
        double[][] corners = {{gx0, gz0}, {gx1, gz0}, {gx1, gz1}, {gx0, gz1}};
        for (double[] p : corners) {
            double qx = (c * p[0] + s * p[1]) / TILE;
            double qy = (-s * p[0] + c * p[1]) / TILE;
            qminx = Math.min(qminx, qx);
            qmaxx = Math.max(qmaxx, qx);
            qminy = Math.min(qminy, qy);
            qmaxy = Math.max(qmaxy, qy);
        }

        int i0 = (int) Math.floor(qminx) - 1, i1 = (int) Math.ceil(qmaxx) + 1;
        int j0 = (int) Math.floor(qminy) - 1, j1 = (int) Math.ceil(qmaxy) + 1;

        int cap = Math.max(64, (i1 - i0 + 1) * (j1 - j0 + 1));
        double[] cxs = new double[cap], czs = new double[cap];
        double[] vxs = new double[cap * 4], vzs = new double[cap * 4];
        int n = 0;

        double margin = 48;
        for (int i = i0; i <= i1; i++) {
            for (int j = j0; j <= j1; j++) {
                double ax = c * (i * TILE) - s * (j * TILE);
                double az = s * (i * TILE) + c * (j * TILE);
                double bx = c * ((i + 1) * TILE) - s * (j * TILE);
                double bz = s * ((i + 1) * TILE) + c * (j * TILE);
                double dx = c * ((i + 1) * TILE) - s * ((j + 1) * TILE);
                double dz = s * ((i + 1) * TILE) + c * ((j + 1) * TILE);
                double ex = c * (i * TILE) - s * ((j + 1) * TILE);
                double ez = s * (i * TILE) + c * ((j + 1) * TILE);

                double mx = (ax + dx) * 0.5;
                double mz = (az + dz) * 0.5;
                if (mx < gx0 || mx > gx1 || mz < gz0 || mz > gz1) continue;
                if (!inFront(mx, 0, mz)) continue;

                double px = projectX(mx, 0, mz, aspect);
                double py = projectY(mx, 0, mz, aspect);
                if (px < -margin || px > w + margin || py < -margin || py > h + margin) continue;

                cxs[n] = mx;
                czs[n] = mz;
                vxs[n * 4] = ax;
                vzs[n * 4] = az;
                vxs[n * 4 + 1] = bx;
                vzs[n * 4 + 1] = bz;
                vxs[n * 4 + 2] = dx;
                vzs[n * 4 + 2] = dz;
                vxs[n * 4 + 3] = ex;
                vzs[n * 4 + 3] = ez;
                n++;
            }
        }

        tCx = cxs;
        tCz = czs;
        tVx = vxs;
        tVz = vzs;
        tileCount = n;
    }

    // ---------------------------------------------------------------- 波场

    /** 官网 FIELD：三路正弦的 swell + 周期性方形脉冲波，返回高度并记下梯度。 */
    private void field(double gx, double gz, double t) {
        double f = SWELL_FREQ;
        double k1x = 0.19 * f, k1y = 0.11 * f;
        double k2x = -0.09 * f, k2y = 0.23 * f;
        double k3x = 0.29 * f, k3y = -0.17 * f;
        double a1 = gx * k1x + gz * k1y + clock * 0.55;
        double a2 = gx * k2x + gz * k2y - clock * 0.42 + 1.3;
        double a3 = gx * k3x + gz * k3y + clock * 0.74 + 2.1;
        double hh = 0.55 * Math.sin(a1) + 0.4 * Math.sin(a2) + 0.22 * Math.sin(a3);
        double ggx = 0.55 * Math.cos(a1) * k1x + 0.4 * Math.cos(a2) * k2x + 0.22 * Math.cos(a3) * k3x;
        double ggz = 0.55 * Math.cos(a1) * k1y + 0.4 * Math.cos(a2) * k2y + 0.22 * Math.cos(a3) * k3y;
        hh *= SWELL_AMP;
        ggx *= SWELL_AMP;
        ggz *= SWELL_AMP;

        for (int i = 0; i < rippleCount; i++) {
            double age = t - ripStart[i];
            if (age <= 0) continue;
            double dxp = gx - ripX[i];
            double dzp = gz - ripZ[i];

            // reachOf：uSquare = 1（shape 默认 square）→ 方形距离
            double ax = Math.abs(dxp), az = Math.abs(dzp);
            double m = Math.max(Math.max(ax, az), 1e-4);
            double kx = ax / m, kz = az / m;
            double kx3 = kx * kx * kx, kz3 = kz * kz * kz;
            double sum = kx3 * kx + kz3 * kz;
            double root = Math.sqrt(Math.sqrt(sum));
            double sq = m * root;
            double soft = Math.sqrt(sq * sq + 0.36);
            double reach = soft - 0.6;
            double gscale = sq / soft;
            double dgx = (dxp < 0 ? -1 : 1) * kx3 / (root * root * root) * gscale;
            double dgz = (dzp < 0 ? -1 : 1) * kz3 / (root * root * root) * gscale;

            double radius = age * WAVE_SPEED;
            double x = (reach - radius) / WAVE_WIDTH;
            double life = clamp01(1.0 - radius / WAVE_LIFE);
            double strength = ripStrength[i] * WAVE_AMP * life * life * smoothstep(0, 1.5, radius);
            if (strength <= 1e-5) continue;
            double bump = Math.exp(-x * x);
            hh += bump * strength;
            double gs = -2.0 * x * bump * strength / WAVE_WIDTH;
            ggx += gs * dgx;
            ggz += gs * dgz;
        }

        fh = hh;
        fgx = ggx;
        fgz = ggz;
    }

    // ---------------------------------------------------------------- 投影

    private boolean inFront(double gx, double gy, double gz) {
        double dy = gy - eyeY, dz = gz - eyeZ;
        return (-dy * sinP - dz * cosP) > 0.2;
    }

    private double projectX(double gx, double gy, double gz, double aspect) {
        double dy = gy - eyeY, dz = gz - eyeZ;
        double camZ = -dy * sinP - dz * cosP;
        return ((focal / aspect) * gx / camZ * 0.5 + 0.5) * viewW;
    }

    private double projectY(double gx, double gy, double gz, double aspect) {
        double dy = gy - eyeY, dz = gz - eyeZ;
        double cy = dy * cosP - dz * sinP;
        double camZ = -dy * sinP - dz * cosP;
        return (0.5 - focal * cy / camZ * 0.5) * viewH;
    }

    // ---------------------------------------------------------------- 渲染

    private void render(double t) {
        double w = viewW, h = viewH;
        if (w < 4 || h < 4) return;
        double aspect = w / h;

        // 光栅到画布实际像素尺寸（逻辑尺寸 × RENDER_SCALE），再 1:1 贴回画布：
        // 几何仍在逻辑坐标里算，只是最终落笔时缩一次，省掉 (1/0.55)² 的无效像素。
        int iw = Math.max(2, (int) Math.round(w * RENDER_SCALE));
        int ih = Math.max(2, (int) Math.round(h * RENDER_SCALE));
        ensureBuffer(iw, ih);
        java.util.Arrays.fill(backBuf, BASE_ARGB);

        if (tileCount > 0) {
            // 两盏背光缓慢游走（官网 LIGHTING.backlit + orbit）
            double orbit = t * SPEED * 0.6;
            double lax = TARGET_X + (6.0 + Math.sin(orbit * 0.7) * 5.0);
            double lay = 1.6 + 0.6;
            double laz = TARGET_Z + (-15.0 + Math.cos(orbit * 0.5) * 3.0);
            double lbx = TARGET_X + (-7.0 + Math.cos(orbit * 0.6) * 5.0);
            double lby = 1.4 + 0.6;
            double lbz = TARGET_Z + (-13.0 + Math.sin(orbit * 0.45) * 3.0);

            long t0 = System.nanoTime();
            drawnTiles = 0;
            for (int i = 0; i < tileCount; i++) {
                drawTile(i, t, aspect, lax, lay, laz, lbx, lby, lbz);
            }
            // 临时诊断：每 30 帧输出一次平均单帧耗时
            frameNanos += System.nanoTime() - t0;
            frameN++;
            if (frameN >= 30) {
                String line = "[tile] tiles=" + tileCount
                        + " drawn=" + drawnTiles
                        + " avg=" + String.format("%.2f", frameNanos / 1_000_000.0 / frameN) + "ms"
                        + " gap=" + String.format("%.1f", gapNanosSum / 1_000_000.0 / Math.max(1, frameN - 1)) + "ms"
                        + " gapMax=" + String.format("%.1f", gapNanosMax / 1_000_000.0) + "ms"
                        + " layout=" + layoutCalls + " "
                        + (int) w + "x" + (int) h;
                try {
                    java.nio.file.Files.writeString(
                            java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "jwh-tile-perf.log"),
                            line);
                } catch (Exception ignored) {
                }
                frameNanos = 0;
                gapNanosSum = 0;
                gapNanosMax = 0;
                frameN = 0;
            }
        }
    }

    // ------------------------------------------------------- 软件光栅（绕开 Marlin）

    private static final int BASE_ARGB = 0xFF000000 | (0x15 << 16) | (0x0D << 8) | 0x1E;

    private void ensureBuffer(int w, int h) {
        if (bufW != w || bufH != h) {
            bufW = w;
            bufH = h;
            synchronized (frameLock) {
                pendingBuf = null;
                spareBuf = null;
                backBuf = null;
            }
        }
        if (backBuf == null || backBuf.length != w * h) backBuf = new int[w * h];
    }

    /** 非预乘 ARGB。 */
    private static int shade(double r, double g, double b, double a) {
        int ai = (int) Math.round(clamp01(a) * 255.0);
        int ri = (int) Math.round(clamp01(r) * 255.0);
        int gi = (int) Math.round(clamp01(g) * 255.0);
        int bi = (int) Math.round(clamp01(b) * 255.0);
        return (ai << 24) | (ri << 16) | (gi << 8) | bi;
    }

    /** 把渐变参数 t 映射到 4 个 stop 色上（0 / .52 / .88 / 1）。 */
    private static int ramp(double tt, int c0, int c1, int c2, int c3) {
        double t = clamp01(tt);
        int ca, cb;
        double t0, t1;
        if (t <= 0.52) {
            ca = c0; cb = c1; t0 = 0.0; t1 = 0.52;
        } else if (t <= 0.88) {
            ca = c1; cb = c2; t0 = 0.52; t1 = 0.88;
        } else {
            ca = c2; cb = c3; t0 = 0.88; t1 = 1.0;
        }
        double f = (t - t0) / (t1 - t0);
        int a = (int) (((ca >>> 24) & 255) + (((cb >>> 24) & 255) - ((ca >>> 24) & 255)) * f);
        int r = (int) (((ca >>> 16) & 255) + (((cb >>> 16) & 255) - ((ca >>> 16) & 255)) * f);
        int g = (int) (((ca >>> 8) & 255) + (((cb >>> 8) & 255) - ((ca >>> 8) & 255)) * f);
        int b = (int) ((ca & 255) + ((cb & 255) - (ca & 255)) * f);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /**
     * 扫描线增量光栅：近砖 2×2 采样、远砖单点采样。
     * 颜色对 w0/w1 是线性的，所以按行算出起点色后逐像素加常数即可，
     * 每像素不再做重心除法/裁零/和高斯混合——这是这一版提速的主要来源。
     */
    private void tri(double x0, double y0, int c0,
                     double x1, double y1, int c1,
                     double x2, double y2, int c2,
                     boolean aa) {
        x0 *= RENDER_SCALE; y0 *= RENDER_SCALE;
        x1 *= RENDER_SCALE; y1 *= RENDER_SCALE;
        x2 *= RENDER_SCALE; y2 *= RENDER_SCALE;
        double area = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0);
        if (Math.abs(area) < 1e-9) return;
        double inv = 1.0 / area;
        boolean pos = area > 0.0;

        int ix0 = Math.max(0, (int) Math.floor(Math.min(x0, Math.min(x1, x2))));
        int iy0 = Math.max(0, (int) Math.floor(Math.min(y0, Math.min(y1, y2))));
        int ix1 = Math.min(bufW - 1, (int) Math.ceil(Math.max(x0, Math.max(x1, x2))));
        int iy1 = Math.min(bufH - 1, (int) Math.ceil(Math.max(y0, Math.max(y1, y2))));
        if (ix0 > ix1 || iy0 > iy1) return;

        int ar = (c0 >>> 16) & 255, ag = (c0 >>> 8) & 255, ab = c0 & 255, aaA = (c0 >>> 24) & 255;
        int br = (c1 >>> 16) & 255, bg = (c1 >>> 8) & 255, bb = c1 & 255, baA = (c1 >>> 24) & 255;
        int cr = (c2 >>> 16) & 255, cg = (c2 >>> 8) & 255, cb = c2 & 255, caA = (c2 >>> 24) & 255;
        boolean flat = (c0 == c1 && c1 == c2);

        double e0 = x2 - x1, e1 = y2 - y1;
        double f0 = x0 - x2, f1 = y0 - y2;
        double d0dx = -e1, d1dx = -f1;

        double kar, kbr, kag, kbg, kab, kbb, kaa, kba;
        if (flat) {
            kar = kbr = kag = kbg = kab = kbb = kaa = kba = 0.0;
        } else {
            kar = (ar - cr) * inv; kbr = (br - cr) * inv;
            kag = (ag - cg) * inv; kbg = (bg - cg) * inv;
            kab = (ab - cb) * inv; kbb = (bb - cb) * inv;
            kaa = (aaA - caA) * inv; kba = (baA - caA) * inv;
        }
        double x0f = ix0 + 0.5;

        for (int py = iy0; py <= iy1; py++) {
            int row = py * bufW;
            double cy = py + 0.5;
            double w0 = e0 * (cy - y1) - e1 * (x0f - x1);
            double w1 = f0 * (cy - y2) - f1 * (x0f - x2);

            double rr, gg, bb2, aaF;
            if (flat) {
                rr = ar; gg = ag; bb2 = ab; aaF = aaA;
            } else {
                rr = cr + kar * w0 + kbr * w1;
                gg = cg + kag * w0 + kbg * w1;
                bb2 = cb + kab * w0 + kbb * w1;
                aaF = caA + kaa * w0 + kba * w1;
            }
            double drdx = kar * d0dx + kbr * d1dx;
            double dgdx = kag * d0dx + kbg * d1dx;
            double dbdx = kab * d0dx + kbb * d1dx;
            double dadx = kaa * d0dx + kba * d1dx;

            if (aa) {
                double yTop = py + 0.25, yBot = py + 0.75, xL = ix0 + 0.25, xR = ix0 + 0.75;
                double s0a = e0 * (yTop - y1) - e1 * (xL - x1);
                double s1a = f0 * (yTop - y2) - f1 * (xL - x2);
                double s0b = e0 * (yTop - y1) - e1 * (xR - x1);
                double s1b = f0 * (yTop - y2) - f1 * (xR - x2);
                double s0c = e0 * (yBot - y1) - e1 * (xL - x1);
                double s1c = f0 * (yBot - y2) - f1 * (xL - x2);
                double s0d = e0 * (yBot - y1) - e1 * (xR - x1);
                double s1d = f0 * (yBot - y2) - f1 * (xR - x2);
                for (int px = ix0; px <= ix1; px++) {
                    int cov = 0;
                    if (same(pos, s0a, s1a, area)) cov++;
                    if (same(pos, s0b, s1b, area)) cov++;
                    if (same(pos, s0c, s1c, area)) cov++;
                    if (same(pos, s0d, s1d, area)) cov++;
                    if (cov != 0) {
                        put(row + px, rr, gg, bb2, aaF * cov * 0.25);
                    }
                    s0a += d0dx; s1a += d1dx;
                    s0b += d0dx; s1b += d1dx;
                    s0c += d0dx; s1c += d1dx;
                    s0d += d0dx; s1d += d1dx;
                    rr += drdx; gg += dgdx; bb2 += dbdx; aaF += dadx;
                }
            } else {
                for (int px = ix0; px <= ix1; px++) {
                    double c = area - w0 - w1;
                    boolean in = pos ? (w0 >= 0 && w1 >= 0 && c >= 0)
                                     : (w0 <= 0 && w1 <= 0 && c <= 0);
                    if (in) put(row + px, rr, gg, bb2, aaF);
                    w0 += d0dx; w1 += d1dx;
                    rr += drdx; gg += dgdx; bb2 += dbdx; aaF += dadx;
                }
            }
        }
    }

    private static boolean same(boolean pos, double w0, double w1, double area) {
        double c = area - w0 - w1;
        return pos ? (w0 >= 0 && w1 >= 0 && c >= 0) : (w0 <= 0 && w1 <= 0 && c <= 0);
    }

    /** 一行像素的定点混合（非预乘 ARGB，源色分量已是 0..255）。 */
    private void put(int idx, double r, double g, double b, double a) {
        int sa = (int) (a + 0.5);
        if (sa <= 0) return;
        if (sa > 255) sa = 255;
        int sr = (int) (r + 0.5), sg = (int) (g + 0.5), sb = (int) (b + 0.5);
        if (sr < 0) sr = 0; else if (sr > 255) sr = 255;
        if (sg < 0) sg = 0; else if (sg > 255) sg = 255;
        if (sb < 0) sb = 0; else if (sb > 255) sb = 255;
        int d = backBuf[idx];
        int na = 255 - sa;
        int orr = (sr * sa + ((d >>> 16) & 255) * na) / 255;
        int ogg = (sg * sa + ((d >>> 8) & 255) * na) / 255;
        int obb = (sb * sa + (d & 255) * na) / 255;
        backBuf[idx] = 0xFF000000 | (orr << 16) | (ogg << 8) | obb;
    }    private void drawTile(int idx, double t, double aspect,
                          double lax, double lay, double laz,
                          double lbx, double lby, double lbz) {

        // 4 个角各自取波场高度后投影
        for (int k = 0; k < 4; k++) {
            double gx = tVx[idx * 4 + k];
            double gz = tVz[idx * 4 + k];
            field(gx, gz, t);
            if (!inFront(gx, fh, gz)) return;
            gxs[k] = gx;
            gzs[k] = gz;
            ph[k] = fh;
            sx[k] = projectX(gx, fh, gz, aspect);
            sy[k] = projectY(gx, fh, gz, aspect);
        }

        double minX = Math.min(Math.min(sx[0], sx[1]), Math.min(sx[2], sx[3]));
        double maxX = Math.max(Math.max(sx[0], sx[1]), Math.max(sx[2], sx[3]));
        double minY = Math.min(Math.min(sy[0], sy[1]), Math.min(sy[2], sy[3]));
        double maxY = Math.max(Math.max(sy[0], sy[1]), Math.max(sy[2], sy[3]));
        double w = viewW, h = viewH;
        if (maxX < 0 || minX > w || maxY < 0 || minY > h) return;

        double cx = tCx[idx], cz = tCz[idx];
        field(cx, cz, t);
        double cy = fh;
        double gcX = fgx, gcZ = fgz;

        // n0 = normalize(-dh/dx, 1, -dh/dz)
        double n0x = -gcX, n0y = 1.0, n0z = -gcZ;
        double n0l = Math.sqrt(n0x * n0x + 1.0 + n0z * n0z);
        n0x /= n0l; n0y /= n0l; n0z /= n0l;

        // 切线基：tx0 = normalize(1, dh/dx, 0)，tz = normalize(cross(tx, n0))，tx = cross(n0, tz)
        double t0x = 1.0, t0y = gcX, t0z = 0.0;
        double t0l = Math.sqrt(t0x * t0x + t0y * t0y + 1e-12);
        t0x /= t0l; t0y /= t0l; t0z /= t0l;
        double tzx = t0y * n0z - t0z * n0y;
        double tzy = t0z * n0x - t0x * n0z;
        double tzz = t0x * n0y - t0y * n0x;
        double tzl = Math.sqrt(tzx * tzx + tzy * tzy + tzz * tzz);
        if (tzl < 1e-6) tzl = 1e-6;
        tzx /= tzl; tzy /= tzl; tzz /= tzl;
        double txx = n0y * tzz - n0z * tzy;
        double txy = n0z * tzx - n0x * tzz;
        double txz = n0x * tzy - n0y * tzx;
        double txl = Math.sqrt(txx * txx + txy * txy + txz * txz);
        if (txl < 1e-6) txl = 1e-6;
        txx /= txl; txy /= txl; txz /= txl;

        // 视线
        double vx = -cx, vy = eyeY - cy, vz = eyeZ - cz;
        double vl = Math.sqrt(vx * vx + vy * vy + vz * vz);
        vx /= vl; vy /= vl; vz /= vl;

        // 两盏灯
        double dax = lax - cx, day = lay - cy, daz = laz - cz;
        double dal = Math.sqrt(dax * dax + day * day + daz * daz);
        dax /= dal; day /= dal; daz /= dal;
        double fa = 1.0 / (1.0 + dal * dal * 0.02);

        double dbx = lbx - cx, dby = lby - cy, dbz = lbz - cz;
        double dbl = Math.sqrt(dbx * dbx + dby * dby + dbz * dbz);
        dbx /= dbl; dby /= dbl; dbz /= dbl;
        double fb = 1.0 / (1.0 + dbl * dbl * 0.02);

        double ndv = clamp01(n0x * vx + n0y * vy + n0z * vz);
        double fresnel = 0.04 + 0.96 * Math.pow(1.0 - ndv, 5.0);

        // 距离淡出
        double dist = Math.sqrt(cx * cx + (eyeY - cy) * (eyeY - cy) + (eyeZ - cz) * (eyeZ - cz));
        double fade = 1.0 - smoother((dist - RANGE_NEAR) / (RANGE_FAR - RANGE_NEAR));
        // 远处已经淡到看不出来，直接不画——这一刀砍掉了最多的无效绘制
        if (fade <= 0.10) return;

        double alpha = fade * OPACITY;

        double tileW = Math.max(maxX - minX, maxY - minY);
        // 屏幕上只剩几像素的砖，画了也看不出缝，纯烧 CPU
        if (tileW < 12.0) return;

        // 砖面的穹顶（bulge）：中心吃正法线最亮，越靠边法线越倒向侧面。
        // 用一圈径向渐变铺出来，比切成小块平滑得多——切块会在砖内留下斜向硬边。
        colorOf(0, 0, n0x, n0y, n0z, txx, txy, txz, tzx, tzy, tzz,
                vx, vy, vz, dax, day, daz, fa, dbx, dby, dbz, fb, fresnel);
        double midR = cR, midG = cG, midB = cB;

        // 边沿：edge≈1 的遮挡 + 沿口高光
        colorOf(0.47, 0.47, n0x, n0y, n0z, txx, txy, txz, tzx, tzy, tzz,
                vx, vy, vz, dax, day, daz, fa, dbx, dby, dbz, fb, fresnel);
        double edgeR = cR, edgeG = cG, edgeB = cB;

        double ccx = (sx[0] + sx[1] + sx[2] + sx[3]) * 0.25;
        double ccy = (sy[0] + sy[1] + sy[2] + sy[3]) * 0.25;

        // 砖缝：先在整块范围铺一层近黑的缝色，再把砖面缩一点盖上去，露出的那一圈就是砖缝。
        // 用底透出的做法在缝宽上更均匀，也比 Marlin 的 strokePolygon 便宜得多。
        double hi = 1.75, lo = 0.55;
        // 近砖 2×2 采样抗锯齿；远砖砖本身就小，单点采样足够，边由深色砖缝压住
        boolean aa = tileW >= 42.0;
        // 远处小砖的缝在缩略后不足一像素，底衬画了也看不见，直接省掉（约四成绘制量）
        if (tileW >= 16.0) {
            int seam = shade(edgeR * 0.10, edgeG * 0.10, edgeB * 0.10, Math.min(1.0, alpha * 1.5));
            tri(sx[0], sy[0], seam, sx[1], sy[1], seam, sx[2], sy[2], seam, aa);
            tri(sx[0], sy[0], seam, sx[2], sy[2], seam, sx[3], sy[3], seam, aa);
        }

        // 砖面渐变：官网是 LinearGradient(1,0,0,1,proportional=true)，坐标相对砖自己的包围盒，
        // 即从这砖的右上角亮到左下角暗。用整幅画布尺寸会退化成"按屏幕位置取色"，整体就发灰。
        double seamPx0 = Math.min(1.6, Math.max(0.8, tileW * 0.030));
        double shrink0 = 1.0 - (seamPx0 * 2.0) / Math.max(tileW, 1.0);
        if (shrink0 < 0.55) shrink0 = 0.55;

        // 小砖上四段渐变看不出来（差不到 3 个色阶），用单色填充走 flat 快路径
        if (tileW < 22.0) {
            int fc = shade(midR * hi + 0.012, midG * hi + 0.010, midB * hi + 0.016, alpha);
            for (int k = 0; k < 4; k++) {
                qx[k] = ccx + (sx[k] - ccx) * shrink0;
                qy[k] = ccy + (sy[k] - ccy) * shrink0;
            }
            tri(qx[0], qy[0], fc, qx[1], qy[1], fc, qx[2], qy[2], fc, aa);
            tri(qx[0], qy[0], fc, qx[2], qy[2], fc, qx[3], qy[3], fc, aa);
            drawnTiles++;
            return;
        }

        double bw = Math.max(1e-6, maxX - minX);
        double bh = Math.max(1e-6, maxY - minY);
        double d2 = bw * bw + bh * bh;

        int s0 = shade(midR * hi + 0.012, midG * hi + 0.010, midB * hi + 0.016, alpha);
        int s1 = shade((midR + edgeR) * 0.5 * 1.15, (midG + edgeG) * 0.5 * 1.15,
                (midB + edgeB) * 0.5 * 1.15, alpha);
        int s2 = shade(edgeR * lo * 1.4, edgeG * lo * 1.4, edgeB * lo * 1.4, alpha);
        int s3 = shade(edgeR * lo * 0.7, edgeG * lo * 0.7, edgeB * lo * 0.7, alpha);

        double seamPx = Math.min(1.6, Math.max(0.8, tileW * 0.030));
        double shrink = 1.0 - (seamPx * 2.0) / Math.max(tileW, 1.0);
        if (shrink < 0.55) shrink = 0.55;
        for (int k = 0; k < 4; k++) {
            qx[k] = ccx + (sx[k] - ccx) * shrink;
            qy[k] = ccy + (sy[k] - ccy) * shrink;
            cc[k] = ramp((bw * (maxX - qx[k]) + bh * (qy[k] - minY)) / d2, s0, s1, s2, s3);
        }
        tri(qx[0], qy[0], cc[0], qx[1], qy[1], cc[1], qx[2], qy[2], cc[2], aa);
        tri(qx[0], qy[0], cc[0], qx[2], qy[2], cc[2], qx[3], qy[3], cc[3], aa);
        drawnTiles++;
    }

    private static double mix(double a, double b, double t) {
        return a + (b - a) * t;
    }

    /** 把 4 个角按给定比例朝中心收一点，作为砖面（留出砖缝的宽度）。 */
    private void inset(double ratio) {
        double ccx = (sx[0] + sx[1] + sx[2] + sx[3]) * 0.25;
        double ccy = (sy[0] + sy[1] + sy[2] + sy[3]) * 0.25;
        for (int k = 0; k < 4; k++) {
            qx[k] = ccx + (sx[k] - ccx) * ratio;
            qy[k] = ccy + (sy[k] - ccy) * ratio;
        }
    }

    // 着色结果
    private double cR, cG, cB, cA;

    /**
     * 照抄官网片元着色器的 else 分支（lightMode = false，即 backlit 加法光）。
     *
     * @param lx lz 该点在本砖里的局部坐标（-0.5..0.5）
     */
    private void colorOf(double lx, double lz,
                         double n0x, double n0y, double n0z,
                         double txx, double txy, double txz,
                         double tzx, double tzy, double tzz,
                         double vx, double vy, double vz,
                         double dax, double day, double daz, double fa,
                         double dbx, double dby, double dbz, double fb,
                         double fresnel) {

        double c = Math.cos(ANGLE), s = Math.sin(ANGLE);

        // local → dd / d / outward
        double adx = Math.abs(lx), adz = Math.abs(lz);
        double ddx = adx - (HALF - ROUND * HALF);
        double ddz = adz - (HALF - ROUND * HALF);
        double mx = Math.max(ddx, 0.0), mz = Math.max(ddz, 0.0);
        double d = Math.sqrt(mx * mx + mz * mz) + Math.min(Math.max(ddx, ddz), 0.0);

        double ox, oz;
        if (ddx > 0 || ddz > 0) {
            double ll = Math.sqrt(ddx * ddx + ddz * ddz);
            if (ll < 1e-6) { ox = 0; oz = 0; } else { ox = ddx / ll; oz = ddz / ll; }
        } else if (ddx > ddz) {
            ox = lx < 0 ? -1 : 1; oz = 0;
        } else {
            ox = 0; oz = lz < 0 ? -1 : 1;
        }

        double edge = clamp01((d + BEVEL_W) / BEVEL_W);
        double alen = Math.sqrt(lx * lx + lz * lz);
        double dome = BULGE * 0.5 * alen / Math.max(HALF, 1e-3);
        double theta = edge * edge * THETA_SCALE + dome;

        // outward / dome 方向转回地面空间：transpose(toTile) * v = (c*x - s*z, s*x + c*z)
        double ogx = c * ox - s * oz;
        double ogz = s * ox + c * oz;
        double dgx2, dgz2;
        if (alen < 1e-6) {
            dgx2 = 0; dgz2 = 0;
        } else {
            double nlx = lx / alen, nlz = lz / alen;
            dgx2 = c * nlx - s * nlz;
            dgz2 = s * nlx + c * nlz;
        }
        double bx = txx * (dgx2 + (ogx - dgx2) * edge) + tzx * (dgz2 + (ogz - dgz2) * edge);
        double by = txy * (dgx2 + (ogx - dgx2) * edge) + tzy * (dgz2 + (ogz - dgz2) * edge);
        double bz = txz * (dgx2 + (ogx - dgx2) * edge) + tzz * (dgz2 + (ogz - dgz2) * edge);
        double bl = Math.sqrt(bx * bx + by * by + bz * bz);
        if (bl < 1e-6) bl = 1e-6;
        bx /= bl; by /= bl; bz /= bl;

        double ct = Math.cos(theta), st = Math.sin(theta);
        double nx = n0x * ct + bx * st;
        double ny = n0y * ct + by * st;
        double nz = n0z * ct + bz * st;
        double nl = Math.sqrt(nx * nx + ny * ny + nz * nz);
        nx /= nl; ny /= nl; nz /= nl;

        // half 向量
        double hax = dax + vx, hay = day + vy, haz = daz + vz;
        double hal = Math.sqrt(hax * hax + hay * hay + haz * haz);
        if (hal < 1e-6) hal = 1e-6;
        double ndhA = clamp01((nx * hax + ny * hay + nz * haz) / hal);
        double hbx = dbx + vx, hby = dby + vy, hbz = dbz + vz;
        double hbl = Math.sqrt(hbx * hbx + hby * hby + hbz * hbz);
        if (hbl < 1e-6) hbl = 1e-6;
        double ndhB = clamp01((nx * hbx + ny * hby + nz * hbz) / hbl);

        double specA = powi(ndhA, 34) * SHINE_NORM;
        double specB = powi(ndhB, 34) * SHINE_NORM;
        double sheenA = powi(ndhA, 8);
        double sheenB = powi(ndhB, 8);

        double diffA = Math.max(nx * dax + ny * day + nz * daz, 0);
        double diffB = Math.max(nx * dbx + ny * dby + nz * dbz, 0);

        // rim = exp((dot(reflect(-v,n), normalize(0.15,0.55,-1)) - 1) * 6)
        double rx = -vx - 2 * (nx * -vx + ny * -vy + nz * -vz) * nx;
        double ry = -vy - 2 * (nx * -vx + ny * -vy + nz * -vz) * ny;
        double rz = -vz - 2 * (nx * -vx + ny * -vy + nz * -vz) * nz;
        double rimDirL = Math.sqrt(0.15 * 0.15 + 0.55 * 0.55 + 1.0);
        double rim = Math.exp(((rx * 0.15 + ry * 0.55 + rz * -1.0) / rimDirL - 1.0) * 6.0);

        double edgeLight = edge * edge;
        double occ = 1.0 - 0.65 * edgeLight;

        double lr = bodyR * 0.25;
        double lg = bodyG * 0.25;
        double lb = bodyB * 0.25;
        lr += bodyR * (AR * diffA * fa + SR * diffB * fb) * 14.0;
        lg += bodyG * (AG * diffA * fa + SG * diffB * fb) * 14.0;
        lb += bodyB * (AB * diffA * fa + SB * diffB * fb) * 14.0;

        double specW = 0.55 + 1.6 * edgeLight;
        lr += AR * (specA * specW + sheenA * 0.3) * fa * 9.0 * GLOSS;
        lg += AG * (specA * specW + sheenA * 0.3) * fa * 9.0 * GLOSS;
        lb += AB * (specA * specW + sheenA * 0.3) * fa * 9.0 * GLOSS;
        lr += SR * (specB * specW + sheenB * 0.3) * fb * 9.0 * GLOSS;
        lg += SG * (specB * specW + sheenB * 0.3) * fb * 9.0 * GLOSS;
        lb += SB * (specB * specW + sheenB * 0.3) * fb * 9.0 * GLOSS;

        // mix(second, white, 0.4)
        double mr = SR + (1.0 - SR) * 0.4;
        double mg = SG + (1.0 - SG) * 0.4;
        double mb = SB + (1.0 - SB) * 0.4;
        double rimW = rim * fresnel * 0.35 * GLOSS;
        lr += mr * rimW;
        lg += mg * rimW;
        lb += mb * rimW;

        lr *= occ;
        lg *= occ;
        lb *= occ;

        lr *= BRIGHTNESS;
        lg *= BRIGHTNESS;
        lb *= BRIGHTNESS;

        cR = 1.0 - Math.exp(-lr * 1.1);
        cG = 1.0 - Math.exp(-lg * 1.1);
        cB = 1.0 - Math.exp(-lb * 1.1);
        cA = 1.0;
    }

    /**
     * 官网 body::before 的顶部紫光：
     * {@code inset:-20% 0 auto 0; height:820px; background:radial-gradient(58% 62% at 50% 0%, rgba(115,62,111,.52), transparent 72%)}。
     * 元素高 820，中心落在元素顶端（屏幕 y = -0.2*窗口高），所以光晕整体压在首屏上半部分。
     */
    private void topGlow(double w, double h) {
        // 紫光是静态的——官网把它做成固定的 body::before，不随时间变化。
        // 之前每帧都用 RadialGradient 重画一遍，等于每帧白烧一次大面积渐变光栅化，
        // 改成一次性预渲染成位图，之后每帧只剩一次 drawImage 合成，几乎零成本。
        if (glowImg == null || Math.abs(glowW - w) > 0.5 || Math.abs(glowH - h) > 0.5) {
            buildGlow(w, h);
        }
        if (glowImg != null) gc.drawImage(glowImg, 0, 0);
    }

    private void buildGlow(double w, double h) {
        int iw = Math.max(1, (int) Math.round(w));
        int ih = Math.max(1, (int) Math.round(h));
        // canvas 已是 RENDER_SCALE 缩过的坐标系，逻辑尺寸在这里要乘回去
        double cx = w * 0.5;
        double cy = -0.2 * h;
        double rx = 0.58 * w;
        double ry = 0.62 * 820.0 * RENDER_SCALE;
        if (rx < 1 || ry < 1) { glowImg = null; return; }

        int[] buf = new int[iw * ih];
        for (int y = 0; y < ih; y++) {
            double dy = (y + 0.5 - cy) / ry;
            double dy2 = dy * dy;
            int base = y * iw;
            for (int x = 0; x < iw; x++) {
                double dx = (x + 0.5 - cx) / rx;
                double a = glowAlpha(Math.sqrt(dx * dx + dy2));
                if (a <= 0.0005) continue;
                buf[base + x] = (((int) Math.round(a * 255)) << 24) | (115 << 16) | (62 << 8) | 111;
            }
        }
        WritableImage img = new WritableImage(iw, ih);
        img.getPixelWriter().setPixels(0, 0, iw, ih,
                PixelFormat.getIntArgbInstance(), buf, 0, iw);
        glowImg = img;
        glowW = w;
        glowH = h;
    }

    // 与官网 bgGlow 的 0 / .45 / .78 / 1 四档线性衰减一致
    private static double glowAlpha(double d) {
        if (d >= 1.0) return 0.0;
        if (d < 0.45) return 0.52 + (0.24 - 0.52) * (d / 0.45);
        if (d < 0.78) return 0.24 + (0.05 - 0.24) * ((d - 0.45) / 0.33);
        return 0.05 * (1.0 - (d - 0.78) / 0.22);
    }

    // ---------------------------------------------------------------- 数学

    private static double powi(double x, int n) {
        double r = 1.0, b = x;
        while (n > 0) {
            if ((n & 1) != 0) r *= b;
            b *= b;
            n >>= 1;
        }
        return r;
    }

    private static double smoother(double x) {
        double v = clamp01(x);
        return v * v * v * (v * (v * 6 - 15) + 10);
    }

    private static double smoothstep(double a, double b, double x) {
        double t = clamp01((x - a) / (b - a));
        return t * t * (3 - 2 * t);
    }

    private static double clamp01(double v) {
        if (v < 0) return 0;
        if (v > 1) return 1;
        if (Double.isNaN(v)) return 0;
        return v;
    }
}
