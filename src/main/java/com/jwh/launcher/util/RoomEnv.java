package com.jwh.launcher.util;

import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.game.LocalVersions;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * 一次「房间环境」描述：房主用的是哪个游戏版本、哪个加载器、装了哪些 Mod。
 *
 * <p>联机时房客版本不符 / Mod 不符是最常见的失败原因（进游戏直接崩或连不上）。房主建房后把这份
 * 清单传到房间后台，房客进房就能读到，点一下「开始下载」就按清单装出一份和房主一致的实例。</p>
 *
 * <p>只描述「能影响联机能否成功」的东西：游戏版本、加载器类型与版本号、Mod 文件清单
 * （文件名 / 大小 / SHA-1，能反查到源时再带上项目标识、版本号与下载地址）。配置、存档、光影
 * 这些不影响进房，不参与比对。</p>
 */
public final class RoomEnv {

    /**
     * 一个 Mod 文件。
     *
     * <p>{@code project}/{@code version}/{@code url} 来自公开内容源的反查：有了这三项，房客就能
     * 直接按「源里的这个版本」下载，不必从房主机器上搬字节；查不到时留空，房客退回 SHA-1 反查或房主直传。</p>
     */
    public record ModFile(String name, long size, String sha1,
                          String project, String version, String url) {

        public ModFile(String name, long size, String sha1) {
            this(name, size, sha1, "", "", "");
        }

        public boolean hasUrl() {
            return url != null && (url.startsWith("https://") || url.startsWith("http://"));
        }
    }

    public static final int FORMAT = 1;

    public final String mcVersion;
    /** VANILLA / FABRIC / QUILT / FORGE / NEOFORGE */
    public final String loader;
    public final String loaderVersion;
    public final List<ModFile> mods;
    /** 实例版本目录名（房主端用来定位 mods 目录；房客端不需要）。 */
    public final String versionId;

    /**
     * 房主是否已经真正进入世界（局域网已开）。
     *
     * <p>房客的「进入游戏」在房主进世界前保持灰色：环境清单本来就跟着房间走，
     * 把这一位搭在清单上，不用再给房间后台加接口，老服务端也能存。</p>
     */
    public boolean hostStarted;
    /**
     * 房主给房客分配的启动器权限：key = 成员 clientId，value = {"enter":bool,"env":bool}。
     * 只覆盖被房主改过的人；不在表里的人按默认允许处理（老版本客户端也不会被误挡）。
     */
    public org.json.JSONObject permissions = new org.json.JSONObject();

    public RoomEnv(String mcVersion, String loader, String loaderVersion, List<ModFile> mods, String versionId) {
        this.mcVersion = mcVersion == null ? "" : mcVersion;
        this.loader = loader == null || loader.isBlank() ? "VANILLA" : loader;
        this.loaderVersion = loaderVersion == null ? "" : loaderVersion;
        this.mods = mods == null ? List.of() : List.copyOf(mods);
        this.versionId = versionId == null ? "" : versionId;
    }

    public boolean hasMods() {
        return !mods.isEmpty();
    }

    /** 卡片 / 弹窗上的一行摘要：1.21.1 · Fabric 0.16.10 · 12 个 Mod。 */
    public String summary() {
        StringBuilder sb = new StringBuilder(mcVersion.isEmpty() ? "未知版本" : mcVersion);
        String ln = loaderLabel();
        if (!ln.isEmpty()) sb.append(" · ").append(ln);
        if (!loaderVersion.isEmpty() && !"VANILLA".equals(loader)) sb.append(' ').append(loaderVersion);
        sb.append(" · ").append(mods.size()).append(" 个 Mod");
        return sb.toString();
    }

    public String loaderLabel() {
        switch (loader) {
            case "FABRIC":
                return "Fabric";
            case "QUILT":
                return "Quilt";
            case "FORGE":
                return "Forge";
            case "NEOFORGE":
                return "NeoForge";
            default:
                return "原版";
        }
    }

    /** 环境指纹：同版本同加载器同 Mod 集合会得到一个稳定的短串，用来给实例命名并复用。 */
    public String fingerprint() {
        StringBuilder sb = new StringBuilder();
        sb.append(mcVersion).append('|').append(loader).append('|').append(loaderVersion).append('|');
        for (ModFile m : mods) sb.append(m.name()).append(':').append(m.sha1()).append(';');
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return String.format("%02x%02x%02x", d[0], d[1], d[2]);
        } catch (Exception e) {
            return "000000";
        }
    }

    /** 建议的实例名：room-1.21.1-fabric-0.16.10-ab12cd（只含小写字母数字点横线）。 */
    public String suggestInstanceId() {
        String kind = loader.toLowerCase(Locale.ROOT);
        String lv = loaderVersion.isEmpty() ? "" : "-" + loaderVersion;
        String id = "room-" + mcVersion + "-" + kind + lv + "-" + fingerprint();
        return id.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_");
    }

    // ------------------------------------------------------------ 序列化

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        o.put("format", FORMAT);
        o.put("mc", mcVersion);
        o.put("loader", loader);
        o.put("lv", loaderVersion);
        JSONArray arr = new JSONArray();
        for (ModFile m : mods) {
            JSONObject f = new JSONObject();
            f.put("n", m.name());
            f.put("s", m.size());
            f.put("h", m.sha1());
            if (m.project() != null && !m.project().isBlank()) f.put("p", m.project());
            if (m.version() != null && !m.version().isBlank()) f.put("v", m.version());
            if (m.hasUrl()) f.put("u", m.url());
            arr.put(f);
        }
        o.put("mods", arr);
        o.put("hostStarted", hostStarted);
        o.put("perms", permissions == null ? new JSONObject() : permissions);
        return o;
    }

    /** 房客身份：默认游客；房主可单独设为管理员。 */
    public static final String ROLE_ADMIN = "admin";
    public static final String ROLE_GUEST = "guest";

    /** 取某个房客的身份，未登记一律按游客处理。 */
    public String roleOf(String clientId) {
        if (clientId == null || clientId.isBlank() || permissions == null) return ROLE_GUEST;
        JSONObject p = permissions.optJSONObject(clientId);
        if (p == null) return ROLE_GUEST;
        return ROLE_ADMIN.equals(p.optString("role", ROLE_GUEST)) ? ROLE_ADMIN : ROLE_GUEST;
    }

    /** 是否管理员（可在游戏内使用指令）。 */
    public boolean isAdmin(String clientId) {
        return ROLE_ADMIN.equals(roleOf(clientId));
    }

    /** 旧版「允许进入 / 允许下载」字段不再参与房客门控，保留读出以兼容旧房间数据。 */
    public boolean allowsEnter(String clientId) {
        return permFlag(clientId, "enter", true);
    }

    public boolean allowsEnv(String clientId) {
        return permFlag(clientId, "env", true);
    }

    private boolean permFlag(String clientId, String key, boolean def) {
        if (clientId == null || clientId.isBlank() || permissions == null) return def;
        JSONObject p = permissions.optJSONObject(clientId);
        if (p == null) return def;
        return p.optBoolean(key, def);
    }

    public static RoomEnv fromJson(JSONObject o) {
        if (o == null) return null;
        String mc = o.optString("mc", "");
        String loader = o.optString("loader", "VANILLA");
        String lv = o.optString("lv", "");
        List<ModFile> mods = new ArrayList<>();
        JSONArray arr = o.optJSONArray("mods");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject f = arr.optJSONObject(i);
                if (f == null) continue;
                String n = f.optString("n", "");
                if (n.isBlank()) continue;
                // 房主清单来自网络，落到本机要当路径的一部分用：任何带分隔符 / 上跳的名字一律丢
                if (n.contains("/") || n.contains("\\") || n.contains("..")) continue;
                String u = f.optString("u", "");
                if (!(u.startsWith("https://") || u.startsWith("http://"))) u = "";
                mods.add(new ModFile(n, f.optLong("s", 0), f.optString("h", ""),
                        f.optString("p", ""), f.optString("v", ""), u));
            }
        }
        RoomEnv e = new RoomEnv(mc, loader, lv, mods, "");
        e.hostStarted = o.optBoolean("hostStarted", false);
        JSONObject p = o.optJSONObject("perms");
        e.permissions = p == null ? new JSONObject() : p;
        return e;
    }

    /** 换一份 Mod 清单（补全下载地址后重建环境对象），元数据原样带过去。 */
    public RoomEnv withMods(List<ModFile> list) {
        RoomEnv e = new RoomEnv(mcVersion, loader, loaderVersion, list, versionId);
        e.hostStarted = hostStarted;
        e.permissions = permissions == null ? new JSONObject() : permissions;
        return e;
    }

    /** 清单里 Mod 的总字节数，用来在下载确认框里给个量级。 */
    public long totalBytes() {
        long n = 0;
        for (ModFile m : mods) n += Math.max(0, m.size());
        return n;
    }

    // ------------------------------------------------------------ 采集

    /**
     * 采集某个实例的环境。
     *
     * @param versionId 实例版本目录名（versions/&lt;id&gt;）
     */
    public static RoomEnv of(LauncherConfig config, String versionId) throws Exception {
        Path dir = config.versionsPath().resolve(versionId);
        Path game = config.gameDirFor(versionId);
        Path json = dir.resolve(versionId + ".json");
        if (!Files.isRegularFile(json)) throw new IllegalStateException("找不到实例 " + versionId + " 的版本文件。");
        List<ModFile> mods = scanMods(game.resolve("mods"));

        // room- 实例的 json 是按房主原版脚本整份复制后改名的，id 已不再是「版本名」，
        // 常规解析会把 room-1.21.1-vanilla-xxx 当成游戏版本。安装时写下的 room-env.json
        // 才是这份实例的权威描述，优先用它。
        Path meta = game.resolve("room-env.json");
        if (Files.isRegularFile(meta)) {
            try {
                JSONObject m = new JSONObject(Files.readString(meta, StandardCharsets.UTF_8));
                RoomEnv e = fromJson(m.optJSONObject("env"));
                if (e != null && !e.mcVersion.isBlank()) {
                    return new RoomEnv(e.mcVersion, e.loader, e.loaderVersion, mods, versionId);
                }
            } catch (Exception ignored) {
                // 元数据坏了就退回常规解析
            }
        }

        LocalVersions.LocalVersion v = null;
        for (LocalVersions.LocalVersion x : new LocalVersions(config).scan()) {
            if (x.id().equals(versionId)) {
                v = x;
                break;
            }
        }
        String mc = v == null || v.mcBase() == null || v.mcBase().isBlank() ? versionId : v.mcBase();
        String loaderName = v == null ? null : v.loaderName();
        String loaderVer = v == null ? null : v.loaderVer();
        if (loaderName != null && (loaderVer == null || loaderVer.isBlank())) {
            // 整合包实例的 id 里没有加载器版本，从 libraries 里捞（与导出整合包同一套逻辑）
            loaderVer = ModpackExporter.detectLoaderVersion(dir, versionId, loaderName);
        }
        String kind = kindOf(loaderName);
        return new RoomEnv(mc, kind, loaderVer == null ? "" : loaderVer.trim(), mods, versionId);
    }

    private static String kindOf(String loaderName) {
        if (loaderName == null) return "VANILLA";
        String n = loaderName.toLowerCase(Locale.ROOT);
        if (n.contains("neoforge")) return "NEOFORGE";
        if (n.contains("forge")) return "FORGE";
        if (n.contains("quilt")) return "QUILT";
        if (n.contains("fabric")) return "FABRIC";
        return "VANILLA";
    }

    /** 扫 mods 目录里启用的 .jar（跳过 .disabled 与启动器自带的皮肤模组）。 */
    public static List<ModFile> scanMods(Path modsDir) {
        List<ModFile> out = new ArrayList<>();
        if (!Files.isDirectory(modsDir)) return out;
        try (Stream<Path> s = Files.list(modsDir)) {
            s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString(), String.CASE_INSENSITIVE_ORDER))
                    .forEach(p -> {
                        String n = p.getFileName().toString();
                        if (isSkinMod(n)) return;
                        try {
                            out.add(new ModFile(n, Files.size(p), sha1Hex(p)));
                        } catch (Exception ignored) {
                        }
                    });
        } catch (Exception ignored) {
        }
        return out;
    }

    /** CustomSkinLoader 是本启动器自己塞的皮肤模组，不属于房主玩法内容，不参与比对与同步。 */
    private static boolean isSkinMod(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.contains("customskinloader");
    }

    public static String sha1Hex(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        try (InputStream in = Files.newInputStream(p)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // ------------------------------------------------------------ 比对

    /** 比对结果：给弹窗直接用的差异描述（空列表 = 完全一致）。 */
    public static final class Diff {
        public final List<String> lines;
        public final List<ModFile> missing;
        public final boolean versionMismatch;

        Diff(List<String> lines, List<ModFile> missing, boolean versionMismatch) {
            this.lines = lines;
            this.missing = missing;
            this.versionMismatch = versionMismatch;
        }

        public boolean same() {
            return lines.isEmpty();
        }
    }

    /** 房主环境（this）与房客当前实例（mine）的差异；mine 为 null 表示房客没有可比的实例。 */
    public Diff diff(RoomEnv mine) {
        List<String> lines = new ArrayList<>();
        List<ModFile> missing = new ArrayList<>();
        boolean versionMismatch = false;
        if (mine == null) {
            lines.add("你还没有选中任何实例，房间需要 " + summary() + "。");
            versionMismatch = true;
            missing.addAll(mods);
            return new Diff(lines, missing, versionMismatch);
        }
        boolean mcOk = mcVersion.equals(mine.mcVersion);
        boolean loaderOk = loader.equals(mine.loader);
        if (!mcOk) {
            lines.add("游戏版本不同：房主 " + mcVersion + "，你 " + mine.mcVersion + "。");
            versionMismatch = true;
        }
        if (!loaderOk) {
            lines.add("加载器不同：房主 " + loaderLabel() + "，你 " + mine.loaderLabel() + "。");
            versionMismatch = true;
        } else if (!loaderVersion.isEmpty() && !mine.loaderVersion.isEmpty()
                && !loaderVersion.equals(mine.loaderVersion)) {
            lines.add("加载器版本不同：房主 " + loaderLabel() + " " + loaderVersion
                    + "，你 " + mine.loaderVersion + "。");
            versionMismatch = true;
        }
        // Mod 比对按文件名 + SHA-1：同名不同内容也算不符（对方换过版本）
        java.util.Map<String, String> mineMods = new java.util.LinkedHashMap<>();
        for (ModFile m : mine.mods) mineMods.put(m.name(), m.sha1());
        int sameCount = 0;
        for (ModFile m : mods) {
            String h = mineMods.remove(m.name());
            if (h == null) {
                missing.add(m);
            } else if (!h.equals(m.sha1())) {
                missing.add(m);
            } else {
                sameCount++;
            }
        }
        if (!missing.isEmpty()) {
            lines.add("Mod 不足：房主装了 " + mods.size() + " 个，你这边一致 " + sameCount
                    + " 个，还差 " + missing.size() + " 个。");
        }
        if (!mineMods.isEmpty()) {
            lines.add("你这边多出 " + mineMods.size() + " 个房主没有的 Mod，可能进游戏就崩（安装时会先挪到 mods-disabled）。");
        }
        return new Diff(lines, missing, versionMismatch);
    }
}
