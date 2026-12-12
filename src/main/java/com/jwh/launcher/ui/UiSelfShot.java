package com.jwh.launcher.ui;

import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.event.Event;
import javafx.scene.Scene;
import javafx.scene.control.ScrollPane;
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
        if ("home".equalsIgnoreCase(scene)) {
            runHome(app, stage, out);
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
                    after(4500, () -> {
                        snap(stage, new File(out, "03-room.png"));
                        System.out.println("[uishot] done -> " + out.getAbsolutePath());
                        after(500, Platform::exit);
                    });
                });
            });
        });
    }

    /** 主页：界面就位后暂停自动轮播，依次截 5 页导览（20-home.png ~ 24-home.png）。 */
    private static void runHome(Object app, Stage stage, File out) {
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
        if (idx > 0) {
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

    /** 设置页：切到设置页后依次截四个标签，并打印内容高度 / 视口高度。 */
    private static void runSettings(Object app, Stage stage, File out) {
        after(1500, () -> {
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
            try {
                Object scrollObj = sv.getClass().getMethod("contentScroll").invoke(sv);
                if (scrollObj instanceof ScrollPane sp) {
                    double contentH = sp.getContent() == null ? -1 : sp.getContent().getBoundsInLocal().getHeight();
                    double viewH = sp.getViewportBounds().getHeight();
                    String vbar = sp.getVbarPolicy().toString();
                    System.out.printf(Locale.ROOT, "[uishot] tab=%d contentH=%.1f viewportH=%.1f vbar=%s scrollable=%s%n",
                            idx, contentH, viewH, vbar, contentH > viewH + 1);
                }
            } catch (Throwable t) {
                System.err.println("[uishot] 读取滚动诊断失败: " + t);
            }
            snap(stage, new File(out, String.format(Locale.ROOT, "%d-settings-%d.png", 10 + idx, idx)));
            if (idx < 3) {
                shotTab(app, stage, out, idx + 1);
            } else {
                System.out.println("[uishot] done -> " + out.getAbsolutePath());
                after(400, Platform::exit);
            }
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
    private static void snap(Stage stage, File file) {
        try {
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
}
