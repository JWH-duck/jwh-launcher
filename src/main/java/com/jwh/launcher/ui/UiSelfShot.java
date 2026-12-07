package com.jwh.launcher.ui;

import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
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
 * 会在启动完成后依次导出：01-lobby.png（联机大厅列表）、02-create.png（顶部创建房间面板），然后自动退出。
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
