package com.jwh.launcher.download;

import com.jwh.launcher.util.CurseForgeKey;
import com.jwh.launcher.util.Http;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 清单里查不到的那几个 Mod：后台自动去公开内容站上找同一个文件。
 *
 * <p>房主建房时只会把「文件名 + 大小 + SHA-1」传上房间后台（jar 本身不上传），所以房客能不能装上
 * 完全取决于这个文件在公开内容源里能不能被认出来。原来只有 Modrinth 一条路：SHA-1 反查不到就整次
 * 安装失败——只发在 CurseForge、或者同一版本被重新打包过的 Mod 全部落到这里。</p>
 *
 * <p>这一层补两条路，都是纯后台的 HTTP，不弹窗、不需要玩家点任何东西：</p>
 * <ol>
 *   <li>CurseForge：配了 Key 时走官方 API 按文件名搜项目再翻文件；没配 Key 时走 CurseForge 公开
 *       数据镜像（api.cfwidget.com）按项目 slug 取文件表。两者拿到的是同一份官方文件记录，
 *       下载地址用 fileId + 文件名拼 CDN 规则，和官方 API 给的 downloadUrl 等价。</li>
 *   <li>Modrinth 站内搜索：哈希没收录但项目还在的情况（作者重打包、文件被替换过），按文件名搜项目再
 *       翻版本，找到同名文件。</li>
 * </ol>
 *
 * <p>命中条件只有一个：<b>文件名完全一致</b>。大小对不上或者名字差一个字都算没找到——宁可让房客回落到
 * 房主直传，也不能拿相似版本凑数（版本差一个补丁号就可能一进游戏就崩）。真正的最终校验仍在调用方：
 * 下载完按 SHA-1 比对。</p>
 */
public final class ModWebFallback {

    /** CFWidget：CurseForge 公开数据镜像（无需 Key），只按项目 slug / ID 取。 */
    private static final String CFWIDGET = "https://api.cfwidget.com/minecraft/";

    private static final Map<String, String> JSON_HEADERS = Map.of(
            "Accept", "application/json",
            "User-Agent", "JWH-Launcher");

    /**
     * 一次解析结果。
     *
     * @param url    首选下载地址
     * @param altUrl 备用地址（同一份文件的另一个 CDN 入口，首选 404 时用）
     */
    public record Hit(String url, String altUrl, String fileName, long size, String projectId,
                      String version, String source) {
    }

    /** 总预算：一个 Mod 最多花这么久去找，找不到就让调用方走别的兜底。 */
    private static final long BUDGET_MS = 20_000L;

    /** 每条取源通道各自的预算：单条通道卡住不能吃掉整次安装的时间。 */
    private static final long CFAPI_STAGE_MS = 12_000L;
    private static final long CFWIDGET_STAGE_MS = 8_000L;

    /**
     * 通道熔断：CF 官方 API 连续超时/失败几次后，本轮进程内一段时间不再走它。
     * 实测被限流时单条请求能挂到读超时，一个房间几十个 Mod 全走一遍会把安装拖成几十分钟。
     */
    private static final java.util.concurrent.atomic.AtomicInteger CFAPI_FAILS =
            new java.util.concurrent.atomic.AtomicInteger();
    private static volatile long cfApiBlockedUntil;

    private static final java.util.concurrent.ExecutorService STAGE_POOL =
            java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "jwh-modweb");
                t.setDaemon(true);
                return t;
            });

    private ModWebFallback() {
    }

    /** 单条通道按预算执行；超时直接掐掉，当作没找到。 */
    private static Hit stage(long budgetMs, java.util.function.Supplier<Hit> fn) {
        if (budgetMs <= 0) return null;
        java.util.concurrent.Future<Hit> f = STAGE_POOL.submit(fn::get);
        try {
            return f.get(Math.max(1000L, budgetMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            f.cancel(true);
            return null;
        } catch (Exception e) {
            f.cancel(true);
            return null;
        }
    }

    /** 按文件名去公开内容站找同一个文件（默认预算）。 */
    public static Hit resolve(String fileName, long size, String mcVersion, String loader) {
        return resolve(fileName, size, mcVersion, loader, "", BUDGET_MS);
    }

    /**
     * 同上，额外带一个「Mod 自身的 id」当线索（房主端能读 jar，房客端没有）。
     *
     * <p>文件名和项目 slug 经常对不上（xaerominimap → xaeros-minimap、ClothConfig → cloth-config），
     * 但 jar 里 {@code fabric.mod.json} / {@code mods.toml} 的 id 基本就是 slug。房主建房时读一次
     * 塞进来，命中率比纯猜文件名高得多。</p>
     *
     * @param modIdHint 清单里 Mod 的 id，可为空
     * @param budgetMs  本次查找的总时间预算
     */
    public static Hit resolve(String fileName, long size, String mcVersion, String loader,
                              String modIdHint, long budgetMs) {
        if (fileName == null || fileName.isBlank()) return null;
        if (!fileName.toLowerCase(Locale.ROOT).endsWith(".jar")) return null;
        long deadline = System.currentTimeMillis() + Math.max(3000L, budgetMs);
        List<String> slugs = slugCandidates(fileName);
        if (modIdHint != null && !modIdHint.isBlank()) {
            List<String> withHint = new ArrayList<>();
            String hint = slugOf(modIdHint);
            if (!hint.isBlank()) withHint.add(hint);
            withHint.addAll(slugs);
            slugs = withHint;
        }

        Hit h = null;
        long left = deadline - System.currentTimeMillis();
        if (System.currentTimeMillis() >= cfApiBlockedUntil) {
            final String fName = fileName, mc = mcVersion, ld = loader;
            final long dl = deadline;
            h = stage(Math.min(CFAPI_STAGE_MS, left), () -> byCurseForgeApi(fName, size, mc, ld, dl));
            if (h != null) {
                CFAPI_FAILS.set(0);
            } else if (CFAPI_FAILS.incrementAndGet() >= 3) {
                // 连续三次连不上/超时：两分钟内别的 Mod 不再等这条路
                cfApiBlockedUntil = System.currentTimeMillis() + 120_000L;
            }
        }
        if (h != null) return h;
        final List<String> slugList = slugs;
        final String fName2 = fileName, mc2 = mcVersion, ld2 = loader;
        final long dl2 = deadline;
        h = stage(Math.min(CFWIDGET_STAGE_MS, deadline - System.currentTimeMillis()),
                () -> byCfwidget(fName2, size, slugList, dl2));
        if (h != null) return h;
        return stage(deadline - System.currentTimeMillis(),
                () -> byModrinthSearch(fName2, size, mc2, ld2, dl2));
    }

    // ------------------------------------------------------------ CurseForge 官方 API

    private static Hit byCurseForgeApi(String fileName, long size, String mcVersion, String loader,
                                       long deadline) {
        String key = CurseForgeKey.get();
        if (key == null || key.isBlank()) return null;
        CurseForgeApi api = new CurseForgeApi(key);
        String core = coreName(fileName);
        if (core.isBlank()) return null;
        try {
            List<CurseForgeApi.Hit> hits = api.search(core, mcVersion, 6, loader, 20);
            int tried = 0;
            for (CurseForgeApi.Hit hit : hits) {
                if (tried++ >= 8 || System.currentTimeMillis() > deadline) break;
                JSONObject f = matchInApiFiles(api, hit.projectId(), fileName, size, mcVersion, loader);
                if (f == null) continue;
                String name = f.optString("fileName", fileName);
                long fileId = f.optLong("id", 0);
                long len = f.optLong("fileLength", -1);
                String apiUrl = f.optString("downloadUrl", "");
                String cdnUrl = CurseForgeApi.cdnUrl(fileId, name);
                // 官方 API 给的 downloadUrl 有时指向不存在的边缘节点（实测 edge 404、mediafilez 200），
                // 两个入口都探一遍，谁能拿到正确大小就用谁，另一个留作备用。
                String best = firstReachable(new String[]{cdnUrl, apiUrl}, size);
                if (best == null) continue;
                String alt = best.equals(cdnUrl) ? apiUrl : cdnUrl;
                return new Hit(best, alt == null ? "" : alt, name, len > 0 ? len : size,
                        hit.projectId(), "", "CurseForge");
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 依次 HEAD 各个候选入口，返回第一个大小对得上的；全都拿不到返回 null。 */
    private static String firstReachable(String[] urls, long size) {
        for (String u : urls) {
            if (u == null || u.isBlank()) continue;
            long got = Http.contentLength(u);
            if (got <= 0) continue;
            if (size <= 0 || got == size) return u;
        }
        return null;
    }

    /** 项目文件表里找同名文件：先按版本+加载器筛，筛不到再全量翻（有些 Mod 的加载器标记是乱的）。 */
    private static JSONObject matchInApiFiles(CurseForgeApi api, String projectId, String fileName,
                                              long size, String mcVersion, String loader) {
        try {
            JSONObject o = pick(api.filesOf(projectId, mcVersion, loader, 200), fileName, size);
            if (o != null) return o;
            return pick(api.filesOf(projectId, null, null, 200), fileName, size);
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONObject pick(JSONArray arr, String fileName, long size) {
        if (arr == null) return null;
        JSONObject loose = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String name = o.optString("fileName", "");
            if (!name.equalsIgnoreCase(fileName)) continue;
            long len = o.optLong("fileLength", -1);
            if (size <= 0 || len <= 0 || len == size) return o;
            if (loose == null) loose = o;
        }
        return loose;
    }

    // ------------------------------------------------------------ CurseForge 镜像（无 Key）

    private static Hit byCfwidget(String fileName, long size, List<String> slugs, long deadline) {
        for (String slug : slugs) {
            if (System.currentTimeMillis() > deadline) return null;
            try {
                JSONObject o = new JSONObject(Http.getText(CFWIDGET + "mc-mods/" + slug, JSON_HEADERS));
                JSONArray files = o.optJSONArray("files");
                if (files == null) continue;
                String projectId = String.valueOf(o.optLong("id", 0));
                JSONObject loose = null;
                for (int i = 0; i < files.length(); i++) {
                    JSONObject f = files.optJSONObject(i);
                    if (f == null) continue;
                    String name = f.optString("name", "");
                    if (!name.equalsIgnoreCase(fileName)) continue;
                    long len = f.optLong("filesize", -1);
                    if (size <= 0 || len <= 0 || len == size) return cfwidgetHit(f, name, len, size, projectId);
                    if (loose == null) loose = f;
                }
                if (loose != null) return cfwidgetHit(loose, loose.optString("name", fileName), -1, size, projectId);
            } catch (Exception ignored) {
                // slug 猜错（404）/ 网络抖动：换下一个候选
            }
        }
        return null;
    }

    private static Hit cfwidgetHit(JSONObject f, String name, long len, long size, String projectId) {
        String url = CurseForgeApi.cdnUrl(f.optLong("id", 0), name);
        return new Hit(url, "", name, len > 0 ? len : size, projectId, f.optString("display", ""), "CurseForge");
    }

    // ------------------------------------------------------------ Modrinth 站内搜索

    private static Hit byModrinthSearch(String fileName, long size, String mcVersion, String loader,
                                        long deadline) {
        String core = coreName(fileName);
        if (core.isBlank()) return null;
        ModrinthApi api = new ModrinthApi();
        try {
            List<ModrinthApi.Hit> hits = api.search(core, ModrinthApi.Type.MOD, mcVersion, loader, 10);
            int tried = 0;
            for (ModrinthApi.Hit hit : hits) {
                if (tried++ >= 6 || System.currentTimeMillis() > deadline) break;
                ModrinthApi.File f = matchInVersions(api, hit.projectId(), fileName, size, mcVersion, loader);
                if (f == null) f = matchInVersions(api, hit.projectId(), fileName, size, null, null);
                if (f == null) continue;
                if (f.url() == null || f.url().isBlank()) continue;
                if (size > 0 && f.size() > 0 && f.size() != size) continue;
                return new Hit(f.url(), "", f.filename(), f.size() > 0 ? f.size() : size,
                        hit.projectId(), "", "Modrinth");
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static ModrinthApi.File matchInVersions(ModrinthApi api, String projectId, String fileName,
                                                    long size, String mcVersion, String loader) {
        try {
            for (ModrinthApi.Version v : api.versions(projectId, mcVersion, loader)) {
                for (ModrinthApi.File f : v.files()) {
                    if (!fileName.equalsIgnoreCase(f.filename())) continue;
                    if (size > 0 && f.size() > 0 && f.size() != size) continue;
                    return f;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------ 文件名 → 项目 slug

    /** 加载器 / 通用后缀这类词，出现在名字尾巴上时不是项目名的一部分。 */
    private static final Set<String> NOISE = Set.of("forge", "fabric", "neoforge", "quilt", "fabricmc",
            "mc", "minecraft", "mod", "mods", "client", "common", "universal", "all", "legacy", "release");

    /**
     * 从文件名里拆出可能的项目 slug 候选（CurseForge 的地址就是 slug）。
     *
     * <p>拿不到搜索接口时只能猜：先取「到第一个版本号片段为止」的部分，再去掉尾巴上的加载器词；
     * 猜错只是白跑一次 404，真正认不认还得看文件名与大小对不对得上。</p>
     */
    static List<String> slugCandidates(String fileName) {
        List<String> head = nameTokens(fileName);
        Set<String> out = new LinkedHashSet<>();
        if (!head.isEmpty()) {
            out.add(slugOf(String.join("-", head)));
            List<String> trimmed = new ArrayList<>(head);
            while (!trimmed.isEmpty() && NOISE.contains(trimmed.get(trimmed.size() - 1).toLowerCase(Locale.ROOT))) {
                trimmed.remove(trimmed.size() - 1);
            }
            if (!trimmed.isEmpty()) out.add(slugOf(String.join("-", trimmed)));
            if (trimmed.size() > 1) out.add(slugOf(trimmed.get(0)));
        }
        // 名字本身以数字开头（"3dskinlayers-1.5.0"）：head 会空，整串当候选再试一次
        out.add(slugOf(stripExtension(fileName)));
        List<String> list = new ArrayList<>();
        for (String s : out) {
            if (!s.isBlank() && !list.contains(s)) list.add(s);
        }
        return list.size() > 5 ? list.subList(0, 5) : list;
    }

    /** 搜索用的核心词：去掉版本号与加载器词之后的项目名（带空格的原文，便于站内搜索匹配）。 */
    static String coreName(String fileName) {
        List<String> head = nameTokens(fileName);
        List<String> trimmed = new ArrayList<>(head);
        while (!trimmed.isEmpty() && NOISE.contains(trimmed.get(trimmed.size() - 1).toLowerCase(Locale.ROOT))) {
            trimmed.remove(trimmed.size() - 1);
        }
        String joined = String.join(" ", trimmed.isEmpty() ? head : trimmed).trim();
        return joined.length() > 40 ? joined.substring(0, 40) : joined;
    }

    /** 文件名里「版本号之前」的片段：sodium-fabric-0.6.13+mc1.21.1 → [sodium, fabric]。 */
    private static List<String> nameTokens(String fileName) {
        String base = stripExtension(fileName);
        base = base.replaceAll("^\\s*[\\[【(（][^\\]】)）]{0,24}[\\]】)）]", "");
        base = base.replaceAll("[\\s_-]*[(（]\\d{1,2}[)）]\\s*$", "").trim();
        List<String> head = new ArrayList<>();
        for (String t : base.split("[\\s_+\\-]+")) {
            String tok = t.trim();
            if (tok.isEmpty()) continue;
            if (isVersionToken(tok)) break;
            head.add(tok);
        }
        return head;
    }

    /** 版本号片段：0.6.13 / v1.2 / 1.21.1+mc / mc1.21 / 5 / 1.20x —— 出现在这里说明项目名说完了。 */
    private static boolean isVersionToken(String t) {
        String s = t.toLowerCase(Locale.ROOT);
        return s.matches("^v?\\d+(\\.\\d+)+.*$")
                || s.matches("^\\d+$")
                || s.matches("^mc\\d.*$")
                || s.matches("^\\d+\\.\\d+x.*$");
    }

    private static String stripExtension(String fileName) {
        String base = fileName;
        int dot = base.lastIndexOf('.');
        if (dot > 0 && dot > base.length() - 6) base = base.substring(0, dot);
        return base.trim();
    }

    private static String slugOf(String s) {
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+", "")
                .replaceAll("-+$", "");
    }

    /** 供自检用：把候选按 URL 编码拼出来，避免和线上路径规则走偏。 */
    static String cfwidgetUrl(String slug) {
        return CFWIDGET + "mc-mods/" + URLEncoder.encode(slug, StandardCharsets.UTF_8);
    }
}
