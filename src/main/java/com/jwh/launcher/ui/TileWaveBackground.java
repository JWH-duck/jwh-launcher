package com.jwh.launcher.ui;

import javafx.animation.AnimationTimer;
import javafx.scene.Scene;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.RadialGradient;
import javafx.scene.paint.Stop;
import javafx.stage.Stage;
import javafx.stage.Window;

/**
 * 官网首屏那片「会波动的地砖」的 JavaFX 复刻。
 *
 * <p>官网 jwhl.top 首页用 WebGL 渲染（AcidSquares）：一片旋转的地砖铺在地面上，
 * 地面高度由三路正弦叠加成缓慢起伏的波场，两盏灯从后方扫过，砖面按法线吃漫反射、
 * 砖沿吃高光，远处按距离淡出。JavaFX 没有 WebGL，这里用 Canvas 2D 按同样的数学
 * 逐砖做透视投影 + 逐砖光照，视觉上对齐官网，参数全部照抄官网的实参。</p>
 *
 * <p>性能：每次尺寸变化重建一次「可见砖」缓存（约 300~600 块），每帧只遍历这批砖，
 * 每块 4 个顶点各自取波场高度后投影，因此不会随窗口变大而线性掉帧。</p>
 */
public final class TileWaveBackground extends Region {

    // ---- 官网 AcidSquares 实参（改动这里即可调整观感）----
    private static final double TILE = 1.2 * 0.49;              // 官网 tileSize 0.45，按窗口折到 0.588
    private static final double TILE_ANGLE = 41.0;              // 官网直接把这个数当弧度用
    private static final double WAVES = 0.15;
    private static final double SWELL_AMP = 1.3 * WAVES;        // 振幅 ≈ 0.195
    private static final double SWELL_FREQ = 1.9 / 2.15;        // 波长系数 ≈ 0.884
    private static final double FOV = 0.8;
    private static final double CAM_DIST = 8.0;
    private static final double PITCH = 1.5 - 0.7 * 1.26;       // tilt 0.7
    private static final double TARGET_Z = -3.0;
    private static final double GLOSS = 0.3;
    private static final double SHINE = 10.0 + (90.0 - 10.0) * GLOSS;
    private static final double OPACITY = 0.6;
    private static final double BRIGHTNESS = 1.38;
    // 背光双灯：LIGHTING.backlit = [[6,1.6,-15,5,3], [-7,1.4,-13,5,3]]
    private static final double LIGHT_A_X = 6.0, LIGHT_A_Y = 1.6, LIGHT_A_Z = -15.0;
    private static final double LIGHT_B_X = -7.0, LIGHT_B_Y = 1.4, LIGHT_B_Z = -13.0;

    /** 地平线以下先铺这层底色，跟官网 body 的 --bg 一致。 */
    private static final Color BASE = Color.web("#120a1b");
    /** 砖体基色 #270326。 */
    private static final double C_R = 0x27 / 255.0, C_G = 0x03 / 255.0, C_B = 0x26 / 255.0;
    /** accentColor #ff4fb8 与 secondaryColor #4b00c0。 */
    private static final double AR = 0xFF / 255.0, AG = 0x4F / 255.0, AB = 0xB8 / 255.0;
    private static final double SR = 0x4B / 255.0, SG = 0x00 / 255.0, SB = 0xC0 / 255.0;

    // 这层波动本身很慢（官网 period 以秒计），22fps 肉眼看不出差别，
    // 但每帧少画一半次数，整机 CPU 占用能降下来一大截。
    private static final double FRAME_MS = 56;
    /** 淡出到这个值以下的砖直接不画（远处本来就看不清，省掉大量 fill/stroke）。 */
    private static final double CULL_FADE = 0.09;
    /** 砖缝只在前景画，远处砖缝会被淡出吃掉，画了也看不见。 */
    private static final double SEAM_FADE = 0.5;

    private final Canvas canvas = new Canvas();
    private final GraphicsContext gc = canvas.getGraphicsContext2D();

    // 相机：位置固定，只在构造时算一次
    private final double eyeY;
    private final double eyeZ;
    private final double cosP;
    private final double sinP;

    // 可见砖缓存（地面坐标，每砖 1 个中心 + 4 个顶点）
    private double[] tileCx = new double[0];
    private double[] tileCz = new double[0];
    private double[] tileVx = new double[0];
    private double[] tileVz = new double[0];
    private int tileCount;

    // 每帧复用的顶点缓冲，避免高频分配
    private final double[] px = new double[4];
    private final double[] py = new double[4];
    // 砖面向内收半像素后的顶点（相邻两块各让出半像素，拼成一条 1px 的细暗线）
    private final double[] qx = new double[4];
    private final double[] qy = new double[4];

    private AnimationTimer timer;
    private long startNanos = 0L;
    private long lastFrameNanos = 0L;
    private double lastW = -1, lastH = -1;

    // 波场求值结果（h 与梯度）
    private double fH, fGx, fGz;

    public TileWaveBackground() {
        getChildren().add(canvas);
        setMouseTransparent(true);

        eyeY = Math.sin(PITCH) * CAM_DIST;
        eyeZ = TARGET_Z + Math.cos(PITCH) * CAM_DIST;
        cosP = Math.cos(PITCH);
        sinP = Math.sin(PITCH);

        sceneProperty().addListener((o, ov, nv) -> syncRunning());
        visibleProperty().addListener((o, ov, nv) -> syncRunning());
    }

    @Override
    protected void layoutChildren() {
        double w = Math.max(1, getWidth());
        double h = Math.max(1, getHeight());
        canvas.relocate(0, 0);
        canvas.setWidth(w);
        canvas.setHeight(h);
        if (Math.abs(w - lastW) > 0.5 || Math.abs(h - lastH) > 0.5) {
            lastW = w;
            lastH = h;
            rebuild();
            drawOnce();
        }
    }

    // ------------------------------------------------------------ 运行控制

    /** 进出页面自动开关：节点离开场景就停表，回到场景继续。 */
    private void syncRunning() {
        boolean on = getScene() != null && isVisible();
        if (on) {
            if (timer == null) {
                if (startNanos == 0L) startNanos = System.nanoTime();
                timer = new AnimationTimer() {
                    @Override
                    public void handle(long now) {
                        if (lastFrameNanos != 0L && (now - lastFrameNanos) < FRAME_MS * 1_000_000L) return;
                        lastFrameNanos = now;
                        if (isWindowHidden()) return;
                        drawOnce();
                    }
                };
                timer.start();
            }
        } else if (timer != null) {
            timer.stop();
            timer = null;
            lastFrameNanos = 0L;
        }
    }

    private void drawOnce() {
        if (startNanos == 0L) startNanos = System.nanoTime();
        double t = (System.nanoTime() - startNanos) / 1e9;
        render(t);
    }

    /** 窗口最小化 / 被隐藏时不再重绘，避免在后台白烧 CPU。 */
    private boolean isWindowHidden() {
        Scene sc = getScene();
        if (sc == null) return true;
        Window win = sc.getWindow();
        if (win == null) return false;
        return win instanceof Stage st && st.isIconified();
    }

    // ------------------------------------------------------------ 砖网格

    /**
     * 按当前画布尺寸重建可见砖列表。
     *
     * <p>先在够覆盖视锥的地面矩形里按网格遍历，逐块把中心投到屏幕上做一次粗剔除，
     * 只有落在画布（含外扩余量）里的砖才进缓存，后续每帧只算这些砖。</p>
     */
    private void rebuild() {
        double w = canvas.getWidth(), h = canvas.getHeight();
        if (w < 4 || h < 4) {
            tileCount = 0;
            return;
        }
        double aspect = w / h;
        double c = Math.cos(TILE_ANGLE), s = Math.sin(TILE_ANGLE);

        // 覆盖视锥的地面范围（相机固定，取实测需要的上下界再放余量）
        double gx0 = -20, gx1 = 20, gz0 = -26, gz1 = 6;

        // p → q 的旋转反向，先求包围盒，减少无用的网格遍历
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
        double[] cxs = new double[cap];
        double[] czs = new double[cap];
        double[] vxs = new double[cap * 4];
        double[] vzs = new double[cap * 4];
        int n = 0;

        double margin = 40;
        for (int i = i0; i <= i1; i++) {
            for (int j = j0; j <= j1; j++) {
                // q 空间格子 4 个角 → 地面坐标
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

                // 中心粗投影（按 y=0）决定是否值得进缓存
                double sx = projectX(mx, 0, mz, aspect);
                double sy = projectY(mx, 0, mz, aspect);
                if (sx < -margin || sx > w + margin || sy < -margin || sy > h + margin) continue;
                if (!inFront(mx, 0, mz)) continue;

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

        tileCx = cxs;
        tileCz = czs;
        tileVx = vxs;
        tileVz = vzs;
        tileCount = n;
    }

    // ------------------------------------------------------------ 波场

    /**
     * 官网 FIELD 里的 swell：三路正弦叠加，返回高度并记下梯度。
     */
    private void field(double gx, double gz, double t) {
        double f = SWELL_FREQ;
        double k1x = 0.19 * f, k1y = 0.11 * f;
        double k2x = -0.09 * f, k2y = 0.23 * f;
        double k3x = 0.29 * f, k3y = -0.17 * f;
        double a1 = gx * k1x + gz * k1y + t * 0.55;
        double a2 = gx * k2x + gz * k2y - t * 0.42 + 1.3;
        double a3 = gx * k3x + gz * k3y + t * 0.74 + 2.1;
        double hh = 0.55 * Math.sin(a1) + 0.4 * Math.sin(a2) + 0.22 * Math.sin(a3);
        double ggx = 0.55 * Math.cos(a1) * k1x + 0.4 * Math.cos(a2) * k2x + 0.22 * Math.cos(a3) * k3x;
        double ggz = 0.55 * Math.cos(a1) * k1y + 0.4 * Math.cos(a2) * k2y + 0.22 * Math.cos(a3) * k3y;
        fH = hh * SWELL_AMP;
        fGx = ggx * SWELL_AMP;
        fGz = ggz * SWELL_AMP;
    }

    // ------------------------------------------------------------ 投影

    private boolean inFront(double gx, double gy, double gz) {
        double dy = gy - eyeY, dz = gz - eyeZ;
        // forward = (0, -sinP, -cosP)，相机前方深度就是 d·forward
        double camZ = -dy * sinP - dz * cosP;
        return camZ > 0.2;
    }

    private double projectX(double gx, double gy, double gz, double aspect) {
        double dy = gy - eyeY, dz = gz - eyeZ;
        double cx = gx;                                    // right = (1,0,0)
        double camZ = -dy * sinP - dz * cosP;
        double focal = 1.0 / Math.tan(FOV * 0.5);
        double ndc = (focal / aspect) * cx / camZ;
        return (ndc * 0.5 + 0.5) * canvas.getWidth();
    }

    private double projectY(double gx, double gy, double gz, double aspect) {
        double dy = gy - eyeY, dz = gz - eyeZ;
        double cy = dy * cosP - dz * sinP;                  // up
        double camZ = -dy * sinP - dz * cosP;
        double focal = 1.0 / Math.tan(FOV * 0.5);
        double ndc = focal * cy / camZ;
        return (0.5 - ndc * 0.5) * canvas.getHeight();
    }

    // ------------------------------------------------------------ 渲染

    private void render(double t) {
        double w = canvas.getWidth(), h = canvas.getHeight();
        if (w < 4 || h < 4) return;
        double aspect = w / h;

        gc.setGlobalAlpha(1.0);
        gc.setFill(BASE);
        gc.fillRect(0, 0, w, h);
        // 官网的紫光是页面底层的 CSS 渐变，砖块 canvas 以 opacity 0.6 半透明叠在上面，
        // 所以光必须画在砖块之前，让砖层透出光来；画在最后会把砖块整片糊掉。
        overlayGlow(w, h);
        if (tileCount == 0) return;

        // 两盏灯缓慢游走，让高光扫过砖面
        double orbit = t * 0.18;
        double lax = LIGHT_A_X + Math.sin(orbit * 0.7) * 5.0;
        double lay = LIGHT_A_Y + 0.6;
        double laz = TARGET_Z + LIGHT_A_Z + Math.cos(orbit * 0.5) * 4.0;
        double lbx = LIGHT_B_X + Math.cos(orbit * 0.6) * 3.0;
        double lby = LIGHT_B_Y + 0.6;
        double lbz = TARGET_Z + LIGHT_B_Z + Math.sin(orbit * 0.45) * 4.0;

        double focal = 1.0 / Math.tan(FOV * 0.5);
        double luma = 0.299 * C_R + 0.587 * C_G + 0.114 * C_B;
        double bodyR = luma + (C_R - luma) * 0.35 + 0.02;
        double bodyG = luma + (C_G - luma) * 0.35 + 0.02;
        double bodyB = luma + (C_B - luma) * 0.35 + 0.02;

        double norm = (SHINE + 8.0) / 60.0;
        double farRange = 34.0, nearRange = farRange * 0.42;

        gc.setLineWidth(1.0);

        for (int i = 0; i < tileCount; i++) {
            // 顶点各自取波场高度 → 砖块随波变形
            boolean ok = true;
            for (int k = 0; k < 4; k++) {
                double gx = tileVx[i * 4 + k];
                double gz = tileVz[i * 4 + k];
                field(gx, gz, t);
                double gy = fH;
                if (!inFront(gx, gy, gz)) { ok = false; break; }
                double dy = gy - eyeY, dz = gz - eyeZ;
                double camZ = -dy * sinP - dz * cosP;
                px[k] = ((focal / aspect) * gx / camZ * 0.5 + 0.5) * w;
                py[k] = (0.5 - focal * (dy * cosP - dz * sinP) / camZ * 0.5) * h;
            }
            if (!ok) continue;

            // 屏幕外整块跳过
            double minX = Math.min(Math.min(px[0], px[1]), Math.min(px[2], px[3]));
            double maxX = Math.max(Math.max(px[0], px[1]), Math.max(px[2], px[3]));
            double minY = Math.min(Math.min(py[0], py[1]), Math.min(py[2], py[3]));
            double maxY = Math.max(Math.max(py[0], py[1]), Math.max(py[2], py[3]));
            if (maxX < 0 || minX > w || maxY < 0 || minY > h) continue;

            // 中心：法线 + 光照
            double cxw = tileCx[i], czw = tileCz[i];
            field(cxw, czw, t);
            double cyw = fH;
            double nx = -fGx, ny = 1.0, nz = -fGz;
            // 每块砖给一点确定性的法线扰动：官网靠逐像素 dome 让高光碎成一块一块，
            // 单色填充只能补这一手，否则相邻砖亮度一致会连成一条亮带。
            nx += (hash(cxw, czw) - 0.5) * 0.09;
            nz += (hash(czw, cxw) - 0.5) * 0.09;
            double nl = Math.sqrt(nx * nx + ny * ny + nz * nz);
            nx /= nl; ny /= nl; nz /= nl;

            double vx = -cxw, vy = eyeY - cyw, vz = eyeZ - czw;
            double vl = Math.sqrt(vx * vx + vy * vy + vz * vz);
            vx /= vl; vy /= vl; vz /= vl;

            // 一点到两盏灯
            double dax = lax - cxw, day = lay - cyw, daz = laz - czw;
            double dal = Math.sqrt(dax * dax + day * day + daz * daz);
            dax /= dal; day /= dal; daz /= dal;
            double fa = 1.0 / (1.0 + dal * dal * 0.02);
            double diffA = Math.max(nx * dax + ny * day + nz * daz, 0);

            double dbx = lbx - cxw, dby = lby - cyw, dbz = lbz - czw;
            double dbl = Math.sqrt(dbx * dbx + dby * dby + dbz * dbz);
            dbx /= dbl; dby /= dbl; dbz /= dbl;
            double fb = 1.0 / (1.0 + dbl * dbl * 0.02);
            double diffB = Math.max(nx * dbx + ny * dby + nz * dbz, 0);

            // half 向量与高光
            double hax = dax + vx, hay = day + vy, haz = daz + vz;
            double hal = Math.sqrt(hax * hax + hay * hay + haz * haz);
            if (hal < 1e-6) hal = 1e-6;
            double ndhA = Math.max((nx * hax + ny * hay + nz * haz) / hal, 0);
            double hbx = dbx + vx, hby = dby + vy, hbz = dbz + vz;
            double hbl = Math.sqrt(hbx * hbx + hby * hby + hbz * hbz);
            if (hbl < 1e-6) hbl = 1e-6;
            double ndhB = Math.max((nx * hbx + ny * hby + nz * hbz) / hbl, 0);
            double specA = Math.pow(ndhA, SHINE) * norm;
            double specB = Math.pow(ndhB, SHINE) * norm;
            double sheenA = Math.pow(ndhA, 8.0);
            double sheenB = Math.pow(ndhB, 8.0);

            // 距离淡出
            double dist = Math.sqrt(cxw * cxw + (eyeY - cyw) * (eyeY - cyw) + (eyeZ - czw) * (eyeZ - czw));
            double fade = 1.0 - smoother((dist - nearRange) / Math.max(farRange - nearRange, 1e-3));
            if (fade <= CULL_FADE) continue;

            // 砖面：edge = 0
            colorFor(bodyR, bodyG, bodyB, diffA, fa, diffB, fb,
                    specA, specB, sheenA, sheenB, 0.0);
            // 官网的砖面亮度每块都不一样（微观起伏各不同），
            // 逐块给一个有正有负的固定偏移，整片才有「一格一格」的斑驳感。
            double tint = 0.94 + hash(cxw * 3.1, czw * 1.7) * 0.12;
            // 官网砖面的通道特征：绿通道几乎恒定在 11~14，红/蓝随亮度线性走，
            // 蓝 ≈ 1.45 × 红。直接按这个比例合成，才不会像我之前那样偏灰。
            double lr = clamp01(tone(cR));
            double lg = clamp01(tone(cG));
            double lb = clamp01(tone(cB));
            double lum = (lr * 0.45 + lb * 0.55) * tint;
            // 官网整片是「上亮下暗」，近处那排砖不会比顶上更亮。这里按屏幕高度再压一道，
            // 免得不靠灯的那几排因为离相机近反而更亮。
            double ccx = (px[0] + px[1] + px[2] + px[3]) * 0.25;
            double ccy = (py[0] + py[1] + py[2] + py[3]) * 0.25;
            lum *= 1.0 - 0.16 * clamp01(ccy / h);
            // 绿色通道只在粉色灯那一侧才抬起来（官网右下角就是 80,33,78 的粉紫），
            // 紫灯那一侧压到很低（20,11,26 一带），这样两边的色调差异才跟官网一致。
            double fr = clamp01(lum * 0.90 + lg * 0.20 + 0.020);
            double fg = clamp01(lum * 0.22 + lg * 0.16 + 0.010);
            double fb2 = clamp01(lum * 1.24 + lg * 0.30 + 0.032);

            // 官网的实参是 gap: 0 —— 砖与砖是完全紧贴的，砖与砖之间根本没有留白，
            // 所谓「缝」只是每块砖自己边沿那一圈很窄的压暗（shader 里 edge → occlusion）。
            // 所以这里只画两层：整块先铺砖沿色，再内缩半个像素铺砖面，
            // 相邻两块各让出半个像素，才拼出一条 1px 的细暗线。
            // 之前那套「整块下移 0.7px 当厚度 + 砖面中央一块偏移亮斑」，
            // 等于给每块砖描了一圈黑框、中间又点了盏灯，整片就成了方块阵列，
            // 那是方块感的根源，已经整段去掉。
            double edgeFr = clamp01(fr * 0.26);
            double edgeFg = clamp01(fg * 0.26);
            double edgeFb = clamp01(fb2 * 0.32);
            gc.setFill(Color.color(edgeFr, edgeFg, edgeFb, clamp01(fade * OPACITY)));
            gc.fillPolygon(px, py, 4);

            for (int k = 0; k < 4; k++) {
                double ddx = px[k] - ccx, ddy = py[k] - ccy;
                double len = Math.sqrt(ddx * ddx + ddy * ddy);
                double r = len > 2.4 ? (len - 0.85) / len : 0.66;
                qx[k] = ccx + ddx * r;
                qy[k] = ccy + ddy * r;
            }
            gc.setFill(Color.color(fr, fg, fb2, clamp01(fade * OPACITY)));
            gc.fillPolygon(qx, qy, 4);
        }
    }

    // 光照结果放这三个字段里，避免每条砖都 new 一个数组
    private double cR, cG, cB;

    /**
     * 照抄官网 else 分支（backlit）：砖体只留一点点底光，粉/紫两盏灯叠加漫反射与高光，
     * 最后按 edge 做遮挡。edgeLight 传 0 得到砖面色，传 1 得到砖沿色。
     */
    private void colorFor(double bodyR, double bodyG, double bodyB,
                          double diffA, double fa, double diffB, double fb,
                          double specA, double specB, double sheenA, double sheenB,
                          double edge) {
        double edgeLight = edge * edge;
        double occ = 1.0 - (1.0 - 0.35) * edgeLight;

        double r = bodyR * 0.25, g = bodyG * 0.25, b = bodyB * 0.25;
        r += bodyR * (AR * diffA * fa + SR * diffB * fb) * 4.2;
        g += bodyG * (AG * diffA * fa + SG * diffB * fb) * 4.2;
        b += bodyB * (AB * diffA * fa + SB * diffB * fb) * 4.2;

        // 砖面在 shader 里只有中心一小块吃到高光；这里整块只能用单色，
        // 所以面上把高光压到 0.16，砖边靠外层描边提亮（见 render）。
        double specW = 0.16;
        r += AR * (specA * specW + sheenA * 0.3) * fa * 9.0 * GLOSS;
        g += AG * (specA * specW + sheenA * 0.3) * fa * 9.0 * GLOSS;
        b += AB * (specA * specW + sheenA * 0.3) * fa * 9.0 * GLOSS;
        r += SR * (specB * specW + sheenB * 0.3) * fb * 9.0 * GLOSS;
        g += SG * (specB * specW + sheenB * 0.3) * fb * 9.0 * GLOSS;
        b += SB * (specB * specW + sheenB * 0.3) * fb * 9.0 * GLOSS;

        cR = r * occ * BRIGHTNESS;
        cG = g * occ * BRIGHTNESS;
        cB = b * occ * BRIGHTNESS;
    }

    /** 官网的 1 - exp(-x*1.1) 色调映射。 */
    private static double tone(double x) {
        return 1.0 - Math.exp(-x * 1.1);
    }

    /** 顶部那团紫光，对齐官网 body::before 的径向渐变。 */
    private void overlayGlow(double w, double h) {
        // 官网首页那片顶光：实测顶部砖面平均 (27,11,40)，中部 (22,9,33)，底部 (15,8,20)，
        // 是明确的「上亮下暗」线性衰减，不是一坨圆光。用线性渐变才对得上。
        LinearGradient glow = new LinearGradient(0, 0, 0, 1, true, CycleMethod.NO_CYCLE,
                new Stop(0, Color.web("#7d3f78", 0.17)),
                new Stop(0.38, Color.web("#6d3569", 0.09)),
                new Stop(0.72, Color.web("#5c2b59", 0.03)),
                new Stop(1, Color.web("#4a2248", 0.0)));
        gc.setFill(glow);
        gc.fillRect(0, 0, w, h);

        // 官网右上角还有一大片 accent 粉光（那里砖面实测到 80,33,78），
        // 少了这块，整片就只剩紫色、没有官网那种偏粉的暖调。
        RadialGradient pink = new RadialGradient(0, 0, 0.82, 0.16, 0.62, true,
                CycleMethod.NO_CYCLE,
                new Stop(0, Color.web("#ff4fb8", 0.20)),
                new Stop(0.45, Color.web("#e0439f", 0.09)),
                new Stop(1, Color.web("#c93a92", 0.0)));
        gc.setFill(pink);
        gc.fillRect(0, 0, w, h);
    }

    private static double smoother(double x) {
        double v = clamp01(x);
        return v * v * v * (v * (v * 6 - 15) + 10);
    }

    private static double clamp01(double v) {
        return v < 0 ? 0 : (v > 1 ? 1 : v);
    }

    /** 稳定的伪随机（同一块砖每帧结果一致，不会闪）。 */
    private static double hash(double a, double b) {
        double h = Math.sin(a * 127.1 + b * 311.7) * 43758.5453;
        return h - Math.floor(h);
    }
}
