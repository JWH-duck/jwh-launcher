package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import com.jwh.launcher.update.Updater;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

/**
 * 关于页：版本、更新入口与正版登录声明。
 *
 * <p>版式沿用「更多 / 团队鸣谢」的语言：深紫近黑底 + 半透明玻璃卡 + 细边 + 粉色强调色，
 * 只留可读的短句，不写解释性小字（更新源地址、发布流程、自动检查说明一律不出现在界面上）。
 * 正版登录声明仍完整保留，点了才弹出全文，不占版面。</p>
 */
public class AboutView {

    /** 正版登录授权声明（用户指定文案，原样保留，点「查看声明」弹出）。 */
    public static final String LOGIN_NOTICE =
            "正版微软账号登录依托 JWH-Launcher 自主注册的 Azure 应用完成授权。"
                    + "本程序不会收集你的微软账号密码，仅临时获取授权令牌用于验证 Minecraft 所有权；"
                    + "登录服务可用性受微软平台策略、风控规则影响。";

    private static final String CARD_BG = "rgba(58,40,70,0.46)";
    private static final String CARD_BORDER = "rgba(255,255,255,0.10)";
    private static final String VALUE_COLOR = "#f5eff8";
    private static final String TITLE_COLOR = "#a395ab";
    private static final String DETAIL_COLOR = "#827588";
    private static final String PINK = "#ec8fd2";

    /** 顶部标题栏高度（与「团队鸣谢」一致：内容整体让开一条标题栏）。 */
    private static final double TITLEBAR_H = 40;

    private final LauncherApp app;
    private final StackPane root;

    public AboutView(LauncherApp app) {
        this.app = app;
        TileWaveBackground backdrop = new TileWaveBackground();
        backdrop.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
        ScrollPane scroll = build();
        StackPane.setAlignment(scroll, Pos.TOP_LEFT);
        StackPane.setMargin(scroll, new Insets(TITLEBAR_H, 0, 0, 0));
        this.root = new StackPane(backdrop, scroll);
    }

    public Node root() {
        return root;
    }

    // ------------------------------------------------------------------ 版式

    private ScrollPane build() {
        VBox content = new VBox(18);
        content.setAlignment(Pos.TOP_LEFT);
        content.setPadding(new Insets(36, 64, 56, 64));
        content.setMaxWidth(1108);

        Region spacer = new Region();
        VBox.setVgrow(spacer, Priority.ALWAYS);

        content.getChildren().addAll(header(), heroCard(), updateCard(), accountCard(), spacer, footer());

        ScrollPane sp = new ScrollPane(content);
        sp.setFitToWidth(true);
        sp.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        sp.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        sp.setPannable(false);
        sp.setStyle("-fx-background:transparent; -fx-background-color:transparent;"
                + "-fx-border-color:transparent; -fx-padding:0;");
        return sp;
    }

    private Node header() {
        Label title = new Label("关于");
        title.setStyle("-fx-font-size:30px; -fx-font-weight:bold; -fx-text-fill:" + VALUE_COLOR + ";");

        Label ver = new Label("v" + LauncherApp.APP_VERSION);
        ver.setStyle("-fx-font-size:12px; -fx-text-fill:" + PINK + ";");
        StackPane chip = new StackPane(ver);
        chip.setPadding(new Insets(7, 14, 7, 14));
        chip.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        chip.setStyle("-fx-background-color:rgba(236,143,210,0.10);"
                + "-fx-background-radius:20; -fx-border-color:rgba(236,143,210,0.34);"
                + "-fx-border-width:1; -fx-border-radius:20;");

        Region gap = new Region();
        HBox.setHgrow(gap, Priority.ALWAYS);

        HBox head = new HBox(16, title, gap, chip);
        head.setAlignment(Pos.CENTER_LEFT);
        return head;
    }

    /** 头卡：左侧渐变字标 + 名称，右侧两项纯数据（不写解释句）。 */
    private Node heroCard() {
        StackPane logoTile = new StackPane();
        logoTile.setPrefSize(64, 64);
        logoTile.setMinSize(64, 64);
        logoTile.setMaxSize(64, 64);
        logoTile.setStyle("-fx-background-radius:18; -fx-background-color:linear-gradient("
                + "from 0% 0% to 100% 100%, #8a5cf6, #ec8fd2);");
        Label mono = new Label("JWH");
        mono.setStyle("-fx-font-size:18px; -fx-font-weight:bold; -fx-text-fill:#1a1020;");
        logoTile.getChildren().add(mono);

        Label name = new Label("JWH Launcher");
        name.setStyle("-fx-font-size:22px; -fx-font-weight:bold; -fx-text-fill:" + VALUE_COLOR + ";");
        Label kind = new Label("Minecraft 启动器");
        kind.setStyle("-fx-font-size:13px; -fx-text-fill:" + TITLE_COLOR + ";");
        VBox texts = new VBox(5, name, kind);
        texts.setAlignment(Pos.CENTER_LEFT);

        Region gap = new Region();
        HBox.setHgrow(gap, Priority.ALWAYS);

        HBox facts = new HBox(38,
                fact("更新通道", app.config == null || app.config.updateChannel == null
                        ? "稳定版" : ("beta".equals(app.config.updateChannel) ? "测试版" : "稳定版")),
                fact("运行环境", javaRuntime()));

        HBox card = new HBox(18, logoTile, texts, gap, facts);
        card.setAlignment(Pos.CENTER_LEFT);
        card.setPadding(new Insets(20, 22, 20, 22));
        card.setStyle(cardStyle());
        return card;
    }

    private Node updateCard() {
        Label title = new Label("软件更新");
        title.setStyle("-fx-font-size:16px; -fx-font-weight:bold; -fx-text-fill:" + VALUE_COLOR + ";");

        Label status = new Label();
        status.setStyle("-fx-font-size:13px; -fx-text-fill:" + DETAIL_COLOR + ";");
        status.setManaged(false);
        status.setVisible(false);

        VBox texts = new VBox(6, title, status);
        texts.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(texts, Priority.ALWAYS);

        Button check = primaryButton("检查更新");
        Updater updater = new Updater(LauncherApp.appDir(), LauncherApp.APP_VERSION,
                app.config == null ? "stable" : app.config.updateChannel);
        check.setOnAction(e -> checkUpdate(check, status, updater));

        HBox card = new HBox(16, texts, check);
        card.setAlignment(Pos.CENTER_LEFT);
        card.setPadding(new Insets(20, 22, 20, 22));
        card.setStyle(cardStyle());
        return card;
    }

    private Node accountCard() {
        Label title = new Label("正版账号登录");
        title.setStyle("-fx-font-size:16px; -fx-font-weight:bold; -fx-text-fill:" + VALUE_COLOR + ";");
        Label sub = new Label("微软官方授权验证");
        sub.setStyle("-fx-font-size:13px; -fx-text-fill:" + DETAIL_COLOR + ";");
        VBox texts = new VBox(6, title, sub);
        texts.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(texts, Priority.ALWAYS);

        Button more = ghostButton("查看声明");
        more.setOnAction(e -> Ui.info("正版账号登录声明", LOGIN_NOTICE));

        HBox card = new HBox(16, texts, more);
        card.setAlignment(Pos.CENTER_LEFT);
        card.setPadding(new Insets(20, 22, 20, 22));
        card.setStyle(cardStyle());
        return card;
    }

    private Node footer() {
        Region line = new Region();
        line.setPrefHeight(1);
        line.setMinHeight(1);
        line.setMaxWidth(Double.MAX_VALUE);
        line.setStyle("-fx-background-color:rgba(255,255,255,0.09);");

        Label copy = new Label("JWH-Launcher · 仅用于个人与朋友间正常游玩 · duck");
        copy.setStyle("-fx-font-size:12px; -fx-text-fill:" + DETAIL_COLOR + ";");

        VBox box = new VBox(16, line, copy);
        box.setAlignment(Pos.CENTER);
        return box;
    }

    private static Node fact(String key, String value) {
        Label k = new Label(key);
        k.setStyle("-fx-font-size:12px; -fx-text-fill:" + DETAIL_COLOR + ";");
        Label v = new Label(value);
        v.setStyle("-fx-font-size:16px; -fx-font-weight:bold; -fx-text-fill:" + VALUE_COLOR + ";");
        VBox box = new VBox(4, k, v);
        box.setAlignment(Pos.CENTER_LEFT);
        return box;
    }

    private static String javaRuntime() {
        String v = System.getProperty("java.version", "");
        if (v.isEmpty()) return "Java";
        // 21.0.10+7-LTS → 21
        int dot = v.indexOf('.');
        String major = dot > 0 ? v.substring(0, dot) : v;
        return "Java " + major;
    }

    // ------------------------------------------------------------------ 交互

    /** 检查更新：有新版则询问并下载应用，无新版提示已最新。 */
    private void checkUpdate(Button btn, Label status, Updater updater) {
        btn.setDisable(true);
        showStatus(status, "正在检查…");
        Ui.async2(updater::check, info -> {
            btn.setDisable(false);
            if (info == null) {
                showStatus(status, "已是最新版本 v" + LauncherApp.APP_VERSION);
                Ui.info("检查更新", "当前已是最新版本 v" + LauncherApp.APP_VERSION);
                return;
            }
            showStatus(status, "发现新版本 v" + info.version());
            String notes = info.notes() == null || info.notes().isBlank() ? "" : "\n\n更新内容：\n" + info.notes();
            boolean go = Ui.confirm("发现新版本 v" + info.version(),
                    "当前版本 v" + LauncherApp.APP_VERSION + "，发现新版本 v" + info.version() + "。" + notes
                            + "\n\n是否现在下载并更新？更新完成后启动器会自动重启。");
            if (go) {
                btn.setDisable(true);
                showStatus(status, "正在下载，完成后自动重启…");
                app.startUpdate(info);
            } else {
                showStatus(status, "已取消，下次启动时会再次提醒");
            }
        }, e -> {
            btn.setDisable(false);
            showStatus(status, "检查失败，请稍后再试");
        });
    }

    private static void showStatus(Label status, String text) {
        status.setText(text);
        status.setVisible(true);
        status.setManaged(true);
    }

    // ------------------------------------------------------------------ 样式

    private static String cardStyle() {
        return "-fx-background-color:" + CARD_BG + "; -fx-background-radius:14;"
                + "-fx-border-color:" + CARD_BORDER + "; -fx-border-width:1; -fx-border-radius:14;";
    }

    private static Button primaryButton(String text) {
        Button b = new Button(text);
        String base = "-fx-background-color:linear-gradient(from 0% 0% to 100% 0%, #ec8fd2, #c98be8);"
                + "-fx-text-fill:#1a1020; -fx-font-size:13px; -fx-font-weight:bold;"
                + "-fx-background-radius:10; -fx-padding:10 22; -fx-cursor:hand;";
        String hover = "-fx-background-color:linear-gradient(from 0% 0% to 100% 0%, #f5a7dd, #d9a2f2);"
                + "-fx-text-fill:#1a1020; -fx-font-size:13px; -fx-font-weight:bold;"
                + "-fx-background-radius:10; -fx-padding:10 22; -fx-cursor:hand;";
        b.setStyle(base);
        b.setOnMouseEntered(e -> b.setStyle(hover));
        b.setOnMouseExited(e -> b.setStyle(base));
        return b;
    }

    private static Button ghostButton(String text) {
        Button b = new Button(text);
        String base = "-fx-background-color:rgba(255,255,255,0.06); -fx-text-fill:" + VALUE_COLOR + ";"
                + "-fx-font-size:13px; -fx-background-radius:10;"
                + "-fx-border-color:rgba(255,255,255,0.16); -fx-border-radius:10;"
                + "-fx-padding:9 18; -fx-cursor:hand;";
        String hover = "-fx-background-color:rgba(236,143,210,0.14); -fx-text-fill:" + PINK + ";"
                + "-fx-font-size:13px; -fx-background-radius:10;"
                + "-fx-border-color:rgba(236,143,210,0.45); -fx-border-radius:10;"
                + "-fx-padding:9 18; -fx-cursor:hand;";
        b.setStyle(base);
        b.setOnMouseEntered(e -> b.setStyle(hover));
        b.setOnMouseExited(e -> b.setStyle(base));
        return b;
    }
}
