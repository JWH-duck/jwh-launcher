package com.jwh.launcher.auth;

import com.jwh.launcher.config.LauncherConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 换肤上传自检：本地起假服务端（正版 / 皮肤站），逐个验证请求真的发出去了、参数对不对。
 * 不联网、不需要真实账号令牌。
 *
 * <p>覆盖：
 * <ol>
 *   <li>正版：POST multipart 带 Bearer、variant=classic、filename 以 .png 结尾、文件字节原样；</li>
 *   <li>正版 slim 选择透传；</li>
 *   <li>正版 401 → 提示重新登录，不误报成功；</li>
 *   <li>皮肤站：先试规范接口 {@code PUT /api/user/profile/{uuid}/skin}，站点 404 后回落旧方言；</li>
 *   <li>旧方言 model=classic 被 400 驳回后换 steve 重试并成功；</li>
 *   <li>皮肤站所有换肤接口都 404 时，不谎报成功，并给出站点材质页地址；</li>
 *   <li>皮肤站 401 → 令牌失效提示；</li>
 *   <li>离线账号不发生任何网络请求；</li>
 *   <li>needsRemoteUpload 只对正版/皮肤站为 true。</li>
 * </ol>
 */
public final class SkinUploadCheck {

    private static int pass = 0;
    private static int fail = 0;

    private static final AtomicReference<String> lastAuth = new AtomicReference<>("");
    private static final AtomicReference<String> lastBody = new AtomicReference<>("");
    private static final AtomicReference<String> lastMethod = new AtomicReference<>("");
    private static final AtomicReference<String> lastPath = new AtomicReference<>("");
    private static final AtomicReference<String> attempts = new AtomicReference<>("");
    private static final AtomicBoolean force401 = new AtomicBoolean(false);
    /** true=模拟「站点没开放任何换肤接口」，所有皮肤站上传一律 404。 */
    private static final AtomicBoolean noRoute = new AtomicBoolean(false);

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("jwh-skinup-");
        Path png = tmp.resolve("test-skin.png");
        byte[] pngBytes = samplePng();
        Files.write(png, pngBytes);

        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", SkinUploadCheck::handle);
        srv.start();
        int port = srv.getAddress().getPort();
        String base = "http://127.0.0.1:" + port;
        System.setProperty("jwh.skin.mcUrl", base + "/minecraft/profile/skins");

        try {
            // ---- 正版 classic ----
            LauncherConfig.Account ms = new LauncherConfig.Account();
            ms.type = LauncherConfig.Account.Type.MICROSOFT;
            ms.uuid = "11112222-3333-4444-5555-666677778888";
            ms.displayName = "DuckMS";
            ms.accessToken = "fake-mc-token";
            ms.expiresAt = System.currentTimeMillis() + 3_600_000L;

            force401.set(false);
            SkinUploader.Result r1 = SkinUploader.upload(new AuthService(new LauncherConfig()), ms, png, Boolean.FALSE);
            check("正版上传返回成功", r1.ok);
            check("正版走 POST", "POST".equals(lastMethod.get()));
            check("正版打到 /minecraft/profile/skins", lastPath.get().endsWith("/minecraft/profile/skins"));
            check("正版带 Bearer 令牌", lastAuth.get().contains("Bearer fake-mc-token"));
            check("multipart 含 variant=classic", lastBody.get().contains("name=\"variant\"") && lastBody.get().contains("classic"));
            check("multipart 文件字段名为 file", lastBody.get().contains("name=\"file\""));
            check("文件名以 .png 结尾", lastBody.get().contains("filename=\"test-skin.png\""));
            check("PNG 字节原样发出", lastBody.get().contains("PNG"));

            // ---- 正版 slim ----
            SkinUploader.Result r2 = SkinUploader.upload(new AuthService(new LauncherConfig()), ms, png, Boolean.TRUE);
            check("slim 选择透传", r2.ok && lastBody.get().contains("slim"));

            // ---- 正版 401 ----
            force401.set(true);
            SkinUploader.Result r3 = SkinUploader.upload(new AuthService(new LauncherConfig()), ms, png, Boolean.FALSE);
            check("401 判失败", !r3.ok);
            check("401 提示重新登录", r3.message.contains("重新登录"));
            force401.set(false);

            // ---- 皮肤站：规范接口 404 → 回落旧方言 → model 方言兜底成功 ----
            LauncherConfig.Account ls = new LauncherConfig.Account();
            ls.type = LauncherConfig.Account.Type.LITTLESKIN;
            ls.uuid = "aaaabbbb-cccc-dddd-eeee-ffff00001111";
            ls.displayName = "DuckLS";
            ls.accessToken = "fake-ls-token";
            ls.expiresAt = System.currentTimeMillis() + 3_600_000L;
            ls.lsApiRoot = base + "/api/yggdrasil";

            attempts.set("");
            SkinUploader.Result r4 = SkinUploader.upload(new AuthService(new LauncherConfig()), ls, png, Boolean.FALSE);
            check("皮肤站方言兜底后成功", r4.ok);
            check("皮肤站先试规范接口", attempts.get().contains("/api/user/profile/"));
            check("规范接口 404 后回落旧方言", lastPath.get().contains("/minecraft/profile/"));
            check("皮肤站走 PUT", "PUT".equals(lastMethod.get()));
            check("皮肤站路径含 uuid 去横线", lastPath.get().contains("aaaabbbbccccddddeeeeffff00001111/skin"));
            check("皮肤站带 Bearer 令牌", lastAuth.get().contains("Bearer fake-ls-token"));
            check("皮肤站最终用 steve", lastBody.get().contains("name=\"model\"") && lastBody.get().contains("steve"));

            // ---- 皮肤站：站点没有任何换肤接口 ----
            noRoute.set(true);
            SkinUploader.Result r7 = SkinUploader.upload(new AuthService(new LauncherConfig()), ls, png, Boolean.FALSE);
            check("无接口时不谎报成功", !r7.ok);
            check("无接口时给出材质页地址", r7.openUrl != null && r7.openUrl.endsWith("/user/closet"));
            check("无接口时提示去衣柜上传", r7.message.contains("衣柜"));
            noRoute.set(false);

            // ---- 皮肤站 401 ----
            force401.set(true);
            SkinUploader.Result r5 = SkinUploader.upload(new AuthService(new LauncherConfig()), ls, png, Boolean.FALSE);
            check("皮肤站 401 判失败", !r5.ok && r5.message.contains("重新登录"));
            force401.set(false);

            // ---- 离线：不发请求 ----
            LauncherConfig.Account off = LauncherConfig.Account.offline("TestDuck");
            lastPath.set("");
            SkinUploader.Result r6 = SkinUploader.upload(new AuthService(new LauncherConfig()), off, png, null);
            check("离线换肤直接成功", r6.ok);
            check("离线不发上传请求", lastPath.get().isEmpty());
            check("needsRemoteUpload: 离线=false", !SkinUploader.needsRemoteUpload(off));
            check("needsRemoteUpload: 正版=true", SkinUploader.needsRemoteUpload(ms));
            check("needsRemoteUpload: 皮肤站=true", SkinUploader.needsRemoteUpload(ls));
        } finally {
            srv.stop(0);
            System.clearProperty("jwh.skin.mcUrl");
        }

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) {
            System.exit(2);
        }
    }

    private static void handle(HttpExchange ex) throws java.io.IOException {
        String path = ex.getRequestURI().getPath();
        // 上传后的回查是 GET，不能让它把上传请求的记录覆盖掉
        boolean isUpload = !"GET".equalsIgnoreCase(ex.getRequestMethod());
        if (isUpload) {
            lastMethod.set(ex.getRequestMethod());
            lastPath.set(path);
            lastAuth.set(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            attempts.set(attempts.get() + path + " ");
        }
        int code = 200;
        String body = "{}";
        if (force401.get()) {
            code = 401;
            body = "{\"errorMessage\":\"The access token is invalid\"}";
        } else if (path.contains("/minecraft/profile/skins")) {
            code = 200;
            body = "{\"id\":\"x\"}";
        } else if (path.contains("/api/user/profile/")) {
            // 模拟 LittleSkin 这类站点：规范换肤接口根本没实现
            code = 404;
            body = "{}";
        } else if (path.contains("/minecraft/profile/")) {
            if (noRoute.get()) {
                code = 404;
                body = "{}";
            } else {
                // 只认 steve/alex 这种方言，classic/slim 一律 400
                String b = lastBody.get();
                boolean dialectOk = b.contains("steve") || b.contains("alex");
                if (!dialectOk) {
                    code = 400;
                    body = "{\"error\":\"Illegal model value\"}";
                } else {
                    code = 200;
                    body = "{\"ok\":true}";
                }
            }
        }
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, out.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(out);
        }
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("  OK   " + name);
        } else {
            fail++;
            System.out.println("  FAIL " + name);
        }
    }

    private static byte[] samplePng() throws Exception {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g = img.createGraphics();
        g.setColor(new java.awt.Color(0x66, 0x33, 0xCC));
        g.fillRect(0, 0, 64, 64);
        g.dispose();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", bo);
        return bo.toByteArray();
    }
}
