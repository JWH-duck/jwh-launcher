package com.jwh.launcher.auth;

import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.config.ConfigManager;
import com.jwh.launcher.util.Http;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 账号服务：离线登录、微软登录（授权码/刷新）、账号保存与选择。
 */
public class AuthService {

    private final LauncherConfig config;

    public AuthService(LauncherConfig config) {
        this.config = config;
    }

    /** 添加离线账号并选中；同名（同离线 UUID）已有账号则复用并选中，避免重复堆积。 */
    public LauncherConfig.Account addOfflineAccount(String username) {
        String name = username == null || username.isBlank() ? "Steve" : username.trim();
        LauncherConfig.Account proto = LauncherConfig.Account.offline(name);
        for (LauncherConfig.Account existing : config.accounts) {
            if (existing.type == LauncherConfig.Account.Type.OFFLINE && proto.uuid.equals(existing.uuid)) {
                existing.displayName = name;
                existing.userName = name;
                config.selectedAccount = config.accounts.indexOf(existing);
                save();
                return existing;
            }
        }
        config.accounts.add(proto);
        config.selectedAccount = config.accounts.size() - 1;
        save();
        return proto;
    }

    /** 微软 Device Code 登录：用轮询拿到的 (access_token, refresh_token) 完成登录并保存账号。 */
    public LauncherConfig.Account loginMicrosoftWithTokens(JSONObject msToken) throws Exception {
        return finishMicrosoft(msToken);
    }

    /**
     * LittleSkin 账号密码登录：认证 → 拉皮肤/披风 → 写入账号并选中。
     * 与旧弹窗共用同一套落库逻辑；{@code remember} 仅记住账号名，不保存密码。
     */
    public LauncherConfig.Account loginLittleSkin(String user, String pass, boolean remember) throws Exception {
        LittleSkinAuth.Result r = LittleSkinAuth.authenticate(LittleSkinAuth.DEFAULT_API, user, pass, "");

        LittleSkinAuth.Textures tex = null;
        String skinFile = "";
        String capeFile = "";
        Boolean slim = null;
        try {
            tex = LittleSkinAuth.fetchTextures(LittleSkinAuth.DEFAULT_API, r.profileId);
            Path dir = config.minecraftPath().resolve("skins").resolve("library");
            if (tex != null && tex.hasSkin()) {
                Files.createDirectories(dir);
                String name = "皮肤站-" + r.profileName + ".png";
                Path p = dir.resolve(name);
                if (Http.download(tex.skinUrl, p)) {
                    skinFile = name;
                    slim = tex.slim ? Boolean.TRUE : Boolean.FALSE;
                }
            }
            if (tex != null && tex.hasCape()) {
                Files.createDirectories(dir);
                String name = "皮肤站-" + r.profileName + "-cape.png";
                Path p = dir.resolve(name);
                if (Http.download(tex.capeUrl, p)) capeFile = name;
            }
        } catch (Exception ignored) {
            // 纹理拿不到不阻断登录，后续可在皮肤库页手动重同步
        }

        LauncherConfig.Account acc = new LauncherConfig.Account();
        acc.type = LauncherConfig.Account.Type.LITTLESKIN;
        acc.displayName = r.profileName;
        acc.userName = r.profileName;
        acc.uuid = LittleSkinAuth.withDashes(r.profileId);
        acc.accessToken = r.accessToken;
        acc.refreshToken = r.clientToken;
        acc.expiresAt = LauncherConfig.Account.jwtExpiryMs(r.accessToken);
        acc.lsApiRoot = LittleSkinAuth.DEFAULT_API;
        acc.skinFile = skinFile;
        acc.capeFile = capeFile;
        acc.skinSlim = slim;
        // 皮肤以皮肤站为准（站点换肤后本地会跟着更新，主页小人不会被旧副本盖住）
        acc.skinSource = "littleskin";

        // 复用已有的同名 LittleSkin 账号，避免重复添加
        LauncherConfig.Account existing = null;
        for (LauncherConfig.Account a : config.accounts) {
            if (a.type == LauncherConfig.Account.Type.LITTLESKIN && a.uuid.equals(acc.uuid)) {
                existing = a;
                break;
            }
        }
        if (existing != null) {
            existing.displayName = acc.displayName;
            existing.userName = acc.userName;
            existing.accessToken = acc.accessToken;
            existing.refreshToken = acc.refreshToken;
            existing.expiresAt = acc.expiresAt;
            existing.skinFile = skinFile;
            existing.capeFile = capeFile;
            existing.skinSlim = slim;
            existing.skinSource = "littleskin";
            config.selectedAccount = config.accounts.indexOf(existing);
        } else {
            config.accounts.add(acc);
            config.selectedAccount = config.accounts.size() - 1;
        }

        config.lsSavedUser = remember ? user : "";
        save();
        return existing != null ? existing : acc;
    }

    /** 使用保存的 refresh_token 静默刷新。返回刷新后的账号，失败抛异常。 */
    public LauncherConfig.Account refreshMicrosoft(LauncherConfig.Account acc) throws Exception {
        if (acc.refreshToken == null || acc.refreshToken.isBlank()) {
            throw new IllegalStateException("该账号没有可用的刷新令牌，请重新登录");
        }
        JSONObject ms = MicrosoftAuthenticator.refreshMicrosoftToken(acc.refreshToken);
        return finishMicrosoft(ms);
    }

    private LauncherConfig.Account finishMicrosoft(JSONObject msToken) throws Exception {
        String msAccessToken = msToken.optString("access_token");
        if (msAccessToken.isBlank()) {
            throw new IllegalStateException("Microsoft 授权失败：" + msToken.optString("error_description", "未知错误"));
        }
        JSONObject mc = MicrosoftAuthenticator.completeMinecraftLogin(msAccessToken);

        // 复用已有的同名正版账号，避免重复添加
        LauncherConfig.Account acc = null;
        for (LauncherConfig.Account a : config.accounts) {
            if (a.type == LauncherConfig.Account.Type.MICROSOFT && a.uuid.equals(mc.optString("uuid"))) {
                acc = a;
                break;
            }
        }
        if (acc == null) {
            acc = new LauncherConfig.Account();
            acc.type = LauncherConfig.Account.Type.MICROSOFT;
            acc.uuid = mc.optString("uuid");
            acc.userName = mc.optString("name");
            config.accounts.add(acc);
        }
        acc.displayName = mc.optString("name");
        acc.userName = mc.optString("name");
        acc.uuid = mc.optString("uuid");
        acc.accessToken = mc.optString("accessToken");
        acc.expiresAt = mc.optLong("expiresAt", 0);
        // refresh_token 可能轮换，非空才覆盖
        if (msToken.has("refresh_token")) {
            acc.refreshToken = msToken.optString("refresh_token");
        }
        config.selectedAccount = config.accounts.indexOf(acc);
        save();
        return acc;
    }

    /** 启动前账号处理的提示（令牌续期成功 / 预检没连上网等），由启动流程写进游戏输出日志。 */
    public volatile String lastWarning = "";

    /** 获取当前选中账号；自动尝试刷新正版 token。失败则抛出异常（含网络/令牌失效）。 */
    public LauncherConfig.Account currentAccount(boolean refreshIfNeeded) throws Exception {
        if (config.selectedAccount < 0 || config.selectedAccount >= config.accounts.size()) {
            return null;
        }
        LauncherConfig.Account acc = config.accounts.get(config.selectedAccount);
        if (refreshIfNeeded && acc.type == LauncherConfig.Account.Type.LITTLESKIN) {
            return renewLittleSkin(acc);
        }
        if (acc.type == LauncherConfig.Account.Type.MICROSOFT && refreshIfNeeded && acc.isExpired()) {
            return refreshMicrosoft(acc);
        }
        return acc;
    }

    /**
     * 皮肤站账号：启动前预检令牌，失效/快过期就续期并写回配置。
     *
     * <p>令牌的生命周期必须在这里守住，否则玩家侧只会看到游戏主菜单红字
     * 「无效会话（请尝试重启游戏及启动器）」——那是客户端拿死令牌去校验的必然结果：
     * <ul>
     *   <li>预检只认站点状态码（{@link LittleSkinAuth#checkToken}）：204 无响应体也算有效。
     *       旧实现把 204 当异常 → 每次启动都续期 → 站点把旧令牌作废 → 正在跑的游戏进服被回
     *       Invalid access token，这既是「无效会话」的来源，也让令牌反复被自己作废。</li>
     *   <li>离过期不足 {@link #RENEW_BEFORE_MS} 就先续期，别等到进服那一刻刚好过期。</li>
     *   <li>站点明确判死且续期也失败时抛 {@link NeedRelogin}：<b>不再带着死令牌启动</b>。
     *       带死令牌启动 100% 会被正版验证的服务器回「无效会话」，启动器必须先把话说明白。</li>
     *   <li>纯网络问题（连不上、5xx）保留原令牌照常启动——很多玩家走穿透/代理，
     *       不能因为一次预检超时挡住启动。</li>
     * </ul>
     *
     * @throws NeedRelogin 令牌已被站点判定失效且自动续期失败，必须让玩家重新登录
     */
    public LauncherConfig.Account renewLittleSkin(LauncherConfig.Account acc) {
        lastWarning = "";
        String apiRoot = (acc.lsApiRoot == null || acc.lsApiRoot.isBlank())
                ? LittleSkinAuth.DEFAULT_API : acc.lsApiRoot;
        // 另一个窗口可能刚续期过：磁盘上的令牌比内存里的新，就先采用，别拿旧令牌去续期（会互相作废）
        adoptNewerDiskToken(acc);
        String token = acc.accessToken == null ? "" : acc.accessToken;
        if (token.isBlank()) {
            lastWarning = "当前皮肤站账号没有本地令牌，加入正版验证（online-mode=true）的服务器会被拒绝；"
                    + "请到「账号」页重新登录皮肤站账号。";
            return acc;
        }
        long now = System.currentTimeMillis();
        boolean nearExpiry = acc.expiresAt > 0 && acc.expiresAt - now < RENEW_BEFORE_MS;

        LittleSkinAuth.TokenCheck chk = null;
        if (!nearExpiry) {
            chk = LittleSkinAuth.checkToken(apiRoot, token, acc.refreshToken);
            // 预检结论写进日志：玩家报「一直让我重新登录」时，看这一行就知道站点到底回了什么
            System.err.println("[JWH] 皮肤站令牌预检：" + chk.state + "（" + apiRoot
                    + "，令牌指纹 " + tokenFp(token) + "）" + (chk.message.isBlank() ? "" : " " + chk.message));
            if (chk.state == LittleSkinAuth.TokenState.VALID) return acc;
            if (chk.state == LittleSkinAuth.TokenState.UNKNOWN) {
                lastWarning = "皮肤站令牌预检没连上（" + chk.message + "），已按现有令牌直接启动；"
                        + "若进服被踢并提示“无效会话”，请重试一次或到「账号」页重新登录。";
                return acc;
            }
        }
        boolean knownDead = chk != null && chk.state == LittleSkinAuth.TokenState.DEAD;
        try {
            // 续期时必须把角色一起带上：站点对「未绑定角色」的令牌只认带 selectedProfile 的 refresh，
            // 不带就永远回 400，玩家会陷进「重新登录也修不好」的死循环。
            LittleSkinAuth.Result r = LittleSkinAuth.refresh(apiRoot, token, acc.refreshToken,
                    acc.uuid, acc.displayName);
            if (r.accessToken != null && !r.accessToken.isBlank()) acc.accessToken = r.accessToken;
            if (r.clientToken != null && !r.clientToken.isBlank()) acc.refreshToken = r.clientToken;
            acc.expiresAt = LauncherConfig.Account.jwtExpiryMs(acc.accessToken);
            if (r.profileId != null && !r.profileId.isBlank()) acc.uuid = LittleSkinAuth.withDashes(r.profileId);
            if (r.profileName != null && !r.profileName.isBlank()) {
                acc.displayName = r.profileName;
                acc.userName = r.profileName;
            }
            save();
            System.err.println("[JWH] 皮肤站令牌已续期：" + acc.displayName
                    + "（有效期至 " + new java.util.Date(acc.expiresAt) + "）");
            lastWarning = (knownDead ? "皮肤站令牌已失效，启动前已自动续期（" : "皮肤站令牌即将过期，启动前已自动续期（")
                    + acc.displayName + "）。";
        } catch (Exception e) {
            if (knownDead) {
                markDead(acc);
                throw new NeedRelogin(acc.displayName + " 的皮肤站令牌已被站点判定失效，自动续期也失败："
                        + brief(e));
            }
            // 只是「快过期」但预检没做过：续期失败时再看一眼令牌到底还能不能用
            LittleSkinAuth.TokenCheck again = LittleSkinAuth.checkToken(apiRoot, token, acc.refreshToken);
            if (again.state == LittleSkinAuth.TokenState.DEAD) {
                markDead(acc);
                throw new NeedRelogin(acc.displayName + " 的皮肤站令牌已失效（" + again.message + "）");
            }
            lastWarning = "皮肤站令牌预检/续期没成功（" + brief(e) + "），已按现有令牌直接启动；"
                    + "若进服被踢并提示“无效会话”，请到「账号」页重新登录。";
        }
        return acc;
    }

    /** 令牌剩余有效期不足这个时长就先续期，避免「启动时还有效、进服时刚过期」。 */
    private static final long RENEW_BEFORE_MS = 24L * 60 * 60 * 1000;

    /**
     * 皮肤站令牌已失效且自动续期失败：必须重新登录，不能带着死令牌启动。
     * 由启动流程捕获后弹「去重新登录」，避免玩家只在游戏里看到「无效会话」。
     */
    public static class NeedRelogin extends RuntimeException {
        public NeedRelogin(String msg) {
            super(msg);
        }
    }

    /**
     * 同一台机器可能开着多个启动器窗口，令牌续期后只有其中一个写盘；
     * 另一个窗口内存里还是旧令牌，拿它去续期/启动就会把新令牌顶掉或直接失效。
     * 这里先看磁盘上是不是有更新（过期时间更晚）的同账号令牌，有就采用。
     */
    private boolean adoptNewerDiskToken(LauncherConfig.Account acc) {
        try {
            LauncherConfig disk = ConfigManager.load();
            if (disk == null || disk.accounts == null) return false;
            for (LauncherConfig.Account a : disk.accounts) {
                if (a == null || a.type != acc.type) continue;
                if (a.uuid == null || !a.uuid.equalsIgnoreCase(acc.uuid)) continue;
                if (a.accessToken == null || a.accessToken.isBlank()) continue;
                if (a.accessToken.equals(acc.accessToken)) continue;
                if (a.expiresAt <= acc.expiresAt) continue;
                acc.accessToken = a.accessToken;
                acc.refreshToken = a.refreshToken;
                acc.expiresAt = a.expiresAt;
                return true;
            }
        } catch (Exception ignored) {
            // 磁盘配置读不出来就按内存里的走
        }
        return false;
    }

    /** 令牌指纹（写日志用）：只出声一个短哈希，永远不把令牌本身写进日志。 */
    private static String tokenFp(String token) {
        if (token == null || token.isBlank()) return "空";
        return Integer.toHexString(token.hashCode()) + "/" + token.length();
    }

    private static String brief(Exception e) {        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        m = m.replace('\n', ' ').trim();
        return m.length() > 90 ? m.substring(0, 90) + "…" : m;
    }

    /**
     * 令牌已被站点判死：把账号的过期时间写成 0 并落盘。
     *
     * <p>否则账号页仍按「未过期」把它显示成已登录，玩家会反复选中它、反复撞同一堵墙。
     * 写成 0 之后账号页会显示成需要重新登录，和真实状态一致。
     */
    private void markDead(LauncherConfig.Account acc) {
        try {
            if (acc.expiresAt == 0L) return;
            acc.expiresAt = 0L;
            save();
            System.err.println("[JWH] 皮肤站令牌已失效，账号标记为需重新登录：" + acc.displayName);
        } catch (Exception ignored) {
            // 落盘失败不影响「这次启动被拦住」
        }
    }

    public void removeAccount(int index) {
        if (index >= 0 && index < config.accounts.size()) {
            config.accounts.remove(index);
            if (config.selectedAccount >= config.accounts.size()) {
                config.selectedAccount = config.accounts.size() - 1;
            }
            save();
        }
    }

    public void selectAccount(int index) {
        if (index >= 0 && index < config.accounts.size()) {
            config.selectedAccount = index;
            save();
        }
    }

    /** 设置离线账号的皮肤文件名（形如 <uuid>.png，存于 <minecraftDir>/skins/）。 */
    public void setOfflineSkin(LauncherConfig.Account acc, String skinFileName) {
        if (acc == null || acc.type != LauncherConfig.Account.Type.OFFLINE) return;
        acc.skinFile = skinFileName == null ? "" : skinFileName;
        save();
    }

    /** 移除离线账号的皮肤。 */
    public void removeOfflineSkin(LauncherConfig.Account acc) {
        if (acc == null) return;
        acc.skinFile = "";
        save();
    }

    private void save() {
        ConfigManager.save(config);
    }
}
