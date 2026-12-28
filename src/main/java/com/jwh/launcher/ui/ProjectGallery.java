package com.jwh.launcher.ui;

import com.jwh.launcher.download.IconCache;
import com.jwh.launcher.download.ModrinthApi;
import com.jwh.launcher.util.ModNames;
import com.jwh.launcher.util.Zh;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Cursor;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import javafx.stage.Stage;

import java.util.ArrayList;
import java.util.List;

/**
 * 下载详情页的「官网图片介绍」：拉取项目在 Modrinth 上的 gallery 配图，
 * 单行大图轮播——左右两侧箭头或点击下方小图切换，点大图看原图。
 *
 * <p>数据源就是项目官网页面（modrinth.com/mod/xxx）里那组截图，因此内容和官网一致；
 * 图注英文由 {@link Zh} 异步翻成中文，翻不出来就保持英文，不影响图片本身。
 */
public final class ProjectGallery {

    /** 大图区高度（宽度跟内容区走）。 */
    private static final double MAIN_H = 360;
    /** 下方小图尺寸。 */
    private static final double THUMB_W = 92;
    private static final double THUMB_H = 52;
    private static final double GAP = 8;

    private ProjectGallery() {
    }

    /**
     * 构建图库节点（立即返回，图片与图注异步填充）。项目没有配图时整块隐藏。
     */
    public static VBox build(String projectId) {
        VBox box = new VBox(8);
        box.getStyleClass().add("jwh-gallery-box");
        box.setManaged(false);
        box.setVisible(false);
        // 详情页底部有一条悬浮的「下载」操作栏，留出这段空白免得小图条被它压住
        box.setPadding(new Insets(0, 0, 30, 0));

        Label sec = new Label("官网图片介绍");
        sec.setStyle("-fx-font-size:14px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
        Label hint = new Label("来自项目官网（Modrinth）的实拍配图：点两侧箭头或下方小图切换，点大图看原图");
        hint.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:11px;");
        VBox head = new VBox(2, sec, hint);

        VBox body = new VBox(8);
        body.setMaxWidth(Double.MAX_VALUE);
        box.getChildren().addAll(head, body);
        if (projectId == null || projectId.isBlank()) return box;

        Ui.async2(() -> {
            try {
                return new ModrinthApi().gallery(projectId);
            } catch (Exception e) {
                return List.<ModrinthApi.GalleryItem>of();
            }
        }, items -> {
            if (items == null || items.isEmpty()) {
                // 有些项目（尤其整合包）官网本来就没配图：退回官网封面（项目图标），
                // 保证每一条都能看到官网画面。
                coverFallback(projectId, body, box);
                return;
            }
            fill(body, items);
            box.setManaged(true);
            box.setVisible(true);
        }, err -> {
        });
        return box;
    }

    /** 官网没有配图的项目：用官网项目图标当封面，图注写「官网封面」。 */
    private static void coverFallback(String projectId, VBox body, VBox box) {
        Ui.async2(() -> {
            try {
                var map = new ModrinthApi().projects(List.of(projectId));
                for (var p : map.values()) {
                    if (p.iconUrl() != null && !p.iconUrl().isBlank()) return p.iconUrl();
                }
            } catch (Exception ignored) {
            }
            return null;
        }, icon -> {
            if (icon == null) return;
            fill(body, List.of(new ModrinthApi.GalleryItem(icon, "官网封面", true)));
            box.setManaged(true);
            box.setVisible(true);
        }, err -> {
        });
    }

    /** 单行轮播：一张大图 + 左右箭头 + 底部小图条。 */
    private static void fill(VBox body, List<ModrinthApi.GalleryItem> items) {
        int n = items.size();

        // ---------- 大图 ----------
        // 底板：同一张图放大裁切 + 高斯模糊，铺满整个框，专门补两侧/上下的空档，
        // 这样既不会出现「黑框」，正图也不必为了填满而裁掉一半。
        ImageView backdrop = new ImageView();
        backdrop.setPreserveRatio(false);
        backdrop.setSmooth(true);
        backdrop.setFitWidth(1);
        backdrop.setFitHeight(MAIN_H);
        backdrop.setOpacity(0.42);
        backdrop.setMouseTransparent(true);
        javafx.scene.effect.GaussianBlur blur = new javafx.scene.effect.GaussianBlur(26);
        backdrop.setEffect(blur);
        Rectangle bgClip = new Rectangle(1, MAIN_H);
        bgClip.setArcWidth(14);
        bgClip.setArcHeight(14);
        backdrop.setClip(bgClip);

        // 正图：等比缩放到框内完整显示（不裁切、不放大到虚），清晰度交给官网原图
        ImageView main = new ImageView();
        main.setPreserveRatio(true);
        main.setSmooth(true);
        main.setFitWidth(1);
        main.setFitHeight(MAIN_H);
        Rectangle mainClip = new Rectangle(1, MAIN_H);
        mainClip.setArcWidth(14);
        mainClip.setArcHeight(14);
        main.setClip(mainClip);

        StackPane frame = new StackPane(backdrop, main);
        frame.setMinHeight(MAIN_H);
        frame.setPrefHeight(MAIN_H);
        frame.setMaxHeight(MAIN_H);
        frame.setMaxWidth(Double.MAX_VALUE);
        frame.setStyle("-fx-background-color:#221a2b; -fx-background-radius:14;");
        frame.setCursor(Cursor.HAND);

        Label counter = new Label();
        counter.setStyle("-fx-text-fill:#ffffff; -fx-font-size:12.5px; -fx-font-weight:bold;"
                + " -fx-background-color:rgba(0,0,0,0.55); -fx-background-radius:11; -fx-padding:3 9 3 9;");
        StackPane.setAlignment(counter, Pos.BOTTOM_RIGHT);
        StackPane.setMargin(counter, new Insets(0, 10, 10, 0));

        Button prev = navBtn("‹");
        StackPane.setAlignment(prev, Pos.CENTER_LEFT);
        StackPane.setMargin(prev, new Insets(0, 0, 0, 12));
        Button next = navBtn("›");
        StackPane.setAlignment(next, Pos.CENTER_RIGHT);
        StackPane.setMargin(next, new Insets(0, 12, 0, 0));

        frame.getChildren().addAll(prev, next, counter);

        // 加载占位：官网原图没落地前不再留一块黑，直接写字告诉玩家正在取图
        Label loading = new Label("官网图片加载中…");
        loading.setStyle("-fx-text-fill:rgba(255,255,255,0.72); -fx-font-size:13px;");
        loading.setMouseTransparent(true);
        frame.getChildren().add(loading);

        // ---------- 图注 ----------
        Label cap = new Label();
        cap.setWrapText(true);
        cap.setMinHeight(18);
        cap.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");

        // ---------- 小图条 ----------
        HBox strip = new HBox(GAP);
        strip.setAlignment(Pos.CENTER_LEFT);
        ScrollPane stripScroll = new ScrollPane(strip);
        stripScroll.getStyleClass().add("jwh-gallery-strip");
        stripScroll.setFitToHeight(true);
        stripScroll.setPannable(true);
        stripScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        stripScroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        stripScroll.setPrefHeight(THUMB_H + 12);
        stripScroll.setMinHeight(THUMB_H + 12);
        stripScroll.setStyle("-fx-background:transparent; -fx-background-color:transparent; -fx-padding:0;");

        List<StackPane> thumbs = new ArrayList<>();
        Image[] curMain = new Image[1];
        double[] wid = {0};
        int[] idx = {0};
        int[] seq = {0};

        Runnable refresh = () -> {
            int i = idx[0];
            ModrinthApi.GalleryItem g = items.get(i);
            counter.setText((i + 1) + " / " + n);
            bindCaption(cap, g.title());
            for (int k = 0; k < thumbs.size(); k++) {
                StackPane t = thumbs.get(k);
                t.setStyle(k == i
                        ? "-fx-background-color:transparent; -fx-border-color:" + Ui.ACCENT
                          + "; -fx-border-width:2; -fx-border-radius:8; -fx-background-radius:8;"
                        : "-fx-background-color:transparent; -fx-border-color:#3a2f45;"
                          + " -fx-border-width:1; -fx-border-radius:8; -fx-background-radius:8;");
            }
            // 快速连点会并发取图：只让最后一次点击的图落地，避免旧图盖住新图
            final int my = ++seq[0];
            // 先用手上的 350px 缩略图顶上（小图条里已经下载过，能立刻出画），
            // 官网原图（raw_url，常见 1080p png、几 MB）下载完再替换。
            // 之前只等原图，网慢的时候大图会黑着等几十秒——这就是「第一张图是黑的」。
            // 先用手上的 260px 缩略图顶上（小图条里已经下载过，能立刻出画），
            // 官网原图（raw_url，常见 1080p png、几 MB）下载完再替换。
            // 之前只等原图，网慢的时候大图会黑着等几十秒——这就是「第一张图是黑的」。
            Image small = IconCache.cached(g.url(), 260);
            boolean hasAny = small != null || IconCache.cached(g.bigUrl(), 1920) != null;
            loading.setVisible(!hasAny);
            if (small != null) {
                setGallery(main, mainClip, backdrop, bgClip, curMain, wid, small, MAIN_H);
                loading.setVisible(false);
            } else {
                IconCache.ensure(g.url(), 260, img -> {
                    if (seq[0] != my) return;
                    setGallery(main, mainClip, backdrop, bgClip, curMain, wid, img, MAIN_H);
                    loading.setVisible(false);
                });
            }
            // 大图走官网原图（raw_url），350px 缩略图拉到近千像素会发虚
            String big = g.bigUrl();
            Image cached = IconCache.cached(big, 1920);
            if (cached != null) {
                setGallery(main, mainClip, backdrop, bgClip, curMain, wid, cached, MAIN_H);
                loading.setVisible(false);
            } else {
                IconCache.ensure(big, 1920, img -> {
                    if (seq[0] != my) return;
                    setGallery(main, mainClip, backdrop, bgClip, curMain, wid, img, MAIN_H);
                    loading.setVisible(false);
                });
            }
            // 首图在布局之前就设进去时拿不到宽度，等这一帧布局完再按真实宽度铺一次，
            // 否则 ImageView 还停在 1px 宽、整块看着像「黑图」。
            Platform.runLater(() -> applyGallery(main, mainClip, backdrop, bgClip, curMain[0], wid[0], MAIN_H));
        };

        frame.widthProperty().addListener((o, a, b) -> {
            wid[0] = b.doubleValue();
            applyGallery(main, mainClip, backdrop, bgClip, curMain[0], wid[0], MAIN_H);
        });

        Runnable goPrev = () -> {
            idx[0] = (idx[0] - 1 + n) % n;
            refresh.run();
        };
        Runnable goNext = () -> {
            idx[0] = (idx[0] + 1) % n;
            refresh.run();
        };
        prev.setOnAction(e -> goPrev.run());
        next.setOnAction(e -> goNext.run());
        frame.setOnMouseClicked(e -> openLarge(items.get(idx[0])));

        boolean single = n <= 1;
        prev.setVisible(!single);
        next.setVisible(!single);
        counter.setVisible(!single);

        body.getChildren().addAll(frame, cap);
        if (!single) body.getChildren().add(stripScroll);

        for (int i = 0; i < n; i++) {
            final int at = i;
            StackPane t = thumb(items.get(i));
            t.setOnMouseClicked(e -> {
                idx[0] = at;
                refresh.run();
            });
            thumbs.add(t);
            strip.getChildren().add(t);
        }

        refresh.run();
    }

    /** 左右切换箭头：半透明黑底圆形按钮，压在大图上下居中。 */
    private static Button navBtn(String glyph) {
        Button b = new Button(glyph);
        b.getStyleClass().add("jwh-gallery-nav");
        b.setPrefSize(44, 56);
        b.setMinSize(44, 56);
        b.setMaxSize(44, 56);
        b.setFocusTraversable(false);
        b.setStyle("-fx-background-color:rgba(0,0,0,0.55); -fx-text-fill:#ffffff; -fx-font-size:30px;"
                + " -fx-background-radius:22; -fx-padding:0 0 2 0; -fx-cursor:hand;");
        return b;
    }

    private static StackPane thumb(ModrinthApi.GalleryItem g) {
        ImageView iv = new ImageView();
        iv.setPreserveRatio(false);
        iv.setSmooth(true);
        iv.setFitWidth(THUMB_W);
        iv.setFitHeight(THUMB_H);
        Rectangle clip = new Rectangle(THUMB_W, THUMB_H);
        clip.setArcWidth(8);
        clip.setArcHeight(8);
        iv.setClip(clip);

        StackPane p = new StackPane(iv);
        p.setMinSize(THUMB_W, THUMB_H);
        p.setPrefSize(THUMB_W, THUMB_H);
        p.setMaxSize(THUMB_W, THUMB_H);
        p.setCursor(Cursor.HAND);

        Image cached = IconCache.cached(g.url(), 260);
        if (cached != null) {
            applyCover(iv, clip, cached, THUMB_W, THUMB_H);
            iv.setImage(cached);
        } else {
            IconCache.ensure(g.url(), 260, img -> {
                iv.setImage(img);
                applyCover(iv, clip, img, THUMB_W, THUMB_H);
            });
        }
        return p;
    }

    /** 图注：先离线中文占位，再等机翻润色；本来就是中文就原样显示。没有图注就整行收起来。 */
    private static void bindCaption(Label cap, String rawTitle) {
        String raw = rawTitle == null ? "" : rawTitle.trim();
        if (raw.isEmpty()) {
            cap.setText("");
            cap.setManaged(false);
            cap.setVisible(false);
            return;
        }
        cap.setManaged(true);
        cap.setVisible(true);
        if (ModNames.containsCjk(raw)) {
            cap.setText(raw);
            return;
        }
        String fallback = ModNames.compose(raw);
        cap.setText(fallback == null || fallback.isBlank() ? raw : fallback);
        Zh.ask(raw, t -> {
            if (t != null && ModNames.containsCjk(t)) cap.setText(t);
        });
    }

    /** 取图（带磁盘缓存），进来就按目标框铺满裁切。 */

    /** 记下图并按「完整显示 + 虚化底板」重排。宽度还没布局出来（wid 为 0）时只记图，等宽度监听再排。 */
    private static void setGallery(ImageView iv, Rectangle clip, ImageView bg, Rectangle bgClip,
                                   Image[] cur, double[] wid, Image img, double h) {
        if (img == null) return;
        cur[0] = img;
        iv.setImage(img);
        bg.setImage(img);
        if (img.getWidth() > 0 && img.getHeight() > 0) {
            applyGallery(iv, clip, bg, bgClip, img, wid[0], h);
        } else {
            img.widthProperty().addListener((o, a, b) -> {
                if (img.getWidth() > 0 && img.getHeight() > 0) {
                    applyGallery(iv, clip, bg, bgClip, img, wid[0], h);
                }
            });
        }
    }

    /**
     * 正图等比完整显示（宽或高先贴到框就停，不裁切、不放大），
     * 空出来的两侧/上下由同一张图的虚化铺满版补上——既没有黑框，也不会为填满把官网图裁掉一半。
     */
    private static void applyGallery(ImageView iv, Rectangle clip, ImageView bg, Rectangle bgClip,
                                     Image img, double w, double h) {
        if (img == null || w <= 1 || h <= 1) return;
        double iw = img.getWidth();
        double ih = img.getHeight();
        if (iw <= 0 || ih <= 0) return;
        iv.setPreserveRatio(true);
        iv.setViewport(null);
        iv.setFitWidth(w);
        iv.setFitHeight(h);
        clip.setWidth(w);
        clip.setHeight(h);

        // 底板：按框的比例裁掉多余部分再铺满（不变形，虚化后只作为背景纹理）
        bg.setPreserveRatio(false);
        double targetRatio = w / h;
        double imgRatio = iw / ih;
        if (imgRatio > targetRatio) {
            double vw = ih * targetRatio;
            bg.setViewport(new Rectangle2D((iw - vw) / 2, 0, vw, ih));
        } else {
            double vh = iw / targetRatio;
            bg.setViewport(new Rectangle2D(0, (ih - vh) / 2, iw, vh));
        }
        bg.setFitWidth(w);
        bg.setFitHeight(h);
        bgClip.setWidth(w);
        bgClip.setHeight(h);
    }

    /**
     * 铺满式显示：按目标框比例裁切原图居中部分再填满，图两侧（或上下）不会露出底色边。
     * 用 viewport 裁而不是拉伸，图片不变形；目标框宽度跟内容区走，窗口变宽变窄都跟着重算。
     */
    private static void applyCover(ImageView iv, Rectangle clip, Image img, double w, double h) {
        if (img == null || w <= 1 || h <= 1) return;
        double iw = img.getWidth();
        double ih = img.getHeight();
        if (iw <= 0 || ih <= 0) return;
        double targetRatio = w / h;
        double imgRatio = iw / ih;
        if (imgRatio > targetRatio) {
            double vw = ih * targetRatio;         // 图更宽：左右各裁一点
            iv.setViewport(new Rectangle2D((iw - vw) / 2, 0, vw, ih));
        } else {
            double vh = iw / targetRatio;         // 图更高：上下各裁一点
            iv.setViewport(new Rectangle2D(0, (ih - vh) / 2, iw, vh));
        }
        iv.setFitWidth(w);
        iv.setFitHeight(h);
        clip.setWidth(w);
        clip.setHeight(h);
    }

    /** 点开大图：独立窗口，深色底，按屏幕 80% 限宽显示。 */
    private static void openLarge(ModrinthApi.GalleryItem g) {
        Stage st = new Stage();
        st.initModality(javafx.stage.Modality.WINDOW_MODAL);
        ImageView iv = new ImageView();
        iv.setPreserveRatio(true);
        iv.setSmooth(true);
        StackPane root = new StackPane(iv);
        root.setStyle("-fx-background-color:#1a1421;");
        root.setPadding(new Insets(10));
        Scene scene = new Scene(root);
        st.setScene(scene);
        st.setTitle(g.title() == null || g.title().isBlank() ? "官网图片" : g.title());
        // 大图窗口同样走官网原图，保证点开是清晰版本
        Image cached = IconCache.cached(g.bigUrl(), 1920);
        if (cached != null) {
            iv.setImage(cached);
            sizeTo(st, iv, cached);
        } else {
            IconCache.ensure(g.bigUrl(), 1920, img -> {
                iv.setImage(img);
                sizeTo(st, iv, img);
            });
        }
        Rectangle2D vb = javafx.stage.Screen.getPrimary().getVisualBounds();
        st.setWidth(Math.min(1400, vb.getWidth() * 0.8));
        st.setHeight(Math.min(900, vb.getHeight() * 0.8));
        iv.fitWidthProperty().bind(root.widthProperty().subtract(20));
        iv.fitHeightProperty().bind(root.heightProperty().subtract(20));
        st.show();
        Platform.runLater(root::requestFocus);
    }

    private static void sizeTo(Stage st, ImageView iv, Image img) {
        iv.setFitWidth(img.getWidth());
        iv.setFitHeight(img.getHeight());
    }
}
