package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import com.jwh.launcher.net.RelayService;
import com.jwh.launcher.net.RoomCodeService;
import com.jwh.launcher.net.Terracotta;

import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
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
import javafx.scene.layout.VBox;
import javafx.util.Duration;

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
    private GridPane grid;
    private Label stateLabel;
    private TextField searchField;
    private Timeline poller;

    // ---- 创建房间面板 ----
    private VBox createPanel;
    private ToggleButton visPublic;
    private ToggleButton visPassword;
    private TextField pwdField;
    /** 房间名称：大厅列表上给人看的那行字，默认取房主最近进的存档名，建房前可改。 */
    private TextField titleField;
    private Label createHint;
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
        root.setPadding(new Insets(16, 20, 16, 20));
        root.setFillWidth(true);
        root.setMinSize(0, 0);

        // ---- 标题行 ----
        Button backBtn = new Button("‹ 返回");
        backBtn.setStyle("-fx-background-color:transparent; -fx-text-fill:" + DIM
                + "; -fx-border-width:0; -fx-font-size:13px; -fx-cursor:hand; -fx-padding:2 4;");
        backBtn.setOnAction(e -> app.showHome());

        Label title = new Label("联机大厅");
        title.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:15px; -fx-font-weight:bold;");

        Region titleSpacer = new Region();
        HBox.setHgrow(titleSpacer, Priority.ALWAYS);

        refreshBtn = new Button("刷新");
        styleGhost(refreshBtn);
        refreshBtn.setOnAction(e -> {
            refreshBtn.setText("刷新中…");
            refreshBtn.setDisable(true);
            loadRooms(false);
        });

        Button createBtn = new Button("＋ 创建房间");
        stylePrimary(createBtn);
        createBtn.setOnAction(e -> toggleCreatePanel());

        HBox titleRow = new HBox(12, backBtn, title, titleSpacer, refreshBtn, createBtn);
        titleRow.setAlignment(Pos.CENTER_LEFT);

        // ---- 搜索行 ----
        searchField = new TextField();
        searchField.setPromptText("输入 6 位房间号或完整码，回车进入（房主把房号给你，即视为免密直进）");
        searchField.setPrefHeight(40);
        HBox.setHgrow(searchField, Priority.ALWAYS);
        searchField.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-text-fill:" + TITLE + ";"
                + "-fx-prompt-text-fill:#9a86a0; -fx-background-radius:12;"
                + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-radius:12;"
                + "-fx-padding:9 12; -fx-font-size:13px;");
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
        stylePrimary(searchBtn);
        searchBtn.setOnAction(e -> searchGo());

        HBox searchRow = new HBox(10, searchField, searchBtn);
        searchRow.setAlignment(Pos.CENTER_LEFT);

        // ---- 状态行 ----
        stateLabel = new Label("");
        stateLabel.setWrapText(true);
        stateLabel.setMinWidth(0);
        stateLabel.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");

        // ---- 无实例提示（默认隐藏，只有真没有可启动实例时才占一行）----
        noVerHint = new Label(HINT_NONE);
        noVerHint.setWrapText(true);
        noVerHint.setMinWidth(0);
        noVerHint.setVisible(false);
        noVerHint.setManaged(false);
        noVerHint.setStyle("-fx-text-fill:#e0b46a; -fx-font-size:11px;");

        // ---- 创建面板（默认收起） ----
        createPanel = buildCreatePanel();
        createPanel.setVisible(false);
        createPanel.setManaged(false);

        // ---- 房间网格 ----
        grid = new GridPane();
        grid.setHgap(14);
        grid.setVgap(14);
        grid.setAlignment(Pos.TOP_LEFT);
        for (int i = 0; i < 2; i++) {
            ColumnConstraints cc = new ColumnConstraints();
            cc.setPercentWidth(50);
            cc.setHgrow(Priority.ALWAYS);
            cc.setFillWidth(true);
            grid.getColumnConstraints().add(cc);
        }

        ScrollPane scroll = new ScrollPane(grid);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        scroll.setStyle("-fx-background:transparent; -fx-background-color:transparent;");
        scroll.getStyleClass().add("jwh-lobby-scroll");
        VBox.setVgrow(scroll, Priority.ALWAYS);

        root.getChildren().addAll(titleRow, createPanel, searchRow, noVerHint, stateLabel, scroll);
    }

    /** 顶部内联创建面板：房间类型（公开 / 密码）+ 4 位密码 + 创建。 */
    private VBox buildCreatePanel() {
        Label head = new Label("创建房间");
        head.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:14px; -fx-font-weight:bold;");

        Label desc = new Label("公开房会出现在联机大厅，所有人点卡片就能进；密码房也在大厅显示，"
                + "点卡片加入要输 4 位入房密码——把房号直接发给朋友，对方在搜索框输入就能免密进来。");
        desc.setWrapText(true);
        desc.setMinWidth(0);
        desc.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");

        ToggleGroup g = new ToggleGroup();
        visPublic = new ToggleButton("公开房");
        visPassword = new ToggleButton("密码房");
        visPublic.setToggleGroup(g);
        visPassword.setToggleGroup(g);
        visPublic.setSelected(true);
        styleVisToggle(visPublic, true);
        styleVisToggle(visPassword, false);
        g.selectedToggleProperty().addListener((o, a, b) -> {
            boolean pwdMode = b == visPassword;
            if (b == null) {
                visPublic.setSelected(true);
                return;
            }
            styleVisToggle(visPublic, visPublic.isSelected());
            styleVisToggle(visPassword, visPassword.isSelected());
            pwdField.setVisible(pwdMode);
            pwdField.setManaged(pwdMode);
            if (pwdMode) Platform.runLater(pwdField::requestFocus);
        });

        pwdField = new TextField();
        pwdField.setPromptText("4 位数字密码");
        pwdField.setPrefWidth(140);
        pwdField.setMaxWidth(140);
        pwdField.setVisible(false);
        pwdField.setManaged(false);
        pwdField.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-text-fill:" + TITLE + ";"
                + "-fx-prompt-text-fill:#9a86a0; -fx-background-radius:10;"
                + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-radius:10;"
                + "-fx-padding:8 10; -fx-font-size:13px;");
        pwdField.setTextFormatter(new TextFormatter<String>(ch -> {
            if (!ch.isContentChange()) return ch;
            return ch.getControlNewText().matches("\\d{0,4}") ? ch : null;
        }));

        createHint = new Label();
        createHint.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");

        Label nameTip = new Label("房间名称");
        nameTip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");

        titleField = new TextField();
        titleField.setPromptText("默认用你进的存档名");
        titleField.setPrefWidth(300);
        titleField.setMaxWidth(300);
        titleField.setStyle("-fx-background-color:" + INPUT_BG + "; -fx-text-fill:" + TITLE + ";"
                + "-fx-prompt-text-fill:#9a86a0; -fx-background-radius:10;"
                + "-fx-border-color:" + INPUT_BORDER + "; -fx-border-radius:10;"
                + "-fx-padding:8 10; -fx-font-size:13px;");
        titleField.setTextFormatter(new TextFormatter<String>(ch ->
                !ch.isContentChange() || ch.getControlNewText().length() <= 24 ? ch : null));

        Label nameHint = new Label("大厅只显示这个名字，房间号要进房后才看得到");
        nameHint.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");

        HBox nameRow = new HBox(10, nameTip, titleField, nameHint);
        nameRow.setAlignment(Pos.CENTER_LEFT);

        Button confirm = new Button("创建并进入");
        stylePrimary(confirm);
        confirm.setOnAction(e -> createRoom());

        Button cancel = new Button("取消");
        styleGhost(cancel);
        cancel.setOnAction(e -> showCreatePanel(false));

        Region sp = new Region();
        HBox.setHgrow(sp, Priority.ALWAYS);

        HBox types = new HBox(10, visPublic, visPassword, pwdField, sp, cancel, confirm);
        types.setAlignment(Pos.CENTER_LEFT);

        VBox panel = new VBox(10, head, desc, nameRow, types, createHint);
        panel.setPadding(new Insets(16));
        panel.setStyle("-fx-background-color:" + CARD_BG + "; -fx-background-radius:16;"
                + "-fx-border-radius:16; -fx-border-color:" + CARD_BORDER + ";");
        return panel;
    }

    private void toggleCreatePanel() {
        showCreatePanel(!createPanel.isVisible());
    }

    private void showCreatePanel(boolean show) {
        createPanel.setVisible(show);
        createPanel.setManaged(show);
        if (show) {
            createHint.setText("");
            syncConfig();
            if (titleField.getText() == null || titleField.getText().isBlank()) {
                titleField.setText(defaultRoomTitle());
            }
            Platform.runLater(pwdField::requestFocus);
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
        if (!silent) setState("正在获取房间列表…");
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
        grid.getChildren().clear();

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
            VBox empty = new VBox(8);
            empty.setAlignment(Pos.CENTER);
            empty.setPadding(new Insets(48, 20, 48, 20));
            empty.setStyle("-fx-background-color:" + PANEL_BG + "; -fx-background-radius:16;"
                    + "-fx-border-radius:16; -fx-border-color:" + PANEL_BORDER + ";");
            Label t = new Label("大厅里还没有房间");
            t.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:15px; -fx-font-weight:bold;");
            Label s = new Label("点右上角「＋ 创建房间」，开一间公开房或密码房，好友就会在这里看到。");
            s.setWrapText(true);
            s.setMinWidth(0);
            s.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");
            empty.getChildren().addAll(t, s);
            grid.add(empty, 0, 0, 2, 1);
            if (waitingShort != null) {
                waitingShort = null;
                setState("你正在等的房间已经从大厅消失，可能房主把房间关了。");
            } else {
                setState("共 0 个房间");
            }
            return;
        }
        int ready = 0;
        for (int i = 0; i < rooms.size(); i++) {
            RoomCodeService.RoomInfo r = rooms.get(i);
            if (r.ready()) ready++;
            grid.add(roomCard(r), i % 2, i / 2);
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
        setState("共 " + rooms.size() + " 个房间，其中 " + ready + " 个已就绪可加入");
    }

    /** 点了一个还没就绪的房间：挂起等待，列表自动刷新到它可加入就直接进。 */
    private void beginWaiting(String shortCode, String label) {
        waitingShort = shortCode;
        waitingSince = System.currentTimeMillis();
        setState("「" + label + "」还没就绪（房主还没开局域网）。"
                + "已经开始自动等，房主一开好就直接进，不用再点刷新。");
    }

    private VBox roomCard(RoomCodeService.RoomInfo r) {
        // 卡片上只写房间名称（房主起的 / 默认的存档名），房号留到进房之后才显示。
        Label name = new Label(r.displayName());
        name.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:18px; -fx-font-weight:bold;");
        name.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        name.setMinWidth(0);
        name.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(name, Priority.ALWAYS);

        Label tag = new Label(r.locked() ? "密码房" : "公开房");
        tag.setMinWidth(Region.USE_PREF_SIZE);
        tag.setStyle("-fx-text-fill:" + (r.locked() ? PINK : GREEN) + "; -fx-font-size:11px;"
                + "-fx-font-weight:bold; -fx-background-radius:8; -fx-padding:3 9;"
                + "-fx-background-color:" + (r.locked()
                        ? "rgba(236,166,214,0.14)" : "rgba(126,203,138,0.14)") + ";");

        HBox topRow = new HBox(10, name, tag);
        topRow.setAlignment(Pos.CENTER_LEFT);

        Label host = new Label("房主：" + (r.player == null || r.player.isBlank() ? "未知玩家" : r.player));
        host.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");

        String statusText = r.ready() ? "已就绪，可加入" : "房主正在准备房间";
        Label status = new Label((r.ready() ? "● " : "○ ") + statusText);
        status.setStyle("-fx-text-fill:" + (r.ready() ? GREEN : DIM) + "; -fx-font-size:11px;");

        Button enter = new Button(r.locked() ? "输入密码进入" : "进入房间");
        enter.setStyle("-fx-background-color:" + (r.ready() ? PINK : "#4A3A52") + ";"
                + "-fx-text-fill:#ffffff; -fx-font-size:12px; -fx-font-weight:bold;"
                + "-fx-background-radius:10; -fx-border-width:0; -fx-padding:7 14; -fx-cursor:hand;");
        enter.setDisable(!r.ready());
        enter.setOnAction(e -> enterRoom(r));

        Region sp2 = new Region();
        HBox.setHgrow(sp2, Priority.ALWAYS);
        HBox bottomRow = new HBox(10, status, sp2, enter);
        bottomRow.setAlignment(Pos.CENTER_LEFT);

        VBox card = new VBox(9, topRow, host, bottomRow);
        card.setPadding(new Insets(15, 16, 15, 16));
        card.setMaxWidth(Double.MAX_VALUE);
        card.setMinWidth(0);
        card.setCursor(javafx.scene.Cursor.HAND);
        applyCardStyle(card, false, r.locked());
        card.setOnMouseEntered(e -> applyCardStyle(card, true, r.locked()));
        card.setOnMouseExited(e -> applyCardStyle(card, false, r.locked()));
        card.setOnMouseClicked(e -> {
            if (reopenOwnRoom(r.shortCode)) return;
            if (r.ready()) {
                enterRoom(r);
            } else {
                beginWaiting(r.shortCode, r.displayName());
            }
        });
        return card;
    }

    private static void applyCardStyle(VBox card, boolean hover, boolean locked) {
        card.setStyle("-fx-background-color:" + (hover ? CARD_BG_HOVER : CARD_BG) + ";"
                + "-fx-background-radius:16; -fx-border-radius:16;"
                + "-fx-border-color:" + (hover ? CARD_BORDER_HOVER : CARD_BORDER) + ";"
                + "-fx-border-width:1;");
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
        if (shortCode == null || shortCode.isEmpty()) return false;
        if (!shortCode.equals(MultiplayerView.activeShort)) return false;
        RelayService.State s = RelayService.state();
        if (!s.isHost() && !s.isGuest()) return false;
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

    private void createRoom() {
        // 没有可启动实例时房间开不了世界（房主只能一直「未就绪」，房客会白等 90 秒），
        // 所以这里拦在建房之前，并把下一步说清楚。
        InstanceState st = instanceState();
        if (st != InstanceState.OK) {
            createHint.setStyle("-fx-text-fill:#e07a8a; -fx-font-size:11px;");
            createHint.setText(st == InstanceState.NONE
                    ? "你还没有安装游戏版本，建了房也开不了世界。先在左侧「下载版本 / 加载器」装一个版本。"
                    : "当前选中的实例已经不存在了，建房要用它开局域网。先回主页左侧选一个已安装的版本，再回来创建房间。");
            return;
        }
        boolean pwdMode = visPassword.isSelected();
        String pwd = pwdField.getText() == null ? "" : pwdField.getText().trim();
        if (pwdMode && !pwd.matches("\\d{4}")) {
            createHint.setText("密码房需要设置 4 位数字入房密码。");
            createHint.setStyle("-fx-text-fill:#e07a8a; -fx-font-size:11px;");
            return;
        }
        createHint.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");
        createHint.setText("正在创建房间…");
        visPublic.setDisable(true);
        visPassword.setDisable(true);
        pwdField.setDisable(true);
        titleField.setDisable(true);

        String visibility = pwdMode ? "password" : "public";
        String title = titleField.getText() == null ? "" : titleField.getText().trim();
        if (title.isEmpty()) title = defaultRoomTitle();
        String roomTitle = title;
        Ui.async2(() -> {
            if (!RoomCodeService.configured()) {
                throw new java.io.IOException("没有配发号服务（设置 → 联机房间号），建房需要先打开它。");
            }
            RoomCodeService.Ticket t = RoomCodeService.alloc(playerName(), visibility, pwdMode ? pwd : "", roomTitle);
            MultiplayerView.activeShort = t.shortCode;
            MultiplayerView.expectedCode = t.code;
            // 号一拿到就开始心跳：服务端 90 秒没心跳就会把房间从大厅摘掉，
            // 加载大整合包时「建房 → 进世界 → 开局域网」这一段很容易超过 90 秒。
            RoomCodeService.startHeartbeat(t.shortCode);
            RelayService.host(t.code, t.shortCode);
            return t;
        }, t -> {
            MultiplayerView.presence(app, t.code, true);
            visPublic.setDisable(false);
            visPassword.setDisable(false);
            pwdField.setDisable(false);
            titleField.setDisable(false);
            showCreatePanel(false);
            app.showMultiplayerRoom();
        }, err -> {
            visPublic.setDisable(false);
            visPassword.setDisable(false);
            pwdField.setDisable(false);
            titleField.setDisable(false);
            createHint.setStyle("-fx-text-fill:#e07a8a; -fx-font-size:11px;");
            createHint.setText("创建失败：" + err.getMessage());
            app.showToast("创建房间失败：" + err.getMessage());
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
            if (id == null || id.isBlank()) return null;
            return app.config.gameDirFor(id).resolve("saves");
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
