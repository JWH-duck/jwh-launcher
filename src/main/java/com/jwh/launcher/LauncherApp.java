package com.jwh.launcher;

import com.jwh.launcher.auth.AuthService;
import com.jwh.launcher.auth.MicrosoftAuthenticator;
import com.jwh.launcher.config.ConfigManager;
import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.game.GameLauncher;
import com.jwh.launcher.game.JavaFinder;
import com.jwh.launcher.game.InstanceMeta;
import com.jwh.launcher.game.LocalVersions;
import com.jwh.launcher.download.ModpackInstaller;
import com.jwh.launcher.download.ModrinthApi;
import com.jwh.launcher.download.PackInstaller;
import com.jwh.launcher.ui.CommunityView;
import com.jwh.launcher.ui.DownloadView;
import com.jwh.launcher.ui.HomeView;
import com.jwh.launcher.ui.AboutView;
import com.jwh.launcher.ui.AnimatedBackground;
import com.jwh.launcher.ui.AuthLoginView;
import com.jwh.launcher.ui.GameLogSink;
import com.jwh.launcher.ui.LogView;
import com.jwh.launcher.ui.LoginView;
import com.jwh.launcher.ui.MultiplayerView;
import com.jwh.launcher.ui.MoreView;
import com.jwh.launcher.ui.SettingsView;
import com.jwh.launcher.ui.ThanksView;
import com.jwh.launcher.ui.SkinsView;
import com.jwh.launcher.ui.Ui;
import com.jwh.launcher.util.ModpackImporter;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 主窗口：左侧导航（主页 / 下载 / 设置）+ 右侧内容区 + 顶栏账号区 + 底部状态栏。
 * 全局共享配置、账号服务、版本扫描与 Java 列表。
 */
public class LauncherApp extends Application {

    /** 应用版本号：单一来源为 pom.xml 版本，经 {@link Versions} 统一解析（打包注入属性 / classpath 清单 / 兜底）。 */
    public static final String APP_VERSION = Versions.current();

    /** 启动器所在目录（自更新文件、头像日志等落点）。打包后为 exe 所在目录，jar 直跑时为工作目录。 */
    public static java.nio.file.Path appDir() {
        String exe = System.getProperty("jpackage.app-path");
        if (exe != null && !exe.isBlank()) {
            java.nio.file.Path p = java.nio.file.Path.of(exe).toAbsolutePath();
            if (Files.isRegularFile(p)) return p.getParent();
        }
        return java.nio.file.Path.of(System.getProperty("user.dir", ".")).toAbsolutePath();
    }

    public LauncherConfig config;
    public AuthService auth;
    public GameLauncher gameLauncher;
    public LocalVersions localVersions;
    public List<JavaFinder.JavaRuntime> javaRuntimes;
    /** 当前已选 Java 的路径（由设置页 / 主页修改）。 */
    public volatile String selectedJavaPath = "";
    /** 上次全盘 Java 扫描的时刻（毫秒），用于节流，避免每次点启动都重扫。 */
    private volatile long lastJavaScanMs = 0L;
    private static final long JAVA_RESCAN_MIN_MS = 3000L;

    /**
     * Java 匹配结果。
     * javaExe 为 null = 电脑上没有可用的 Java；actualMajor 为实际将用的 Java 主版本；
     * needMajor 为该版本官方要求；autoUpgraded = 因需求自动从配置/默认切到更高版本。
     */
    public record JavaChoice(Path javaExe, int needMajor, int actualMajor, boolean autoUpgraded) {
        public boolean satisfied() {
            return javaExe != null && actualMajor >= needMajor;
        }
    }

    /**
     * 解析启动游戏用的 Java（随游戏版本自动匹配，不再死守单一版本）：
     * 1) 手动指定：尊重选择（实际版本若低于需求，由 UI 弹窗提示）；
     * 2) 配置指定：满足需求则用，不满足视为失效交给自动匹配；
     * 3) 自动匹配：从已装 Java 中选 >= 需求的最低版本；都没有则用最高版本（标记不满足，由 UI 引导下载）。
     */
    public JavaChoice resolveJava(String mcVersion, JavaFinder.JavaRuntime manual) {
        int need = gameLauncher.requiredJavaMajor(mcVersion);
        // 1) 手动指定
        if (manual != null && !manual.isAuto() && manual.javaExe() != null) {
            return new JavaChoice(manual.javaExe(), need, javaMajorOf(manual), false);
        }
        // 2) 配置指定：正好满足就照用；配高了但装了同版本运行时，优先换同版本
        String cfg = config.javaPath;
        if (cfg != null && !cfg.isBlank()) {
            Path p = Path.of(cfg);
            if (Files.exists(p)) {
                int m = majorOfPath(p);
                if (m == need) return new JavaChoice(p, need, m, false);
                if (m > need) {
                    // 例如设置里选着 Java 25、这个包要 21：只要机器上已有 21，就直接自动用 21，
                    // 不能拿「Java 版本过高」去让玩家再下载一遍。
                    if (javaRuntimes == null) refreshJavaRuntimes();
                    JavaFinder.JavaRuntime same = javaByMajor(javaRuntimes, need);
                    if (same != null) return new JavaChoice(same.javaExe(), need, need, true);
                    JavaFinder.JavaRuntime managedHit = managedJavaFor(need);
                    if (managedHit != null) return new JavaChoice(managedHit.javaExe(), need, managedHit.major(), true);
                    return new JavaChoice(p, need, m, false);
                }
                // 低于需求 → 继续自动匹配
            }
        }
        // 3) 自动匹配：缓存里没有"满足所需版本"的 Java（例如启动器开着的时候玩家刚装了
        //    新 Java，或旧 Java 从环境变量里被挤掉）→ 节流重扫一次，装完就能立刻用上
        long nowMs = System.currentTimeMillis();
        if (javaRuntimes == null || !hasJavaAtLeast(javaRuntimes, need)) {
            if (javaRuntimes == null || nowMs - lastJavaScanMs > JAVA_RESCAN_MIN_MS) {
                refreshJavaRuntimes();
            }
        }
        if (javaRuntimes != null && !javaRuntimes.isEmpty()) {
            JavaFinder.JavaRuntime best = null;
            for (var r : javaRuntimes) {
                if (r.major() >= need && (best == null || r.major() < best.major())) best = r;
            }
            if (best != null) {
                // 有同主版本的 Java 时优先用同版本：21 的包不能因为还装了 25 就被判「版本过高」，
                // 再提示玩家去下一个 21（那份很可能早就装好了，只是没被选中）。
                if (best.major() > need) {
                    JavaFinder.JavaRuntime same = javaByMajor(javaRuntimes, need);
                    if (same != null) best = same;
                }
                return new JavaChoice(best.javaExe(), need, best.major(), true);
            }
            // 全部低于需求：先用启动器自管目录里那个「正是所需主版本」的运行时
            //（扫描被超时/杀毒拖慢时列表可能是旧的），实在没有才走 UI 下载引导。
            JavaFinder.JavaRuntime managedHit = managedJavaFor(need);
            if (managedHit != null) return new JavaChoice(managedHit.javaExe(), need, managedHit.major(), true);
            // 用最高版本，标记不满足（UI 引导下载）
            JavaFinder.JavaRuntime top = javaRuntimes.get(0);
            return new JavaChoice(top.javaExe(), need, top.major(), false);
        }
        JavaFinder.JavaRuntime managedOnly = managedJavaFor(need);
        if (managedOnly != null) return new JavaChoice(managedOnly.javaExe(), need, managedOnly.major(), true);
        return new JavaChoice(null, need, -1, false);
    }

    /**
     * 「提示去下载 Java」之前的强制复查：无视扫描节流，当场再扫一遍磁盘和启动器自管目录。
     *
     * <p>玩家反馈的问题：系统里明明装了 Java（常常是装在 D 盘 / 自定义目录，或刚装完启动器
     * 还没重扫），启动器却提示「没检测到 Java / 版本不够」并让他下载一份 —— 于是 runtime 下
     * 多出用不上的 jre-17 / jre-21 / jre-25，还得手工删。这里在弹窗和下载之前再认一次，
     * 认出来就直接用，认不出才真的去下载。</p>
     *
     * <p>会做一次完整扫描（含注册表查询），必须在后台线程调用。</p>
     */
    public JavaChoice recheckJava(String mcVersion) {
        try {
            refreshJavaRuntimes();
        } catch (Exception ignored) {
        }
        return resolveJava(mcVersion, null);
    }

    /** 列表里主版本正好等于 major 的那一项（没有返回 null）。 */    private JavaFinder.JavaRuntime javaByMajor(List<JavaFinder.JavaRuntime> list, int major) {
        if (list == null) return null;
        for (JavaFinder.JavaRuntime r : list) {
            if (r != null && javaMajorOf(r) == major) return r;
        }
        return null;
    }

    /**
     * 在启动器自管的 runtime 目录里找满足需求的那个 Java（不依赖扫描列表）。
     *
     * <p>玩家点「下载 Java」装好的运行时一直躺在 {@code runtime/jre-<major>}，但扫描可能因为
     * 杀毒软件拦 java.exe、或列表缓存过期而看不到它；只看列表就会出现「明明装过、又被提示再下」。</p>
     */
    private JavaFinder.JavaRuntime managedJavaFor(int need) {
        int[] tried = {need, 21, 17, 25};
        for (int m : tried) {
            if (m <= 0) continue;
            try {
                Path home = com.jwh.launcher.game.JavaDownload.installDirOf(m);
                Path exe = home.resolve("bin").resolve(com.jwh.launcher.util.OSUtil.isWindows() ? "java.exe" : "java");
                if (!Files.isRegularFile(exe)) continue;
                String ver = JavaFinder.readVersion(exe);
                int major = JavaFinder.parseMajor(ver);
                if (major < need) continue;
                JavaFinder.JavaRuntime rt = new JavaFinder.JavaRuntime(exe, major, ver);
                rememberRuntime(rt);
                return rt;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** 把一个确认可用的运行时装进列表与「已识别路径」，让设置页/下次启动都能看到。 */
    private void rememberRuntime(JavaFinder.JavaRuntime rt) {
        if (rt == null || rt.javaExe() == null || config == null) return;
        String p = rt.javaExe().toString();
        List<JavaFinder.JavaRuntime> list = javaRuntimes == null ? new ArrayList<>() : new ArrayList<>(javaRuntimes);
        boolean has = false;
        for (JavaFinder.JavaRuntime r : list) {
            if (r != null && r.javaExe() != null && r.javaExe().toString().equalsIgnoreCase(p)) {
                has = true;
                break;
            }
        }
        if (!has) list.add(rt);
        list.sort(java.util.Comparator.comparingInt((JavaFinder.JavaRuntime r) -> r.major()).reversed());
        javaRuntimes = list;
        boolean changed = false;
        if (config.javaKnownPaths == null) config.javaKnownPaths = new ArrayList<>();
        boolean known = false;
        for (String s : config.javaKnownPaths) {
            if (s != null && s.trim().equalsIgnoreCase(p)) {
                known = true;
                break;
            }
        }
        if (!known) {
            config.javaKnownPaths.add(0, p);
            if (config.javaKnownPaths.size() > 24) {
                config.javaKnownPaths = new ArrayList<>(config.javaKnownPaths.subList(0, 24));
            }
            changed = true;
        }
        if (changed) ConfigManager.save(config);
    }

    private boolean hasJavaAtLeast(List<JavaFinder.JavaRuntime> list, int need) {
        if (list == null) return false;
        for (JavaFinder.JavaRuntime r : list) {
            if (r != null && javaMajorOf(r) >= need) return true;
        }
        return false;
    }

    /**
     * 全盘扫描 Java 并回写"已识别路径"。
     *
     * <p>玩家先装 Java 17 再装 Java 21 时，后装的安装器通常会把 JAVA_HOME / PATH 改成 21，
     * 17 就只剩目录里那一份。这里把每次扫到的路径记进配置，下一次扫描时即使环境变量变了，
     * 只要文件还在就继续纳入列表 —— 已装版本不会因为装了新版本而"消失"。</p>
     *
     * <p>可在后台线程调用（只在路径集合变化时才写盘）。</p>
     */
    public synchronized List<JavaFinder.JavaRuntime> refreshJavaRuntimes() {
        if (config == null) {
            javaRuntimes = JavaFinder.find();
            lastJavaScanMs = System.currentTimeMillis();
            return javaRuntimes;
        }
        JavaFinder.remember(config.javaKnownPaths);
        List<JavaFinder.JavaRuntime> found = JavaFinder.find();
        lastJavaScanMs = System.currentTimeMillis();

        // 新扫到的排前面，历史路径（文件仍存在）补在后面，上限 24 条
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        for (JavaFinder.JavaRuntime r : found) {
            if (r != null && r.javaExe() != null) merged.add(r.javaExe().toString());
        }
        for (String s : config.javaKnownPaths) {
            if (s == null || s.isBlank()) continue;
            try {
                if (Files.isRegularFile(Path.of(s.trim()))) merged.add(s.trim());
            } catch (Exception ignored) {
            }
        }
        List<String> paths = new ArrayList<>(merged);
        if (paths.size() > 24) paths = new ArrayList<>(paths.subList(0, 24));
        if (!paths.equals(config.javaKnownPaths)) {
            config.javaKnownPaths = paths;
            ConfigManager.save(config);
        }
        javaRuntimes = found;
        if (selectedJavaPath.isEmpty() && !found.isEmpty()) {
            selectedJavaPath = found.get(0).javaExe().toString();
        }
        return found;
    }

    private int javaMajorOf(JavaFinder.JavaRuntime r) {
        if (r.major() > 0) return r.major();
        return majorOfPath(r.javaExe());
    }

    private int majorOfPath(Path javaExe) {
        try {
            return JavaFinder.parseMajor(JavaFinder.readVersion(javaExe));
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 由启动器自己下载并安装指定主版本的 Java（JRE zip 解到配置目录的 runtime 下），
     * 装完立刻登记、选中并写盘，玩家不需要离开启动器、不需要管理员权限。
     *
     * <p>这是「玩家去官网下 Java」的替代路径：那条路要下 168 MB 的 JDK MSI、要过 UAC，
     * 失败时表现为"装完启动器读不到"，而且会被镜像站的 WAF 拦。</p>
     */
    public void installJava(int major) {
        Ui.ProgressHandle progress = Ui.progressDialog("正在安装 Java " + major, "准备下载…");
        java.util.concurrent.atomic.AtomicReference<JavaFinder.JavaRuntime> got =
                new java.util.concurrent.atomic.AtomicReference<>();
        Ui.asyncProgress(
                sink -> {
                    try {
                        got.set(com.jwh.launcher.game.JavaDownload.install(major, sink));
                    } catch (Exception ex) {
                        throw new RuntimeException(ex.getMessage(), ex);
                    }
                },
                msg -> {
                    setStatus(msg);
                    progress.setMessage(msg);
                },
                ok -> {
                    progress.close();
                    JavaFinder.JavaRuntime rt = got.get();
                    refreshJavaRuntimes();
                    if (rt != null && rt.javaExe() != null) {
                        selectedJavaPath = rt.javaExe().toString();
                        config.javaPath = selectedJavaPath;
                        if (!config.javaKnownPaths.contains(selectedJavaPath)) {
                            config.javaKnownPaths.add(0, selectedJavaPath);
                        }
                        ConfigManager.save(config);
                        // 设置页正开着时必须同步刷新下拉，否则玩家点「下载 Java」后看到的是旧选项
                        if (settingsView != null) settingsView.applyJavaList();
                        Ui.info("Java " + rt.major() + " 已就绪",
                                "已安装到：\n" + rt.javaExe().getParent().getParent()
                                        + "\n\n已自动选中该 Java，可以直接启动游戏了。");
                    }
                },
                e -> {
                    progress.close();
                    Ui.error("Java 安装失败", e);
                });
    }

    /**
     * 从启动器的 Java 列表里移除一项（只改配置，不动磁盘文件）。
     *
     * <p>玩家自己装 / 系统自带的 Java 用这个：启动器没有权限也不该去删别人的安装目录。
     * 若移除的正是当前选中的 Java，选择回到「自动选择」，下次启动按游戏版本重新匹配。</p>
     */
    public void forgetJava(Path javaExe) {
        if (javaExe == null) return;
        String p = javaExe.toString();
        if (javaRuntimes != null) {
            javaRuntimes.removeIf(r -> r == null || r.javaExe() == null || r.javaExe().toString().equalsIgnoreCase(p));
        }
        if (config.javaKnownPaths != null) {
            config.javaKnownPaths.removeIf(s -> s == null || s.trim().equalsIgnoreCase(p));
        }
        if (config.javaPath != null && config.javaPath.trim().equalsIgnoreCase(p)) {
            config.javaPath = "";
        }
        if (selectedJavaPath != null && selectedJavaPath.trim().equalsIgnoreCase(p)) {
            selectedJavaPath = "";
        }
        ConfigManager.save(config);
        if (settingsView != null) settingsView.applyJavaList();
    }

    /**
     * 删除启动器自己下载的 Java（整目录），并从列表里移除。
     *
     * <p>只对 {@code runtime/jre-*} 生效；系统或玩家自装的 Java 返回 false，不会删任何文件。</p>
     */
    public boolean deleteManagedJava(Path javaExe) {
        boolean removed = com.jwh.launcher.game.JavaDownload.removeManaged(javaExe);
        if (removed) forgetJava(javaExe);
        return removed;
    }

    /** 打开外部网页（如 Java 下载引导、维基页面）。 */
    public void openUrl(String url) {
        try {
            getHostServices().showDocument(url);
            return;
        } catch (Throwable ignored) {
            // 宿主机没有配置默认浏览器处理器时退回 AWT
        }
        try {
            java.awt.Desktop.getDesktop().browse(new java.net.URI(url));
        } catch (Throwable ignored) {
            // 两种方式都不可用时静默，避免打断界面
        }
    }

    /** 更新流程是否正在进行：主更新与后台补层共用同一写目录，进行中禁止另起一条写流程。 */
    private volatile boolean updating = false;

    /**
     * 更新提示弹窗：更新说明单独放进定高滚动区，逐条「·」换行显示，
     * 长说明不再挤成一整块贴在介绍文字后面（实测更新弹窗排版问题）。
     */
    private boolean showUpdatePrompt(com.jwh.launcher.update.Updater.UpdateInfo info) {
        Label kicker = new Label("更新公告");
        kicker.setStyle("-fx-text-fill:#e8a6d3; -fx-font-size:11px; -fx-font-weight:bold;");

        Label title = new Label("新版本已准备好");
        title.setStyle("-fx-text-fill:#ffffff; -fx-font-size:23px; -fx-font-weight:bold;");

        Label version = new Label("v" + APP_VERSION + "  →  v" + info.version());
        version.setStyle("-fx-text-fill:#f0b6dd; -fx-font-size:11px; -fx-font-weight:bold;"
                + "-fx-background-color:rgba(217,130,194,0.14); -fx-background-radius:9;"
                + "-fx-border-color:rgba(217,130,194,0.30); -fx-border-radius:9; -fx-padding:5 10;");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox headRow = new HBox(10, kicker, spacer, version);
        headRow.setAlignment(Pos.CENTER_LEFT);

        Label head = new Label("当前版本 v" + APP_VERSION + "，发现新版本 v" + info.version() + "。");
        head.setWrapText(true);
        head.setMaxWidth(500);
        head.setStyle("-fx-text-fill:#cdbfd8; -fx-font-size:12.5px;");

        String notes = normalizeNotes(info.notes());
        Label notesTitle = new Label("本次更新内容");
        notesTitle.setStyle("-fx-text-fill:#ffffff; -fx-font-size:12px; -fx-font-weight:bold;");
        javafx.scene.Node noteNode;
        if (notes.isEmpty()) {
            Label empty = new Label("（本次更新未提供更新说明）");
            empty.setStyle("-fx-text-fill:#a99bb5; -fx-font-size:12px;");
            noteNode = empty;
        } else {
            Label notesLabel = new Label(notes);
            notesLabel.setWrapText(true);
            notesLabel.setMaxWidth(476);
            notesLabel.setStyle("-fx-text-fill:#cdbfd8; -fx-font-size:12px; -fx-line-spacing:4;");
            noteNode = notesLabel;
        }
        VBox notesCard = new VBox(8, notesTitle, noteNode);
        notesCard.setPadding(new Insets(12, 14, 12, 14));
        notesCard.setStyle("-fx-background-color:rgba(10,7,16,0.48); -fx-background-radius:10;"
                + "-fx-border-color:rgba(217,130,194,0.18); -fx-border-radius:10;");

        Label tip = new Label("更新完成后启动器会自动重启，是否现在下载并更新？");
        tip.setWrapText(true);
        tip.setMaxWidth(500);
        tip.setStyle("-fx-text-fill:#a99bb5; -fx-font-size:12px;");

        VBox box = new VBox(12, headRow, title, head, notesCard, tip);
        box.setMaxWidth(500);
        java.util.List<com.jwh.launcher.ui.JwhDialog.ButtonDef<Boolean>> btns = new java.util.ArrayList<>();
        btns.add(new com.jwh.launcher.ui.JwhDialog.ButtonDef<>("现在更新", true, false));
        btns.add(new com.jwh.launcher.ui.JwhDialog.ButtonDef<>("以后再说", false, true));
        Boolean go = new com.jwh.launcher.ui.JwhDialog<Boolean>(
                "软件更新公告", box, btns).showAndWait();
        return Boolean.TRUE.equals(go);
    }

    /** 更新说明规整：统一换行、每条「·」独占一行并统一前缀，避免一整段难读。 */
    private static String normalizeNotes(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String n = raw.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (!n.contains("\n")) {
            // 上游常常把多条说明塞进一行用「·」分隔，这里把它拆回列表
            n = n.replaceAll("\\s*·\\s*", "\n· ");
            if (n.startsWith("· ")) n = n.substring(2);
        }
        StringBuilder out = new StringBuilder();
        for (String line : n.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("·") || t.startsWith("【") || t.startsWith("#")) {
                out.append(t).append('\n');
            } else {
                out.append("· ").append(t).append('\n');
            }
        }
        return out.toString().trim();
    }

    /** 下载并应用更新：完成后自动重启启动器（供「关于」页手动检查与启动自动检查共用）。 */
    public void startUpdate(com.jwh.launcher.update.Updater.UpdateInfo info) {
        if (updating) return;
        // 联机中更新 = 房客先卡顿、随后全部超时：更新要重启启动器并收掉联机内核。
        // 玩家侧的「发版后丢失联机」就是房主在房间里直接更新造成的，这里必须先确认。
        if (inMultiplayerRoom() && !confirmUpdateBreaksRoom()) return;
        updating = true;
        Ui.ProgressHandle progress = Ui.progressDialog("正在更新", "准备下载更新…");
        // 落地覆盖外置音乐前先松开播放器句柄，避免正在播放的 mp3 被占用导致覆盖失败。
        releaseMusicAudio();
        Ui.asyncProgress(progressSink -> {
                    try {
                        new com.jwh.launcher.update.Updater(appDir(), APP_VERSION)
                                .onProgress(progressSink)
                                .onProgressNumeric(progress::setProgress)
                                .onAudioRelease(this::releaseMusicAudio)
                                .downloadAndApply(info);
                    } catch (Exception ex) {
                        updating = false;
                        progress.close();
                        // 保留根因 message 与 cause，避免被无 message 的包装异常吞掉真实报错。
                        throw new RuntimeException(ex.getMessage(), ex);
                    }
                },
                msg -> {
                    setStatus(msg);
                    progress.setMessage(msg);
                },
                ok -> {
                    progress.close();
                    Ui.info("更新完成", "更新包已就绪，启动器将自动重启并完成更新。");
                    System.exit(0);
                },
                e -> {
                    updating = false;
                    progress.close();
                    Ui.error("更新失败", e);
                });
    }

    /** 当前是否还挂在联机房间里：房主、房客，以及「房号还在、状态没回到 offline」的空档都算。 */
    private boolean inMultiplayerRoom() {
        try {
            if (com.jwh.launcher.net.RelayService.isHostingRoom()) return true;
            String code = MultiplayerView.activeShortCode();
            if (code != null && !code.isBlank()) return true;
            com.jwh.launcher.net.RelayService.State s = com.jwh.launcher.net.RelayService.state();
            return s != null && (s.isHost() || s.isGuest());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 联机中要更新时的确认框。
     *
     * <p>更新会重启启动器并收掉联机内核：房客先卡顿、随后全部掉线超时，房号还会在大厅里
     * 挂成一间点不进去的幽灵房。玩家反馈的「发版后丢失联机」就是房主在房间里直接更新造成的，
     * 所以这里必须先问清楚，并且选择继续时先把房号释放干净。</p>
     */
    private boolean confirmUpdateBreaksRoom() {
        Label title = new Label("正在联机，确定现在更新？");
        title.setStyle("-fx-text-fill:#ffffff; -fx-font-size:20px; -fx-font-weight:bold;");
        Label body = new Label("更新会重启启动器并断开当前联机：房客会先卡顿，随后全部连接超时。\n"
                + "建议先在房间里点「断开联机」，等朋友退出后再更新。");
        body.setWrapText(true);
        body.setMaxWidth(460);
        body.setStyle("-fx-text-fill:#cdbfd8; -fx-font-size:12.5px; -fx-line-spacing:3;");
        VBox box = new VBox(12, title, body);
        box.setMaxWidth(470);
        java.util.List<com.jwh.launcher.ui.JwhDialog.ButtonDef<Boolean>> btns = new java.util.ArrayList<>();
        btns.add(new com.jwh.launcher.ui.JwhDialog.ButtonDef<>("先断开联机再更新", true, false));
        btns.add(new com.jwh.launcher.ui.JwhDialog.ButtonDef<>("取消", false, true));
        Boolean go = new com.jwh.launcher.ui.JwhDialog<Boolean>("联机中更新提醒", box, btns).showAndWait();
        if (!Boolean.TRUE.equals(go)) return false;
        // 先把房号在服务端释放掉，再收联机状态：否则重启后大厅里会留一间连不上的幽灵房。
        try {
            com.jwh.launcher.net.RelayService.State rs = com.jwh.launcher.net.RelayService.state();
            String code = MultiplayerView.activeShortCode();
            if (rs != null && rs.isHost() && code != null && !code.isBlank()) {
                com.jwh.launcher.net.RoomCodeService.releaseOnExit(code, 1200);
            }
        } catch (Exception ignored) {
        }
        try {
            com.jwh.launcher.net.RelayService.idle();
        } catch (Exception ignored) {
        }
        return true;
    }

    /** 标题栏高度（px）：导航与动画背景均从此高度之下开始。 */
    private static final double TITLE_BAR_HEIGHT = 40.0;
    /**
     * 内容区底衬：底色与内容区完全一致，垫在内容区下面。
     *
     * <p>导航展开时整页会右推 126px（padding 一次性到位 + translateX 反向补偿），
     * 如果内容区底下什么都不铺，页面右推后窗口右缘会露出一条随动画变宽/变窄的空缝——
     * 玩家看到的就是「窗口右侧跟着导航抽搐」。有了这层同色底衬，那条缝永远是同一块底色。</p>
     */
    private final javafx.scene.layout.Region contentBackdrop = new javafx.scene.layout.Region();
    /** 内容区 + 底衬的外壳，避免动内容区自身尺寸影响固定 1000×650 的版面。 */
    private final StackPane contentHolder = new StackPane();
    private final StackPane content = new StackPane();
    {
        // 固定左侧避让：常规模式收起态留 64px；常驻留白模式恒留 190px，导航展开只盖这段留白
        content.setStyle("-fx-padding: 0 0 0 " + (NAV_GUTTER ? 190 : 64) + ";");
    }
    /** 全页详情覆盖层：独立页面铺满整个窗口，盖住顶栏账号区、左侧导航与状态栏。 */
    private final StackPane pageLayer = new StackPane();
    /** 左侧悬浮导航层：叠在内容之上，悬停拓宽时不挤压中心内容布局。 */
    private javafx.scene.layout.AnchorPane navLayer;
    private final Label statusLabel = new Label("就绪");
    /** 状态文字浮动层：右下角叠加，不再占用底部独立状态行（对标设计稿，底部由内容背景铺满）。 */
    private javafx.scene.layout.AnchorPane statusOverlay;
    /** 主窗口根布局（背景随自定义主题刷新）。 */
    private BorderPane root;
    /** 最外层堆叠：内置动态背景层（最底） + 根布局 + 全页覆盖层。 */
    private StackPane shell;
    /** 外壳圆角裁剪矩形（随窗口尺寸自适应）。 */
    private javafx.scene.shape.Rectangle shellClip;
    /** 内置动态背景（默认模式启用，图片 / 透明模式移除并停止动画）。 */
    private AnimatedBackground animatedBg;
    /** 主窗口（透明模式下用于无边框拖动 / 最小化 / 关闭）。 */
    private Stage stage;
    private double dragX, dragY;
    /** 顶栏账号区：头像 + ID + 登录类型。 */
    private final javafx.scene.image.ImageView avatarView = new javafx.scene.image.ImageView();
    private final Label idLabel = new Label("…");
    private final Label typeLabel = new Label("");
    /** 顶栏右上角的内置音乐播放器（全页面共用一份，切页不中断播放）。 */
    private com.jwh.launcher.ui.MusicBar musicBar;

    /** 拖入整合包导入中标志：同一时间只允许一个包在装，避免拖两次互相踩目录。 */
    private volatile boolean packImporting;
    /** 当前导入进度对话框；导入结束、失败或取消时由 {@link #closePackProgress()} 关闭。 */
    private Ui.ProgressHandle packProgress;
    /** 导入总进度折算器：把安装器各阶段折算成一条总进度。 */
    private final com.jwh.launcher.ui.PackProgress packProgressModel =
            new com.jwh.launcher.ui.PackProgress();

    /** 顶栏音乐播放器（可能尚未构建，调用方自行判空）。 */
    public com.jwh.launcher.ui.MusicBar musicBar() {
        return musicBar;
    }

    /**
     * 更新落地覆盖外置资源前调用：暂停并释放背景音乐解码器，松开正被占用的 mp3 句柄。
     * 钩子在更新后台线程触发，操作播放器需切回 FX 线程。
     */
    private void releaseMusicAudio() {
        if (musicBar != null) {
            javafx.application.Platform.runLater(musicBar::releaseForUpdate);
        }
    }
    private HomeView homeView;
    private DownloadView downloadView;
    private CommunityView communityView;
    private com.jwh.launcher.ui.MultiplayerRoomView multiplayerRoomView;
    private com.jwh.launcher.ui.MultiplayerLobbyView multiplayerLobbyView;
    private LoginView loginView;
    private SkinsView skinsView;
    private SettingsView settingsView;
    private MoreView moreView;
    /** 「更多」整页根节点：判断当前是否停留在此页（动态背景与内容底色都要用）。 */
    private javafx.scene.Node moreRoot;
    private LogView logView;
    private AboutView aboutView;
    /** 共享游戏输出日志区（主页已移除，展示于左侧导航「日志」页）。 */
    public final javafx.scene.control.TextArea gameLog = new javafx.scene.control.TextArea();
    /**
     * 游戏日志落屏器：后台线程只入队，FX 线程每 250ms 合并写一次。
     * mod 多的整合包一次加载几万行输出，逐行 runLater 会把 FX 线程压住 —— 卡顿的主要来源。
     */
    public final GameLogSink gameLogSink = new GameLogSink(gameLog);

    /** 主界面 Scene（在加载页阶段就建好并预热，主窗一开就是成品）。 */
    private Scene bootScene;
    /** 是否透明窗口模式（加载页阶段已按配置决定）。 */
    private boolean transparentWindow;
    /** 加载页的加载项清单（懒构建，一次）。 */
    private java.util.List<BootStep> bootPlanList;

    @Override
    public void start(Stage stage) {
        this.stage = stage;
        // 日志落屏器（合并 250ms 一次），必须在 FX 线程启动
        gameLogSink.start();
        // 自更新脚本收尾后可能残留（cmd 正在读取 bat 时无法自删）：启动时顺手清掉。
        try {
            java.nio.file.Files.deleteIfExists(appDir().resolve("jwh-update.bat"));
            java.nio.file.Files.deleteIfExists(appDir().resolve("jwh-update.vbs"));
        } catch (Exception ignored) {
        }
        // 加载页先顶上：这里立刻返回，让 JavaFX 先把加载页画出来，
        // 再照下面的加载项一项一项往下做——玩家看到的第一帧是加载页而不是白屏/未响应。
        com.jwh.launcher.ui.Splash.show();
        if (com.jwh.launcher.ui.Splash.isShowing()) {
            com.jwh.launcher.util.BootGuard.markWindowShown("加载页");
        }
        com.jwh.launcher.ui.Splash.progressNow("正在启动 JWH Launcher…", 0.05);
        // 必须等加载页真的画出来再往下走：初始化是同步跑的，一旦直接开跑，
        // 加载页会在被渲染出来之前就被主窗盖掉（实测靠帧计数仍然太早，改用固定停顿）。
        javafx.animation.PauseTransition gate =
                new javafx.animation.PauseTransition(javafx.util.Duration.millis(280));
        gate.setOnFinished(e -> bootStep(stage, 0));
        gate.play();
    }

    /** 加载页上的一项：一条状态文案 + 目标进度 + 真正要干的活。 */
    private static final class BootStep {
        final String text;
        final double frac;
        final Runnable work;
        /** 非空表示这一项是异步的：把「干完的通知」交给它，由它自己在后台跑完再回调。 */
        java.util.function.Consumer<Runnable> async;

        BootStep(String text, double frac, Runnable work) {
            this.text = text;
            this.frac = frac;
            this.work = work;
        }

        /** 异步项：耗时联网的活放后台线程，跑完调 done，加载页照常动画不卡。 */
        static BootStep async(String text, double frac, java.util.function.Consumer<Runnable> job) {
            BootStep s = new BootStep(text, frac, null);
            s.async = job;
            return s;
        }
    }

    /**
     * 按顺序执行加载项：报进度 → 干活 → 歇一小下（让进度条动画和界面重绘跟得上）
     * → 下一项。全部走完（进度到 100%）才打开启动器。
     */
    private void bootStep(Stage stage, int idx) {
        if (bootPlanList == null) {
            bootPlanList = buildBootPlan(stage);
        }
        if (idx >= bootPlanList.size()) {
            finishBoot(stage);
            return;
        }
        BootStep s = bootPlanList.get(idx);
        com.jwh.launcher.ui.Splash.progress(s.text, s.frac);
        if (s.async != null) {
            // 异步项：等它回调「干完了」再进下一项；最多等 8 秒，站点再慢也不把加载页拖死
            final java.util.concurrent.atomic.AtomicBoolean settled =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            Runnable done = () -> {
                if (!settled.compareAndSet(false, true)) return;
                javafx.application.Platform.runLater(() -> pauseThenNext(stage, idx));
            };
            javafx.animation.PauseTransition guard =
                    new javafx.animation.PauseTransition(javafx.util.Duration.seconds(8));
            guard.setOnFinished(e -> done.run());
            guard.play();
            try {
                s.async.accept(done);
            } catch (Throwable t) {
                System.err.println("[boot] " + s.text + " 启动失败: " + t);
                done.run();
            }
            return;
        }
        try {
            s.work.run();
        } catch (Throwable t) {
            // 单项失败不阻断整个启动，跳到下一项（与旧行为一致：初始化出错也不该卡死在加载页）
            System.err.println("[boot] " + s.text + " 失败: " + t);
        }
        pauseThenNext(stage, idx);
    }

    /** 160ms 让进度条动画看得见地往前爬，又不至于把启动拖得太长，然后进下一项。 */
    private void pauseThenNext(Stage stage, int idx) {
        javafx.animation.PauseTransition step =
                new javafx.animation.PauseTransition(javafx.util.Duration.millis(160));
        step.setOnFinished(e -> bootStep(stage, idx + 1));
        step.play();
    }

    /**
     * 加载页上真正要做的事：配置 → 环境 → 账号 → 启动模块 → Java → 内存/下载源
     * → 主题 → 界面骨架 → 各子页面预建 → 渲染预热 → 资源。共 15 项。
     */
    private java.util.List<BootStep> buildBootPlan(Stage stage) {
        java.util.List<BootStep> plan = new java.util.ArrayList<>();
        plan.add(new BootStep("正在读取配置文件…", 0.09, () -> config = ConfigManager.load()));
        plan.add(new BootStep("正在校验运行环境…", 0.15, this::sanitizeConfig));
        plan.add(new BootStep("正在初始化账号服务…", 0.21, () -> {
            MicrosoftAuthenticator.init(config);
            auth = new AuthService(config);
        }));
        plan.add(new BootStep("正在准备游戏启动模块…", 0.27, () -> {
            gameLauncher = new GameLauncher(config);
            localVersions = new LocalVersions(config);
            if (config.javaPath != null && !config.javaPath.isBlank()) {
                selectedJavaPath = config.javaPath;
            }
        }));
        plan.add(new BootStep("正在探测 Java 运行时…", 0.33, () ->
                Ui.async2(() -> refreshJavaRuntimes(), found -> {
                    if (selectedJavaPath.isEmpty() && found != null && !found.isEmpty()) {
                        selectedJavaPath = found.get(0).javaExe().toString();
                    }
                }, e -> { /* 静默：无 Java 时由设置页 / 启动引导兜底 */ })));
        plan.add(new BootStep("正在分配内存与检测下载源…", 0.39, () -> {
            applyAutoMemory();
            autoSelectSource();
        }));
        plan.add(new BootStep("正在应用主题与界面样式…", 0.45, () -> {
            transparentWindow = "transparent".equals(config.bgMode);
            // 两种模式均用透明窗口：窗口内自绘标题栏，并由外壳圆角裁剪出圆角窗口
            stage.initStyle(StageStyle.TRANSPARENT);
            Ui.applyTheme(config);
            // 信息提示改走窗口内 toast（不弹窗），错误与危险确认仍用弹窗
            Ui.toastSink = this::showToast;
        }));
        plan.add(new BootStep("正在构建主界面框架…", 0.53, () -> {
            bootScene = buildScene(stage);
            Ui.applyStylesheet(bootScene);
        }));
        plan.add(new BootStep("正在预建下载中心页面…", 0.62, this::ensureDownload));
        // 皮肤站账号：启动时就把皮肤/披风拉到本地（后台线程，页面动画不卡），
        // 这样进皮肤库页直接有内容，不用等进页面才联网。
        plan.add(BootStep.async("正在同步 LittleSkin 皮肤站…", 0.66, done -> {
            new Thread(() -> {
                try {
                    if (com.jwh.launcher.auth.LittleSkinSync.prefetch(config)) {
                        ConfigManager.save(config);
                        // 站点换肤/撤肤发生在启动加载阶段时，主页小人和账号卡要跟着换，
                        // 否则本次运行会一直挂着开机那一刻读到的旧图
                        javafx.application.Platform.runLater(this::refreshAll);
                    }
                } catch (Throwable t) {
                    System.err.println("[boot] LittleSkin 同步失败: " + t);
                } finally {
                    done.run();
                }
            }, "JWH-LittleSkin-Prefetch").start();
        }));
        plan.add(new BootStep("正在预建实例与皮肤库页面…", 0.69, () -> {
            ensureSkins();
            ensureSettings();
        }));
        plan.add(new BootStep("正在预建日志与账号页面…", 0.75, () -> {
            ensureLog();
            ensureAbout();
            loginContent();
        }));
        plan.add(new BootStep("正在预热界面渲染…", 0.83, () -> {
            prepareStage(stage);
            warmUpLayout();
        }));
        plan.add(new BootStep("正在加载界面资源…", 0.90, () -> {
            loadIcons(stage);
            warmUpLayout();
        }));
        plan.add(new BootStep("正在保存运行配置…", 0.96, () -> {
            ConfigManager.save(config);
            warmUpLayout();
        }));
        plan.add(new BootStep("准备就绪", 1.0, () -> { }));
        return plan;
    }

    /** 把 Scene 挂到主窗（还不 show），设好标题尺寸。 */
    private void prepareStage(Stage stage) {
        if (bootScene == null) return;
        stage.setScene(bootScene);
        stage.setTitle("JWH Launcher - Minecraft 启动器 v" + APP_VERSION);
        // 窗口尺寸固定 1000×650：不被内容撑大、也不可拖拽拉伸；内容超宽换行、超高滚动
        stage.setWidth(1000);
        stage.setHeight(650);
        stage.setMinWidth(1000);
        stage.setMinHeight(650);
        stage.setMaxWidth(1000);
        stage.setMaxHeight(650);
        stage.setResizable(false);
    }

    private void loadIcons(Stage stage) {
        try {
            stage.getIcons().add(new javafx.scene.image.Image(getClass().getResourceAsStream("/icon_256.png")));
        } catch (Exception ignored) {
        }
    }

    /**
     * 渲染预热：在没有 show 的情况下把整棵界面树跑一遍 CSS 与布局。
     * 这一步做完，主窗一出现就是排好版的成品，不会再「先露白再慢慢排」。
     */
    private void warmUpLayout() {
        if (bootScene == null || bootScene.getRoot() == null) return;
        try {
            bootScene.getRoot().applyCss();
            bootScene.getRoot().layout();
        } catch (Throwable ignored) {
        }
    }

    /** 进度到 100% 后按住一会儿，让玩家看清「加载完成」，再打开启动器。 */
    private void finishBoot(Stage stage) {
        com.jwh.launcher.ui.Splash.progress("载入完成，正在打开启动器…", 1.0);
        javafx.animation.PauseTransition hold =
                new javafx.animation.PauseTransition(javafx.util.Duration.millis(460));
        hold.setOnFinished(e -> showLauncher(stage));
        hold.play();
    }

    /** 真正的「打开启动器」：主窗 show → 加载页淡出 → 钉尺寸 → 环境自检 → 后台查更新。 */
    private void showLauncher(Stage stage) {
        if (bootScene == null) {
            // 极端兜底：界面没建出来也别卡死在加载页
            bootScene = buildScene(stage);
            stage.setScene(bootScene);
            stage.setTitle("JWH Launcher - Minecraft 启动器 v" + APP_VERSION);
        }
        final Scene scene = bootScene;
        // 全屏 ↔ 窗口来回切时，Windows 下偶发 Scene 尺寸停在全屏尺寸：
        // 窗口缩回来了、内容却还按 1920×1080 排版，看起来就是「整个界面突然变大、右边和下面被裁掉」。
        // 进全屏时记下原尺寸，退出时把窗口尺寸和布局都强制刷回去。
        final double[] winSize = {stage.getWidth(), stage.getHeight()};
        stage.fullScreenProperty().addListener((ov, wasFull, isFull) -> {
            if (isFull) {
                winSize[0] = stage.getWidth();
                winSize[1] = stage.getHeight();
            } else {
                javafx.application.Platform.runLater(() -> {
                    if (!stage.isFullScreen()) {
                        stage.setWidth(winSize[0]);
                        stage.setHeight(winSize[1]);
                    }
                    scene.getRoot().requestLayout();
                });
            }
        });
        stage.show();
        com.jwh.launcher.util.BootGuard.markWindowShown("主窗口");
        // 弹窗（Ui.confirm / Ui.error）统一挂到主窗口，避免弹窗跑到窗口后面被误判为“没反应”
        com.jwh.launcher.ui.Ui.dialogOwner = stage;
        // 主窗出现后让加载页淡出（300ms），视觉上就是加载页退场、启动器浮现
        com.jwh.launcher.ui.Splash.finish();
        // 加载页结束、主窗真正进入视野后，主页小人自动打一次招呼（仅本次启动播一次）
        javafx.application.Platform.runLater(() -> {
            if (homeView != null) homeView.autoGreet();
        });
        // 窗口固定 1000×650：show 后立刻钉一次、再延时 500ms 钉一次，压过系统恢复
        stage.setResizable(false);
        stage.setMaxWidth(1000);
        stage.setMaxHeight(650);
        stage.setMinWidth(1000);
        stage.setMinHeight(650);
        stage.setWidth(1000);
        stage.setHeight(650);
        javafx.application.Platform.runLater(() -> javafx.application.Platform.runLater(() -> {
            stage.setWidth(1000);
            stage.setHeight(650);
        }));
        javafx.animation.PauseTransition pinSize =
                new javafx.animation.PauseTransition(javafx.util.Duration.millis(500));
        pinSize.setOnFinished(e -> {
            stage.setWidth(1000);
            stage.setHeight(650);
        });
        pinSize.play();

        // 后台预握 CDN 连接：玩家打开下载中心时第一批图标不用再等 TLS 握手（失败静默）
        com.jwh.launcher.download.IconCache.warmup();

        // 开发自检：-Djwh.uishot=<目录> 时把联机大厅与创建面板按真实渲染导成 PNG（默认关闭，不影响正常启动）
        String uiShotDir = System.getProperty("jwh.uishot", "").trim();
        if (!uiShotDir.isEmpty()) {
            com.jwh.launcher.ui.UiSelfShot.run(this, stage, uiShotDir);
        }

        // 环境引导只在玩家主动点「启动游戏」且没有任何已安装实例时弹出（启动时不再打断进入）

        // 后台静默检查更新：发现新版本时弹窗询问（无网/更新源不可用时静默跳过）
        javafx.application.Platform.runLater(() -> Ui.async2(
                () -> new com.jwh.launcher.update.Updater(appDir(), APP_VERSION,
                        config == null ? "stable" : config.updateChannel).check(),
                info -> {
                    // 主页版本行跟随真实检查结果：有新版本写「可更新至 vX」，没有则写「已是最新版」，
                    // 不再出现「（最新）」与更新弹窗同时存在的自相矛盾。
                    if (homeView != null) {
                        homeView.setUpdateStatus(info == null ? null : info.version(), true);
                    }
                    if (info != null) {
                        boolean go = showUpdatePrompt(info);
                        if (go) startUpdate(info);
                    }
                },
                e -> { /* 静默忽略检查失败，不影响使用 */ }));

        // 后台静默补齐缺失/过期的外置资源层（主程序已是最新时也会触发；层文件用到时才读取，无需重启）
        javafx.application.Platform.runLater(() -> Ui.async2(
                () -> new com.jwh.launcher.update.Updater(appDir(), APP_VERSION).pendingLayers(),
                layers -> {
                    if (layers != null && !layers.isEmpty()) {
                        // 主更新正在进行时跳过本轮补层，避免两条流程并发写同一临时目录与 layers.json。
                        if (updating) return;
                        // 联机中不补层：补层要下载上百 MB，房主的上行被占满时房客会先卡顿、
                        // 随后大面积超时（玩家反馈的「发版后丢联机」）。推迟到下次启动再补。
                        if (inMultiplayerRoom()) {
                            setStatus("联机中，资源补齐推迟到下次启动");
                            return;
                        }
                        Ui.asyncProgress(progress -> {
                                    try {
                                        new com.jwh.launcher.update.Updater(appDir(), APP_VERSION)
                                                .onProgress(progress)
                                                .onAudioRelease(this::releaseMusicAudio)
                                                .applyLayers(layers);
                                    } catch (Exception ex) {
                                        throw new RuntimeException(ex.getMessage(), ex);
                                    }
                                },
                                this::setStatus,
                                ok -> {
                                    // 后台补层不重启进程：落地完成后重新随机播一首。
                                    if (musicBar != null && musicBar.hasTracks()) musicBar.autoPlay();
                                },
                                e -> { /* 静默忽略补层失败，不影响使用 */ });
                    }
                },
                e -> { /* 静默忽略补层失败，不影响使用 */ }));

        stage.setOnCloseRequest(e -> {
            ConfigManager.save(config);
            // 房主关窗口 = 关房间：立刻释放房号，让这间房从联机大厅消失。
            // 房客退出不碰别人的房号，只释放自己作为房主时开的那间。
            try {
                com.jwh.launcher.net.RelayService.State rs = com.jwh.launcher.net.RelayService.state();
                String shortCode = MultiplayerView.activeShortCode();
                if (rs != null && rs.isHost() && shortCode != null && !shortCode.isBlank()) {
                    com.jwh.launcher.net.RoomCodeService.releaseOnExit(shortCode, 1200);
                }
            } catch (Exception ignored) {
            }
            // 关闭窗口 → 进程退出这一段，历史上出现过「窗口没了、任务管理器里 JWH-Launcher.exe / javaw
            // 一直挂着」：Platform.exit() 只结束 JavaFX 线程，任何非守护线程（自建线程池、本地 HttpServer、
            // 子进程守护线程等）都会把 JVM 挂住，而 jpackage 的 exe 又在等 JVM，于是整套一起不退。
            // 这里让 JavaFX 正常收尾，再起一个守护线程兜底：能正常退出的进程不受影响（守护线程不阻止
            // JVM 结束）；退不掉的在 2.5 秒后被强制结束。配置与房号已在上面同步写完，不会丢数据。
            Platform.exit();
            Thread exitGuard = new Thread(() -> {
                try {
                    Thread.sleep(2500L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
                Runtime.getRuntime().halt(0);
            }, "jwh-exit-guard");
            exitGuard.setDaemon(true);
            exitGuard.start();
        });
    }


    /**
     * 配置消毒：配置文件里的路径可能来自其他电脑（打包分发后首次运行，或
     * 拷贝了别人的配置）。启动时校验关键路径，不存在的自动回退默认值，
     * 避免启动器去读其它电脑的路径（如 C:\Users\xxx）而报错。
     */
    private void sanitizeConfig() {
        boolean changed = false;
        // 游戏目录：非默认值且不存在 → 回退默认；默认值（含便携 .minecraft）即使首次不存在也保留（下载时会自动创建）
        Path mc = Path.of(config.minecraftDir);
        if (!Files.isDirectory(mc) && !config.minecraftDir.equals(LauncherConfig.DEFAULT_MC_DIR)) {
            config.minecraftDir = LauncherConfig.DEFAULT_MC_DIR;
            changed = true;
        }
        // Java 路径：不存在 → 清空（改回自动检测）
        if (!config.javaPath.isBlank() && !Files.isRegularFile(Path.of(config.javaPath))) {
            config.javaPath = "";
            changed = true;
        }
        // 已识别过的 Java：只保留文件仍然存在的（换电脑 / 卸载后自动淘汰）
        if (config.javaKnownPaths != null && !config.javaKnownPaths.isEmpty()) {
            List<String> alive = new ArrayList<>();
            for (String s : config.javaKnownPaths) {
                try {
                    if (s != null && !s.isBlank() && Files.isRegularFile(Path.of(s.trim()))) {
                        alive.add(s.trim());
                    }
                } catch (Exception ignored) {
                }
            }
            if (alive.size() != config.javaKnownPaths.size()) {
                config.javaKnownPaths = alive;
                changed = true;
            }
        }
        // 自定义背景图：不存在 → 清空并回退默认背景
        if (!config.bgImagePath.isBlank() && !Files.isRegularFile(Path.of(config.bgImagePath))) {
            config.bgImagePath = "";
            if ("image".equals(config.bgMode)) {
                config.bgMode = "default";
            }
            changed = true;
        }
        if (changed) {
            ConfigManager.save(config);
        }
    }

    /**
     * 「启动游戏」拦截：玩家点了启动、但本机一个已安装游戏实例都没有时，弹出「缺少运行环境」引导，
     * 提供「打开 Minecraft 官网下载」「去下载中心安装游戏」两个出口。
     *
     * @return 是否弹出了引导（false = 本机其实有实例，调用方按自己的提示走）
     */
    public boolean showMissingGameGuide() {
        if (hasAnyGameVersion()) return false;
        boolean packaged = System.getProperty("jpackage.app-path") != null;
        boolean needJava = !packaged && !isJava17Plus(System.getProperty("java.version", ""));
        showEnvironmentGuide(needJava, true);
        return true;
    }

    /**
     * 环境自检引导：jar 版未装 Java 17+，或未检测到任何已安装游戏版本时，
     * 弹出引导窗并提供「打开官网下载」「去下载中心安装」入口。
     */
    private void showEnvironmentGuide(boolean needJava, boolean noGame) {
        if (!needJava && !noGame) return;

        // 自绘透明 Stage：避免 JavaFX Dialog 自带的系统白色标题栏
        Stage dlg = new Stage(StageStyle.TRANSPARENT);
        dlg.initOwner(stage);
        dlg.initModality(javafx.stage.Modality.WINDOW_MODAL);

        String panelBg = Ui.DARK ? "#1b1f26" : "#ffffff";
        String border = Ui.DARK ? "rgba(255,255,255,0.14)" : "rgba(31,35,40,0.18)";
        String btnBg = Ui.DARK ? "rgba(255,255,255,0.10)" : "rgba(31,35,40,0.06)";
        String btnHover = Ui.DARK ? "rgba(255,255,255,0.18)" : "rgba(31,35,40,0.12)";

        // 自绘标题行：标题 + 关闭按钮
        Label titleLabel = new Label("缺少运行环境");
        titleLabel.setStyle("-fx-font-size:15px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
        Button closeX = new Button("✕");
        closeX.setStyle("-fx-background-color:transparent; -fx-text-fill:" + Ui.TEXT_DIM
                + "; -fx-border-width:0; -fx-padding:2 6; -fx-cursor:hand;");
        closeX.setOnAction(e -> dlg.close());
        closeX.setOnMouseEntered(e -> closeX.setStyle("-fx-background-color:" + btnHover
                + "; -fx-text-fill:" + Ui.TEXT + "; -fx-border-width:0; -fx-padding:2 6; -fx-cursor:hand;"));
        closeX.setOnMouseExited(e -> closeX.setStyle("-fx-background-color:transparent; -fx-text-fill:"
                + Ui.TEXT_DIM + "; -fx-border-width:0; -fx-padding:2 6; -fx-cursor:hand;"));
        javafx.scene.layout.Region spacer = new javafx.scene.layout.Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox titleRow = new HBox(titleLabel, spacer, closeX);
        titleRow.setAlignment(Pos.CENTER_LEFT);

        VBox body = new VBox(10);
        body.setPrefWidth(430);

        Label head = new Label(needJava
                ? "检测到你的电脑未安装 Java 17+ 运行时，JWH 启动器需要 Java 才能运行。"
                : "检测到你的电脑还没有安装 Minecraft 游戏版本：");
        head.setStyle("-fx-font-size:15px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
        head.setWrapText(true);
        body.getChildren().add(head);

        if (needJava) {
            Label l = new Label("点「一键安装 Java」由启动器自己下载 JRE（约 45 MB，多源自动切换），"
                    + "不需要管理员权限，装完自动识别，可直接使用启动器。");
            l.setWrapText(true);
            l.setStyle("-fx-text-fill:" + Ui.TEXT + ";");
            Label link = new Label("想自己装？官网 Java 下载区：https://jwhl.top/#java");
            link.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:13px;");
            body.getChildren().addAll(l, link);
            if (noGame) {
                Label extra = new Label("（另：检测到你也没有游戏版本，可之后在「下载中心」一键下载游戏本体）");
                extra.setWrapText(true);
                extra.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:13px;");
                body.getChildren().add(extra);
            }
        } else {
            Label l = new Label("可到 Minecraft 官网下载游戏客户端，也可以直接使用本启动器「下载中心」"
                    + "一键下载游戏本体（推荐，国内用 BMCLAPI 镜像更快）。");
            l.setWrapText(true);
            l.setStyle("-fx-text-fill:" + Ui.TEXT + ";");
            body.getChildren().add(l);
        }

        // ---- 操作按钮区（左对齐） ----
        HBox btns = new HBox(10);
        btns.setAlignment(Pos.CENTER_LEFT);
        if (needJava) {
            Button go = new Button("一键安装 Java");
            go.setStyle("-fx-background-color:" + Ui.ACCENT + "; -fx-text-fill:white; -fx-font-weight:bold; -fx-padding:8 20;");
            go.setOnAction(e -> {
                dlg.close();
                installJava(21);
            });
            Button site = new Button("打开官网下载");
            site.setStyle("-fx-background-color:" + btnBg + "; -fx-text-fill:" + Ui.TEXT
                    + "; -fx-background-radius:6; -fx-padding:8 20; -fx-cursor:hand;");
            site.setOnAction(e -> {
                try {
                    getHostServices().showDocument("https://jwhl.top/#java");
                } catch (Exception ex) {
                    Ui.error("无法打开浏览器", ex);
                }
                dlg.close();
            });
            btns.getChildren().addAll(go, site);
        } else {
            Button openSite = new Button("打开 Minecraft 官网下载");
            openSite.setStyle("-fx-background-color:" + Ui.ACCENT + "; -fx-text-fill:white; -fx-font-weight:bold; -fx-padding:8 20;");
            openSite.setOnAction(e -> {
                try {
                    getHostServices().showDocument("https://www.minecraft.net/zh-hans");
                } catch (Exception ex) {
                    Ui.error("无法打开浏览器", ex);
                }
                dlg.close();
            });
            btns.getChildren().add(openSite);
            if (noGame) {
                Button openDl = new Button("去「下载中心」安装游戏");
                openDl.setStyle("-fx-background-color:" + btnBg + "; -fx-text-fill:" + Ui.TEXT
                        + "; -fx-background-radius:6; -fx-padding:8 20; -fx-cursor:hand;");
                openDl.setOnAction(e -> {
                    dlg.close();
                    showDownload();
                });
                btns.getChildren().add(openDl);
            }
        }

        // ---- 关闭按钮（右下） ----
        Button closeBtn = new Button("知道了");
        closeBtn.setStyle("-fx-background-color:" + btnBg + "; -fx-text-fill:" + Ui.TEXT
                + "; -fx-background-radius:6; -fx-padding:6 18; -fx-cursor:hand;");
        closeBtn.setOnMouseEntered(e -> closeBtn.setStyle("-fx-background-color:" + btnHover
                + "; -fx-text-fill:" + Ui.TEXT + "; -fx-background-radius:6; -fx-padding:6 18; -fx-cursor:hand;"));
        closeBtn.setOnMouseExited(e -> closeBtn.setStyle("-fx-background-color:" + btnBg
                + "; -fx-text-fill:" + Ui.TEXT + "; -fx-background-radius:6; -fx-padding:6 18; -fx-cursor:hand;"));
        closeBtn.setOnAction(e -> dlg.close());
        HBox closeRow = new HBox(closeBtn);
        closeRow.setAlignment(Pos.CENTER_RIGHT);

        VBox box = new VBox(14, titleRow, body, btns, closeRow);
        box.setPadding(new Insets(16, 20, 16, 20));
        box.setPrefWidth(470);
        box.setStyle("-fx-background-color:" + panelBg + "; -fx-background-radius:16; -fx-border-radius:16;"
                + " -fx-border-color:" + border + ";");

        Scene scene = new Scene(box);
        scene.setFill(javafx.scene.paint.Color.TRANSPARENT);
        Ui.applyStylesheet(scene);
        dlg.setScene(scene);
        dlg.setResizable(false);
        dlg.setOnShown(ev -> {
            javafx.stage.Window o = dlg.getOwner();
            if (o != null) {
                dlg.setX(o.getX() + (o.getWidth() - dlg.getWidth()) / 2);
                dlg.setY(o.getY() + (o.getHeight() - dlg.getHeight()) / 2);
            }
        });
        dlg.show();
    }

    /** Java 版本号 >= 17 判定。 */
    private static boolean isJava17Plus(String ver) {
        if (ver == null || ver.isBlank()) return false;
        try {
            String[] parts = ver.split("\\.");
            int major;
            if (parts[0].equals("1")) {
                major = parts.length > 1 ? Integer.parseInt(parts[1]) : 8;
            } else {
                major = Integer.parseInt(parts[0]);
            }
            return major >= 17;
        } catch (Exception e) {
            return false;
        }
    }

    /** 是否存在至少一个已安装的游戏版本（versions/<id>/<id>.json）。 */
    private boolean hasAnyGameVersion() {
        java.nio.file.Path dir = config.versionsPath();
        if (!java.nio.file.Files.isDirectory(dir)) return false;
        try (var stream = java.nio.file.Files.list(dir)) {
            return stream.filter(java.nio.file.Files::isDirectory).anyMatch(vd ->
                    java.nio.file.Files.exists(vd.resolve(vd.getFileName() + ".json")));
        } catch (Exception e) {
            return false;
        }
    }

    private Scene buildScene(Stage stage) {
        root = new BorderPane();
        root.setStyle(rootBgStyle());

        // 顶栏：图标 + 标题 + 账号（背景从导航宽之后开始，导航在其左侧探出）
        javafx.scene.Node top = buildTopBar(stage);
        root.setTop(wrapTopBar(top));

        // 左侧导航（悬浮层：叠在内容之上，展开拓宽不挤压中心内容）
        VBox nav = buildNav();
        navLayer = new javafx.scene.layout.AnchorPane();
        navLayer.setPickOnBounds(false);
        javafx.scene.layout.AnchorPane.setLeftAnchor(nav, 0.0);
        // 通栏贴窗底：导航竖条从标题栏下沿一直延伸到窗口底部（对标设计稿）
        javafx.scene.layout.AnchorPane.setBottomAnchor(nav, 0.0);
        javafx.scene.layout.AnchorPane.setTopAnchor(nav, TITLE_BAR_HEIGHT);
        navLayer.getChildren().add(nav);

        // 内容区
        homeView = new HomeView(this);
        // 首屏只建主页：下载中心 / 皮肤库 / 设置 / 日志 / 关于 / 账号管理首次点开时才创建。
        // 这几个页面构造时要拉版本清单、皮肤站数据、读目录，一次性全建会让打开启动器时白卡好几秒；
        // 懒建后打开瞬间只做首页，卡顿分摊到「真的点进那一页」的时候。
        downloadView = null;
        communityView = null;
        loginView = null;
        skinsView = null;
        settingsView = null;
        logView = null;
        aboutView = null;
        gameLog.setEditable(false);
        gameLog.setWrapText(true);
        gameLog.setStyle("-fx-control-inner-background:" + Ui.BG_LIGHT + "; -fx-text-fill:" + Ui.TEXT + "; -fx-font-family:Consolas,monospace; -fx-font-size:13px;");
        // 内容区不向上报最小尺寸：子页超出窗口只在内部换行/滚动，不能反向撑大窗口
        content.setMinSize(0, 0);
        content.setPrefSize(1000, 650);
        content.setMaxSize(1000, 650);
        content.getChildren().add(homeView.root());
        // 底衬垫在内容区下面、跟着同一个外壳一起定尺寸；点击穿透，不挡任何交互
        contentBackdrop.setMouseTransparent(true);
        contentBackdrop.setMinSize(0, 0);
        contentHolder.getChildren().setAll(contentBackdrop, content);
        contentHolder.setMinSize(0, 0);
        contentHolder.setPrefSize(1000, 650);
        contentHolder.setMaxSize(1000, 650);
        root.setCenter(contentHolder);
        seedNav("home");

        // 状态文字：右下角浮动叠加，不占底部独立状态行（底部由内容背景铺满，对标设计稿）
        statusLabel.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:13px;");
        statusOverlay = new javafx.scene.layout.AnchorPane();
        statusOverlay.setPickOnBounds(false);
        javafx.scene.layout.AnchorPane.setRightAnchor(statusLabel, 12.0);
        javafx.scene.layout.AnchorPane.setBottomAnchor(statusLabel, 8.0);
        statusOverlay.getChildren().add(statusLabel);

        // 锁定布局尺寸 1000×650：与主窗一致，内容超宽换行、超高滚动，不反向撑大窗口
        root.setPrefSize(1000, 650);
        root.setMinSize(1000, 650);
        root.setMaxSize(1000, 650);
        // 全页详情覆盖层叠在整窗之上：页面打开时顶栏/左导航/状态栏全部被覆盖
        pageLayer.setVisible(false);
        pageLayer.setPickOnBounds(true);
        shell = new StackPane();
        shell.setPrefSize(1000, 650);
        shell.setMinSize(1000, 650);
        shell.setMaxSize(1000, 650);
        applyShellStyle();
        // 圆角裁剪：把背景层 / 根布局 / 覆盖层统一裁成圆角窗口
        shellClip = new javafx.scene.shape.Rectangle();
        shellClip.setArcWidth(24);
        shellClip.setArcHeight(24);
        shellClip.widthProperty().bind(shell.widthProperty());
        shellClip.heightProperty().bind(shell.heightProperty());
        shell.setClip(shellClip);
        // 最底层动态背景仅在主页挂载；再叠根布局与全页覆盖层
        refreshPageBackground();
        shell.getChildren().addAll(root, navLayer, statusOverlay, pageLayer);
        Scene scene = new Scene(shell, 1000, 650);
        // 整合包拖入导入（把 .zip/.jar/.mrpack 拖进窗口即触发）
        enablePackDrop(scene);
        // 透明模式下 Scene 必须透明，否则会挡住桌面壁纸
        scene.setFill(javafx.scene.paint.Color.TRANSPARENT);
        return scene;
    }

    /** 拖放支持：接受整合包压缩包（zip / 7z / rar / jar / mrpack），松手后弹窗确认名字并导入。 */
    private void enablePackDrop(Scene scene) {
        scene.setOnDragOver(e -> {
            if (e.getDragboard().hasFiles()) {
                for (java.io.File f : e.getDragboard().getFiles()) {
                    if (isPackFile(f)) {
                        e.acceptTransferModes(javafx.scene.input.TransferMode.COPY);
                        break;
                    }
                }
            }
            e.consume();
        });
        scene.setOnDragDropped(e -> {
            boolean ok = false;
            if (e.getDragboard().hasFiles()) {
                java.io.File f = e.getDragboard().getFiles().stream()
                        .filter(LauncherApp::isPackFile)
                        .findFirst().orElse(null);
                if (f != null) {
                    importModpack(f);
                    ok = true;
                }
            }
            e.setDropCompleted(ok);
            e.consume();
        });
    }

    private static boolean isPackFile(java.io.File f) {
        if (f == null) return false;
        if (f.isDirectory()) return looksLikePackDir(f, 0);
        if (!f.isFile()) return false;
        String n = f.getName().toLowerCase();
        return n.endsWith(".zip") || n.endsWith(".jar") || n.endsWith(".mrpack")
                || n.endsWith(".7z") || n.endsWith(".rar");
    }

    /** 目录形态（玩家已先解压过）也认，最多往下看一层包裹目录。 */
    private static boolean looksLikePackDir(java.io.File dir, int depth) {
        if (new java.io.File(dir, "manifest.json").isFile()
                || new java.io.File(dir, "modrinth.index.json").isFile()
                || new java.io.File(dir, "modpack.json").isFile()
                || new java.io.File(dir, "mmc-pack.json").isFile()
                || new java.io.File(dir, "mcbbs.packmeta").isFile()
                || new java.io.File(dir, "versions").isDirectory()
                || new java.io.File(dir, ".minecraft").isDirectory()) {
            return true;
        }
        if (depth >= 1) return false;
        java.io.File[] subs = dir.listFiles();
        if (subs == null) return false;
        for (java.io.File s : subs) {
            if (s.isDirectory() && looksLikePackDir(s, depth + 1)) return true;
        }
        return false;
    }

    /** 拖入整合包：先按包内清单判型（不看后缀），再走对应的完整安装流程。全程带进度条。 */
    private void importModpack(java.io.File packFile) {
        if (packImporting) {
            showToast("已有整合包正在导入，等它装完再拖下一个。");
            return;
        }
        packImporting = true;
        packProgressModel.reset();
        // 拖入即给反馈：判型要走外部解压组件读条目，大包可能耗时几秒，先开不确定进度条
        Ui.ProgressHandle ph = Ui.progressDialog("导入整合包", "正在识别整合包…", true);
        ph.setProgress(Double.NaN);
        packProgress = ph;
        setStatus("正在识别整合包…");
        Ui.async2(() -> ModpackImporter.detect(packFile.toPath()),
                det -> onPackDetected(packFile, det),
                ex -> {
                    packImporting = false;
                    closePackProgress();
                    Ui.error("导入整合包失败", new RuntimeException(
                            "压缩包读取失败，可能已损坏。" + (ex.getMessage() == null ? "" : ex.getMessage())));
                });
    }

    /** 关闭导入进度窗（后台线程也可能调用，Ui.ProgressHandle 内部已切回 FX 线程）。 */
    private void closePackProgress() {
        Ui.ProgressHandle ph = packProgress;
        packProgress = null;
        if (ph != null) ph.close();
    }

    private void onPackDetected(java.io.File packFile, ModpackImporter.Detection det) {
        if (!det.known()) {
            packImporting = false;
            closePackProgress();
            Ui.error("导入整合包失败", new RuntimeException("无法识别这个压缩包的结构。\n"
                    + ModpackImporter.explainUnknown(packFile.toPath()) + "\n\n"
                    + "支持 CurseForge / Modrinth / HMCL / MultiMC(Prism) / MCBBS / 带启动器的包 / .minecraft 客户端包，"
                    + "压缩格式 zip / 7z / rar 均可，已解压的文件夹也可以直接拖入。"));
            return;
        }
        String label = switch (det.type()) {
            case CURSEFORGE -> "CurseForge 整合包";
            case MODRINTH -> "Modrinth 整合包";
            case MCBBS -> "MCBBS 整合包";
            case HMCL -> "HMCL 整合包";
            case MMC -> "MultiMC / Prism 整合包";
            case LAUNCHER_BUNDLE -> "打包整合包";
            case COMPRESS -> ".minecraft 客户端包";
            default -> "整合包";
        };
        // 只含清单的 .mrpack：先尝试在下载中心定位同名整合包，命中就跳过去由玩家确认版本
        if (det.type() == ModpackImporter.PackType.MODRINTH) {
            closePackProgress();
            setStatus("正在匹配下载中心的整合包…");
            Ui.async2(() -> locateModrinthPack(packFile.toPath(), det),
                    located -> {
                        if (located == null) {
                            proceedPackInstall(packFile, det, label);
                            return;
                        }
                        packImporting = false;
                        showDownload();
                        DownloadView v = ensureDownload();
                        if (v != null) v.openModpackDetail(located.hit(), located.versionId(), packFile.toPath());
                        setStatus("已定位到整合包，请确认版本后点安装");
                        showToast("这个包来自 Modrinth，已跳到对应整合包页面；确认版本后点「安装」。");
                    },
                    ex -> proceedPackInstall(packFile, det, label));
            return;
        }
        proceedPackInstall(packFile, det, label);
    }

    /** 拖入的整合包在下载中心匹配到的项目。 */
    private record LocatedPack(com.jwh.launcher.download.ModrinthApi.Hit hit, String versionId) {
    }

    /**
     * 按清单标题在 Modrinth 找同名整合包项目。
     *
     * <p>清单里的 name 常常带前缀或括注（实测 {@code [OG] A Better MC} 对应的项目标题是 {@code Better MC}），
     * 所以分三档匹配：完全相同 &gt; 去标点后相同 &gt; 去标点后互相包含。候选再拿 {@code versionId}
     * 与该项目的版本号交叉校验，命中加分。分数不到 70 就返回 null 走普通导入流程，
     * 宁可不下结论，也不把玩家跳到不相干的项目页上去。</p>
     */
    private LocatedPack locateModrinthPack(java.nio.file.Path pack, ModpackImporter.Detection det) {
        try {
            ModpackImporter.ModrinthMeta meta = ModpackImporter.readModrinthMeta(pack, det.basePrefix());
            if (meta == null || meta.name().isBlank()) return null;
            ModrinthApi api = new ModrinthApi();
            // 清单标题常带方括号标签（实测 "[OG] A Better MC" 原样搜返回 0 条），
            // 所以剥掉括注再搜一次，两轮结果按 projectId 去重合并
            java.util.List<ModrinthApi.Hit> hits = new java.util.ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String q : searchQueries(meta.name())) {
                try {
                    for (ModrinthApi.Hit h : api.search(q, ModrinthApi.Type.MODPACK, null, null, 10)) {
                        if (h.projectId() == null || !seen.add(h.projectId())) continue;
                        hits.add(h);
                    }
                } catch (Exception ignored) {
                    // 单轮搜索失败不影响另一轮
                }
            }
            String nName = normTitle(meta.name());
            java.util.List<ModrinthApi.Hit> cands = new java.util.ArrayList<>();
            java.util.Map<String, Integer> scores = new java.util.HashMap<>();
            for (ModrinthApi.Hit h : hits) {
                if (h.title() == null) continue;
                String nTitle = normTitle(h.title());
                int s = 0;
                if (h.title().trim().equalsIgnoreCase(meta.name())) {
                    s = 100;
                } else if (!nTitle.isEmpty() && nTitle.equals(nName)) {
                    s = 90;
                } else if (!nTitle.isEmpty() && !nName.isEmpty()
                        && (nTitle.contains(nName) || nName.contains(nTitle))) {
                    s = 70;
                }
                if (s == 0) continue;
                cands.add(h);
                scores.put(h.projectId(), s);
            }
            if (cands.isEmpty()) return null;
            cands.sort((a, b) -> {
                int byScore = scores.get(b.projectId()) - scores.get(a.projectId());
                return byScore != 0 ? byScore : Long.compare(b.downloads(), a.downloads());
            });
            // 只对前三个候选拉版本清单，避免为一次拖入打十几个请求
            ModrinthApi.Hit best = null;
            int bestScore = -1;
            int limit = Math.min(3, cands.size());
            for (int i = 0; i < limit; i++) {
                ModrinthApi.Hit h = cands.get(i);
                int s = scores.get(h.projectId());
                if (!meta.versionId().isBlank()) {
                    try {
                        for (ModrinthApi.Version v : api.allVersions(h.projectId())) {
                            if (meta.versionId().equals(v.versionNumber())
                                    || meta.versionId().equals(v.id())) {
                                s += 30;
                                break;
                            }
                        }
                    } catch (Exception ignored) {
                        // 版本列表拉不到就不加分，仍按标题相似度决定
                    }
                }
                if (s > bestScore) {
                    bestScore = s;
                    best = h;
                }
            }
            if (best == null || bestScore < 70) return null;
            return new LocatedPack(best, meta.versionId());
        } catch (Exception ex) {
            return null;
        }
    }

    /** 搜索词候选：原始标题，再加一条剥掉 {@code [xxx]} / {@code （xxx）} 括注后的标题。 */
    private static java.util.List<String> searchQueries(String name) {
        java.util.List<String> out = new java.util.ArrayList<>();
        String raw = name == null ? "" : name.trim();
        if (!raw.isEmpty()) out.add(raw);
        String stripped = raw.replaceAll("[\\[【(（][^\\]】)）]*[\\]】)）]", " ")
                .replaceAll("[\\p{P}\\p{Z}\\s]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (!stripped.isEmpty() && !stripped.equalsIgnoreCase(raw)) out.add(stripped);
        return out;
    }

    /** 标题归一化：小写并去掉所有标点与空白，用于容忍 {@code [OG] } 这类前缀。 */
    private static String normTitle(String s) {
        if (s == null) return "";
        return s.toLowerCase(java.util.Locale.ROOT).replaceAll("[\\p{P}\\p{Z}\\s]+", "");
    }

    /** 原导入流程：确认弹窗 → PackInstaller 全程安装。 */
    private void proceedPackInstall(java.io.File packFile, ModpackImporter.Detection det, String label) {
        // 模态确认弹窗与进度窗不能并行，先收掉识别进度窗
        closePackProgress();
        boolean go = Ui.confirm("导入整合包", "检测到 " + label + "：\n" + packFile.getName()
                + "\n\n是否导入？\n将创建独立实例，自动安装所需游戏与加载器并释放全部内容。");
        if (!go) {
            packImporting = false;
            setStatus("已取消导入整合包");
            return;
        }
        final Ui.ProgressHandle ph = Ui.progressDialog("正在导入整合包", label + " · 准备中…", true);
        ph.setProgress(0.04);
        packProgress = ph;
        setStatus("正在导入整合包…");
        // 安装器有些阶段（无头安装加载器、外部解压组件）长时间没有回调，靠定时器缓慢推进兜底
        final javafx.animation.Timeline ticker = new javafx.animation.Timeline(
                new KeyFrame(Duration.millis(500), ev -> ph.setProgress(packProgressModel.tick())));
        ticker.setCycleCount(javafx.animation.Animation.INDEFINITE);
        ticker.play();
        Ui.async2(() -> {
            try {
                PackInstaller inst = new PackInstaller(config);
                // 安装器回调可能来自多个下载线程：进度值走 PackProgress（内部同步），
                // 界面刷新在这里按"百分比变化 / 400ms 一次文字"节流，避免几千次回调刷爆 FX 线程
                final Object gate = new Object();
                final int[] lastPct = {-1};
                final long[] lastMsgAt = {0L};
                return inst.install(packFile.toPath(), det, (step, done, total) -> {
                    double frac = packProgressModel.advance(step, done, total);
                    int pct = (int) Math.round(frac * 100);
                    long now = System.currentTimeMillis();
                    boolean showPct;
                    boolean showMsg;
                    synchronized (gate) {
                        showPct = pct != lastPct[0];
                        showMsg = showPct || now - lastMsgAt[0] >= 400L;
                        if (showPct) lastPct[0] = pct;
                        if (showMsg) lastMsgAt[0] = now;
                    }
                    if (showPct) ph.setProgress(frac);
                    if (showMsg) ph.setMessage(step);
                });
            } catch (Throwable t) {
                throw new RuntimeException(t.getMessage() == null ? t.toString() : t.getMessage(), t);
            }
        }, packId -> {
            ticker.stop();
            packImporting = false;
            refreshAll();
            ph.setProgress(1.0);
            ph.setMessage("导入完成");
            setStatus("整合包导入完成");
            // 停在 100% 一小会儿再关，别让玩家只看到闪一下
            javafx.animation.PauseTransition pause =
                    new javafx.animation.PauseTransition(Duration.millis(900));
            pause.setOnFinished(ev -> {
                if (packProgress == ph) packProgress = null;
                ph.close();
                // 提示用整合包名而不是目录 id：导入后玩家在主页列表里看到的就是这个名字
                InstanceMeta.Meta meta = InstanceMeta.read(config, packId);
                String shown = meta == null || meta.effectiveName() == null ? packId : meta.effectiveName();
                showToast("整合包导入完成（" + shown + "）。可在主页 / 下载中心查看已安装版本。");
            });
            pause.play();
        }, err -> {
            ticker.stop();
            packImporting = false;
            closePackProgress();
            setStatus("导入整合包失败");
            Ui.error("导入整合包失败", err);
        });
    }

    /** 标题栏外层容器：左侧让出收起态导航宽 64，标题栏背景从导航右缘开始，导航向左探出。 */
    private javafx.scene.Node wrapTopBar(javafx.scene.Node top) {
        javafx.scene.layout.AnchorPane wrap = new javafx.scene.layout.AnchorPane();
        wrap.getChildren().add(top);
        javafx.scene.layout.AnchorPane.setLeftAnchor(top, 64.0);
        javafx.scene.layout.AnchorPane.setRightAnchor(top, 0.0);
        javafx.scene.layout.AnchorPane.setTopAnchor(top, 0.0);
        javafx.scene.layout.AnchorPane.setBottomAnchor(top, 0.0);
        return wrap;
    }

    private javafx.scene.Node buildTopBar(Stage stage) {
        // framed=true：去系统边框、窗口内自绘标题栏；false：透明壁纸模式，功能栏即顶栏
        boolean framed = stage != null && !"transparent".equals(config.bgMode);

        // 右上角：内置音乐播放器。播放器实例必须全局只建一次：buildTopBar 在主题重建时会被
        // 反复调用，若这里每次都 new，旧 MusicBar 持有的 MediaPlayer 不会被释放，会在后台
        // 继续叠加播放，而界面上的新实例暂停不到旧播放器，表现为「好几首同时响、暂停没反应」。
        if (musicBar == null) {
            musicBar = new com.jwh.launcher.ui.MusicBar(true);
            musicBar.setMinWidth(0);
            musicBar.setPrefWidth(238);
            musicBar.setMaxWidth(238);
            // 打开启动器自动播放：配置了固定曲目则播它，否则随机一首；点「启动游戏」时会自动暂停（见 HomeView.launch）
            javafx.application.Platform.runLater(() -> musicBar.autoPlay(
                    config == null ? "" : config.musicTrack));
        }

        if (!framed) {
            // 透明壁纸模式：功能栏即顶栏（保留旧逻辑：头像 + 音乐 + 最小化 / 关闭）
            HBox top = new HBox(12);
            top.setPadding(new Insets(10, 16, 10, 16));
            top.setAlignment(Pos.CENTER_LEFT);
            top.setStyle("-fx-background-color:" + Ui.BG_LIGHT + ";");

            avatarView.setFitWidth(48);
            avatarView.setFitHeight(48);
            avatarView.setPreserveRatio(true);
            avatarView.setSmooth(false);
            javafx.scene.shape.Rectangle avatarClip = new javafx.scene.shape.Rectangle(48, 48);
            avatarClip.setArcWidth(6);
            avatarClip.setArcHeight(6);
            avatarView.setClip(avatarClip);
            setDefaultAvatar();
            idLabel.setStyle("-fx-font-size:17px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
            idLabel.setMinWidth(120);
            typeLabel.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");
            typeLabel.setMinWidth(120);
            VBox idBox = new VBox(1);
            idBox.setAlignment(Pos.CENTER_LEFT);
            idBox.getChildren().addAll(idLabel, typeLabel);
            HBox userBox = new HBox(10);
            userBox.setAlignment(Pos.CENTER_LEFT);
            userBox.getChildren().addAll(avatarView, idBox);
            userBox.setStyle("-fx-background-color:transparent; -fx-background-radius:8; -fx-padding:4 10; -fx-cursor:hand;");
            userBox.setOnMouseClicked(e -> {
                showLogin();
                refreshAccountButton();
            });
            top.getChildren().addAll(userBox);
            HBox spacer = new HBox();
            HBox.setHgrow(spacer, javafx.scene.layout.Priority.ALWAYS);
            top.getChildren().addAll(spacer, musicBar);
            top.setOnMousePressed(e -> {
                dragX = e.getScreenX() - stage.getX();
                dragY = e.getScreenY() - stage.getY();
            });
            top.setOnMouseDragged(e -> {
                stage.setX(e.getScreenX() - dragX);
                stage.setY(e.getScreenY() - dragY);
            });
            Button minBtn = frameShapeButton(minGlyph());
            minBtn.setOnAction(e -> stage.setIconified(true));
            Button closeBtn = frameCloseShapeButton();
            closeBtn.setOnAction(e -> stage.close());
            top.getChildren().addAll(minBtn, closeBtn);
            refreshAccountButton();
            return top;
        }

        // 自绘紫色标题栏：左 页名 + 后退/前进圆钮，中 当前版本名，右 音乐 + 最小化 / 关闭
        HBox titleBar = new HBox(10);
        titleBar.setPadding(new Insets(6, 10, 6, 12));
        titleBar.setAlignment(Pos.CENTER_LEFT);
        titleBar.getStyleClass().add("jwh-titlebar");

        navTitleLabel = new Label("主页");
        navTitleLabel.setStyle("-fx-text-fill:#ffffff; -fx-font-size:15px; -fx-font-weight:bold;");

        Button backRound = frameRoundButton("‹");
        backRound.setOnAction(e -> goBack());
        navBackBtn = backRound;
        Button fwdRound = frameRoundButton("›");
        fwdRound.setOnAction(e -> goForward());
        navFwdBtn = fwdRound;
        refreshNavArrows();

        centerTitleLabel = new Label("当前暂无游戏版本");
        centerTitleLabel.setStyle("-fx-text-fill:#ffffff; -fx-opacity:.85; -fx-font-size:13px;");
        centerDot = new Label("●");
        centerDot.setStyle("-fx-text-fill:#4ade80; -fx-font-size:10px;");
        centerDot.setVisible(false);
        centerDot.setManaged(false);
        HBox centerBox = new HBox(6, centerDot, centerTitleLabel);
        centerBox.setAlignment(Pos.CENTER);
        HBox.setHgrow(centerBox, javafx.scene.layout.Priority.ALWAYS);

        HBox right = new HBox(8);
        right.setAlignment(Pos.CENTER_RIGHT);
        Button minBtn = frameShapeButton(minGlyph());
        minBtn.setOnAction(e -> stage.setIconified(true));
        Button closeBtn = frameCloseShapeButton();
        closeBtn.setOnAction(e -> stage.close());
        right.getChildren().addAll(minBtn, closeBtn);

        titleBar.getChildren().addAll(navTitleLabel, backRound, fwdRound, centerBox, right);

        // 标题栏拖动窗口；最大化时不响应拖拽；双击切换最大化 / 还原
        titleBar.setOnMousePressed(e -> {
            if (!stage.isMaximized()) {
                dragX = e.getScreenX() - stage.getX();
                dragY = e.getScreenY() - stage.getY();
            }
        });
        titleBar.setOnMouseDragged(e -> {
            if (!stage.isMaximized()) {
                stage.setX(e.getScreenX() - dragX);
                stage.setY(e.getScreenY() - dragY);
            }
        });

        refreshAccountButton();
        return titleBar;
    }

    /** 标题栏圆形小按钮（后退 / 前进）：透明底、描边空心圆环、白色箭头。 */
    private Button frameRoundButton(String glyph) {
        Button b = new Button(glyph);
        b.setStyle("-fx-background-color:transparent; -fx-text-fill:#ffffff;"
                + " -fx-background-radius:13; -fx-border-radius:13;"
                + " -fx-border-color:rgba(255,255,255,0.55); -fx-border-width:1;"
                + " -fx-padding:2 8; -fx-font-size:15px; -fx-cursor:hand;");
        b.setOnMouseEntered(e -> b.setStyle("-fx-background-color:rgba(255,255,255,0.10);"
                + " -fx-text-fill:#ffffff; -fx-background-radius:13; -fx-border-radius:13;"
                + " -fx-border-color:#ffffff; -fx-border-width:1;"
                + " -fx-padding:2 8; -fx-font-size:15px; -fx-cursor:hand;"));
        b.setOnMouseExited(e -> b.setStyle("-fx-background-color:transparent;"
                + " -fx-text-fill:#ffffff; -fx-background-radius:13; -fx-border-radius:13;"
                + " -fx-border-color:rgba(255,255,255,0.55); -fx-border-width:1;"
                + " -fx-padding:2 8; -fx-font-size:15px; -fx-cursor:hand;"));
        return b;
    }

    /** 标题栏左侧当前页名。 */
    public void setNavTitle(String s) {
        if (navTitleLabel != null) navTitleLabel.setText(s == null ? "" : s);
    }

    /** 标题栏居中的当前版本名。 */
    public void setCenterTitle(String s) {
        if (centerTitleLabel != null) centerTitleLabel.setText(s == null ? "" : s);
    }

    /** 最小化符号：一条圆角横线。 */
    private javafx.scene.Node minGlyph() {
        javafx.scene.shape.Rectangle r = new javafx.scene.shape.Rectangle(13, 2);
        r.setFill(javafx.scene.paint.Color.web(Ui.TEXT));
        r.setArcWidth(2);
        r.setArcHeight(2);
        return r;
    }

    /** 最大化 / 还原符号：自绘方框（圆角、粗描边），尺寸固定不受字体留白影响。 */
    private javafx.scene.Node maxGlyph(boolean restored) {
        javafx.scene.paint.Paint p = javafx.scene.paint.Color.web(Ui.TEXT);
        if (!restored) {
            javafx.scene.shape.Rectangle r = new javafx.scene.shape.Rectangle(13, 13);
            r.setFill(javafx.scene.paint.Color.TRANSPARENT);
            r.setStroke(p);
            r.setStrokeWidth(1.8);
            r.setArcWidth(3);
            r.setArcHeight(3);
            return r;
        }
        javafx.scene.Group g = new javafx.scene.Group();
        javafx.scene.shape.Rectangle back = new javafx.scene.shape.Rectangle(7, 7);
        back.setFill(javafx.scene.paint.Color.TRANSPARENT);
        back.setStroke(p);
        back.setStrokeWidth(1.6);
        back.setArcWidth(2);
        back.setArcHeight(2);
        back.setX(0);
        back.setY(4);
        javafx.scene.shape.Rectangle front = new javafx.scene.shape.Rectangle(7, 7);
        front.setFill(javafx.scene.paint.Color.TRANSPARENT);
        front.setStroke(p);
        front.setStrokeWidth(1.6);
        front.setArcWidth(2);
        front.setArcHeight(2);
        front.setX(4);
        front.setY(0);
        g.getChildren().addAll(back, front);
        return g;
    }

    /** 关闭符号：两条圆角交叉线。 */
    private javafx.scene.Node closeGlyph(javafx.scene.paint.Paint c) {
        javafx.scene.Group g = new javafx.scene.Group();
        javafx.scene.shape.Line l1 = new javafx.scene.shape.Line(0, 0, 13, 13);
        javafx.scene.shape.Line l2 = new javafx.scene.shape.Line(13, 0, 0, 13);
        l1.setStroke(c);
        l2.setStroke(c);
        l1.setStrokeWidth(2);
        l2.setStrokeWidth(2);
        l1.setStrokeLineCap(javafx.scene.shape.StrokeLineCap.ROUND);
        l2.setStrokeLineCap(javafx.scene.shape.StrokeLineCap.ROUND);
        g.getChildren().addAll(l1, l2);
        return g;
    }

    /** 标题栏普通窗口按钮：透明无边框、固定图形、圆角 hover 浅底。 */
    private Button frameShapeButton(javafx.scene.Node graphic) {
        Button b = new Button();
        b.setGraphic(graphic);
        String base = "-fx-background-color:transparent; -fx-border-color:transparent; -fx-border-width:0;"
                + " -fx-background-radius:8; -fx-border-radius:8; -fx-padding:6 11; -fx-cursor:hand;";
        b.setStyle(base);
        b.setOnMouseEntered(e -> b.setStyle("-fx-background-color:rgba(255,255,255,0.10);"
                + " -fx-border-color:transparent; -fx-border-width:0;"
                + " -fx-background-radius:8; -fx-border-radius:8; -fx-padding:6 11; -fx-cursor:hand;"));
        b.setOnMouseExited(e -> b.setStyle(base));
        return b;
    }

    /** 标题栏关闭按钮：透明无边框，悬停变红底白叉。 */
    private Button frameCloseShapeButton() {
        Button b = new Button();
        b.setGraphic(closeGlyph(javafx.scene.paint.Color.web(Ui.TEXT_DIM)));
        String base = "-fx-background-color:transparent; -fx-border-color:transparent; -fx-border-width:0;"
                + " -fx-background-radius:8; -fx-border-radius:8; -fx-padding:6 11; -fx-cursor:hand;";
        b.setStyle(base);
        b.setOnMouseEntered(e -> {
            b.setGraphic(closeGlyph(javafx.scene.paint.Color.WHITE));
            b.setStyle("-fx-background-color:#e5484d; -fx-border-color:transparent; -fx-border-width:0;"
                    + " -fx-background-radius:8; -fx-border-radius:8; -fx-padding:6 11; -fx-cursor:hand;");
        });
        b.setOnMouseExited(e -> {
            b.setGraphic(closeGlyph(javafx.scene.paint.Color.web(Ui.TEXT_DIM)));
            b.setStyle(base);
        });
        return b;
    }

    /**
     * 切换内容区页面并播放入场动画（新页面从右侧滑入 + 淡入）。
     * 同一个页面重复设置时不再重放动画，避免返回时原地抖一下。
     */
    private void setContent(javafx.scene.Node node) {
        if (node == null) return;
        if (content.getChildren().size() == 1 && content.getChildren().get(0) == node) return;
        content.getChildren().setAll(node);
        Ui.pageIn(node);
        // 内容页变化后：仅主页透出动态夜景，其余页面回到不透明深色
        refreshPageBackground();
    }

    /** 切换到下载中心页。 */
    public void showDownload() {
        exitSub();
        hideFullPage();
        DownloadView v = ensureDownload();
        setContent(v.root());
        v.refresh();
        if (downloadNavBtn != null) setNavActive(downloadNavBtn);
        setStatus("下载中心");
        pushRoute("download", this::showDownload);
    }

    /** 切换到社区页（百科入口 / 地图 / 事实面板）。 */
    public void showCommunity() {
        exitSub();
        hideFullPage();
        CommunityView v = ensureCommunity();
        setContent(v.root());
        v.refresh();
        if (communityNavBtn != null) setNavActive(communityNavBtn);
        setStatus("社区");
        pushRoute("community", this::showCommunity);
    }

    private CommunityView ensureCommunity() {
        if (communityView == null) communityView = new CommunityView(this);
        return communityView;
    }

    /**
     * 切换到皮肤库页（左侧导航「皮肤库」，紧挨「下载中心」下面）。
     * 每次进入都重扫 skins/library，保证导入 / 删除后列表是最新的。
     */
    public void showSkins() {
        exitSub();
        hideFullPage();
        try {
            SkinsView v = ensureSkins();
            setContent(v.root());
            v.refresh();
            if (skinsNavBtn != null) setNavActive(skinsNavBtn);
            setStatus("皮肤库");
            pushRoute("skins", this::showSkins);
        } catch (Exception e) {
            // 页面构造/刷新失败时给出明确提示，不再表现为「点了没反应」
            Ui.error("皮肤库页面打开失败", e);
        }
    }

    /** 主页「联机大厅」：已有房主/房客会话则直接回房间内页；没有会话就进大厅列表页。 */
    public void showMultiplayer() {
        if (!com.jwh.launcher.net.RelayService.supported()) {
            com.jwh.launcher.ui.MultiplayerDialog.notSupported();
            return;
        }
        if (hasRoomSession()) {
            showMultiplayerRoom();
            return;
        }
        showMultiplayerLobby();
    }

    /**
     * 是否还处在一个联机房间里。
     *
     * <p>只看 {@code state} 前缀不够：联机过程中一旦出现 error / offline（内核退出、日志写失败、
     * 提示超时回退等），kind 就不再是 host-* / guest-*，用户点「联机大厅」会掉进大厅列表，
     * 看起来像是「房间丢了」，其实房间码还记着。所以这里再兜一层：只要还留着房间码，
     * 就回房间内页（内页会把错误原因和「断开联机」摆在眼前）。</p>
     */
    public boolean hasRoomSession() {
        com.jwh.launcher.net.RelayService.State s = com.jwh.launcher.net.RelayService.state();
        if (s != null && (s.isHost() || s.isGuest())) return true;
        if (s != null && s.room != null && !s.room.isEmpty()) return true;
        return com.jwh.launcher.ui.MultiplayerView.hasRememberedRoom();
    }

    /**
     * 切换到联机大厅（内置页面）：公开房 / 非公开密码房两列卡片、房号搜索、创建房间。
     * 取代原来的「创建房间 / 加入房间」两栏弹窗。
     */
    public void showMultiplayerLobby() {
        exitSub();
        hideFullPage();
        if (multiplayerLobbyView == null) {
            multiplayerLobbyView = new com.jwh.launcher.ui.MultiplayerLobbyView(this, homeView);
        }
        setContent(multiplayerLobbyView.root());
        multiplayerLobbyView.refresh();
        setStatus("联机大厅");
        pushRoute("lobby", this::showMultiplayerLobby);
    }

    /**
     * 房主/房客进入联机后：把房间内页切到主界面内置内容区，并兜底关闭起始两栏弹窗。
     */
    public void showMultiplayerRoom() {
        com.jwh.launcher.ui.MultiplayerDialog.closeCurrent();
        exitSub();
        hideFullPage();
        if (multiplayerRoomView == null) {
            multiplayerRoomView = new com.jwh.launcher.ui.MultiplayerRoomView(this, homeView);
        }
        setContent(multiplayerRoomView.root());
        multiplayerRoomView.refresh();
        setStatus("联机大厅");
        pushRoute("room", this::showMultiplayerRoom);
    }

    /**
     * 切换到全页面详情页（如下载中心的资源详情）：顶上不出现全局「< 返回」键，
     * 页面自己带右上角返回按钮，返回时由页面调用 showDownload()/其他主页方法。
     */
    public void showFullPage(String status, javafx.scene.Node page) {
        exitSub();
        // 页面内容带外边距铺满整窗（顶栏/左导航/状态栏全部被盖住）
        javafx.scene.layout.StackPane holder = new javafx.scene.layout.StackPane(page);
        holder.setPadding(new Insets(10));
        // 覆盖层自身也铺底色：避免 10px 边缘透出下层的导航/状态栏文字（残影）
        holder.setStyle("-fx-background-color:" + Ui.BG + ";");
        hidingPage = false;
        pageLayer.getChildren().setAll(holder);
        pageLayer.setVisible(true);
        Ui.pageIn(holder);
        // 全页详情覆盖中：隐藏底层动态夜景
        refreshPageBackground();
        setStatus(status);
    }

    /** 覆盖层是否正在播放收起动画（防止重复触发叠加）。 */
    private boolean hidingPage = false;

    /** 收起全页详情：覆盖页向右滑出 + 淡出，动画结束后再清空隐藏。 */
    private void hideFullPage() {
        if (pageLayer == null || !pageLayer.isVisible() || hidingPage) return;
        if (pageLayer.getChildren().isEmpty()) {
            pageLayer.setVisible(false);
            return;
        }
        hidingPage = true;
        javafx.scene.Node cur = pageLayer.getChildren().get(0);
        Ui.pageOut(cur, () -> {
            hidingPage = false;
            // 只清掉本次退场的那个页面：期间若换了新详情页，保留新的
            if (pageLayer.getChildren().size() == 1 && pageLayer.getChildren().get(0) == cur) {
                pageLayer.getChildren().clear();
                pageLayer.setVisible(false);
                // 覆盖层收起后按底层当前页面恢复夜景 / 深色
                refreshPageBackground();
            }
        });
    }

    /** 切换到设置页。 */
    public void showSettings() {
        showSettings(false);
    }

    /** 打开设置页并直接落在「日志」标签（原「更多」里的日志入口并入设置后使用）。 */
    public void showSettingsLog() {
        exitSub();
        hideFullPage();
        setContent(settingsNode());
        setNavActiveFor(settingsView);
        setStatus("设置 · 日志");
        javafx.application.Platform.runLater(() -> ensureSettings().openLogTab());
        pushRoute("settings-log", this::showSettingsLog);
    }

    /** 切换到设置页；atMemory=true 时自动滚动到「内存分配」区块（主页 Java/内存 按钮用）。 */
    public void showSettings(boolean atMemory) {
        exitSub();
        hideFullPage();
        setContent(settingsNode());
        setNavActiveFor(settingsView);
        setStatus("设置");
        // 进设置页时后台重扫一次 Java（玩家可能刚在启动器开着的时候装了新版本），节流防止频繁切页重复扫
        if (System.currentTimeMillis() - lastJavaScanMs > JAVA_RESCAN_MIN_MS) {
            Ui.async2(() -> refreshJavaRuntimes(), found -> { }, e -> { });
        }
        if (atMemory) {
            javafx.application.Platform.runLater(() -> {
                SettingsView sv = ensureSettings();
                sv.openEnvTab();
                javafx.scene.Node mem = sv.memoryRow();
                if (settingsScroll == null || mem == null) return;
                scrollToMemory(mem, 0);
            });
        }
        pushRoute("settings", () -> showSettings(atMemory));
    }

    /**
     * 滚动定位到内存区块。布局未就绪（bounds 为 0）时自动延时重试，
     * 直到坐标可用为止（最多约 1 秒），确保任何窗口尺寸/DPI 下都稳定。
     */
    private void scrollToMemory(javafx.scene.Node mem, int attempt) {
        double contentH = settingsScroll.getContent().getBoundsInLocal().getHeight();
        double viewH = settingsScroll.getViewportBounds().getHeight();
        double y = mem.getBoundsInParent().getMinY();
        if ((contentH <= 0 || viewH <= 0 || y <= 0) && attempt < 20) {
            javafx.animation.PauseTransition pt =
                    new javafx.animation.PauseTransition(javafx.util.Duration.millis(50));
            pt.setOnFinished(e -> scrollToMemory(mem, attempt + 1));
            pt.play();
            return;
        }
        double memH = mem.getBoundsInParent().getHeight();
        double max = Math.max(0, contentH - viewH);
        // 目标：内存区块显示在视口垂直中间（区块过高时退化为顶部对齐）
        double target = y - Math.max(0, (viewH - memH) / 2);
        double vv = max <= 0 ? 0 : Math.max(0, Math.min(1, target / max));
        settingsScroll.setVvalue(vv);
        flashHighlight(mem);
    }

    /** 定位到目标区块后：蓝色高亮闪烁 1.2 秒，让用户一眼看到滚动到了哪里。 */
    private void flashHighlight(javafx.scene.Node n) {
        final String orig = n.getStyle() == null ? "" : n.getStyle();
        n.setStyle(orig + " -fx-background-color: rgba(64,158,255,0.30); -fx-background-radius: 6;");
        javafx.animation.PauseTransition pt =
                new javafx.animation.PauseTransition(javafx.util.Duration.millis(1200));
        pt.setOnFinished(e -> n.setStyle(orig));
        pt.play();
    }

    /** 设置页滚动容器（定位到指定设置区块时用）。 */
    private javafx.scene.control.ScrollPane settingsScroll;

    /** 设置页内容（标签行固定顶部，三标签内容由 SettingsView 内部滚动容器承载）。 */
    private javafx.scene.Node settingsNode() {
        SettingsView sv = ensureSettings();
        javafx.scene.Node root = sv.root();
        settingsScroll = sv.contentScroll();
        if (settingsScroll != null) {
            settingsScroll.setFitToWidth(true);
            settingsScroll.setHbarPolicy(javafx.scene.control.ScrollPane.ScrollBarPolicy.NEVER);
            settingsScroll.setVbarPolicy(javafx.scene.control.ScrollPane.ScrollBarPolicy.AS_NEEDED);
            // 滚动容器必须与设置页同色（SettingsView.PAGE_BG = 导航栏同色）：
            // 原先铺 Ui.BG（半透明深黑）会叠出一块比导航更深的矩形，这里直接铺实色。
            settingsScroll.setStyle("-fx-background-color:" + SettingsView.PAGE_BG + "; -fx-background:"
                    + SettingsView.PAGE_BG + ";" + "-fx-border-color:null; -fx-padding:0;");
        }
        return root;
    }

    private Button settingsNavBtn;
    private Button moreNavBtn;
    private Button homeNavBtn;
    private Button downloadNavBtn;
    private Button communityNavBtn;

    /** 导航「皮肤库」按钮（位于「下载中心」下方）。 */
    private Button skinsNavBtn;

    /** 设置页导航按钮（主题重建后重新绑定）。 */
    public void setSettingsNavBtn(Button b) {
        settingsNavBtn = b;
    }

    // ---- 子页面机制：融入主窗口的次级页面，用左上角返回键（<）回上一页 ----
    private Button backBtn;
    private Runnable subBack = null;

    // ---- 页面历史：标题栏「‹ / ›」按浏览顺序前进后退，覆盖所有主页面与子页面 ----

    /** 一条历史记录：key 用于去重（同一页面重复进入不叠加），reopen 用于重现该页面。 */
    private static final class NavRoute {
        final String key;
        final Runnable reopen;

        NavRoute(String key, Runnable reopen) {
            this.key = key;
            this.reopen = reopen;
        }
    }

    private final java.util.ArrayDeque<NavRoute> navBackStack = new java.util.ArrayDeque<>();
    private final java.util.ArrayDeque<NavRoute> navFwdStack = new java.util.ArrayDeque<>();
    private NavRoute navCurrent;
    /** 历史回放期间置位：页面方法照常切换，但不再写入历史（否则后退会被立刻抵消）。 */
    private boolean navSuppress;
    private static final int NAV_HISTORY_MAX = 40;

    /**
     * 记录一次页面切换。所有 showXxx 页面方法入口都调它：
     * 当前页入后退栈、清空前进栈；同一 key 重复进入只刷新重现方式，不产生历史。
     */
    private void pushRoute(String key, Runnable reopen) {
        if (key == null) return;
        if (navSuppress) {
            if (navCurrent != null && navCurrent.key.equals(key)) navCurrent = new NavRoute(key, reopen);
            return;
        }
        if (navCurrent != null && navCurrent.key.equals(key)) {
            navCurrent = new NavRoute(key, reopen);
            refreshNavArrows();
            return;
        }
        if (navCurrent != null) {
            navBackStack.push(navCurrent);
            while (navBackStack.size() > NAV_HISTORY_MAX) navBackStack.removeLast();
        }
        navCurrent = new NavRoute(key, reopen);
        navFwdStack.clear();
        refreshNavArrows();
    }

    /** 首屏直接铺内容（没走 showHome）时种下当前页，保证第一次「‹」能退回主页。 */
    private void seedNav(String key) {
        navBackStack.clear();
        navFwdStack.clear();
        navCurrent = new NavRoute(key, "home".equals(key) ? this::showHome : () -> { });
        refreshNavArrows();
    }

    /** 后退 / 前进圆钮的可用态与视觉：没有历史时压暗且不可点。 */
    private void refreshNavArrows() {
        boolean canBack = !navBackStack.isEmpty();
        boolean canFwd = !navFwdStack.isEmpty();
        if (navBackBtn != null) {
            navBackBtn.setDisable(!canBack);
            navBackBtn.setOpacity(canBack ? 1.0 : 0.35);
        }
        if (navFwdBtn != null) {
            navFwdBtn.setDisable(!canFwd);
            navFwdBtn.setOpacity(canFwd ? 1.0 : 0.35);
        }
    }

    /** 历史回放：期间禁用历史写入，避免「后退」把刚退回的页面又压回栈里。 */
    private void activateRoute(NavRoute route) {
        navSuppress = true;
        try {
            route.reopen.run();
        } catch (Exception e) {
            Ui.error("页面切换失败", e);
        } finally {
            navSuppress = false;
        }
        refreshNavArrows();
    }

    /** 标题栏「‹」：优先走页面历史；没有历史时退回子页面机制（兼容旧入口）。 */
    public void goBack() {
        if (!navBackStack.isEmpty()) {
            NavRoute target = navBackStack.pop();
            if (navCurrent != null) navFwdStack.push(navCurrent);
            navCurrent = target;
            activateRoute(target);
            return;
        }
        if (subBack == null) return;
        Runnable r = subBack;
        subBack = null;
        if (backBtn != null) {
            backBtn.setVisible(false);
            backBtn.setManaged(false);
        }
        r.run();
    }

    /** 标题栏「›」：前进到被后退掉的页面。 */
    public void goForward() {
        if (navFwdStack.isEmpty()) return;
        NavRoute target = navFwdStack.pop();
        if (navCurrent != null) navBackStack.push(navCurrent);
        navCurrent = target;
        activateRoute(target);
    }

    /** 进入子页面：内容区切换为该页面，左上角显示「< 返回」。 */
    public void showSubPage(String status, javafx.scene.Node page, Runnable onBack) {
        subBack = onBack;
        hideFullPage();
        setContent(page);
        if (backBtn != null) {
            backBtn.setVisible(true);
            backBtn.setManaged(true);
        }
        setStatus(status);
        pushRoute("sub:" + status + "#" + System.identityHashCode(page),
                () -> showSubPage(status, page, onBack));
    }

    /** 切换到主页面时清除子页面状态（不执行返回回调）。 */
    private void exitSub() {
        subBack = null;
        if (backBtn != null) {
            backBtn.setVisible(false);
            backBtn.setManaged(false);
        }
    }

    /** 底部状态栏 toast：3 秒后自动恢复原文字（避免连续提示互相覆盖）。 */
    private long toastTs = 0;

    public void showToast(String msg) {
        final long ts = System.currentTimeMillis();
        toastTs = ts;
        final String prev = statusLabel.getText();
        statusLabel.setText(msg == null ? "" : msg);
        javafx.animation.Timeline tl = new javafx.animation.Timeline(
                new javafx.animation.KeyFrame(javafx.util.Duration.millis(3200), e -> {
                    if (toastTs == ts) statusLabel.setText(prev);
                }));
        tl.play();
    }

    private void setNavActiveFor(Object view) {
        if (view == settingsView && settingsNavBtn != null) {
            setNavActive(settingsNavBtn);
        }
    }

    /** 是否默认内置背景模式（非自选图片、非透明）。 */
    private boolean isDefaultMode() {
        String mode = config.bgMode == null ? "default" : config.bgMode;
        return !"image".equals(mode) && !"transparent".equals(mode);
    }

    /** 当前是否停留在主页：内容区就是主页节点，且无全页详情覆盖。 */
    private boolean isOnHome() {
        if (homeView == null) return false;
        if (pageLayer != null && pageLayer.isVisible()) return false;
        return content.getChildren().size() == 1 && content.getChildren().get(0) == homeView.root();
    }

    /** 当前是否停留在「更多」整页：该页沿用主页的动态夜景，内容区不铺深灰底。 */
    private boolean isOnMore() {
        if (moreRoot == null) return false;
        if (pageLayer != null && pageLayer.isVisible()) return false;
        return content.getChildren().size() == 1 && content.getChildren().get(0) == moreRoot;
    }

    /** 当前是否停留在「团队鸣谢」子页：该页同样沿用主页的动态夜景，内容区不铺深灰底。 */
    /**
     * 根背景样式：default 模式下主页透明透出动态夜景，其余页面铺不透明深色；
     * image / transparent 维持原全局行为。
     */
    private String rootBgStyle() {
        String mode = config.bgMode == null ? "default" : config.bgMode;
        if ("image".equals(mode)) {
            String path = config.bgImagePath;
            if (path != null && !path.isBlank() && Files.isRegularFile(Path.of(path))) {
                String uri = Path.of(path).toUri().toString();
                return "-fx-background-color:" + Ui.BG + ";"
                        + " -fx-background-image: url('" + uri + "');"
                        + " -fx-background-size: cover;"
                        + " -fx-background-position: center;";
            }
            // 图片失效时回退深灰
            return "-fx-background-color:#26282d;";
        }
        if ("transparent".equals(mode)) {
            // 真透明：露出桌面壁纸（无边框窗口见 start()）
            return "-fx-background-color: transparent;";
        }
        // default：root 不铺整块深色，顶部标题栏行与左侧导航列保持透明（透出底层/桌面）；
        // 内容区底色由 applyContentBackground() 按主页/非主页分别铺。
        return "-fx-background-color: transparent;";
    }

    /**
     * 是否正在启动 / 运行游戏。
     * 游戏加载 mod 的阶段本机 CPU 已经吃满（几百个 jar 解压 + 类加载），
     * 这时再让 78 个带高斯模糊的粒子以 16ms 一帧刷下去，只会互相抢 CPU —— 启动更慢、更卡。
     * 因此启动开始就暂停背景粒子，退出或失败后恢复。
     */
    private volatile boolean gameRunning = false;

    /** 启动 / 退出游戏时切换背景粒子（FX 线程调用）。 */
    public void setGameRunning(boolean running) {
        this.gameRunning = running;
        syncAnimatedBackground();
        // 主页那个 3D 皮肤小人是常驻 60fps 渲染，游戏加载 mod 时也该停下来
        if (homeView != null) homeView.setAmbientPaused(running);
    }

    /**
     * 按「模式 + 是否主页」挂载 / 移除最底层动态背景并启停粒子动画。
     * 只有默认模式且停留在主页才挂动画层；其余情况移除并停止时间线，避免空跑。
     */
    private void syncAnimatedBackground() {
        if (shell == null) return;
        boolean want = isDefaultMode() && (isOnHome() || isOnMore()) && !gameRunning;
        if (want) {
            if (animatedBg == null) {
                animatedBg = new AnimatedBackground();
            }
            if (!shell.getChildren().contains(animatedBg.node())) {
                shell.getChildren().add(0, animatedBg.node());
            }
            // 裁剪动画层：顶部标题栏整行 + 左侧导航整列都不铺夜景，
            // 使导航左上圆角缺口透到底层/桌面，与左下角一致（缺口后不再压夜景紫）。
            javafx.scene.layout.Region bgNode = (javafx.scene.layout.Region) animatedBg.node();
            javafx.scene.shape.Rectangle rightClip = new javafx.scene.shape.Rectangle();
            rightClip.xProperty().bind(navWidth);
            rightClip.yProperty().set(TITLE_BAR_HEIGHT);
            rightClip.widthProperty().bind(bgNode.widthProperty().subtract(navWidth));
            rightClip.heightProperty().bind(bgNode.heightProperty().subtract(TITLE_BAR_HEIGHT));
            javafx.scene.Group bgClipGroup = new javafx.scene.Group(rightClip);
            bgNode.setClip(bgClipGroup);
            animatedBg.start();
        } else if (animatedBg != null) {
            animatedBg.stop();
            shell.getChildren().remove(animatedBg.node());
        }
    }

    /** 切页后统一刷新：root 底色 + 内容区底色 + 外壳底色 + 动画层显隐。 */
    private void refreshPageBackground() {
        if (root != null) root.setStyle(rootBgStyle());
        applyContentBackground();
        applyShellStyle();
        syncAnimatedBackground();
        syncMoreTopBar();
    }

    /**
     * 「更多」页顶栏与其他页保持一致：左侧照常显示页名与返回/前进圆钮，
     * 居中标题也沿用「版本 · 加载器」格式（不再改成「◆ 当前版本：&lt;实例 id&gt;」）。
     */
    private void syncMoreTopBar() {
        if (navTitleLabel != null) {
            navTitleLabel.setVisible(true);
            navTitleLabel.setManaged(true);
        }
        if (centerDot != null) {
            centerDot.setVisible(false);
            centerDot.setManaged(false);
        }
        if (centerTitleLabel != null && topBarInMore && savedCenterTitle != null) {
            centerTitleLabel.setText(savedCenterTitle);
        }
        topBarInMore = false;
    }

    /**
     * 内容区底衬配色：抓当前页面根节点的内联底色。
     *
     * <p>各页底色由页面自己写在 style 上（下载页 #261c30、其余深灰），首页/更多是透明的。
     * 这里只取「纯色」，渐变/图片一律回退内容区底色，避免底衬把渐变画错。</p>
     */
    private void syncContentBackdrop() {
        String color = "#26282d";
        try {
            if (!content.getChildren().isEmpty()) {
                javafx.scene.Node page = content.getChildren().get(0);
                String st = page.getStyle();
                if (st != null && !st.isBlank()) {
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("-fx-background-color:\\s*([^;]+);").matcher(st);
                    if (m.find()) {
                        String c = m.group(1).trim();
                        if (!c.contains("url(") && !c.contains("gradient")) color = c;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        contentBackdrop.setStyle("-fx-background-color:" + color + "; -fx-background-insets: 0 0 0 64;");
    }

    private boolean topBarInMore;
    private String savedCenterTitle;

    /**
     * 内容区底色：default 模式非主页/非「更多」铺不透明深灰盖住动画层；主页、更多页及其余背景模式保持透明透出底层。
     * 背景 insets 固定左缩 64，使深色底不铺进左侧导航列，避免导航圆角弧线外漏出灰边；
     * 内容区实际的左避让由 applyContentInset() 负责，随导航展开宽度动态跟随。
     */
    private void applyContentBackground() {
        if (content == null) return;
        String bg = (isDefaultMode() && !isOnHome() && !isOnMore() && !isOnAuthLogin()) ? "#26282d" : "transparent";
        String style = "-fx-background-color:" + bg + "; -fx-background-insets: 0 0 0 64;";
        content.setStyle(style);
        // 底衬取当前页面自己的底色（每页底色不一样：下载页 #261c30、通用深灰 #26282d…），
        // 这样导航展开把整页右推时，右缘露出的那块与页面同色，不会再闪一条缝
        syncContentBackdrop();
        applyContentInset();
        if (!navInsetHooked) {
            navInsetHooked = true;
            navWidth.addListener((o, a, b) -> applyContentInset());
        }
    }

    /**
     * 左侧避让：导航收起时留 64px；悬停展开到 190px 时内容区同步右推同样宽度，
     * 展开的导航浮层不再压住内容区左列（实测卡片标题被挡只剩半截）。
     */
    private void applyContentInset() {
        if (content == null) return;
        if (NAV_OVERLAY) {
            // 覆盖抽屉：内容区避让恒定 64，导航展开浮在页面上，不挤压页面布局
            applyContentInsetTo(64.0);
            return;
        }
        if (NAV_GUTTER) {
            applyContentInsetTo(190.0);
            return;
        }
        if (navAnimating) return;
        applyContentInsetTo(Math.max(64.0, navWidth.get()));
    }

    /** 把内容区左侧避让一次性设成 left（只在动画起止各调一次，避免逐帧整页重排）。 */
    private void applyContentInsetTo(double left) {
        if (content == null) return;
        javafx.geometry.Insets pad = content.getPadding();
        if (pad != null && Math.abs(pad.getLeft() - left) < 0.5) return;
        content.setPadding(new Insets(0, 0, 0, left));
    }

    /** 外壳底色：窗口与 Scene 均为透明；顶部标题栏高度内左侧不铺背景，透出底层/桌面。 */
    private void applyShellStyle() {
        if (shell == null) return;
        shell.setStyle("-fx-background-color:transparent; -fx-background-radius:12;");
    }

    /**
     * 自定义外观保存后调用：刷新主题色 + 重建整窗（顶栏/导航/内容区），
     * 使「自定义背景 / 文字颜色」立即生效。
     */
    public void applyThemeAndRebuild() {
        Ui.applyTheme(config);
        if (root == null) return;
        root.setStyle(rootBgStyle());
        syncAnimatedBackground();
        root.setTop(wrapTopBar(buildTopBar(stage)));
        // 主题重建：导航重建进悬浮层，顶部跟随新标题栏高度
        VBox navRebuilt = buildNav();
        navLayer.getChildren().setAll(navRebuilt);
        javafx.scene.layout.AnchorPane.setLeftAnchor(navRebuilt, 0.0);
        javafx.scene.layout.AnchorPane.setBottomAnchor(navRebuilt, 0.0);
        javafx.scene.layout.AnchorPane.setTopAnchor(navRebuilt, TITLE_BAR_HEIGHT);
        homeView = new HomeView(this);
        // 主题重建：非首屏页面同样保持懒建，避免「应用外观」时又把六个页面全建一遍
        downloadView = null;
        communityView = null;
        skinsView = null;
        settingsView = null;
        moreView = null;
        moreRoot = null;
        logView = null;
        aboutView = null;
        loginView = null;
        hideFullPage();
        setContent(homeView.root());
        seedNav("home");
        setStatus("外观已应用");
    }

    /** 刷新左上角头像与 ID/登录类型显示。 */
    public void refreshAccountButton() {
        LauncherConfig.Account acc = null;
        try {
            acc = auth.currentAccount(false);
        } catch (Exception ignored) {
        }
        if (acc == null) {
            idLabel.setText("未登录");
            typeLabel.setText("点击登录");
            setDefaultAvatar();
            return;
        }
        idLabel.setText(acc.displayName);
        typeLabel.setText(switch (acc.type) {
            case MICROSOFT -> "正版登录";
            case LITTLESKIN -> "LittleSkin 登录";
            default -> "离线登录";
        });
        loadAvatar(acc);
    }

    /** 顶栏品牌默认头像（icon_48 龙首），懒加载缓存。 */
    private Image brandAvatar;

    private Image brandAvatar() {
        if (brandAvatar == null) {
            try {
                brandAvatar = new Image(getClass().getResourceAsStream("/icon_48.png"));
            } catch (Exception ignored) {
                brandAvatar = null;
            }
        }
        return brandAvatar;
    }

    /** 顶栏默认头像（直接用 48×48 品牌图标，1:1 不缩放，避免重采样变糊）。 */
    private void setDefaultAvatar() {
        applyDefaultImage(avatarView, brandAvatar(), 48);
    }

    /** 把指定默认头像图写入目标 ImageView（顶栏品牌龙首 / 主页 Steve 头各自传入）。 */
    private void applyDefaultImage(ImageView target, javafx.scene.image.Image img, int size) {
        if (img == null || img.isError()) return;
        target.setImage(img);
        target.setViewport(null);
        target.setFitWidth(size);
        target.setFitHeight(size);
        target.setPreserveRatio(true);
        target.setSmooth(false);
    }

    /**
     * 把图里的 8×8 逻辑脸放大成 out×out 的硬边图。
     * ox/oy 是逻辑脸在原图里的起点，step 是「一个逻辑像素在原图里占几个物理像素」：
     * 整张 64×64 皮肤 → ox=8,oy=8,step=1；crafatar 已裁好的 64×64 头像 → ox=0,oy=0,step=8。
     * JavaFX 的 ImageView 在放大小图时会做插值，8×8 的脸放大 6 倍后就成了糊块，所以这里自己逐像素铺。
     */
    private static javafx.scene.image.Image pixelHead(javafx.scene.image.Image img,
                                                     int ox, int oy, int step, int out) {
        return pixelHead(img, ox, oy, -1, -1, step, out, false);
    }

    /**
     * 逐像素铺 8×8 逻辑脸。
     *
     * <p>{@code hx/hy >= 0} 且 {@code hat=true} 时，把「头部外层」（标准皮肤布局 40,8 起的 8×8）
     * 按 alpha 叠到底层脸上——很多皮肤整张脸（头发/兜帽/面罩/护目镜）都画在外层，
     * 只取底层会得到一张完全不同的脸，玩家看起来就是「换肤后头像模型不对」。</p>
     */
    private static javafx.scene.image.Image pixelHead(javafx.scene.image.Image img,
                                                     int ox, int oy, int hx, int hy,
                                                     int step, int out, boolean hat) {
        if (img == null || img.isError()) return null;
        javafx.scene.image.PixelReader pr = img.getPixelReader();
        if (pr == null) return null;
        if (img.getWidth() < ox + 8 * step || img.getHeight() < oy + 8 * step) return null;
        boolean useHat = hat && hx >= 0 && hy >= 0
                && img.getWidth() >= hx + 8 * step && img.getHeight() >= hy + 8 * step;
        int cell = out / 8;
        if (cell < 1) return null;
        javafx.scene.image.WritableImage wi = new javafx.scene.image.WritableImage(out, out);
        javafx.scene.image.PixelWriter pw = wi.getPixelWriter();
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                javafx.scene.paint.Color c = pr.getColor(ox + x * step, oy + y * step);
                if (useHat) {
                    javafx.scene.paint.Color ov = pr.getColor(hx + x * step, hy + y * step);
                    if (ov.getOpacity() > 0.004) c = over(ov, c);
                }
                for (int dy = 0; dy < cell; dy++) {
                    for (int dx = 0; dx < cell; dx++) {
                        pw.setColor(x * cell + dx, y * cell + dy, c);
                    }
                }
            }
        }
        return wi;
    }

    /** 标准 alpha 合成：src 叠在 dst 之上。 */
    private static javafx.scene.paint.Color over(javafx.scene.paint.Color src,
                                                 javafx.scene.paint.Color dst) {
        double sa = src.getOpacity();
        double da = dst.getOpacity();
        double oa = sa + da * (1 - sa);
        if (oa <= 0.0001) return javafx.scene.paint.Color.TRANSPARENT;
        double r = (src.getRed() * sa + dst.getRed() * da * (1 - sa)) / oa;
        double g = (src.getGreen() * sa + dst.getGreen() * da * (1 - sa)) / oa;
        double b = (src.getBlue() * sa + dst.getBlue() * da * (1 - sa)) / oa;
        return new javafx.scene.paint.Color(r, g, b, oa);
    }

    /** 把整张皮肤（64×64 / 32×64）的脸部铺到顶栏：像素级放大成 48×48 图，1:1 显示。 */
    private void applyHead(javafx.scene.image.Image skin) {
        applyHead(skin, avatarView, 48);
    }

    /**
     * 从皮肤图里裁出脸部：自动识别「一个逻辑像素占几个物理像素」。
     *
     * <p>64×64 的原版皮肤 1:1，第 8 行第 8 列就是脸；128×128 / 256×256 的高清皮肤只是把同一套
     * 64×64 布局等比放大，仍按 1:1 裁出来的只是左上角一块半张脸，放大后看着就像「人物模型不对」。
     * 这里按宽度 /64 算出步长再裁，高清皮肤也能正确定位。</p>
     */
    private static javafx.scene.image.Image headFromSkin(javafx.scene.image.Image skin, int out) {
        return headFromSkin(skin, out, true);
    }

    /**
     * 从皮肤图裁脸；{@code hat=false} 只看底层（诊断对照用）。
     * 高清皮肤按 64 网格等比换算，外层头部（40,8）跟着同一倍率走。
     */
    private static javafx.scene.image.Image headFromSkin(javafx.scene.image.Image skin, int out, boolean hat) {
        if (skin == null || skin.isError()) return null;
        int w = (int) Math.round(skin.getWidth());
        int step = 1;
        if (w >= 128 && w % 64 == 0) step = w / 64;
        return pixelHead(skin, 8 * step, 8 * step, 40 * step, 8 * step, step, out, hat);
    }

    /**
     * 把一段皮肤 PNG 字节裁成 size×size 的脸图（房间名单里显示别人头像用）。
     * 必须在 FX 线程调用；图片无效时返回 null，由调用方回落到默认头。
     */
    public static javafx.scene.image.Image headImage(byte[] png, int size) {
        return headImage(png, size, true);
    }

    /** 同上；{@code hat=false} 只看底层脸（诊断对照用）。 */
    public static javafx.scene.image.Image headImage(byte[] png, int size, boolean hat) {
        if (png == null || png.length < 8) return null;
        try {
            javafx.scene.image.Image skin = new javafx.scene.image.Image(
                    new java.io.ByteArrayInputStream(png));
            if (skin.isError()) return null;
            return headFromSkin(skin, size, hat);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 当前账号此刻真正生效的皮肤文件：皮肤库里点过「使用这个皮肤」写的就是 skins/&lt;uuid&gt;.png，
     * 皮肤站账号在本地没有 uuid 命名时退到 skins/library/皮肤站-&lt;名字&gt;.png。
     *
     * <p>房间内换肤头像按这张图上传，保证「别人看到的」和「自己看到的」是同一张。</p>
     */
    public Path currentSkinPath(LauncherConfig.Account acc) {
        if (acc == null || acc.uuid == null || acc.uuid.isBlank()) return null;
        String uuidNoDash = acc.uuid.replace("-", "");
        Path dir = Path.of(config.minecraftDir).resolve("skins");
        try {
            if (acc.type == LauncherConfig.Account.Type.LITTLESKIN) {
                Path p = dir.resolve(uuidNoDash + ".png");
                if (Files.isRegularFile(p)) return p;
                Path lib = dir.resolve("library").resolve("皮肤站-" + acc.displayName + ".png");
                return Files.isRegularFile(lib) ? lib : null;
            }
            Path p = dir.resolve(uuidNoDash + ".png");
            return Files.isRegularFile(p) ? p : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 把整张皮肤的脸部铺到指定 ImageView，按 size 边长像素级放大，1:1 显示。 */
    private void applyHead(javafx.scene.image.Image skin, ImageView target, int size) {
        javafx.scene.image.Image head = headFromSkin(skin, size);
        if (head == null) throw new IllegalStateException("skin too small");
        target.setImage(head);
        target.setViewport(null);
        target.setFitWidth(size);
        target.setFitHeight(size);
        target.setPreserveRatio(true);
        target.setSmooth(false);
    }

    /**
     * 从磁盘皮肤文件按字节解码。
     *
     * <p>换肤是覆盖写同一个 {@code skins/<uuid>.png}，若按 {@code file:} URL 构造 Image，
     * 某些环境下会命中按 URL 的图片缓存，换完头像还是旧的那张；按字节解码保证每次都是当前文件。</p>
     */
    private static javafx.scene.image.Image readSkinImage(Path p) {
        try {
            if (p == null || !Files.isRegularFile(p)) return null;
            byte[] bytes = Files.readAllBytes(p);
            if (bytes.length < 8) return null;
            javafx.scene.image.Image img = new javafx.scene.image.Image(
                    new java.io.ByteArrayInputStream(bytes));
            return img.isError() ? null : img;
        } catch (Exception e) {
            return null;
        }
    }

    /** 加载顶栏玩家头像：离线优先本地皮肤头部；正版走官方 sessionserver 拿当前皮肤裁剪脸部。 */
    private void loadAvatar(LauncherConfig.Account acc) {        renderAvatar(acc, avatarView, 48, brandAvatar());
    }

    /**
     * 把账号头像渲染到指定 ImageView（顶栏与主页账号卡共用同一套本地皮肤裁脸 / 正版联网链路）。
     *
     * @param target  头像控件
     * @param size    裁脸后输出边长（正方形）
     * @param fallback 本地无皮肤 / 无账号时回填的默认头像（顶栏品牌龙首、主页 Steve 头各自传入）
     */
    public void renderAvatar(LauncherConfig.Account acc, ImageView target, int size,
                             javafx.scene.image.Image fallback) {
        if (target == null) return;
        if (acc == null || acc.uuid == null || acc.uuid.isBlank()) {
            applyDefaultImage(target, fallback, size);
            return;
        }
        String uuidNoDash = acc.uuid.replace("-", "");
        // LittleSkin 的 UUID 在 Mojang / Crafatar 那边不存在，联网只会白等到超时（还会卡住 FX 线程），
        // 直接用本地已同步的皮肤裁脸；本地没有就用默认头像。
        if (acc.type == LauncherConfig.Account.Type.LITTLESKIN) {
            for (Path cand : new Path[]{
                    Path.of(config.minecraftDir).resolve("skins").resolve(uuidNoDash + ".png"),
                    Path.of(config.minecraftDir).resolve("skins").resolve("library")
                            .resolve("皮肤站-" + acc.displayName + ".png")}) {
                try {
                    if (Files.isRegularFile(cand)) {
                        javafx.scene.image.Image img = readSkinImage(cand);
                        if (img != null) {
                            applyHead(img, target, size);
                            return;
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            applyDefaultImage(target, fallback, size);
            return;
        }
        // 皮肤库里点过「使用这个皮肤」→ skins/<uuid>.png 就是当前生效皮肤：
        // 离线 / 正版都先按它裁脸，换完皮肤头像立刻跟着变，
        // 正版不能再死等 Mojang 线上那套旧皮肤（那是官方账号皮肤，换不了）。
        if (acc.type == LauncherConfig.Account.Type.OFFLINE
                || acc.type == LauncherConfig.Account.Type.MICROSOFT) {
            try {
                Path local = Path.of(config.minecraftDir).resolve("skins").resolve(uuidNoDash + ".png");
                if (Files.isRegularFile(local)) {
                    javafx.scene.image.Image img = readSkinImage(local);
                    if (img != null) {
                        applyHead(img, target, size);
                        return;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (acc.type == LauncherConfig.Account.Type.OFFLINE) {
            // 离线 UUID 在 Mojang / Crafatar 线上不存在，联网只会超时或 500；本地无皮肤就用默认头，不发起联网回退。
            applyDefaultImage(target, fallback, size);
            return;
        }
        loadMicrosoftAvatar(uuidNoDash, target, size);
    }

    /** 头像刷新代际：按目标控件隔离，防止旧线程的慢请求覆盖新头像；顶栏与主页卡片互不顶掉。 */
    private final java.util.Map<ImageView, Long> avatarGenByTarget = new java.util.HashMap<>();

    private synchronized long bumpAvatarGen(ImageView target) {
        long g = avatarGenByTarget.getOrDefault(target, 0L) + 1;
        avatarGenByTarget.put(target, g);
        return g;
    }

    private boolean avatarGenAlive(ImageView target, long gen) {
        return avatarGenByTarget.getOrDefault(target, 0L) == gen;
    }

    /** 正版头像：官方 sessionserver.mojang.com 实时拉取该账号当前皮肤并裁剪 8x8 脸部；失败回退 Crafatar 镜像。 */
    private void loadMicrosoftAvatar(String uuidNoDash, ImageView target, int size) {
        final long gen = bumpAvatarGen(target);
        new Thread(() -> {
            try {
                String profile = com.jwh.launcher.util.Http.getText(
                        "https://sessionserver.mojang.com/session/minecraft/profile/" + uuidNoDash);
                org.json.JSONObject p = new org.json.JSONObject(profile);
                String value = "";
                if (p.has("properties") && !p.isNull("properties")) {
                    org.json.JSONArray props = p.optJSONArray("properties");
                    for (int i = 0; i < props.length(); i++) {
                        if ("textures".equals(props.getJSONObject(i).optString("name"))) {
                            value = props.getJSONObject(i).optString("value", "");
                            break;
                        }
                    }
                }
                String skinUrl = "";
                if (!value.isBlank()) {
                    org.json.JSONObject textures = new org.json.JSONObject(
                            new String(java.util.Base64.getDecoder().decode(value), java.nio.charset.StandardCharsets.UTF_8));
                    if (textures.optJSONObject("textures") != null
                            && textures.optJSONObject("textures").optJSONObject("SKIN") != null) {
                        skinUrl = textures.optJSONObject("textures").optJSONObject("SKIN").optString("url", "");
                    }
                }
                if (skinUrl.isBlank()) throw new IllegalStateException("no skin url");
                byte[] skinBytes = com.jwh.launcher.util.Http.getBytes(skinUrl);
                if (skinBytes == null || skinBytes.length == 0) throw new IllegalStateException("skin empty");
                avatarLog("官方链路 OK，皮肤 " + skinBytes.length + "B，转 FX 线程解码");
                final byte[] bytes = skinBytes;
                javafx.application.Platform.runLater(() -> {
                    if (!avatarGenAlive(target, gen)) return; // 已被更新的刷新覆盖，丢弃旧结果
                    try {
                        // 关键：JavaFX 的 Image(InputStream) 必须在 FX 线程构造，否则可能静默不显示
                        javafx.scene.image.Image skin = new javafx.scene.image.Image(
                                new java.io.ByteArrayInputStream(bytes));
                        if (skin.isError()) throw new IllegalStateException("skin decode failed");
                        applyHead(skin, target, size);
                        avatarLog("头像已显示 " + skin.getWidth() + "x" + skin.getHeight());
                    } catch (Exception ex) {
                        avatarLog("FX 解码失败: " + ex);
                        fallbackAvatar(uuidNoDash, gen, target, size);
                    }
                });
            } catch (Exception e) {
                avatarLog("官方链路失败: " + e);
                fallbackAvatar(uuidNoDash, gen, target, size);
            }
        }, "JWH-Microsoft-Avatar").start();
    }

    /** 官方通道失败后的回退：Crafatar 镜像 → 全部失败保持当前头像。
     *  <p>注意：{@code new Image(httpsUrl)} 会同步发起 HTTP 请求，绝不能放在 FX 线程里，
     *  否则网络一慢整个界面就卡成「未响应」。这里改成后台线程取字节，再回 FX 解码。 */
    private void fallbackAvatar(String uuidNoDash, long gen, ImageView target, int size) {
        new Thread(() -> {
            try {
                byte[] bytes = com.jwh.launcher.util.Http.getBytes(
                        "https://crafatar.com/avatars/" + uuidNoDash + "?size=64&overlay=true");
                if (bytes == null || bytes.length == 0) throw new IllegalStateException("crafatar empty");
                javafx.application.Platform.runLater(() -> {
                    if (!avatarGenAlive(target, gen)) return;
                    try {
                        javafx.scene.image.Image img = new javafx.scene.image.Image(
                                new java.io.ByteArrayInputStream(bytes));
                        if (img.isError()) throw new IllegalStateException("crafatar decode failed");
                        // crafatar 的 size=64 已经是「裁好的头」，整张就是脸：按 8×8 逻辑网格取样，不再偏移 (8,8)
                        javafx.scene.image.Image head = pixelHead(img, 0, 0, 8, size);
                        if (head == null) throw new IllegalStateException("crafatar size bad");
                        target.setImage(head);
                        target.setViewport(null);
                        target.setFitWidth(size);
                        target.setFitHeight(size);
                        target.setPreserveRatio(true);
                        target.setSmooth(false);
                    } catch (Exception ex) {
                        avatarLog("回退头像失败: " + ex);
                    }
                });
            } catch (Exception ex) {
                avatarLog("回退头像失败: " + ex);
            }
        }, "JWH-Crafatar-Avatar").start();
    }

    /** 头像诊断日志（启动器所在目录 jwh-avatar.log），方便排查加载链路。 */
    private void avatarLog(String msg) {
        try {
            java.nio.file.Path p = java.nio.file.Path.of(System.getProperty("user.dir"), "jwh-avatar.log");
            java.nio.file.Files.writeString(p,
                    java.time.LocalTime.now() + " " + msg + System.lineSeparator(),
                    java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }

    /** 导航按钮列表，用于高亮当前页。 */
    private final List<Button> navButtons = new java.util.ArrayList<>();
    /** 导航各项文字标签：收起态隐藏、展开态显示。 */
    private final List<Label> navItemLabels = new java.util.ArrayList<>();
    /** 导航栏宽度：收起 64，悬停展开 190。 */
    private final DoubleProperty navWidth = new SimpleDoubleProperty(64);
    /** 内容区左避让是否已接上 navWidth 监听（重建时避免重复挂监听）。 */
    private boolean navInsetHooked;
    /** 标题栏左侧当前页名。 */
    private Label navTitleLabel;
    /** 标题栏左侧后退 / 前进圆钮。 */
    private Button navBackBtn;
    private Button navFwdBtn;
    /** 标题栏居中的当前版本名。 */
    private Label centerTitleLabel;
    private Label centerDot;

    private VBox buildNav() {
        navButtons.clear(); // 主题重建时避免重复累积
        navItemLabels.clear();
        VBox nav = new VBox(0);
        nav.setPadding(new Insets(12, 10, 12, 10));
        nav.getStyleClass().add("jwh-nav");
        nav.prefWidthProperty().bind(navWidth);
        nav.minWidthProperty().bind(navWidth);
        nav.maxWidthProperty().bind(navWidth);

        Button home = navItem("主页", "/icons/nav_home.png", this::showHome);
        homeNavBtn = home;

        Button community = navItem("社区", "/icons/nav_log.png", this::showCommunity);
        communityNavBtn = community;

        Button download = navItem("下载", "/icons/nav_download.png", this::showDownload);
        downloadNavBtn = download;

        Button skins = navItem("皮肤", "/icons/nav_skin.png", this::showSkins);
        skinsNavBtn = skins;

        Button settings = navItem("设置", "/icons/nav_settings.png", this::showSettings);
        setSettingsNavBtn(settings);

        Button more = navItem("更多", "/icons/nav_about.png", this::showMore);
        moreNavBtn = more;

        nav.getChildren().addAll(home, community, download, skins, settings, more);
        setNavActive(home);

        // 悬停展开 / 离开收起
        nav.setOnMouseEntered(e -> setNavExpanded(true));
        nav.setOnMouseExited(e -> setNavExpanded(false));
        return nav;
    }

    /** 切回主页（导航「主页」按钮与子页面返回共用）。 */
    public void showHome() {
        exitSub();
        hideFullPage();
        setContent(homeView.root());
        homeView.refresh();
        if (homeNavBtn != null) setNavActive(homeNavBtn);
        setStatus("主页");
        pushRoute("home", this::showHome);
    }

    private void setNavActive(Button active) {
        for (Button b : navButtons) {
            b.getStyleClass().removeAll("active");
            if (b == active) b.getStyleClass().add("active");
        }
    }

    /** 构造一个导航项：图标 + 文字标签（收起态隐藏标签，悬停展开后显示）。 */
    private Button navItem(String text, String iconRes, Runnable action) {
        Label label = new Label(text);
        label.setStyle("-fx-text-fill:inherit;");
        label.setVisible(false);
        label.setManaged(false);
        ImageView iv = null;
        if (iconRes != null) {
            try (InputStream is = getClass().getResourceAsStream(iconRes)) {
                if (is != null) {
                    iv = new ImageView(new Image(is));
                    iv.setFitWidth(34);
                    iv.setFitHeight(34);
                    iv.setPreserveRatio(true);
                    iv.setSmooth(true);
                }
            } catch (Exception ignored) {
            }
        }
        HBox box = new HBox(12, iv, label);
        box.setAlignment(Pos.CENTER);
        Button b = new Button();
        b.setGraphic(box);
        b.setMaxWidth(Double.MAX_VALUE);
        b.setMaxHeight(Double.MAX_VALUE);
        b.setPrefHeight(0);
        VBox.setVgrow(b, Priority.ALWAYS);
        b.getStyleClass().add("jwh-nav-item");
        b.setOnAction(e -> action.run());
        navButtons.add(b);
        navItemLabels.add(label);
        return b;
    }

    /** 导航展开/收起期间是否正在改布局：收尾那一帧之后才放开给 applyContentInset 用。 */
    private boolean navAnimating;
    /** 当前导航宽度动画：鼠标快速进出时先停旧的，避免两条时间线抢写 navWidth 造成抖动。 */
    private Timeline navTl;
    /** 展开动画的第二段（让位重排之后把残缝滑平）。 */
    private Timeline navTl2;
    /** 导航动画总时长。 */
    private static final int NAV_ANIM_MS = 160;
    /** 展开动画在第几毫秒做唯一一次让位重排：放在中后段，掉帧被仍在运动的动画掩盖。 */
    private static final int NAV_SETTLE_AT_MS = 132;
    /** 让位重排瞬间夹带的右缘缝隙宽度（px），在剩下的一小段里滑平。 */
    private static final double NAV_SETTLE_GAP = 21.0;
    /**
     * 导航形态（开发开关 -Djwh.nav.mode=overlay|gutter|slide，默认 overlay）：
     * <ul>
     *   <li><b>overlay（默认，覆盖抽屉）</b>：内容区左避让恒为 64，页面不做任何重排/平移，
     *       导航悬停展开只是浮在页面上把左侧 126px 盖住。全程只有导航宽度一条时间线，
     *       没有重排、没有右缝、没有裁切，也就没有"顿一下"。</li>
     *   <li>gutter（常驻留白）：内容区恒 190，导航只盖留白，代价是收起态内容窄 126px。</li>
     *   <li>slide（平移让位）：页面跟着导航平移、动画中段重排一次，实测无掉帧但会有一次宽度跳变。</li>
     * </ul>
     */
    private static final String NAV_MODE = System.getProperty("jwh.nav.mode", "overlay");
    private static final boolean NAV_OVERLAY = "overlay".equals(NAV_MODE);
    private static final boolean NAV_GUTTER = "gutter".equals(NAV_MODE);

    /**
     * 导航栏收起 / 悬停展开：导航宽度播 160ms 过渡，内容区在动画中途让位一次。
     *
     * <p>几何约束（窗口 1000 宽）：收起态 nav=64、内容区 64..1000（936 宽）；展开态 nav=190、
     * 内容区 190..1000（810 宽）。展开必然少 126px，而"少掉这 126px"只有三种实现，都试过：</p>
     * <ul>
     *   <li>逐帧改左避让：全程无缝隙，但整页每帧重排，悬停一下卡一下。</li>
     *   <li>缩窄后再 translateX 补偿：右缘被拖出窗口露出 126px 空缝，表现为右侧抽搐。</li>
     *   <li>本实现：动画期间页面保持原宽度、用 GPU 平移贴着导航右缘走（右缘超窗被自然裁掉），
     *       在第 {@link #NAV_SETTLE_AT_MS}ms 那一刻做唯一一次让位重排，再在剩下一小段里把
     *       {@link #NAV_SETTLE_GAP}px 的右缘缝隙滑平。重排落在动画还在动的区间，掉帧被运动掩盖；
     *       峰值不会像"动画结束那一帧"那样明显。</li>
     * </ul>
     * <p>收起方向不需要额外缝隙：同一帧把内容区扩回 936 并补 translateX，页面左缘仍贴在导航右缘，
     * 右边多出来的部分越过窗口被裁掉，随导航收缩逐步收干净，看不到抽搐也看不到遮挡。</p>
     */
    private void setNavExpanded(boolean open) {
        double target = open ? 190 : 64;
        if (Math.abs(navWidth.get() - target) < 0.5 && open == navLabelsVisible) return;
        stopNavAnim();
        navAnimating = true;
        navLabelsVisible = open;
        if (NAV_OVERLAY || NAV_GUTTER) {
            // 覆盖抽屉 / 常驻留白：页面宽度与位置全程不动，导航展开只动它自己的宽度。
            // 覆盖模式下展开会把页面左侧 126px 盖住（悬停期间短暂遮挡，换来零重排零跳变）。
            if (content != null) content.setTranslateX(0);
            Timeline only = new Timeline(new KeyFrame(Duration.millis(NAV_ANIM_MS),
                    new KeyValue(navWidth, target)));
            if (open) {
                only.setOnFinished(e -> {
                    navAnimating = false;
                    showNavLabels();
                });
                hideNavLabels();
            } else {
                hideNavLabels();
                only.setOnFinished(e -> navAnimating = false);
            }
            navTl = only;
            only.play();
            return;
        }
        boolean padNarrow = content != null && content.getPadding().getLeft() > 100;
        if (open) {
            if (padNarrow) {
                // 已经从让位态出发（少见）：直接收尾
                content.setTranslateX(0);
                showNavLabels();
                Timeline tail = new Timeline(new KeyFrame(Duration.millis(NAV_ANIM_MS),
                        new KeyValue(navWidth, target)));
                tail.setOnFinished(e -> navAnimating = false);
                navTl = tail;
                tail.play();
                return;
            }
            // 内容区左避让仍是 64，页面按原宽平移贴着导航；先滑到 190-GAP
            int settleAt = Math.max(64, Math.min(NAV_ANIM_MS,
                    Integer.getInteger("jwh.nav.settleAt", NAV_SETTLE_AT_MS)));
            double gap = 126.0 * (1.0 - settleAt / (double) NAV_ANIM_MS);
            Timeline head = new Timeline(new KeyFrame(Duration.millis(settleAt),
                    new KeyValue(navWidth, 190.0 - gap),
                    new KeyValue(content.translateXProperty(), 126.0 - gap)));
            head.setOnFinished(e -> {
                // 唯一一次让位重排：padLeft 64->190、translate 126-GAP -> -GAP，页面视觉左缘不变
                applyContentInsetTo(190);
                content.setTranslateX(-gap);
                Timeline tail = new Timeline(new KeyFrame(
                        Duration.millis(NAV_ANIM_MS - settleAt),
                        new KeyValue(navWidth, 190.0),
                        new KeyValue(content.translateXProperty(), 0.0)));
                tail.setOnFinished(e2 -> {
                    navAnimating = false;
                    showNavLabels();
                });
                navTl2 = tail;
                tail.play();
            });
            navTl = head;
            head.play();
        } else {
            // 收起：同一帧扩回全宽 + 补 translate，页面左缘继续贴住导航右缘（右缘超窗被裁）
            applyContentInsetTo(64);
            if (content != null) content.setTranslateX(navWidth.get() - 64.0);
            hideNavLabels();
            Timeline tail = new Timeline(new KeyFrame(Duration.millis(NAV_ANIM_MS),
                    new KeyValue(navWidth, 64.0),
                    new KeyValue(content.translateXProperty(), 0.0)));
            tail.setOnFinished(e -> {
                navAnimating = false;
                applyContentInset();
            });
            navTl = tail;
            tail.play();
        }
    }

    /** 停掉正在跑的导航动画（鼠标快速进出时避免两条时间线抢写 navWidth）。 */
    private void stopNavAnim() {
        if (navTl != null) {
            navTl.stop();
            navTl = null;
        }
        if (navTl2 != null) {
            navTl2.stop();
            navTl2 = null;
        }
    }

    /** 导航文字标签淡入（等导航滑到位再做，避免窄导航里标签溢出到内容区上）。 */
    private void showNavLabels() {
        for (Label l : navItemLabels) {
            l.setOpacity(0);
            l.setVisible(true);
            l.setManaged(true);
            javafx.animation.FadeTransition ft =
                    new javafx.animation.FadeTransition(Duration.millis(110), l);
            ft.setToValue(1);
            ft.play();
        }
    }

    /** 导航文字标签立即隐藏。 */
    private void hideNavLabels() {
        for (Label l : navItemLabels) {
            l.setOpacity(1);
            l.setVisible(false);
            l.setManaged(false);
        }
    }

    /** 导航文字标签当前是否展开（悬停态），用于过滤重复的展开/收起调用。 */
    private boolean navLabelsVisible;

    /** 导航「更多」：独立整页，不再弹菜单。 */
    public void showMore() {
        exitSub();
        hideFullPage();
        if (moreView == null) moreView = new MoreView(this);
        moreRoot = moreView.root();
        setContent(moreRoot);
        if (moreNavBtn != null) setNavActive(moreNavBtn);
        setStatus("更多");
        moreView.refresh();
        moreView.scrollToTop();
        pushRoute("more", this::showMore);
    }

    /** 「更多」页里的「关于」入口：进入关于页，左上角返回键回到「更多」。 */
    public void showAboutFromMore() {
        showSubPage("关于", ensureAbout().root(), this::showMore);
        if (moreNavBtn != null) setNavActive(moreNavBtn);
    }

    /** 「更多」页里的「团队鸣谢」入口：进入鸣谢页，左上角返回键回到「更多」。 */
    public void showThanksFromMore() {
        ThanksView v = ensureThanks();
        showSubPage("团队鸣谢", v.root(), this::showMore);
        v.scrollToTop();
        if (moreNavBtn != null) setNavActive(moreNavBtn);
    }

    private void openAccountSettings() {
        showSettings(true);
    }

    /** 纯页面名清单：页面名已由标题栏显示，右下角状态位不再重复贴一次（实测角标遮挡内容）。 */
    private static final java.util.Set<String> PAGE_NAME_STATUS = java.util.Set.of(
            "主页", "下载中心", "社区", "皮肤库", "联机大厅", "设置", "设置 · 日志", "关于", "更多", "团队鸣谢", "账号登录");

    public void setStatus(String s) {
        String text = s == null ? "" : s;
        String key = text.trim();
        // 标题栏左侧的页名跟着当前页面走：只认纯页面名清单，像「实例管理 - xxx」这种长标题不动，
        // 避免把标题栏挤变形。
        if (PAGE_NAME_STATUS.contains(key)) setNavTitle(key);
        statusLabel.setText(PAGE_NAME_STATUS.contains(key) ? "" : text);
    }

    public void refreshAll() {
        if (homeView != null) homeView.refresh();
        if (downloadView != null) downloadView.refresh();
        refreshAccountButton();
    }

    /** 主窗口句柄（弹独立窗口时用作 owner）。 */
    public Stage window() {
        return stage;
    }

    /**
     * 自动分配模式：按本机物理内存推算安全值并写入配置（含持久化）。
     * 自定义模式不检测、保持玩家手动值。检测在后台进行，完成后刷新设置页控件。
     */
    public void applyAutoMemory() {
        if (config == null || !"auto".equals(config.memoryMode)) return;
        Ui.async2(() -> {
            int max = com.jwh.launcher.util.MemoryProbe.recommendMaxMemoryMB();
            int min = com.jwh.launcher.util.MemoryProbe.recommendMinMemoryMB(max);
            if (max != config.maxMemory || min != config.minMemory) {
                config.maxMemory = max;
                config.minMemory = min;
                ConfigManager.save(config);
            }
            return null;
        }, ok -> {
            if (settingsView != null) settingsView.refreshMemoryControls();
        }, e -> { /* 探测失败保持现有值 */ });
    }
    /**
     * 自动下载源：auto 模式下后台测速 BMCLAPI 与官方 Mojang，
     * 选中往返延迟较快者作为本次会话的实际下载源；测速失败保持默认 BMCLAPI。
     */
    public void autoSelectSource() {
        if (config == null || !"auto".equals(config.contentSource)) return;
        Ui.async2(() -> {
            config.resolvedSource = com.jwh.launcher.util.Mirror.autoSelectSource();
            return null;
        }, ok -> {
            if (downloadView != null) downloadView.refresh();
        }, e -> { /* 测速失败保持默认 bmclapi */ });
    }

    // ---- 非首屏页面懒创建：首次点开时才构造，把构建成本分摊到真正进入那一刻 ----

    private DownloadView ensureDownload() {
        if (downloadView == null) downloadView = new DownloadView(this);
        return downloadView;
    }

    private SkinsView ensureSkins() {
        if (skinsView == null) skinsView = new SkinsView(this);
        return skinsView;
    }

    private SettingsView ensureSettings() {
        if (settingsView == null) settingsView = new SettingsView(this);
        return settingsView;
    }

    private LogView ensureLog() {
        if (logView == null) logView = new LogView(this);
        return logView;
    }

    /** 设置页「日志」标签要嵌的内容块（共享同一块游戏输出）。 */
    public VBox logPanel() {
        return ensureLog().embedded();
    }

    private AboutView ensureAbout() {
        if (aboutView == null) aboutView = new AboutView(this);
        return aboutView;
    }

    private ThanksView thanksView;

    private ThanksView ensureThanks() {
        if (thanksView == null) thanksView = new ThanksView(this);
        return thanksView;
    }

    private AuthLoginView authLoginView;
    private javafx.scene.Node authLoginRoot;

    private javafx.scene.Node loginContent() {
        if (authLoginView == null) authLoginView = new AuthLoginView(this);
        authLoginRoot = authLoginView.content();
        return authLoginRoot;
    }

    /** 当前是否停留在账号登录页：内容区即登录页节点，且无全页详情覆盖。 */
    private boolean isOnAuthLogin() {
        if (authLoginRoot == null) return false;
        if (pageLayer != null && pageLayer.isVisible()) return false;
        return content.getChildren().size() == 1 && content.getChildren().get(0) == authLoginRoot;
    }

    /** 主页头像 / 未登录点击进入三标签登录页。 */
    public void showLogin() {
        showSubPage("账号登录", loginContent(), () -> showHome());
    }
}
