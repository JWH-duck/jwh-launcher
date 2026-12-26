package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import javafx.geometry.Insets;
import javafx.scene.control.Label;
import javafx.scene.layout.VBox;

import java.awt.Desktop;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * 「更多」页第四张卡：皮肤编辑器入口。
 *
 * <p>编辑器本身是开发组提供的网页版高清皮肤编辑器（128×128 双层 UV、Steve 粗手臂/Alex
 * 细手臂、模板底图、3D 直接上色、导出 64×64/128×128 PNG），按「原封不动」的要求，页面文件
 * 一个字节都不改，只由启动器释放到本地并用系统浏览器打开。
 *
 * <p>为什么不用内嵌 WebView：实测同一张账号皮肤，在 Chromium 里被正确识别为 Alex 细手臂、
 * 3D 预览正常；在 JavaFX WebView 里 PNG 解码出的像素与源文件不一致（不透明像素数偏多），
 * 手臂粗细被判错、贴图错位，3D 人物碎成色块。属于 WebView 的图片解码与像素读取差异，
 * 页面本身没问题，改用系统浏览器后 3D 预览恢复正常。
 *
 * <p>页面里的「导出」按钮走浏览器下载；导出的 PNG 回到启动器「皮肤库」导入即可应用到当前账号。
 */
public final class SkinEditorView {

    /** 编辑器页面在 jar 里的资源路径。 */
    private static final String RES = "/web/skineditor/index.html";
    /** 上游原始文件字节数，用来识别资源是否被改动。 */
    private static final long EXPECT_BYTES = 282420L;

    private SkinEditorView() {
    }

    /** 编辑器页面在磁盘上的位置：{@code %APPDATA%\JWH-Launcher\skineditor\index.html}。 */
    public static Path pageFile() {
        String appData = System.getenv("APPDATA");
        Path base = (appData == null || appData.isBlank())
                ? Path.of(System.getProperty("user.home"), ".jwh-launcher")
                : Path.of(appData, "JWH-Launcher");
        return base.resolve("skineditor").resolve("index.html");
    }

    /**
     * 把页面从 jar 释放到本地磁盘。内容与 jar 内资源完全一致（逐字节复制）。
     *
     * @return 释放后的页面文件
     */
    public static Path extractPage() throws Exception {
        Path out = pageFile();
        Files.createDirectories(out.getParent());
        byte[] bytes;
        try (InputStream in = SkinEditorView.class.getResourceAsStream(RES)) {
            if (in == null) throw new IllegalStateException("缺少编辑器资源 " + RES);
            bytes = in.readAllBytes();
        }
        // 已有同尺寸同内容的副本就不重写，避免每次点击都触碰磁盘
        if (Files.exists(out) && Files.size(out) == bytes.length) {
            byte[] old = Files.readAllBytes(out);
            if (java.util.Arrays.equals(old, bytes)) return out;
        }
        try (OutputStream os = Files.newOutputStream(out)) {
            os.write(bytes);
        }
        return out;
    }

    /** 释放页面并用系统默认浏览器打开；返回实际打开的页面文件。 */
    public static Path openInBrowser() throws Exception {
        Path page = extractPage();
        long size = Files.size(page);
        if (EXPECT_BYTES > 0 && size != EXPECT_BYTES) {
            System.out.println("[skineditor] 提示：页面大小 " + size + " 字节，与上游 " + EXPECT_BYTES + " 字节不同");
        }
        System.out.println("[skineditor] 打开 " + page + " (" + size + " 字节)");
        URI uri = page.toUri();
        boolean opened = false;
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(uri);
                opened = true;
            }
        } catch (Exception e) {
            System.out.println("[skineditor] Desktop.browse 失败：" + e);
        }
        if (!opened) {
            // 兜底：走 ShellExecute，等价于资源管理器里双击 html
            ProcessBuilder pb = new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler",
                    page.toAbsolutePath().toString());
            pb.redirectErrorStream(true);
            pb.start();
        }
        return page;
    }

    /** 入口：先说明用法，再打开浏览器。 */
    public static void open(LauncherApp app) {
        VBox body = new VBox(10);
        body.setPadding(new Insets(14, 2, 2, 2));
        body.getChildren().addAll(
                line("高清皮肤编辑器会用系统浏览器打开（128×128 双层 UV，Steve / Alex 两种手臂）。"),
                line("① 在编辑器里画好皮肤，或先「导入 PNG」把现有皮肤拖进来改。"),
                line("② 点编辑器里的「导出 64×64」保存到下载文件夹。"),
                line("③ 回到启动器「皮肤库 → 导入皮肤」，选中刚导出的 PNG 即可应用到当前账号。"));
        JwhDialog<String> dlg = new JwhDialog<>("皮肤编辑器", body, List.of(
                new JwhDialog.ButtonDef<>("在浏览器打开", "open", false),
                new JwhDialog.ButtonDef<>("取消", null, true)));
        if (!"open".equals(dlg.showAndWait())) return;
        try {
            Path page = openInBrowser();
            if (app != null) app.showToast("已在浏览器打开皮肤编辑器：" + page.getFileName());
        } catch (Exception e) {
            Ui.error("皮肤编辑器打开失败", e);
        }
    }

    private static Label line(String text) {
        Label l = new Label(text);
        l.setWrapText(true);
        l.setStyle("-fx-font-size:13px; -fx-text-fill:#d8cde4;");
        l.setMaxWidth(470);
        return l;
    }

    /** 供自检/排查使用：资源的字节数。 */
    public static long resourceBytes() {
        try (InputStream in = SkinEditorView.class.getResourceAsStream(RES)) {
            return in == null ? -1 : in.readAllBytes().length;
        } catch (Exception e) {
            return -1;
        }
    }

    /** 供自检使用：把页面释放到指定目录（不打开浏览器）。 */
    public static File extractTo(File dir) throws Exception {
        Files.createDirectories(dir.toPath());
        Path dst = dir.toPath().resolve("index.html");
        try (InputStream in = SkinEditorView.class.getResourceAsStream(RES)) {
            if (in == null) throw new IllegalStateException("缺少编辑器资源 " + RES);
            Files.copy(in, dst, StandardCopyOption.REPLACE_EXISTING);
        }
        return dst.toFile();
    }
}
