package com.jwh.launcher.game;

import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.download.ArtifactProbe;
import com.jwh.launcher.download.DownloadManager;
import com.jwh.launcher.download.Downloader;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 按官方 installer 内 install_profile.json 的处理器流水线，在本机把 NeoForge 的客户端补丁层
 * （neoforge-&lt;ver&gt;-client.jar）打出来。
 *
 * <p>公开 maven 从来不发这个文件（内含受版权保护的 MC 类），镜像上是 404、官方域在国内又不可达，
 * 所以"下载 client.jar"这条路必然失败或只能拿别的版本顶替。官方安装器真正干的事是：
 * MCP_DATA → MERGE_MAPPING → jarsplitter → AutoRenamingTool → binarypatcher，
 * 把原版 client.jar 剥掉非 MC 类、改名到 SRG 再贴 binpatch，最后落在
 * libraries/net/neoforged/neoforge/&lt;ver&gt;/neoforge-&lt;ver&gt;-client.jar。
 * 这里把同一套处理器自己跑一遍，依赖全走 BMCLAPI，结果版本与请求的加载器严格一致。
 */
final class NeoForgePatcher {

    private static final String SIDE = "client";
    private static final int PROCESSOR_TIMEOUT_SEC = 900;

    private final LauncherConfig config;
    private final GameInstaller owner;
    private final Path libraries;
    private final Path cache;
    private final GameInstaller.InstallListener listener;
    /** 本次补丁层的来源：patched-local（本机现打）/ patched-cache（命中跨实例缓存）。 */
    private String lastSource = "patched-local";
    /** 从当前安装器解压出来的 data/*.lzma 等辅助文件的文件名前辍（按安装器哈希区分，避免跨版本污染）。 */
    private String profilePrefix = "neoforge-profile-";
    /** 重试时置真：忽略磁盘上已有的解压产物，强制重新解压。 */
    private boolean forceExtract = false;

    NeoForgePatcher(LauncherConfig config, GameInstaller owner, GameInstaller.InstallListener listener) {
        this.config = config;
        this.owner = owner;
        this.libraries = config.librariesPath();
        this.cache = config.minecraftPath().resolve("jwh-cache");
        this.listener = listener;
    }

    /** 补丁层的来源，供调用方写下载日志区分"现打"与"命中缓存"。 */
    String sourceLabel() {
        return lastSource;
    }

    /** 生成并返回 client.jar 的最终路径；失败抛异常，由调用方决定是否回退。 */
    Path patch(Path installer, String mcVersion, Path mcJar) throws Exception {
        if (!Files.isRegularFile(mcJar)) {
            throw new IOException("缺少基础版本主程序 " + mcJar.getFileName() + "，请先安装该游戏版本");
        }
        JSONObject profile = new JSONObject(readText(installer, "install_profile.json"));
        Files.createDirectories(cache);
        // 解压产物按安装器自身哈希命名：不同加载器版本的 client.lzma/mappings 不会被互相复用。
        profilePrefix = "neoforge-profile-" + sha1Hex(installer).substring(0, 12) + "-";

        // 跨实例补丁层缓存：同一 (加载器, MC, NeoForm 构建) 的产物只算一次。
        // 装第二份同版本实例时直接复制，省掉处理器流水线（约 11.5s）与补丁依赖预取（约 3.4s）。
        Path cached = cachedClientJar(profile, mcVersion);
        Path cachedSha = cached == null ? null : Path.of(cached + ".sha1");
        Path patchedOut = patchedOutputPath(profile);
        if (cached != null && patchedOut != null && useCachedClient(cached, cachedSha, patchedOut)) {
            lastSource = "patched-cache";
            return patchedOut;
        }

        Map<String, String> data = buildData(profile, installer, mcJar);
        // Mojang 官方映射由我们自己下载（安装器里的 DOWNLOAD_MOJMAPS 走 piston-data，国内不可达）
        Path mojMaps = downloadMojMaps(mcVersion);
        data.put("MOJMAPS", mojMaps.toString());
        ensureParents(data);

        prefetchLibraries(profile);
        try {
            runProcessors(profile, data, installer);
        } catch (Exception first) {
            // 处理器挂在读安装器数据（LZMA/CRC/EOF）上，几乎都是 jwh-cache 里那份解压出来的
            // data/*.lzma 是残次品（上次安装被中断留下的半个文件，旧实现只要文件非空就一直复用）。
            // 这里清掉解压产物、重新解压并强制校验，再完整跑一次；仍失败才把原始错误抛出去。
            if (listener != null) {
                listener.onProgress("补丁处理器失败，重新解压安装器数据后重试", 0, 0);
            }
            forceReextract(profile, installer, mcJar, data, mojMaps);
            try {
                runProcessors(profile, data, installer);
            } catch (Exception second) {
                throw new IOException("补丁处理器失败（重试后仍失败）："
                        + (second.getMessage() == null ? second.toString() : second.getMessage())
                        + "；首次错误：" + (first.getMessage() == null ? first.toString() : first.getMessage()));
            }
        }

        String patched = data.get("PATCHED");
        if (patched == null || patched.isBlank()) {
            throw new IOException("安装器未声明 PATCHED 输出路径");
        }
        Path out = Path.of(patched);
        if (!Files.isRegularFile(out) || Files.size(out) < 1_000_000L) {
            throw new IOException("补丁流水线结束但未生成客户端补丁层：" + out);
        }
        // 处理器 exit=0 也可能写出半个 jar（磁盘满/被中断），落盘前按 ZIP 结构复核
        if (!isClientJar(out)) {
            throw new IOException("补丁流水线生成的客户端补丁层结构校验失败：" + out);
        }
        storeCache(out, cached, cachedSha, mcVersion);
        return out;
    }

    // === 补丁层缓存 ===

    /** 缓存目录：启动器数据目录（%APPDATA%\JWH-Launcher），跨实例共享，不落在某个实例的 mc 里。 */
    private Path patchedCacheDir() {
        String appData = System.getenv("APPDATA");
        Path base = (appData != null && !appData.isBlank())
                ? Path.of(appData).resolve("JWH-Launcher")
                : com.jwh.launcher.config.ConfigManager.configPath().getParent();
        return base.resolve("patched-client");
    }

    /** 从 install_profile 的 PATCHED / MERGED_MAPPINGS 坐标推缓存文件名；解析不到就不启用缓存。 */
    private Path cachedClientJar(JSONObject profile, String mcVersion) {
        String patchedCoord = sideValue(profile.optJSONObject("data") == null
                ? null : profile.optJSONObject("data").opt("PATCHED"));
        if (patchedCoord == null || !patchedCoord.trim().startsWith("[")) return null;
        String[] p = patchedCoord.trim().replace("[", "").replace("]", "").split(":");
        if (p.length < 3) return null;
        String loader = p[2].trim();
        String neoform = neoFormVersion(profile);
        if (loader.isEmpty()) return null;
        String key = "neoforge-" + sanitize(loader) + "-" + sanitize(mcVersion) + "-"
                + sanitize(neoform == null || neoform.isBlank() ? "unknown" : neoform) + "-client.jar";
        return patchedCacheDir().resolve(key);
    }

    /** 安装器 data 里 neoform 坐标的版本号（如 1.21.1-20240808.144430）。 */
    private static String neoFormVersion(JSONObject profile) {
        JSONObject data = profile.optJSONObject("data");
        if (data == null) return null;
        for (String key : data.keySet()) {
            String v = sideValue(data.opt(key));
            if (v == null) continue;
            String t = v.trim();
            if (!t.startsWith("[")) continue;
            String[] p = t.replace("[", "").replace("]", "").split(":");
            if (p.length >= 3 && "neoform".equals(p[1])) return p[2];
        }
        return null;
    }

    /** PATCHED 槽位对应的最终落盘路径（每位安装器都会声明）。 */
    private Path patchedOutputPath(JSONObject profile) {
        JSONObject data = profile.optJSONObject("data");
        if (data == null) return null;
        String raw = sideValue(data.opt("PATCHED"));
        if (raw == null) return null;
        String t = raw.trim();
        if (!t.startsWith("[") || !t.endsWith("]")) return null;
        try {
            return libraries.resolve(relFromCoord(t.substring(1, t.length() - 1))
                    .replace('/', File.separatorChar));
        } catch (Exception e) {
            return null;
        }
    }

    private static String sanitize(String s) {
        return s == null ? "unknown" : s.replaceAll("[^0-9A-Za-z._-]", "_");
    }

    /**
     * 命中缓存则复制到目标路径并复核 SHA-1。
     * 缓存文件缺失、小于 1MB、缺 sidcar 或哈希对不上，都视为未命中（同时清掉坏缓存）。
     */
    private boolean useCachedClient(Path cached, Path cachedSha, Path out) {
        try {
            if (!Files.isRegularFile(cached) || Files.size(cached) < 1_000_000L
                    || cachedSha == null || !Files.isRegularFile(cachedSha)) {
                return false;
            }
            String want = Files.readString(cachedSha, StandardCharsets.UTF_8).trim();
            if (want.isEmpty() || !sha1Matches(cached, want)) {
                Files.deleteIfExists(cached);
                Files.deleteIfExists(cachedSha);
                return false;
            }
            Files.createDirectories(out.getParent());
            Files.copy(cached, out, StandardCopyOption.REPLACE_EXISTING);
            return sha1Matches(out, want);
        } catch (Exception e) {
            return false;
        }
    }

    /** 现打成功后落缓存（先写临时文件再原子改名，避免半个 jar 被下次命中）。 */
    private void storeCache(Path out, Path cached, Path cachedSha, String mcVersion) {
        if (cached == null || cachedSha == null) return;
        try {
            Files.createDirectories(cached.getParent());
            Path tmpJar = Path.of(cached + ".part");
            Path tmpSha = Path.of(cachedSha + ".part");
            Files.copy(out, tmpJar, StandardCopyOption.REPLACE_EXISTING);
            String sha = sha1Hex(tmpJar);
            Files.writeString(tmpSha, sha + "\n", StandardCharsets.UTF_8);
            Files.move(tmpJar, cached, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmpSha, cachedSha, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignored) {
            // 缓存写不进去不影响本次安装结果
        }
    }

    /** 客户端补丁层结构校验：能作为 ZIP 打开，且条目数达到正常量级（21.1 约 1600 条）。 */
    private static boolean isClientJar(Path jar) {
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            return zf.size() > 1000;
        } catch (Exception e) {
            return false;
        }
    }

    private static String sha1Hex(Path f) throws Exception {        MessageDigest md = MessageDigest.getInstance("SHA-1");
        try (InputStream in = Files.newInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // === 数据槽位 ===

    private Map<String, String> buildData(JSONObject profile, Path installer, Path mcJar) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        JSONObject data = profile.optJSONObject("data");
        if (data == null) throw new IOException("安装器内 install_profile 缺少 data 段");
        for (String key : data.keySet()) {
            String raw = sideValue(data.opt(key));
            if (raw == null || raw.isBlank()) continue;
            out.put(key, resolveToken(raw, installer, mcJar));
        }
        out.put("SIDE", SIDE);
        out.put("MINECRAFT_JAR", mcJar.toString());
        out.put("INSTALLER", installer.toString());
        out.put("ROOT", config.minecraftPath().toString());
        return out;
    }

    /** data 里的一项可能是纯字符串，也可能是 {"client": "...", "server": "..."}。 */
    private static String sideValue(Object v) {
        if (v instanceof String s) return s;
        if (v instanceof JSONObject o) {
            String c = o.optString("client", "");
            if (!c.isBlank()) return c;
            String d = o.optString("server", "");
            if (!d.isBlank()) return d;
        }
        return null;
    }

    /**
     * 解析占位符：{ROOT} / {MINECRAFT_JAR} / {INSTALLER} / {SIDE} / {其它 data 键}；
     * [group:artifact:version:classifier@ext] 换成 libraries 下的相对路径；
     * 以 / 开头的（如 /data/client.lzma）从安装器 jar 里释放到缓存目录。
     */
    private String resolveToken(String raw, Path installer, Path mcJar) throws IOException {
        String s = raw.trim();
        if (s.startsWith("[") && s.endsWith("]")) {
            return libraries.resolve(relFromCoord(s.substring(1, s.length() - 1)))
                    .toString();
        }
        s = s.replace("{ROOT}", config.minecraftPath().toString())
                .replace("{MINECRAFT_JAR}", mcJar.toString())
                .replace("{INSTALLER}", installer.toString())
                .replace("{SIDE}", SIDE);
        if (s.startsWith("/")) {
            String entry = s.substring(1);
            Path target = profileEntryPath(entry);
            extractEntry(installer, entry, target);
            return target.toString();
        }
        return s;
    }

    /** 解压产物路径：文件名带安装器哈希前缀，避免不同版本互相复用。 */
    private Path profileEntryPath(String entry) {
        return cache.resolve(profilePrefix + entry.replace('/', '_'));
    }

    /**
     * 从安装器里解压一个 data 文件。
     *
     * <p>旧实现只要目标"存在且非空"就复用，被中断的上一次安装留下的半个 client.lzma
     * 会一直沿用到后续所有安装，最终在 binarypatcher 里炸成 coder.repeat / EOF。
     * 现在按 ZipEntry 声明的大小与 CRC32 校验：写 .part、验大小与 CRC、再原子改名；
     * 已存在的目标只有同样通过校验才跳过，否则重解压。
     */
    private void extractEntry(Path jar, String entry, Path target) throws IOException {
        if (!forceExtract && entryMatchesZip(jar, entry, target)) return;
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            ZipEntry e = zf.getEntry(entry);
            if (e == null) {
                Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry c = en.nextElement();
                    if (!c.isDirectory() && c.getName().endsWith(entry)) {
                        e = c;
                        break;
                    }
                }
            }
            if (e == null) throw new IOException("安装器内缺少 " + entry);
            Files.createDirectories(target.getParent());
            Path part = target.resolveSibling(target.getFileName() + ".part");
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            long written;
            try (InputStream in = zf.getInputStream(e);
                 java.io.OutputStream out = Files.newOutputStream(part,
                         java.nio.file.StandardOpenOption.CREATE,
                         java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
                byte[] buf = new byte[8192];
                int n;
                written = 0;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    crc.update(buf, 0, n);
                    written += n;
                }
            }
            if (written != e.getSize() || crc.getValue() != e.getCrc()) {
                Files.deleteIfExists(part);
                throw new IOException("安装器数据校验失败 " + entry
                        + "（size=" + written + "/" + e.getSize() + "）");
            }
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 目标文件是否与安装器里同名条目字节一致（大小 + CRC32 都过）。 */
    private boolean entryMatchesZip(Path jar, String entry, Path target) throws IOException {
        if (!Files.isRegularFile(target)) return false;
        long size = Files.size(target);
        if (size <= 0) return false;
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            ZipEntry e = zf.getEntry(entry);
            if (e == null) return false;
            if (e.getSize() >= 0 && size != e.getSize()) return false;
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            try (InputStream in = Files.newInputStream(target)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) crc.update(buf, 0, n);
            }
            return e.getCrc() >= 0 && crc.getValue() == e.getCrc();
        }
    }

    /** 重试前把解压产物与上一次处理器写到一半的输出全部清掉，再重新解压。 */
    private void forceReextract(JSONObject profile, Path installer, Path mcJar,
                                Map<String, String> data, Path mojMaps) throws IOException {
        forceExtract = true;
        try {
                for (String v : new String[]{data.get("PATCHED"), data.get("MC_SLIM"), data.get("MC_SRG"),
                        data.get("MC_EXTRA"), data.get("MC_UNPACKED"),
                        data.get("MERGED_MAPPINGS"), data.get("MAPPINGS")}) {
                    if (v == null || v.isBlank()) continue;
                    Path p = Path.of(v.trim());
                    if (!p.isAbsolute()) continue;
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                    }
                }
            JSONObject raw = new JSONObject(readText(installer, "install_profile.json"));
            Map<String, String> fresh = buildData(raw, installer, mcJar);
            fresh.put("MOJMAPS", mojMaps.toString());
            data.clear();
            data.putAll(fresh);
            ensureParents(data);
        } finally {
            forceExtract = false;
        }
    }

    // === 依赖库预取 ===

    private void prefetchLibraries(JSONObject profile) throws Exception {
        JSONArray libs = profile.optJSONArray("libraries");
        if (libs == null) throw new IOException("安装器内 install_profile 缺少 libraries 段");
        List<DownloadManager.Task> tasks = new ArrayList<>();
        Map<Path, String> expectedSha1 = new LinkedHashMap<>();
        for (int i = 0; i < libs.length(); i++) {
            JSONObject l = libs.optJSONObject(i);
            if (l == null) continue;
            PreparedLib p = prepareLib(l);
            if (p == null) continue;
            if (Files.isRegularFile(p.target) && Files.size(p.target) > 0) {
                if (p.sha1.isBlank() || sha1Matches(p.target, p.sha1)) continue;
                Files.deleteIfExists(p.target);
            }
            Files.createDirectories(p.target.getParent());
            tasks.add(new DownloadManager.Task(p.primary, p.target, p.size, p.target.getFileName().toString(),
                    p.mirror, p.others));
            if (!p.sha1.isBlank()) expectedSha1.put(p.target, p.sha1);
        }
        if (!tasks.isEmpty()) {
            owner.downloadAll(tasks, "准备补丁依赖", listener, 16);
        }
        // 逐个复核 SHA-1（runTasks 只看"文件写成功"，补丁工具的输入必须字节级正确）
        List<String> bad = new ArrayList<>();
        for (Map.Entry<Path, String> e : expectedSha1.entrySet()) {
            if (!Files.isRegularFile(e.getKey()) || !sha1Matches(e.getKey(), e.getValue())) {
                bad.add(e.getKey().toString());
            }
        }
        if (!bad.isEmpty()) {
            throw new IOException("补丁依赖校验失败：" + String.join("；", bad));
        }
    }

    private record PreparedLib(Path target, long size, String sha1, String primary,
                               String mirror, List<String> others) {
    }

    private PreparedLib prepareLib(JSONObject lib) {
        String name = lib.optString("name", "");
        JSONObject downloads = lib.optJSONObject("downloads");
        JSONObject art = downloads == null ? null : downloads.optJSONObject("artifact");
        String rel;
        String sha1 = "";
        String url = "";
        long size = -1;
        if (art != null && !art.optString("path", "").isBlank()) {
            rel = art.optString("path");
            sha1 = art.optString("sha1", "");
            url = art.optString("url", "");
            size = art.optLong("size", -1);
        } else {
            if (name.isBlank()) return null;
            rel = relFromCoord(name);
        }
        Path target = libraries.resolve(rel.replace('/', File.separatorChar));
        String relPath = rel;
        List<String> others = new ArrayList<>();
        String primary;
        String mirror;
        if (relPath.startsWith("net/neoforged/") || relPath.startsWith("net/minecraftforge/")) {
            primary = "https://bmclapi2.bangbang93.com/maven/" + relPath;
            mirror = "https://neoforged.forgecdn.net/releases/" + relPath;
            others.add("https://maven.neoforged.net/releases/" + relPath);
            if (!url.isBlank()) others.add(url);
        } else if (relPath.startsWith("com/mojang/")) {
            primary = "https://libraries.minecraft.net/" + relPath;
            mirror = "https://bmclapi2.bangbang93.com/maven/" + relPath;
            others.add("https://repo1.maven.org/maven2/" + relPath);
        } else {
            primary = "https://maven.aliyun.com/repository/public/" + relPath;
            mirror = "https://bmclapi2.bangbang93.com/maven/" + relPath;
            others.add("https://repo1.maven.org/maven2/" + relPath);
            others.add("https://neoforged.forgecdn.net/releases/" + relPath);
            if (!url.isBlank()) others.add(url);
        }
        return new PreparedLib(target, size, sha1, primary, mirror, others);
    }


    /** 处理器的输出目录（PATCHED / MC_SLIM / MERGED_MAPPINGS 等）必须先建好父目录。 */
    private void ensureParents(Map<String, String> data) {
        for (String v : data.values()) {
            if (v == null || v.isBlank()) continue;
            try {
                Path p = Path.of(v.trim());
                if (p.isAbsolute() && p.getParent() != null) Files.createDirectories(p.getParent());
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean sha1Matches(Path f, String want) {        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            try (InputStream in = Files.newInputStream(f)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder();
            byte[] d = md.digest();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString().equalsIgnoreCase(want.trim());
        } catch (Exception e) {
            return false;
        }
    }

    // === 处理器流水线 ===

    private void runProcessors(JSONObject profile, Map<String, String> data, Path installer) throws Exception {
        JSONArray processors = profile.optJSONArray("processors");
        if (processors == null || processors.isEmpty()) {
            throw new IOException("安装器内没有处理器流水线，无法生成客户端补丁层");
        }
        List<JSONObject> run = new ArrayList<>();
        for (int i = 0; i < processors.length(); i++) {
            JSONObject p = processors.optJSONObject(i);
            if (p == null) continue;
            JSONArray sides = p.optJSONArray("sides");
            if (sides != null && sides.length() > 0 && !containsSide(sides)) continue;
            // Mojang 映射由 downloadMojMaps 提供，安装器自带的下载任务直接跳过
            if (argsContain(p.optJSONArray("args"), "--task", "DOWNLOAD_MOJMAPS")) continue;
            run.add(p);
        }
        if (run.isEmpty()) throw new IOException("安装器内没有客户端补丁处理器");

        // 处理器 jar 是瘦包，需要和它的依赖一起进 classpath
        String classpath = buildClasspath(profile, run, data);
        Path javaExe = GameInstaller.resolveInstallJava();
        int idx = 0;
        for (JSONObject p : run) {
            idx++;
            String jarCoord = p.optString("jar", "");
            Path jar = libraries.resolve(relFromCoord(jarCoord));
            if (!Files.isRegularFile(jar)) throw new IOException("处理器缺失 " + jarCoord);
            String main = mainClassOf(jar);
            List<String> cmd = new ArrayList<>();
            cmd.add(javaExe.toString());
            cmd.add("-cp");
            cmd.add(jar + File.pathSeparator + classpath);
            cmd.add(main);
            JSONArray args = p.optJSONArray("args");
            if (args != null) {
                for (int i = 0; i < args.length(); i++) {
                    cmd.add(resolveArg(args.optString(i), data));
                }
            }
            String task = taskName(args);
            if (listener != null) listener.onProgress("生成客户端补丁层：" + task + "（" + idx + "/" + run.size() + "）", idx, run.size());
            runOne(cmd, task);
        }
    }

    private static boolean containsSide(JSONArray sides) {
        for (int i = 0; i < sides.length(); i++) {
            if (SIDE.equals(sides.optString(i))) return true;
        }
        return false;
    }

    private static boolean argsContain(JSONArray args, String a, String b) {
        if (args == null) return false;
        for (int i = 0; i < args.length() - 1; i++) {
            if (a.equals(args.optString(i)) && b.equals(args.optString(i + 1))) return true;
        }
        return false;
    }

    private static String taskName(JSONArray args) {
        if (args != null) {
            for (int i = 0; i < args.length() - 1; i++) {
                if ("--task".equals(args.optString(i))) return args.optString(i + 1);
            }
        }
        return "processor";
    }

    private String buildClasspath(JSONObject profile, List<JSONObject> run, Map<String, String> data) {
        List<String> parts = new ArrayList<>();
        JSONArray libs = profile.optJSONArray("libraries");
        if (libs != null) {
            for (int i = 0; i < libs.length(); i++) {
                JSONObject l = libs.optJSONObject(i);
                if (l == null) continue;
                String rel = relFromCoord(l.optString("name", ""));
                if (!rel.endsWith(".jar")) continue;
                Path p = libraries.resolve(rel);
                if (Files.isRegularFile(p)) parts.add(p.toString());
            }
        }
        return String.join(File.pathSeparator, parts);
    }

    private String resolveArg(String arg, Map<String, String> data) {
        if (arg == null) return "";
        String s = arg.trim();
        if (s.startsWith("[") && s.endsWith("]")) {
            return libraries.resolve(relFromCoord(s.substring(1, s.length() - 1))).toString();
        }
        for (Map.Entry<String, String> e : data.entrySet()) {
            s = s.replace("{" + e.getKey() + "}", e.getValue());
        }
        if (s.startsWith("/")) {
            return profileEntryPath(s.substring(1)).toString();
        }
        return s;
    }

    private void runOne(List<String> cmd, String task) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        StringBuilder tail = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (tail) {
                        tail.append(line).append('\n');
                        if (tail.length() > 12000) tail.delete(0, tail.length() - 6000);
                    }
                }
            } catch (Exception ignored) {
            }
        }, "jwh-neoforge-processor");
        reader.setDaemon(true);
        reader.start();
        boolean done = proc.waitFor(PROCESSOR_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS);
        if (!done) {
            proc.destroyForcibly();
            throw new IOException("补丁处理器 " + task + " 超时（" + PROCESSOR_TIMEOUT_SEC + " 秒）");
        }
        reader.join(3000);
        if (proc.exitValue() != 0) {
            String detail = tail.toString().trim();
            if (detail.length() > 600) detail = detail.substring(detail.length() - 600);
            throw new IOException("补丁处理器 " + task + " 失败（exit=" + proc.exitValue() + "）：" + detail);
        }
    }

    // === 官方映射 ===

    private Path downloadMojMaps(String mcVersion) throws Exception {
        Path out = cache.resolve("neoforge-" + mcVersion + "-client-mappings.txt");
        Path baseJson = config.versionsPath().resolve(mcVersion).resolve(mcVersion + ".json");
        String url = "";
        long size = -1;
        try {
            JSONObject j = new JSONObject(Files.readString(baseJson, StandardCharsets.UTF_8));
            JSONObject downloads = j.optJSONObject("downloads");
            JSONObject cm = downloads == null ? null : downloads.optJSONObject("client_mappings");
            if (cm != null) {
                url = cm.optString("url", "");
                size = cm.optLong("size", -1);
            }
        } catch (Exception ignored) {
        }
        if (url.isBlank()) {
            throw new IOException("基础版本 " + mcVersion + " 缺少 client_mappings（官方映射），无法生成补丁层");
        }
        if (Files.isRegularFile(out) && Files.size(out) > 1_000_000L) return out;
        if (listener != null) listener.onProgress("下载官方混淆映射", 0, 1);
        String bm = "https://bmclapi2.bangbang93.com/mc/version/" + mcVersion
                + "/" + url.substring(url.lastIndexOf('/') + 1);
        boolean ok = Downloader.fetch(out, size, ArtifactProbe.Kind.BINARY, "client-mappings", null,
                Downloader.Policy.of(30, 120), bm, url);
        if (!ok || !Files.isRegularFile(out) || Files.size(out) < 1_000_000L) {
            throw new IOException("官方混淆映射下载失败（piston-data 不可达）");
        }
        return out;
    }

    // === 坐标 / 清单工具 ===

    /** group:artifact:version[:classifier][@ext] → maven 相对路径。 */
    static String relFromCoord(String coord) {
        String s = coord.trim();
        String ext = "jar";
        int at = s.lastIndexOf('@');
        if (at > 0) {
            ext = s.substring(at + 1);
            s = s.substring(0, at);
        }
        String[] p = s.split(":");
        if (p.length < 3) throw new IllegalArgumentException("非法 maven 坐标：" + coord);
        String group = p[0].replace('.', '/');
        String artifact = p[1];
        String version = p[2];
        String classifier = p.length > 3 && !p[3].isBlank() ? "-" + p[3] : "";
        return group + "/" + artifact + "/" + version + "/" + artifact + "-" + version + classifier + "." + ext;
    }

    private static String mainClassOf(Path jar) throws IOException {
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            ZipEntry e = zf.getEntry("META-INF/MANIFEST.MF");
            if (e == null) throw new IOException("处理器缺少清单，无法确定主类：" + jar.getFileName());
            try (InputStream in = zf.getInputStream(e)) {
                String txt = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                for (String line : txt.split("\\r?\\n")) {
                    if (line.startsWith("Main-Class:")) {
                        String m = line.substring("Main-Class:".length()).trim();
                        if (!m.isEmpty()) return m;
                    }
                }
            }
        }
        throw new IOException("处理器清单没有 Main-Class：" + jar.getFileName());
    }

    private static String readText(Path zip, String name) throws IOException {
        try (ZipFile zf = new ZipFile(zip.toFile())) {
            ZipEntry e = zf.getEntry(name);
            if (e == null) throw new IOException("安装器内缺少 " + name);
            try (InputStream in = zf.getInputStream(e)) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }
}
