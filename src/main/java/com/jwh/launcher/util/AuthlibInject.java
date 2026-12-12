package com.jwh.launcher.util;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.nio.file.Path;

/**
 * authlib-injector 的启动参数拼装。
 *
 * <p>参数集合与主流第三方启动器的第三方登录脚本保持一致，逐条说明：
 * <ul>
 *   <li>{@code -Djavax.net.ssl.trustStoreType=WINDOWS-ROOT}：信任系统根证书，皮肤站走企业代理/自签根时不断 TLS；</li>
 *   <li>{@code -javaagent:<jar>=<API 根>}：把会话请求指到皮肤站；</li>
 *   <li>{@code -Dauthlibinjector.side=client}：明确按客户端侧注入；</li>
 *   <li>{@code -Dauthlibinjector.yggdrasil.prefetched=<base64 元数据>}：由启动器预取认证服务器元数据，游戏内不再请求一次；</li>
 *   <li>{@code -Dauthlibinjector.profileKey=disabled}：不再伪造玩家档案公钥。
 *       LittleSkin 的元数据里写着 {@code feature.enable_profile_key=true}，注入器默认据此开启伪造，
 *       给客户端塞一把 “AA==” 自签签名；原版服务端拿 Mojang 公钥验签必失败，玩家会被踢出并显示
 *       “无效的玩家档案公钥签名”。关掉后客户端与离线账号一样不带签名进服，只失去聊天签名。</li>
 * </ul>
 */
public final class AuthlibInject {

    private AuthlibInject() {
    }

    /**
     * @param cmd             启动命令（可直接 add 的列表）
     * @param agent           authlib-injector.jar 路径
     * @param apiRoot         认证服务器 API 根地址
     * @param prefetchMetadata 是否预取并内联元数据（外部皮肤站为 true，本地 SkinServer 为 false）
     */
    public static void append(List<String> cmd, Path agent, String apiRoot, boolean prefetchMetadata) {
        cmd.add("-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT");
        cmd.add("-javaagent:" + agent + "=" + apiRoot);
        cmd.add("-Dauthlibinjector.side=client");
        cmd.add("-Dauthlibinjector.profileKey=disabled");
        if (!prefetchMetadata) {
            return;
        }
        try {
            String meta = Http.getText(apiRoot);
            if (meta != null && !meta.isBlank()) {
                cmd.add("-Dauthlibinjector.yggdrasil.prefetched="
                        + Base64.getEncoder().encodeToString(meta.getBytes(StandardCharsets.UTF_8)));
            }
        } catch (Exception e) {
            System.err.println("[JWH] 预取认证服务器元数据失败，改由注入器自行请求：" + e.getMessage());
        }
    }
}
