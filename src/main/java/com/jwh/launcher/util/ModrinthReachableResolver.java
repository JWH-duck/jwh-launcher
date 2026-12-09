package com.jwh.launcher.util;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 按「实际可达性」为关键域名择优 DNS 解析顺序的 SPI Provider。
 *
 * <p>背景一（Modrinth）：JDK HttpClient 不会像 curl 那样做 Happy Eyeballs 多地址回退——它只取
 * 解析结果的第一个地址建立连接，首个地址不可达就一直等到 connectTimeout。而 Cloudflare 双栈在
 * 不同网络/时段下可达性会反转：2026-11-03 实测 api.modrinth.com 仅 IPv4 可达；2026-11-24 实测
 * 反转为 IPv4 全超时、IPv6 秒通。静态把某一族排前，网络一反转搜索就再次全部 connect 超时。</p>
 *
 * <p>背景二（自有域名）：jwhl.top / room.jwhl.top 都挂在 Cloudflare 上，而 Cloudflare 免费版在
 * 中国大陆没有就近节点，实测 IPv4/IPv6 都被分配到 SEA（西雅图），部分省份（如福建）整段不可达，
 * 表现就是官网打不开、发号服务连不上。{@code room.jwhl.top} 的源站同时开放直连且证书按该域名签发，
 * 所以边缘全部连不上时可以直接回源，绕开 Cloudflare。</p>
 *
 * <p>本 Provider 对上述域名并行探测各地址 TCP 443 连通性，先连通的排到最前；探测结果按主机缓存
 * 5 分钟。其余域名不做任何干预，保持 JVM 默认解析。</p>
 */
public class ModrinthReachableResolver extends InetAddressResolverProvider {

    /** 单次 TCP 探测超时（毫秒）。 */
    private static final int PROBE_TIMEOUT_MS = 2500;
    /** 探测结果缓存时长（毫秒）：避免每次建连都探测，同时网络反转后能在缓存过期后自动跟上。 */
    private static final long CACHE_MILLIS = 5 * 60_000L;

    /** 自有服务域名：同样做可达性择优。 */
    private static final List<String> SELF_HOSTS = List.of(
            "jwhl.top", "www.jwhl.top", "room.jwhl.top");

    /** 允许在边缘全部不可达时直接回源的主机：源站对该域名开放直连，证书也按该域名签发。 */
    private static final String ORIGIN_FALLBACK_HOST = "room.jwhl.top";
    /** 香港源站地址；仅在 Cloudflare 全部连不上时使用，SNI 与证书校验仍按域名进行。 */
    private static final String ORIGIN_ADDRESS = "149.88.94.27";

    private static final ExecutorService PROBE_POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "jwh-dns-probe");
        t.setDaemon(true);
        return t;
    });

    private static final Map<String, CacheEntry> CACHE = new ConcurrentHashMap<>();

    /** 源站地址解析结果缓存（IP 字面量，不触发网络）。 */
    private static volatile InetAddress originAddress;

    private static final class CacheEntry {
        final List<InetAddress> ordered;
        final long expiresAt;

        CacheEntry(List<InetAddress> ordered, long expiresAt) {
            this.ordered = ordered;
            this.expiresAt = expiresAt;
        }
    }

    /** 探测结果：排好序的地址 + 是否存在任一可达地址。 */
    private static final class ProbeOutcome {
        final List<InetAddress> ordered;
        final boolean anyReachable;

        ProbeOutcome(List<InetAddress> ordered, boolean anyReachable) {
            this.ordered = ordered;
            this.anyReachable = anyReachable;
        }
    }

    /** 命中该列表的域名：做可达性探测择优。 */
    static boolean isProbedHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase();
        if (h.equals("api.modrinth.com") || h.endsWith(".api.modrinth.com")
                || h.equals("cdn.modrinth.com") || h.endsWith(".cdn.modrinth.com")) {
            return true;
        }
        return SELF_HOSTS.contains(h);
    }

    @Override
    public InetAddressResolver get(Configuration configuration) {
        InetAddressResolver delegate = configuration.builtinResolver();
        return new InetAddressResolver() {
            @Override
            public Stream<InetAddress> lookupByName(String host, LookupPolicy lookupPolicy)
                    throws UnknownHostException {
                List<InetAddress> base = delegate.lookupByName(host, lookupPolicy).toList();
                if (!isProbedHost(host) || base.isEmpty()) {
                    return base.stream();
                }
                long now = System.currentTimeMillis();
                CacheEntry cached = CACHE.get(host);
                if (cached != null && cached.expiresAt > now) {
                    return cached.ordered.stream();
                }
                List<InetAddress> resolved = resolveOrder(host, base);
                CACHE.put(host, new CacheEntry(resolved, now + CACHE_MILLIS));
                return resolved.stream();
            }

            @Override
            public String lookupByAddress(byte[] addr) throws UnknownHostException {
                return delegate.lookupByAddress(addr);
            }
        };
    }

    /** 探测择优；对开放回源的主机，若边缘全部不可达则把源站地址排到最前。 */
    private static List<InetAddress> resolveOrder(String host, List<InetAddress> base) {
        ProbeOutcome outcome = probeOrder(base);
        List<InetAddress> ordered = new ArrayList<>(outcome.ordered);
        if (!outcome.anyReachable && ORIGIN_FALLBACK_HOST.equalsIgnoreCase(host)) {
            InetAddress origin = originAddress();
            if (origin != null && !ordered.contains(origin)) {
                ordered.add(0, origin);
            }
        }
        return ordered;
    }

    /** 香港源站地址；解析失败返回 null，不影响原有候选。 */
    private static InetAddress originAddress() {
        InetAddress cached = originAddress;
        if (cached != null) return cached;
        try {
            InetAddress parsed = InetAddress.getByName(ORIGIN_ADDRESS);
            originAddress = parsed;
            return parsed;
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** 并行探测各地址 443 连通性；连通的排前，不可达的保持原顺序垫底。 */
    private static ProbeOutcome probeOrder(List<InetAddress> addrs) {
        List<CompletableFuture<InetAddress>> futures = new ArrayList<>();
        for (InetAddress a : addrs) {
            futures.add(CompletableFuture.supplyAsync(() -> {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(a, 443), PROBE_TIMEOUT_MS);
                    return a;
                } catch (Exception e) {
                    return null;
                }
            }, PROBE_POOL));
        }
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .get(PROBE_TIMEOUT_MS + 500, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            // 个别地址探测超时：按已拿到的结果排序即可，不阻断整体
        }
        List<InetAddress> reachable = new ArrayList<>();
        List<InetAddress> unreachable = new ArrayList<>();
        for (int i = 0; i < addrs.size(); i++) {
            InetAddress addr = addrs.get(i);
            InetAddress r = null;
            try {
                r = futures.get(i).getNow(null);
            } catch (Exception ignored) {
                r = null;
            }
            (r != null ? reachable : unreachable).add(addr);
        }
        List<InetAddress> out = new ArrayList<>(reachable);
        out.addAll(unreachable);
        return new ProbeOutcome(out, !reachable.isEmpty());
    }

    @Override
    public String name() {
        return "jwh-modrinth-reachable";
    }
}
