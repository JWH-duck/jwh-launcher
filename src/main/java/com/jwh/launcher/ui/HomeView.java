package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import com.jwh.launcher.config.ConfigManager;
import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.game.GameInstaller;
import com.jwh.launcher.game.GameLauncher;
import com.jwh.launcher.game.InstanceMeta;
import com.jwh.launcher.game.LocalVersions;
import com.jwh.launcher.download.BbsmcMaps;
import com.jwh.launcher.download.IconCache;
import com.jwh.launcher.util.Http;
import com.jwh.launcher.util.ModpackImporter;
import com.jwh.launcher.util.ModCheck;
import com.jwh.launcher.util.SkinServer;
import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Rectangle2D;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.OverrunStyle;
import javafx.scene.control.TextField;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.Tooltip;
import javafx.animation.FadeTransition;
import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.util.Duration;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.shape.ArcType;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.concurrent.Worker;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.Stop;
import javafx.scene.text.Font;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import javafx.scene.shape.Rectangle;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Polygon;
import javafx.stage.Popup;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * 主页：本地版本列表 + 版本信息 + 启动/修复/删除。
 * Java 运行时与内存分配已移至「设置」页；游戏输出日志已移至「日志」页。
 */
public class HomeView {

    /** 「联机大厅」入口按钮：底色、圆角、投影与右侧绿色「启动游戏」完全一致，只是文案不同。 */
    private static final String MULTI_BTN_STYLE =
            "-fx-background-color:#7ED957; -fx-background-radius:8;"
                    + "-fx-font-size:16px; -fx-font-weight:bold; -fx-text-fill:white;"
                    + "-fx-effect:dropshadow(gaussian, rgba(0,0,0,0.25), 5, 0, 0, 2);";
    private static final String MULTI_BTN_HOVER_STYLE =
            "-fx-background-color:#6FC74A; -fx-background-radius:8;"
                    + "-fx-font-size:16px; -fx-font-weight:bold; -fx-text-fill:white;"
                    + "-fx-effect:dropshadow(gaussian, rgba(0,0,0,0.30), 6, 0, 0, 2);";

    private final LauncherApp app;
    private final ListView<LocalVersions.LocalVersion> versionList = new ListView<>();
    /** 主页左上账号卡：昵称 / 登录类型 / 头像，随当前选中账号刷新。 */
    private Label cardName;
    private Label cardType;
    private ImageView cardAvatar;
    /** 账号卡默认头像（Steve 像素头），本地无皮肤时回填。 */
    private Image cardDefaultImage;
    private final Button launchBtn = new Button("启动游戏");
    private final Label verTitle = new Label();
    private final Label verMeta = new Label();
    /** 「已安装版本」标题（无版本时切换为「缺少游戏版本」）。 */
    private final Label instTitle = new Label("已安装版本");
    /** 空列表占位提示（灰字小号，显示在白色版本面板内）。 */
    private final Label emptyHint = new Label("请前往下载中心安装游戏版本");
    /** 启动按钮下方显示「已选择启动的版本」；没有任何实例时显示「未安装游戏实例」。 */
    private static final String NO_INSTANCE_TEXT = "未安装游戏实例";
    private final Label launchVerLabel = new Label(NO_INSTANCE_TEXT);
    /** 启动按钮右侧实例切换箭头；整个控件向上弹出已安装版本列表。 */
    private StackPane launchArrow;
    /** 实例下拉弹层（懒创建，重复使用）。 */
    private Popup instancePopup;
    /** 下拉弹层根容器与该层里的自绘悬停气泡。 */
    private StackPane instanceMenuWrap;
    private Label instanceHint;

    /** 主页账号卡内的功能导览轮播：5 页 + 底部 5 个圆点，5 秒自动切换，悬停暂停。 */
    private final StackPane[] guideSlides = new StackPane[5];
    private final javafx.scene.shape.Circle[] guideDots = new javafx.scene.shape.Circle[5];
    private int guideIndex = 0;
    private Timeline guideTimer;
    /** 账号卡底部的版本行；更新检查回填「可更新至 vX / 已是最新版」，不再写死（最新）。 */
    private Label verVersionLabel;
    private String versionNote = "";

    /** 主页皮肤小人：与皮肤库同一个渲染器，皮肤同步「皮肤库正在使用」的那张。 */
    private SkinCanvas homeSkin;
    /** 游戏运行中：暂停主页小人的 60fps 3D 渲染，把 CPU 让给游戏加载 mod。 */
    private volatile boolean ambientPaused = false;

    /** 入场是否已自动打过招呼：仅首次进主页播一次，之后切回主页不再重复。 */
    private boolean greeted = false;
    /** 入场打招呼的延迟定时器，错开窗口弹出 / 皮肤加载的同一帧，人物先站定再抬手。 */
    private PauseTransition greetTimer;

    /** 加载器类型 → 头像（NeoForge=狐狸、Fabric=床、Quilt=拼布、Forge=火焰；原版=草方块）。 */
    private static final java.util.Map<String, Image> LOADER_ICONS = new java.util.HashMap<>();
    private static final Image VANILLA_ICON = loadIcon("/icons/loader_vanilla.png");

    static {
        LOADER_ICONS.put("NeoForge", loadIcon("/icons/loader_neoforge.png"));
        LOADER_ICONS.put("Fabric", loadIcon("/icons/loader_fabric.png"));
        LOADER_ICONS.put("Quilt", loadIcon("/icons/loader_quilt.png"));
        LOADER_ICONS.put("Forge", loadIcon("/icons/loader_forge.png"));
    }

    /** 从资源加载头像；失败时返回 null（调用方回退到原版图标）。加载时保持原始尺寸，缩放交给 ImageView（关闭平滑）。 */
    private static Image loadIcon(String path) {
        try (java.io.InputStream in = HomeView.class.getResourceAsStream(path)) {
            return in == null ? null : new Image(in);
        } catch (Exception e) {
            return null;
        }
    }

    /** 版本对应头像：按加载器类型取，未知/原版用草方块。 */
    private static Image iconFor(LocalVersions.LocalVersion v) {
        if (v.loaderName() != null) {
            Image im = LOADER_ICONS.get(v.loaderName());
            if (im != null) return im;
        }
        return VANILLA_ICON;
    }

    /**
     * 游戏运行期间暂停主页的环境渲染（3D 皮肤小人 60fps）。
     * 一个 240×232 的 3D 人物在 mod 加载阶段持续重绘，等于和白送出去的游戏抢 CPU；
     * 退出或启动失败后由 {@code LauncherApp.setGameRunning(false)} 恢复。
     */
    public void setAmbientPaused(boolean paused) {
        this.ambientPaused = paused;
        if (homeSkin == null) return;
        if (paused) {
            homeSkin.stopAnimation();
        } else if (homeSkin.getScene() != null) {
            homeSkin.startAnimation();
        }
    }

    public HomeView(LauncherApp app) {
        this.app = app;
        // 选中实例后回填版本名/类型信息；无选中项时回到空状态文案。
        // （此前缺少该监听：下拉能列出实例，但启动按钮下方一直停在初始的「未安装游戏实例」。）
        versionList.getSelectionModel().selectedItemProperty().addListener((obs, old, now) -> {
            if (now != null) {
                updateSelection(now);
            } else {
                showNoInstance();
            }
        });
    }

    /** 主页根节点（首次构建后缓存，避免每次切页都重建整套节点）。 */
    private Region cachedRoot;

    /**
     * 迷你播放器：已移到窗口右上角（LauncherApp 顶栏，全页面共用一份）。
     * 这里只借 {@code app.musicBar()} 拿到同一个实例，用于进游戏暂停 / 出游戏续播。
     */
    private MusicBar musicBar() {
        return app.musicBar();
    }

    /** 「多人游戏」待生效的服务器地址：点按钮时填，launch() 里消费一次后清空。 */
    private String pendingQuickPlay;
    /** 房主建房时选中的存档：本次启动直接进这个世界（quickPlaySingleplayer）。 */
    private String pendingQuickPlaySingleplayer;
    /** 上一次填过的服务器地址（只存在内存里，方便下次改个端口就启动）。 */
    private String lastServer = "";
    /**
     * 上一次「自动修复」对应的失败指纹（实例 + 日志关键行）。
     * 同一个指纹再失败时不再提供自动修复：文件已经按内容重下过一遍，问题不在文件上，
     * 再修只会变成玩家反馈的「修完点启动又让修复」死循环。
     */
    private String lastAutoRepairSig = "";
    /**
     * 「Mod jar 在启动瞬间读不出来」是否已经自动重试过一次。
     * 这类崩溃（UnionFileSystem$NoSuchFileException / zip 结构错误）多数是瞬时状态：
     * 文件正被写入、被别的进程占着、或磁盘瞬时读错。自动再起一次通常就能进去，
     * 比让玩家去换 Java、删 Mod 靠谱得多。
     */
    private boolean autoRetriedJarRead = false;

    public Region root() {
        if (cachedRoot != null) {
            refresh();
            return cachedRoot;
        }

        javafx.scene.layout.AnchorPane body = new javafx.scene.layout.AnchorPane();
        body.setStyle("-fx-background-color:transparent;");
        body.setMaxWidth(Double.MAX_VALUE);
        body.setMaxHeight(Double.MAX_VALUE);

        // 设计稿群像背景铺满内容区（背景图 cover），上覆深色黑罩压暗
        java.net.URL bgUrl = getClass().getResource("/home_mobs.png");
        String bgCss = bgUrl == null
                ? "-fx-background-color:#0c0c0c;"
                : "-fx-background-color:#0c0c0c; -fx-background-image:url('" + bgUrl.toExternalForm() + "'); -fx-background-size:cover; -fx-background-position:center;";
        body.setStyle(bgCss);

        // 深色黑罩：压暗底层背景，保证前景卡片与文字的对比度
        Rectangle shade = new Rectangle();
        shade.setFill(Color.color(0.047, 0.047, 0.047, 0.42));
        shade.widthProperty().bind(body.widthProperty());
        shade.heightProperty().bind(body.heightProperty());
        javafx.scene.layout.AnchorPane.setTopAnchor(shade, 0.0);
        javafx.scene.layout.AnchorPane.setRightAnchor(shade, 0.0);
        javafx.scene.layout.AnchorPane.setBottomAnchor(shade, 0.0);
        javafx.scene.layout.AnchorPane.setLeftAnchor(shade, 0.0);

        // ===== 左上：账号卡 =====
        VBox card = new VBox(14);
        card.setPadding(new Insets(16));
        card.setPrefWidth(440);
        card.setMaxHeight(Double.MAX_VALUE);
        card.getStyleClass().add("jwh-card");
        card.setCursor(Cursor.HAND);

        cardAvatar = new ImageView();
        cardAvatar.setFitWidth(60);
        cardAvatar.setFitHeight(60);
        cardAvatar.setPreserveRatio(true);
        cardAvatar.setSmooth(false);
        try (java.io.InputStream in = getClass().getResourceAsStream("/avatar_steve.png")) {
            if (in != null) {
                cardDefaultImage = new Image(in);
                cardAvatar.setImage(cardDefaultImage);
            }
        } catch (Exception ignored) {
        }
        cardName = new Label("未登录");
        cardName.setStyle("-fx-text-fill:#ffffff; -fx-font-size:20px; -fx-font-weight:bold;");
        cardType = new Label("点击登录账户");
        cardType.setStyle("-fx-text-fill:rgba(255,255,255,0.75); -fx-font-size:14px;");
        VBox idBox = new VBox(1);
        idBox.setAlignment(Pos.CENTER_LEFT);
        idBox.getChildren().addAll(cardName, cardType);
        HBox avatarRow = new HBox(12, cardAvatar, idBox);
        avatarRow.setAlignment(Pos.CENTER_LEFT);
        avatarRow.setStyle("-fx-cursor:hand;");
        avatarRow.setOnMouseClicked(e -> app.showLogin());
        VBox.setMargin(avatarRow, new Insets(38, 0, 0, 24));

        // ===== 主页功能导览轮播（替换原「即将推出」灰块占位）=====
        StackPane carousel = new StackPane();
        carousel.setPrefHeight(240);
        carousel.setMinHeight(240);
        carousel.setMaxHeight(240);
        carousel.setStyle("-fx-background-radius:11; -fx-border-radius:11; -fx-border-width:1;"
                + "-fx-border-color:rgba(217,130,194,0.16);"
                + "-fx-background-color:linear-gradient(from 0% 0% to 100% 100%, #181122 0%, #221830 52%, #2b1c3a 100%);");
        // 圆角裁剪：页面按 440 宽设计，实际容器略窄，超出部分必须裁掉，不能画到卡片外。
        carousel.setMinWidth(0);
        javafx.scene.shape.Rectangle clip = new javafx.scene.shape.Rectangle();
        clip.setArcWidth(22);
        clip.setArcHeight(22);
        clip.widthProperty().bind(carousel.widthProperty());
        clip.heightProperty().bind(carousel.heightProperty());
        carousel.setClip(clip);
        for (int i = 0; i < guideSlides.length; i++) {
            guideSlides[i] = buildGuideSlide(i);
            guideSlides[i].setVisible(i == 0);
            guideSlides[i].setManaged(i == 0);
            carousel.getChildren().add(guideSlides[i]);
        }
        // 悬停暂停自动轮播，移开继续：避免用户正在读文字时被切走。
        carousel.setOnMouseEntered(e -> {
            if (guideTimer != null) guideTimer.pause();
        });
        carousel.setOnMouseExited(e -> {
            if (guideTimer != null) guideTimer.play();
        });
        guideIndex = 0;
        guideTimer = new Timeline(new KeyFrame(Duration.seconds(8), e -> setGuideSlide(guideIndex + 1)));
        guideTimer.setCycleCount(Timeline.INDEFINITE);
        guideTimer.play();

        // 头像行与预览框之间的弹性占位：吃掉卡片底部剩余空白，把预览框及下方内容整体下压贴底。
        Region topSpacer = new Region();
        VBox.setVgrow(topSpacer, Priority.ALWAYS);

        // 头部信息区与下方预览框之间的分隔横线
        Region divider = new Region();
        divider.setPrefHeight(1);
        divider.setStyle("-fx-background-color:rgba(255,255,255,0.22);");
        VBox.setMargin(divider, new Insets(0, 0, 12, 0));

        HBox dots = new HBox(0);
        dots.setAlignment(Pos.CENTER);
        for (int i = 0; i < guideDots.length; i++) {
            javafx.scene.shape.Circle c = new javafx.scene.shape.Circle(5);
            c.setFill(i == 0 ? Color.WHITE : Color.web("#d982c2", 0.55));
            final int target = i;
            // 圆点本体直径只有 10px，直接挂事件很难点中；外面套一层 22×22 透明命中区，
            // 点偏一点也只会切页，不会冒泡到卡片触发登录跳转。
            StackPane dotHit = new StackPane(c);
            dotHit.setPrefSize(22, 22);
            dotHit.setMinSize(22, 22);
            dotHit.setMaxSize(22, 22);
            dotHit.setStyle("-fx-background-color:transparent;");
            dotHit.setCursor(Cursor.HAND);
            dotHit.setOnMouseClicked(e -> {
                setGuideSlide(target);
                // 手动点选后重新计时，避免刚看一眼就被自动切走。
                if (guideTimer != null) {
                    guideTimer.playFromStart();
                }
                e.consume();
            });
            guideDots[i] = c;
            dots.getChildren().add(dotHit);
        }
        // 整行兜底：点在圆点之间的空隙上也不该跳登录。
        dots.setOnMouseClicked(e -> e.consume());

        // 反馈入口：目前只占位，不做任何跳转。
        Button feedbackBtn = new Button("反馈");
        feedbackBtn.setMaxWidth(Double.MAX_VALUE);
        feedbackBtn.setPrefHeight(46);
        feedbackBtn.setStyle("-fx-background-color:#1f1529; -fx-text-fill:#ffffff; -fx-background-radius:11;"
                + " -fx-font-size:15px;");
        feedbackBtn.setOnAction(e -> e.consume());

        verVersionLabel = new Label("当前启动器版本：V" + LauncherApp.APP_VERSION + versionNote);
        verVersionLabel.setStyle("-fx-text-fill:rgba(255,255,255,0.7); -fx-font-size:11px;");
        verVersionLabel.setAlignment(Pos.CENTER);

        card.getChildren().addAll(avatarRow, topSpacer, divider, carousel, dots, feedbackBtn, verVersionLabel);
        // 卡片空白处点击仍然进入登录，但轮播、圆点、底部按钮这些交互区不再冒泡触发登录。
        card.setOnMouseClicked(e -> {
            javafx.scene.Node t = (e.getTarget() instanceof javafx.scene.Node n) ? n : null;
            while (t != null && t != card) {
                if (t == carousel || t == dots || t == feedbackBtn) {
                    return;
                }
                t = t.getParent();
            }
            app.showLogin();
        });
        javafx.scene.layout.AnchorPane.setTopAnchor(card, 20.0);
        javafx.scene.layout.AnchorPane.setLeftAnchor(card, 20.0);
        javafx.scene.layout.AnchorPane.setBottomAnchor(card, 20.0);

        // 卡片右侧粉色凸舌（朝右三角旗装饰）
        javafx.scene.shape.Polygon tab = new javafx.scene.shape.Polygon(
                0.0, 0.0, 28.0, 16.0, 0.0, 32.0);
        tab.setFill(Color.web("#d982c2"));
        javafx.scene.layout.AnchorPane.setLeftAnchor(tab, 460.0);
        javafx.scene.layout.AnchorPane.setTopAnchor(tab, 96.0);

        // ===== 右上：实时时钟（对齐右下角人物正上方） =====
        Label clockLabel = new Label();
        clockLabel.setStyle("-fx-text-fill:#ffffff; -fx-font-size:22px;");
        HBox clockBox = new HBox(clockLabel);
        clockBox.setAlignment(Pos.CENTER);
        clockBox.setPrefWidth(240);
        javafx.scene.layout.AnchorPane.setTopAnchor(clockBox, 16.0);
        javafx.scene.layout.AnchorPane.setRightAnchor(clockBox, 120.0);
        updateClock(clockLabel);
        javafx.animation.Timeline clockTimer = new javafx.animation.Timeline(
                new javafx.animation.KeyFrame(Duration.seconds(1), e -> updateClock(clockLabel)));
        clockTimer.setCycleCount(javafx.animation.Animation.INDEFINITE);
        clockTimer.play();

        // 右上唱片/音乐图标（后续接音乐播放控件）
        Image recordImg = null;
        try (java.io.InputStream in = getClass().getResourceAsStream("/icons/nav_music.png")) {
            if (in != null) recordImg = new Image(in);
        } catch (Exception ignored) {
        }
        ImageView recordView = new ImageView(recordImg);
        recordView.setFitWidth(40);
        recordView.setFitHeight(40);
        recordView.setSmooth(false);
        StackPane recordBtn = new StackPane(recordView);
        recordBtn.setPrefSize(40, 40);
        recordBtn.setMinSize(40, 40);
        recordBtn.setMaxSize(40, 40);
        recordBtn.setCursor(Cursor.HAND);
        recordBtn.setPickOnBounds(true);

        // 正下方倒影：斜俯视椭圆投影——外层镜面翻转并纵向压缩成椭圆，椭圆长轴固定水平
        ImageView recordRefl = new ImageView(recordImg);
        recordRefl.setFitWidth(40);
        recordRefl.setFitHeight(18);
        recordRefl.setOpacity(0.38);
        recordRefl.setSmooth(false);
        Rectangle reflMask = new Rectangle(40, 18);
        reflMask.setFill(new LinearGradient(0, 0, 0, 1, true, CycleMethod.NO_CYCLE,
                new Stop(0.0, Color.rgb(255, 255, 255, 0.0)),
                new Stop(0.3, Color.rgb(255, 255, 255, 0.16)),
                new Stop(0.65, Color.rgb(255, 255, 255, 0.55)),
                new Stop(1.0, Color.rgb(255, 255, 255, 1.0))));
        recordRefl.setClip(reflMask);
        StackPane reflWrap = new StackPane(recordRefl);
        reflWrap.setScaleY(-0.55);
        VBox recordGroup = new VBox(recordBtn, reflWrap);
        recordGroup.setAlignment(Pos.TOP_CENTER);
        recordGroup.setSpacing(0);
        javafx.scene.layout.AnchorPane.setTopAnchor(recordGroup, 12.0);
        javafx.scene.layout.AnchorPane.setRightAnchor(recordGroup, 24.0);

        // 播放时主体唱片顺时针转动；倒影为固定朝向的斜俯视椭圆投影
        javafx.animation.Timeline spinTimer = new javafx.animation.Timeline(
                new javafx.animation.KeyFrame(Duration.millis(16), e -> {
                    double a = recordView.getRotate() + 1.6;
                    recordView.setRotate(a);
                }));
        spinTimer.setCycleCount(javafx.animation.Animation.INDEFINITE);
        MusicBar mb = musicBar();
        if (mb != null) {
            mb.playingProperty().addListener((o, was, now) -> {
                if (now) spinTimer.play(); else spinTimer.pause();
            });
            if (mb.isPlaying()) spinTimer.play();
            // 点唱片图标：暂停 / 继续内置音乐；播放状态变化会经上面的监听联动停转 / 续转
            recordBtn.setOnMouseClicked(e -> {
                mb.togglePlay();
                e.consume();
            });
        }

        // ===== 皮肤小人：站在启动键上方偏右 =====
        this.homeSkin = new SkinCanvas(240, 232);
        this.homeSkin.setYaw(0.0);
        this.homeSkin.setPitch(3.0);
        this.homeSkin.setCursor(Cursor.HAND);
        this.homeSkin.setOnMouseClicked(e -> {
            this.homeSkin.triggerRandomAction();
            e.consume();
        });
        javafx.scene.layout.AnchorPane.setRightAnchor(this.homeSkin, 120.0);
        javafx.scene.layout.AnchorPane.setBottomAnchor(this.homeSkin, 120.0);
        this.homeSkin.sceneProperty().addListener((o, wasNull, nowScene) -> {
            if (nowScene != null) {
                nowScene.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_MOVED, this::aimHomeSkinAt);
                nowScene.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_EXITED,
                        ev -> { if (this.homeSkin != null) this.homeSkin.clearHeadAim(); });
                if (!ambientPaused) this.homeSkin.startAnimation();
            } else {
                this.homeSkin.stopAnimation();
            }
        });

        // ===== 底部：联机大厅 + 启动游戏 =====
        Button multiplayerBtn = new Button("联机大厅");
        multiplayerBtn.setPrefSize(188, 56);
        multiplayerBtn.setStyle("-fx-background-color:#733e6f; -fx-text-fill:#ffffff; -fx-background-radius:12;"
                + " -fx-font-size:16px; -fx-font-weight:bold; -fx-cursor:hand;");
        multiplayerBtn.setOnMouseEntered(e -> multiplayerBtn.setStyle(
                "-fx-background-color:#864b82; -fx-text-fill:#ffffff; -fx-background-radius:12;"
                        + " -fx-font-size:16px; -fx-font-weight:bold; -fx-cursor:hand;"));
        multiplayerBtn.setOnMouseExited(e -> multiplayerBtn.setStyle(
                "-fx-background-color:#733e6f; -fx-text-fill:#ffffff; -fx-background-radius:12;"
                        + " -fx-font-size:16px; -fx-font-weight:bold; -fx-cursor:hand;"));
        multiplayerBtn.setOnAction(e -> multiplayer());

        VBox launchGroup = this.buildLaunchGroup();
        HBox bottomRow = new HBox(16, multiplayerBtn, launchGroup);
        bottomRow.setAlignment(Pos.BOTTOM_RIGHT);
        // 启动组按钮本体下方还嵌了一行版本号，垫高多人钮底部，使两钮本体底边持平。
        HBox.setMargin(multiplayerBtn, new Insets(0, 0, 21, 0));
        javafx.scene.layout.AnchorPane.setBottomAnchor(bottomRow, 20.0);
        javafx.scene.layout.AnchorPane.setRightAnchor(bottomRow, 24.0);

        body.getChildren().addAll(shade, card, tab, clockBox, recordGroup, this.homeSkin, bottomRow);

        refresh();
        cachedRoot = body;
        return body;
    }

    /** 右上角时钟：24 小时制，每秒刷新（中文界面不再出现 AM/PM）。 */
    private void updateClock(Label l) {
        java.time.LocalTime t = java.time.LocalTime.now();
        l.setText(String.format("%02d:%02d", t.getHour(), t.getMinute()));
    }

    /**
     * 更新检查结果回填版本行。newer 非空 = 有新版本（写「可更新至 vX」）；
     * checked=true 且没有新版本 = 「已是最新版」；未检查成功则只留当前版本号。
     */
    public void setUpdateStatus(String newer, boolean checked) {
        if (newer != null && !newer.isBlank() && !newer.equals(LauncherApp.APP_VERSION)) {
            versionNote = " · 可更新至 v" + newer;
        } else if (checked) {
            versionNote = "（已是最新版）";
        } else {
            versionNote = "";
        }
        if (verVersionLabel != null) {
            verVersionLabel.setText("当前启动器版本：V" + LauncherApp.APP_VERSION + versionNote);
        }
    }

    /**
     * 官网首页 DYK 区块的事实池。官网点「More facts!」是在原地淡出换新的一批
     * （见 #mp-dyk-fact 的 loading/opacity 过渡），不会跳页；这里同样原地轮换。
     * <p>
     * 数据来源：首页当前那一批三条 + 各条目的「你知道吗（Trivia）」段落原文，
     * 共 11 批 33 条，逐条翻译。官网首页 DYK 的其余事实由前端 JS 另行请求，
     * 静态 HTML 里只有当前这一组，服务端接口亦不允许抓取，故不采用在线拉取，
     * 而是把事实固化进包里（离线可用、点多少次都不会卡在同样的三页）。
     */
    private static final String[][] DYK_GROUPS = {
            {
                    "……骆驼能从栅栏和墙上走过去？",
                    "……下界砖栅栏无法与木制栅栏连接，但可以与木制栅栏门连接？",
                    "……在树苗最初被加入到前古典时期，诺奇曾试图把它隐藏起来，因为他觉得它“很难看”？"
            },
            {
                    "……指南针总共用了 32 帧动画？",
                    "……主菜单上有一句永远不会显示的闪烁标语？",
                    "……苦力怕最初只有近战攻击，只有在被杀时才会爆炸？"
            },
            {
                    "……铁傀儡会把罂粟送给村庄里的村民和幼年村民，这个动作是致敬宫崎骏《天空之城》里的古代机器人？",
                    "……铁傀儡手里的花并不是捡来的，而是它们自己凭空“生成”在手上的？",
                    "……用命名牌给生物命名后，它就不会因为你走远而消失？"
            },
            {
                    "……苦力怕身上用的其实是橡树叶的纹理，它靠和树叶同款来伪装自己？",
                    "……诺奇说过苦力怕摸起来“像干树叶一样脆”，还说他一直以为它们是用树叶做的？",
                    "……关于苦力怕为什么会爆炸，Dinnerbone 的解释是“它们太紧张了，抖得厉害，就像搓两根木棍生火”？"
            },
            {
                    "……Dinnerbone 建议把“一群末影人”的量词定为 a haunting of Endermen？",
                    "……现实里刚挖出来的钻石原石是浑浊的，只有最纯净的那些才会被切磨成透明宝石？",
                    "……驯服的狼尾巴翘起或下垂的角度，直接对应它当前的血量百分比？"
            },
            {
                    "……你手里拿着肉或骨头走到离狼 8 格以内，它会歪着头“讨食” 2 到 4 秒？",
                    "……算上毛色、项圈颜色、狼铠染色和坐姿，狼在视觉上约有 1.64 万亿种不同样子？",
                    "……床的水平 8 格、垂直 5 格范围内有怪物时，游戏会拒绝你睡觉并提示“附近有怪物”？"
            },
            {
                    "……村民可以在下界和末地正常睡觉，床也不会爆炸；会炸的只有玩家自己躺上去？",
                    "……床在下界和末地会爆炸，是因为诺奇觉得这是实现“各维度独立重生点”最省事的办法？",
                    "……被床炸死时，死亡信息写的是“被【有意为之的游戏设计】杀死”？"
            },
            {
                    "……成年鸡每 5 到 10 分钟就会下一个蛋，是主世界唯一不靠繁殖也能补充数量的生物？",
                    "……把鸡蛋砸向地面，有 1/8 的概率孵出一只小鸡？",
                    "……那 1/8 命中之后还有 1/32 的概率额外再冒出三只，也就是单颗蛋出四只鸡的总概率是 1/256？"
            },
            {
                    "……当过“鸡骑士”坐骑的鸡，从此就不再下蛋了？",
                    "……鸡下落的速度比其他生物都慢，翅膀一路扇个不停，被推下悬崖摔死了尸体照样慢慢飘？",
                    "……恶魂的叫声其实来自 C418 养的宠物猫——猫睡梦中被吵醒时发出的声音？"
            },
            {
                    "……ghast 在英语里是个古词，意思是“可怕的”，把它当作怪物名的是洛夫克拉夫特？",
                    "……恶魂会中毒，却对高温完全免疫，路过熔岩瀑布时还会慢下来享受一下？",
                    "……僵尸的音效是 C418 得了流感时，对着麦克风从喉咙里咕噜出来的？"
            },
            {
                    "……僵尸会掉羽毛，是因为当年作者不知道它们该掉什么，而那时候游戏里还没有鸡？",
                    "……僵尸长得像 Steve 只是巧合，官方从未暗示过两者有什么渊源？",
                    "……床爆炸的威力是 5，比 TNT 的 4 更强，但弱于充能苦力怕和末地水晶的 6？"
            }
    };

    /**
     * 「你知道吗…」面板：宽度是单张 game drops 卡的 2/5，高度撑到启动按键组上方。
     * 「更多事实!」在面板内原地换一批事实，不跳转外部页面。
     */
    private Region buildDidYouKnow() {
        Label title = new Label("你知道吗…");
        title.setStyle("-fx-font-size:15px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
        title.setWrapText(true);

        VBox facts = new VBox(3);
        final int[] sel = {0};
        Runnable render = () -> {
            facts.getChildren().clear();
            for (String s : DYK_GROUPS[sel[0]]) {
                facts.getChildren().add(this.dykFact(s));
            }
        };
        render.run();

        Button more = new Button("更多事实!");
        more.setMaxWidth(Double.MAX_VALUE);
        more.setMinHeight(Region.USE_PREF_SIZE);
        more.setStyle("-fx-background-color:" + Ui.BG_LIGHT + "; -fx-background-radius:2; -fx-border-radius:2;"
                + "-fx-border-color:" + Ui.BORDER + "; -fx-border-width:1;"
                + "-fx-font-size:12.5px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + "; -fx-padding:5 0 5 0;");
        // 事实区放进可滚动容器：面板高度就只由布局决定，不会因为这一批多一行、下一批少一行而跳动
        ScrollPane scroller = new ScrollPane(facts);
        scroller.setFitToWidth(true);
        scroller.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroller.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        scroller.setPannable(true);
        // min 归零，否则该组内容最矮也顶着一个最小高度，整块面板照样会变长变短
        scroller.setMinHeight(0);
        scroller.setPrefHeight(0);
        scroller.setStyle("-fx-background-color:transparent; -fx-background:transparent;"
                + "-fx-padding:0; -fx-background-insets:0; -fx-border-width:0;");
        VBox.setVgrow(scroller, Priority.ALWAYS);

        // 与官网一致：原地淡出 → 换内容 → 淡入，全程不离开当前窗口
        more.setOnAction(e -> {
            FadeTransition fadeOut = new FadeTransition(Duration.millis(120), facts);
            fadeOut.setFromValue(1.0);
            fadeOut.setToValue(0.0);
            fadeOut.setOnFinished(ev -> {
                sel[0] = (sel[0] + 1) % DYK_GROUPS.length;
                render.run();
                scroller.setVvalue(0.0);
                FadeTransition fadeIn = new FadeTransition(Duration.millis(160), facts);
                fadeIn.setFromValue(0.0);
                fadeIn.setToValue(1.0);
                fadeIn.play();
            });
            fadeOut.play();
        });

        VBox box = new VBox(4, title, scroller, more);
        box.setMinHeight(0);
        box.setPadding(new Insets(6, 7, 6, 7));
        box.setStyle("-fx-background-color:" + Ui.PANEL + "; -fx-background-radius:3; -fx-border-radius:3;"
                + "-fx-border-color:" + Ui.BORDER + "; -fx-border-width:1;");
        box.setFillWidth(true);
        return box;
    }

    /** 窄栏里必须用 TextFlow：Label 的 prefWidth 会按单行算，容器一窄就被省略号截断。 */
    private TextFlow dykFact(String text) {
        Text t = new Text("• " + text);
        t.setFont(Font.font(12.5));
        t.setFill(Color.web(Ui.TEXT));
        TextFlow flow = new TextFlow(t);
        flow.setMaxWidth(Double.MAX_VALUE);
        flow.setLineSpacing(1.5);
        return flow;
    }

    /**
     * 用版式可靠的站点做底，卡片文本在本地逐条换成中文（见 CROP_SCRIPT 末尾的 KEEP 词典）。
     * 不直接换中文站：那边卡片版式不同，词条会竖排、平台版本还会串进卡片。
     */
    private static final String WIKI_HOME = "https://minecraft.wiki/";

    /**
     * 把 minecraft.wiki 首页的「两张 game drops 卡」搬到主页。
     * <p>
     * 以前是用 WebView 直接加载官网再裁切，但 WebKit 自己的网络栈请求特征会被 Cloudflare
     * 拦掉（表现为整块空白，或者永远停在「正在加载 minecraft.wiki …」），而同一时刻 Java 的
     * HttpClient 却能稳定拿到 200。所以现在改成：Java 抓首页 HTML → 解析两张卡 →
     * 下载图片（磁盘缓存）→ 用原生控件拼出来。好处是不依赖 WebView，网络抖动时还能显示
     * 上一次缓存下来的图，不会再出现「一直失败」。
     */
    private static final class WikiCardData {
        String imageUrl = "";
        String title = "";
        String link = "";
        String tagText = "";
        boolean tagUpcoming;
        final List<String> linkIcons = new ArrayList<>();
        final List<String> linkTexts = new ArrayList<>();
    }

    /** 卡片文案汉化表：官网是英文，本地显示中文；没命中的保留英文。 */
    private static final Map<String, String> WIKI_CN = new HashMap<>();
    static {
        WIKI_CN.put("Wilderness Bound", "荒野之旅");
        WIKI_CN.put("Latest", "最新");
        WIKI_CN.put("Fourth Drop 2026", "2026年第四次更新");
        WIKI_CN.put("Upcoming", "即将推出");
        WIKI_CN.put("Dappled Forest", "斑驳森林");
        WIKI_CN.put("Abandoned Camp", "废弃营地");
        WIKI_CN.put("Straw Bed", "稻草床");
        WIKI_CN.put("Cushion", "坐垫");
        WIKI_CN.put("Ice Caves", "冰洞");
        WIKI_CN.put("Frostbite", "冻伤");
        WIKI_CN.put("Ice Ball", "冰球");
        WIKI_CN.put("Icicle", "冰柱");
        WIKI_CN.put("Ice Crystal", "冰晶");
    }

    private static String wikiCn(String en) {
        if (en == null) return "";
        String v = WIKI_CN.get(en.trim());
        return v != null ? v : en.trim();
    }

    /** 图片缓存目录。放 APPDATA 下，重启后还在，断网也能出图。 */
    private static Path wikiCacheDir() {
        String appdata = System.getenv("APPDATA");
        Path base = (appdata != null && !appdata.isEmpty())
                ? Path.of(appdata, "JWH-Launcher", "cache", "wiki")
                : Path.of(System.getProperty("java.io.tmpdir"), "jwh-wiki-cache");
        try { Files.createDirectories(base); } catch (Exception ignored) { }
        return base;
    }

    private static String wikiCacheName(String url) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x));
            String clean = url;
            int q = clean.indexOf('?');
            if (q >= 0) clean = clean.substring(0, q);
            int dot = clean.lastIndexOf('.');
            String ext = (dot > clean.lastIndexOf('/')) ? clean.substring(dot) : ".png";
            if (ext.length() > 5) ext = ".png";
            return sb + ext;
        } catch (Exception e) {
            return Integer.toHexString(url.hashCode()) + ".png";
        }
    }

    /**
     * 上次成功抓到的两张卡（官网原文），写在 cache/wiki/cards.properties。
     * 启动时先按它渲染，再去拉官网：官网换了内容 → 这次抓到就覆盖它，
     * 于是下一次启动开屏直接就是新内容；官网挂了 → 至少还是上次的真实内容。
     */
    private static Path wikiCardsFile() {
        return wikiCacheDir().resolve("cards.properties");
    }

    private static void saveWikiCards(List<WikiCardData> cards) {
        if (cards == null || cards.size() < 2) return;
        try {
            Properties p = new Properties();
            for (int i = 0; i < 2; i++) {
                WikiCardData d = cards.get(i);
                String k = "card" + i + ".";
                p.setProperty(k + "title", d.title == null ? "" : d.title);
                p.setProperty(k + "image", d.imageUrl == null ? "" : d.imageUrl);
                p.setProperty(k + "link", d.link == null ? "" : d.link);
                p.setProperty(k + "tag", d.tagText == null ? "" : d.tagText);
                p.setProperty(k + "upcoming", d.tagUpcoming ? "1" : "0");
                p.setProperty(k + "icons", String.join("|", d.linkIcons));
                p.setProperty(k + "texts", String.join("|", d.linkTexts));
            }
            p.setProperty("savedAt", String.valueOf(System.currentTimeMillis()));
            try (var w = Files.newBufferedWriter(wikiCardsFile(), StandardCharsets.UTF_8)) {
                p.store(w, "minecraft.wiki 主页 game drops 卡片（上次成功抓取的结果）");
            }
        } catch (Exception e) {
            System.err.println("[wiki] 缓存写入失败: " + e);
        }
    }

    private static List<WikiCardData> loadWikiCards() {
        Path f = wikiCardsFile();
        if (!Files.isRegularFile(f)) return null;
        try (var r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            Properties p = new Properties();
            p.load(r);
            List<WikiCardData> out = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                String k = "card" + i + ".";
                String title = p.getProperty(k + "title", "").trim();
                String image = p.getProperty(k + "image", "").trim();
                if (title.isEmpty() || image.isEmpty()) return null;
                WikiCardData d = new WikiCardData();
                d.title = title;
                d.imageUrl = image;
                d.link = p.getProperty(k + "link", "").trim();
                d.tagText = p.getProperty(k + "tag", "").trim();
                d.tagUpcoming = "1".equals(p.getProperty(k + "upcoming", "0"));
                for (String s : splitList(p.getProperty(k + "icons", ""))) d.linkIcons.add(s);
                for (String s : splitList(p.getProperty(k + "texts", ""))) d.linkTexts.add(s);
                out.add(d);
            }
            System.out.println("[wiki] 使用上次缓存 (" + p.getProperty("savedAt", "?") + ")");
            return out.size() >= 2 ? out : null;
        } catch (Exception e) {
            System.err.println("[wiki] 缓存读取失败: " + e);
            return null;
        }
    }

    private static List<String> splitList(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || s.isEmpty()) return out;
        for (String part : s.split("\\|")) {
            if (!part.isEmpty()) out.add(part);
        }
        return out;
    }

    private static byte[] httpGetBytes(String url) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(12))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(java.time.Duration.ofSeconds(20))
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .GET()
                .build();
        HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) throw new IOException("HTTP " + resp.statusCode());
        return resp.body();
    }

    /** 用 Java 的 HttpClient 把 wiki 首页 HTML 抓下来（WebView 直连会被 Cloudflare 拦）。 */
    private static String fetchWikiHtml() throws IOException, InterruptedException {
        byte[] bytes = httpGetBytes(WIKI_HOME);
        String body = new String(bytes, StandardCharsets.UTF_8);
        if (body.length() < 5000) throw new IOException("返回内容异常（长度 " + body.length() + "）");
        return body;
    }

    private static String wikiAbs(String path) {
        if (path.startsWith("http")) return path;
        return "https://minecraft.wiki" + path;
    }

    private static String xmlUnescape(String s) {
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#039;", "'").replace("&nbsp;", " ");
    }

    /** 从官网首页 HTML 里解析出两张卡：大图、标题、跳转链接、角标、底部词条。 */
    private static List<WikiCardData> parseWikiCards(String html) {
        List<WikiCardData> out = new ArrayList<>();
        if (html == null) return out;
        String[] chunks = html.split("mp-section mp-highlight");
        for (int i = 1; i < chunks.length && out.size() < 2; i++) {
            String s = chunks[i];
            // 最后一张卡之后紧跟着首页的「平台版本」等区块，不截断就会把它们里的
            // sprite-text 也当成词条解析进来（表现为出现 Chaos G… / Tiny Take… 之类）。
            int cut = s.indexOf("mp-platform-wrapper");
            if (cut > 0) s = s.substring(0, cut);
            WikiCardData d = new WikiCardData();

            Matcher mImg = Pattern.compile("src=\"(/images/thumb/[^\"]+)\"").matcher(s);
            if (mImg.find()) d.imageUrl = wikiAbs(mImg.group(1));

            Matcher mTitle = Pattern.compile(
                    "class=\"mp-highlight-title\"><a href=\"([^\"]+)\"[^>]*>([^<]+)</a>").matcher(s);
            if (mTitle.find()) {
                d.link = wikiAbs(mTitle.group(1));
                d.title = xmlUnescape(mTitle.group(2)).trim();
            }

            Matcher mTag = Pattern.compile("class=\"mp-highlight-tag([^\"]*)\">([^<]+)<").matcher(s);
            if (mTag.find()) {
                d.tagUpcoming = mTag.group(1).contains("upcoming");
                d.tagText = xmlUnescape(mTag.group(2)).trim();
            }

            Matcher mLink = Pattern.compile(
                    "src=\"(/images/[^\"]+?)\"[^>]*width=\"16\"[^>]*>.*?<span class=\"sprite-text\">([^<]+)</span>").matcher(s);
            while (mLink.find() && d.linkTexts.size() < 8) {
                d.linkIcons.add(wikiAbs(mLink.group(1)));
                d.linkTexts.add(xmlUnescape(mLink.group(2)).trim());
            }
            if (d.linkTexts.isEmpty()) {
                Matcher mTxt = Pattern.compile("<span class=\"sprite-text\">([^<]+)</span>").matcher(s);
                while (mTxt.find() && d.linkTexts.size() < 8) {
                    d.linkTexts.add(xmlUnescape(mTxt.group(1)).trim());
                }
            }
            if (!d.title.isEmpty() && !d.imageUrl.isEmpty()) out.add(d);
        }
        return out;
    }

    /** 官网数据拿不到时的内置内容（与当前官网一致），保证卡片任何时候都不是空白。 */
    private static List<WikiCardData> defaultWikiCards() {
        List<WikiCardData> list = new ArrayList<>();

        WikiCardData a = new WikiCardData();
        a.imageUrl = "https://minecraft.wiki/images/thumb/Wilderness_Bound_main_page_light.png/640px-Wilderness_Bound_main_page_light.png";
        a.title = "Wilderness Bound";
        a.link = "https://minecraft.wiki/w/Wilderness_Bound";
        a.tagText = "Latest";
        a.linkTexts.add("Dappled Forest");
        a.linkTexts.add("Abandoned Camp");
        a.linkTexts.add("Straw Bed");
        a.linkTexts.add("Cushion");
        a.linkIcons.add("https://minecraft.wiki/images/BiomeSprite_dappled-forest.png");
        a.linkIcons.add("https://minecraft.wiki/images/EnvSprite_abandoned-camp.png");
        a.linkIcons.add("https://minecraft.wiki/images/BlockSprite_straw-bed.png");
        a.linkIcons.add("https://minecraft.wiki/images/thumb/ItemSprite_white-cushion.png/16px-ItemSprite_white-cushion.png");
        list.add(a);

        WikiCardData b = new WikiCardData();
        b.imageUrl = "https://minecraft.wiki/images/thumb/Minwi_Mainpage_Highlight_-_Fourth_Drop_2026_Light.png/640px-Minwi_Mainpage_Highlight_-_Fourth_Drop_2026_Light.png";
        b.title = "Fourth Drop 2026";
        b.link = "https://minecraft.wiki/w/Fourth_Drop_2026";
        b.tagText = "Upcoming";
        b.tagUpcoming = true;
        b.linkTexts.add("Ice Caves");
        b.linkTexts.add("Frostbite");
        b.linkTexts.add("Ice Ball");
        b.linkTexts.add("Icicle");
        b.linkTexts.add("Ice Crystal");
        b.linkIcons.add("https://minecraft.wiki/images/BiomeSprite_ice-caves.png");
        b.linkIcons.add("https://minecraft.wiki/images/EntitySprite_frostbite.png");
        b.linkIcons.add("https://minecraft.wiki/images/ItemSprite_ice-ball.png");
        b.linkIcons.add("https://minecraft.wiki/images/Invicon_Icicle.png");
        b.linkIcons.add("https://minecraft.wiki/images/BlockSprite_ice-crystal.png");
        list.add(b);

        return list;
    }

    /** 读缓存图；没有缓存就读打包进来的兜底图（保证首次启动也能看到画面）。 */
    private static Image cachedCardImage(String url, int index) {
        try {
            Path f = wikiCacheDir().resolve(wikiCacheName(url));
            if (Files.isRegularFile(f)) {
                Image img = new Image(f.toUri().toString(), false);
                if (!img.isError() && img.getWidth() > 0) return img;
            }
        } catch (Exception ignored) { }
        try (var in = HomeView.class.getResourceAsStream("/wiki_card" + (index + 1) + ".png")) {
            if (in != null) {
                Image img = new Image(in);
                if (!img.isError() && img.getWidth() > 0) return img;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static Image cachedSmallImage(String url) {
        try {
            Path f = wikiCacheDir().resolve(wikiCacheName(url));
            if (Files.isRegularFile(f)) {
                Image img = new Image(f.toUri().toString(), false);
                if (!img.isError() && img.getWidth() > 0) return img;
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** 把 16:9 的原图裁成 2:1（卡片比例），居中裁，别把主体切歪。 */
    private static void cropImageTo2by1(ImageView iv, Image img) {
        if (img == null || img.getWidth() < 1 || img.getHeight() < 1) return;
        double w = img.getWidth();
        double h = img.getHeight();
        double want = w / 2.0;
        if (h > want) {
            iv.setViewport(new Rectangle2D(0, (h - want) / 2.0, w, want));
        } else {
            iv.setViewport(null);
        }
    }

    /** 后台下载一张图并写缓存；成功后在 UI 线程替换。失败就保持现有图。 */
    private static void refreshImageAsync(ImageView target, String url) {
        if (url == null || url.isEmpty()) return;
        CompletableFuture.supplyAsync(() -> {
            try { return httpGetBytes(url); } catch (Exception e) { return null; }
        }).thenAccept(bytes -> {
            if (bytes == null || bytes.length < 200) return;
            try {
                Files.write(wikiCacheDir().resolve(wikiCacheName(url)), bytes);
            } catch (Exception ignored) { }
            Platform.runLater(() -> {
                try {
                    Image img = new Image(new java.io.ByteArrayInputStream(bytes));
                    if (!img.isError() && img.getWidth() > 0) {
                        target.setImage(img);
                        cropImageTo2by1(target, img);
                    }
                } catch (Exception ignored) { }
            });
        });
    }

    /** 一张卡：背景图 + 左上标题 + 右上角标 + 底部词条条。 */
    private StackPane buildOneWikiCard(WikiCardData d, int index) {
        StackPane pane = new StackPane();
        // 关键：别让内容的 pref 宽度参与分配。底部词条条是 HBox，pref 宽度等于所有词条之和，
        // 一旦让它算进卡片宽度，两张卡就会按内容抢地方，词条还会溢到隔壁卡上。
        // 这里把 pref/min 压成 0，宽度完全由外层 HBox 均分。
        pane.setPrefWidth(0);
        pane.setMinWidth(0);
        pane.setMaxWidth(Double.MAX_VALUE);
        pane.setMaxHeight(Double.MAX_VALUE);
        HBox.setHgrow(pane, Priority.ALWAYS);
        pane.setStyle("-fx-background-color:" + Ui.PANEL + "; -fx-border-color:" + Ui.BORDER + "; -fx-border-width:1; -fx-background-radius:10; -fx-border-radius:10;");

        // 内容再宽也裁在本卡内
        Rectangle paneClip = new Rectangle();
        paneClip.widthProperty().bind(pane.widthProperty());
        paneClip.heightProperty().bind(pane.heightProperty());
        pane.setClip(paneClip);

        ImageView bg = new ImageView();
        bg.setPreserveRatio(true);
        bg.setSmooth(false);
        bg.fitWidthProperty().bind(pane.widthProperty());
        Image cached = cachedCardImage(d.imageUrl, index);
        if (cached != null) {
            bg.setImage(cached);
            cropImageTo2by1(bg, cached);
        }
        refreshImageAsync(bg, d.imageUrl);
        pane.getChildren().add(bg);

        Label title = new Label(wikiCn(d.title));
        title.setStyle("-fx-text-fill:white; -fx-font-size:19px; -fx-font-weight:bold;"
                + "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.85), 7, 0.6, 0, 1);");
        StackPane.setAlignment(title, Pos.TOP_LEFT);
        StackPane.setMargin(title, new Insets(10, 0, 0, 16));
        pane.getChildren().add(title);

        if (!d.tagText.isEmpty()) {
            Label tag = new Label(wikiCn(d.tagText));
            tag.setStyle("-fx-background-color:" + (d.tagUpcoming ? "#8a63d2" : "#3fa34d") + ";"
                    + "-fx-text-fill:white; -fx-font-size:11px; -fx-font-weight:bold;"
                    + "-fx-padding:3 9 3 9; -fx-background-radius:3;");
            StackPane.setAlignment(tag, Pos.TOP_RIGHT);
            StackPane.setMargin(tag, new Insets(10, 12, 0, 0));
            pane.getChildren().add(tag);
        }

        if (!d.linkTexts.isEmpty()) {
            HBox links = new HBox(6);
            links.setAlignment(Pos.CENTER_LEFT);
            links.setPadding(new Insets(4, 12, 4, 12));
            links.setMaxWidth(Double.MAX_VALUE);
            links.setMinWidth(0);
            links.setStyle("-fx-background-color:rgba(0,0,0,0.42);");
            for (int i = 0; i < d.linkTexts.size(); i++) {
                HBox item = new HBox(4);
                item.setAlignment(Pos.CENTER_LEFT);
                ImageView icon = new ImageView();
                icon.setFitWidth(14);
                icon.setFitHeight(14);
                icon.setSmooth(false);
                String iconUrl = (i < d.linkIcons.size()) ? d.linkIcons.get(i) : null;
                if (iconUrl != null) {
                    Image ic = cachedSmallImage(iconUrl);
                    if (ic != null) icon.setImage(ic);
                    else refreshImageAsync(icon, iconUrl);
                }
                Label txt = new Label(wikiCn(d.linkTexts.get(i)));
                txt.setStyle("-fx-text-fill:white; -fx-font-size:10px;");
                item.getChildren().addAll(icon, txt);
                links.getChildren().add(item);
            }
            StackPane.setAlignment(links, Pos.BOTTOM_CENTER);
            // 保持自然高度，否则 HBox 会被 StackPane 拉成整卡高度、背景色糊满整张图
            links.setMaxHeight(Region.USE_PREF_SIZE);
            pane.getChildren().add(links);
        }

        if (d.link != null && !d.link.isEmpty()) {
            pane.setCursor(Cursor.HAND);
            pane.setOnMouseClicked(e -> {
                this.app.openUrl(d.link);
                e.consume();
            });
        }
        return pane;
    }

    private HBox buildWikiRow(List<WikiCardData> data) {
        HBox row = new HBox(8);
        row.setAlignment(Pos.CENTER_LEFT);
        row.setFillHeight(true);
        row.setMaxWidth(Double.MAX_VALUE);
        row.setMaxHeight(Double.MAX_VALUE);
        for (int i = 0; i < data.size() && i < 2; i++) {
            row.getChildren().add(buildOneWikiCard(data.get(i), i));
        }
        return row;
    }

    private StackPane buildWikiCard(Region host) {
        StackPane content = new StackPane();
        // 开屏先用「上次成功抓到的官网内容」，没有才退回内置兜底
        List<WikiCardData> cached = loadWikiCards();
        content.getChildren().setAll(buildWikiRow((cached != null && cached.size() >= 2)
                ? cached : defaultWikiCards()));

        // 后台拉官网首页：拿到两张卡就落盘 + 刷新界面；下次启动开屏直接就是新内容
        CompletableFuture.supplyAsync(() -> {
            try {
                return parseWikiCards(fetchWikiHtml());
            } catch (Exception e) {
                System.err.println("[wiki] 首页抓取失败: " + e);
                return null;
            }
        }).thenAccept(list -> {
            if (list == null || list.size() < 2) return;
            saveWikiCards(list);
            System.out.println("[wiki] 官网卡片已更新: " + list.get(0).title + " / " + list.get(1).title);
            Platform.runLater(() -> content.getChildren().setAll(buildWikiRow(list)));
        });

        StackPane card = new StackPane(content);
        card.setStyle("-fx-background-color:" + Ui.PANEL + "; -fx-background-radius:6; -fx-border-radius:6;"
                + "-fx-border-color:" + Ui.BORDER + "; -fx-border-width:2;");
        // 横向撑满内容区；高度按「两张卡各 2:1」算（两卡之间留 8px 缝），
        // 再压一个「不超过可用高 42%」的上限：全屏后窗口变宽，只按宽度算高度会把
        // 下面的「你知道吗」面板和启动键挤出可见区。
        card.prefWidthProperty().bind(host.widthProperty().subtract(32));
        card.prefHeightProperty().bind(javafx.beans.binding.Bindings.max(
                javafx.beans.binding.Bindings.min(
                        card.prefWidthProperty().subtract(8).divide(4),
                        host.heightProperty().multiply(0.42)),
                150.0));
        card.setMinSize(0, Region.USE_PREF_SIZE);
        card.setMaxSize(Double.MAX_VALUE, Region.USE_PREF_SIZE);

        Rectangle clip = new Rectangle();
        clip.setArcWidth(12);
        clip.setArcHeight(12);
        clip.widthProperty().bind(card.widthProperty());
        clip.heightProperty().bind(card.heightProperty());
        card.setClip(clip);

        return card;
    }
    // ================= BBSMC 地图区（网页式卡片网格） =================

    /** 卡片行容器（ScrollPane 里，每行两张卡）。 */
    private VBox mapGrid;
    /** 搜索栏（放在滚动区第一行，随内容一起滚动，不吸顶）。 */
    private HBox mapBar;
    /** MC百科入口（滚动区第一行，跟搜索栏一起滚）。 */
    private HBox mapMcRow;
    private ScrollPane mapScroll;
    private TextField mapSearch;
    private ComboBox<String> mapSort;
    private Label mapStatus;
    private Button mapMoreBtn;
    /** 当前已拿到手的地图条目（重排卡片时用）。 */
    private final java.util.List<BbsmcMaps.Item> mapItems = new java.util.ArrayList<>();
    /** 是否正在请求（避免连续回车/切排序打出一串并发请求）。 */
    private boolean mapLoading;
    /** 面板是否已经拉过第一批数据。 */
    private boolean mapLoadedOnce;
    /** 新一轮数据落地后要不要把滚动位置拉回顶部（等内容真正布局完再拉）。 */
    private boolean mapWantTop;
    /** 站点的命中总数，用于「共 N 张」。 */
    private int mapTotal;
    /** 每页条数（与站点默认一致）。 */
    private static final int MAP_PAGE = 20;

    /**
     * BBSMC 地图面板：把站点的「搜索 + 两列大图卡片」按网页样式映射到主页维基卡下方那块空白。
     * <p>
     * 数据走 api.bbsmc.net 的 v2 接口（与 Modrinth 同构），不解析网页、不开 WebView；
     * 卡片是 ScrollPane 里的两列行（每行两个等宽卡片），竖向滚动条常驻，滚轮上下翻。
     * 下载时优先取 cdn.bbsmc.net 直链，在启动器内下完并解到实例 saves；
     * 作者只上传网盘（disk_only）的资源没有直链，会把网盘页交给浏览器并明确提示。
     */
    /**
     * 滚动区最上面的站点入口：抠好的图标 + 名称，点一下打开官网。
     */
    private VBox buildEntry(String iconPath, String label, String url) {
        ImageView iv = new ImageView();
        try (var in = HomeView.class.getResourceAsStream(iconPath)) {
            if (in != null) {
                Image icon = new Image(in);
                if (!icon.isError() && icon.getWidth() > 0) iv.setImage(icon);
            }
        } catch (Exception ignored) { }
        iv.setFitHeight(34);
        iv.setPreserveRatio(true);
        iv.setSmooth(true);

        Label name = new Label(label);
        name.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:13px;");

        VBox box = new VBox(3, iv, name);
        box.setAlignment(Pos.TOP_CENTER);
        box.setMinWidth(Region.USE_PREF_SIZE);
        box.setMaxWidth(Region.USE_PREF_SIZE);
        box.setPadding(new Insets(1, 8, 1, 3));
        box.setCursor(Cursor.HAND);
        box.setOnMouseEntered(e -> name.setStyle("-fx-text-fill:" + Ui.ACCENT + "; -fx-font-size:13px;"));
        box.setOnMouseExited(e -> name.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:13px;"));
        box.setOnMouseClicked(e -> {
            try {
                app.openUrl(url);
            } catch (Exception ex) {
                Ui.error("打不开 " + label, String.valueOf(ex.getMessage()));
            }
        });
        return box;
    }

    /** 滚动区最上面那一排站点入口：MC百科 + MC维基百科 + BBSMC，靠左横排。 */
    private HBox buildMcRow() {
        HBox row = new HBox(14,
                this.buildEntry("/mcmod_icon.png", "MC百科", "https://www.mcmod.cn/"),
                this.buildEntry("/mcwiki_icon.png", "MC维基百科", "https://zh.minecraft.wiki/"),
                this.buildEntry("/bbsmc_icon.png", "BBSMC", "https://bbsmc.net/"));
        row.setAlignment(Pos.TOP_LEFT);
        row.setPadding(new Insets(0, 0, 0, 2));
        row.setMinWidth(0);
        row.setMaxWidth(Double.MAX_VALUE);
        return row;
    }

    private VBox buildMapPanel() {
        VBox panel = new VBox(6);
        panel.setPadding(new Insets(0, 0, 0, 0));
        panel.setStyle("-fx-background-color:transparent;");
        panel.setMinWidth(0);
        panel.setMinHeight(0);
        panel.setMaxWidth(Double.MAX_VALUE);
        panel.setMaxHeight(Double.MAX_VALUE);

        mapSearch = new TextField();
        mapSearch.setPromptText("搜索 地图…");
        mapSearch.setPrefColumnCount(5);
        mapSearch.setStyle("-fx-background-color:" + Ui.BG_LIGHT + "; -fx-text-fill:" + Ui.TEXT
                + "; -fx-prompt-text-fill:" + Ui.TEXT_DIM + "; -fx-background-radius:6; -fx-border-radius:6;"
                + "-fx-border-color:" + Ui.BORDER + "; -fx-border-width:1; -fx-padding:6 12; -fx-font-size:14px;"
                + "-fx-focus-color:transparent; -fx-faint-focus-color:transparent;");
        HBox.setHgrow(mapSearch, Priority.ALWAYS);
        mapSearch.setOnAction(e -> reloadMaps());
        // 边打字边搜会打出一串请求：停顿 500ms 再发
        PauseTransition debounce = new PauseTransition(Duration.millis(500));
        debounce.setOnFinished(e -> reloadMaps());
        mapSearch.textProperty().addListener((o, a, b) -> debounce.playFromStart());

        mapSort = new ComboBox<>();
        mapSort.getItems().addAll("热门", "最新");
        mapSort.getSelectionModel().select(0);
        mapSort.setPrefWidth(96);
        mapSort.setMinWidth(96);
        mapSort.setStyle("-fx-background-color:" + Ui.BG_LIGHT + "; -fx-text-fill:" + Ui.TEXT
                + "; -fx-background-radius:6; -fx-border-radius:6;"
                + "-fx-border-color:" + Ui.BORDER + "; -fx-border-width:1; -fx-font-size:13px;");
        mapSort.setOnAction(e -> reloadMaps());

        // 工具栏只留「搜索 + 排序」，和网页顶部一致；它放在滚动区里，翻页时跟着一起走
        HBox bar = new HBox(6, mapSearch, mapSort);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setMinWidth(0);
        bar.setMaxWidth(Double.MAX_VALUE);
        this.mapBar = bar;

        mapGrid = new VBox(6);
        mapGrid.setPadding(new Insets(0, 2, 4, 2));
        mapGrid.setStyle("-fx-background-color:transparent;");
        mapGrid.setFillWidth(true);

        // MC百科 / MC维基百科 入口放在滚动内容的最前面：跟搜索栏、卡片一起随滚动条上下走
        HBox mcRow = this.buildMcRow();
        this.mapMcRow = mcRow;
        mapGrid.getChildren().addAll(mcRow, bar);

        mapScroll = new ScrollPane(mapGrid);
        mapScroll.setFitToWidth(true);
        mapScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        mapScroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.ALWAYS);
        mapScroll.setPannable(false);
        // 滚动区按内容（十几张卡片）算出来的 pref/min 高度会把整个窗口顶高，
        // 这里明确不要它参与尺寸计算，只让 VBox 的 Vgrow 分配高度
        mapScroll.setMinHeight(0);
        mapScroll.setPrefHeight(0);
        mapScroll.setStyle("-fx-background:transparent; -fx-background-color:transparent;"
                + "-fx-border-color:transparent; -fx-padding:0; -fx-background-insets:0;");
        VBox.setVgrow(mapScroll, Priority.ALWAYS);
        // 内容高度变了说明这一批卡片已经排好版，这时再把滚动位置归零，
        // 否则 setVvalue(0) 会在布局前执行、随后被 ScrollPane 自己的焦点滚动覆盖。
        mapGrid.heightProperty().addListener((o, ov, nv) -> {
            if (mapWantTop && nv.doubleValue() > 10) {
                mapWantTop = false;
                mapScroll.setVvalue(0);
                Platform.runLater(() -> mapScroll.setVvalue(0));
            }
        });
        // 视口尺寸一变（窗口启动时从小归位、或用户拉伸窗口），ScrollPane 会按比例
        // 保留旧位置，这里直接把它拉回顶部，避免首屏看到的是中间几行
        mapScroll.heightProperty().addListener((o, ov, nv) -> {
            if (!mapItems.isEmpty() && nv.doubleValue() > 40) scrollMapsToTop();
        });

        mapStatus = new Label("");
        mapStatus.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:10.5px;");
        mapStatus.setTextOverrun(OverrunStyle.ELLIPSIS);

        mapMoreBtn = new Button("加载更多");
        mapMoreBtn.setStyle("-fx-background-color:" + Ui.BG_LIGHT + "; -fx-text-fill:" + Ui.TEXT
                + "; -fx-background-radius:6;"
                + "-fx-font-size:11px; -fx-padding:2 9; -fx-cursor:hand;");
        mapMoreBtn.setVisible(false);
        mapMoreBtn.setOnAction(e -> loadMaps(false));

        Region footSpacer = new Region();
        HBox.setHgrow(footSpacer, Priority.ALWAYS);
        HBox foot = new HBox(8, mapStatus, footSpacer, mapMoreBtn);
        foot.setAlignment(Pos.CENTER_LEFT);

        // 搜索栏是滚动内容的第一行，随内容一起滚；面板只留滚动区
        panel.getChildren().add(mapScroll);

        // 面板第一次进场景时再拉数据，避免主页没显示就开始发请求
        panel.sceneProperty().addListener((o, was, now) -> {
            if (now != null && !mapLoadedOnce) {
                mapLoadedOnce = true;
                reloadMaps();
                // 窗口从小尺寸归位后 ScrollPane 会按比例保留旧位置，1.2s 后再归一次顶
                javafx.animation.PauseTransition settle =
                        new javafx.animation.PauseTransition(javafx.util.Duration.millis(1200));
                settle.setOnFinished(e -> scrollMapsToTop());
                settle.play();
            }
        });
        return panel;
    }

    /** 把地图滚动位置拉回顶部：连发两轮 runLater，避开布局与焦点滚动的时序。 */
    private void scrollMapsToTop() {
        if (mapScroll == null) return;
        mapWantTop = true;
        Platform.runLater(() -> mapScroll.setVvalue(0));
        Platform.runLater(() -> Platform.runLater(() -> mapScroll.setVvalue(0)));
    }

    /** 按 2 张一行重排卡片（数据变了或「加载更多」后调用）。 */
    private void rebuildMapRows() {
        if (mapGrid == null) return;
        // 只清卡片行，搜索栏（mapBar）和 MC百科入口（mapMcRow）留在最前面，免得重建时丢焦点
        mapGrid.getChildren().removeIf(n -> n != mapBar && n != mapMcRow);
        if (mapItems.isEmpty()) {
            Label empty = new Label("暂无地图");
            empty.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");
            empty.setPadding(new Insets(16, 0, 0, 4));
            mapGrid.getChildren().add(empty);
            return;
        }
        for (int i = 0; i < mapItems.size(); i += 2) {
            HBox row = new HBox(8);
            row.setAlignment(Pos.TOP_LEFT);
            row.setFillHeight(true);
            row.setMinWidth(0);
            row.setMaxWidth(Double.MAX_VALUE);

            VBox a = buildMapCard(mapItems.get(i));
            HBox.setHgrow(a, Priority.ALWAYS);
            row.getChildren().add(a);

            VBox b = (i + 1 < mapItems.size()) ? buildMapCard(mapItems.get(i + 1)) : null;
            if (b != null) {
                HBox.setHgrow(b, Priority.ALWAYS);
                row.getChildren().add(b);
            } else {
                // 落单的最后一张：补一个弹性占位，保证它只占半行
                Region filler = new Region();
                filler.setMinWidth(0);
                HBox.setHgrow(filler, Priority.ALWAYS);
                row.getChildren().add(filler);
            }
            // 两列严格等宽：不管标题/简介内容多长，卡片都各占半行
            row.widthProperty().addListener((o, ov, nv) -> {
                double w = Math.max(70, (nv.doubleValue() - 8) / 2);
                a.setPrefWidth(w);
                if (b != null) b.setPrefWidth(w);
            });
            mapGrid.getChildren().add(row);
        }
    }

    /** 重新拉第一页（换关键词 / 换排序）。 */
    private void reloadMaps() {
        if (mapGrid == null) return;
        mapItems.clear();
        mapTotal = 0;
        loadMaps(true);
    }

    /** 拉一页地图；reset=true 时替换内容，否则追加。 */
    private void loadMaps(boolean reset) {
        if (mapGrid == null || mapLoading) return;
        mapLoading = true;
        if (mapMoreBtn != null) mapMoreBtn.setDisable(true);
        mapStatus.setText("正在加载…");
        String q = mapSearch == null ? "" : mapSearch.getText();
        String idx = (mapSort != null && mapSort.getSelectionModel().getSelectedIndex() == 1) ? "newest" : "downloads";
        int offset = reset ? 0 : mapItems.size();
        Ui.async2(() -> BbsmcMaps.search(q, idx, offset, MAP_PAGE), res -> {
            mapLoading = false;
            if (res == null) return;
            if (reset) mapItems.clear();
            mapItems.addAll(res.items);
            mapTotal = res.total;
            rebuildMapRows();
            // 新一批数据落地：滚动位置回到顶部（等内容排好版再拉，否则会被布局覆盖）
            if (reset) scrollMapsToTop();
            String msg = mapTotal > 0
                    ? "地图 · 共 " + BbsmcMaps.num(mapTotal) + " 张，已显示 " + mapItems.size() + " 张"
                    : "没有找到地图";
            if (q != null && !q.isBlank()) msg = "「" + q.trim() + "」· " + msg;
            mapStatus.setText(msg);
            mapMoreBtn.setVisible(mapTotal > mapItems.size());
            mapMoreBtn.setDisable(res.items.isEmpty());
        }, err -> {
            mapLoading = false;
            mapStatus.setText("加载失败：" + (err.getMessage() == null ? "网络异常" : err.getMessage()));
            if (mapMoreBtn != null) mapMoreBtn.setDisable(false);
        });
    }

    /**
     * 一张网页式地图卡：大封面 + 左下角项目小图标 + 标题/作者/简介/标签 + 底部下载数与下载键。
     * 卡宽由所在行平分（Hgrow），封面高度固定，不随窗口宽度算比例。
     */
    private VBox buildMapCard(BbsmcMaps.Item it) {
        VBox card = new VBox(0);
        card.setStyle("-fx-background-color:" + Ui.PANEL + "; -fx-background-radius:8; -fx-border-radius:8;"
                + "-fx-border-color:" + Ui.BORDER + "; -fx-border-width:1;");
        card.setMinWidth(0);
        card.setPrefWidth(200);
        card.setMaxWidth(Double.MAX_VALUE);
        card.setMaxHeight(Double.MAX_VALUE);
        // 整卡可点：进 BBSMC 官网详情页（下载在官网完成）
        card.setCursor(Cursor.HAND);
        card.setOnMouseClicked(e -> openMapPage(it));

        // ---- 封面（等比铺满后裁掉溢出部分，图片本身绝不拉伸变形） ----
        ImageView cover = new ImageView();
        cover.setPreserveRatio(true);
        cover.setSmooth(true);
        cover.setImage(Ui.GRASS_BLOCK);

        StackPane coverBox = new StackPane(cover);
        coverBox.setStyle("-fx-background-color:" + Ui.BG + ";");
        coverBox.setMinHeight(76);
        coverBox.setPrefHeight(76);
        coverBox.setMaxHeight(76);
        coverBox.setMinWidth(0);
        cover.fitWidthProperty().bind(coverBox.widthProperty());
        Rectangle clip = new Rectangle();
        clip.setArcWidth(16);
        clip.setArcHeight(16);
        clip.widthProperty().bind(coverBox.widthProperty());
        clip.heightProperty().bind(coverBox.heightProperty());
        coverBox.setClip(clip);

        // 左上角项目图标（网页里骑在封面左侧的小方块）
        ImageView mini = new ImageView(Ui.GRASS_BLOCK);
        mini.setFitWidth(28);
        mini.setFitHeight(28);
        mini.setPreserveRatio(false);
        mini.setSmooth(true);
        StackPane miniBox = new StackPane(mini);
        miniBox.setMinSize(30, 30);
        miniBox.setPrefSize(30, 30);
        miniBox.setMaxSize(30, 30);
        miniBox.setStyle("-fx-background-color:" + Ui.PANEL + "; -fx-background-radius:6; -fx-border-color:" + Ui.BORDER + ";"
                + "-fx-border-radius:6; -fx-border-width:1;");
        StackPane.setAlignment(miniBox, Pos.BOTTOM_LEFT);
        StackPane.setMargin(miniBox, new Insets(0, 0, -10, 9));
        coverBox.getChildren().add(miniBox);

        // ---- 文字区 ----
        Label titleL = new Label(it.title);
        titleL.setStyle("-fx-font-size:15px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
        titleL.setTextOverrun(OverrunStyle.ELLIPSIS);
        titleL.setMaxWidth(Double.MAX_VALUE);
        titleL.setMinWidth(0);

        StringBuilder au = new StringBuilder();
        if (it.author != null && !it.author.isBlank()) au.append("by ").append(it.author);
        if (it.modified > 0) au.append(au.length() > 0 ? " · " : "").append("更新于 ").append(BbsmcMaps.ago(it.modified));
        Label authorL = new Label(au.toString());
        authorL.setStyle("-fx-font-size:12.5px; -fx-text-fill:" + Ui.TEXT_DIM + ";");
        authorL.setTextOverrun(OverrunStyle.ELLIPSIS);
        authorL.setMaxWidth(Double.MAX_VALUE);
        authorL.setMinWidth(0);

        Label descL = new Label(it.description == null || it.description.isBlank()
                ? "（作者没有写简介）" : it.description);
        descL.setStyle("-fx-font-size:12.5px; -fx-text-fill:" + Ui.TEXT_DIM + ";");
        descL.setWrapText(true);
        descL.setMaxHeight(18);
        descL.setMinHeight(18);
        descL.setTextOverrun(OverrunStyle.ELLIPSIS);
        descL.setMaxWidth(Double.MAX_VALUE);
        descL.setMinWidth(0);

        javafx.scene.layout.FlowPane tagBox = new javafx.scene.layout.FlowPane(4, 4);
        tagBox.setMinWidth(0);
        tagBox.setMaxWidth(Double.MAX_VALUE);
        tagBox.setPrefWrapLength(180);
        for (int i = 0; i < it.tags.size() && i < 3; i++) tagBox.getChildren().add(mapTag(it.tags.get(i)));

        Label dlL = new Label("↓ " + BbsmcMaps.num(it.downloads));
        dlL.setStyle("-fx-font-size:12.5px; -fx-text-fill:" + Ui.TEXT_DIM + ";");
        Label followL = new Label("♥ " + it.follows);
        followL.setStyle("-fx-font-size:12.5px; -fx-text-fill:" + Ui.TEXT_DIM + ";");
        HBox numBox = new HBox(8, dlL, followL);
        numBox.setAlignment(Pos.CENTER_LEFT);

        // 不再内置下载：卡内只留统计，点整卡跳 BBSMC 官网详情页下载
        Label goL = new Label("官网下载 ↗");
        goL.setStyle("-fx-font-size:12.5px; -fx-text-fill:" + Ui.ACCENT + "; -fx-cursor:hand;");
        Region bottomSpacer = new Region();
        HBox.setHgrow(bottomSpacer, Priority.ALWAYS);
        HBox bottom = new HBox(6, numBox, bottomSpacer, goL);
        bottom.setAlignment(Pos.CENTER_LEFT);
        bottom.setMinWidth(0);

        VBox body = new VBox(3, titleL, authorL, descL, tagBox, bottom);
        body.setPadding(new Insets(8, 8, 5, 8));
        body.setMinWidth(0);
        body.setMaxWidth(Double.MAX_VALUE);
        VBox.setVgrow(body, Priority.ALWAYS);

        card.getChildren().addAll(coverBox, body);

        // ---- 两张图各自异步就位，失败保持草方块占位 ----
        if (it.thumb != null && !it.thumb.isBlank()) {
            Image c = IconCache.cached(it.thumb, 360);
            if (c != null) cover.setImage(c);
            else IconCache.ensure(it.thumb, 360, cover::setImage);
        }
        if (it.icon != null && !it.icon.isBlank()) {
            Image c = IconCache.cached(it.icon, 34);
            if (c != null) mini.setImage(c);
            else IconCache.ensure(it.icon, 34, mini::setImage);
        }
        return card;
    }



    /** 标签小胶囊。 */
    private static Label mapTag(String text) {
        Label l = new Label(text);
        l.setStyle("-fx-background-color:" + Ui.BG_LIGHT + "; -fx-background-radius:4; -fx-padding:1 6;"
                + "-fx-font-size:11.5px; -fx-text-fill:" + Ui.TEXT_DIM + ";");
        return l;
    }

    /** 点卡片 → 打开 BBSMC 官网详情页（下载统一在官网完成）。 */
    private void openMapPage(BbsmcMaps.Item it) {
        try {
            app.openUrl(it.pageUrl());
        } catch (Exception ex) {
            Ui.error("打不开官网页面", String.valueOf(ex.getMessage()));
        }
    }

    /** 点「下载」：先查该版本的文件形态，直链就地下载，网盘则提示并给浏览器链接。 */
    private void startMapDownload(BbsmcMaps.Item item, Button btn) {
        if (item.latestVersion == null || item.latestVersion.isBlank()) {
            Ui.error("暂时无法下载", "这张地图在站点上还没有可下载的版本。");
            return;
        }
        btn.setDisable(true);
        btn.setText("查询…");
        Ui.async2(() -> BbsmcMaps.release(item.latestVersion), rel -> {
            if (!rel.directDownloadable()) {
                btn.setDisable(false);
                btn.setText("网盘");
                String plat = BbsmcMaps.platformLabel(rel.platform.isBlank() ? rel.diskUrl : rel.platform);
                boolean go = Ui.confirm("该地图只提供网盘下载",
                        "《" + item.title + "》的作者没有在 BBSMC 上传直链文件，只放了 " + plat + " 分享链接。\n\n"
                                + "这类资源启动器拿不到文件本身，无法在启动器内自动下载；\n"
                                + "要现在用浏览器打开网盘页面吗？（需要登录网盘后自己转存下载）");
                if (go && rel.diskUrl != null && !rel.diskUrl.isBlank()) {
                    app.openUrl(rel.diskUrl);
                }
                return;
            }
            runMapDownload(item, rel, btn);
        }, err -> {
            btn.setDisable(false);
            btn.setText("下载");
            Ui.error("获取下载地址失败", err);
        });
    }

    /** 真正下载 + 解压安装到实例存档目录。 */
    private void runMapDownload(BbsmcMaps.Item item, BbsmcMaps.Release rel, Button btn) {
        Path saves = savesDirForMap();
        if (saves == null) {
            btn.setDisable(false);
            btn.setText("下载");
            Ui.error("还没有可用的游戏实例",
                    "地图要装进某个实例的存档目录（saves）。\n请先在左侧列表里选中一个已安装的版本，再点下载。");
            return;
        }
        app.showToast("开始下载《" + item.title + "》…");
        Ui.async2(() -> {
            Path tmp = Files.createTempDirectory("jwh-map-");
            try {
                Path zip = tmp.resolve("map.zip");
                long total = Http.contentLength(rel.url);
                Http.DownloadControl ctl = new Http.DownloadControl() {
                    @Override
                    public void onBytes(long bytes) {
                        String t = total > 0
                                ? Math.min(99, (int) (bytes * 100 / total)) + "%"
                                : (bytes / (1024 * 1024)) + "MB";
                        Platform.runLater(() -> btn.setText(t));
                    }

                    @Override
                    public boolean isCancelled() {
                        return false;
                    }
                };
                // 地图包是 ZIP：走统一入口，结构校验通过才解压（避免半截包解出坏存档）
                if (!com.jwh.launcher.download.Downloader.fetch(zip, -1,
                        com.jwh.launcher.download.ArtifactProbe.Kind.ZIP, "map-download", ctl,
                        com.jwh.launcher.download.Downloader.Policy.of(300, 900), rel.url)) {
                    throw new java.io.IOException("下载失败（连接被中断或服务器拒绝）");
                }
                Path unz = tmp.resolve("unz");
                Files.createDirectories(unz);
                ModpackImporter.unzip(zip, unz);
                Path root = ModpackImporter.detectRoot(unz);
                Files.createDirectories(saves);
                String installed;
                if (Files.isRegularFile(root.resolve("level.dat"))) {
                    // 单世界散文件包：整包放进以地图名命名的世界目录
                    String base = safeWorldName(item.title);
                    Path world = saves.resolve(base);
                    if (Files.exists(world)) world = saves.resolve(base + "-" + Math.abs(item.id.hashCode() % 1000));
                    Files.createDirectories(world);
                    try (var s = Files.list(root)) {
                        for (Path p : s.toList()) {
                            Path dst = world.resolve(p.getFileName().toString()).normalize();
                            if (!dst.startsWith(world)) throw new java.io.IOException("压缩包内有非法路径");
                            Files.move(p, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                    installed = world.getFileName().toString();
                } else {
                    // 已带世界文件夹（或多个子目录）：直接并进 saves
                    ModpackImporter.mergeInto(root, saves);
                    installed = "存档目录";
                }
                return installed;
            } finally {
                try {
                    ModpackImporter.deleteRecursively(tmp);
                } catch (Exception ignored) {
                }
            }
        }, installed -> {
            btn.setText("已下载");
            btn.setDisable(true);
            app.showToast("《" + item.title + "》已" + ("存档目录".equals(installed) ? "安装到" : "放入") + " " + saves.toAbsolutePath());
        }, err -> {
            btn.setText("重试");
            btn.setDisable(false);
            Ui.error("下载失败", err);
        });
    }

    /** 地图落点：当前选中实例的 saves；没开隔离就用全局存档目录。无实例返回 null。 */
    private Path savesDirForMap() {
        if (!app.config.versionIsolation) {
            return app.config.minecraftPath().resolve("saves");
        }
        LocalVersions.LocalVersion sel = versionList.getSelectionModel().getSelectedItem();
        if (sel == null && !versionList.getItems().isEmpty()) sel = versionList.getItems().get(0);
        if (sel == null) return null;
        return app.config.gameDirFor(sel.id()).resolve("saves");
    }

    /** 地图标题 → 合法的世界文件夹名（Windows 不允许 \ / : * ? " < > |）。 */
    private static String safeWorldName(String title) {
        String s = title == null ? "map" : title.trim();
        s = s.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (s.length() > 40) s = s.substring(0, 40);
        return s.isBlank() ? "map" : s;
    }


    /** 启动游戏 + 实例切换箭头：与左侧「多人游戏」等宽的紫色整块钮，箭头嵌在钮内右侧；底座下沿再嵌一行已选版本号。 */
    private VBox buildLaunchGroup() {
        Polygon tri = new Polygon(0.0, 7.0, 6.0, 1.0, 12.0, 7.0);
        tri.setFill(Color.WHITE);
        this.launchArrow = new StackPane(tri);
        this.launchArrow.setPrefWidth(24);
        this.launchArrow.setMinWidth(24);
        this.launchArrow.setPrefHeight(56);
        this.launchArrow.setCursor(Cursor.HAND);
        this.launchArrow.setStyle("-fx-background-color:transparent;");
        this.launchArrow.setOnMouseClicked(e -> this.toggleInstancePopup(this.launchArrow));

        // 启动按钮本体：透明底只承文字，整块紫色由 btnRow 底座承担，避免继承全局 .button 深灰描边。
        this.launchBtn.setStyle("-fx-background-color:transparent; -fx-border-color:transparent; -fx-background-radius:12;"
                + " -fx-text-fill:#ffffff; -fx-font-size:16px; -fx-font-weight:bold; -fx-cursor:hand;");
        this.launchBtn.setPrefHeight(56);
        HBox.setHgrow(this.launchBtn, Priority.ALWAYS);
        this.launchBtn.setOnAction(e -> launch());

        HBox btnRow = new HBox(10, this.launchBtn, this.launchArrow);
        btnRow.setAlignment(Pos.CENTER);
        btnRow.setPrefWidth(188);
        btnRow.setMinWidth(188);
        btnRow.setPrefHeight(56);
        btnRow.setStyle("-fx-background-color:#733e6f; -fx-background-radius:12;"
                + " -fx-effect: dropshadow(gaussian, rgba(0,0,0,0.25), 5, 0, 0, 2);");

        // 已选版本号：直接嵌在按钮下沿，白字，超出省略
        launchVerLabel.setStyle("-fx-text-fill:rgba(255,255,255,0.82); -fx-font-size:11px;");
        launchVerLabel.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        launchVerLabel.setMaxWidth(188);
        HBox verRow = new HBox(launchVerLabel);
        verRow.setAlignment(Pos.CENTER);
        verRow.setPadding(new Insets(0, 0, 6, 0));

        VBox group = new VBox(0, btnRow, verRow);
        group.setAlignment(Pos.CENTER);
        group.setMaxWidth(Region.USE_PREF_SIZE);
        group.setMinWidth(Region.USE_PREF_SIZE);
        group.setMaxHeight(Region.USE_PREF_SIZE); // 防止被父容器纵向拉伸
        group.setMinHeight(Region.USE_PREF_SIZE);
        group.setStyle("-fx-background-color:transparent;");
        return group;
    }

    /** 箭头点击：展开/收起已安装版本列表（向上弹出）。 */
    private void toggleInstancePopup(javafx.scene.Node anchor) {
        if (this.instancePopup != null && this.instancePopup.isShowing()) {
            this.instancePopup.hide();
            return;
        }
        if (anchor == null || anchor.getScene() == null) {
            return;
        }
        if (this.instancePopup == null) {
            this.instancePopup = new Popup();
            this.instancePopup.setHideOnEscape(true);
        }
        this.instancePopup.getContent().setAll(this.buildInstanceMenu());
        // autoHide 先关：在 MOUSE_CLICKED 里直接 show 且 autoHide=true 时，
        // JavaFX 会把同一次点击当成“外部点击”立刻把弹层关掉（表现为点了没反应）。
        this.instancePopup.setAutoHide(false);
        javafx.stage.Window owner = anchor.getScene().getWindow();
        if (owner != null && owner.isShowing()) {
            this.instancePopup.show(owner, 0, 0);
        } else {
            this.instancePopup.show(anchor, 0, 0);
        }
        this.positionInstancePopup(anchor);
        javafx.application.Platform.runLater(() -> {
            if (this.instancePopup != null && this.instancePopup.isShowing()) {
                this.instancePopup.setAutoHide(true);
            }
        });
    }

    /** 弹层贴着箭头上沿、右缘与箭头右缘对齐（并夹在屏幕内，绝不出屏）。 */
    private void positionInstancePopup(javafx.scene.Node anchor) {
        if (this.instancePopup == null || !this.instancePopup.isShowing()) {
            return;
        }
        javafx.scene.Node content = this.instancePopup.getContent().get(0);
        content.applyCss();
        content.autosize();
        Bounds ab = anchor.localToScreen(anchor.getBoundsInLocal());
        Bounds cb = content.localToScreen(content.getBoundsInLocal());
        if (ab == null || cb == null) {
            return;
        }
        javafx.geometry.Rectangle2D screen = javafx.stage.Screen.getPrimary().getVisualBounds();
        double w = Math.max(cb.getWidth(), content.prefWidth(-1));
        double h = Math.max(cb.getHeight(), content.prefHeight(-1));
        double x = ab.getMaxX() - w;
        double y = ab.getMinY() - h - 6;
        x = Math.min(x, screen.getMaxX() - w - 8);
        x = Math.max(screen.getMinX() + 8, x);
        y = Math.max(screen.getMinY() + 8, y);
        this.instancePopup.setX(x);
        this.instancePopup.setY(y);
    }

    /** 实例下拉列表：单击切换选中（有选中效果），双击打开实例管理；行尾可重命名 / 管理 / 删除。 */
    private javafx.scene.Node buildInstanceMenu() {
        VBox list = new VBox(4);
        // 顶部留出 30px，给悬停气泡「重命名／实例管理／删除」使用（气泡自绘在弹层内部，
        // 不用 Tooltip —— 独立 Popup 里的 Tooltip 会被弹层的 autoHide 立即关掉）
        list.setPadding(new Insets(30, 6, 6, 6));
        // 292 时名称只剩 ~120px，加长到 330 让整合包中文名能完整读出一行
        list.setPrefWidth(330);
        list.setStyle("-fx-background-color:" + Ui.PANEL + "; -fx-background-radius:12;"
                + "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.20), 14, 0, 0, 4);");
        List<LocalVersions.LocalVersion> items = this.versionList.getItems();
        if (items.isEmpty()) {
            Label empty = new Label("还没有已安装的游戏版本");
            empty.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px; -fx-padding:10;");
            list.getChildren().add(empty);
        } else {
            LocalVersions.LocalVersion sel = this.versionList.getSelectionModel().getSelectedItem();
            for (LocalVersions.LocalVersion v : items) {
                list.getChildren().add(this.buildInstanceItem(v, v.equals(sel)));
            }
        }
        Label hint = new Label();
        hint.setStyle("-fx-background-color:rgba(38,42,50,0.94); -fx-text-fill:white;"
                + "-fx-font-size:12px; -fx-padding:3 9 3 9; -fx-background-radius:7;");
        hint.setVisible(false);
        hint.setManaged(false);
        hint.setMouseTransparent(true);
        this.instanceHint = hint;
        StackPane wrap = new StackPane(list, hint);
        StackPane.setAlignment(list, Pos.TOP_LEFT);
        StackPane.setAlignment(hint, Pos.TOP_LEFT);
        this.instanceMenuWrap = wrap;
        return wrap;
    }

    /** 在某一行图标上方显示气泡提示（自绘，随图标位置移动）。 */
    private void showRowHint(javafx.scene.Node anchor, String text) {
        if (this.instanceHint == null || this.instanceMenuWrap == null) {
            return;
        }
        Label h = this.instanceHint;
        h.setText(text);
        h.setVisible(true);
        Bounds b = anchor.localToScene(anchor.getBoundsInLocal());
        if (b == null) {
            return;
        }
        double hw = h.prefWidth(-1);
        double hh = h.prefHeight(-1);
        double x = b.getMinX() + b.getWidth() / 2 - hw / 2;
        double y = b.getMinY() - hh - 6;
        x = Math.max(6, Math.min(x, Math.max(6, this.instanceMenuWrap.getWidth() - hw - 6)));
        y = Math.max(3, y);
        h.resizeRelocate(x, y, hw, hh);
    }

    private void hideRowHint() {
        if (this.instanceHint != null) {
            this.instanceHint.setVisible(false);
        }
    }

    private javafx.scene.Node buildInstanceItem(LocalVersions.LocalVersion v, boolean selected) {
        ImageView ic = new ImageView(iconFor(v));
        ic.setFitWidth(28);
        ic.setFitHeight(28);
        ic.setPreserveRatio(true);
        ic.setSmooth(false);
        // 主标题 = 实例名（自定义名 / 整合包原名优先，否则沿用短版本名）；有自定义名时补一行真实版本
        Label name = new Label(v.shortName());
        name.setStyle("-fx-font-size:13px; -fx-text-fill:" + Ui.TEXT + ";");
        name.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        name.setMaxWidth(Double.MAX_VALUE);
        String detail = v.detailName();
        Label sub = new Label(detail);
        sub.setStyle("-fx-font-size:10px; -fx-text-fill:" + Ui.TEXT_DIM + ";");
        sub.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        sub.setMaxWidth(Double.MAX_VALUE);
        sub.setVisible(!detail.isEmpty());
        sub.setManaged(!detail.isEmpty());
        VBox info = detail.isEmpty() ? new VBox(name) : new VBox(1, name, sub);
        info.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(info, Priority.ALWAYS);
        Region spacer = new Region();
        spacer.setMinWidth(6);
        // 行尾「✎」：重命名该实例（只改显示名，目录与存档不受影响）
        Button ren = new Button("\u270E");
        String renNormal = "-fx-background-color:transparent; -fx-font-size:14px; -fx-text-fill:" + Ui.TEXT_DIM + ";"
                + "-fx-padding:0; -fx-background-radius:6;";
        ren.setStyle(renNormal);
        ren.setMinSize(26, 26);
        ren.setPrefSize(26, 26);
        ren.setMaxSize(26, 26);
        ren.setFocusTraversable(false);
        ren.setCursor(Cursor.HAND);
        ren.setOnMouseEntered(e -> {
            ren.setStyle("-fx-background-color:transparent; -fx-font-size:14px; -fx-text-fill:" + Ui.ACCENT + ";"
                    + "-fx-padding:0; -fx-background-radius:6;");
            this.showRowHint(ren, "重命名");
        });
        ren.setOnMouseExited(e -> {
            ren.setStyle(renNormal);
            this.hideRowHint();
        });
        ren.setOnAction(e -> {
            if (this.instancePopup != null) {
                this.instancePopup.hide();
            }
            this.renameInstance(v);
        });

        // 行尾「⋯」：打开该实例的实例管理页。
        // 用 Button 而不是 Label：Label 在这套 Popup 里点不中（命中区域过小/被行节点抢走事件），
        // 换成实体按钮后 26x26 的点击区域稳定可点。
        Button more = new Button("\u22ef");
        String moreNormal = "-fx-background-color:transparent; -fx-font-size:18px; -fx-text-fill:" + Ui.TEXT_DIM + ";"
                + "-fx-padding:0; -fx-background-radius:6;";
        more.setStyle(moreNormal);
        more.setMinSize(26, 26);
        more.setPrefSize(26, 26);
        more.setMaxSize(26, 26);
        more.setFocusTraversable(false);
        more.setCursor(Cursor.HAND);
        more.setOnMouseEntered(e -> {
            more.setStyle("-fx-background-color:transparent; -fx-font-size:18px; -fx-text-fill:" + Ui.ACCENT + ";"
                    + "-fx-padding:0; -fx-background-radius:6;");
            this.showRowHint(more, "实例管理");
        });
        more.setOnMouseExited(e -> {
            more.setStyle(moreNormal);
            this.hideRowHint();
        });
        more.setOnAction(e -> {
            if (this.instancePopup != null) {
                this.instancePopup.hide();
            }
            this.openInstanceManager(v);
        });
        // 行尾灰色叉号：删除该实例（与主页「删除版本」同一套逻辑，会二次确认）
        Button del = new Button("\u2715");
        String delNormal = "-fx-background-color:transparent; -fx-font-size:13px; -fx-text-fill:" + Ui.TEXT_DIM + ";"
                + "-fx-padding:0; -fx-background-radius:6;";
        del.setStyle(delNormal);
        del.setMinSize(26, 26);
        del.setPrefSize(26, 26);
        del.setMaxSize(26, 26);
        del.setFocusTraversable(false);
        del.setCursor(Cursor.HAND);
        del.setOnMouseEntered(e -> {
            del.setStyle("-fx-background-color:transparent; -fx-font-size:13px; -fx-text-fill:#d64545;"
                    + "-fx-padding:0; -fx-background-radius:6;");
            this.showRowHint(del, "删除");
        });
        del.setOnMouseExited(e -> {
            del.setStyle(delNormal);
            this.hideRowHint();
        });
        del.setOnAction(e -> {
            if (this.instancePopup != null) {
                this.instancePopup.hide();
            }
            this.deleteVersion(v);
        });
        HBox row = new HBox(4, ic, info, spacer, ren, more, del);
        row.setAlignment(Pos.CENTER_LEFT);
        row.setPadding(new Insets(6, 10, 6, 8));
        row.setCursor(Cursor.HAND);
        row.getProperties().put("jwh-v", v);
        // 悬停只改透明度，背景色统一由 applyInstanceRowStyles() 按选中态刷，
        // 这样单击切换时不必重建节点，双击计数不会被中断。
        row.setOnMouseEntered(e -> row.setOpacity(0.82));
        row.setOnMouseExited(e -> row.setOpacity(1.0));
        row.setOnMouseClicked(e -> {
            this.versionList.getSelectionModel().select(v);
            if (e.getClickCount() >= 2) {
                if (this.instancePopup != null) {
                    this.instancePopup.hide();
                }
                // 双击：打开该实例的「实例管理」页（不是直接启动游戏）
                this.openInstanceManager(v);
            } else {
                this.applyInstanceRowStyles();
            }
        });
        this.applyInstanceRowStyle(row, selected);
        return row;
    }

    /** 按当前选中版本，刷新下拉里每一行的高亮。 */
    private void applyInstanceRowStyles() {
        if (this.instanceMenuWrap == null) {
            return;
        }
        VBox list = null;
        for (javafx.scene.Node n : this.instanceMenuWrap.getChildren()) {
            if (n instanceof VBox vb) {
                list = vb;
                break;
            }
        }
        if (list == null) {
            return;
        }
        LocalVersions.LocalVersion sel = this.versionList.getSelectionModel().getSelectedItem();
        for (javafx.scene.Node n : list.getChildren()) {
            if (n instanceof HBox row) {
                Object v = row.getProperties().get("jwh-v");
                this.applyInstanceRowStyle(row, v instanceof LocalVersions.LocalVersion lv && lv.equals(sel));
            }
        }
    }

    private void applyInstanceRowStyle(HBox row, boolean selected) {
        row.setStyle("-fx-background-color:" + (selected ? "rgba(63,169,245,0.16)" : "transparent")
                + "; -fx-background-radius:8;");
    }

    /** 主页导览轮播的单页数据：chip 标签、标题、说明（或要点列表）、跳转胶囊文案与动作。 */
    private record GuidePage(String chip, String title, String sub, String[] bullets, String go, Runnable action) {
    }

    /** 构建主页导览轮播的第 index 页：左侧矢量图标，右侧标签 + 标题 + 说明，底部页码与跳转胶囊。 */
    private StackPane buildGuideSlide(int index) {
        GuidePage p = switch (index) {
            case 0 -> new GuidePage("v" + LauncherApp.APP_VERSION + " · 最新", "这版改了什么", null,
                    changelogForCurrentVersion(),
                    "看完整更新 →",
                    () -> app.openUrl("https://gitee.com/JWH-Minecraft/jwh-launcher/releases"));
            case 1 -> new GuidePage("资源获取", "拖进窗口就能装",
                    "七种整合包格式自动识别，双源同步，\n前置依赖自动提示。", null,
                    "去下载中心 →", () -> app.showDownload());
            case 2 -> new GuidePage("联机", "6 位房号，秒进房间",
                    "房主开服免配置，自动穿透；\n密码房、在线名单、一键进房。", null,
                    "去联机大厅 →", () -> app.showMultiplayerLobby());
            case 3 -> new GuidePage("外观", "3D 实时预览",
                    "Littleskin 一键换肤，\n细手臂、披风与动作全支持。", null,
                    "去皮肤库 →", () -> app.showSkins());
            default -> new GuidePage("多实例", "每个实例各玩各的",
                    "独立 mods、存档、内存与 Java 版本，\n互不干扰。", null,
                    "去实例管理 →", () -> {
                        LocalVersions.LocalVersion v = versionList.getSelectionModel().getSelectedItem();
                        if (v != null) {
                            openInstanceManager(v);
                        } else {
                            app.showDownload();
                        }
                    });
        };

        StackPane iconBox = new StackPane();
        iconBox.setMinSize(96, 96);
        iconBox.setPrefSize(96, 96);
        iconBox.setMaxSize(96, 96);
        iconBox.setStyle("-fx-background-radius:16; -fx-border-radius:16; -fx-border-width:1;"
                + "-fx-border-color:rgba(217,130,194,0.30);"
                + "-fx-background-color:linear-gradient(from 0% 0% to 100% 100%, rgba(217,130,194,0.20) 0%, rgba(115,62,111,0.30) 100%);");
        Canvas iconCanvas = new Canvas(96, 96);
        drawGuideIcon(iconCanvas.getGraphicsContext2D(), index);
        iconBox.getChildren().add(iconCanvas);

        Label chipLabel = new Label(p.chip());
        chipLabel.setStyle("-fx-text-fill:#f0c8e4; -fx-font-size:9.5px;"
                + "-fx-background-color:rgba(217,130,194,0.16); -fx-border-color:rgba(217,130,194,0.34);"
                + "-fx-border-width:1; -fx-border-radius:99; -fx-background-radius:99;"
                + "-fx-padding:2 8 2 8;");

        Label titleLabel = new Label(p.title());
        titleLabel.setStyle("-fx-text-fill:#ffffff; -fx-font-size:20px; -fx-font-weight:bold;");
        titleLabel.setWrapText(true);
        // 中文长句没有空格，Label 的最小宽会按整句算，必须归零才不会把容器撑出卡片外。
        titleLabel.setMinWidth(0);

        VBox txt = new VBox(0, chipLabel, titleLabel);
        txt.setAlignment(Pos.CENTER_LEFT);
        txt.setMaxWidth(272);
        txt.setMinWidth(0);
        VBox.setMargin(titleLabel, new Insets(8, 0, 0, 0));
        if (p.bullets() != null) {
            VBox list = new VBox(7);
            VBox.setMargin(list, new Insets(12, 0, 0, 0));
            for (String b : p.bullets()) {
                Label line = new Label("· " + b);
                line.setStyle("-fx-text-fill:rgba(255,255,255,0.86); -fx-font-size:12px;");
                list.getChildren().add(line);
            }
            txt.getChildren().add(list);
            if (index == 0) {
                String note = changelogNoteForCurrentVersion();
                if (note != null) {
                    Label noteLabel = new Label(note);
                    noteLabel.setStyle("-fx-text-fill:rgba(255,255,255,0.62); -fx-font-size:11px;");
                    VBox.setMargin(noteLabel, new Insets(9, 0, 0, 0));
                    txt.getChildren().add(noteLabel);
                }
            }
        } else if (p.sub() != null) {
            Label subLabel = new Label(p.sub());
            subLabel.setWrapText(true);
            subLabel.setMaxWidth(272);
            subLabel.setMinWidth(0);
            subLabel.setStyle("-fx-text-fill:rgba(255,255,255,0.62); -fx-font-size:11.5px;");
            VBox.setMargin(subLabel, new Insets(8, 0, 0, 0));
            txt.getChildren().add(subLabel);
        }

        HBox content = new HBox(18, iconBox, txt);
        content.setAlignment(Pos.CENTER_LEFT);
        content.setMinWidth(0);

        Label pageno = new Label(String.format("%02d / 05", index + 1));
        pageno.setStyle("-fx-text-fill:rgba(255,255,255,0.40); -fx-font-size:10px;");

        Label goLabel = new Label(p.go());
        goLabel.setStyle("-fx-text-fill:#ffffff; -fx-font-size:11px;"
                + "-fx-background-color:rgba(115,62,111,0.92); -fx-border-color:rgba(217,130,194,0.42);"
                + "-fx-border-width:1; -fx-border-radius:99; -fx-background-radius:99;"
                + "-fx-padding:4 10 4 10; -fx-cursor:hand;");
        goLabel.setOnMouseClicked(e -> {
            p.action().run();
            e.consume();
        });

        Region gap = new Region();
        HBox.setHgrow(gap, Priority.ALWAYS);
        HBox foot = new HBox(pageno, gap, goLabel);
        foot.setAlignment(Pos.CENTER_LEFT);

        javafx.scene.layout.AnchorPane pane = new javafx.scene.layout.AnchorPane(content, foot);
        javafx.scene.layout.AnchorPane.setLeftAnchor(content, 20.0);
        javafx.scene.layout.AnchorPane.setRightAnchor(content, 20.0);
        javafx.scene.layout.AnchorPane.setTopAnchor(content, 18.0);
        javafx.scene.layout.AnchorPane.setBottomAnchor(content, 52.0);
        javafx.scene.layout.AnchorPane.setLeftAnchor(foot, 20.0);
        javafx.scene.layout.AnchorPane.setRightAnchor(foot, 20.0);
        javafx.scene.layout.AnchorPane.setBottomAnchor(foot, 14.0);

        StackPane slide = new StackPane(pane);
        slide.setCursor(Cursor.HAND);
        slide.setOnMouseClicked(e -> {
            p.action().run();
            e.consume();
        });
        return slide;
    }

    /**
     * 「这版改了什么」的更新条目表：key 是版本号，后面三条是卡片要显示的本版改动。
     * 每次发版在这里加一条，卡片自动取当前版本；查不到就显示最新一条，不再定格旧内容。
     */
    private static final String[][] GUIDE_CHANGELOG = {
            {"1.1.24",
                    "「更多」新增团队鸣谢：五组六人各带头像",
                    "背景复刻官网会起伏的紫色地砖",
                    "底部列出资源站与联机服务出处"},
            {"1.1.22",
                    "传送名单修好：房客也能看到玩家名",
                    "点指令后鼠标不再卡屏幕正中",
                    "皮肤站令牌被限流不再判失效"},
            {"1.1.21",
                    "「更多 → 自动指令」上线：自己下载、自己开关，不用装 mod",
                    "球只跟着游戏出现，点开就是传送、时间、天气、重生点",
                    "全程后台执行，聊天窗不弹；小窗口自动收边不溢出"},
            {"1.1.20",
                    "进服弹「无效会话」修好：启动器不再每次启动都把皮肤站令牌续期作废",
                    "令牌真失效时先弹窗让你重登，不再带着死令牌进游戏",
                    "网络抖动只提示不拦人，联机大厅和穿透进服都走这套判断"},
            {"1.1.19",
                    "联机卡顿、连接超时修好：不再被塞进 280ms 的美国节点",
                    "自建香港中继提到首位，实测 65ms 上下",
                    "超过 180ms 的公共节点自动跳过，只走就近线路"},
            {"1.1.18",
                    "皮肤站同步来的高清皮肤原生渲染，不再整张拒载变透明",
                    "没画的面按官网规则补成暗色内壁，转角度不再空心",
                    "高清皮肤共用纹素缓存，多开也不重复占内存"},
            {"1.1.17",
                    "联机地址改由后台发号，同房不再撞号",
                    "想要的号被占，自动换空地址",
                    "后台清理改 5 秒一次，轮询不写盘"},
            {"1.1.16",
                    "自己对齐过 Mod 仍被拦：已修",
                    "同项目换构建、加载器小版本差都放行",
                    "联机掉线：踢掉连不上的中继节点"},
            {"1.1.15",
                    "和房主 Mod 一样却还让重下：已修",
                    "改名、重复同名包都按内容认",
                    "装完自动切新实例，不用手动换"},
            {"1.1.14",
                    "房客一直掉已修：每人一个独立地址",
                    "多人同房不再互相顶掉线",
                    "地址一次分配，重进房间沿用"},
            {"1.1.13",
                    "自动 Java 版本修好：1.21.1 整合包会自己换成 Java 21，不再让你重复下载",
                    "Java 探测提速：直接读运行时自带的版本文件，已装的 Java 不会因扫描超时被漏掉",
                    "设置里选着 Java 25 也不再被「版本过高」拦下，有同版本就自动用",
                    "设置页 Java 运行环境新增「删除」：选哪个删哪个，系统 Java 只移出列表不动文件"},
            {"1.1.12",
                    "在皮肤站换了皮肤，启动器会自动跟着换（不再显示旧皮肤）",
                    "主页小人改成以账号当前皮肤为准，旧的缓存副本不再盖住新皮肤",
                    "正版皮肤也会重新核对官方，站点撤掉皮肤时本地同步清掉",
                    "修复正版登录报「当前使用的是 Minecraft 官方应用 ID」：更新后自动找回登录应用标识"},
            {"1.1.11",
                    "启动前先逐个校验 Mod 文件，读不出来的当场点名",
                    "Mod 文件读取失败不再误报成「Java 版本不对」",
                    "这类崩溃自动重试一次，不用反复点修复"},
            {"1.1.10",
                    "建房不再一开就报「内核退出」",
                    "提权内核也能正确判活，进房同样修好",
                    "非管理员运行不再误伤联机"},
            {"1.1.9",
                    "建房/进房不再互相顶号，旧房间彻底失权",
                    "「联机内核意外退出」修好：判死改二次确认",
                    "断开再建、连续换房都不再掀掉房间"},
            {"1.1.8",
                    "Java 17 实例不再崩在进游戏前：联机模块兼容 8/17/21",
                    "整合包 addons 写成空的，不再被误判成坏包",
                    "本机实测：JRE 17/21/25 都能正常加载联机模块"},
            {"1.1.7",
                    "整合包 Java 判定修好：不再 17/21 互相打架",
                    "联机不再被更新打断：正在联机会先问一句再动手",
                    "中继节点按实测延迟排序，美国节点留作兜底",
                    "内核意外退出立刻清房号，大厅里不再留连不进的空房"},
            {"1.1.6",
                    "房客房间页的「安装同款环境」按钮不再灰着点不动",
                    "修好房间实例只挂原版库、启动即「找不到主类」的问题",
                    "同样的报错不再无限弹「自动修复」，直接给日志原因",
                    "本机实测：房间实例启动命令已带 NeoForge 模块路径"},
            {"1.1.5",
                    "Forge 依赖补权威源：镜像全挂也能装上",
                    "拖入已解压整合包不再判错",
                    "重名包自动加后缀，不再误报已安装",
                    "本机实测：Forge 首次安装 188.7 s → 22.9 s"},
            {"1.1.4",
                    "NeoForge 补丁层修复：装完不再报错",
                    "下载引擎提速：4MB 起 32 段并行",
                    "并发扩到 64，坏包落盘即校验",
                    "本机实测：NeoForge 安装 18.2 s"},
            {"1.1.3",
                    "主页更新卡随版本自动刷新，不再定格旧内容",
                    "卡面文字改为矢量直绘，小字清晰不发糊",
                    "更新条目集中维护，发版自动跟进"},
            {"1.1.2",
                    "NeoForge 补丁层修复：装完不再报错",
                    "下载引擎提速：4MB 起 32 段并行",
                    "并发扩到 64，坏包落盘即校验"},
    };

    private static String[] changelogForCurrentVersion() {
        for (String[] e : GUIDE_CHANGELOG) {
            if (e[0].equals(LauncherApp.APP_VERSION)) {
                return new String[]{e[1], e[2], e[3]};
            }
        }
        String[] newest = GUIDE_CHANGELOG[0];
        return new String[]{newest[1], newest[2], newest[3]};
    }

    /** 条目可选的第四行小字备注（如实测数据），没有就返回 null。 */
    private static String changelogNoteForCurrentVersion() {
        for (String[] e : GUIDE_CHANGELOG) {
            if (e[0].equals(LauncherApp.APP_VERSION)) {
                return e.length > 4 ? e[4] : null;
            }
        }
        String[] newest = GUIDE_CHANGELOG[0];
        return newest.length > 4 ? newest[4] : null;
    }

    /** 用 Canvas 画 5 个线条图标（对应设计稿里的 5 个 SVG），纯矢量描线，不依赖位图素材。 */
    private void drawGuideIcon(GraphicsContext gc, int index) {
        gc.setStroke(Color.web("#e6b6d6"));
        gc.setLineWidth(4);
        switch (index) {
            case 0 -> {
                // 更新说明：圆环 + 回流箭头 + 中心点
                gc.strokeArc(21, 21, 54, 54, 58, 296, ArcType.OPEN);
                gc.strokeLine(66, 19, 73, 27);
                gc.strokeLine(73, 27, 65, 33);
                gc.setFill(Color.web("#e6b6d6"));
                gc.fillOval(42.8, 42.8, 10.4, 10.4);
            }
            case 1 -> {
                // 下载：盒子 + 向下箭头
                gc.strokeLine(20, 44, 20, 74);
                gc.strokeLine(20, 74, 76, 74);
                gc.strokeLine(76, 74, 76, 44);
                gc.strokeLine(48, 18, 48, 52);
                gc.strokeLine(38, 43, 48, 53);
                gc.strokeLine(58, 43, 48, 53);
            }
            case 2 -> {
                // 联机：房子
                gc.strokeLine(16, 48, 48, 22);
                gc.strokeLine(48, 22, 80, 48);
                gc.strokeLine(28, 42, 28, 74);
                gc.strokeLine(72, 42, 72, 74);
                gc.strokeLine(28, 74, 72, 74);
                gc.strokeLine(42, 74, 42, 58);
                gc.strokeLine(42, 58, 54, 58);
                gc.strokeLine(54, 58, 54, 74);
            }
            case 3 -> {
                // 皮肤：头 + 肩
                gc.strokeOval(35, 21, 26, 26);
                gc.strokeArc(26, 48, 44, 44, 0, 180, ArcType.OPEN);
            }
            default -> {
                // 多实例：两个交叠的圆角矩形
                gc.strokeRoundRect(18, 16, 36, 26, 10, 10);
                gc.strokeRoundRect(34, 42, 44, 28, 10, 10);
            }
        }
    }

    /** 切到第 index 页（越界自动循环）；底部圆点同步高亮。先淡出旧页再淡入新页，避免两页叠影。 */
    private void setGuideSlide(int index) {
        int n = guideSlides.length;
        if (guideSlides[0] == null) {
            return;
        }
        int target = ((index % n) + n) % n;
        if (target == guideIndex && guideSlides[target] != null && guideSlides[target].isVisible()) {
            return;
        }
        StackPane out = guideSlides[guideIndex];
        StackPane in = guideSlides[target];
        guideIndex = target;
        for (int i = 0; i < guideDots.length; i++) {
            if (guideDots[i] != null) {
                guideDots[i].setFill(i == target ? Color.WHITE : Color.web("#d982c2", 0.55));
            }
        }
        FadeTransition fadeOut = new FadeTransition(Duration.millis(300), out);
        fadeOut.setFromValue(1);
        fadeOut.setToValue(0);
        fadeOut.setOnFinished(ev -> {
            out.setVisible(false);
            out.setManaged(false);
            out.setOpacity(1);
            in.setOpacity(0);
            in.setVisible(true);
            in.setManaged(true);
            FadeTransition fadeIn = new FadeTransition(Duration.millis(350), in);
            fadeIn.setFromValue(0);
            fadeIn.setToValue(1);
            fadeIn.play();
        });
        fadeOut.play();
    }

    /** 打开指定实例的「实例管理」子页面（融入主窗口，左上角返回键回主页）。 */
    private void openInstanceManager(LocalVersions.LocalVersion v) {
        if (v == null) {
            return;
        }
        this.versionList.getSelectionModel().select(v);
        this.app.showSubPage("实例管理",
                InstanceManagerView.content(this.app, v.id()),
                () -> this.app.showHome());
    }

    /**
     * 重命名实例：只写实例目录里的显示名元数据，版本 id / 目录 / 存档 / 联机参数一律不变。
     * 「恢复默认」= 清掉自定义名（整合包实例会退回整合包原名，纯下载版本退回 id）。
     */
    private void renameInstance(LocalVersions.LocalVersion v) {
        if (v == null) {
            return;
        }
        String initial = v.hasCustomName() ? v.customName() : "";
        String name = Ui.promptInstanceName("重命名实例",
                "给这个实例起一个容易区分的名字（只改显示名，目录、存档与联机不受影响）。",
                initial, "例如：机械动力生存");
        if (name == null) {
            return; // 取消
        }
        InstanceMeta.rename(this.app.config, v.id(), name);
        this.refresh();
        this.app.showToast(name.isEmpty() ? "已恢复默认名称" : "实例已重命名为「" + name + "」");
    }

    /** 辅助按钮统一样式。 */
    private static String auxBtnStyle() {
        return "-fx-background-color:" + Ui.PANEL + "; -fx-text-fill:" + Ui.TEXT + ";"
                + "-fx-background-radius:6; -fx-padding:8 10;";
    }

    private void updateSelection(LocalVersions.LocalVersion v) {
        verTitle.setText(v.displayName());
        launchVerLabel.setText(v.shortName());
        app.setCenterTitle(v.displayName());
        // 记住这次选择：切页回来、重启启动器都停在这个版本上
        if (!v.id().equals(app.config.selectedVersionId)) {
            app.config.selectedVersionId = v.id();
            ConfigManager.save(app.config);
        }
        verMeta.setText("类型：" + v.kind() + "  " + (v.hasJar() ? "主程序已就绪" : "主程序缺失，请先安装或修复"));
        // 推荐 Java 提示（读取版本 JSON 官方标注）
        int rec = app.gameLauncher.requiredJavaMajor(v.id());
        if (rec > 0) {
            verMeta.setText(verMeta.getText() + "\n该版本官方推荐 Java " + rec + "（可在「设置」页调整 Java 与内存）");
        }
    }

    /**
     * 主页小人注视鼠标：把光标在场景中的位置换算成头部相对身体的偏转角。
     *
     * <p>130px 当作「观者到屏幕」的距离，越远角度越接近极限，
     * 鼠标跑到窗口角落时也只是扭头 ~50°，不会拧成麻花。
     */
    private void aimHomeSkinAt(javafx.scene.input.MouseEvent ev) {
        if (this.homeSkin == null) {
            return;
        }
        Bounds b = this.homeSkin.localToScene(this.homeSkin.getLayoutBounds());
        if (b.getWidth() <= 0 || b.getHeight() <= 0) {
            return;
        }
        // 画布里人物不是正中（cx = W*0.452），头心按这个比例取，否则加宽画布后注视会整体偏右
        double headX = b.getMinX() + b.getWidth() * 0.452;
        double headY = b.getMinY() + b.getHeight() * 0.24;
        double yawDeg = Math.toDegrees(Math.atan2(ev.getSceneX() - headX, 130.0));
        double pitchDeg = Math.toDegrees(Math.atan2(ev.getSceneY() - headY, 130.0));
        // 符号已实测校准：鼠标在右 → 头朝右（yaw 直接照传），鼠标在下 → 低头（pitch 直接照传）
        this.homeSkin.setHeadAim(yawDeg, pitchDeg);
    }

    /** 刷新左上账号卡：昵称 / 登录类型 / 头像随当前选中账号回写；无账号则复位默认未登录态。 */
    private void refreshAccountCard() {
        LauncherConfig.Account acc = null;
        try {
            acc = app.auth.currentAccount(false);
        } catch (Exception ignored) {
        }
        if (acc == null) {
            cardName.setText("未登录");
            cardType.setText("点击登录账户");
            setCardDefaultAvatar();
            return;
        }
        String name = acc.displayName == null || acc.displayName.isBlank()
                ? (acc.userName == null ? "" : acc.userName) : acc.displayName;
        cardName.setText(name);
        cardType.setText(switch (acc.type) {
            case MICROSOFT -> "正版登录";
            case LITTLESKIN -> "LittleSkin 登录";
            default -> "离线登录";
        });
        app.renderAvatar(acc, cardAvatar, 60, cardDefaultImage);
    }

    /** 账号卡默认头像（Steve 像素头，与初始素材一致）。 */
    private void setCardDefaultAvatar() {
        if (cardDefaultImage != null && !cardDefaultImage.isError()) {
            cardAvatar.setImage(cardDefaultImage);
        }
        cardAvatar.setViewport(null);
        cardAvatar.setFitWidth(60);
        cardAvatar.setFitHeight(60);
        cardAvatar.setPreserveRatio(true);
        cardAvatar.setSmooth(false);
    }

    /**
     * 主页小人的皮肤来源 = 皮肤库「正在使用」的那张。
     *
     * <p>皮肤库点「使用这个皮肤」就是把选中的 PNG 覆盖写到
     * {@code <minecraftDir>/skins/<uuid 去掉横线>.png}，所以主页只读这一个文件，
     * 就天然与皮肤库同步；换皮肤后回到主页会立刻是新皮肤。
     * 没有账号 / 该账号还没设过皮肤时保留当前画面，不弹任何错误。
     */
    private void loadHomeSkin() {
        if (this.homeSkin == null) {
            return;
        }
        LauncherConfig.Account acc = null;
        int idx = this.app.config.selectedAccount;
        if (idx >= 0 && idx < this.app.config.accounts.size()) {
            acc = this.app.config.accounts.get(idx);
        }

        Path dir = Path.of(this.app.config.minecraftDir).resolve("skins");
        Path lib = dir.resolve("library");

        // ① 账号绑定的皮肤（皮肤站同步 / 正版同步 / 皮肤库手动选择都会写到这个字段）
        Path found = null;
        boolean siteSkin = acc != null && "littleskin".equals(acc.skinSource);
        if (acc != null && acc.skinFile != null && !acc.skinFile.isBlank()) {
            Path p = dir.resolve(acc.skinFile);
            if (!Files.isRegularFile(p)) p = lib.resolve(acc.skinFile);
            if (Files.isRegularFile(p)) found = p;
        }
        // ② 旧数据没有来源标记时，才回退到「生效副本」
        //    皮肤站账号以站点为准：站点撤了皮肤就显示默认皮肤，不能拿旧副本顶替
        if (found == null && !siteSkin && acc != null && acc.uuid != null && !acc.uuid.isBlank()) {
            Path p = dir.resolve(acc.uuid.replace("-", "") + ".png");
            if (Files.isRegularFile(p)) found = p;
        }
        // ③ 皮肤库里任意一张，避免账号还没绑定皮肤时小人空白
        if (found == null && !siteSkin) found = firstLibrarySkin(lib);

        // ④ 都没有就用内置 Steve 兜底：主页小人任何时候都不应该消失
        if (found == null || !this.homeSkin.setSkin(found)) {
            this.homeSkin.setSkinResource("/skins/builtin/steve.png");
        }
        this.homeSkin.render();
    }

    /** 皮肤库目录里第一张 PNG（按文件名排序，结果稳定）。 */
    private Path firstLibrarySkin(Path lib) {
        if (!Files.isDirectory(lib)) return null;
        try (java.util.stream.Stream<Path> s = Files.list(lib)) {
            return s.filter(p -> {
                        String n = p.getFileName().toString().toLowerCase();
                        return n.endsWith(".png") && Files.isRegularFile(p);
                    })
                    .sorted(java.util.Comparator.comparing(p -> p.getFileName().toString()))
                    .findFirst().orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 入场自动打招呼：加载页结束、主窗真正显示后由 {@code LauncherApp} 调一次，
     * 人物站定片刻后自动挥一次手（复用点击时的挥手动作）。
     * 只播一次，之后从别的页面切回主页不再重复；主题重建会新建主页，届时再播一次。
     * 若此刻皮肤还没载入（无账号 / 尚无皮肤文件），不置位打招呼标记，等下次就绪再排，
     * 避免对着空占位播动作。
     */
    public void autoGreet() {
        if (this.greeted || this.homeSkin == null) return;
        // 进场即锁定头部跟随：挥手前后都不跟鼠标，动作播完后由画布帧循环自动解锁。
        this.homeSkin.lockHeadFollow();
        if (this.greetTimer != null) this.greetTimer.stop();
        this.greetTimer = new PauseTransition(Duration.millis(600));
        this.greetTimer.setOnFinished(e -> {
            if (this.homeSkin == null) return;
            if (!this.homeSkin.hasSkin()) {
                this.greeted = false;
                this.homeSkin.unlockHeadFollow();
                return;
            }
            this.greeted = true;
            this.homeSkin.clickPulse();
        });
        this.greetTimer.play();
    }

    /** 刷新版本列表（扫描放后台：版本目录多时避免阻塞 UI，表现为点击未响应）。 */
    public void refresh() {
        // 皮肤库里「使用这个皮肤」就是把 <minecraftDir>/skins/<uuid>.png 覆盖写入，
        // 所以主页小人只要读这一个文件，就自动跟皮肤库保持同步。
        this.loadHomeSkin();
        // 账号卡昵称 / 类型 / 头像随当前选中账号刷新（此前卡片构造后从不回写，登录后仍显示未登录）。
        this.refreshAccountCard();
        // 先记住当前选中项：下面 setAll 会清空 selection，旧逻辑随后直接 selectFirst，
        // 于是"换了版本、切一下页面回来又跳回第一项"。选中项持久化在 config，重启也能记住。
        // 以 config 里的选中项为准：大厅装完房间环境会先把 config 切到新实例再刷新，
        // 以前这里优先取「列表当前选中项」，结果新实例装好了列表还停在旧实例上，
        // 玩家得回主页手动切一次，不然启动的还是旧版本。
        LocalVersions.LocalVersion keep = versionList.getSelectionModel().getSelectedItem();
        String wanted = app.config.selectedVersionId;
        final String keepId = (wanted == null || wanted.isBlank())
                ? (keep != null ? keep.id() : "") : wanted;
        // 通用：只显示最终可玩版本（被加载器继承的基础原版自动隐藏）
        Ui.async2(() -> app.localVersions.scanVisible(), vis -> {
            versionList.getItems().setAll(vis);
            instTitle.setText(vis.isEmpty() ? "缺少游戏版本" : "已安装版本");
            LocalVersions.LocalVersion pick = null;
            if (keepId != null && !keepId.isBlank()) {
                for (LocalVersions.LocalVersion x : vis) {
                    if (keepId.equals(x.id())) {
                        pick = x;
                        break;
                    }
                }
            }
            if (pick != null) {
                versionList.getSelectionModel().select(pick);
            } else if (versionList.getSelectionModel().getSelectedItem() == null && !vis.isEmpty()) {
                versionList.getSelectionModel().selectFirst();
            }
            if (vis.isEmpty()) {
                // 一个实例都没有：启动按钮下方的版本号位置显示「未安装游戏实例」，信息卡同步清空
                showNoInstance();
            }
        }, e -> { /* 扫描失败保持当前列表 */ });
    }

    /** 一个可玩实例都没有时的空状态文案（启动按钮下方 + 版本信息卡）。 */
    private void showNoInstance() {
        launchVerLabel.setText(NO_INSTANCE_TEXT);
        verTitle.setText(NO_INSTANCE_TEXT);
        verMeta.setText("点左侧「去下载版本 / 加载器」安装游戏版本或加载器后再启动。");
        app.setCenterTitle("当前暂无游戏版本");
    }

    /** 主页「联机大厅」入口：进入内置联机大厅（公开房 / 密码房列表、房号搜索、创建房间）。 */
    private void multiplayer() {
        // 大厅本身不启动游戏，只是看房间 / 找房间，所以不能再拿「有没有选中版本」当门槛：
        // 之前没装实例的新玩家点这里只会弹「请先在左侧选择一个已安装的版本」，看起来就是大厅打不开。
        // 真正需要版本的环节（建房后开局域网、房客启动游戏）由大厅 / launchToServer 在那里再拦。
        app.showMultiplayer();
    }

    /** 给「多人游戏」面板用：直接把游戏拉起来连到指定地址（房间号联机成功走这里）。 */
    public void launchToServer(String addr) {
        ensureSelectedVersion();
        LocalVersions.LocalVersion v = versionList.getSelectionModel().getSelectedItem();
        if (v == null) {
            if (app.showMissingGameGuide()) return;
            Ui.error("无法启动", "当前没有可用的游戏版本：请先在左侧「下载版本 / 加载器」装一个版本"
                    + "（或选一个已安装的版本），再回到联机房间启动游戏。");
            return;
        }
        if (v.mcBase() != null && !supportsQuickPlay(v.id())) {
            app.showToast("当前实例（" + v.id() + "）不支持直达服务器，将普通启动；"
                    + "陶瓦已经把房主的房间广播进游戏多人列表，进「多人游戏」列表里点「陶瓦房间」即可。");
        }
        pendingQuickPlay = addr;
        pendingQuickPlaySingleplayer = null;
        launch();
    }

    /**
     * 房主建房后点「开始游戏」：直接把游戏拉进建房时选中的本地存档。
     *
     * @param saveId saves 下的存档文件夹名；空 = 普通启动（旧行为）
     */
    public void launchToLocalWorld(String saveId) {
        ensureSelectedVersion();
        LocalVersions.LocalVersion v = versionList.getSelectionModel().getSelectedItem();
        if (v == null) {
            if (app.showMissingGameGuide()) return;
            Ui.error("无法启动", "当前没有可用的游戏版本：请先在左侧「下载版本 / 加载器」装一个版本。");
            return;
        }
        pendingQuickPlay = null;
        pendingQuickPlaySingleplayer = saveId == null || saveId.isBlank() ? null : saveId.trim();
        if (pendingQuickPlaySingleplayer != null && !supportsQuickPlaySingle(v.id())) {
            app.showToast("当前实例（" + v.id() + "）不支持直达存档，将普通启动；进游戏后手动打开「"
                    + pendingQuickPlaySingleplayer + "」并开局域网。");
            pendingQuickPlaySingleplayer = null;
        }
        launch();
    }

    /** 让版本下拉的选中项跟 config.selectedVersionId 对齐（大厅里选了别的实例后直接启动用）。 */
    private void ensureSelectedVersion() {
        String want = app.config.selectedVersionId;
        if (want == null || want.isBlank()) return;
        if (selectById(want)) return;
        // 列表可能还是旧的（刚装完房间环境、扫描还在后台跑）：同步补扫一次，避免启动到旧实例
        try {
            versionList.getItems().setAll(app.localVersions.scanVisible());
            selectById(want);
        } catch (Exception ignored) {
        }
    }

    /**
     * 把左侧实例列表切到指定实例（同时写回 config）。
     *
     * <p>大厅装完房间环境后直接调这个：以前只改了 config，列表选中项没动，
     * 玩家必须回主页手动点一下才能切过去。</p>
     */
    public void selectVersion(String id) {
        if (id == null || id.isBlank()) return;
        app.config.selectedVersionId = id;
        ConfigManager.save(app.config);
        if (!selectById(id)) refresh();
    }

    private boolean selectById(String id) {
        if (id == null || id.isBlank()) return false;
        LocalVersions.LocalVersion cur = versionList.getSelectionModel().getSelectedItem();
        if (cur != null && id.equals(cur.id())) return true;
        for (LocalVersions.LocalVersion x : versionList.getItems()) {
            if (id.equals(x.id())) {
                versionList.getSelectionModel().select(x);
                return true;
            }
        }
        return false;
    }

    /** 该版本的启动参数里有没有 quickPlaySingleplayer（整合包实例看 inheritsFrom 的基础版本）。 */
    private boolean supportsQuickPlaySingle(String id) {
        return versionJsonDeclares(id, "quickPlaySingleplayer");
    }

    private boolean versionJsonDeclares(String id, String arg) {
        try {
            Path p = app.config.versionsPath().resolve(id).resolve(id + ".json");
            if (!Files.isRegularFile(p)) return false;
            String s = Files.readString(p, StandardCharsets.UTF_8);
            if (s.contains(arg)) return true;
            Matcher m = Pattern.compile("\"inheritsFrom\"\\s*:\\s*\"([^\"]+)\"").matcher(s);
            if (!m.find()) return false;
            String base = m.group(1);
            Path bp = app.config.versionsPath().resolve(base).resolve(base + ".json");
            if (!Files.isRegularFile(bp)) return false;
            return Files.readString(bp, StandardCharsets.UTF_8).contains(arg);
        } catch (Exception e) {
            return false;
        }
    }

    public LauncherApp app() {
        return app;
    }

    /** 该版本的启动参数里有没有 quickPlayMultiplayer（整合包实例看 inheritsFrom 的基础版本）。 */
    private boolean supportsQuickPlay(String id) {
        try {
            Path p = app.config.versionsPath().resolve(id).resolve(id + ".json");
            if (!Files.isRegularFile(p)) return false;
            String s = Files.readString(p, StandardCharsets.UTF_8);
            if (s.contains("quickPlayMultiplayer")) return true;
            Matcher m = Pattern.compile("\"inheritsFrom\"\\s*:\\s*\"([^\"]+)\"").matcher(s);
            if (!m.find()) return false;
            String base = m.group(1);
            Path bp = app.config.versionsPath().resolve(base).resolve(base + ".json");
            if (!Files.isRegularFile(bp)) return false;
            return Files.readString(bp, StandardCharsets.UTF_8).contains("quickPlayMultiplayer");
        } catch (Exception e) {
            return false;
        }
    }

    /** 联机被拒的三类日志特征：客户端 join 失败 / 服务端验签失败 / 服务端校验身份失败。 */
    private static boolean isAuthKickLine(String line) {
        if (line == null || line.isBlank()) return false;
        String s = line.toLowerCase(java.util.Locale.ROOT);
        return line.contains("无效会话") || s.contains("invalid session")
                || line.contains("无效的玩家档案公钥签名") || s.contains("invalid profile public key")
                || line.contains("验证用户名失败") || s.contains("failed to verify username");
    }

    /** 按账号类型给出被踢原因与下一步，写进「游戏输出」面板（界面明确可见、不像弹窗那样打断）。 */
    private static String authKickHint(LauncherConfig.Account acc) {
        StringBuilder sb = new StringBuilder("[JWH] 进服被服务器拒绝，按日志特征对应下面几种原因：");
        sb.append("\n ① 「无效会话（请尝试重启游戏）」：客户端拿令牌去会话服务器 join 这一步就失败了，服务器还没参与。");
        if (acc != null && acc.type == LauncherConfig.Account.Type.LITTLESKIN) {
            sb.append("\n    皮肤站账号：令牌过期或已在别处注销。到「账号」页重新登录皮肤站账号再进；")
                    .append("日志里若出现 Invalid access token 就是这个原因。");
        } else if (acc != null && acc.type == LauncherConfig.Account.Type.OFFLINE) {
            sb.append("\n    离线账号：本身没有可用令牌，正版验证（online-mode=true）的服务器一律拒绝。")
                    .append("这是服务端设置，不是启动器的问题 —— 让房主把 server.properties 里的")
                    .append(" online-mode 改成 false；或者改用皮肤站账号，并在服务端装 authlib-injector。");
        } else if (acc != null && acc.type == LauncherConfig.Account.Type.MICROSOFT) {
            sb.append("\n    正版账号：登录令牌过期，到「账号」页重新登录正版账号再进。");
        }
        sb.append("\n ② 「无效的玩家档案公钥签名」：服务端开着 enforce-secure-profile（默认开）")
                .append("并只用 Mojang 公钥验签，皮肤站签不出这种签名。让房主把 server.properties 里")
                .append("的 enforce-secure-profile 改成 false。");
        sb.append("\n ③ 「验证用户名失败 / Failed to verify username」：服务端校验客户端身份失败 ——")
                .append("服务端连不上它配置的认证服务器，或两端 online-mode 不一致（客户端按正版走、服务端按离线走）。");
        sb.append("\n 说明：以上 ① ② 都由服务器与账号侧决定，启动器只能保证本地参数正确；")
                .append("内网穿透只影响连通性，不会产生这几条提示。");
        return sb.toString();
    }

    /**
     * Mod 版本校验要用的真实 MC 版本：沿 inheritsFrom 找到「1.x」形式的基础版本。
     *
     * <p>有的整合包实例 json 继承的是加载器目录（neoforge-21.1.268），直接拿 mcBase 去和
     * mod 声明的 "1.21.1" 比较，会把整包所有 mod 都误报成「版本不对」。</p>
     */
    private String modsCheckMcVersion(LocalVersions.LocalVersion v) {
        String cur = v.id();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int depth = 0; depth < 8 && cur != null && !cur.isBlank() && seen.add(cur); depth++) {
            if (cur.matches("1\\.[0-9]+(\\.[0-9]+)?")) return cur;
            try {
                Path p = app.config.versionsPath().resolve(cur).resolve(cur + ".json");
                if (!Files.exists(p)) break;
                var o = new org.json.JSONObject(Files.readString(p, StandardCharsets.UTF_8));
                cur = o.optString("inheritsFrom", "");
            } catch (Exception ignored) {
                break;
            }
        }
        return v.mcBase();
    }

    /**
     * 「要下载 Java」之前的最后一次复查：把磁盘重新扫一遍（含其它盘 / 自定义目录 / 注册表）。
     *
     * <p>玩家反馈：系统里明明装了 Java 17 / 21 / 25，启动器还隔三差五自己下一份到
     * {@code %APPDATA%\JWH-Launcher\runtime\jre-*} 里，每次都得手工去「Java 运行环境」删一次。
     * 原因有两头：扫描只认 C 盘的 Program Files + 注册表（装在 D 盘 / 绿色目录就看不见），
     * 以及提示弹窗的默认按钮就是「确定 = 下载」（回车一下就装了）。
     * 这里在真正下载前再认一次：认出来就直接用并把路径记进配置，认不出才下载。</p>
     */
    private void installJavaUnlessFound(String versionId, int needMajor) {
        app.setStatus("正在复查已安装的 Java…");
        Thread t = new Thread(() -> {
            LauncherApp.JavaChoice fresh = null;
            try {
                fresh = app.recheckJava(versionId);
            } catch (Exception ignored) {
            }
            final LauncherApp.JavaChoice f = fresh;
            Platform.runLater(() -> {
                if (f != null && f.javaExe() != null && f.actualMajor() >= needMajor) {
                    // 找到了：记进配置（下次直接命中，不再走扫描和提示），然后照常启动
                    try {
                        app.config.javaPath = f.javaExe().toString();
                        com.jwh.launcher.config.ConfigManager.save(app.config);
                    } catch (Exception ignored) {
                    }
                    app.gameLogSink.append("[JWH] 下载前复查：已找到 Java " + f.actualMajor()
                            + "（" + f.javaExe() + "），直接使用，不重复下载");
                    app.showToast("已找到 Java " + f.actualMajor() + "，无需下载");
                    app.setStatus("已找到 Java " + f.actualMajor());
                    launch();
                    return;
                }
                app.installJava(needMajor);
            });
        }, "jwh-java-recheck");
        t.setDaemon(true);
        t.start();
    }

    private void launch() {
        LocalVersions.LocalVersion v = versionList.getSelectionModel().getSelectedItem();
        if (v == null) {
            // 一个实例都没装：直接弹「缺少运行环境」引导（官网下载 / 去下载中心装游戏本体）
            if (app.showMissingGameGuide()) return;
            Ui.error("无法启动", "请先在左侧选择一个已安装的版本。");
            return;
        }
        // 账号
        LauncherConfig.Account acc;
        try {
            acc = app.auth.currentAccount(true);
        } catch (com.jwh.launcher.auth.AuthService.NeedRelogin ne) {
            // 带着站点已判死的令牌启动，进服 100% 被回「无效会话」；先在这里说清楚并直接去登录
            boolean go = Ui.confirm("皮肤站登录已失效",
                    ne.getMessage() + "\n\n"
                            + "带着这个令牌进游戏，主菜单会红字提示「无效会话（请尝试重启游戏及启动器）」，"
                            + "进开了身份验证的房间还会被直接踢出来。这次启动已经拦下来了。\n\n"
                            + "点「确定」现在打开账号页重新登录皮肤站账号；点「否」取消这次启动。");
            if (go) app.showLogin();
            return;
        } catch (Exception e) {
            Ui.error("账号登录失败", e);
            return;
        }
        // 皮肤站令牌预检/续期的结论（如果有），启动时写进「游戏输出」给玩家看
        final String authNote = app.auth.lastWarning == null ? "" : app.auth.lastWarning;
        app.auth.lastWarning = "";
        if (acc == null) {
            Ui.error("未登录", "请先登录（顶栏\"登录\"按钮：正版或离线均可）。");
            return;
        }
        // Java：由「设置」页统一配置（自动匹配或手动指定），此处按配置解析
        LauncherApp.JavaChoice jc = app.resolveJava(v.id(), null);
        if (jc.javaExe() == null) {
            boolean go = Ui.confirm("未找到 Java",
                    "该版本需要 Java " + jc.needMajor() + "，但电脑上没有检测到满足要求的 Java。\n\n"
                            + "点「确定」由启动器直接下载并安装 Java " + jc.needMajor()
                            + "（约 45 MB，解压即用、不需要管理员权限，装完自动识别）；\n"
                            + "点「取消」改用浏览器打开官网手动下载。\n\n"
                            + "（如果你已经把 Java 装在了别的盘或自定义目录，先用「设置 → Java 运行环境 → 手动导入」"
                            + "指定一次 java.exe，之后就按它启动，不会再提示下载。）");
            if (go) {
                installJavaUnlessFound(v.id(), jc.needMajor());
                return;
            }
            app.openUrl("https://jwhl.top/#java");
            return;
        }
        if (jc.actualMajor() < jc.needMajor()) {
            boolean go = Ui.confirm("Java 版本不够",
                    "该版本需要 Java " + jc.needMajor() + "，当前可用的是 Java " + jc.actualMajor() + "，可能无法启动。\n\n"
                            + "点「确定」由启动器自动下载并安装 Java " + jc.needMajor() + "；\n"
                            + "点「取消」仍用当前 Java 启动（可能报错）。");
            if (go) {
                installJavaUnlessFound(v.id(), jc.needMajor());
                return;
            }
        }
        // 版本过高：新版本 MC 在远高于推荐的 Java 上可能出现兼容问题（典型：语言列表加载失败、调不了语言）。
        // 但 1.17~1.21 这一档用 Java 21 / 25 是普遍正常的，不能拿「推荐 21、你用了 25」去拦人 ——
        // 这正是玩家反馈的「明明已经装好了，又提示要再下一个 Java」。只在差得离谱时才提醒。
        boolean javaTooHigh = (jc.needMajor() < 17 && jc.actualMajor() >= 17)
                || (jc.actualMajor() - jc.needMajor() >= 8);
        if (javaTooHigh) {
            // 默认动作改成「继续用当前 Java 启动」：这个提示只是风险告知，
            // 不该成为「点一下又下一份 Java」的入口（玩家删一次、下次启动又装回来就是这么来的）。
            boolean install = !Ui.confirm("Java 版本过高",
                    "该版本官方推荐 Java " + jc.needMajor() + "，当前配置的是 Java " + jc.actualMajor()
                            + "（高出较多），可能出现兼容问题（例如游戏内语言列表加载失败、调不了语言）。\n\n"
                            + "点「确定」直接继续用当前 Java " + jc.actualMajor() + " 启动（多数情况能正常玩）；\n"
                            + "点「取消」改为另装一个 Java " + jc.needMajor() + "。");
            if (!install) {
                installJavaUnlessFound(v.id(), jc.needMajor());
                return;
            }
        }
        Path javaExe = jc.javaExe();
        if (jc.autoUpgraded()) {
            app.gameLogSink.append("[JWH] 已按版本自动选择 Java " + jc.actualMajor() + "（该版本需要 Java " + jc.needMajor() + "）");
        }
        // 文件检查
        try {
            var missing = app.gameLauncher.checkMissing(v.id());
            if (!missing.isEmpty()) {
                Ui.error("文件缺失", String.join("\n", missing));
                return;
            }
        } catch (Exception e) {
            Ui.error("检查失败", e);
            return;
        }

        // Mod 兼容性预检：只做记录，不再弹窗打断启动。
        // 「缺少前置 / 前置版本不匹配 / Mod 冲突」都只是按 jar 元数据做的静态推断，
        // 多数情况游戏照样能进；真正起不来时退出流程会带上具体条目，无需在启动前拦一道。
        //
        // 这里的解析（364~456 个 jar 逐个开 zip 读 metadata）改到下面的后台线程里做，
        // 不再占着 FX 线程；结果用 AtomicReference 传给退出回调，退出时不再重复解析一遍。
        Path modsDir = app.config.gameDirFor(v.id()).resolve("mods");
        final java.util.concurrent.atomic.AtomicReference<List<ModCheck.Issue>> modIssuesRef =
                new java.util.concurrent.atomic.AtomicReference<>(java.util.List.of());

        app.gameLogSink.reset();
        if (!authNote.isBlank()) {
            app.gameLogSink.append("[JWH] " + authNote);
        }
        app.setStatus("正在启动 " + v.id());
        launchBtn.setDisable(true);
        // 进游戏就把背景音乐停下，免得和游戏声音撞在一起
        if (musicBar() != null) musicBar().pauseForGame();

        // 旧版本曾内置投放 CustomSkinLoader 皮肤模组；该模组在部分版本/加载器下会导致启动崩溃，
        // 现已停用注入。启动前清掉本启动器此前投放到 mods 的固定名 jar（只删这份，不动整合包
        // 自带或用户自装的其它 CustomSkinLoader jar）。离线身份与换肤仍由本地 SkinServer
        // （authlib-injector）完成，不依赖该模组。
        try {
            Path legacySkinJar = app.config.gameDirFor(v.id())
                    .resolve("mods").resolve("customskinloader-universal.jar");
            Files.deleteIfExists(legacySkinJar);
        } catch (Exception ignored) {
        }

        // 离线账号一律启动本地认证/皮肤服务：
        // 新版 MC（1.21.2+ / 26.x）必须注入 authlib-injector 模拟正版认证，否则进“试玩 Demo”；
        // 同时有皮肤时实现换肤。
        SkinServer skinServer = null;
        if (acc.type == LauncherConfig.Account.Type.OFFLINE) {
            try {
                Path skinsDir = java.nio.file.Path.of(app.config.minecraftDir).resolve("skins");
                Path libDir = skinsDir.resolve("library");
                skinServer = new SkinServer(skinsDir,
                        uuidNoDash -> {
                            for (LauncherConfig.Account a : app.config.accounts) {
                                if (a.uuid != null && a.uuid.replace("-", "").equals(uuidNoDash)) {
                                    return a.userName;
                                }
                            }
                            return null;
                        },
                        uuidNoDash -> {
                            for (LauncherConfig.Account a : app.config.accounts) {
                                if (a.uuid == null || !a.uuid.replace("-", "").equals(uuidNoDash)) {
                                    continue;
                                }
                                if (a.capeFile == null || a.capeFile.isBlank()) {
                                    return null;
                                }
                                Path p = skinsDir.resolve(a.capeFile);
                                if (Files.isRegularFile(p)) {
                                    return p;
                                }
                                Path p2 = libDir.resolve(a.capeFile);
                                return Files.isRegularFile(p2) ? p2 : null;
                            }
                            return null;
                        });
            } catch (Exception e) {
                Ui.error("本地认证服务启动失败（离线模式可能无法进入完整版）", e);
                launchBtn.setDisable(false);
                return;
            }
        }
        final SkinServer ss = skinServer;
        // 「多人游戏」带的地址只用这一次，无论成功失败都不留给下一次普通启动
        final String quickPlay = pendingQuickPlay;
        pendingQuickPlay = null;
        final String quickPlaySingleplayer = pendingQuickPlaySingleplayer;
        pendingQuickPlaySingleplayer = null;
        final long clickAtNs = System.nanoTime();
        // 游戏加载阶段把本机 CPU 让出来：暂停主页背景粒子（78 个高斯模糊圆、16ms 一帧）
        app.setGameRunning(true);

        // 后台启动：避免阻塞 FX
        Ui.async(() -> {
            // Mod 预检放后台（几百个 jar 开 zip 读元数据），结果留给退出回调复用，退出时不再重跑
            java.util.List<ModCheck.Issue> pre = java.util.List.of();
            try {
                pre = ModCheck.check(modsDir, modsCheckMcVersion(v), v.loaderVer(), jc.actualMajor());
            } catch (Exception ignored) {
            }
            modIssuesRef.set(pre);
            if (pre.isEmpty()) {
                app.gameLogSink.append("[JWH] Mod 兼容性预检：未发现前置缺失 / 版本冲突");
            } else {
                StringBuilder preSb = new StringBuilder("[JWH] Mod 兼容性预检：" + pre.size() + " 条疑似问题（不阻止启动）");
                for (ModCheck.Issue it : pre) {
                    preSb.append('\n').append("  【").append(it.type()).append("】").append(it.modFile())
                            .append(" — ").append(it.message());
                }
                app.gameLogSink.appendBlock(preSb.toString());
            }
            final java.util.concurrent.atomic.AtomicLong firstLineNs =
                    new java.util.concurrent.atomic.AtomicLong(0L);
            // 联机被踢时，游戏只在画面里弹一句“无效会话”，启动器这边的日志里才有可判断的线索：
            // 抓到特征就立刻在「游戏输出」里写一段针对性说明，玩家不用等我们远程猜。
            final java.util.concurrent.atomic.AtomicBoolean kickHintShown =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            Process p = app.gameLauncher.launch(v.id(), acc, javaExe, ss, quickPlay, quickPlaySingleplayer, line -> {
                // 联机端口由陶瓦自己扫（它监听游戏发出的局域网广播），启动器不再解析游戏日志
                if (firstLineNs.compareAndSet(0L, System.nanoTime())) {
                    app.gameLogSink.append("[JWH] 启动器侧准备完成，用时 "
                            + ((System.nanoTime() - clickAtNs) / 1_000_000L) + " ms；游戏开始输出日志");
                }
                app.gameLogSink.append(line);
                if (!kickHintShown.get() && isAuthKickLine(line) && kickHintShown.compareAndSet(false, true)) {
                    app.gameLogSink.appendBlock(authKickHint(acc));
                }
            }, code -> {
                final List<ModCheck.Issue> issues = modIssuesRef.get();
                Platform.runLater(() -> {
                    app.setGameRunning(false);
                    if (ss != null) ss.stop();
                    launchBtn.setDisable(false);
                    // 回到启动器，音乐从进游戏前的位置接着放
                    if (musicBar() != null) musicBar().resumeAfterGame();
                    // 退出码只做一次短提示：以前 setStatus 写进去就一直挂在启动按钮下方，
                    // 关掉弹窗、过几分钟都不会消失（看着像版本标签被顶掉）。toast 到点自动收回。
                    app.showToast("游戏退出，退出码 " + code);
                    app.gameLogSink.append("\n===== 游戏已退出（代码 " + code + "）=====\n");
                    if (code != 0) {
                        // 只要 Mod 检查没报问题，就一定是文件/运行环境层面的：把日志里真正的那行错误拿出来。
                        // Java 是运行环境，不是 mod。日志里出现 class 文件版本 / 要求 Java 的报错时，
                        // 说明这个实例的 Java 选错了（整合包最常见）：必须直说「换 Java」，
                        // 不能塞进「Mod 兼容性问题」让玩家去删 mod，更不能引导去「修复文件」——文件本来是好的。
                        String hint = lastLogHint(v.id());
                        // Mod jar 在启动那一瞬间读不出来：Forge 会在 ModDirTransformerDiscoverer
                        // 阶段遍历每个 jar 的包目录，读不完整就直接抛 UnionFileSystem$NoSuchFileException
                        // 退出。绝大多数是瞬时状态（正被写入 / 被占用 / 盘抖动），先自动重试一次，
                        // 别让玩家误以为是 Java 版本或 Mod 冲突。
                        boolean jarReadCrash = isJarReadCrash(hint);
                        if (jarReadCrash && !autoRetriedJarRead) {
                            autoRetriedJarRead = true;
                            app.gameLogSink.appendBlock("[JWH] 检测到 Mod jar 读取失败：\n  " + hint
                                    + "\n[JWH] 这是启动瞬间文件没读完整（被占用 / 写入未完成 / 磁盘瞬时报错），"
                                    + "不是 Java 版本问题；正在自动重试一次…");
                            launchBtn.setDisable(false);
                            launch();
                            return;
                        }
                        int javaFromLog = javaNeedFromLog(hint);
                        java.util.List<ModCheck.Issue> modIssuesNow = new java.util.ArrayList<>();
                        java.util.List<ModCheck.Issue> javaIssues = new java.util.ArrayList<>();
                        for (ModCheck.Issue it : issues) {
                            if ("Java 版本过低".equals(it.type())) javaIssues.add(it);
                            else modIssuesNow.add(it);
                        }
                        boolean javaProblem = javaFromLog > 0 || !javaIssues.isEmpty();
                        int needJava = javaFromLog > 0 ? javaFromLog : jc.needMajor();
                        for (ModCheck.Issue it : javaIssues) {
                            int n = javaNeedFromLog(it.message());
                            if (n > needJava) needJava = n;
                        }
                        StringBuilder sb = new StringBuilder("游戏异常退出（代码 " + code + "）。\n\n");
                        if (jarReadCrash) {
                            sb.append("这是 Mod 的 jar 在启动那一瞬间没读完，不是 Java 版本不对，也不是 Mod 冲突。\n\n")
                                    .append("· 启动器已经自动重试过一次，仍然失败，说明这次不是一闪而过的抖动；\n")
                                    .append("· 先关掉可能占用游戏盘的进程（杀毒扫描、网盘同步、另一个还在退出的游戏），等几秒再点启动；\n")
                                    .append("· 仍然不行就点下面的「修复文件」，按内容重下该实例的 Mod；")
                                    .append("若实例放在移动硬盘/移动固态上，建议整个搬到内置硬盘后再启动。\n\n");
                            if (hint != null) sb.append("日志里的关键错误：\n\n").append(hint).append("\n\n");
                            sb.append("（这条报错只说明某个 jar 在那一刻读不出来，文件本身未必坏。）");
                        } else if (javaProblem) {
                            sb.append("这是 Java 版本不对，不是 Mod 问题，文件也没有坏。\n\n")
                                    .append("· 这个实例需要 Java ").append(needJava).append(" 或更高；\n")
                                    .append("· 刚才启动用的是 Java ")
                                    .append(jc.actualMajor() > 0 ? String.valueOf(jc.actualMajor()) : "未知").append("。\n\n");
                            if (hint != null) sb.append("日志里的关键错误：\n\n").append(hint).append("\n\n");
                            sb.append("到「设置 → Java」把 Java 换成 ").append(needJava)
                                    .append("（没装就先点下面的按钮下载安装），换好后直接启动，不用修复文件。");
                        } else if (!modIssuesNow.isEmpty()) {
                            sb.append("可能由以下 Mod 兼容性问题导致：\n\n");
                            for (ModCheck.Issue it : modIssuesNow) {
                                sb.append("【").append(it.type()).append("】").append(it.modFile()).append("\n")
                                        .append("  ").append(it.message()).append("\n")
                                        .append("  解决办法：").append(it.solution()).append("\n\n");
                            }
                        } else {
                            if (hint != null) {
                                sb.append("游戏日志里的关键错误：\n\n").append(hint).append("\n\n")
                                        .append("这类报错基本都是文件内容损坏，不是 Mod 问题。\n");
                                if (looksLikeFileDamage(hint)) {
                                    sb.append("点下面的「自动修复」，启动器会按内容（CRC / SHA-1）重新校验并下载")
                                            .append("这个版本的全部依赖库与资源文件。");
                                } else {
                                    sb.append("可在「实例管理 → Mod 模组」中逐个禁用 Mod 排查，")
                                            .append("或查看「设置 → 日志」中的游戏输出日志定位原因。");
                                }
                            } else {
                                sb.append("没从日志里读到明确的 Mod 报错，先当作环境问题排查：\n")
                                        .append("· 可在「实例管理 → Mod 模组」中逐个禁用 Mod 试；\n")
                                        .append("· 若日志末尾只有 FATAL ERROR / hs_err_pid 字样，说明是 JVM 原生崩溃（访问越界），\n")
                                        .append("  和内嵌浏览器、光影、显卡驱动关系更大，属 Mod 依赖问题的可能性很低；\n")
                                        .append("· 点下方「打开游戏日志」可以直接看最后几十行，日志路径也写在下面。");
                            }
                        }
                        String sig = hint == null ? "" : v.id() + "|" + hint;
                        boolean repairedOnce = !sig.isEmpty() && sig.equals(lastAutoRepairSig);
                        if (jarReadCrash) {
                            javafx.scene.control.Label body = new javafx.scene.control.Label(sb.toString());
                            body.setWrapText(true);
                            body.setMaxWidth(460);
                            body.setStyle("-fx-font-size:13px;");
                            String act = new JwhDialog<String>("Mod jar 读取失败", body,
                                    java.util.List.of(
                                            new JwhDialog.ButtonDef<>("重试启动", "retry", false),
                                            new JwhDialog.ButtonDef<>("修复文件", "repair", false),
                                            new JwhDialog.ButtonDef<>("关闭", "close", true))).showAndWait();
                            if ("retry".equals(act)) {
                                launch();
                            } else if ("repair".equals(act)) {
                                lastAutoRepairSig = sig;
                                repairVersionById(v.id());
                            }
                        } else if (javaProblem) {
                            javafx.scene.control.Label body = new javafx.scene.control.Label(sb.toString());
                            body.setWrapText(true);
                            body.setMaxWidth(460);
                            body.setStyle("-fx-font-size:13px;");
                            boolean canInstall = needJava > 0 && needJava > jc.actualMajor();
                            var btns = canInstall
                                    ? java.util.List.of(
                                            new JwhDialog.ButtonDef<>("安装 Java " + needJava, Boolean.TRUE, false),
                                            new JwhDialog.ButtonDef<>("关闭", Boolean.FALSE, true))
                                    : java.util.List.of(new JwhDialog.ButtonDef<>("关闭", Boolean.FALSE, true));
                            Boolean go = new JwhDialog<Boolean>("游戏异常退出（代码 " + code + "）", body, btns).showAndWait();
                            if (canInstall && Boolean.TRUE.equals(go)) installJavaUnlessFound(v.id(), needJava);
                        } else if (modIssuesNow.isEmpty() && looksLikeFileDamage(hint) && !repairedOnce) {
                            javafx.scene.control.Label body = new javafx.scene.control.Label(sb.toString());
                            body.setWrapText(true);
                            body.setMaxWidth(460);
                            body.setStyle("-fx-font-size:13px;");
                            Boolean doFix = new JwhDialog<Boolean>("游戏异常退出（代码 " + code + "）", body,
                                    java.util.List.of(
                                            new JwhDialog.ButtonDef<>("自动修复", Boolean.TRUE, false),
                                            new JwhDialog.ButtonDef<>("关闭", Boolean.FALSE, true))).showAndWait();
                            if (Boolean.TRUE.equals(doFix)) {
                                lastAutoRepairSig = sig;
                                repairVersionById(v.id());
                            }
                        } else {
                            // 原生崩溃（访问越界 / SIGSEGV）：Java 层没有异常可读，别再往「Mod 依赖」上引，
                            // 直接把日志与 hs_err 报告入口给到玩家。
                            if (isNativeCrash(hint)) {
                                showNativeCrashDialog(code, v.id(), hint);
                                return;
                            }
                            if (modIssuesNow.isEmpty() && looksLikeFileDamage(hint)) {
                                sb.append("\n已经按内容自动修复过一次，同样的报错又出现了，说明问题不在文件损坏：\n\n")
                                        .append("· 别再重复点修复，修多少遍结果都一样；\n")
                                        .append("· 请把上面这行日志连同实例名发给我们，按启动命令/运行环境排查。");
                            }
                            Path log = latestGameLog(v.id());
                            sb.append("\n\n游戏日志：").append(log == null ? "未找到" : log.toString());
                            javafx.scene.control.Label body = new javafx.scene.control.Label(sb.toString());
                            body.setWrapText(true);
                            body.setMaxWidth(460);
                            body.setStyle("-fx-font-size:13px;");
                            showCrashDialog("游戏异常退出（代码 " + code + "）", body, v.id());
                        }
                    }
                });
            });
            // 配置的 Java 路径失效时清空（设置页可重新配置）
            if (app.config.javaPath != null && !app.config.javaPath.isBlank()
                    && !Files.exists(Path.of(app.config.javaPath))) {
                app.config.javaPath = "";
            }
            // 联机端口/进程识别都由陶瓦内核自己完成，这里不需要再交进程号
            return null;
        }, ok -> {
            launchBtn.setDisable(false);
            // 游戏能正常起来说明上次那类失败已经解决：给下次真出现文件损坏时保留「自动修复」入口
            lastAutoRepairSig = "";
            autoRetriedJarRead = false;
            app.setStatus("游戏进程已启动");
            app.gameLogSink.append("===== 游戏已启动（关闭启动器不影响游戏运行）=====");
            // 游戏进程真正跑起来后，小人自动欢呼一次（不是点启动按钮那一下）
            if (this.homeSkin != null && this.homeSkin.hasSkin()) this.homeSkin.playCheer();
        }, err -> {
            final List<ModCheck.Issue> issues = modIssuesRef.get();
            Platform.runLater(() -> {
                app.setGameRunning(false);
                if (ss != null) ss.stop();
                launchBtn.setDisable(false);
                autoRetriedJarRead = false;
                // 启动失败也把音乐恢复，别让播放器一直哑着
                if (musicBar() != null) musicBar().resumeAfterGame();
                app.setStatus("启动失败");
                String em = err.getMessage() == null ? "" : err.getMessage();
                app.gameLogSink.append("===== 启动失败：" + em + " =====");
                // 原生库被占用 / 写不进去这类环境问题跟 Mod 无关，
                // 别把一串 Mod 清单怼在用户脸上（截图里就是这种误导）。
                boolean envFail = em.contains("原生库") || em.contains("jwh-natives")
                        || em.contains("正在使用") || em.contains("being used by another process");
                boolean packFail = em.contains("整合包内容校验失败")
                        || em.contains("整合包文件内容损坏");
                StringBuilder sb = new StringBuilder("游戏启动失败：" + em + "\n\n");
                if (packFail) {
                    sb.append("这不是 Mod 冲突，也不是前置缺失：整合包里至少有一个 jar 的 SHA-1 与清单对不上，")
                            .append("文件长度可能完全正确，但内容在写入磁盘时被改坏了。\n\n")
                            .append("· 点本页该版本的「修复文件」，启动器会按清单只重下坏掉的那几个文件；\n")
                            .append("· 若修复后反复出现，把实例移到内置硬盘（C 盘）再试，")
                            .append("并先对原磁盘运行 chkdsk <盘符>: /f；\n")
                            .append("· 换盘后仍坏，说明上游文件本身有问题，请把实例目录下的 .jwh-modpack.json 发给我们核对。");
                } else if (envFail) {
                    sb.append("这不是 Mod 的问题，是文件被另一个进程占着、或没有写权限：\n\n")
                            .append("· 打开任务管理器，结束仍在运行的「Java(TM) Platform SE binary」/ javaw / 游戏进程，等 10 秒再点启动；\n")
                            .append("· 还不行就删掉实例目录下的 libraries\\jwh-natives 文件夹，启动器会重新解压原生库；\n")
                            .append("· 杀毒软件把这几个 .dll 锁着时，把启动器目录加入白名单再试。");
                } else if (!issues.isEmpty()) {
                    sb.append("可能由以下 Mod 兼容性问题导致：\n\n");
                    for (ModCheck.Issue it : issues) {
                        sb.append("【").append(it.type()).append("】").append(it.modFile()).append("\n")
                                .append("  ").append(it.message()).append("\n")
                                .append("  解决办法：").append(it.solution()).append("\n\n");
                    }
                } else {
                    sb.append("若本版本使用了 Mod，可先在「实例管理 → Mod 模组」中逐个禁用后重试；")
                            .append("仍失败请查看「设置 → 日志」中的游戏输出日志定位原因。");
                }
                Ui.error("启动失败", sb.toString());
            });
        });
    }

    /**
     * 从本次游戏日志尾部抽一行「真正有用」的失败原因，给退出弹窗用。
     * 退出码 1 的绝大多数情况是 JVM 侧的 NoClassDefFoundError / 版本不符，
     * 只报「未检测到 Mod 问题」等于什么都没说，用户只能干瞪眼。
     */
    private String lastLogHint(String versionId) {
        try {
            Path latest = latestGameLog(versionId);
            if (latest == null) return null;
            List<String> lines = Files.readAllLines(latest, StandardCharsets.UTF_8);
            String[] keys = {
                    "UnsupportedClassVersionError", "Unsupported class file major version",
                    "requires Java", "Requires Java", "需要 Java",
                    "NoClassDefFoundError", "ClassNotFoundException", "ClassFormatError",
                    "OutOfMemoryError", "NoSuchMethodError",
                    "NoSuchFieldError", "ExceptionInInitializerError",
                    "Error: Could not find or load main class",
                    "Invalid pc in LineNumberTable", "ZipException", "Corrupt PNG",
                    "Could not load image",
                    // JVM 原生崩溃（访问越界）：日志里没有 Java 异常栈，只有这几行。
                    // 抽出来才能让弹窗说实话——是原生崩了，不是「Mod 依赖缺失」。
                    "A fatal error has been detected by the Java Runtime Environment",
                    "EXCEPTION_ACCESS_VIOLATION", "Problematic frame",
                    "SIGSEGV", "Internal Error (",
                    // Forge 在 ModDirTransformerDiscoverer 阶段挂载 jar 失败的两类特征：
                    // union 文件系统找不到包目录 / zip 结构读不出来。它们说明「jar 那一刻没读完」，
                    // 而不是 Java 版本或 Mod 冲突，必须能被抽出来单独提示。
                    "UnionFileSystem", "NoSuchFileException", "cpw.mods.niofs",
                    "zip END header not found", "Invalid CEN header", "invalid LOC header"
            };
            for (String k : keys) {
                for (String ln : lines) {
                    if (ln.contains(k)) {
                        String t = ln.strip();
                        if (t.length() > 220) t = t.substring(0, 220) + "…";
                        return t;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 本次实例最近一次游戏日志（launcher 的 logs 目录下 game-&lt;版本&gt;-*.log）。 */
    private static Path latestGameLog(String versionId) {
        try {
            Path dir = ConfigManager.configPath().getParent().resolve("logs");
            if (!Files.isDirectory(dir)) return null;
            try (var stream = Files.list(dir)) {
                return stream
                        .filter(p -> {
                            String n = p.getFileName().toString();
                            return n.startsWith("game-" + versionId + "-") && n.endsWith(".log");
                        })
                        .filter(Files::isRegularFile)
                        .max(java.util.Comparator.comparingLong(p -> p.toFile().lastModified()))
                        .orElse(null);
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * JVM 崩溃报告（hs_err_pid*.log）：原生崩溃时由 JVM 自己写在「工作目录 / 版本目录」下。
     * 两处都找，取最新的一份——玩家把启动器装在别的盘也能定位到。
     */
    private Path latestCrashReport(String versionId) {
        Path base = ConfigManager.configPath().getParent();
        java.util.List<Path> dirs = new java.util.ArrayList<>();
        String mc = app.config.minecraftDir;
        if (versionId != null && !versionId.isBlank() && mc != null && !mc.isBlank()) {
            dirs.add(Path.of(mc, "versions", versionId));
            dirs.add(Path.of(mc));
        }
        dirs.add(base);
        Path best = null;
        long bestTs = Long.MIN_VALUE;
        for (Path d : dirs) {
            if (d == null || !Files.isDirectory(d)) continue;
            try (var stream = Files.list(d)) {
                for (Path p : stream.toList()) {
                    String n = p.getFileName().toString();
                    if (!n.startsWith("hs_err_pid") || !n.endsWith(".log")) continue;
                    if (!Files.isRegularFile(p)) continue;
                    long ts = p.toFile().lastModified();
                    if (ts > bestTs) {
                        bestTs = ts;
                        best = p;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return best;
    }

    /** 用系统默认程序打开一个文件；失败退回打开所在目录。 */
    private static void openFile(Path p) {
        if (p == null || !Files.exists(p)) {
            Ui.info("文件不存在", "这个文件还没生成（游戏可能没写出崩溃报告），换「打开游戏日志」看日志吧。");
            return;
        }
        try {
            if (java.awt.Desktop.isDesktopSupported()) {
                java.awt.Desktop.getDesktop().open(p.toFile());
                return;
            }
        } catch (Exception ignored) {
        }
        try {
            Path parent = p.getParent();
            if (parent != null && java.awt.Desktop.isDesktopSupported()) {
                java.awt.Desktop.getDesktop().open(parent.toFile());
            }
        } catch (Exception ignored) {
        }
    }

    /** 日志里的错误是否属于 JVM 原生崩溃（访问越界 / SIGSEGV），这类跟 Mod 依赖没有直接关系。 */
    private static boolean isNativeCrash(String hint) {
        if (hint == null || hint.isBlank()) return false;
        String h = hint.toLowerCase(java.util.Locale.ROOT);
        return h.contains("a fatal error has been detected by the java runtime environment")
                || h.contains("exception_access_violation")
                || h.contains("problematic frame")
                || h.contains("sigsegv");
    }

    /**
     * 原生崩溃专用弹窗：说清「不是依赖缺失」，并直接把游戏日志 / 崩溃报告的入口摆在按钮上。
     * 以前这里只给一句「未检测到明显的 Mod 依赖问题」，玩家既看不到日志也不知道 hs_err 在哪。
     */
    private void showNativeCrashDialog(int code, String versionId, String hint) {
        Path log = latestGameLog(versionId);
        Path hs = latestCrashReport(versionId);
        StringBuilder sb = new StringBuilder();
        sb.append("游戏是「原生崩溃」退出的（访问越界，代码 ").append(code).append("）。\n\n")
                .append("这不是 Mod 依赖缺失，文件也没有坏：崩在游戏内部的原生代码里，")
                .append("Java 层根本没有异常可以抛，所以看不到常见的 Mod 报错。\n\n")
                .append("常见诱因（按出现频率）：\n")
                .append("· 内嵌浏览器 / 网页显示类 Mod（MCEF、WebDisplays 等，会拉起 Chromium 内核）；\n")
                .append("· 光影 / 渲染类 Mod 与显卡驱动不匹配，或显卡驱动本身过旧；\n")
                .append("· 内存 XMP / EXPO 或显卡超频不稳；\n")
                .append("· 游戏或 Mod 的原生库（.dll）被杀毒、加速器占用或损坏。\n\n")
                .append("建议按顺序排查：\n")
                .append("1. 「实例管理 → Mod 模组」先禁用最近新加的内嵌浏览器 / 渲染类 Mod，再启动；\n")
                .append("2. 更新显卡驱动，内存和显卡先恢复默认频率；\n")
                .append("3. 仍崩溃就把崩溃报告发给我们。\n\n");
        if (hint != null) sb.append("日志里的关键行：\n").append(hint).append("\n\n");
        sb.append("游戏日志：").append(log == null ? "未找到" : log.toString()).append("\n")
                .append("崩溃报告：").append(hs == null ? "未生成" : hs.toString());

        javafx.scene.control.Label body = new javafx.scene.control.Label(sb.toString());
        body.setWrapText(true);
        body.setMaxWidth(460);
        body.setStyle("-fx-font-size:13px;");
        showCrashDialog("游戏异常退出（原生崩溃）", body, versionId);
    }

    /** 退出弹窗统一外壳：带「打开游戏日志 / 打开崩溃报告」入口，玩家自己能取证据。 */
    private void showCrashDialog(String title, javafx.scene.control.Label body, String versionId) {
        Path log = latestGameLog(versionId);
        Path hs = latestCrashReport(versionId);
        java.util.List<JwhDialog.ButtonDef<String>> btns = new java.util.ArrayList<>();
        btns.add(new JwhDialog.ButtonDef<>("打开游戏日志", "log", false));
        if (hs != null) btns.add(new JwhDialog.ButtonDef<>("打开崩溃报告", "hs", false));
        btns.add(new JwhDialog.ButtonDef<>("关闭", "close", true));
        String act = new JwhDialog<String>(title, body, btns).showAndWait();
        if ("log".equals(act)) openFile(log);
        else if ("hs".equals(act)) openFile(hs);
    }

    /** 日志里的错误是否属于「文件内容坏了」这一类 —— 这类都能靠重新下载修好。 */
    private static boolean looksLikeFileDamage(String hint) {        if (hint == null || hint.isBlank()) return false;        String h = hint.toLowerCase();
        return h.contains("noclassdeffounderror") || h.contains("classnotfoundexception")
                || h.contains("classformaterror") || h.contains("invalid pc in linenumbertable")
                || h.contains("zipexception") || h.contains("corrupt png")
                || h.contains("could not load image") || h.contains("could not find or load main class")
                || h.contains("exceptionininitializererror");
    }

    /**
     * 日志里的错误是否属于「Mod jar 在启动那一瞬间读不出来」。
     *
     * <p>特征是 Forge 的 union 文件系统在遍历包目录时找不到路径
     * （{@code UnionFileSystem$NoSuchFileException: xaero/hud/minimap/world/connection}），
     * 或者 zip 结构直接读不出来。它的真实含义是「这个 jar 当时没读完」——
     * 下载/修复还没写完、被别的进程占着、或磁盘瞬时读错，<b>不是</b> Java 版本不对，
     * 也<b>不是</b> Mod 冲突。这类失败重试一次往往就过去了。</p>
     */
    private static boolean isJarReadCrash(String hint) {
        if (hint == null || hint.isBlank()) return false;
        String h = hint.toLowerCase(java.util.Locale.ROOT);
        return h.contains("unionfilesystem") || h.contains("nosuchfileexception")
                || h.contains("cpw.mods.niofs")
                || h.contains("zip end header not found") || h.contains("invalid cen header")
                || h.contains("invalid loc header");
    }

    /**
     * 从日志关键错误里读出「这个实例到底需要哪一代 Java」：
     * 「Unsupported class file major version 65」/「class file version 65.0」→ 21（65 − 44），
     * 「Requires Java 21」/「需要 Java 21」→ 21。读不到返回 -1。
     */
    private static int javaNeedFromLog(String hint) {
        if (hint == null || hint.isBlank()) return -1;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:class file (?:major )?version\\s*|major version\\s*)(\\d+)",
                        java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(hint);
        if (m.find()) {
            try {
                int java = Integer.parseInt(m.group(1)) - 44;
                if (java >= 8 && java <= 30) return java;
            } catch (NumberFormatException ignored) {
            }
        }
        m = java.util.regex.Pattern.compile("(?:requires|需要|要求(?:最低)?)\\s*Java\\s*(\\d+)",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(hint);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    /** 退出弹窗里的「自动修复」：按内容校验并重下该版本的依赖库与资源文件。 */
    private void repairVersionById(String id) {
        Ui.asyncProgress(progress -> {
            try {
                new GameInstaller(app.config).repair(id, (step, done, total) ->
                        progress.accept(step + (total > 0 ? "  " + done + "/" + total : "")));
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        }, s -> app.setStatus(s), ok -> {
            app.setStatus("修复完成，可以重新启动");
            refresh();
            Ui.info("修复完成", "损坏的依赖库、资源文件与整合包内容已重新下载，请重新启动游戏。");
        }, err -> Ui.error("修复失败", err));
    }

    private void repairVersion() {
        LocalVersions.LocalVersion v = versionList.getSelectionModel().getSelectedItem();
        if (v == null) return;
        Ui.asyncProgress(progress -> {
            try {
                new GameInstaller(app.config).repair(v.id(), (step, done, total) ->
                        progress.accept(step + (total > 0 ? "  " + done + "/" + total : "")));
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        }, s -> app.setStatus(s), ok -> {
            app.setStatus("修复完成");
            refresh();
            Ui.info("修复完成", "缺失文件已重新下载。");
        }, err -> Ui.error("修复失败", err));
    }

    private void deleteVersion() {
        deleteVersion(versionList.getSelectionModel().getSelectedItem());
    }

    private void deleteVersion(LocalVersions.LocalVersion v) {
        if (v == null) return;
        if (!Ui.confirm("删除版本", "确定删除版本 " + v.id() + " 吗？\n（saves/mods 等数据会一并删除，请谨慎操作）")) {
            return;
        }
        Path dir = app.localVersions.versionDir(v.id());
        String baseId = inheritsOf(v.id());
        int left = deleteTree(dir);
        if (left > 0) {
            // 还留着文件（多半是某个文件被杀毒/资源管理器占着）：先尽力把版本 JSON 摘掉，
            // 让列表里立刻不再有这一项，而不是留下一个「删了一半的纯净实例」等玩家删第二次。
            try {
                Files.deleteIfExists(dir.resolve(v.id() + ".json"));
            } catch (Exception ignored) {
            }
            try {
                Files.deleteIfExists(dir.resolve(v.id() + ".jar"));
            } catch (Exception ignored) {
            }
        }
        try {
            Files.deleteIfExists(dir);
        } catch (Exception ignored) {
        }
        // 这个实例是从某个加载器基础版复制/继承出来的（room- 实例、整合包实例都是）：
        // 只删实例目录的话，versions\<基础版> 那套空壳还留着，玩家第一次「删除」完看到的就是
        // 一个纯净的同款实例，得再删一次。基础版没有被别的实例引用时，这里一并从 versions 里删掉。
        if (isLoaderTemplateId(baseId) && !baseReferencedByOthers(baseId, v.id())) {
            deleteTree(app.localVersions.versionDir(baseId));
        }
        // 删掉的正好是当前选中的实例：顺手清掉选中项，避免启动按钮还指着一个不存在的版本
        if (v.id().equals(app.config.selectedVersionId)) {
            app.config.selectedVersionId = "";
            try {
                com.jwh.launcher.config.ConfigManager.save(app.config);
            } catch (Exception ignored) {
            }
        }
        if (left > 0) {
            app.setStatus("已删除版本 " + v.id() + "（还有 " + left + " 个文件被占用没删掉，关闭游戏/资源管理器后会自动清理）");
        }
        refresh();
    }

    /**
     * 递归删除实例目录，返回「删完还剩几个文件」（0 表示删干净了）。
     *
     * <p>以前只走一遍 {@code Files.walk}，任何一个文件被占用就 {@code ignored} 掉，版本 JSON 侥幸留下，
     * 实例列表里于是一个「纯净的同名实例」还在——玩家看到的就是「要点两次删除」。
     * 现在按「由深到浅」反复扫三遍，顺带把只读属性清掉，最后再数一遍残留。</p>
     */    /** 读这个版本的 json 里的 inheritsFrom（没有就返回空串）。 */
    private String inheritsOf(String id) {
        try {
            Path json = app.localVersions.versionJson(id);
            if (!Files.exists(json)) return "";
            org.json.JSONObject o = new org.json.JSONObject(Files.readString(json, java.nio.charset.StandardCharsets.UTF_8));
            return o.optString("inheritsFrom", "").trim();
        } catch (Exception e) {
            return "";
        }
    }

    /** 加载器基础版（fabric-loader-…、quilt-loader-…、forge-…、neoforge-…）才允许跟着实例一起删，原版不动。 */
    private static boolean isLoaderTemplateId(String id) {
        if (id == null || id.isBlank()) return false;
        String s = id.toLowerCase();
        return s.startsWith("fabric-loader") || s.startsWith("quilt-loader")
                || s.startsWith("forge-") || s.startsWith("neoforge-")
                || s.contains("forge") && (s.startsWith("1.") || s.contains("-forge-"));
    }

    /** 这个基础版还有别的实例在用吗（同 inheritsFrom 指向它）。 */
    private boolean baseReferencedByOthers(String baseId, String exceptId) {
        try {
            for (LocalVersions.LocalVersion o : app.localVersions.scan()) {
                if (o.id().equals(exceptId) || o.id().equals(baseId)) continue;
                if (baseId.equals(inheritsOf(o.id()))) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static int deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) return 0;
        // 游戏刚退出时，jar/json 的句柄可能还没完全释放（杀软、资源管理器也可能短暂占用），
        // 所以按「由深到浅」反复扫，间隔逐步拉长，静态等 3 次不够就再来两轮。
        int[] waits = {150, 300, 450, 600, 750};
        for (int round = 0; round < waits.length; round++) {
            try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
                java.util.List<Path> all = walk.sorted(java.util.Comparator.reverseOrder()).toList();
                for (Path p : all) {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                        // 只读 / 被占用：清掉只读后再试一次，仍不行就留给下一轮
                        try {
                            p.toFile().setWritable(true);
                            Files.deleteIfExists(p);
                        } catch (Exception ignored2) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            if (!Files.exists(dir)) return 0;
            try {
                Thread.sleep(waits[round]);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!Files.exists(dir)) return 0;
        try (java.util.stream.Stream<Path> s = Files.walk(dir)) {
            return (int) s.filter(Files::isRegularFile).count();
        } catch (Exception e) {
            return -1;
        }
    }
}
