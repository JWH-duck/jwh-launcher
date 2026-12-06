package com.jwh.launcher.util;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 启动前的深度完整性校验。
 *
 * <p>以前的检查只做「文件在不在、大小对不对」。实测在出现文件系统损坏的磁盘上，
 * 会出现「长度完全正确、内容整体错位」的 jar 与资源文件：大小对得上，下载器直接跳过，
 * 启动器也放行，游戏最终在 ClassFormatError: Invalid pc in LineNumberTable
 * 或 Could not load image: Corrupt PNG 处崩溃，退出码 1，用户只看到一句
 * 「未检测到明显的 Mod 依赖问题」。</p>
 *
 * <p>这里补两层真正按内容校验的检查：jar 完整读一遍 ZIP 全部条目比对大小与 CRC；
 * assets 的对象文件名就是内容的 SHA-1，直接按 SHA-1 比对。</p>
 *
 * <p>结果按「路径 + 大小 + 修改时间」缓存到 integrity-cache.json，
 * 文件没动过就不会重复读盘，第二次启动不会变慢。</p>
 */
public final class IntegrityGuard {

    private IntegrityGuard() {
    }

    /**
     * 文件系统层面读不出来（WinError 1392「文件或目录损坏且无法读取」等）。
     * 这类问题不是内容错位，重新下载也修不好，必须先修磁盘，所以单独区分出来。
     */
    public static class UnreadableException extends IOException {
        public UnreadableException(Path path, IOException cause) {
            super(path.toString(), cause);
        }
    }

    /** 完整读一遍 jar 的全部条目并校验 CRC；内容错位 / 中央目录损坏都返回 false。 */
    public static boolean jarContentOk(Path jar) throws IOException {
        byte[] buf = new byte[65536];
        CRC32 crc = new CRC32();
        try (InputStream raw = Files.newInputStream(jar);
             ZipInputStream zin = new ZipInputStream(raw)) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                crc.reset();
                long n = 0;
                int r;
                while ((r = zin.read(buf)) > 0) {
                    crc.update(buf, 0, r);
                    n += r;
                }
                if (e.getSize() >= 0 && n != e.getSize()) return false;
                if (e.getCrc() >= 0 && crc.getValue() != e.getCrc()) return false;
            }
        } catch (java.util.zip.ZipException ze) {
            return false;
        } catch (IOException io) {
            throw new UnreadableException(jar, io);
        }
        return true;
    }

    /** 文件内容的 SHA-1 是否等于期望值（十六进制，忽略大小写）。 */
    public static boolean sha1Matches(Path file, String expectedHex) throws IOException {
        if (expectedHex == null || expectedHex.isBlank()) return false;
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-1");
        } catch (Exception e) {
            return false;
        }
        byte[] buf = new byte[65536];
        try (InputStream in = Files.newInputStream(file)) {
            int r;
            while ((r = in.read(buf)) > 0) md.update(buf, 0, r);
        } catch (IOException io) {
            throw new UnreadableException(file, io);
        }
        StringBuilder sb = new StringBuilder(40);
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString().equalsIgnoreCase(expectedHex);
    }

    /** 把异常链最底层的原因压成一行短文本，用于提示用户。 */
    public static String rootMessage(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        String m = c.getMessage();
        if (m == null || m.isBlank()) m = c.getClass().getSimpleName();
        m = m.replace('\n', ' ').strip();
        return m.length() > 140 ? m.substring(0, 140) + "…" : m;
    }

    /** 校验结果缓存：命中「大小+修改时间」且上次完好，就不再读盘。 */
    public static final class Cache {

        private final Path file;
        private JSONObject data;
        private boolean dirty;

        private Cache(Path file) {
            this.file = file;
            this.data = new JSONObject();
            if (file != null && Files.isRegularFile(file)) {
                try {
                    this.data = new JSONObject(Files.readString(file, StandardCharsets.UTF_8));
                } catch (Exception ignored) {
                    this.data = new JSONObject();
                }
            }
        }

        public static Cache at(Path file) {
            return new Cache(file);
        }

        public boolean knownGood(Path p) {
            JSONObject e = data.optJSONObject(key(p));
            if (e == null) return false;
            try {
                return e.optLong("size") == Files.size(p)
                        && e.optLong("mtime") == Files.getLastModifiedTime(p).toMillis()
                        && e.optBoolean("ok", false);
            } catch (IOException ex) {
                return false;
            }
        }

        public void record(Path p, boolean ok) {
            try {
                JSONObject e = new JSONObject();
                e.put("size", Files.size(p));
                e.put("mtime", Files.getLastModifiedTime(p).toMillis());
                e.put("ok", ok);
                data.put(key(p), e);
                dirty = true;
            } catch (IOException ignored) {
            }
        }

        public void forget(Path p) {
            data.remove(key(p));
            dirty = true;
        }

        public void save() {
            if (!dirty || file == null) return;
            try {
                Files.createDirectories(file.getParent());
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.writeString(tmp, data.toString(), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
                dirty = false;
            } catch (Exception ignored) {
            }
        }

        private static String key(Path p) {
            try {
                return p.toAbsolutePath().normalize().toString().toLowerCase();
            } catch (Exception e) {
                return p.toString();
            }
        }
    }
}