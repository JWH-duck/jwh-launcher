package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import com.jwh.launcher.config.ConfigManager;
import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.game.LocalVersions;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.OverrunStyle;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Line;
import javafx.scene.shape.Polyline;
import javafx.scene.shape.Rectangle;
import javafx.scene.shape.SVGPath;
import javafx.scene.shape.StrokeLineJoin;
import javafx.util.Duration;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 导航「更多」整页。
 *
 * <p>版式按目标稿：上方 4 列运行信息卡（已安装版本 / Mod / 账号 / 皮肤），
 * 第二行「游戏目录占用」占 1 列、「配置文件」跨 3 列；下方 4 列功能卡，
 * 首行四张入口（关于 / 自动指令 / 团队鸣谢 / 皮肤编辑器），第二行四个虚线空位。</p>
 *
 * <p>页面本身透明，沿用主页那层动态夜景；卡片是半透明紫黑底 + 细边框 + 12px 圆角。
 * 数据只在进入页面时后台刷新一次，避免在 FX 线程递归统计整个游戏目录。</p>
 */
public class MoreView {

    private static final String CARD_BG = "rgba(52,36,62,0.55)";
    private static final String CARD_BG_HOVER = "rgba(62,44,74,0.66)";
    private static final String CARD_BORDER = "rgba(255,255,255,0.13)";
    private static final String CARD_BORDER_HOVER = "rgba(216,130,194,0.42)";
    private static final String EMPTY_BORDER = "rgba(255,255,255,0.12)";
    private static final String TITLE_COLOR = "#a395ab";
    private static final String VALUE_COLOR = "#f5eff8";
    private static final String DETAIL_COLOR = "#827588";
    private static final String PINK = "#ec8fd2";

    private static final double STAT_H = 95;
    private static final double SECOND_ROW_H = 108;
    private static final double ACTION_H = 195;
    private static final double EMPTY_H = 172;

    private final LauncherApp app;
    private final ScrollPane scroll;
    private final StackPane root;

    private final Label versionsValue = valueLabel();
    private final Label versionsDetail = detailLabel();
    private final Label modsValue = valueLabel();
    private final Label modsDetail = detailLabel();
    private final Label accountsValue = valueLabel();
    private final Label accountsDetail = detailLabel();
    private final Label skinsValue = valueLabel();
    private final Label skinsDetail = detailLabel();
    private final Label gameSizeValue = valueLabel();
    private final Label gameSizeDetail = detailLabel();
    private final Label configPathLabel = new Label("…");
    private final Label gameDirLabel = new Label("…");

    /** 防止快速切页时旧的后台统计结果覆盖新页面。 */
    private int refreshToken;

    public MoreView(LauncherApp app) {
        this.app = app;
        this.scroll = build();
        Region veil = new Region();
        veil.setMouseTransparent(true);
        // 目标稿里夜景只作为极淡的纹理透出：深紫近黑罩层压掉传送门的高光，
        // 留一点点动态背景的呼吸感，卡片和文字才有稿面的对比度。
        veil.setStyle("-fx-background-color:rgba(33,22,44,0.95);");
        this.root = new StackPane(veil, scroll);
    }

    public Node root() {
        return root;
    }

    /** 进入「更多」时回到顶部；布局/异步统计完成后再校正一次，避免滚动条被带到最底。 */
    public void scrollToTop() {
        scroll.setVvalue(0);
        Platform.runLater(() -> scroll.setVvalue(0));
        PauseTransition again = new PauseTransition(Duration.millis(350));
        again.setOnFinished(e -> scroll.setVvalue(0));
        again.play();
    }

    /** 进入页面时调用：先占位，后台统计完成后回填。 */
    public void refresh() {
        final int token = ++refreshToken;
        versionsValue.setText("…");
        versionsDetail.setText("正在读取本机版本");
        modsValue.setText("…");
        modsDetail.setText("正在统计当前实例");
        accountsValue.setText("…");
        accountsDetail.setText("正在读取账号");
        skinsValue.setText("…");
        skinsDetail.setText("正在读取皮肤库");
        gameSizeValue.setText("…");
        gameSizeDetail.setText("正在统计游戏目录");
        configPathLabel.setText(ConfigManager.configPath().toString());
        gameDirLabel.setText("游戏目录 " + app.config.minecraftDir);

        Ui.async2(this::snapshot, stats -> {
            if (token != refreshToken) return;
            apply(stats);
        }, e -> {
            if (token != refreshToken) return;
            versionsValue.setText("—");
            versionsDetail.setText("读取失败");
            modsValue.setText("—");
            modsDetail.setText("统计失败");
            accountsValue.setText("—");
            accountsDetail.setText("读取失败");
            skinsValue.setText("—");
            skinsDetail.setText("读取失败");
            gameSizeValue.setText("—");
            gameSizeDetail.setText("统计失败");
        });
    }

    // ------------------------------------------------------------------ 版式

    private ScrollPane build() {
        VBox content = new VBox(24);
        content.setAlignment(Pos.TOP_LEFT);
        content.setPadding(new Insets(51, 64, 60, 64));
        // 980 卡片宽 + 左右各 64 内边距：窗口够宽时卡片区与目标稿同宽，窄窗口自动收缩。
        content.setMaxWidth(1108);

        GridPane stats = grid();
        add(stats, statCard("已安装版本", versionsValue, versionsDetail), 0, 0);
        add(stats, statCard("Mod", modsValue, modsDetail), 1, 0);
        add(stats, statCard("账号", accountsValue, accountsDetail), 2, 0);
        add(stats, statCard("皮肤", skinsValue, skinsDetail), 3, 0);
        add(stats, statCard("游戏目录占用", gameSizeValue, gameSizeDetail, SECOND_ROW_H), 0, 1);
        Node configCard = configCard();
        add(stats, configCard, 1, 1);
        GridPane.setColumnSpan(configCard, 3);

        GridPane actions = grid();
        add(actions, actionCard("about", "关于", () -> app.showAboutFromMore()), 0, 0);
        add(actions, actionCard("command", "自动指令", this::openAutoCommands), 1, 0);
        add(actions, actionCard("thanks", "团队鸣谢", () -> app.showThanksFromMore()), 2, 0);
        add(actions, actionCard("skinedit", "皮肤编辑器", this::openSkinEditor), 3, 0);
        add(actions, emptyCard(EMPTY_H), 0, 1);
        add(actions, emptyCard(EMPTY_H), 1, 1);
        add(actions, emptyCard(EMPTY_H), 2, 1);
        add(actions, emptyCard(EMPTY_H), 3, 1);

        content.getChildren().addAll(stats, actions);

        ScrollPane sp = new ScrollPane(content);
        sp.setFitToWidth(true);
        sp.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        sp.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        sp.setPannable(false);
        sp.setStyle("-fx-background:transparent; -fx-background-color:transparent;"
                + "-fx-border-color:transparent; -fx-padding:0;");
        return sp;
    }

    private static GridPane grid() {
        GridPane grid = new GridPane();
        grid.setHgap(21);
        grid.setVgap(16);
        grid.setMaxWidth(980);
        grid.setMinWidth(0);
        for (int i = 0; i < 4; i++) {
            ColumnConstraints cc = new ColumnConstraints();
            cc.setPercentWidth(25);
            cc.setHgrow(Priority.ALWAYS);
            cc.setFillWidth(true);
            grid.getColumnConstraints().add(cc);
        }
        return grid;
    }

    private static void add(GridPane grid, Node node, int col, int row) {
        grid.add(node, col, row);
        GridPane.setHgrow(node, Priority.ALWAYS);
        GridPane.setVgrow(node, Priority.ALWAYS);
    }

    private Node statCard(String title, Label value, Label detail) {
        return statCard(title, value, detail, STAT_H);
    }

    private Node statCard(String title, Label value, Label detail, double height) {
        VBox card = baseCard();
        card.setMinHeight(height);
        card.setPrefHeight(height);
        card.setMaxHeight(height);
        Label titleLabel = titleLabel(title);
        card.getChildren().addAll(titleLabel, value, detail);
        return card;
    }

    private Node configCard() {
        VBox card = baseCard();
        card.setMinHeight(SECOND_ROW_H);
        card.setPrefHeight(SECOND_ROW_H);
        card.setMaxHeight(SECOND_ROW_H);

        Label title = titleLabel("配置文件");
        configPathLabel.setMaxWidth(Double.MAX_VALUE);
        configPathLabel.setTextOverrun(OverrunStyle.ELLIPSIS);
        configPathLabel.setStyle("-fx-font-size:14px; -fx-text-fill:" + VALUE_COLOR + ";");
        gameDirLabel.setMaxWidth(Double.MAX_VALUE);
        gameDirLabel.setTextOverrun(OverrunStyle.ELLIPSIS);
        gameDirLabel.setStyle("-fx-font-size:12px; -fx-text-fill:" + DETAIL_COLOR + ";");
        VBox.setMargin(gameDirLabel, new Insets(1, 0, 0, 0));
        card.getChildren().addAll(title, configPathLabel, gameDirLabel);
        return card;
    }

    private Node actionCard(String iconKind, String text, Runnable action) {
        VBox card = new VBox(16);
        card.setAlignment(Pos.CENTER);
        card.setPadding(new Insets(0));
        card.setMinHeight(ACTION_H);
        card.setPrefHeight(ACTION_H);
        card.setMaxHeight(ACTION_H);
        card.setMaxWidth(Double.MAX_VALUE);
        card.setStyle(actionStyle(false));

        StackPane iconBox = new StackPane(icon(iconKind));
        iconBox.setMinSize(58, 58);
        iconBox.setPrefSize(58, 58);
        iconBox.setMaxSize(58, 58);

        Label label = new Label(text);
        label.setStyle("-fx-font-size:16px; -fx-text-fill:" + VALUE_COLOR + ";");

        card.getChildren().addAll(iconBox, label);
        card.setCursor(Cursor.HAND);
        card.setOnMouseEntered(e -> card.setStyle(actionStyle(true)));
        card.setOnMouseExited(e -> card.setStyle(actionStyle(false)));
        card.setOnMouseClicked(e -> action.run());
        return card;
    }

    private static Node emptyCard() {
        return emptyCard(ACTION_H);
    }

    private static Node emptyCard(double height) {
        Region empty = new Region();
        empty.setMinHeight(height);
        empty.setPrefHeight(height);
        empty.setMaxHeight(height);
        empty.setMaxWidth(Double.MAX_VALUE);
        empty.setStyle("-fx-background-color:transparent;"
                + "-fx-border-color:" + EMPTY_BORDER + "; -fx-border-width:1;"
                + "-fx-border-radius:12; -fx-background-radius:12; -fx-border-style:dashed;");
        return empty;
    }

    private VBox baseCard() {
        VBox card = new VBox(4);
        card.setAlignment(Pos.TOP_LEFT);
        card.setPadding(new Insets(14, 16, 12, 16));
        card.setMaxWidth(Double.MAX_VALUE);
        card.setStyle("-fx-background-color:" + CARD_BG + ";"
                + "-fx-background-radius:12; -fx-border-color:" + CARD_BORDER + ";"
                + "-fx-border-width:1; -fx-border-radius:12;");
        return card;
    }

    private static Label titleLabel(String text) {
        Label l = new Label(text);
        l.setMaxWidth(Double.MAX_VALUE);
        l.setTextOverrun(OverrunStyle.ELLIPSIS);
        l.setStyle("-fx-font-size:13px; -fx-text-fill:" + TITLE_COLOR + ";");
        return l;
    }

    private static Label valueLabel() {
        Label l = new Label("—");
        l.setMaxWidth(Double.MAX_VALUE);
        l.setTextOverrun(OverrunStyle.ELLIPSIS);
        l.setStyle("-fx-font-size:24px; -fx-font-weight:bold; -fx-text-fill:" + VALUE_COLOR + ";");
        return l;
    }

    private static Label detailLabel() {
        Label l = new Label("—");
        l.setMaxWidth(Double.MAX_VALUE);
        l.setTextOverrun(OverrunStyle.ELLIPSIS);
        l.setStyle("-fx-font-size:12px; -fx-text-fill:" + DETAIL_COLOR + ";");
        return l;
    }

    private static String actionStyle(boolean hover) {
        return "-fx-background-color:" + (hover ? CARD_BG_HOVER : CARD_BG) + ";"
                + "-fx-background-radius:12;"
                + "-fx-border-color:" + (hover ? CARD_BORDER_HOVER : CARD_BORDER) + ";"
                + "-fx-border-width:1; -fx-border-radius:12;";
    }

    // ------------------------------------------------------------------ 自动指令

    /**
     * 「自动指令」面板：下载安装、开/关、卸载。
     *
     * <p>插件本体在启动器里，不写游戏目录、不进 mods、不依赖任何加载器，
     * 所以这里「下载」只是把插件登记到 %APPDATA%\JWH-Launcher\plugins\auto-commands。</p>
     */
    private void openAutoCommands() {
        for (Node n : root.getChildren()) {
            if ("autocmd-layer".equals(n.getId())) {
                return;
            }
        }

        StackPane layer = new StackPane();
        layer.setId("autocmd-layer");
        layer.setStyle("-fx-background-color:rgba(10,7,16,0.62);");
        layer.setOnMouseClicked(e -> {
            if (e.getTarget() == layer) {
                root.getChildren().remove(layer);
            }
        });

        VBox card = new VBox(12);
        card.setMaxWidth(568);
        card.setMinWidth(568);
        card.setMaxHeight(Region.USE_PREF_SIZE);
        card.setPadding(new Insets(20, 24, 20, 24));
        card.setStyle("-fx-background-color:rgba(38,26,48,0.98);"
                + "-fx-background-radius:16; -fx-border-color:rgba(216,130,194,0.28);"
                + "-fx-border-width:1; -fx-border-radius:16;");

        Label title = new Label("自动指令");
        title.setStyle("-fx-font-size:17px; -fx-font-weight:bold; -fx-text-fill:" + VALUE_COLOR + ";");
        Label ver = new Label("v" + com.jwh.launcher.plugin.AutoCommandPlugin.VERSION);
        ver.setStyle("-fx-font-size:12px; -fx-text-fill:" + PINK + ";");
        Region spacer = new Region();
        javafx.scene.layout.HBox.setHgrow(spacer, Priority.ALWAYS);
        Label close = new Label("✕");
        close.setStyle("-fx-font-size:14px; -fx-text-fill:" + TITLE_COLOR + ";");
        close.setCursor(Cursor.HAND);
        close.setOnMouseClicked(e -> root.getChildren().remove(layer));
        javafx.scene.layout.HBox head = new javafx.scene.layout.HBox(8, title, ver, spacer, close);
        head.setAlignment(Pos.CENTER_LEFT);

        Label sub = new Label("纯指令：不装 mod、不分加载器，原版客户端一样能用");
        sub.setStyle("-fx-font-size:12px; -fx-text-fill:" + DETAIL_COLOR + ";");

        Region line = new Region();
        line.setPrefHeight(1);
        line.setMinHeight(1);
        line.setMaxWidth(Double.MAX_VALUE);
        line.setStyle("-fx-background-color:rgba(255,255,255,0.10);");

        Label status = new Label();
        status.setStyle("-fx-font-size:13px; -fx-text-fill:" + VALUE_COLOR + ";");
        Label stateText = new Label();
        stateText.setStyle("-fx-font-size:12px; -fx-text-fill:" + DETAIL_COLOR + ";");
        VBox statusBox = new VBox(2, status, stateText);

        SwitchBox enableSwitch = new SwitchBox(false);
        Label enableText = new Label("游戏内启用");
        enableText.setStyle("-fx-font-size:13px; -fx-text-fill:" + VALUE_COLOR + ";");
        Label enableHint = new Label("开着才随游戏启动，在窗口左下角出现「指令」悬浮球");
        enableHint.setStyle("-fx-font-size:12px; -fx-text-fill:" + DETAIL_COLOR + ";");
        VBox enableBox = new VBox(2, enableText, enableHint);
        Region spacer2 = new Region();
        javafx.scene.layout.HBox.setHgrow(spacer2, Priority.ALWAYS);
        javafx.scene.layout.HBox enableRow = new javafx.scene.layout.HBox(12, enableBox, spacer2, enableSwitch);
        enableRow.setAlignment(Pos.CENTER_LEFT);
        enableRow.setPadding(new Insets(2, 0, 2, 0));

        Label actionLabel = new Label("下载安装");
        actionLabel.setStyle("-fx-font-size:13px; -fx-text-fill:#1a1020; -fx-font-weight:bold;");
        StackPane actionBtn = new StackPane(actionLabel);
        actionBtn.setCursor(Cursor.HAND);
        actionBtn.setPadding(new Insets(9, 18, 9, 18));
        actionBtn.setMaxWidth(Region.USE_PREF_SIZE);
        actionBtn.setStyle("-fx-background-color:" + PINK + "; -fx-background-radius:9;");

        Label uninstallLabel = new Label("卸载");
        uninstallLabel.setStyle("-fx-font-size:13px; -fx-text-fill:" + TITLE_COLOR + ";");
        StackPane uninstallBtn = new StackPane(uninstallLabel);
        uninstallBtn.setCursor(Cursor.HAND);
        uninstallBtn.setPadding(new Insets(9, 16, 9, 16));
        uninstallBtn.setMaxWidth(Region.USE_PREF_SIZE);
        uninstallBtn.setStyle("-fx-background-color:rgba(255,255,255,0.06);"
                + "-fx-background-radius:9; -fx-border-color:rgba(255,255,255,0.14);"
                + "-fx-border-radius:9; -fx-border-width:1;");

        javafx.scene.layout.HBox btnRow = new javafx.scene.layout.HBox(10, actionBtn, uninstallBtn);
        btnRow.setAlignment(Pos.CENTER_LEFT);
        btnRow.setPadding(new Insets(2, 0, 0, 0));

        VBox notes = new VBox(5,
                noteText("窗口化或无边框全屏才能盖住；独占全屏时系统小窗会盖不上去"),
                noteText("传送坐标：进游戏按 F3+C 复制当前位置，再点面板上的「读取坐标」"),
                noteText("原版只有聊天栏这一条输入通道，执行时聊天框在同一帧内开关、不会停在屏幕上"),
                noteText("所有指令都在你本机执行，走的是游戏自带的 / 指令，不改游戏文件"));
        notes.setPadding(new Insets(2, 0, 0, 0));

        Region line2 = new Region();
        line2.setPrefHeight(1);
        line2.setMinHeight(1);
        line2.setMaxWidth(Double.MAX_VALUE);
        line2.setStyle("-fx-background-color:rgba(255,255,255,0.10);");

        card.getChildren().addAll(head, sub, line, statusBox, enableRow, btnRow, line2, notes);
        card.setOnMouseClicked(javafx.event.Event::consume);
        StackPane.setAlignment(card, Pos.CENTER);
        layer.getChildren().add(card);
        root.getChildren().add(layer);

        Runnable refresh = () -> {
            boolean ins = com.jwh.launcher.plugin.AutoCommandPlugin.installed();
            boolean on = app.config.autoCmdInstalled && app.config.autoCmdEnabled;
            if (!ins || !app.config.autoCmdInstalled) {
                status.setText("未安装");
                stateText.setText("点「下载安装」装到本机，装完可随时开关或卸载");
                actionLabel.setText("下载安装");
                uninstallBtn.setVisible(false);
                uninstallBtn.setManaged(false);
                enableSwitch.setOn(false);
                enableSwitch.setDisable(true);
                enableRow.setOpacity(0.45);
            } else {
                status.setText(on ? "已安装 · 已启用" : "已安装 · 已停用");
                stateText.setText("下次启动游戏时生效；游戏已在运行时请重开游戏");
                actionLabel.setText("重新安装");
                uninstallBtn.setVisible(true);
                uninstallBtn.setManaged(true);
                enableSwitch.setDisable(false);
                enableRow.setOpacity(1);
                enableSwitch.setOn(on);
            }
        };
        refresh.run();

        actionBtn.setOnMouseClicked(e -> {
            actionLabel.setText("安装中…");
            Ui.async(() -> {
                try {
                    com.jwh.launcher.plugin.AutoCommandPlugin.install();
                } catch (IOException ex) {
                    throw new RuntimeException(ex);
                }
                return null;
            }, ok -> {
                app.config.autoCmdInstalled = true;
                if (!app.config.autoCmdEnabled) {
                    app.config.autoCmdEnabled = true;
                }
                ConfigManager.save(app.config);
                refresh.run();
                app.showToast("自动指令 v" + com.jwh.launcher.plugin.AutoCommandPlugin.VERSION + " 已安装");
            }, ex -> {
                actionLabel.setText("下载安装");
                Ui.error("安装失败", ex);
            });
        });

        uninstallBtn.setOnMouseClicked(e -> {
            if (!Ui.confirm("卸载自动指令", "卸载后游戏内不再出现「指令」悬浮球，配置会一起清掉。")) {
                return;
            }
            Ui.async(() -> {
                try {
                    com.jwh.launcher.plugin.AutoCommandPlugin.uninstall();
                } catch (IOException ex) {
                    throw new RuntimeException(ex);
                }
                return null;
            }, ok -> {
                app.config.autoCmdInstalled = false;
                app.config.autoCmdEnabled = false;
                ConfigManager.save(app.config);
                com.jwh.launcher.plugin.AutoCommandPlugin.onGameExited();
                refresh.run();
                app.showToast("自动指令已卸载");
            }, ex -> Ui.error("卸载失败", ex));
        });

        enableSwitch.setOnAction(() -> {
            app.config.autoCmdEnabled = enableSwitch.isOn();
            ConfigManager.save(app.config);
            refresh.run();
            app.showToast(enableSwitch.isOn() ? "自动指令已启用" : "自动指令已停用");
        });
    }

    private static Label noteText(String text) {
        Label l = new Label("· " + text);
        l.setWrapText(true);
        l.setMaxWidth(500);
        l.setStyle("-fx-font-size:12px; -fx-text-fill:" + DETAIL_COLOR + ";");
        return l;
    }

    // ------------------------------------------------------------------ 图标（粉色线稿）

    private static Node icon(String kind) {
        Group g = switch (kind) {
            case "command" -> commandIcon();
            case "thanks" -> trophyIcon();
            case "skinedit" -> pencilIcon();
            default -> infoIcon();
        };
        StackPane box = new StackPane(g);
        box.setPickOnBounds(false);
        return box;
    }

    private static Group infoIcon() {
        Color pink = Color.web(PINK);
        Circle ring = new Circle(26);
        ring.setFill(Color.TRANSPARENT);
        ring.setStroke(pink);
        ring.setStrokeWidth(3);
        Circle dot = new Circle(2.4, pink);
        dot.setCenterY(-12);
        Line stem = new Line(0, -3, 0, 14);
        stem.setStroke(pink);
        stem.setStrokeWidth(3);
        return new Group(ring, dot, stem);
    }

    private static Group commandIcon() {
        Color pink = Color.web(PINK);
        Rectangle frame = new Rectangle(58, 44);
        frame.setArcWidth(16);
        frame.setArcHeight(16);
        frame.setFill(Color.TRANSPARENT);
        frame.setStroke(pink);
        frame.setStrokeWidth(3);

        Polyline chevron = new Polyline(-13, -8, -4, 0, -13, 8);
        chevron.setStroke(pink);
        chevron.setStrokeWidth(3);
        chevron.setStrokeLineJoin(StrokeLineJoin.ROUND);

        Line underscore = new Line(3, 8, 15, 8);
        underscore.setStroke(pink);
        underscore.setStrokeWidth(3);
        return new Group(frame, chevron, underscore);
    }

    private static Group trophyIcon() {
        Color pink = Color.web(PINK);
        SVGPath cup = new SVGPath();
        cup.setContent("M -18 -16 L 18 -16 L 16 2 C 14 12 8 16 0 16 "
                + "C -8 16 -14 12 -16 2 Z");
        cup.setFill(Color.TRANSPARENT);
        cup.setStroke(pink);
        cup.setStrokeWidth(3);
        cup.setStrokeLineJoin(StrokeLineJoin.ROUND);

        SVGPath leftHandle = new SVGPath();
        leftHandle.setContent("M -18 -10 C -29 -10 -29 4 -16 4");
        leftHandle.setFill(Color.TRANSPARENT);
        leftHandle.setStroke(pink);
        leftHandle.setStrokeWidth(3);
        leftHandle.setStrokeLineJoin(StrokeLineJoin.ROUND);

        SVGPath rightHandle = new SVGPath();
        rightHandle.setContent("M 18 -10 C 29 -10 29 4 16 4");
        rightHandle.setFill(Color.TRANSPARENT);
        rightHandle.setStroke(pink);
        rightHandle.setStrokeWidth(3);
        rightHandle.setStrokeLineJoin(StrokeLineJoin.ROUND);

        Line stem = new Line(0, 16, 0, 24);
        stem.setStroke(pink);
        stem.setStrokeWidth(3);
        Line base = new Line(-10, 24, 10, 24);
        base.setStroke(pink);
        base.setStrokeWidth(3);
        return new Group(cup, leftHandle, rightHandle, stem, base);
    }

    /** 皮肤编辑器入口：一支斜落的像素铅笔，笔尖下方点着一个像素块，和其它三张卡同一套 3px 线稿。 */
    private static Group pencilIcon() {
        Color pink = Color.web(PINK);

        SVGPath body = new SVGPath();
        body.setContent("M42 5 L51 14 L33 32 L24 23 Z");
        body.setFill(Color.TRANSPARENT);
        body.setStroke(pink);
        body.setStrokeWidth(3);
        body.setStrokeLineJoin(StrokeLineJoin.ROUND);

        SVGPath tip = new SVGPath();
        tip.setContent("M24 23 L33 32 L22 34 Z");
        tip.setFill(Color.web(PINK, 0.20));
        tip.setStroke(pink);
        tip.setStrokeWidth(3);
        tip.setStrokeLineJoin(StrokeLineJoin.ROUND);

        Rectangle px = new Rectangle(8, 36, 13, 13);
        px.setArcWidth(4);
        px.setArcHeight(4);
        px.setFill(Color.TRANSPARENT);
        px.setStroke(pink);
        px.setStrokeWidth(3);

        Rectangle dot = new Rectangle(12, 40, 5, 5);
        dot.setFill(pink);
        dot.setStroke(Color.TRANSPARENT);

        // 铅笔本身的进深比圆形/方框类图标小，放大 10% 让四张卡的视觉重量对齐
        Group g = new Group(body, tip, px, dot);
        g.setScaleX(1.10);
        g.setScaleY(1.10);
        return g;
    }

    /** 「更多」页第四张卡：皮肤编辑器（用系统浏览器打开现成编辑器页面）。 */
    private void openSkinEditor() {
        try {
            SkinEditorView.open(app);
        } catch (Exception e) {
            Ui.error("皮肤编辑器打开失败", e);
        }
    }

    // ------------------------------------------------------------------ 数据

    private MoreStats snapshot() {
        LauncherConfig cfg = app.config;        LocalVersions versions = new LocalVersions(cfg);
        List<LocalVersions.LocalVersion> visible = versions.scanVisible();

        LocalVersions.LocalVersion selected = null;
        for (LocalVersions.LocalVersion v : visible) {
            if (v.id().equals(cfg.selectedVersionId)) {
                selected = v;
                break;
            }
        }
        if (selected == null && !visible.isEmpty()) selected = visible.get(0);

        Path gameDir = cfg.minecraftPath();
        Path instanceDir = selected == null ? gameDir : cfg.gameDirFor(selected.id());
        ModCount mods = countMods(instanceDir.resolve("mods"));
        int skinCount = countSkins(gameDir.resolve("skins").resolve("library"));
        LauncherConfig.Account account = selectedAccount(cfg);
        String hash = currentSkinHash(cfg, account);

        long gameBytes = dirSize(gameDir);
        DiskSpace disk = diskSpace(gameDir, cfg.minecraftDir);

        String versionName = selected == null ? "当前还没有安装游戏版本" : selected.id();
        String accountName;
        if (account == null) {
            accountName = "当前未登录";
        } else {
            String name = account.displayName == null || account.displayName.isBlank()
                    ? account.userName : account.displayName;
            accountName = "当前 " + name + "（" + account.type + "）";
        }
        String skinDetail = hash == null || hash.isBlank()
                ? "还没有设置当前皮肤"
                : "使用中 " + (hash.length() > 20 ? hash.substring(0, 20) + "..." : hash);

        String sizeValue = formatGB(gameBytes);
        String sizeDetail = disk.total <= 0
                ? "磁盘容量未知"
                : "共 " + formatGB(disk.total) + " · 占 "
                + Math.round(gameBytes * 100.0 / disk.total) + "% · "
                + formatGB(disk.usable) + " 可用";

        return new MoreStats(
                visible.size(), "当前版本 " + versionName,
                mods.total, "已启用 " + mods.enabled() + " / 停用 " + mods.disabled,
                cfg.accounts.size(), accountName,
                skinCount, skinDetail,
                sizeValue, sizeDetail,
                ConfigManager.configPath().toString(),
                "游戏目录 " + cfg.minecraftDir);
    }

    private void apply(MoreStats s) {
        versionsValue.setText(s.versions + " 个");
        versionsDetail.setText(s.versionDetail);
        modsValue.setText(s.mods + " 个");
        modsDetail.setText(s.modsDetail);
        accountsValue.setText(s.accounts + " 个");
        accountsDetail.setText(s.accountDetail);
        skinsValue.setText(s.skins + " 张");
        skinsDetail.setText(s.skinDetail);
        gameSizeValue.setText(s.gameSize);
        gameSizeDetail.setText(s.gameSizeDetail);
        configPathLabel.setText(s.configPath);
        gameDirLabel.setText(s.gameDir);
    }

    private static LauncherConfig.Account selectedAccount(LauncherConfig cfg) {
        int idx = cfg.selectedAccount;
        if (idx >= 0 && idx < cfg.accounts.size()) return cfg.accounts.get(idx);
        return null;
    }

    private static ModCount countMods(Path dir) {
        if (!Files.isDirectory(dir)) return new ModCount(0, 0);
        Set<String> enabled = new HashSet<>();
        Set<String> disabled = new HashSet<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                String name = p.getFileName().toString();
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".jar.disabled")) {
                    disabled.add(lower.substring(0, lower.length() - ".disabled".length()));
                } else if (lower.endsWith(".jar")) {
                    enabled.add(lower);
                }
            }
        } catch (IOException ignored) {
        }
        int off = 0;
        for (String base : disabled) {
            if (!enabled.contains(base)) off++;
        }
        return new ModCount(enabled.size() + off, off);
    }

    private static int countSkins(Path lib) {
        if (!Files.isDirectory(lib)) return 0;
        int count = 0;
        try (Stream<Path> stream = Files.list(lib)) {
            count = (int) stream.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return n.endsWith(".png") && !n.contains("-cape");
                    })
                    .count();
        } catch (IOException ignored) {
        }
        return count;
    }

    private static String currentSkinHash(LauncherConfig cfg, LauncherConfig.Account account) {
        if (account == null) return null;
        Path dir = cfg.minecraftPath().resolve("skins");
        Path found = null;
        boolean siteSkin = "littleskin".equals(account.skinSource);
        if (account.skinFile != null && !account.skinFile.isBlank()) {
            Path p = dir.resolve(account.skinFile);
            if (!Files.isRegularFile(p)) p = dir.resolve("library").resolve(account.skinFile);
            if (Files.isRegularFile(p)) found = p;
        }
        if (found == null && !siteSkin && account.uuid != null && !account.uuid.isBlank()) {
            Path p = dir.resolve(account.uuid.replace("-", "") + ".png");
            if (Files.isRegularFile(p)) found = p;
        }
        return found == null ? null : SkinsView.sha1Hex(found);
    }

    private static long dirSize(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return 0;
        try (Stream<Path> stream = Files.walk(dir)) {
            return stream.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException ignored) {
                    return 0L;
                }
            }).sum();
        } catch (IOException ignored) {
            return 0;
        }
    }

    private static DiskSpace diskSpace(Path dir, String fallbackDir) {
        Path probe = dir;
        if (probe == null || !Files.exists(probe)) {
            try {
                probe = Path.of(fallbackDir);
            } catch (Exception ignored) {
                return new DiskSpace(0, 0);
            }
        }
        try {
            FileStore store = Files.getFileStore(probe);
            return new DiskSpace(store.getTotalSpace(), store.getUsableSpace());
        } catch (Exception ignored) {
            return new DiskSpace(0, 0);
        }
    }

    private static String formatGB(long bytes) {
        return String.format(Locale.ROOT, "%.1f GB", bytes / 1073741824.0);
    }

    private record ModCount(int total, int disabled) {
        int enabled() {
            return total - disabled;
        }
    }

    private record DiskSpace(long total, long usable) {
    }

    private record MoreStats(int versions, String versionDetail,
                             int mods, String modsDetail,
                             int accounts, String accountDetail,
                             int skins, String skinDetail,
                             String gameSize, String gameSizeDetail,
                             String configPath, String gameDir) {
    }
}
