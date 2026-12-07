package com.jwh.launcher.util;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * CurseForge API Key 注入：源码 / UI / 配置文件均不落 key。
 *
 * <p>读取顺序：环境变量 {@code JWH_CURSEFORGE_API_KEY} → jar 同级的 {@code curseforge-key.json}
 * （内容 {@code {"key":"..."}}，随分发包附带，不进源码仓库）。都没有时返回空串，
 * 调用方（下载中心）自动走 CurseForge 网页搜索兜底，整合包安装则明确提示缺少 Key。</p>
 */
public final class CurseForgeKey {

    /** 注入变量名。 */
    public static final String ENV_JWH = "JWH_CURSEFORGE_API_KEY";

    /** jar 同级凭据文件名（与 microsoft-auth.json 同一口径）。 */
    private static final String CREDENTIAL_FILE = "curseforge-key.json";

    private static String bundleKey;

    private CurseForgeKey() {
    }

    /** 返回已注入的 Key；未配置返回空串。 */
    public static String get() {
        String v = System.getenv(ENV_JWH);
        if (v != null && !v.isBlank()) return v.trim();
        if (bundleKey != null) return bundleKey;
        bundleKey = distributionKey();
        return bundleKey;
    }

    /** 是否已配置（供设置页只读状态展示）。 */
    public static boolean configured() {
        return !get().isEmpty();
    }

    /** 读取 jar 同级 curseforge-key.json 的 key（分发专用，不进源码仓库）。 */
    private static String distributionKey() {
        try {
            Path jar = Path.of(CurseForgeKey.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isRegularFile(jar)) return "";
            Path json = jar.resolveSibling(CREDENTIAL_FILE);
            if (!Files.isRegularFile(json)) return "";
            String key = new org.json.JSONObject(Files.readString(json, StandardCharsets.UTF_8))
                    .optString("key", "").trim();
            return key;
        } catch (Exception e) {
            return "";
        }
    }
}
