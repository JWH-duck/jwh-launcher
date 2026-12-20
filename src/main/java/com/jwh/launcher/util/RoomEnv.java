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
        // 整合包实例（尤其 PCL/HMCL 导出的那种）常常整份照抄加载器的 json，id 却换成了包名：
        // 「Create-1.21.1-Fabric」这种既没有 inheritsFrom、也解析不出基础版本，mc 会退化成一整串包名，
        // 跟房主的 1.21.1 一比就判「游戏版本不同」，玩家明明装的是同一个包还是被拦着。
        // 这里从 id 里捞一个 MC 版本号收尾。
        if (mc.equals(versionId)) {
            java.util.regex.Matcher mm = java.util.regex.Pattern
                    .compile("(?<!\\d)(1\\.\\d{1,2}(?:\\.\\d{1,2})?)(?!\\d)").matcher(versionId);
            String pick = "";
            while (mm.find()) {
                // 多个候选时取最长（1.21.1 优先于 1.21）
                if (mm.group(1).length() >= pick.length()) pick = mm.group(1);
            }
            if (!pick.isEmpty()) mc = pick;
        }
        String loaderName = v == null ? null : v.loaderName();
        String loaderVer = v == null ? null : v.loaderVer();
        if (loaderName != null && (loaderVer == null || loaderVer.isBlank())) {
            // 整合包实例的 id 里没有加载器版本，从 libraries 里捞（与导出整合包同一套逻辑）
            loaderVer = ModpackExporter.detectLoaderVersion(dir, versionId, loaderName);
        }
        String kind = loaderKind(loaderName);
        return new RoomEnv(mc, kind, loaderVer == null ? "" : loaderVer.trim(), mods, versionId);
    }

    /** 加载器名（fabric-loader / forge / neoforge…）归一成负载类型。 */
    public static String loaderKind(String loaderName) {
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
    public static boolean isSkinMod(String name) {
        if (name == null) return false;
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
        /** 房主有、房客这边没有（或同名不同内容）的 Mod：这些必须补齐才能进房。 */
        public final List<ModFile> missing;
        /** 同名但内容不同的 Mod（房主换过版本 / 不同渠道打包）。 */
        public final List<ModFile> contentDiff;
        /** 房客多出来、房主没有的 Mod 文件名。 */
        public final List<String> extra;
        public final boolean versionMismatch;
        /** 一行短提示，房间页直接用（不含句号与换行）。 */
        public final String notice;

        Diff(List<String> lines, List<ModFile> missing, List<ModFile> contentDiff,
             List<String> extra, boolean versionMismatch, String notice) {
            this.lines = lines;
            this.missing = missing;
            this.contentDiff = contentDiff;
            this.extra = extra;
            this.versionMismatch = versionMismatch;
            this.notice = notice;
        }

        public boolean same() {
            return lines.isEmpty();
        }

        /**
         * 是否「不装就不能进房」。
         *
         * <p>只认版本 / 加载器不同、房主的 Mod 缺了或同名内容不同这几种；房客自己多装的那几个
         * （小地图、输入法修复之类的辅助 Mod）不算 —— 以前把它们也算成「必须装同款环境」，
         * 结果玩家明明和房主装了同一套 Mod 还是被拦着重复下载。</p>
         */
        public boolean blocking() {
            return versionMismatch || !missing.isEmpty();
        }
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    private static String normHash(String h) {
        return h == null ? "" : h.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Mod 的「项目基名」：去掉 .jar、构建号、MC 版本段和加载器后缀后剩下的那一段，用来认
     * 「同一个 Mod 的不同构建」。
     *
     * <p>例：{@code sodium-fabric-0.6.13+build.1.jar}、{@code sodium-0.6.12.jar}、
     * {@code Sodium-1.20.1-0.5.8.jar} 都归到 {@code sodium}；
     * {@code jei-1.20.1-forge-15.2.0.27.jar} 归到 {@code jei}。</p>
     */
    public static String baseKey(String name) {
        String s = lower(name);
        if (s.endsWith(".jar")) s = s.substring(0, s.length() - 4);
        // 从第一个「像版本 / 加载器 / MC 版本」的段开始整段砍掉。之所以不从尾巴往前扔，
        // 是因为尾部常跟一个自由后缀（create-1.20.1-0.5.1.f 的 f），从尾巴扔会一步卡死。
        String[] parts = s.split("[-_ .]+");
        int cut = parts.length;
        for (int i = 1; i < parts.length; i++) {
            if (parts[i].isEmpty() || looksLikeVersionOrTag(parts[i])) {
                cut = i;
                break;
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cut; i++) {
            if (parts[i].isEmpty()) continue;
            if (sb.length() > 0) sb.append('-');
            sb.append(parts[i]);
        }
        String k = sb.toString();
        return k.isEmpty() ? s : k;
    }

    /** 这一段是不是版本号 / 加载器名 / MC 版本这种「跟构建走」的尾巴。 */
    private static boolean looksLikeVersionOrTag(String p) {
        switch (p) {
            case "fabric": case "forge": case "neoforge": case "quilt": case "rift":
            case "mc": case "minecraft": case "mod": case "jar":
            case "all": case "dev": case "release": case "beta": case "alpha":
            case "snapshot": case "rc": case "pre": case "hotfix": case "universal":
            case "universial": case "client": case "server": case "common":
                return true;
            default:
                break;
        }
        // 0.6.13 / v1.2.3 / 1.20.1 / 0.6.13+build.1 / 47.4.29 / 15.2.0.27
        return p.matches("v?\\d+(\\D.*)?"); 
    }

    /**
     * 房主环境（this）与房客当前实例（mine）的差异；mine 为 null 表示房客没有可比的实例。
     *
     * <p>Mod 先按内容（SHA-1）配对：同一份字节就算被改了文件名也算一致 —— 玩家把
     * {@code xxx.jar} 下成 {@code xxx (1).jar} 很常见，以前按文件名比对会整份判成「缺 Mod」。
     * 配不上再按文件名找：名字在但哈希不同 = 同名不同内容（房主换过版本）；
     * 房主的清单里没带哈希时退化为「名字 + 大小」比对，避免永远判不一致、怎么装都装不完。</p>
     */
    public Diff diff(RoomEnv mine) {
        List<String> lines = new ArrayList<>();
        List<ModFile> missing = new ArrayList<>();
        List<ModFile> contentDiff = new ArrayList<>();
        List<String> extra = new ArrayList<>();
        boolean versionMismatch = false;
        if (mine == null) {
            lines.add("你还没有选中任何实例，房间需要 " + summary() + "。");
            versionMismatch = true;
            missing.addAll(mods);
            return new Diff(lines, missing, contentDiff, extra, true, "还没选中实例");
        }
        boolean mcOk = mcVersion.equals(mine.mcVersion);
        boolean loaderOk = loader.equals(mine.loader);
        List<String> bits = new ArrayList<>();
        if (!mcOk) {
            lines.add("游戏版本不同：房主 " + mcVersion + "，你 " + mine.mcVersion + "。");
            bits.add("游戏版本不同");
            versionMismatch = true;
        }
        if (!loaderOk) {
            lines.add("加载器不同：房主 " + loaderLabel() + "，你 " + mine.loaderLabel() + "。");
            bits.add("加载器不同");
            versionMismatch = true;
        } else if (!loaderVersion.isEmpty() && !mine.loaderVersion.isEmpty()
                && !loaderVersion.equals(mine.loaderVersion)) {
            // 只提示、不拦：同一个加载器的小版本差（Forge 47.3 / 47.4 这类）照样能连上房主的局，
            // 以前把它算成「环境不一致」会把玩家卡在安装框前，明明能进游戏也被要求重下一遍。
            lines.add("加载器版本不同：房主 " + loaderLabel() + " " + loaderVersion
                    + "，你 " + mine.loaderVersion + "（一般能进，崩了再对齐）。");
            bits.add("加载器版本不同");
        }

        // 房客侧建两张表：按内容（SHA-1）和按文件名，内容优先
        java.util.Map<String, java.util.ArrayDeque<ModFile>> bySha = new java.util.HashMap<>();
        java.util.Map<String, ModFile> byName = new java.util.HashMap<>();
        java.util.Map<String, java.util.ArrayDeque<ModFile>> byBase = new java.util.HashMap<>();
        for (ModFile m : mine.mods) {
            byName.putIfAbsent(lower(m.name()), m);
            byBase.computeIfAbsent(baseKey(m.name()), k -> new java.util.ArrayDeque<>()).add(m);
            String h = normHash(m.sha1());
            if (!h.isEmpty()) bySha.computeIfAbsent(h, k -> new java.util.ArrayDeque<>()).add(m);
        }
        java.util.Set<ModFile> used = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        int sameCount = 0;
        for (ModFile m : mods) {
            String h = normHash(m.sha1());
            ModFile hit = null;
            if (!h.isEmpty()) {
                java.util.ArrayDeque<ModFile> q = bySha.get(h);
                while (q != null && !q.isEmpty() && hit == null) {
                    ModFile c = q.poll();
                    if (!used.contains(c)) hit = c;
                }
            }
            if (hit == null) {
                ModFile named = byName.get(lower(m.name()));
                if (named != null && !used.contains(named)) {
                    // 房主清单没带哈希：只按名字 +（有就按）大小算，别因为缺哈希永远判不一致
                    boolean contentOk = h.isEmpty()
                            ? (m.size() <= 0 || named.size() <= 0 || named.size() == m.size())
                            : h.equals(normHash(named.sha1()));
                    if (contentOk) {
                        hit = named;
                    } else {
                        used.add(named);
                        contentDiff.add(m);
                        continue;
                    }
                }
            }
            if (hit == null) {
                // 最后一层：按「项目基名」认。玩家自己下的 Mod 文件名常带构建号 / 加载器后缀
                // （sodium-fabric-0.6.13+build.1.jar 对房主的 sodium-0.6.12.jar），内容肯定不同，
                // 但那就是同一个 Mod，进游戏一般照常能连 —— 以前没有这一层，整份被判成「缺 Mod」，
                // 于是玩家明明自己对齐过 Mod，还是被大厅拦着重下一遍。
                java.util.ArrayDeque<ModFile> qb = byBase.get(baseKey(m.name()));
                while (qb != null && !qb.isEmpty() && hit == null) {
                    ModFile c = qb.poll();
                    if (!used.contains(c)) hit = c;
                }
                if (hit != null) {
                    used.add(hit);
                    contentDiff.add(m);
                    continue;
                }
            }
            if (hit == null) {
                missing.add(m);
            } else {
                used.add(hit);
                sameCount++;
            }
        }
        for (ModFile m : mine.mods) {
            if (!used.contains(m)) extra.add(m.name());
        }

        if (!missing.isEmpty()) {
            lines.add("Mod 不足：房主装了 " + mods.size() + " 个，你这边一致 " + sameCount
                    + " 个，还差 " + missing.size() + " 个。");
            bits.add("缺 " + missing.size() + " 个 Mod");
        }
        if (!contentDiff.isEmpty()) {
            lines.add("Mod 版本可能不同：" + contentDiff.size() + " 个（房主那批是另一个构建，文件名不一样）。"
                    + "这种一般照常能进，崩了再点「对齐环境」。");
            bits.add(contentDiff.size() + " 个 Mod 版本不同");
        }
        if (!extra.isEmpty()) {
            lines.add("你这边多出 " + extra.size() + " 个房主没有的 Mod，进游戏可能崩（点「对齐环境」会先挪到 mods-disabled）。");
            bits.add("多 " + extra.size() + " 个 Mod");
        }
        String notice = bits.isEmpty() ? "" : String.join(" · ", bits);
        return new Diff(lines, missing, contentDiff, extra, versionMismatch, notice);
    }
}
