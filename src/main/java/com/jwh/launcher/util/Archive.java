package com.jwh.launcher.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 压缩包访问层：zip 走 JDK 原生实现，7z / rar 走 Windows 自带的 bsdtar（libarchive）。
 *
 * <p>整合包发布方常用 .7z / .rar 打包，只认 zip 会把整包判成"无法识别"。
 * 这里统一成 list / read / extract 三个动作，上层判型与安装不再关心容器格式。</p>
 */
public final class Archive {

    /** 单个条目读取上限，防止误读超大文件把内存打爆。 */
    private static final long MAX_READ = 16L * 1024 * 1024;

    private Archive() {
    }

    /** 是否 zip（按文件头 PK\x03\x04 判断，不看后缀）。 */
    public static boolean isZip(Path file) {
        if (file == null || !Files.isRegularFile(file)) return false;
        try (InputStream in = Files.newInputStream(file)) {
            byte[] b = new byte[4];
            int n = in.readNBytes(b, 0, 4);
            return n == 4 && b[0] == 'P' && b[1] == 'K' && (b[2] == 3 || b[2] == 5 || b[2] == 7);
        } catch (Exception e) {
            return false;
        }
    }

    /** 是否 7z（文件头 7z\xBC\xAF\x27\x1C）。 */
    public static boolean is7z(Path file) {
        return hasMagic(file, new byte[]{0x37, 0x7A, (byte) 0xBC, (byte) 0xAF, 0x27, 0x1C}, 0);
    }

    /** 是否 rar（RAR4：Rar!\x1A\x07\x00；RAR5：Rar!\x1A\x07\x01\x00）。 */
    public static boolean isRar(Path file) {
        if (hasMagic(file, new byte[]{0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00}, 0)) return true;
        return hasMagic(file, new byte[]{0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00}, 0);
    }

    private static boolean hasMagic(Path file, byte[] magic, long skip) {
        if (file == null || !Files.isRegularFile(file)) return false;
        try (InputStream in = Files.newInputStream(file)) {
            in.skipNBytes(skip);
            byte[] b = new byte[magic.length];
            if (in.readNBytes(b, 0, b.length) != b.length) return false;
            for (int i = 0; i < b.length; i++) if (b[i] != magic[i]) return false;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 列出全部条目名（统一 / 分隔）；打不开抛 IOException。目录按相对路径列出。 */
    public static List<String> list(Path file) throws IOException {
        if (Files.isDirectory(file)) return dirList(file);
        if (isZip(file)) {
            try {
                return zipList(file);
            } catch (IOException ignored) {
                // 流式生成 / 中央目录异常的 zip，JDK 严格解析会失败，交给 bsdtar 再试一次
            }
        }
        return tarList(file);
    }

    /** 目录里所有普通文件的相对路径（同样用 / 分隔），用于支持"拖入已解压的整合包文件夹"。 */
    private static List<String> dirList(Path dir) throws IOException {
        List<String> names = new ArrayList<>();
        try (java.util.stream.Stream<Path> s = Files.walk(dir)) {
            s.filter(Files::isRegularFile).forEach(p ->
                    names.add(dir.relativize(p).toString().replace('\\', '/')));
        }
        return names;
    }

    private static List<String> zipList(Path file) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipFile zf = new ZipFile(file.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName().replace('\\', '/');
                if (!n.isEmpty()) names.add(n);
            }
        } catch (IOException e) {
            throw new IOException("压缩包已损坏或不是标准 zip：" + e.getMessage(), e);
        }
        return names;
    }

    private static List<String> tarList(Path file) throws IOException {
        String out = tar("-tf", file);
        List<String> names = new ArrayList<>();
        for (String line : out.split("\r?\n")) {
            String n = line.replace('\\', '/').trim();
            if (!n.isEmpty()) names.add(n);
        }
        return names;
    }

    /** 读取单个条目内容（仅用于清单类小文件）。 */
    public static byte[] read(Path file, String name) throws IOException {
        if (Files.isDirectory(file)) {
            Path p = file.resolve(name).normalize();
            if (!p.startsWith(file) || !Files.isRegularFile(p)) return null;
            if (Files.size(p) > MAX_READ) throw new IOException("条目前瞻过大：" + name);
            return Files.readAllBytes(p);
        }
        if (isZip(file)) {
            try (ZipFile zf = new ZipFile(file.toFile())) {
                ZipEntry e = zf.getEntry(name);
                if (e == null) return null;
                if (e.getSize() > MAX_READ) throw new IOException("条目前瞻过大：" + name);
                try (InputStream in = zf.getInputStream(e)) {
                    return in.readAllBytes();
                }
            } catch (IOException ignored) {
                // 非标准 zip 交给 bsdtar 读
            }
        }
        byte[] data = tarBytes("-xOf", file, name);
        return data == null || data.length == 0 ? null : data;
    }

    /** 解压整个包到目标目录（带路径穿越防护）；传目录则整体复制过去。 */
    public static void extract(Path file, Path target) throws IOException {
        extract(file, target, null);
    }

    /**
     * 同上，并按条目回报进度：progress.accept(已完成条目数, 总条目数)。
     * 7z / rar 走外部解压组件时拿不到逐条进度，只在开始时回 0/total、结束时回 total/total。
     */
    public static void extract(Path file, Path target,
                               java.util.function.BiConsumer<Integer, Integer> progress) throws IOException {
        List<String> names = list(file);
        for (String n : names) {
            if (n.startsWith("/") || n.contains("../") || n.equals("..")) {
                throw new IOException("整合包内含非法路径条目：" + n);
            }
        }
        Files.createDirectories(target);
        int total = names.size();
        if (Files.isDirectory(file)) {
            int done = 0;
            for (String n : names) {
                Path src = file.resolve(n).normalize();
                Path out = target.resolve(n).normalize();
                if (!out.startsWith(target)) throw new IOException("整合包内含非法路径条目：" + n);
                Files.createDirectories(out.getParent());
                Files.copy(src, out, StandardCopyOption.REPLACE_EXISTING);
                if (progress != null) progress.accept(++done, total);
            }
            return;
        }
        if (isZip(file)) {
            try {
                extractZip(file, target, progress);
                return;
            } catch (IOException ignored) {
                // 同上：JDK 解不了的 zip 交给 bsdtar
            }
        }
        if (progress != null && total > 0) progress.accept(0, total);
        tarExtract(file, target);
        if (progress != null && total > 0) progress.accept(total, total);
    }

    private static void tarExtract(Path file, Path target) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(tarExe());
        cmd.add("-xf");
        cmd.add(file.toString());
        cmd.add("-C");
        cmd.add(target.toString());
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String all;
        try (InputStream in = p.getInputStream()) {
            all = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        try {
            if (!p.waitFor(10, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                throw new IOException("解压组件超时");
            }
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("解压被中断", e);
        }
        if (p.exitValue() != 0) {
            String msg = all.isBlank() ? "未知错误" : all.trim().split("\r?\n")[0];
            throw new IOException("解压组件无法读取此压缩包：" + msg);
        }
    }

    private static void extractZip(Path file, Path target,
                                   java.util.function.BiConsumer<Integer, Integer> progress) throws IOException {
        try (ZipFile zf = new ZipFile(file.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            int total = zf.size();
            int done = 0;
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName().replace('\\', '/');
                Path out = target.resolve(n).normalize();
                if (!out.startsWith(target)) throw new IOException("整合包内含非法路径条目：" + n);
                if (e.isDirectory() || n.endsWith("/")) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    try (InputStream in = zf.getInputStream(e)) {
                        Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                if (progress != null) progress.accept(++done, total);
            }
        }
    }

    /** 归档可读性：能列条目就算可读（rar/7z/zip 都会被 bsdtar 兜住）。 */
    public static boolean readable(Path file) {
        try {
            list(file);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------- bsdtar ----------

    private static String tarExe() {
        Path p = Path.of(System.getenv().getOrDefault("SystemRoot", "C:\\Windows"), "System32", "tar.exe");
        return Files.isRegularFile(p) ? p.toString() : "tar";
    }

    private static String tar(String flag, Path file, String... extra) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(tarExe());
        cmd.add(flag);
        cmd.add(file.toString());
        for (String s : extra) cmd.add(s);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(false).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (!p.waitFor(10, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                throw new IOException("解压组件超时");
            }
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("解压被中断", e);
        }
        if (p.exitValue() != 0) {
            String msg = err.isBlank() ? out : err;
            throw new IOException("解压组件无法读取此压缩包：" + msg.trim().split("\r?\n")[0]);
        }
        return out;
    }

    private static byte[] tarBytes(String flag, Path file, String name) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(tarExe());
        cmd.add(flag);
        cmd.add(file.toString());
        cmd.add(name);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(false).start();
        try {
            byte[] data = p.getInputStream().readNBytes((int) MAX_READ);
            String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(5, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                throw new IOException("读取条目超时：" + name);
            }
            if (p.exitValue() != 0) {
                throw new IOException("读取条目失败：" + name + " " + err.trim());
            }
            return data;
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("读取条目被中断", e);
        }
    }
}
