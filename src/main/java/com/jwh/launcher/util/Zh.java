package com.jwh.launcher.util;

import javafx.application.Platform;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 下载中心「简介 / 图注」英译中（标题不走这里，标题走 {@link ModNames#title} 的离线词表组合）。
 *
 * <p>为什么只翻长文本：Modrinth / CurseForge 的简介是整句英文，机器翻译质量稳定；
 * 而项目名多为品牌词，机翻常出「Mellow→醇厚甘和」「MakeUp→补妆」这类离谱结果，
 * 所以标题一律用离线词表 + 逐词组合处理，不联网。
 *
 * <p>工程约束：
 * <ul>
 *   <li>全异步 + 单线程队列 + 限速（默认 260ms 一次），绝不阻塞 UI 线程；</li>
 *   <li>本地磁盘缓存（按文本 sha1），二次进入页面零网络、秒出中文；</li>
 *   <li>每日请求上限 + 连续失败冷却，配额耗尽时静默保持英文，不弹窗不报错；</li>
 *   <li>线程全为守护线程，关窗口不会把 JVM 挂住。</li>
 * </ul>
 */
public final class Zh {

    private static final Path DIR = Path.of(System.getProperty("user.home"), ".jwh-launcher", "zh");
    private static final Path CACHE_FILE = DIR.resolve("cache.tsv");
    private static final Path QUOTA_FILE = DIR.resolve("quota.txt");

    /** 单次请求最短间隔（毫秒）：太快会被公共接口限流。 */
    private static final long GAP_MS = 500;
    /** 每日请求上限（本机累计），超出后本次运行不再联网翻译。 */
    private static final int DAILY_LIMIT = 1500;
    /** 连续失败达到该次数后冷却一段时间，避免断网时反复重试。 */
    private static final int FAIL_COOLDOWN_COUNT = 4;
    private static final long FAIL_COOLDOWN_MS = 10 * 60 * 1000L;

    private static final Pattern TAGS = Pattern.compile("<[^>]{1,80}>");
    private static final Pattern LATIN = Pattern.compile("[A-Za-z]");

    /** key(sha1) → 中文；值为 "#" 表示「翻不了/不值得翻」，避免反复请求。 */
    private static final ConcurrentHashMap<String, String> CACHE = new ConcurrentHashMap<>();
    /** 同一文本的多个等待者（同一简介可能同时出现在卡片和详情页）。 */
    private static final ConcurrentHashMap<String, List<Consumer<String>>> WAITERS = new ConcurrentHashMap<>();
    private static final LinkedBlockingDeque<String> QUEUE = new LinkedBlockingDeque<>();
    private static final Set<String> QUEUED = ConcurrentHashMap.newKeySet();

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static volatile boolean started;
    private static volatile long lastRequestAt;
    private static volatile long cooldownUntil;
    private static volatile int failStreak;
    private static volatile int dayCount;
    private static volatile String dayKey = "";
    private static volatile int unsaved;

    private Zh() {
    }

    /**
     * 请求中文简介：命中缓存立即回调（FX 线程），否则排队翻译并在完成后回调。
     * 回调只会带「确实是中文」的文本；翻不出来就不回调，界面继续显示英文。
     */
    public static void ask(String text, Consumer<String> done) {
        String src = normalize(text);
        if (src == null || done == null) return;
        if (ModNames.containsCjk(src)) return; // 已经是中文
        if (!LATIN.matcher(src).find()) return; // 没有英文词，翻了也没意义
        String key = keyOf(src);
        String hit = CACHE.get(key);
        if (hit != null) {
            if (!"#".equals(hit)) deliver(hit, done);
            return;
        }
        loadIfNeeded();
        hit = CACHE.get(key);
        if (hit != null) {
            if (!"#".equals(hit)) deliver(hit, done);
            return;
        }
        WAITERS.computeIfAbsent(key, k -> new ArrayList<>()).add(done);
        register(key, src);
        if (QUEUED.add(key)) {
            QUEUE.offerLast(key);
        }
        startWorker();
    }

    /** 只查缓存（不触发网络），供渲染时直接用。 */
    public static String cached(String text) {
        String src = normalize(text);
        if (src == null) return null;
        loadIfNeeded();
        String v = CACHE.get(keyOf(src));
        return v == null || "#".equals(v) ? null : v;
    }

    /** 文本清洗：去标签、反转义、压空白；过长截断（简介只展示前几行）。 */
    private static String normalize(String text) {
        if (text == null) return null;
        String s = TAGS.matcher(text).replaceAll(" ");
        s = s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&nbsp;", " ").replace("&hellip;", "…").replace("&#8217;", "'");
        s = s.replace("\r", " ").replace("\n", " ").replaceAll("\\s{2,}", " ").trim();
        if (s.length() > 320) s = s.substring(0, 320);
        return s.isBlank() ? null : s;
    }

    private static String keyOf(String src) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1").digest(src.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 10; i++) sb.append(String.format("%02x", h[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(src.hashCode());
        }
    }

    private static void deliver(String zh, Consumer<String> cb) {
        Platform.runLater(() -> {
            try {
                cb.accept(zh);
            } catch (Exception ignored) {
            }
        });
    }

    // ---------- 磁盘缓存 ----------

    private static synchronized void loadIfNeeded() {
        if (started) return;
        started = true;
        try {
            if (Files.isRegularFile(CACHE_FILE)) {
                for (String line : Files.readAllLines(CACHE_FILE, StandardCharsets.UTF_8)) {
                    int tab = line.indexOf('\t');
                    if (tab <= 0) continue;
                    CACHE.put(line.substring(0, tab), line.substring(tab + 1));
                }
            }
        } catch (Exception ignored) {
        }
        try {
            if (Files.isRegularFile(QUOTA_FILE)) {
                String s = Files.readString(QUOTA_FILE, StandardCharsets.UTF_8).trim();
                int sp = s.indexOf(' ');
                if (sp > 0) {
                    dayKey = s.substring(0, sp);
                    if (dayKey.equals(LocalDate.now().toString())) {
                        dayCount = Integer.parseInt(s.substring(sp + 1).trim());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        if (dayKey.isEmpty()) dayKey = LocalDate.now().toString();
    }

    private static void persist() {
        synchronized (Zh.class) {
            unsaved++;
            if (unsaved < 12) return;
            unsaved = 0;
            try {
                Files.createDirectories(DIR);
                StringBuilder sb = new StringBuilder();
                for (var e : CACHE.entrySet()) {
                    sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
                }
                Path tmp = DIR.resolve("cache.tmp");
                Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
                Files.move(tmp, CACHE_FILE, StandardCopyOption.REPLACE_EXISTING);
                Files.writeString(QUOTA_FILE, dayKey + " " + dayCount, StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
        }
    }

    private static synchronized boolean budgetOk() {
        String today = LocalDate.now().toString();
        if (!today.equals(dayKey)) {
            dayKey = today;
            dayCount = 0;
        }
        return dayCount < DAILY_LIMIT;
    }

    // ---------- 工作线程 ----------

    private static synchronized void startWorker() {
        if (WORKER_STARTED) return;
        WORKER_STARTED = true;
        Thread t = new Thread(Zh::loop, "jwh-zh");
        t.setDaemon(true);
        t.start();
    }

    private static volatile boolean WORKER_STARTED;

    private static void loop() {
        while (true) {
            String key = null;
            try {
                key = QUEUE.poll(30, TimeUnit.SECONDS);
                if (key == null) continue;
                List<Consumer<String>> waiters = WAITERS.remove(key);
                if (waiters == null || waiters.isEmpty()) {
                    QUEUED.remove(key);
                    continue;
                }
                String zh = translateKey(key);
                if (zh != null) {
                    for (Consumer<String> cb : waiters) deliver(zh, cb);
                }
            } catch (InterruptedException ie) {
                return;
            } catch (Exception ignored) {
                // 单条失败不影响后续
            } finally {
                if (key != null) QUEUED.remove(key);
            }
        }
    }

    private static String translateKey(String key) throws Exception {
        String hit = CACHE.get(key);
        if (hit != null) return "#".equals(hit) ? null : hit;
        if (System.currentTimeMillis() < cooldownUntil) return null;
        if (!budgetOk()) return null;
        long since = System.currentTimeMillis() - lastRequestAt;
        if (since < GAP_MS) Thread.sleep(GAP_MS - since);
        lastRequestAt = System.currentTimeMillis();
        String src = SRC.get(key);
        if (src == null) return null; // 进程重启后队列里的旧 key 直接跳过
        dayCount++;
        String zh = fetch(src);
        if (zh == null) {
            failStreak++;
            if (failStreak >= FAIL_COOLDOWN_COUNT) {
                cooldownUntil = System.currentTimeMillis() + FAIL_COOLDOWN_MS;
                failStreak = 0;
            }
            return null;
        }
        failStreak = 0;
        CACHE.put(key, zh);
        persist();
        return "#".equals(zh) ? null : zh;
    }

    /** 原文暂存（队列只放 key，避免长文本常驻两份）。 */
    private static final ConcurrentHashMap<String, String> SRC = new ConcurrentHashMap<>();

    /**
     * 真正发请求：MyMemory 公共接口（en → zh-CN）。返回 null 表示这次没拿到可用结果，
     * 返回 "#" 表示拿到了但判定不可用（长度/语种异常），后续不再重试。
     */
    private static String fetch(String src) {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                String url = "https://api.mymemory.translated.net/get?q="
                        + URLEncoder.encode(src, StandardCharsets.UTF_8) + "&langpair=en%7Czh-CN";
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(12))
                        .header("User-Agent", "JWH-Launcher/1.0")
                        .GET().build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 429) {
                    // 被限流：退避重试。不能当失败，否则一次限流就把整批都判死、界面全留英文
                    Thread.sleep(2000L * (attempt + 1));
                    continue;
                }
                if (resp.statusCode() != 200) return null;
                return parse(resp.body(), src);
            } catch (InterruptedException ie) {
                return null;
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static String parse(String body, String src) {
        {
            int i = body.indexOf("\"translatedText\"");
            if (i < 0) return null;
            int q1 = body.indexOf('"', i + 16);
            if (q1 < 0) return null;
            int q2 = q1 + 1;
            StringBuilder sb = new StringBuilder();
            while (q2 < body.length()) {
                char c = body.charAt(q2);
                if (c == '\\') {
                    char nx = q2 + 1 < body.length() ? body.charAt(q2 + 1) : ' ';
                    if (nx == 'u' && q2 + 5 < body.length()) {
                        try {
                            sb.append((char) Integer.parseInt(body.substring(q2 + 2, q2 + 6), 16));
                        } catch (Exception ignored) {
                            sb.append(nx);
                        }
                        q2 += 6;
                        continue;
                    }
                    sb.append(nx == 'n' ? ' ' : nx);
                    q2 += 2;
                    continue;
                }
                if (c == '"') break;
                sb.append(c);
                q2++;
            }
            String zh = TAGS.matcher(sb.toString()).replaceAll(" ").replaceAll("\\s{2,}", " ").trim();
            if (zh.isBlank() || !ModNames.containsCjk(zh)) return "#";
            // 译文比原文长一倍以上、或整句仍是英文，判为不可用
            if (zh.length() > src.length() * 2 + 24) return "#";
            if (!LATIN.matcher(src).find()) return "#";
            return zh;
        }
    }

    /** 允许外部把待翻译文本登记进 SRC（队列只放 key）。 */
    private static void register(String key, String src) {
        SRC.put(key, src);
    }

    /** 自检/预热：同步等待队列清空（仅测试用，最多等 timeoutMs）。 */
    public static void awaitIdle(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (QUEUE.isEmpty() && WAITERS.isEmpty()) return;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** 已缓存条数（自检用）。 */
    public static int cachedCount() {
        loadIfNeeded();
        return CACHE.size();
    }
}
