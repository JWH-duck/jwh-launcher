package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import com.jwh.launcher.download.ContentService;
import com.jwh.launcher.download.CurseForgeApi;
import com.jwh.launcher.download.IconCache;
import com.jwh.launcher.download.ModrinthApi;
import com.jwh.launcher.util.CurseForgeKey;
import com.jwh.launcher.util.ModNames;
import com.jwh.launcher.util.Zh;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.Tab;
import javafx.scene.control.TextField;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 通用 Modrinth 搜索下载 Tab（Mod / 光影加载器 / 光影包 / 材质包 复用）。
 */
public class ModrinthTab {

    public enum Type {
        MOD("mod", "Mod 模组", true),
        LOADER("mod", "光影加载器", true),
        SHADER("shader", "光影包", false),
        RESOURCEPACK("resourcepack", "材质包", false);

        public final String facet;
        public final String label;
        public final boolean loaderFilter;

        Type(String facet, String label, boolean loaderFilter) {
            this.facet = facet;
            this.label = label;
            this.loaderFilter = loaderFilter;
        }
    }

    private final LauncherApp app;
    private final Type type;
    private final ProgressSink sink;
    private final ModrinthApi api = new ModrinthApi();
    /** 列表卡片统一锁定高度（px）：一行两张等高，描述超出两行截断，不再随文案长短伸缩。 */
    private static final double CARD_HEIGHT = 96;
    /** 当前搜索结果（双列网格数据源）。 */
    private final List<ModrinthApi.Hit> items = new ArrayList<>();
    /** 双列卡片网格容器（ScrollPane 内竖向滚动）：两列各占 50%，以中线为界左右严格等宽。 */
    private final GridPane grid = new GridPane();
    private final TextField searchBox = new TextField();
    private final ComboBox<String> versionBox = new ComboBox<>();
    private final ComboBox<String> sourceBox = new ComboBox<>();
    private final ComboBox<String> sortBox = new ComboBox<>();
    private final Button searchBtn = new Button("搜索");
    private final Button refreshBtn = new Button("刷新");
    /** 版本下拉的 id → 显示名（通用：加载器实例显示 "1.21.1 · NeoForge 21.1.265"）。 */
    private final java.util.Map<String, String> displayNames = new java.util.HashMap<>();
    /** 版本下拉的 id → 纯游戏版本（neoforge-21.1.265 → 1.21.1，供搜索 API 使用）。 */
    private final java.util.Map<String, String> mcBases = new java.util.HashMap<>();
    /** 版本下拉的 id → Modrinth 加载器参数（目标版本自带加载器类别，无需单独选择）。 */
    private final java.util.Map<String, String> loaderOf = new java.util.HashMap<>();

    private final java.util.function.Consumer<com.jwh.launcher.util.Http.DownloadControl> attachCtrl;
    private final Runnable detachCtrl;

    public ModrinthTab(LauncherApp app, Type type, ProgressSink sink,
                       java.util.function.Consumer<com.jwh.launcher.util.Http.DownloadControl> attachCtrl,
                       Runnable detachCtrl) {
        this.app = app;
        this.type = type;
        this.sink = sink;
        this.attachCtrl = attachCtrl;
        this.detachCtrl = detachCtrl;
    }

    /** 真实字节进度控制：onBytes 回调自动转进度弹窗（后台线程安全），支持取消。 */
    private com.jwh.launcher.util.Http.DownloadControl bytesControl(long totalSize) {
        com.jwh.launcher.util.Http.CancelFlag flag = new com.jwh.launcher.util.Http.CancelFlag();
        return new com.jwh.launcher.util.Http.DownloadControl() {
            @Override
            public void onBytes(long bytes) {
                double frac = totalSize > 0
                        ? Math.min(1.0, (double) bytes / totalSize)
                        : Double.NaN;
                sink.progress(frac);
            }

            @Override
            public boolean isCancelled() {
                return flag.isCancelled();
            }
        };
    }

    /** 下载结束统一处理：detach 取消按钮；被取消时显示「已取消」而非错误弹窗。 */
    private boolean endDownload(com.jwh.launcher.util.Http.DownloadControl ctl, Runnable onDone) {
        detachCtrl.run();
        restoreBusyBtn();
        if (ctl != null && ctl.isCancelled()) {
            sink.progress(0);
            sink.message("已取消");
            return true;
        }
        onDone.run();
        return false;
    }

    /** 详情页下载按钮：下载期间禁用并改文案，作为「点了有反应」的第一层可见反馈。 */
    private Button busyBtn;

    private void markBusy(Button btn, String text) {
        if (btn == null) return;
        busyBtn = btn;
        btn.setDisable(true);
        btn.setText(text);
    }

    private void restoreBusyBtn() {
        Button b = busyBtn;
        if (b == null) return;
        busyBtn = null;
        javafx.application.Platform.runLater(() -> {
            b.setDisable(false);
            b.setText("下载");
        });
    }

    public Tab asTab() {
        boolean modLike = gridLike();
        VBox box = new VBox(10);
        box.setPadding(new Insets(12));

        // 目标版本（本地已装实例，通用：加载器实例显示合并名，被继承的原版隐藏）
        versionBox.setPromptText("目标安装版本（必选）");
        versionBox.setPrefWidth(280);
        versionBox.setCellFactory(c -> new ListCell<>() {
            @Override
            protected void updateItem(String id, boolean empty) {
                super.updateItem(id, empty);
                setText(empty || id == null ? null : displayNames.getOrDefault(id, id));
            }
        });
        versionBox.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(String id, boolean empty) {
                super.updateItem(id, empty);
                setText(empty || id == null ? null : displayNames.getOrDefault(id, id));
            }
        });

        // 数据源
        sourceBox.getItems().addAll("Modrinth", "CurseForge");
        sourceBox.getSelectionModel().selectFirst();
        sourceBox.setPrefWidth(150);
        sourceBox.setOnAction(e -> {
            boolean cf = "CurseForge".equals(sourceBox.getValue());
            searchBox.setPromptText(cf ? "搜索模组/材质包（CurseForge）" : searchPrompt());
        });

        searchBox.setPromptText(searchPrompt());
        HBox.setHgrow(searchBox, Priority.ALWAYS);

        // 排序下拉（仅 Mod 新样式使用）
        sortBox.getItems().addAll("下载量·高到低", "下载量·低到高", "名称 A–Z");
        sortBox.getSelectionModel().selectFirst();
        sortBox.setPrefWidth(150);

        // 双列卡片网格：ScrollPane 内竖向滚动，横向不滚
        grid.setStyle("-fx-background-color:transparent;");
        grid.setHgap(8);
        grid.setVgap(10);
        ColumnConstraints col = new ColumnConstraints();
        col.setPercentWidth(50);
        col.setHgrow(Priority.ALWAYS);
        col.setFillWidth(true);
        grid.getColumnConstraints().setAll(col, col);
        ScrollPane scroll = new ScrollPane(grid);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        scroll.setStyle("-fx-background-color:transparent; -fx-background:" + Ui.PANEL + ";");
        VBox.setVgrow(scroll, Priority.ALWAYS);

        if (modLike) {
            sourceBox.getStyleClass().addAll("jwh-capsule", "jwh-capsule-plain");
            versionBox.getStyleClass().addAll("jwh-capsule", "jwh-capsule-plain");
            sortBox.getStyleClass().addAll("jwh-capsule", "jwh-capsule-plain");
            searchBox.getStyleClass().add("jwh-search");

            // 搜索框：放大镜内嵌深色胶囊
            javafx.scene.shape.Circle lens = new javafx.scene.shape.Circle(9, 9, 5.5);
            lens.setFill(null);
            lens.setStroke(javafx.scene.paint.Color.rgb(255, 255, 255, 0.75));
            lens.setStrokeWidth(1.4);
            javafx.scene.shape.Line handle = new javafx.scene.shape.Line(12.6, 12.6, 16.0, 16.0);
            handle.setStroke(javafx.scene.paint.Color.rgb(255, 255, 255, 0.75));
            handle.setStrokeWidth(1.4);
            javafx.scene.layout.Pane glyph = new javafx.scene.layout.Pane(lens, handle);
            glyph.setPrefSize(18, 18);
            glyph.setMinSize(18, 18);
            glyph.setMaxSize(18, 18);
            HBox searchWrap = new HBox(8, glyph, searchBox);
            searchWrap.setAlignment(Pos.CENTER_LEFT);
            searchWrap.getStyleClass().add("jwh-search-wrap");
            HBox.setHgrow(searchBox, Priority.ALWAYS);
            HBox.setHgrow(searchWrap, Priority.ALWAYS);

            HBox filterBar = new HBox(10);
            filterBar.setAlignment(Pos.CENTER_LEFT);
            filterBar.getChildren().addAll(sourceBox, versionBox, searchWrap, sortBox);
            searchBox.setOnAction(e -> search());
            sortBox.setOnAction(e -> { applySort(); rebuildGrid(); });
            box.getChildren().addAll(filterBar, scroll);
        } else {
            searchBox.setStyle("-fx-prompt-text-fill:rgba(255,255,255,0.55);");
            searchBtn.setStyle("-fx-background-color:" + Ui.ACCENT + "; -fx-text-fill:white;");
            refreshBtn.setStyle("-fx-text-fill:" + Ui.TEXT + ";");

            HBox top = new HBox(8);
            top.setAlignment(Pos.CENTER_LEFT);
            top.getChildren().addAll(new Label("数据源："), sourceBox,
                    new Label("目标版本："), versionBox);
            HBox.setHgrow(versionBox, Priority.ALWAYS);
            HBox searchRow = new HBox(8);
            searchRow.setAlignment(Pos.CENTER_LEFT);
            searchRow.getChildren().addAll(searchBox, searchBtn, refreshBtn);

            searchBtn.setOnAction(e -> search());
            searchBox.setOnAction(e -> search());
            refreshBtn.setOnAction(e -> {
                refreshVersions();
                IconCache.resetFailures();
                search();
            });
            box.getChildren().addAll(top, searchRow, scroll);
        }

        Tab tab = new Tab(type.label, box);
        // 进入下载界面第一时间自动加载热门列表，无需手动点搜索
        tab.selectedProperty().addListener((obs, was, now) -> {
            if (Boolean.TRUE.equals(now) && items.isEmpty()) {
                refreshVersions();
                search();
            }
        });
        return tab;
    }

    /** 重建双列网格：两列各占 50% 宽度，以中线为界左右严格等宽；落单的最后一张占左列，右列留空。 */
    private void rebuildGrid() {
        grid.getChildren().clear();
        for (int i = 0; i < items.size(); i++) {
            StackPane card = cardNode(items.get(i));
            GridPane.setHgrow(card, Priority.ALWAYS);
            GridPane.setFillWidth(card, true);
            grid.add(card, i % 2, i / 2);
        }
    }

    /** 一张结果卡片：背景为固定尺寸的 StackPane（高度锁死，不被文案撑高），内部图标+信息叠放其上。两列等宽、统一固定高度。 */
    private StackPane cardNode(ModrinthApi.Hit h) {
        if (gridLike()) return modCard(h);
        StackPane card = new StackPane();
        card.setPadding(new Insets(10));
        card.setStyle("-fx-background-color:" + Ui.PANEL + "; -fx-background-radius:10; -fx-border-radius:10;"
                + "-fx-border-color:" + Ui.BORDER + "; -fx-border-width:1;");
        card.setMinWidth(0);
        card.setPrefWidth(0);
        card.setMaxWidth(Double.MAX_VALUE);
        // 背景层高度锁死为统一值：StackPane 固定尺寸后不随内部文案行数伸缩
        card.setMinHeight(CARD_HEIGHT);
        card.setPrefHeight(CARD_HEIGHT);
        card.setMaxHeight(CARD_HEIGHT);
        card.setAlignment(Pos.TOP_LEFT);
        card.setCursor(Cursor.HAND);
        card.setOnMouseClicked(e -> openDetailPage(h));

        ImageView iconView = new ImageView();
        iconView.setFitWidth(36);
        iconView.setFitHeight(36);
        iconView.setPreserveRatio(true);
        iconView.setSmooth(true);
        Label titleLabel = new Label(isBuiltin(h) ? h.title() : ModNames.title(h.slug(), h.title(), kindZh()));
        if (!isBuiltin(h)) bindTitle(titleLabel, h.slug(), h.title(), kindZh());
        titleLabel.setStyle("-fx-text-fill:" + Ui.TEXT + "; -fx-font-size:14px; -fx-font-weight:bold;");
        titleLabel.setMaxWidth(Double.MAX_VALUE);
        titleLabel.setMinHeight(20);
        titleLabel.setPrefHeight(20); // 标题恒单行，高度锁死
        Label metaLabel = new Label(formatDownloads(h.downloads()) + " 下载"
                + "    [" + categoriesZh(h) + "]");
        metaLabel.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");
        metaLabel.setMaxWidth(Double.MAX_VALUE);
        metaLabel.setMinHeight(16);
        metaLabel.setPrefHeight(16); // 元信息恒单行，高度锁死
        Label descLabel = new Label();
        descLabel.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");
        descLabel.setWrapText(true);
        descLabel.setMaxWidth(Double.MAX_VALUE);
        descLabel.setMinHeight(0);
        descLabel.setPrefHeight(34);
        descLabel.setMaxHeight(34); // 简介恒占两行位，超出裁到两行并补省略号
        bindDesc(descLabel, isBuiltin(h) ? null : h.slug(), isBuiltin(h) ? null : h.title(),
                h.description(),
                isBuiltin(h) ? null : ModNames.summaryZh(titleLabel.getText(), h.categories(), summaryKindZh()),
                12, 2);
        VBox info = new VBox(2, titleLabel, metaLabel, descLabel);
        info.setMaxWidth(Double.MAX_VALUE);
        info.setMinHeight(74);
        info.setPrefHeight(74);
        info.setMaxHeight(74);
        HBox row = new HBox(10, iconView, info);
        row.setAlignment(Pos.CENTER_LEFT);
        row.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(info, Priority.ALWAYS);
        card.getChildren().add(row);

        iconView.setImage(Ui.GRASS_BLOCK);
        String icon = h.iconUrl();
        if (icon != null && !icon.isBlank()) {
            String currentIconUrl = icon;
            Image cached = IconCache.cached(icon);
            if (cached != null) {
                iconView.setImage(cached);
            } else {
                IconCache.ensure(icon, img -> {
                    if (icon.equals(currentIconUrl)) {
                        iconView.setImage(img);
                    }
                });
            }
        }
        return card;
    }

    /** Mod 新样式卡片：深色底 + 图标 + 标题/描述 + 来源胶囊 + 右下下载量（不含作者/版本胶囊）。 */
    private StackPane modCard(ModrinthApi.Hit h) {
        StackPane card = new StackPane();
        card.setPadding(new Insets(12));
        String baseStyle = "-fx-background-color:#2f2538; -fx-background-radius:12; -fx-border-radius:12;"
                + " -fx-border-color:rgba(255,255,255,0.08); -fx-border-width:1;";
        card.setStyle(baseStyle);
        card.setMinWidth(0);
        card.setPrefWidth(0);
        card.setMaxWidth(Double.MAX_VALUE);
        int cardH = (type == Type.SHADER || type == Type.RESOURCEPACK) ? 150 : 104;
        card.setMinHeight(cardH);
        card.setPrefHeight(cardH);
        card.setMaxHeight(cardH);
        card.setAlignment(Pos.TOP_LEFT);
        card.setCursor(Cursor.HAND);
        card.setOnMouseClicked(e -> openDetailPage(h));
        card.setOnMouseEntered(e -> card.setStyle(baseStyle.replace("rgba(255,255,255,0.08)", "#d982c2")));
        card.setOnMouseExited(e -> card.setStyle(baseStyle));

        boolean tall = type == Type.SHADER || type == Type.RESOURCEPACK;
        int iconSize = tall ? 48 : 40;
        ImageView iconView = new ImageView();
        iconView.setFitWidth(iconSize);
        iconView.setFitHeight(iconSize);
        iconView.setPreserveRatio(true);
        iconView.setSmooth(true);
        Label titleLabel = new Label(isBuiltin(h) ? h.title() : ModNames.title(h.slug(), h.title(), kindZh()));
        if (!isBuiltin(h)) bindTitle(titleLabel, h.slug(), h.title(), kindZh());
        titleLabel.setStyle("-fx-text-fill:#ffffff; -fx-font-size:15px; -fx-font-weight:bold;");
        titleLabel.setMaxWidth(Double.MAX_VALUE);
        titleLabel.setMinHeight(22);
        Label descLabel = new Label();
        descLabel.setStyle("-fx-text-fill:#b9bfc7; -fx-font-size:12px;");
        descLabel.setWrapText(true);
        descLabel.setMaxWidth(Double.MAX_VALUE);
        descLabel.setPrefHeight(34);
        descLabel.setMaxHeight(34);
        bindDesc(descLabel, isBuiltin(h) ? null : h.slug(), isBuiltin(h) ? null : h.title(),
                h.description(),
                isBuiltin(h) ? null : ModNames.summaryZh(titleLabel.getText(), h.categories(), summaryKindZh()),
                12, 2);

        List<javafx.scene.Node> infoChildren = new ArrayList<>();
        infoChildren.add(titleLabel);
        if (tall && h.author() != null && !h.author().isBlank()) {
            Label authorLabel = new Label("by " + h.author());
            authorLabel.setStyle("-fx-text-fill:#b9bfc7; -fx-font-size:12px;");
            authorLabel.setMaxWidth(Double.MAX_VALUE);
            infoChildren.add(authorLabel);
        }
        infoChildren.add(descLabel);
        VBox info = new VBox(6);
        info.getChildren().addAll(infoChildren);
        info.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(info, Priority.ALWAYS);

        List<javafx.scene.Node> bottomChildren = new ArrayList<>();
        // 版本 + 加载器合并成一个胶囊：列表阶段就能看出「这条能不能装进当前实例」，
        // 不再需要点进详情页才发现加载器/游戏版本不匹配
        String verText = cardVersionText(h);
        String ldrText = cardLoaderText(h);
        if (verText != null || ldrText != null) {
            boolean mismatch = verText != null && verText.startsWith("不适配");
            String tagText = verText == null ? ldrText : (ldrText == null ? verText : verText + " · " + ldrText);
            Label versionTag = new Label(tagText);
            versionTag.setStyle("-fx-background-color:#2c2336; -fx-text-fill:"
                    + (mismatch ? "#ff8a8a" : "#b9bfc7") + "; -fx-font-size:11px;"
                    + " -fx-background-radius:6; -fx-padding:3 8;");
            if (tagText.length() > 20) {
                versionTag.setMaxWidth(200);
                versionTag.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
            }
            bottomChildren.add(versionTag);
        }
        Label sourceTag = new Label(isBuiltin(h) ? "BMCLAPI" : sourceTagText());
        sourceTag.setStyle("-fx-background-color:#2c2336; -fx-text-fill:#b9bfc7; -fx-font-size:11px;"
                + " -fx-background-radius:6; -fx-padding:3 8;");
        bottomChildren.add(sourceTag);
        Region spacer = new Region();
        Label dlLabel = new Label(isBuiltin(h) ? "独立版本" : formatDownloads(h.downloads()) + " 下载");
        dlLabel.setStyle("-fx-text-fill:#b9bfc7; -fx-font-size:12px;");
        bottomChildren.add(spacer);
        bottomChildren.add(dlLabel);
        HBox bottom = new HBox(10);
        bottom.getChildren().addAll(bottomChildren);
        bottom.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(spacer, Priority.ALWAYS);

        VBox content = new VBox(10, new HBox(12, iconView, info), bottom);
        content.setMaxWidth(Double.MAX_VALUE);
        card.getChildren().add(content);

        iconView.setImage(Ui.GRASS_BLOCK);
        String icon = h.iconUrl();
        if (icon != null && !icon.isBlank()) {
            String currentIconUrl = icon;
            Image cached = IconCache.cached(icon);
            if (cached != null) {
                iconView.setImage(cached);
            } else {
                IconCache.ensure(icon, img -> {
                    if (icon.equals(currentIconUrl)) iconView.setImage(img);
                });
            }
        }
        return card;
    }

    private String sourceTagText() {
        return "CurseForge".equals(sourceBox.getValue()) ? "CurseForge" : "Modrinth";
    }

    /** 按当前排序下拉重排本地结果（不重新请求接口）。 */
    private void applySort() {
        String s = sortBox.getValue();
        Comparator<ModrinthApi.Hit> cmp;
        if ("下载量·低到高".equals(s)) {
            cmp = Comparator.comparingLong(ModrinthApi.Hit::downloads);
        } else if ("名称 A–Z".equals(s)) {
            cmp = Comparator.comparing(h -> h.title() == null ? "" : h.title().toLowerCase(Locale.ROOT));
        } else {
            cmp = Comparator.comparingLong(ModrinthApi.Hit::downloads).reversed();
        }
        items.sort(cmp);
    }

    /** 下载量格式化：1.2M / 3.4K，不足千显示原值。 */
    private static String formatDownloads(long d) {
        if (d >= 1_000_000) return String.format(Locale.US, "%.1fM", d / 1_000_000.0);
        if (d >= 1_000) return String.format(Locale.US, "%.1fK", d / 1_000.0);
        return String.valueOf(d);
    }

    /** 卡片版本胶囊：优先匹配当前所选 MC 版本，否则取列表末项（最新）。无版本信息返回 null。 */
    private String versionTag(ModrinthApi.Hit h) {
        if (h.versions() == null || h.versions().isEmpty()) return null;
        String mc = selectedMc();
        if (mc != null && !mc.isBlank()) {
            for (String v : h.versions()) {
                if (mc.equals(v)) return v;
            }
        }
        return h.versions().get(h.versions().size() - 1);
    }

    /**
     * 卡片版本文案：「MC 1.21.1」表示当前实例可用；当前实例的版本在项目支持列表里找不到时
     * 明确写「不适配 1.21.1」，避免列表看起来全都能装（实测 Q05/Q07 的误导来源）。
     * 没选实例（版本下拉为空）时退回项目最新支持版本。
     */
    private String cardVersionText(ModrinthApi.Hit h) {
        String mc = selectedMc();
        if (h.versions() == null || h.versions().isEmpty()) return null;
        if (mc == null || mc.isBlank()) {
            String latest = versionTag(h);
            return latest == null ? null : "MC " + latest;
        }
        return h.versions().contains(mc) ? "MC " + mc : "不适配 " + mc;
    }

    /** 卡片加载器胶囊：取项目真实支持的加载器（Mod/加载器页），最多列两个，按 Fabric/Quilt/Forge/NeoForge 排序。 */
    private String cardLoaderText(ModrinthApi.Hit h) {
        if (!modLike() || h.categories() == null) return null;
        java.util.List<String> out = new ArrayList<>();
        for (String c : h.categories()) {
            String l = switch (c.toLowerCase(Locale.ROOT)) {
                case "fabric" -> "Fabric";
                case "quilt" -> "Quilt";
                case "forge" -> "Forge";
                case "neoforge" -> "NeoForge";
                default -> null;
            };
            if (l != null && !out.contains(l)) out.add(l);
        }
        if (out.isEmpty()) return null;
        java.util.List<String> order = java.util.List.of("Fabric", "Quilt", "Forge", "NeoForge");
        out.sort(Comparator.comparingInt(order::indexOf));
        if (out.size() > 2) return out.get(0) + "/" + out.get(1) + "+";
        return String.join("/", out);
    }

    /**
     * 刷新：填充本地可见实例下拉。
     * 下拉显示合并名（如 "1.21.1 · NeoForge 21.1.265"），值为实例 id；
     * 搜索 API 用纯游戏版本（mcBase），下载落点用实例 id 目录。
     */
    /** 版本下拉的本地实例列表（扫描放后台：版本目录多时避免阻塞 UI）。 */
    private record VersionOptions(java.util.Map<String, String> names,
                                  java.util.Map<String, String> bases,
                                  java.util.Map<String, String> loaders,
                                  List<String> items) {
    }

    public void refreshVersions() {
        // 先在 FX 线程记下当前选中实例；重建下拉后若它仍在列表内则保留，避免刷新跳回首项。
        String oldId = versionBox.getSelectionModel().getSelectedItem();
        // 主页当前选中的实例：下载中心的默认目标必须跟它一致。
        // 历史做法是「按 id 倒序取第一项」，而实例目录名里像 zombie-invade-100-days 这类
        // 整合包名恰好排在加载器实例前面，结果玩家在看 1.21.1 的 Mod，下载页默认却落在
        // 一个 Forge 1.20.1 的整合包上（详情页「目标实例」也跟着绑错），看起来像凭空冒出的假实例。
        // 现在的口径：主页选中的实例排到第一项并默认选中，只在它不存在时才退回列表首项。
        String homeId = app.config == null ? null : app.config.selectedVersionId;
        Ui.async2(() -> {
            java.util.Map<String, String> names = new java.util.HashMap<>();
            java.util.Map<String, String> bases = new java.util.HashMap<>();
            java.util.Map<String, String> loaders = new java.util.HashMap<>();
            List<String> items = new ArrayList<>();
            for (var v : app.localVersions.scanVisible()) {
                names.put(v.id(), v.displayName());
                bases.put(v.id(), v.mcBase() == null || v.mcBase().isBlank() ? v.id() : v.mcBase());
                loaders.put(v.id(), loaderParam(v.loaderName()));
                items.add(v.id());
            }
            if (homeId != null && !homeId.isBlank() && items.remove(homeId)) {
                items.add(0, homeId);
            }
            return new VersionOptions(names, bases, loaders, items);
        }, r -> {
            displayNames.clear();
            displayNames.putAll(r.names());
            mcBases.clear();
            mcBases.putAll(r.bases());
            loaderOf.clear();
            loaderOf.putAll(r.loaders());
            versionBox.getItems().setAll(r.items());
            if (oldId != null && r.items().contains(oldId)) {
                versionBox.getSelectionModel().select(oldId);
            } else if (homeId != null && r.items().contains(homeId)) {
                versionBox.getSelectionModel().select(homeId);
            } else if (!r.items().isEmpty()) {
                versionBox.getSelectionModel().selectFirst();
            }
        }, e -> { /* 扫描失败保持当前列表 */ });
    }

    /** 加载器显示名 → Modrinth/CurseForge API 的加载器参数（目标版本自带类别，自动推导）。 */
    private static String loaderParam(String loaderName) {
        if (loaderName == null || loaderName.isBlank()) return null;
        String n = loaderName.toLowerCase();
        if (n.contains("fabric")) return "fabric";
        if (n.contains("quilt")) return "quilt";
        if (n.contains("neoforge")) return "neoforge";
        if (n.contains("forge")) return "forge";
        return null;
    }

    /** Mod 与光影加载器同属装入 mods 目录、按加载器实例匹配的类型。 */
    /** 内置 OptiFine 条目标记：不走 Modrinth 检索，经 BMCLAPI 镜像获取安装器。 */
    private static final String OPTIFINE_ID = "builtin-optifine";

    private static boolean isBuiltin(ModrinthApi.Hit h) {
        return OPTIFINE_ID.equals(h.projectId());
    }

    /** 内置 OptiFine 静态条目（标题/描述写死，不来自搜索接口）。 */
    private static ModrinthApi.Hit builtinOptifine() {
        return new ModrinthApi.Hit(OPTIFINE_ID, OPTIFINE_ID, "OptiFine",
                "传统光影优化模组，安装后为独立版本；经 BMCLAPI 镜像获取官方安装器。",
                "", 0, List.of("optifine"), "", List.of());
    }

    /** 内置条目固定置顶（排序后再移回首项）。 */
    private void pinBuiltin() {
        for (int i = 0; i < items.size(); i++) {
            if (OPTIFINE_ID.equals(items.get(i).projectId())) {
                ModrinthApi.Hit b = items.remove(i);
                items.add(0, b);
                return;
            }
        }
    }

    private boolean modLike() {
        return type == Type.MOD || type == Type.LOADER;
    }

    /** 走新深色双列卡片网格 + 单行筛选条的类型：Mod / 加载器 / 光影包 / 材质包。 */
    private boolean gridLike() {
        return type == Type.MOD || type == Type.LOADER || type == Type.SHADER || type == Type.RESOURCEPACK;
    }

    /** 卡片标题用的中文类型后缀：光影包 / 材质包；Mod 与加载器页不加（用户要求这两页保持简洁）。 */
    private String kindZh() {
        return switch (type) {
            case SHADER -> "光影";
            case RESOURCEPACK -> "材质包";
            default -> null;
        };
    }

    /** 离线中文占位简介里用的类型词（Mod 页也要说清是「模组」）。 */
    private String summaryKindZh() {
        String k = kindZh();
        return k != null ? k : "模组";
    }

    /** 标题里是否还有整段英文单词（用于判断「中英混排」）。 */
    static boolean hasLatinWord(String s) {
        if (s == null) return false;
        return java.util.Arrays.stream(s.split("[^A-Za-z]+"))
                .anyMatch(w -> w.length() >= 2);
    }

    /**
     * 卡片/详情标题：先用词表或逐词组合出的中文名，若结果还是中英混排
     * （例如「低 On 火焰」这种逐词硬拼的），再后台问一次整句翻译，回来是纯中文就替换。
     */
    static void bindTitle(Label label, String slug, String title, String kindZh) {
        String composed = ModNames.title(slug, title, kindZh);
        label.setText(composed);
        if (slug == null || title == null || title.isBlank()) return;
        if (!ModNames.containsCjk(composed) || !hasLatinWord(composed)) return;
        Zh.ask(title, t -> {
            if (t == null) return;
            String cand = t.trim();
            if (!ModNames.containsCjk(cand) || hasLatinWord(cand)) return;
            if (kindZh != null && !kindZh.isBlank() && !cand.contains(kindZh)
                    && !"模组".equals(kindZh)) {
                cand = cand + " " + kindZh;
            }
            label.setText(cand);
        });
    }

    /** 分类胶囊中文（optimization → 优化，fabric 保持 Fabric）。 */
    static String categoriesZh(ModrinthApi.Hit h) {
        if (h.categories() == null || h.categories().isEmpty()) return "";
        List<String> out = new ArrayList<>();
        for (String c : h.categories()) out.add(ModNames.categoryZh(c));
        return String.join("/", out);
    }

    /** 简介标签：先用词表中文或英文占位，后台翻好再替换（保持固定行数截断，不跳版）。 */
    static void bindDesc(Label label, String slug, String title, String rawDesc, double fontSize, int lines) {
        bindDesc(label, slug, title, rawDesc, null, fontSize, lines);
    }

    /**
     * 同上，额外给一个「离线中文占位」（标题 + 类型 + 官网分类拼出来的句子）：
     * 机翻没回来前先显示它，卡片上就不会再出现整段英文。
     */
    static void bindDesc(Label label, String slug, String title, String rawDesc, String placeholderZh,
                         double fontSize, int lines) {
        String dictDesc = slug == null ? null : ModNames.descZh(slug, title);
        String raw = rawDesc == null ? "" : rawDesc;
        boolean rawIsEnglish = !ModNames.containsCjk(raw);
        String base;
        if (dictDesc != null) base = dictDesc;
        else if (rawIsEnglish && placeholderZh != null && !placeholderZh.isBlank()) base = placeholderZh;
        else base = raw;
        String[] cur = {base};
        label.setText(base);
        label.widthProperty().addListener((o, a, b) ->
                label.setText(Ui.fitLines(cur[0], b.doubleValue(), fontSize, lines)));
        if (dictDesc == null && rawIsEnglish && !raw.isBlank()) {
            Zh.ask(raw, t -> {
                cur[0] = t;
                label.setText(Ui.fitLines(t, label.getWidth(), fontSize, lines));
                // 机翻常见「前半句译了、后半句原样留着」：把尾巴那段英文再补译一次拼回去
                String tail = latinTail(t);
                if (tail != null) {
                    Zh.ask(tail, t2 -> {
                        if (t2 == null || !ModNames.containsCjk(t2)) return;
                        String merged = t.replace(tail, t2.trim());
                        cur[0] = merged;
                        label.setText(Ui.fitLines(merged, label.getWidth(), fontSize, lines));
                    });
                }
            });
        } else if (dictDesc == null && !rawIsEnglish) {
            // 官网简介本身中英混排（如「僵尸入侵 100 天 —— Same as Forge Labs …」）：
            // 保留已有中文，只把尾巴那段英文补译成中文拼回去。
            String tail = latinTail(raw);
            if (tail != null) {
                Zh.ask(tail, t2 -> {
                    if (t2 == null || !ModNames.containsCjk(t2)) return;
                    String merged = raw.replace(tail, t2.trim());
                    cur[0] = merged;
                    label.setText(Ui.fitLines(merged, label.getWidth(), fontSize, lines));
                });
            }
        }
    }

    /** 末尾那段没翻掉的英文（≥3 个单词、≥12 字符），没有就返回 null。 */
    static String latinTail(String s) {
        if (s == null || s.isEmpty()) return null;
        int start = s.length();
        while (start > 0 && s.charAt(start - 1) < 128) start--;
        String tail = s.substring(start);
        // 去掉前面的连接符/空白，只补译正文
        String core = tail.replaceAll("^[\\s\\-—–:：,，;；/|]+", "").strip();
        if (core.length() < 12) return null;
        long words = java.util.Arrays.stream(core.split("[^A-Za-z']+"))
                .filter(w -> !w.isEmpty()).count();
        return words >= 3 ? core : null;
    }

    /** 当前选中目标版本自带的加载器参数（纯原版 → null，即不限加载器）。 */
    private String selectedLoader() {
        String id = versionBox.getSelectionModel().getSelectedItem();
        return id == null ? null : loaderOf.get(id);
    }

    /** 当前选中实例的纯游戏版本（供 Modrinth / CurseForge API 使用）。 */
    private String selectedMc() {
        String id = versionBox.getSelectionModel().getSelectedItem();
        if (id == null) return null;
        return mcBases.getOrDefault(id, id);
    }

    private String searchPrompt() {
        if (type == Type.MOD) return "搜索模组…";
        if (type == Type.LOADER) return "搜索光影加载器…";
        if (type == Type.SHADER) return "搜索光影包…";
        return "搜索材质包…";
    }

    private void search() {
        String q = searchBox.getText().trim();
        String mc = selectedMc();
        String loader = type.loaderFilter ? selectedLoader() : null;
        items.clear();
        rebuildGrid();
        app.setStatus("正在搜索…");

        if ("CurseForge".equals(sourceBox.getValue())) {
            searchCurseForge(q, mc, loader);
            return;
        }
        Ui.async(() -> {
            List<ModrinthApi.Hit> merged = searchAll(q, mc, loader);
            Platform.runLater(() -> {
                items.clear();
                items.addAll(merged);
                applySort();
                if (type == Type.LOADER) pinBuiltin();
                rebuildGrid();
                app.setStatus("找到 " + merged.size() + " 个结果");
                if (merged.isEmpty()) {
                    Ui.info("没有找到结果",
                            "「" + (q.isBlank() ? "（空关键词）" : q) + "」在 " + (mc == null ? "全部版本" : mc)
                                    + (loader != null ? " + " + loader : "") + " 下没有匹配的" + type.label + "。\n\n"
                                    + "建议：\n1. 确认目标版本是纯游戏版本（如 1.21.1 / 26.3），而不是加载器版本\n"
                                    + "2. 试试更短的关键词（如 sodium、jei，或中文名如「钠」「小地图」）\n3. 换一个较新/较旧的游戏版本");
                }
            });
            return null;
        }, ok -> {
        }, err -> {
            app.setStatus("搜索失败");
            Ui.error("搜索失败", err);
        });
    }


    /** 合并搜索：中文关键词先按汉化表扩展为英文关键词（中英文搜索），按 projectId 去重。 */
    private List<ModrinthApi.Hit> searchAll(String q, String mc, String loader) throws Exception {
        List<String> keys = new ArrayList<>();
        if (type == Type.LOADER && (q == null || q.isBlank())) {
            keys.addAll(java.util.List.of("iris", "optifine", "canvas", "photon",
                    "bsl loader", "complementary loader", "oculus"));
        } else {
            keys.add(q);
            if (hasHan(q)) {
                keys.addAll(ModNames.searchKeys(q));
            }
        }
        List<ModrinthApi.Hit> merged = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Exception firstErr = null;
        for (String key : keys) {
            if (key == null) continue;
            try {
                for (ModrinthApi.Hit h : api.search(key, apiType(), mc, loader, 60)) {
                    if (seen.add(h.projectId())) merged.add(h);
                }
            } catch (Exception ex) {
                if (firstErr == null) firstErr = ex;
            }
        }
        if (merged.isEmpty() && firstErr != null) throw firstErr;
        if (type == Type.LOADER) merged.add(0, builtinOptifine());
        return merged;
    }

    /** 是否含汉字（中文搜索触发扩展）。 */
    private static boolean hasHan(String s) {
        if (s == null || s.isBlank()) return false;
        return s.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
    }
    private void searchCurseForge(String q, String mc, String loader) {
        CurseForgeApi cf = new CurseForgeApi(CurseForgeKey.get());
        if (!cf.hasKey()) {
            openCurseForgeWeb(q, mc);
            Ui.info("需要 CurseForge API Key",
                    "已为你打开 CurseForge 网页搜索。\n\n想用启动器内搜索下载，需要免费申请 Key：\n1. 打开 https://console.curseforge.com 用 CurseForge 账号登录\n2. 点击 My API Key 生成\n3. 设置环境变量 JWH_CURSEFORGE_API_KEY（启动器内不显示 Key）后重新启动启动器");
            return;
        }
        Ui.async(() -> {
            List<String> keys = new ArrayList<>();
            keys.add(q);
            if (hasHan(q)) keys.addAll(ModNames.searchKeys(q));
            List<ModrinthApi.Hit> merged = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            Exception firstErr = null;
            for (String key : keys) {
                if (key == null) continue;
                try {
                    for (CurseForgeApi.Hit h : cf.search(key, mc, curseForgeClassId(), loader, 50)) {
                        if (seen.add(h.projectId())) {
                            merged.add(new ModrinthApi.Hit(h.projectId(), "", h.title(), h.description(),
                                    h.logoUrl(), h.downloads(), new ArrayList<>(), "", new ArrayList<>()));
                        }
                    }
                } catch (Exception ex) {
                    if (firstErr == null) firstErr = ex;
                }
            }
            if (merged.isEmpty() && firstErr != null) throw firstErr;
            Platform.runLater(() -> {
                items.clear();
                items.addAll(merged);
                applySort();
                rebuildGrid();
                app.setStatus("找到 " + merged.size() + " 个结果");
                if (merged.isEmpty()) {
                    Ui.info("没有找到结果",
                            "「" + (q.isBlank() ? "（空关键词）" : q) + "」在 " + (mc == null ? "全部版本" : mc)
                                    + " 下没有匹配的" + type.label + "。\n\n建议：确认目标版本是纯游戏版本（如 1.21.1），试试更短的关键词或中文名。");
                }
            });
            return null;
        }, ok -> {
        }, err -> {
            app.setStatus("CurseForge 搜索失败");
            Ui.error("CurseForge 搜索失败", err);
        });
    }

    private int curseForgeClassId() {
        return switch (type) {
            case MOD -> 6;
            default -> 12; // 材质包 / 光影包
        };
    }

    /** 打开 CurseForge 网页搜索兜底。 */
    private void openCurseForgeWeb(String q, String mc) {
        try {
            String cls = modLike() ? "mods" : "texture-packs";
            String url = "https://www.curseforge.com/minecraft/search?class=" + cls
                    + "&version=" + (mc == null ? "" : mc)
                    + "&search=" + java.net.URLEncoder.encode(q == null ? "" : q, java.nio.charset.StandardCharsets.UTF_8);
            java.awt.Desktop.getDesktop().browse(java.net.URI.create(url));
        } catch (Exception ex) {
            Ui.error("无法打开浏览器", ex);
        }
    }

    private ModrinthApi.Type apiType() {
        return switch (type) {
            case MOD -> ModrinthApi.Type.MOD;
            case LOADER -> ModrinthApi.Type.MOD;
            case SHADER -> ModrinthApi.Type.SHADER;
            default -> ModrinthApi.Type.RESOURCEPACK;
        };
    }

    /**
     * 点击列表项 → 跳转全页面详情页（取代原来的小弹窗）。
     * 页面右上角只有「返回」，不带上一页的任何选项；
     * 上方默认选中实例管理中已有的游戏版本与加载器，
     * 若没有任何与内容适配的实例，则提示「未检测到mod适配的加载器」。
     */
    /**
     * 点击列表项 → 跳转全页面详情页（取代原来的小弹窗）。
     * 页面右上角只有「返回」，不带上一页的任何选项；
     * 上方默认选中实例管理中已有的游戏版本与加载器，
     * 若没有任何与内容适配的实例，则提示「未检测到mod适配的加载器」。
     */
    private void openDetailPage(ModrinthApi.Hit hit) {
        if (OPTIFINE_ID.equals(hit.projectId())) { openOptifinePage(); return; }
        VBox page = new VBox(12);
        page.setPadding(new Insets(20));
        // 与下载中心同款圆角面板（同色垫层铺满，圆角外不露窗口底色）
        page.setStyle("-fx-background-color:" + Ui.BG_LIGHT + "; -fx-background-radius:20; -fx-background-insets:0;"
                + "-fx-border-radius:20; -fx-border-color:" + Ui.BORDER + ";");

        // 顶部：目标图标 + 名称 + 下载量，右上角「返回」
        javafx.scene.image.ImageView icon = new javafx.scene.image.ImageView(Ui.GRASS_BLOCK);
        icon.setFitWidth(56);
        icon.setFitHeight(56);
        icon.setPreserveRatio(true);
        icon.setSmooth(false);
        javafx.scene.shape.Rectangle iconClip = new javafx.scene.shape.Rectangle(56, 56);
        iconClip.setArcWidth(10);
        iconClip.setArcHeight(10);
        icon.setClip(iconClip);
        String iconUrl = hit.iconUrl();
        if (iconUrl != null && !iconUrl.isBlank()) {
            Image cached = IconCache.cached(iconUrl);
            if (cached != null) {
                icon.setImage(cached);
            } else {
                IconCache.ensure(iconUrl, icon::setImage);
            }
        }

        Label title = new Label(ModNames.title(hit.slug(), hit.title(), kindZh()));
        bindTitle(title, hit.slug(), hit.title(), kindZh());
        title.setStyle("-fx-font-size:19px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
        Label dlLabel = new Label(formatDownloads(hit.downloads()) + " 下载");
        dlLabel.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");
        VBox titleBox = new VBox(2);
        titleBox.setAlignment(Pos.CENTER_LEFT);
        titleBox.getChildren().addAll(title, dlLabel);

        Button backBtn = new Button("返回");
        backBtn.setStyle("-fx-text-fill:" + Ui.TEXT + ";");

        HBox headSpacer = new HBox();
        HBox.setHgrow(headSpacer, Priority.ALWAYS);
        HBox head = new HBox(12);
        head.setAlignment(Pos.CENTER_LEFT);
        head.getChildren().addAll(icon, titleBox, headSpacer, backBtn);

        Label desc = new Label();
        desc.setWrapText(true);
        desc.setMaxHeight(72);
        desc.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:13px;");
        bindDesc(desc, hit.slug(), hit.title(), hit.description(),
                ModNames.summaryZh(title.getText(), hit.categories(), summaryKindZh()), 13, 4);

        // 官网图片介绍（Modrinth gallery）：数据源就是项目官网配图，无配图时整块自动隐藏
        VBox gallery = ProjectGallery.build(hit.projectId());

        // 目标实例：来自实例管理里已有的游戏版本与加载器
        Label sec = new Label("目标实例（游戏版本 + 加载器）");
        sec.setStyle("-fx-font-size:14px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
        ComboBox<String> targetBox = new ComboBox<>();
        targetBox.setPrefWidth(460);
        targetBox.setPromptText("实例管理中的游戏版本");
        targetBox.setCellFactory(c -> new ListCell<>() {
            @Override
            protected void updateItem(String id, boolean empty) {
                super.updateItem(id, empty);
                setText(empty || id == null ? null : displayNames.getOrDefault(id, id));
            }
        });
        targetBox.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(String id, boolean empty) {
                super.updateItem(id, empty);
                setText(empty || id == null ? null : displayNames.getOrDefault(id, id));
            }
        });
        Label adaptHint = new Label("正在检测本地实例与内容的适配情况…");
        adaptHint.setWrapText(true);
        adaptHint.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");

        // 下载版本：直接铺成列表（像 Mod 下载列表一样），只列与所选实例（游戏版本 + 加载器）都匹配的版本
        Label verSec = new Label("下载版本（仅显示与所选实例匹配的版本）");
        verSec.setStyle("-fx-font-size:14px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
        // 当前筛选用的游戏版本/加载器：列表行只显示这一项，避免长串撑出横向滚动条
        final String[] curMc = {null};
        final String[] curLd = {null};
        ListView<ModrinthApi.Version> verList = new ListView<>();
        verList.setPrefHeight(232);
        verList.setMaxWidth(Double.MAX_VALUE);
        verList.setDisable(true);
        verList.setStyle("-fx-background-color:" + Ui.BG_LIGHT + "; -fx-background-radius:12;"
                + "-fx-border-radius:12; -fx-border-color:" + Ui.BORDER + ";");
        verList.setCellFactory(lv -> new ListCell<ModrinthApi.Version>() {
            @Override
            protected void updateItem(ModrinthApi.Version v, boolean empty) {
                super.updateItem(v, empty);
                if (empty || v == null) {
                    setText(null);
                    setGraphic(null);
                    return;
                }
                String num = (v.versionNumber() == null || v.versionNumber().isBlank())
                        ? v.name() : v.versionNumber();
                Label numLbl = new Label(num == null ? v.id() : num);
                numLbl.setStyle("-fx-font-size:14px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
                java.util.List<String> mcVers = v.gameVersions() == null
                        ? java.util.List.of() : v.gameVersions();
                java.util.List<String> lds = v.loaders() == null
                        ? java.util.List.of() : v.loaders();
                String mcShow = curMc[0] != null && mcVers.contains(curMc[0]) ? curMc[0]
                        : (mcVers.isEmpty() ? "—" : mcVers.get(0));
                String ldShow = curLd[0] != null && lds.contains(curLd[0]) ? curLd[0]
                        : (lds.isEmpty() ? "原版" : lds.get(0));
                Label metaLbl = new Label("MC " + mcShow + "  ·  " + ldShow + "  ·  " + shortDate(v.datePublished()));
                metaLbl.setStyle("-fx-font-size:12px; -fx-text-fill:" + Ui.TEXT_DIM + ";");
                VBox line = new VBox(1, numLbl, metaLbl);
                setText(null);
                setGraphic(line);
            }
        });
        Label verEmpty = new Label("该实例没有匹配的下载版本");
        verEmpty.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");
        verList.setPlaceholder(verEmpty);
        Label verHint = new Label("正在读取与所选实例匹配的版本…");
        verHint.setWrapText(true);
        verHint.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");

        Button downloadBtn = new Button("下载");
        downloadBtn.setStyle("-fx-background-color:" + Ui.ACCENT + "; -fx-text-fill:white;"
                + " -fx-font-weight:bold; -fx-padding:8 26;");
        downloadBtn.setDisable(true);

        HBox targetRow = new HBox(10);
        targetRow.setAlignment(Pos.CENTER_LEFT);
        Label tl = new Label("目标实例：");
        tl.setMinWidth(64);
        targetRow.getChildren().addAll(tl, targetBox);
        HBox actionRow = new HBox(10);
        actionRow.setAlignment(Pos.CENTER_RIGHT);
        actionRow.getChildren().add(downloadBtn);

        // 页面可滚动（图库/版本多时不再把下载按钮挤出窗口），下载按钮固定在底部
        page.getChildren().addAll(head, desc, gallery, new Separator(), sec, targetRow, adaptHint,
                verSec, verList, verHint);
        ScrollPane pageScroll = new ScrollPane(page);
        pageScroll.setFitToWidth(true);
        pageScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        pageScroll.setStyle("-fx-background-color:transparent; -fx-background:" + Ui.BG_LIGHT + ";");
        VBox.setVgrow(pageScroll, Priority.ALWAYS);
        VBox shell = new VBox(10, pageScroll, actionRow);
        shell.setStyle("-fx-background-color:" + Ui.BG_LIGHT + "; -fx-background-radius:20;");
        shell.setPadding(new Insets(8, 20, 16, 20));

        javafx.scene.layout.StackPane wrap = new javafx.scene.layout.StackPane(shell);
        wrap.setStyle("-fx-background-color:" + Ui.BG_LIGHT + ";");
        app.showFullPage("下载 " + ModNames.title(hit.slug(), hit.title(), kindZh()), wrap);

        backBtn.setOnAction(e -> {
            app.showDownload();
        });

        boolean cf = "CurseForge".equals(sourceBox.getValue());
        java.util.List<ModrinthApi.Version> versCache = new ArrayList<>();

        // 按当前目标实例（游戏版本 + 加载器）过滤版本：两者都必须匹配
        Runnable fillVersions = () -> {
            String id = targetBox.getSelectionModel().getSelectedItem();
            verList.getItems().clear();
            verList.getSelectionModel().clearSelection();
            verList.setDisable(true);
            if (id == null || versCache.isEmpty()) return;
            String mc = mcBases.getOrDefault(id, id);
            String ld = loaderOf.get(id);
            curMc[0] = mc;
            curLd[0] = modLike() ? ld : null;
            java.util.List<ModrinthApi.Version> matches = new ArrayList<>();
            for (ModrinthApi.Version v : versCache) {
                if (v.gameVersions() == null || !v.gameVersions().contains(mc)) continue;
                if (modLike() && (ld == null || v.loaders() == null || !v.loaders().contains(ld))) continue;
                matches.add(v);
            }
            if (matches.isEmpty()) {
                verHint.setText("该实例（" + displayNames.getOrDefault(id, id) + "）没有匹配的下载版本，请切换目标实例。");
                verHint.setStyle("-fx-text-fill:#d9534f; -fx-font-size:12px; -fx-font-weight:bold;");
                return;
            }
            verList.getItems().setAll(matches);
            verList.setDisable(false);
            verList.getSelectionModel().selectFirst();
            verList.scrollTo(0);
            verHint.setText("共 " + matches.size() + " 个匹配版本，默认选中最新发布的版本。");
            verHint.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");
        };

        // 收集「实例管理里已有、且与内容适配」的实例；无匹配则给出提示
        java.util.List<String> candidates = new ArrayList<>();
        Runnable applyCandidates = () -> {
            if (candidates.isEmpty()) {
                adaptHint.setText(modLike()
                        ? "未检测到mod适配的加载器"
                        : "未检测到适配的实例（请先在「游戏版本」中安装对应版本的游戏）");
                adaptHint.setStyle("-fx-text-fill:#d9534f; -fx-font-size:13px; -fx-font-weight:bold;");
                downloadBtn.setDisable(true);
                return;
            }
            targetBox.getItems().setAll(candidates);
            // 默认选中与下载中心当前目标一致的实例；不在候选内则取第一个
            String cur = versionBox.getSelectionModel().getSelectedItem();
            if (cur != null && candidates.contains(cur)) targetBox.getSelectionModel().select(cur);
            else targetBox.getSelectionModel().selectFirst();
            adaptHint.setText(modLike()
                    ? "默认使用实例管理中已有的游戏版本与加载器，可下拉切换其他适配实例。"
                    : "默认使用实例管理中已有的游戏版本，可下拉切换其他适配实例。");
            adaptHint.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");
            downloadBtn.setDisable(false);
            fillVersions.run();
        };

        targetBox.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> fillVersions.run());

        if (cf) {
            // CurseForge 无全量适配清单：直接列本地实例（Mod 仅列带加载器的实例），下载时再校验文件
            for (String id : versionBox.getItems()) {
                if (modLike() && loaderOf.get(id) == null) continue;
                candidates.add(id);
            }
            // 列表在此源下没有内容可展示，整块收起，只留一行说明
            verSec.setText("下载版本（CurseForge 数据源不提供版本清单）");
            verList.setVisible(false);
            verList.setManaged(false);
            verHint.setText("下载时自动挑选与所选实例匹配的最新文件。");
            applyCandidates.run();
        } else {
            Ui.async2(() -> api.allVersions(hit.projectId()), vers -> {
                versCache.addAll(vers);
                java.util.Set<String> gameVers = new java.util.HashSet<>();
                java.util.Set<String> loaders = new java.util.HashSet<>();
                for (ModrinthApi.Version v : vers) {
                    gameVers.addAll(v.gameVersions());
                    if (v.loaders() != null) loaders.addAll(v.loaders());
                }
                for (String id : versionBox.getItems()) {
                    String mc = mcBases.getOrDefault(id, id);
                    if (!gameVers.contains(mc)) continue;
                    String ld = loaderOf.get(id);
                    if (modLike() && (ld == null || !loaders.contains(ld))) continue;
                    candidates.add(id);
                }
                applyCandidates.run();
            }, err -> {
                // 适配清单读取失败：退化为本地实例列表（Mod 仅列带加载器的实例）
                for (String id : versionBox.getItems()) {
                    if (modLike() && loaderOf.get(id) == null) continue;
                    candidates.add(id);
                }
                adaptHint.setText("版本清单读取失败：" + (err.getMessage() == null
                        ? "网络异常" : err.getMessage()));
                adaptHint.setStyle("-fx-text-fill:#d9534f; -fx-font-size:12px;");
                applyCandidates.run();
            });
        }

        downloadBtn.setOnAction(e -> {
            String id = targetBox.getSelectionModel().getSelectedItem();
            if (id == null) {
                Ui.error("未选择实例", "请先在上方选择目标实例。");
                return;
            }
            String mc = mcBases.getOrDefault(id, id);
            String loader = modLike() ? loaderOf.get(id) : null;
            ModrinthApi.Version picked = cf ? null : verList.getSelectionModel().getSelectedItem();
            if (!cf && picked == null) {
                Ui.error("没有可用版本", hit.title() + " 没有与所选实例匹配的下载版本。");
                return;
            }
            sink.progress(0);
            sink.message("就绪");
            markBusy(downloadBtn, "下载中…");
            doDownload(hit, mc, loader, id, picked);
        });
    }

    /** 内置 OptiFine 详情页：不走 Modrinth，经 BMCLAPI 镜像下载官方安装器并弹出。 */
    private void openOptifinePage() {
        VBox page = new VBox(12);
        page.setPadding(new Insets(20));
        page.setStyle("-fx-background-color:" + Ui.BG_LIGHT + "; -fx-background-radius:20; -fx-background-insets:0;"
                + "-fx-border-radius:20; -fx-border-color:" + Ui.BORDER + ";");

        ImageView icon = new ImageView(Ui.GRASS_BLOCK);
        icon.setFitWidth(56);
        icon.setFitHeight(56);
        icon.setPreserveRatio(true);
        icon.setSmooth(false);
        javafx.scene.shape.Rectangle iconClip = new javafx.scene.shape.Rectangle(56, 56);
        iconClip.setArcWidth(10);
        iconClip.setArcHeight(10);
        icon.setClip(iconClip);

        Label title = new Label("OptiFine");
        title.setStyle("-fx-font-size:19px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
        Label sub = new Label("传统光影优化模组 · 安装后为独立版本");
        sub.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");
        VBox titleBox = new VBox(2);
        titleBox.setAlignment(Pos.CENTER_LEFT);
        titleBox.getChildren().addAll(title, sub);

        Button backBtn = new Button("返回");
        backBtn.setStyle("-fx-text-fill:" + Ui.TEXT + ";");
        HBox headSpacer = new HBox();
        HBox.setHgrow(headSpacer, Priority.ALWAYS);
        HBox head = new HBox(12);
        head.setAlignment(Pos.CENTER_LEFT);
        head.getChildren().addAll(icon, titleBox, headSpacer, backBtn);

        Label desc = new Label("OptiFine 官方下载页含浏览器校验、没有开放 API，本启动器经 BMCLAPI 镜像获取官方安装器；"
                + "下载完成后自动弹出安装器窗口，点击 Install 即安装为独立版本，可在主页选择启动。");
        desc.setWrapText(true);
        desc.setMaxHeight(72);
        desc.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:13px;");

        Label sec = new Label("目标实例（游戏版本）");
        sec.setStyle("-fx-font-size:14px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
        ComboBox<String> targetBox = new ComboBox<>();
        targetBox.setPrefWidth(460);
        targetBox.setPromptText("实例管理中的游戏版本");
        targetBox.setCellFactory(c -> new ListCell<>() {
            @Override
            protected void updateItem(String id, boolean empty) {
                super.updateItem(id, empty);
                setText(empty || id == null ? null : displayNames.getOrDefault(id, id));
            }
        });
        targetBox.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(String id, boolean empty) {
                super.updateItem(id, empty);
                setText(empty || id == null ? null : displayNames.getOrDefault(id, id));
            }
        });
        for (String id : versionBox.getItems()) targetBox.getItems().add(id);
        String cur = versionBox.getSelectionModel().getSelectedItem();
        if (cur != null && targetBox.getItems().contains(cur)) targetBox.getSelectionModel().select(cur);
        else if (!targetBox.getItems().isEmpty()) targetBox.getSelectionModel().selectFirst();

        Label hint = new Label("仅按游戏版本查询 OptiFine；OptiFine 不依赖 Fabric/NeoForge 加载器。");
        hint.setWrapText(true);
        hint.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");

        Button downloadBtn = new Button("下载并运行安装器");
        downloadBtn.setStyle("-fx-background-color:" + Ui.ACCENT + "; -fx-text-fill:white;"
                + " -fx-font-weight:bold; -fx-padding:8 26;");

        HBox targetRow = new HBox(10);
        targetRow.setAlignment(Pos.CENTER_LEFT);
        Label tl = new Label("目标实例：");
        tl.setMinWidth(64);
        targetRow.getChildren().addAll(tl, targetBox);
        HBox actionRow = new HBox(10);
        actionRow.setAlignment(Pos.CENTER_RIGHT);
        actionRow.getChildren().add(downloadBtn);
        javafx.scene.layout.Region footSpacer = new javafx.scene.layout.Region();
        VBox.setVgrow(footSpacer, Priority.ALWAYS);

        page.getChildren().addAll(head, desc, new Separator(), sec, targetRow, hint,
                new Separator(), footSpacer, actionRow);
        javafx.scene.layout.StackPane wrap = new javafx.scene.layout.StackPane(page);
        wrap.setStyle("-fx-background-color:" + Ui.BG_LIGHT + ";");
        app.showFullPage("下载 OptiFine", wrap);
        backBtn.setOnAction(e -> app.showDownload());

        downloadBtn.setOnAction(e -> installOptifine(targetBox, downloadBtn));
    }

    /** 按所选实例的 MC 版本，经 BMCLAPI 取最新 OptiFine，下载安装器 jar 后弹出官方安装器。 */
    private void installOptifine(ComboBox<String> targetBox, Button btn) {
        String id = targetBox.getSelectionModel().getSelectedItem();
        if (id == null) {
            Ui.error("未选择实例", "请先在上方选择目标实例。");
            return;
        }
        String mc = mcBases.getOrDefault(id, id);
        btn.setDisable(true);
        sink.message("正在查询 OptiFine 版本…");
        sink.progress(Double.NaN);
        com.jwh.launcher.util.Http.DownloadControl[] ctlRef = new com.jwh.launcher.util.Http.DownloadControl[1];
        Ui.async2(() -> {
            List<ContentService.OptifineVersion> list = new ContentService(app.config).listOptifine(mc);
            if (list.isEmpty()) throw new IllegalStateException("OptiFine 没有适配 " + mc + " 的版本");
            ContentService.OptifineVersion target = null;
            for (ContentService.OptifineVersion v : list) {
                if (v.latest()) { target = v; break; }
            }
            if (target == null) target = list.get(0);
            long sz = com.jwh.launcher.util.Http.contentLength(target.downloadUrl());
            ctlRef[0] = bytesControl(sz);
            attachCtrl.accept(ctlRef[0]);
            return new ContentService(app.config).downloadOptifine(target.downloadUrl(), target.filename(), ctlRef[0]);
        }, jar -> {
            endDownload(ctlRef[0], () -> {
                btn.setDisable(false);
                sink.progress(1);
                sink.message("下载完成，正在启动安装器…");
                runInstaller(jar);
            });
        }, err -> {
            endDownload(ctlRef[0], () -> {
                btn.setDisable(false);
                sink.progress(0);
                Ui.error("OptiFine 下载失败", err);
            });
        });
    }

    /** 运行 OptiFine 安装器（GUI），用户点击 Install 后生成独立版本。 */
    private void runInstaller(Path jar) {
        String java = app.selectedJavaPath;
        if (java == null || java.isBlank() || !Files.exists(Path.of(java))) {
            if (app.javaRuntimes != null && !app.javaRuntimes.isEmpty()) {
                java = app.javaRuntimes.get(0).javaExe().toString();
            } else {
                java = "java";
            }
        }
        try {
            new ProcessBuilder(java, "-jar", jar.toString()).start();
            sink.message("安装器已启动，请在弹出的窗口中选择 Install");
        } catch (Exception e) {
            Ui.error("启动安装器失败", e);
        }
    }

    /** 版本列表里的发布日期：yyyy-MM-dd，缺失时显示占位。 */
    private static String shortDate(long epochMillis) {
        if (epochMillis <= 0) return "—";
        return java.time.Instant.ofEpochMilli(epochMillis)
                .atZone(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd"));
    }

    /** 版本下拉条目文案：版本号 · 游戏版本 · 加载器。 */
    private static String versionText(ModrinthApi.Version v) {
        StringBuilder sb = new StringBuilder();
        String num = (v.versionNumber() == null || v.versionNumber().isBlank()) ? v.name() : v.versionNumber();
        if (num != null && !num.isBlank()) sb.append(num);
        else sb.append(v.id());
        if (v.gameVersions() != null && !v.gameVersions().isEmpty()) {
            sb.append("   · MC ").append(String.join("/", v.gameVersions()));
        }
        if (v.loaders() != null && !v.loaders().isEmpty()) {
            sb.append("   · ").append(String.join("/", v.loaders()));
        }
        return sb.toString();
    }

    /**
     * 按弹窗所选版本下载（不再弹第二个选择框）。
     * mc 为纯游戏版本（API 用）；target 为本地落点实例 id（加载器实例存在时落入其目录）。
     */
    private void doDownload(ModrinthApi.Hit hit, String mc, String loader, String targetId,
                             ModrinthApi.Version picked) {
        // 详情页显式指定的实例优先；兜底仍按游戏版本匹配实例落点
        String target = (targetId != null && !targetId.isBlank())
                ? targetId : app.localVersions.resolveInstanceFor(mc);
        if ("CurseForge".equals(sourceBox.getValue())) {
            CurseForgeApi cf = new CurseForgeApi(CurseForgeKey.get());
            if (!cf.hasKey()) {
                restoreBusyBtn();
                Ui.error("未配置 Key", "请通过环境变量 JWH_CURSEFORGE_API_KEY 配置 CurseForge API Key 后再下载（启动器内不显示 Key）。");
                return;
            }
            sink.message("正在解析 CurseForge 下载地址…");
            sink.progress(Double.NaN);
            com.jwh.launcher.util.Http.DownloadControl[] ctlRef = new com.jwh.launcher.util.Http.DownloadControl[1];
            Ui.async2(() -> {
                CurseForgeApi.File f = cf.pickFile(hit.projectId(), mc, loader);
                if (f == null) {
                    throw new IllegalStateException("该内容没有适配 " + mc
                            + (modLike() ? " 与所选加载器" : "") + " 的文件。");
                }
                long sz = com.jwh.launcher.util.Http.contentLength(f.url());
                ctlRef[0] = bytesControl(sz);
                attachCtrl.accept(ctlRef[0]);
                new ContentService(app.config).downloadTo(apiType(), target, f.url(), f.filename(), ctlRef[0]);
                return f.filename();
            }, fn -> {
                endDownload(ctlRef[0], () -> {
                    sink.message("下载完成：" + fn);
                    sink.progress(1);
                    Ui.info("下载完成", type.label + " 已放入目标版本 " + target + " 的 " + subdirLabel()
                            + " 目录。\n可在主页启动该版本后使用。");
                });
            }, err -> {
                endDownload(ctlRef[0], () -> {
                    sink.progress(0);
                    Ui.error("下载失败", err);
                });
            });
            return;
        }

        sink.message("正在查询可用版本…");
        sink.progress(Double.NaN);
        Ui.async2(() -> {
            // 详情页已明确选中版本时直接使用，绝不回退到其他加载器/游戏版本
            if (picked != null) return picked;
            List<ModrinthApi.Version> vers = api.versions(hit.projectId(), mc, loader);
            if (vers.isEmpty() && loader != null) vers = api.versions(hit.projectId(), mc, null);
            return vers.isEmpty() ? null : vers.get(0);
        }, v -> {
            if (v == null) {
                sink.progress(0);
                restoreBusyBtn();
                Ui.error("没有可用版本", hit.title() + " 没有适配 " + mc
                        + (modLike() ? " 与所选加载器" : "") + " 的版本。");
                return;
            }
            ModrinthApi.File f = v.primaryFile();
            if (f == null) {
                sink.progress(0);
                restoreBusyBtn();
                Ui.error("无下载文件", "该版本没有可下载的文件。");
                return;
            }
            if (type == Type.MOD) {
                downloadWithDependencies(hit, mc, loader, v, f, target);
                return;
            }
            sink.message("正在下载 " + f.filename() + " …");
            sink.progress(Double.NaN);
            long totalSize = f.size();
            com.jwh.launcher.util.Http.DownloadControl ctl = bytesControl(totalSize);
            attachCtrl.accept(ctl);
            Ui.async(() -> {
                new ContentService(app.config).downloadTo(apiType(), target, f.url(), f.filename(), ctl);
                return null;
            }, ok2 -> {
                endDownload(ctl, () -> {
                    sink.message("下载完成：" + f.filename());
                    sink.progress(1);
                    Ui.info("下载完成", type.label + " 已放入目标版本 " + target + " 的 " + subdirLabel()
                            + " 目录。\n可在主页启动该版本后使用。");
                });
            }, err -> {
                endDownload(ctl, () -> {
                    sink.progress(0);
                    Ui.error("下载失败", err);
                });
            });
        }, err -> {
            restoreBusyBtn();
            sink.progress(0);
            Ui.error("查询版本失败", err);
        });
    }

    /**
     * 前置下载计划：
     * missingTitles 用于弹窗文案；depFiles 为需下载的前置文件（含嵌套前置）；
     * skippedTitles 为「检测到本地 mods 里已有同名 jar 因而没有重复下载」的前置，用于下载完成后告知玩家；
     * declared 表示数据源该版本是否声明过 required 前置（false 时说明「查过了、是数据源没写」）。
     */
    private record DepPlan(List<String> missingTitles, List<ModrinthApi.File> depFiles,
                           List<String> skippedTitles, boolean declared) {
    }

    /**
     * 下载主 Mod 前检查 required 前置：缺失则弹窗，确定后一并下载（递归到前置的前置，深度 ≤ 3）。
     * 已安装的前置自动跳过（按 mods 目录文件名匹配 slug）。
     */
    private void downloadWithDependencies(ModrinthApi.Hit hit, String mc, String loader,
                                          ModrinthApi.Version v, ModrinthApi.File mainFile, String target) {
        sink.message("正在检查前置依赖…");
        sink.progress(Double.NaN);
        Ui.async2(() -> {
            // 主 Mod 自身不参与前置收集：先把它标记为已处理，再显式遍历它的 required 前置链
            java.util.Set<String> handled = new java.util.LinkedHashSet<>();
            handled.add(hit.projectId());
            DepPlan plan = new DepPlan(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), false);
            // 依赖按「用户实际选中的这个版本」解析，不再另行查询以免版本错配
            int declared = 0;
            if (v.dependencies() != null) {
                for (ModrinthApi.Dependency dep : v.dependencies()) {
                    if ("required".equals(dep.dependencyType())) {
                        declared++;
                        collectDeps(dep.projectId(), mc, loader, handled, plan, 1, target);
                    }
                }
            }
            plan = new DepPlan(plan.missingTitles(), plan.depFiles(), plan.skippedTitles(), declared > 0);
            return plan;
        }, plan -> {
            if (plan.missingTitles().isEmpty()) {
                startDownloads(plan, target, mainFile);
                return;
            }
            boolean go = Ui.confirm("需要前置 Mod",
                    "「" + ModNames.display(hit.slug(), hit.title()) + "」需要以下前置 Mod（未安装）：\n\n"
                            + String.join("\n", plan.missingTitles().stream()
                            .map(t -> "· " + t).toList())
                            + "\n\n点「确定」一并下载前置；点「否」仅下载主 Mod（游戏可能报错）。");
            if (go) {
                startDownloads(plan, target, mainFile);
            } else {
                startDownloads(new DepPlan(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), plan.declared()),
                        target, mainFile);
            }
        }, err -> {
            restoreBusyBtn();
            sink.progress(0);
            Ui.error("检查前置失败", err);
        });
    }

    /**
     * 递归收集 required 前置（跳过已安装的），并入 plan。
     * 被收集的项目会把自己的文件与标题计入 plan；主 Mod 由调用方预先放入 handled 排除。
     */
    private void collectDeps(String projectId, String mc, String loader,
                             java.util.Set<String> handled, DepPlan plan,
                             int depth, String target) throws Exception {
        if (depth > 3 || projectId == null || projectId.isBlank() || !handled.add(projectId)) {
            return;
        }
        ModrinthApi.Project proj = api.project(projectId);
        List<ModrinthApi.Version> vers = api.versions(projectId, mc, loader);
        if (vers.isEmpty()) vers = api.versions(projectId, mc, null);
        if (vers.isEmpty()) {
            plan.missingTitles().add(proj.title() + "（暂无可下载文件，请手动安装）");
            return;
        }
        ModrinthApi.Version vv = vers.get(0);
        if (isInstalled(proj.slug(), target)) {
            // 已安装的前置不重复下载，但要记下来：下载完成后告诉玩家「查到过、本地已有」，
            // 否则会被当成启动器根本没做前置检查
            plan.skippedTitles().add(proj.title());
            return;
        }
        // 先收集嵌套前置（显示层级：前置的前置在前）
        for (ModrinthApi.Dependency dep : vv.dependencies()) {
            if ("required".equals(dep.dependencyType())) {
                collectDeps(dep.projectId(), mc, loader, handled, plan, depth + 1, target);
            }
        }
        ModrinthApi.File pf = vv.primaryFile();
        if (pf != null) {
            plan.depFiles().add(pf);
            plan.missingTitles().add(proj.title());
        } else {
            plan.missingTitles().add(proj.title() + "（无可用文件，请手动安装）");
        }
    }

    /**
     * 目标版本 mods 目录里是否已存在该前置。
     * 按「文件名边界」匹配 slug（等于 / slug- / slug_ / -slug-），不再用裸 contains：
     * 裸 contains 会让 api、iris 这类短 slug 命中无关 jar，把缺失的前置误判成已装，从而不再提示玩家。
     */
    private boolean isInstalled(String slug, String target) {
        if (slug == null || slug.isBlank()) return false;
        String s = slug.toLowerCase(java.util.Locale.ROOT);
        try {
            Path dir = app.config.gameDirFor(target).resolve(subdirLabel());
            if (!java.nio.file.Files.isDirectory(dir)) return false;
            try (var list = java.nio.file.Files.list(dir)) {
                return list.anyMatch(p -> {
                    String fn = p.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                    if (!fn.endsWith(".jar")) return false;
                    String base = fn.substring(0, fn.length() - 4);
                    return base.equals(s)
                            || base.startsWith(s + "-")
                            || base.startsWith(s + "_")
                            || ("-" + base + "-").contains("-" + s + "-");
                });
            }
        } catch (Exception e) {
            return false;
        }
    }

    /** 依次下载所有文件（前置在前，主 Mod 最后）；支持取消，按文件数刷新进度。 */
    private void startDownloads(DepPlan plan, String target, ModrinthApi.File mainFile) {
        List<ModrinthApi.File> all = new ArrayList<>(plan.depFiles());
        all.add(mainFile);
        sink.message("正在下载 " + all.size() + " 个文件…");
        sink.progress(Double.NaN);
        com.jwh.launcher.util.Http.DownloadControl ctl = bytesControl(-1);
        attachCtrl.accept(ctl);
        Ui.async2(() -> {
            ContentService cs = new ContentService(app.config);
            int done = 0;
            for (ModrinthApi.File f : all) {
                if (ctl.isCancelled()) break;
                cs.downloadTo(apiType(), target, f.url(), f.filename(), ctl);
                done++;
                final int d = done;
                javafx.application.Platform.runLater(() -> {
                    sink.message("正在下载 " + f.filename() + "（" + d + "/" + all.size() + "）");
                    sink.progress((double) d / all.size());
                });
            }
            return done;
        }, n -> {
            endDownload(ctl, () -> {
                sink.message("下载完成：" + n + " 个文件");
                if (!plan.skippedTitles().isEmpty()) {
                    sink.message("前置已装、未重复下载：" + String.join("、", plan.skippedTitles()));
                }
                sink.progress(1);
                StringBuilder msg = new StringBuilder();
                msg.append(type.label).append(" 已放入目标版本 ").append(target)
                        .append(" 的 ").append(subdirLabel()).append(" 目录。");
                if (!plan.skippedTitles().isEmpty()) {
                    msg.append("\n\n检测到以下前置本地已安装，未重复下载（未校验版本；若启动报缺前置或版本不匹配，请换装对应版本）：\n");
                    for (String t : plan.skippedTitles()) msg.append("· ").append(t).append("\n");
                }
                if (!plan.declared()) {
                    msg.append("\n数据源未声明该模组的前置依赖（启动器已按「无前置」处理）；若启动报缺前置，请自行补装。");
                }
                msg.append("\n\n可在主页启动该版本后使用。");
                Ui.info("下载完成", msg.toString());
            });
        }, err -> {
            endDownload(ctl, () -> {
                sink.progress(0);
                Ui.error("下载失败", err);
            });
        });
    }

    private String subdirLabel() {
        return switch (type) {
            case MOD -> "mods";
            case LOADER -> "mods";
            case SHADER -> "shaderpacks";
            default -> "resourcepacks";
        };
    }
}
