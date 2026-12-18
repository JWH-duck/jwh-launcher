package com.jwh.launcher.download;

import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.game.GameInstaller;
import com.jwh.launcher.game.InstanceMeta;
import com.jwh.launcher.util.CurseForgeKey;
import com.jwh.launcher.util.Http;
import com.jwh.launcher.util.ModpackImporter;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 整合包统一安装入口：按 {@link ModpackImporter#detect} 的判定结果分发到各类实现。
 *
 * <p>七类形态：CurseForge / HMCL / MultiMC / MCBBS / Modrinth / 带启动器的包 / 普通 .minecraft 压缩包。
 * 判定不看后缀只看包内清单；Modrinth 仍交给 {@link ModpackInstaller}，其余在这里处理。</p>
 */
public class PackInstaller {

    private final LauncherConfig config;
    private Http.DownloadControl ctl;

    public PackInstaller(LauncherConfig config) {
        this.config = config;
    }

    public void setDownloadControl(Http.DownloadControl c) {
        this.ctl = c;
    }

    /**
     * 安装入口。
     *
     * @return 安装后的实例 id（主页可直接启动）
     */
    public String install(Path packFile, ModpackImporter.Detection det, ModpackInstaller.Listener l)
            throws Exception {
        if (det == null || !det.known()) {
            throw new IllegalStateException("无法识别这个压缩包的整合包结构。\n"
                    + "支持：CurseForge / Modrinth / HMCL / MultiMC(Prism) / MCBBS / 带启动器的包 / .minecraft 压缩包。");
        }
        switch (det.type()) {
            case MODRINTH -> {
                ModpackInstaller inst = new ModpackInstaller(config);
                inst.setDownloadControl(ctl);
                // 玩家拖进来的包在他自己机器上，原地装：内容一律走他本机直连官方源，
                // 不把几百 MB 的流量引进自有中继
                inst.setAllowRelay(false);
                return inst.installLocal(packFile, l);
            }
            case CURSEFORGE -> {
                return installCurseForge(packFile, det.basePrefix(), l);
            }
            case HMCL -> {
                return installManifestPack(packFile, det.basePrefix(), l, "modpack.json");
            }
            case MCBBS -> {
                return installMcbbs(packFile, det.basePrefix(), l);
            }
            case MMC -> {
                return installMmc(packFile, det.basePrefix(), l);
            }
            case LAUNCHER_BUNDLE -> {
                return installBundle(packFile, det.basePrefix(), l);
            }
            case COMPRESS -> {
                return installCompress(packFile, det.basePrefix(), l);
            }
            default -> throw new IllegalStateException("无法识别这个压缩包的整合包结构。");
        }
    }

    // ---------- 公共步骤 ----------

    /** 解压到独立临时目录（调用方负责删除）。zip / 7z / rar 统一走 {@link com.jwh.launcher.util.Archive}。 */
    private Path unpack(Path packFile) throws Exception {
        return unpack(packFile, null);
    }

    /** 同上，并按压缩包条目回报解压进度（220 MB 级大包解压要几十秒，没有进度条玩家会以为卡死）。 */
    private Path unpack(Path packFile, ModpackInstaller.Listener l) throws Exception {
        Path tmp = Files.createTempDirectory("jwh-pack-");
        try {
            if (l != null) l.onProgress("解压整合包", 0, 0);
            com.jwh.launcher.util.Archive.extract(packFile, tmp, (done, total) -> {
                if (l != null) l.onProgress("解压整合包 " + done + "/" + Math.max(total, 1), done, Math.max(total, 1));
            });
        } catch (Exception e) {
            com.jwh.launcher.util.ModpackImporter.deleteRecursively(tmp);
            throw e;
        }
        return tmp;
    }

    /** 清单所在目录（basePrefix 为空 = 临时根）。 */
    private static Path packRoot(Path tmp, String basePrefix) {
        if (basePrefix == null || basePrefix.isBlank()) return tmp;
        return tmp.resolve(basePrefix);
    }

    /** 实例名清洗：小写字母数字连字符，防路径注入；空则退回清洗后的 fallback。 */
    static String sanitize(String name, String fallback) {
        String s = cleanName(name);
        if (!s.isBlank()) return s;
        s = cleanName(fallback);
        return s.isBlank() ? "pack" : s;
    }

    private static String cleanName(String name) {
        if (name == null) return "";
        String s = name.trim().toLowerCase().replaceAll("[^a-z0-9._-]", "_").replaceAll("_+", "_");
        while (s.startsWith("_") || s.startsWith(".")) s = s.substring(1);
        while (s.endsWith(".") || s.endsWith("_")) s = s.substring(0, s.length() - 1);
        if (s.isBlank()) return "";
        return s.length() > 60 ? s.substring(0, 60) : s;
    }

    /** 重名时自动加 -2 / -3 后缀，避免"已安装"直接失败。 */
    private String uniqueId(String base) {
        String id = base;
        int n = 2;
        while (Files.exists(config.versionsPath().resolve(id)) && n < 100) {
            id = base + "-" + n++;
        }
        return id;
    }

    /** 复制目录树（src 不存在时静默跳过）。先数文件再逐个复制，进度条才有真实分母。 */
    private static void copyTree(Path src, Path dst, ModpackInstaller.Listener l) throws IOException {
        if (src == null || !Files.isDirectory(src)) return;
        List<Path> files;
        try (var s = Files.walk(src)) {
            files = s.filter(Files::isRegularFile).toList();
        }
        int total = files.size();
        int n = 0;
        for (Path p : files) {
            Path rel = src.relativize(p);
            Path out = dst.resolve(rel.toString()).normalize();
            if (!out.startsWith(dst)) continue;
            Files.createDirectories(out.getParent());
            Files.copy(p, out, StandardCopyOption.REPLACE_EXISTING);
            n++;
            // 每 20 个报一次，几万个小文件也不会把回调刷爆
            if (l != null && (n % 20 == 0 || n == total)) {
                l.onProgress("释放整合包文件 " + n + "/" + total, n, Math.max(total, 1));
            }
        }
    }

    /** 包内自带的内容目录：zip 里直接带着就原样铺进实例，不再联网重下。 */
    private static final List<String> BUNDLED_DIRS = List.of(
            "mods", "resourcepacks", "shaderpacks", "config", "defaultconfigs",
            "saves", "datapacks", "kubejs", "scripts");

    /** 包内自带的根级配置文件。 */
    private static final List<String> BUNDLED_FILES = List.of(
            "options.txt", "optionsof.txt", "servers.dat");

    /**
     * 铺包内自带内容（根级 mods / 资源包 / 光影 / 配置等）。
     *
     * <p>只补缺、不覆盖：overrides / payload 已经铺过的同名文件保持不动，避免盖掉作者的定制。</p>
     *
     * @return 实际落地的文件数量
     */
    private static int seedBundled(Path root, Path vd, ModpackInstaller.Listener l) throws IOException {
        int n = 0;
        for (String d : BUNDLED_DIRS) {
            Path src = root.resolve(d);
            if (Files.isDirectory(src)) n += copyTreeKeep(src, vd.resolve(d), l);
        }
        for (String f : BUNDLED_FILES) {
            Path src = root.resolve(f);
            if (!Files.isRegularFile(src)) continue;
            Path out = vd.resolve(f);
            if (Files.exists(out)) continue;
            Files.createDirectories(out.getParent());
            Files.copy(src, out, StandardCopyOption.REPLACE_EXISTING);
            n++;
        }
        return n;
    }

    /** 同 {@link #copyTree}，但目标已存在时跳过（包内不带覆盖语义）。返回新写入的文件数。 */
    private static int copyTreeKeep(Path src, Path dst, ModpackInstaller.Listener l) throws IOException {
        if (src == null || !Files.isDirectory(src)) return 0;
        List<Path> files;
        try (var s = Files.walk(src)) {
            files = s.filter(Files::isRegularFile).toList();
        }
        int total = files.size();
        int n = 0;
        for (Path p : files) {
            Path rel = src.relativize(p);
            Path out = dst.resolve(rel.toString()).normalize();
            if (!out.startsWith(dst)) continue;
            if (Files.exists(out)) continue;
            Files.createDirectories(out.getParent());
            Files.copy(p, out, StandardCopyOption.REPLACE_EXISTING);
            n++;
            if (l != null && (n % 20 == 0 || n == total)) {
                l.onProgress("释放包内文件 " + n + "/" + total, n, Math.max(total, 1));
            }
        }
        return n;
    }

    /** 把清单声明的额外启动参数追加到实例版本 JSON。 */
    private void appendLaunchArgs(Path vd, String packId, List<String> jvm, List<String> game) throws IOException {
        Path json = vd.resolve(packId + ".json");
        if (!Files.exists(json) || (jvm.isEmpty() && game.isEmpty())) return;
        JSONObject vj = new JSONObject(Files.readString(json, StandardCharsets.UTF_8));
        JSONObject args = vj.optJSONObject("arguments");
        if (args == null) {
            args = new JSONObject();
            vj.put("arguments", args);
        }
        appendArgs(args, "jvm", jvm);
        appendArgs(args, "game", game);
        Files.writeString(json, vj.toString(), StandardCharsets.UTF_8);
    }

    private static void appendArgs(JSONObject args, String key, List<String> add) {
        if (add.isEmpty()) return;
        JSONArray arr = args.optJSONArray(key);
        if (arr == null) arr = new JSONArray();
        JSONArray out = new JSONArray();
        for (int i = 0; i < arr.length(); i++) out.put(arr.get(i));
        for (String s : add) {
            boolean dup = false;
            for (int i = 0; i < out.length(); i++) {
                if (s.equals(String.valueOf(out.get(i)))) {
                    dup = true;
                    break;
                }
            }
            if (!dup) out.put(s);
        }
        args.put(key, out);
    }

    // ---------- CurseForge ----------

    /**
     * CurseForge：manifest.json 只给 projectID/fileID，必须走官方 API 拿下载地址。
     * 加载器从 minecraft.modLoaders[].id 解析（forge- / neoforge- / fabric- 前缀）。
     */
    private String installCurseForge(Path packFile, String basePrefix,
                                     ModpackInstaller.Listener l) throws Exception {
        Path tmp = unpack(packFile, l);
        try {
            Path root = packRoot(tmp, basePrefix);
            Path mfFile = root.resolve("manifest.json");
            if (!Files.exists(mfFile)) throw new IllegalStateException("整合包缺少 manifest.json。");
            JSONObject mf = new JSONObject(Files.readString(mfFile, StandardCharsets.UTF_8));
            JSONObject mcObj = mf.optJSONObject("minecraft");
            String mc = mcObj == null ? "" : mcObj.optString("version", "");
            if (mc.isBlank()) throw new IllegalStateException("整合包未声明 Minecraft 版本，无法安装。");

            String loaderId = pickLoaderId(mcObj);
            ModpackInstaller.LoaderKind kind = ModpackInstaller.LoaderKind.VANILLA;
            String loaderVer = "";
            if (!loaderId.isBlank()) {
                int dash = loaderId.indexOf('-');
                String prefix = dash > 0 ? loaderId.substring(0, dash) : "";
                String ver = dash > 0 ? loaderId.substring(dash + 1) : "";
                if (ver.isBlank() || ver.contains("recommended") || ver.contains("latest")) {
                    throw new IllegalStateException("整合包指定的加载器版本过老（" + loaderId
                            + "），只写了推荐版而没有具体版本号，无法自动安装。");
                }
                kind = switch (prefix) {
                    case "forge" -> ModpackInstaller.LoaderKind.FORGE;
                    case "neoforge" -> ModpackInstaller.LoaderKind.NEOFORGE;
                    case "fabric" -> ModpackInstaller.LoaderKind.FABRIC;
                    case "quilt" -> ModpackInstaller.LoaderKind.QUILT;
                    default -> throw new IllegalStateException("整合包使用了不支持的加载器：" + loaderId);
                };
                loaderVer = ver;
            }

            String name = mf.optString("name", "");
            // 目录 id 必须清洗（小写字母数字），但显示名保留清单里的原始名称（可含中文/空格）
            String packName = name.isBlank()
                    ? packFile.getFileName().toString().replaceAll("\\..*$", "") : name.trim();
            String packId = uniqueId(sanitize(name.isBlank() ? packName : name, "curseforge-pack"));
            if (l != null) l.onProgress("解析 CurseForge 整合包（" + mc + "）", 0, 1);
            ModpackInstaller.Instance inst = new ModpackInstaller(config)
                    .createInstance(mc, kind, loaderVer, packId, l);
            Path vd = inst.versionDir();
            InstanceMeta.writeImport(config, packId, packName, "CurseForge");

            // overrides：清单字段可自定义路径，为空则不铺任何文件
            int bundled = 0;
            String ov = mf.optString("overrides", "overrides");
            if (!ov.isBlank()) {
                Path ovDir = root.resolve(ov).normalize();
                if (ovDir.startsWith(root) && Files.isDirectory(ovDir)) {
                    if (l != null) l.onProgress("释放整合包文件", 0, 1);
                    copyTree(ovDir, vd, l);
                }
            }

            // 包内自带内容（根级 mods / 资源包 / 光影 / 配置）：有就直接落地，后面同路径不再下载。
            // 有些搬运包把 mods 放在 zip 根而不是 overrides 下，以前会被整段丢掉、再去联网重下
            bundled = seedBundled(root, vd, l);

            // 内容：批量查 fileID → 按模块类型归档到 mods / resourcepacks / shaderpacks / saves
            JSONArray files = mf.optJSONArray("files");
            List<Long> ids = new ArrayList<>();
            if (files != null) {
                for (int i = 0; i < files.length(); i++) {
                    JSONObject fo = files.optJSONObject(i);
                    if (fo == null) continue;
                    long fid = fo.optLong("fileID", fo.optLong("fileId", 0));
                    if (fid > 0) ids.add(fid);
                }
            }
            int optional = 0;
            int totalFiles = files == null ? 0 : files.length();
            for (int i = 0; i < totalFiles; i++) {
                JSONObject fo = files.optJSONObject(i);
                if (fo != null && !fo.optBoolean("required", true)) optional++;
            }

            List<DownloadManager.Task> tasks = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            if (!ids.isEmpty()) {
                CurseForgeApi api = new CurseForgeApi(CurseForgeKey.get());
                if (!api.hasKey()) {
                    throw new IllegalStateException("缺少 CurseForge API Key，无法下载整合包内容。\n"
                            + "请设置环境变量 " + CurseForgeKey.ENV_JWH + " 后重启启动器。");
                }
                if (l != null) l.onProgress("查询整合包内容清单（" + ids.size() + " 个文件）", 0, 1);
                Map<Long, CurseForgeApi.PackFile> byId = new HashMap<>();
                for (CurseForgeApi.PackFile pf : api.filesByIds(ids)) byId.put(pf.fileId(), pf);
                for (int i = 0; i < totalFiles; i++) {
                    JSONObject fo = files.optJSONObject(i);
                    if (fo == null) continue;
                    if (!fo.optBoolean("required", true)) continue; // 可选内容默认跳过，不打断安装
                    long fid = fo.optLong("fileID", fo.optLong("fileId", 0));
                    CurseForgeApi.PackFile pf = byId.get(fid);
                    if (pf == null || pf.url().isBlank()) {
                        missing.add("fileID " + fid);
                        continue;
                    }
                    String fn = Path.of(pf.fileName()).getFileName().toString();
                    String dir = classify(pf.modules(), fn);
                    Path dest = vd.resolve(dir).resolve(fn).normalize();
                    if (!dest.startsWith(vd)) continue;
                    // 包内已经带了这个文件：直接用，不再重复下载
                    if (Files.isRegularFile(dest) && Files.size(dest) > 0) {
                        bundled++;
                        continue;
                    }
                    String fallback = pf.url().contains("mediafilez") ? null
                            : CurseForgeApi.cdnUrl(pf.fileId(), fn);
                    tasks.add(new DownloadManager.Task(pf.url(), dest, pf.size(), fn, fallback));
                }
            }

            if (!tasks.isEmpty()) {
                // 原地安装：CurseForge 内容由启动器内直连官方源下载，不绕自有中继。
                // 先单独发一条说明（进度条上的文案要短，否则会把进度条顶变形）
                if (l != null) {
                    String head = bundled > 0
                            ? "本地整合包：包内已带 " + bundled + " 个内容文件直接使用，其余按清单在启动器内直连 CurseForge 官方源下载（不走加速中继）"
                            : "本地整合包：按包内清单在启动器内直连 CurseForge 官方源下载（不走加速中继）";
                    l.onProgress(head, 0, tasks.size());
                }
                DownloadManager dm = new DownloadManager(Math.max(1, config.downloadThreads),
                        new DownloadManager.ProgressListener() {
                            @Override
                            public void onProgress(int d, int t, long bytes, String label) {
                                if (l != null) {
                                    String extra = bytes > 0 ? " · " + fmtBytes(bytes) : "";
                                    l.onProgress("启动器内直连下载 " + d + "/" + t + extra, d, t);
                                }
                            }

                            @Override
                            public void onFinish(boolean success, int failed) {
                            }
                        }, 150, 5400, ctl, false);
                List<DownloadManager.Task> failed = dm.run(tasks);
                if (ctl != null && ctl.isCancelled()) throw new IOException("整合包安装已取消");
                if (!failed.isEmpty()) {
                    StringBuilder sb = new StringBuilder("整合包内容下载失败：");
                    int shown = 0;
                    for (DownloadManager.Task t : failed) {
                        if (shown++ >= 4) break;
                        sb.append("\n· ").append(t.label());
                    }
                    if (failed.size() > 4) sb.append("\n· 等 ").append(failed.size()).append(" 个文件");
                    throw new IOException(sb.toString());
                }
            }

            if (!inst.baseExisted()) {
                ModpackImporter.deleteRecursively(config.versionsPath().resolve(inst.baseId()));
            }
            String note = "整合包安装完成：包内直用 " + bundled + " 个，下载 " + tasks.size() + " 个";
            if (bundled > 0 && tasks.isEmpty()) note = "整合包安装完成：包内自带 " + bundled + " 个内容文件，全部直接使用";
            if (optional > 0) note += "，跳过 " + optional + " 个可选文件";
            if (!missing.isEmpty()) note += "，缺 " + missing.size() + " 个（作者可能已删除）";
            if (l != null) l.onProgress(note, tasks.size(), Math.max(tasks.size(), 1));
            return packId;
        } finally {
            cleanup(tmp);
        }
    }

    /** 取主加载器 id（primary 优先，否则取第一个）。 */
    private static String pickLoaderId(JSONObject mcObj) {
        if (mcObj == null) return "";
        JSONArray loaders = mcObj.optJSONArray("modLoaders");
        if (loaders == null || loaders.length() == 0) return "";
        for (int i = 0; i < loaders.length(); i++) {
            JSONObject lo = loaders.optJSONObject(i);
            if (lo != null && lo.optBoolean("primary", false)) return lo.optString("id", "");
        }
        JSONObject first = loaders.optJSONObject(0);
        return first == null ? "" : first.optString("id", "");
    }

    /** 按 CurseForge modules 与文件名判断落盘目录。 */
    private static String classify(JSONArray modules, String fileName) {
        String lower = fileName.toLowerCase();
        StringBuilder hints = new StringBuilder();
        if (modules != null) {
            for (int i = 0; i < modules.length(); i++) {
                JSONObject m = modules.optJSONObject(i);
                if (m != null) hints.append(m.optString("name", "").toLowerCase()).append(' ');
            }
        }
        String h = hints.toString();
        if (h.contains("shader")) return "shaderpacks";
        if (h.contains("pack.mcmeta") || h.contains("resourcepack")) return "resourcepacks";
        if (h.contains("world") || h.contains("save")) return "saves";
        if (lower.endsWith(".jar")) return "mods";
        if (h.contains("meta-inf") || h.contains("mcmod.info") || h.contains("fabric.mod.json")) return "mods";
        if (lower.endsWith(".zip")) return "resourcepacks";
        return "mods";
    }

    private static String fmtBytes(long b) {
        if (b >= 1024L * 1024L) return String.format("%.1fMB", b / (1024.0 * 1024.0));
        if (b >= 1024L) return String.format("%.0fKB", b / 1024.0);
        return b + "B";
    }

    // ---------- MultiMC / Prism（mmc-pack.json） ----------

    private String installMmc(Path packFile, String basePrefix, ModpackInstaller.Listener l) throws Exception {
        Path tmp = unpack(packFile, l);
        try {
            Path root = packRoot(tmp, basePrefix);
            Path mfFile = root.resolve("mmc-pack.json");
            JSONObject mf = new JSONObject(Files.readString(mfFile, StandardCharsets.UTF_8));
            JSONArray comps = mf.optJSONArray("components");
            String mc = "";
            String forge = "";
            String neo = "";
            String fabric = "";
            if (comps != null) {
                for (int i = 0; i < comps.length(); i++) {
                    JSONObject c = comps.optJSONObject(i);
                    if (c == null) continue;
                    String uid = c.optString("uid", "");
                    String ver = c.optString("version", "");
                    switch (uid) {
                        case "net.minecraft" -> mc = ver;
                        case "net.minecraftforge" -> forge = ver;
                        case "net.neoforged", "net.neoforged.neoforge" -> neo = ver;
                        case "net.fabricmc.fabric-loader" -> fabric = ver;
                        default -> {
                            // org.lwjgl 等组件跳过
                        }
                    }
                }
            }
            if (mc.isBlank()) throw new IllegalStateException("整合包未声明 Minecraft 版本，无法安装。");
            ModpackInstaller.LoaderKind kind = ModpackInstaller.LoaderKind.VANILLA;
            String lv = "";
            if (!forge.isBlank()) {
                kind = ModpackInstaller.LoaderKind.FORGE;
                lv = forge;
            } else if (!neo.isBlank()) {
                kind = ModpackInstaller.LoaderKind.NEOFORGE;
                lv = neo;
            } else if (!fabric.isBlank()) {
                kind = ModpackInstaller.LoaderKind.FABRIC;
                lv = fabric;
            }
            String name = instanceName(root);
            String packName = name.isBlank()
                    ? packFile.getFileName().toString().replaceAll("\\..*$", "") : name.trim();
            String packId = uniqueId(sanitize(name,
                    packFile.getFileName().toString().replaceAll("\\..*$", "")));
            if (l != null) l.onProgress("解析 MultiMC 整合包（" + mc + "）", 0, 1);
            ModpackInstaller.Instance inst = new ModpackInstaller(config)
                    .createInstance(mc, kind, lv, packId, l);
            Path vd = inst.versionDir();
            InstanceMeta.writeImport(config, packId, packName, "MultiMC");
            Path payload = findPayload(root);
            if (payload != null) {
                if (l != null) l.onProgress("释放整合包文件", 0, 1);
                copyTree(payload, vd, l);
            }
            List<String> jvm = new ArrayList<>();
            for (String s : instanceJvmArgs(root)) if (!s.isBlank()) jvm.add(s);
            appendLaunchArgs(vd, packId, jvm, List.of());
            if (!inst.baseExisted()) {
                ModpackImporter.deleteRecursively(config.versionsPath().resolve(inst.baseId()));
            }
            if (l != null) l.onProgress("整合包安装完成", 1, 1);
            return packId;
        } finally {
            cleanup(tmp);
        }
    }


    /**
     * HMCL 格式：modpack.json 只声明 name / gameVersion，没有加载器字段；
     * 现成文件（mods / config / saves）放在 minecraft/ 下。
     */
    /** instance.cfg 的 name=；解析失败返回空串。 */
    private static String instanceName(Path root) {
        return iniValue(root.resolve("instance.cfg"), "name");
    }

    /** instance.cfg 的 JvmArgs：空格分隔，含空格的参数用单引号包裹。 */
    private static List<String> instanceJvmArgs(Path root) {
        String raw = iniValue(root.resolve("instance.cfg"), "JvmArgs");
        if (raw.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quote = false;
        for (char ch : raw.toCharArray()) {
            if (ch == '\'') {
                quote = !quote;
                continue;
            }
            if (Character.isWhitespace(ch) && !quote) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(ch);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /** 读 ini 的 key=value（只取第一次出现，值保留原始内容）。 */
    private static String iniValue(Path cfg, String key) {
        if (!Files.exists(cfg)) return "";
        try {
            for (String line : Files.readAllLines(cfg, StandardCharsets.UTF_8)) {
                if (!line.startsWith(key + "=")) continue;
                return line.substring(key.length() + 1).trim();
            }
        } catch (IOException ignored) {
        }
        return "";
    }

    // ---------- HMCL（modpack.json） ----------

    private String installManifestPack(Path packFile, String basePrefix,
                                       ModpackInstaller.Listener l, String manifestName) throws Exception {
        Path tmp = unpack(packFile, l);
        try {
            Path root = packRoot(tmp, basePrefix);
            Path mfFile = root.resolve(manifestName);
            if (!Files.exists(mfFile)) throw new IllegalStateException("整合包缺少 " + manifestName + "。");
            JSONObject mf = new JSONObject(Files.readString(mfFile, StandardCharsets.UTF_8));
            if (mf.optJSONObject("addons") != null) return finishMcbbs(tmp, root, basePrefix, mf, l);
            String mc = mf.optString("gameVersion", mf.optString("game_version", ""));
            if (mc.isBlank()) throw new IllegalStateException("整合包未声明游戏版本，无法安装。");
            String name = mf.optString("name", "");
            String fileBase = packFile.getFileName().toString().replaceAll("\\..*$", "");
            String packName = name.isBlank() ? fileBase : name.trim();
            String packId = uniqueId(sanitize(name, fileBase));
            if (l != null) l.onProgress("解析 HMCL 整合包（" + mc + "）", 0, 1);
            ModpackInstaller.Instance inst = new ModpackInstaller(config)
                    .createInstance(mc, ModpackInstaller.LoaderKind.VANILLA, "", packId, l);
            Path vd = inst.versionDir();
            InstanceMeta.writeImport(config, packId, packName, "HMCL");
            Path payload = findPayload(root);
            if (payload != null) {
                if (l != null) l.onProgress("释放整合包文件", 0, 1);
                copyTree(payload, vd, l);
            }
            List<String> jvm = new ArrayList<>();
            List<String> game = new ArrayList<>();
            collectArgs(mf.optJSONArray("jvmArguments"), jvm);
            collectArgs(mf.optJSONArray("launchArguments"), game);
            appendLaunchArgs(vd, packId, jvm, game);
            if (!inst.baseExisted()) {
                ModpackImporter.deleteRecursively(config.versionsPath().resolve(inst.baseId()));
            }
            if (l != null) l.onProgress("整合包安装完成", 1, 1);
            return packId;
        } finally {
            cleanup(tmp);
        }
    }

    /** HMCL 包内容目录：minecraft/ 优先，其次 .minecraft/，都没有则认为内容就在包根。 */
    private static Path findPayload(Path root) {
        Path a = root.resolve("minecraft");
        if (Files.isDirectory(a)) return a;
        Path b = root.resolve(".minecraft");
        if (Files.isDirectory(b)) return b;
        return root;
    }

    private static void collectArgs(JSONArray arr, List<String> out) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "");
            if (!s.isBlank()) out.add(s);
        }
    }

    // ---------- MCBBS（mcbbs.packmeta / 带 addons 的 manifest.json） ----------

    private String installMcbbs(Path packFile, String basePrefix, ModpackInstaller.Listener l) throws Exception {
        Path tmp = unpack(packFile, l);
        try {
            Path root = packRoot(tmp, basePrefix);
            JSONObject meta = packMeta(root);
            if (meta == null) throw new IllegalStateException("整合包缺少 mcbbs.packmeta。");
            return finishMcbbs(tmp, root, basePrefix, meta, l);
        } finally {
            cleanup(tmp);
        }
    }

    /** mcbbs.packmeta 与带 addons 的 manifest.json 结构一致，统一处理。 */
    private JSONObject packMeta(Path root) throws Exception {
        Path a = root.resolve("mcbbs.packmeta");
        if (Files.exists(a)) return new JSONObject(Files.readString(a, StandardCharsets.UTF_8));
        Path b = root.resolve("manifest.json");
        if (Files.exists(b)) {
            JSONObject o = new JSONObject(Files.readString(b, StandardCharsets.UTF_8));
            if (o.optJSONObject("addons") != null) return o;
        }
        return null;
    }

    private String finishMcbbs(Path tmp, Path root, String basePrefix,
                               JSONObject meta, ModpackInstaller.Listener l) throws Exception {
        JSONObject addons = meta.optJSONObject("addons");
        if (addons == null) addons = new JSONObject();
        JSONObject mcObj = meta.optJSONObject("minecraft");
        // 有些包把版本写在 minecraft.version / gameVersion 里，addons 整个是空的。
        // 少一个可选字段不该把整包拒掉：能问出版本就照装。
        String mc = addons.optString("game", "").trim();
        if (mc.isBlank()) mc = meta.optString("gameVersion", "").trim();
        if (mc.isBlank()) mc = meta.optString("game_version", "").trim();
        if (mc.isBlank()) mc = meta.optString("mcVersion", "").trim();
        if (mc.isBlank() && mcObj != null) mc = mcObj.optString("version", "").trim();
        if (mc.isBlank()) {
            throw new IllegalStateException("整合包里没有写游戏版本（addons.game、minecraft.version 都是空的），"
                    + "没法判断该装哪个版本。请先在「下载中心」装好对应版本，再把整合包的 mods / config 拷进实例。");
        }
        if (!addons.optString("quilt", "").isBlank()) {
            throw new IllegalStateException("整合包使用了 Quilt 加载器，当前暂不支持。");
        }
        ModpackInstaller.LoaderKind kind = ModpackInstaller.LoaderKind.VANILLA;
        String lv = "";
        if (!addons.optString("forge", "").isBlank()) {
            kind = ModpackInstaller.LoaderKind.FORGE;
            lv = addons.optString("forge");
        } else if (!addons.optString("neoforge", "").isBlank()) {
            kind = ModpackInstaller.LoaderKind.NEOFORGE;
            lv = addons.optString("neoforge");
        } else if (!addons.optString("fabric", "").isBlank()) {
            kind = ModpackInstaller.LoaderKind.FABRIC;
            lv = addons.optString("fabric");
        } else if (mcObj != null) {
            // addons 没写加载器时，退回 CurseForge 那套 minecraft.modLoaders[].id
            String lid = pickLoaderId(mcObj);
            int dash = lid.indexOf('-');
            String prefix = dash > 0 ? lid.substring(0, dash) : "";
            String ver = dash > 0 ? lid.substring(dash + 1) : "";
            if (!ver.isBlank() && !ver.contains("recommended") && !ver.contains("latest")) {
                switch (prefix) {
                    case "forge" -> {
                        kind = ModpackInstaller.LoaderKind.FORGE;
                        lv = ver;
                    }
                    case "neoforge" -> {
                        kind = ModpackInstaller.LoaderKind.NEOFORGE;
                        lv = ver;
                    }
                    case "fabric" -> {
                        kind = ModpackInstaller.LoaderKind.FABRIC;
                        lv = ver;
                    }
                    case "quilt" -> throw new IllegalStateException("整合包使用了 Quilt 加载器，当前暂不支持。");
                    default -> {
                    }
                }
            }
        }
        String packName = meta.optString("name", "").trim();
        String packId = uniqueId(sanitize(meta.optString("name", ""),
                "mcbbs-pack"));
        if (l != null) l.onProgress("解析 MCBBS 整合包（" + mc + "）", 0, 1);
        ModpackInstaller.Instance inst = new ModpackInstaller(config)
                .createInstance(mc, kind, lv, packId, l);
        Path vd = inst.versionDir();
        InstanceMeta.writeImport(config, packId, packName.isBlank() ? packId : packName, "MCBBS");
        Path ov = root.resolve("overrides");
        if (!Files.isDirectory(ov)) ov = root.resolve(".minecraft");
        if (Files.isDirectory(ov)) {
            if (l != null) l.onProgress("释放整合包文件", 0, 1);
            copyTree(ov, vd, l);
        }
        JSONObject li = meta.optJSONObject("launchInfo");
        List<String> jvm = new ArrayList<>();
        List<String> game = new ArrayList<>();
        if (li != null) {
            collectArgs(li.optJSONArray("javaArgument"), jvm);
            collectArgs(li.optJSONArray("launchArgument"), game);
        }
        appendLaunchArgs(vd, packId, jvm, game);
        if (!inst.baseExisted()) {
            ModpackImporter.deleteRecursively(config.versionsPath().resolve(inst.baseId()));
        }
        if (l != null) l.onProgress("整合包安装完成", 1, 1);
        return packId;
    }

    // ---------- 带启动器的包（内层还有 modpack.zip / modpack.mrpack） ----------

    private String installBundle(Path packFile, String basePrefix, ModpackInstaller.Listener l) throws Exception {
        Path tmp = unpack(packFile, l);
        try {
            Path root = packRoot(tmp, basePrefix);
            Path inner = root.resolve("modpack.zip");
            if (!Files.exists(inner)) inner = root.resolve("modpack.mrpack");
            if (!Files.exists(inner)) throw new IllegalStateException("整合包内层缺少 modpack.zip / modpack.mrpack。");
            ModpackImporter.Detection d = ModpackImporter.detect(inner);
            if (!d.known()) {
                throw new IllegalStateException("包内的 modpack 文件无法识别结构，可能已损坏。");
            }
            if (l != null) l.onProgress("解包内层整合包", 0, 1);
            // 内层按自己的清单安装（Modrinth / CurseForge / 其它）
            return install(inner, d, l);
        } finally {
            cleanup(tmp);
        }
    }

    // ---------- 普通 .minecraft 目录压缩包 ----------

    /**
     * 整包就是 .minecraft 结构：versions/&lt;v&gt;/&lt;v&gt;.json 定位根 → 该版本目录直接作为实例，
     * 包内 libraries 合并到全局库，根级 mods / config / saves 补进实例。
     */
    private String installCompress(Path packFile, String basePrefix, ModpackInstaller.Listener l) throws Exception {
        Path tmp = unpack(packFile, l);
        try {
            Path root = packRoot(tmp, basePrefix);
            VerDir vd = findVersionDir(root);
            if (vd == null) {
                throw new IllegalStateException(
                        "这个压缩包是 .minecraft 目录结构，但找不出可用的版本 JSON，无法建成可启动的实例。\n"
                        + versionsDiagnosis(root)
                        + "\n请确认拖入的是整合包本体，而不是只带模组的客户端目录。");
            }
            String vid = vd.name;
            String targetId = uniqueId(sanitize(vid, "imported"));
            Path srcVd = root.resolve("versions").resolve(vid);
            Path dstVd = config.versionsPath().resolve(targetId);
            if (Files.exists(dstVd)) throw new IllegalStateException("版本目录 " + targetId + " 已存在。");
            if (l != null) l.onProgress("解压客户端文件（" + vid + "）", 0, 1);
            copyTree(srcVd, dstVd, l);

            Path libs = root.resolve("libraries");
            if (Files.isDirectory(libs)) copyTree(libs, config.librariesPath(), null);

            for (String d : List.of("mods", "config", "defaultconfigs", "saves",
                    "resourcepacks", "shaderpacks", "kubejs", "scripts")) {
                Path src = root.resolve(d);
                if (Files.isDirectory(src)) copyTree(src, dstVd.resolve(d), l);
            }
            for (String f : List.of("options.txt", "optionsof.txt", "servers.dat")) {
                Path src = root.resolve(f);
                if (Files.isRegularFile(src)) {
                    Files.copy(src, dstVd.resolve(f), StandardCopyOption.REPLACE_EXISTING);
                }
            }

            Path vjson = dstVd.resolve(vd.json);
            if (!Files.exists(vjson)) throw new IllegalStateException("版本 JSON 缺失（" + vd.json + "）。");
            JSONObject vj = new JSONObject(Files.readString(vjson, StandardCharsets.UTF_8));
            String parent = vj.optString("inheritsFrom", "");
            if (!parent.isBlank()) {
                Path pjson = config.versionsPath().resolve(parent).resolve(parent + ".json");
                if (!Files.exists(pjson)) {
                    if (l != null) l.onProgress("补装基础原版 " + parent, 0, 1);
                    new GameInstaller(config).install(parent, null, (step, done, total) -> {
                        if (l != null) l.onProgress(step, done, total);
                    });
                }
            }
            Files.move(vjson, dstVd.resolve(targetId + ".json"), StandardCopyOption.REPLACE_EXISTING);
            if (vd.jar != null) {
                Path jar = dstVd.resolve(vd.jar);
                if (Files.exists(jar)) {
                    Files.move(jar, dstVd.resolve(targetId + ".jar"), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            vj.put("id", targetId);
            Files.writeString(dstVd.resolve(targetId + ".json"), vj.toString(), StandardCharsets.UTF_8);

            if (l != null) l.onProgress("校验实例依赖 " + targetId, 0, 1);
            new GameInstaller(config).repair(targetId, (step, done, total) -> {
                if (l != null) l.onProgress(step, done, total);
            });
            // 这类包没有清单名称，用包内版本目录名（通常就是整合包名）做显示名
            InstanceMeta.writeImport(config, targetId, vid, "客户端目录包");
            if (l != null) l.onProgress("整合包安装完成", 1, 1);
            return targetId;
        } finally {
            cleanup(tmp);
        }
    }

    /** 版本目录信息：目录名、目录内 json 文件名、可用的 jar 文件名（可能为 null）。 */
    private record VerDir(String name, String json, String jar) {
    }

    /**
     * 在 versions 下找可用的版本：先找同名 json，再放宽到目录内任意 json。
     * 很多整合包作者改过文件夹名，目录名列与 json 名不一致，按同名硬匹配会误判成"没有版本"。
     */
    private static VerDir findVersionDir(Path mcRoot) {
        Path versions = mcRoot.resolve("versions");
        if (!Files.isDirectory(versions)) return null;
        java.util.List<Path> dirs;
        try (var s = Files.list(versions)) {
            dirs = s.filter(Files::isDirectory).sorted().toList();
        } catch (IOException e) {
            return null;
        }
        for (Path d : dirs) {
            String v = d.getFileName().toString();
            if (Files.isRegularFile(d.resolve(v + ".json"))) {
                return new VerDir(v, v + ".json", pickJar(d, v + ".jar"));
            }
        }
        for (Path d : dirs) {
            String v = d.getFileName().toString();
            String json = firstFile(d, ".json");
            if (json == null) continue;
            String base = json.substring(0, json.length() - 5);
            return new VerDir(v, json, pickJar(d, base + ".jar"));
        }
        return null;
    }

    private static String pickJar(Path dir, String preferred) {
        if (Files.isRegularFile(dir.resolve(preferred))) return preferred;
        String any = firstFile(dir, ".jar");
        return any != null ? any : null;
    }

    private static String firstFile(Path dir, String suffix) {
        try (var s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.toLowerCase().endsWith(suffix))
                    .sorted()
                    .findFirst().orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** 找不到版本时列出 versions 里到底有什么，让用户一眼看出包的问题。 */
    private static String versionsDiagnosis(Path mcRoot) {
        Path versions = mcRoot.resolve("versions");
        if (!Files.isDirectory(versions)) {
            return "包内没有 versions 目录（不是完整的 .minecraft 客户端结构）。";
        }
        StringBuilder sb = new StringBuilder("包内 versions 目录里有：");
        try (var s = Files.list(versions)) {
            int c = 0;
            for (Path p : s.sorted().toList()) {
                if (c++ >= 6) {
                    sb.append("\n…（其余省略）");
                    break;
                }
                String name = p.getFileName().toString();
                if (Files.isDirectory(p)) {
                    long jsons;
                    try (var t = Files.list(p)) {
                        jsons = t.filter(Files::isRegularFile)
                                .filter(x -> x.getFileName().toString().toLowerCase().endsWith(".json"))
                                .count();
                    }
                    sb.append("\n· ").append(name).append("/ 内 ").append(jsons).append(" 个 json");
                } else {
                    sb.append("\n· ").append(name);
                }
            }
            if (c == 0) sb.append("（空目录）");
        } catch (IOException e) {
            return "读取 versions 目录失败：" + e.getMessage();
        }
        return sb.toString();
    }

    /** 删除临时目录（尽力而为）。 */
    private static void cleanup(Path tmp) {
        try {
            ModpackImporter.deleteRecursively(tmp);
        } catch (Exception ignored) {
        }
    }
}
