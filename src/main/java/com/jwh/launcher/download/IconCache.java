package com.jwh.launcher.download;

import javafx.application.Platform;
import javafx.scene.image.Image;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Modrinth 项目图标本地缓存。
 * 用 JDK HttpClient 下载图标到本地目录（.jwh-launcher/icons），再用 Image(本地文件) 显示，
 * 避免 JavaFX Image 直连 HTTPS 在部分网络环境下加载失败导致列表全是占位图。
 *
 * <p>速度相关的三条设计（v1.1.31 重写，之前「图标一张一张慢慢冒出来」的根因）：
 * <ul>
 *   <li><b>并发</b>：下载线程 10 条 + 6 个 HttpClient 实例按 URL 散列分流。旧实现只有 3 条线程、
 *       1 个客户端，Mod 页一次 60 张图标排队下载，单张 ~0.6s，整页要等十几秒；
 *       同一张图标在列表和实例管理页共用时还会各自排队。</li>
 *   <li><b>去重 + 回放</b>：同一 URL+尺寸正在下载时，后到的回调挂到等待队列里，下载完一起回放；
 *       旧实现直接 return，后注册的那张卡片永远停在草方块占位图。</li>
 *   <li><b>内存缓存</b>：解码后的 Image 按 URL+尺寸缓存在内存（小图），来回切页不重复读盘解码，
 *       避免每切一次标签就在 FX 线程上重解 60 张 PNG。</li>
 * </ul>
 *
 * <p>尺寸口径：小图（≤128px，列表 36 / 头像 96）统一落一个文件、存成最长边 160px 的 PNG，
 * 同一张图标不再按尺寸各下一份；大图（详情页 260/1920）仍按尺寸分文件，保持清晰度。
 *
 * <p>Modrinth 部分项目图标以 WebP 内容返回（URL 后缀虽为 .webp），JavaFX 21 无法解码 WebP
 * （实测 Image.isError()=true "No loader for image data"），这里下载后检测 WebP 头并转 PNG。
 */
public final class IconCache {

    private static final Path DIR = Path.of(System.getProperty("user.home"), ".jwh-launcher", "icons");
    private static final int MAX_RETRY = 3;
    /** 下载线程数：60 张图标 × ~0.5s，10 路并行可在 3s 内铺满整页。 */
    private static final int THREADS = 10;
    /** 小图统一落盘尺寸（最长边）：160 足够 96px 头像在 125% 缩放下依旧清晰，又让解码足够快。 */
    private static final int SMALL_STORE = 160;
    /** 不超过这个显示尺寸的请求共用一个小图文件。 */
    private static final int SMALL_MAX = 128;

    /**
     * 多客户端分流。JDK HttpClient 对同一主机的连接池很小，单实例下 10 条线程实际只有 2 条在跑，
     * 这和 Http 里大文件下载踩的是同一个坑：按 URL 散列到多个实例，才能真正并发。
     */
    private static final int CLIENTS = 6;
    private static final HttpClient[] HTTP = new HttpClient[CLIENTS];

    static {
        for (int i = 0; i < CLIENTS; i++) {
            HTTP[i] = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(8))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
        }
    }

    /**
     * 图标下载线程池。必须用守护线程：默认线程工厂产出的非守护线程一旦建起来就常驻
     * （fixed 池不会回收核心线程），关窗口时 Platform.exit() 只结束 JavaFX 线程，
     * 这几个线程会把 JVM 挂住 → 玩家看到「窗口关了但 JWH-Launcher.exe 还在」。
     */
    private static final ExecutorService DOWNLOAD = Executors.newFixedThreadPool(THREADS, r -> {
        Thread t = new Thread(r, "jwh-icon");
        t.setDaemon(true);
        return t;
    });

    /** 内存缓存（key = url|size），只放小图；LRU 上限 300 条。 */
    private static final Map<String, Image> MEM = Collections.synchronizedMap(
            new LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Image> e) {
                    return size() > 300;
                }
            });

    /** 正在下载的 key，防止并发重复下载。 */
    private static final Map<String, Boolean> INFLIGHT = new ConcurrentHashMap<>();
    /** 同一 key 的等待回调：下载完成后一起回放，避免「第二张卡片永远占位」。 */
    private static final Map<String, List<Consumer<Image>>> WAITERS = new ConcurrentHashMap<>();
    /** 下载失败计数，超过 MAX_RETRY 后本会话不再尝试（点刷新可重置）。 */
    private static final Map<String, Integer> FAILED = new ConcurrentHashMap<>();

    private IconCache() {
    }

    /** 刷新/重试时调用：清除失败计数，让所有图标重新尝试下载。 */
    public static void resetFailures() {
        FAILED.clear();
    }

    /**
     * 启动时预热：提前把到 CDN 的 TLS 连接握好。
     * 首次请求要花 ~0.9s 在 DNS + 握手上，玩家打开下载页的第一批图标正好被这段开销拖慢；
     * 提前发一个 HEAD 把这笔钱付在启动阶段（后台线程，不阻塞界面）。
     */
    public static void warmup() {
        DOWNLOAD.execute(() -> {
            for (String base : new String[]{"https://cdn.modrinth.com/", "https://cdn.modrinth.com/data/AANobbMI/icon.png"}) {
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(base))
                            .timeout(Duration.ofSeconds(10))
                            .header("User-Agent", "JWH-Launcher/1.6")
                            .method("HEAD", HttpRequest.BodyPublishers.noBody())
                            .build();
                    clientFor(base).send(req, HttpResponse.BodyHandlers.discarding());
                } catch (Exception ignored) {
                    // 预热失败不影响正常加载
                }
            }
        });
    }

    /** 缓存命中直接返回 Image；未命中返回 null（若缓存文件损坏/不可解码则删除后返回 null）。 */
    public static Image cached(String url) {
        return cached(url, 36);
    }

    /** 按指定显示尺寸取缓存（小图共用一份文件，大图按尺寸各存一份）。 */
    public static Image cached(String url, int size) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String k = key(url, size);
        Image hit = MEM.get(k);
        if (hit != null) {
            return hit;
        }
        Path f = fileFor(url, size);
        if (Files.exists(f)) {
            Image img = loadQuiet(f, size);
            if (img != null) {
                remember(k, size, img);
                return img;
            }
            // loadQuiet 已删除损坏文件，返回 null 让调用方重新下载
        }
        return null;
    }

    /** 异步确保图标可用；下载完成后在 FX 线程回调 Image（失败则不回调，保持占位图）。 */
    public static void ensure(String url, Consumer<Image> done) {
        ensure(url, 36, done);
    }

    /** 异步确保图标可用（指定显示尺寸，默认 36）。同一 URL+尺寸的多个回调都会收到结果。 */
    public static void ensure(String url, int size, Consumer<Image> done) {
        if (done == null) {
            return;
        }
        Image hit = cached(url, size);
        if (hit != null) {
            dispatch(done, hit);
            return;
        }
        if (url == null || url.isBlank()) {
            return;
        }
        Integer fails = FAILED.get(url);
        if (fails != null && fails >= MAX_RETRY) {
            return; // 重试次数用尽，等待下次刷新
        }
        String k = key(url, size);
        List<Consumer<Image>> list = new ArrayList<>(2);
        list.add(done);
        List<Consumer<Image>> already = WAITERS.putIfAbsent(k, list);
        if (already != null) {
            // 已经在下载：挂上去等结果，别直接丢弃（旧实现会让这张卡片一直停在占位图）
            synchronized (already) {
                already.add(done);
            }
            return;
        }
        INFLIGHT.put(k, Boolean.TRUE);
        DOWNLOAD.execute(() -> fetch(url, size, k));
    }

    /** 后台下载 + 落盘 + 解码，完成后统一回放等待者。 */
    private static void fetch(String url, int size, String k) {
        Image img = null;
        try {
            byte[] body = downloadBytes(url);
            if (body == null) {
                FAILED.merge(url, 1, Integer::sum);
                return;
            }
            Path f = fileFor(url, size);
            Files.createDirectories(DIR);
            Path tmp = DIR.resolve("tmp_" + Thread.currentThread().getId() + "_" + System.nanoTime() + ".dat");
            Files.write(tmp, body);
            try {
                if (!store(tmp, f, size)) {
                    FAILED.merge(url, 1, Integer::sum);
                    return;
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            Image decoded = new Image(f.toUri().toString(), size, size, true, true);
            if (decoded.isError() || decoded.getWidth() <= 0) {
                // 解不出来的文件留着只会让下次继续失败
                Files.deleteIfExists(f);
                FAILED.merge(url, 1, Integer::sum);
                return;
            }
            remember(k, size, decoded);
            img = decoded;
        } catch (Exception e) {
            FAILED.merge(url, 1, Integer::sum);
        } finally {
            List<Consumer<Image>> list = WAITERS.remove(k);
            INFLIGHT.remove(k);
            if (img != null && list != null && !list.isEmpty()) {
                Image ready = img;
                Platform.runLater(() -> {
                    for (Consumer<Image> c : list) {
                        try {
                            c.accept(ready);
                        } catch (Exception ignored) {
                            // 单张卡片被销毁不代表整批失败
                        }
                    }
                });
            }
        }
    }

    /** GET 图片字节：4xx 直接放弃，网络异常换客户端再试一次。 */
    private static byte[] downloadBytes(String url) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(20))
                        .header("User-Agent", "JWH-Launcher/1.6")
                        .GET().build();
                HttpResponse<byte[]> resp = clientFor(url).send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() == 200 && resp.body() != null && resp.body().length > 0) {
                    return resp.body();
                }
                if (resp.statusCode() >= 400 && resp.statusCode() < 500) {
                    return null; // 404/403：这个 URL 没有图，重试无意义
                }
            } catch (Exception ignored) {
                // 连接/读取异常：换一个客户端实例再试
            }
        }
        return null;
    }

    /**
     * 把下载到的原始字节规范化落盘。
     * 小图统一缩到 {@link #SMALL_STORE} 并转 PNG（WebP 也在这里解决），大图保留原始字节。
     *
     * @return 是否写成功
     */
    private static boolean store(Path tmp, Path dst, int size) {
        boolean webp;
        try {
            webp = isWebp(tmp);
        } catch (Exception e) {
            return false;
        }
        if (size > SMALL_MAX) {
            if (webp) {
                return transcodeWebp(tmp, dst);
            }
            try {
                Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
                return true;
            } catch (Exception e) {
                return false;
            }
        }
        // 小图：读出来（顺带解决 WebP），按最长边 160 缩放后存 PNG
        java.awt.image.BufferedImage src = null;
        try {
            src = javax.imageio.ImageIO.read(tmp.toFile());
        } catch (Exception ignored) {
            src = null;
        }
        if (src == null) {
            // 解不了（少见格式）就原样落盘交给 JavaFX 自己判断
            try {
                Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
                return Files.size(dst) > 0;
            } catch (Exception e) {
                return false;
            }
        }
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            java.awt.image.BufferedImage out = src;
            if (Math.max(w, h) > SMALL_STORE) {
                double s = SMALL_STORE / (double) Math.max(w, h);
                int nw = Math.max(1, (int) Math.round(w * s));
                int nh = Math.max(1, (int) Math.round(h * s));
                int type = src.getColorModel().hasAlpha()
                        ? java.awt.image.BufferedImage.TYPE_INT_ARGB
                        : java.awt.image.BufferedImage.TYPE_INT_RGB;
                out = new java.awt.image.BufferedImage(nw, nh, type);
                java.awt.Graphics2D g = out.createGraphics();
                g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                        java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING,
                        java.awt.RenderingHints.VALUE_RENDER_QUALITY);
                g.drawImage(src, 0, 0, nw, nh, null);
                g.dispose();
            }
            return javax.imageio.ImageIO.write(out, "png", dst.toFile());
        } catch (Exception e) {
            return false;
        }
    }

    /** WebP → PNG（JavaFX 21 不支持 WebP 解码）。 */
    private static boolean transcodeWebp(Path src, Path dst) {
        try {
            java.awt.image.BufferedImage bi = javax.imageio.ImageIO.read(src.toFile());
            if (bi == null) {
                return false;
            }
            return javax.imageio.ImageIO.write(bi, "png", dst.toFile());
        } catch (Exception e) {
            return false;
        }
    }

    private static void remember(String k, int size, Image img) {
        if (size <= 512) {
            MEM.put(k, img);
        }
    }

    private static String key(String url, int size) {
        return url + "|" + size;
    }

    private static HttpClient clientFor(String url) {
        return HTTP[Math.floorMod(url.hashCode(), CLIENTS)];
    }

    private static void dispatch(Consumer<Image> done, Image img) {
        if (Platform.isFxApplicationThread()) {
            done.accept(img);
        } else {
            Platform.runLater(() -> done.accept(img));
        }
    }

    /** 加载缓存文件；JavaFX 无法解码（如残留 WebP 文件）时删除并返回 null。 */
    private static Image loadQuiet(Path f, int size) {
        try {
            Image img = new Image(f.toUri().toString(), size, size, true, true);
            if (img.isError() || img.getWidth() <= 0) {
                Files.deleteIfExists(f);
                return null;
            }
            return img;
        } catch (Exception e) {
            try {
                Files.deleteIfExists(f);
            } catch (Exception ignored) {
            }
            return null;
        }
    }

    /** 检测文件是否为 WebP（RIFF....WEBP 头）。 */
    private static boolean isWebp(Path p) throws java.io.IOException {
        try (var in = Files.newInputStream(p)) {
            byte[] h = in.readNBytes(12);
            return h.length >= 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
                    && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P';
        }
    }

    private static Path fileFor(String url, int size) {
        try {
            byte[] h = MessageDigest.getInstance("MD5").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) {
                sb.append(String.format("%02x", b));
            }
            // 小图共用一个文件（沿用历史无后缀名，已有缓存不用重下）；大图按尺寸分文件
            return DIR.resolve(sb + (size <= SMALL_MAX ? "" : "_" + size) + ".png");
        } catch (Exception e) {
            return DIR.resolve(Integer.toHexString(url.hashCode())
                    + (size <= SMALL_MAX ? "" : "_" + size) + ".png");
        }
    }
}
