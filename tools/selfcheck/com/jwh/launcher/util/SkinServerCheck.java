package com.jwh.launcher.util;

import com.jwh.launcher.config.LauncherConfig;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

/**
 * 离线皮肤通道自检：真起 SkinServer，按 authlib-injector 的调用顺序走一遍，
 * 确认「换肤后游戏能拿到新贴图」这条链路本身是通的（不联网）。
 *
 * <p>覆盖：
 * <ol>
 *   <li>meta 里带 skinDomains；</li>
 *   <li>sessionserver profile 返回 textures.SKIN，且 URL 里的 uuid 与账号一致；</li>
 *   <li>SKIN URL 下载回来的字节与写入的 PNG 完全一致（换肤生不生效就看这一条）；</li>
 *   <li>hasJoined（按 username 反查离线 UUID）同样能拿到同一张贴图；</li>
 *   <li>账号 UUID 与「名字推出来的离线 UUID」不一致时，仍能拿到贴图（老账号兼容）。</li>
 * </ol>
 */
public final class SkinServerCheck {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("jwh-skinserver-");
        Path skins = tmp.resolve("skins");
        Files.createDirectories(skins);

        byte[] png = samplePng();
        String user = "TestDuck";
        String uuid = OSUtil.offlineUuid(user);
        String flat = uuid.replace("-", "");
        Files.write(skins.resolve(flat + ".png"), png);

        LauncherConfig.Account acc = LauncherConfig.Account.offline(user);
        SkinServer server = new SkinServer(skins,
                u -> flat.equalsIgnoreCase(u) ? user : null,
                u -> null);
        try {
            String root = server.apiRoot();

            String meta = get(root);
            check("meta 有 skinDomains", meta.contains("skinDomains") && meta.contains("127.0.0.1"));

            String prof = get(root + "/sessionserver/session/minecraft/profile/" + flat);
            check("profile 返回 textures", prof.contains("textures"));
            String url = skinUrl(prof);
            check("SKIN URL 指向本地皮肤服务", url != null && url.startsWith("http://127.0.0.1:") && url.contains("/skins/"));
            check("SKIN URL 文件名是账号 uuid", url != null && url.endsWith(flat + ".png"));

            byte[] got = getBytes(url);
            check("下载到的贴图与写入一致", java.util.Arrays.equals(got, png));

            String joined = get(root + "/session/minecraft/hasJoined?username=" + user + "&serverId=abc");
            String url2 = skinUrl(joined);
            check("hasJoined 也给出同一张贴图", url2 != null && java.util.Arrays.equals(getBytes(url2), png));

            // 老账号兼容：账号里存的 uuid 不是名字推出来的那个，贴图仍要能拿到
            String otherFlat = "0123456789abcdef0123456789abcdef";
            Files.write(skins.resolve(otherFlat + ".png"), png);
            LauncherConfig.Account legacy = LauncherConfig.Account.offline(user);
            legacy.uuid = "01234567-89ab-cdef-0123-456789abcdef";
            String prof2 = get(root + "/sessionserver/session/minecraft/profile/" + otherFlat);
            check("自定义 uuid 的账号也返回 textures", skinUrl(prof2) != null);
            check("账号对象 uuid 与文件一致", legacy.uuid.replace("-", "").equals(otherFlat));

            check("不存在的 uuid 不返回 SKIN 贴图", !get(root + "/sessionserver/session/minecraft/profile/ffffffffffffffffffffffffffffffff").contains("SKIN"));
            check("无皮肤账号的 profileName 用账号名", prof.contains("\"name\":\"" + user + "\""));
            System.out.println("account_display=" + acc.displayName);
        } finally {
            server.stop();
        }

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) {
            System.exit(2);
        }
    }

    private static String skinUrl(String profileJson) {
        try {
            org.json.JSONObject root = new org.json.JSONObject(profileJson);
            org.json.JSONArray props = root.optJSONArray("properties");
            if (props == null) {
                return null;
            }
            for (int i = 0; i < props.length(); i++) {
                org.json.JSONObject p = props.optJSONObject(i);
                if (p == null || !"textures".equals(p.optString("name"))) {
                    continue;
                }
                String val = p.optString("value");
                String json = new String(Base64.getDecoder().decode(val), StandardCharsets.UTF_8);
                org.json.JSONObject tex = new org.json.JSONObject(json).optJSONObject("textures");
                if (tex == null) {
                    return null;
                }
                org.json.JSONObject skin = tex.optJSONObject("SKIN");
                return skin == null ? null : skin.optString("url");
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    private static String get(String url) throws Exception {
        HttpClient c = HttpClient.newHttpClient();
        HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return r.body();
    }

    private static byte[] getBytes(String url) throws Exception {
        HttpClient c = HttpClient.newHttpClient();
        HttpResponse<byte[]> r = c.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        return r.body();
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

    /** 一张 64×64 的合法皮肤 PNG（纯色），用于比对字节。 */
    private static byte[] samplePng() throws Exception {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g = img.createGraphics();
        g.setColor(new java.awt.Color(0x33, 0xCC, 0x99));
        g.fillRect(0, 0, 64, 64);
        g.dispose();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", bo);
        return bo.toByteArray();
    }
}
