package com.jwh.launcher.game;

import com.jwh.launcher.config.ConfigManager;
import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.util.AuthlibInject;
import com.jwh.launcher.util.Json;
import com.jwh.launcher.util.OSUtil;
import com.jwh.launcher.util.SkinServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 游戏启动核心：解析版本 JSON、组装 JVM 与游戏参数、启动进程并转发日志。
 * 支持正版（msa）与离线（legacy）两种身份。
 */
public class GameLauncher {

    private final LauncherConfig config;

    public GameLauncher(LauncherConfig config) {
        this.config = config;
    }

    /** NeoForge/Forge 启动必须的 JDK 模块开放参数（反射访问 IMPL_LOOKUP 等内部 API，通用做法）。 */
    private static final String[] LOADER_ADD_OPENS = {
            "--add-opens", "java.base/java.lang=ALL-UNNAMED",
            "--add-opens", "java.base/java.lang.invoke=ALL-UNNAMED",
            "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
            "--add-opens", "java.base/java.io=ALL-UNNAMED",
            "--add-opens", "java.base/java.net=ALL-UNNAMED",
            "--add-opens", "java.base/java.nio=ALL-UNNAMED",
            "--add-opens", "java.base/java.util=ALL-UNNAMED",
            "--add-opens", "java.base/java.util.concurrent=ALL-UNNAMED",
            "--add-opens", "java.base/java.util.zip=ALL-UNNAMED",
            "--add-opens", "java.base/java.text=ALL-UNNAMED",
            "--add-opens", "java.base/java.math=ALL-UNNAMED",
            "--add-opens", "java.base/java.time=ALL-UNNAMED",
            "--add-opens", "java.base/sun.security.util=ALL-UNNAMED",
            "--add-opens", "java.base/sun.reflect=ALL-UNNAMED",
            "--add-opens", "java.desktop/java.awt=ALL-UNNAMED",
            "--add-opens", "java.desktop/javax.swing=ALL-UNNAMED",
            "--add-opens", "java.desktop/java.awt.image=ALL-UNNAMED",
            "--add-opens", "java.desktop/sun.awt=ALL-UNNAMED",
            "--add-opens", "java.desktop/sun.java2d=ALL-UNNAMED",
            "--add-opens", "java.desktop/sun.font=ALL-UNNAMED",
    };

    /**
     * NeoForge 1.21+ 官方启动结构（来自官方 installer 的 data/win_args.txt，已实测跑通）。
     * 官方结构必须走 bootstraplauncher：-p 模块路径 + 定向 JPMS 开放 + 官方 ignoreList
     * + legacyClassPath（84 个库）+ lwjgl natives 目录 + BootstrapLauncher 主类 + neoforgeclient 目标。
     * 依赖启动器内置清单资源（neoforge-21.1.264-lcp.txt / -natives.txt），不依赖网络元数据。
     */
    private static final List<String> NEOFORGE_MODULE_PATH = List.of(
            "cpw/mods/bootstraplauncher/2.0.2/bootstraplauncher-2.0.2.jar",
            "cpw/mods/securejarhandler/3.0.8/securejarhandler-3.0.8.jar",
            "org/ow2/asm/asm-commons/9.10.1/asm-commons-9.10.1.jar",
            "org/ow2/asm/asm-util/9.10.1/asm-util-9.10.1.jar",
            "org/ow2/asm/asm-analysis/9.10.1/asm-analysis-9.10.1.jar",
            "org/ow2/asm/asm-tree/9.10.1/asm-tree-9.10.1.jar",
            "org/ow2/asm/asm/9.10.1/asm-9.10.1.jar",
            "net/neoforged/JarJarFileSystems/0.4.1/JarJarFileSystems-0.4.1.jar");

    /** 官方 ignoreList：这些模块 jar 不进 legacyClassPath 的"游戏侧"，交给模块系统。 */
    private static final String NEOFORGE_IGNORE_LIST =
            "bootstraplauncher-2.0.2.jar,securejarhandler-3.0.8.jar,"
                    + "asm-commons-9.10.1.jar,asm-util-9.10.1.jar,asm-analysis-9.10.1.jar,"
                    + "asm-tree-9.10.1.jar,asm-9.10.1.jar,JarJarFileSystems-0.4.1.jar";

    /** 官方定向 JPMS 开放/导出（只对 securejarhandler 模块开放，勿改回 ALL-UNNAMED）。 */
    private static final String[][] NEOFORGE_JPMS = {
            {"--add-opens", "java.base/java.util.jar=cpw.mods.securejarhandler"},
            {"--add-opens", "java.base/java.lang.invoke=cpw.mods.securejarhandler"},
            {"--add-exports", "java.base/sun.security.util=cpw.mods.securejarhandler"},
            {"--add-exports", "jdk.naming.dns/com.sun.jndi.dns=java.naming"},
    };

    /** 已组装完成的启动命令。 */
    public record LaunchCommand(List<String> command, Path workingDir) {
    }

    /** 预检查缺失文件，返回缺失描述列表（空 = 就绪）。 */
    public List<String> checkMissing(String versionId) throws IOException {
        List<String> missing = new ArrayList<>();
        Path vd = config.versionsPath().resolve(versionId);
        if (!Files.exists(vd.resolve(versionId + ".json"))) {
            missing.add("缺少版本 JSON，请先安装该版本");
            return missing;
        }
        Path jar = vd.resolve(versionId + ".jar");
        if (!Files.exists(jar)) {
            // 加载器版本可能继承基础版本的主程序
            boolean inheritedOk = false;
            try {
                JSONObject v = new JSONObject(Files.readString(vd.resolve(versionId + ".json"), StandardCharsets.UTF_8));
                String inh = v.optString("inheritsFrom", "");
                if (!inh.isBlank()) {
                    Path baseJar = config.versionsPath().resolve(inh).resolve(inh + ".jar");
                    inheritedOk = Files.exists(baseJar);
                }
            } catch (Exception ignored) {
            }
            if (!inheritedOk) {
                missing.add("缺少游戏主程序 jar，请先安装或修复该版本");
            }
        }
        return missing;
    }

    /**
     * 该版本官方要求的 Java 主版本：
     * 优先读版本 JSON 的 javaVersion.majorVersion（官方标注，随新版本自动更新）；
     * 缺失时用推荐表兜底。
     */
    public int requiredJavaMajor(String versionId) {
        // 先沿 inheritsFrom 链读官方 javaVersion.majorVersion（1.21.1 的 json 自带 21）。
        // 深度放宽到 8 层并防环：整合包实例 → 加载器 → 原版已经有 3 层，
        // 有些包的 json 中间还夹一层，写死 3 层会读不到而掉进下面的猜测逻辑。
        String cur = versionId;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int depth = 0; depth < 8 && cur != null && !cur.isBlank() && seen.add(cur); depth++) {
            try {
                Path p = config.versionsPath().resolve(cur).resolve(cur + ".json");
                if (!Files.exists(p)) break;
                JSONObject v = new JSONObject(Files.readString(p, StandardCharsets.UTF_8));
                JSONObject jv = Json.optObj(v, "javaVersion");
                if (jv != null && jv.has("majorVersion")) {
                    int m = jv.optInt("majorVersion", -1);
                    if (m > 0) return m;
                }
                cur = v.optString("inheritsFrom", "");
            } catch (Exception ignored) {
                break;
            }
        }
        // json 里没写 javaVersion、继承链也在中途断了（例如加载器目录的 json 没有、原版目录被合并掉）：
        // 先从 id 本身认 MC 版本。neoforge-21.1.252 这类型号是「MC 1.21.1 + NeoForge 21.1.252」，
        // fabric-loader-0.16.10-1.21.1 / room-1.21.1-… 则直接带 1.21.1。
        // 少了这一步，1.21.1 的加载器目录会一路掉到 17 的兜底值，启动时就不会自动换到 Java 21。
        String idMc = mcVersionFromId(versionId);
        if (idMc != null) {
            int m = JavaFinder.recommendJavaMajor(idMc);
            if (m > 0) return m;
        }
        // 再读这个实例真正要跑的主程序 class 文件版本
        // —— 65 → Java 21、61 → Java 17、52 → Java 8，是最硬的证据。
        int byClass = javaMajorFromGameJar(versionId);
        if (byClass > 0) return byClass;
        // 最后才看版本号，而且只认「1.x」这种真的像 MC 版本的 id。
        // 整合包实例名可能是「zombie-invade-100-days」这种，按数字段解析会得到 Java 25 的天大误判，
        // 后果是让玩家装一个完全用不上的 Java。
        String mc = gameBaseVersion(versionId);
        if (mc != null && mc.matches("1\\.[0-9]+(\\.[0-9]+)?")) {
            int m = JavaFinder.recommendJavaMajor(mc);
            if (m > 0) return m;
        }
        return 17;
    }

    /**
     * 从版本 / 实例 id 里认出基础 MC 版本（只有 json 链读不到时才用），认不出返回 null。
     *
     * <p>{@code neoforge-21.1.252} 是「MC 1.21.1 + NeoForge 21.1.252」，{@code fabric-loader-0.16.10-1.21.1}、
     * {@code room-1.21.1-fabric-0.16.10-ab12cd} 里直接带 1.21.1，都能还原出来。</p>
     */
    static String mcVersionFromId(String id) {
        if (id == null || id.isBlank()) return null;
        java.util.regex.Matcher nf = java.util.regex.Pattern
                .compile("(?:^|[-_])neoforge-(\\d{1,2})\\.(\\d{1,2})\\.", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(id);
        if (nf.find()) return "1." + nf.group(1) + "." + nf.group(2);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?<![0-9])1\\.(\\d{1,2})(?:\\.(\\d{1,2}))?(?![0-9])")
                .matcher(id);
        if (m.find()) {
            return m.group(2) == null ? "1." + m.group(1) : "1." + m.group(1) + "." + m.group(2);
        }
        return null;
    }

    /** 沿继承链找到真正的基础 MC 版本号（1.21.1 / 1.20.1）；找不到返回 null。 */
    private String gameBaseVersion(String versionId) {
        String cur = versionId;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int depth = 0; depth < 8 && cur != null && !cur.isBlank() && seen.add(cur); depth++) {
            if (cur.matches("1\\.[0-9]+(\\.[0-9]+)?")) return cur;
            try {
                Path p = config.versionsPath().resolve(cur).resolve(cur + ".json");
                if (!Files.exists(p)) break;
                JSONObject v = new JSONObject(Files.readString(p, StandardCharsets.UTF_8));
                cur = v.optString("inheritsFrom", "");
            } catch (Exception ignored) {
                break;
            }
        }
        return null;
    }

    /**
     * 读游戏主程序 jar 里 Main.class 的 class 文件版本，换算成 Java 主版本（65 → 21）。
     * 读不到返回 -1。
     */
    private int javaMajorFromGameJar(String versionId) {
        String cur = versionId;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int depth = 0; depth < 8 && cur != null && !cur.isBlank() && seen.add(cur); depth++) {
            Path dir = config.versionsPath().resolve(cur);
            Path jar = dir.resolve(cur + ".jar");
            if (Files.isRegularFile(jar)) {
                int major = classFileMajor(jar);
                if (major >= 45) {
                    int java = major - 44;
                    if (java >= 8 && java <= 30) return java;
                }
            }
            try {
                Path p = dir.resolve(cur + ".json");
                if (!Files.exists(p)) break;
                JSONObject v = new JSONObject(Files.readString(p, StandardCharsets.UTF_8));
                cur = v.optString("inheritsFrom", "");
            } catch (Exception ignored) {
                break;
            }
        }
        return -1;
    }

    /** 取 jar 里游戏主类的 class 文件主版本号（0xCAFEBABE 后第 6、7 字节）；读不到返回 -1。 */
    private static int classFileMajor(Path jar) {
        String[] candidates = {
                "net/minecraft/client/main/Main.class",
                "net/minecraft/client/Minecraft.class"
        };
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile())) {
            for (String name : candidates) {
                var e = zf.getEntry(name);
                if (e == null) continue;
                try (var in = zf.getInputStream(e)) {
                    byte[] head = in.readNBytes(8);
                    if (head.length < 8) continue;
                    if ((head[0] & 0xFF) != 0xCA || (head[1] & 0xFF) != 0xFE) continue;
                    return ((head[6] & 0xFF) << 8) | (head[7] & 0xFF);
                }
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    /** 是否 1.21+ NeoForge：按继承的基础 MC 版本判定（1.21.0 起走内置清单 JPMS 分支）；解析失败保守返回 false。 */
    private static boolean isModernNeoForge(JSONObject v) {
        String inh = v == null ? "" : v.optString("inheritsFrom", "");
        if (inh.isBlank()) return false;
        String[] p = inh.split("[^0-9]+");
        try {
            int major = p.length > 0 ? Integer.parseInt(p[0]) : 0;
            int minor = p.length > 1 ? Integer.parseInt(p[1]) : 0;
            return major > 1 || (major == 1 && minor >= 21);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** 是否 NeoForge 21.9+ 新启动架构（mainClass = net.neoforged.fml.startup.*，纯 classpath 直启）。 */
    private static boolean isStartupNeoForge(JSONObject v) {
        return v != null && v.optString("mainClass", "").startsWith("net.neoforged.fml.startup.");
    }

    /**
     * 这个实例要用哪一代 NeoForge 引导启动，返回加载器版本号；不是 NeoForge（或判断不出）返回空串。
     *
     * <p>只认目录名前缀是不够的：联机房间实例（room-1.21.1-neoforge-21.1.268-ab12cd）和整合包实例
     * 都是把某个 NeoForge 版本目录整份复制后改名而来，json 只有 mainClass=BootstrapLauncher，
     * 既没有 libraries 也没有 jvm 参数。按普通版本组装命令时会拿不到 bootstraplauncher 等模块，
     * 游戏起来直接「找不到主类」退出。</p>
     *
     * <p>取值顺序：标准 neoforge-&lt;ver&gt; 目录名 → 版本目录内安装期写下的 win_args 缓存
     * （fml.neoForgeVersion 最权威）→ 目录名里的 -neoforge-&lt;ver&gt; 片段 → 本地已装的那一代
     * universal/client 反推（老整合包实例兜底）。</p>
     */
    private String neoForgeLoaderVersion(String versionId, JSONObject v) {
        String id = versionId == null ? "" : versionId;
        if (id.isBlank()) return "";
        String lower = id.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("neoforge-")) return id.substring("neoforge-".length()).trim();
        // 整合包实例的 json 自带完整 libraries/arguments，本来就按 json 组装且能正常启动，
        // 不能被这里的兜底抢走改道（会丢掉它自己的 jvm 参数，等同于把一个能跑的整合包改坏）。
        if (hasOwnLaunchMeta(v)) return "";
        Path vd = config.versionsPath().resolve(id);
        try {
            String byArgs = readKeyValues(vd.resolve("neoforge-args.txt")).get("fml.neoForgeVersion");
            if (byArgs != null && !byArgs.isBlank()) return byArgs.trim();
        } catch (Exception ignored) {
        }
        int at = lower.indexOf("-neoforge-");
        if (at >= 0) {
            String rest = id.substring(at + "-neoforge-".length());
            // 先截最短的「x.y.z」，再用本地库验证这一代确实装了：房间实例尾部还挂着房间哈希
            // （-dda959），整合包尾部可能还有别的词，整段当版本号会拼出 21.1.268-noargs01 这种库路径。
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^(\\d+\\.\\d+(?:\\.\\d+)?)").matcher(rest);
            if (m.find()) {
                String cand = m.group(1);
                if (neoForgeJarsPresent(cand)) return cand;
                // 预发布尾缀（21.1.268-beta）属于版本号本身，接上再验一次
                java.util.regex.Matcher pre = java.util.regex.Pattern
                        .compile("^(\\d+\\.\\d+(?:\\.\\d+)?-[0-9A-Za-z.]+)").matcher(rest);
                if (pre.find() && neoForgeJarsPresent(pre.group(1))) return pre.group(1);
                String installed = installedNeoForgeVersion();
                if (!installed.isBlank()) return installed;
                return cand;
            }
        }
        if (v != null && v.optString("mainClass", "").contains("bootstraplauncher")) {
            return installedNeoForgeVersion();
        }
        return "";
    }

    /** 版本 json 自己带启动元数据（libraries / arguments）：这类实例不需要按目录名反推加载器。 */
    private static boolean hasOwnLaunchMeta(JSONObject v) {
        if (v == null) return false;
        var libs = v.optJSONArray("libraries");
        if (libs != null && !libs.isEmpty()) return true;
        return v.optJSONObject("arguments") != null;
    }

    /** libraries 里这一代 NeoForge 的 universal/client 是否都在（用来判定版本号候选是否真实存在）。 */
    private boolean neoForgeJarsPresent(String loaderVersion) {
        if (loaderVersion == null || loaderVersion.isBlank()) return false;
        Path dir = config.librariesPath().resolve("net/neoforged/neoforge").resolve(loaderVersion);
        return Files.isRegularFile(dir.resolve("neoforge-" + loaderVersion + "-universal.jar"))
                && Files.isRegularFile(dir.resolve("neoforge-" + loaderVersion + "-client.jar"));
    }

    /** 从 libraries 里已装的 neoforge universal+client 反推加载器版本（多个时取最新的那一代）。 */
    private String installedNeoForgeVersion() {
        Path root = config.librariesPath().resolve("net/neoforged/neoforge");
        if (!Files.isDirectory(root)) return "";
        try (var s = Files.list(root)) {
            return s.filter(Files::isDirectory)
                    .filter(d -> {
                        String n = d.getFileName().toString();
                        return Files.isRegularFile(d.resolve("neoforge-" + n + "-universal.jar"))
                                && Files.isRegularFile(d.resolve("neoforge-" + n + "-client.jar"));
                    })
                    .max(java.util.Comparator.comparingLong(d -> d.toFile().lastModified()))
                    .map(d -> d.getFileName().toString())
                    .orElse("");
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * 引导清单（neoforge-*.txt / neoforge-args.txt）所在目录：派生实例优先用自己目录里复制来的那份，
     * 没有时回退到同版本号的 neoforge-&lt;ver&gt; 安装目录，最后才用内置 21.1.264 兜底。
     */
    private Path neoForgeAssetsDir(Path versionDir, String loaderVersion) {
        if (Files.exists(versionDir.resolve("neoforge-args.txt"))
                || Files.exists(versionDir.resolve("neoforge-lcp.txt"))) {
            return versionDir;
        }
        Path base = config.versionsPath().resolve("neoforge-" + loaderVersion);
        if (Files.exists(base.resolve("neoforge-args.txt"))
                || Files.exists(base.resolve("neoforge-lcp.txt"))) {
            return base;
        }
        return versionDir;
    }

    /** 直达服务器 / 直达存档用：本线程本次组装是否带 quickPlay，影响 version.json 里 rules 的 features 判定。 */
    private final ThreadLocal<Boolean> quickPlayActive = ThreadLocal.withInitial(() -> false);
    /** 本次是否带 quickPlaySingleplayer（房主建房后直接进选中的存档）。 */
    private final ThreadLocal<Boolean> quickPlaySingleActive = ThreadLocal.withInitial(() -> false);

    /** 组装启动命令（普通启动：进游戏停在主菜单）。 */
    public LaunchCommand buildCommand(String versionId, LauncherConfig.Account account,
                                      Path javaExe, SkinServer skin) throws IOException {
        return buildCommand(versionId, account, javaExe, skin, null);
    }

    /**
     * 组装启动命令，可选直达服务器。
     *
     * @param quickPlay 服务器地址（{@code host} 或 {@code host:port}）；null/空 = 普通启动
     */
    public LaunchCommand buildCommand(String versionId, LauncherConfig.Account account,
                                      Path javaExe, SkinServer skin, String quickPlay) throws IOException {
        return buildCommand(versionId, account, javaExe, skin, quickPlay, null);
    }

    /**
     * 组装启动命令，可直达服务器或直达本地存档。
     *
     * @param quickPlaySingleplayer 存档文件夹名（saves 下的 levelId）；null/空 = 不直达存档
     */
    public LaunchCommand buildCommand(String versionId, LauncherConfig.Account account,
                                      Path javaExe, SkinServer skin, String quickPlay,
                                      String quickPlaySingleplayer) throws IOException {
        // 房客在房间里已经连上房主、却回主页点了一次普通「启动游戏」时，也要直接进房：
        // 这时 state 是 guest-ready，取它的地址补进来。房主/已退出房间（idle）都不会命中。
        String addr = quickPlay;
        if (addr == null || addr.isBlank()) addr = activeGuestAddress();
        boolean qp = addr != null && !addr.isBlank();
        String sp = quickPlaySingleplayer == null ? "" : quickPlaySingleplayer.trim();
        boolean qsp = !sp.isEmpty();
        quickPlayActive.set(qp);
        quickPlaySingleActive.set(qsp);
        try {
            return buildCommand0(versionId, account, javaExe, skin, qp ? addr.trim() : "", sp);
        } finally {
            quickPlayActive.set(false);
            quickPlaySingleActive.set(false);
        }
    }

    /** 当前是否有「房客已连上房主」的房间；有则返回 10.144.144.1:端口。 */
    private static String activeGuestAddress() {
        try {
            com.jwh.launcher.net.RelayService.State s = com.jwh.launcher.net.RelayService.state();
            if (s != null && s.isGuest() && s.ready() && !s.url.isBlank()) return s.url;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 该版本或它继承的基础版本里，arguments.game 是否声明了 quickPlayMultiplayer。 */
    private static boolean supportsQuickPlayArg(JSONObject v, JSONObject base) {
        return declaresArg(v, "--quickPlayMultiplayer") || declaresArg(base, "--quickPlayMultiplayer");
    }

    /** 该版本或它继承的基础版本里，arguments.game 是否声明了 quickPlaySingleplayer。 */
    private static boolean supportsQuickPlaySingleArg(JSONObject v, JSONObject base) {
        return declaresArg(v, "--quickPlaySingleplayer") || declaresArg(base, "--quickPlaySingleplayer");
    }

    private static boolean declaresArg(JSONObject o, String arg) {
        if (o == null) return false;
        JSONObject args = Json.optObj(o, "arguments");
        if (args == null) return false;
        JSONArray game = args.optJSONArray("game");
        if (game == null) return false;
        for (int i = 0; i < game.length(); i++) {
            Object e = game.get(i);
            if (e instanceof JSONObject obj) {
                Object val = obj.opt("value");
                if (val instanceof JSONArray arr) {
                    for (int j = 0; j < arr.length(); j++) {
                        if (arg.equals(arr.optString(j, ""))) return true;
                    }
                } else if (val instanceof String s && s.contains(arg)) {
                    return true;
                }
            } else if (e instanceof String s && s.contains(arg)) {
                return true;
            }
        }
        return false;
    }

    /** 组装启动命令。account 可为 null（将尝试不传身份参数，一般不推荐）。skin 为离线皮肤注入服务（可 null）。 */
    private LaunchCommand buildCommand0(String versionId, LauncherConfig.Account account,
                                        Path javaExe, SkinServer skin, String quickPlay,
                                        String quickPlaySingleplayer) throws IOException {
        JSONObject v = new JSONObject(Files.readString(
                config.versionsPath().resolve(versionId).resolve(versionId + ".json"),
                StandardCharsets.UTF_8));
        // NeoForge 1.21+（inheritsFrom 1.21+，version.json 无自带库/jvm）走官方 bootstraplauncher
        // 内置清单 JPMS 结构；1.20.2 及更早（version.json 自带依赖库与完整 jvm 模块参数）走下方
        // version.json 驱动的老模块模式，避免误用 21.x 内置库清单造成跨版本错配。
        // NeoForge 21.9+ 换了启动架构（mainClass = net.neoforged.fml.startup.*）：版本 json 自带
        // 完整 mainClass/arguments/libraries，classpath 直启，不再走 BootstrapLauncher 模块模式。
        // 不能只认「neoforge-」开头的目录名：room-* 联机实例、整合包实例都是把某个 NeoForge
        // 版本目录整份复制后改名的，json 里只有 mainClass=cpw.mods.bootstraplauncher.BootstrapLauncher，
        // 没有 libraries / jvm 参数。若按普通版本走下面的 classpath 分支，命令行里只有原版库，
        // JVM 起来就 ClassNotFoundException 退出码 1，玩家侧表现为「一直让修复」。
        String nfLoader = neoForgeLoaderVersion(versionId, v);
        if (!nfLoader.isEmpty() && isModernNeoForge(v) && !isStartupNeoForge(v)) {
            return buildNeoForgeCommand(versionId, nfLoader, account, javaExe, skin, quickPlay, quickPlaySingleplayer);
        }

        // 加载器版本（NeoForge/Fabric 等）通过 inheritsFrom 继承基础版本（如 1.21.1）：
        // 启动时合并基础版本的 jar、依赖库与 assets 索引
        JSONObject base = null;
        String inherited = v.optString("inheritsFrom", "");
        if (!inherited.isBlank()) {
            Path bp = config.versionsPath().resolve(inherited).resolve(inherited + ".json");
            if (Files.exists(bp)) {
                base = new JSONObject(Files.readString(bp, StandardCharsets.UTF_8));
            }
        }
        JSONArray mergedLibs = mergeLibraries(base, v);

        // Forge 老格式（1.20.x 及更早）走 bootstraplauncher 模块模式：version.json 的
        // arguments.jvm 含 -p + --add-modules ALL-MODULE-PATH。该模式下 MC 主程序由
        // MinecraftLocator 按 --fml.mcpVersion 从 libraries/net/minecraft/client/ 的
        // client-*-srg.jar 加载（官方安装器生成），classpath 若再带继承版本的原版 jar，
        // 模块解析会报 ResolutionException（minecraft 与 _1._20._1 重复导出 MC 包），
        // 因此模块模式下不追加继承版本的原版 jar。
        boolean moduleMode = false;
        JSONObject args0 = Json.optObj(v, "arguments");
        if (args0 != null && args0.has("jvm")) {
            JSONArray jvmArr = args0.optJSONArray("jvm");
            if (jvmArr != null) {
                for (int i = 0; i < jvmArr.length() && !moduleMode; i++) {
                    Object o = jvmArr.get(i);
                    if (o instanceof String s) {
                        if ("--add-modules".equals(s)) moduleMode = true;
                    } else if (o instanceof JSONObject obj) {
                        Object val = obj.opt("value");
                        if (val instanceof JSONArray arr) {
                            for (int j = 0; j < arr.length(); j++) {
                                if ("--add-modules".equals(arr.getString(j))) { moduleMode = true; break; }
                            }
                        } else if (val instanceof String sv && "--add-modules".equals(sv)) {
                            moduleMode = true;
                        }
                    }
                }
            }
        }

        // --- classpath：主 jar + 全部规则过滤后的库 ---
        List<String> classpath = new ArrayList<>();
        // 清单声明了 artifact（有 path/url）但磁盘不存在 → 启动前必须拦下来。
        // 旧逻辑只会静默跳过，游戏起来后必然 NoClassDefFoundError 并以退出码 1 结束，
        // 用户只看到「未检测到明显的 Mod 依赖问题」，完全找不到原因（实测 commons-io 缺失）。
        List<String[]> missingLibs = new ArrayList<>();
        Path ownJar = config.versionsPath().resolve(versionId).resolve(versionId + ".jar");
        if (Files.exists(ownJar)) {
            classpath.add(ownJar.toString());
        }
        // 加载器版本的 ownJar 已是合并/补丁后的客户端（Forge/NeoForge 的 patched client、
        // Fabric/Quilt 直接就是原版 jar），完整包含原版类。若再追加继承版本的原版 jar，
        // 模块模式启动（Forge 1.20.x 的 -p + --add-modules ALL-MODULE-PATH）会出现两个
        // MC jar 同时参与模块解析，报 ResolutionException（minecraft 与 _1._20._1
        // 重复导出 net.minecraft.client.main）。模块模式下 MC 类由 MinecraftLocator
        // 提供（srg jar），也不回退原版 jar；仅非模块模式且本版本没有自己的 jar 时
        // 才追加继承版本的原版 jar。
        if (base != null && !Files.exists(ownJar) && !moduleMode) {
            Path baseJar = config.versionsPath().resolve(inherited).resolve(inherited + ".jar");
            if (Files.exists(baseJar)) {
                classpath.add(baseJar.toString());
            }
        }
        Set<String> nativeDirs = new LinkedHashSet<>();
        JSONArray libs = mergedLibs;
        if (libs != null) {
            for (int i = 0; i < libs.length(); i++) {
                JSONObject lib = libs.getJSONObject(i);
                if (!rulesAllow(lib.optJSONArray("rules"))) continue;
                String name = lib.optString("name");
                if (name.isBlank()) continue;
                String[] parts = name.split(":");
                // 优先用 downloads.artifact.path（老加载器 profile 的 name 带 @jar 后缀，
                // 按坐标拼路径会把 @jar 写进文件名导致漏库）；无 path 时按坐标兜底并去掉 @jar。
                JSONObject dl0 = Json.optObj(lib, "downloads");
                JSONObject art0 = dl0 == null ? null : Json.optObj(dl0, "artifact");
                String rel;
                String path0 = art0 == null ? "" : art0.optString("path", "");
                if (!path0.isBlank()) {
                    rel = path0;
                } else {
                    String ver = parts[2].replace("@jar", "");
                    String classifier = parts.length > 3 ? "-" + parts[3].replace("@jar", "") : "";
                    rel = parts[0].replace('.', '/') + "/" + parts[1] + "/" + ver
                            + "/" + parts[1] + "-" + ver + classifier + ".jar";
                }
                Path jar = config.librariesPath().resolve(rel);
                if (Files.exists(jar)) {
                    classpath.add(jar.toString());
                } else if (art0 != null && !path0.isBlank() && platformNeeded(rel)) {
                    missingLibs.add(new String[]{rel, jar.getFileName().toString(), path0});
                }
                // 原生库目录
                JSONObject downloads = Json.optObj(lib, "downloads");
                if (downloads != null && downloads.has("classifiers")) {
                    String osName = switch (OSUtil.currentOs()) {
                        case WINDOWS -> "natives-windows";
                        case MACOS -> "natives-osx";
                        default -> "natives-linux";
                    };
                    String nativeKey = osName + (OSUtil.arch().equals("64") ? "-64" : "");
                    if (!downloads.getJSONObject("classifiers").has(nativeKey)) {
                        nativeKey = osName;
                    }
                    if (downloads.getJSONObject("classifiers").has(nativeKey)) {
                        Path nDir = config.librariesPath()
                                .resolve(parts[0].replace('.', '/') + "/" + parts[1] + "/" + parts[2]
                                        + "/" + parts[1] + "-" + parts[2] + "-" + nativeKey + "-natives");
                        if (Files.isDirectory(nDir)) {
                            nativeDirs.add(nDir.toString());
                        }
                    }
                }
            }
        }

        // --- 命令 ---
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe.toString());

        // NeoForge/Forge 26.x 的 version.json 只带自己的 jvm 参数，原版 26.x 的
        // -Djna.tmpdir / -Dorg.lwjgl.system.SharedLibraryExtractPath /
        // -Dio.netty.native.workdir 不会自动继承；这里做一份 natives 根目录兜底，
        // 让 LWJGL/JNA/Netty 优先落到基础版本已经解压好的目录。
        Path gameDir = config.gameDirFor(versionId);
        Path nativesRoot = resolveNativesRoot(gameDir, inherited, nativeDirs);

        // 26.x 在 Java 25 上需要更大的 JVM 栈阴影页：原版 26.3 的 arguments.jvm 自带
        // -XX:StackShadowPages=32，加载器版本覆盖 JVM 参数后这项会丢失；资源重载阶段
        // 字体/纹理图集调用链较深，默认值会在 Windows 上触发原生层访问冲突
        // （退出码 -1073741819 / 0xC0000005）。这里按基础版本号补回，且只在 Windows 生效。
        if (OSUtil.currentOs() == OSUtil.OS.WINDOWS && isMc26OrNewer(inherited)) {
            cmd.add("-XX:StackShadowPages=32");
        }

        // JVM 内存：最小内存若被设得比最大内存还高，JVM 会直接拒绝启动（Initial heap size > maximum），
        // 因此 -Xms 必须夹在 -Xmx 之内。
        int xmx = Math.max(1024, config.maxMemory);
        cmd.add("-Xms" + Math.max(512, Math.min(config.minMemory, xmx)) + "M");
        cmd.add("-Xmx" + xmx + "M");
        if (versionId.startsWith("neoforge-") || versionId.startsWith("forge-")
                || versionId.contains("-forge-") || versionId.contains("-neoforge-")) {
            cmd.addAll(List.of(LOADER_ADD_OPENS));
        }
        // 补充命名模块开放（NeoForge 1.21+ 的 version.json 自带 --add-opens java.base/java.lang.invoke=
        // cpw.mods.securejarhandler 等，这里再补一层保险，覆盖更多 JDK 内部包）
        if (versionId.startsWith("neoforge-") || versionId.contains("-neoforge-")) {
            String[] moduleTargets = {
                    "cpw.mods.securejarhandler", "cpw.mods.bootstraplauncher"
            };
            String[] moduleOpens = {
                    "java.base/java.lang", "java.base/java.lang.invoke",
                    "java.base/java.lang.reflect", "java.base/java.io",
                    "java.base/java.net", "java.base/java.nio", "java.base/java.util",
                    "java.base/java.util.concurrent", "java.base/java.util.zip"
            };
            for (String target : moduleTargets) {
                for (String open : moduleOpens) {
                    cmd.add("--add-opens");
                    cmd.add(open + "=" + target);
                }
            }
            // 关闭 NeoForge 早期显示窗口（fancy loading screen）：
            // 其在部分环境下崩溃（DisplayWindow.updateModuleReads → NoSuchElementException），
            // NeoForge 官方文档（neoforged.net/meta/displayerrors）建议 earlyWindowControl=false。
            cmd.add("-Dfml.earlyWindowControl=false");
        }
        // 原生库
        if (!nativeDirs.isEmpty()) {
            cmd.add("-Djava.library.path=" + String.join(java.io.File.pathSeparator, nativeDirs));
        }
        // 26.x 原版把 natives 解压成 <natives>/lwjgl、/jna、/netty 子目录，并在
        // arguments.jvm 里用 ${natives_directory}/xxx 指向它们。加载器版本覆盖原版 jvm
        // 参数后，这里补一份路径兜底，避免 dll 落到默认临时目录；真正解决 26.x 启动
        // 崩溃的是上面的 -XX:StackShadowPages。
        Path lwjglNatives = nativesRoot.resolve("lwjgl");
        if (Files.isDirectory(lwjglNatives)) {
            cmd.add("-Dorg.lwjgl.system.SharedLibraryExtractPath=" + lwjglNatives);
            Path jnaNatives = nativesRoot.resolve("jna");
            if (Files.isDirectory(jnaNatives)) cmd.add("-Djna.tmpdir=" + jnaNatives);
            Path nettyNatives = nativesRoot.resolve("netty");
            if (Files.isDirectory(nettyNatives)) cmd.add("-Dio.netty.native.workdir=" + nettyNatives);
        }
        Path javaNatives = nativesRoot.resolve("java");
        if (Files.isDirectory(javaNatives)) {
            cmd.add("-Djava.library.path=" + javaNatives);
        }
        // 自定义 JVM 参数
        if (config.jvmArgs != null && !config.jvmArgs.isBlank()) {
            for (String s : config.jvmArgs.trim().split("\\s+")) {
                if (!s.isBlank()) cmd.add(s);
            }
        }
        // 离线一律注入 authlib-injector：新版 MC（1.21.2+ / 26.x）已不支持 legacy 离线会话，
        // 启动时游戏会用 token 调 Mojang 服务器验证，验证失败自动进入“试玩 Demo”模式。
        // 通过 -javaagent 把会话请求重定向到本地 SkinServer，模拟正版认证 → 完整版。
        // 无论是否设置了皮肤都注入（有皮肤时同时实现换肤）。
        // LittleSkin 也走同一条路：agent 指向站点 API 根，游戏发电到皮肤站验身份 + 拉皮肤披风。
        // 注入参数与主流第三方启动器的第三方登录脚本保持一致（见 util/AuthlibInject 内的逐条说明）。
        boolean injected = false;
        String injectRoot = "";
        if (account != null && account.type == LauncherConfig.Account.Type.LITTLESKIN) {
            try {
                Path agent = SkinServer.exportAgent(ConfigManager.configPath().getParent());
                injectRoot = (account.lsApiRoot == null || account.lsApiRoot.isBlank())
                        ? "https://littleskin.cn/api/yggdrasil" : account.lsApiRoot;
                AuthlibInject.append(cmd, agent, injectRoot, true);
                injected = true;
            } catch (IOException e) {
                System.err.println("[JWH] 导出 authlib-injector 失败，LittleSkin 账号将回退离线模式：" + e.getMessage());
            }
        } else if (skin != null && account != null && account.type == LauncherConfig.Account.Type.OFFLINE) {
            try {
                Path agent = SkinServer.exportAgent(ConfigManager.configPath().getParent());
                injectRoot = skin.apiRoot();
                AuthlibInject.append(cmd, agent, injectRoot, false);
                injected = true;
            } catch (IOException e) {
                System.err.println("[JWH] 导出 authlib-injector 失败，回退 legacy 模式：" + e.getMessage());
            }
        }

        // 房主自动开局域网：房主建房后启动的任何存档，进世界就自动 publishServer，
        // 不用再手动点“对局域网开放”。非房主启动不会注入。
        com.jwh.launcher.util.AutoLanInject.appendIfHosting(cmd, ConfigManager.configPath().getParent());

        // 参数模板
        Files.createDirectories(gameDir);
        // 预写 fml.toml（关闭早期显示窗口兜底）：NeoForge 官方 FAQ 指定改 config/fml.toml 的
        // earlyWindowControl=true→false；若该键缺失，FML 启动时会自动补 true。
        if (versionId.startsWith("neoforge-") || versionId.contains("-neoforge-")
                || versionId.startsWith("forge-") || versionId.contains("-forge-")) {
            try {
                Path cfgDir = gameDir.resolve("config");
                Files.createDirectories(cfgDir);
                Path cfg = cfgDir.resolve("fml.toml");
                String content = Files.exists(cfg) ? Files.readString(cfg) : "";
                if (content.contains("earlyWindowControl")) {
                    content = content.replaceAll("(?m)^(\\s*earlyWindowControl\\s*=\\s*).*$", "$1false");
                } else {
                    content += (content.isBlank() ? "" : "\n") + "\nearlyWindowControl=false\n";
                }
                Files.writeString(cfg, content);
            } catch (IOException e) {
                System.err.println("[JWH] 写 fml.toml 失败：" + e.getMessage());
            }
        }
        Path assetsRoot = config.assetsPath();
        String assetsIndex = v.optString("assets",
                base != null ? base.optString("assets", "legacy") : "legacy");
        String uuid = account == null ? OSUtil.offlineUuid("Steve") : account.uuid;
        // 离线换肤/完整模式会话令牌：注入时给非 0 令牌触发本地 hasJoined/profile 流程
        String token = account == null ? "0"
                : (account.accessToken == null || account.accessToken.isBlank() ? "0" : account.accessToken);
        // 离线本地注入：令牌用 uuid 去横线（本地 SkinServer 按它识别玩家）
        // LittleSkin 注入：令牌保持站点发的 accessToken，由 authlib-injector 拿去验身份
        if (injected && account != null && account.type == LauncherConfig.Account.Type.OFFLINE) {
            token = uuid.replace("-", "");
        }
        // 会话类型：正版=msa；LittleSkin/本地注入=mojang；注入失败回退 legacy（仅旧版 MC 可用）
        String userType;
        if (account != null && account.type == LauncherConfig.Account.Type.MICROSOFT) {
            userType = "msa";
        } else if (account != null && account.type == LauncherConfig.Account.Type.LITTLESKIN) {
            userType = injected ? "mojang" : "legacy";
        } else {
            userType = injected ? "mojang" : "legacy";
        }
        String userName = account == null ? "Steve" : account.userName;
        String versionType = v.optString("type", "release");

        java.util.Map<String, String> vars = new java.util.HashMap<>();
        vars.put("auth_player_name", userName);
        vars.put("version_name", versionId);
        vars.put("game_directory", gameDir.toString());
        vars.put("assets_root", assetsRoot.toString());
        vars.put("assets_index_name", assetsIndex);
        vars.put("auth_uuid", uuid.replace("-", ""));
        vars.put("auth_access_token", token);
        vars.put("auth_session", token);
        vars.put("user_type", userType);
        vars.put("version_type", versionType);
        vars.put("launcher_name", "JWH-Launcher");
        vars.put("launcher_version", "1.0");
        // NeoForge 1.21+ 的 arguments.jvm 需要 ${library_directory} 与 ${classpath_separator}
        vars.put("library_directory", config.librariesPath().toString());
        vars.put("classpath_separator", java.io.File.pathSeparator);
        // 1.20.0+ 模板含 --clientId/--xuid：clientId 必须非空，否则 Yggdrasil 认证服务初始化异常
        vars.put("clientid", "00000000-402b-4cd3-a82b-c45ab2f1d3f7");
        vars.put("auth_xuid", "");
        vars.put("resolution_width", String.valueOf(config.windowWidth));
        vars.put("resolution_height", String.valueOf(config.windowHeight));
        // 版本模板里的 ${natives_directory}/${classpath} 必须给实值：
        // 以前不填 → 命令行里留下字面量 "${classpath}"（多出一条垃圾 -cp）和
        // "-Djava.library.path=${natives_directory}"（还会在实例目录里建出一个同名垃圾目录）。
        vars.put("natives_directory", nativesRoot.toString());
        vars.put("classpath", String.join(java.io.File.pathSeparator, classpath));
        // quickPlayPath 是 MC 记录「这次快速游玩去哪了」的日志文件，必须是真实路径；
        // 以前传空串，命令里就是 "--quickPlayPath <空>"，既无意义也容易触发各版本不同的异常分支。
        Path quickPlayLog = ConfigManager.configPath().getParent().resolve("logs").resolve("quickplay.log");
        try {
            Files.createDirectories(quickPlayLog.getParent());
        } catch (IOException ignored) {
        }
        vars.put("quickPlayPath", quickPlayLog.toString());
        vars.put("quickPlaySingleplayer", quickPlaySingleplayer == null ? "" : quickPlaySingleplayer.trim());
        vars.put("quickPlayMultiplayer", quickPlay);
        vars.put("quickPlayRealms", "");

        // --- 游戏参数 ---
        List<String> gameArgs = new ArrayList<>();
        JSONObject arguments = Json.optObj(v, "arguments");
        // 加载器/整合包实例（Fabric、Quilt、OptiFine、各类 modpack）的 version.json 只有 inheritsFrom
        // 和少量 jvm 参数，游戏参数全在基础版本（如 1.21.1）的 json 里。官方启动器同样按 inheritsFrom
        // 合并 arguments；以前这里只读实例自身 → gameArgs 为空 → 落到下面的「极老版本兜底」，
        // 于是 --quickPlayMultiplayer / --width / --height / --fullscreen 全部丢失（房客直连必然失效）。
        JSONObject baseArguments = base == null ? null : Json.optObj(base, "arguments");
        if ((arguments == null || !arguments.has("game"))
                && baseArguments != null && baseArguments.has("game")) {
            arguments = baseArguments;
        }
        if (arguments != null && arguments.has("game")) {
            // 1.13+ 新格式
            JSONArray game = arguments.optJSONArray("game");
            for (int i = 0; i < game.length(); i++) {
                Object o = game.get(i);
                if (o instanceof String s) {
                    gameArgs.add(replaceVars(s, vars));
                } else if (o instanceof JSONObject obj) {
                    if (!rulesAllow(obj.optJSONArray("rules"))) continue;
                    Object val = obj.opt("value");
                    if (val instanceof String s) {
                        gameArgs.add(replaceVars(s, vars));
                    } else if (val instanceof JSONArray arr) {
                        for (int j = 0; j < arr.length(); j++) {
                            gameArgs.add(replaceVars(arr.getString(j), vars));
                        }
                    }
                }
            }
        } else if (v.has("minecraftArguments") || (base != null && base.has("minecraftArguments"))) {
            // 1.12.2 及以前（加载器实例同样可能把这一段留在基础版本里）
            JSONObject legacyOwner = v.has("minecraftArguments") ? v : base;
            String legacy = legacyOwner.optString("minecraftArguments");
            for (String s : legacy.trim().split("\\s+")) {
                if (!s.isBlank()) gameArgs.add(replaceVars(s, vars));
            }
        }
        // 极老版本兜底
        if (gameArgs.isEmpty()) {
            gameArgs.addAll(List.of(
                    "--username", vars.get("auth_player_name"),
                    "--version", vars.get("version_name"),
                    "--gameDir", vars.get("game_directory"),
                    "--assetsDir", vars.get("assets_root"),
                    "--assetIndex", vars.get("assets_index_name"),
                    "--uuid", vars.get("auth_uuid"),
                    "--accessToken", vars.get("auth_access_token"),
                    "--userType", vars.get("user_type"),
                    "--versionType", vars.get("version_type")));
        }

        // 身份参数兜底：部分加载器版本 json（如 Forge 1.20.5+ / 1.21.x）的 game arguments
        // 只带 --launchTarget，不含 --version/--accessToken 等，但主类启动必需
        // （joptsimple 校验 MissingRequiredOptionsException）。这里逐项检查缺失补上，
        // 已声明的不重复添加（避免 joptsimple 的 multiple arguments 报错）。
        String[][] identityArgs = {
                {"--username", "auth_player_name"},
                {"--version", "version_name"},
                {"--gameDir", "game_directory"},
                {"--assetsDir", "assets_root"},
                {"--assetIndex", "assets_index_name"},
                {"--uuid", "auth_uuid"},
                {"--accessToken", "auth_access_token"},
                {"--userType", "user_type"},
                {"--versionType", "version_type"},
        };
        for (String[] r : identityArgs) {
            if (!gameArgs.contains(r[0])) {
                gameArgs.add(r[0]);
                gameArgs.add(vars.get(r[1]));
            }
        }

        // 窗口模式：全屏追加 --fullscreen；窗口化确保带上分辨率宽高（模板缺失时补兜底，避免复用上次窗口大小）。
        if ("fullscreen".equals(config.windowMode)) {
            if (!gameArgs.contains("--fullscreen")) gameArgs.add("--fullscreen");
        } else {
            if (!gameArgs.contains("--width")) {
                gameArgs.add("--width");
                gameArgs.add(vars.get("resolution_width"));
            }
            if (!gameArgs.contains("--height")) {
                gameArgs.add("--height");
                gameArgs.add(vars.get("resolution_height"));
            }
        }

        // 直达联机参数补齐：整合包 / 加载器实例的 version.json 大多自带一份 arguments.game
        // （只有 --username 之类的身份参数），上面按「实例有 game 就整段用实例的」处理，
        // 基础版本（如 1.20.1）里那条 "rules: has_quick_plays_support → --quickPlayMultiplayer"
        // 就整段丢失。表现出来就是：房客点「启动游戏」其实是普通启动，落在标题界面，
        // 只能自己进「多人游戏」——把房间号当 IP 填进去必然连不上。
        // 这里在确实拿到地址时补上（只对声明过 quickPlay 的版本补，避免老版本报未知参数）。
        if (quickPlay != null && !quickPlay.isBlank()
                && !gameArgs.contains("--quickPlayMultiplayer")
                && supportsQuickPlayArg(v, base)) {
            if (!gameArgs.contains("--quickPlayPath")) {
                gameArgs.add("--quickPlayPath");
                gameArgs.add(vars.get("quickPlayPath"));
            }
            gameArgs.add("--quickPlayMultiplayer");
            gameArgs.add(quickPlay.trim());
        }

        // 直达本地存档（房主建房后直接进选中的世界）。只有声明过该参数的版本才补，
        // 老版本没有这个开关，塞进去会当成未知参数直接报错。
        if (quickPlaySingleplayer != null && !quickPlaySingleplayer.isBlank()
                && !gameArgs.contains("--quickPlaySingleplayer")
                && supportsQuickPlaySingleArg(v, base)) {
            if (!gameArgs.contains("--quickPlayPath")) {
                gameArgs.add("--quickPlayPath");
                gameArgs.add(vars.get("quickPlayPath"));
            }
            gameArgs.add("--quickPlaySingleplayer");
            gameArgs.add(quickPlaySingleplayer.trim());
        }

        // --- 版本自带 JVM 参数（1.13+ arguments.jvm）---
        // NeoForge 1.21+ 的 version.json 自带完整 JPMS 启动参数：
        //   -DlibraryDirectory=${library_directory}、-p <module-path>、--add-modules ALL-MODULE-PATH、
        //   --add-opens/--add-exports（定向给 cpw.mods.securejarhandler）等。
        // 必须原样执行，否则报 "Missing libraryDirectory system property" 或缺少模块/开放参数。
        if (arguments != null && arguments.has("jvm")) {
            JSONArray jvm = arguments.optJSONArray("jvm");
            List<String> raw = new ArrayList<>();
            for (int i = 0; i < jvm.length(); i++) {
                Object o = jvm.get(i);
                if (o instanceof String s) {
                    String r = replaceVars(s, vars);
                    if (!r.isBlank()) raw.add(r);
                } else if (o instanceof JSONObject obj) {
                    if (!rulesAllow(obj.optJSONArray("rules"))) continue;
                    Object val = obj.opt("value");
                    if (val instanceof String s) {
                        String r = replaceVars(s, vars);
                        if (!r.isBlank()) raw.add(r);
                    } else if (val instanceof JSONArray arr) {
                        for (int j = 0; j < arr.length(); j++) {
                            String r = replaceVars(arr.getString(j), vars);
                            if (!r.isBlank()) raw.add(r);
                        }
                    }
                }
            }
            // 模板里的 -cp/--classpath 与 -Djava.library.path=… 由本方法自己拼（native_dirs 走
            // 多目录集合，classpath 走 CRC 校验后的列表），模板那一条必须丢掉，否则命令行里会出现
            // 两条 -cp（后一条覆盖前一条不算错，但让排查工具与报错信息彻底失真）。
            for (int i = 0; i < raw.size(); i++) {
                String r = raw.get(i);
                if ("-cp".equals(r) || "-classpath".equals(r) || "--class-path".equals(r)) {
                    i++; // 连同紧随其后的值一起跳过
                    continue;
                }
                if (r.startsWith("-Djava.library.path=")) continue;
                cmd.add(r);
            }
        }

        cmd.add("-cp");
        cmd.add(String.join(java.io.File.pathSeparator, classpath));
        cmd.add(v.optString("mainClass",
                base != null ? base.optString("mainClass", "net.minecraft.client.main.Main")
                        : "net.minecraft.client.main.Main"));
        // NeoForge 1.21+ 的 version.json 自带完整 fml 启动参数
        // （--fml.neoForgeVersion/--fml.fmlVersion/--fml.mcVersion/--fml.neoFormVersion/--launchTarget），
        // 这里不要再手动追加 --fml.*，否则 joptsimple 报 "multiple arguments for option fml.mcVersion"。
        cmd.addAll(gameArgs);

        // 缺库拦截：清单声明了但磁盘没有的依赖库一律不许放行。以前是静默跳过，
        // 结果 JVM 起来几十毫秒后 NoClassDefFoundError 退出，用户只能看到「退出码 1」。
        if (!missingLibs.isEmpty()) {
            StringBuilder sb = new StringBuilder("缺少 ").append(missingLibs.size())
                    .append(" 个必需依赖库，游戏无法启动：\n");
            for (int i = 0; i < Math.min(6, missingLibs.size()); i++) {
                sb.append("· ").append(missingLibs.get(i)[1]).append('\n');
            }
            if (missingLibs.size() > 6) sb.append("· …共 ").append(missingLibs.size()).append(" 个\n");
            sb.append("\n这不是 Mod 问题。请在主页点击「修复文件」，补齐后重新启动。");
            throw new IOException(sb.toString());
        }

        verifyClasspathJars(classpath, config.minecraftPath().resolve("jwh-cache").resolve("integrity-cache.json")); // 启动前按 CRC 校验依赖库（长度对、内容错的坏包只有这层能拦住）

        return new LaunchCommand(cmd, gameDir);
    }

    /**
     * Minecraft 26.x 及更高版本号（如 26.3、26.3.0）。仅用于补 Java 25 的栈参数。
     */
    private static boolean isMc26OrNewer(String version) {
        if (version == null) return false;
        String v = version.trim();
        if (v.startsWith("neoforge-")) v = v.substring("neoforge-".length());
        if (v.startsWith("forge-")) v = v.substring("forge-".length());
        if (v.startsWith("fabric-loader-")) {
            int underscore = v.lastIndexOf('-');
            if (underscore > 0) v = v.substring(underscore + 1);
        }
        return v.matches("2[6-9]\\.\\d+.*") || v.matches("[3-9][0-9]\\.\\d+.*");
    }

    /**
     * 26.x 的 natives 目录解析：加载器实例通常没有自己的 natives，原版基础版本
     * （versions/&lt;inherited&gt;/natives）里才有解压好的 lwjgl/jna/netty dll。
     * 旧版 Forge 的 natives 仍以 libraries 下的 -natives 目录散放，优先使用。
     */
    private Path resolveNativesRoot(Path gameDir, String inherited, Set<String> nativeDirs) {
        if (!nativeDirs.isEmpty()) {
            return Path.of(nativeDirs.iterator().next());
        }
        Path own = gameDir.resolve("natives");
        if (hasDirectoryEntries(own)) return own;
        if (inherited != null && !inherited.isBlank()) {
            Path base = config.versionsPath().resolve(inherited).resolve("natives");
            if (hasDirectoryEntries(base)) return base;
        }
        return own;
    }

    private static boolean hasDirectoryEntries(Path dir) {
        if (!Files.isDirectory(dir)) return false;
        try (var stream = Files.list(dir)) {
            return stream.findAny().isPresent();
        } catch (IOException ignored) {
            return false;
        }
    }

    /**
     * NeoForge 1.21+ 官方结构启动命令：
     * -p 模块路径(8 引导 jar) + --add-modules ALL-MODULE-PATH + 定向 JPMS 开放
     * + 官方 ignoreList + -DlibraryDirectory/-DlegacyClassPath(84 库)
     * + -Dorg.lwjgl.librarypath(natives 解压目录) + BootstrapLauncher 主类 + neoforgeclient 目标
     * + --fml.*(从本地库文件名解析) + 标准游戏参数。全部参数来自官方 installer 的
     * data/win_args.txt（已实测跑通），依赖内置清单资源，不依赖网络元数据。
     */
    private LaunchCommand buildNeoForgeCommand(String versionId, String loaderVersion,
                                               LauncherConfig.Account account,
                                               Path javaExe, SkinServer skin, String quickPlay,
                                               String quickPlaySingleplayer) throws IOException {
        Path libs = config.librariesPath();
        Path vd = config.versionsPath().resolve(versionId);
        // 派生实例（room-* / 整合包）由 createInstance 整份复制而来，引导清单就在它自己目录里；
        // 老实例缺这份缓存时回退到 neoforge-<ver> 安装目录，绝不能直接拿内置 21.1.264 冒充。
        Path assetsDir = neoForgeAssetsDir(vd, loaderVersion);
        // 版本目录清单优先（安装时 GameInstaller 写入，任意 21.x 版本通用）；老安装回退内置 21.1.264
        List<String> lcpRels = readLinesIfExists(assetsDir.resolve("neoforge-lcp.txt"),
                loadResourceLines("neoforge-21.1.264-lcp.txt"));
        List<String> nativesRels = readLinesIfExists(assetsDir.resolve("neoforge-natives.txt"),
                loadResourceLines("neoforge-21.1.264-natives.txt"));
        List<String> moduleRels = readLinesIfExists(assetsDir.resolve("neoforge-modules.txt"), NEOFORGE_MODULE_PATH);
        Map<String, String> nfArgs = readKeyValues(assetsDir.resolve("neoforge-args.txt"));
        String ignoreList = nfArgs.getOrDefault("ignoreList", NEOFORGE_IGNORE_LIST);
        List<String[]> jpms = new ArrayList<>();
        for (int i = 0; ; i++) {
            String j = nfArgs.get("jpms" + i);
            if (j == null || j.isBlank()) break;
            int sp = j.indexOf(' ');
            if (sp > 0) jpms.add(new String[]{j.substring(0, sp), j.substring(sp + 1).trim()});
        }
        if (jpms.isEmpty()) {
            for (String[] p : NEOFORGE_JPMS) jpms.add(p);
        }
        // 官方 win_args 的 legacyClassPath 不含 lwjgl（lwjgl 随原版继承）；老安装清单可能缺失，
        // 启动时从基础版本 json 兜底补全 lwjgl 本体库，否则 FML earlydisplay 加载 GLFW 时
        // NoClassDefFoundError: org/lwjgl/system/Struct。
        String fmlMcForLwjgl = nfArgs.get("fml.mcVersion");
        String fmlNfFormForMc = nfArgs.get("fml.neoFormVersion");
        if (fmlMcForLwjgl != null && !fmlMcForLwjgl.isBlank()) {
            Path baseDir = config.versionsPath().resolve(fmlMcForLwjgl.trim());
            // 老安装/旧清单缺原版客户端库（icu4j/patchy/blocklist/commons 等）时兜底补全，
            // 否则 modlauncher 启动时报 NoSuchElementException。
            if (lcpRels.stream().noneMatch(r -> r.startsWith("com/mojang/blocklist/"))) {
                for (String rel : vanillaLibsFromVersionJson(baseDir, fmlMcForLwjgl.trim())) {
                    if (!lcpRels.contains(rel)) lcpRels.add(rel);
                }
            }
            // 老安装清单缺 lwjgl 本体库时兜底补全，否则 earlydisplay 加载 GLFW 时
            // NoClassDefFoundError: org/lwjgl/system/Struct。
            if (lcpRels.stream().noneMatch(r -> r.startsWith("org/lwjgl/lwjgl/"))) {
                for (String rel : lwjglFromVersionJson(baseDir, fmlMcForLwjgl.trim())) {
                    if (!lcpRels.contains(rel)) lcpRels.add(rel);
                }
            }
            // NeoForge 模块由 fml 的 PathBasedLocator 通过 neoforge-<ver>-universal.jar 发现；
            // legacyClassPath 若含 neoforge 主 jar（老安装）会与 mod discovery 产生两个同名模块
            // （ResolutionException: reads more than one module named neoforge），故启动时剔除；
            // universal jar 不进 legacyClassPath（避免双模块），由下方缺失检查单独校验。
            lcpRels.removeIf(r -> r.startsWith("net/neoforged/neoforge/" + loaderVersion + "/"));
        }
        if (lcpRels.isEmpty()) {
            throw new IOException("NeoForge 库清单缺失（版本目录清单与内置 21.1.264 均不可用），请重新安装");
        }
        // 校验依赖齐全（下载由安装流程负责，这里只报缺失；跳过非当前平台库如 netty epoll=linux 专用）
        List<String> missing = new ArrayList<>();
        for (String rel : lcpRels) {
            if (!platformNeeded(rel)) continue;
            if (!Files.exists(libs.resolve(rel.replace('/', java.io.File.separatorChar)))) missing.add(rel);
        }
        for (String rel : nativesRels) {
            if (!platformNeeded(rel)) continue;
            if (!Files.exists(libs.resolve(rel.replace('/', java.io.File.separatorChar)))) missing.add(rel);
        }
        // NeoForge universal jar（PathBasedLocator 发现目标）与 client jar（ProductionClientProvider
        // 合成 minecraft 模块的 additionalContent）必须存在（含 21.1.264 兜底物亦可）
        String nfUniversal = "net/neoforged/neoforge/" + loaderVersion + "/neoforge-" + loaderVersion + "-universal.jar";
        if (!Files.exists(libs.resolve(nfUniversal.replace('/', java.io.File.separatorChar)))) missing.add(nfUniversal);
        String nfClient = "net/neoforged/neoforge/" + loaderVersion + "/neoforge-" + loaderVersion + "-client.jar";
        if (!Files.exists(libs.resolve(nfClient.replace('/', java.io.File.separatorChar)))) missing.add(nfClient);
        if (!missing.isEmpty()) {
            StringBuilder sb = new StringBuilder("NeoForge " + loaderVersion + " 缺少 " + missing.size() + " 个依赖库，请先安装（下载中心 → NeoForge）：\n");
            for (int i = 0; i < Math.min(4, missing.size()); i++) sb.append("· ").append(missing.get(i)).append('\n');
            throw new IOException(sb.toString());
        }
        // fml 参数：优先版本目录 win_args 缓存（安装时写入）；兜底从本地库文件名解析（含自动释放内置 srg）
        String srgVersion = null;
        String neoFormVersion = null;
        String fmlVersion = null;
        String mcVersion = null;
        String fmlMc = nfArgs.get("fml.mcVersion");
        String fmlNf = nfArgs.get("fml.neoFormVersion");
        if (fmlMc != null && fmlNf != null && !fmlMc.isBlank() && !fmlNf.isBlank()) {
            srgVersion = fmlMc.trim() + "-" + fmlNf.trim();
            neoFormVersion = fmlNf.trim();
            mcVersion = fmlMc.trim();
            fmlVersion = nfArgs.get("fml.fmlVersion");
            if (fmlVersion == null || fmlVersion.isBlank()) fmlVersion = findFmlVersion(libs);
        } else {
            ensureNeoFormArtifacts(libs); // 新环境缺 srg 时自动释放内置产物
            srgVersion = findNeoFormVersion(libs); // 如 1.21.1-20240808.144430
            int dashIdx = srgVersion.indexOf('-');
            neoFormVersion = dashIdx > 0 ? srgVersion.substring(dashIdx + 1) : srgVersion; // 官方只认纯构建号 20240808.144430
            fmlVersion = findFmlVersion(libs);
            mcVersion = dashIdx > 0 ? srgVersion.substring(0, dashIdx) : "1.21.1";
        }

        // 启动前补齐当前版本游戏层产物（srg/extra/minecraft.jar）与 21.4 补丁层 client。
        // 老实例可能只装过 loader 依赖、没跑完整安装流程：srg/extra 目录为空、client 是跨版本错配兜底，
        // 此时 FML 按 Maven 坐标找不到 srg/extra，minecraft 模块无类，报 CNFE LoadingOverlay。
        ensureGameLayerArtifacts(libs, mcVersion, neoFormVersion, loaderVersion);

        // 共享补丁层（client-<mc>-<neoform>-srg.jar）与加载器必须同代。旧加载器的 universal
        // （如 21.1.250）没有 EventHooks 的附魔掉落钩子，而新补丁集的 ApplyBonusCount 会调用它，
        // 于是进世界后水流冲掉方块、触发掉落表那一刻就 NoSuchMethodError，世界 tick 崩溃、退出 -1。
        // 这里在拉起 JVM 前把超前/错配的补丁层换回内置同代产物；实在无法匹配则给出明确提示。
        NeoForgePatchGuard.repair(libs, mcVersion + "-" + neoFormVersion, loaderVersion);

        // 身份参数（与 buildCommand 同一套逻辑）
        boolean injected = false;
        String injectRoot = "";
        if (account != null && account.type == LauncherConfig.Account.Type.LITTLESKIN) {
            injectRoot = (account.lsApiRoot == null || account.lsApiRoot.isBlank())
                    ? "https://littleskin.cn/api/yggdrasil" : account.lsApiRoot;
            injected = true;
        } else if (skin != null && account != null && account.type == LauncherConfig.Account.Type.OFFLINE) {
            injectRoot = skin.apiRoot();
            injected = true;
        }
        String uuid = account == null ? OSUtil.offlineUuid("Steve") : account.uuid;
        String token = account == null ? "0"
                : (account.accessToken == null || account.accessToken.isBlank() ? "0" : account.accessToken);
        if (injected && account != null && account.type == LauncherConfig.Account.Type.OFFLINE) {
            token = uuid.replace("-", "");
        }
        String userType;
        if (account != null && account.type == LauncherConfig.Account.Type.MICROSOFT) {
            userType = "msa";
        } else {
            userType = injected ? "mojang" : "legacy";
        }
        String userName = account == null ? "Steve" : account.userName;

        // natives 合并解压（8 个 lwjgl natives jar → jwh-natives 统一目录）
        Path nativesDir = prepareNeoForgeNatives(libs, nativesRels);

        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe.toString());
        cmd.add("-Xms" + Math.max(512, config.minMemory) + "M");
        cmd.add("-Xmx" + Math.max(1024, config.maxMemory) + "M");
        // 官方 win_args 标准 JVM 参数
        cmd.add("-Djava.net.preferIPv6Addresses=system");
        if (OSUtil.currentOs() == OSUtil.OS.WINDOWS && isMc26OrNewer(mcVersion)) {
            cmd.add("-XX:StackShadowPages=32");
        }
        // 模块路径（官方 8 个引导 jar）
        cmd.add("-p");
        cmd.add(String.join(java.io.File.pathSeparator, toAbsList(libs, moduleRels)));
        cmd.add("--add-modules");
        cmd.add("ALL-MODULE-PATH");
        for (String[] jp : jpms) {
            cmd.add(jp[0]);
            cmd.add(jp[1]);
        }
        cmd.add("-DignoreList=" + ignoreList);
        cmd.add("-Dfml.pluginLayerLibraries=");
        // minecraft 模块：官方 launcher 运行期填充 gameLayerLibraries；win_args 为空。
        // client jar 无 module-info，securejarhandler 按文件名派生自动模块名，因此必须用
        // minecraft.jar 这个名字（安装时复制生成），否则 game layer 无 minecraft 模块，
        // runTarget 的 layer.findModule("minecraft") 报 NoSuchElementException。
        String mcModuleRel = (fmlMcForLwjgl == null || fmlNfFormForMc == null) ? null
                : "net/minecraft/client/" + fmlMcForLwjgl.trim() + "-" + fmlNfFormForMc.trim() + "/minecraft.jar";
        cmd.add("-Dfml.gameLayerLibraries=" + (mcModuleRel == null ? ""
                : libs.resolve(mcModuleRel.replace('/', java.io.File.separatorChar)).toString()));
        cmd.add("-DlibraryDirectory=" + libs);
        // BootstrapLauncher 2.0.2 会校验：模块路径(-p)上已出现的自动模块，不得再出现在
        // legacyClassPath(JVM classpath)，否则抛 IllegalStateException: Module named
        // org.objectweb.asm already contains on the JVMs module path but class-path contains it。
        // 官方 win_args 的 legacyClassPath 可能重复列出引导 jar；这里把已进模块路径的 jar、
        // ignoreList 声明归模块系统的 jar，以及整套 ASM（模块路径提供，顺带清掉原版混入的
        // 旧版本 asm）从 legacyClassPath 剔除，只保留游戏侧库。
        java.util.Set<String> moduleJars = new java.util.HashSet<>();
        for (String m : moduleRels) moduleJars.add(basename(m));
        if (ignoreList != null) {
            for (String ig : ignoreList.split(",")) {
                String t = ig.trim();
                if (!t.isEmpty()) moduleJars.add(t);
            }
        }
        lcpRels.removeIf(rel -> moduleJars.contains(basename(rel))
                || rel.startsWith("org/ow2/asm/"));
        List<String> lcpAbs = toAbsList(libs, lcpRels);
        verifyClasspathJars(lcpAbs, config.minecraftPath().resolve("jwh-cache").resolve("integrity-cache.json")); // 启动前按 CRC 校验 84 库，防止损坏 jar 让 FML 崩溃
        cmd.add("-DlegacyClassPath=" + String.join(java.io.File.pathSeparator, lcpAbs));
        cmd.add("-Dorg.lwjgl.librarypath=" + nativesDir);
        cmd.add("-Dorg.lwjgl.system.SharedLibraryExtractPath=" + nativesDir);
        cmd.add("-Dio.netty.native.workdir=" + nativesDir);
        // 用户自定义 JVM 参数
        if (config.jvmArgs != null && !config.jvmArgs.isBlank()) {
            for (String s : config.jvmArgs.trim().split("\\s+")) {
                if (!s.isBlank()) cmd.add(s);
            }
        }
        // 注入（与 buildCommand 相同：离线走本地 SkinServer，LittleSkin 走站点 API 根）
        if (injected) {
            try {
                Path agent = SkinServer.exportAgent(ConfigManager.configPath().getParent());
                cmd.add("-javaagent:" + agent + "=" + injectRoot);
            } catch (IOException e) {
                System.err.println("[JWH] 导出 authlib-injector 失败，回退 legacy 模式：" + e.getMessage());
            }
        }

        // 房主自动开局域网（与通用路径一致）
        com.jwh.launcher.util.AutoLanInject.appendIfHosting(cmd, ConfigManager.configPath().getParent());

        // 客户端 LaunchHandler 服务名按三层解析，不按 FML 版本谱系猜测：
        //   1) 安装期从本地 loader jar 固化到实例缓存的 launchTarget；
        //   2) 缓存缺失/非法时实时解析本地 loader jar 客户端 handler 注册名；
        //   3) 仍取不到再按 FML 主版本规则兜底。
        // 传错服务名会报 Missing LaunchHandler <name>, cannot continue。
        String launchTarget;
        String cachedTarget = nfArgs.get("launchTarget");
        if (NeoForgeLaunchTarget.isValidTarget(cachedTarget)) {
            launchTarget = cachedTarget.trim();
            System.err.println("[JWH] NeoForge launchTarget=" + launchTarget + "（实例缓存，fml " + fmlVersion + "）");
        } else {
            String fromJar = NeoForgeLaunchTarget.resolveFromLoaderJar(libs, fmlVersion);
            if (fromJar != null) {
                launchTarget = fromJar;
                System.err.println("[JWH] NeoForge launchTarget=" + launchTarget + "（loader jar 实测，fml " + fmlVersion + "）");
            } else {
                launchTarget = NeoForgeLaunchTarget.fallbackByFmlVersion(fmlVersion);
                System.err.println("[JWH] NeoForge launchTarget=" + launchTarget + "（版本规则兜底，fml " + fmlVersion + "）");
            }
        }
        cmd.add("cpw.mods.bootstraplauncher.BootstrapLauncher");
        cmd.add("--launchTarget");
        cmd.add(launchTarget);
        cmd.add("--fml.neoForgeVersion");
        cmd.add(loaderVersion);
        cmd.add("--fml.fmlVersion");
        cmd.add(fmlVersion);
        cmd.add("--fml.mcVersion");
        cmd.add(mcVersion);
        cmd.add("--fml.neoFormVersion");
        cmd.add(neoFormVersion);

        // 游戏参数（官方结构必须显式传身份参数，否则 joptsimple 报 MissingRequiredOptionsException）
        Path gameDir = config.gameDirFor(versionId);
        Files.createDirectories(gameDir);
        Path assetsRoot = config.assetsPath();
        cmd.add("--username");
        cmd.add(userName);
        cmd.add("--version");
        cmd.add(mcVersion);
        cmd.add("--gameDir");
        cmd.add(gameDir.toString());
        cmd.add("--assetsDir");
        cmd.add(assetsRoot.toString());
        cmd.add("--assetIndex");
        cmd.add("17"); // MC 1.21.1 官方资产索引
        cmd.add("--uuid");
        cmd.add(uuid.replace("-", ""));
        cmd.add("--accessToken");
        cmd.add(token);
        cmd.add("--userType");
        cmd.add(userType);
        cmd.add("--versionType");
        cmd.add("release");
        // 多人游戏：直达指定服务器（官方 launcher 同款参数）
        if (quickPlay != null && !quickPlay.isBlank()) {
            cmd.add("--quickPlayMultiplayer");
            cmd.add(quickPlay.trim());
        }
        // 房主建房后直达选中的本地存档
        if (quickPlaySingleplayer != null && !quickPlaySingleplayer.isBlank()) {
            cmd.add("--quickPlaySingleplayer");
            cmd.add(quickPlaySingleplayer.trim());
        }

        return new LaunchCommand(cmd, gameDir);
    }

    /** 读取启动器内置清单资源（每行一个相对路径）。 */
    private static List<String> loadResourceLines(String name) throws IOException {
        List<String> out = new ArrayList<>();
        try (java.io.InputStream in = GameLauncher.class.getResourceAsStream("/" + name)) {
            if (in == null) return out;
            try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.isBlank()) out.add(line.trim());
                }
            }
        }
        return out;
    }

    /** 版本目录清单读取：文件存在且非空则读文件，否则返回 fallback（老安装兼容）。 */
    private static List<String> readLinesIfExists(Path f, List<String> fallback) throws IOException {
        if (Files.exists(f)) {
            List<String> out = new ArrayList<>();
            for (String l : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (!l.isBlank()) out.add(l.trim());
            }
            if (!out.isEmpty()) return out;
        }
        return fallback;
    }

    /** 键值清单读取（每行 key=value），文件不存在返回空表。 */
    private static Map<String, String> readKeyValues(Path f) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (Files.exists(f)) {
            for (String l : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                int eq = l.indexOf('=');
                if (eq > 0) out.put(l.substring(0, eq).trim(), l.substring(eq + 1));
            }
        }
        return out;
    }

    /** 从基础版本 json 提取 lwjgl 本体库（org/lwjgl/*，不含 natives classifier，8 个）。 */
    private static List<String> lwjglFromVersionJson(Path baseDir, String mcVersion) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject v = new JSONObject(
                    Files.readString(baseDir.resolve(mcVersion + ".json"), StandardCharsets.UTF_8));
            JSONArray libs = Json.optArr(v, "libraries");
            if (libs != null) {
                for (int i = 0; i < libs.length(); i++) {
                    JSONObject l = libs.optJSONObject(i);
                    if (l == null) continue;
                    JSONObject dl = Json.optObj(l, "downloads");
                    if (dl == null) continue;
                    JSONObject art = Json.optObj(dl, "artifact");
                    if (art == null) continue;
                    String p = art.optString("path", "");
                    if (p.startsWith("libraries/org/lwjgl/")) {
                        if (!p.contains("-natives-")) out.add(p.substring("libraries/".length()));
                    } else if (p.startsWith("org/lwjgl/") && !p.contains("-natives-")) {
                        // 原版 json 的 artifact path 不带 libraries/ 前缀（classifiers 才带）
                        out.add(p);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 从基础版本 json 提取原版客户端库（排除 natives/lwjgl/client 本体，NeoForge 用 patched client）。 */
    private static List<String> vanillaLibsFromVersionJson(Path baseDir, String mcVersion) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject v = new JSONObject(
                    Files.readString(baseDir.resolve(mcVersion + ".json"), StandardCharsets.UTF_8));
            JSONArray libs = Json.optArr(v, "libraries");
            if (libs != null) {
                for (int i = 0; i < libs.length(); i++) {
                    JSONObject l = libs.optJSONObject(i);
                    if (l == null) continue;
                    JSONObject dl = Json.optObj(l, "downloads");
                    if (dl == null) continue;
                    JSONObject art = Json.optObj(dl, "artifact");
                    if (art == null) continue;
                    String p = art.optString("path", "");
                    if (p.startsWith("libraries/org/lwjgl/")) {
                        if (!p.contains("-natives-")) out.add(p.substring("libraries/".length()));
                    } else if (p.startsWith("org/lwjgl/") && !p.contains("-natives-")) {
                        // 原版 json 的 artifact path 不带 libraries/ 前缀（classifiers 才带）
                        out.add(p);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 新环境缺 srg/extra 时自动释放内置 neoform 产物。内置两个构建：1.21.1-20240808.144430
     *  （21.1.x 通用）与 1.21.4-20241203.161809（21.4.161）；按各自 key 目录分别补齐，互不覆盖。 */
    private static void ensureNeoFormArtifacts(Path libs) {
        String[] keys = {
                "1.21.1-20240808.144430",
                "1.21.4-20241203.161809"
        };
        for (String key : keys) {
            Path dir = libs.resolve("net/minecraft/client/" + key);
            for (String suffix : new String[]{"srg", "extra"}) {
                Path target = dir.resolve("client-" + key + "-" + suffix + ".jar");
                try {
                    if (Files.exists(target) && Files.size(target) > 100_000) continue;
                    String res = "neoform-" + key + "-" + suffix + ".jar";
                    try (java.io.InputStream in = com.jwh.launcher.util.Resources.open(res)) {
                        if (in == null) continue;
                        Files.createDirectories(dir);
                        Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * 启动前补齐当前版本的 MC 游戏层产物（srg/extra/minecraft.jar）与 21.4 补丁层 client.jar。
     * 老实例可能只装过 loader 依赖、没跑完整安装流程：srg/extra 目录为空、client 是跨版本错配兜底；
     * FML 按 Maven 坐标在 libraryDirectory 找 net.minecraft:client:&lt;key&gt;:srg/:extra，
     * 找不到则 minecraft 模块无类，报 CNFE LoadingOverlay。这里在真正拉起 JVM 前按版本自愈。
     */
    private static void ensureGameLayerArtifacts(Path libs, String mcVersion, String neoFormVersion,
                                                 String loaderVersion) throws IOException {
        if (mcVersion == null || mcVersion.isBlank() || neoFormVersion == null || neoFormVersion.isBlank()) {
            return;
        }
        String key = mcVersion.trim() + "-" + neoFormVersion.trim();
        Path mcDir = libs.resolve("net/minecraft/client/" + key);
        Files.createDirectories(mcDir);

        // 1. srg / extra：内置 neoform 产物，缺失或低于兜底大小才覆盖（避免反复重写）。
        for (String suffix : new String[]{"srg", "extra"}) {
            Path target = mcDir.resolve("client-" + key + "-" + suffix + ".jar");
            if (Files.exists(target) && Files.size(target) > 100_000) continue;
            String res = "/neoform-" + key + "-" + suffix + ".jar";
            try (java.io.InputStream in = com.jwh.launcher.util.Resources.open(res.substring(1))) {
                if (in == null) continue; // 当前版本无内置产物，保持现状（由下载/安装流程负责）
                Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }

        // 2. minecraft.jar：game layer 自动模块占位，由 srg 复制；文件名固定为 minecraft.jar。
        Path srgFile = mcDir.resolve("client-" + key + "-srg.jar");
        Path mcModuleFile = mcDir.resolve("minecraft.jar");
        if (Files.exists(srgFile)) {
            boolean needCopy = !Files.exists(mcModuleFile)
                    || Files.size(mcModuleFile) != Files.size(srgFile);
            if (needCopy) {
                Files.copy(srgFile, mcModuleFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }

        // 3. 21.4 补丁层 client：公开 maven 不发布含受版权 MC 类的 client 产物，老实例可能残留
        //    21.1 错配兜底（有效 zip 但版本不符），强制以内置 21.4 产物覆盖；其余版本不在此处理。
        if ("1.21.4".equals(mcVersion.trim())) {
            Path clientFile = libs.resolve("net/neoforged/neoforge/" + loaderVersion
                    + "/neoforge-" + loaderVersion + "-client.jar");
            Files.createDirectories(clientFile.getParent());
            try (java.io.InputStream in = com.jwh.launcher.util.Resources.open("neoforge-21.4.161-client.jar")) {
                if (in != null) {
                    Files.copy(in, clientFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** 相对路径（/ 分隔）→ libraries 下绝对路径。 */
    private static List<String> toAbsList(Path libs, List<String> rels) {
        List<String> out = new ArrayList<>(rels.size());
        for (String rel : rels) {
            out.add(libs.resolve(rel.replace('/', java.io.File.separatorChar)).toString());
        }
        return out;
    }

    /** 取库相对路径的文件名部分（如 org/ow2/asm/asm/9.8/asm-9.8.jar → asm-9.8.jar）。 */
    private static String basename(String rel) {
        int sp = rel.lastIndexOf('/');
        return sp >= 0 ? rel.substring(sp + 1) : rel;
    }

    /** 启动前校验 classpath 上每个 jar 的 ZIP 完整性：下载中断/损坏的 jar（长度正确但
     *  CEN 头损坏）会让 Fabric/Forge/NeoForge 扫描 classpath 时直接崩溃，
     * 这里提前拦截并给出明确提示（用户点「修复文件」即可重下）。 */
    private static void verifyClasspathJars(List<String> classpath, Path cacheFile) throws IOException {
        com.jwh.launcher.util.IntegrityGuard.Cache cache =
                cacheFile == null ? null : com.jwh.launcher.util.IntegrityGuard.Cache.at(cacheFile);
        List<String> broken = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        for (String cp : classpath) {
            if (cp == null || !cp.endsWith(".jar")) continue;
            Path j = Path.of(cp);
            if (!Files.exists(j)) continue; // 缺失由缺库检查兜底，这里只拦损坏
            if (cache != null && cache.knownGood(j)) continue;
            try {
                boolean ok = com.jwh.launcher.util.IntegrityGuard.jarContentOk(j);
                if (cache != null) cache.record(j, ok);
                if (!ok) broken.add(j.getFileName().toString());
            } catch (com.jwh.launcher.util.IntegrityGuard.UnreadableException ue) {
                if (cache != null) cache.forget(j);
                unreadable.add(j.getFileName().toString() + "（"
                        + com.jwh.launcher.util.IntegrityGuard.rootMessage(ue) + "）");
            }
        }
        if (cache != null) cache.save();
        if (!broken.isEmpty()) {
            StringBuilder sb = new StringBuilder("检测到 ").append(broken.size())
                    .append(" 个依赖库文件内容已损坏（文件大小正常，内容已错位）：\n");
            for (int i = 0; i < Math.min(6, broken.size()); i++) {
                sb.append("· ").append(broken.get(i)).append('\n');
            }
            if (broken.size() > 6) sb.append("· …共 ").append(broken.size()).append(" 个\n");
            sb.append("\n这不是 Mod 问题。请在主页点击「修复文件」，重新下载后再启动。");
            throw new IOException(sb.toString());
        }
        if (!unreadable.isEmpty()) {
            StringBuilder sb = new StringBuilder("有 ").append(unreadable.size())
                    .append(" 个依赖库文件无法读取，磁盘文件系统可能已经损坏：\n");
            for (int i = 0; i < Math.min(4, unreadable.size()); i++) {
                sb.append("· ").append(unreadable.get(i)).append('\n');
            }
            sb.append("\n这类文件删不掉也下不动，重新下载修不好。请修复该磁盘的文件系统：\n")
                    .append("Win+R 输入 cmd 回车，再输入  chkdsk <盘符>: /f  （需要管理员权限）");
            throw new IOException(sb.toString());
        }
    }

    /** 该库是否当前平台需要（按文件名平台标记过滤：netty epoll=linux 专用、kqueue=mac 专用）。 */
    private static boolean platformNeeded(String rel) {
        String lower = rel.toLowerCase();
        var os = OSUtil.currentOs();
        if (lower.contains("linux")) return os == OSUtil.OS.LINUX;
        if (lower.contains("osx") || lower.contains("macos")) return os == OSUtil.OS.MACOS;
        if (lower.contains("windows")) return os == OSUtil.OS.WINDOWS;
        return true; // 无平台标记 = 通用库
    }

    /** 从 libraries/net/minecraft/client 下的 client-*-srg.jar 文件名解析完整版本（如 1.21.1-20240808.144430）。 */
    private static String findNeoFormVersion(Path libs) throws IOException {
        Path dir = libs.resolve("net/minecraft/client");
        if (Files.isDirectory(dir)) {
            try (var stream = Files.list(dir)) {
                for (Path vd : (Iterable<Path>) stream::iterator) {
                    if (!Files.isDirectory(vd)) continue;
                    try (var jars = Files.list(vd)) {
                        for (Path j : (Iterable<Path>) jars::iterator) {
                            String n = j.getFileName().toString();
                            if (n.startsWith("client-") && n.endsWith("-srg.jar")) {
                                // 文件名如 client-1.21.1-20240808.144430-srg.jar → 1.21.1-20240808.144430
                                return n.substring("client-".length(), n.length() - "-srg.jar".length());
                            }
                        }
                    }
                }
            }
        }
        throw new IOException("未找到 neoform srg 库（net/minecraft/client 下的 client-*-srg.jar），请重新安装 NeoForge");
    }

    /** 从 libraries/net/neoforged/fancymodloader/loader/* 解析 fml 版本（取目录名，如 4.0.45）。 */
    private static String findFmlVersion(Path libs) throws IOException {
        Path dir = libs.resolve("net/neoforged/fancymodloader/loader");
        if (Files.isDirectory(dir)) {
            try (var stream = Files.list(dir)) {
                for (Path vd : (Iterable<Path>) stream::iterator) {
                    if (Files.isDirectory(vd)) return vd.getFileName().toString();
                }
            }
        }
        throw new IOException("未找到 FML loader 库（net/neoforged/fancymodloader/loader/*），请重新安装 NeoForge");
    }

    /**
     * 解压 8 个 lwjgl natives jar 的 dll 到 libraries/jwh-natives（展平到根目录，跳过 META-INF/非 dll）。
     * <p>
     * 不能无脑覆盖。Windows 下已被 LoadLibrary 映射的 dll 会被系统锁住写入（实测复制替换必报
     * 「另一个程序正在使用此文件」），只要上一次的游戏或残留 java 进程还占着 freetype.dll，
     * 覆盖写就会失败并把整次启动判成失败——这正是「昨天能进、今天点启动直接报 freetype.dll」的来源。
     * 因此这里按「同名且大小一致就跳过」处理，只有内容真变了才重写；
     * 真写不进去时，只要旧文件还在（非空）就沿用旧文件照常启动，并记录原因。
     */
    private static Path prepareNeoForgeNatives(Path libs, List<String> nativesRels) throws IOException {
        Path outDir = libs.resolve("jwh-natives");
        Files.createDirectories(outDir);
        int skipped = 0, wrote = 0;
        List<String> fatal = new ArrayList<>();
        for (String rel : nativesRels) {
            Path jar = libs.resolve(rel.replace('/', java.io.File.separatorChar));
            if (!Files.exists(jar)) continue;
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile())) {
                var entries = zf.entries();
                while (entries.hasMoreElements()) {
                    var e = entries.nextElement();
                    if (e.isDirectory()) continue;
                    String n = e.getName();
                    if (n.startsWith("META-INF/")) continue;
                    if (!n.endsWith(".dll")) continue;
                    // 展平：dll 在 jar 内的 windows/x64/org/lwjgl/... 子目录，只取文件名放到统一目录
                    String fileName = n.substring(n.lastIndexOf('/') + 1);
                    if (fileName.contains("/") || fileName.contains("\\")) continue;
                    Path out = outDir.resolve(fileName).normalize();
                    Files.createDirectories(out.getParent());
                    long inSize = e.getSize();
                    long cur = -1L;
                    try {
                        if (Files.isRegularFile(out)) cur = Files.size(out);
                    } catch (IOException ignored) {
                    }
                    // 同名 dll 大小一致：内容视为完好，直接跳过（游戏还开着也能照常启动）
                    if (inSize > 0 && cur == inSize) {
                        skipped++;
                        continue;
                    }
                    try (java.io.InputStream in = zf.getInputStream(e)) {
                        Files.copy(in, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        wrote++;
                    } catch (IOException ex) {
                        // 写不进去：旧文件只要还在（非空）就沿用，别让整次启动失败
                        if (cur > 0) {
                            skipped++;
                            continue;
                        }
                        fatal.add(fileName + " ← " + oneLine(ex));
                    }
                }
            } catch (java.util.zip.ZipException ignored) {
            }
        }
        if (!fatal.isEmpty()) {
            StringBuilder sb = new StringBuilder("原生库解压失败（文件被占用或没有写权限，和 Mod 无关）：\n");
            for (int i = 0; i < Math.min(3, fatal.size()); i++) sb.append("· ").append(fatal.get(i)).append('\n');
            sb.append("处理办法：在任务管理器结束仍在运行的游戏 / javaw 进程，或删除 libraries\\jwh-natives 目录后重试。");
            throw new IOException(sb.toString());
        }
        return outDir;
    }

    /** 异常信息压成一行（Windows 的占用提示自带换行，直接拼进弹窗会很难看）。 */
    private static String oneLine(Throwable t) {
        String reason = null;
        String name = null;
        if (t instanceof java.nio.file.FileSystemException fse) {
            reason = fse.getReason();
            String file = fse.getFile();
            if (file != null && !file.isBlank()) {
                int slash = Math.max(file.lastIndexOf('\\'), file.lastIndexOf('/'));
                name = slash >= 0 && slash + 1 < file.length() ? file.substring(slash + 1) : file;
            }
        }
        if (reason == null || reason.isBlank()) {
            // Windows 上 NIO 常常只给路径、reason 为空，按异常类型补一句人话
            if (t instanceof java.nio.file.AccessDeniedException) {
                reason = "拒绝访问（可能被其它进程占用，或没有写权限）";
            } else if (t instanceof java.nio.file.NoSuchFileException) {
                reason = "文件不存在";
            } else if (t instanceof java.nio.file.FileAlreadyExistsException) {
                reason = "文件已存在";
            } else {
                reason = t.getMessage() == null || t.getMessage().isBlank()
                        ? t.getClass().getSimpleName() : t.getMessage();
            }
        }
        String m = (name == null || name.isBlank() ? "" : name + "：") + reason;
        m = m.replace('\r', ' ').replace('\n', ' ').trim();
        return m.length() > 120 ? m.substring(0, 120) + "…" : m;
    }

    /** 合并继承版本（基础版本在前）+ 当前版本的依赖库，按库 name 去重（当前版本优先）。 */
    /** 合并基础版本与加载器版本的依赖库：按 group:artifact:classifier 去重（忽略版本号），
     *  加载器 profile 声明的库优先（子覆盖父）——避免 classpath 上出现同库多版本
     * （如 Minecraft 1.21.3 的 asm 9.3 与 Fabric 的 asm 9.10.1 并存会触发
     *  Fabric Loader 的 duplicate ASM classes 校验而拒绝启动；
     *  保留加载器声明的高版本向后兼容，MC 的低版本用法也能运行）。 */
    private JSONArray mergeLibraries(JSONObject base, JSONObject v) {
        JSONArray out = new JSONArray();
        java.util.Set<String> seen = new java.util.HashSet<>();
        // 先加加载器 profile（子）声明的库——精确匹配加载器运行时需求
        JSONArray ownLibs = v.optJSONArray("libraries");
        if (ownLibs != null) {
            for (int i = 0; i < ownLibs.length(); i++) {
                JSONObject lib = ownLibs.getJSONObject(i);
                String n = lib.optString("name", "");
                if (!n.isBlank() && seen.add(libKey(n))) out.put(lib);
            }
        }
        // 再补基础版本（父）的库，同 artifact 已被子声明覆盖则跳过
        JSONArray baseLibs = base == null ? null : base.optJSONArray("libraries");
        if (baseLibs != null) {
            for (int i = 0; i < baseLibs.length(); i++) {
                JSONObject lib = baseLibs.getJSONObject(i);
                String n = lib.optString("name", "");
                if (!n.isBlank() && seen.add(libKey(n))) out.put(lib);
            }
        }
        return out;
    }

    /** 去重键：group:artifact:classifier（忽略版本号；classifier 区分 natives 等变体，不可丢）。 */
    private static String libKey(String name) {
        String[] p = name.split(":");
        String classifier = p.length > 3 ? p[3] : "";
        return p[0] + ":" + p[1] + ":" + classifier;
    }

    /** 在合并后的依赖库中按 group:artifact 前缀查找 jar 路径（用于 module-path 加载），找不到返回 null。 */
    private Path findLibrary(JSONArray libs, String prefix) {
        if (libs == null) return null;
        for (int i = 0; i < libs.length(); i++) {
            JSONObject lib = libs.getJSONObject(i);
            String name = lib.optString("name", "");
            if (!name.startsWith(prefix)) continue;
            String[] parts = name.split(":");
            String rel = parts[0].replace('.', '/') + "/" + parts[1] + "/" + parts[2]
                    + "/" + parts[1] + "-" + parts[2]
                    + (parts.length > 3 ? "-" + parts[3] : "") + ".jar";
            Path jar = config.librariesPath().resolve(rel);
            if (Files.exists(jar)) return jar;
        }
        return null;
    }

    /** 按 group:artifact 前缀收集全部匹配库的 jar 路径（前缀匹配整个 asm 系列等）。 */
    private List<Path> findAllLibraries(JSONArray libs, String prefix) {
        List<Path> out = new ArrayList<>();
        if (libs == null) return out;
        for (int i = 0; i < libs.length(); i++) {
            JSONObject lib = libs.getJSONObject(i);
            String name = lib.optString("name", "");
            if (!name.startsWith(prefix)) continue;
            String[] parts = name.split(":");
            String rel = parts[0].replace('.', '/') + "/" + parts[1] + "/" + parts[2]
                    + "/" + parts[1] + "-" + parts[2]
                    + (parts.length > 3 ? "-" + parts[3] : "") + ".jar";
            Path jar = config.librariesPath().resolve(rel);
            if (Files.exists(jar)) out.add(jar);
        }
        return out;
    }

    /** 启动游戏进程，日志逐行回调 consumer。返回进程。skin 为离线皮肤注入服务（可 null）。 */
    public Process launch(String versionId, LauncherConfig.Account account, Path javaExe,
                          SkinServer skin,
                          Consumer<String> logLine, Consumer<Integer> onExit) throws IOException {
        return launch(versionId, account, javaExe, skin, null, logLine, onExit);
    }

    /**
     * 启动游戏进程，可指定服务器地址直达（多人游戏）。
     *
     * @param quickPlay 服务器地址（{@code host} 或 {@code host:port}）；null/空 = 普通启动
     */
    public Process launch(String versionId, LauncherConfig.Account account, Path javaExe,
                          SkinServer skin, String quickPlay,
                          Consumer<String> logLine, Consumer<Integer> onExit) throws IOException {
        return launch(versionId, account, javaExe, skin, quickPlay, null, logLine, onExit);
    }

    /**
     * 启动游戏进程，可直达服务器或直达本地存档。
     *
     * @param quickPlaySingleplayer 存档文件夹名；null/空 = 不直达存档
     */
    public Process launch(String versionId, LauncherConfig.Account account, Path javaExe,
                          SkinServer skin, String quickPlay, String quickPlaySingleplayer,
                          Consumer<String> logLine, Consumer<Integer> onExit) throws IOException {
        long buildStartNs = System.nanoTime();
        // 整合包实例启动前兜底：清单存在且尚未标记 verified 时，按 SHA-1 全量复检一次。
        // 坏文件在「大小正确、内容被改写」时不会在下载阶段暴露，只有读 jar 条目才会炸；
        // 这里提前拦下并引导去「修复文件」，避免游戏里抛 NoSuchFileException 让人以为是 Mod 冲突。
        Path vdForCheck = config.versionsPath().resolve(versionId);
        if (com.jwh.launcher.download.ModpackRepair.hasManifest(vdForCheck)) {
            com.jwh.launcher.download.ModpackRepair.verify(vdForCheck,
                    s -> { if (logLine != null) logLine.accept("[JWH] " + s); });
        }
        // Mod jar 体检：Forge 在最早期的 ModDirTransformerDiscoverer 阶段就会把 mods 下每个 jar
        // 挂成 union 文件系统并遍历包目录。任何一个 jar 在那一瞬间读不完整（写到一半、被占用、
        // 磁盘/安全软件瞬时读错），游戏就直接抛 UnionFileSystem$NoSuchFileException 退出码 1，
        // 玩家看到的却是「Java 版本不对 / Mod 冲突」，点修复后又时好时坏。
        // 这里先把每个 jar 完整读一遍（顺带校验 CRC），读不出来的当场点名，不让游戏去撞。
        com.jwh.launcher.util.ModJarAudit.Report jarAudit =
                com.jwh.launcher.util.ModJarAudit.audit(config.gameDirFor(versionId).resolve("mods"),
                        s -> { if (logLine != null) logLine.accept(s); });
        if (!jarAudit.ok()) {
            StringBuilder sb = new StringBuilder("Mod jar 读取失败（不是 Java 版本问题，也不是 Mod 冲突）：\n");
            int shown = 0;
            for (String b : jarAudit.bad()) {
                if (shown++ >= 6) {
                    sb.append("· …共 ").append(jarAudit.bad().size()).append(" 个\n");
                    break;
                }
                sb.append("· ").append(b).append('\n');
            }
            sb.append("\n这些文件现在从磁盘上读不出来：可能是下载/修复还没写完、被别的进程占用，")
                    .append("或磁盘（尤其是移动硬盘）瞬时读错。\n")
                    .append("点主页该版本的「修复文件」会按内容重新下载；反复出现请把实例移到内置硬盘，")
                    .append("并对原盘运行 chkdsk <盘符>: /f。");
            throw new IOException(sb.toString());
        }
        LaunchCommand lc = buildCommand(versionId, account, javaExe, skin, quickPlay, quickPlaySingleplayer);
        long buildMs = (System.nanoTime() - buildStartNs) / 1_000_000L;
        // 首次启动准备：新版本第一次打开不弹「选择语言」「辅助功能」引导页，直接进主菜单且默认简体中文
        boolean firstRunPatched = FirstRunSetup.apply(lc.workingDir());
        // 首行输出完整启动命令，便于排查（含 javaagent、全部游戏参数）
        if (logLine != null) {
            if (firstRunPatched) {
                logLine.accept("[JWH] 首次启动准备：已设为简体中文并跳过引导页");
            }
            logLine.accept("[JWH] 组装启动命令 " + buildMs + " ms（classpath / 依赖库校验 / 参数展开）");
            logLine.accept("[JWH] 启动命令: " + String.join(" ", lc.command()));
        }
        // 同时落盘日志，方便事后排查。
        // 这里不能用 autoFlush 的 PrintWriter：mod 多的整合包一次加载会打几万行，
        // 逐行 flush 等于几万次小 IO，日志线程一慢还会顶住游戏的 stdout 管道（反压游戏自身的日志写入）。
        // 改成 64KB 缓冲，攒够 512 行或 1 秒再落盘。
        java.io.BufferedWriter logFile = null;
        try {
            Path logDir = java.nio.file.Files.createDirectories(
                    ConfigManager.configPath().getParent().resolve("logs"));
            String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new java.util.Date());
            logFile = new java.io.BufferedWriter(
                    new java.io.OutputStreamWriter(
                            java.nio.file.Files.newOutputStream(logDir.resolve("game-" + versionId + "-" + ts + ".log")),
                            StandardCharsets.UTF_8), 1 << 16);
        } catch (Exception ignored) {
        }
        final java.io.BufferedWriter logFile0 = logFile;
        if (logFile0 != null) {
            try {
                logFile0.write("[JWH] 启动命令: " + String.join(" ", lc.command()));
                logFile0.newLine();
                logFile0.flush();
            } catch (Exception ignored) {
            }
        }
        ProcessBuilder pb = new ProcessBuilder(lc.command());
        pb.directory(lc.workingDir().toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        // 自动指令悬浮窗：跟着这一局起来（插件没装/没开时内部直接返回）
        try {
            com.jwh.launcher.plugin.AutoCommandPlugin.onGameStarted(p.pid(), config, lc.workingDir());
        } catch (Throwable t) {
            System.err.println("[JWH] 自动指令挂载异常：" + t);
        }
        // 房主端口识别的两条依据：①知道是哪个进程开的（扫描只认它）；
        // ②游戏内 agent 自己在 stdout 上打出准确端口，比扫端口可靠。
        if (com.jwh.launcher.net.RelayService.isHostingRoom()) {
            com.jwh.launcher.net.RelayService.noteGamePid(p.pid());
        }

        Thread t = new Thread(() -> {
            try (var in = p.getInputStream();
                 var reader = new java.io.BufferedReader(new java.io.InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                long lastFlushNs = System.nanoTime();
                int buffered = 0;
                while ((line = reader.readLine()) != null) {
                    if (logLine != null) logLine.accept(line);
                    // 自动指令：把进出世界的玩家名实时喂给传送面板的候选名单
                    try {
                        com.jwh.launcher.plugin.AutoCommandPlugin.onGameOutput(p.pid(), line);
                    } catch (Throwable ignored) {
                    }
                    if (logFile0 != null) {
                        try {
                            logFile0.write(line);
                            logFile0.newLine();
                        } catch (Exception ignored) {
                        }
                        buffered++;
                        if (buffered >= 512 || System.nanoTime() - lastFlushNs > 1_000_000_000L) {
                            try {
                                logFile0.flush();
                            } catch (Exception ignored) {
                            }
                            buffered = 0;
                            lastFlushNs = System.nanoTime();
                        }
                    }
                    // 游戏内 agent 开局域网后打 [JWH-AutoLan] READY port=N：房主房间立刻拿到准确端口。
                    int at = line == null ? -1 : line.indexOf("READY port=");
                    if (at >= 0) {
                        try {
                            String num = line.substring(at + "READY port=".length()).trim();
                            int d = 0;
                            while (d < num.length() && Character.isDigit(num.charAt(d))) d++;
                            if (d > 0) {
                                com.jwh.launcher.net.RelayService.noteAgentPort(Integer.parseInt(num.substring(0, d)));
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            try {
                int code = p.waitFor();
                if (logFile0 != null) {
                    try {
                        logFile0.write("===== 进程退出码: " + code + " =====");
                        logFile0.newLine();
                    } catch (Exception ignored) {
                    }
                }
                if (onExit != null) onExit.accept(code);
            } catch (InterruptedException ignored) {
            } finally {
                try {
                    com.jwh.launcher.plugin.AutoCommandPlugin.onGameExited();
                } catch (Throwable ignored) {
                }
                if (logFile0 != null) {
                    try {
                        logFile0.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }, "game-log-reader");
        t.setDaemon(true);
        t.start();
        return p;
    }

    private String replaceVars(String s, java.util.Map<String, String> vars) {
        for (java.util.Map.Entry<String, String> e : vars.entrySet()) {
            s = s.replace("${" + e.getKey() + "}", e.getValue() == null ? "" : e.getValue());
        }
        return s;
    }

    /** 与 GameInstaller 相同的 rules 过滤逻辑（保持独立实现避免耦合）。 */
    private boolean rulesAllow(JSONArray rules) {
        if (rules == null) return true;
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.getJSONObject(i);
            boolean match = true;
            JSONObject os = Json.optObj(rule, "os");
            if (os != null) {
                if (os.has("name") && !OSUtil.osMatches(os.optString("name"))) match = false;
                if (os.has("arch") && !OSUtil.archMatches(os.optString("arch"))) match = false;
            }
            JSONObject features = Json.optObj(rule, "features");
            if (features != null && match) {
                for (String key : features.keySet()) {
                    boolean expected = features.optBoolean(key);
                    if (launcherFeature(key) != expected) { match = false; break; }
                }
            }
            if (match) {
                return "allow".equals(rule.optString("action", "allow"));
            }
        }
        return false;
    }

    /** 启动器特性表：决定版本 JSON rules 中 features 的匹配结果。is_demo_user 必须为 false，否则会被加上 --demo 进入试玩。 */
    private boolean launcherFeature(String key) {
        return switch (key) {
            case "is_demo_user" -> false;
            case "has_custom_resolution" -> true;
            // 只有本次确实要直达服务器时才声称支持 quickPlay，
            // 否则 1.21.x 的 arguments 会把 --quickPlaySingleplayer 等空参数也塞进命令行。
            case "has_quick_plays_support" -> quickPlayActive.get() || quickPlaySingleActive.get();
            case "is_quick_play_singleplayer" -> quickPlaySingleActive.get();
            case "is_quick_play_multiplayer" -> quickPlayActive.get();
            case "is_quick_play_realms" -> false;
            default -> false;
        };
    }
}
