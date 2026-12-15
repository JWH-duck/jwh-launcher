package com.jwh.launcher.download;

import org.json.JSONObject;

import com.jwh.launcher.util.Http;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 下载源排序：不再由调用点写死"镜像优先"或"官方优先"，而是按每个源的真实表现排序。
 *
 * <p>基线给官方源更高权重（实测本机官方 libraries.minecraft.net 1.2 秒，
 * BMCLAPI 对同一文件 39 秒且 302 不吐字节）。但某官方源连续失败时会被镜像反超，
 * 所以镜像仍能在官方不可达的环境里胜出——不需要玩家手动切换。
 */
public final class SourceRouter {

    private static final String OFFICIAL_HOSTS =
            "piston-meta.mojang.com launchermeta.mojang.com launcher.mojang.com piston-data.mojang.com "
                    + "resources.download.minecraft.net libraries.minecraft.net maven.minecraftforge.net "
                    + "maven.neoforged.net maven.fabricmc.net meta.fabricmc.net cdn.modrinth.com "
                    + "api.modrinth.com edge.forgecdn.net mediafilez.forgecdn.net github.com "
                    + "objects.githubusercontent.com minecraftforge.net neoforged.net fabricmc.net";
    private static final String MIRROR_MARK = "bangbang93";

    /** 国内基本连不上的官方域：这些域不能按"官方"基线排到镜像前面。
     *  实测 maven.neoforged.net 连续 60 秒超时、forgecdn 同类；把它们排在 BMCLAPI 之前，
     *  等于每次都先白等两轮读超时再换镜像。 */
    private static final String CN_HOSTILE_OFFICIAL =
            "maven.neoforged.net maven.minecraftforge.net maven.fabricmc.net "
                    + "edge.forgecdn.net mediafilez.forgecdn.net "
                    + "cdn.modrinth.com api.modrinth.com github.com objects.githubusercontent.com";

    private record Stat(int success, int failStreak, long avgMs, long lastFailMs) {
    }

    private static final Map<String, Stat> STATS = new LinkedHashMap<>();
    private static volatile boolean loaded;
    private static volatile long lastFlush;
    private static volatile boolean dirty;

    private SourceRouter() {
    }

    /** 按历史表现给候选 URL 排序；同分保持调用方给的顺序。 */
    public static List<String> order(String... urls) {
        List<String> cands = new ArrayList<>();
        for (String u : urls) {
            if (u == null || u.isBlank()) continue;
            if (!cands.contains(u)) cands.add(u);
        }
        ensureLoaded();
        if (cands.size() <= 1) return cands;
        Map<String, Integer> score = new LinkedHashMap<>();
        for (String u : cands) {
            score.put(u, score(u));
        }
        List<String> out = new ArrayList<>(cands);
        // 自有中继整层固定在前（这是我们能修的），其余候选一律按「源头 + 本机历史表现」打分排序。
        // 旧实现先按 tier 比（官方=2 < 其他镜像=3），导致官方域永远排在 BMCLAPI 前面，
        // failStreak 再高也翻不过来——国内 maven.neoforged.net 直接超时的场景下，
        // 每个加载器 jar 都要先白等 1~2 轮 60 秒读超时。
        out.sort((a, b) -> {
            int ta = relayTier(a);
            int tb = relayTier(b);
            if (ta != tb) return Integer.compare(ta, tb);
            return Integer.compare(score.get(b), score.get(a));
        });
        return out;
    }

    /** 0 自有直连中继、1 自有 CF 中继、9 其它（非自有源不参与"层级"比较）。 */
    private static int relayTier(String url) {
        int t = tier(url);
        return t <= 1 ? t : 9;
    }

    private record Live(double bps, long at) {
    }

    private static final Map<String, Live> LIVE = new ConcurrentHashMap<>();
    private static final long LIVE_TTL_MS = 30_000L;

    /**
     * 大文件下载前实测候选源速度并重排。历史记录只能说明「以前是否成功」，
     * 不能说明「现在这条线路有多快」；一个 195MB 的包如果先交给 50KB/s 的源，
     * 前 20 秒的慢速门限还没触发，玩家看到的就已经是进度几乎不动。
     *
     * <p>每个 host 30 秒内只测一次，避免每个文件都重复发探测请求。测速失败
     * （不支持 Range / 403）的源保持原顺序排在已知慢源后面，不会被误杀。
     */
    public static List<String> preferFastest(List<String> urls, int sampleBytes, int timeoutMs) {
        if (urls == null || urls.size() < 2) return urls;
        Map<String, Double> speeds = new LinkedHashMap<>();
        Map<String, String> probeUrl = new LinkedHashMap<>();
        for (String u : urls) {
            String host = hostOf(u);
            Live live = LIVE.get(host);
            if (live != null && System.currentTimeMillis() - live.at() < LIVE_TTL_MS) {
                speeds.put(host, live.bps());
            } else if (!probeUrl.containsKey(host)) {
                probeUrl.put(host, u);
            }
        }
        if (!probeUrl.isEmpty()) {
            int n = Math.min(4, probeUrl.size());
            ExecutorService pool = Executors.newFixedThreadPool(n, r -> {
                Thread t = new Thread(r, "jwh-source-probe");
                t.setDaemon(true);
                return t;
            });
            try {
                Map<String, Future<Double>> futures = new LinkedHashMap<>();
                for (Map.Entry<String, String> e : probeUrl.entrySet()) {
                    futures.put(e.getKey(), pool.submit(
                            () -> Http.probeSpeedBps(e.getValue(), sampleBytes, timeoutMs)));
                }
                for (Map.Entry<String, Future<Double>> e : futures.entrySet()) {
                    try {
                        double bps = e.getValue().get();
                        speeds.put(e.getKey(), bps);
                        LIVE.put(e.getKey(), new Live(bps, System.currentTimeMillis()));
                    } catch (Exception ignore) {
                        speeds.put(e.getKey(), -1.0);
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }
        List<String> out = new ArrayList<>(urls);
        out.sort((a, b) -> {
            double sa = speeds.getOrDefault(hostOf(a), -1.0);
            double sb = speeds.getOrDefault(hostOf(b), -1.0);
            // 有实测数据的源优先；同为未知时保持 SourceRouter.order 的层级/历史顺序
            if (sa <= 0 && sb <= 0) return 0;
            if (sa <= 0) return 1;
            if (sb <= 0) return -1;
            return Double.compare(sb, sa);
        });
        return out;
    }

    /** 源层级：0 自有直连中继、1 自有 CF 中继、2 官方源、3 其他镜像/第三方。 */
    private static int tier(String url) {
        String host = hostOf(url);
        if ("dl.jwhl.top".equals(host)) return 0;
        if ("jwhl.top".equals(host) || host.endsWith(".jwhl.top")) return 1;
        if (isOfficial(host)) return 2;
        return 3;
    }

    private static int score(String url) {
        String host = hostOf(url);
        Stat s = STATS.get(host);
        int base;
        if (isCnHostileOfficial(host)) base = 25;
        else if (isOfficial(host)) base = 60;
        else if (host.contains(MIRROR_MARK)) base = 58;
        else if (host.contains("aliyun") || host.contains("huaweicloud")) base = 65;
        else base = 45;
        // aliyun / huaweicloud 的 Maven 镜像稳定且极快，给更高基线让它先试
        if (s == null) return base;
        int v = base + Math.min(9, s.success() * 3) - s.failStreak() * 25;
        if (s.avgMs() > 3000) v -= 10;
        else if (s.avgMs() > 0 && s.avgMs() < 900) v += 6;
        return v;
    }

    private static boolean isCnHostileOfficial(String host) {
        for (String h : CN_HOSTILE_OFFICIAL.split(" ")) {
            if (host.equals(h) || host.endsWith("." + h)) return true;
        }
        return false;
    }

    /** 记录一次成功：更新平均耗时、清零连续失败。 */
    public static void success(String url, long ms) {
        ensureLoaded();
        String host = hostOf(url);
        Stat old = STATS.getOrDefault(host, new Stat(0, 0, 0, 0));
        long avg = old.avgMs() <= 0 ? ms : (old.avgMs() * 3 + ms) / 4;
        STATS.put(host, new Stat(Math.min(50, old.success() + 1), 0, avg, old.lastFailMs()));
        dirty = true;
        flushIfDue();
    }

    /** 记录一次失败（含"下载完成但校验不通过"——这类源必须被降权，否则下次还从它拿坏包）。 */
    public static void fail(String url, long ms, String reason) {
        ensureLoaded();
        String host = hostOf(url);
        Stat old = STATS.getOrDefault(host, new Stat(0, 0, 0, 0));
        long avg = old.avgMs() <= 0 ? ms : (old.avgMs() * 3 + ms) / 4;
        STATS.put(host, new Stat(old.success(), Math.min(9, old.failStreak() + 1), avg, System.currentTimeMillis()));
        dirty = true;
        flushIfDue();
    }

    /** 记录一次「这个源没有这个文件」（404/403/410）：不降权、不记失败。
     *  Maven 仓库按坐标分库存：aliyun 上没有 neoforged 的包是正常现象，不是源坏了。
     *  旧实现把它记成失败，结果是「一批 NeoForge 库下完，aliyun 在 asm/guava 这类
     *  它其实很快的包上也被人为压到后面」。 */
    public static void missing(String url, long ms) {
        ensureLoaded();
        String host = hostOf(url);
        Stat old = STATS.getOrDefault(host, new Stat(0, 0, 0, 0));
        long avg = old.avgMs() <= 0 ? ms : (old.avgMs() * 3 + ms) / 4;
        STATS.put(host, new Stat(old.success(), old.failStreak(), avg, old.lastFailMs()));
        dirty = true;
        flushIfDue();
    }

    /** 供界面/日志展示的当前源表现快照。 */
    public static String describe() {
        ensureLoaded();
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Stat> e : STATS.entrySet()) {
            sb.append(e.getKey()).append(": ok=").append(e.getValue().success())
                    .append(" streak=").append(e.getValue().failStreak())
                    .append(" avg=").append(e.getValue().avgMs()).append("ms\n");
        }
        return sb.toString();
    }

    public static String hostOf(String url) {
        if (url == null) return "";
        int i = url.indexOf("://");
        String rest = i >= 0 ? url.substring(i + 3) : url;
        int slash = rest.indexOf('/');
        String host = slash >= 0 ? rest.substring(0, slash) : rest;
        int colon = host.indexOf(':');
        return colon >= 0 ? host.substring(0, colon) : host;
    }

    private static boolean isOfficial(String host) {
        if (host.contains(MIRROR_MARK)) return false;
        for (String h : OFFICIAL_HOSTS.split(" ")) {
            if (host.equals(h) || host.endsWith("." + h)) return true;
        }
        // 未登记的第三方 CDN（BBSMC / 皮肤站等）按中性处理：既不算官方也不算镜像
        return false;
    }

    // ---------- 持久化：跨会话记住哪些源在本机可用 ----------

    private static Path statsPath() {
        try {
            Path cfg = com.jwh.launcher.config.ConfigManager.configPath();
            if (cfg != null && cfg.getParent() != null) return cfg.getParent().resolve("download-sources.json");
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        Path p = statsPath();
        if (p == null || !Files.isRegularFile(p)) return;
        try {
            JSONObject o = new JSONObject(Files.readString(p, StandardCharsets.UTF_8));
            JSONObject hosts = o.optJSONObject("hosts");
            if (hosts == null) return;
            for (String k : hosts.keySet()) {
                JSONObject v = hosts.optJSONObject(k);
                if (v == null) continue;
                STATS.put(k, new Stat(v.optInt("s", 0), v.optInt("f", 0), v.optLong("ms", 0), v.optLong("ls", 0)));
            }
        } catch (Exception ignored) {
            // 统计文件损坏不影响下载，按空表继续
        }
    }

    /** 最多每 2 秒落盘一次，避免并发下载时反复写小文件。 */
    public static synchronized void flushIfDue() {
        if (!dirty) return;
        long now = System.currentTimeMillis();
        if (now - lastFlush < 2000) return;
        lastFlush = now;
        dirty = false;
        Path p = statsPath();
        if (p == null) return;
        try {
            JSONObject hosts = new JSONObject();
            for (Map.Entry<String, Stat> e : STATS.entrySet()) {
                JSONObject v = new JSONObject();
                v.put("s", e.getValue().success());
                v.put("f", e.getValue().failStreak());
                v.put("ms", e.getValue().avgMs());
                v.put("ls", e.getValue().lastFailMs());
                hosts.put(e.getKey(), v);
            }
            JSONObject root = new JSONObject();
            root.put("hosts", hosts);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, root.toString(2), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

}
