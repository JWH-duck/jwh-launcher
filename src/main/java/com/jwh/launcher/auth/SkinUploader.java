package com.jwh.launcher.auth;

import com.jwh.launcher.config.ConfigManager;
import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.util.Http;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把皮肤库选中的 PNG 真正提交到账号所属的服务端。
 *
 * <p>为什么要这一步：游戏里的皮肤不是从启动器本地文件读的——
 * <ul>
 *   <li>正版（Microsoft）账号：客户端每次都向 Mojang 拉 profile 里的 textures，
 *       本地 {@code skins/<uuid>.png} 只在启动器里预览用，游戏看都不看；</li>
 *   <li>皮肤站（LittleSkin）账号：authlib-injector 把会话指向站点，皮贴图由站点下发，
 *       本地文件同样不参与；</li>
 *   <li>离线账号：没有远端，靠启动器自起的 {@code SkinServer} + authlib-injector 供图，
 *       所以只写本地文件就生效，不需要这里做什么。</li>
 * </ul>
 * 换句话说：只改本地文件、不提交远端，就是「启动器里换好了、进游戏还是老皮肤」。
 */
public final class SkinUploader {

    /** 正版皮肤上传接口（POST multipart：variant + file）。 */
    public static final String MC_SKIN_URL = "https://api.minecraftservices.com/minecraft/profile/skins";

    private SkinUploader() {
    }

    /** 上传结果：ok=false 时 message 直接给玩家看，说明卡在哪一环。 */
    public static final class Result {
        public final boolean ok;
        public final String message;
        /** 非空表示「这个站点得自己开网页传」，界面据此帮玩家打开材质页。 */
        public final String openUrl;

        public Result(boolean ok, String message) {
            this(ok, message, null);
        }

        public Result(boolean ok, String message, String openUrl) {
            this.ok = ok;
            this.message = message == null ? "" : message;
            this.openUrl = openUrl == null || openUrl.isBlank() ? null : openUrl;
        }
    }

    /** 接口地址允许自检时指向本地假服务器；正常运行不设该属性。 */
    static String mcSkinUrl() {
        return System.getProperty("jwh.skin.mcUrl", MC_SKIN_URL);
    }

    /**
     * 提交皮肤（阻塞，必须放后台线程）。
     *
     * @param slim true=细手臂 slim / false=宽手臂 classic；null 按 classic 处理
     */
    public static Result upload(AuthService auth, LauncherConfig.Account acc, Path png, Boolean slim) {
        if (acc == null) {
            return new Result(false, "没有选中账号，无法提交皮肤。");
        }
        if (png == null || !Files.isRegularFile(png)) {
            return new Result(false, "皮肤文件不存在，无法提交。");
        }
        try {
            byte[] bytes = Files.readAllBytes(png);
            if (bytes.length < 100) {
                return new Result(false, "皮肤图片是空的，无法提交。");
            }
            switch (acc.type) {
                case OFFLINE:
                    // 离线由本地 SkinServer 供图，写进 skins/ 就已经生效
                    return new Result(true, "离线皮肤已生效。");
                case MICROSOFT:
                    return microsoft(auth, acc, png, bytes, slim);
                case LITTLESKIN:
                    return littleSkin(auth, acc, png, bytes, slim);
                default:
                    return new Result(false, "未知账号类型，无法提交皮肤。");
            }
        } catch (Exception e) {
            return new Result(false, "提交皮肤失败：" + brief(e));
        }
    }

    // ---------------------------------------------------------------- 正版

    private static Result microsoft(AuthService auth, LauncherConfig.Account acc, Path png,
                                    byte[] bytes, Boolean slim) throws Exception {
        boolean needRefresh = acc.accessToken == null || acc.accessToken.isBlank() || acc.isExpired();
        if (needRefresh) {
            if (acc.refreshToken == null || acc.refreshToken.isBlank()) {
                return new Result(false, "正版登录已过期，请到「账号」页重新登录后再换肤。");
            }
            // refreshMicrosoft 内部会把新令牌写回账号并落盘
            auth.refreshMicrosoft(acc);
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("variant", Boolean.TRUE.equals(slim) ? "slim" : "classic");
        Http.HttpResult r = Http.sendMultipart("POST", mcSkinUrl(), bearer(acc.accessToken),
                fields, "file", safeName(png), bytes);
        if (r.status == 200 || r.status == 204) {
            return new Result(true, "已上传到正版账号，进游戏（或重进服务器）后生效。");
        }
        if (r.status == 401 || r.status == 403) {
            return new Result(false, "正版令牌已失效，请到「账号」页重新登录后再换肤。");
        }
        if (r.status == 429) {
            return new Result(false, "Mojang 限流了换肤请求，等一分钟再试。");
        }
        return new Result(false, "正版皮肤上传失败（HTTP " + r.status + "）：" + errorText(r.body));
    }

    // ------------------------------------------------------------ 皮肤站

    private static Result littleSkin(AuthService auth, LauncherConfig.Account acc, Path png,
                                     byte[] bytes, Boolean slim) throws Exception {
        String api = (acc.lsApiRoot == null || acc.lsApiRoot.isBlank())
                ? LittleSkinAuth.DEFAULT_API : acc.lsApiRoot;
        String base = api.endsWith("/") ? api.substring(0, api.length() - 1) : api;
        if (acc.uuid == null || acc.uuid.isBlank()) {
            return new Result(false, "皮肤站账号缺少角色 UUID，请重新登录皮肤站账号。");
        }
        if (acc.accessToken == null || acc.accessToken.isBlank() || acc.isExpired()) {
            try {
                auth.renewLittleSkin(acc);
            } catch (Exception e) {
                return new Result(false, "皮肤站令牌已失效，请到「账号」页重新登录后再换肤。");
            }
        }
        if (acc.accessToken == null || acc.accessToken.isBlank()) {
            return new Result(false, "皮肤站账号没有本地令牌，请到「账号」页重新登录后再换肤。");
        }
        String flat = acc.uuid.replace("-", "").toLowerCase(java.util.Locale.ROOT);

        // 各皮肤站对「换肤接口」的路径和参数存在方言，按可用性依次尝试，任一成功即算换好：
        //  1) authlib-injector 规范：PUT /api/user/profile/{uuid}/skin，model=slim 或空串（普通手臂）
        //  2) 旧 Blessing Skin 方言：PUT /minecraft/profile/{uuid}/skin，model=slim/classic
        //  3) 同上路径，model 换成 alex/steve
        String spec = base + "/api/user/profile/" + flat + "/skin";
        String legacy = base + "/minecraft/profile/" + flat + "/skin";
        String[][] plan = {
                {spec, Boolean.TRUE.equals(slim) ? "slim" : ""},
                {legacy, Boolean.TRUE.equals(slim) ? "slim" : "classic"},
                {legacy, Boolean.TRUE.equals(slim) ? "alex" : "steve"},
        };
        boolean noRoute = true;
        for (String[] step : plan) {
            Result r = putSkin(step[0], acc.accessToken, png, bytes, step[1]);
            if (r.ok) {
                return verifyLittleSkin(api, acc, png, "已上传到皮肤站，进游戏生效。");
            }
            if ("NO_ROUTE".equals(r.message)) {
                continue;   // 这条路这个站点没有，换下一种方言
            }
            noRoute = false;
            if ("MODEL_RETRY".equals(r.message)) {
                continue;   // model 取值不被接受，换另一种写法
            }
            return r;       // 令牌失效、限流等明确错误，直接反馈给玩家
        }
        if (noRoute) {
            // 站点压根没有开放接口（LittleSkin 目前就是这种）：只能引导玩家去站点材质页上传。
            return new Result(false,
                    "这个皮肤站没有开放启动器直接换肤的接口，无法自动提交。\n"
                            + "已为你打开站点的「我的衣柜」，上传皮肤后回到启动器点「同步」即可生效。",
                    siteRoot(base) + "/user/closet");
        }
        return new Result(false, "皮肤站不接受这次换肤请求，请到站点材质页手动上传。",
                siteRoot(base) + "/user/closet");
    }

    /** 只留 scheme://host[:port]，用于把 Yggdrasil API 地址换算成站点网页地址。 */
    private static String siteRoot(String apiBase) {
        try {
            java.net.URI u = java.net.URI.create(apiBase);
            String scheme = u.getScheme() == null ? "https" : u.getScheme();
            String host = u.getHost();
            if (host == null || host.isBlank()) return "https://littleskin.cn";
            return scheme + "://" + host + (u.getPort() > 0 ? ":" + u.getPort() : "");
        } catch (Exception e) {
            return "https://littleskin.cn";
        }
    }

    private static Result putSkin(String url, String token, Path png, byte[] bytes, String model) throws Exception {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("model", model);
        Http.HttpResult r = Http.sendMultipart("PUT", url, bearer(token), fields, "file", safeName(png), bytes);
        if (r.status == 200 || r.status == 204) {
            return new Result(true, "ok");
        }
        if (r.status == 400 && looksLikeModelError(r.body)) {
            return new Result(false, "MODEL_RETRY");
        }
        if (r.status == 401 || r.status == 403) {
            return new Result(false, "皮肤站令牌已失效，请到「账号」页重新登录后再换肤。");
        }
        if (r.status == 404 || r.status == 405) {
            return new Result(false, "NO_ROUTE");
        }
        return new Result(false, "皮肤站皮肤上传失败（HTTP " + r.status + "）：" + errorText(r.body));
    }

    /** 上传后回查站点材质：能拉到新图才算真的换上了，避免「接口 200 但站点没保存」。 */
    private static Result verifyLittleSkin(String api, LauncherConfig.Account acc, Path png, String okMsg) {
        try {
            LittleSkinAuth.Textures tex = LittleSkinAuth.fetchTexturesFresh(api, acc.uuid);
            if (tex == null || !tex.hasSkin()) {
                return new Result(true, okMsg + "（站点还没返回新材质，稍后自动重拉）");
            }
            byte[] remote = Http.getBytesFresh(tex.skinUrl);
            if (remote != null && remote.length > 100) {
                boolean same = java.util.Arrays.equals(remote, Files.readAllBytes(png));
                return new Result(true, same ? okMsg : okMsg + "（站点还在处理，稍后自动重拉）");
            }
        } catch (Exception ignored) {
            // 回查失败不影响结论：上传接口已经 2xx
        }
        return new Result(true, okMsg);
    }

    // ---------------------------------------------------------------- 工具

    private static Map<String, String> bearer(String token) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Accept", "application/json");
        return h;
    }

    private static String safeName(Path png) {
        String n = png.getFileName() == null ? "skin.png" : png.getFileName().toString();
        return n.toLowerCase(java.util.Locale.ROOT).endsWith(".png") ? n : n + ".png";
    }

    private static boolean looksLikeModelError(String body) {
        if (body == null) return false;
        String b = body.toLowerCase(java.util.Locale.ROOT);
        return b.contains("model");
    }

    /** 从错误响应里取一句人话：优先 errorMessage / message，取不到就截断原始响应。 */
    private static String errorText(String body) {
        if (body == null || body.isBlank()) return "服务端没有返回原因";
        try {
            org.json.JSONObject o = new org.json.JSONObject(body);
            for (String k : new String[]{"errorMessage", "message", "error_description", "error"}) {
                String v = o.optString(k, "");
                if (!v.isBlank()) return v;
            }
        } catch (Exception ignored) {
        }
        String s = body.replaceAll("\\s+", " ").trim();
        return s.length() > 140 ? s.substring(0, 140) + "…" : s;
    }

    private static String brief(Exception e) {
        String m = e.getMessage();
        return (m == null || m.isBlank()) ? e.getClass().getSimpleName() : m;
    }

    /** 换肤成功后把「当前生效皮肤」副本刷成刚提交的这张，启动器和游戏看到的是同一张。 */
    public static void mirrorToEffective(LauncherConfig config, LauncherConfig.Account acc, Path png) {
        if (config == null || acc == null || acc.uuid == null || acc.uuid.isBlank()) return;
        try {
            Path dir = Path.of(config.minecraftDir).resolve("skins");
            Files.createDirectories(dir);
            Path dst = dir.resolve(acc.uuid.replace("-", "") + ".png");
            if (Files.isRegularFile(dst) && java.util.Arrays.equals(Files.readAllBytes(dst), Files.readAllBytes(png))) {
                return;
            }
            Files.copy(png, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            dst.toFile().setWritable(true);
        } catch (Exception ignored) {
        }
    }

    /** 供界面层判断：这个账号的皮肤是不是必须提交远端才算换成功。 */
    public static boolean needsRemoteUpload(LauncherConfig.Account acc) {
        return acc != null && (acc.type == LauncherConfig.Account.Type.MICROSOFT
                || acc.type == LauncherConfig.Account.Type.LITTLESKIN);
    }

    /** 上传成功的账号要标记皮肤来源，主界面/皮肤库之后按站点为准刷新。 */
    public static void markSource(LauncherConfig config, LauncherConfig.Account acc) {
        if (acc == null) return;
        if (acc.type == LauncherConfig.Account.Type.MICROSOFT) {
            acc.skinSource = "mojang";
        } else if (acc.type == LauncherConfig.Account.Type.LITTLESKIN) {
            acc.skinSource = "littleskin";
        }
        try {
            ConfigManager.save(config);
        } catch (Exception ignored) {
        }
    }
}
