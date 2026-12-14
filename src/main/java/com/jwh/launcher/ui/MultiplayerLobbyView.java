package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import com.jwh.launcher.game.LocalVersions;
import com.jwh.launcher.net.RelayService;
import com.jwh.launcher.net.RoomCodeService;
import com.jwh.launcher.net.Terracotta;
import com.jwh.launcher.util.SaveFactory;

import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.control.TextFormatter;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;
import javafx.util.StringConverter;

import java.util.List;

/**
 * 「联机大厅」主界面内置页：取代原来的创建 / 加入两栏弹窗。
 *
 * <p>页面结构：标题行（返回 / 刷新 / 创建房间）→ 搜索行（6 位房号直进）→ 房间列表。
 * 列表只呈现公开房与非公开密码房，两间一行；卡片标注房间类型，密码房从列表进入需要
 * 4 位入房密码，而搜索框直接输入房号则视为房主主动告知，免密码直进（由服务端
 * {@code /api/resolve} 直接解析）。进入房间后仍切到 {@link MultiplayerRoomView}，
 * 房内布局与内容保持不变。</p>
 */
public class MultiplayerLobbyView {

    private final LauncherApp app;
    private final HomeView home;

    private final VBox root;
    /** 房间列表：两间一行，宽度跟着窗口走。 */
    private GridPane roomsGrid;
    private Label stateLabel;
    private Label countLabel;
    /** 房主 / 房客从房间里回到大厅时的快捷返回条。 */
    private HBox myRoomBar;
    private Label myRoomLabel;
    private TextField searchField;
    private Timeline poller;

    /** 建房弹窗：小型居中圆角卡，同一时间只开一个。 */
    private javafx.stage.Stage createStage;
    /** 一个可用实例都没有时的一行提示：大厅照常能看，但开世界 / 启动游戏要先去装版本。 */
    private Label noVerHint;

    private boolean loading;
    /** 顶部「刷新」按钮：拉取期间切成「刷新中…」并禁用，结果回来立刻复原。 */
    private Button refreshBtn;

    /** 正在等房主开局域网的房间号（null = 没在等）。列表刷新到它就绪后自动进入。 */
    private String waitingShort;
    private long waitingSince;

    // ---- 配色：与房间内页保持同一套深紫黑 + 粉色点缀 ----
    private static final String PANEL_BG = "#1F1529";
    private static final String CARD_BG = "#2A2134";
    private static final String CARD_BG_HOVER = "#332941";
    private static final String PANEL_BORDER = "rgba(232,158,203,0.12)";
    private static final String CARD_BORDER = "rgba(232,158,203,0.14)";
    private static final String CARD_BORDER_HOVER = "rgba(232,158,203,0.45)";
    private static final String DIM = "#a893b0";
    private static final String TITLE = "#f2eef4";
    private static final String PINK = "#eca6d6";
    private static final String GREEN = "#7ecb8a";
    private static final String INPUT_BG = "#3E3044";
    private static final String INPUT_BORDER = "rgba(232,158,203,0.35)";

    public MultiplayerLobbyView(LauncherApp app, HomeView home) {
        this.app = app;
        this.home = home;
        this.root = new VBox(16);
        build();
        // 5 秒自动刷新一次：房主开局域网后端口才会上报，列表里的「可加入」会跟着变。
        // 原来 15 秒一轮，房主那边就绪之后房客还得盯着卡片等最多 15 秒才变绿，体感像「没反应」。
        poller = new Timeline(new KeyFrame(Duration.seconds(5), e -> {
            if (root.getParent() == null) {
                poller.stop();
                return;
            }
            loadRooms(true);
        }));
        poller.setCycleCount(Animation.INDEFINITE);
        poller.play();
    }

    public Node root() {
        return root;
    }

    /** 每次切进大厅都重新拉一遍列表（配置也可能变了）。 */
    public void refresh() {
        waitingShort = null;
        syncConfig();
        updateNoVerHint();
        updateMyRoomBar();
        loadRooms(false);
    }

    /** 一个能真正启动的实例都没有时，把提示摆出来；有实例就彻底收起，不占版面。 */
    private void updateNoVerHint() {
        InstanceState st = instanceState();
        boolean ok = st == InstanceState.OK;
        noVerHint.setText(st == InstanceState.NONE ? HINT_NONE : HINT_NOT_SELECTED);
        noVerHint.setVisible(!ok);
        noVerHint.setManaged(!ok);
    }

    /**
     * 实例状态：大厅能打开，但建房 / 开局域网 / 启动游戏需要一个真正存在的实例。
     *
     * <p>这三种要分开说，否则提示会骗人：一个版本都没装（NONE）和「装过、但当前选中的那个被删了」
     * （NOT_SELECTED）是两种完全不同的下一步。</p>
     */
    private enum InstanceState { OK, NONE, NOT_SELECTED }

    private static final String HINT_NONE = "你还没有安装游戏版本：大厅里的房间可以照常看，"
            + "但创建房间后开不了世界、进房后也启动不了游戏。先在左侧「下载版本 / 加载器」装一个版本。";
    private static final String HINT_NOT_SELECTED = "当前选中的实例已经不存在了：大厅里的房间可以照常看，"
            + "但创建房间 / 启动游戏前，要先回主页左侧选一个已安装的版本。";

    private InstanceState instanceState() {
        try {
            if (existsVersion(app.config.selectedVersionId)) return InstanceState.OK;
            return anyVersionExists() ? InstanceState.NOT_SELECTED : InstanceState.NONE;
        } catch (Exception e) {
            return InstanceState.NOT_SELECTED;
        }
    }

    /** 是否有可启动的实例：config 里选中的版本目录与 {@code <id>.json} 都在才算。 */
    private boolean existsVersion(String id) {
        if (id == null || id.isBlank()) return false;
        java.nio.file.Path dir = app.config.versionsPath().resolve(id);
        return java.nio.file.Files.isRegularFile(dir.resolve(id + ".json"));
    }

    /** versions 下任意一个 {@code <id>/<id>.json} 在就算装过；找到第一个就停，慢盘上不做全遍历。 */
    private boolean anyVersionExists() {
        try {
            java.nio.file.Path vs = app.config.versionsPath();
            if (!java.nio.file.Files.isDirectory(vs)) return false;
            try (java.util.stream.Stream<java.nio.file.Path> st = java.nio.file.Files.list(vs)) {
                return st.anyMatch(p -> {
                    String n = p.getFileName().toString();
                    return java.nio.file.Files.isRegularFile(p.resolve(n + ".json"));
                });
            }
        } catch (Exception e) {
            return false;
        }
    }

    /** 页面销毁时停止轮询。 */
    public void stop() {
        waitingShort = null;
        if (poller != null) poller.stop();
    }

    // ------------------------------------------------------------------ 装配

    private void build() {
        root.setSpacing(14);
        root.setPadding(new Insets(18, 22, 16, 22));
        root.setFillWidth(true);
        root.setMinSize(0, 0);

        // ---- 标题行：页名 + 一句说明，右侧刷新 / 创建房间 ----
        Button backBtn = new Button("‹ 返回");
        backBtn.setStyle("-fx-background-color:transparent; -fx-text-fill:" + DIM
                + "; -fx-border-width:0; -fx-font-size:13px; -fx-cursor:hand; -fx-padding:2 4;");
        backBtn.setOnAction(e -> app.showHome());

        Label title = new Label("联机大厅");
        title.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:18px; -fx-font-weight:bold;");
        VBox titleBox = new VBox(title);
        titleBox.setAlignment(Pos.CENTER_LEFT);

        Region titleSpacer = new Region();
        HBox.setHgrow(titleSpacer, Priority.ALWAYS);

        refreshBtn = new Button("刷新");
        styleGhostSm(refreshBtn);
        refreshBtn.setOnAction(e -> {
            refreshBtn.setText("刷新中…");
            refreshBtn.setDisable(true);
            loadRooms(false);
        });

        Button createBtn = new Button("＋ 创建房间");
        stylePrimary(createBtn);
        createBtn.setOnAction(e -> toggleCreatePanel());

        HBox titleRow = new HBox(14, backBtn, titleBox, titleSpacer, refreshBtn, createBtn);
        titleRow.setAlignment(Pos.CENTER_LEFT);

        // ---- 自己还在房间里时的快捷返回条（只有房主 / 房客回到大厅才出现）----
        Label myDot = new Label("●");
        myDot.setStyle("-fx-text-fill:" + GREEN + "; -fx-font-size:10px;");
        myRoomLabel = new Label("");
        myRoomLabel.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:12px;");
        Region mySpacer = new Region();
        HBox.setHgrow(mySpacer, Priority.ALWAYS);
        Button myBtn = new Button("返回房间");
        styleGhostSm(myBtn);
        myBtn.setOnAction(e -> app.showMultiplayerRoom());
        myRoomBar = new HBox(10, myDot, myRoomLabel, mySpacer, myBtn);
        myRoomBar.setAlignment(Pos.CENTER_LEFT);
        myRoomBar.setPadding(new Insets(8, 12, 8, 12));
        myRoomBar.setStyle("-fx-background-color:rgba(126,203,138,0.09); -fx-background-radius:12;"
                + "-fx-border-radius:12; -fx-border-color:rgba(126,203,138,0.30);");
        myRoomBar.setVisible(false);
        myRoomBar.setManaged(false);

        // ---- 房号直连卡片：输入框与「进入」装在同一个圆角容器里 ----
        Label hash = new Label("#");
        hash.setMinSize(30, 30);
        hash.setPrefSize(30, 30);
        hash.setMaxSize(30, 30);
        hash.setAlignment(Pos.CENTER);
        hash.setStyle("-fx-text-fill:" + PINK + "; -fx-font-size:15px; -fx-font-weight:bold;"
                + "-fx-background-color:rgba(236,166,214,0.14); -fx-background-radius:9;");

        searchField = new TextField();
        searchField.setPromptText("输入 6 位房号，或粘贴完整房间码");
        searchField.setPrefHeight(34);
        HBox.setHgrow(searchField, Priority.ALWAYS);
        searchField.setStyle("-fx-background-color:transparent; -fx-text-fill:" + TITLE + ";"
                + "-fx-prompt-text-fill:#9a86a0; -fx-border-width:0; -fx-padding:4 2; -fx-font-size:13px;");
        searchField.setTextFormatter(new TextFormatter<String>(ch -> {
            if (!ch.isContentChange()) return ch;
            String n = Terracotta.normalizeRoom(ch.getControlNewText());
            String body = n.startsWith("U/") ? n.substring(2) : n;
            return body.replace("-", "").length() <= 16 ? ch : null;
        }));
        searchField.setOnAction(e -> searchGo());
        // 输入时就给位数反馈，不用等到回车才被拒绝。
        searchField.textProperty().addListener((o, a, b) -> hintRoomLength(b));

        Button searchBtn = new Button("进入");
        stylePrimarySm(searchBtn);
        searchBtn.setOnAction(e -> searchGo());

        HBox joinCard = new HBox(10, hash, searchField, searchBtn);
        joinCard.setAlignment(Pos.CENTER_LEFT);
        joinCard.setPadding(new Insets(9, 9, 9, 10));
        joinCard.setStyle("-fx-background-color:" + CARD_BG + "; -fx-background-radius:14;"
                + "-fx-border-radius:14; -fx-border-color:" + CARD_BORDER + ";");

        // ---- 状态行 ----
        stateLabel = new Label("");
        stateLabel.setWrapText(true);
        stateLabel.setMinWidth(0);
        stateLabel.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11.5px;");

        // ---- 无实例提示（默认隐藏，只有真没有可启动实例时才占一行）----
        noVerHint = new Label(HINT_NONE);
        noVerHint.setWrapText(true);
        noVerHint.setMinWidth(0);
        noVerHint.setVisible(false);
        noVerHint.setManaged(false);
        noVerHint.setStyle("-fx-text-fill:#e0b46a; -fx-font-size:11px;");

        // ---- 列表标题行：房间数 + 自动刷新说明 ----
        Label listTitle = new Label("房间列表");
        listTitle.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:12.5px; -fx-font-weight:bold;");
        countLabel = new Label("");
        countLabel.setStyle("-fx-text-fill:" + PINK + "; -fx-font-size:10.5px;"
                + "-fx-background-color:rgba(236,166,214,0.10); -fx-background-radius:8; -fx-padding:2 9;");
        Region listSpacer = new Region();
        HBox.setHgrow(listSpacer, Priority.ALWAYS);
        Label autoTip = new Label("每 5 秒自动刷新");
        autoTip.setStyle("-fx-text-fill:#8d7a95; -fx-font-size:10px;");
        HBox listHead = new HBox(8, listTitle, countLabel, listSpacer, autoTip);
        listHead.setAlignment(Pos.CENTER_LEFT);
        listHead.setPadding(new Insets(0, 2, 0, 2));

        // ---- 房间列表：两间一行，列宽各占一半 ----
        roomsGrid = new GridPane();
        roomsGrid.setHgap(10);
        roomsGrid.setVgap(10);
        roomsGrid.setMinSize(0, 0);
        roomsGrid.setPadding(new Insets(0, 2, 2, 0));
        ColumnConstraints colLeft = new ColumnConstraints();
        colLeft.setPercentWidth(50);
        colLeft.setHgrow(Priority.ALWAYS);
        colLeft.setFillWidth(true);
        ColumnConstraints colRight = new ColumnConstraints();
        colRight.setPercentWidth(50);
        colRight.setHgrow(Priority.ALWAYS);
        colRight.setFillWidth(true);
        roomsGrid.getColumnConstraints().addAll(colLeft, colRight);

        ScrollPane scroll = new ScrollPane(roomsGrid);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        scroll.setStyle("-fx-background:transparent; -fx-background-color:transparent;");
        scroll.getStyleClass().add("jwh-lobby-scroll");
        VBox.setVgrow(scroll, Priority.ALWAYS);

        root.getChildren().addAll(titleRow, myRoomBar, joinCard, noVerHint, stateLabel, listHead, scroll);
        updateMyRoomBar();
    }
    /** 建房弹窗：标题区 / 表单区 / 按钮区分三段，500 宽居中浮在主窗口上。 */
    private void showCreateRoomDialog() {
        if (createStage != null && createStage.isShowing()) {
            createStage.toFront();
            return;
        }
        syncConfig();

        Label badge = new Label("＋");
        badge.setMinSize(30, 30);
        badge.setPrefSize(30, 30);
        badge.setMaxSize(30, 30);
        badge.setAlignment(Pos.CENTER);
        badge.setStyle("-fx-text-fill:" + PINK + "; -fx-font-size:15px; -fx-font-weight:bold;"
                + "-fx-background-color:rgba(236,166,214,0.14); -fx-background-radius:9;");

        Label dlgTitle = new Label("创建房间");
        dlgTitle.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:16px; -fx-font-weight:bold;");
        VBox headText = new VBox(dlgTitle);
        headText.setAlignment(Pos.CENTER_LEFT);

        Region headSpacer = new Region();
        HBox.setHgrow(headSpacer, Priority.ALWAYS);
        Button closeBtn = new Button("✕");
        String closeStyle = "-fx-background-color:transparent; -fx-text-fill:" + DIM
                + "; -fx-font-size:13px; -fx-border-width:0; -fx-padding:2 4; -fx-cursor:hand;";
        String closeHover = "-fx-background-color:transparent; -fx-text-fill:" + PINK
                + "; -fx-font-size:13px; -fx-border-width:0; -fx-padding:2 4; -fx-cursor:hand;";
        closeBtn.setStyle(closeStyle);
        closeBtn.setOnMouseEntered(e -> closeBtn.setStyle(closeHover));
        closeBtn.setOnMouseExited(e -> closeBtn.setStyle(closeStyle));
        HBox header = new HBox(11, badge, headText, headSpacer, closeBtn);
        header.setAlignment(Pos.CENTER_LEFT);
        header.setPadding(new Insets(18, 20, 14, 20));

        Region lineTop = new Region();
        lineTop.setMinHeight(1);
        lineTop.setPrefHeight(1);
        lineTop.setMaxWidth(Double.MAX_VALUE);
        lineTop.setStyle("-fx-background-color:rgba(236,166,214,0.13);");

        Label nameTip = new Label("房间名称");
        nameTip.setMinWidth(64);
        nameTip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");

        TextField titleField = new TextField();
        titleField.setPrefHeight(36);
        titleField.setPromptText("默认用你进的存档名");
        HBox.setHgrow(titleField, Priority.ALWAYS);
        titleField.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-text-fill:" + TITLE + ";"
                + "-fx-prompt-text-fill:#9a86a0; -fx-background-radius:9; -fx-border-radius:9;"
                + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-width:1; -fx-padding:6 10; -fx-font-size:13px;");
        titleField.setTextFormatter(new TextFormatter<String>(ch ->
                ch.isContentChange() && ch.getControlNewText().length() > 24 ? null : ch));
        String defTitle = defaultRoomTitle();
        titleField.setText(defTitle);

        Label typeTip = new Label("房型");
        typeTip.setMinWidth(64);
        typeTip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");

        ToggleGroup group = new ToggleGroup();
        ToggleButton visPublic = new ToggleButton("公开房");
        ToggleButton visPassword = new ToggleButton("密码房");
        visPublic.setToggleGroup(group);
        visPassword.setToggleGroup(group);
        visPublic.setSelected(true);
        visPublic.setMinWidth(108);
        visPublic.setPrefWidth(108);
        visPublic.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(visPublic, Priority.ALWAYS);
        visPassword.setMinWidth(108);
        visPassword.setPrefWidth(108);
        visPassword.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(visPassword, Priority.ALWAYS);
        styleVisToggle(visPublic, true);
        styleVisToggle(visPassword, false);

        Label pwdTip = new Label("入房密码");
        pwdTip.setMinWidth(64);
        pwdTip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");

        TextField pwdField = new TextField();
        pwdField.setPromptText("4 位数字");
        pwdField.setPrefWidth(130);
        pwdField.setPrefHeight(34);
        pwdField.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-text-fill:" + TITLE + ";"
                + "-fx-prompt-text-fill:#9a86a0; -fx-background-radius:8; -fx-border-radius:8;"
                + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-width:1; -fx-padding:5 9; -fx-font-size:12px;");
        pwdField.setTextFormatter(new TextFormatter<String>(ch -> {
            if (!ch.isContentChange()) return ch;
            String t = ch.getControlNewText();
            return t.matches("\\d{0,4}") ? ch : null;
        }));
        HBox pwdRow = new HBox(12, pwdTip, pwdField);
        pwdRow.setAlignment(Pos.CENTER_LEFT);
        pwdRow.setVisible(false);
        pwdRow.setManaged(false);

        group.selectedToggleProperty().addListener((o, a, b) -> {
            styleVisToggle(visPublic, visPublic.isSelected());
            styleVisToggle(visPassword, visPassword.isSelected());
            boolean pwdMode = visPassword.isSelected();
            pwdRow.setVisible(pwdMode);
            pwdRow.setManaged(pwdMode);
            Platform.runLater(() -> {
                Stage s = createStage;
                if (s != null && s.isShowing()) {
                    s.sizeToScene();
                    centerOnOwner(s, root.getScene() == null ? null : root.getScene().getWindow());
                }
            });
        });

        Label hint = new Label("");
        hint.setWrapText(true);
        hint.setMinWidth(0);
        hint.setMaxWidth(460);
        hint.setStyle("-fx-text-fill:#e07a8a; -fx-font-size:11px;");
        hint.setVisible(false);
        hint.setManaged(false);
        hint.textProperty().addListener((o, a, b) -> {
            boolean show = b != null && !b.isBlank();
            hint.setVisible(show);
            hint.setManaged(show);
        });

        HBox nameRow = new HBox(12, nameTip, titleField);
        nameRow.setAlignment(Pos.CENTER_LEFT);
        HBox typeRow = new HBox(10, typeTip, visPublic, visPassword);
        typeRow.setAlignment(Pos.CENTER_LEFT);

        VBox step1 = new VBox(12, nameRow, typeRow, pwdRow, hint);
        step1.setPadding(new Insets(15, 20, 15, 20));
        step1.setMinWidth(0);

        // ===================== 第二步：选实例 + 选存档 / 新建存档 =====================
        Label instTip = new Label("游戏实例");
        instTip.setMinWidth(64);
        instTip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");
        ComboBox<LocalVersions.LocalVersion> instBox = new ComboBox<>();
        instBox.getStyleClass().add("jwh-lobby-picker");
        instBox.setPrefHeight(34);
        instBox.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(instBox, Priority.ALWAYS);
        instBox.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-background-radius:9;"
                + "-fx-border-radius:9; -fx-border-color:" + INPUT_BORDER + "; -fx-border-width:1;"
                + "-fx-font-size:12px;");
        List<LocalVersions.LocalVersion> insts = app.localVersions.scanVisible();
        instBox.getItems().setAll(insts);
        LocalVersions.LocalVersion pickInst = null;
        for (LocalVersions.LocalVersion x : insts) {
            if (x.id().equals(app.config.selectedVersionId)) {
                pickInst = x;
                break;
            }
        }
        if (pickInst == null && !insts.isEmpty()) pickInst = insts.get(0);
        if (pickInst != null) instBox.getSelectionModel().select(pickInst);
        instBox.setConverter(new StringConverter<>() {
            @Override
            public String toString(LocalVersions.LocalVersion v) {
                return v == null ? "" : v.displayName();
            }

            @Override
            public LocalVersions.LocalVersion fromString(String s) {
                return null;
            }
        });
        HBox instRow = new HBox(12, instTip, instBox);
        instRow.setAlignment(Pos.CENTER_LEFT);

        Label saveTip = new Label("存档");
        saveTip.setMinWidth(64);
        saveTip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");
        ToggleGroup saveMode = new ToggleGroup();
        ToggleButton useExisting = new ToggleButton("已有存档");
        ToggleButton createNew = new ToggleButton("新建存档");
        useExisting.setToggleGroup(saveMode);
        createNew.setToggleGroup(saveMode);
        useExisting.setSelected(true);
        for (ToggleButton b : List.of(useExisting, createNew)) {
            b.setMinWidth(92);
            b.setPrefWidth(92);
            b.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-text-fill:" + DIM + ";"
                    + "-fx-font-size:12px; -fx-background-radius:8; -fx-border-radius:8;"
                    + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-width:1; -fx-padding:6 10; -fx-cursor:hand;");
        }
        Runnable paintSaveMode = () -> {
            styleVisToggle(useExisting, useExisting.isSelected());
            styleVisToggle(createNew, createNew.isSelected());
        };
        paintSaveMode.run();
        HBox saveModeRow = new HBox(10, saveTip, useExisting, createNew);
        saveModeRow.setAlignment(Pos.CENTER_LEFT);

        ComboBox<SaveFactory.SaveEntry> saveBox = new ComboBox<>();
        saveBox.getStyleClass().add("jwh-lobby-picker");
        saveBox.setPrefHeight(34);
        saveBox.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(saveBox, Priority.ALWAYS);
        saveBox.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-background-radius:9;"
                + "-fx-border-radius:9; -fx-border-color:" + INPUT_BORDER + "; -fx-border-width:1;"
                + "-fx-font-size:12px;");
        saveBox.setConverter(new StringConverter<>() {
            @Override
            public String toString(SaveFactory.SaveEntry e) {
                return e == null ? "" : e.displayName();
            }

            @Override
            public SaveFactory.SaveEntry fromString(String s) {
                return null;
            }
        });
        saveBox.setCellFactory(v -> new ListCell<>() {
            @Override
            protected void updateItem(SaveFactory.SaveEntry e, boolean empty) {
                super.updateItem(e, empty);
                setText(empty || e == null ? "" : e.displayName());
            }
        });
        Label existingTip = new Label("");
        existingTip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");
        VBox existingBox = new VBox(6, saveBox, existingTip);
        VBox.setMargin(existingBox, new Insets(0, 0, 0, 76));

        TextField newName = new TextField();
        newName.setPrefHeight(34);
        newName.setPromptText("新世界的名字");
        newName.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-text-fill:" + TITLE + ";"
                + "-fx-prompt-text-fill:#9a86a0; -fx-background-radius:8; -fx-border-radius:8;"
                + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-width:1; -fx-padding:5 9; -fx-font-size:12px;");
        TextField seedField = new TextField();
        seedField.setPrefHeight(34);
        seedField.setPromptText("留空 = 随机");
        seedField.setStyle(newName.getStyle());
        Label worldNameTip = new Label("名字");
        worldNameTip.setMinWidth(64);
        worldNameTip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");
        HBox newNameRow = new HBox(12, worldNameTip, newName);
        newNameRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(newName, Priority.ALWAYS);

        Label seedTip = new Label("种子");
        seedTip.setMinWidth(64);
        seedTip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");
        HBox seedRow = new HBox(12, seedTip, seedField);
        seedRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(seedField, Priority.ALWAYS);

        ToggleGroup gameMode = new ToggleGroup();
        ToggleButton survival = new ToggleButton("生存");
        ToggleButton creative = new ToggleButton("创造");
        ToggleButton adventure = new ToggleButton("冒险");
        ToggleButton spectator = new ToggleButton("旁观");
        survival.setToggleGroup(gameMode);
        creative.setToggleGroup(gameMode);
        adventure.setToggleGroup(gameMode);
        spectator.setToggleGroup(gameMode);
        survival.setSelected(true);
        survival.setUserData(0);
        creative.setUserData(1);
        adventure.setUserData(2);
        spectator.setUserData(3);
        for (ToggleButton b : List.of(survival, creative, adventure, spectator)) {
            b.setMinWidth(58);
            b.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-text-fill:" + DIM + ";"
                    + "-fx-font-size:12px; -fx-background-radius:8; -fx-border-radius:8;"
                    + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-width:1; -fx-padding:5 9; -fx-cursor:hand;");
        }
        ToggleButton cheats = new ToggleButton("允许作弊");
        cheats.setSelected(true);
        styleVisToggle(cheats, true);
        Runnable paintMode = () -> {
            styleVisToggle(survival, survival.isSelected());
            styleVisToggle(creative, creative.isSelected());
            styleVisToggle(adventure, adventure.isSelected());
            styleVisToggle(spectator, spectator.isSelected());
        };
        paintMode.run();
        gameMode.selectedToggleProperty().addListener((o, a, b) -> paintMode.run());
        Label modeTip = new Label("模式");
        modeTip.setMinWidth(64);
        modeTip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");
        HBox newOpts = new HBox(8, modeTip, survival, creative, adventure, spectator);
        newOpts.setAlignment(Pos.CENTER_LEFT);

        ComboBox<String> difficultyBox = new ComboBox<>();
        difficultyBox.getStyleClass().add("jwh-lobby-picker");
        difficultyBox.getItems().setAll("和平", "简单", "普通", "困难");
        difficultyBox.getSelectionModel().select(2);
        difficultyBox.setPrefWidth(96);
        difficultyBox.setMaxWidth(96);
        difficultyBox.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-background-radius:8;"
                + "-fx-border-radius:8; -fx-border-color:" + INPUT_BORDER + "; -fx-border-width:1;"
                + "-fx-font-size:12px;");
        ToggleButton bonusChest = new ToggleButton("奖励箱");
        styleVisToggle(bonusChest, false);
        cheats.selectedProperty().addListener((o, a, b) -> styleVisToggle(cheats, b));
        bonusChest.selectedProperty().addListener((o, a, b) -> styleVisToggle(bonusChest, b));
        Label diffLabel = new Label("难度");
        diffLabel.setMinWidth(64);
        diffLabel.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");
        HBox diffRow = new HBox(8, diffLabel, difficultyBox, bonusChest, cheats);
        diffRow.setAlignment(Pos.CENTER_LEFT);

        VBox newBox = new VBox(9, newNameRow, seedRow, newOpts, diffRow);
        VBox.setMargin(newBox, new Insets(0, 0, 0, 76));

        Label stepHint = new Label("");
        stepHint.setWrapText(true);
        stepHint.setMinWidth(0);
        stepHint.setStyle("-fx-text-fill:#e07a8a; -fx-font-size:11px;");
        stepHint.setVisible(false);
        stepHint.setManaged(false);
        stepHint.textProperty().addListener((o, a, b) -> {
            boolean show = b != null && !b.isBlank();
            stepHint.setVisible(show);
            stepHint.setManaged(show);
        });

        VBox step2 = new VBox(11, instRow, saveModeRow, existingBox, newBox, stepHint);
        step2.setPadding(new Insets(15, 20, 15, 20));
        step2.setMinWidth(0);
        step2.setVisible(false);
        step2.setManaged(false);

        StackPane bodyStack = new StackPane(step1, step2);
        bodyStack.setMinWidth(0);

        Region lineBottom = new Region();
        lineBottom.setMinHeight(1);
        lineBottom.setPrefHeight(1);
        lineBottom.setMaxWidth(Double.MAX_VALUE);
        lineBottom.setStyle("-fx-background-color:rgba(236,166,214,0.13);");

        Button cancelBtn = new Button("取消");
        styleGhostSm(cancelBtn);
        Button backBtn = new Button("上一步");
        styleGhostSm(backBtn);
        backBtn.setVisible(false);
        backBtn.setManaged(false);
        Button confirmBtn = new Button("下一步");
        stylePrimary(confirmBtn);
        confirmBtn.setMinWidth(122);
        Region btnSpacer = new Region();
        HBox.setHgrow(btnSpacer, Priority.ALWAYS);
        HBox footer = new HBox(10, btnSpacer, cancelBtn, backBtn, confirmBtn);
        footer.setAlignment(Pos.CENTER_RIGHT);
        footer.setPadding(new Insets(13, 20, 16, 20));

        VBox card = new VBox(header, lineTop, bodyStack, lineBottom, footer);
        card.setPrefWidth(500);
        card.setMinWidth(500);
        card.setMaxWidth(500);
        card.setStyle("-fx-background-color:" + PANEL_BG + "; -fx-background-radius:18;"
                + "-fx-border-radius:18; -fx-border-color:rgba(236,166,214,0.22); -fx-border-width:1;"
                + "-fx-effect:dropshadow(gaussian, rgba(0,0,0,0.55), 24, 0.25, 0, 8);");

        StackPane holder = new StackPane(card);
        holder.setPadding(new Insets(18));
        holder.setStyle("-fx-background-color:transparent;");

        Stage st = new Stage(StageStyle.TRANSPARENT);
        Scene scene = new Scene(holder);
        scene.setFill(javafx.scene.paint.Color.TRANSPARENT);
        Ui.applyStylesheet(scene);
        st.setScene(scene);
        st.setResizable(false);
        st.initModality(Modality.WINDOW_MODAL);
        javafx.stage.Window owner = root.getScene() == null ? null : root.getScene().getWindow();
        if (owner != null) st.initOwner(owner);
        st.setOnShown(e -> {
            centerOnOwner(st, owner);
            Platform.runLater(() -> {
                titleField.requestFocus();
                titleField.positionCaret(titleField.getText().length());
                titleField.deselect();
            });
        });
        scene.setOnKeyPressed(e -> {
            if (e.getCode() == javafx.scene.input.KeyCode.ESCAPE) st.close();
        });

        // 存档列表跟着实例走：换实例就重新扫该实例的 saves，并给出「有没有模板」的提示。
        Runnable[] refreshSaves = new Runnable[1];
        refreshSaves[0] = () -> {
            LocalVersions.LocalVersion iv = instBox.getValue();
            java.nio.file.Path dir = iv == null ? null : savesDirFor(iv.id());
            List<SaveFactory.SaveEntry> saves = SaveFactory.list(dir);
            saveBox.getItems().setAll(saves);
            if (!saves.isEmpty()) saveBox.getSelectionModel().selectFirst();
            existingTip.setText(saves.isEmpty()
                    ? "这个实例还没有存档。选「新建存档」会直接生成一个全新世界，不需要先手动进游戏。"
                    : "共 " + saves.size() + " 个存档，默认选最近玩过的那个。");
            existingTip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");
            if (newName.getText() == null || newName.getText().isBlank() || newName.getText().equals("新的世界")) {
                newName.setText(SaveFactory.suggestName(dir));
            }
            if (iv != null && saves.isEmpty() && !createNew.isSelected()) {
                // 无存档时默认切到「新建存档」：否则「已有存档」为空，用户还得自己发现灰掉的按钮。
                createNew.setSelected(true);
            }
            createNew.setDisable(false);
            setStepHint(stepHint, "");
        };
        instBox.valueProperty().addListener((o, a, b) -> refreshSaves[0].run());
        refreshSaves[0].run();

        boolean[] stepTwo = {false};
        Runnable[] switchStep = new Runnable[1];
        switchStep[0] = () -> {
            step1.setVisible(!stepTwo[0]);
            step1.setManaged(!stepTwo[0]);
            step2.setVisible(stepTwo[0]);
            step2.setManaged(stepTwo[0]);
            backBtn.setVisible(stepTwo[0]);
            backBtn.setManaged(stepTwo[0]);
            confirmBtn.setText(stepTwo[0] ? "创建并进入" : "下一步");
            confirmBtn.setDisable(false);
            st.sizeToScene();
            centerOnOwner(st, root.getScene() == null ? null : root.getScene().getWindow());
        };

        Runnable paintSaveBoxes = () -> {
            boolean useNew = createNew.isSelected();
            existingBox.setVisible(!useNew);
            existingBox.setManaged(!useNew);
            newBox.setVisible(useNew);
            newBox.setManaged(useNew);
            st.sizeToScene();
            centerOnOwner(st, root.getScene() == null ? null : root.getScene().getWindow());
        };
        saveMode.selectedToggleProperty().addListener((o, a, b) -> {
            paintSaveMode.run();
            paintSaveBoxes.run();
        });
        paintSaveBoxes.run();

        closeBtn.setOnAction(e -> st.close());
        cancelBtn.setOnAction(e -> st.close());
        backBtn.setOnAction(e -> {
            stepTwo[0] = false;
            stepHint.setText("");
            switchStep[0].run();
        });

        confirmBtn.setOnAction(e -> {
            // 第一步只校验房间本身，通过后切到第二步；真正建房在第二步点「创建并进入」。
            if (!stepTwo[0]) {
                InstanceState stt = instanceState();
                if (stt != InstanceState.OK) {
                    setCreateHint(hint, stt == InstanceState.NONE
                            ? "你还没有安装游戏版本，建了房也开不了世界。先在左侧「下载版本 / 加载器」装一个版本。"
                            : "当前选中的实例已经不存在了，建房要用它开局域网。先回主页左侧选一个已安装的版本，再回来创建房间。", true);
                    return;
                }
                boolean pwdMode = visPassword.isSelected();
                String pwd = pwdField.getText() == null ? "" : pwdField.getText().trim();
                if (pwdMode && !pwd.matches("\\d{4}")) {
                    setCreateHint(hint, "密码房需要设置 4 位数字入房密码。", true);
                    return;
                }
                setCreateHint(hint, "", false);
                stepTwo[0] = true;
                switchStep[0].run();
                Platform.runLater(() -> {
                    if (instBox.isVisible()) instBox.requestFocus();
                });
                return;
            }

            LocalVersions.LocalVersion iv = instBox.getValue();
            if (iv == null) {
                setStepHint(stepHint, "先选一个要用来开房的游戏实例。");
                return;
            }
            boolean pwdMode = visPassword.isSelected();
            String pwd = pwdField.getText() == null ? "" : pwdField.getText().trim();
            String title = titleField.getText() == null ? "" : titleField.getText().trim();
            if (title.isEmpty()) title = defTitle;
            String visibility = pwdMode ? "password" : "public";
            String roomTitle = title;

            java.nio.file.Path dir = savesDirFor(iv.id());
            String saveId;
            if (createNew.isSelected()) {
                // 有存档就拿最近的 level.dat 当结构模板；一个存档都没有时 SaveFactory 用内置空白模板，
                // 不再要求房主先手动进一次世界（否则「没有存档 → 进不了世界 → 没有模板」死循环）。
                java.nio.file.Path template = SaveFactory.newestTemplate(dir);
                String worldName = newName.getText() == null ? "" : newName.getText().trim();
                if (worldName.isEmpty()) worldName = SaveFactory.suggestName(dir);
                int gameType = gameMode.getSelectedToggle() != null
                        ? (Integer) gameMode.getSelectedToggle().getUserData() : 0;
                int difficulty = Math.max(0, Math.min(3, difficultyBox.getSelectionModel().getSelectedIndex()));
                boolean allowCheats = cheats.isSelected();
                boolean bonus = bonusChest.isSelected();
                long seed = SaveFactory.parseSeed(seedField.getText());
                String versionName = iv.mcBase() == null || iv.mcBase().isBlank() ? iv.id() : iv.mcBase();
                int dataVersion = new LocalVersions(app.config).dataVersion(versionName);
                try {
                    saveId = SaveFactory.create(dir, new SaveFactory.NewWorld(
                            worldName, seed, gameType, difficulty, allowCheats, bonus), template,
                            dataVersion, versionName);
                } catch (Exception ex) {
                    setStepHint(stepHint, "新建存档失败：" + ex.getMessage());
                    return;
                }
            } else {
                SaveFactory.SaveEntry se = saveBox.getValue();
                if (se == null) {
                    setStepHint(stepHint, "这个实例还没有存档：切到「新建存档」，或用游戏先创建一个。");
                    return;
                }
                saveId = se.id();
            }

            app.config.selectedVersionId = iv.id();
            try {
                com.jwh.launcher.config.ConfigManager.save(app.config);
            } catch (Exception ignored) {
            }
            MultiplayerView.hostSaveName = saveId;
            MultiplayerView.autoLaunchHost = true;
            MultiplayerView.hostVersionId = iv.id();

            setStepHint(stepHint, "正在创建房间…");
            confirmBtn.setDisable(true);
            backBtn.setDisable(true);
            cancelBtn.setDisable(true);
            closeBtn.setDisable(true);
            titleField.setDisable(true);
            visPublic.setDisable(true);
            visPassword.setDisable(true);
            pwdField.setDisable(true);
            instBox.setDisable(true);
            saveBox.setDisable(true);
            useExisting.setDisable(true);
            createNew.setDisable(true);

            startCreate(roomTitle, visibility, pwdMode ? pwd : "", () -> {
                st.close();
                app.showMultiplayerRoom();
            }, msg -> {
                confirmBtn.setDisable(false);
                backBtn.setDisable(false);
                cancelBtn.setDisable(false);
                closeBtn.setDisable(false);
                titleField.setDisable(false);
                visPublic.setDisable(false);
                visPassword.setDisable(false);
                pwdField.setDisable(false);
                instBox.setDisable(false);
                saveBox.setDisable(false);
                useExisting.setDisable(false);
                createNew.setDisable(false);
                MultiplayerView.autoLaunchHost = false;
                MultiplayerView.hostSaveName = "";
                setStepHint(stepHint, "创建失败：" + msg);
            });
        });

        st.setOnHidden(e -> {
            if (createStage == st) createStage = null;
        });
        createStage = st;
        st.show();
    }

    /** 弹窗底部提示：错误红字 / 进度灰字，空文本自动收起不占高度。 */
    private void setCreateHint(Label hint, String text, boolean error) {
        hint.setStyle("-fx-text-fill:" + (error ? "#e07a8a" : DIM) + "; -fx-font-size:11px;");
        hint.setText(text);
    }

    /** 第二步自己的提示行：错误/进度只写在弹窗里，不挤到第一步的提示上。 */
    private void setStepHint(Label stepHint, String text) {
        boolean show = text != null && !text.isBlank();
        stepHint.setText(show ? text : "");
        stepHint.setVisible(show);
        stepHint.setManaged(show);
    }

    /** 把弹窗摆到主窗口正中（按当前尺寸算，切房型后会重新调用）。 */
    private static void centerOnOwner(Stage st, javafx.stage.Window owner) {
        if (owner == null) return;
        st.setX(owner.getX() + (owner.getWidth() - st.getWidth()) / 2);
        st.setY(owner.getY() + (owner.getHeight() - st.getHeight()) / 2);
    }

    private void closeCreateDialog() {
        if (createStage != null) {
            Stage s = createStage;
            createStage = null;
            s.close();
        }
    }

    private void toggleCreatePanel() {
        showCreateRoomDialog();
    }

    private void showCreatePanel(boolean show) {
        if (show) {
            showCreateRoomDialog();
        } else {
            closeCreateDialog();
        }
    }

    // ------------------------------------------------------------------ 房间列表

    private void syncConfig() {
        try {
            RoomCodeService.configure(app.config.effectiveRoomServer(), app.config.effectiveRoomToken());
        } catch (Exception ignored) {
        }
    }

    private void loadRooms(boolean silent) {
        if (loading) {
            restoreRefreshBtn();
            return;
        }
        loading = true;
        if (!silent) {
            setState("正在获取房间列表…");
            if (countLabel != null) countLabel.setText("获取中…");
        }
        Ui.async2(() -> {
            if (!RoomCodeService.configured()) {
                throw new java.io.IOException("这台启动器没有配发号服务（设置 → 联机房间号），联机大厅暂时不可用。");
            }
            return RoomCodeService.rooms();
        }, list -> {
            loading = false;
            restoreRefreshBtn();
            renderRooms(list);
        }, err -> {
            loading = false;
            restoreRefreshBtn();
            renderRooms(List.of());
            setState("房间列表获取失败：" + err.getMessage());
        });
    }

    /** 刷新按钮回到常态：失败、空列表、连点被挡都一样复原，避免卡在「刷新中…」。 */
    private void restoreRefreshBtn() {
        if (refreshBtn == null) return;
        refreshBtn.setText("刷新");
        refreshBtn.setDisable(false);
    }

    /** 输入位数即时提示：6 位短号 / 16 位完整码，不足时说明还差几位。 */
    private void hintRoomLength(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return;
        String body = s.toUpperCase(java.util.Locale.ROOT).startsWith("U/") ? s.substring(2) : s;
        int len = body.replace("-", "").length();
        if (len == 6) {
            setState("已识别为 6 位房号：回车或点「进入」即可，密码房也免密码。");
        } else if (len > 6) {
            if (len < 16) {
                setState("完整房间码是 16 位（U/XXXX-XXXX-XXXX-XXXX），还差 " + (16 - len) + " 位。");
            } else if (len == 16) {
                setState("已识别为完整房间码：回车进入。");
            } else {
                setState("房间码最多 16 位，当前多输入了 " + (len - 16) + " 位。");
            }
        } else {
            setState("6 位房号还差 " + (6 - len) + " 位（也可以粘贴 16 位完整码）。");
        }
    }
    private void renderRooms(List<RoomCodeService.RoomInfo> rooms) {
        roomsGrid.getChildren().clear();

        // 等待中的房间一就绪就自动进去：房客点一次卡片就该等着，不该反复手点「刷新」。
        if (waitingShort != null && rooms != null) {
            for (RoomCodeService.RoomInfo r : rooms) {
                if (r.shortCode.equals(waitingShort) && r.ready()) {
                    waitingShort = null;
                    enterRoom(r);
                    return;
                }
            }
        }

        if (rooms == null || rooms.isEmpty()) {
            VBox empty = emptyState();
            GridPane.setHgrow(empty, Priority.ALWAYS);
            GridPane.setFillWidth(empty, true);
            roomsGrid.add(empty, 0, 0, 2, 1);
            if (countLabel != null) countLabel.setText("暂无房间");
            if (waitingShort != null) {
                waitingShort = null;
                setState("你正在等的房间已经从大厅消失，可能房主把房间关了。");
            } else {
                setState("");
            }
            return;
        }
        int ready = 0;
        for (int i = 0; i < rooms.size(); i++) {
            RoomCodeService.RoomInfo r = rooms.get(i);
            if (r.ready()) ready++;
            roomsGrid.add(roomCard(r), i % 2, i / 2);
        }
        if (countLabel != null) {
            countLabel.setText("共 " + rooms.size() + " 间 · " + ready + " 间可进");
        }
        if (waitingShort != null) {
            long sec = Math.max(0L, (System.currentTimeMillis() - waitingSince) / 1000L);
            if (sec > 90) {
                waitingShort = null;
                setState("等了 90 秒房主还没开局域网。让房主确认：游戏里已经进了存档，"
                        + "并且聊天栏出现了「本地游戏已在端口 xxxxx 上开启」。");
            } else {
                setState("你正在等的房间还没就绪（已等 " + sec + " 秒），"
                        + "房主开局域网后会自动进入，不用手点刷新。");
            }
            return;
        }
        setState("");
    }

    /** 空列表占位：收成一张能直接点「创建一间」的小卡片，不再铺半屏高的空面板。 */
    private VBox emptyState() {
        Label t = new Label("还没有人开房");
        t.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:14px; -fx-font-weight:bold;");
        Label s = new Label("自己开一间公开房，好友就会在这里看到；也可以把房号直接发给朋友。");
        s.setWrapText(true);
        s.setMinWidth(0);
        s.setMaxWidth(460);
        s.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11.5px;");
        Button b = new Button("＋ 创建一间");
        styleGhostSm(b);
        b.setOnAction(e -> showCreatePanel(true));
        VBox box = new VBox(9, t, s, b);
        box.setAlignment(Pos.CENTER);
        box.setPadding(new Insets(26, 20, 26, 20));
        box.setStyle("-fx-background-color:" + PANEL_BG + "; -fx-background-radius:14;"
                + "-fx-border-radius:14; -fx-border-color:" + PANEL_BORDER + ";");
        return box;
    }


    /** 点了一个还没就绪的房间：挂起等待，列表自动刷新到它可加入就直接进。 */
    private void beginWaiting(String shortCode, String label) {
        waitingShort = shortCode;
        waitingSince = System.currentTimeMillis();
        setState("「" + label + "」还没就绪（房主还没开局域网）。"
                + "已经开始自动等，房主一开好就直接进，不用再点刷新。");
    }
    /** 一间房一张卡：两列网格里各占一格，名称、房型、房主、状态与操作都收在卡内。 */
    private VBox roomCard(RoomCodeService.RoomInfo r) {
        boolean ready = r.ready();
        boolean own = isOwnRoom(r.shortCode);

        javafx.scene.shape.Circle dot = new javafx.scene.shape.Circle(4);
        dot.setFill(ready ? javafx.scene.paint.Color.web(GREEN) : javafx.scene.paint.Color.TRANSPARENT);
        if (!ready) {
            dot.setStroke(javafx.scene.paint.Color.web("#7a6a84"));
            dot.setStrokeWidth(1.2);
        }

        Label name = new Label(r.displayName());
        name.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:15px; -fx-font-weight:bold;");
        name.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        name.setMinWidth(0);
        name.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(name, Priority.ALWAYS);

        Label tag = new Label(r.locked() ? "密码房" : "公开房");
        tag.setMinWidth(Region.USE_PREF_SIZE);
        tag.setStyle("-fx-text-fill:" + (r.locked() ? PINK : GREEN) + "; -fx-font-size:10px;"
                + "-fx-font-weight:bold; -fx-background-radius:7; -fx-padding:2 8;"
                + "-fx-background-color:" + (r.locked()
                        ? "rgba(236,166,214,0.14)" : "rgba(126,203,138,0.14)") + ";");

        HBox topRow = new HBox(8, dot, name, tag);
        topRow.setAlignment(Pos.CENTER_LEFT);
        topRow.setMinWidth(0);

        Label host = new Label("房主 " + (r.player == null || r.player.isBlank() ? "未知玩家" : r.player));
        host.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11.5px;");
        host.setMaxWidth(Double.MAX_VALUE);

        String statusText;
        String statusColor;
        if (own) {
            statusText = "你在这个房间里";
            statusColor = PINK;
        } else if (ready) {
            statusText = "已就绪，可加入";
            statusColor = GREEN;
        } else {
            statusText = "房主正在准备";
            statusColor = DIM;
        }
        Label status = new Label(statusText);
        status.setStyle("-fx-text-fill:" + statusColor + "; -fx-font-size:11.5px;");

        String btnText = own ? "返回房间" : ready ? (r.locked() ? "输入密码" : "进入房间") : "未就绪";
        Button enter = new Button(btnText);
        enter.setMinWidth(88);
        enter.setPrefWidth(94);
        enter.setPrefHeight(30);
        enter.setDisable(!ready);
        styleRowButton(enter, own, ready);
        enter.setOnAction(e -> enterRoom(r));

        Region statusSpacer = new Region();
        HBox.setHgrow(statusSpacer, Priority.ALWAYS);
        HBox bottomRow = new HBox(8, status, statusSpacer, enter);
        bottomRow.setAlignment(Pos.CENTER_LEFT);

        VBox card = new VBox(7, topRow, host, bottomRow);
        card.setPadding(new Insets(12, 14, 12, 14));
        card.setMinWidth(0);
        card.setMaxWidth(Double.MAX_VALUE);
        card.setCursor(javafx.scene.Cursor.HAND);
        applyCardStyle(card, false);
        card.setOnMouseEntered(e -> applyCardStyle(card, true));
        card.setOnMouseExited(e -> applyCardStyle(card, false));
        card.setOnMouseClicked(e -> {
            if (reopenOwnRoom(r.shortCode)) return;
            if (r.ready()) {
                enterRoom(r);
            } else {
                beginWaiting(r.shortCode, r.displayName());
            }
        });
        GridPane.setHgrow(card, Priority.ALWAYS);
        GridPane.setFillWidth(card, true);
        return card;
    }

    private static void applyCardStyle(VBox card, boolean hover) {
        card.setStyle("-fx-background-color:" + (hover ? CARD_BG_HOVER : CARD_BG) + ";"
                + "-fx-background-radius:14; -fx-border-radius:14; -fx-border-width:1;"
                + "-fx-border-color:" + (hover ? CARD_BORDER_HOVER : CARD_BORDER) + ";");
    }

    /** 行尾按钮：自己的房间走粉色描边，可进的房间实心粉，未就绪灰底。 */
    private static void styleRowButton(Button b, boolean own, boolean ready) {
        String base;
        if (own) {
            base = "-fx-background-color:rgba(236,166,214,0.10); -fx-text-fill:" + PINK + ";"
                    + "-fx-font-size:12px; -fx-font-weight:bold; -fx-background-radius:9;"
                    + "-fx-border-color:rgba(236,166,214,0.45); -fx-border-radius:9; -fx-border-width:1;"
                    + "-fx-padding:6 12; -fx-cursor:hand;";
        } else if (ready) {
            base = "-fx-background-color:" + PINK + "; -fx-text-fill:#ffffff;"
                    + "-fx-font-size:12px; -fx-font-weight:bold; -fx-background-radius:9;"
                    + "-fx-border-width:0; -fx-padding:6 12; -fx-cursor:hand;";
        } else {
            base = "-fx-background-color:#43384B; -fx-text-fill:#9b889f;"
                    + "-fx-font-size:12px; -fx-font-weight:bold; -fx-background-radius:9;"
                    + "-fx-border-width:0; -fx-padding:6 12;";
        }
        b.setStyle(base);
        if (own || ready) {
            String hover = base.replace("-fx-background-color:" + PINK + ";",
                            "-fx-background-color:#f2b8de;")
                    .replace("-fx-background-color:rgba(236,166,214,0.10);",
                            "-fx-background-color:rgba(236,166,214,0.18);");
            b.setOnMouseEntered(e -> b.setStyle(hover));
            b.setOnMouseExited(e -> b.setStyle(base));
        }
    }

    /** 这个房号是不是自己正待着的房间（房主或房客）。 */
    private boolean isOwnRoom(String shortCode) {
        if (shortCode == null || shortCode.isEmpty()) return false;
        if (!shortCode.equals(MultiplayerView.activeShort)) return false;
        RelayService.State s = RelayService.state();
        return s != null && (s.isHost() || s.isGuest());
    }

    /** 大厅顶部「我的房间」条：只有真正在房里才占位，否则彻底收起。 */
    private void updateMyRoomBar() {
        if (myRoomBar == null) return;
        RelayService.State s;
        try {
            s = RelayService.state();
        } catch (Exception e) {
            s = null;
        }
        boolean inRoom = s != null && (s.isHost() || s.isGuest())
                && MultiplayerView.activeShort != null && !MultiplayerView.activeShort.isBlank();
        myRoomBar.setVisible(inRoom);
        myRoomBar.setManaged(inRoom);
        if (inRoom && myRoomLabel != null) {
            myRoomLabel.setText("你已经在房间 " + MultiplayerView.activeShort + " 里"
                    + (s.isHost() ? "（房主）" : "（房客）"));
        }
    }


    private void setState(String text) {
        if (stateLabel != null) stateLabel.setText(text == null ? "" : text);
    }

    // ------------------------------------------------------------------ 进入房间

    /** 搜索框：6 位房号（或完整码）直接进，密码房也不再校验密码。 */
    private void searchGo() {
        String raw = searchField.getText() == null ? "" : searchField.getText().trim();
        if (raw.isEmpty()) {
            setState("先输入房号：6 位数字，或房主给的完整房间码。");
            return;
        }
        String normalized = Terracotta.normalizeRoom(raw);
        boolean shortCode = RoomCodeService.isShortCode(raw);
        if (!shortCode && !Terracotta.isRoomComplete(normalized)) {
            setState("房间号格式不对：6 位数字，或 16 位完整码（U/XXXX-XXXX-XXXX-XXXX）。");
            return;
        }
        setState("正在查找房间 " + raw + "…");
        Ui.async2(() -> RoomCodeService.target(raw), t -> {
            if (t.port <= 0) {
                if (shortCode) {
                    beginWaiting(raw.trim(), "房间 " + raw.trim());
                } else {
                    setState("找到了房间，但房主的游戏还没进存档。房主进入世界后会自动开局域网，稍等几秒再试。");
                }
                return;
            }
            join(t, shortCode ? raw : "");
        }, err -> setState("查找失败：" + err.getMessage()));
    }

    /** 列表点击进入：公开房直接进，密码房先校验 4 位密码。 */
    private void enterRoom(RoomCodeService.RoomInfo r) {
        if (reopenOwnRoom(r.shortCode)) return;
        if (!r.ready()) {
            beginWaiting(r.shortCode, r.displayName());
            return;
        }
        if (!r.locked()) {
            setState("正在进入「" + r.displayName() + "」…");
            Ui.async2(() -> RoomCodeService.enter(r.shortCode, ""), t -> join(t, r.shortCode),
                    err -> setState("进入失败：" + err.getMessage()));
            return;
        }
        String pwd = promptPassword(r.displayName());
        if (pwd == null) return;
        setState("正在校验入房密码…");
        Ui.async2(() -> RoomCodeService.enter(r.shortCode, pwd), t -> join(t, r.shortCode),
                err -> setState("进入失败：" + err.getMessage()));
    }

    /** 密码房门禁：4 位数字输入框。取消返回 null。 */
    private String promptPassword(String label) {
        Label tip = new Label("「" + label + "」是一间密码房，请输入房主设置的 4 位入房密码。");
        tip.setWrapText(true);
        tip.setMaxWidth(460);
        tip.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:13px;");

        TextField f = new TextField();
        f.setPromptText("4 位数字");
        f.setPrefWidth(460);
        f.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-text-fill:" + TITLE + ";"
                + "-fx-prompt-text-fill:#9a86a0; -fx-background-radius:10;"
                + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-radius:10;"
                + "-fx-padding:9 11; -fx-font-size:14px;");
        f.setTextFormatter(new TextFormatter<String>(ch ->
                !ch.isContentChange() || ch.getControlNewText().matches("\\d{0,4}") ? ch : null));

        VBox body = new VBox(12, tip, f);
        body.setPadding(new Insets(4, 0, 0, 0));

        Boolean ok = new JwhDialog<Boolean>("输入入房密码", body, List.of(
                new JwhDialog.ButtonDef<>("进入房间", Boolean.TRUE, false),
                new JwhDialog.ButtonDef<>("取消", Boolean.FALSE, true))).showAndWait();
        if (!Boolean.TRUE.equals(ok)) return null;
        String v = f.getText() == null ? "" : f.getText().trim();
        if (!v.matches("\\d{4}")) {
            app.showToast("入房密码是 4 位数字。");
            return null;
        }
        return v;
    }

    /**
     * 大厅里点到的正是自己已经待着的房间（房主建的 / 房客已进的）：
     * 直接回房间页，不再重复 alloc / join，避免把自己的通道顶掉。
     */
    private boolean reopenOwnRoom(String shortCode) {
        if (!isOwnRoom(shortCode)) return false;
        app.showMultiplayerRoom();
        return true;
    }

    /** 通道建立后切到房间内页（房客视角，布局沿用现有房间页）。 */
    private void join(RoomCodeService.Target t, String shortCode) {
        if (reopenOwnRoom(shortCode)) return;
        MultiplayerView.activeShort = shortCode == null ? "" : shortCode;
        MultiplayerView.expectedCode = t.code;
        RelayService.join(t.code, t.port, MultiplayerView.activeShort);
        MultiplayerView.presence(app, t.code, false);
        app.showMultiplayerRoom();
    }

    // ------------------------------------------------------------------ 创建房间

    /** 离屏探针 / 兜底入口：按默认名直接开一间公开房，不经过弹窗。 */
    private void createRoom() {
        closeCreateDialog();
        InstanceState stt = instanceState();
        if (stt != InstanceState.OK) {
            setState(stt == InstanceState.NONE
                    ? "你还没有安装游戏版本，建了房也开不了世界。先在左侧「下载版本 / 加载器」装一个版本。"
                    : "当前选中的实例已经不存在了，建房要用它开局域网。先回主页左侧选一个已安装的版本。");
            return;
        }
        startCreate(defaultRoomTitle(), "public", "", () -> app.showMultiplayerRoom(), msg -> {
            setState("创建失败：" + msg);
            app.showToast("创建房间失败：" + msg);
        });
    }

    /** 建房主流程：拿号、挂心跳、开中继；成功 / 失败都交给调用方决定界面怎么收尾。 */
    private void startCreate(String roomTitle, String visibility, String pwd,
                             Runnable onOk, java.util.function.Consumer<String> onErr) {
        Ui.async2(() -> {
            if (!RoomCodeService.configured()) {
                throw new java.io.IOException("没有配发号服务（设置 → 联机房间号），建房需要先打开它。");
            }
            RoomCodeService.Ticket t = RoomCodeService.alloc(playerName(), visibility, pwd, roomTitle);
            MultiplayerView.activeShort = t.shortCode;
            MultiplayerView.expectedCode = t.code;
            // 号一拿到就开始心跳：服务端 90 秒没心跳就会把房间从大厅摘掉，
            // 加载大整合包时「建房 → 进世界 → 开局域网」这一段很容易超过 90 秒。
            RoomCodeService.startHeartbeat(t.shortCode);
            RelayService.host(t.code, t.shortCode);
            return t;
        }, t -> {
            MultiplayerView.presence(app, t.code, true);
            if (onOk != null) onOk.run();
        }, err -> {
            if (onErr != null) onErr.accept(err.getMessage());
        });
    }

    /**
     * 默认房间名：房主当前实例 saves 下最近改动过的存档文件夹名（也就是他接下来要进的存档），
     * 没有存档就退化成「玩家名 的房间」。建房前可以在输入框里改掉。
     */
    private String defaultRoomTitle() {
        try {
            java.nio.file.Path dir = savesDir();
            if (dir != null && java.nio.file.Files.isDirectory(dir)) {
                java.nio.file.Path best = null;
                long bestTime = Long.MIN_VALUE;
                try (java.util.stream.Stream<java.nio.file.Path> st = java.nio.file.Files.list(dir)) {
                    for (java.nio.file.Path p : (Iterable<java.nio.file.Path>) st::iterator) {
                        if (!java.nio.file.Files.isDirectory(p)) continue;
                        if (!java.nio.file.Files.isRegularFile(p.resolve("level.dat"))) continue;
                        long t = java.nio.file.Files.getLastModifiedTime(p).toMillis();
                        if (t > bestTime) {
                            bestTime = t;
                            best = p;
                        }
                    }
                }
                if (best != null) {
                    String n = best.getFileName().toString();
                    if (!n.isBlank()) return n;
                }
            }
        } catch (Exception ignored) {
            // 读不到存档目录就用兜底名，不影响建房
        }
        String n = playerName();
        return (n == null || n.isBlank() ? "我" : n) + "的房间";
    }

    /** 当前选中实例的存档目录：开了版本隔离用实例目录，否则用全局 .minecraft/saves。 */
    private java.nio.file.Path savesDir() {
        try {
            if (!app.config.versionIsolation) return app.config.minecraftPath().resolve("saves");
            String id = app.config.selectedVersionId;
            return savesDirFor(id);
        } catch (Exception e) {
            return null;
        }
    }

    /** 指定实例的存档目录（建房第二步换实例时按它扫描）。 */
    private java.nio.file.Path savesDirFor(String versionId) {
        try {
            if (versionId == null || versionId.isBlank()) return null;
            if (!app.config.versionIsolation) return app.config.minecraftPath().resolve("saves");
            return app.config.gameDirFor(versionId).resolve("saves");
        } catch (Exception e) {
            return null;
        }
    }

    private String playerName() {
        try {
            com.jwh.launcher.config.LauncherConfig.Account acc = app.auth.currentAccount(false);
            if (acc != null && acc.displayName != null && !acc.displayName.isBlank()) return acc.displayName;
        } catch (Exception ignored) {
        }
        return "JWH-Player";
    }

    // ------------------------------------------------------------------ 样式

    private static void styleVisToggle(ToggleButton b, boolean selected) {
        b.setStyle("-fx-background-color:" + (selected ? PINK : INPUT_BG) + ";"
                + "-fx-text-fill:" + (selected ? "#ffffff" : TITLE) + ";"
                + "-fx-font-size:12px; -fx-font-weight:bold; -fx-background-radius:10;"
                + "-fx-border-radius:10; -fx-border-width:1;"
                + "-fx-border-color:" + (selected ? PINK : INPUT_BORDER) + ";"
                + "-fx-padding:7 16; -fx-cursor:hand;");
    }

    private static void stylePrimary(Button b) {
        String base = "-fx-background-color:linear-gradient(to bottom, #eca6d6 0%, #d97ec2 100%);"
                + "-fx-text-fill:#ffffff; -fx-font-size:13px; -fx-font-weight:bold;"
                + "-fx-background-radius:12; -fx-border-width:0; -fx-padding:9 16; -fx-cursor:hand;";
        String hover = "-fx-background-color:linear-gradient(to bottom, #f2b8de 0%, #e38ccb 100%);"
                + "-fx-text-fill:#ffffff; -fx-font-size:13px; -fx-font-weight:bold;"
                + "-fx-background-radius:12; -fx-border-width:0; -fx-padding:9 16; -fx-cursor:hand;";
        b.setStyle(base);
        b.setOnMouseEntered(e -> b.setStyle(hover));
        b.setOnMouseExited(e -> b.setStyle(base));
    }

    /** 小号幽灵按钮：页头「刷新」、面板「取消」与空态「创建一间」共用。 */
    private static void styleGhostSm(Button b) {
        String base = "-fx-background-color:" + INPUT_BG + "; -fx-text-fill:" + TITLE + ";"
                + "-fx-font-size:12px; -fx-font-weight:bold; -fx-background-radius:10;"
                + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-radius:10;"
                + "-fx-padding:7 14; -fx-cursor:hand;";
        String hover = "-fx-background-color:#4a3a52; -fx-text-fill:" + TITLE + ";"
                + "-fx-font-size:12px; -fx-font-weight:bold; -fx-background-radius:10;"
                + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-radius:10;"
                + "-fx-padding:7 14; -fx-cursor:hand;";
        b.setStyle(base);
        b.setOnMouseEntered(e -> b.setStyle(hover));
        b.setOnMouseExited(e -> b.setStyle(base));
    }

    /** 小号主按钮：房号卡里的「进入」。 */
    private static void stylePrimarySm(Button b) {
        String base = "-fx-background-color:linear-gradient(to bottom, #eca6d6 0%, #d97ec2 100%);"
                + "-fx-text-fill:#ffffff; -fx-font-size:12.5px; -fx-font-weight:bold;"
                + "-fx-background-radius:10; -fx-border-width:0; -fx-padding:7 20; -fx-cursor:hand;";
        String hover = "-fx-background-color:linear-gradient(to bottom, #f2b8de 0%, #e38ccb 100%);"
                + "-fx-text-fill:#ffffff; -fx-font-size:12.5px; -fx-font-weight:bold;"
                + "-fx-background-radius:10; -fx-border-width:0; -fx-padding:7 20; -fx-cursor:hand;";
        b.setStyle(base);
        b.setOnMouseEntered(e -> b.setStyle(hover));
        b.setOnMouseExited(e -> b.setStyle(base));
    }

    private static void styleGhost(Button b) {
        String base = "-fx-background-color:" + INPUT_BG + "; -fx-text-fill:" + TITLE + ";"
                + "-fx-font-size:13px; -fx-font-weight:bold; -fx-background-radius:12;"
                + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-radius:12;"
                + "-fx-padding:9 16; -fx-cursor:hand;";
        String hover = "-fx-background-color:#4a3a52; -fx-text-fill:" + TITLE + ";"
                + "-fx-font-size:13px; -fx-font-weight:bold; -fx-background-radius:12;"
                + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-radius:12;"
                + "-fx-padding:9 16; -fx-cursor:hand;";
        b.setStyle(base);
        b.setOnMouseEntered(e -> b.setStyle(hover));
        b.setOnMouseExited(e -> b.setStyle(base));
    }
}
