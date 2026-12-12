package com.jwh.launcher.ui;

import javafx.application.Platform;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * UI 公共工具：后台任务执行（结果回到 FX 线程）、提示对话框、主题色。
 * 主题色为可变静态字段，由 SettingsView「自定义背景 / 文字颜色」在保存后刷新，
 * 界面随后整体重建以应用新主题。
 */
public final class Ui {

    public static String BG = "#f5f6f8";
    public static String BG_LIGHT = "#e9ebee";
    public static String PANEL = "rgba(255,255,255,0.75)";
    public static String BORDER = "rgba(255,255,255,0.14)";
    public static final String ACCENT = "#3FA9F5";
    public static String TEXT = "#1f2328";
    public static String TEXT_DIM = "#6b7280";
    /** 当前是否深色界面：深色背景下文字 / 控件自动用浅色方案（自动反转的判定位）。 */
    public static boolean DARK = true;

    /** 白色渐变背景（默认主题，用于主窗口与卡片）。 */
    public static String BG_GRADIENT =
            "linear-gradient(to bottom right, #ffffff 0%, #f4f6f9 55%, #e9edf2 100%)";

    /** 按用户配置刷新主题色。 */
    public static void applyTheme(com.jwh.launcher.config.LauncherConfig cfg) {
        String mode = cfg.bgMode == null ? "default" : cfg.bgMode;
        // 三种背景均为深色：自动按深色界面反色（浅色文字 + 深色控件）
        DARK = true;
        // 深色背景下，若历史遗留的自定义字色仍是深色（旧浅色主题保存下来的黑/深灰），
        // 直接判为不适用，自动回退到浅色默认值，避免深底黑字。
        TEXT = resolveTextColor(cfg.textColor, "#e8eaed");
        TEXT_DIM = resolveTextColor(cfg.dimColor, "#b9bfc7");
        // 面板/背景色随背景模式调整：均用半透明深色，让背景透出
        switch (mode) {
            case "image" -> {
                BG = "rgba(14,17,22,0.55)";
                BG_LIGHT = "rgba(20,24,30,0.72)";
                PANEL = "rgba(30,35,44,0.66)";
            }
            case "transparent" -> {
                // 真透明窗口：面板更透，让桌面壁纸透出
                BG = "rgba(8,10,14,0.30)";
                BG_LIGHT = "rgba(12,16,22,0.50)";
                PANEL = "rgba(20,25,32,0.45)";
            }
            default -> {
                // 内置动态夜景：深半透明面板，让底图与粒子透出
                BG = "rgba(14,17,22,0.55)";
                BG_LIGHT = "rgba(20,24,30,0.72)";
                PANEL = "rgba(30,35,44,0.66)";
            }
        }
    }

    /** 判断十六进制颜色是否偏暗（深底上不可读）。解析失败按「非暗」处理，不拦截用户显式选色。 */
    private static boolean isDarkHex(String hex) {
        if (hex == null || hex.isBlank()) return false;
        String h = hex.trim().replace("#", "");
        try {
            if (h.length() == 3) {
                h = "" + h.charAt(0) + h.charAt(0) + h.charAt(1) + h.charAt(1) + h.charAt(2) + h.charAt(2);
            }
            if (h.length() != 6) return false;
            int r = Integer.parseInt(h.substring(0, 2), 16);
            int g = Integer.parseInt(h.substring(2, 4), 16);
            int b = Integer.parseInt(h.substring(4, 6), 16);
            double luminance = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0;
            return luminance < 0.40;
        } catch (Exception e) {
            return false;
        }
    }

    /** 深色背景下解析生效字色：空值或偏暗的历史遗留色回退到 fallback 浅色。 */
    public static String resolveTextColor(String cfgVal, String fallback) {
        if (cfgVal == null || cfgVal.isBlank() || isDarkHex(cfgVal)) return fallback;
        return cfgVal;
    }
    public static final javafx.scene.image.Image GRASS_BLOCK = loadImage("/grass_block.png");
    /** 愚人节版本图标：粘液块（MC 官方贴图）。 */
    public static final javafx.scene.image.Image SLIME_BLOCK = loadImage("/slime_block.png");
    /** 远古版图标：工作台正面（MC 官方贴图）。 */
    public static final javafx.scene.image.Image CRAFTING_TABLE = loadImage("/crafting_table_front.png");

    /** 皮肤预览「走动」开关图标：深色线稿用于浅色背景，白色线稿用于深色背景。 */
    public static final javafx.scene.image.Image WALK_DARK = loadImage("/walk_icon_dark.png", 64);
    public static final javafx.scene.image.Image WALK_LIGHT = loadImage("/walk_icon_light.png", 64);

    private static javafx.scene.image.Image loadImage(String res, int size) {
        try {
            java.io.InputStream in = Ui.class.getResourceAsStream(res);
            return in == null ? null : new javafx.scene.image.Image(in, size, size, true, true);
        } catch (Exception e) {
            return null;
        }
    }

    private static javafx.scene.image.Image loadImage(String res) {
        return loadImage(res, 32);
    }

    /** 加载全局样式表到场景。 */
    public static void applyStylesheet(javafx.scene.Scene scene) {
        java.net.URL css = Ui.class.getResource("/style.css");
        if (css != null) {
            scene.getStylesheets().add(css.toExternalForm());
        }
    }

    private static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "jwh-worker");
        t.setDaemon(true);
        return t;
    });

    private Ui() {
    }

    /** 在后台线程执行任务，成功/失败回调在 FX 线程。 */
    public static void async(java.util.concurrent.Callable<Void> task,
                             Consumer<String> onSuccess, Consumer<Exception> onError) {
        POOL.submit(() -> {
            try {
                task.call();
                if (onSuccess != null) Platform.runLater(() -> onSuccess.accept(null));
            } catch (Exception e) {
                if (onError != null) {
                    Platform.runLater(() -> onError.accept(e));
                } else {
                    Platform.runLater(() -> error("操作失败", e));
                }
            }
        });
    }

    /** 泛型版本：后台任务可携带返回值。 */
    public static <T> void async2(java.util.concurrent.Callable<T> task,
                                  Consumer<T> onSuccess, Consumer<Exception> onError) {
        POOL.submit(() -> {
            try {
                T result = task.call();
                if (onSuccess != null) Platform.runLater(() -> onSuccess.accept(result));
            } catch (Exception e) {
                if (onError != null) {
                    Platform.runLater(() -> onError.accept(e));
                } else {
                    Platform.runLater(() -> error("操作失败", e));
                }
            }
        });
    }

    /** 带进度回调的异步任务（进度回调也切到 FX 线程）。 */
    public static void asyncProgress(
            java.util.function.Consumer<java.util.function.Consumer<String>> taskWithProgress,
            Consumer<String> progress,
            Consumer<String> onSuccess,
            Consumer<Exception> onError) {
        POOL.submit(() -> {
            try {
                taskWithProgress.accept(s -> Platform.runLater(() -> progress.accept(s)));
                if (onSuccess != null) Platform.runLater(() -> onSuccess.accept(null));
            } catch (Exception e) {
                if (onError != null) {
                    Platform.runLater(() -> onError.accept(e));
                } else {
                    Platform.runLater(() -> error("操作失败", e));
                }
            }
        });
    }

    public static void error(String title, Exception e) {
        error(title, describe(e));
    }

    /** 拼接异常类名、message 与根因链，避免弹窗只剩一句被截断的路径。 */
    private static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 6) {
            if (depth > 0) sb.append("\n原因：");
            sb.append(cur.getClass().getSimpleName());
            String msg = cur.getMessage();
            if (msg != null && !msg.isBlank()) sb.append(": ").append(msg);
            cur = cur.getCause();
            depth++;
        }
        return sb.toString().isBlank() ? "未知错误" : sb.toString();
    }

    /** 主窗口句柄：弹窗挂到它身上，避免弹窗跑到主窗后面/被当成“没反应”。 */
    public static volatile javafx.stage.Window dialogOwner = null;

    /**
     * 列表滚轮接管：无论 ListView 处于何种布局/嵌套，滚轮事件都会先经过
     * 本过滤器，直接驱动垂直滚动条（decrement/increment），保证滚轮一定
     * 能滚动列表（修复实例管理等处原生滚轮失效）。无滚动需求时交给默认行为。
     */
    public static void bindWheelScroll(javafx.scene.control.ListView<?> list) {
        list.addEventFilter(javafx.scene.input.ScrollEvent.SCROLL, e -> {
            javafx.scene.control.ScrollBar bar = null;
            for (javafx.scene.Node n : list.lookupAll(".scroll-bar")) {
                if (n instanceof javafx.scene.control.ScrollBar b
                        && b.getOrientation() == javafx.geometry.Orientation.VERTICAL) {
                    bar = b;
                    break;
                }
            }
            if (bar == null || !bar.isVisible()) return; // 无滚动需求
            double d = e.getDeltaY();
            if (d == 0) return;
            int steps = (int) Math.ceil(Math.abs(d) / 12.0); // 一格 deltaY≈40 → 3 步
            if (d > 0) {
                for (int i = 0; i < steps; i++) bar.decrement();
            } else {
                for (int i = 0; i < steps; i++) bar.increment();
            }
            e.consume();
        });
    }

    /** 页面切换动效时长（毫秒）；-Djwh.pageAnimMs=0 可关闭动画（低配/无障碍）。 */
    private static int pageAnimMs() {
        try {
            int v = Integer.parseInt(System.getProperty("jwh.pageAnimMs", "230").trim());
            if (v < 0) v = 0;
            if (v > 2000) v = 2000;
            return v;
        } catch (Exception e) {
            return 230;
        }
    }

    /** 页面切换动效（进入）：新页面从右侧滑入并淡入，通用翻页手感。 */
    public static void pageIn(javafx.scene.Node node) {
        if (node == null) return;
        int ms = pageAnimMs();
        if (ms == 0) {
            node.setTranslateX(0);
            node.setOpacity(1);
            return;
        }
        node.setTranslateX(52);
        node.setOpacity(0);
        javafx.animation.TranslateTransition tt = new javafx.animation.TranslateTransition(
                javafx.util.Duration.millis(ms), node);
        tt.setFromX(52);
        tt.setToX(0);
        tt.setInterpolator(javafx.animation.Interpolator.SPLINE(0.22, 0.61, 0.36, 1));
        javafx.animation.FadeTransition ft = new javafx.animation.FadeTransition(
                javafx.util.Duration.millis(Math.max(1, ms * 8 / 10)), node);
        ft.setFromValue(0);
        ft.setToValue(1);
        javafx.animation.ParallelTransition pt = new javafx.animation.ParallelTransition(tt, ft);
        pt.play();
    }

    /** 页面切换动效（退出）：向右滑出并淡出，结束后执行 after（清空覆盖层等收尾）。 */
    public static void pageOut(javafx.scene.Node node, Runnable after) {
        if (node == null) {
            if (after != null) after.run();
            return;
        }
        int ms = pageAnimMs();
        if (ms == 0) {
            node.setTranslateX(0);
            node.setOpacity(1);
            if (after != null) after.run();
            return;
        }
        javafx.animation.TranslateTransition tt = new javafx.animation.TranslateTransition(
                javafx.util.Duration.millis(Math.max(1, ms * 8 / 10)), node);
        tt.setFromX(node.getTranslateX());
        tt.setToX(52);
        tt.setInterpolator(javafx.animation.Interpolator.SPLINE(0.55, 0.06, 0.68, 0.19));
        javafx.animation.FadeTransition ft = new javafx.animation.FadeTransition(
                javafx.util.Duration.millis(Math.max(1, ms * 7 / 10)), node);
        ft.setFromValue(node.getOpacity());
        ft.setToValue(0);
        javafx.animation.ParallelTransition pt = new javafx.animation.ParallelTransition(tt, ft);
        pt.setOnFinished(e -> {
            node.setTranslateX(0);
            node.setOpacity(1);
            if (after != null) after.run();
        });
        pt.play();
    }

    public static void error(String title, String msg) {
        javafx.scene.control.Label body = new javafx.scene.control.Label(msg == null ? "" : msg);
        body.setWrapText(true);
        body.setMaxWidth(460);
        body.setStyle("-fx-font-size:13px;");
        new JwhDialog<Void>(title, body, java.util.List.of(
                new JwhDialog.ButtonDef<>("确定", null, true))).showAndWait();
    }

    /** 信息提示 sink：LauncherApp 启动时注册后，info 改为窗口内 toast（不弹窗）。 */
    public static volatile java.util.function.Consumer<String> toastSink = null;

    public static void info(String title, String msg) {
        String text = (title == null || title.isBlank() ? "" : title + "：") + msg;
        if (toastSink != null) {
            toastSink.accept(text);
            return;
        }
        javafx.scene.control.Label body = new javafx.scene.control.Label(msg == null ? "" : msg);
        body.setWrapText(true);
        body.setMaxWidth(430);
        body.setStyle("-fx-font-size:13px;");
        new JwhDialog<Void>(title, body, java.util.List.of(
                new JwhDialog.ButtonDef<>("确定", null, true))).showAndWait();
    }

    public static boolean confirm(String title, String msg) {
        javafx.scene.control.Label body = new javafx.scene.control.Label(msg == null ? "" : msg);
        body.setWrapText(true);
        body.setMaxWidth(430);
        body.setStyle("-fx-font-size:13px;");
        Boolean ok = new JwhDialog<Boolean>(title, body, java.util.List.of(
                new JwhDialog.ButtonDef<>("确定", Boolean.TRUE, false),
                new JwhDialog.ButtonDef<>("取消", Boolean.FALSE, true))).showAndWait();
        return Boolean.TRUE.equals(ok);
    }

    /**
     * 整合包导出选项：勾选是否把存档一起打包 + 选包格式（CurseForge / Modrinth）。
     *
     * @return null=取消；否则 [0]=是否含存档(1/0)、[1]=格式(0=CurseForge, 1=Modrinth)
     */
    public static int[] packExportOptions(String title, String msg, boolean hasSaves) {
        javafx.scene.control.Label body = new javafx.scene.control.Label(msg);
        body.setWrapText(true);
        body.setMaxWidth(470);

        javafx.scene.control.CheckBox saves = new javafx.scene.control.CheckBox("包含存档 saves（世界进度一起打包）");
        if (!hasSaves) {
            saves.setText("包含存档 saves（这个实例里没有存档）");
            saves.setDisable(true);
            saves.setSelected(false);
        }

        javafx.scene.control.RadioButton cf = new javafx.scene.control.RadioButton(
                "CurseForge 结构（.zip）：常见启动器与 CurseForge 认");
        javafx.scene.control.RadioButton mr = new javafx.scene.control.RadioButton(
                "Modrinth 结构（.mrpack）：Modrinth App / Prism 认");
        javafx.scene.control.ToggleGroup tg = new javafx.scene.control.ToggleGroup();
        cf.setToggleGroup(tg);
        mr.setToggleGroup(tg);
        cf.setSelected(true);

        javafx.scene.control.Label hint = new javafx.scene.control.Label(
                "两种格式都能再拖回本启动器导入；内容一样，只是清单文件不同。");
        hint.setWrapText(true);
        hint.setMaxWidth(470);
        hint.setStyle("-fx-text-fill:" + TEXT_DIM + "; -fx-font-size:12px;");

        javafx.scene.layout.VBox box = new javafx.scene.layout.VBox(10,
                body, new javafx.scene.control.Separator(), saves, cf, mr, hint);
        box.setPadding(new javafx.geometry.Insets(4, 0, 0, 0));

        Boolean ok = new JwhDialog<Boolean>(title, box, java.util.List.of(
                new JwhDialog.ButtonDef<>("确定", Boolean.TRUE, false),
                new JwhDialog.ButtonDef<>("取消", Boolean.FALSE, true))).showAndWait();
        if (!Boolean.TRUE.equals(ok)) return null;
        return new int[]{saves.isSelected() ? 1 : 0, mr.isSelected() ? 1 : 0};
    }

    /**
     * 单行文本输入弹窗（服务器地址之类）。
     *
     * @return 用户填的内容（已 trim）；取消或留空返回 null
     */
    public static String promptText(String title, String msg, String initial, String placeholder) {
        javafx.scene.control.Label body = new javafx.scene.control.Label(msg);
        body.setWrapText(true);
        body.setMaxWidth(430);

        javafx.scene.control.TextField field = new javafx.scene.control.TextField(initial == null ? "" : initial);
        field.setPromptText(placeholder == null ? "" : placeholder);
        field.setPrefWidth(430);
        field.setStyle("-fx-background-color:" + BG_LIGHT + "; -fx-text-fill:" + TEXT + ";"
                + "-fx-prompt-text-fill:#8a9099; -fx-background-radius:6;"
                + "-fx-border-color:" + BORDER + "; -fx-border-radius:6; -fx-padding:7 9 7 9; -fx-font-size:13px;");

        javafx.scene.layout.VBox box = new javafx.scene.layout.VBox(10, body, field);
        box.setPadding(new javafx.geometry.Insets(4, 0, 0, 0));

        Boolean ok = new JwhDialog<Boolean>(title, box, java.util.List.of(
                new JwhDialog.ButtonDef<>("确定", Boolean.TRUE, false),
                new JwhDialog.ButtonDef<>("取消", Boolean.FALSE, true))).showAndWait();
        // 弹窗打开后光标直接落在输入框里
        javafx.application.Platform.runLater(field::requestFocus);
        if (!Boolean.TRUE.equals(ok)) return null;
        String v = field.getText() == null ? "" : field.getText().trim();
        return v.isEmpty() ? null : v;
    }

    /**
     * 实例重命名输入框（三按钮：确定 / 恢复默认 / 取消）。
     *
     * @return 新名称（已 trim）；空串表示「恢复默认名称」；null 表示取消
     */
    public static String promptInstanceName(String title, String msg, String initial, String placeholder) {
        javafx.scene.control.Label body = new javafx.scene.control.Label(msg == null ? "" : msg);
        body.setWrapText(true);
        body.setMaxWidth(430);

        javafx.scene.control.TextField field =
                new javafx.scene.control.TextField(initial == null ? "" : initial);
        field.setPromptText(placeholder == null ? "" : placeholder);
        field.setPrefWidth(430);
        field.setStyle("-fx-background-color:" + BG_LIGHT + "; -fx-text-fill:" + TEXT + ";"
                + "-fx-prompt-text-fill:#8a9099; -fx-background-radius:6;"
                + "-fx-border-color:" + BORDER + "; -fx-border-radius:6; -fx-padding:7 9 7 9; -fx-font-size:13px;");

        javafx.scene.layout.VBox box = new javafx.scene.layout.VBox(10, body, field);
        box.setPadding(new javafx.geometry.Insets(4, 0, 0, 0));

        String ok = new JwhDialog<String>(title, box, java.util.List.of(
                new JwhDialog.ButtonDef<>("确定", "ok", false),
                new JwhDialog.ButtonDef<>("恢复默认", "", false),
                new JwhDialog.ButtonDef<>("取消", null, true))).showAndWait();
        if (ok == null) return null;
        if (ok.isEmpty()) return "";
        String v = field.getText() == null ? "" : field.getText().trim();
        return v.isEmpty() ? "" : v;
    }

    /** 进度对话框句柄：后台线程可安全更新状态文本与进度值，结束后关闭对话框。 */
    public static final class ProgressHandle {
        private final javafx.stage.Stage stage;
        private final javafx.scene.control.Label label;
        private final javafx.scene.control.ProgressBar bar;
        /** 百分比文字（未要求显示时为 null）。 */
        private final javafx.scene.control.Label pctLabel;

        private ProgressHandle(javafx.stage.Stage stage, javafx.scene.control.Label label,
                               javafx.scene.control.ProgressBar bar,
                               javafx.scene.control.Label pctLabel) {
            this.stage = stage;
            this.label = label;
            this.bar = bar;
            this.pctLabel = pctLabel;
        }

        /** 更新状态文本（线程安全，内部切回 FX 线程）。 */
        public void setMessage(String msg) {
            if (msg == null) return;
            Platform.runLater(() -> label.setText(msg));
        }

        /**
         * 更新确定进度值（线程安全，内部切回 FX 线程）。
         * 传入 NaN 或负值时回退为不确定滚动动画；值按 0..1 截断。
         */
        public void setProgress(double v) {
            Platform.runLater(() -> {
                if (bar == null) return;
                if (Double.isNaN(v) || v < 0) {
                    bar.setProgress(javafx.scene.control.ProgressBar.INDETERMINATE_PROGRESS);
                    if (pctLabel != null) pctLabel.setText("");
                } else {
                    double f = Math.min(1.0, Math.max(0.0, v));
                    bar.setProgress(f);
                    if (pctLabel != null) pctLabel.setText((int) Math.round(f * 100) + "%");
                }
            });
        }

        /** 关闭进度对话框（线程安全）。 */
        public void close() {
            Platform.runLater(stage::close);
        }
    }

    /**
     * 打开一个带确定进度条的模态进度对话框（非阻塞等待），用于下载/更新等后台长任务。
     * 任务在后台线程执行：状态文本通过 {@link ProgressHandle#setMessage} 更新，
     * 进度值通过 {@link ProgressHandle#setProgress} 上报；未上报数值时进度条保持 0。
     */
    public static ProgressHandle progressDialog(String title, String message) {
        return progressDialog(title, message, false);
    }

    /**
     * 同上，showPercent=true 时在进度条下方右侧显示百分比数字（导入整合包这类长任务用）。
     */
    public static ProgressHandle progressDialog(String title, String message, boolean showPercent) {
        javafx.stage.Stage stage = new javafx.stage.Stage(javafx.stage.StageStyle.TRANSPARENT);
        stage.setTitle(title);

        javafx.scene.control.Label label = new javafx.scene.control.Label(message == null ? "" : message);
        label.setWrapText(true);
        // 文案标签同样钉死 430：遇到 mods/xxx-1.2.3.jar 这种超长不可断词，标签最小宽度会被
        // 撑大，整个弹窗跟着变宽，进度条也会被拉长——这就是「进度条大小跟着路径变」的另一半原因
        label.setMinWidth(430);
        label.setPrefWidth(430);
        label.setMaxWidth(430);
        // 进度窗固定深色壳体：跟随主题的半透明底会让后面的主界面透出来，文字糊成一片
        label.setStyle("-fx-text-fill:#e8eaed; -fx-font-size:13px;");

        javafx.scene.control.ProgressBar bar = new javafx.scene.control.ProgressBar();
        bar.setProgress(0.0);
        // 三段宽度一起钉死 430：只设 prefWidth 时，短文案会把弹窗收窄、长文案把进度条拉长，
        // 进度条宽度跟着状态文字变，看起来像条被挤扁的进度条
        bar.setPrefWidth(430);
        bar.setMinWidth(430);
        bar.setMaxWidth(430);
        bar.setStyle("-fx-accent:" + ACCENT + ";");

        // 百分比数字单独一行右对齐：进度条本体保持 430 宽不被挤压
        javafx.scene.control.Label pctLabel =
                showPercent ? new javafx.scene.control.Label("") : null;
        javafx.scene.Node barArea;
        if (pctLabel != null) {
            pctLabel.setMaxWidth(430);
            pctLabel.setAlignment(javafx.geometry.Pos.CENTER_RIGHT);
            pctLabel.setStyle("-fx-text-fill:#9aa3ae; -fx-font-size:12px;");
            barArea = new javafx.scene.layout.VBox(6, bar, pctLabel);
        } else {
            barArea = bar;
        }

        javafx.scene.layout.VBox box = new javafx.scene.layout.VBox(12, label, barArea);
        box.setPadding(new javafx.geometry.Insets(20, 22, 20, 22));
        box.setStyle("-fx-background-color:rgba(16,19,24,0.96); -fx-background-radius:16;"
                + "-fx-border-radius:16; -fx-border-color:rgba(255,255,255,0.10); -fx-border-width:1;"
                + "-fx-effect:dropshadow(gaussian, rgba(0,0,0,0.45), 24, 0.2, 0, 8);");

        javafx.scene.Scene scene = new javafx.scene.Scene(box);
        scene.setFill(javafx.scene.paint.Color.TRANSPARENT);
        applyStylesheet(scene);
        stage.setScene(scene);
        stage.setResizable(false);
        stage.initModality(javafx.stage.Modality.WINDOW_MODAL);

        javafx.stage.Window owner = dialogOwner;
        if (owner == null) {
            for (javafx.stage.Window w : javafx.stage.Window.getWindows()) {
                if (w instanceof javafx.stage.Stage s && s.isShowing()) {
                    owner = w;
                    break;
                }
            }
        }
        if (owner != null && owner.isShowing()) {
            stage.initOwner(owner);
        }
        stage.setOnShown(ev -> {
            try {
                javafx.stage.Window o = stage.getOwner();
                if (o != null) {
                    stage.setX(o.getX() + (o.getWidth() - stage.getWidth()) / 2);
                    stage.setY(o.getY() + (o.getHeight() - stage.getHeight()) / 2);
                }
            } catch (Exception ignored) {
            }
        });
        stage.show();
        return new ProgressHandle(stage, label, bar, pctLabel);
    }

    /**
     * 按渲染宽度把文本裁到 lines 行以内，超出部分补「…」。
     * Label 开了 wrapText 后 JavaFX 不会给省略号，超长简介会被硬切成半句（实测 Q22），
     * 这里先用同字号的 Text 量宽再二分裁剪，保证末尾一定能看到省略号。
     */
    public static String fitLines(String s, double width, double fontSize, int lines) {
        if (s == null || s.isEmpty() || width <= 0 || lines <= 0) return s == null ? "" : s;
        String single = s.replace("\r\n", " ").replace('\n', ' ');
        javafx.scene.text.Text probe = new javafx.scene.text.Text();
        probe.setFont(javafx.scene.text.Font.font(fontSize));
        probe.setText(single);
        if (probe.getLayoutBounds().getWidth() <= width * lines) return single;
        String ell = "…";
        probe.setText(ell);
        double budget = width * lines - probe.getLayoutBounds().getWidth();
        if (budget <= 0) return ell;
        int lo = 0;
        int hi = single.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            probe.setText(single.substring(0, mid));
            if (probe.getLayoutBounds().getWidth() <= budget) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return single.substring(0, lo).trim() + ell;
    }
}
