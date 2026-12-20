package com.jwh.launcher.net;

import com.jwh.launcher.config.ConfigManager;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 自管 EasyTier 中继联机通道。
 *
 * <p>背景：陶瓦联机（Terracotta）给内核注入 {@code --p2p-only}，只允许点对点直连、禁用中继转发。
 * 在 CGNAT + 对称 NAT + 无公网 IPv6 的网络里打洞成功率接近 0，于是永远停在「正在穿透 NAT」。
 * 本类不再调陶瓦内核，改成启动器自己拉起 EasyTier（不加 {@code --p2p-only}），
 * 打洞失败时由公共中继转发数据 —— 2026-11-15 跨机实测通过。</p>
 *
 * <p>房号体系保持不变：6 位短号与完整码仍由 {@link RoomCodeService} 向发号服务申请/解析，
 * 完整码 {@code U/XXXX-XXXX-YYYY-ZZZZ} 的前两段拼成 EasyTier 网络名后缀，后两段作为网络密钥，
 * 双方各自从同一个完整码派生出同一张虚拟网，不需要额外传输网络参数。</p>
 *
 * <p>虚拟网使用 {@code 10.144.144.1}（房主）与 {@code 10.144.144.3–254}（房客，每台机器一个固定值）：
 * 房主的 Minecraft 局域网端口监听在 {@code 0.0.0.0}，房客直接用 {@code 10.144.144.1:端口} 连进来。</p>
 */
public final class RelayService {

    private RelayService() {
    }

    // ---------------------------------------------------------------- 常量

    /** 房主虚拟 IP。 */
    public static final String HOST_IP = "10.144.144.1";
    /**
     * 房客虚拟 IP 的历史固定值。
     *
     * <p>只用于兼容旧日志/旧安装，实际分配看 {@link #guestIp()}：所有房客都写死同一个地址时，
     * 一间房里第二个房客进来就会和第一个抢同一个虚拟 IP。</p>
     */
    public static final String GUEST_IP = "10.144.144.2";

    /** 网络名前缀。陶瓦用 scaffolding-mc-，这里用独立前缀，避免和陶瓦的网撞上。 */
    private static final String NET_PREFIX = "jwh-relay-";

    /** 公共中继节点。拉不到线上列表时用这份兜底（2026-11-15 全部实测 PEER=1）。 */
    private static final String[] FALLBACK_NODES = {
            // 自建节点（香港机房，和发号服务同一台）：排最前，连不上会被探测自动剔除。
            "tcp://149.88.94.27:11010",
            "tcp://43.228.79.100:11010",
            "tcp://225284.xyz:11010",
            "tcp://183.230.36.171:11010",
            "tcp://easytier.weiai.org.cn:11010",
            "tcp://et.sumnight.top:11010",
    };

    /** 节点延迟上限：超过这个值的节点不给内核用（见 {@link #byLatency}）。 */
    private static final long MAX_NODE_RTT_MS = 180L;

    private static final String EXE = "easytier-core.exe";
    private static final String[] COMPANIONS = {"Packet.dll", "WinDivert64.sys", "wintun.dll"};

    // ---------------------------------------------------------------- 状态

    /** 联机阶段。 */
    public static final class State {
        /** offline / host-starting / host-waiting-port / host-ready / guest-starting / guest-connecting / guest-ready / error */
        public final String kind;
        public final String room;
        public final String url;
        public final String detail;
        public final String error;

        private State(String kind, String room, String url, String detail, String error) {
            this.kind = kind == null ? "offline" : kind;
            this.room = room == null ? "" : room;
            this.url = url == null ? "" : url;
            this.detail = detail == null ? "" : detail;
            this.error = error == null ? "" : error;
        }

        static State of(String kind) {
            return new State(kind, "", "", "", "");
        }

        static State of(String kind, String room, String url, String detail) {
            return new State(kind, room, url, detail, "");
        }

        static State error(String msg) {
            return new State("error", "", "", "", msg == null ? "" : msg);
        }

        public boolean isHost() {
            return kind.startsWith("host-");
        }

        public boolean isGuest() {
            return kind.startsWith("guest-");
        }

        public boolean ready() {
            return "host-ready".equals(kind) || "guest-ready".equals(kind);
        }
    }

    private static volatile State current = State.of("offline");
    private static volatile Consumer<State> listener;
    private static volatile Thread worker;
    /**
     * 房号代次。每次建房 / 进房 / 断开都自增一次，工作线程把启动时拿到的代次带在身上，
     * 只有代次仍是当前值才允许改状态、写 pid、判内核死活。
     *
     * <p>之前这里是一个 {@code cancel} 布尔：连续建房时新线程把它置 true 再立刻置回 false，
     * 旧线程只要正在 sleep / 正在等提权就会完全看不到这次取消，醒过来继续按自己那张旧网跑。
     * 两条线程随后互相把对方的 EasyTier 内核 {@code Stop-Process} 掉，界面就报
     * 「联机内核意外退出」——这也是「重进几次房间，上一个房间明明还在就被判死」的根因。</p>
     */
    private static final java.util.concurrent.atomic.AtomicLong SERIAL =
            new java.util.concurrent.atomic.AtomicLong();
    private static volatile long epoch;
    private static volatile int pid = -1;
    private static volatile String activeNetwork = "";
    private static volatile int hostPort;

    /** 游戏进程 pid：端口扫描只认它，避免「开房时游戏已经在跑、端口早就在 baseline 里」。 */
    private static volatile long gamePid;
    /** 注入的游戏内 agent 直接报上来的端口（它自己开的就是这个端口，比端口扫描准）。 */
    private static volatile int agentPort;
    /** 已经取到房号（房主身份）：拿到号到联机内核就绪之间有一个空档，这段也要注入 agent。 */
    private static volatile boolean roomOwned;

    public static State state() {
        return current;
    }

    public static void setListener(Consumer<State> l) {
        listener = l;
    }

    private static void setState(State s) {
        current = s;
        Consumer<State> l = listener;
        if (l != null) {
            try {
                l.accept(s);
            } catch (Exception e) {
                System.err.println("[RELAY] 状态回调渲染异常：" + e.getMessage());
                e.printStackTrace();
            }
        }
    }

    // ---------------------------------------------------------------- 代次

    /** 开一代新的房号/进房任务：旧的线程从这一刻起就失去写权限。 */
    private static synchronized long newEpoch() {
        long v = SERIAL.incrementAndGet();
        epoch = v;
        return v;
    }

    /** 当前线程是否还是这一代的主人。所有会动全局状态的地方都先问它。 */
    private static boolean current(long gen) {
        return gen == epoch;
    }

    // ---------------------------------------------------------------- 房间码 → 网络参数

    /** 完整码的 16 个有效字符（去掉 U/ 和横线）。 */
    private static String body(String code) {
        String s = code == null ? "" : code.toUpperCase(Locale.ROOT);
        if (s.startsWith("U/")) s = s.substring(2);
        return s.replace("-", "");
    }

    /**
     * 从完整房间码派生 EasyTier 网络名。
     * {@code U/TZ1K-N7EH-L8JW-Z3FC} → {@code jwh-relay-TZ1K-N7EH}。
     */
    public static String networkName(String code) {
        String b = body(code);
        if (b.length() < 8) return "";
        return NET_PREFIX + b.substring(0, 4) + "-" + b.substring(4, 8);
    }

    /**
     * 从完整房间码派生 EasyTier 网络密钥。
     * {@code U/TZ1K-N7EH-L8JW-Z3FC} → {@code L8JW-Z3FC}。
     */
    public static String networkSecret(String code) {
        String b = body(code);
        if (b.length() < 16) return "";
        return b.substring(8, 12) + "-" + b.substring(12, 16);
    }

    // ---------------------------------------------------------------- 内核文件

    /** EasyTier 释放目录。 */
    public static Path dataDir() {
        return ConfigManager.configPath().getParent().resolve("relay");
    }

    public static Path logPath() {
        return dataDir().resolve("relay.log");
    }

    /**
     * 本机作为房客时在虚拟网里的地址（界面展示用）。
     */
    public static String guestAddress() {
        return guestIp();
    }

    /**
     * 本机作为房客时使用的虚拟 IP。
     *
     * <p>以前所有房客都写死 {@code 10.144.144.2}。一间房里进第二个房客时，虚拟网里就有两个
     * peer 声称自己是同一个 IP，房主的回包只认其中一条路由，于是两边轮流「连接中断 → 重连 →
     * 再断」，玩家看到的就是「房客一直掉」。</p>
     *
     * <p>之后改成按本机安装 ID 哈希到 {@code 10.144.144.3–254} 里挑一个固定值 —— 但 252 个格子
     * 纯靠本地随机挑，两个人撞上同一个号就长期撞（约 1/252），掉线问题只是变少没消失。</p>
     *
     * <p>现在真正的地址由房间后台发（{@link RoomCodeService#awaitVip}）：服务端在同一间房里
     * 保证地址唯一，撞了就给你换一个空的。这个方法退化成「上次用过的地址」，只作为发号失败时的
     * 兜底以及「想继续用哪个号」的偏好提交给服务端。</p>
     */
    private static String guestIp() {
        return ipFor(guestIpNumber());
    }

    /** 账号地址号（{@code 10.144.144.<n>} 里的 n）。落盘在 {@code relay\guest-ip.txt}。 */
    public static int guestIpNumber() {
        Path f = dataDir().resolve("guest-ip.txt");
        try {
            if (Files.isRegularFile(f)) {
                String s = Files.readString(f, StandardCharsets.US_ASCII).trim();
                int n = Integer.parseInt(s);
                if (n >= 3 && n <= 254) return n;
            }
        } catch (Exception ignored) {
        }
        int n = 3 + (int) Math.floorMod(java.util.UUID.randomUUID().hashCode(), 252);
        rememberGuestIpNumber(n);
        return n;
    }

    /** 把地址号落盘：下次进房时优先向后台要同一个号，免得每次重进都换地址重启内核。 */
    public static void rememberGuestIpNumber(int n) {
        if (n < 3 || n > 254) return;
        try {
            Files.createDirectories(dataDir());
            Files.writeString(dataDir().resolve("guest-ip.txt"), Integer.toString(n),
                    StandardCharsets.US_ASCII);
        } catch (IOException ignored) {
        }
    }

    /** 地址号 → 完整虚拟地址。 */
    public static String ipFor(int n) {
        return "10.144.144." + n;
    }

    /** 从 jar 释放内核与配套 DLL（缺一个都起不来：Packet.dll 是静态加载依赖）。 */
    public static Path ensureKernel() throws IOException {
        Path dir = dataDir();
        Files.createDirectories(dir);
        Path exe = dir.resolve(EXE);
        if (!Files.isRegularFile(exe) || Files.size(exe) < 20_000_000L) {
            extract("/relay/" + EXE, exe);
        }
        for (String c : COMPANIONS) {
            Path p = dir.resolve(c);
            if (!Files.isRegularFile(p)) {
                extract("/relay/" + c, p);
            }
        }
        return exe;
    }

    private static void extract(String res, Path target) throws IOException {
        try (InputStream in = com.jwh.launcher.util.Resources.open(res.substring(1))) {
            if (in == null) {
                throw new IOException("启动器内置的联机内核缺失（" + res + "）。请使用完整版启动器压缩包，或等待资源层更新补齐。");
            }
            Path tmp = target.resolveSibling(target.getFileName() + ".part");
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ---------------------------------------------------------------- 节点

    /** 节点按延迟排序后的缓存（同一进程 5 分钟内复用，避免每次建房都探测一遍）。 */
    private static volatile List<String> nodesCache;
    private static volatile long nodesCacheAt;

    /** 中继节点：优先线上列表（换节点不用重新发版），拉不到用兜底，最后按实测延迟排序。 */
    private static List<String> nodes() {
        List<String> cached = nodesCache;
        if (cached != null && System.currentTimeMillis() - nodesCacheAt < 5 * 60 * 1000L) {
            return cached;
        }
        List<String> list = new ArrayList<>();
        // 发号子域优先，拉空再退回裸域反代（同一份列表），最后才用内置兜底。
        for (String url : new String[]{"https://room.jwhl.top/api/nodes", "https://jwhl.top/api/nodes"}) {
            try {
                String txt = com.jwh.launcher.util.Http.getText(url);
                org.json.JSONArray arr = new org.json.JSONArray(txt);
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String u = o.optString("url", "");
                    if (!u.isBlank()) list.add(u);
                }
            } catch (Exception ignored) {
            }
            if (!list.isEmpty()) break;
        }
        if (list.isEmpty()) {
            for (String s : FALLBACK_NODES) list.add(s);
        }
        list = byLatency(list);
        nodesCache = list;
        nodesCacheAt = System.currentTimeMillis();
        return list;
    }

    /**
     * 按实测 TCP 延迟给节点排序，连不上的排到最后。
     *
     * <p>EasyTier 会跟列表里每个 peer 建链，P2P 打不通的房客就由这些节点转发游戏流量。
     * 一旦转发落到跨国节点或正被别的用户打满的公共节点上，表现就是延迟一路涨、
     * 然后全房房客同时超时。所以把就近的排前面，让中继优先落到低延迟节点。</p>
     */
    private static List<String> byLatency(List<String> in) {
        if (in.size() < 2) return in;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(
                Math.min(5, in.size()), r -> {
                    Thread t = new Thread(r, "jwh-node-probe");
                    t.setDaemon(true);
                    return t;
                });
        List<long[]> rows = new ArrayList<>();
        try {
            List<java.util.concurrent.Future<Long>> fs = new ArrayList<>();
            for (String u : in) {
                fs.add(pool.submit(() -> probeNode(u)));
            }
            for (int i = 0; i < fs.size(); i++) {
                long v;
                try {
                    v = fs.get(i).get();
                } catch (Exception e) {
                    v = -1L;
                }
                rows.add(new long[]{v < 0 ? Long.MAX_VALUE : v, i});
            }
        } finally {
            pool.shutdownNow();
        }
        rows.sort((x, y) -> {
            int c = Long.compare(x[0], y[0]);
            return c != 0 ? c : Long.compare(x[1], y[1]);
        });
        // 连不上的节点直接不给内核：以前只是把它们排到最后，内核照样每秒去重连一次
        // （日志里那条「connect timeout after 1.9995774s」就是这么刷出来的），
        // 既白占 IO 又让路径反复切换。全都不通时才保留原列表，别一件都不剩。
        long reachable = rows.stream().filter(r -> r[0] != Long.MAX_VALUE).count();
        List<String> out = new ArrayList<>();
        for (long[] r : rows) {
            if (reachable > 0 && r[0] == Long.MAX_VALUE) continue;
            // 能连上不等于能用：跨国公共中继 TCP 握手 280ms 起，实际转发游戏包只会更差，
            // 房主一旦被排到这种节点上，房客看到的就是「先卡住、再连接超时」。低延迟的够两个就够，
            // 高延迟的直接不给内核；全都很慢时（比如人在境外）还是保留，总比一个节点都没有强。
            if (r[0] > MAX_NODE_RTT_MS && out.size() >= 2) {
                System.err.println("[RELAY] 跳过高延迟节点 " + in.get((int) r[1]) + " rtt=" + r[0] + "ms");
                continue;
            }
            out.add(in.get((int) r[1]));
        }
        return out;
    }

    /** 探一个节点的 TCP 延迟（毫秒）；连不上返回 -1。 */
    private static long probeNode(String uri) {
        try {
            String s = uri;
            int i = s.indexOf("://");
            if (i >= 0) s = s.substring(i + 3);
            while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
            String host = s;
            int port = 11010;
            int c = s.lastIndexOf(':');
            if (c > 0) {
                host = s.substring(0, c);
                port = Integer.parseInt(s.substring(c + 1));
            }
            long t0 = System.nanoTime();
            try (java.net.Socket sk = new java.net.Socket()) {
                sk.connect(new java.net.InetSocketAddress(host, port), 1500);
                return (System.nanoTime() - t0) / 1_000_000L;
            }
        } catch (Exception e) {
            return -1L;
        }
    }

    // ---------------------------------------------------------------- 启动 / 停止

    private static Path pidFile() {
        return dataDir().resolve("relay.pid");
    }

    /**
     * 以管理员身份拉起 EasyTier（TUN 必须管理员，普通权限会报
     * {@code Failed to create adapter}）。这里生成一个自提权的 PowerShell 脚本，
     * 由它再用 {@code Start-Process -PassThru} 拿到真实 pid 写文件。
     */
    private static synchronized void launchKernel(long gen, String network, String secret, String ip, String hostname)
            throws IOException, InterruptedException {
        if (!current(gen)) return; // 排队时已经被新房间取代：连 UAC 都不该弹
        Path dir = dataDir();
        Path exe = ensureKernel();
        Path ps1 = dir.resolve("start-relay.ps1");
        Path etLogs = dir.resolve("etlogs");
        try {
            Files.createDirectories(etLogs);
        } catch (IOException ignored) {
        }

        StringBuilder a = new StringBuilder();
        a.append("'--network-name','").append(network).append("',");
        a.append("'--network-secret','").append(secret).append("',");
        a.append("'--ipv4','").append(ip).append("',");
        a.append("'--hostname','").append(hostname).append("',");
        a.append("'--instance-name','jwh-relay',");
        a.append("'--enable-kcp-proxy',");
        // 内核默认只把启动段打到 stdout，会话中途的断链/重连一条都不留，掉线后根本没法复盘。
        // 但 info 级别会把每一次 KCP 发包都写下来（实测 8MB 的日志 5 分钟就写满三个），
        // 磁盘 IO 反过来又拖慢转发、放大掉线。这里只留 warn 以上：断链、超时、重连照样记。
        a.append("'--file-log-level','warn',");
        a.append("'--file-log-dir','").append(etLogs.toAbsolutePath().toString().replace("'", "''")).append("',");
        a.append("'--file-log-size','8','--file-log-count','3',");
        a.append("'-l','tcp://0.0.0.0:0','-l','udp://0.0.0.0:0'");
        for (String n : nodes()) {
            a.append(",'-p','").append(n).append("'");
        }

        StringBuilder s = new StringBuilder();
        s.append("$ErrorActionPreference='Stop'\r\n");
        s.append("$adm=([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent())");
        s.append(".IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)\r\n");
        s.append("if(-not $adm){\r\n");
        s.append("  Start-Process -FilePath 'powershell.exe' -ArgumentList '-NoProfile','-ExecutionPolicy','Bypass','-File','");
        s.append(ps1.toAbsolutePath().toString().replace("'", "''")).append("' -Verb RunAs -WindowStyle Hidden\r\n");
        s.append("  exit\r\n");
        s.append("}\r\n");
        s.append("$a=@(").append(a).append(")\r\n");
        // 换房间/重连时先清掉旧内核，否则会有两个实例抢同一张虚拟网卡。
        // 这一步和启动放在同一次提权里，用户只点一次 UAC。
        s.append("Get-Process -Name 'easytier-core' -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue\r\n");
        s.append("Start-Sleep -Milliseconds 900\r\n");
        s.append("$p=Start-Process -FilePath '").append(exe.toAbsolutePath().toString().replace("'", "''"))
                .append("' -ArgumentList $a -WorkingDirectory '").append(dir.toAbsolutePath().toString().replace("'", "''"))
                .append("' -WindowStyle Hidden -PassThru")
                .append(" -RedirectStandardOutput '").append(logPath().toString().replace("'", "''"))
                .append("' -RedirectStandardError '").append(dir.resolve("relay.err.log").toString().replace("'", "''"))
                .append("'\r\n");
        s.append("$p.Id | Out-File -Encoding ascii -NoNewline '")
                .append(pidFile().toAbsolutePath().toString().replace("'", "''")).append("'\r\n");
        Files.writeString(ps1, s.toString(), StandardCharsets.US_ASCII);

        try {
            Files.deleteIfExists(pidFile());
        } catch (IOException ignored) {
        }

        // PowerShell 的输出必须落盘，不能留在管道里：一旦它打印了几行错误把管道缓冲区塞满，
        // 进程就会卡在写、Java 卡在读，只弹一次 UAC 的整个流程会永远停在「正在申请管理员权限」。
        Path launchLog = dir.resolve("launch.log");
        ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                "-File", ps1.toAbsolutePath().toString());
        pb.redirectErrorStream(true);
        pb.redirectOutput(launchLog.toFile());
        Process p = pb.start();
        try {
            // 提权脚本本身只做「拉起 + 写 pid」，正常 1~3 秒就退；给 30 秒是留给用户在 UAC 弹窗上点「是」。
            p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }

        int v = -1;
        long deadline = System.currentTimeMillis() + 8_000L;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (Files.isRegularFile(pidFile())) {
                    String t = Files.readString(pidFile(), StandardCharsets.US_ASCII).trim();
                    if (!t.isEmpty()) v = Integer.parseInt(t);
                }
            } catch (Exception ignored) {
            }
            if (v > 0) break;
            Thread.sleep(200);
        }
        if (v <= 0) {
            throw new IOException("没有拿到联机内核的管理员权限。请在弹窗里点「是」；"
                    + "如果没看到弹窗，检查是不是被安全软件拦了。");
        }
        // 只把内核 pid 记在自己名下：如果等 UAC 的这 30 秒里用户又建了房，
        // 这一代已经作废，绝不能把别人的 pid 覆盖掉。
        synchronized (RelayService.class) {
            if (!current(gen)) return;
            pid = v;
            activeNetwork = network;
        }
    }

    /**
     * 指定 pid 的内核是否还活着。
     *
     * <p>内核是提权（UAC）起的，属于高完整性进程；启动器自己没提权时
     * {@code ProcessHandle.of()} 会直接拿到空，哪怕内核正好好地跑着。旧实现只认这一个判断，
     * 于是内核一起来就被判死，界面立刻报「联机内核意外退出了，房间已失效」——
     * 建房、进别人的房都一样，跟发版、跟陶瓦都无关。</p>
     *
     * <p>现在分两级确认：先看 Java 句柄，再用 tasklist 复核（tasklist 不受完整性级别影响，
     * 中完整性进程也能列出提权内核）。两者都说没了才算真没了。</p>
     */
    private static boolean kernelAlive(int p) {
        if (p <= 0) return false;
        try {
            if (ProcessHandle.of(p).map(ProcessHandle::isAlive).orElse(false)) return true;
        } catch (Exception ignored) {
        }
        return tasklistHasKernel(p);
    }

    /** tasklist 复核缓存：活着缓存 4 秒（少拉进程），判死缓存 500ms（要能快速再确认）。 */
    private static int aliveProbePid = -1;
    private static long aliveProbeAt;
    private static boolean aliveProbeValue;

    /** 用 tasklist 看这个 pid 是不是还在跑 easytier-core（提权进程也能列出来）。 */
    private static boolean tasklistHasKernel(int p) {
        long now = System.currentTimeMillis();
        synchronized (RelayService.class) {
            if (aliveProbePid == p && now - aliveProbeAt < (aliveProbeValue ? 4000L : 500L)) {
                return aliveProbeValue;
            }
        }
        boolean alive = false;
        try {
            String root = System.getenv("SystemRoot");
            Path tl = (root == null || root.isBlank())
                    ? Path.of("C:\\Windows\\System32\\tasklist.exe")
                    : Path.of(root, "System32", "tasklist.exe");
            String cmd = Files.isRegularFile(tl) ? tl.toString() : "tasklist";
            ProcessBuilder pb = new ProcessBuilder(cmd, "/FI", "PID eq " + p, "/FO", "CSV", "/NH");
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            String out = "";
            if (proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                try (java.io.InputStream in = proc.getInputStream()) {
                    out = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
                }
            } else {
                proc.destroyForcibly();
            }
            alive = out.toLowerCase(java.util.Locale.ROOT).contains("easytier");
        } catch (Exception ignored) {
        }
        synchronized (RelayService.class) {
            aliveProbePid = p;
            aliveProbeAt = System.currentTimeMillis();
            aliveProbeValue = alive;
        }
        return alive;
    }

    /** 当前记录的那个内核是否还活着。 */
    private static boolean processAlive() {
        return kernelAlive(pid);
    }

    /**
     * 判死要判两次：单次 {@code ProcessHandle.of} 拿到空（权限切换、进程刚被重启、
     * pid 文件还没刷新）就掀掉整间房，代价太大——玩家看到的就是「突然掉联机」。
     * 隔 700ms 再确认一次，仍然不在了才算真没了。
     */
    private static boolean kernelGone(int p) {
        if (kernelAlive(p)) return false;
        try {
            Thread.sleep(700L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return !kernelAlive(p);
    }

    /**
     * 虚拟网卡上是否已经有目标 IP。
     *
     * <p>走 Java 原生网卡枚举：纯内存查询、毫秒级、不启动任何外部进程。
     * 之前这里用 {@code powershell.exe Get-NetIPAddress} 每 600ms 起一次进程，
     * 一旦某次 PowerShell 卡住不退出，{@code readAllBytes()} 就永久阻塞，
     * 整个建房流程会停在「正在申请管理员权限」那条状态上再也不动。</p>
     */
    private static boolean hasVirtualIp(String ip) {
        if (ip == null || ip.isEmpty()) return false;
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(
                    java.net.NetworkInterface.getNetworkInterfaces())) {
                boolean up;
                try {
                    up = ni.isUp();
                } catch (Exception e) {
                    up = true;
                }
                if (!up) continue;
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    java.net.InetAddress a = ia.getAddress();
                    if (a != null && ip.equals(a.getHostAddress())) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    // ---------------------------------------------------------------- 房主

    /**
     * 以房主身份建立通道：起 EasyTier（10.144.144.1），然后等本机游戏开局域网。
     * 扫到端口后立刻上报给发号服务，房客解析短号时就能拿到端口。
     *
     * @param code   完整房间码（发号服务下发）
     * @param shortCode 6 位短号（可为空）
     */
    public static void host(String code, String shortCode) {
        // 开新的一代：上一条建房/进房线程从这一刻起再也改不动任何状态，
        // 不会再有「两条线程抢同一个内核、互相 Stop-Process」的连锁掉线。
        long gen = newEpoch();
        Thread old = worker;
        if (old != null && old.isAlive()) {
            try {
                old.join(1_500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // 上一局遗留下来的端口 / 进程号必须清掉，否则新房间会直接沿用旧端口。
        agentPort = 0;
        gamePid = 0;
        hostPort = 0;
        // 房号已经到手：从这一刻起就是房主，别等 EasyTier 内核起来再算，
        // 否则玩家「建房 → 立刻开始游戏」时 agent 会因为状态还没变而不注入，局域网也就不开。
        roomOwned = true;
        Thread t = new Thread(() -> {
            try {
                runHost(gen, code, shortCode);
            } catch (Exception e) {
                if (current(gen)) setState(State.error("建立联机通道失败：" + describe(e)));
            }
        }, "jwh-relay-host");
        t.setDaemon(true);
        worker = t;
        t.start();
    }

    private static void runHost(long gen, String code, String shortCode) throws Exception {
        if (networkName(code).isEmpty()) {
            throw new IOException("房间码不完整，无法派生联机网络。");
        }
        if (!processAlive() || !activeNetwork.equals(networkName(code)) || !hasVirtualIp(HOST_IP)) {
            if (!current(gen)) return;
            setState(State.of("host-starting", code, HOST_IP, "正在申请管理员权限并启动联机内核…"));
            launchKernel(gen, networkName(code), networkSecret(code), HOST_IP, "jwh-host");
        }
        if (!current(gen)) return;
        // 内核 pid 归这一代所有：后面所有判活都只认它，不会被别的房间改写的全局值带偏。
        int myPid = pid;

        setState(State.of("host-starting", code, HOST_IP, "正在建立虚拟网（大约 5–15 秒，可能需要点一次 UAC）…"));
        if (!waitVirtualIp(gen, HOST_IP, 25)) {
            if (!current(gen)) return;
            throw new IOException("虚拟网卡没有起来。可能是 UAC 被拒绝，或者在弹窗里没点「是」。");
        }

        setState(State.of("host-waiting-port", code, HOST_IP,
                "虚拟网已就绪。现在启动游戏 → 进存档 → 按 Esc →「对局域网开放」。"));
        int before = -1;
        int port = 0;
        long deadline = System.currentTimeMillis() + 15 * 60 * 1000L;
        long lastLog = 0L;
        while (current(gen) && System.currentTimeMillis() < deadline) {
            if (!kernelAlive(myPid)) {
                if (kernelGone(myPid) && current(gen)) markKernelLost(gen, code, shortCode, myPid);
                return;
            }
            // 游戏内 agent 明确报了端口就直接用：它自己 publishServer 的就是这个端口，
            // 不用再靠「新出现的监听端口」去猜（整合包大、mod 自开端口时那套差分经常猜错）。
            int ap = agentPort;
            if (ap > 0) {
                port = ap;
                break;
            }
            Set<Integer> now = javaListenPorts();
            if (System.currentTimeMillis() - lastLog > 2000L) {
                lastLog = System.currentTimeMillis();
                writeScanLog(now);
            }
            if (before < 0) {
                before = 0;
                baseline = now;
            } else {
                Set<Integer> fresh = new LinkedHashSet<>(now);
                fresh.removeAll(baseline);
                fresh.remove(8080);
                if (!fresh.isEmpty()) {
                    // 局域网开放永远从 25565 起找空端口，先认这一段；
                    // mod 自带的其它监听端口（语音、网页地图等）排在后面，别让它们把真正的游戏端口挤掉。
                    int best = -1;
                    for (int v : fresh) {
                        if (v >= 25565 && v < 25600) {
                            if (best < 0 || v < best) best = v;
                        }
                    }
                    if (best < 0) {
                        for (int v : fresh) {
                            if (v >= 1024 && v <= 65535 && v != 8080) best = Math.max(best, v);
                        }
                    }
                    if (best > 0) {
                        port = best;
                        break;
                    }
                }
            }
            Thread.sleep(700L);
        }
        if (!current(gen)) return;
        if (port <= 0) {
            // 15 分钟没等到端口就回退成「等端口」，由 UI 提示用户重新开局域网
            setState(State.of("host-waiting-port", code, HOST_IP,
                    "还没有扫到局域网端口。请确认：游戏里已经点了「对局域网开放」，并且聊天栏出现了「本地游戏已在端口 xxxxx 上开启」。"));
            return;
        }

        applyHostPort(gen, code, shortCode, port);

        // 端口不是一锤子买卖：房主在游戏里又点一次「对局域网开放」（或者退存档再进世界）
        // 会让局域网换到另一个端口，旧端口随即关闭。这里跟着换并刷新心跳，
        // 否则房客拿到的永远是第一个端口，进游戏必然连不上。
        long watchUntil = System.currentTimeMillis() + 6 * 60 * 60 * 1000L;
        while (current(gen) && System.currentTimeMillis() < watchUntil) {
            try {
                Thread.sleep(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!current(gen)) return;
            // 内核被安全软件结束/崩溃时，房间其实已经废了：必须马上告知并交还房号，
            // 否则大厅里会挂着一个永远连不进去的幽灵房，房客点了只会一直超时。
            if (!kernelAlive(myPid)) {
                if (kernelGone(myPid) && current(gen)) markKernelLost(gen, code, shortCode, myPid);
                return;
            }
            // agent 报的端口最权威：它自己重新 publish 过就直接跟。
            int ap = agentPort;
            if (ap > 0 && ap != hostPort) {
                applyHostPort(gen, code, shortCode, ap);
                continue;
            }
            Set<Integer> now = javaListenPorts();
            if (now.contains(hostPort)) continue;
            int best = -1;
            for (int v : now) {
                if (v >= 25565 && v < 25600) {
                    if (best < 0 || v < best) best = v;
                }
            }
            if (best < 0) {
                for (int v : now) {
                    if (v >= 1024 && v <= 65535 && v != 8080) best = Math.max(best, v);
                }
            }
            if (best > 0) applyHostPort(gen, code, shortCode, best);
        }
    }

    /** 记下当前局域网端口，并把它写进房号心跳，房客解析短号时才能拿到这个端口。 */
    private static void applyHostPort(long gen, String code, String shortCode, int port) {
        if (!current(gen)) return; // 旧房间的线程不许把新房间的端口改掉
        hostPort = port;
        String url = HOST_IP + ":" + port;
        if (shortCode != null && !shortCode.isBlank()) {
            try {
                RoomCodeService.startHeartbeat(shortCode, port);
            } catch (Exception ignored) {
            }
        }
        setState(State.of("host-ready", code, url,
                "房间已就绪。朋友填房间号就能进，他那边会自动连到 " + url + "。"));
    }

    /**
     * 内核中途消失：记档、交还房号、把界面切到错误态。
     *
     * <p>不定时清场的话，大厅里会挂着一个连不进去的房间，房客拿到的还是旧端口，
     * 点了只会一直超时——看起来就像「联机又掉了」。</p>
     */
    private static void markKernelLost(long gen, String code, String shortCode, int deadPid) {
        // 只有「当前这一代」才有资格宣布房间失效并交还房号：
        // 旧房间的线程晚醒过来时，新房间可能已经建好，绝不能把新房间的房号给释放了。
        synchronized (RelayService.class) {
            if (!current(gen) || (pid > 0 && pid != deadPid)) return;
            try {
                Files.writeString(dataDir().resolve("kernel-lost.log"),
                        java.time.LocalDateTime.now() + " pid=" + deadPid + " network=" + activeNetwork
                                + " code=" + code + " port=" + hostPort + "\r\n",
                        StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } catch (Exception ignored) {
            }
            System.err.println("[RELAY] 联机内核已退出 pid=" + deadPid);
            try {
                RoomCodeService.stopHeartbeat();
            } catch (Exception ignored) {
            }
            try {
                if (shortCode != null && !shortCode.isBlank()) RoomCodeService.releaseAsync(shortCode);
            } catch (Exception ignored) {
            }
            roomOwned = false;
            hostPort = 0;
            pid = -1;
        }
        setState(State.error("联机内核意外退出了（常见于安全软件结束进程或内核崩溃），房间已失效，请重新建房。"));
    }

    /** 记录「点创建房间时已存在的 java 监听端口」，之后新出现的才可能是游戏端口。 */
    private static volatile Set<Integer> baseline = new LinkedHashSet<>();
    /** 最近一次端口扫描的异常信息，写进 port-scan.log 便于排障。 */
    private static volatile String lastScanError = "";

    // ---------------------------------------------------------------- 房客

    /**
     * 以房客身份建立通道：起 EasyTier（本机专属的 10.144.144.3–254），再轮询是否已经能连到房主的端口。
     */
    public static void join(String code, int hostPort, String shortCode) {
        long gen = newEpoch();
        Thread old = worker;
        if (old != null && old.isAlive()) {
            try {
                old.join(1_500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        Thread t = new Thread(() -> {
            try {
                runGuest(gen, code, hostPort);
            } catch (Exception e) {
                if (current(gen)) setState(State.error("加入房间失败：" + describe(e)));
            }
        }, "jwh-relay-guest");
        t.setDaemon(true);
        worker = t;
        t.start();
    }

    private static void runGuest(long gen, String code, int hostPort) throws Exception {
        if (hostPort <= 0) {
            throw new IOException("房主的游戏还没进存档（服务器上还没有端口信息）。房主进入世界后会自动开局域网，"
                    + "启动器会把端口自动登记上来，稍等几秒再试一次。");
        }
        if (networkName(code).isEmpty()) {
            throw new IOException("房间码不完整，无法派生联机网络。");
        }

        // 地址由房间后台发：同一间房里服务端保证唯一，撞号就换一个空位。
        // 拿不到（没配发号服务 / 网络断了）才退回本地那个固定值，行为和以前一致。
        if (!current(gen)) return;
        setState(State.of("guest-starting", code, "", "正在向房间后台申请本机虚拟地址…"));
        int local = guestIpNumber();
        int assigned = RoomCodeService.awaitVip(code, 6_000L);
        String vip = assigned >= 3 && assigned <= 254 ? ipFor(assigned) : ipFor(local);
        if (assigned >= 3 && assigned <= 254 && assigned != local) {
            // 服务端给了我另一个号（原来那个被同房的人占了）：记下来，下次优先要它。
            rememberGuestIpNumber(assigned);
        }
        if (!processAlive() || !activeNetwork.equals(networkName(code)) || !hasVirtualIp(vip)) {
            if (!current(gen)) return;
            setState(State.of("guest-starting", code, "", "正在申请管理员权限并启动联机内核…"));
            launchKernel(gen, networkName(code), networkSecret(code), vip, "jwh-guest");
        }
        if (!current(gen)) return;
        int myPid = pid;

        setState(State.of("guest-starting", code, "", "正在建立虚拟网（大约 5–15 秒，可能需要点一次 UAC）…"));
        if (!waitVirtualIp(gen, vip, 25)) {
            if (!current(gen)) return;
            throw new IOException("虚拟网卡没有起来。可能是 UAC 被拒绝，或者在弹窗里没点「是」。");
        }

        String url = HOST_IP + ":" + hostPort;
        setState(State.of("guest-connecting", code, url, "虚拟网已就绪，正在连接房主 " + url + "…"));

        long deadline = System.currentTimeMillis() + 60_000L;
        while (current(gen) && System.currentTimeMillis() < deadline) {
            if (!kernelAlive(myPid)) {
                if (kernelGone(myPid) && current(gen)) {
                    throw new IOException("联机内核在连接过程中退出了（常见于安全软件结束进程），请重试一次。");
                }
                continue;
            }
            if (tcpReachable(HOST_IP, hostPort, 2_500)) {
                setState(State.of("guest-ready", code, url,
                        "已连上房主的游戏。点「启动游戏」会直接进入房主的世界（不用再点多人游戏）。"));
                return;
            }
            Thread.sleep(1_200L);
        }
        if (!current(gen)) return;
        throw new IOException("60 秒内没连上房主（" + url + "）。确认房主还在房间里、游戏没退存档、"
                + "并且他那边的「对局域网开放」还开着。");
    }

    private static boolean waitVirtualIp(long gen, String ip, int seconds) throws InterruptedException {
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        while (current(gen) && System.currentTimeMillis() < deadline) {
            if (hasVirtualIp(ip)) return true;
            Thread.sleep(600L);
        }
        return hasVirtualIp(ip);
    }

    private static boolean tcpReachable(String host, int port, int timeoutMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- 端口扫描

    /**
     * 把最近一轮扫描结果落到 {@code relay\port-scan.log}。
     * 扫不到端口时把这份文件发出来，就能直接看出「当时一共看到哪些 java 端口、有没有异常」。
     */
    private static void writeScanLog(Set<Integer> now) {
        try {
            StringBuilder s = new StringBuilder();
            s.append("time=").append(java.time.LocalDateTime.now()).append("\r\n");
            s.append("java_listen=").append(now).append("\r\n");
            s.append("baseline=").append(baseline).append("\r\n");
            s.append("error=").append(lastScanError).append("\r\n");
            Files.writeString(dataDir().resolve("port-scan.log"), s.toString(),
                    StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    /**
     * 本机所有「java 进程」在 0.0.0.0 上监听的端口。
     * Minecraft 开局域网时会在 0.0.0.0 上开会话端口，只认 java 进程就能避开启动器自身和系统服务。
     */
    private static Set<Integer> javaListenPorts() {
        Set<Integer> out = new LinkedHashSet<>();
        Path tmp = null;
        try {
            // 输出先写临时文件再读：既不会被管道缓冲区塞满卡住 netstat，
            // 也不会像 readAllBytes 那样在进程迟迟不退出时无限阻塞。
            tmp = Files.createTempFile("jwh-netstat-", ".txt");
            ProcessBuilder pb = new ProcessBuilder("netstat", "-ano", "-p", "TCP");
            pb.redirectErrorStream(true);
            pb.redirectOutput(tmp.toFile());
            Process p = pb.start();
            if (!p.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return out;
            }
            // 必须用 ISO_8859_1 读：netstat 的中文表头是 GBK 字节，而 Files.readString
            // 用 US_ASCII 是严格解码，遇到这些字节会抛 MalformedInputException，
            // 导致整个扫描被 catch 吞掉、永远返回空集合（表现就是扫不到端口）。
            String txt = Files.readString(tmp, StandardCharsets.ISO_8859_1);
            for (String line : txt.split("\r?\n")) {
                String t = line.trim();
                if (!t.startsWith("TCP")) continue;
                if (!t.contains("LISTENING")) continue;
                String[] parts = t.split("\\s+");
                if (parts.length < 4) continue;
                String local = parts[1];
                // 双栈机器上 netstat 也可能把「任意地址监听」写成 [::]:端口 或 :::端口。
                // 这两种和 0.0.0.0 一样对外可达，必须一起认，否则会漏掉游戏端口。
                boolean wildcard = local.startsWith("0.0.0.0:")
                        || local.startsWith("[::]:")
                        || local.startsWith(":::");
                if (!wildcard) continue;
                int port;
                int procId;
                try {
                    port = Integer.parseInt(local.substring(local.lastIndexOf(':') + 1));
                    procId = Integer.parseInt(parts[parts.length - 1]);
                } catch (Exception e) {
                    continue;
                }
                if (procId <= 0) continue;
                long gp = gamePid;
                if (gp > 0) {
                    // 知道游戏进程号时只认它：房主「先开游戏、后建房」也能认出来，
                    // 不会再被 baseline 差分挡住。
                    if (procId == gp) out.add(port);
                } else if (isJavaProcess(procId)) {
                    out.add(port);
                }
            }
        } catch (Exception e) {
            lastScanError = java.time.LocalTime.now() + " "
                    + e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
        return out;
    }

    private static boolean isJavaProcess(long procId) {
        if (procId == ProcessHandle.current().pid()) return false;
        try {
            return ProcessHandle.of(procId)
                    .flatMap(h -> h.info().command())
                    .map(c -> {
                        String n = c.replace('\\', '/');
                        n = n.substring(n.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
                        return n.equals("java.exe") || n.equals("javaw.exe") || n.equals("java");
                    })
                    .orElse(false);
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- 停止

    /** 断开：回待机（内核进程保留，下次同网络可复用，少一次 UAC）。 */
    public static void idle() {
        newEpoch(); // 停掉在跑的建房/进房线程：它们之后不许再改状态
        // 离开房间先把本机从在线名单里注销，房主那边的人数立刻就少一个。
        RoomCodeService.stopPresence();
        agentPort = 0;
        gamePid = 0;
        hostPort = 0;
        roomOwned = false;
        setState(State.of("offline"));
    }

    /** 彻底停止内核进程（需要管理员，会弹一次 UAC）。 */
    public static void shutdown() {
        newEpoch();
        RoomCodeService.stopPresence();
        int p = pid;
        if (p > 0) {
            try {
                Path ps1 = dataDir().resolve("stop-relay.ps1");
                StringBuilder s = new StringBuilder();
                s.append("$ErrorActionPreference='SilentlyContinue'\r\n");
                s.append("$adm=([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent())");
                s.append(".IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)\r\n");
                s.append("if(-not $adm){\r\n");
                s.append("  Start-Process -FilePath 'powershell.exe' -ArgumentList '-NoProfile','-ExecutionPolicy','Bypass','-File','");
                s.append(ps1.toAbsolutePath().toString().replace("'", "''")).append("' -Verb RunAs -WindowStyle Hidden\r\n");
                s.append("  exit\r\n");
                s.append("}\r\n");
                s.append("Stop-Process -Id ").append(p).append(" -Force\r\n");
                Files.writeString(ps1, s.toString(), StandardCharsets.US_ASCII);
                ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                        "-File", ps1.toAbsolutePath().toString());
                pb.redirectErrorStream(true);
                Process q = pb.start();
                q.waitFor(40, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        }
        pid = -1;
        activeNetwork = "";
        hostPort = 0;
        agentPort = 0;
        gamePid = 0;
        roomOwned = false;
        setState(State.of("offline"));
    }

    public static int hostPort() {
        return hostPort;
    }

    /** 当前是不是房主（包含「房号刚到手、EasyTier 内核还在起」的那几秒）。 */
    public static boolean isHostingRoom() {
        if (roomOwned) return true;
        State s = current;
        return s != null && s.isHost();
    }

    /**
     * 启动游戏时记下进程号：端口扫描按它过滤，只认这一个进程的监听端口。
     * 这样「游戏先开着、再建房」也能扫到已经存在的局域网端口。
     */
    public static void noteGamePid(long gameProcessId) {
        gamePid = gameProcessId > 0 ? gameProcessId : 0;
    }

    /**
     * 游戏内 agent 报上来的准确端口（stdout 里的 {@code [JWH-AutoLan] READY port=N}）。
     * 房主进世界后 agent 自己 publishServer，端口是它定的，直接采信比端口扫描可靠。
     */
    public static void noteAgentPort(int port) {
        if (port <= 0 || port > 65535) return;
        agentPort = port;
    }

    /** 已启动内核时返回它的 pid，否则 -1。 */
    public static int pid() {
        return pid;
    }

    // ---------------------------------------------------------------- 工具

    private static String describe(Exception e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        if (m.contains("Failed to create adapter")) return "建虚拟网卡失败，通常是没用管理员权限运行。";
        if (m.contains("Access is denied") || m.contains("拒绝访问")) return "提权被拒绝，需要点「是」。";
        return m.isBlank() ? "未知错误。" : m;
    }

    /** 当前平台是否支持（目前只随包分发 Windows 版内核）。 */
    public static boolean supported() {
        return com.jwh.launcher.util.OSUtil.currentOs() == com.jwh.launcher.util.OSUtil.OS.WINDOWS;
    }

    /** 把内核日志末尾若干行取出来（排错用）。 */
    public static String tailLog(int lines) {
        try {
            Path p = logPath();
            if (!Files.isRegularFile(p)) return "";
            List<String> all = Files.readAllLines(p, StandardCharsets.UTF_8);
            int from = Math.max(0, all.size() - lines);
            return String.join("\n", all.subList(from, all.size()));
        } catch (Exception e) {
            return "";
        }
    }
}
