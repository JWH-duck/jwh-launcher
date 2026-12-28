package com.jwh.launcher.download;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Modrinth 文件下载中继。
 *
 * <p>国内直连 cdn.modrinth.com 实测只有 15KB/s 左右，30MB 的整合包能拖半小时以上，
 * 弱网玩家基本必失败（这就是「安装失败 / 整合包文件下载失败」的来源）。本机自建的香港
 * 节点到 Modrinth CDN 有 0.7-1.7MB/s，因此把 Modrinth 文件改走自有中继：
 * {@code https://cdn.modrinth.com/<path>} → {@code https://<中继>/dl-pack/<path>}，
 * 中继回源后本地缓存，后续玩家直接命中。</p>
 *
 * <p>两级中继：{@code dl.jwhl.top} 为直连源站的加速域名（最快，未配置时自动跳过）；
 * {@code jwhl.top} 走 Cloudflare（兜底）。两者都失败仍回官方 CDN，保证不会比原来更差。</p>
 */
public final class ModrinthRelay {

    /** Modrinth 官方 CDN 前缀；只有这个前缀的链接才走中继。 */
    private static final String CDN = "https://cdn.modrinth.com/";
    /** 灰云直连源站的加速域名：不经 Cloudflare，大陆可直达，实测 1.1MB/s 量级。
     *  <p>这是中继的首选：{@code jwhl.top} 走 Cloudflare，部分省份（如福建）整段不通，
     *  用它当唯一中继等于没有中继。</p> */
    private static final String HK = "https://hk.jwhl.top/dl-pack/";
    /** 旧的直连加速域名（DNS 未配置时探测失败，自动不参与）。 */
    private static final String DIRECT = "https://dl.jwhl.top/dl-pack/";
    /** Cloudflare 前面的同一个中继，作兜底。 */
    private static final String CF = "https://jwhl.top/dl-pack/";

    private static final long PROBE_TTL_MS = 10 * 60 * 1000L;

    private static volatile boolean probed;
    private static volatile boolean directOk;
    private static volatile long probedAt;
    private static final AtomicBoolean PROBING = new AtomicBoolean();

    private ModrinthRelay() {
    }

    public static boolean isModrinthCdn(String url) {
        return url != null && url.startsWith(CDN);
    }

    /** 官方链接去掉 {@code https://cdn.modrinth.com/} 后的路径；非 Modrinth 返回 null。 */
    private static String relayPath(String url) {
        return isModrinthCdn(url) ? url.substring(CDN.length()) : null;
    }

    /**
     * 直连中继当前是否可用。首次调用不阻塞下载（后台探测，返回 false 先用 CF 中继），
     * 探测结果缓存 10 分钟：未配置 DNS 时不会每个文件都白撞一次解析。
     */
    public static boolean directReachable() {
        long now = System.currentTimeMillis();
        if (!probed) {
            probeAsync();
            return false;
        }
        if (now - probedAt > PROBE_TTL_MS) probeAsync();
        return directOk;
    }

    private static void probeAsync() {
        if (!PROBING.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            boolean ok;
            try {
                ok = InetAddress.getByName("dl.jwhl.top") != null;
            } catch (Exception e) {
                ok = false;
            }
            directOk = ok;
            probedAt = System.currentTimeMillis();
            probed = true;
            PROBING.set(false);
        }, "modrinth-relay-probe");
        t.setDaemon(true);
        t.start();
    }

    /** 灰云直连中继的连通性缓存：连不上时不能排在第一位，否则每个文件都要先白等一轮超时。 */
    private static volatile int hkState = -1;
    private static volatile long hkAt;

    public static boolean hkReachable() {
        long now = System.currentTimeMillis();
        int s = hkState;
        if (s >= 0 && now - hkAt < PROBE_TTL_MS) return s == 1;
        synchronized (ModrinthRelay.class) {
            s = hkState;
            now = System.currentTimeMillis();
            if (s >= 0 && now - hkAt < PROBE_TTL_MS) return s == 1;
            boolean ok = com.jwh.launcher.util.Http.alive(HK + "/", 4);
            hkState = ok ? 1 : 0;
            hkAt = now;
        }
        return hkState == 1;
    }

    /**
     * 把单个候选 URL 展开为「灰云直连中继 → 旧直连中继 → Cloudflare 中继 → 官方」。
     * 非 Modrinth 链接原样返回，调用方无感。
     */
    public static List<String> expand(String url) {
        List<String> out = new ArrayList<>(4);
        String path = relayPath(url);
        if (path == null) {
            out.add(url);
            return out;
        }
        // 灰云直连排第一：不走 Cloudflare，福建这类 CF 不可达的地区才有可用中继。
        // 但它本身也可能挂（实测有整段超时的时段），所以先探一次连通性，连不上就不白等。
        if (hkReachable()) out.add(HK + path);
        if (directReachable()) out.add(DIRECT + path);
        out.add(CF + path);
        out.add(url);
        return out;
    }
}
