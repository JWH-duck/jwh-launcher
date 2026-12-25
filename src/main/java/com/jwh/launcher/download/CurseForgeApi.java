package com.jwh.launcher.download;

import com.jwh.launcher.util.Http;
import com.jwh.launcher.util.Json;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * CurseForge 官方 API 接入（需开发者 Key，可在 https://console.curseforge.com 免费申请）。
 * 端点：api.curseforge.com/v1；classId：6=Mods，12=Resourcepacks。
 */
public class CurseForgeApi {

    /** 搜索结果条目。 */
    public record Hit(String projectId, String title, String description, long downloads,
                      String logoUrl, String websiteUrl) {
    }

    /** 可直接下载的文件。 */
    public record File(String filename, String url) {
    }

    private static final String BASE = "https://api.curseforge.com/v1";

    private final String key;

    public CurseForgeApi(String key) {
        this.key = key == null ? "" : key;
    }

    public boolean hasKey() {
        return !key.isBlank();
    }

    private JSONObject get(String path) throws Exception {
        return new JSONObject(Http.getText(BASE + path, Map.of("x-api-key", key)));
    }

    /** 搜索。classId：6=Mods，12=Resourcepacks。 */
    public List<Hit> search(String query, String mcVersion, int classId, String loader, int pageSize) throws Exception {
        StringBuilder u = new StringBuilder("/mods/search?gameId=432&sortField=2&sortOrder=desc&pageSize=" + pageSize + "&index=0");
        if (classId > 0) u.append("&classId=").append(classId);
        if (query != null && !query.isBlank()) {
            u.append("&searchFilter=").append(URLEncoder.encode(query, StandardCharsets.UTF_8));
        }
        if (mcVersion != null && !mcVersion.isBlank()) {
            u.append("&gameVersion=").append(URLEncoder.encode(mcVersion, StandardCharsets.UTF_8));
        }
        if (loader != null && !loader.isBlank()) {
            u.append("&modLoaderType=").append(loaderType(loader));
        }
        JSONObject body = get(u.toString());
        JSONArray data = body.optJSONArray("data");
        List<Hit> out = new ArrayList<>();
        if (data == null) return out;
        for (int i = 0; i < data.length(); i++) {
            JSONObject m = data.getJSONObject(i);
            JSONObject logo = Json.optObj(m, "logo");
            JSONObject links = m.optJSONObject("links");
            out.add(new Hit(String.valueOf(m.optLong("id")),
                    m.optString("name"), m.optString("summary"),
                    m.optLong("downloadCount"),
                    logo == null ? "" : logo.optString("url"),
                    links == null ? "" : links.optString("websiteUrl")));
        }
        return out;
    }

    /**
     * 项目的文件表原始 JSON（pageSize 上限 200）。
     *
     * <p>「按文件名认文件」的场景（房间环境里只有文件名 + 大小）不能靠「最近一个适配版本」蒙，
     * 必须把文件表拿到手逐条比对，所以单独开一个返回原始条目的入口。</p>
     */
    public JSONArray filesOf(String projectId, String mc, String loader, int pageSize) throws Exception {
        StringBuilder u = new StringBuilder("/mods/" + projectId + "/files?index=0&pageSize="
                + Math.max(1, Math.min(pageSize, 200)));
        if (mc != null && !mc.isBlank()) {
            u.append("&gameVersion=").append(URLEncoder.encode(mc, StandardCharsets.UTF_8));
        }
        if (loader != null && !loader.isBlank()) {
            u.append("&modLoaderType=").append(loaderType(loader));
        }
        JSONObject body = get(u.toString());
        JSONArray data = body.optJSONArray("data");
        return data == null ? new JSONArray() : data;
    }

    /** 取适配 MC 版本与加载器的文件，并解析出直接下载地址。 */
    public File pickFile(String projectId, String mc, String loader) throws Exception {
        StringBuilder u = new StringBuilder("/mods/" + projectId + "/files?pageSize=50&index=0");
        if (mc != null && !mc.isBlank()) {
            u.append("&gameVersion=").append(URLEncoder.encode(mc, StandardCharsets.UTF_8));
        }
        if (loader != null && !loader.isBlank()) {
            u.append("&modLoaderType=").append(loaderType(loader));
        }
        JSONObject body = get(u.toString());
        JSONArray data = body.optJSONArray("data");
        if (data == null || data.isEmpty()) return null;
        JSONObject f = data.getJSONObject(0);
        long fileId = f.optLong("id");
        String filename = f.optString("fileName");
        JSONObject dl = get("/mods/" + projectId + "/files/" + fileId + "/download-url");
        String url = dl.optString("data");
        if (filename.isBlank() || url.isBlank()) return null;
        return new File(filename, url);
    }

    /** 整合包清单里的文件条目（manifest.json 的 files[] 按 fileID 批量查询得到）。 */
    public record PackFile(long fileId, long projectId, String fileName, String url, long size, JSONArray modules) {
    }

    /**
     * 按文件 ID 批量查询文件详情（POST /v1/mods/files）。
     * 单个整合包清单常有上百个条目，按 100 一批拆分；返回顺序不保证与入参一致，调用方按 fileId 建索引。
     * 若作者禁用第三方分发，downloadUrl 为 null，此时按 CurseForge CDN 规则用 fileId + fileName 拼兜底地址。
     */
    public List<PackFile> filesByIds(List<Long> ids) throws Exception {
        List<PackFile> out = new ArrayList<>();
        if (ids == null || ids.isEmpty()) return out;
        if (!hasKey()) throw new IllegalStateException("未配置 CurseForge API Key，无法解析整合包内容。");
        for (int from = 0; from < ids.size(); from += 100) {
            List<Long> batch = ids.subList(from, Math.min(ids.size(), from + 100));
            JSONArray arr = new JSONArray();
            for (Long id : batch) arr.put(id.longValue());
            JSONObject req = new JSONObject().put("fileIds", arr);
            String raw = Http.postJson(BASE + "/mods/files",
                    Map.of("x-api-key", key, "Accept", "application/json"), req.toString());
            JSONArray data = new JSONObject(raw).optJSONArray("data");
            if (data == null) continue;
            for (int i = 0; i < data.length(); i++) {
                JSONObject f = data.optJSONObject(i);
                if (f == null) continue;
                long fileId = f.optLong("id");
                String fileName = f.optString("fileName", "");
                String url = f.optString("downloadUrl", "");
                if (url.isBlank()) url = cdnUrl(fileId, fileName);
                out.add(new PackFile(fileId, f.optLong("modId"), fileName, url,
                        f.optLong("fileLength", -1), f.optJSONArray("modules")));
            }
        }
        return out;
    }

    /**
     * 按 CurseForge CDN 目录规则拼下载地址（作者禁用第三方分发时的兜底）。
     * 规则：fileId 位数 ≤4 时前 1 位 / 其余位；否则前 (len-3) 位 / 后 3 位。
     */
    public static String cdnUrl(long fileId, String fileName) {
        if (fileName == null || fileName.isBlank() || fileId <= 0) return "";
        String s = Long.toString(fileId);
        String a;
        String b;
        if (s.length() <= 4) {
            a = s.substring(0, 1);
            b = s.substring(1);
        } else {
            a = s.substring(0, s.length() - 3);
            b = s.substring(s.length() - 3);
        }
        if (b.isEmpty()) b = "0";
        String name = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        return "https://mediafilez.forgecdn.net/files/" + a + "/" + b + "/" + name;
    }

    /** CurseForge 加载器类型：1=Forge 2=Cauldron 3=LiteLoader 4=NeoForge 5=Fabric 6=Quilt。 */
    private static int loaderType(String loader) {
        if (loader == null) return -1;
        return switch (loader.toLowerCase()) {
            case "fabric" -> 5;
            case "quilt" -> 6;
            case "neoforge" -> 4;
            default -> 1;
        };
    }
}
