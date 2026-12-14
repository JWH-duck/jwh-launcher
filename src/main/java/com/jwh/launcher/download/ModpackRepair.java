package com.jwh.launcher.download;

import com.jwh.launcher.util.Http;
import com.jwh.launcher.util.IntegrityGuard;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 整合包内容完整性校验与修复。
 *
 * <p>导入时把 {@code modrinth.index.json} 原样留在实例目录（{@link #MANIFEST}），
 * 里面每个文件都有清单声明的 SHA-1 与下载地址。这样即使文件已经铺到磁盘、
 * 启动器退出后再回来，也能按内容重新校验并只重下坏掉的那几个文件。</p>
 *
 * <p>只信大小是不够的：实测出现过「长度完全一致、内容字节被改写」的 jar，
 * 旧逻辑会一路放行，直到 Forge 扫描 mods 时才抛
 * {@code UnionFileSystem$NoSuchFileException}。</p>
 */
public final class ModpackRepair {

    /** 实例目录里的整合包清单（复制自包内 modrinth.index.json）。 */
    public static final String MANIFEST = ".jwh-modpack.json";

    private ModpackRepair() {
    }

    /** 写入清单；{@code verified=false} 表示还没做过首次启动前的全量校验。 */
    public static void writeManifest(Path versionDir, JSONObject index) throws IOException {
        JSONObject m = new JSONObject(index.toString());
        m.put("verified", false);
        m.put("manifestVersion", 1);
        save(versionDir, m);
    }

    /**
     * 启动前校验：只有清单存在且尚未通过首次全量校验时才读盘。
     * 校验通过后写 {@code verified=true}，后续启动不再重复全量读 1GB+。
     *
     * @return 校验过的文件数；没有清单或已通过时返回 0
     * @throws IOException 有文件内容损坏 / 无法读取
     */
    public static int verify(Path versionDir, Consumer<String> log) throws IOException {
        JSONObject m = loadChecked(versionDir);
        if (m == null || m.optBoolean("verified", false)) return 0;
        List<Entry> all = entries(versionDir, m);
        int total = 0;
        for (Entry e : all) if (!e.sha1.isBlank()) total++;
        if (total == 0) {
            m.put("verified", true);
            save(versionDir, m);
            return 0;
        }

        List<Entry> broken = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        int checked = 0;
        for (Entry e : all) {
            if (e.sha1.isBlank()) continue;
            checked++;
            try {
                if (!contentOk(e)) broken.add(e);
            } catch (IntegrityGuard.UnreadableException ue) {
                unreadable.add(e.label + "（" + IntegrityGuard.rootMessage(ue) + "）");
            } catch (IOException io) {
                broken.add(e);
            }
            if (log != null && (checked % 25 == 0 || checked == total)) {
                log.accept("校验整合包文件 " + checked + "/" + total);
            }
        }
        if (broken.isEmpty() && unreadable.isEmpty()) {
            m.put("verified", true);
            save(versionDir, m);
            return total;
        }
        throw new IOException(message(broken, unreadable, "请在主页点「修复文件」"));
    }

    /**
     * 按清单逐个重下损坏文件（单线程，避免慢速移动硬盘上并发写再次写坏）。
     *
     * @return 修复的文件数
     * @throws IOException 仍有文件修不好
     */
    public static int repair(Path versionDir, Progress progress) throws IOException {
        JSONObject m = loadChecked(versionDir);
        if (m == null) return 0;
        List<Entry> all = entries(versionDir, m);
        List<Entry> broken = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        for (Entry e : all) {
            if (e.sha1.isBlank()) continue;
            try {
                if (!contentOk(e)) broken.add(e);
            } catch (IntegrityGuard.UnreadableException ue) {
                unreadable.add(e.label + "（" + IntegrityGuard.rootMessage(ue) + "）");
            } catch (IOException io) {
                broken.add(e);
            }
        }
        int total = broken.size();
        int fixed = 0;
        List<String> stuck = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            Entry e = broken.get(i);
            if (progress != null) {
                progress.onProgress("修复整合包文件 " + (i + 1) + "/" + total, i, total);
            }
            // 删不掉说明磁盘层面已经坏了，重下也写不进去；保留原文件并提示修盘
            try {
                Files.deleteIfExists(e.dest);
            } catch (IOException io) {
                stuck.add(e.label + "（无法删除：" + IntegrityGuard.rootMessage(io) + "）");
                continue;
            }
            boolean ok = false;
            String lastUrl = "";
            for (String url : e.urls) {
                if (url == null || url.isBlank()) continue;
                lastUrl = url;
                long t0 = System.currentTimeMillis();
                try {
                    boolean downloaded = Http.download(url, e.dest, null, 5400, e.size);
                    if (downloaded && contentOk(e)) {
                        DownloadLog.ok("repair:" + e.label, url, System.currentTimeMillis() - t0);
                        ok = true;
                        break;
                    }
                    DownloadLog.bad("repair:" + e.label, url, System.currentTimeMillis() - t0,
                            downloaded ? "sha1-mismatch" : "download-failed");
                } catch (Exception ex) {
                    DownloadLog.bad("repair:" + e.label, url, System.currentTimeMillis() - t0,
                            IntegrityGuard.rootMessage(ex));
                }
                try {
                    Files.deleteIfExists(e.dest);
                } catch (IOException ignored) {
                }
            }
            if (ok) {
                fixed++;
            } else {
                stuck.add(e.label + (lastUrl.isBlank() ? "" : "（最后尝试：" + lastUrl + "）"));
            }
        }
        if (progress != null && total > 0) {
            progress.onProgress("整合包文件修复完成 " + fixed + "/" + total, total, total);
        }
        if (stuck.isEmpty()) {
            m.put("verified", true);
            save(versionDir, m);
            return fixed;
        }
        throw new IOException(message(new ArrayList<>(), stuck,
                "自动修复失败，请检查网络后重试；若反复出现请把实例移到内置硬盘"));
    }

    /** 安装/修复已逐个校验通过后调用，避免下次启动再做一次全量 SHA-1。 */
    public static void markVerified(Path versionDir) throws IOException {
        JSONObject m = load(versionDir);
        if (m == null) return;
        m.put("verified", true);
        save(versionDir, m);
    }

    /** 清单是否存在（用于启动前快速判断，不读盘）。 */
    public static boolean hasManifest(Path versionDir) {
        return Files.isRegularFile(versionDir.resolve(MANIFEST));
    }

    private static boolean contentOk(Entry e) throws IOException {
        if (!Files.isRegularFile(e.dest)) return false;
        if (e.size > 0 && Files.size(e.dest) != e.size) return false;
        return IntegrityGuard.sha1Matches(e.dest, e.sha1);
    }

    private static String message(List<Entry> broken, List<String> unreadable, String tail) {
        int n = broken.size() + unreadable.size();
        StringBuilder sb = new StringBuilder("检测到 ").append(n)
                .append(" 个整合包文件内容损坏或缺失（文件大小可能完全正常，但 SHA-1 对不上）：\n");
        int shown = 0;
        for (Entry e : broken) {
            if (shown++ >= 8) break;
            sb.append("· ").append(e.label).append('\n');
        }
        for (String s : unreadable) {
            if (shown++ >= 8) break;
            sb.append("· ").append(s).append('\n');
        }
        if (n > 8) sb.append("· …共 ").append(n).append(" 个\n");
        sb.append("\n这不是 Mod 冲突，是文件内容在磁盘上被写坏了。\n").append(tail);
        return sb.toString();
    }

    private static JSONObject load(Path versionDir) {
        Path p = versionDir.resolve(MANIFEST);
        if (!Files.isRegularFile(p)) return null;
        try {
            return new JSONObject(Files.readString(p, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    /** 清单存在但读不出时直接报错，不能把「清单坏了」当成「没有清单」静默放行。 */
    private static JSONObject loadChecked(Path versionDir) throws IOException {
        Path p = versionDir.resolve(MANIFEST);
        if (!Files.isRegularFile(p)) return null;
        JSONObject m = load(versionDir);
        if (m == null) {
            throw new IOException("整合包清单 .jwh-modpack.json 已损坏，无法校验实例内容，请重新导入该整合包：" + p);
        }
        return m;
    }

    private static void save(Path versionDir, JSONObject m) throws IOException {
        Files.createDirectories(versionDir);
        Path p = versionDir.resolve(MANIFEST);
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
        Files.writeString(tmp, m.toString(), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static List<Entry> entries(Path versionDir, JSONObject m) {
        List<Entry> out = new ArrayList<>();
        JSONArray files = m.optJSONArray("files");
        if (files == null) return out;
        for (int i = 0; i < files.length(); i++) {
            JSONObject fo = files.optJSONObject(i);
            if (fo == null) continue;
            String path = fo.optString("path", "");
            if (path.isBlank()) continue;
            Path dest = versionDir.resolve(path).normalize();
            if (!dest.startsWith(versionDir)) continue;
            JSONObject hashes = fo.optJSONObject("hashes");
            String sha1 = hashes == null ? "" : hashes.optString("sha1", "");
            long size = fo.optLong("fileSize", -1);
            JSONArray dl = fo.optJSONArray("downloads");
            List<String> urls = new ArrayList<>();
            if (dl != null) {
                for (int k = 0; k < dl.length(); k++) {
                    String u = dl.optString(k, "");
                    if (!u.isBlank()) urls.add(u);
                }
            }
            out.add(new Entry(dest, sha1 == null ? "" : sha1.trim(), size, urls,
                    versionDir.relativize(dest).toString().replace('\\', '/')));
        }
        return out;
    }

    private record Entry(Path dest, String sha1, long size, List<String> urls, String label) {
    }

    /** 进度回调（与安装器的 Listener 形状一致，便于直接接 UI）。 */
    public interface Progress {
        void onProgress(String step, int done, int total);
    }
}
