package com.jwh.launcher.download;

import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 从一个 Mod jar 里读出它自己的 Mod id（fabric.mod.json 的 {@code id} / mods.toml 的 {@code modId}）。
 *
 * <p>只给「按文件名去内容站找同名文件」当线索用：文件名和项目 slug 经常不是一个东西
 * （xaerominimap → xaeros-minimap、ClothConfig → cloth-config），jar 里的 id 基本就是 slug。
 * 读不到就是空串，调用方照常用文件名猜。</p>
 */
public final class ModJarInfo {

    /** mods.toml 里的 modId = "xxx"。 */
    private static final Pattern TOML_ID = Pattern.compile("(?m)^\\s*modId\\s*=\\s*[\"']([^\"']+)[\"']");

    /** 单个元数据文件的读取上限：正常几 KB，防畸形 jar 撑爆内存。 */
    private static final int MAX_BYTES = 512 * 1024;

    private ModJarInfo() {
    }

    /** 读 jar 的 Mod id；不是 jar / 读不到返回空串（不抛异常）。 */
    public static String modId(Path jar) {
        if (jar == null || !Files.isRegularFile(jar)) return "";
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry fabric = zip.getEntry("fabric.mod.json");
            if (fabric != null) {
                String text = read(zip, fabric);
                if (text != null) {
                    try {
                        String id = new JSONObject(text).optString("id", "").trim();
                        if (!id.isBlank()) return id;
                    } catch (Exception ignored) {
                        // fabric.mod.json 偶尔带注释，不是严格 JSON：落到 TOML 再看
                    }
                }
            }
            for (String name : new String[]{"META-INF/neoforge.mods.toml", "META-INF/mods.toml"}) {
                ZipEntry e = zip.getEntry(name);
                if (e == null) continue;
                String text = read(zip, e);
                if (text == null) continue;
                Matcher m = TOML_ID.matcher(text);
                if (m.find()) {
                    String id = m.group(1).trim();
                    if (!id.isBlank()) return id;
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static String read(ZipFile zip, ZipEntry e) {
        try (InputStream in = zip.getInputStream(e)) {
            byte[] buf = in.readNBytes(MAX_BYTES);
            return new String(buf, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            return null;
        }
    }
}
