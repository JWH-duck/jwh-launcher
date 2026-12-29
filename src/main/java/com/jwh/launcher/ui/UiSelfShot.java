package com.jwh.launcher.ui;

import javafx.animation.AnimationTimer;
import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.event.Event;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TabPane;
import javafx.scene.layout.VBox;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.scene.input.ScrollEvent;
import javafx.stage.Stage;
import javafx.util.Duration;

import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 自渲染截图（开发自检用）：启动器界面由 JavaFX 自己画进内存位图再存成 PNG，
 * 不依赖系统桌面合成，因此在远程桌面 / 多显示器 / 透明窗口环境下也能拿到真实界面。
 *
 * 用法（默认关闭，不影响正常启动）：
 * <pre>java -Djwh.uishot=D:\shots -jar JWH-Launcher.jar</pre>
 * 默认导出联机大厅三张：01-lobby.png / 02-create.png / 03-room.png。
 * 加 <code>-Djwh.uishot.scene=settings</code> 则改导设置页四个标签：
 * 10-settings-0.png（个性化）/ 11-settings-1.png（启动环境）/ 12-settings-2.png（其他）/ 13-settings-3.png（日志），
 * 并在标准输出打印每个标签内容区与视口高度，用于确认滚动范围是否成立。
 */
public final class UiSelfShot {

    private UiSelfShot() {
    }

    public static void run(Object app, Stage stage, String dir) {
        File out = new File(dir);
        try {
            Files.createDirectories(out.toPath());
        } catch (Exception e) {
            System.err.println("[uishot] 目录创建失败: " + e);
            return;
        }
        String scene = System.getProperty("jwh.uishot.scene", "lobby").trim();
        if ("settings".equalsIgnoreCase(scene)) {
            runSettings(app, stage, out);
            return;
        }
        if ("more".equalsIgnoreCase(scene)) {
            runMore(app, stage, out);
            return;
        }
        if ("thanks".equalsIgnoreCase(scene)) {
            runThanks(app, stage, out);
            return;
        }
        if ("about".equalsIgnoreCase(scene)) {
            runAbout(app, stage, out);
            return;
        }
        if ("navhistory".equalsIgnoreCase(scene)) {
            runNavProbe(app, stage, out);
            return;
        }
        if ("navhistory2".equalsIgnoreCase(scene)) {
            runNavProbe2(app, stage, out);
            return;
        }
        if ("navhistory3".equalsIgnoreCase(scene)) {
            runNavProbe3(app, stage, out);
            return;
        }
        if ("navperf".equalsIgnoreCase(scene)) {
            runNavPerf(app, stage, out);
            return;
        }
        if ("navflood".equalsIgnoreCase(scene)) {
            runNavFlood(app, stage, out);
            return;
        }
        if ("navperf2".equalsIgnoreCase(scene)) {
            runNavPerf2(app, stage, out);
            return;
        }
        if ("navmid".equalsIgnoreCase(scene)) {
            runNavMid(app, stage, out);
            return;
        }
        if ("navperf3".equalsIgnoreCase(scene)) {
            runNavPerf3(app, stage, out);
            return;
        }
        if ("navjitter".equalsIgnoreCase(scene)) {
            runNavJitter(app, stage, out);
            return;
        }
        if ("skinedit".equalsIgnoreCase(scene)) {
            runSkinEditor(app, stage, out);
            return;
        }
        if ("home".equalsIgnoreCase(scene)) {
            runHome(app, stage, out);
            return;
        }
        if ("clicks".equalsIgnoreCase(scene)) {
            runClickProbe(app, stage, out);
            return;
        }
        if ("cards".equalsIgnoreCase(scene)) {
            runCards(app, stage, out);
            return;
        }
        if ("lobbymock".equalsIgnoreCase(scene)) {
            runLobbyMock(app, stage, out);
            return;
        }
        if ("emptysave".equalsIgnoreCase(scene)) {
            runEmptySaveMock(app, stage, out);
            return;
        }
        if ("permmock".equalsIgnoreCase(scene)) {
            runPermMock(app, stage, out);
            return;
        }
        if ("skinroom".equalsIgnoreCase(scene)) {
            runSkinRoomMock(app, stage, out);
            return;
        }
        if ("announce".equalsIgnoreCase(scene)) {
            runAnnounceMock(app, stage, out);
            return;
        }
        if ("login".equalsIgnoreCase(scene)) {
            runLogin(app, stage, out);
            return;
        }
        if ("mods".equalsIgnoreCase(scene)) {
            runMods(app, stage, out);
            return;
        }
        if ("memslider".equalsIgnoreCase(scene)) {
            runMemSliderProbe(app, stage, out);
            return;
        }
        if ("inst".equalsIgnoreCase(scene)) {
            runInstProbe(app, stage, out);
            return;
        }
        if ("gal".equalsIgnoreCase(scene)) {
            runGalleryProbe(app, stage, out);
            return;
        }
        if ("galonly".equalsIgnoreCase(scene)) {
            runGalleryOnlyProbe(out);
            return;
        }
        if ("envgate".equalsIgnoreCase(scene)) {
            runEnvGateProbe(app, stage, out);
            return;
        }
        if ("exitdlg".equalsIgnoreCase(scene)) {
            runExitDialogProbe(app, stage, out);
            return;
        }
        if ("heads".equalsIgnoreCase(scene)) {
            runHeadsProbe(stage, out);
            return;
        }
        // 启动完成后先留一点时间让主页动画与图标就位，再切到联机大厅（要等房间列表联网刷新）。
        after(1200, () -> {
            try {
                Method m = app.getClass().getMethod("showMultiplayerLobby");
                m.invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开联机大厅失败: " + t);
            }
            after(2800, () -> {
                snap(stage, new File(out, "01-lobby.png"));
                Object view = field(app, "multiplayerLobbyView");
                if (view != null) {
                    try {
                        Method m = view.getClass().getDeclaredMethod("showCreatePanel", boolean.class);
                        m.setAccessible(true);
                        m.invoke(view, true);
                    } catch (Throwable t) {
                        System.err.println("[uishot] 展开创建面板失败: " + t);
                    }
                }
                after(1000, () -> {
                    snap(stage, new File(out, "02-create.png"));
                    // 接着真的建一间房，验证「房号只在进房后才看得到」以及房内页布局。
                    if (view != null) {
                        try {
                            Method m = view.getClass().getDeclaredMethod("createRoom");
                            m.setAccessible(true);
                            m.invoke(view);
                        } catch (Throwable t) {
                            System.err.println("[uishot] 创建房间失败: " + t);
                        }
                    }
                    // 建房后等多久再截房内页：默认 4500ms；-Djwh.uishot.roomdelay=14000
                    // 可等到「虚拟网」就绪，避免截到准备中的中间态（仅影响自检截图）。
                    int roomDelay = 4500;
                    try {
                        roomDelay = Integer.parseInt(
                                System.getProperty("jwh.uishot.roomdelay", "4500").trim());
                    } catch (NumberFormatException ignore) {
                        roomDelay = 4500;
                    }
                    after(Math.max(500, roomDelay), () -> {
                        snap(stage, new File(out, "03-room.png"));
                        System.out.println("[uishot] done -> " + out.getAbsolutePath());
                        after(500, Platform::exit);
                    });
                });
            });
        });
    }

    /** 登录页三标签：离线登录 / 微软正版 / LittleSkin 各截一张（营销图与对齐自检用）。 */
    private static void runLogin(Object app, Stage stage, File out) {
        after(1400, () -> {
            try {
                app.getClass().getMethod("showLogin").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开登录页失败: " + t);
            }
            after(1800, () -> {
                snap(stage, new File(out, "60-login-offline.png"));
                switchLoginTab(app, 1);
                after(900, () -> {
                    snap(stage, new File(out, "61-login-microsoft.png"));
                    switchLoginTab(app, 2);
                    after(900, () -> {
                        snap(stage, new File(out, "62-login-littleskin.png"));
                        System.out.println("[uishot] done -> " + out.getAbsolutePath());
                        after(400, Platform::exit);
                    });
                });
            });
        });
    }

    /** 切到登录页的第 idx 个标签（0 离线 / 1 微软正版 / 2 LittleSkin）。 */
    private static void switchLoginTab(Object app, int idx) {
        Object v = field(app, "authLoginView");
        if (v == null) {
            System.err.println("[uishot] authLoginView 为空，无法切换登录标签");
            return;
        }
        try {
            Method m = v.getClass().getDeclaredMethod("switchTab", int.class);
            m.setAccessible(true);
            m.invoke(v, idx);
        } catch (Throwable t) {
            System.err.println("[uishot] 切换登录标签失败: " + t);
        }
    }

    /**
     * 自定义内存滑条自检：切到自定义模式后，在滑条上合成「按下 → 拖动 → 松开」鼠标事件，
     * 把每个落点的期望值与实际值写文件；拖完截一张图；结束时把内存设置恢复原状。
     * 走的是设置页真实的事件处理器，不动真实鼠标。
     */
    private static void runMemSliderProbe(Object app, Stage stage, File out) {
        after(1500, () -> {
            try {
                app.getClass().getMethod("showSettings", boolean.class).invoke(app, true);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开设置页失败: " + t);
            }
            after(1400, () -> {
                Object sv = field(app, "settingsView");
                Object sw = sv == null ? null : field(sv, "memAutoSwitch");
                Object slider = sv == null ? null : field(sv, "maxMemSlider");
                Object stackNode = sv == null ? null : field(sv, "memSliderStack");
                if (!(slider instanceof javafx.scene.control.Slider sl)
                        || !(stackNode instanceof javafx.scene.layout.Region stack) || sw == null) {
                    System.err.println("[uishot] 内存滑条节点缺失");
                    Platform.exit();
                    return;
                }
                com.jwh.launcher.config.LauncherConfig cfg =
                        (com.jwh.launcher.config.LauncherConfig) field(app, "config");
                final String origMode = cfg.memoryMode;
                final int origMax = cfg.maxMemory;
                final int origMin = cfg.minMemory;
                boolean origAuto = "auto".equals(origMode);

                try {
                    sw.getClass().getMethod("setOn", boolean.class).invoke(sw, false);
                    Method ui = sv.getClass().getDeclaredMethod("applyMemModeUI");
                    ui.setAccessible(true);
                    ui.invoke(sv);
                } catch (Throwable t) {
                    System.err.println("[uishot] 切换自定义内存失败: " + t);
                }

                after(400, () -> {
                    StringBuilder sb = new StringBuilder();
                    double w = stack.getWidth();
                    sb.append("stack width=").append(w).append('\n');
                    double[] fracs = {0.0, 0.25, 0.5, 1.0, 0.35};
                    for (double f : fracs) {
                        dragMem(stack, 8 + (w - 16) * f);
                        double expected = Math.round((512 + f * (16384 - 512)) / 64.0) * 64.0;
                        expected = Math.max(512, Math.min(16384, expected));
                        double actual = sl.getValue();
                        sb.append(String.format("frac=%.2f expected=%.0f actual=%.0f %s%n",
                                f, expected, actual, Math.abs(expected - actual) <= 64.5 ? "OK" : "MISMATCH"));
                    }
                    dragMem(stack, 8 + (w - 16) * 0.4);
                    sb.append("final value=").append(Math.round(sl.getValue())).append('\n');
                    double thumbX = 8 + (w - 16) * ((sl.getValue() - 512) / (16384 - 512)) - 8;
                    sb.append("thumb x=").append(String.format("%.1f", thumbX)).append('\n');
                    try {
                        Files.writeString(new File(out, "memslider.txt").toPath(), sb.toString());
                    } catch (Exception ignored) {
                    }
                    snap(stage, new File(out, "80-memory.png"));

                    // 恢复原设置：否则这次自检会把玩家自己的内存分配改成自定义值
                    cfg.memoryMode = origMode;
                    cfg.maxMemory = origMax;
                    cfg.minMemory = origMin;
                    try {
                        Method refresh = sv.getClass().getMethod("refreshMemoryControls");
                        refresh.invoke(sv);
                    } catch (Throwable t) {
                        System.err.println("[uishot] 恢复内存设置失败: " + t);
                    }
                    after(1200, Platform::exit);
                });
            });
        });
    }

    /** 在内存滑条本地坐标 localX 处合成一次按下 → 拖动 → 松开。 */
    private static void dragMem(javafx.scene.layout.Region stack, double localX) {
        javafx.geometry.Point2D p = stack.localToScene(localX, stack.getHeight() / 2);
        fireMouse(stack, javafx.scene.input.MouseEvent.MOUSE_PRESSED, p, false);
        fireMouse(stack, javafx.scene.input.MouseEvent.MOUSE_DRAGGED, p, true);
        fireMouse(stack, javafx.scene.input.MouseEvent.MOUSE_RELEASED, p, false);
    }

    private static void fireMouse(javafx.scene.Node node,
                                  javafx.event.EventType<javafx.scene.input.MouseEvent> type,
                                  javafx.geometry.Point2D scene, boolean dragging) {
        javafx.scene.input.MouseEvent ev = new javafx.scene.input.MouseEvent(
                type, scene.getX(), scene.getY(), scene.getX(), scene.getY(),
                javafx.scene.input.MouseButton.PRIMARY, 1,
                false, false, false, false, dragging, false, false, false, false, false, null);
        node.fireEvent(ev);
    }

    /**
     * 下载详情页自检：打开 Mod 页 → 等列表回来 → 点第一张卡片进详情 →
     * 截图核对卡片汉化、简介汉化与「官网图片介绍」图库是否真的出来了。
     */
    private static void runGalleryProbe(Object app, Stage stage, File out) {
        after(2200, () -> {
            try {
                app.getClass().getMethod("showDownload").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开下载中心失败: " + t);
            }
            after(1200, () -> {
                // jwh.uishot.tab 指定下载中心标签页：0 游戏版本 / 1 Mod / 2 加载器 / 3 光影包 / 4 材质包 / 5 整合包
                selectDownloadTab(app, Integer.getInteger("jwh.uishot.tab", 1));
                after(9000, () -> {
                    snap(stage, new File(out, "01-mod-cards.png"));
                    Node card = findCard(stage.getScene().getRoot());
                    if (card == null) {
                        System.err.println("[uishot] 未找到可点击卡片");
                        Platform.exit();
                        return;
                    }
                    javafx.geometry.Bounds b = card.localToScene(card.getBoundsInLocal());
                    Event.fireEvent(card, new javafx.scene.input.MouseEvent(
                            javafx.scene.input.MouseEvent.MOUSE_CLICKED,
                            5, 5, b.getMinX() + 5, b.getMinY() + 5,
                            javafx.scene.input.MouseButton.PRIMARY, 1,
                            false, false, false, false, true, false, false, true, false, false, null));
                    System.out.println("[uishot] 已点击卡片 " + card.getClass().getSimpleName()
                            + " size=" + (int) b.getWidth() + "x" + (int) b.getHeight());
                    after(14000, () -> {
                        // 详情页里「官网图片介绍」在页面底部：先滚到底再截图，否则只能看到上半页
                        scrollDetailToBottom(stage.getScene().getRoot());
                        after(900, () -> {
                            // 图库出图后内容高度会再变一次，滚到底要再补一次，否则小图条被压在可视区外
                            scrollDetailToBottom(stage.getScene().getRoot());
                            after(300, () -> {
                                snap(stage, new File(out, "02-detail.png"));
                                // 点一次右箭头，验证轮播切换（切到第 2 张）
                                if (clickGalleryNext(stage.getScene().getRoot())) {
                                    after(2600, () -> {
                                        scrollDetailToBottom(stage.getScene().getRoot());
                                        after(300, () -> {
                                            snap(stage, new File(out, "03-next.png"));
                                            System.out.println("[uishot] done -> " + out.getAbsolutePath());
                                            after(400, Platform::exit);
                                        });
                                    });
                                } else {
                                    System.out.println("[uishot] done -> " + out.getAbsolutePath());
                                    after(400, Platform::exit);
                                }
                            });
                        });
                    });
                });
            });
        });
    }

    /** 单独把「官网图片介绍」轮播放进一个小窗口拍照，专门核对图库本身的样子。 */
    private static void runGalleryOnlyProbe(File out) {
        String pid = System.getProperty("jwh.uishot.pid", "R6NEzAwj");
        after(1500, () -> {
            VBox box = ProjectGallery.build(pid);
            VBox root = new VBox(box);
            root.setPadding(new javafx.geometry.Insets(18));
            root.setStyle("-fx-background-color:#1b1424;");
            javafx.scene.control.ScrollPane sp = new javafx.scene.control.ScrollPane(root);
            sp.setFitToWidth(true);
            sp.setStyle("-fx-background:#1b1424; -fx-background-color:#1b1424;");
            Scene sc = new Scene(sp, 1000, 640);
            java.net.URL css = Ui.class.getResource("/style.css");
            if (css != null) sc.getStylesheets().add(css.toExternalForm());
            Stage st = new Stage();
            st.setScene(sc);
            st.show();
            after(9000, () -> {
                snap(st, new File(out, "01-gallery.png"));
                if (clickGalleryNext(sc.getRoot())) {
                    after(3000, () -> {
                        snap(st, new File(out, "02-next.png"));
                        System.out.println("[uishot] done -> " + out.getAbsolutePath());
                        after(400, Platform::exit);
                    });
                } else {
                    System.out.println("[uishot] done -> " + out.getAbsolutePath());
                    after(400, Platform::exit);
                }
            });
        });
    }

    /** 把详情页里最高的那个 ScrollPane 滚到底（官网图片介绍在页面底部）。 */
    private static void scrollDetailToBottom(Node root) {
        List<ScrollPane> all = new ArrayList<>();
        collectScrollPanes(root, all);
        ScrollPane best = null;
        double bestH = 0;
        for (ScrollPane sp : all) {
            if (sp.getContent() == null || !isShowing(sp)) continue;
            boolean hasGallery = !collectByStyle(sp, "jwh-gallery-box").isEmpty();
            if (hasGallery) {
                best = sp;
                bestH = sp.getContent().getBoundsInLocal().getHeight();
                break;
            }
            double ch = sp.getContent().getBoundsInLocal().getHeight();
            if (best == null && ch > bestH) {
                bestH = ch;
                best = sp;
            }
        }
        final ScrollPane pane = best;
        if (pane != null) {
            System.out.println("[uishot] 详情页滚动 contentH=" + (int) bestH);
            // 图库在详情页上半部：把图库底边对到可视区底边，才能整块入镜（含小图条）
            Platform.runLater(() -> {
                Node content = pane.getContent();
                List<Node> boxes = collectByStyle(pane, "jwh-gallery-box");
                if (content != null && !boxes.isEmpty()) {
                    Node box = boxes.get(0);
                    double boxBottom = box.localToScene(box.getBoundsInLocal()).getMaxY()
                            - content.localToScene(content.getBoundsInLocal()).getMinY();
                    double viewH = pane.getViewportBounds().getHeight();
                    double maxScroll = Math.max(0, content.getBoundsInLocal().getHeight() - viewH);
                    double target = Math.max(0, Math.min(maxScroll, boxBottom - viewH + 8));
                    pane.setVvalue(maxScroll <= 0 ? 0 : target / maxScroll);
                    System.out.println("[uishot] 图库定位 boxBottom=" + (int) boxBottom + " viewH=" + (int) viewH);
                } else {
                    pane.setVvalue(pane.getVmax() - 0.001);
                    pane.setVvalue(pane.getVmax());
                }
            });
        }
    }

    /** 收集指定 styleClass 的节点（图库左右箭头带 jwh-gallery-nav）。 */
    private static List<Node> collectByStyle(Node root, String styleClass) {
        List<Node> out = new ArrayList<>();
        for (Node n : allNodes(root)) {
            if (n.getStyleClass().contains(styleClass)) out.add(n);
        }
        return out;
    }

    private static List<Node> allNodes(Node root) {
        List<Node> out = new ArrayList<>();
        collectNodes(root, out);
        return out;
    }

    private static void collectScrollPanes(Node node, List<ScrollPane> out) {
        if (node instanceof ScrollPane sp) out.add(sp);
        if (node instanceof javafx.scene.Parent p) {
            for (Node c : p.getChildrenUnmodifiable()) collectScrollPanes(c, out);
        }
    }

    /** 点一下图库右箭头（文本 ›），用于验证轮播切换；没找到返回 false。 */
    private static boolean clickGalleryNext(Node root) {
        List<Node> all = new ArrayList<>();
        collectNodes(root, all);
        for (Node n : all) {
            if (n instanceof javafx.scene.control.Button b && "›".equals(b.getText())
                    && b.getStyleClass().contains("jwh-gallery-nav") && isShowing(n)) {
                b.fire();
                System.out.println("[uishot] 已点图库右箭头");
                return true;
            }
        }
        return false;
    }

    /** 祖先链全部 visible 才算真正显示在界面上（隐藏页面里的控件不算）。 */
    private static boolean isShowing(Node n) {
        for (Node p = n; p != null; p = p.getParent()) {
            if (!p.isVisible()) return false;
        }
        return n.getScene() != null;
    }

    /**
     * 「缺少运行环境」弹窗触发时机自检：启动完成后记一次窗口数（应当只有主窗、没有引导弹窗），
     * 再走与「点击启动游戏」完全相同的入口 app.showMissingGameGuide()，把它弹出的引导窗截下来。
     * 版本目录为空 → shown=true 且出图；指向已有实例 → shown=false 且不弹窗。
     */
    private static void runEnvGateProbe(Object app, Stage stage, File out) {
        after(2200, () -> {
            System.out.println("[uishot] windows at startup = " + javafx.stage.Window.getWindows().size());
            snap(stage, new File(out, "01-startup.png"));
            boolean shown;
            try {
                shown = (boolean) app.getClass().getMethod("showMissingGameGuide").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 调用 showMissingGameGuide 失败: " + t);
                Platform.exit();
                return;
            }
            System.out.println("[uishot] envgate shown=" + shown);
            after(1500, () -> {
                Stage dlg = null;
                for (javafx.stage.Window w : javafx.stage.Window.getWindows()) {
                    if (w != stage && w.isShowing() && w instanceof Stage s && s.getScene() != null) {
                        dlg = s;
                        break;
                    }
                }
                if (dlg != null) {
                    snap(dlg, new File(out, "02-guide.png"));
                } else {
                    System.err.println("[uishot] 没有引导弹窗（expected when shown=false）");
                }
                System.out.println("[uishot] done -> " + out.getAbsolutePath());
                after(500, Platform::exit);
            });
        });
    }

    /**
     * 游戏异常退出弹窗自检：直接调用主页的「原生崩溃」弹窗，核对文案、日志/崩溃报告按钮，
     * 再核对底部状态位用的是 toast（几秒后自动收回，不再永久占住启动按钮下方那行）。
     */
    private static void runExitDialogProbe(Object app, Stage stage, File out) {
        after(2400, () -> {
            try {
                java.lang.reflect.Field f = app.getClass().getDeclaredField("homeView");
                f.setAccessible(true);
                Object home = f.get(app);
                var m = home.getClass().getDeclaredMethod("showNativeCrashDialog",
                        int.class, String.class, String.class);
                m.setAccessible(true);
                String hint = "A fatal error has been detected by the Java Runtime Environment:\n"
                        + "EXCEPTION_ACCESS_VIOLATION (0xc0000005) at pc=0x00000a0c003f4e60, pid=65500, tid=1234\n"
                        + "Problematic frame:\n# C  0x00000a0c003f4e60";
                javafx.application.Platform.runLater(() -> {
                    try {
                        m.invoke(home, 1, "neoforge-21.1.267", hint);
                    } catch (Throwable t) {
                        System.err.println("[uishot] 调用崩溃弹窗失败: " + t);
                    }
                });
            } catch (Throwable t) {
                System.err.println("[uishot] 反射取 homeView 失败: " + t);
                javafx.application.Platform.exit();
                return;
            }
            after(2200, () -> {
                Stage dlg = null;
                for (javafx.stage.Window w : javafx.stage.Window.getWindows()) {
                    if (w != stage && w.isShowing() && w instanceof Stage s && s.getScene() != null) {
                        dlg = s;
                        break;
                    }
                }
                if (dlg != null) {
                    snap(dlg, new File(out, "01-crash-dialog.png"));
                    dlg.hide();
                } else {
                    System.err.println("[uishot] 没找到崩溃弹窗");
                }
                // 状态位 toast：先截一张带文字，再等 4 秒确认自动收回
                try {
                    app.getClass().getMethod("showToast", String.class)
                            .invoke(app, "游戏退出，退出码 1");
                } catch (Throwable t) {
                    System.err.println("[uishot] showToast 失败: " + t);
                }
                after(600, () -> {
                    snap(stage, new File(out, "02-toast.png"));
                    after(4200, () -> {
                        snap(stage, new File(out, "03-toast-gone.png"));
                        System.out.println("[uishot] done -> " + out.getAbsolutePath());
                        after(400, javafx.application.Platform::exit);
                    });
                });
            });
        });
    }

    /**
     * 头像裁脸自检：把本地皮肤库每张皮肤按「只取底层」与「底层+外层帽子合成」各裁一张脸并排输出，
     * 用来核对换肤后头像是否与游戏内一致（外层不透明的皮肤，两种结果差异会非常明显）。
     * 目录可用 -Djwh.heads.dir 指定，默认 F:/jj/skins。
     */
    private static void runHeadsProbe(Stage stage, File out) {
        javafx.application.Platform.runLater(() -> {
            try {
                File dir = new File(System.getProperty("jwh.heads.dir", "F:/jj/skins"));
                List<File> files = new ArrayList<>();
                File[] top = dir.listFiles((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(".png"));
                if (top != null) files.addAll(java.util.Arrays.asList(top));
                File[] lib = new File(dir, "library").listFiles((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(".png"));
                if (lib != null) files.addAll(java.util.Arrays.asList(lib));
                javafx.scene.layout.GridPane grid = new javafx.scene.layout.GridPane();
                grid.setHgap(18);
                grid.setVgap(6);
                grid.setStyle("-fx-background-color:#1b1026; -fx-padding:14;");
                int row = 0;
                for (File f : files) {
                    byte[] png = Files.readAllBytes(f.toPath());
                    javafx.scene.image.Image base = com.jwh.launcher.LauncherApp.headImage(png, 64, false);
                    javafx.scene.image.Image hat = com.jwh.launcher.LauncherApp.headImage(png, 64, true);
                    javafx.scene.control.Label name = new javafx.scene.control.Label(f.getName());
                    name.setStyle("-fx-text-fill:#e8d5f5; -fx-font-size:12;");
                    grid.add(name, 0, row);
                    grid.add(new javafx.scene.image.ImageView(base), 1, row);
                    grid.add(new javafx.scene.image.ImageView(hat), 2, row);
                    System.out.println("[uishot] heads " + f.getName()
                            + " base=" + (base != null) + " hat=" + (hat != null));
                    row++;
                }
                Scene s2 = new Scene(grid);
                Stage st = new Stage();
                st.setScene(s2);
                st.show();
                after(800, () -> {
                    snapNode(grid, new File(out, "01-heads-base-vs-hat.png"));
                    st.close();
                    System.out.println("[uishot] done -> " + out.getAbsolutePath());
                    after(300, javafx.application.Platform::exit);
                });
            } catch (Throwable t) {
                System.err.println("[uishot] heads 探针失败: " + t);
                javafx.application.Platform.exit();
            }
        });
    }

    /** 在场景图里找下载中心的第一张卡片：可点击、尺寸够大、内部有图标。 */
    private static Node findCard(Node node) {
        List<Node> all = new ArrayList<>();
        collectCards(node, all, new java.util.HashSet<>());
        for (Node n : all) {
            var b = n.localToScene(n.getBoundsInLocal());
            System.out.println("[uishot] card? " + n.getClass().getSimpleName()
                    + " at " + (int) b.getMinX() + "," + (int) b.getMinY()
                    + " " + (int) b.getWidth() + "x" + (int) b.getHeight()
                    + " style=" + (n.getStyle() == null ? "" : n.getStyle().substring(0, Math.min(40, n.getStyle().length()))));
        }
        // 下载中心网格卡片：双列、宽 > 400、位于导航右侧
        for (Node n : all) {
            var b = n.localToScene(n.getBoundsInLocal());
            if (b.getMinX() > 280 && b.getWidth() > 400) return n;
        }
        return all.isEmpty() ? null : all.get(0);
    }

    private static void collectCards(Node node, List<Node> out, java.util.Set<Node> seen) {
        if (node == null || !seen.add(node)) return;
        if (node.getOnMouseClicked() != null) {
            var b = node.getBoundsInLocal();
            if (b.getWidth() > 240 && b.getHeight() > 90 && hasImage(node)) out.add(node);
        }
        if (node instanceof javafx.scene.Parent p) {
            for (Node c : p.getChildrenUnmodifiable()) collectCards(c, out, seen);
        }
    }

    private static boolean hasImage(Node node) {
        if (node instanceof javafx.scene.image.ImageView) return true;
        if (node instanceof javafx.scene.Parent p) {
            for (Node c : p.getChildrenUnmodifiable()) {
                if (hasImage(c)) return true;
            }
        }
        return false;
    }

    /** 实例管理自检：打开 Mod / 资源包 / 光影包三个标签各截一张，核对头像与汉化是否生效。 */
    private static void runInstProbe(Object app, Stage stage, File out) {
        String instId = System.getProperty("jwh.uishot.inst", "uitest").trim();
        after(2200, () -> {
            try {
                VBox content = InstanceManagerView.content(
                        (com.jwh.launcher.LauncherApp) app, instId);
                Method m = app.getClass().getMethod("showSubPage", String.class, Node.class, Runnable.class);
                m.invoke(app, "实例管理", content, (Runnable) () -> { });
            } catch (Throwable t) {
                System.err.println("[uishot] 打开实例管理失败: " + t);
            }
            after(7000, () -> {
                snap(stage, new File(out, "01-mod.png"));
                TabPane tp = findTabPane(stage.getScene().getRoot());
                if (tp == null) {
                    System.err.println("[uishot] 未找到 TabPane");
                    Platform.exit();
                    return;
                }
                tp.getSelectionModel().select(1);
                after(3000, () -> {
                    snap(stage, new File(out, "02-resourcepacks.png"));
                    tp.getSelectionModel().select(2);
                    after(3000, () -> {
                        snap(stage, new File(out, "03-shaderpacks.png"));
                        tp.getSelectionModel().select(3);
                        after(3000, () -> {
                            snap(stage, new File(out, "04-saves.png"));
                            tp.getSelectionModel().select(4);
                            after(3000, () -> {
                                snap(stage, new File(out, "05-loaders.png"));
                                System.out.println("[uishot] done -> " + out.getAbsolutePath());
                                after(400, Platform::exit);
                            });
                        });
                    });
                });
            });
        });
    }

    private static TabPane findTabPane(Node node) {
        if (node instanceof TabPane tp) return tp;
        if (node instanceof javafx.scene.Parent p) {
            for (Node c : p.getChildrenUnmodifiable()) {
                TabPane hit = findTabPane(c);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    /** 内容下载 · Mod 页：打开下载中心、切到 Mod 标签，等联网列表回来只截这一张（营销图用）。 */
    private static void runMods(Object app, Stage stage, File out) {
        after(2200, () -> {
            try {
                app.getClass().getMethod("showDownload").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开下载中心失败: " + t);
            }
            after(1200, () -> {
                selectDownloadTab(app, 1);
                after(7000, () -> {
                    snap(stage, new File(out, "70-mods.png"));
                    System.out.println("[uishot] done -> " + out.getAbsolutePath());
                    after(400, Platform::exit);
                });
            });
        });
    }

    /**
     * 下载中心卡片 + 导航展开：等模组列表联网回来后截正常态，再程序化展开左侧导航，
     * 验证内容区随导航宽度右推（Q21），并打印内容区左 padding 与更新说明规整结果。
     */
    private static void runCards(Object app, Stage stage, File out) {
        after(2200, () -> {
            try {
                app.getClass().getMethod("showDownload").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开下载中心失败: " + t);
            }
            after(6500, () -> {
                snap(stage, new File(out, "30-cards.png"));
                // 切到 Mod 模组页与光影加载器页：核对标题不再「中文 (英文)」重复、简介带省略号、卡片有版本胶囊
                selectDownloadTab(app, 1);
                after(4200, () -> {
                    snap(stage, new File(out, "32-mod.png"));
                    selectDownloadTab(app, 2);
                    after(4200, () -> {
                        snap(stage, new File(out, "33-loader.png"));
                        selectDownloadTab(app, 5);
                        after(2200, () -> navExpandProbe(app, stage, out));
                    });
                });
            });
        });
    }

    /** 房间权限弹窗预览：塞入房主 + 三名房客，默认游客，其中一人设为管理员。 */
    private static void runPermMock(Object app, Stage stage, File out) {
        after(1400, () -> {
            try {
                app.getClass().getMethod("showMultiplayerRoom").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开房间页失败: " + t);
            }
            after(1200, () -> {
                Object view = field(app, "multiplayerRoomView");
                if (view == null) {
                    System.err.println("[uishot] multiplayerRoomView 为空");
                    Platform.exit();
                    return;
                }
                try {
                    Class<?> mc = Class.forName("com.jwh.launcher.net.RoomCodeService$Member");
                    java.lang.reflect.Constructor<?> ctor = mc.getDeclaredConstructor(
                            String.class, String.class, String.class, String.class, boolean.class);
                    ctor.setAccessible(true);
                    java.util.List<Object> rs = new java.util.ArrayList<>();
                    rs.add(ctor.newInstance(com.jwh.launcher.net.RoomCodeService.clientId(), "duck", "MICROSOFT", "", true));
                    rs.add(ctor.newInstance("guest-1", "Aqua", "MICROSOFT", "", false));
                    rs.add(ctor.newInstance("guest-2", "小北", "OFFLINE", "", false));
                    rs.add(ctor.newInstance("guest-3", "NineTails", "LITTLESKIN", "", false));
                    java.lang.reflect.Field rf = view.getClass().getDeclaredField("roster");
                    rf.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    java.util.List<Object> roster = (java.util.List<Object>) rf.get(view);
                    roster.clear();
                    roster.addAll(rs);
                    org.json.JSONObject perms = new org.json.JSONObject();
                    perms.put("g-1", new org.json.JSONObject().put("role", "admin"));
                    perms.put("g-2", new org.json.JSONObject().put("role", "guest"));
                    java.lang.reflect.Field pf = view.getClass().getDeclaredField("hostPerms");
                    pf.setAccessible(true);
                    pf.set(view, perms);
                    java.lang.reflect.Method rr = view.getClass().getDeclaredMethod("renderRoster");
                    rr.setAccessible(true);
                    rr.invoke(view);
                    after(500, () -> {
                        snap(stage, new File(out, "50-room-role.png"));
                        after(900, () -> {
                            snapDialog(stage, new File(out, "51-perm-dialog.png"));
                            fireDialogButton(stage, "取消");
                            after(500, () -> {
                                System.out.println("[uishot] done -> " + out.getAbsolutePath());
                                Platform.exit();
                            });
                        });
                        Platform.runLater(() -> {
                            try {
                                java.lang.reflect.Method d = view.getClass().getDeclaredMethod("showPermissionDialog");
                                d.setAccessible(true);
                                d.invoke(view);
                            } catch (Throwable t) {
                                Throwable c = t.getCause() != null ? t.getCause() : t;
                                System.err.println("[uishot] 打开权限弹窗失败: " + c);
                                c.printStackTrace();
                            }
                        });
                    });
                } catch (Throwable t) {
                    System.err.println("[uishot] 权限预览装配失败: " + t);
                    Platform.exit();
                }
            });
        });
    }


    /**
     * 房间换肤头像自检：把三张真皮肤按 g-1 / g-2 / g-3 传到测试房间，再用假名单渲染房间页，
     * 验证「别人也能显示你自己换过的脸」（以前这三张卡一律是默认 Steve 头）。
     */
    private static void runSkinRoomMock(Object app, Stage stage, File out) {
        final String code = "U/EW6E-0GU7-8KB1-ZHC1";
        final String[] mids = {"guest-1", "guest-2", "guest-3"};
        final java.nio.file.Path[] skins = {
                java.nio.file.Path.of("F:/jj/skins/ef663bb203f13c7983a9999c02d31c98.png"),
                java.nio.file.Path.of("F:/jj/skins/library/皮肤站-jijiyangyangda.png"),
                java.nio.file.Path.of("F:/jj/skins/library/cow-girl.png"),
        };
        after(1400, () -> {
            MultiplayerView.expectedCode = code;
            com.jwh.launcher.net.RoomCodeService.configure("https://room.jwhl.top", "jwh-room-2026");
            for (int i = 0; i < mids.length; i++) {
                try {
                    com.jwh.launcher.net.RoomCodeService.publishSkinAs(code, mids[i], skins[i]);
                } catch (Throwable t) {
                    System.err.println("[uishot] 上次演示皮肤失败 " + mids[i] + ": " + t);
                }
            }
            com.jwh.launcher.net.RoomCodeService.resetSkinCache();
            try {
                app.getClass().getMethod("showMultiplayerRoom").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开房间页失败: " + t);
            }
            after(1000, () -> {
                Object view = field(app, "multiplayerRoomView");
                if (view == null) {
                    System.err.println("[uishot] multiplayerRoomView 为空");
                    Platform.exit();
                    return;
                }
                try {
                    Class<?> mc = Class.forName("com.jwh.launcher.net.RoomCodeService$Member");
                    java.lang.reflect.Constructor<?> ctor = mc.getDeclaredConstructor(
                            String.class, String.class, String.class, String.class, boolean.class);
                    ctor.setAccessible(true);
                    java.util.List<Object> rs = new java.util.ArrayList<>();
                    rs.add(ctor.newInstance(com.jwh.launcher.net.RoomCodeService.clientId(), "duck", "MICROSOFT", "", true));
                    rs.add(ctor.newInstance("guest-1", "Aqua", "MICROSOFT", "", false));
                    rs.add(ctor.newInstance("guest-2", "小北", "OFFLINE", "", false));
                    rs.add(ctor.newInstance("guest-3", "NineTails", "LITTLESKIN", "", false));
                    java.lang.reflect.Field rf = view.getClass().getDeclaredField("roster");
                    rf.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    java.util.List<Object> roster = (java.util.List<Object>) rf.get(view);
                    roster.clear();
                    roster.addAll(rs);
                    java.lang.reflect.Method rr = view.getClass().getDeclaredMethod("renderRoster");
                    rr.setAccessible(true);
                    rr.invoke(view);
                    // 三张皮肤要走一次真实 HTTP 往返再裁脸，留够时间
                    after(3000, () -> {
                        snap(stage, new File(out, "70-room-skins.png"));
                        System.out.println("[uishot] done -> " + out.getAbsolutePath());
                        Platform.exit();
                    });
                } catch (Throwable t) {
                    System.err.println("[uishot] 换肤预览装配失败: " + t);
                    Platform.exit();
                }
            });
        });
    }


    /**
     * 主页更新公告预览：用假 UpdateInfo 走真实的 showUpdatePrompt，
     * 截主界面 + 公告弹窗，核对紫黑主题与更新说明排版。
     */
    private static void runAnnounceMock(Object app, Stage stage, File out) {
        after(1600, () -> Platform.runLater(() -> {
            try {
                Class<?> uc = Class.forName("com.jwh.launcher.update.Updater$UpdateInfo");
                java.lang.reflect.Constructor<?> ctor = uc.getDeclaredConstructor(
                        String.class, String.class, java.util.List.class, long.class, String.class,
                        java.util.List.class, long.class, String.class,
                        java.util.List.class, java.util.List.class);
                ctor.setAccessible(true);
                String notes = "下载引擎提速：小文件不再先发 HEAD，直接单连接 GET；"
                        + "大文件按 4MB 分段并行，连接数随文件大小自适应；"
                        + "并发下载队列最多 32 个文件；界面、联机大厅、房间权限均无改动。";
                Object info = ctor.newInstance("1.0.92", notes, java.util.List.of(), 0L, "",
                        java.util.List.of(), 0L, "", java.util.List.of(), java.util.List.of());
                Method m = app.getClass().getDeclaredMethod("showUpdatePrompt", uc);
                m.setAccessible(true);
                after(900, () -> {
                    snap(stage, new File(out, "60-home.png"));
                    snapDialog(stage, new File(out, "60-announce.png"));
                    fireDialogButton(stage, "以后再说");
                    after(500, () -> {
                        System.out.println("[uishot] done -> " + out.getAbsolutePath());
                        Platform.exit();
                    });
                });
                m.invoke(app, info);
            } catch (Throwable t) {
                Throwable c = t.getCause() != null ? t.getCause() : t;
                System.err.println("[uishot] 公告预览失败: " + c);
                c.printStackTrace();
                Platform.exit();
            }
        }));
    }


    /**
     * 无存档建房预览：往实例下拉里塞一个“空实例”，让第二步真实走无存档分支。
     * 用来确认「新建存档」不再灰、提示不再是“先在游戏里进一次世界”。
     */
    private static void runEmptySaveMock(Object app, Stage stage, File out) {
        after(1400, () -> {
            try {
                app.getClass().getMethod("showMultiplayerLobby").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开联机大厅失败: " + t);
            }
            after(2200, () -> {
                Object view = field(app, "multiplayerLobbyView");
                if (view == null) {
                    System.err.println("[uishot] multiplayerLobbyView 为空");
                    Platform.exit();
                    return;
                }
                try {
                    view.getClass().getMethod("stop").invoke(view);
                    java.lang.reflect.Method m = view.getClass()
                            .getDeclaredMethod("showCreatePanel", boolean.class);
                    m.setAccessible(true);
                    m.invoke(view, true);
                } catch (Throwable t) {
                    System.err.println("[uishot] 展开创建面板失败: " + t);
                    Platform.exit();
                    return;
                }
                after(900, () -> {
                    Object createStage = field(view, "createStage");
                    if (!(createStage instanceof Stage cs) || cs.getScene() == null) {
                        System.err.println("[uishot] 找不到建房弹窗");
                        Platform.exit();
                        return;
                    }
                    javafx.scene.control.ComboBox<?> instBox = null;
                    java.util.List<javafx.scene.Node> nodes = new java.util.ArrayList<>();
                    collectNodes(cs.getScene().getRoot(), nodes);
                    for (javafx.scene.Node n : nodes) {
                        if (n instanceof javafx.scene.control.ComboBox<?> cb) {
                            for (Object item : cb.getItems()) {
                                if (item instanceof com.jwh.launcher.game.LocalVersions.LocalVersion) {
                                    instBox = cb;
                                    break;
                                }
                            }
                        }
                        if (instBox != null) break;
                    }
                    if (instBox == null) {
                        System.err.println("[uishot] 找不到实例下拉");
                        Platform.exit();
                        return;
                    }
                    @SuppressWarnings("unchecked")
                    javafx.scene.control.ComboBox<com.jwh.launcher.game.LocalVersions.LocalVersion> box =
                            (javafx.scene.control.ComboBox<com.jwh.launcher.game.LocalVersions.LocalVersion>) instBox;
                    com.jwh.launcher.game.LocalVersions.LocalVersion empty =
                            new com.jwh.launcher.game.LocalVersions.LocalVersion(
                                    "__jwh_empty_save_preview__", "", false, 0L,
                                    "1.21.11", "Fabric", "0.19.5", "1.21.11 · Fabric 0.19.5");
                    box.getItems().add(0, empty);
                    box.getSelectionModel().select(empty);
                    after(800, () -> {
                        fireDialogButton(stage, "下一步");
                        after(700, () -> {
                            snapDialog(stage, new File(out, "71-create-new-empty.png"));
                            System.out.println("[uishot] done -> " + out.getAbsolutePath());
                            after(400, Platform::exit);
                        });
                    });
                });
            });
        });
    }

    private static void runLobbyMock(Object app, Stage stage, File out) {
        after(1200, () -> {
            try {
                app.getClass().getMethod("showMultiplayerLobby").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开联机大厅失败: " + t);
            }
            after(2400, () -> {
                Object view = field(app, "multiplayerLobbyView");
                if (view == null) {
                    System.err.println("[uishot] multiplayerLobbyView 为空");
                    Platform.exit();
                    return;
                }
                try {
                    view.getClass().getMethod("stop").invoke(view);
                    java.lang.reflect.Method render = view.getClass()
                            .getDeclaredMethod("renderRooms", java.util.List.class);
                    render.setAccessible(true);
                    java.util.List<Object> rooms = new java.util.ArrayList<>();
                    rooms.add(mockRoom("318204", "duck", "public", 25631, "暮色森林生存"));
                    rooms.add(mockRoom("560117", "Aqua", "password", 25591, "红石实验场 · 周末联机"));
                    rooms.add(mockRoom("907741", "小北", "public", 0, "新手生存服"));
                    rooms.add(mockRoom("465230", "NineTails", "password", 0,
                            "九尾狐护航内部测试房间（超长名字用来验证省略号显示是否截断）"));
                    rooms.add(mockRoom("120933", "duck", "public", 25723, "创造建筑服"));
                    render.invoke(view, rooms);
                    Object finalView = view;
                    Object finalRender = render;
                    after(600, () -> {
                        snap(stage, new File(out, "40-lobby.png"));
                        try {
                            java.lang.reflect.Method m = view.getClass()
                                    .getDeclaredMethod("showCreatePanel", boolean.class);
                            m.setAccessible(true);
                            m.invoke(view, true);
                        } catch (Throwable t) {
                            System.err.println("[uishot] 展开创建面板失败: " + t);
                        }
                        after(700, () -> {
                            snapDialog(stage, new File(out, "41-create.png"));
                            // 点「下一步」截第二步（实例 + 存档）版式
                            fireDialogButton(stage, "下一步");
                            after(650, () -> {
                                snapDialog(stage, new File(out, "44-create-step2.png"));
                                fireDialogButton(stage, "新建存档");
                                after(500, () -> {
                                    snapDialog(stage, new File(out, "45-create-new.png"));
                                    fireDialogButton(stage, "已有存档");
                                    fireDialogButton(stage, "上一步");
                                    after(450, () -> {
                                        togglePasswordInDialog(stage);
                                        after(450, () -> {
                                            snapDialog(stage, new File(out, "43-create-pwd.png"));
                                            try {
                                                java.lang.reflect.Method cm = view.getClass()
                                                        .getDeclaredMethod("showCreatePanel", boolean.class);
                                                cm.setAccessible(true);
                                                cm.invoke(view, false);
                                                ((java.lang.reflect.Method) finalRender).invoke(finalView, java.util.List.of());
                                            } catch (Throwable t) {
                                                System.err.println("[uishot] 渲染空态失败: " + t);
                                            }
                                            after(600, () -> {
                                                snap(stage, new File(out, "42-empty.png"));
                                                System.out.println("[uishot] done -> " + out.getAbsolutePath());
                                                after(400, Platform::exit);
                                            });
                                        });
                                    });
                                });
                            });
                        });
                    });
                } catch (Throwable t) {
                    System.err.println("[uishot] 塞入假房间失败: " + t);
                    Platform.exit();
                }
            });
        });
    }

    /** 反射造一条 RoomInfo（构造器是包内可见）。 */
    private static Object mockRoom(String shortCode, String player, String vis, int port, String title) throws Exception {
        java.lang.reflect.Constructor<?> c = com.jwh.launcher.net.RoomCodeService.RoomInfo.class
                .getDeclaredConstructor(String.class, String.class, String.class, int.class, long.class, String.class);
        c.setAccessible(true);
        return c.newInstance(shortCode, player, vis, port, System.currentTimeMillis() + 600000L, title);
    }

    /** 展开左侧导航，验证内容区随导航宽度右推（Q21），并把左 padding 与说明规整结果写文件。 */
    private static void navExpandProbe(Object app, Stage stage, File out) {
        snap(stage, new File(out, "34-back.png"));
        double padBefore = contentPadLeft(app);
        try {
            Method m = app.getClass().getDeclaredMethod("setNavExpanded", boolean.class);
            m.setAccessible(true);
            m.invoke(app, true);
        } catch (Throwable t) {
            System.err.println("[uishot] 展开导航失败: " + t);
        }
        after(800, () -> {
            snap(stage, new File(out, "31-navopen.png"));
            double padAfter = contentPadLeft(app);
            StringBuilder sb = new StringBuilder();
            sb.append("content pad left before=").append(padBefore)
                    .append(" after=").append(padAfter).append('\n');
            sb.append("normalizeNotes(sample)=\n")
                    .append(normalizeNotesProbe("新增：主页导览轮播 · 修复圆点误跳登录 · 底部按钮改为反馈"));
            try {
                java.nio.file.Files.writeString(new File(out, "cardsprobe.txt").toPath(), sb.toString());
            } catch (Exception ignored) {
            }
            try {
                Method m = app.getClass().getDeclaredMethod("setNavExpanded", boolean.class);
                m.setAccessible(true);
                m.invoke(app, false);
            } catch (Throwable ignored) {
            }
            // 社区页：核对地图状态文字不再被裁成半句、右下角不再贴页名角标
            try {
                app.getClass().getMethod("showCommunity").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开社区页失败: " + t);
            }
            after(4200, () -> {
                snap(stage, new File(out, "35-community.png"));
                Platform.exit();
            });
        });
    }

    private static void selectDownloadTab(Object app, int idx) {
        Object dv = field(app, "downloadView");
        Object tabs = dv == null ? null : field(dv, "tabs");
        if (tabs instanceof javafx.scene.control.TabPane tp && tp.getTabs().size() > idx) {
            tp.getSelectionModel().select(idx);
        }
    }

    private static double contentPadLeft(Object app) {
        Object content = field(app, "content");
        if (content instanceof javafx.scene.layout.Region r) {
            javafx.geometry.Insets p = r.getPadding();
            return p == null ? -1 : p.getLeft();
        }
        return -1;
    }

    private static String normalizeNotesProbe(String sample) {
        try {
            Method m = Class.forName("com.jwh.launcher.LauncherApp")
                    .getDeclaredMethod("normalizeNotes", String.class);
            m.setAccessible(true);
            return String.valueOf(m.invoke(null, sample));
        } catch (Throwable t) {
            return "probe failed: " + t;
        }
    }

    /** 主页：界面就位后暂停自动轮播，依次截 5 页导览（20-home.png ~ 24-home.png）。 */
    private static void runHome(Object app, Stage stage, File out) {        after(3000, () -> {
            try {
                app.getClass().getMethod("showHome").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开主页失败: " + t);
            }
            after(1200, () -> {
                Object hv = field(app, "homeView");
                if (hv == null) {
                    System.err.println("[uishot] homeView 为空");
                    Platform.exit();
                    return;
                }
                pauseGuideTimer(hv);
                shotHomeSlide(hv, stage, out, 0);
            });
        });
    }

    /** 暂停主页导览轮播，避免截图时被 5 秒自动切换打断。 */
    private static void pauseGuideTimer(Object homeView) {
        try {
            Field f = homeView.getClass().getDeclaredField("guideTimer");
            f.setAccessible(true);
            Object t = f.get(homeView);
            if (t instanceof javafx.animation.Timeline tl) {
                tl.pause();
            }
        } catch (Throwable t) {
            System.err.println("[uishot] 暂停导览轮播失败: " + t);
        }
    }

    /** 截主页导览第 idx 页，再递归截下一页。 */
    private static void shotHomeSlide(Object homeView, Stage stage, File out, int idx) {
        // 先暂停轮播再切页：启动耗时不定，8 秒的自动轮播可能已经悄悄切走了第 0 页，
        // 之前截出来的「首图」其实是第 2 页，发版预览图对不上更新卡。
        pauseGuideTimer(homeView);
        {
            try {
                Method m = homeView.getClass().getDeclaredMethod("setGuideSlide", int.class);
                m.setAccessible(true);
                m.invoke(homeView, idx);
            } catch (Throwable t) {
                System.err.println("[uishot] 切换导览页失败 idx=" + idx + ": " + t);
            }
        }
        after(780, () -> {
            snap(stage, new File(out, String.format("2%d-home.png", idx)));
            if (idx + 1 < 5) {
                shotHomeSlide(homeView, stage, out, idx + 1);
            } else {
                System.out.println("[uishot] done -> " + out.getAbsolutePath());
                after(400, Platform::exit);
            }
        });
    }

    /**
     * 主页点击链路探针：在真实场景图里派发 MOUSE_CLICKED，验证
     * ①点圆点只切页、②点圆点行空隙不跳页、③点卡片空白仍进登录页，结果写 clickprobe.txt。
     */
    private static void runClickProbe(Object app, Stage stage, File out) {
        after(3000, () -> {
            try {
                app.getClass().getMethod("showHome").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开主页失败: " + t);
            }
            after(1200, () -> {
                Object hv = field(app, "homeView");
                if (hv == null) {
                    System.err.println("[uishot] homeView 为空");
                    Platform.exit();
                    return;
                }
                pauseGuideTimer(hv);
                StringBuilder sb = new StringBuilder();
                sb.append("login_before=").append(loginShown(app))
                  .append(" guideIndex=").append(guideIndex(hv)).append('\n');
                javafx.scene.layout.VBox card = findAccountCard(stage.getScene().getRoot());
                java.util.List<javafx.scene.Node> hits = card == null ? null : findDotHits(card);
                if (card == null || hits == null || hits.size() != 5) {
                    sb.append("FIND_FAILED card=").append(card != null)
                      .append(" hits=").append(hits == null ? -1 : hits.size()).append('\n');
                    writeResult(out, sb.toString());
                    Platform.exit();
                    return;
                }
                fireClick(hits.get(2));
                sb.append("click_dot3: guideIndex=").append(guideIndex(hv))
                  .append(" login=").append(loginShown(app)).append('\n');
                fireClick(hits.get(0).getParent());
                sb.append("click_dots_gap: guideIndex=").append(guideIndex(hv))
                  .append(" login=").append(loginShown(app)).append('\n');
                fireClick(card);
                sb.append("click_card_blank: login=").append(loginShown(app)).append('\n');
                writeResult(out, sb.toString());
                after(300, Platform::exit);
            });
        });
    }

    /** 账号卡是带 jwh-card 样式类的 VBox。 */
    private static javafx.scene.layout.VBox findAccountCard(javafx.scene.Parent root) {
        java.util.List<javafx.scene.Node> all = new java.util.ArrayList<>();
        collectNodes(root, all);
        for (javafx.scene.Node n : all) {
            if (n instanceof javafx.scene.layout.VBox v && v.getStyleClass().contains("jwh-card")) {
                return v;
            }
        }
        return null;
    }

    private static void collectNodes(javafx.scene.Node n, java.util.List<javafx.scene.Node> list) {
        list.add(n);
        if (n instanceof javafx.scene.Parent p) {
            for (javafx.scene.Node c : p.getChildrenUnmodifiable()) {
                collectNodes(c, list);
            }
        }
    }

    /** 圆点行：HBox 里 5 个 StackPane，每个恰好包一个 Circle。 */
    private static java.util.List<javafx.scene.Node> findDotHits(javafx.scene.layout.VBox card) {
        for (javafx.scene.Node n : card.getChildren()) {
            if (n instanceof javafx.scene.layout.HBox h && h.getChildren().size() == 5) {
                boolean ok = true;
                for (javafx.scene.Node c : h.getChildren()) {
                    if (!(c instanceof javafx.scene.layout.StackPane sp)
                            || sp.getChildren().size() != 1
                            || !(sp.getChildren().get(0) instanceof javafx.scene.shape.Circle)) {
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    return new java.util.ArrayList<>(h.getChildren());
                }
            }
        }
        return null;
    }

    private static void fireClick(javafx.scene.Node node) {
        javafx.geometry.Bounds b = node.localToScene(node.getBoundsInLocal());
        double x = b.getMinX() + b.getWidth() / 2.0;
        double y = b.getMinY() + b.getHeight() / 2.0;
        javafx.scene.input.MouseEvent ev = new javafx.scene.input.MouseEvent(
                javafx.scene.input.MouseEvent.MOUSE_CLICKED, x, y, x, y,
                javafx.scene.input.MouseButton.PRIMARY, 1,
                false, false, false, false, true, false, false, true, false, false, null);
        Event.fireEvent(node, ev);
    }

    private static int guideIndex(Object homeView) {
        Object v = field(homeView, "guideIndex");
        return v instanceof Integer i ? i : -99;
    }

    private static boolean loginShown(Object app) {
        // 用程序内部真实状态判断当前是否停在账号登录页，而不是看登录页节点是否存在。
        try {
            Method m = app.getClass().getDeclaredMethod("isOnAuthLogin");
            m.setAccessible(true);
            return Boolean.TRUE.equals(m.invoke(app));
        } catch (Throwable t) {
            System.err.println("[uishot] isOnAuthLogin 读取失败: " + t);
            return false;
        }
    }

    private static void writeResult(File out, String text) {
        try {
            Files.writeString(new File(out, "clickprobe.txt").toPath(), text);
            System.out.println("[uishot] clickprobe\n" + text);
        } catch (Exception e) {
            System.err.println("[uishot] 写探针结果失败: " + e);
        }
    }

    /** 「更多」整页：按目标稿窗口 1233×794 渲染，等后台目录统计完成后截图。 */
    private static void runMore(Object app, Stage stage, File out) {
        after(1500, () -> {
            stage.setWidth(1233);
            stage.setHeight(794);
            try {
                app.getClass().getMethod("showMore").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开更多页失败: " + t);
            }
            after(6500, () -> {
                snap(stage, new File(out, "01-more.png"));
                Object mv = field(app, "moreView");
                if (mv != null) {
                    Object scroll = field(mv, "scroll");
                    if (scroll instanceof ScrollPane sp && sp.getContent() != null) {
                        System.out.printf(Locale.ROOT,
                                "[uishot] more contentH=%.1f viewportH=%.1f viewportW=%.1f vvalue=%.3f contentY=%.1f%n",
                                sp.getContent().getBoundsInLocal().getHeight(),
                                sp.getViewportBounds().getHeight(),
                                sp.getViewportBounds().getWidth(),
                                sp.getVvalue(),
                                sp.getContent().localToScene(sp.getContent().getBoundsInLocal()).getMinY());
                    }
                }
                System.out.println("[uishot] done -> " + out.getAbsolutePath());
                after(400, Platform::exit);
            });
        });
    }

    /**
     * 「团队鸣谢」子页面：按目标稿窗口 1233×794 渲染，先截首屏，再把内容滚到底截一次，
     * 用来核对卡片间距与开源致谢换行（内容高度超过视口时第二张才拍得到底部）。
     */
    private static void runThanks(Object app, Stage stage, File out) {
        after(1500, () -> {
            stage.setWidth(1233);
            stage.setHeight(794);
            try {
                app.getClass().getMethod("showMore").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开更多页失败: " + t);
            }
            // 走真实点击链路：找到「更多」页上那张带「团队鸣谢」文字的入口卡并派发点击。
            after(1800, () -> {
                boolean clicked = fireCardByLabel(stage, "团队鸣谢");
                System.out.println("[uishot] click-thanks-card=" + clicked);
                after(900, () -> {
                    snap(stage, new File(out, "01-thanks.png"));
                    final boolean scrollable = scrollThanksToBottom(app);
                    after(scrollable ? 500 : 0, () -> {
                        if (scrollable) snap(stage, new File(out, "02-thanks-bottom.png"));
                        // 返回键回「更多」：确认子页面能退回，不是死路。
                        try {
                            app.getClass().getMethod("goBack").invoke(app);
                        } catch (Throwable t) {
                            System.err.println("[uishot] 返回失败: " + t);
                        }
                        after(900, () -> {
                            snap(stage, new File(out, "03-back-more.png"));
                            System.out.println("[uishot] done -> " + out.getAbsolutePath());
                            after(300, Platform::exit);
                        });
                    });
                });
            });
        });
    }

    /**
     * 「更多」→「关于」子页面：按目标稿窗口 1233×794 渲染，截首屏一张。
     * 走真实调用链，顺带确认返回键能退回「更多」。
     */
    private static void runAbout(Object app, Stage stage, File out) {
        after(1500, () -> {
            stage.setWidth(1233);
            stage.setHeight(794);
            try {
                app.getClass().getMethod("showMore").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开更多页失败: " + t);
            }
            after(1200, () -> {
                try {
                    app.getClass().getMethod("showAboutFromMore").invoke(app);
                } catch (Throwable t) {
                    System.err.println("[uishot] 打开关于页失败: " + t);
                }
                after(1000, () -> {
                    snap(stage, new File(out, "01-about.png"));
                    try {
                        app.getClass().getMethod("goBack").invoke(app);
                    } catch (Throwable t) {
                        System.err.println("[uishot] 返回失败: " + t);
                    }
                    after(900, () -> {
                        snap(stage, new File(out, "02-back-more.png"));
                        System.out.println("[uishot] done -> " + out.getAbsolutePath());
                        after(300, Platform::exit);
                    });
                });
            });
        });
    }

    /**
     * 标题栏「‹ / ›」页面历史自检：按真实顺序切页 -> 后退 -> 前进，
     * 每步打印页名与两个按钮的可用态，最后一张截图留在「前进后可再后退」的状态。
     */
    private static void runNavProbe(Object app, Stage stage, File out) {
        after(1600, () -> navStep(app, stage, out, 0));
    }

    /** 第 i 步动作；每步之间留 1.1s 让页面动画与懒加载走完。 */
    private static void navStep(Object app, Stage stage, File out, int i) {
        try {
            switch (i) {
                case 0 -> app.getClass().getMethod("showDownload").invoke(app);
                case 1 -> app.getClass().getMethod("showSkins").invoke(app);
                case 2 -> app.getClass().getMethod("goBack").invoke(app);
                case 3 -> app.getClass().getMethod("goBack").invoke(app);
                case 4 -> app.getClass().getMethod("goForward").invoke(app);
                case 5 -> app.getClass().getMethod("goForward").invoke(app);
                case 6 -> app.getClass().getMethod("showCommunity").invoke(app);
                case 7 -> app.getClass().getMethod("goBack").invoke(app);
                default -> { }
            }
        } catch (Throwable t) {
            System.err.println("[navprobe] step" + i + " 失败: " + t);
        }
        after(1100, () -> {
            reportNav(app, "step" + i);
            if (i == 4) snap(stage, new File(out, "01-nav-forward.png"));
            if (i >= 7) {
                after(300, Platform::exit);
                return;
            }
            navStep(app, stage, out, i + 1);
        });
    }

    /** 打印当前页名与「‹ / ›」的可用态。 */
    private static void reportNav(Object app, String tag) {
        try {
            Object titleObj = field(app, "navTitleLabel");
            Object backObj = field(app, "navBackBtn");
            Object fwdObj = field(app, "navFwdBtn");
            String title = titleObj instanceof javafx.scene.control.Label l ? l.getText() : "?";
            boolean back = backObj instanceof javafx.scene.control.Button b && !b.isDisabled();
            boolean fwd = fwdObj instanceof javafx.scene.control.Button f && !f.isDisabled();
            Object cur = field(app, "navCurrent");
            Object bs = field(app, "navBackStack");
            Object fs = field(app, "navFwdStack");
            String curKey = "null";
            if (cur != null) {
                Object k = cur.getClass().getDeclaredField("key");
                ((java.lang.reflect.Field) k).setAccessible(true);
                curKey = String.valueOf(((java.lang.reflect.Field) k).get(cur));
            }
            int backSize = bs instanceof java.util.ArrayDeque<?> q ? q.size() : -1;
            int fwdSize = fs instanceof java.util.ArrayDeque<?> q ? q.size() : -1;
            Object contentBox = field(app, "content");
            String shown = "?";
            if (contentBox instanceof javafx.scene.layout.Pane p && !p.getChildren().isEmpty()) {
                shown = p.getChildren().get(0).getClass().getSimpleName();
            }
            System.out.println("[navprobe] " + tag + " title=" + title + " back=" + back + " fwd=" + fwd
                    + " cur=" + curKey + " b=" + backSize + " f=" + fwdSize + " shown=" + shown);
        } catch (Throwable t) {
            System.err.println("[navprobe] " + tag + " 读取状态失败: " + t);
        }
    }

    /** 第二组：设置 / 更多 / 关于 / 账号登录 的进入与回退。 */
    private static void runNavProbe2(Object app, Stage stage, File out) {
        after(1600, () -> nav2Step(app, stage, out, 0));
    }

    private static void nav2Step(Object app, Stage stage, File out, int i) {
        try {
            switch (i) {
                case 0 -> app.getClass().getMethod("showSettings", boolean.class).invoke(app, false);
                case 1 -> app.getClass().getMethod("showMore").invoke(app);
                case 2 -> app.getClass().getMethod("goBack").invoke(app);
                case 3 -> app.getClass().getMethod("showAboutFromMore").invoke(app);
                case 4 -> app.getClass().getMethod("goBack").invoke(app);
                case 5 -> app.getClass().getMethod("goForward").invoke(app);
                case 6 -> app.getClass().getMethod("showLogin").invoke(app);
                case 7 -> app.getClass().getMethod("goBack").invoke(app);
                default -> { }
            }
        } catch (Throwable t) {
            System.err.println("[navprobe2] step" + i + " 失败: " + t);
        }
        after(1100, () -> {
            reportNav(app, "s" + i);
            if (i == 6) snap(stage, new File(out, "02-nav-login.png"));
            if (i >= 7) {
                snap(stage, new File(out, "03-nav-back-about.png"));
                after(300, Platform::exit);
                return;
            }
            nav2Step(app, stage, out, i + 1);
        });
    }

    /** 第三组：联机大厅 / 设置·日志 的进入与回退。 */
    private static void runNavProbe3(Object app, Stage stage, File out) {
        after(1600, () -> nav3Step(app, stage, out, 0));
    }

    private static void nav3Step(Object app, Stage stage, File out, int i) {
        try {
            switch (i) {
                case 0 -> app.getClass().getMethod("showMultiplayerLobby").invoke(app);
                case 1 -> app.getClass().getMethod("goBack").invoke(app);
                case 2 -> app.getClass().getMethod("showSettingsLog").invoke(app);
                case 3 -> app.getClass().getMethod("goBack").invoke(app);
                default -> { }
            }
        } catch (Throwable t) {
            System.err.println("[navprobe3] step" + i + " 失败: " + t);
        }
        after(1400, () -> {
            reportNav(app, "t" + i);
            if (i >= 3) {
                after(300, Platform::exit);
                return;
            }
            nav3Step(app, stage, out, i + 1);
        });
    }

    /**
     * 导航栏悬停展开的掉帧测量：下载中心 vs 主页各跑三轮展开/收起，
     * 用 AnimationTimer 记录相邻两帧间隔（ms），打印 p50 / p95 / 最大 / 超 20ms 帧数。
     */
    private static void runNavPerf(Object app, Stage stage, File out) {
        after(1500, () -> {
            try {
                app.getClass().getMethod("showDownload").invoke(app);
            } catch (Exception e) {
                System.err.println("[navperf] showDownload 失败: " + e);
            }
            after(1600, () -> measureNavToggle(app, "download", () -> {
                try {
                    app.getClass().getMethod("showHome").invoke(app);
                } catch (Exception e) {
                    System.err.println("[navperf] showHome 失败: " + e);
                }
                after(1600, () -> measureNavToggle(app, "home", () -> after(300, Platform::exit)));
            }));
        });
    }

    private static void measureNavToggle(Object app, String tag, Runnable done) {
        List<Double> gaps = new ArrayList<>();
        long[] last = {0L};
        AnimationTimer timer = new AnimationTimer() {
            @Override
            public void handle(long now) {
                if (last[0] != 0L) gaps.add((now - last[0]) / 1_000_000.0);
                last[0] = now;
            }
        };
        timer.start();
        Timeline drive = new Timeline(
                new KeyFrame(Duration.millis(1), e -> toggleNav(app, true)),
                new KeyFrame(Duration.millis(500), e -> toggleNav(app, false)),
                new KeyFrame(Duration.millis(700), e -> toggleNav(app, true)),
                new KeyFrame(Duration.millis(1200), e -> toggleNav(app, false)),
                new KeyFrame(Duration.millis(1400), e -> toggleNav(app, true)),
                new KeyFrame(Duration.millis(1900), e -> toggleNav(app, false)));
        drive.play();
        after(2300, () -> {
            timer.stop();
            if (gaps.isEmpty()) {
                System.out.println("[navperf] " + tag + " 无帧数据");
                done.run();
                return;
            }
            List<Double> sorted = new ArrayList<>(gaps);
            sorted.sort(null);
            double p50 = sorted.get((int) Math.floor(sorted.size() * 0.5));
            double p95 = sorted.get(Math.min(sorted.size() - 1, (int) Math.floor(sorted.size() * 0.95)));
            double max = sorted.get(sorted.size() - 1);
            long over20 = sorted.stream().filter(g -> g > 20.0).count();
            long over33 = sorted.stream().filter(g -> g > 33.0).count();
            System.out.println(String.format(Locale.ROOT,
                    "[navperf] %s frames=%d p50=%.1fms p95=%.1fms max=%.1fms over20=%d over33=%d",
                    tag, sorted.size(), p50, p95, max, over20, over33));
            done.run();
        });
    }

    private static void toggleNav(Object app, boolean open) {
        try {
            Method m = app.getClass().getDeclaredMethod("setNavExpanded", boolean.class);
            m.setAccessible(true);
            m.invoke(app, open);
        } catch (Throwable t) {
            System.err.println("[navperf] setNavExpanded(" + open + ") 失败: " + t);
        }
    }

    /**
     * 下载进度洪泛下的掉帧测量：模拟 Http 每 8KB 回调一次进度（1 万次），
     * 同期驱动导航展开 / 收起，比较「无洪泛」与「有洪泛」两种帧间隔。
     */
    private static void runNavFlood(Object app, Stage stage, File out) {
        after(1500, () -> {
            try {
                app.getClass().getMethod("showDownload").invoke(app);
            } catch (Exception e) {
                System.err.println("[navflood] showDownload 失败: " + e);
            }
            after(1600, () -> measureNavToggle(app, "download-quiet", () -> {
                Thread flood = new Thread(() -> {
                    Object sink = null;
                    try {
                        Object view = field(app, "downloadView");
                        sink = field(view, "sink");
                        Method m = sink.getClass().getMethod("progress", double.class);
                        for (int i = 0; i < 12000; i++) {
                            m.invoke(sink, (i % 100) / 100.0);
                            Thread.sleep(1);
                        }
                    } catch (Throwable t) {
                        System.err.println("[navflood] 进度洪泛失败: " + t);
                    }
                }, "navflood-progress");
                flood.setDaemon(true);
                flood.start();
                after(200, () -> measureNavToggle(app, "download-flood", () -> {
                    try {
                        flood.interrupt();
                    } catch (Exception ignored) {
                    }
                    after(300, Platform::exit);
                }));
            }));
        });
    }

    /** 整合包页签静置 6s（等图片下载完）后连测 3 轮，排除图片异步到达造成的偶发大帧。 */
    private static void runNavPerf3(Object app, Stage stage, File out) {
        after(1500, () -> {
            try {
                app.getClass().getMethod("showDownload").invoke(app);
            } catch (Exception e) {
                System.err.println("[navperf3] showDownload 失败: " + e);
            }
            after(1200, () -> {
                try {
                    javafx.scene.control.TabPane tp = (javafx.scene.control.TabPane)
                            field(field(app, "downloadView"), "tabs");
                    tp.getSelectionModel().select(5);
                } catch (Throwable t) {
                    System.err.println("[navperf3] 切页签失败: " + t);
                }
                after(6000, () -> round(app, 1));
            });
        });
    }

    private static void round(Object app, int n) {
        if (n > 3) {
            after(200, Platform::exit);
            return;
        }
        measureNavToggle(app, "r" + n, () -> after(700, () -> round(app, n + 1)));
    }

    /** 快速进出（抖动）自检：动画未结束就反向，检查最终是否停在正确位置、无残留平移。 */
    private static void runNavJitter(Object app, Stage stage, File out) {
        after(1500, () -> {
            try {
                app.getClass().getMethod("showDownload").invoke(app);
            } catch (Exception e) {
                System.err.println("[navjitter] showDownload 失败: " + e);
            }
            after(2200, () -> {
                toggleNav(app, true);
                after(50, () -> toggleNav(app, false));
                after(100, () -> toggleNav(app, true));
                after(150, () -> toggleNav(app, false));
                after(190, () -> toggleNav(app, true));
                after(600, () -> {
                    printNavGeometry(app, "jitter-expanded-final");
                    snap(stage, new File(out, "navjitter-01-expanded.png"));
                    toggleNav(app, false);
                });
                after(1200, () -> {
                    printNavGeometry(app, "jitter-collapsed-final");
                    snap(stage, new File(out, "navjitter-02-collapsed.png"));
                    after(200, Platform::exit);
                });
            });
        });
    }

    /** 打印导航宽度 / 内容区左避让 / 内容平移量，验证 content 左边缘始终贴着导航右边缘。 */
    private static void printNavGeometry(Object app, String tag) {
        try {
            javafx.scene.layout.Region content = (javafx.scene.layout.Region) field(app, "content");
            javafx.beans.value.ObservableValue<?> navW =
                    (javafx.beans.value.ObservableValue<?>) field(app, "navWidth");
            double pad = content.getPadding() == null ? 0 : content.getPadding().getLeft();
            System.out.println("[navgeo] " + tag
                    + " navW=" + String.format(java.util.Locale.ROOT, "%.1f", ((Number) navW.getValue()).doubleValue())
                    + " padLeft=" + String.format(java.util.Locale.ROOT, "%.1f", pad)
                    + " translateX=" + String.format(java.util.Locale.ROOT, "%.1f", content.getTranslateX())
                    + " visualLeft=" + String.format(java.util.Locale.ROOT, "%.1f", pad + content.getTranslateX())
                    + " w=" + String.format(java.util.Locale.ROOT, "%.1f", content.getLayoutBounds().getWidth()));
        } catch (Throwable t) {
            System.err.println("[navgeo] " + tag + " 读取失败: " + t);
        }
    }

    /** 动画中间帧自检：截展开中、展开完成、收起中、收起完成四张，检查内容区是否跳变/缺块。 */
    private static void runNavMid(Object app, Stage stage, File out) {
        after(1500, () -> {
            try {
                app.getClass().getMethod("showDownload").invoke(app);
            } catch (Exception e) {
                System.err.println("[navmid] showDownload 失败: " + e);
            }
            after(2200, () -> {
                try {
                    Object view = field(app, "downloadView");
                    javafx.scene.control.TabPane tp =
                            (javafx.scene.control.TabPane) field(view, "tabs");
                    tp.getSelectionModel().select(5);
                } catch (Throwable t) {
                    System.err.println("[navmid] 切整合包页签失败: " + t);
                }
                after(1200, () -> {
                    toggleNav(app, true);
                    for (int ms : new int[]{0, 20, 40, 60, 80, 100, 120, 140, 200, 400}) {
                        after(ms, () -> printNavGeometry(app, "expand@" + ms));
                    }
                    after(80, () -> snap(stage, new File(out, "navmid-01-expanding.png")));
                    after(420, () -> snap(stage, new File(out, "navmid-02-expanded.png")));
                    after(520, () -> toggleNav(app, false));
                    after(600, () -> snap(stage, new File(out, "navmid-03-collapsing.png")));
                    after(940, () -> {
                        snap(stage, new File(out, "navmid-04-collapsed.png"));
                        after(200, Platform::exit);
                    });
                });
            });
        });
    }

    /** 逐页签测量：下载中心 6 个页签分别切过去，各自测一轮导航展开/收起的帧间隔。 */
    private static void runNavPerf2(Object app, Stage stage, File out) {
        after(1500, () -> {
            try {
                app.getClass().getMethod("showDownload").invoke(app);
            } catch (Exception e) {
                System.err.println("[navperf2] showDownload 失败: " + e);
            }
            after(2000, () -> tabStep(app, 0));
        });
    }

    private static void tabStep(Object app, int idx) {
        final Object[] tabsHolder = {null};
        try {
            Object view = field(app, "downloadView");
            tabsHolder[0] = field(view, "tabs");
            javafx.scene.control.TabPane tp = (javafx.scene.control.TabPane) tabsHolder[0];
            if (idx < tp.getTabs().size()) {
                tp.getSelectionModel().select(idx);
            }
        } catch (Throwable t) {
            System.err.println("[navperf2] 切页签 " + idx + " 失败: " + t);
        }
        String tag = "tab" + idx;
        after(1200, () -> measureNavToggle(app, tag, () -> {
            int next = idx + 1;
            int count = 1;
            if (tabsHolder[0] instanceof javafx.scene.control.TabPane tp) {
                count = tp.getTabs().size();
            }
            if (next >= count) {
                after(200, Platform::exit);
            } else {
                tabStep(app, next);
            }
        }));
    }

    /**
     * 「皮肤编辑器」入口自检：编辑器页面已改为用系统浏览器打开，启动器侧只负责
     * ① 把页面原字节释放到本地磁盘 ② 第 4 张卡弹用法说明。
     *
     * <p>这里校验：资源字节数（必须与上游 282420 字节一致）、页面释放可用、「更多」页第 4 张卡在位。
     * 不在这里点卡片：弹窗是模态 {@code showAndWait}，在自检的定时回调里点会撞上
     * JavaFX「animation/layout processing 期间禁止 showAndWait」的限制；真机鼠标点击不受影响。
     */
    private static void runSkinEditor(Object app, Stage stage, File out) {
        after(1500, () -> {
            stage.setWidth(1233);
            stage.setHeight(794);
            try {
                app.getClass().getMethod("showMore").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开更多页失败: " + t);
            }
            after(1500, () -> {
                System.out.println("[uishot] skinedit resourceBytes=" + SkinEditorView.resourceBytes()
                        + " expect=282420");
                try {
                    File page = SkinEditorView.extractTo(out);
                    System.out.println("[uishot] skinedit extract=" + page.getAbsolutePath()
                            + " bytes=" + page.length() + " ok=" + (page.length() == 282420L));
                } catch (Exception e) {
                    System.out.println("[uishot] skinedit extract 失败: " + e);
                }
                snap(stage, new File(out, "01-more-card.png"));
                System.out.println("[uishot] done -> " + out.getAbsolutePath());
                if (System.getProperty("jwh.uishot.hold") != null) {
                    System.out.println("[uishot] hold: 窗口保留，等待外部截屏");
                } else {
                    after(300, Platform::exit);
                }
            });
        });
    }

    /** 打印鸣谢页滚动诊断；内容高于视口时滚到底并返回 true。 */
    private static boolean scrollThanksToBottom(Object app) {
        Object tv = field(app, "thanksView");
        Object scroll = tv == null ? null : field(tv, "scroll");
        if (!(scroll instanceof ScrollPane sp) || sp.getContent() == null) return false;
        double contentH = sp.getContent().getBoundsInLocal().getHeight();
        double viewH = sp.getViewportBounds().getHeight();
        System.out.printf(Locale.ROOT, "[uishot] thanks contentH=%.1f viewportH=%.1f viewportW=%.1f%n",
                contentH, viewH, sp.getViewportBounds().getWidth());
        if (contentH <= viewH + 1) return false;
        sp.setVvalue(1);
        return true;
    }

    /** 在「更多」页里按文字找入口卡（VBox：图标 + 文字 Label）并派发一次点击。 */
    private static boolean fireCardByLabel(Stage stage, String text) {
        javafx.scene.Scene scene = stage.getScene();
        if (scene == null) return false;
        java.util.List<javafx.scene.Node> all = new java.util.ArrayList<>();
        collectNodes(scene.getRoot(), all);
        for (javafx.scene.Node n : all) {
            if (!(n instanceof javafx.scene.layout.VBox v) || v.getChildren().isEmpty()) continue;
            javafx.scene.Node last = v.getChildren().get(v.getChildren().size() - 1);
            if (last instanceof javafx.scene.control.Label l && text.equals(l.getText())) {
                fireClick(v);
                return true;
            }
        }
        return false;
    }

    /** 设置页：切到设置页后依次截四个标签，并打印内容高度 / 视口高度。 */
    private static void runSettings(Object app, Stage stage, File out) {        after(1500, () -> {
            try {
                app.getClass().getMethod("showSettings").invoke(app);
            } catch (Throwable t) {
                System.err.println("[uishot] 打开设置页失败: " + t);
            }
            after(1200, () -> shotTab(app, stage, out, 0));
        });
    }

    private static void shotTab(Object app, Stage stage, File out, int idx) {
        Object sv = field(app, "settingsView");
        if (sv == null) {
            System.err.println("[uishot] settingsView 为空");
            Platform.exit();
            return;
        }
        try {
            Method m = sv.getClass().getDeclaredMethod("switchTab", int.class);
            m.setAccessible(true);
            m.invoke(sv, idx);
        } catch (Throwable t) {
            System.err.println("[uishot] 切换标签失败 idx=" + idx + ": " + t);
        }
        after(700, () -> {
            double wantV = -1;
            try {
                wantV = Double.parseDouble(System.getProperty("jwh.uishot.vvalue", "-1"));
            } catch (Exception ignored) {
            }
            try {
                Object scrollObj = sv.getClass().getMethod("contentScroll").invoke(sv);
                if (scrollObj instanceof ScrollPane sp) {
                    double contentH = sp.getContent() == null ? -1 : sp.getContent().getBoundsInLocal().getHeight();
                    double viewH = sp.getViewportBounds().getHeight();
                    String vbar = sp.getVbarPolicy().toString();
                    System.out.printf(Locale.ROOT, "[uishot] tab=%d contentH=%.1f viewportH=%.1f vbar=%s scrollable=%s%n",
                            idx, contentH, viewH, vbar, contentH > viewH + 1);
                    if (wantV >= 0) sp.setVvalue(Math.min(1, wantV));
                }
            } catch (Throwable t) {
                System.err.println("[uishot] 读取滚动诊断失败: " + t);
            }
            after(wantV >= 0 ? 500 : 0, () -> {
                snap(stage, new File(out, String.format(Locale.ROOT, "%d-settings-%d.png", 10 + idx, idx)));
                if (idx < 3) {
                    shotTab(app, stage, out, idx + 1);
                } else {
                    System.out.println("[uishot] done -> " + out.getAbsolutePath());
                    after(400, Platform::exit);
                }
            });
        });
    }

    private static void after(double millis, Runnable r) {
        PauseTransition p = new PauseTransition(Duration.millis(millis));
        p.setOnFinished(e -> {
            try {
                r.run();
            } catch (Throwable t) {
                System.err.println("[uishot] " + t);
            }
        });
        p.play();
    }

    private static Object field(Object owner, String name) {
        Class<?> c = owner.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(owner);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /** 把整个 Scene 画成 PNG。 */
    /** 把建房弹窗切到「密码房」，用于检查密码行展开后的排版。 */
    private static void togglePasswordInDialog(Stage main) {
        for (javafx.stage.Window w : javafx.stage.Window.getWindows()) {
            if (w instanceof Stage s && s != main && s.isShowing() && s.getScene() != null) {
                for (javafx.scene.Node n : s.getScene().getRoot().lookupAll(".toggle-button")) {
                    if (n instanceof javafx.scene.control.ToggleButton tb && "密码房".equals(tb.getText())) {
                        tb.fire();
                        return;
                    }
                }
            }
        }
    }

    /** 弹窗是独立透明 Stage，主窗口 snap 拍不到；这里找当前显示的非主窗口单独截，保留透明边。 */
    /** 在自绘弹窗里按按钮文字点一下（截图第二步 / 回退用）。 */
    private static void fireDialogButton(Stage main, String text) {
        for (javafx.stage.Window w : javafx.stage.Window.getWindows()) {
            if (!(w instanceof Stage) || w == main || !w.isShowing() || w.getScene() == null) continue;
            for (javafx.scene.Node n : w.getScene().getRoot().lookupAll("*")) {
                if (n instanceof javafx.scene.control.Button b && text.equals(b.getText()) && !b.isDisabled()) {
                    b.fire();
                    return;
                }
                if (n instanceof javafx.scene.control.ToggleButton tb && text.equals(tb.getText()) && !tb.isDisabled()) {
                    tb.fire();
                    return;
                }
            }
        }
        System.err.println("[uishot] 没找到弹窗按钮: " + text);
    }

    private static void snapDialog(Stage main, File file) {
        for (javafx.stage.Window w : javafx.stage.Window.getWindows()) {
            if (w instanceof Stage s && s != main && s.isShowing() && s.getScene() != null) {
                snap(s, file);
                return;
            }
        }
        System.err.println("[uishot] 没找到弹窗，跳过 " + file.getName());
    }

    private static void snap(Stage stage, File file) {
        try {
            if (stage == null) {
                System.err.println("[uishot] 窗口不存在，跳过 " + file.getName());
                return;
            }
            Scene scene = stage.getScene();
            if (scene == null) {
                System.err.println("[uishot] scene 为空，跳过 " + file.getName());
                return;
            }
            int w = (int) Math.round(scene.getWidth());
            int h = (int) Math.round(scene.getHeight());
            if (w <= 0 || h <= 0) {
                System.err.println("[uishot] scene 尺寸异常 " + w + "x" + h);
                return;
            }
            WritableImage img = new WritableImage(w, h);
            scene.snapshot(img);
            PixelReader pr = img.getPixelReader();
            BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            int[] row = new int[w];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    row[x] = pr.getArgb(x, y);
                }
                bi.setRGB(0, y, w, 1, row, 0, w);
            }
            boolean ok = javax.imageio.ImageIO.write(bi, "png", file);
            System.out.println(String.format(Locale.ROOT, "[uishot] %s %dx%d ok=%s", file.getName(), w, h, ok));
        } catch (Throwable t) {
            System.err.println("[uishot] 截图失败 " + file.getName() + ": " + t);
        }
    }

    /** 单独截某个节点（用于对照 scene.snapshot 与 WebView 自身渲染是否一致）。 */
    private static void snapNode(Node node, File file) {
        try {
            javafx.scene.image.WritableImage img = node.snapshot(null, null);
            int w = (int) img.getWidth();
            int h = (int) img.getHeight();
            java.awt.image.BufferedImage bi = new java.awt.image.BufferedImage(w, h,
                    java.awt.image.BufferedImage.TYPE_INT_ARGB);
            javafx.scene.image.PixelReader pr = img.getPixelReader();
            int[] row = new int[w];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    row[x] = pr.getArgb(x, y);
                }
                bi.setRGB(0, y, w, 1, row, 0, w);
            }
            boolean ok = javax.imageio.ImageIO.write(bi, "png", file);
            System.out.println(String.format(Locale.ROOT, "[uishot] %s %dx%d ok=%s", file.getName(), w, h, ok));
        } catch (Throwable t) {
            System.err.println("[uishot] 节点截图失败 " + file.getName() + ": " + t);
        }
    }
}
