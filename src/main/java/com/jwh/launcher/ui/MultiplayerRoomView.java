package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import com.jwh.launcher.net.RelayService;
import com.jwh.launcher.net.RoomCodeService;
import com.jwh.launcher.download.RoomEnvEnricher;
import com.jwh.launcher.net.RoomEnvClient;
import com.jwh.launcher.net.RoomEnvServer;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.RowConstraints;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 多人游戏「房间内页」：主界面内置页面（占满中间内容区，不再是悬浮弹窗）。
 *
 * <p>起始的创建 / 加入房间两栏仍由 {@link MultiplayerView} 弹窗承载；房主进入 host 态后，
 * 弹窗关闭、由 {@link LauncherApp#showMultiplayerRoom()} 切到本页。版面对照设计稿：
 * 左右两个深色圆角面板——左面板房号 / 完整码 / 并排按钮 / 日志，右面板人数 / 玩家网格 / 底部开始游戏。</p>
 *
 * <p>右栏名单来自房间服务的 {@code /api/members}：房主和每名房客进房时各上报一次，之后每 15 秒
 * 续一次，服务端 45 秒收不到就摘掉。所以这里显示的是「启动器里真的待在这个房间的人」，
 * 不是游戏世界里的在线玩家——没走启动器、只在游戏里直连进来的人不会出现在这张网格里。</p>
 */
public class MultiplayerRoomView {

    private final LauncherApp app;
    private final HomeView home;

    // ---- 配色（对照多人房间稿面取色） ----
    private static final String PANEL_BG = "#1F1529";
    private static final String PANEL_BORDER = "rgba(232,158,203,0.12)";
    private static final String CARD_BG = "#2A2134";
    private static final String CARD_BORDER = "rgba(232,158,203,0.14)";
    private static final String SELF_BORDER = "rgba(232,158,203,0.55)";
    private static final String DIM = "#a893b0";
    private static final String TITLE = "#f2eef4";

    private Label roomShortLabel;
    private Label roomFullLabel;
    private Text countNumText;
    private GridPane playerGrid;
    private VBox logBox;
    private Button roomStartBtn;
    private Button roomLeaveBtn;
    private Button roomBottomStartBtn;
    private Button permBtn;
    private Button confirmKickBtn;
    private Button cancelKickBtn;
    private HBox kickBar;
    private VBox bottomSlot;
    /** 房客侧环境提示行：一句话状态 + 「下载同款环境」。 */
    private HBox envRow;
    private Label envHint;
    private Button envInstallBtn;
    /** 房里的环境清单（来自房间后台）。 */
    private com.jwh.launcher.util.RoomEnv envHost;
    /** 房主本地共享地址（只在上传清单失败时兜底用），一般空。 */
    private String envHostBase = "";
    private boolean envProbing;
    private boolean envPrompted;
    private String envKey = "";
    /** 房主侧：上次上传清单对应的「房间 + 实例 + Mod 指纹」，变了才重传。 */
    private String envPushedKey = "";
    private long envPushCooldownUntil = 0L;
    private boolean kickArmed = false;
    private final Set<String> selectedKick = new HashSet<>();
    /** 房主是否已经真正进入世界（拿到局域网端口）；房客的「进入游戏」按它变亮。 */
    private volatile boolean hostStarted = false;
    /** 房主给房客分配的启动器权限：clientId -> {"enter":bool,"env":bool}。 */
    private org.json.JSONObject hostPerms = new org.json.JSONObject();
    private long lastEnvMetaAt = 0L;
    private boolean envMetaLoading = false;
    private boolean hostAutoLaunched = false;
    private String permRoom = "";
    /** 头像缓存当前对应的房间码：换房时清空，避免把上一间房的人脸贴到新人身上。 */
    private String headRoom = "";
    private VBox root;

    /** 最近一次拉到的在线名单（房主在前）与最近进出记录。 */
    private final List<RoomCodeService.Member> roster = new ArrayList<>();
    private final List<String> events = new ArrayList<>();
    private String statusLine = "";
    private long lastPollAt = 0L;
    private boolean polling = false;
    private javafx.animation.Timeline poller;

    public MultiplayerRoomView(LauncherApp app, HomeView home) {
        this.app = app;
        this.home = home;
        build();
        RelayService.setListener(s -> Platform.runLater(() -> refresh(s)));
        // 被房主移出：下一次上报就会被服务端挡回，这里立刻断开联机并回大厅。
        RoomCodeService.setKickedListener(() -> Platform.runLater(() -> {
            RelayService.idle();
            roster.clear();
            events.clear();
            app.setStatus("你已被房主移出房间。");
            app.showToast("你已被房主移出房间");
            app.showMultiplayerLobby();
        }));
        // 名单每 4 秒刷一次；页面不在前台（root 已从场景里摘下）时自动跳过，不空跑网络。
        poller = new javafx.animation.Timeline(
                new javafx.animation.KeyFrame(javafx.util.Duration.seconds(4), e -> pollRoster(false)));
        poller.setCycleCount(javafx.animation.Animation.INDEFINITE);
        poller.play();
        refresh(RelayService.state());
    }

    public Node root() {
        return root;
    }

    public void refresh() {
        lastPollAt = 0L;
        refresh(RelayService.state());
    }

    // ------------------------------------------------------------------ 装配

    private void build() {
        // ===================== 左面板 =====================
        roomShortLabel = new Label("房间号：------");
        roomShortLabel.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:24px; -fx-font-weight:bold;");

        roomFullLabel = new Label("U/---- ---- ---- ----");
        roomFullLabel.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");
        Button copyBtn = copyIconButton();
        copyBtn.setOnAction(e -> copyOut(currentFullCode(), "完整房间码"));
        HBox fullRow = new HBox(10, roomFullLabel, copyBtn);
        fullRow.setAlignment(Pos.CENTER_LEFT);

        roomStartBtn = new Button("开始游戏");
        stylePrimary(roomStartBtn);
        roomLeaveBtn = new Button("断开联机");
        styleGhost(roomLeaveBtn);
        roomStartBtn.setMaxWidth(Double.MAX_VALUE);
        roomLeaveBtn.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(roomStartBtn, Priority.ALWAYS);
        HBox.setHgrow(roomLeaveBtn, Priority.ALWAYS);
        HBox leftBtns = new HBox(12, roomStartBtn, roomLeaveBtn);
        leftBtns.setAlignment(Pos.CENTER_LEFT);

        logBox = new VBox(6);
        logBox.setAlignment(Pos.TOP_LEFT);

        // 房客侧：房主环境提示 + 一键安装。只在连上房主后出现，与日志同在左下面板。
        envHint = new Label();
        envHint.setWrapText(true);
        envHint.setMinWidth(0);
        envHint.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");
        HBox.setHgrow(envHint, Priority.ALWAYS);
        envInstallBtn = new Button("下载同款环境");
        envInstallBtn.setStyle("-fx-background-color:linear-gradient(to bottom, #eca6d6 0%, #d97ec2 100%);"
                + " -fx-text-fill:#ffffff; -fx-font-size:11px; -fx-font-weight:bold;"
                + " -fx-background-radius:10; -fx-border-width:0; -fx-padding:6 12; -fx-cursor:hand;");
        envInstallBtn.setOnAction(e -> {
            if (envHost == null) return;
            RoomEnvDialog.install(app, home, envHost, envHostBase);
        });
        envRow = new HBox(10, envHint, envInstallBtn);
        envRow.setAlignment(Pos.CENTER_LEFT);
        envRow.setVisible(false);
        envRow.setManaged(false);

        // 上层面板：房号 / 完整码 / 操作按钮（高度固定，不随日志或联机状态伸缩）
        VBox topPanel = new VBox(20, roomShortLabel, fullRow, leftBtns);
        topPanel.setAlignment(Pos.TOP_LEFT);
        topPanel.setPadding(new Insets(22));
        panelStyle(topPanel);
        topPanel.setPrefHeight(168);
        topPanel.setMinHeight(168);
        topPanel.setMaxHeight(168);

        // 下层面板：独立的「联机信息」日志窗口，占满左列剩余高度，外框尺寸固定。
        VBox logPanel = new VBox(12, envRow, logBox);
        logPanel.setPadding(new Insets(16));
        panelStyle(logPanel);
        logPanel.setMinHeight(0);
        logPanel.setMaxHeight(Double.MAX_VALUE);
        VBox.setVgrow(logPanel, Priority.ALWAYS);

        VBox leftCol = new VBox(20, topPanel, logPanel);
        leftCol.setAlignment(Pos.TOP_LEFT);
        leftCol.setMinHeight(0);
        leftCol.setMaxHeight(Double.MAX_VALUE);

        // ===================== 右面板 =====================
        Text countText = new Text("当前房间 ");
        countText.setFill(Color.web(TITLE));
        countText.setStyle("-fx-font-size:16px; -fx-font-weight:bold;");
        countNumText = new Text("1 人");
        countNumText.setFill(Color.web(DIM));
        countNumText.setStyle("-fx-font-size:16px; -fx-font-weight:bold;");
        TextFlow countLabel = new TextFlow(countText, countNumText);

        playerGrid = new GridPane();
        playerGrid.setHgap(16);
        playerGrid.setVgap(16);
        playerGrid.setAlignment(Pos.TOP_LEFT);
        for (int i = 0; i < 4; i++) {
            ColumnConstraints cc = new ColumnConstraints();
            cc.setPercentWidth(25);
            cc.setHgrow(Priority.ALWAYS);
            playerGrid.getColumnConstraints().add(cc);
        }
        VBox.setVgrow(playerGrid, Priority.ALWAYS);

        // 底部操作区：普通模式单钮「踢出成员」；预选模式切为「确认踢出 / 取消」双钮。
        roomBottomStartBtn = new Button("踢出成员");
        stylePrimary(roomBottomStartBtn);
        roomBottomStartBtn.setMaxWidth(Double.MAX_VALUE);
        roomBottomStartBtn.setOnAction(e -> {
            RelayService.State cur = RelayService.state();
            if (cur != null && cur.isGuest()) {
                app.showMultiplayerLobby();
            } else {
                enterKickMode();
            }
        });

        permBtn = new Button("权限分配");
        styleGhost(permBtn);
        permBtn.setMaxWidth(Double.MAX_VALUE);
        permBtn.setOnAction(e -> showPermissionDialog());

        confirmKickBtn = new Button("确认踢出");
        stylePrimary(confirmKickBtn);
        confirmKickBtn.setMaxWidth(Double.MAX_VALUE);
        confirmKickBtn.setDisable(true);
        HBox.setHgrow(confirmKickBtn, Priority.ALWAYS);
        cancelKickBtn = new Button("取消");
        styleGhost(cancelKickBtn);
        cancelKickBtn.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(cancelKickBtn, Priority.ALWAYS);
        cancelKickBtn.setOnAction(e -> exitKickMode());
        kickBar = new HBox(12, confirmKickBtn, cancelKickBtn);
        kickBar.setAlignment(Pos.CENTER_LEFT);

        bottomSlot = new VBox();
        refreshBottomBar();

        VBox rightPanel = new VBox(20, countLabel, playerGrid, bottomSlot);
        rightPanel.setAlignment(Pos.TOP_LEFT);
        rightPanel.setPadding(new Insets(22));
        panelStyle(rightPanel);
        rightPanel.setMinHeight(0);
        rightPanel.setMaxHeight(Double.MAX_VALUE);

        // ===================== 整体：左右两列按 40/60 锁定比例，面板外框不随内容伸缩 =====================
        GridPane body = new GridPane();
        body.setHgap(20);
        ColumnConstraints colL = new ColumnConstraints();
        colL.setPercentWidth(40);
        colL.setHgrow(Priority.ALWAYS);
        ColumnConstraints colR = new ColumnConstraints();
        colR.setPercentWidth(60);
        colR.setHgrow(Priority.ALWAYS);
        body.getColumnConstraints().addAll(colL, colR);
        RowConstraints row = new RowConstraints();
        row.setVgrow(Priority.ALWAYS);
        row.setFillHeight(true);
        body.getRowConstraints().add(row);
        body.add(leftCol, 0, 0);
        body.add(rightPanel, 1, 0);
        VBox.setVgrow(body, Priority.ALWAYS);

        Button backBtn = new Button("‹ 返回");
        backBtn.setStyle("-fx-background-color:transparent; -fx-text-fill:" + DIM
                + "; -fx-border-width:0; -fx-font-size:13px; -fx-cursor:hand; -fx-padding:2 4;");
        backBtn.setOnAction(e -> app.showMultiplayerLobby());
        Label pageTitle = new Label("联机大厅");
        pageTitle.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:15px; -fx-font-weight:bold;");
        HBox titleRow = new HBox(12, backBtn, pageTitle);
        titleRow.setAlignment(Pos.CENTER_LEFT);

        root = new VBox(16, titleRow, body);
        root.setPadding(new Insets(16, 20, 16, 20));
        root.setFillWidth(true);
        root.setMinSize(0, 0);

        // 操作绑定：房主开本地世界，房客直连房主。版式与内容完全一致，只有按钮语义按角色切换。
        roomStartBtn.setOnAction(e -> {
            RelayService.State cur = RelayService.state();
            if (cur != null && cur.isGuest()) {
                // 房客只有通道真正连上房主的存档世界之后才能「一键进屋」：
                // 这时才拿到 10.144.144.1:<房主端口>，启动参数里会带 --quickPlayMultiplayer，
                // 游戏从标题界面直接进房主的存档。没连上就启动等于普通开局 → 落在标题界面，
                // 用户还得自己点「多人游戏」，正是要消掉的体验。
                if (!cur.ready() || cur.url.isBlank()) {
                    app.showToast("还在连房主的世界（" + guestStageText(cur) + "），连上后点这里会直接进存档。");
                    return;
                }
                // 进游戏前先确认环境：版本 / 加载器 / Mod 与房主不一致会直接崩，
                // 这是最后一个能在崩之前拦下来的点。
                if (envProbing) {
                    app.showToast("正在确认房主的游戏环境，稍等一下…");
                    return;
                }
                if (envHost != null && RoomEnvDialog.needsInstall(app, envHost)) {
                    // 房客点了亮起的「进入游戏」：不再弹确认，直接按房主环境安装，装完自动进房。
                    final String addr = cur.url;
                    RoomEnvDialog.install(app, home, envHost, envHostBase, () -> {
                        RelayService.State now = RelayService.state();
                        if (now != null && now.isGuest() && now.ready() && !now.url.isBlank()) {
                            app.showHome();
                            home.launchToServer(now.url);
                        }
                    });
                    return;
                }
                // 环境已经对得上：确保 config 指向那份对得上的实例，否则启动的还是玩家原来选的那个
                RoomEnvDialog.alignSelection(app, home, envHost);
                app.showHome();
                home.launchToServer(cur.url);
                return;
            }
            // 房主已建房时选过存档：直接进那个世界；老流程（没选存档）仍按普通启动。
            RoomEnvServer.refreshEnvironment(app.config, app.config.selectedVersionId);
            app.showHome();
            String save = MultiplayerView.hostSaveName;
            if (save != null && !save.isBlank()) {
                home.launchToLocalWorld(save);
            } else {
                home.launchToServer(null);
            }
        });
        confirmKickBtn.setOnAction(e -> confirmKick());
        roomLeaveBtn.setOnAction(e -> {
            RelayService.State cur = RelayService.state();
            if (cur != null && cur.isGuest()) {
                RelayService.idle();
                app.showMultiplayerLobby();
            } else {
                MultiplayerView.stopHost();
                app.showHome();
            }
        });
    }

    private static void panelStyle(VBox panel) {
        panel.setStyle("-fx-background-color:" + PANEL_BG + "; -fx-background-radius:18;"
                + " -fx-border-radius:18; -fx-border-color:" + PANEL_BORDER + ";");
    }

    // ------------------------------------------------------------------ 刷新

    private void refresh(RelayService.State s) {
        if (roomShortLabel == null || s == null) return;
        boolean guest = s.isGuest();
        String shortNo = MultiplayerView.activeShort.isEmpty() ? "------" : MultiplayerView.activeShort;
        roomShortLabel.setText("房间号：" + shortNo);
        String full = s.room.isEmpty() ? MultiplayerView.expectedCode : s.room;
        roomFullLabel.setText(full.isEmpty() ? "U/---- ---- ---- ----" : full);

        // 同一套版式按角色切换按钮语义：房主开本地世界 / 房客直连房主。
        roomStartBtn.setText(guest ? "启动游戏" : "开始游戏");
        roomLeaveBtn.setText(guest ? "退出房间" : "断开联机");
        roomBottomStartBtn.setText(guest ? "返回大厅" : "踢出成员");
        // 房主晚开局域网时补登记端口，大厅列表才能把「等待」变成「可加入」。
        if (!guest && RelayService.hostPort() > 0) {
            RoomCodeService.updatePort(RelayService.hostPort());
        }
        // 换了一个房间就清掉上一轮的「房主已进世界 / 权限表 / 自动启动」状态，
        // 否则新房客会看到上一房留下的绿灯和权限。
        if (!guest && !s.room.equals(permRoom)) {
            permRoom = s.room;
            hostStarted = false;
            hostPerms = new org.json.JSONObject();
            envPushedKey = "";
            hostAutoLaunched = false;
        }

        // 房主真正进了世界（agent 已开局域网）才把 hostStarted 置真并重推环境：
        // 房客端的「进入游戏」就是等这一位变真才亮。
        if (!guest && "host-ready".equals(s.kind) && !hostStarted) {
            hostStarted = true;
            envPushedKey = "";
        }

        statusLine = statusText(s);
        renderLog();
        renderRoster();
        refreshBottomBar();
        pollRoster(false);
        syncRoomEnv(s);
        updateGuestGate(s);

        // 建房时选了存档：房间一成型就自动拉起游戏，房主不用再手点「开始游戏」。
        if (!guest && MultiplayerView.autoLaunchHost && !hostAutoLaunched) {
            hostAutoLaunched = true;
            MultiplayerView.autoLaunchHost = false;
            final String save = MultiplayerView.hostSaveName;
            if (save != null && !save.isBlank()) {
                app.setStatus("正在创建房间…");
                Platform.runLater(() -> {
                    RelayService.State cur = RelayService.state();
                    if (cur != null && cur.isHost()) {
                        RoomEnvServer.refreshEnvironment(app.config, app.config.selectedVersionId);
                        home.launchToLocalWorld(save);
                    }
                });
            }
        }
    }

    // ------------------------------------------------------------------ 房间环境（版本 / 加载器 / Mod）

    /**
     * 房主：把「版本 + 加载器 + Mod 名单」传到房间后台（建房/换实例/增删 Mod 后自动重传），
     * 同时保留本地共享做兜底；房客：进房读后台清单，不一致就摆出「下载同款环境」并自动弹一次确认。
     */
    private void syncRoomEnv(RelayService.State s) {
        if (s.isHost()) {
            RoomEnvServer.ensure(app.config, app.config.selectedVersionId);
            pushHostEnv(s);
            return;
        }
        if (!s.isGuest() || s.room == null || s.room.isBlank()) {
            envRow.setVisible(false);
            envRow.setManaged(false);
            return;
        }
        envRow.setVisible(true);
        envRow.setManaged(true);
        String key = s.room;
        if (!key.equals(envKey)) {
            envKey = key;
            envHost = null;
            envPrompted = false;
            envProbing = true;
            updateEnvRow();
            String code = s.room;
            Ui.async2(() -> RoomCodeService.envOf(code), env -> {
                envProbing = false;
                envHost = env;
                applyHostPerms(env == null ? null : env.permissions);
                // 本地已经有一份对得上的实例（自己装的 / 上次装好的）：直接切过去，别再让玩家下载一遍
                RoomEnvDialog.alignSelection(app, home, envHost);
                renderRoster();
                updateEnvRow();
                updateGuestGate(RelayService.state());
            }, err -> {
                // 清单读不到（服务端抖了）：留一句可见的说明，别让房客进游戏才发现崩
                envProbing = false;
                envHost = null;
                updateEnvRow();
            });
        }
        updateEnvRow();
    }

    /** 房主把当前实例的内容清单传到房间后台；实例或 Mod 变了才重传，失败 30 秒内不重试。 */
    private void pushHostEnv(RelayService.State s) {
        if (s.room == null || s.room.isBlank()) return;
        String ver = app.config.selectedVersionId;
        if (ver == null || ver.isBlank()) return;
        String key = s.room + "|" + ver + "|" + modsStamp(app.config.gameDirFor(ver).resolve("mods"))
                + "|" + hostStarted + "|" + hostPerms;
        if (key.equals(envPushedKey) || System.currentTimeMillis() < envPushCooldownUntil) return;
        envPushedKey = key;
        String code = s.room;
        Ui.async2(() -> {
            // 先补「这是源里的哪个项目、哪一版、从哪儿下」，房客才能按清单直下
            com.jwh.launcher.util.RoomEnv e = RoomEnvEnricher.enrich(app.config,
                    com.jwh.launcher.util.RoomEnv.of(app.config, ver), null);
            e.hostStarted = hostStarted;
            e.permissions = hostPerms;
            RoomCodeService.putEnv(code, e, "");
            return e;
        }, e -> {
        }, err -> {
            // 上传失败：允许稍后再试，但不至于每秒都撞一次
            envPushedKey = "";
            envPushCooldownUntil = System.currentTimeMillis() + 30_000L;
        });
    }

    /**
     * mods 目录指纹（文件数 + 目录时间 + 各文件大小/时间异或和）：增删 Mod、换实例、
     * 原地覆盖同名 jar 都会让它变化（只看文件数会漏掉最后一种，房主换了 Mod 清单不重传）。
     */
    private static String modsStamp(java.nio.file.Path dir) {
        try {
            if (!java.nio.file.Files.isDirectory(dir)) return "0:0:0";
            long n = 0;
            long mix = 0;
            try (var st = java.nio.file.Files.list(dir)) {
                for (java.nio.file.Path p : st.toList()) {
                    if (!java.nio.file.Files.isRegularFile(p)) continue;
                    n++;
                    long size = 0;
                    long mt = 0;
                    try {
                        size = java.nio.file.Files.size(p);
                        mt = java.nio.file.Files.getLastModifiedTime(p).toMillis();
                    } catch (Exception ignored) {
                    }
                    mix ^= (size * 31L + mt) + n;
                }
            }
            return n + ":" + java.nio.file.Files.getLastModifiedTime(dir).toMillis() + ":" + mix;
        } catch (Exception e) {
            return "0:0:0";
        }
    }

    private void updateEnvRow() {
        if (envRow == null || envHint == null) return;
        if (!envRow.isVisible()) return;
        if (envProbing) {
            envHint.setText("正在获取房间环境清单…");
            envHint.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");
            envInstallBtn.setVisible(false);
            envInstallBtn.setManaged(false);
            return;
        }
        boolean need = envHost != null && RoomEnvDialog.needsInstall(app, envHost);
        com.jwh.launcher.util.RoomEnv.Diff d = envHost == null
                ? null : envHost.diff(RoomEnvDialog.mineEnv(app, envHost));
        boolean extraOnly = d != null && !d.same() && !d.blocking();
        envHint.setText(RoomEnvDialog.hintOf(app, envHost));
        envHint.setStyle("-fx-text-fill:" + (need ? "#eca6d6" : (extraOnly ? "#e8c07a" : "#7ecb8a"))
                + "; -fx-font-size:11px;");
        envInstallBtn.setText(need ? "下载同款环境" : "对齐环境");
        envInstallBtn.setVisible(need || extraOnly);
        envInstallBtn.setManaged(need || extraOnly);
        // 身份只管「能不能用指令」，不再限制房客进入或下载同款环境。
        envInstallBtn.setDisable(false);
    }

    /** 房客周期性补拉房主环境清单：hostStarted 与权限表都在里面，房主改完这里才看得见。 */
    private void refreshGuestEnvMeta() {
        RelayService.State s = RelayService.state();
        if (s == null || !s.isGuest() || s.room == null || s.room.isBlank()) return;
        long now = System.currentTimeMillis();
        if (envMetaLoading || now - lastEnvMetaAt < 5000L) return;
        lastEnvMetaAt = now;
        envMetaLoading = true;
        String code = s.room;
        Ui.async2(() -> RoomCodeService.envOf(code), env -> {
            envMetaLoading = false;
            if (env == null) return;
            // 只更新元数据：清单内容仍以首次拉到的为准，避免每 5 秒重建整个列表。
            if (envHost == null) envHost = env;
            else {
                envHost.hostStarted = env.hostStarted;
                envHost.permissions = env.permissions;
            }
            // 房主改完身份（游客 → 管理员）后权限表跟着清单一起下来：以前只更新了 envHost，
            // 卡片读的仍是本地那份空表，于是房客那边头像下方永远写着「游客」。
            applyHostPerms(envHost.permissions);
            renderRoster();
            updateEnvRow();
            updateGuestGate(RelayService.state());
        }, err -> envMetaLoading = false);
    }

    /** 采用房里带来的权限表（房客侧）；房主侧只用自己的本地表，不能被自己回传的旧表覆盖。 */
    private void applyHostPerms(org.json.JSONObject perms) {
        if (perms == null) return;
        RelayService.State s = RelayService.state();
        if (s != null && s.isHost()) return;
        hostPerms = perms;
    }

    /** 房客「启动游戏」的亮/灰：只看房主有没有进世界；环境不一致时按钮可点，点了先装同款环境。 */
    private void updateGuestGate(RelayService.State s) {
        if (roomStartBtn == null || s == null || !s.isGuest()) return;
        boolean needInstall = envHost != null && RoomEnvDialog.needsInstall(app, envHost);
        boolean started = envHost == null ? !envProbing : envHost.hostStarted;
        // 以前把 needInstall 也算进 blocked：按钮文案写着「安装同款环境」却是灰的，房客点不动，
        // 只能去下面log行的「下载同款环境」——正是玩家反馈的死结。装环境是点击后的动作，不是禁用的理由。
        roomStartBtn.setDisable(!started);
        roomStartBtn.setText(!started ? "等待房主进入"
                : (needInstall ? "安装同款环境" : "启动游戏"));
        if (envInstallBtn != null) {
            envInstallBtn.setDisable(false);
        }
    }

    /**
     * 房主给房客分配身份。
     *
     * <p>房客进房默认是「游客」：能正常进世界、能装同款环境，但不能使用游戏内指令。
     * 房主改成「管理员」后，启动器会把这个名字写进 agent 的角色表，由游戏内服务端执行 op，
     * 管理员就能正常用指令。身份变更不会阻断房客进入，也不影响环境下载。</p>
     */
    private void showPermissionDialog() {
        List<RoomCodeService.Member> guests = new ArrayList<>();
        for (RoomCodeService.Member m : roster) {
            if (!m.host) guests.add(m);
        }
        VBox body = new VBox(10);
        Label tip = new Label("新进房的房客默认是游客，不能用指令；改成管理员后可以在游戏内使用指令。");
        tip.setWrapText(true);
        tip.setMaxWidth(400);
        tip.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");
        body.getChildren().add(tip);
        if (guests.isEmpty()) {
            Label empty = new Label("房间里还没有房客。等有人进来后再分配。");
            empty.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:12px;");
            body.getChildren().add(empty);
        }
        java.util.LinkedHashMap<String, ToggleButton> rows = new java.util.LinkedHashMap<>();
        for (RoomCodeService.Member m : guests) {
            String name = m.player == null || m.player.isBlank() ? "玩家" : m.player;
            Label who = new Label(name);
            who.setMinWidth(110);
            who.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:12px; -fx-font-weight:bold;");
            ToggleGroup role = new ToggleGroup();
            ToggleButton guestBtn = new ToggleButton("游客");
            ToggleButton adminBtn = new ToggleButton("管理员");
            for (ToggleButton b : new ToggleButton[]{guestBtn, adminBtn}) {
                b.setToggleGroup(role);
                b.setMinWidth(64);
                b.getStyleClass().add("jwh-role-toggle");
            }
            boolean admin = isAdminRole(m.id);
            guestBtn.setSelected(!admin);
            adminBtn.setSelected(admin);
            Label state = new Label(admin ? "管理员：可用指令" : "游客：不可用指令");
            state.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");
            role.selectedToggleProperty().addListener((o, ov, nv) -> {
                    if (nv == null) return;
                    boolean isAdmin = nv == adminBtn;
                    state.setText(isAdmin ? "管理员：可用指令" : "游客：不可用指令");
                });
            HBox row = new HBox(8, who, guestBtn, adminBtn, state);
            row.setAlignment(Pos.CENTER_LEFT);
            body.getChildren().add(row);
            rows.put(m.id, adminBtn);
        }
        JwhDialog<String> d = new JwhDialog<>("房间权限", body, List.of(
                new JwhDialog.ButtonDef<>("取消", "cancel", true),
                new JwhDialog.ButtonDef<>("保存", "save", false)));
        if (!"save".equals(d.showAndWait())) return;
        for (java.util.Map.Entry<String, ToggleButton> e : rows.entrySet()) {
            org.json.JSONObject p = new org.json.JSONObject();
            p.put("role", e.getValue().isSelected() ? com.jwh.launcher.util.RoomEnv.ROLE_ADMIN
                    : com.jwh.launcher.util.RoomEnv.ROLE_GUEST);
            hostPerms.put(e.getKey(), p);
        }
        envPushedKey = "";
        syncRoleFile();
        // 房主自己这边的卡片也要立刻变（以前要等下一轮名单刷新才显示「管理员」）
        renderRoster();
        RelayService.State s = RelayService.state();
        if (s != null && s.isHost()) pushHostEnv(s);
        app.setStatus("身份已保存，游客不能用指令，管理员进游戏后会自动获得指令权限。");
    }

    /** 从房主本地权限表读取身份；未登记默认游客。 */
    private boolean isAdminRole(String clientId) {
        if (clientId == null || hostPerms == null) return false;
        org.json.JSONObject p = hostPerms.optJSONObject(clientId);
        return p != null && com.jwh.launcher.util.RoomEnv.ROLE_ADMIN.equals(p.optString("role", ""));
    }

    private String roleOfMember(String clientId) {
        return isAdminRole(clientId) ? com.jwh.launcher.util.RoomEnv.ROLE_ADMIN
                : com.jwh.launcher.util.RoomEnv.ROLE_GUEST;
    }

    /** 把房间名单和身份写成 agent 能读的角色表：admin=名字 / guest=名字。 */
    private void syncRoleFile() {
        if (RelayService.state() == null || !RelayService.state().isHost()) return;
        java.util.LinkedHashMap<String, String> roles = new java.util.LinkedHashMap<>();
        for (RoomCodeService.Member m : roster) {
            if (m.host || m.player == null || m.player.isBlank()) continue;
            roles.put(m.player, roleOfMember(m.id));
        }
        com.jwh.launcher.util.AutoLanInject.writeRoles(roles);
    }

    // ------------------------------------------------------------------ 在线名单

    /** 拉一次房间名单。{@code force=true} 时忽略 2.5 秒的节流（踢完人立刻刷新用）。 */
    private void pollRoster(boolean force) {
        // 只在本页真正挂在场景里时轮询：切到别的页面后 root 会被摘下，自动停手。
        if (root == null || root.getScene() == null) return;
        if (polling) return;
        long now = System.currentTimeMillis();
        if (!force && now - lastPollAt < 2500L) return;
        RelayService.State s = RelayService.state();
        if (s == null || s.room == null || s.room.isEmpty()) return;
        final String code = s.room;
        lastPollAt = now;
        polling = true;
        // 顺带把本机当前皮肤传上去：房里其他人据此显示同一张脸（换肤后也会重传）。
        publishOwnSkin(code);
        Ui.async2(() -> RoomCodeService.members(code), r -> {
            polling = false;
            roster.clear();
            roster.addAll(r.members);
            events.clear();
            events.addAll(r.events.size() > 6 ? r.events.subList(0, 6) : r.events);
            renderLog();
            renderRoster();
            // 房客：房主进世界 / 改权限后会重传环境清单，这里每 5 秒补拉一次，按钮才能及时变亮。
            RelayService.State st = RelayService.state();
            if (st != null && st.isGuest()) refreshGuestEnvMeta();
            else if (st != null && st.isHost()) syncRoleFile();
        }, err -> {
            // 拉不到（发号服务关了 / 网络抖动）：保留上一次的名单，右栏不要突然清空
            polling = false;
        });
    }

    private void renderRoster() {
        if (playerGrid == null) return;
        // 换到别的房间：上一间房的头像缓存与上传指纹都要作废，别拿旧图贴新人。
        String code = currentFullCode();
        if (!code.equals(headRoom)) {
            headRoom = code;
            otherHeads.clear();
            otherHeadAt.clear();
            otherHeadLoading.clear();
            RoomCodeService.resetSkinCache();
        }
        playerGrid.getChildren().clear();
        String myId = RoomCodeService.clientId();
        boolean selfInRoster = false;
        for (RoomCodeService.Member m : roster) {
            if (myId.equals(m.id)) {
                selfInRoster = true;
                break;
            }
        }
        int shown = roster.size() + (selfInRoster ? 0 : 1);
        countNumText.setText(shown + " 人");

        int cell = 0;
        for (RoomCodeService.Member m : roster) {
            boolean isSelf = myId.equals(m.id);
            playerGrid.add(buildCard(m, isSelf), cell % 4, cell / 4);
            cell++;
        }
        // 自己还没出现在名单里（刚进房 / 名单请求失败 / 服务端还是老版本）：
        // 至少把本机这张卡补上，右栏不会空着只剩一个「0 人」。
        if (!selfInRoster) {
            playerGrid.add(buildSelfCard(), cell % 4, cell / 4);
        }
    }

    private void renderLog() {
        if (logBox == null) return;
        logBox.getChildren().clear();
        RelayService.State s = RelayService.state();
        if (statusLine != null && !statusLine.isEmpty()) {
            Label line = new Label(statusLine);
            line.setWrapText(true);
            line.setMinWidth(0);
            line.setStyle("-fx-text-fill:" + logColor(s) + "; -fx-font-size:12px;");
            logBox.getChildren().add(line);
        }
        if (events.isEmpty()) return;
        Label sep = new Label("房间动态");
        sep.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px; -fx-padding:8 0 0 0;");
        logBox.getChildren().add(sep);
        for (String e : events) {
            Label line = new Label(e);
            line.setWrapText(true);
            line.setMinWidth(0);
            line.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");
            logBox.getChildren().add(line);
        }
    }

    /** 账号类型 → 卡片上的小字。 */
    static String typeText(String kind) {
        String k = kind == null ? "" : kind.trim().toUpperCase(java.util.Locale.ROOT);
        switch (k) {
            case "MICROSOFT":
                return "正版用户";
            case "LITTLESKIN":
                return "LittleSkin";
            case "OFFLINE":
                return "离线玩家";
            default:
                return k.isEmpty() ? "玩家" : kind;
        }
    }

    private String currentFullCode() {
        RelayService.State s = RelayService.state();
        String full = s == null ? null : s.room;
        if (full == null || full.isEmpty()) full = MultiplayerView.expectedCode;
        return full == null ? "" : full;
    }

    private static String statusText(RelayService.State s) {
        String kind = s.kind == null ? "" : s.kind;
        switch (kind) {
            case "host-starting":
                return s.detail.isEmpty() ? "正在建立联机通道…" : s.detail;
            case "host-waiting-port":
                return "【还差最后一步】" + (s.detail.isEmpty()
                        ? "现在启动游戏 → 进存档 → 按 Esc →「对局域网开放」。" : s.detail);
            case "host-ready":
                return "房间已就绪！朋友报这个房间号就能进你的世界。";
            case "guest-starting":
                return s.detail.isEmpty() ? "正在建立联机通道（大约 5–15 秒）…" : s.detail;
            case "guest-connecting":
                return s.detail.isEmpty() ? "正在连接房主…" : s.detail;
            case "guest-ready":
                return "已连上房主的游戏，点「启动游戏」直接进入房主的存档世界（不用再点多人游戏）。";
            case "error":
                return "联机中断：" + (s.error.isEmpty() ? "未知错误。" : s.error);
            default:
                return s.detail == null ? "" : s.detail;
        }
    }

    /** 房客还没连上时的进度说明，给「启动游戏」的拦截提示用。 */
    private static String guestStageText(RelayService.State s) {
        String kind = s == null || s.kind == null ? "" : s.kind;
        switch (kind) {
            case "guest-starting":
                return "正在建立联机通道";
            case "guest-connecting":
                return "通道已通，正在等房主那边响应";
            case "error":
                return s.error.isEmpty() ? "联机已中断" : s.error;
            default:
                return "还没开始连接房主";
        }
    }

    private static String logColor(RelayService.State s) {
        if (s == null) return DIM;
        if ("error".equals(s.kind)) return "#e07a8a";
        if ("host-ready".equals(s.kind)) return "#7ecb8a";
        return DIM;
    }

    /** 名单里的一名成员：头像 + 昵称 + 类型；房主带皇冠与高亮描边；预选模式下非房主卡右下角出现勾选框。 */
    private StackPane buildCard(RoomCodeService.Member m, boolean isSelf) {
        String name = m.player == null || m.player.isBlank() ? "玩家" : m.player;
        // 自己那张卡的头像不取服务端回传的旧链接，直接按本机账号现算：
        // 皮肤库里换过的皮肤写在 skins/<uuid>.png，换完回房间就是新脸。
        return buildCard(m.id, name, typeText(m.kind), m.avatar, m.host, isSelf,
                isSelf ? selfAccount() : null);
    }

    /** 本机自己：头像与账号类型直接取当前登录账号。 */
    private StackPane buildSelfCard() {
        RelayService.State s = RelayService.state();
        boolean host = s == null || !s.isGuest();
        String name = ownName();
        String type = "离线玩家";
        com.jwh.launcher.config.LauncherConfig.Account acc = selfAccount();
        if (acc != null) {
            boolean microsoft = acc.type == com.jwh.launcher.config.LauncherConfig.Account.Type.MICROSOFT;
            boolean little = acc.type == com.jwh.launcher.config.LauncherConfig.Account.Type.LITTLESKIN;
            type = microsoft ? "正版用户" : (little ? "LittleSkin" : "离线玩家");
        }
        return buildCard(RoomCodeService.clientId(), name, type, "", host, true, acc);
    }

    /** 当前选中的本机账号；拿不到就返回 null（卡片退回默认头像）。 */
    private com.jwh.launcher.config.LauncherConfig.Account selfAccount() {
        try {
            return app.auth.currentAccount(false);
        } catch (Exception ignored) {
            return null;
        }
    }

    private StackPane buildCard(String memberKey, String name, String type, String avatarUrl,
                                boolean isHost, boolean isSelf) {
        return buildCard(memberKey, name, type, avatarUrl, isHost, isSelf, null);
    }

    /**
     * @param localAcc 非空表示这张卡是本机自己：头像走 {@link LauncherApp#renderAvatar}
     *                 的本地皮肤裁脸链路（与顶栏、主页账号卡、皮肤库账号卡同一套），
     *                 皮肤库里换完皮肤，进房 / 名单刷新时头像立刻跟着变。
     */
    private StackPane buildCard(String memberKey, String name, String type, String avatarUrl,
                                boolean isHost, boolean isSelf,
                                com.jwh.launcher.config.LauncherConfig.Account localAcc) {
        ImageView avatar = new ImageView();
        avatar.setFitWidth(56);
        avatar.setFitHeight(56);
        avatar.setSmooth(false);
        Image fallback = steveHead();
        if (localAcc != null) {
            // 本机：本地皮肤裁脸（皮肤库换肤后立即生效），没皮肤才落默认头。
            try {
                app.renderAvatar(localAcc, avatar, 56, fallback);
            } catch (Exception ignored) {
            }
        }
        if (avatar.getImage() == null && avatarUrl != null && avatarUrl.startsWith("http")) {
            try {
                avatar.setImage(new Image(avatarUrl, true));
            } catch (Exception ignored) {
            }
        }
        if (avatar.getImage() == null && fallback != null) {
            avatar.setImage(fallback);
        }
        // 房里其他人：先看本地缓存，没有就按「房间码 + 成员 id」去房间后台取他自己的皮肤裁脸。
        // 只靠名单里的 avatar 字段是不够的——离线 / 皮肤站账号没有可分享的网址，那里永远是空串。
        if (localAcc == null && !isSelf && memberKey != null && !memberKey.isBlank()) {
            applyOtherHead(currentFullCode(), memberKey, avatar);
        }

        Label nameLabel = new Label(name);
        nameLabel.setStyle("-fx-text-fill:" + TITLE + "; -fx-font-size:14px; -fx-font-weight:bold;");
        Label typeLabel = new Label(type);
        typeLabel.setStyle("-fx-text-fill:" + DIM + "; -fx-font-size:11px;");
        VBox info = new VBox(2, nameLabel, typeLabel);
        if (!isHost) {
            boolean admin = isAdminRole(memberKey);
            Label roleLabel = new Label(admin ? "管理员" : "游客");
            roleLabel.setStyle("-fx-text-fill:" + (admin ? "#eca6d6" : DIM) + "; -fx-font-size:11px;");
            info.getChildren().add(roleLabel);
        }
        info.setAlignment(Pos.CENTER);

        StackPane card = new StackPane();
        card.setPrefSize(140, 150);
        card.setMinSize(0, 0);
        card.setMaxWidth(Double.MAX_VALUE);
        card.setUserData(memberKey);
        card.setStyle("-fx-background-color:" + CARD_BG + "; -fx-background-radius:16;"
                + " -fx-border-color:" + ((isHost || isSelf) ? SELF_BORDER : CARD_BORDER)
                + "; -fx-border-radius:16;");
        VBox inner = new VBox(10, avatar, info);
        inner.setAlignment(Pos.CENTER);
        card.getChildren().add(inner);

        if (isHost) {
            Label crown = new Label("♛");
            crown.setStyle("-fx-text-fill:#f2c14e; -fx-font-size:14px;");
            StackPane.setAlignment(crown, Pos.TOP_RIGHT);
            StackPane.setMargin(crown, new Insets(6, 8, 0, 0));
            card.getChildren().add(crown);

            Circle dot = new Circle(4, Color.web("#eca6d6"));
            StackPane.setAlignment(dot, Pos.TOP_LEFT);
            StackPane.setMargin(dot, new Insets(8, 0, 0, 8));
            card.getChildren().add(dot);
        }

        // 预选模式：非房主成员卡右下角挂圆形勾选框，点击切换选中。房主不能踢自己，不挂框。
        if (kickArmed && !isHost) {
            StackPane check = buildCheck(memberKey, selectedKick.contains(memberKey));
            StackPane.setAlignment(check, Pos.BOTTOM_RIGHT);
            StackPane.setMargin(check, new Insets(0, 10, 10, 0));
            card.getChildren().add(check);
            card.getProperties().put("check", check);
            card.setOnMouseClicked(e -> toggleMember(memberKey));
        }
        return card;
    }

    // ---------------------------------------------------------------- 房内换肤头像

    /** 头像边长，和卡片的 56 保持一致。 */
    private static final int HEAD_PX = 56;
    private static final long HEAD_TTL_MS = 60_000L;
    /** 「对方还没上传皮肤」也要记一下，但只记几秒：他传完我们下一轮就能看到。 */
    private static final long HEAD_MISS_TTL_MS = 3_000L;

    /** 别人皮肤裁好的脸：key = 房间码|成员id。 */
    private final java.util.Map<String, Image> otherHeads = new java.util.HashMap<>();
    /** 上面那张脸（或「没有」这个结论）是什么时候拿到的。 */
    private final java.util.Map<String, Long> otherHeadAt = new java.util.HashMap<>();
    /** 正在拉的 key：名单每 2.5 秒重建一次卡片，别为同一个人排队发一串请求。 */
    private final Set<String> otherHeadLoading = new HashSet<>();

    /** 把本机当前皮肤传到房间后台，让房里其他人也能看到这张脸。 */
    private void publishOwnSkin(String code) {
        com.jwh.launcher.config.LauncherConfig.Account acc = selfAccount();
        if (acc == null) return;
        java.nio.file.Path skin = app.currentSkinPath(acc);
        if (skin != null) RoomCodeService.publishLocalSkin(code, skin);
    }

    /**
     * 给「别人」那张卡贴他共享的皮肤脸。
     *
     * <p>有缓存就直接贴；没有就先留着默认头，后台按房间码 + 成员 id 从房间后台取回来再替换。
     * 皮肤换了之后最多 1 分钟（缓存有效期）会自动换成新的。</p>
     */
    private void applyOtherHead(String code, String mid, ImageView target) {
        if (code == null || code.isBlank() || mid == null || mid.isBlank()) return;
        String key = code + "|" + mid;
        Image cached = otherHeads.get(key);
        Long at = otherHeadAt.get(key);
        if (cached != null) {
            target.setImage(cached);
            if (at != null && System.currentTimeMillis() - at < HEAD_TTL_MS) return;
        } else if (at != null && System.currentTimeMillis() - at < HEAD_MISS_TTL_MS) {
            return;
        }
        if (!otherHeadLoading.add(key)) return;
        Ui.async2(() -> RoomCodeService.sharedSkin(code, mid), skin -> {
            otherHeadLoading.remove(key);
            otherHeadAt.put(key, System.currentTimeMillis());
            if (skin == null) return;
            Image head = LauncherApp.headImage(skin.png, HEAD_PX);
            if (head == null) return;
            otherHeads.put(key, head);
            // 卡片可能已经被下一次刷新重建掉了：只有还挂在界面上才直接替换。
            if (target.getScene() != null) target.setImage(head);
        }, err -> {
            otherHeadLoading.remove(key);
            otherHeadAt.put(key, System.currentTimeMillis());
        });
    }

    /** 默认 Steve 头像：整页复用同一张，别每张卡都读一次资源。 */
    private static Image steveHeadImage;

    private static Image steveHead() {
        if (steveHeadImage == null) {
            try (java.io.InputStream in = MultiplayerRoomView.class.getResourceAsStream("/avatar_steve.png")) {
                if (in != null) steveHeadImage = new Image(in);
            } catch (Exception ignored) {
            }
        }
        return steveHeadImage;
    }

    /** 右下角圆形勾选框：未选描边空心，选中粉色填充 + 白色对勾。 */
    private StackPane buildCheck(String memberKey, boolean selected) {
        StackPane box = new StackPane();
        Circle ring = new Circle(10);
        ring.setFill(selected ? Color.web("#d97ec2") : Color.web(PANEL_BG));
        ring.setStroke(Color.web("#eca6d6"));
        ring.setStrokeWidth(1.5);
        Label mark = new Label("✓");
        mark.setStyle("-fx-text-fill:#ffffff; -fx-font-size:11px; -fx-font-weight:bold;");
        mark.setVisible(selected);
        box.getChildren().addAll(ring, mark);
        box.setUserData(memberKey);
        return box;
    }

    // ------------------------------------------------------------------ 踢出预选模式

    private void refreshBottomBar() {
        if (kickArmed) {
            bottomSlot.getChildren().setAll(kickBar);
            return;
        }
        RelayService.State s = RelayService.state();
        boolean guest = s != null && s.isGuest();
        if (guest) {
            bottomSlot.getChildren().setAll(roomBottomStartBtn);
        } else {
            HBox.setHgrow(roomBottomStartBtn, Priority.ALWAYS);
            HBox.setHgrow(permBtn, Priority.ALWAYS);
            HBox row = new HBox(10, permBtn, roomBottomStartBtn);
            row.setAlignment(Pos.CENTER_LEFT);
            bottomSlot.getChildren().setAll(row);
        }
    }

    private void enterKickMode() {
        kickArmed = true;
        selectedKick.clear();
        refreshBottomBar();
        refresh(RelayService.state());
    }

    private void exitKickMode() {
        kickArmed = false;
        selectedKick.clear();
        refreshBottomBar();
        refresh(RelayService.state());
    }

    /**
     * 确认踢人：逐个把这个成员从房间名单里移出（服务端记进黑名单）。
     *
     * <p>被移出方在下一次上报（≤15 秒）被服务端挡回，启动器随即断开联机、退回大厅。
     * 注意：只能断掉「走启动器进房」的人；不经过启动器、只在游戏里直连的玩家不在名单里，也踢不到。</p>
     */
    private void confirmKick() {
        if (selectedKick.isEmpty()) {
            app.setStatus("请先勾选要踢出的成员。");
            return;
        }
        final java.util.List<String> targets = new ArrayList<>(selectedKick);
        final String code = currentFullCode();
        confirmKickBtn.setDisable(true);
        Ui.async2(() -> {
            int ok = 0;
            String firstError = null;
            for (String mid : targets) {
                try {
                    RoomCodeService.kick(code, mid);
                    ok++;
                } catch (Exception e) {
                    if (firstError == null) firstError = e.getMessage();
                }
            }
            if (ok == 0) {
                throw new java.io.IOException(firstError == null ? "移出失败。" : firstError);
            }
            return ok;
        }, ok -> {
            confirmKickBtn.setDisable(false);
            exitKickMode();
            app.setStatus("已移出 " + ok + " 名成员，对方会在 15 秒内断开联机。");
            app.showToast("已移出 " + ok + " 名成员");
            pollRoster(true);
        }, err -> {
            confirmKickBtn.setDisable(false);
            app.setStatus("移出失败：" + err.getMessage());
        });
    }

    private void toggleMember(String memberKey) {
        if (selectedKick.contains(memberKey)) selectedKick.remove(memberKey);
        else selectedKick.add(memberKey);
        refreshSelectionUi();
    }

    /** 仅刷新卡片勾选外观与确认钮禁用态，不重建整页。 */
    private void refreshSelectionUi() {
        for (Node n : playerGrid.getChildren()) {
            if (!(n instanceof StackPane card)) continue;
            Object boxObj = card.getProperties().get("check");
            String key = (String) card.getUserData();
            if (boxObj instanceof StackPane box && key != null) {
                boolean sel = selectedKick.contains(key);
                Circle ring = (Circle) box.getChildren().get(0);
                Label mark = (Label) box.getChildren().get(1);
                ring.setFill(sel ? Color.web("#d97ec2") : Color.web(PANEL_BG));
                mark.setVisible(sel);
            }
        }
        confirmKickBtn.setDisable(selectedKick.isEmpty());
    }

    private String ownName() {
        try {
            com.jwh.launcher.config.LauncherConfig.Account acc = app.auth.currentAccount(false);
            if (acc != null && acc.displayName != null && !acc.displayName.isBlank()) return acc.displayName;
        } catch (Exception ignored) { }
        return "JWH-Player";
    }

    // ------------------------------------------------------------------ 样式 / 复制

    private void copyOut(String text, String what) {
        if (text == null || text.isBlank()) return;
        ClipboardContent c = new ClipboardContent();
        c.putString(text);
        Clipboard.getSystemClipboard().setContent(c);
        app.showToast(what + "已复制：" + text);
    }

    /** 完整码行右侧的小复制图标钮。 */
    private static Button copyIconButton() {
        Button b = new Button("⧉");
        b.setStyle("-fx-background-color:transparent; -fx-text-fill:" + DIM
                + "; -fx-font-size:13px; -fx-border-width:0; -fx-padding:2 4; -fx-cursor:hand;");
        return b;
    }

    private static void stylePrimary(Button b) {
        b.setStyle("-fx-background-color:linear-gradient(to bottom, #eca6d6 0%, #d97ec2 100%);"
                + " -fx-text-fill:#ffffff; -fx-font-size:14px; -fx-font-weight:bold;"
                + " -fx-background-radius:14; -fx-border-width:0; -fx-padding:12 16; -fx-cursor:hand;");
        b.setOnMouseEntered(e -> b.setStyle("-fx-background-color:linear-gradient(to bottom, #f2b8de 0%, #e38ccb 100%);"
                + " -fx-text-fill:#ffffff; -fx-font-size:14px; -fx-font-weight:bold;"
                + " -fx-background-radius:14; -fx-border-width:0; -fx-padding:12 16; -fx-cursor:hand;"));
        b.setOnMouseExited(e -> b.setStyle("-fx-background-color:linear-gradient(to bottom, #eca6d6 0%, #d97ec2 100%);"
                + " -fx-text-fill:#ffffff; -fx-font-size:14px; -fx-font-weight:bold;"
                + " -fx-background-radius:14; -fx-border-width:0; -fx-padding:12 16; -fx-cursor:hand;"));
    }

    private static void styleGhost(Button b) {
        b.setStyle("-fx-background-color:" + PANEL_BG + "; -fx-text-fill:" + TITLE
                + "; -fx-font-size:14px; -fx-font-weight:bold;"
                + " -fx-background-radius:14; -fx-border-color:" + SELF_BORDER + "; -fx-border-radius:14;"
                + " -fx-padding:12 16; -fx-cursor:hand;");
    }
}
