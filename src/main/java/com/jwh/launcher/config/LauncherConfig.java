package com.jwh.launcher.config;

import com.jwh.launcher.util.OSUtil;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 启动器全局配置。
 */
public class LauncherConfig {

    public static final String DEFAULT_MC_DIR;
    static {
        // 便携模式：默认游戏目录 = 启动器所在文件夹的 .minecraft（整个文件夹拷走即带走游戏）
        String portable = portableRoot();
        if (portable != null) {
            DEFAULT_MC_DIR = portable + "\\.minecraft";
        } else {
            // 兜底（拿不到程序位置时）：系统用户目录
            String dir;
            switch (OSUtil.currentOs()) {
                case WINDOWS -> dir = OSUtil.env("APPDATA", System.getProperty("user.home")) + "\\\\.minecraft";
                case MACOS -> dir = System.getProperty("user.home") + "/Library/Application Support/minecraft";
                default -> dir = System.getProperty("user.home") + "/.minecraft";
            }
            DEFAULT_MC_DIR = dir;
        }
    }

    /** 便携模式定位：程序 jar 所在目录的上一级（打包后 = JWH-Launcher 根目录）。 */
    private static String portableRoot() {
        try {
            java.nio.file.Path jar = java.nio.file.Path.of(
                    LauncherConfig.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return jar.getParent().getParent().toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** .minecraft 目录 */
    public String minecraftDir = DEFAULT_MC_DIR;
    /** 用户指定的 Java 路径，空 = 自动检测 */
    public String javaPath = "";
    /**
     * 曾经识别成功过的 java.exe 路径（最近若干条）。
     *
     * <p>装第二个 Java 时，安装器常把 JAVA_HOME / PATH 改成新装的那一个，
     * 老版本就从环境变量里消失、看起来像「装了新的就丢了旧的」。这里把识别过的路径记下来，
     * 下次扫描时只要文件还在就一并纳入，环境变量怎么变都不影响已装 Java 的可见性。</p>
     */
    public List<String> javaKnownPaths = new ArrayList<>();
    /** 最大内存 MB */
    public int maxMemory = 4096;
    /** 最小内存 MB */
    public int minMemory = 1024;
    /** 内存分配模式：auto=每次打开自动按本机可用内存分配安全值 / custom=手动自定义（不自动检测） */
    public String memoryMode = "auto";
    /** 版本隔离：true = 每个版本独立 saves/mods/config */
    public boolean versionIsolation = true;
    /** 下载并发线程数 */
    public int downloadThreads = 8;
    /** 内容下载源：auto=启动时自动测速选择最快的源（默认）/ official=官方 Mojang 源 / bmclapi=BMCLAPI 国内镜像。 */
    public String contentSource = "auto";
    /** 内存态：auto 模式下最近一次测速选中的实际源（"bmclapi"/"official"），不写入配置文件。 */
    public String resolvedSource = "";
    /** 窗口参数 */
    public int windowWidth = 875;
    public int windowHeight = 554;
    /** 启动游戏时附加 JVM 参数，空格分隔 */
    public String jvmArgs = "";
    /** 是否显示游戏日志窗口 */
    public boolean showGameLog = true;
    /** 背景音乐曲目展示名（去扩展名，小写归一）；空 = 启动时随机播放一首（默认）。 */
    public String musicTrack = "";
    /** 游戏窗口模式：windowed=窗口化（用 windowWidth/Height） / fullscreen=全屏。 */
    public String windowMode = "windowed";
    /** 界面语言；当前仅简体中文 zh_CN，其余项预留禁用。 */
    public String language = "zh_CN";
    /** 更新通道：stable=正式版 / beta=测试版（测试版更新更频繁，可能不稳定）。 */
    public String updateChannel = "stable";
    /** LittleSkin 上次登录用的账号（只记账号，不存密码） */
    public String lsSavedUser = "";

    /** 背景模式：default=默认渐变 / image=自定义图片 / transparent=透明 */
    public String bgMode = "default";
    /** 自定义背景图片路径（选图时会复制到配置目录，原图移动/删除不影响） */
    public String bgImagePath = "";
    /** 主文字颜色（hex，#e8eaed） */
    public String textColor = "";
    /** 次要文字颜色（hex，#9aa0a6） */
    public String dimColor = "";

    // ===== 自动指令插件（启动器内置，原版客户端也能用，不依赖任何加载器） =====
    /** 是否已安装（未安装时「更多 → 自动指令」显示下载按钮） */
    public boolean autoCmdInstalled = false;
    /** 是否启用：关闭后游戏启动不再挂悬浮窗 */
    public boolean autoCmdEnabled = false;
    /** 悬浮窗吸附边：0 左 1 右 2 上 3 下 */
    public int autoCmdDockSide = 0;
    /** 吸附位置；-1 = 默认贴左下 */
    public int autoCmdDockPos = -1;
    /** 列表滚动位置 */
    public int autoCmdScroll = 0;

    /**
     * Microsoft OAuth 客户端 ID（可选）。
     * 留空使用内置默认（Minecraft 官方公共 client_id）；
     * 微软已弃用官方桌面回跳，正版登录建议在 Azure 注册自己的应用并在此填入。
     */
    public String microsoftClientId = "";
    /**
     * Microsoft OAuth 重定向地址（与 Azure 应用注册的 Redirect URI 一致）。
     * 留空默认 oauth20_desktop.srf；若填 http://localhost:端口 形式，
     * 登录时会自动启动本地服务接收回跳（无需手动复制网址）。
     */
    public String microsoftRedirectUri = "";

    /**
     * 内置发号服务：装好即用，玩家不用自己填地址。
     *
     * <p>与官网分开走子域：官网是静态站（{@code jwhl.top}），发号 / 中继节点走
     * {@code room.jwhl.top}，两套 Nginx server 块、两张证书，互不影响（官网挂掉不影响联机，
     * 发号被打也不影响官网）。裸域 {@code jwhl.top/api/*} 仍保留同源反代，老版本照旧能用。</p>
     */
    public static final String DEFAULT_ROOM_SERVER = "https://room.jwhl.top";
    /** 发号服务回退基址：子域解析 / 证书异常时自动退回裸域反代，联机不至于整体不可用。 */
    public static final String FALLBACK_ROOM_SERVER = "https://jwhl.top";
    /** 1.0.32 及以前的内置地址；读旧配置时用它判断"玩家有没有自己改过"。 */
    public static final String LEGACY_ROOM_SERVER = "https://jwhl.top";
    /** 内置服务的访问口令。 */
    public static final String DEFAULT_ROOM_TOKEN = "jwh-room-2026";

    /**
     * 联机发号服务地址。
     * 留空 = 用内置的 {@link #DEFAULT_ROOM_SERVER}；填 off / none = 关闭 6 位房间号，
     * 只用陶瓦内核自己生成的 16 位随机码。
     */
    public String roomServer = DEFAULT_ROOM_SERVER;
    /** 发号服务的访问口令，留空 = 用内置口令。 */
    public String roomToken = DEFAULT_ROOM_TOKEN;

    /** 实际生效的发号地址：空值回落内置默认，off / none 表示关闭。 */
    public String effectiveRoomServer() {
        String s = roomServer == null ? "" : roomServer.trim();
        if (s.isEmpty()) return DEFAULT_ROOM_SERVER;
        if ("off".equalsIgnoreCase(s) || "none".equalsIgnoreCase(s)) return "";
        return s;
    }

    /** 实际生效的发号口令：空值回落内置默认。 */
    public String effectiveRoomToken() {
        String t = roomToken == null ? "" : roomToken.trim();
        return t.isEmpty() ? DEFAULT_ROOM_TOKEN : t;
    }

    /** 遗留字段（历史版本的自定义皮肤站配置，已停用；保留以便兼容读取旧配置）。 */
    public String skinSiteName = "";
    public String skinSiteRoot = "";

    /** 账号列表 */
    public List<Account> accounts = new ArrayList<>();
    /** 当前选中账号索引 */
    public int selectedAccount = -1;
    /** 主页上次选中的版本 id：切页/重启后按它恢复选中，不再总跳回列表第一项 */
    public String selectedVersionId = "";

    public Path minecraftPath() {
        return Path.of(minecraftDir);
    }

    public Path versionsPath() {
        return minecraftPath().resolve("versions");
    }

    public Path librariesPath() {
        return minecraftPath().resolve("libraries");
    }

    public Path assetsPath() {
        return minecraftPath().resolve("assets");
    }

    /** 是否开启版本隔离：开启时游戏数据目录 = versions/<id> */
    public Path gameDirFor(String versionId) {
        // 联机房间实例（room- 前缀）必须自带独立的 mods：这类实例是「和房主一模一样的环境」，
        // 一旦跟随全局版本隔离设置落到 .minecraft/mods，就会和其它实例互串，装好的同款 Mod 也不生效。
        if (versionId != null && versionId.startsWith("room-")) return versionsPath().resolve(versionId);
        return versionIsolation ? versionsPath().resolve(versionId) : minecraftPath();
    }

    /** 是否使用 BMCLAPI 国内镜像源（国内镜像，下载更快更稳）。 */
    public boolean useBmclapi() {
        if ("official".equals(contentSource)) return false;
        if ("bmclapi".equals(contentSource)) return true;
        return "bmclapi".equals(resolvedSource);
    }

    /** 版本清单地址（随下载源切换）。 */
    public String manifestUrl() {
        return useBmclapi()
                ? "https://bmclapi2.bangbang93.com/mc/game/version_manifest_v2.json"
                : "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        o.put("minecraftDir", minecraftDir);
        o.put("javaPath", javaPath);
        o.put("javaKnownPaths", new JSONArray(javaKnownPaths));
        o.put("maxMemory", maxMemory);
        o.put("minMemory", minMemory);
        o.put("memoryMode", memoryMode);
        o.put("versionIsolation", versionIsolation);
        o.put("downloadThreads", downloadThreads);
        o.put("contentSource", contentSource);
        o.put("windowWidth", windowWidth);
        o.put("windowHeight", windowHeight);
        o.put("jvmArgs", jvmArgs);
        o.put("showGameLog", showGameLog);
        o.put("musicTrack", musicTrack);
        o.put("windowMode", windowMode);
        o.put("language", language);
        o.put("updateChannel", updateChannel);
        o.put("bgMode", bgMode);
        o.put("bgImagePath", bgImagePath);
        o.put("textColor", textColor);
        o.put("dimColor", dimColor);
        o.put("autoCmdInstalled", autoCmdInstalled);
        o.put("autoCmdEnabled", autoCmdEnabled);
        o.put("autoCmdDockSide", autoCmdDockSide);
        o.put("autoCmdDockPos", autoCmdDockPos);
        o.put("autoCmdScroll", autoCmdScroll);
        o.put("microsoftClientId", microsoftClientId);
        o.put("microsoftRedirectUri", microsoftRedirectUri);
        o.put("roomServer", roomServer);
        o.put("roomToken", roomToken);
        o.put("skinSiteName", skinSiteName);
        o.put("skinSiteRoot", skinSiteRoot);
        o.put("lsSavedUser", lsSavedUser);
        JSONArray acc = new JSONArray();
        for (Account a : accounts) {
            acc.put(a.toJson());
        }
        o.put("accounts", acc);
        o.put("selectedAccount", selectedAccount);
        o.put("selectedVersionId", selectedVersionId);
        return o;
    }

    public static LauncherConfig fromJson(JSONObject o) {
        LauncherConfig c = new LauncherConfig();
        if (o.has("minecraftDir")) c.minecraftDir = o.optString("minecraftDir", DEFAULT_MC_DIR);
        if (o.has("javaPath")) c.javaPath = o.optString("javaPath", "");
        if (o.has("javaKnownPaths")) {
            JSONArray kp = o.optJSONArray("javaKnownPaths");
            if (kp != null) {
                for (int i = 0; i < kp.length() && c.javaKnownPaths.size() < 24; i++) {
                    String s = kp.optString(i, "").trim();
                    if (!s.isEmpty() && !c.javaKnownPaths.contains(s)) c.javaKnownPaths.add(s);
                }
            }
        }
        if (o.has("maxMemory")) c.maxMemory = o.optInt("maxMemory", 4096);
        if (o.has("minMemory")) c.minMemory = o.optInt("minMemory", 1024);
        if (o.has("memoryMode")) c.memoryMode = o.optString("memoryMode", "auto");
        if (o.has("versionIsolation")) c.versionIsolation = o.optBoolean("versionIsolation", true);
        if (o.has("downloadThreads")) c.downloadThreads = Math.max(1, o.optInt("downloadThreads", 8));
        if (o.has("contentSource")) c.contentSource = o.optString("contentSource", "auto");
        if (o.has("windowWidth")) c.windowWidth = o.optInt("windowWidth", 875);
        if (o.has("windowHeight")) c.windowHeight = o.optInt("windowHeight", 554);
        if (o.has("jvmArgs")) c.jvmArgs = o.optString("jvmArgs", "");
        if (o.has("showGameLog")) c.showGameLog = o.optBoolean("showGameLog", true);
        if (o.has("musicTrack")) c.musicTrack = o.optString("musicTrack", "");
        if (o.has("windowMode")) c.windowMode = "fullscreen".equals(o.optString("windowMode", "windowed")) ? "fullscreen" : "windowed";
        if (o.has("language")) c.language = o.optString("language", "zh_CN");
        if (o.has("updateChannel")) c.updateChannel = "beta".equals(o.optString("updateChannel", "stable")) ? "beta" : "stable";
        // 注意：旧配置里的 curseForgeKey 字段已不再读取——Key 改为环境变量注入
        // （JWH_CURSEFORGE_API_KEY，见 util.CurseForgeKey），
        // 源码、UI、配置文件均不落 key。
        if (o.has("bgMode")) c.bgMode = o.optString("bgMode", "default");
        if (o.has("bgImagePath")) c.bgImagePath = o.optString("bgImagePath", "");
        if (o.has("textColor")) c.textColor = o.optString("textColor", "");
        if (o.has("dimColor")) c.dimColor = o.optString("dimColor", "");
        if (o.has("autoCmdInstalled")) c.autoCmdInstalled = o.optBoolean("autoCmdInstalled", false);
        if (o.has("autoCmdEnabled")) c.autoCmdEnabled = o.optBoolean("autoCmdEnabled", false);
        if (o.has("autoCmdDockSide")) c.autoCmdDockSide = Math.max(0, Math.min(3, o.optInt("autoCmdDockSide", 0)));
        if (o.has("autoCmdDockPos")) c.autoCmdDockPos = o.optInt("autoCmdDockPos", -1);
        if (o.has("autoCmdScroll")) c.autoCmdScroll = Math.max(0, o.optInt("autoCmdScroll", 0));
        if (o.has("microsoftClientId")) c.microsoftClientId = o.optString("microsoftClientId", "");
        if (o.has("microsoftRedirectUri")) c.microsoftRedirectUri = o.optString("microsoftRedirectUri", "");
        // 旧配置里为空（= 没有发号服务）时自动升级成内置服务，老用户升级后也能直接拿 6 位短号。
        if (o.has("roomServer")) {
            String v = o.optString("roomServer", DEFAULT_ROOM_SERVER).trim();
            // 老版本把内置地址写进了配置文件，这里把「原样等于旧内置地址」的值视作未自定义，
            // 跟着升级到新内置地址；玩家自己填的其它地址一律原样保留。
            if (v.isEmpty() || v.equalsIgnoreCase(LEGACY_ROOM_SERVER)) {
                v = DEFAULT_ROOM_SERVER;
            }
            c.roomServer = v;
        }
        if (o.has("roomToken")) {
            String v = o.optString("roomToken", DEFAULT_ROOM_TOKEN).trim();
            c.roomToken = v.isEmpty() ? DEFAULT_ROOM_TOKEN : v;
        }
        if (o.has("skinSiteName")) c.skinSiteName = o.optString("skinSiteName", "");
        if (o.has("skinSiteRoot")) c.skinSiteRoot = o.optString("skinSiteRoot", "");
        if (o.has("lsSavedUser")) c.lsSavedUser = o.optString("lsSavedUser", "");
        if (o.has("accounts")) {
            JSONArray arr = o.optJSONArray("accounts");
            for (int i = 0; i < arr.length(); i++) {
                c.accounts.add(Account.fromJson(arr.getJSONObject(i)));
            }
        }
        c.selectedAccount = o.optInt("selectedAccount", -1);
        if (c.selectedAccount >= c.accounts.size()) c.selectedAccount = c.accounts.size() - 1;
        if (o.has("selectedVersionId")) c.selectedVersionId = o.optString("selectedVersionId", "");
        return c;
    }

    /** 账号模型：离线或正版 */
    public static class Account {
        public enum Type { OFFLINE, MICROSOFT, LITTLESKIN }

        public Type type;
        /** 显示名 */
        public String displayName;
        /** 游戏内用户名（离线=玩家名，正版=profile name） */
        public String userName;
        /** 正版 UUID（带横线）；离线=离线 UUID */
        public String uuid;
        /** 正版：微软 access token（Minecraft services） */
        public String accessToken = "";
        /** 正版：微软 refresh token（用于刷新登录） */
        public String refreshToken = "";
        /** 正版：access token 过期时间戳（ms） */
        public long expiresAt = 0;
        /** 皮肤等附加信息 */
        public String avatarUrl = "";
        /** 离线皮肤文件名（存于 <minecraftDir>/skins/ 下）；空 = 未设置皮肤 */
        public String skinFile = "";
        /** 皮肤模型：true=细手臂(slim) / false=宽手臂(classic)。仅当用户手动指定时有效，空=按贴图自动判定 */
        public Boolean skinSlim = null;
        /** 披风文件名（存于 <minecraftDir>/skins/ 下）；空 = 无披风 */
        public String capeFile = "";
        /**
         * 皮肤来源：""（旧数据，按老规则猜）/ "littleskin"（以皮肤站账号为准）/
         * "mojang"（以正版账号为准）/ "local"（用户在皮肤库里手动选的本地图）。
         * 主页小人与账号卡据此决定「谁说了算」，避免站点换了皮肤还被旧的生效副本盖住。
         */
        public String skinSource = "";
        /** LittleSkin 的 Yggdrasil 服务器地址（默认官方站点，换皮肤站时改这里） */
        public String lsApiRoot = "https://littleskin.cn/api/yggdrasil";

        public Account() {
        }

        public static Account offline(String name) {
            Account a = new Account();
            a.type = Type.OFFLINE;
            a.userName = name;
            a.displayName = name;
            a.uuid = OSUtil.offlineUuid(name);
            return a;
        }

        public boolean isExpired() {
            return type == Type.MICROSOFT && System.currentTimeMillis() > expiresAt - 300_000;
        }

        /**
         * 当前会话是否仍可视为“已登录”：离线账户恒有效；在线类型（微软 / LittleSkin）
         * 必须持有未过期的令牌。令牌过期或为空时返回 false，登录页应回退到登录表单。
         */
        public boolean sessionValid() {
            if (type == Type.OFFLINE) return true;
            if (type == Type.MICROSOFT) return !isExpired();
            if (accessToken == null || accessToken.isBlank()) return false;
            long exp = expiresAt > 0 ? expiresAt : jwtExpiryMs(accessToken);
            if (exp <= 0) return true; // 解析不到过期时间，保守视为有效，避免误杀
            return System.currentTimeMillis() < exp - 300_000;
        }

        /** 解析 JWT payload 中的 exp（秒），返回毫秒时间戳；解析失败返回 0。 */
        public static long jwtExpiryMs(String token) {
            try {
                String[] parts = token.split("\\.");
                if (parts.length < 2) return 0;
                String payload = parts[1].replace('-', '+').replace('_', '/');
                switch (payload.length() % 4) {
                    case 2: payload += "=="; break;
                    case 3: payload += "="; break;
                    default: break;
                }
                byte[] bytes = java.util.Base64.getDecoder().decode(payload);
                JSONObject o = new JSONObject(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
                long exp = o.optLong("exp", 0);
                return exp > 0 ? exp * 1000L : 0;
            } catch (Exception e) {
                return 0;
            }
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            o.put("type", type.name());
            o.put("displayName", displayName);
            o.put("userName", userName);
            o.put("uuid", uuid);
            o.put("accessToken", accessToken);
            o.put("refreshToken", refreshToken);
            o.put("expiresAt", expiresAt);
            o.put("avatarUrl", avatarUrl);
            o.put("skinFile", skinFile);
            if (skinSlim != null) o.put("skinSlim", skinSlim.booleanValue());
            o.put("capeFile", capeFile);
            o.put("skinSource", skinSource);
            o.put("lsApiRoot", lsApiRoot);
            return o;
        }

        public static Account fromJson(JSONObject o) {
            Account a = new Account();
            a.type = Type.valueOf(o.optString("type", "OFFLINE"));
            a.displayName = o.optString("displayName", "");
            a.userName = o.optString("userName", "");
            a.uuid = o.optString("uuid", "");
            a.accessToken = o.optString("accessToken", "");
            a.refreshToken = o.optString("refreshToken", "");
            a.expiresAt = o.optLong("expiresAt", 0);
            a.avatarUrl = o.optString("avatarUrl", "");
            a.skinFile = o.optString("skinFile", "");
            a.skinSlim = o.has("skinSlim") ? Boolean.valueOf(o.optBoolean("skinSlim")) : null;
            a.capeFile = o.optString("capeFile", "");
            a.skinSource = o.optString("skinSource", "");
            a.lsApiRoot = o.optString("lsApiRoot", "https://littleskin.cn/api/yggdrasil");
            return a;
        }
    }
}
