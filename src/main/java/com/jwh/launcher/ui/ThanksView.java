package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.OverrunStyle;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.Stop;
import javafx.scene.shape.Circle;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 「更多」→「团队鸣谢」子页面。
 *
 * <p>版式沿用「更多」页的语言：深紫近黑底 + 半透明卡片 + 圆角 + 细边框，主色仍是那支粉色强调色。
 * 每组一张整宽组卡，卡内成员两人一行；没有成员的组只留一行灰字，不摆占位卡、不造人名。</p>
 *
 * <p>名单与头像都不写死在代码里，方便后续加人不重新编译：</p>
 * <ul>
 *   <li>名单：{@code %APPDATA%\JWH-Launcher\credits\roster.json}（首次进页面自动生成一份默认的）</li>
 *   <li>头像：{@code %APPDATA%\JWH-Launcher\credits\avatar\<avatar 值>.png|jpg|jpeg|webp}，
 *       找不到再退回 jar 内 {@code /avatar-<avatar 值>.png}，都没有就只排文字，不显示破图</li>
 * </ul>
 */
public class ThanksView {

    private static final String CARD_BG = "rgba(58,40,70,0.46)";
    private static final String CARD_BORDER = "rgba(255,255,255,0.10)";
    private static final String PERSON_BG = "rgba(255,255,255,0.045)";
    private static final String PERSON_BORDER = "rgba(255,255,255,0.075)";
    private static final String VALUE_COLOR = "#f5eff8";
    private static final String TITLE_COLOR = "#a395ab";
    private static final String DETAIL_COLOR = "#827588";
    private static final String PINK = "#ec8fd2";

    /** 顶部标题栏高度（jwh-titlebar：上下各 6px 内边距 + 28px 按钮）。 */
    private static final double TITLEBAR_H = 40;

    /** 圆形头像直径。 */
    private static final double AVATAR_SIZE = 64;

    /** 外部名单与头像目录：不加人也能直接改文件生效。 */
    private static final Path CREDITS_DIR = Path.of(
            System.getenv().getOrDefault("APPDATA", System.getProperty("user.home")),
            "JWH-Launcher", "credits");
    private static final Path ROSTER_FILE = CREDITS_DIR.resolve("roster.json");
    private static final Path AVATAR_DIR = CREDITS_DIR.resolve("avatar");

    private final LauncherApp app;
    private final ScrollPane scroll;
    private final StackPane root;

    public ThanksView(LauncherApp app) {
        this.app = app;
        this.scroll = build();
        // 背景：官网首屏那片会起伏的霓虹地砖（WebGL 场的 JavaFX 复刻），铺满整页且不参与命中。
        TileWaveBackground backdrop = new TileWaveBackground();
        backdrop.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
        this.root = new StackPane(backdrop, scroll);
        // 顶部标题栏叠在内容区之上：滚动区整体下移一条标题栏高度，卡片文字不会从标题栏底下穿出来。
        StackPane.setAlignment(scroll, Pos.TOP_LEFT);
        StackPane.setMargin(scroll, new Insets(TITLEBAR_H, 0, 0, 0));
    }

    public Node root() {
        return root;
    }

    /** 进入页面时回到顶部，避免沿用「更多」页滚到底的位置。 */
    public void scrollToTop() {
        scroll.setVvalue(0);
        javafx.application.Platform.runLater(() -> scroll.setVvalue(0));
    }

    // ------------------------------------------------------------------ 版式

    private ScrollPane build() {
        List<Team> teams = loadTeams();

        VBox content = new VBox(16);
        content.setAlignment(Pos.TOP_LEFT);
        content.setPadding(new Insets(36, 64, 56, 64));
        content.setMaxWidth(1108);

        content.getChildren().addAll(header(teams), divider());
        for (Team team : teams) {
            content.getChildren().add(groupCard(team));
        }
        content.getChildren().addAll(tailSection());
        content.getChildren().add(sourcesGrid());
        content.getChildren().add(footer());

        ScrollPane sp = new ScrollPane(content);
        sp.setFitToWidth(true);
        sp.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        sp.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        sp.setPannable(false);
        sp.setStyle("-fx-background:transparent; -fx-background-color:transparent;"
                + "-fx-border-color:transparent; -fx-padding:0;");
        return sp;
    }

    private Node header(List<Team> teams) {
        Label title = new Label("团队鸣谢");
        title.setStyle("-fx-font-size:30px; -fx-font-weight:bold; -fx-text-fill:" + VALUE_COLOR + ";");

        Label sub = new Label("JWH-Launcher 由一个人起头，被一群人推到今天。");
        sub.setWrapText(true);
        sub.setStyle("-fx-font-size:13px; -fx-text-fill:" + TITLE_COLOR + "; -fx-line-spacing:3;");

        VBox texts = new VBox(8, title, sub);
        texts.setAlignment(Pos.TOP_LEFT);
        HBox.setHgrow(texts, Priority.ALWAYS);

        int people = 0;
        for (Team t : teams) {
            people += t.members.size();
        }

        Label stat = new Label(teams.size() + " 个组 · " + people + " 位成员");
        stat.setStyle("-fx-font-size:12px; -fx-text-fill:" + PINK + ";");
        StackPane statChip = new StackPane(stat);
        statChip.setPadding(new Insets(7, 14, 7, 14));
        statChip.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        statChip.setStyle("-fx-background-color:rgba(236,143,210,0.10);"
                + "-fx-background-radius:20; -fx-border-color:rgba(236,143,210,0.34);"
                + "-fx-border-width:1; -fx-border-radius:20;");

        HBox head = new HBox(18, texts, statChip);
        head.setAlignment(Pos.CENTER_LEFT);
        return head;
    }

    private static Node divider() {
        Region line = new Region();
        line.setPrefHeight(1);
        line.setMinHeight(1);
        line.setMaxWidth(Double.MAX_VALUE);
        line.setStyle("-fx-background-color:rgba(255,255,255,0.09);");
        return line;
    }

    /**
     * 组卡之后的第二段：一条通栏细线隔开，下面靠左一个「鸣谢」小标题，
     * 留给后续补充的鸣谢名单，不再混进上面按组分的人名卡里。
     */
    private static List<Node> tailSection() {
        Region line = new Region();
        line.setPrefHeight(1);
        line.setMinHeight(1);
        line.setMaxWidth(Double.MAX_VALUE);
        line.setStyle("-fx-background-color:rgba(255,255,255,0.20);");
        VBox.setMargin(line, new Insets(20, 0, 0, 0));

        Label title = new Label("鸣谢");
        title.setStyle("-fx-font-size:20px; -fx-font-weight:bold; -fx-text-fill:" + VALUE_COLOR + ";");
        VBox.setMargin(title, new Insets(8, 0, 0, 0));

        return List.of(line, title);
    }

    /**
     * 「鸣谢」标题下的资源与数据来源：三列两行小卡，只写站名和一句它到底提供了什么，
     * 不再复述致谢套话。
     */
    private static Node sourcesGrid() {
        List<Source> list = sources();
        int columns = list.size() >= 10 ? 5 : 3;
        GridPane grid = new GridPane();
        grid.setHgap(12);
        grid.setVgap(12);
        for (int i = 0; i < columns; i++) {
            ColumnConstraints cc = new ColumnConstraints();
            cc.setPercentWidth(100.0 / columns);
            cc.setHgrow(Priority.ALWAYS);
            cc.setFillWidth(true);
            grid.getColumnConstraints().add(cc);
        }
        int idx = 0;
        for (Source source : list) {
            Label name = new Label(source.name);
            name.setStyle("-fx-font-size:13px; -fx-font-weight:bold; -fx-text-fill:" + VALUE_COLOR + ";");
            name.setTextOverrun(OverrunStyle.ELLIPSIS);
            name.setMaxWidth(Double.MAX_VALUE);

            Label note = new Label(source.note);
            note.setWrapText(true);
            note.setStyle("-fx-font-size:11px; -fx-text-fill:" + DETAIL_COLOR + ";");

            VBox card = new VBox(4, name, note);
            card.setFillWidth(true);
            card.setPadding(new Insets(12, 13, 13, 13));
            card.setMaxWidth(Double.MAX_VALUE);
            card.setStyle("-fx-background-color:" + PERSON_BG + ";"
                    + "-fx-background-radius:11; -fx-border-color:" + PERSON_BORDER + ";"
                    + "-fx-border-width:1; -fx-border-radius:11;");
            grid.add(card, idx % columns, idx / columns);
            GridPane.setHgrow(card, Priority.ALWAYS);
            idx++;
        }
        VBox.setMargin(grid, new Insets(14, 0, 0, 0));
        return grid;
    }

    /** 组卡：粉点 + 组名 + 工种标签 + 右侧人数；成员两人一行，空组一行灰字。 */
    private static Node groupCard(Team team) {
        Circle dot = new Circle(3.5, Color.web(PINK));
        Label nameLabel = new Label(team.name);
        nameLabel.setStyle("-fx-font-size:14px; -fx-text-fill:#d3c7d9; -fx-font-weight:bold;");

        HBox head = new HBox(8, dot, nameLabel);
        head.setAlignment(Pos.CENTER_LEFT);
        if (!team.tag.isBlank()) {
            Label tagLabel = new Label(team.tag);
            tagLabel.setStyle("-fx-font-size:11px; -fx-text-fill:" + DETAIL_COLOR + ";");
            head.getChildren().add(tagLabel);
        }

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        head.getChildren().add(spacer);
        // 空组只在卡内留一行「暂无成员」，这里不再重复一个「待加入」角标
        if (!team.members.isEmpty()) {
            Label countLabel = new Label(team.members.size() + " 人");
            countLabel.setStyle("-fx-font-size:11px; -fx-text-fill:" + PINK + ";");
            head.getChildren().add(countLabel);
        }

        Node body = team.members.isEmpty() ? emptyGroup() : personGrid(team.members);
        VBox card = new VBox(12, head, body);
        card.setFillWidth(true);
        card.setMaxWidth(Double.MAX_VALUE);
        card.setPadding(new Insets(16, 18, 17, 18));
        card.setStyle("-fx-background-color:" + CARD_BG + ";"
                + "-fx-background-radius:14; -fx-border-color:" + CARD_BORDER + ";"
                + "-fx-border-width:1; -fx-border-radius:14;");
        return card;
    }

    /** 空组只给一行灰字，不摆卡片、不造人头。 */
    private static Node emptyGroup() {
        Label label = new Label("暂无成员");
        label.setStyle("-fx-font-size:12px; -fx-text-fill:" + DETAIL_COLOR + ";");
        VBox box = new VBox(label);
        box.setPadding(new Insets(2, 0, 2, 0));
        return box;
    }

    private static Node personGrid(List<Credit> credits) {
        int columns = credits.size() == 1 ? 1 : 2;
        GridPane grid = new GridPane();
        grid.setHgap(14);
        grid.setVgap(12);
        for (int i = 0; i < columns; i++) {
            ColumnConstraints cc = new ColumnConstraints();
            cc.setPercentWidth(100.0 / columns);
            cc.setHgrow(Priority.ALWAYS);
            cc.setFillWidth(true);
            grid.getColumnConstraints().add(cc);
        }
        int idx = 0;
        for (Credit credit : credits) {
            Node card = personCard(credit);
            grid.add(card, idx % columns, idx / columns);
            GridPane.setHgrow(card, Priority.ALWAYS);
            idx++;
        }
        return grid;
    }

    /** 成员卡：圆形头像 + 名字、角色、一句说明。没有可用头像时只排文字。 */
    private static Node personCard(Credit credit) {
        Label name = new Label(credit.name);
        name.setStyle("-fx-font-size:16px; -fx-font-weight:bold; -fx-text-fill:" + VALUE_COLOR + ";");
        name.setTextOverrun(OverrunStyle.ELLIPSIS);
        name.setMaxWidth(Double.MAX_VALUE);

        Label role = new Label(credit.role);
        role.setWrapText(true);
        role.setStyle("-fx-font-size:12px; -fx-text-fill:" + PINK + ";");

        VBox texts = new VBox(4, name, role);
        texts.setAlignment(Pos.TOP_LEFT);
        HBox.setHgrow(texts, Priority.ALWAYS);

        if (!credit.desc.isBlank()) {
            Label desc = new Label(credit.desc);
            desc.setWrapText(true);
            desc.setStyle("-fx-font-size:12px; -fx-text-fill:" + DETAIL_COLOR + "; -fx-line-spacing:3;");
            VBox.setMargin(desc, new Insets(2, 0, 0, 0));
            texts.getChildren().add(desc);
        }

        Node avatar = circularAvatar(credit.avatar);
        HBox card = avatar == null ? new HBox(texts) : new HBox(14, avatar, texts);
        card.setAlignment(Pos.TOP_LEFT);
        card.setPadding(new Insets(14, 16, 14, 16));
        card.setMaxWidth(Double.MAX_VALUE);
        card.setStyle("-fx-background-color:" + PERSON_BG + ";"
                + "-fx-background-radius:11; -fx-border-color:" + PERSON_BORDER + ";"
                + "-fx-border-width:1; -fx-border-radius:11;");
        return card;
    }

    /** 圆形头像：外部图片目录优先，其次 jar 内 /avatar-<key>.png；都没有返回 null。 */
    private static Node circularAvatar(String key) {
        Image image = loadAvatar(key);
        if (image == null) {
            return null;
        }
        ImageView view = new ImageView(image);
        view.setFitWidth(AVATAR_SIZE);
        view.setFitHeight(AVATAR_SIZE);
        view.setSmooth(true);
        view.setPreserveRatio(true);
        view.setClip(new Circle(AVATAR_SIZE / 2, AVATAR_SIZE / 2, AVATAR_SIZE / 2));
        // 圆形淡底：logo 本身偏深，铺一层浅一点的底才能把方块轮廓衬出来
        Circle disc = new Circle(AVATAR_SIZE / 2);
        disc.setFill(new LinearGradient(0, 0, 0, 1, true, CycleMethod.NO_CYCLE,
                new Stop(0, Color.web("#4a3556")),
                new Stop(1, Color.web("#241a2e"))));
        // 一圈极细亮边，头像在深色卡片上不会糊成一块
        Circle ring = new Circle(AVATAR_SIZE / 2);
        ring.setFill(Color.TRANSPARENT);
        ring.setStrokeWidth(1);
        ring.setStroke(Color.web("#ffffff", 0.22));
        StackPane holder = new StackPane(disc, view, ring);
        holder.setMinSize(AVATAR_SIZE, AVATAR_SIZE);
        holder.setPrefSize(AVATAR_SIZE, AVATAR_SIZE);
        holder.setMaxSize(AVATAR_SIZE, AVATAR_SIZE);
        StackPane.setAlignment(view, Pos.CENTER);
        return holder;
    }

    private Node footer() {
        Label copy = new Label("JWH-Launcher v" + LauncherApp.APP_VERSION + " · 仅用于个人与朋友间正常游玩");
        copy.setStyle("-fx-font-size:11px; -fx-text-fill:" + DETAIL_COLOR + ";");
        VBox box = new VBox(copy);
        box.setPadding(new Insets(6, 0, 0, 0));
        return box;
    }

    // ------------------------------------------------------------------ 数据

    private record Credit(String name, String role, String desc, String avatar) {
    }

    private record Team(String name, String tag, List<Credit> members) {
    }

    private record Source(String name, String note) {
    }

    /** 「鸣谢」里列的来源：游戏本体、模组与地图数据源、联机内核、源码托管与皮肤账号。 */
    private static List<Source> sources() {
        return List.of(
                new Source("Minecraft", "游戏本体与官方资源"),
                new Source("Modrinth", "模组与整合包"),
                new Source("CurseForge", "模组与整合包"),
                new Source("BBSMC", "地图与整合包"),
                new Source("MC 百科", "模组与物品资料"),
                new Source("Minecraft Wiki", "版本与机制资料"),
                new Source("陶瓦联机", "联机房间内核"),
                new Source("GitHub", "源码托管"),
                new Source("Gitee", "源码与更新源"),
                new Source("LittleSkin", "皮肤与登录"));
    }

    /**
     * 默认名单：只写确认过的组与成员，空组留空。
     *
     * <p>加人只需要改 roster.json（缺失时会自动按这份生成），不用重新编译。</p>
     */
    private static List<Team> defaultTeams() {
        return List.of(
                new Team("开发组", "程序 · 联机 · 更新", List.of(
                        new Credit("duck", "作者 · 主程序 · 下载引擎 · 联机大厅",
                                "启动器本体、界面、下载与安装引擎、联机大厅和更新链路。", "duck"))),
                new Team("UI组", "界面 · 交互", List.of(
                        new Credit("木沐", "界面设计",
                                "启动器界面布局、配色与控件样式，以及官网页面设计。", "mumu"))),
                new Team("制图组", "图标 · 宣传", List.of(
                        new Credit("FN", "视觉制图",
                                "启动器图标、宣传图与视觉素材。", "fn"))),
                new Team("拓展组", "", List.of(
                        new Credit("王铁柱", "功能拓展",
                                "启动器拓展功能与周边工具。", "wangtiezhu"))),
                new Team("测试组", "回归 · 实测", List.of(
                        new Credit("高压锅", "回归测试",
                                "版本回归、真机实测与问题反馈。", "gaoyaguo"),
                        new Credit("陈醋", "实机测试",
                                "联机与下载链路的实机验证。", "chencu"))));
    }

    /** 读外部名单；文件不存在就按默认名单写一份出来，读坏了也不抛错，直接回默认。 */
    private static List<Team> loadTeams() {
        List<Team> defaults = defaultTeams();
        try {
            if (!Files.isRegularFile(ROSTER_FILE)) {
                writeRoster(defaults);
                return defaults;
            }
            String text = Files.readString(ROSTER_FILE, StandardCharsets.UTF_8);
            JSONObject json = new JSONObject(text);
            JSONArray groups = json.optJSONArray("groups");
            if (groups == null || groups.length() == 0) {
                return defaults;
            }
            List<Team> teams = new ArrayList<>();
            for (int i = 0; i < groups.length(); i++) {
                JSONObject g = groups.optJSONObject(i);
                if (g == null) continue;
                String name = g.optString("name", "").trim();
                if (name.isEmpty()) continue;
                List<Credit> members = new ArrayList<>();
                JSONArray ms = g.optJSONArray("members");
                if (ms != null) {
                    for (int j = 0; j < ms.length(); j++) {
                        JSONObject m = ms.optJSONObject(j);
                        if (m == null) continue;
                        String mn = m.optString("name", "").trim();
                        if (mn.isEmpty()) continue;
                        String key = m.optString("avatar", "").trim();
                        members.add(new Credit(mn,
                                m.optString("role", "").trim(),
                                m.optString("desc", "").trim(),
                                key.isEmpty() ? mn : key));
                    }
                }
                teams.add(new Team(name, g.optString("tag", "").trim(), List.copyOf(members)));
            }
            return teams.isEmpty() ? defaults : teams;
        } catch (Exception ignored) {
            return defaults;
        }
    }

    private static void writeRoster(List<Team> teams) {
        try {
            Files.createDirectories(AVATAR_DIR);
            JSONArray groups = new JSONArray();
            for (Team t : teams) {
                JSONObject g = new JSONObject();
                g.put("name", t.name);
                g.put("tag", t.tag);
                JSONArray ms = new JSONArray();
                for (Credit c : t.members) {
                    JSONObject m = new JSONObject();
                    m.put("name", c.name);
                    m.put("role", c.role);
                    m.put("desc", c.desc);
                    m.put("avatar", c.avatar);
                    ms.put(m);
                }
                g.put("members", ms);
                groups.put(g);
            }
            JSONObject root = new JSONObject();
            root.put("groups", groups);
            Files.writeString(ROSTER_FILE, root.toString(2) + System.lineSeparator(),
                    StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    /** 头像查找：外部目录 → jar 内资源；都没有返回 null（卡片退回纯文字，不出现破图方块）。 */
    private static Image loadAvatar(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String safe = key.replace('/', '_').replace('\\', '_').replace(":", "_").trim();
        if (safe.isEmpty()) {
            return null;
        }
        try {
            Files.createDirectories(AVATAR_DIR);
        } catch (Exception ignored) {
        }
        for (String ext : new String[]{".png", ".jpg", ".jpeg", ".webp"}) {
            for (String variant : new String[]{safe, safe.toLowerCase(Locale.ROOT)}) {
                Path p = AVATAR_DIR.resolve(variant + ext);
                if (Files.isRegularFile(p)) {
                    try {
                        return new Image(p.toUri().toString(), AVATAR_SIZE * 2, AVATAR_SIZE * 2, true, true);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        for (String ext : new String[]{".png", ".jpg"}) {
            try (InputStream in = ThanksView.class.getResourceAsStream("/avatar-" + safe + ext)) {
                if (in != null) {
                    return new Image(new ByteArrayInputStream(in.readAllBytes()),
                            AVATAR_SIZE * 2, AVATAR_SIZE * 2, true, true);
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }
}
