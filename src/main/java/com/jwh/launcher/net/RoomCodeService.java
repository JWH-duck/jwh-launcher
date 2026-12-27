package com.jwh.launcher.net;

import com.jwh.launcher.config.ConfigManager;
import com.jwh.launcher.config.LauncherConfig;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 自建「发号服务」的客户端。
 *
 * <p>陶瓦内核默认只给 16 位随机房间码（{@code U/XXXX-XXXX-XXXX-XXXX}）。这里接一层可选的中心发号：
 * 房主建房前先向自己的发号服务器要一个「6 位短号 + 完整码」的组合，用完整码去建房；朋友只喊
 * 6 位短号，启动器负责向同一台服务器换成完整码再交给内核。</p>
 *
 * <p>短号与完整码的对应只影响「怎么把号码交给对方」，不影响连接本身：陶瓦的完整码里自带
 * EasyTier 网络名与密钥，建好房之后服务器完全不参与流量。所以发号服务挂了不影响已经开着的房间，
 * 只会影响「新号码的解释」。这里另外做了本地缓存，解析过的短号离线也能再用。</p>
 */
public final class RoomCodeService {

    private RoomCodeService() {
    }

    /** 一张发号结果：短号 + 完整房间码 + 过期时间戳（秒）。 */
    public static final class Ticket {
        public final String shortCode;
        public final String code;
        public final long expires;

        Ticket(String shortCode, String code, long expires) {
            this.shortCode = shortCode == null ? "" : shortCode;
            this.code = code == null ? "" : code;
            this.expires = expires;
        }
    }

    /** 一次解析结果：完整房间码 + 房主当前登记的游戏端口（0 = 房主还没开局域网）。 */
    public static final class Target {
        public final String code;
        public final int port;
        public final String player;

        Target(String code, int port, String player) {
            this.code = code == null ? "" : code;
            this.port = port;
            this.player = player == null ? "" : player;
        }
    }

    /** 联机大厅列表里的一间房（服务端从不下发密码明文）。 */
    public static final class RoomInfo {
        public final String shortCode;
        public final String player;
        /** public / password */
        public final String visibility;
        public final int port;
        public final long expires;
        /** 房主起的房间名（默认是房主进的存档名）。空串表示房主没起名。 */
        public final String title;

        RoomInfo(String shortCode, String player, String visibility, int port, long expires) {
            this(shortCode, player, visibility, port, expires, "");
        }

        RoomInfo(String shortCode, String player, String visibility, int port, long expires, String title) {
            this.shortCode = shortCode == null ? "" : shortCode;
            this.player = player == null ? "" : player;
            this.visibility = visibility == null || visibility.isBlank() ? "public" : visibility;
            this.port = port;
            this.expires = expires;
            this.title = title == null ? "" : title;
        }

        /** 大厅卡片上给人看的名字：房主没起名时兜底成「未命名房间」。 */
        public String displayName() {
            return title.isBlank() ? "未命名房间" : title;
        }

        /** 房主已经开局域网，房客可以真正连进去。 */
        public boolean ready() {
            return port > 0;
        }

        /** 非公开密码房：从列表进入要 4 位入房密码。 */
        public boolean locked() {
            return "password".equals(visibility);
        }
    }

    private static final Pattern SHORT_RE = Pattern.compile("^\\d{6}$");

    /** 发号请求在连接超时/瞬时 IO 错误时的尝试次数（首试 + 2 次重试），扛住单次丢包。 */
    private static final int MAX_ATTEMPTS = 3;

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    private static volatile String base = "";
    private static volatile String token = "";

    private static volatile boolean beating;
    private static volatile Thread beater;
    /** 房主当前登记的游戏端口，心跳会一起上报。 */
    private static volatile int beatPort;
    /** 正在续期的短号：端口后来才扫到时，要立刻按这个号补报一次。 */
    private static volatile String beatShort = "";

    /** 心跳周期。服务端按 90 分钟无心跳回收，30 秒一次足够判活。 */
    private static final long BEAT_MS = 30_000L;

    // ---------------------------------------------------------------- 配置

    /** 由 UI 在进入多人页时调用（地址留空 = 不启用发号服务）。 */
    public static void configure(String server, String tk) {
        String s = server == null ? "" : server.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        base = s;
        token = tk == null ? "" : tk.trim();
    }

    public static boolean configured() {
        return !base.isBlank();
    }

    public static String serverAddress() {
        return base;
    }

    /** 纯 6 位数字 = 短号；其余一律当完整房间码处理。 */
    public static boolean isShortCode(String raw) {
        return raw != null && SHORT_RE.matcher(raw.trim()).matches();
    }

    // ---------------------------------------------------------------- 业务

    /** 房主取号：服务器分配一个没被占用的短号和对应的合法完整码（私密房，不进联机大厅）。 */
    public static Ticket alloc(String player) throws IOException, InterruptedException {
        return alloc(player, "private", "");
    }

    /**
     * 房主取号（带房间可见性）。
     *
     * @param visibility {@code private}（只靠房号加入，不进大厅）/ {@code public}（公开房）/
     *                   {@code password}（非公开密码房，需 4 位入房密码）
     * @param password   4 位数字入房密码，仅 {@code password} 房需要
     */
    public static Ticket alloc(String player, String visibility, String password)
            throws IOException, InterruptedException {
        return alloc(player, visibility, password, "");
    }

    /**
     * 房主取号（带房间可见性与房间名称）。
     *
     * @param visibility {@code private}（只靠房号加入，不进大厅）/ {@code public}（公开房）/
     *                   {@code password}（非公开密码房，需 4 位入房密码）
     * @param password   4 位数字入房密码，仅 {@code password} 房需要
     * @param title      大厅列表上显示的房间名称（默认取房主进的存档名，房主可改）
     */
    public static Ticket alloc(String player, String visibility, String password, String title)
            throws IOException, InterruptedException {
        requireConfigured();
        JSONObject body = new JSONObject();
        body.put("player", player == null ? "" : player);
        body.put("visibility", visibility == null || visibility.isBlank() ? "private" : visibility);
        if (password != null && !password.isBlank()) body.put("password", password);
        if (title != null && !title.isBlank()) body.put("title", title.trim());
        JSONObject r = post("/api/alloc", body);
        String shortCode = r.optString("short", "");
        String code = r.optString("code", "");
        if (shortCode.isBlank() || code.isBlank()) {
            throw new IOException("发号服务返回的数据不完整。");
        }
        if (!Terracotta.isRoomComplete(code)) {
            throw new IOException("发号服务给了一个陶瓦不认的房间码（" + code + "），请检查服务端版本。");
        }
        cachePut(shortCode, code);
        return new Ticket(shortCode, code, r.optLong("expires", 0));
    }

    /**
     * 把玩家输入换成一个完整房间码：6 位数字走服务器查表（失败时用本地缓存），
     * 16 位完整码原样返回。
     */
    public static String resolve(String input) throws IOException, InterruptedException {
        String raw = input == null ? "" : input.trim();
        if (!isShortCode(raw)) {
            String normalized = Terracotta.normalizeRoom(raw);
            if (!Terracotta.isRoomComplete(normalized)) {
                throw new IOException("房间号要么是 6 位数字，要么是 16 位完整码（U/XXXX-XXXX-XXXX-XXXX）。");
            }
            return normalized;
        }
        if (!configured()) {
            String cached = cacheGet(raw);
            if (!cached.isEmpty()) return cached;
            throw new IOException("6 位短号需要发号服务，但这台启动器把发号服务关了（设置 → 联机房间号）；让房主把完整码发给你。");
        }
        try {
            JSONObject r = get("/api/resolve?short=" + raw);
            String code = r.optString("code", "");
            if (code.isBlank() || !Terracotta.isRoomComplete(code)) {
                throw new IOException("这个房号在发号服务里查不到：可能房主已经关房，或者号码输错了。");
            }
            cachePut(raw, code);
            return code;
        } catch (IOException e) {
            String cached = cacheGet(raw);
            if (!cached.isEmpty()) return cached;
            throw e;
        }
    }

    /**
     * 解析玩家输入，同时拿到房主登记的游戏端口。
     *
     * <p>6 位短号走服务器查表；16 位完整码直接用，另外向服务器反查一次端口
     * （查不到不影响连接流程，只是会提示「房主没开局域网」）。</p>
     */
    public static Target target(String input) throws IOException, InterruptedException {
        String raw = input == null ? "" : input.trim();
        if (isShortCode(raw)) {
            if (!configured()) {
                throw new IOException("6 位短号需要发号服务，但这台启动器把发号服务关了"
                        + "（设置 → 联机房间号）；让房主把完整码发给你。");
            }
            JSONObject r = get("/api/resolve?short=" + raw);
            String code = r.optString("code", "");
            if (code.isBlank() || !Terracotta.isRoomComplete(code)) {
                throw new IOException("这个房号在发号服务里查不到：可能房主已经关房，或者号码输错了。");
            }
            cachePut(raw, code);
            return new Target(code, r.optInt("port", 0), r.optString("player", ""));
        }

        String normalized = Terracotta.normalizeRoom(raw);
        if (!Terracotta.isRoomComplete(normalized)) {
            throw new IOException("房间号要么是 6 位数字，要么是 16 位完整码（U/XXXX-XXXX-XXXX-XXXX）。");
        }
        int port = 0;
        String player = "";
        if (configured()) {
            try {
                JSONObject r = get("/api/resolve?code=" + java.net.URLEncoder.encode(normalized, StandardCharsets.UTF_8));
                port = r.optInt("port", 0);
                player = r.optString("player", "");
            } catch (Exception ignored) {
                // 端口只是锦上添花：查不到就让用户问房主
            }
        }
        return new Target(normalized, port, player);
    }

    /**
     * 拉取联机大厅房间列表：服务端只返回公开房与非公开密码房（私密房不在其中），
     * 且永远不下发入房密码。
     */
    public static java.util.List<RoomInfo> rooms() throws IOException, InterruptedException {
        if (!configured()) return java.util.List.of();
        JSONObject r = get("/api/rooms?limit=120");
        org.json.JSONArray arr = r.optJSONArray("rooms");
        if (arr == null) return java.util.List.of();
        java.util.List<RoomInfo> out = new java.util.ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String s = o.optString("id", "");
            if (s.isBlank()) s = o.optString("short", "");
            if (s.isBlank()) continue;
            out.add(new RoomInfo(s, o.optString("player", ""),
                    o.optString("visibility", "public"), o.optInt("port", 0),
                    o.optLong("expires", 0), o.optString("title", "")));
        }
        return out;
    }

    /**
     * 从大厅列表进入房间：公开房直接放行，密码房由服务端校验 4 位入房密码。
     *
     * <p>与搜索框输入房号直进（{@link #target(String)}）的区别：列表点击必须带密码，
     * 搜索框搜到的房号视为房主主动告知，直接解析、不再校验。</p>
     */
    public static Target enter(String shortCode, String password) throws IOException, InterruptedException {
        if (!configured()) {
            throw new IOException("发号服务已关闭（设置 → 联机房间号），无法从大厅进入房间。");
        }
        JSONObject body = new JSONObject();
        body.put("short", shortCode == null ? "" : shortCode.trim());
        body.put("password", password == null ? "" : password.trim());
        JSONObject r = post("/api/enter", body);
        String code = r.optString("code", "");
        if (code.isBlank() || !Terracotta.isRoomComplete(code)) {
            throw new IOException("这个房间的完整码无效，可能已被房主关闭。");
        }
        cachePut(shortCode, code);
        return new Target(code, r.optInt("port", 0), r.optString("player", ""));
    }

    /** 释放短号（房主点「断开联机」时调用）。 */
    public static void release(String shortCode) {
        stopHeartbeat();
        if (!configured() || shortCode == null || shortCode.isBlank()) return;
        try {
            JSONObject body = new JSONObject();
            body.put("short", shortCode);
            post("/api/release", body);
        } catch (Exception ignored) {
            // 释放失败无所谓，服务器会按时长的空闲心跳自动回收
        }
    }

    /**
     * 异步释放短号：给「断开联机」按钮用。
     *
     * <p>{@link #release(String)} 里的 {@code /api/release} 是同步 HTTP 请求，直接在 JavaFX 事件线程上
     * 调用会把界面冻住（网络慢时玩家体感就是「点了断开没反应」，还会顺手多戳几下）。这里先本地停心跳，
     * 请求交给守护线程去发，界面立刻就能回到主页。</p>
     */
    public static void releaseAsync(String shortCode) {
        stopHeartbeat();
        if (!configured() || shortCode == null || shortCode.isBlank()) return;
        final String s = shortCode;
        Thread t = new Thread(() -> release(s), "jwh-room-release");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 启动器退出前释放房号：房主关窗口后房间立刻从大厅消失，不用等心跳超时。
     *
     * <p>关闭窗口是同步流程，这里最多等 {@code waitMillis} 让请求发出去；发不出去也不影响退出，
     * 服务端还有心跳判活兜底（90 秒内没有心跳同样会从大厅摘掉）。</p>
     */
    public static void releaseOnExit(String shortCode, long waitMillis) {
        stopHeartbeat();
        if (!configured() || shortCode == null || shortCode.isBlank()) return;
        String s = shortCode.trim();
        Thread t = new Thread(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("short", s);
                post("/api/release", body);
            } catch (Exception ignored) {
            }
        }, "jwh-room-release-exit");
        t.setDaemon(true);
        t.start();
        try {
            t.join(Math.max(0L, waitMillis));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------- 心跳

    /**
     * 房主建房成功后开始续期：每 30 秒一次，服务器按 90 分钟无心跳回收。
     * 心跳里带上房主的游戏端口，房客解析短号时才能知道该连哪个端口。
     */
    public static synchronized void startHeartbeat(String shortCode) {
        startHeartbeat(shortCode, 0);
    }

    public static synchronized void startHeartbeat(String shortCode, int port) {
        stopHeartbeat();
        if (!configured() || shortCode == null || shortCode.isBlank()) return;
        beating = true;
        beatPort = port;
        String s = shortCode;
        beatShort = s;
        // 立刻上报一次。原来的实现进线程先 sleep 30 秒才发第一个心跳，房主这边明明已经
        // 扫到局域网端口，服务端却要等半分钟才知道，房客在大厅里就只能看到「房主正在准备房间」。
        beatNow(s);
        Thread t = new Thread(() -> {
            while (beating) {
                try {
                    Thread.sleep(BEAT_MS);
                } catch (InterruptedException e) {
                    return;
                }
                if (!beating) return;
                beatNow(s);
            }
        }, "jwh-room-beat");
        t.setDaemon(true);
        beater = t;
        t.start();
    }

    /**
     * 房主晚一点才开局域网时，补登记端口。
     *
     * <p>端口从「没有」变成「有」的这一刻必须马上告诉服务端，不能只改内存里的值等下一轮心跳：
     * 房客那边是按这个端口判断「能不能进」的，晚 30 秒就等于多让房客干等 30 秒。</p>
     */
    public static void updatePort(int port) {
        if (port <= 0 || port == beatPort) return;
        beatPort = port;
        if (!beating) return;
        final String s = beatShort;
        if (s == null || s.isBlank()) return;
        // 本方法在 JavaFX 事件线程上被调用，网络请求必须挪到后台，否则界面会卡住。
        Thread t = new Thread(() -> beatNow(s), "jwh-room-beat-port");
        t.setDaemon(true);
        t.start();
    }

    /** 发一次心跳（带当前端口）。失败只吞掉，交给下一轮。 */
    private static void beatNow(String shortCode) {
        if (!configured() || shortCode == null || shortCode.isBlank()) return;
        try {
            JSONObject body = new JSONObject();
            body.put("short", shortCode);
            int p = beatPort;
            if (p > 0) body.put("port", p);
            post("/api/beat", body);
        } catch (Exception ignored) {
            // 网络抖动不打断心跳，下一轮再试
        }
    }

    public static synchronized void stopHeartbeat() {
        beating = false;
        beatShort = "";
        Thread t = beater;
        if (t != null && t.isAlive()) t.interrupt();
        beater = null;
    }

    // ---------------------------------------------------------------- 在线成员

    /** 房间里的一名在线成员（服务端名单里的一条）。 */
    public static final class Member {
        public final String id;
        public final String player;
        /** MICROSOFT / LITTLESKIN / OFFLINE，由上报方按自己账号类型填。 */
        public final String kind;
        public final String avatar;
        public final boolean host;

        Member(String id, String player, String kind, String avatar, boolean host) {
            this.id = id == null ? "" : id;
            this.player = player == null ? "" : player;
            this.kind = kind == null ? "" : kind;
            this.avatar = avatar == null ? "" : avatar;
            this.host = host;
        }
    }

    /** 一次名单查询：成员（房主排第一）+ 最近进出记录（最新在前，已带 HH:mm 前缀）。 */
    public static final class Roster {
        public final java.util.List<Member> members;
        public final java.util.List<String> events;

        Roster(java.util.List<Member> members, java.util.List<String> events) {
            this.members = members;
            this.events = events;
        }

        public boolean isEmpty() {
            return members.isEmpty();
        }
    }

    /** 成员上报周期。服务端 MEMBER_STALE 取 45 秒，15 秒一次足够扛一次丢包。 */
    private static final long PRESENCE_MS = 15_000L;

    private static volatile boolean presencing;
    private static volatile String presenceCode = "";
    private static volatile String presenceMid = "";
    private static volatile String presencePlayer = "";
    private static volatile String presenceKind = "";
    private static volatile String presenceAvatar = "";
    private static volatile boolean presenceHost;
    private static volatile Thread presenceWorker;
    private static volatile Runnable kickedListener;
    private static volatile String clientId = "";

    // 服务端发的虚拟地址（10.144.144.x 里的 x）：进房时先报到拿到号，再去起内核。
    private static volatile String vipCode = "";
    private static volatile int vipNumber;
    private static volatile int vipPrefer;
    private static volatile CountDownLatch vipLatch;

    /**
     * 等房间后台把本机的虚拟地址发下来。
     *
     * <p>以前地址是客户端自己哈希出来的，两个人可能撞同一个号（252 个格子，约 1/252），撞上
     * 就等于一个房间里有俩 peer 抢同一个 IP，房主回包只认一条路由，两边轮流断线。现在改成
     * 报到时由服务端在同一间房内发唯一地址：撞了就换一个空位，客户端只是照着用。</p>
     *
     * @param code      完整房间码（必须和 {@link #startPresence} 报的是同一个）
     * @param timeoutMs 最多等多久；报到还没开始（界面还没调 startPresence）也会在这里等
     * @return 地址号；0 = 没拿到（没配发号服务 / 网络不通 / 房满），调用方退回本地固定值
     */
    public static int awaitVip(String code, long timeoutMs) {
        String c = canonical(code);
        if (c.isEmpty() || !configured()) return 0;
        long start = System.currentTimeMillis();
        long deadline = start + Math.max(500L, timeoutMs);
        // 报到线程是界面在 join 之后才拉起来的，可能比这里晚几毫秒；但要是根本没配上
        // 发号服务（或者界面压根没报到），不能干等满 timeout——1.5 秒没等到就放行退回本地值。
        long presenceDeadline = start + 1_500L;
        while (System.currentTimeMillis() < deadline) {
            CountDownLatch l = vipLatch;
            if (l != null && c.equals(vipCode)) {
                try {
                    if (l.await(Math.max(1L, deadline - System.currentTimeMillis()),
                            TimeUnit.MILLISECONDS)) break;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            } else {
                if (System.currentTimeMillis() > presenceDeadline) return 0;
                try {
                    Thread.sleep(40L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return c.equals(vipCode) ? vipNumber : 0;
    }

    /**
     * 本机启动器的稳定标识：同一台机器重进房间不会在名单里多出一张重复卡。
     * 写在配置目录的 client-id.txt 里，首次运行生成。
     */
    public static String clientId() {
        String id = clientId;
        if (!id.isEmpty()) return id;
        synchronized (RoomCodeService.class) {
            if (!clientId.isEmpty()) return clientId;
            Path p = ConfigManager.configPath().getParent().resolve("client-id.txt");
            try {
                if (Files.isRegularFile(p)) {
                    String s = Files.readString(p, StandardCharsets.UTF_8).trim();
                    if (!s.isEmpty()) {
                        clientId = s;
                        return s;
                    }
                }
                String s = java.util.UUID.randomUUID().toString().replace("-", "");
                Files.createDirectories(p.getParent());
                Files.writeString(p, s, StandardCharsets.UTF_8);
                clientId = s;
                return s;
            } catch (Exception e) {
                clientId = java.util.UUID.randomUUID().toString().replace("-", "");
                return clientId;
            }
        }
    }

    /** 自己被房主移出房间时回调（在后台线程触发，UI 自己切回 FX 线程再改界面）。 */
    public static void setKickedListener(Runnable r) {
        kickedListener = r;
    }

    /**
     * 开始在房间名单里报到：进房时调一次，之后每 15 秒续一次。
     *
     * <p>名单挂在完整房间码上（房客只拿得到完整码，不一定知道 6 位短号）。上报内容只有
     * 昵称、账号类型和头像地址三样，都是房内可见的信息，不上报任何凭据。</p>
     */
    public static synchronized void startPresence(String code, String player, String kind,
                                                  String avatar, boolean host) {
        startPresence(code, player, kind, avatar, host, 0);
    }

    /**
     * 开始在房间名单里报到，并把「想继续用哪个虚拟地址」一起交给服务端。
     *
     * @param preferVip 希望保留的地址号（{@code 10.144.144.<n>} 的 n）；0 表示随便发。
     *                  服务端会尽量满足，被同房的人占了就换一个空位再回来。
     */
    public static synchronized void startPresence(String code, String player, String kind,
                                                  String avatar, boolean host, int preferVip) {
        stopPresence();
        if (!configured()) return;
        String c = canonical(code);
        if (c.isEmpty()) return;
        presenceCode = c;
        presenceMid = clientId();
        presencePlayer = player == null || player.isBlank() ? "玩家" : player.trim();
        presenceKind = kind == null ? "" : kind;
        presenceAvatar = avatar != null && avatar.startsWith("http") ? avatar : "";
        presenceHost = host;
        vipPrefer = preferVip >= 3 && preferVip <= 254 ? preferVip : 0;
        vipNumber = 0;
        vipCode = c;
        vipLatch = new CountDownLatch(1);
        presencing = true;
        Thread t = new Thread(RoomCodeService::presenceLoop, "jwh-room-presence");
        t.setDaemon(true);
        presenceWorker = t;
        t.start();
    }

    /** 离开房间：立刻在名单里注销（后台发请求，不阻塞界面线程）。 */
    public static synchronized void stopPresence() {
        String c = presenceCode;
        String m = presenceMid;
        presencing = false;
        Thread t = presenceWorker;
        if (t != null && t.isAlive()) t.interrupt();
        presenceWorker = null;
        presenceCode = "";
        vipCode = "";
        vipNumber = 0;
        vipLatch = null;
        vipPrefer = 0;
        memberNames = java.util.List.of();
        if (c.isEmpty() || m.isEmpty() || !configured()) return;
        Thread bg = new Thread(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("code", c);
                body.put("mid", m);
                post("/api/members/leave", body);
            } catch (Exception ignored) {
                // 注销失败无所谓：服务端 45 秒没收到上报会自动摘掉
            }
        }, "jwh-room-presence-leave");
        bg.setDaemon(true);
        bg.start();
    }

    private static void presenceLoop() {
        while (presencing) {
            JSONObject body = new JSONObject();
            body.put("code", presenceCode);
            body.put("mid", presenceMid);
            body.put("player", presencePlayer);
            body.put("kind", presenceKind);
            body.put("avatar", presenceAvatar);
            body.put("host", presenceHost);
            // 想把上次那个虚拟地址继续用下去：服务端优先满足，被占了就换空位。
            if (vipPrefer > 0) body.put("vip", vipPrefer);
            try {
                JSONObject r = postAllow("/api/members/join", body);
                if (r.optBoolean("kicked", false)) {
                    presencing = false;
                    presenceCode = "";
                    Runnable cb = kickedListener;
                    if (cb != null) {
                        try {
                            cb.run();
                        } catch (Exception ignored) {
                        }
                    }
                    CountDownLatch l0 = vipLatch;
                    if (l0 != null) l0.countDown();
                    return;
                }
                int v = r.optInt("vip", 0);
                if (v >= 3 && v <= 254) {
                    vipNumber = v;
                    // 发号成功后固定用这个号续报，别让服务端每轮都重新挑（挑到别的号等于白换）。
                    vipPrefer = v;
                }
                // 顺手把这一屋子的人记下来：插件在房客端要靠它补玩家名（进服日志里没有已在线的人）
                refreshMemberNames(presenceCode);
            } catch (Exception ignored) {
                // 网络抖动不打断上报：下一轮再试
            }
            // 第一轮报完就放行等号的那个线程：拿到号（或明确拿不到）都好过干等。
            CountDownLatch l = vipLatch;
            if (l != null) l.countDown();
            if (!presencing) return;
            try {
                Thread.sleep(PRESENCE_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * 房主把「版本 + 加载器 + Mod 名称与版本号」清单传到房间后台。
     *
     * <p>房客进屋时不必跟房主机器直连，读这份清单就能按单下载同款环境；清单在服务端留 6 小时，
     * 房主退出后房客仍能看到「这间房原来要装什么」。</p>
     */
    public static void putEnv(String code, com.jwh.launcher.util.RoomEnv env, String player)
            throws IOException, InterruptedException {
        String c = canonical(code);
        if (c.isEmpty()) throw new IOException("房间码无效。");
        if (env == null) throw new IOException("没有可上传的环境清单。");
        JSONObject body = new JSONObject();
        body.put("code", c);
        body.put("player", player == null ? "" : player);
        body.put("env", env.toJson());
        post("/api/env", body);
    }

    /**
     * 房客读房间后台的环境清单。
     *
     * @return 清单；服务端没有（房主没共享 / 房主版本没上传）返回 {@code null}
     */
    public static com.jwh.launcher.util.RoomEnv envOf(String code) throws IOException, InterruptedException {
        String c = canonical(code);
        if (c.isEmpty()) return null;
        try {
            JSONObject r = get("/api/env?code=" + java.net.URLEncoder.encode(c, StandardCharsets.UTF_8));
            return com.jwh.launcher.util.RoomEnv.fromJson(r.optJSONObject("env"));
        } catch (StatusException e) {
            // 404 = 房主没共享，不当成网络故障
            return null;
        }
    }

    /** 拉一次房间在线名单。服务不可用时抛 IOException，由界面决定要不要退回「只有自己」。 */
    public static Roster members(String code) throws IOException, InterruptedException {        String c = canonical(code);
        if (!configured() || c.isEmpty()) return new Roster(java.util.List.of(), java.util.List.of());
        JSONObject r = get("/api/members?code=" + java.net.URLEncoder.encode(c, StandardCharsets.UTF_8));
        java.util.List<Member> out = new java.util.ArrayList<>();
        org.json.JSONArray arr = r.optJSONArray("members");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String mid = o.optString("mid", "");
                if (mid.isBlank()) continue;
                out.add(new Member(mid, o.optString("player", "玩家"), o.optString("kind", ""),
                        o.optString("avatar", ""), o.optInt("is_host", 0) == 1));
            }
        }
        java.util.List<String> events = new java.util.ArrayList<>();
        org.json.JSONArray ev = r.optJSONArray("events");
        if (ev != null) {
            for (int i = 0; i < ev.length(); i++) {
                JSONObject o = ev.optJSONObject(i);
                if (o == null) continue;
                String text = o.optString("text", "");
                if (text.isBlank()) continue;
                events.add(clock(o.optLong("ts", 0)) + " " + text);
            }
        }
        return new Roster(out, events);
    }

    /**
     * 最近一次拉到的房间在线成员昵称。
     *
     * <p>给「自动指令」插件补玩家名用：房客端的客户端不会为已经在线的人打 join 日志，
     * 只靠游戏日志那一栏永远是空的，而房间后台本来就知道这一屋子都有谁。</p>
     */
    private static volatile java.util.List<String> memberNames = java.util.List.of();

    /** 最近一次房间成员昵称（只读快照；不在房间里时是空表）。 */
    public static java.util.List<String> memberNames() {
        return memberNames;
    }

    /** 顺手把最近一次成员昵称记下来；失败就保持上一次的，不影响报到。 */
    private static void refreshMemberNames(String code) {
        try {
            Roster r = members(code);
            java.util.List<String> names = new java.util.ArrayList<>();
            for (Member m : r.members) {
                if (m == null || m.player == null) continue;
                String n = m.player.trim();
                if (!n.isEmpty()) names.add(n);
            }
            memberNames = names;
        } catch (Exception ignored) {
            // 网络抖动不影响房间本身
        }
    }

    /**
     * 房主把名单里的某名成员移出房间。
     *
     * <p>被移出方在下一次上报（≤15 秒）会被服务端挡回 {@code kicked}，启动器随即断开联机并回大厅。</p>
     */
    public static void kick(String code, String memberId) throws IOException, InterruptedException {
        String c = canonical(code);
        if (c.isEmpty()) throw new IOException("房间码无效。");
        if (memberId == null || memberId.isBlank()) throw new IOException("没有选中成员。");
        JSONObject body = new JSONObject();
        body.put("code", c);
        body.put("mid", memberId);
        body.put("host", presenceMid.isEmpty() ? clientId() : presenceMid);
        post("/api/members/kick", body);
    }

    // ---------------------------------------------------------------- 房间内换肤头像

    /** 一名成员在房间后台共享的皮肤：PNG 原始字节 + 服务端记录的上传时间（秒）。 */
    public static final class SharedSkin {
        public final byte[] png;
        public final long at;

        SharedSkin(byte[] png, long at) {
            this.png = png;
            this.at = at;
        }
    }

    /** 单张皮肤上限，和服务端保持一致（高清皮肤一般 10~60KB）。 */
    private static final int SKIN_MAX_BYTES = 96 * 1024;

    /** 本机最近一次上传的「房间 + 皮肤指纹」：一模一样就不重复传。 */
    private static volatile String skinPushedKey = "";

    /** 别人皮肤的短缓存：名单每 2.5 秒刷一次，不能每次都去拉一遍图。 */
    private static final java.util.Map<String, SharedSkin> SKIN_MEMO =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Long> SKIN_MEMO_AT =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 拉到「对方还没上传皮肤」时也记一下，但只记几秒，等对方传完就能立刻看到。 */
    private static final long SKIN_MISS_TTL_MS = 3_000L;
    private static final long SKIN_HIT_TTL_MS = 60_000L;

    /**
     * 把本机当前皮肤传到房间后台，房里其他人按「房间码 + 本机 id」读回来裁脸。
     *
     * <p>离线 / 皮肤站账号的皮肤只存在本机 {@code skins/<uuid>.png}，没有一个能分享的网址；
     * 名单里那个 avatar 字段只有 300 字符，塞不下 PNG。所以换肤头像必须单独走一条图片通道。</p>
     *
     * <p>失败只是「这批人看到默认头」，不影响房间本身，下次进房 / 换肤会自动重传。</p>
     */
    public static void publishLocalSkin(String code, Path skinFile) {
        String c = canonical(code);
        if (c.isEmpty() || !configured() || skinFile == null) return;
        byte[] png;
        try {
            if (!Files.isRegularFile(skinFile) || Files.size(skinFile) > SKIN_MAX_BYTES) return;
            png = Files.readAllBytes(skinFile);
        } catch (Exception e) {
            return;
        }
        if (png.length < 8) return;
        String key = c + "|" + png.length + "|" + Integer.toHexString(java.util.Arrays.hashCode(png));
        if (key.equals(skinPushedKey)) return;
        skinPushedKey = key;
        Thread t = new Thread(() -> {
            try {
                publishSkinAs(c, clientId(), skinFile);
            } catch (Exception e) {
                // 传失败：清掉指纹，下一次刷新会重试
                skinPushedKey = "";
            }
        }, "jwh-room-skin-push");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 把指定皮肤文件按指定成员 id 传到房间里。
     *
     * <p>正常链路走 {@link #publishLocalSkin}（成员 id 固定是本机）；这个重载给界面自检
     * 和多账号预览用——同一台机器就能模拟「房里几名成员各自换了皮肤」。</p>
     */
    public static void publishSkinAs(String code, String mid, Path skinFile)
            throws IOException, InterruptedException {
        String c = canonical(code);
        if (c.isEmpty()) throw new IOException("房间码无效。");
        if (!configured()) throw new IOException("发号服务未配置。");
        if (mid == null || mid.isBlank()) throw new IOException("缺少成员 id。");
        if (skinFile == null || !Files.isRegularFile(skinFile)) throw new IOException("皮肤文件不存在。");
        byte[] png = Files.readAllBytes(skinFile);
        if (png.length < 8) throw new IOException("皮肤文件为空。");
        if (png.length > SKIN_MAX_BYTES) throw new IOException("皮肤文件过大。");
        JSONObject body = new JSONObject();
        body.put("code", c);
        body.put("mid", mid);
        body.put("png", java.util.Base64.getEncoder().encodeToString(png));
        post("/api/skin", body);
    }

    /** 读某名成员在这间房里共享的皮肤；没共享返回 {@code null}（调用方回落默认头）。 */
    public static SharedSkin sharedSkin(String code, String mid) throws IOException, InterruptedException {
        String c = canonical(code);
        if (c.isEmpty() || !configured() || mid == null || mid.isBlank()) return null;
        String key = c + "|" + mid;
        Long at = SKIN_MEMO_AT.get(key);
        if (at != null) {
            SharedSkin memo = SKIN_MEMO.get(key);
            long ttl = memo == null ? SKIN_MISS_TTL_MS : SKIN_HIT_TTL_MS;
            if (System.currentTimeMillis() - at < ttl) return memo;
        }
        String path = "/api/skin?code=" + java.net.URLEncoder.encode(c, StandardCharsets.UTF_8)
                + "&mid=" + java.net.URLEncoder.encode(mid, StandardCharsets.UTF_8);
        SharedSkin got;
        try {
            got = getSkinBytes(base, path);
        } catch (IOException e) {
            String fb = LauncherConfig.FALLBACK_ROOM_SERVER;
            boolean canFallback = !(e instanceof StatusException)
                    && base.equalsIgnoreCase(LauncherConfig.DEFAULT_ROOM_SERVER)
                    && !fb.equalsIgnoreCase(base);
            if (!canFallback) throw e;
            got = getSkinBytes(fb, path);
            base = fb;
        }
        if (got == null) SKIN_MEMO.remove(key);
        else SKIN_MEMO.put(key, got);
        SKIN_MEMO_AT.put(key, System.currentTimeMillis());
        return got;
    }

    /** 单次拉取一张皮肤图；服务端说「没有」（404）返回 null，不当成网络故障。 */
    private static SharedSkin getSkinBytes(String host, String path) throws IOException, InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(host + path))
                        .timeout(Duration.ofSeconds(12))
                        .GET();
                if (!token.isEmpty()) b.header("X-Token", token);
                HttpResponse<byte[]> r = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
                if (r.statusCode() == 404) return null;
                if (r.statusCode() / 100 != 2) {
                    throw new StatusException("取皮肤失败（HTTP " + r.statusCode() + "）");
                }
                byte[] png = r.body();
                if (png == null || png.length < 8) return null;
                return new SharedSkin(png, r.headers().firstValueAsLong("x-skin-at").orElse(0L));
            } catch (IOException e) {
                last = e;
                if (attempt < 2) {
                    try {
                        Thread.sleep(400L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw ie;
                    }
                }
            }
        }
        throw last == null ? new IOException("取皮肤失败。") : last;
    }

    /** 房间内换肤头像的本地记忆清掉（换房间 / 重新进房时重新拉一遍）。 */
    public static void resetSkinCache() {
        SKIN_MEMO.clear();
        SKIN_MEMO_AT.clear();
        skinPushedKey = "";
    }

    private static String canonical(String code) {
        String raw = code == null ? "" : code.trim();
        if (raw.isEmpty()) return "";
        try {
            String n = Terracotta.normalizeRoom(raw);
            return Terracotta.isRoomComplete(n) ? n : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static String clock(long epochSecond) {
        try {
            return java.time.Instant.ofEpochSecond(epochSecond)
                    .atZone(java.time.ZoneId.systemDefault())
                    .toLocalTime()
                    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------------------------------------------------------- 本地缓存

    private static Path cachePath() {
        return ConfigManager.configPath().getParent().resolve("roomcache.json");
    }

    private static JSONObject cacheLoad() {
        try {
            Path p = cachePath();
            if (!Files.isRegularFile(p)) return new JSONObject();
            return new JSONObject(Files.readString(p, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void cachePut(String shortCode, String code) {
        try {
            JSONObject o = cacheLoad();
            o.put(shortCode, code);
            Path p = cachePath();
            Files.createDirectories(p.getParent());
            Files.writeString(p, o.toString(2), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    private static String cacheGet(String shortCode) {
        try {
            String v = cacheLoad().optString(shortCode, "");
            return Terracotta.isRoomComplete(v) ? v : "";
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------------------------------------------------------- HTTP

    private static void requireConfigured() throws IOException {
        if (!configured()) {
            throw new IOException("发号服务已关闭（设置 → 联机房间号 里填了 off），当前只能用陶瓦随机码。");
        }
    }

    private static JSONObject get(String path) throws IOException, InterruptedException {
        return call(path, null, true);
    }

    private static JSONObject post(String path, JSONObject body) throws IOException, InterruptedException {
        return call(path, body, false);
    }

    /**
     * 与 {@link #post} 相同，但 HTTP 非 2xx 也把响应体解析出来交给调用方。
     *
     * <p>成员上报要靠这个区分「服务端明确说被房主移出」（403 + kicked）和「网络抖了一下」：
     * 前者必须立刻断开联机，后者只要下一轮重报。</p>
     */
    private static JSONObject postAllow(String path, JSONObject body) throws IOException, InterruptedException {
        HttpResponse<String> r = CLIENT.send(build(base, path, body, false),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        String b = r.body() == null ? "" : r.body();
        try {
            return new JSONObject(b);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /**
     * 按当前基址发一次请求；内置地址连不上时自动退回裸域反代。
     *
     * <p>子域解析、证书、单机故障都可能让 {@code room.jwhl.top} 暂时不可达。裸域
     * {@code jwhl.top/api/*} 是同源反代，能顶上同一个后端，所以内置地址失败时退一次
     * 就能把「拿不到短号」降级成「换条路拿短号」；回退成功后本次运行一直用它，避免
     * 每个心跳都先撞一次超时。</p>
     */
    private static JSONObject call(String path, JSONObject body, boolean isGet)
            throws IOException, InterruptedException {
        String primary = base;
        try {
            return send(build(primary, path, body, isGet));
        } catch (IOException e) {
            String fb = LauncherConfig.FALLBACK_ROOM_SERVER;
            // 只有"压根没拿到响应"才换路；服务端已经明确回了 403/500，换基址也没用。
            boolean canFallback = !(e instanceof StatusException)
                    && primary.equalsIgnoreCase(LauncherConfig.DEFAULT_ROOM_SERVER)
                    && !fb.equalsIgnoreCase(primary);
            if (!canFallback) {
                throw e;
            }
            JSONObject r = send(build(fb, path, body, isGet));
            base = fb;
            return r;
        }
    }

    private static HttpRequest build(String host, String path, JSONObject body, boolean isGet) {
        String url = host + path;
        HttpRequest.Builder b;
        if (isGet) {
            b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .GET();
        } else {
            b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            body == null ? "{}" : body.toString(), StandardCharsets.UTF_8));
        }
        if (!token.isEmpty()) b.header("X-Token", token);
        return b.build();
    }

    private static JSONObject send(HttpRequest req) throws IOException, InterruptedException {
        HttpResponse<String> r = null;
        IOException last = null;
        // 传输层（连接超时/瞬时 IO 错误）自动重试；拿到响应后的业务错误不重试。
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                r = CLIENT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                break;
            } catch (IOException e) {
                last = e;
                if (attempt < MAX_ATTEMPTS) {
                    Thread.sleep(600L);
                }
            }
        }
        if (r == null) {
            throw new IOException("连不上发号服务器（" + base + "）：" + describe(last), last);
        }
        String body = r.body() == null ? "" : r.body();
        JSONObject o;
        try {
            o = new JSONObject(body);
        } catch (Exception e) {
            throw new IOException("发号服务返回了非 JSON 内容（HTTP " + r.statusCode() + "）。");
        }
        if (r.statusCode() / 100 != 2) {
            String err = o.optString("error", "");
            if (r.statusCode() == 403) err = "发号服务拒绝访问，口令（Token）不对。";
            if (err.isBlank()) err = "发号服务返回 HTTP " + r.statusCode();
            throw new StatusException(err);
        }
        if (!o.optBoolean("ok", false)) {
            throw new StatusException(o.optString("error", "发号服务返回失败。"));
        }
        return o;
    }

    /** 服务端明确回了错误（HTTP 非 2xx 或 ok=false）：换基址重试没有意义，直接上抛。 */
    private static final class StatusException extends IOException {
        StatusException(String msg) {
            super(msg);
        }
    }

    private static String describe(IOException e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        if (m.contains("Connection refused")) return "服务没启动或端口不对。";
        if (m.contains("timed out") || m.contains("Timeout")) return "连接超时，检查地址/端口/防火墙。";
        if (m.contains("UnknownHost") || m.contains("nodename")) return "域名解析失败。";
        return m.isBlank() ? "网络错误。" : m;
    }
}
