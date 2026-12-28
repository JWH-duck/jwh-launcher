package com.jwh.launcher.auth;

import com.jwh.launcher.util.Http;
import com.jwh.launcher.util.Json;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

/**
 * LittleSkin 皮肤站认证（Yggdrasil 外置登录协议）。
 * <p>站点地址默认 https://littleskin.cn/api/yggdrasil，接口遵循 authlib-injector 规范：
 * <ul>
 *   <li>POST /authserver/authenticate —— 账号密码换 accessToken</li>
 *   <li>POST /authserver/refresh —— 用旧 token 续期</li>
 *   <li>POST /authserver/validate —— 校验 token 是否还有效</li>
 *   <li>GET  /sessionserver/session/minecraft/profile/{uuid} —— 取皮肤/披风纹理</li>
 * </ul>
 * 返回的 selectedProfile.id 是**不带横线**的 32 位 UUID，存入配置时补横线。
 */
public final class LittleSkinAuth {

    /** LittleSkin 官网首页 */
    public static final String HOME = "https://littleskin.cn";
    /** 注册页 */
    public static final String REGISTER = "https://littleskin.cn/auth/register";
    /** 默认 Yggdrasil 根地址 */
    public static final String DEFAULT_API = "https://littleskin.cn/api/yggdrasil";

    private LittleSkinAuth() {
    }

    /** 认证结果：令牌 + 角色信息。 */
    public static final class Result {
        public String accessToken = "";
        public String clientToken = "";
        /** 32 位无横线 UUID */
        public String profileId = "";
        public String profileName = "";
    }

    /** 账号 + 密码换取令牌。密码错误/账号不存在抛 {@link SkinError}（带站点原文中文提示）。 */
    public static Result authenticate(String apiRoot, String username, String password, String clientToken)
            throws Exception {
        String token = (clientToken == null || clientToken.isBlank())
                ? UUID.randomUUID().toString().replace("-", "") : clientToken;
        JSONObject agent = new JSONObject();
        agent.put("name", "Minecraft");
        agent.put("version", 1);
        JSONObject body = new JSONObject();
        body.put("username", username);
        body.put("password", password);
        body.put("clientToken", token);
        body.put("agent", agent);
        body.put("requestUser", false);

        JSONObject resp = postObject(apiRoot + "/authserver/authenticate", body);
        Result r = new Result();
        r.accessToken = resp.optString("accessToken", "");
        r.clientToken = resp.optString("clientToken", token);
        JSONObject prof = Json.optObj(resp, "selectedProfile");
        boolean bound = prof != null;
        // 账号下还没建角色时站点不返回 selectedProfile，用 availableProfiles 的第一个顶上
        if (prof == null) {
            JSONArray arr = Json.optArr(resp, "availableProfiles");
            if (arr != null && arr.length() > 0) prof = arr.optJSONObject(0);
        }
        if (prof != null) {
            r.profileId = prof.optString("id", "");
            r.profileName = prof.optString("name", "");
        }
        if (r.accessToken.isBlank()) throw new SkinError("皮肤站没有返回令牌，登录未完成。");
        if (r.profileId.isBlank()) throw new SkinError("该账号下还没有创建角色，请先到官网新建一个角色再登录。");
        if (!bound) {
            // 站点回来的令牌没有绑定角色（selectedProfile 为 null）：这种令牌一过期就没法续期
            // （refresh 会被回「访问令牌未绑定角色，请在刷新时指定角色」），玩家只能反复重登。
            // 登录成功时顺手用选中的角色续期一次，把角色绑进令牌里。
            try {
                Result b = refresh(apiRoot, r.accessToken, r.clientToken, r.profileId, r.profileName);
                if (b.accessToken != null && !b.accessToken.isBlank()) r.accessToken = b.accessToken;
                if (b.clientToken != null && !b.clientToken.isBlank()) r.clientToken = b.clientToken;
                if (b.profileId != null && !b.profileId.isBlank()) r.profileId = b.profileId;
                if (b.profileName != null && !b.profileName.isBlank()) r.profileName = b.profileName;
            } catch (Exception ignored) {
                // 绑定失败不拦登录：至少这次能进游戏，下次登录会再试
            }
        }
        return r;
    }

    /** 用已有令牌续期；令牌被吊销时抛异常（此时要求重新登录）。 */
    public static Result refresh(String apiRoot, String accessToken, String clientToken) throws Exception {
        return refresh(apiRoot, accessToken, clientToken, null, null);
    }

    /**
     * 用已有令牌续期，并指定这次绑定哪个角色。
     *
     * <p>站点对「没有绑定角色的令牌」的续期要求非常硬：{@code refresh} 必须带上
     * {@code selectedProfile}，否则一律回 400「访问令牌未绑定角色，请在刷新时指定角色」。
     * 以前请求体里从不带角色，于是这类令牌永远续不上，玩家只能被反复要求重新登录。
     * 这里在知道角色（uuid + 名字）时补上，老的无角色令牌也能救回来。</p>
     *
     * @param profileId   32 位无横线或带横线的角色 UUID，可为空
     * @param profileName 角色名，可为空（只在有 id 时使用）
     */
    public static Result refresh(String apiRoot, String accessToken, String clientToken,
                                 String profileId, String profileName) throws Exception {
        JSONObject body = new JSONObject();
        body.put("accessToken", accessToken);
        if (clientToken != null && !clientToken.isBlank()) body.put("clientToken", clientToken);
        String pid = profileId == null ? "" : profileId.replace("-", "").trim();
        boolean askedProfile = pid.length() == 32;
        if (askedProfile) {
            JSONObject sel = new JSONObject();
            sel.put("id", pid);
            if (profileName != null && !profileName.isBlank()) sel.put("name", profileName.trim());
            body.put("selectedProfile", sel);
        }
        JSONObject resp;
        try {
            resp = postObject(apiRoot + "/authserver/refresh", body);
        } catch (Exception e) {
            if (!askedProfile) throw e;
            // 角色名对不上（玩家改过名）会让站点拒绝「指定角色」：退回不带角色的老请求，
            // 至少别把「能续期的令牌」因为名字过期搞成续期失败。
            JSONObject plain = new JSONObject();
            plain.put("accessToken", accessToken);
            if (clientToken != null && !clientToken.isBlank()) plain.put("clientToken", clientToken);
            resp = postObject(apiRoot + "/authserver/refresh", plain);
        }
        Result r = new Result();
        r.accessToken = resp.optString("accessToken", accessToken);
        r.clientToken = resp.optString("clientToken", clientToken == null ? "" : clientToken);
        JSONObject prof = Json.optObj(resp, "selectedProfile");
        if (prof != null) {
            r.profileId = prof.optString("id", "");
            r.profileName = prof.optString("name", "");
        } else if (askedProfile) {
            r.profileId = pid;
            r.profileName = profileName == null ? "" : profileName;
        }
        return r;
    }

    /** 令牌里有没有绑定角色（解析 JWT payload 的 selectedProfile）；解析不了按「有」处理。 */
    public static boolean tokenHasProfile(String accessToken) {
        String p = jwtPayload(accessToken);
        if (p == null) return true;
        return !p.isBlank() && !"null".equals(p);
    }

    /** 读 JWT 的 payload 段（不验签；失败返回 null）。 */
    private static String jwtPayload(String token) {
        try {
            if (token == null) return null;
            String[] parts = token.split("\\.");
            if (parts.length < 2) return null;
            String json = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            JSONObject o = Json.obj(json);
            if (!o.has("selectedProfile")) return null;
            return o.isNull("selectedProfile") ? "" : o.optString("selectedProfile", "");
        } catch (Exception e) {
            return null;
        }
    }

    /** 令牌是否仍有效（预检用，失败只返回 false 不抛）。 */
    public static boolean validate(String apiRoot, String accessToken, String clientToken) {
        try {
            JSONObject body = new JSONObject();
            body.put("accessToken", accessToken);
            if (clientToken != null && !clientToken.isBlank()) body.put("clientToken", clientToken);
            postObject(apiRoot + "/authserver/validate", body);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 令牌预检（启动前用）：有效返回 {@code null}；站点明确判定令牌失效时，把站点那句
     * “Invalid access token, please re-login.” 包成 {@link SkinError} 返回；
     * 网络/连接类失败则原样抛出异常，由调用方自行决定是“网络问题”还是“令牌死了”。
     */
    public static SkinError validateOrError(String apiRoot, String accessToken, String clientToken) throws Exception {
        JSONObject body = new JSONObject();
        body.put("accessToken", accessToken);
        if (clientToken != null && !clientToken.isBlank()) body.put("clientToken", clientToken);
        try {
            postObject(apiRoot + "/authserver/validate", body);
            return null;
        } catch (SkinError e) {
            return e;
        }
    }

    /** 令牌预检结论。 */
    public enum TokenState {
        /** 站点确认令牌可用。 */
        VALID,
        /** 站点明确回「访问令牌无效」。 */
        DEAD,
        /** 连不上 / 5xx / 请求异常：判断不了，不能当成失效。 */
        UNKNOWN
    }

    /** 令牌预检结果：状态 + 站点原文（DEAD 时是站点给的那句中文提示）。 */
    public static final class TokenCheck {
        public final TokenState state;
        public final String message;

        TokenCheck(TokenState state, String message) {
            this.state = state;
            this.message = message == null ? "" : message;
        }

        @Override
        public String toString() {
            return state + (message.isBlank() ? "" : ":" + message);
        }
    }

    /**
     * 启动前令牌预检（按状态码 + 响应体判断）。
     *
     * <p>Yggdrasil 规范里 {@code /authserver/validate} <b>成功返回 204 No Content</b>，响应体是空的；
     * 旧实现走 {@code postJson + JSON 解析}，把 204 当成「皮肤站返回了空响应」→ 误判令牌已失效 →
     * 每次启动都续期。续期会让站点把旧令牌作废，正在运行的游戏下次进服就被回
     * {@code Invalid access token}，玩家看到的就是「无效会话（请尝试重启游戏及启动器）」。</p>
     *
     * <p>2xx = 有效。401/403 <b>还要看响应体</b>：只有站点按 Yggdrasil 规范回了
     * {@code ForbiddenOperationException}（错误说明里带 invalid token / 请重新登录那一类）才算
     * 令牌真死；被限流、被中间层挡下来、CDN 回了一张 403 页面时响应体不是这个东西，
     * 一律按 {@link TokenState#UNKNOWN} 处理——否则玩家会陷入
     * 「弹窗让重新登录 → 登录完再启动还是同一个弹窗」的死循环，重登多少次都好不了。</p>
     *
     * <p>其余（连不上、5xx、400 请求异常）同样 {@link TokenState#UNKNOWN}，按现有令牌继续启动，
     * 绝不因为一次网络抖动让玩家去重新登录。</p>
     */
    public static TokenCheck checkToken(String apiRoot, String accessToken, String clientToken) {
        JSONObject body = new JSONObject();
        body.put("accessToken", accessToken == null ? "" : accessToken);
        if (clientToken != null && !clientToken.isBlank()) body.put("clientToken", clientToken);
        Http.HttpResult r;
        try {
            r = Http.postJsonRaw(apiRoot + "/authserver/validate", body.toString());
        } catch (Exception e) {
            return new TokenCheck(TokenState.UNKNOWN, "校验请求没发出去：" + oneLine(e));
        }
        if (r.status >= 200 && r.status < 300) return new TokenCheck(TokenState.VALID, "");
        String em = errorMessageOf(r.body);
        if (r.status == 401 || r.status == 403) {
            if (isYggdrasilTokenError(r.body)) {
                return new TokenCheck(TokenState.DEAD,
                        em.isBlank() ? "站点判定令牌无效（HTTP " + r.status + "）" : em);
            }
            // 没有 Yggdrasil 的错误体：不是「令牌无效」这句话，判断不了，别拦启动
            return new TokenCheck(TokenState.UNKNOWN, "令牌校验返回 HTTP " + r.status
                    + "，但响应不是皮肤站的令牌错误（可能被限流/拦截）"
                    + (em.isBlank() ? "" : "：" + em));
        }
        return new TokenCheck(TokenState.UNKNOWN, "令牌校验返回 HTTP " + r.status
                + (em.isBlank() ? "" : "：" + em));
    }

    /**
     * 这个 401/403 响应体是不是皮肤站按 Yggdrasil 规范回的「令牌无效」。
     *
     * <p>认 error 字段是 ForbiddenOperationException，或错误说明里出现 invalid token /
     * 访问令牌无效 / 重新登录 这类关键词。拿不到 JSON 就当不是。</p>
     */
    private static boolean isYggdrasilTokenError(String body) {
        if (body == null || body.isBlank()) return false;
        try {
            JSONObject o = Json.obj(body);
            String err = o.optString("error", "");
            String msg = o.optString("errorMessage", "");
            if ("ForbiddenOperationException".equalsIgnoreCase(err)) return true;
            String all = (err + " " + msg).toLowerCase(java.util.Locale.ROOT);
            return all.contains("invalid token") || all.contains("invalid access token")
                    || all.contains("访问令牌无效") || all.contains("重新登录");
        } catch (Exception e) {
            return false;
        }
    }

    /** 从站点错误响应体里取 errorMessage（拿不到返回空串，不抛）。 */
    static String errorMessageOf(String body) {
        if (body == null || body.isBlank()) return "";
        try {
            return Json.obj(body).optString("errorMessage", "");
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String oneLine(Exception e) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        m = m.replace('\n', ' ').trim();
        return m.length() > 80 ? m.substring(0, 80) + "…" : m;
    }

    /** 皮肤/披风纹理。 */
    public static final class Textures {
        public String skinUrl = "";
        public String capeUrl = "";
        /** true = 细手臂（slim），false = 宽手臂（classic） */
        public boolean slim = false;
        public boolean hasSkin() {
            return skinUrl != null && !skinUrl.isBlank();
        }
        public boolean hasCape() {
            return capeUrl != null && !capeUrl.isBlank();
        }
    }

    /**
     * 取某角色的纹理。textures 放在 properties 数组里，value 是 base64 的 JSON（与 Mojang 同格式）。
     * 站点未设置皮肤/披风时对应 URL 为空。
     */
    public static Textures fetchTextures(String apiRoot, String profileId) throws Exception {
        return fetchTextures(apiRoot, profileId, false);
    }

    /**
     * 同 {@link #fetchTextures}，但带时间戳参数，绕开中间层缓存。
     * 皮肤站换完皮肤后 CDN 可能还回旧的 textures，这一路保证拿到站点当前的。
     */
    public static Textures fetchTexturesFresh(String apiRoot, String profileId) throws Exception {
        return fetchTextures(apiRoot, profileId, true);
    }

    private static Textures fetchTextures(String apiRoot, String profileId, boolean fresh) throws Exception {
        String uuid = profileId == null ? "" : profileId.replace("-", "");
        if (uuid.isBlank()) throw new IllegalArgumentException("缺少角色 UUID");
        String url = apiRoot + "/sessionserver/session/minecraft/profile/" + uuid + "?unsigned=false";
        if (fresh) url += "&t=" + System.currentTimeMillis();
        String text = Http.getText(url);
        JSONObject root = Json.obj(text);
        Textures t = new Textures();
        JSONArray props = Json.optArr(root, "properties");
        if (props == null) return t;
        for (int i = 0; i < props.length(); i++) {
            JSONObject p = props.optJSONObject(i);
            if (p == null || !"textures".equals(p.optString("name"))) continue;
            String val = p.optString("value", "");
            if (val.isBlank()) continue;
            JSONObject tex = Json.obj(new String(Base64.getDecoder().decode(val), StandardCharsets.UTF_8));
            JSONObject block = Json.optObj(tex, "textures");
            if (block == null) break;
            JSONObject skin = Json.optObj(block, "SKIN");
            if (skin != null) {
                t.skinUrl = skin.optString("url", "");
                JSONObject meta = Json.optObj(skin, "metadata");
                t.slim = meta != null && "slim".equals(meta.optString("model", ""));
            }
            JSONObject cape = Json.optObj(block, "CAPE");
            if (cape != null) t.capeUrl = cape.optString("url", "");
            break;
        }
        return t;
    }

    /** 32 位无横线 UUID → 标准带横线格式（配置里统一存带横线）。 */
    public static String withDashes(String id) {
        String s = id == null ? "" : id.replace("-", "");
        if (s.length() != 32) return id == null ? "" : id;
        return s.substring(0, 8) + "-" + s.substring(8, 12) + "-" + s.substring(12, 16)
                + "-" + s.substring(16, 20) + "-" + s.substring(20);
    }

    /** POST JSON 并解析；4xx 时把站点返回的 errorMessage 直接抛出来（比 HTTP 状态码好懂）。 */
    private static JSONObject postObject(String url, JSONObject body) throws Exception {
        String resp;
        try {
            resp = Http.postJson(url, body.toString());
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            int at = msg.indexOf("body=");
            if (at >= 0) {
                try {
                    JSONObject err = Json.obj(msg.substring(at + 5));
                    String em = err.optString("errorMessage", "");
                    if (!em.isBlank()) throw new SkinError(em);
                } catch (SkinError se) {
                    throw se;
                } catch (Exception ignored) {
                    // 响应体不是 JSON，按原异常往外抛
                }
            }
            throw e;
        }
        if (resp == null || resp.isBlank()) throw new SkinError("皮肤站返回了空响应。");
        return Json.obj(resp);
    }

    /** 站点业务错误（已翻译成中文提示），界面直接把 getMessage() 显示给玩家。 */
    public static class SkinError extends RuntimeException {
        public SkinError(String msg) {
            super(msg);
        }
    }
}
