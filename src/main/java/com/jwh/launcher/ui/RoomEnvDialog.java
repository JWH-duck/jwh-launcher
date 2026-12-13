package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import com.jwh.launcher.config.ConfigManager;
import com.jwh.launcher.download.RoomEnvInstaller;
import com.jwh.launcher.net.RoomEnvClient;
import com.jwh.launcher.util.RoomEnv;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 房客进房时的「下载目标」确认与一键安装界面。
 *
 * <p>房主建房时把「游戏版本 + 加载器（含版本号）+ Mod 名称与版本号」传到房间后台；房客进屋读到这份
 * 清单，先看到一张「要装成什么样」的确认单（目标实例名、版本与加载器、Mod 列表、合计大小），
 * 点「开始下载」就照清单从内容源一路下完，装成一个和房主一致的实例。全程只有一个窗口。</p>
 */
public final class RoomEnvDialog {

    private RoomEnvDialog() {
    }

    /** 房客当前实例环境的小缓存：房间页每次刷新都会比对，不能每次都重算全部 Mod 的 SHA-1。 */
    private static String mineKey = "";
    private static RoomEnv mineCache;

    /** 取房客当前选中实例的环境；没有选中或读不出返回 null。 */
    public static RoomEnv mineEnv(LauncherApp app) {
        try {
            String sel = app.config.selectedVersionId;
            if (sel == null || sel.isBlank()) return null;
            String key = sel + "|" + modsStamp(app.config.versionsPath().resolve(sel).resolve("mods"));
            if (key.equals(mineKey)) return mineCache;
            RoomEnv e = RoomEnv.of(app.config, sel);
            mineKey = key;
            mineCache = e;
            return e;
        } catch (Exception e) {
            return null;
        }
    }

    /** 目录内 Mod 的粗指纹（数量 + 目录修改时间）：装了 / 删了 Mod 就失效重算。 */
    private static String modsStamp(java.nio.file.Path modsDir) {
        try {
            long n = 0;
            long mt = 0;
            if (Files2.isDir(modsDir)) {
                n = Files2.count(modsDir);
                mt = Files2.mtime(modsDir);
            }
            return n + ":" + mt;
        } catch (Exception e) {
            return "0:0";
        }
    }

    /** 是否需要安装（完全一致返回 false）。 */
    public static boolean needsInstall(LauncherApp app, RoomEnv host) {
        if (host == null) return false;
        return !host.diff(mineEnv(app)).same();
    }

    /**
     * 弹「下载目标」确认框；房客点「开始下载」才动手。
     *
     * @param hostBase 房主本地共享地址，可为空（现在的清单走房间后台，一般用不到）
     */
    public static void offer(LauncherApp app, HomeView home, RoomEnv host, String hostBase) {
        if (host == null) return;
        if (host.diff(mineEnv(app)).same()) return;      // 已经完全一致，不必打扰

        JwhDialog<String> d = new JwhDialog<>("进入房间前，先下载房主的环境", buildBody(host), List.of(
                new JwhDialog.ButtonDef<>("取消", "cancel", true),
                new JwhDialog.ButtonDef<>("开始下载", "go", false)));
        if ("go".equals(d.showAndWait())) {
            install(app, home, host, hostBase);
        }
    }

    /** 「下载目标」确认单的正文（与弹窗解耦，便于单独预览样式）。 */
    public static VBox buildBody(RoomEnv host) {
        // 目标实例卡：装成什么样，一句话讲清
        String lv = "VANILLA".equals(host.loader) || host.loaderVersion.isBlank()
                ? host.loaderLabel()
                : host.loaderLabel() + " " + host.loaderVersion;
        Label targetName = new Label(host.suggestInstanceId());
        targetName.setStyle("-fx-font-size:14px; -fx-font-weight:bold; -fx-text-fill:" + title() + ";");
        Label targetTip = new Label(host.mcVersion + " · " + lv);
        targetTip.setStyle("-fx-font-size:12px; -fx-text-fill:" + dim() + ";");

        VBox targetCard = card(targetName, targetTip);

        // Mod 清单：名称 + 版本号 + 大小
        VBox list = new VBox(4);
        int shown = Math.min(host.mods.size(), 8);
        for (int i = 0; i < shown; i++) {
            RoomEnv.ModFile m = host.mods.get(i);
            Label name = new Label(shortName(m.name()));
            name.setStyle("-fx-font-size:12px; -fx-text-fill:" + title() + ";");
            name.setMinWidth(290);
            name.setPrefWidth(290);
            name.setMaxWidth(290);
            name.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
            Label ver = new Label(m.version().isBlank() ? "" : m.version());
            ver.setStyle("-fx-font-size:11px; -fx-text-fill:" + accent() + ";");
            ver.setMinWidth(70);
            Region gap = new Region();
            HBox.setHgrow(gap, Priority.ALWAYS);
            Label size = new Label(mb(m.size()));
            size.setStyle("-fx-font-size:11px; -fx-text-fill:" + dim() + ";");
            size.setMinWidth(58);
            size.setAlignment(Pos.CENTER_RIGHT);
            HBox row = new HBox(8, name, ver, gap, size);
            row.setAlignment(Pos.CENTER_LEFT);
            list.getChildren().add(row);
        }
        if (host.mods.size() > shown) {
            Label more = new Label("… 还有 " + (host.mods.size() - shown) + " 个");
            more.setStyle("-fx-font-size:11px; -fx-text-fill:" + dim() + ";");
            list.getChildren().add(more);
        }
        if (host.mods.isEmpty()) {
            Label none = new Label("没有 Mod，只装版本与加载器");
            none.setStyle("-fx-font-size:12px; -fx-text-fill:" + dim() + ";");
            list.getChildren().add(none);
        }

        ScrollPane scroll = new ScrollPane(list);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportHeight(Math.min(210, 26 * shown + 8));
        scroll.setMaxHeight(210);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setStyle("-fx-background:" + (Ui.DARK ? "#2A2134" : "#f6f7f9") + ";"
                + "-fx-background-radius:10; -fx-border-radius:10;"
                + "-fx-border-color:" + (Ui.DARK ? "rgba(232,158,203,0.14)" : "rgba(31,35,40,0.10)") + ";");

        Label total = new Label("共 " + host.mods.size() + " 个 Mod · " + mb(host.totalBytes()));
        total.setStyle("-fx-font-size:12px; -fx-text-fill:" + dim() + ";");

        Label note = new Label("点「开始下载」会按这份清单装出一份和房主一致的实例，装好后自动切过去；"
                + "你现有的实例不会被改动。");
        note.setWrapText(true);
        note.setMaxWidth(470);
        note.setStyle("-fx-font-size:12px; -fx-text-fill:" + dim() + ";");

        VBox body = new VBox(8, sec("下载目标"), targetCard, sec("内容清单"), scroll, total, note);
        body.setPadding(new Insets(4, 0, 0, 0));
        return body;
    }

    /** 直接进入安装（房间页「下载同款环境」按钮用）。 */
    public static void install(LauncherApp app, HomeView home, RoomEnv host, String hostBase) {
        install(app, home, host, hostBase, null);
    }

    /**
     * 直接进入安装，装完执行 {@code onDone}（房客点「进入游戏」时自动装完接着启动）。
     */
    public static void install(LauncherApp app, HomeView home, RoomEnv host, String hostBase, Runnable onDone) {
        if (host == null) return;
        RoomEnvClient.Probe probe = new RoomEnvClient.Probe(hostBase == null ? "" : hostBase, host);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        DownloadProgressDialog pd = new DownloadProgressDialog(app, "下载房间环境", () -> cancelled.set(true));
        pd.show();

        Thread t = new Thread(() -> {
            try {
                RoomEnvInstaller.Result r = RoomEnvInstaller.install(app.config, probe,
                        new RoomEnvInstaller.Progress() {
                            @Override
                            public void step(String text) {
                                pd.setMessage(text);
                            }

                            @Override
                            public void fraction(double v) {
                                pd.setProgress(v);
                            }

                            @Override
                            public void modBytes(long done, long total, String name) {
                                if (total <= 0) return;
                                pd.setProgress((double) done / total);
                                pd.setMessage("下载 " + name + "  " + mb(done) + " / " + mb(total));
                            }
                        }, cancelled::get);
                pd.close();
                Platform.runLater(() -> {
                    app.config.selectedVersionId = r.versionId();
                    ConfigManager.save(app.config);
                    home.refresh();
                    // 房间页正在显示的话回到它，环境提示要按新实例重算（现在变成已对齐）
                    if (app.hasRoomSession()) app.showMultiplayerRoom();
                    String text = "已装好同款实例「" + r.versionId() + "」。\n"
                            + "游戏版本 / 加载器已对齐，Mod 新增 " + r.downloaded() + " 个、"
                            + "复用 " + r.skipped() + " 个"
                            + (r.movedOut() > 0 ? "，多余 " + r.movedOut() + " 个已移到 mods-disabled" : "")
                            + "。";
                    if (onDone == null) {
                        text += "\n现在点房间里的「启动游戏」即可进房。";
                    }
                    new JwhDialog<String>("安装完成", tip(text), List.of(
                            new JwhDialog.ButtonDef<>("好", "ok", true))).showAndWait();
                    if (onDone != null) onDone.run();
                });
            } catch (RoomEnvInstaller.Canceled ce) {
                pd.close();
            } catch (Throwable ex) {
                pd.close();
                Platform.runLater(() -> Ui.error("安装房间环境失败", rootCause(ex)));
            }
        }, "jwh-room-env-install");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------ 小工具

    /** 去掉名字里的中间修饰，只留「核心名 + 后缀」：sodium-fabric-0.6.13.jar → sodium-…-0.6.13.jar。 */
    private static String shortName(String n) {
        if (n.length() <= 34) return n;
        int dot = n.lastIndexOf('.');
        String tail = dot > 0 ? n.substring(dot) : "";
        return n.substring(0, 26) + "…" + tail;
    }

    private static Label sec(String text) {
        Label l = new Label(text);
        l.setStyle("-fx-font-size:11px; -fx-text-fill:" + dim() + ";");
        return l;
    }

    private static VBox card(Label main, Label tip) {
        VBox b = new VBox(2, main, tip);
        b.setPadding(new Insets(10, 14, 10, 14));
        b.setStyle("-fx-background-color:" + (Ui.DARK ? "#2A2134" : "#f6f7f9") + ";"
                + "-fx-background-radius:10; -fx-border-radius:10;"
                + "-fx-border-color:" + (Ui.DARK ? "rgba(232,158,203,0.14)" : "rgba(31,35,40,0.10)") + ";");
        return b;
    }

    private static VBox tip(String text) {
        Label l = new Label(text);
        l.setWrapText(true);
        l.setMaxWidth(460);
        l.setStyle("-fx-font-size:13px; -fx-text-fill:" + dim() + ";");
        VBox b = new VBox(l);
        b.setPadding(new Insets(4, 0, 0, 0));
        return b;
    }

    private static String title() {
        return Ui.DARK ? "#f2eef4" : "#1f2328";
    }

    private static String dim() {
        return Ui.DARK ? "#a893b0" : "#6b7280";
    }

    private static String accent() {
        return Ui.DARK ? "#e89ecb" : "#8b5cf6";
    }

    private static String mb(long bytes) {
        if (bytes < 1024 * 1024) return String.format("%.0f KB", bytes / 1024.0);
        return String.format("%.1f MB", bytes / 1024.0 / 1024.0);
    }

    private static String rootCause(Throwable ex) {
        Throwable c = ex;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        String m = c.getMessage();
        return m == null || m.isBlank() ? c.getClass().getSimpleName() : m;
    }

    /** 供房间页显示的一句话状态。 */
    public static String hintOf(LauncherApp app, RoomEnv host) {
        if (host == null) return "房主没有上传环境清单，进房后可能因版本或 Mod 不一致连不上。";
        RoomEnv mine = mineEnv(app);
        if (host.diff(mine).same()) {
            return "环境已对齐：" + host.summary();
        }
        return "房间环境：" + host.summary() + "（可一键下载）。";
    }

    /** 极薄的目录工具，避免把 java.nio 的异常处理摊在 UI 类里。 */
    private static final class Files2 {
        static boolean isDir(java.nio.file.Path p) {
            try {
                return java.nio.file.Files.isDirectory(p);
            } catch (Exception e) {
                return false;
            }
        }

        static long count(java.nio.file.Path p) {
            try (var s = java.nio.file.Files.list(p)) {
                return s.filter(java.nio.file.Files::isRegularFile).count();
            } catch (Exception e) {
                return 0;
            }
        }

        static long mtime(java.nio.file.Path p) {
            try {
                return java.nio.file.Files.getLastModifiedTime(p).toMillis();
            } catch (Exception e) {
                return 0;
            }
        }
    }
}
