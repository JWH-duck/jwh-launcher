package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import com.jwh.launcher.download.IconCache;
import com.jwh.launcher.download.ModrinthApi;
import com.jwh.launcher.game.InstanceMeta;
import com.jwh.launcher.game.LocalVersions;
import com.jwh.launcher.util.Http;
import com.jwh.launcher.util.ModNames;
import com.jwh.launcher.util.ModpackExporter;
import com.jwh.launcher.util.ModpackImporter;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ContentDisplay;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import javafx.stage.FileChooser;

import java.awt.Desktop;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 实例管理（融入主窗口的子页面，不弹窗）：查看某个已装游戏版本下的
 * Mod / 资源包 / 光影包 / 加载器，每个分类带「打开相应文件夹」「检测更新
 * （Modrinth，结果内联展示）」「删除所选（多选，危险操作仍弹窗确认）」。
 * 由 LauncherApp.showSubPage 承载，左上角「< 返回」回到主页。
 */
public class InstanceManagerView {

    /** 可更新条目：本地文件 + 最新版本信息。 */
    private record UpdateItem(Path file, String curName, String newVer, String url, String newFilename) {
    }

    /** Mod 元数据：汉化显示名 + 项目图标 URL（Modrinth 查询结果，本地缓存避免重复联网）。 */
    private record ModMeta(String display, String iconUrl) {
    }

    /** 已解析的 Mod 元数据缓存（缓存键 → 元数据）；滑块/刷新重建列表后直接复用。 */
    private static final Map<String, ModMeta> MOD_META = new ConcurrentHashMap<>();
    /** 正在后台解析中的缓存键（防止列表重建后重复发起查询）。 */
    private static final Set<String> MOD_META_INFLIGHT = ConcurrentHashMap.newKeySet();

    /** Mod 元数据磁盘缓存：重启启动器后不必重新联网，进实例管理即秒显名字与图标。 */
    private static final Path META_CACHE_FILE = Paths.get(System.getProperty("user.home"),
            ".jwh-launcher", "meta", "mods.tsv");
    /** 资源包/光影包图标磁盘缓存目录（zip 内 pack.png 抽出后落盘复用）。 */
    private static final Path PACK_ICON_DIR = Paths.get(System.getProperty("user.home"),
            ".jwh-launcher", "packicons");
    /** 资源包/光影包「官网图标 URL」缓存（zip 无预览图时用 Modrinth 项目图标兜底）。 */
    private static final Map<String, String> PACK_META_URL = new ConcurrentHashMap<>();
    private static final Path PACK_META_FILE = Paths.get(System.getProperty("user.home"),
            ".jwh-launcher", "meta", "packs.tsv");
    private static volatile boolean packMetaLoaded;
    private static volatile boolean metaCacheLoaded;

    private final LauncherApp app;
    private final String versionId;
    private final Path versionDir;

    private InstanceManagerView(LauncherApp app, String versionId) {
        this.app = app;
        this.versionId = versionId;
        this.versionDir = app.config.gameDirFor(versionId);
    }

    /** 构建实例管理页面（直接作为主窗口内容区）：顶部实例头卡 + 胶囊 Tab 条 + 圆角内容卡。 */
    public static VBox content(LauncherApp app, String versionId) {
        InstanceManagerView v = new InstanceManagerView(app, versionId);
        VBox box = new VBox(12);
        box.getStyleClass().add("jwh-inst-page");
        box.setPadding(new Insets(4, 2, 6, 2));

        box.getChildren().add(v.hero(instanceName(app, versionId)));

        TabPane tabs = new TabPane();
        tabs.getStyleClass().add("inst-tabs");
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        tabs.setFocusTraversable(false);
        VBox.setVgrow(tabs, Priority.ALWAYS);

        tabs.getTabs().add(v.modTab());
        tabs.getTabs().add(v.fileTab("资源包", v.versionDir.resolve("resourcepacks"), "zip,jar"));
        tabs.getTabs().add(v.fileTab("光影包", v.versionDir.resolve("shaderpacks"), "zip,jar"));
        tabs.getTabs().add(v.saveTab());
        tabs.getTabs().add(v.loaderTab());

        // Tab 切换动效：与整页切换一致的右侧滑入 + 淡入
        tabs.getSelectionModel().selectedItemProperty().addListener((obs, oldT, newT) -> {
            if (newT == null) return;
            javafx.scene.Node c = newT.getContent();
            if (c == null) return;
            javafx.application.Platform.runLater(() -> Ui.pageIn(c));
        });

        box.getChildren().add(tabs);
        return box;
    }

    // ---------- 页面骨架：头卡 / 胶囊 / 卡片 / 列表（统一视觉语言） ----------

    /** 顶部实例头卡：紫色渐变，左图标 + 名称与胶囊，右侧重命名 / 导出整合包。 */
    private HBox hero(String shownName) {
        ImageView cover = new ImageView(Ui.GRASS_BLOCK);
        cover.setFitWidth(44);
        cover.setFitHeight(44);
        cover.setPreserveRatio(true);
        cover.setSmooth(true);
        cover.setClip(roundClip(44, 14));
        javafx.scene.layout.StackPane coverBox = new javafx.scene.layout.StackPane(cover);
        coverBox.setStyle("-fx-background-color: rgba(255,255,255,0.10); -fx-background-radius: 16; -fx-padding: 5;");
        coverBox.setMaxSize(javafx.scene.layout.Region.USE_PREF_SIZE, javafx.scene.layout.Region.USE_PREF_SIZE);

        Label title = new Label(shownName);
        title.getStyleClass().add("inst-title");
        title.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        title.setMaxWidth(500);

        HBox chips = new HBox(6);
        chips.setAlignment(Pos.CENTER_LEFT);
        chips.getChildren().addAll(
                chip("MC " + mcBaseOf(versionId), true),
                chip(loaderNameOf(versionId), false),
                chip("版本隔离", false));

        Label sub = new Label("只显示这一实例；Mod / 资源包按版本隔离，改动不影响其他实例。");
        sub.getStyleClass().add("inst-sub");

        VBox head = new VBox(5, title, chips, sub);
        head.setAlignment(Pos.CENTER_LEFT);

        javafx.scene.layout.Region spacer = new javafx.scene.layout.Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Button rename = pill("重命名", "ghost");
        rename.setOnAction(e -> {
            String cur = customNameOf(app, versionId);
            String name = Ui.promptInstanceName("重命名实例",
                    "给这个实例起一个容易区分的名字（只改显示名，目录、存档与联机不受影响）。",
                    cur, "例如：机械动力生存");
            if (name == null) return;
            InstanceMeta.rename(app.config, versionId, name);
            // 名字要立刻反映在页面标题与主页下拉：重建本页（当前 Tab 由 TabPane 重新选中首项可接受）
            String newTitle = instanceName(app, versionId);
            app.showSubPage("实例管理 - " + newTitle,
                    InstanceManagerView.content(app, versionId), () -> app.showHome());
            app.showToast(name.isEmpty() ? "已恢复默认名称" : "实例已重命名为「" + name + "」");
        });

        Button exportPack = pill("导出整合包", "primary");
        exportPack.setOnAction(e -> exportModpack());

        HBox buttons = new HBox(8, rename, exportPack);
        buttons.setAlignment(Pos.CENTER_RIGHT);

        HBox hero = new HBox(14, coverBox, head, spacer, buttons);
        hero.setAlignment(Pos.CENTER_LEFT);
        hero.getStyleClass().add("jwh-inst-hero");
        return hero;
    }

    /** 小胶囊：版本 / 加载器 / 目录 / 计数。 */
    private static Label chip(String text, boolean accent) {
        Label l = new Label(text);
        l.getStyleClass().add("inst-chip");
        if (accent) l.getStyleClass().add("accent");
        return l;
    }

    /** 胶囊按钮：primary 粉实心 / ghost 描边 / danger 红描边。 */
    private static Button pill(String text, String kind) {
        Button b = new Button(text);
        b.getStyleClass().addAll("inst-pill", kind);
        b.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        return b;
    }

    /** 圆角裁切（头像统一方角，避免直角方块破坏卡片圆角）。 */
    private static Rectangle roundClip(double size, double arc) {
        Rectangle r = new Rectangle(size, size);
        r.setArcWidth(arc);
        r.setArcHeight(arc);
        return r;
    }

    /** 加载器显示名：从实例目录名判断（neoforge / forge / fabric / quilt / 原版）。 */
    private static String loaderNameOf(String id) {
        String low = id == null ? "" : id.toLowerCase(java.util.Locale.ROOT);
        if (low.contains("neoforge")) return "NeoForge";
        if (low.contains("forge")) return "Forge";
        if (low.contains("fabric")) return "Fabric";
        if (low.contains("quilt")) return "Quilt";
        return "原版";
    }

    /** 实例对应的纯游戏版本（Modrinth 查询与本页展示都用它）。 */
    private String mcBaseOf(String id) {
        try {
            for (var v : app.localVersions.scanVisible()) {
                if (v.id().equals(id)) {
                    String b = v.mcBase();
                    if (b != null && !b.isBlank()) return b;
                }
            }
        } catch (Exception ignored) {
        }
        return id;
    }

    /** 统一列表外观：透明底、行 hover 淡粉、细滚动条；列表本身不画边框。 */
    private static <T> ListView<T> styledList() {
        ListView<T> list = new ListView<>();
        list.getStyleClass().add("inst-list");
        list.setPrefHeight(240);
        list.setFocusTraversable(false);
        Ui.bindWheelScroll(list);
        return list;
    }

    /** 计数胶囊（放进列表 properties，由 fill* 更新文案）。 */
    private static Label countChip() {
        Label l = new Label("读取中…");
        l.getStyleClass().add("inst-chip");
        return l;
    }

    /** 更新列表右上角计数（列表未挂计数时忽略）。 */
    private static void updateCount(ListView<?> list, String text) {
        Object c = list.getProperties().get("countLabel");
        if (c instanceof Label l) l.setText(text);
    }

    /** 目录路径小胶囊：等宽字、过长省略、悬浮看完整路径。 */
    private static Label pathChip(Path dir) {
        String full = dir.toAbsolutePath().toString();
        Label l = new Label(full);
        l.getStyleClass().add("inst-path");
        l.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        l.setMinWidth(0);
        l.setMaxWidth(560);
        Tooltip tip = new Tooltip(full);
        tip.setWrapText(true);
        Tooltip.install(l, tip);
        return l;
    }

    /** 卡片首行：左目录胶囊 + 右计数。 */
    private static HBox headRow(Path dir, ListView<?> list) {
        Object c = list.getProperties().get("countLabel");
        Label count = c instanceof Label l ? l : countChip();
        javafx.scene.layout.Region sp = new javafx.scene.layout.Region();
        HBox.setHgrow(sp, Priority.ALWAYS);
        HBox h = new HBox(10, pathChip(dir), sp, count);
        h.setAlignment(Pos.CENTER_LEFT);
        return h;
    }

    private static HBox actions(Button... buttons) {
        HBox h = new HBox(8, buttons);
        h.setAlignment(Pos.CENTER_LEFT);
        return h;
    }

    private static Label hint(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("inst-hint");
        l.setWrapText(true);
        return l;
    }

    /** 实例显示名：自定义名 / 整合包原名优先，取不到时回退到版本 id（目录名）。 */
    private static String instanceName(LauncherApp app, String versionId) {
        try {
            for (LocalVersions.LocalVersion lv : new LocalVersions(app.config).scan()) {
                if (lv.id().equals(versionId)) return lv.displayName();
            }
        } catch (Exception ignored) {
        }
        InstanceMeta.Meta m = InstanceMeta.read(app.config, versionId);
        return m == null || m.effectiveName() == null ? versionId : m.effectiveName();
    }

    /** 弹重命名框时的初始值：只填玩家自己起过的名字；没起过留空，避免把默认显示名写死成自定义名。 */
    private static String customNameOf(LauncherApp app, String versionId) {
        InstanceMeta.Meta m = InstanceMeta.read(app.config, versionId);
        return m == null || !m.hasCustomName() ? "" : m.name().trim();
    }

    // ---------- 整合包一键导出（整个实例打包成可分发 / 可再导入的 zip） ----------

    /**
     * 导出当前实例为整合包 zip：
     * 点一下 → 弹一张内容清单确认 → 选保存位置 → 后台打包 → 完成提示。
     *
     * <p>包里带：mods（含已禁用的 .jar.disabled，保持原状态）、config、options.txt、
     * servers.dat、资源包、光影包；不带存档 saves（个人进度，体积大）。
     * 结构为 manifest.json（CurseForge 清单）+ overrides/ + jwh-pack.json（本启动器元数据），
     * 常见启动器可直接识别为整合包。
     */
    private void exportModpack() {
        LocalVersions.LocalVersion info = null;
        try {
            for (LocalVersions.LocalVersion v : new LocalVersions(app.config).scan()) {
                if (v.id().equals(versionId)) {
                    info = v;
                    break;
                }
            }
        } catch (Exception ignored) {
        }

        // 统计将被打包的内容，先让用户看清楚再决定
        Path modsDir = versionDir.resolve("mods");
        int modCount = 0;
        if (Files.isDirectory(modsDir)) {
            try (var s = Files.list(modsDir)) {
                modCount = (int) s.filter(Files::isRegularFile)
                        .filter(p -> !p.getFileName().toString().toLowerCase().contains("customskinloader"))
                        .count();
            } catch (Exception ignored) {
            }
        }
        int packsCount = countFiles(versionDir.resolve("resourcepacks"));
        int shadersCount = countFiles(versionDir.resolve("shaderpacks"));
        boolean hasConfig = Files.isDirectory(versionDir.resolve("config"));
        boolean hasSaves = Files.isDirectory(versionDir.resolve("saves"));

        StringBuilder sb = new StringBuilder();
        String packName = LocalVersions.isGameVersion(versionId)
                ? versionId : (info == null ? versionId : info.displayName());
        sb.append("实例：").append(packName);
        if (info != null && info.displayName() != null && !info.displayName().equals(packName)) {
            sb.append("（").append(info.displayName()).append("）");
        }
        sb.append("\n\n");
        sb.append("将打包：\n");
        sb.append("  · Mod 模组 ").append(modCount).append(" 个（含已禁用的）\n");
        sb.append("  · 配置 config ").append(hasConfig ? "（有）" : "（无）").append("\n");
        sb.append("  · 资源包 ").append(packsCount).append(" 个\n");
        sb.append("  · 光影包 ").append(shadersCount).append(" 个\n");
        sb.append("  · options.txt / servers.dat（存在才带）\n\n");
        sb.append("存档 saves：").append(hasSaves ? "有，可勾选一起打包" : "无").append("\n");
        sb.append("不打包：日志、崩溃报告、CustomSkinLoader 皮肤模组残留\n\n");
        sb.append("包格式在下面选，确认后选保存位置。");
        int[] opt = Ui.packExportOptions("导出整合包", sb.toString(), hasSaves);
        if (opt == null) return;
        boolean withSaves = opt[0] == 1;
        boolean mrpack = opt[1] == 1;

        FileChooser fc = new FileChooser();
        fc.setTitle("导出整合包");
        try {
            fc.setInitialDirectory(new File(app.config.minecraftDir));
        } catch (Exception ignored) {
        }
        String base = safeFileName(LocalVersions.isGameVersion(versionId)
                ? versionId : (info == null ? versionId : info.displayName()));
        String ext = mrpack ? ".mrpack" : ".zip";
        fc.setInitialFileName(base + "-整合包" + ext);
        fc.getExtensionFilters().add(mrpack
                ? new FileChooser.ExtensionFilter("Modrinth 整合包 (*.mrpack)", "*.mrpack")
                : new FileChooser.ExtensionFilter("整合包压缩包 (*.zip)", "*.zip"));
        File f = fc.showSaveDialog(null);
        if (f == null) return;
        String path = f.getPath().toLowerCase().endsWith(ext) ? f.getPath() : f.getPath() + ext;
        final String targetPath = path;

        String author = "JWH-Launcher";
        try {
            int idx = app.config.selectedAccount;
            if (idx >= 0 && idx < app.config.accounts.size()
                    && app.config.accounts.get(idx).displayName != null
                    && !app.config.accounts.get(idx).displayName.isBlank()) {
                author = app.config.accounts.get(idx).displayName;
            }
        } catch (Exception ignored) {
        }

        app.showToast("正在打包整合包…");
        final LocalVersions.LocalVersion vInfo = info;
        final Path dirForExport = versionDir;
        final String authorFinal = author;
        final ModpackExporter.Format fmt = mrpack ? ModpackExporter.Format.MODRINTH : ModpackExporter.Format.CURSEFORGE;
        final boolean savesFinal = withSaves;
        Ui.async2(() -> ModpackExporter.export(dirForExport, Path.of(targetPath), vInfo, authorFinal, fmt, savesFinal),
                res -> {
                    // 先弹窗再更新状态栏：showAndWait 会阻塞 FX 线程，提前改文案会来不及重绘
                    boolean open = Ui.confirm("导出完成", "整合包已保存到：\n" + targetPath + "\n\n"
                            + "格式：" + (mrpack ? "Modrinth .mrpack" : "CurseForge .zip")
                            + (savesFinal ? "（含存档）" : "（不含存档）") + "\n"
                            + "文件数：" + res.files() + "\n原始大小：" + formatSize(res.bytes())
                            + "\n压缩后：" + formatSize(res.zipSize()) + "\n\n是否打开所在文件夹？");
                    app.showToast("整合包已导出：" + Path.of(targetPath).getFileName());
                    if (open) {
                        openDir(Path.of(targetPath).getParent());
                    }
                },
                err -> Ui.error("导出整合包失败", err));
    }

    /** 统计目录下文件数（资源包/光影包按文件计）。 */
    private static int countFiles(Path dir) {
        if (!Files.isDirectory(dir)) return 0;
        try (var s = Files.list(dir)) {
            return (int) s.filter(Files::isRegularFile).count();
        } catch (Exception e) {
            return 0;
        }
    }

    /** 文件名安全化：去掉 Windows 不允许的字符，空格换下划线。 */
    private static String safeFileName(String s) {
        if (s == null || s.isBlank()) return "modpack";
        String out = s.replace(' ', '_').replaceAll("[\\\\/:*?\"<>|·]", "_");
        return out.isBlank() ? "modpack" : out;
    }

    /** 文件列表 Tab：圆角卡片 + 目录胶囊 + 计数 + 胶囊按钮；检测更新结果内联替换卡片内容。 */
    private Tab fileTab(String title, Path dir, String extCsv) {
        ListView<CheckBox> list = styledList();
        list.getProperties().put("countLabel", countChip());
        fillFiles(list, dir, extCsv);
        return new Tab(title, fileCard(list, dir, extCsv));
    }

    private VBox fileCard(ListView<CheckBox> list, Path dir, String extCsv) {
        VBox card = new VBox(10);
        card.getStyleClass().add("inst-card");
        fillFileCard(card, list, dir, extCsv);
        return card;
    }

    /** 把卡片内容填成文件列表（更新完成 / 返回列表后复用同一套骨架，卡片样式不丢）。 */
    private void fillFileCard(VBox card, ListView<CheckBox> list, Path dir, String extCsv) {
        Button update = pill("检测更新", "primary");
        update.setOnAction(e -> checkUpdates(dir, extCsv, card, list));
        Button delete = pill("删除所选", "danger");
        delete.setOnAction(e -> deleteSelected(list, dir, extCsv));
        Button open = pill("打开文件夹", "ghost");
        open.setOnAction(e -> openDir(dir));
        VBox.setVgrow(list, Priority.ALWAYS);
        card.getChildren().setAll(headRow(dir, list), list, actions(update, delete, open),
                hint("勾选要删除的文件（可勾选多个）；「检测更新」按 Modrinth 来源比对最新适配版本，结果在本页直接展示。"));
    }

    // ---------- Mod 模组 Tab（启用/禁用滑块 + 更新 + 删除） ----------

    /** Mod 模组 Tab：每行「勾选框（删除用）+ 头像 + 名称/文件名 + 启用滑块」。
     *  禁用通过重命名 xxx.jar → xxx.jar.disabled 实现（Fabric/Forge/NeoForge/Quilt 均只加载 .jar），
     *  任意加载器/版本通用；禁用后文件保留、行内显示「已禁用」灰标。 */
    private Tab modTab() {
        Path dir = versionDir.resolve("mods");
        ListView<HBox> list = styledList();
        list.getProperties().put("countLabel", countChip());
        rebuildMods(list, dir);
        VBox card = new VBox(10);
        card.getStyleClass().add("inst-card");
        fillModCard(card, list, dir);
        return new Tab("Mod 模组", card);
    }

    /** 把卡片内容填成 Mod 列表（更新完成 / 返回列表后复用同一套骨架）。 */
    private void fillModCard(VBox card, ListView<HBox> list, Path dir) {
        Button update = pill("检测更新", "primary");
        update.setOnAction(e -> checkUpdatesMod(dir, card, list));
        Button delete = pill("删除所选", "danger");
        delete.setOnAction(e -> deleteSelectedMods(list, dir));
        Button open = pill("打开文件夹", "ghost");
        open.setOnAction(e -> openDir(dir));
        VBox.setVgrow(list, Priority.ALWAYS);
        card.getChildren().setAll(headRow(dir, list), list, actions(update, delete, open),
                hint("滑块可单独启用/禁用某个 Mod（禁用后启动游戏时不加载，文件保留可随时恢复）；"
                        + "勾选用于多选删除；「检测更新」按 Modrinth 来源比对最新适配版本。"));
    }

    /** 填充 Mod 列表：启用 jar（.jar）与禁用 jar（.jar.disabled）按基名配对排序显示。 */
    private static void fillMods(ListView<HBox> list, Path dir) {
        try {
            if (!Files.isDirectory(dir)) {
                list.getItems().setAll(placeholderRow("（Mod 目录还没创建：把 .jar 拖进窗口，或到「下载中心 → Mod 模组」安装）"));
                updateCount(list, "目录未创建");
                return;
            }
            List<String> names;
            try (var s = Files.list(dir)) {
                names = s.map(p -> p.getFileName().toString()).collect(Collectors.toList());
            }
            List<String> keys = new ArrayList<>();
            for (String n : names) {
                String low = n.toLowerCase();
                String key;
                if (low.endsWith(".jar.disabled")) key = n.substring(0, n.length() - ".disabled".length());
                else if (low.endsWith(".jar")) key = n;
                else continue;
                if (!keys.contains(key)) keys.add(key);
            }
            keys.sort(String::compareToIgnoreCase);
            if (keys.isEmpty()) {
                list.getItems().setAll(placeholderRow("（这个实例还没装 Mod：把 .jar 拖进窗口，或到「下载中心 → Mod 模组」安装）"));
                updateCount(list, "0 个 Mod");
                return;
            }
            List<HBox> rows = new ArrayList<>();
            int enabledCount = 0;
            for (String k : keys) {
                Path active = dir.resolve(k);
                boolean enabled = Files.isRegularFile(active);
                if (enabled) enabledCount++;
                rows.add(modRow(enabled ? active : dir.resolve(k + ".disabled"), enabled, list, dir));
            }
            list.getItems().setAll(rows);
            updateCount(list, keys.size() + " 个 Mod · 启用 " + enabledCount);
        } catch (Exception e) {
            list.getItems().setAll(placeholderRow("（读取失败：" + e.getMessage() + "）"));
            updateCount(list, "读取失败");
        }
    }

    /** 单个 Mod 行：勾选框 + 圆角头像 + 名称/文件名 + 启用滑块。
     *  汉化名与图标由后台按 Modrinth 查询回填（enrichMods），未解析前显示文件名 + 草方块占位。 */
    private static HBox modRow(Path file, boolean enabled, ListView<HBox> list, Path dir) {
        String real = file.getFileName().toString();
        // 禁用文件显示纯文件名（状态只靠滑块位置表达：关=禁用，开=启用）
        String show = enabled ? real : real.substring(0, real.length() - ".disabled".length());
        CheckBox cb = new CheckBox();
        cb.setUserData(real); // 删除时用的真实文件名

        ImageView icon = new ImageView(Ui.GRASS_BLOCK);
        icon.setFitWidth(40);
        icon.setFitHeight(40);
        icon.setPreserveRatio(true);
        icon.setSmooth(true);
        icon.setClip(roundClip(40, 12));

        Label title = new Label(show);
        title.getStyleClass().add("inst-name");
        if (!enabled) title.getStyleClass().add("off");
        Label sub = new Label(enabled ? real : show);
        sub.getStyleClass().add("inst-file");
        HBox meta = new HBox(6, sub);
        meta.setAlignment(Pos.CENTER_LEFT);
        if (!enabled) {
            Label badge = new Label("已禁用");
            badge.getStyleClass().addAll("inst-badge", "off");
            meta.getChildren().add(badge);
        }
        VBox info = new VBox(3, title, meta);
        info.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(info, Priority.ALWAYS);
        info.setMinWidth(0);
        title.setMaxWidth(Double.MAX_VALUE);

        SwitchBox sw = new SwitchBox(enabled, "#d982c2", "#443650");
        sw.setOnAction(() -> {
            try {
                toggleMod(dir, real, enabled);
                rebuildMods(list, dir);
            } catch (Exception ex) {
                rebuildMods(list, dir); // 失败则按真实文件状态重建（滑块回到正确位置）
                Ui.error("切换失败", ex);
            }
        });
        HBox row = new HBox(12, cb, icon, info, sw);
        row.setAlignment(Pos.CENTER_LEFT);
        row.getStyleClass().add("inst-row");
        row.setUserData(real); // 元数据回填 / 定位用（placeholderRow 无 userData）
        return row;
    }

    /** 重建 Mod 列表并异步回填汉化名 / 图标（缓存命中立即显示）。 */
    private static void rebuildMods(ListView<HBox> list, Path dir) {
        fillMods(list, dir);
        enrichMods(list, dir);
    }

    /** 后台按 SHA1 → Modrinth 查询每个文件的汉化名与图标，结果回填对应行。
     *  分三层，保证「进来就有东西看」：
     *  1）磁盘缓存命中 → 秒显（上次查过的结果落盘复用，重启不重查）；
     *  2）本地 jar 元数据（fabric.mod.json / mods.toml / mcmod.info）→ 秒显真实名字，图标仍占位；
     *  3）剩下的整批走 Modrinth 批量接口（一次 /version_files + 一次 /projects），不再逐个文件两跳。 */
    private static void enrichMods(ListView<HBox> list, Path dir) {
        loadMetaCache();
        Map<String, String> rowKeys = new LinkedHashMap<>();
        List<String> need = new ArrayList<>();
        for (HBox row : list.getItems()) {
            Object ud = row.getUserData();
            if (!(ud instanceof String fn)) continue; // 占位行（目录未创建 / 暂无 Mod）
            Path f = dir.resolve(fn);
            String key = cacheKey(f, fn);
            rowKeys.put(fn, key);
            ModMeta meta = MOD_META.get(key);
            if (meta != null) {
                applyMeta(row, meta);
                continue;
            }
            ModMeta local = localMeta(f);
            if (local != null) applyMeta(row, local);
            need.add(fn);
        }
        if (need.isEmpty()) return;
        List<String> batch = new ArrayList<>();
        for (String fn : need) {
            if (MOD_META_INFLIGHT.add(rowKeys.get(fn))) batch.add(fn);
        }
        if (batch.isEmpty()) return;
        Ui.async2(() -> fetchMetaBatch(dir, batch, rowKeys), got -> {
            if (got == null || got.isEmpty()) return;
            for (HBox r : list.getItems()) {
                Object ud = r.getUserData();
                if (!(ud instanceof String fn)) continue;
                ModMeta m = got.get(fn);
                if (m != null) applyMeta(r, m);
            }
        }, err -> {
        });
    }

    /** 批量解析：本地算 SHA1 → 一次查版本 → 一次查项目 → 落盘缓存。
     *  非 Modrinth 来源的文件只是查不到，保持本地名字，不算失败。 */
    private static Map<String, ModMeta> fetchMetaBatch(Path dir, List<String> files, Map<String, String> rowKeys) {
        Map<String, ModMeta> out = new LinkedHashMap<>();
        Map<String, String> hashToFile = new LinkedHashMap<>();
        for (String fn : files) {
            try {
                hashToFile.put(sha1(dir.resolve(fn)), fn);
            } catch (Exception ignored) {
                // 读不了的文件（被占用/损坏）跳过
            }
        }
        try {
            if (!hashToFile.isEmpty()) {
                ModrinthApi api = new ModrinthApi();
                Map<String, ModrinthApi.Version> vers =
                        api.versionsByHashes(new ArrayList<>(hashToFile.keySet()));
                Set<String> pids = new java.util.LinkedHashSet<>();
                Map<String, String> fileToProject = new LinkedHashMap<>();
                for (var e : vers.entrySet()) {
                    String fn = hashToFile.get(e.getKey());
                    if (fn == null) continue;
                    String pid = e.getValue().projectId();
                    if (pid == null || pid.isBlank()) continue;
                    fileToProject.put(fn, pid);
                    pids.add(pid);
                }
                if (!pids.isEmpty()) {
                    Map<String, ModrinthApi.Project> projects = api.projects(new ArrayList<>(pids));
                    for (var e : fileToProject.entrySet()) {
                        ModrinthApi.Project p = projects.get(e.getValue());
                        if (p == null) continue;
                        ModMeta m = new ModMeta(ModNames.display(p.slug(), p.title()), p.iconUrl());
                        out.put(e.getKey(), m);
                        MOD_META.put(rowKeys.get(e.getKey()), m);
                    }
                    saveMetaCache();
                }
            }
        } catch (Exception ignored) {
            // 网络/接口失败：保留本地名字与占位图标，下次进页面再试
        } finally {
            for (String fn : files) MOD_META_INFLIGHT.remove(rowKeys.get(fn));
        }
        return out;
    }

    /** 缓存键：文件名 + 大小 + 修改时间。文件被替换/更新后自动失效，不会串用旧名字。 */
    private static String cacheKey(Path f, String fallbackName) {
        try {
            return fallbackName + "|" + Files.size(f) + "|" + Files.getLastModifiedTime(f).toMillis();
        } catch (Exception e) {
            return fallbackName;
        }
    }

    /** 从 jar 内元数据读真实名字 + 内嵌图标（不联网）：Fabric/Quilt → mods.toml(NeoForge/Forge) → mcmod.info(1.12)。 */
    private static ModMeta localMeta(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (String entry : new String[]{"fabric.mod.json", "quilt.mod.json"}) {
                ZipEntry e = zip.getEntry(entry);
                if (e == null) continue;
                String json = new String(zip.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8);
                org.json.JSONObject o = new org.json.JSONObject(json);
                String name = o.optString("name", "").trim();
                if (name.isBlank()) {
                    org.json.JSONObject q = o.optJSONObject("quilt_loader");
                    if (q != null) {
                        org.json.JSONObject md = q.optJSONObject("metadata");
                        if (md != null) name = md.optString("name", "").trim();
                    }
                }
                // 内嵌图标：Fabric 规范里 icon 是 jar 内路径，允许写成 {尺寸: 路径} 对象
                String icon = jarIcon(zip, jar, iconPathFromJson(o));
                if (icon == null) icon = jarIconAuto(zip, jar);
                if (!name.isBlank() && !name.startsWith("${")) return new ModMeta(name, icon);
                String id = o.optString("id", "").trim();
                if (!id.isBlank()) return new ModMeta(id, icon);
            }
            for (String entry : new String[]{"META-INF/neoforge.mods.toml", "META-INF/mods.toml"}) {
                ZipEntry e = zip.getEntry(entry);
                if (e == null) continue;
                String toml = new String(zip.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8);
                Matcher m = Pattern.compile("(?m)^\\s*displayName\\s*=\\s*[\"']([^\"']+)[\"']").matcher(toml);
                Matcher logo = Pattern.compile("(?m)^\\s*logoFile\\s*=\\s*[\"']([^\"']+)[\"']").matcher(toml);
                String icon = jarIcon(zip, jar, logo.find() ? logo.group(1) : null);
                if (icon == null) icon = jarIconAuto(zip, jar);
                if (m.find() && !m.group(1).startsWith("${")) return new ModMeta(m.group(1), icon);
                if (icon != null) return new ModMeta(null, icon);
            }
            ZipEntry info = zip.getEntry("mcmod.info");
            if (info != null) {
                String s = new String(zip.getInputStream(info).readAllBytes(), StandardCharsets.UTF_8);
                Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(s);
                Matcher logo = Pattern.compile("\"logoFile\"\\s*:\\s*\"([^\"]+)\"").matcher(s);
                String icon = jarIcon(zip, jar, logo.find() ? logo.group(1) : null);
                if (icon == null) icon = jarIconAuto(zip, jar);
                if (m.find() && !m.group(1).startsWith("${")) return new ModMeta(m.group(1), icon);
                if (icon != null) return new ModMeta(null, icon);
            }
        } catch (Exception ignored) {
            // 非 zip / 无元数据：回落到文件名
        }
        return null;
    }

    /** 内嵌图标缓存目录（缩到 96px 存 PNG；行内只显示 36px，不必每次解原图）。 */
    private static final Path MOD_ICON_DIR =
            Paths.get(System.getProperty("user.home"), ".jwh-launcher", "modsicons");

    /** fabric/quilt 的 icon 字段：字符串，或 {尺寸: 路径} 对象（取最大尺寸那项）。 */
    private static String iconPathFromJson(org.json.JSONObject o) {
        Object v = o.opt("icon");
        if (v instanceof String s) return s.isBlank() ? null : s;
        if (v instanceof org.json.JSONObject obj) {
            String best = null;
            int bestW = -1;
            for (String k : obj.keySet()) {
                String path = obj.optString(k, "");
                if (path.isBlank()) continue;
                int w = -1;
                try {
                    w = Integer.parseInt(k.replaceAll("[^0-9]", ""));
                } catch (Exception ignored) {
                }
                if (w > bestW) {
                    bestW = w;
                    best = path;
                }
            }
            return best;
        }
        return null;
    }

    /**
     * 取出 jar 内嵌的图标并缓存成 PNG，返回 {@code file:} URL；没有可用图标返回 null。
     * 走本地文件可以省掉「等 SHA1 + 两次 Modrinth 请求」的那一两秒，进页面即有头像。
     */
    private static String jarIcon(ZipFile zip, Path jar, String entryPath) {
        String cached = jarIconPath(zip, jar, entryPath);
        return cached;
    }

    /** 元数据没写图标时兜底：根目录下形如 {@code sodium-icon.png} / {@code logo.png} 的图，取最大那张。 */
    private static String jarIconAuto(ZipFile zip, Path jar) {
        String best = null;
        long bestSize = -1;
        var en = zip.entries();
        while (en.hasMoreElements()) {
            ZipEntry cur = en.nextElement();
            String n = cur.getName();
            if (n.indexOf('/') >= 0 || !n.toLowerCase(java.util.Locale.ROOT).matches(".*(icon|logo).*\\.(png|jpe?g)")) continue;
            long sz = cur.getSize();
            if (sz > bestSize) {
                bestSize = sz;
                best = n;
            }
        }
        if (best == null) return null;
        return jarIconPath(zip, jar, best);
    }

    private static String jarIconPath(ZipFile zip, Path jar, String entryPath) {
        if (entryPath == null || entryPath.isBlank()) return null;
        try {
            String p = entryPath.replace('\\', '/');
            while (p.startsWith("/")) p = p.substring(1);
            ZipEntry e = zip.getEntry(p);
            if (e == null) {
                // 路径大小写/前缀不一致的包不少：按文件名兜底找一次
                String base = p.substring(p.lastIndexOf('/') + 1).toLowerCase(java.util.Locale.ROOT);
                var en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry cur = en.nextElement();
                    String n = cur.getName().toLowerCase(java.util.Locale.ROOT);
                    if (n.equals(base) || n.endsWith("/" + base)) {
                        e = cur;
                        break;
                    }
                }
            }
            if (e == null) return null;
            byte[] bytes = zip.getInputStream(e).readAllBytes();
            if (bytes.length < 8) return null;
            boolean png = (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
            boolean jpg = (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8;
            if (!png && !jpg) return null;
            long size = Files.size(jar);
            long mtime = Files.getLastModifiedTime(jar).toMillis();
            String key = md5Hex(jar.toAbsolutePath() + "|" + size + "|" + mtime);
            Path dst = MOD_ICON_DIR.resolve(key + ".png");
            if (!Files.isRegularFile(dst)) {
                Files.createDirectories(MOD_ICON_DIR);
                Path tmp = MOD_ICON_DIR.resolve(key + ".tmp");
                Files.write(tmp, bytes);
                if (!writeSmallPng(tmp, dst, 96)) {
                    Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
                }
                Files.deleteIfExists(tmp);
            }
            return dst.toUri().toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** 缩到最长边 {@code max} 存 PNG；解不了（非常见格式）返回 false 由调用方原样落盘。 */
    private static boolean writeSmallPng(Path src, Path dst, int max) {
        try {
            java.awt.image.BufferedImage bi = javax.imageio.ImageIO.read(src.toFile());
            if (bi == null) return false;
            int w = bi.getWidth();
            int h = bi.getHeight();
            if (Math.max(w, h) > max) {
                double s = max / (double) Math.max(w, h);
                int nw = Math.max(1, (int) Math.round(w * s));
                int nh = Math.max(1, (int) Math.round(h * s));
                int type = bi.getColorModel().hasAlpha()
                        ? java.awt.image.BufferedImage.TYPE_INT_ARGB
                        : java.awt.image.BufferedImage.TYPE_INT_RGB;
                java.awt.image.BufferedImage out = new java.awt.image.BufferedImage(nw, nh, type);
                java.awt.Graphics2D g = out.createGraphics();
                g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                        java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(bi, 0, 0, nw, nh, null);
                g.dispose();
                bi = out;
            }
            return javax.imageio.ImageIO.write(bi, "png", dst.toFile());
        } catch (Exception e) {
            return false;
        }
    }

    private static String md5Hex(String s) {
        try {
            byte[] h = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }


    /** 读磁盘缓存（只读一次）。格式：缓存键 \t 显示名 \t 图标URL。 */
    private static synchronized void loadMetaCache() {
        if (metaCacheLoaded) return;
        metaCacheLoaded = true;
        if (!Files.isRegularFile(META_CACHE_FILE)) return;
        try {
            for (String line : Files.readAllLines(META_CACHE_FILE, StandardCharsets.UTF_8)) {
                String[] p = line.split("\t", -1);
                if (p.length < 2 || p[0].isBlank()) continue;
                MOD_META.put(p[0], new ModMeta(p[1], p.length > 2 ? p[2] : ""));
            }
        } catch (Exception ignored) {
        }
    }

    /** 落盘缓存（整体重写，行数在几百级别，代价可忽略）。 */
    private static synchronized void saveMetaCache() {
        try {
            Files.createDirectories(META_CACHE_FILE.getParent());
            StringBuilder sb = new StringBuilder();
            for (var e : MOD_META.entrySet()) {
                ModMeta m = e.getValue();
                sb.append(e.getKey()).append('\t')
                        .append(m.display() == null ? "" : m.display().replace('\t', ' ')).append('\t')
                        .append(m.iconUrl() == null ? "" : m.iconUrl()).append('\n');
            }
            Files.writeString(META_CACHE_FILE, sb.toString(), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    /** 把 Mod 行更新为「汉化名 + 图标」（未获取到图标时保持占位）。
     *  图标写法与下载中心 Mod 列表一致：草方块占位 → 缓存命中秒显 → 异步下载成功后
     *  防串图替换（行属性记录当前 URL，下载完成时核对仍属于本行才换）。 */
    private static void applyMeta(HBox row, ModMeta m) {
        Label title = null, sub = null;
        ImageView icon = null;
        for (var c : row.getChildren()) {
            if (c instanceof ImageView iv) icon = iv;
            else if (c instanceof VBox vb) {
                var kids = vb.getChildren();
                if (kids.size() >= 1 && kids.get(0) instanceof Label l) title = l;
                if (kids.size() >= 2 && kids.get(1) instanceof Label l2) sub = l2;
            }
        }
        if (title != null && m.display() != null && !m.display().isBlank()) {
            title.setText(m.display());
            if (sub != null) sub.setVisible(true);
        }
        if (icon == null || m.iconUrl() == null || m.iconUrl().isBlank()) return;
        String url = m.iconUrl();
        if (!url.startsWith("file:") && Boolean.TRUE.equals(row.getProperties().get("modIconLocal"))) {
            // 已经有 jar 内嵌图标在显示：官网图只在下载完后静默换上（更清晰），中途不退回草方块
            row.getProperties().put("modIconRemote", url);
            ImageView iv = icon;
            IconCache.ensure(url, img -> {
                if (url.equals(row.getProperties().get("modIconRemote"))) iv.setImage(img);
            });
            return;
        }
        if (url.startsWith("file:")) {
            // jar 内嵌图标（已缩到 96px 存本地）：同步读小图，几十微秒，不必走网络队列
            try {
                Image local = new Image(url, 40, 40, true, true);
                if (!local.isError() && local.getWidth() > 0) {
                    icon.setImage(local);
                    row.getProperties().put("modIconLocal", Boolean.TRUE);
                    row.getProperties().put("modIconUrl", url);
                }
            } catch (Exception ignored) {
            }
            return;
        }
        row.getProperties().put("modIconUrl", url);
        Image cached = IconCache.cached(url);
        if (cached != null) {
            icon.setImage(cached);
        } else {
            ImageView iconView = icon;
            IconCache.ensure(url, img -> {
                if (url.equals(row.getProperties().get("modIconUrl"))) {
                    iconView.setImage(img);
                }
            });
        }
    }

    /** 禁用=改名 .jar → .jar.disabled；启用=改回。 */
    private static void toggleMod(Path dir, String real, boolean enabled) throws Exception {
        Path p = dir.resolve(real);
        if (enabled) {
            Files.move(p, dir.resolve(real + ".disabled"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } else {
            String base = real.substring(0, real.length() - ".disabled".length());
            Files.move(p, dir.resolve(base), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Mod 版检测更新：只检测启用中的 jar（禁用的不参与更新比对）。 */
    private void checkUpdatesMod(Path dir, VBox box, ListView<HBox> list) {
        List<Path> files = listFiles(dir, "jar");
        if (files.isEmpty()) {
            app.showToast("该目录暂无启用的 Mod。");
            return;
        }
        String mc = versionId;
        for (var v : app.localVersions.scanVisible()) {
            if (v.id().equals(versionId)) {
                mc = v.mcBase() == null || v.mcBase().isBlank() ? versionId : v.mcBase();
                break;
            }
        }
        final String queryMc = mc;
        app.showToast("正在检测更新…");
        Ui.async2(() -> {
            List<UpdateItem> upd = new ArrayList<>();
            ModrinthApi api = new ModrinthApi();
            for (Path f : files) {
                try {
                    String sha1 = sha1(f);
                    ModrinthApi.Version cur = api.versionByHash(sha1);
                    String loader = loaderOf(f.getFileName().toString());
                    List<ModrinthApi.Version> vs = api.versions(cur.projectId(), queryMc, loader);
                    ModrinthApi.Version latest = null;
                    for (ModrinthApi.Version x : vs) {
                        if (latest == null || x.datePublished() > latest.datePublished()) latest = x;
                    }
                    if (latest != null && latest.datePublished() > cur.datePublished()) {
                        ModrinthApi.File pf = latest.primaryFile();
                        if (pf != null) {
                            upd.add(new UpdateItem(f, cur.versionNumber(), latest.versionNumber(),
                                    pf.url(), pf.filename()));
                        }
                    }
                } catch (Exception ignored) {
                    // 非 Modrinth 来源文件（手装/其它源）跳过
                }
            }
            return upd;
        }, upd -> {
            if (upd.isEmpty()) {
                app.showToast("该目录下所有 Mod 均已是最新适配版本（Modrinth 来源）。");
                return;
            }
            showModUpdates(box, list, dir, upd);
        }, err -> Ui.error("检测更新失败", err));
    }

    /** Mod 更新结果内联：勾选更新，完成后恢复带滑块的列表。 */
    private void showModUpdates(VBox box, ListView<HBox> modList, Path dir, List<UpdateItem> items) {
        VBox updBox = new VBox(10);

        Label head = new Label("检测到 " + items.size() + " 个 Mod 有新版本");
        head.getStyleClass().add("inst-card-head");

        ListView<CheckBox> list = styledList();
        list.setPrefHeight(260);
        for (UpdateItem it : items) {
            list.getItems().add(updateRow(it.file().getFileName().toString(), it.newVer()));
        }
        VBox.setVgrow(list, Priority.ALWAYS);

        Button all = pill("全选", "ghost");
        all.setOnAction(e -> list.getItems().forEach(c -> c.setSelected(true)));
        Button none = pill("全不选", "ghost");
        none.setOnAction(e -> list.getItems().forEach(c -> c.setSelected(false)));
        Button update = pill("更新所选", "primary");
        update.setOnAction(e -> {
            List<UpdateItem> sel = new ArrayList<>();
            for (int i = 0; i < list.getItems().size(); i++) {
                if (list.getItems().get(i).isSelected()) sel.add(items.get(i));
            }
            if (sel.isEmpty()) {
                Ui.error("未选择", "请至少勾选一个要更新的 Mod。");
                return;
            }
            Ui.async2(() -> {
                int okc = 0;
                for (UpdateItem it : sel) {
                    try {
                        Path target = dir.resolve(it.newFilename());
                        // 实例内容更新统一走 Downloader：jar 必须过 ZIP 头 + CRC，坏包当场发现
                        boolean ok = com.jwh.launcher.download.Downloader.fetch(target, -1,
                                com.jwh.launcher.download.ArtifactProbe.Kind.of(target, -1),
                                it.newFilename(), null,
                                com.jwh.launcher.download.Downloader.Policy.of(60, 180), it.url());
                        if (ok) {
                            Files.deleteIfExists(it.file());
                            okc++;
                        }
                    } catch (Exception ignored) {
                    }
                }
                return okc;
            }, n -> {
                restoreModView(box, modList, dir);
                app.showToast("已更新 " + n + " 个 Mod（" + sel.size() + " 个勾选项中下载成功的）。启动游戏即可生效。");
            }, err -> Ui.error("更新失败", err));
        });
        Button back = pill("返回列表", "ghost");
        back.setOnAction(e -> restoreModView(box, modList, dir));

        updBox.getChildren().addAll(head, list, actions(all, none, update, back));
        VBox.setVgrow(updBox, Priority.ALWAYS);
        box.getChildren().setAll(updBox);
    }

    /** 恢复 Mod 列表视图（更新完成 / 返回列表后，保留滑块与卡片外观）。 */
    private void restoreModView(VBox box, ListView<HBox> modList, Path dir) {
        rebuildMods(modList, dir);
        fillModCard(box, modList, dir);
    }

    /** 删除勾选的 Mod（真实文件名从行内勾选框 userData 取；.jar 与 .jar.disabled 均可删）。 */
    private void deleteSelectedMods(ListView<HBox> list, Path dir) {
        List<String> sel = new ArrayList<>();
        for (HBox row : list.getItems()) {
            CheckBox cb = checkboxOf(row);
            if (cb != null && cb.isSelected() && cb.getUserData() != null) {
                sel.add((String) cb.getUserData());
            }
        }
        if (sel.isEmpty()) {
            Ui.error("未选择", "请先勾选要删除的 Mod（可勾选多个）。");
            return;
        }
        boolean go = Ui.confirm("删除所选",
                "确定删除勾选的 " + sel.size() + " 个 Mod？\n\n"
                        + String.join("\n", sel.stream().map(t -> "· " + t).toList()));
        if (!go) return;
        int okc = 0;
        for (String n : sel) {
            try {
                Files.deleteIfExists(dir.resolve(n));
                okc++;
            } catch (Exception ignored) {
            }
        }
        rebuildMods(list, dir);
        app.showToast("已删除 " + okc + " 个 Mod。");
    }

    private static CheckBox checkboxOf(HBox row) {
        for (var c : row.getChildren()) {
            if (c instanceof CheckBox cb) return cb;
        }
        return null;
    }

    private static HBox placeholderRow(String text) {
        CheckBox cb = placeholderBox(text);
        HBox row = new HBox(cb);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    /** 空态 / 异常提示行：两行弱化文案（标题 + 说明），隐藏勾选框。
     *  勾选框文本保留原始「（…：…）」串，删除逻辑按「（」开头自动跳过。 */
    private static CheckBox placeholderBox(String text) {
        CheckBox cb = new CheckBox(text);
        cb.getStyleClass().add("inst-ph");
        cb.setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        cb.setFocusTraversable(false);
        cb.setAlignment(Pos.CENTER_LEFT);
        cb.setMaxWidth(Double.MAX_VALUE);

        // 原始文案形如「（目录尚未创建：F:\...\mods）」，拆成标题与说明两行
        String t = text == null ? "" : text.trim();
        if (t.startsWith("（")) t = t.substring(1);
        if (t.endsWith("）")) t = t.substring(0, t.length() - 1);
        String title = t;
        String sub = "";
        int i = t.indexOf('：');
        if (i > 0) {
            title = t.substring(0, i);
            sub = t.substring(i + 1).trim();
        }

        Label tl = new Label(title);
        tl.getStyleClass().add("inst-ph-title");
        VBox box = new VBox(3, tl);
        box.setAlignment(Pos.CENTER_LEFT);

        if (!sub.isBlank()) {
            Label sl = new Label(sub);
            sl.getStyleClass().add("inst-ph-sub");
            sl.setMaxWidth(Double.MAX_VALUE);
            sl.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
            Tooltip.install(sl, new Tooltip(sub));
            box.getChildren().add(sl);
        }

        cb.setGraphic(box);
        return cb;
    }

    /** 更新列表行：文件名 + 箭头 + 新版胶囊（勾选框文本仍保留完整对比串）。 */
    private static CheckBox updateRow(String fileName, String newVer) {
        CheckBox cb = new CheckBox(fileName + "   →   " + newVer);
        cb.setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        cb.setSelected(true);
        cb.setFocusTraversable(false);

        Label nm = new Label(fileName);
        nm.getStyleClass().add("inst-name");
        nm.setMaxWidth(420);
        nm.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        Tooltip.install(nm, new Tooltip(fileName));

        Label arrow = new Label("→");
        arrow.getStyleClass().add("inst-file");

        Label ver = new Label("新版 " + newVer);
        ver.getStyleClass().addAll("inst-chip", "accent");

        HBox g = new HBox(8, nm, arrow, ver);
        g.setAlignment(Pos.CENTER_LEFT);
        cb.setGraphic(g);
        return cb;
    }

    /** 检测更新：逐文件按 SHA1 查 Modrinth，结果内联到该 Tab。 */
    private void checkUpdates(Path dir, String extCsv, VBox box, ListView<CheckBox> fileList) {
        List<Path> files = listFiles(dir, extCsv);
        if (files.isEmpty()) {
            app.showToast("该目录暂无文件。");
            return;
        }
        // 当前实例的纯游戏版本（更新查询用）
        String mc = versionId;
        for (var v : app.localVersions.scanVisible()) {
            if (v.id().equals(versionId)) {
                mc = v.mcBase() == null || v.mcBase().isBlank() ? versionId : v.mcBase();
                break;
            }
        }
        final String queryMc = mc;
        app.showToast("正在检测更新…");
        Ui.async2(() -> {
            List<UpdateItem> upd = new ArrayList<>();
            ModrinthApi api = new ModrinthApi();
            for (Path f : files) {
                try {
                    String sha1 = sha1(f);
                    ModrinthApi.Version cur = api.versionByHash(sha1);
                    String loader = loaderOf(f.getFileName().toString());
                    List<ModrinthApi.Version> vs = api.versions(cur.projectId(), queryMc, loader);
                    ModrinthApi.Version latest = null;
                    for (ModrinthApi.Version x : vs) {
                        if (latest == null || x.datePublished() > latest.datePublished()) latest = x;
                    }
                    if (latest != null && latest.datePublished() > cur.datePublished()) {
                        ModrinthApi.File pf = latest.primaryFile();
                        if (pf != null) {
                            upd.add(new UpdateItem(f, cur.versionNumber(), latest.versionNumber(),
                                    pf.url(), pf.filename()));
                        }
                    }
                } catch (Exception ignored) {
                    // 非 Modrinth 来源文件（手装/其它源）跳过
                }
            }
            return upd;
        }, upd -> {
            if (upd.isEmpty()) {
                app.showToast("该目录下所有内容均已是最新适配版本（Modrinth 来源）。");
                return;
            }
            showUpdateInline(box, fileList, dir, extCsv, upd);
        }, err -> Ui.error("检测更新失败", err));
    }

    /** 更新列表内联：把卡片内容替换为「勾选更新」视图，更新完/取消后恢复文件列表。 */
    private void showUpdateInline(VBox box, ListView<CheckBox> fileList, Path dir, String extCsv,
                                  List<UpdateItem> items) {
        VBox updBox = new VBox(10);

        Label head = new Label("检测到 " + items.size() + " 个内容有新版本");
        head.getStyleClass().add("inst-card-head");

        ListView<CheckBox> list = styledList();
        list.setPrefHeight(260);
        for (UpdateItem it : items) {
            list.getItems().add(updateRow(it.file().getFileName().toString(), it.newVer()));
        }
        VBox.setVgrow(list, Priority.ALWAYS);

        Button all = pill("全选", "ghost");
        all.setOnAction(e -> list.getItems().forEach(c -> c.setSelected(true)));
        Button none = pill("全不选", "ghost");
        none.setOnAction(e -> list.getItems().forEach(c -> c.setSelected(false)));
        Button update = pill("更新所选", "primary");
        update.setOnAction(e -> {
            List<UpdateItem> sel = new ArrayList<>();
            for (int i = 0; i < list.getItems().size(); i++) {
                if (list.getItems().get(i).isSelected()) sel.add(items.get(i));
            }
            if (sel.isEmpty()) {
                Ui.error("未选择", "请至少勾选一个要更新的内容。");
                return;
            }
            doUpdates(dir, extCsv, box, fileList, sel);
        });
        Button back = pill("返回列表", "ghost");
        back.setOnAction(e -> restoreFileView(box, fileList, dir, extCsv));

        updBox.getChildren().addAll(head, list, actions(all, none, update, back));
        VBox.setVgrow(updBox, Priority.ALWAYS);
        box.getChildren().setAll(updBox);
    }

    /** 恢复文件列表视图（更新完成 / 返回列表后，卡片外观不变）。 */
    private void restoreFileView(VBox box, ListView<CheckBox> fileList, Path dir, String extCsv) {
        fillFiles(fileList, dir, extCsv);
        fillFileCard(box, fileList, dir, extCsv);
    }

    /** 下载新版文件并替换旧文件（下载失败时保留旧文件），完成后恢复列表并 toast。 */
    private void doUpdates(Path dir, String extCsv, VBox box, ListView<CheckBox> fileList,
                           List<UpdateItem> sel) {
        Ui.async2(() -> {
            int okc = 0;
            for (UpdateItem it : sel) {
                try {
                    Path target = dir.resolve(it.newFilename());
                    // 实例内容更新统一走 Downloader：jar 必须过 ZIP 头 + CRC，坏包当场发现
                    boolean ok = com.jwh.launcher.download.Downloader.fetch(target, -1,
                            com.jwh.launcher.download.ArtifactProbe.Kind.of(target, -1),
                            it.newFilename(), null,
                            com.jwh.launcher.download.Downloader.Policy.of(60, 180), it.url());
                    if (ok) {
                        Files.deleteIfExists(it.file());
                        okc++;
                    }
                } catch (Exception ignored) {
                }
            }
            return okc;
        }, n -> {
            restoreFileView(box, fileList, dir, extCsv);
            app.showToast("已更新 " + n + " 个内容（" + sel.size() + " 个勾选项中下载成功的）。启动游戏即可生效。");
        }, err -> Ui.error("更新失败", err));
    }

    /** 加载器 Tab：检测该版本目录及 versions 下同系列的加载器版本；CheckBox 勾选多选删除。 */
    private Tab loaderTab() {
        ListView<CheckBox> list = styledList();
        list.getProperties().put("countLabel", countChip());

        // 条目文本 → 真实路径（用于删除）
        Map<String, Path> itemPath = new LinkedHashMap<>();
        List<CheckBox> items = new ArrayList<>();
        // 1) 版本目录里直接安装的加载器文件/目录
        if (Files.isDirectory(versionDir)) {
            try (var s = Files.list(versionDir)) {
                s.filter(p -> isLoaderEntry(p.getFileName().toString()))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .forEach(p -> {
                            String fname = p.getFileName().toString();
                            String kind = loaderKind(fname);
                            String text = "[" + kind + "] " + fname
                                    + (Files.isDirectory(p) ? "  （目录）" : "");
                            items.add(loaderRow(text, kind, fname,
                                    Files.isDirectory(p) ? "目录" : "文件"));
                            itemPath.put(text, p);
                        });
            } catch (Exception ignored) {
            }
        }
        // 2) versions 下与当前版本同系列的加载器版本目录（如 1.21.1-fabric-0.16.9）
        Path versionsRoot = Path.of(app.config.minecraftDir).resolve("versions");
        if (Files.isDirectory(versionsRoot)) {
            try (var vs = Files.list(versionsRoot)) {
                vs.filter(Files::isDirectory)
                        .filter(p -> p.getFileName().toString().startsWith(versionId + "-")
                                || p.getFileName().toString().startsWith(versionId + "_"))
                        .filter(p -> isLoaderEntry(p.getFileName().toString()))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .forEach(p -> {
                            String fname = p.getFileName().toString();
                            String kind = loaderKind(fname);
                            String text = "[" + kind + "] " + fname + "  （独立版本目录）";
                            items.add(loaderRow(text, kind, fname, "独立版本目录"));
                            itemPath.put(text, p);
                        });
            } catch (Exception ignored) {
            }
        }

        if (items.isEmpty()) {
            list.getItems().add(placeholderBox("（未检测到加载器，当前为原版：加载器请到「下载中心 → 游戏版本」选择版本与加载器安装）"));
            updateCount(list, "未检测到加载器");
        } else {
            list.getItems().setAll(items);
            updateCount(list, items.size() + " 项");
        }

        Button update = pill("检测更新", "ghost");
        update.setOnAction(e -> app.showToast(
                "加载器的新版本请在「下载中心 → 游戏版本 → 选择版本与加载器」重新安装；旧版可在此处勾选删除。"));

        Button delete = pill("删除所选", "danger");
        delete.setOnAction(e -> deleteLoaderSelected(list, itemPath));

        Button open = pill("打开文件夹", "ghost");
        open.setOnAction(e -> openDir(versionDir));

        VBox card = new VBox(10);
        card.getStyleClass().add("inst-card");
        card.getChildren().addAll(headRow(versionDir, list), list, actions(update, delete, open),
                hint("勾选要删除的加载器（可勾选多个）；删除目录不可恢复，请谨慎。加载器的新版本请到「下载中心」重新安装。"));
        VBox.setVgrow(list, Priority.ALWAYS);
        return new Tab("加载器", card);
    }

    /** 加载器行：文件名 + 位置类型标签（类型已体现在页头，不再逐行重复；勾选框保留原文本供删除定位）。 */
    private static CheckBox loaderRow(String text, String kind, String name, String trailing) {
        CheckBox cb = new CheckBox(text);
        cb.setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        cb.setFocusTraversable(false);

        Label nm = new Label(name);
        nm.getStyleClass().add("inst-name");
        nm.setMaxWidth(Double.MAX_VALUE);
        nm.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        Tooltip.install(nm, new Tooltip(name));

        HBox g = new HBox(10, nm);
        g.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(nm, Priority.ALWAYS);
        if (trailing != null && !trailing.isBlank()) {
            Label tr = new Label(trailing);
            tr.getStyleClass().add("inst-badge");
            g.getChildren().add(tr);
        }
        cb.setGraphic(g);
        cb.setAlignment(Pos.CENTER_LEFT);
        cb.setMaxWidth(Double.MAX_VALUE);
        return cb;
    }

    // ---------- 存档 Tab（导出 / 导入） ----------

    /** 存档 Tab：列出 saves 目录下的世界文件夹（勾选多选导出为 zip），支持导入 zip 存档。 */
    private Tab saveTab() {
        Path dir = versionDir.resolve("saves");
        ListView<CheckBox> list = styledList();
        list.getProperties().put("countLabel", countChip());
        fillSaves(list, dir);

        Button export = pill("导出所选", "primary");
        export.setOnAction(e -> exportSaves(dir, list));

        Button imp = pill("导入存档", "ghost");
        imp.setOnAction(e -> importSaves(dir, list));

        Button open = pill("打开文件夹", "ghost");
        open.setOnAction(e -> openDir(dir));

        VBox card = new VBox(10);
        card.getStyleClass().add("inst-card");
        card.getChildren().addAll(headRow(dir, list), list, actions(export, imp, open),
                hint("勾选要导出的存档（可勾选多个），导出为一个 zip 备份包；"
                        + "「导入存档」选择 zip 包解压到本实例存档目录（兼容本启动器导出包与常见备份包结构）。"));
        VBox.setVgrow(list, Priority.ALWAYS);
        return new Tab("存档", card);
    }

    /** 填充存档列表（saves 目录下的世界文件夹，名称 + 占用大小）。
     *  大小统计在后台进行：大存档目录文件多，同步统计会卡住界面（表现为点击未响应）。 */
    private static void fillSaves(ListView<CheckBox> list, Path dir) {
        Ui.async2(() -> {
            if (!Files.isDirectory(dir)) return null;
            List<Object[]> rows = new ArrayList<>(); // {name, size}
            try (var s = Files.list(dir)) {
                for (Path w : s.filter(Files::isDirectory)
                        .sorted(Comparator.comparing(p -> p.getFileName().toString(), String.CASE_INSENSITIVE_ORDER))
                        .toList()) {
                    rows.add(new Object[]{w.getFileName().toString(), dirSize(w)});
                }
            }
            return rows;
        }, rows -> {
            if (rows == null) {
                list.getItems().setAll(placeholderBox("（存档文件夹还没创建：进入游戏创建一个世界后就会出现在这里）"));
                updateCount(list, "目录未创建");
                return;
            }
            if (rows.isEmpty()) {
                list.getItems().setAll(placeholderBox("（还没有存档：进入游戏创建世界后会自动出现在这里）"));
                updateCount(list, "0 个存档");
                return;
            }
            List<CheckBox> cbs = new ArrayList<>();
            for (Object[] row : rows) {
                cbs.add(saveRow((String) row[0], (Long) row[1]));
            }
            list.getItems().setAll(cbs);
            updateCount(list, rows.size() + " 个存档");
        }, e -> {
            list.getItems().setAll(placeholderBox("（读取失败：" + e.getMessage() + "）"));
            updateCount(list, "读取失败");
        });
    }

    /** 存档行：世界名 + 体积胶囊（勾选框文本保留「名 · 大小」，userData 存世界名）。 */
    private static CheckBox saveRow(String name, long size) {
        CheckBox cb = new CheckBox(name + "  ·  " + formatSize(size));
        cb.setUserData(name);
        cb.setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        cb.setFocusTraversable(false);

        ImageView iv = new ImageView(Ui.CRAFTING_TABLE);
        iv.setFitWidth(40);
        iv.setFitHeight(40);
        iv.setPreserveRatio(true);
        iv.setSmooth(true);
        iv.setClip(roundClip(40, 12));

        Label nm = new Label(name);
        nm.getStyleClass().add("inst-name");
        nm.setMaxWidth(Double.MAX_VALUE);
        nm.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        Tooltip.install(nm, new Tooltip(name));

        Label sz = new Label(formatSize(size));
        sz.getStyleClass().add("inst-badge");

        javafx.scene.layout.Region spacer = new javafx.scene.layout.Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox.setHgrow(nm, Priority.ALWAYS);

        HBox g = new HBox(12, iv, nm, spacer, sz);
        g.setAlignment(Pos.CENTER_LEFT);
        cb.setGraphic(g);
        cb.setAlignment(Pos.CENTER_LEFT);
        cb.setMaxWidth(Double.MAX_VALUE);
        return cb;
    }

    /** 导出勾选的存档世界为 zip（选择保存位置；后台打包，完成后 toast）。 */
    private void exportSaves(Path dir, ListView<CheckBox> list) {
        List<String> sel = new ArrayList<>();
        for (CheckBox cb : list.getItems()) {
            if (cb.isSelected() && cb.getUserData() != null) sel.add((String) cb.getUserData());
        }
        if (sel.isEmpty()) {
            Ui.error("未选择", "请先勾选要导出的存档（可勾选多个）。");
            return;
        }
        FileChooser fc = new FileChooser();
        fc.setTitle("导出存档（" + sel.size() + " 个）");
        Path init = Files.isDirectory(dir) ? dir : versionDir;
        try {
            fc.setInitialDirectory(init.toFile());
        } catch (Exception ignored) {
        }
        fc.setInitialFileName(sel.size() == 1 ? sel.get(0) + ".zip" : "saves-backup.zip");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("存档压缩包", "*.zip"));
        File f = fc.showSaveDialog(null);
        if (f == null) return;
        String target = f.getPath().toLowerCase().endsWith(".zip") ? f.getPath() : f.getPath() + ".zip";
        final String targetPath = target;
        app.showToast("正在导出…");
        Ui.async2(() -> {
            Path out = Path.of(targetPath);
            zipWorlds(out, dir, sel);
            return out.toFile().length();
        }, size -> {
            app.showToast("已导出 " + sel.size() + " 个存档：" + targetPath + "（" + formatSize(size) + "）");
        }, err -> Ui.error("导出失败", err));
    }

    /** 把多个世界文件夹打包为 zip（条目顶层 = 世界名，导入时可原样解压到 saves）。 */
    private static void zipWorlds(Path out, Path savesDir, List<String> names) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {
            for (String name : names) {
                Path root = savesDir.resolve(name);
                if (!Files.isDirectory(root)) continue;
                try (var w = Files.walk(root)) {
                    List<Path> paths = w.sorted(Comparator.comparingInt(Path::getNameCount)).toList();
                    for (Path p : paths) {
                        String rel = root.relativize(p).toString().replace('\\', '/');
                        String entry = name + (rel.isEmpty() ? "" : "/" + rel);
                        if (Files.isDirectory(p)) {
                            zos.putNextEntry(new ZipEntry(entry + "/"));
                            zos.closeEntry();
                        } else {
                            zos.putNextEntry(new ZipEntry(entry));
                            Files.copy(p, zos);
                            zos.closeEntry();
                        }
                    }
                }
            }
        }
    }

    /** 导入存档 zip（后台解压，完成后刷新列表）。兼容：本启动器导出包 / 套层目录 / 单世界散文件包。 */
    private void importSaves(Path dir, ListView<CheckBox> list) {
        FileChooser fc = new FileChooser();
        fc.setTitle("导入存档");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("存档压缩包", "*.zip"));
        File f = fc.showOpenDialog(null);
        if (f == null) return;
        final Path zip = f.toPath();
        app.showToast("正在导入…");
        Ui.async2(() -> {
            if (!Files.isDirectory(dir)) Files.createDirectories(dir);
            Path tmp = Files.createTempDirectory("jwh-save-import");
            try {
                ModpackImporter.unzip(zip, tmp); // 防路径穿越解压
                Path root = ModpackImporter.detectRoot(tmp);
                if (Files.isRegularFile(root.resolve("level.dat"))) {
                    // 单世界散文件包（无世界文件夹包裹）：放入以 zip 基名命名的世界目录
                    String base = zip.getFileName().toString();
                    if (base.toLowerCase().endsWith(".zip")) base = base.substring(0, base.length() - 4);
                    Path world = dir.resolve(base);
                    Files.createDirectories(world);
                    try (var s = Files.list(root)) {
                        for (Path p : s.toList()) {
                            Path dst = world.resolve(p.getFileName().toString()).normalize();
                            if (!dst.startsWith(world)) throw new java.io.IOException("非法路径条目");
                            Files.move(p, dst, StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                } else {
                    ModpackImporter.mergeInto(root, dir);
                }
                return 0;
            } finally {
                ModpackImporter.deleteRecursively(tmp);
            }
        }, n -> {
            fillSaves(list, dir);
            app.showToast("导入完成。新存档已出现在列表中，启动游戏即可看到。");
        }, err -> Ui.error("导入失败", err));
    }

    /** 目录占用大小（递归统计所有文件字节数）。 */
    private static long dirSize(Path dir) {
        try (var w = Files.walk(dir)) {
            return w.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (Exception ignored) {
                    return 0L;
                }
            }).sum();
        } catch (Exception ignored) {
            return 0L;
        }
    }

    /** 人类可读大小。 */
    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    /** 删除勾选的文件（CheckBox 多选；危险操作仍弹窗确认，完成后 toast）。 */
    private void deleteSelected(ListView<CheckBox> list, Path dir, String extCsv) {
        List<String> sel = new ArrayList<>();
        for (CheckBox cb : list.getItems()) {
            if (cb.isSelected() && !cb.getText().startsWith("（")) sel.add(cb.getText());
        }
        if (sel.isEmpty()) {
            Ui.error("未选择", "请先勾选要删除的文件（可勾选多个）。");
            return;
        }
        boolean go = Ui.confirm("删除所选",
                "确定删除勾选的 " + sel.size() + " 个文件？\n\n"
                        + String.join("\n", sel.stream().map(t -> "· " + t).toList()));
        if (!go) return;
        int okc = 0;
        for (String n : sel) {
            try {
                Files.deleteIfExists(dir.resolve(n));
                okc++;
            } catch (Exception ignored) {
            }
        }
        fillFiles(list, dir, extCsv);
        app.showToast("已删除 " + okc + " 个文件。");
    }

    /** 删除勾选的加载器（文件或目录，目录递归删除）。 */
    private void deleteLoaderSelected(ListView<CheckBox> list, Map<String, Path> itemPath) {
        List<String> sel = new ArrayList<>();
        for (CheckBox cb : list.getItems()) {
            if (cb.isSelected() && !cb.getText().startsWith("（")) sel.add(cb.getText());
        }
        if (sel.isEmpty()) {
            Ui.error("未选择", "请先勾选要删除的加载器（可勾选多个）。");
            return;
        }
        boolean go = Ui.confirm("删除所选",
                "确定删除勾选的 " + sel.size() + " 个加载器？目录会连同内容一起删除，不可恢复。\n\n"
                        + String.join("\n", sel.stream().map(t -> "· " + t).toList()));
        if (!go) return;
        int okc = 0;
        for (String n : sel) {
            Path p = itemPath.get(n);
            if (p == null) continue;
            try {
                if (Files.isDirectory(p)) {
                    try (var w = Files.walk(p)) {
                        w.sorted(Comparator.reverseOrder()).forEach(pp -> {
                            try {
                                Files.deleteIfExists(pp);
                            } catch (Exception ignored) {
                            }
                        });
                    }
                } else {
                    Files.deleteIfExists(p);
                }
                okc++;
            } catch (Exception ignored) {
            }
        }
        app.showToast("已删除 " + okc + " 个加载器。加载器列表已变化，请点「< 返回」后重新进入查看。");
    }

    private static List<Path> listFiles(Path dir, String extCsv) {
        List<Path> out = new ArrayList<>();
        try {
            if (!Files.isDirectory(dir)) return out;
            try (var s = Files.list(dir)) {
                s.filter(p -> matchesExt(p.getFileName().toString(), extCsv))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .forEach(out::add);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void fillFiles(ListView<CheckBox> list, Path dir, String extCsv) {
        try {
            if (!Files.isDirectory(dir)) {
                list.getItems().setAll(placeholderBox("（这个文件夹还没创建：把 zip / jar 拖进窗口，或到「下载中心」安装内容后自动生成）"));
                updateCount(list, "目录未创建");
                return;
            }
            List<String> names;
            try (var s = Files.list(dir)) {
                names = s.map(p -> p.getFileName().toString())
                        .filter(n -> matchesExt(n, extCsv))
                        .sorted(String::compareToIgnoreCase)
                        .collect(Collectors.toList());
            }
            if (names.isEmpty()) {
                list.getItems().setAll(placeholderBox("（这个文件夹还是空的：把 zip / jar 拖进窗口即可安装）"));
                updateCount(list, "0 个文件");
            } else {
                List<CheckBox> cbs = new ArrayList<>();
                for (String n : names) {
                    cbs.add(packRow(n, dir.resolve(n)));
                }
                list.getItems().setAll(cbs);
                updateCount(list, names.size() + " 个文件");
                enrichPackIcons(cbs, dir);
            }
        } catch (Exception e) {
            list.getItems().setAll(placeholderBox("（读取失败：" + e.getMessage() + "）"));
            updateCount(list, "读取失败");
        }
    }

    /** 资源包 / 光影包行：勾选框 + 包图标（先草方块占位，后台回填 pack.png / 官网图）+ 名称 + 体积。 */
    private static CheckBox packRow(String name, Path file) {
        CheckBox cb = new CheckBox(name);
        cb.setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        cb.setFocusTraversable(false);

        ImageView iv = new ImageView(Ui.GRASS_BLOCK);
        iv.setFitWidth(40);
        iv.setFitHeight(40);
        iv.setPreserveRatio(true);
        iv.setSmooth(true);
        iv.setClip(roundClip(40, 12));

        Label nm = new Label(name);
        nm.getStyleClass().add("inst-name");
        nm.setMaxWidth(Double.MAX_VALUE);
        nm.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        Tooltip.install(nm, new Tooltip(name));

        Label sz = new Label(fileSizeText(file));
        sz.getStyleClass().add("inst-file");

        VBox text = new VBox(3, nm, sz);
        text.setAlignment(Pos.CENTER_LEFT);
        HBox g = new HBox(12, iv, text);
        g.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(text, Priority.ALWAYS);
        cb.setGraphic(g);
        cb.setAlignment(Pos.CENTER_LEFT);
        cb.setMaxWidth(Double.MAX_VALUE);
        cb.getProperties().put("packIcon", iv);
        return cb;
    }

    /** 文件体积（读不到时留空，不打断列表）。 */
    private static String fileSizeText(Path f) {
        try {
            return formatSize(Files.size(f));
        } catch (Exception e) {
            return "";
        }
    }

    /** 包图标解析结果：本地 zip 内图（优先） + 官网项目图标 URL（兜底）。 */
    private record PackIcons(Map<String, Image> local, Map<String, String> urls) {
    }

    /** 批量回填资源包/光影包图标：先各自从 zip 抽 pack.png；
     *  抽不到的（多数光影包本身不带预览图）整批查一次 Modrinth 拿项目图标，避免逐个联网。 */
    private static void enrichPackIcons(List<CheckBox> cbs, Path dir) {
        if (cbs.isEmpty()) return;
        Ui.async2(() -> {
            Map<String, Image> local = new LinkedHashMap<>();
            List<String> missing = new ArrayList<>();
            for (CheckBox cb : cbs) {
                String n = cb.getText();
                if (n == null || n.isBlank()) continue;
                Image img = packIcon(dir.resolve(n));
                if (img != null) local.put(n, img);
                else missing.add(n);
            }
            return new PackIcons(local, packIconUrls(dir, missing));
        }, icons -> {
            if (icons == null) return;
            for (CheckBox cb : cbs) {
                Object g = cb.getProperties().get("packIcon");
                if (!(g instanceof ImageView iv)) continue;
                String n = cb.getText();
                Image img = icons.local().get(n);
                if (img != null) {
                    iv.setImage(img);
                    continue;
                }
                String url = icons.urls().get(n);
                if (url == null || url.isBlank()) continue;
                Image cached = IconCache.cached(url, 96);
                if (cached != null) {
                    iv.setImage(cached);
                } else {
                    IconCache.ensure(url, 96, iv::setImage);
                }
            }
        }, err -> {
        });
    }

    /** 按 SHA1 批量查 Modrinth 项目图标（结果落盘，第二次进页面直接命中）。 */
    private static Map<String, String> packIconUrls(Path dir, List<String> files) {
        Map<String, String> out = new LinkedHashMap<>();
        if (files.isEmpty()) return out;
        loadPackMeta();
        Map<String, String> hashToFile = new LinkedHashMap<>();
        List<String> ask = new ArrayList<>();
        for (String fn : files) {
            String key = cacheKey(dir.resolve(fn), fn);
            String known = PACK_META_URL.get(key);
            if (known != null) {
                out.put(fn, known);
                continue;
            }
            try {
                hashToFile.put(sha1(dir.resolve(fn)), fn);
                ask.add(fn);
            } catch (Exception ignored) {
            }
        }
        if (hashToFile.isEmpty()) return out;
        try {
            ModrinthApi api = new ModrinthApi();
            Map<String, ModrinthApi.Version> vers = api.versionsByHashes(new ArrayList<>(hashToFile.keySet()));
            Set<String> pids = new java.util.LinkedHashSet<>();
            Map<String, String> fileToProject = new LinkedHashMap<>();
            for (var e : vers.entrySet()) {
                String fn = hashToFile.get(e.getKey());
                String pid = e.getValue().projectId();
                if (fn == null || pid == null || pid.isBlank()) continue;
                fileToProject.put(fn, pid);
                pids.add(pid);
            }
            if (!pids.isEmpty()) {
                Map<String, ModrinthApi.Project> projects = api.projects(new ArrayList<>(pids));
                for (var e : fileToProject.entrySet()) {
                    ModrinthApi.Project p = projects.get(e.getValue());
                    if (p == null || p.iconUrl() == null || p.iconUrl().isBlank()) continue;
                    out.put(e.getKey(), p.iconUrl());
                }
                savePackMeta(dir, ask, out);
            }
        } catch (Exception ignored) {
            // 网络失败：保持占位图标，下次进页面再试
        }
        return out;
    }

    /** 读资源包/光影包图标 URL 磁盘缓存（只读一次）。 */
    private static synchronized void loadPackMeta() {
        if (packMetaLoaded) return;
        packMetaLoaded = true;
        if (!Files.isRegularFile(PACK_META_FILE)) return;
        try {
            for (String line : Files.readAllLines(PACK_META_FILE, StandardCharsets.UTF_8)) {
                String[] p = line.split("\t", -1);
                if (p.length >= 2 && !p[0].isBlank()) PACK_META_URL.put(p[0], p[1]);
            }
        } catch (Exception ignored) {
        }
    }

    private static synchronized void savePackMeta(Path dir, List<String> files, Map<String, String> found) {
        for (String fn : files) {
            String url = found.get(fn);
            if (url == null) continue;
            PACK_META_URL.put(cacheKey(dir.resolve(fn), fn), url);
        }
        try {
            Files.createDirectories(PACK_META_FILE.getParent());
            StringBuilder sb = new StringBuilder();
            for (var e : PACK_META_URL.entrySet()) {
                sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            Files.writeString(PACK_META_FILE, sb.toString(), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    /** 抽资源包/光影包图标：优先 zip 内 pack.png，其次包根目录的预览图；结果落盘缓存复用。 */
    private static Image packIcon(Path file) {
        String key = cacheKey(file, file.getFileName().toString());
        Path cache = PACK_ICON_DIR.resolve(sha1Hex(key) + ".png");
        try {
            if (Files.isRegularFile(cache)) {
                Image cached = new Image(cache.toUri().toString(), 96, 96, true, true);
                if (!cached.isError()) return cached;
            }
        } catch (Exception ignored) {
        }
        byte[] png = null;
        try (ZipFile zip = new ZipFile(file.toFile())) {
            ZipEntry pack = zip.getEntry("pack.png");
            if (pack != null) png = zip.getInputStream(pack).readAllBytes();
            if (png == null) {
                for (var en = zip.entries(); en.hasMoreElements(); ) {
                    ZipEntry e = en.nextElement();
                    String low = e.getName().toLowerCase();
                    if (e.isDirectory() || !low.endsWith(".png")) continue;
                    boolean rootLevel = low.indexOf('/') < 0;
                    if (rootLevel || low.contains("pack") || low.contains("preview")
                            || low.contains("screenshot")) {
                        png = zip.getInputStream(e).readAllBytes();
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
            return null; // 非 zip / 读不动：保持占位图标
        }
        if (png == null || png.length == 0) return null;
        try {
            Files.createDirectories(PACK_ICON_DIR);
            Files.write(cache, png);
        } catch (Exception ignored) {
        }
        Image img = new Image(new java.io.ByteArrayInputStream(png), 96, 96, true, true);
        return img.isError() ? null : img;
    }

    private static String sha1Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private static boolean matchesExt(String name, String extCsv) {
        String low = name.toLowerCase();
        for (String ext : extCsv.split(",")) {
            if (low.endsWith("." + ext.trim())) return true;
        }
        return false;
    }

    private static boolean isLoaderEntry(String name) {
        String low = name.toLowerCase();
        return low.contains("fabric") || low.contains("forge") || low.contains("neoforge")
                || low.contains("quilt") || low.contains("loader");
    }

    private static String loaderKind(String name) {
        String low = name.toLowerCase();
        if (low.contains("neoforge")) return "NeoForge";
        if (low.contains("fabric")) return "Fabric";
        if (low.contains("forge")) return "Forge";
        if (low.contains("quilt")) return "Quilt";
        return "其它";
    }

    /** 从文件名推断加载器（更新查询用；无则不限）。 */
    private static String loaderOf(String filename) {
        String low = filename.toLowerCase();
        if (low.contains("neoforge")) return "neoforge";
        if (low.contains("fabric")) return "fabric";
        if (low.contains("forge")) return "forge";
        if (low.contains("quilt")) return "quilt";
        return null;
    }

    /** 计算文件 SHA1（Modrinth 文件哈希索引用）。 */
    private static String sha1(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        try (var in = Files.newInputStream(p)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static void openDir(Path dir) {
        try {
            if (!Files.isDirectory(dir)) {
                Files.createDirectories(dir);
            }
            Desktop.getDesktop().open(dir.toFile());
        } catch (Exception e) {
            Ui.error("打开文件夹失败", e);
        }
    }
}
