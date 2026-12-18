package com.jwh.launcher.util;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 启动前 Mod jar 体检。
 *
 * <p>Forge 在启动最早期的 {@code ModDirTransformerDiscoverer} 阶段就会把每个 jar 挂成
 * union 文件系统并遍历包目录；只要某个 jar 在那一刻读不完整（写到一半、被其它进程占着、
 * 磁盘/驱动瞬时读错），游戏就会直接抛
 * {@code UnionFileSystem$NoSuchFileException: xaero/hud/minimap/world/connection}
 * 并退出码 1 —— 玩家看到的却是「Java 版本不对」「Mod 冲突」这种误导性提示，
 * 点修复后下次启动又可能好，于是变成反复修复的死循环。</p>
 *
 * <p>这里在拉起 JVM 之前把 mods 下每个 jar 完整读一遍（ZipFile 逐条目读到 EOF，
 * 顺带校验 CRC），读不出来的当场点名。结果按「文件名 + 大小 + 修改时间」缓存在实例目录，
 * 只有新增/改动过的 jar 才会重新读，正常启动不会每次都扫 1GB。</p>
 */
public final class ModJarAudit {

    /** 缓存文件放在实例目录（mods 的上一级）。 */
    private static final String CACHE = ".jwh-modaudit.json";

    /** 体检结论：bad 里是「文件名（原因）」，为空表示全部可读。 */
    public record Report(List<String> bad, int scanned, int reused) {
        public boolean ok() {
            return bad.isEmpty();
        }
    }

    private ModJarAudit() {
    }

    /**
     * 体检 mods 目录。
     *
     * @param log 进度回调（可为 null），只会写「读数 / 复用缓存」这类短句
     */
    public static Report audit(Path modsDir, Consumer<String> log) {
        List<String> bad = new ArrayList<>();
        if (modsDir == null || !Files.isDirectory(modsDir)) return new Report(bad, 0, 0);
        JSONObject cache = loadCache(modsDir);
        JSONObject next = new JSONObject();
        int scanned = 0;
        int reused = 0;
        List<Path> jars = new ArrayList<>();
        try (Stream<Path> s = Files.list(modsDir)) {
            s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar"))
                    .forEach(jars::add);
        } catch (Exception e) {
            // 连目录都列不出来：多半是盘掉线/权限问题，直接报出来比让游戏崩强
            bad.add("mods 目录无法读取（" + rootMessage(e) + "）");
            return new Report(bad, 0, 0);
        }
        jars.sort(java.util.Comparator.comparing(p -> p.getFileName().toString()));
        int shown = 0;
        for (Path jar : jars) {
            String name = jar.getFileName().toString();
            long size;
            long mtime;
            try {
                size = Files.size(jar);
                mtime = Files.getLastModifiedTime(jar).toMillis();
            } catch (Exception e) {
                bad.add(name + "（" + rootMessage(e) + "）");
                continue;
            }
            JSONObject prev = cache.optJSONObject(name);
            if (prev != null && prev.optLong("size", -1) == size
                    && prev.optLong("mtime", -1) == mtime && prev.optBoolean("ok", false)) {
                next.put(name, prev);
                reused++;
                continue;
            }
            scanned++;
            String err = probe(jar);
            if (err != null) {
                // 瞬时读错（磁盘/驱动/安全软件拦截）很常见：隔一小会儿再读一次再定性
                try {
                    Thread.sleep(120);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                err = probe(jar);
            }
            JSONObject rec = new JSONObject();
            rec.put("size", size);
            rec.put("mtime", mtime);
            rec.put("ok", err == null);
            if (err != null) {
                rec.put("err", err);
                bad.add(name + "（" + err + "）");
            }
            next.put(name, rec);
            if (log != null && scanned - shown >= 10) {
                shown = scanned;
                log.accept("[JWH] Mod 文件校验 " + scanned + "/" + jars.size() + "，暂未发现问题");
            }
        }
        saveCache(modsDir, next);
        if (log != null && scanned > 0) {
            log.accept("[JWH] Mod 文件校验完成：新读 " + scanned + " 个，复用缓存 " + reused
                    + " 个，异常 " + bad.size() + " 个");
        }
        return new Report(bad, scanned, reused);
    }

    /** 把一个 jar 从头读到尾（含 CRC 校验）。返回 null 表示可读，否则是原因。 */
    private static String probe(Path jar) {
        byte[] buf = new byte[64 * 1024];
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            int files = 0;
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                try (InputStream in = zf.getInputStream(e)) {
                    while (in.read(buf) >= 0) {
                        // 读完才算校验过 CRC；中途读错会抛异常
                    }
                }
                files++;
            }
            if (files == 0) return "jar 里没有任何文件（0 条目）";
            return null;
        } catch (Throwable t) {
            return rootMessage(t);
        }
    }

    private static JSONObject loadCache(Path modsDir) {
        Path p = modsDir.getParent() == null ? null : modsDir.getParent().resolve(CACHE);
        if (p == null || !Files.isRegularFile(p)) return new JSONObject();
        try {
            return new JSONObject(Files.readString(p, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void saveCache(Path modsDir, JSONObject data) {
        Path p = modsDir.getParent();
        if (p == null) return;
        Path target = p.resolve(CACHE);
        Path tmp = target.resolveSibling(CACHE + ".tmp");
        try {
            Files.writeString(tmp, data.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignored) {
            // 缓存写不进去不影响体检结论，下次重新读一遍而已
        }
    }

    /** 取最内层原因，避免把一长串包装异常塞给玩家。 */
    public static String rootMessage(Throwable t) {
        Throwable c = t;
        String msg = t.getClass().getSimpleName();
        while (c != null) {
            if (c.getMessage() != null && !c.getMessage().isBlank()) msg = c.getMessage().trim();
            c = c.getCause() == c ? null : c.getCause();
        }
        if (msg.length() > 160) msg = msg.substring(0, 160) + "…";
        return msg;
    }
}
