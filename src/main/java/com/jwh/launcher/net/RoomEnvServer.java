package com.jwh.launcher.net;

import com.jwh.launcher.util.RoomEnv;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 房主端的「房间环境只读服务」：只开放两个路由，不开任何写入口。
 *
 * <pre>
 *   GET /env.json          房间环境描述（版本 / 加载器 / Mod 清单）
 *   GET /mods/&lt;文件名&gt;     按清单取 Mod 文件（只允许取清单里列出的文件）
 * </pre>
 *
 * <p>为什么不用发号服务中转：Mod 动辄几十上百 MB，走香港节点既慢又要存储；
 * 陶瓦建好通道后房客本来就能访问房主机（{@code 10.144.144.1}），直接在虚拟网里拉最快也最省。</p>
 *
 * <p>这里刻意手写 HTTP，不依赖 {@code com.sun.net.httpserver}：jpackage 打出来的运行时不保证带着
 * jdk.httpserver 模块，用内置 HttpServer 会在用户机器上 NoClassDefFoundError。手写只做 GET，
 * 不需要分块、不需要 keep-alive，足够稳。</p>
 */
public final class RoomEnvServer {

    /** 固定起始端口；被占用时往后顺延几个，房客端按同一段端口逐个探测。 */
    public static final int BASE_PORT = 25599;
    public static final int PORT_COUNT = 6;

    private static volatile ServerSocket socket;
    private static volatile ExecutorService pool;
    private static volatile RoomEnv env;
    private static volatile Path modsDir;
    private static volatile int port;
    private static volatile boolean running;
    /** 当前环境描述对应的实例名，用于避免状态刷新时反复重算全部 Mod 的 SHA-1。 */
    private static volatile String lastVersionId = "";
    /** 是否正在后台采集（Mod 多时算 SHA-1 要几秒，绝不能压在 JavaFX 线程上）。 */
    private static volatile boolean collecting;

    private RoomEnvServer() {
    }

    /** 状态刷新时调用：实例没变就直接复用上次采好的清单；采集放后台，不阻塞界面。 */
    public static void ensure(com.jwh.launcher.config.LauncherConfig config, String versionId) {
        if (versionId == null || versionId.isBlank()) return;
        if (running && versionId.equals(lastVersionId)) return;
        if (collecting) return;
        collecting = true;
        Thread t = new Thread(() -> {
            try {
                start(config, versionId);
            } finally {
                collecting = false;
            }
        }, "jwh-room-env-collect");
        t.setDaemon(true);
        t.start();
    }

    /** 房主点「开始游戏」时调用：强制重采，把刚装 / 刚删的 Mod 立刻反映给房客。 */
    public static void refreshEnvironment(com.jwh.launcher.config.LauncherConfig config, String versionId) {
        lastVersionId = "";
        ensure(config, versionId);
    }

    public static boolean running() {
        return running;
    }

    public static int port() {
        return port;
    }

    /**
     * 启动（幂等）：同一房间重复调用只更新环境描述，不重复占端口。
     *
     * @param versionId 房主当前要用来开房的实例
     */
    public static synchronized void start(com.jwh.launcher.config.LauncherConfig config, String versionId) {
        RoomEnv e;
        try {
            e = RoomEnv.of(config, versionId);
        } catch (Exception ex) {
            stop();
            return;
        }
        env = e;
        modsDir = config.gameDirFor(versionId).resolve("mods");
        lastVersionId = versionId == null ? "" : versionId;
        if (running) return; // 已经在跑，只换了环境描述
        for (int i = 0; i < PORT_COUNT; i++) {
            int p = BASE_PORT + i;
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress("0.0.0.0", p), 16);
                socket = ss;
                port = p;
                running = true;
                pool = Executors.newFixedThreadPool(4, r -> {
                    Thread t = new Thread(r, "jwh-room-env");
                    t.setDaemon(true);
                    return t;
                });
                Thread acc = new Thread(RoomEnvServer::acceptLoop, "jwh-room-env-acc");
                acc.setDaemon(true);
                acc.start();
                return;
            } catch (Exception ignored) {
                // 端口被占用：换下一个
            }
        }
        // 一个都占不到就不开服务，房客端会自动退回「询问房主」的提示
        stop();
    }

    public static synchronized void stop() {
        running = false;
        env = null;
        modsDir = null;
        port = 0;
        lastVersionId = "";
        ServerSocket ss = socket;
        socket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (Exception ignored) {
            }
        }
        ExecutorService p = pool;
        pool = null;
        if (p != null) p.shutdownNow();
    }

    private static void acceptLoop() {
        while (running) {
            ServerSocket ss = socket;
            if (ss == null) return;
            try {
                Socket s = ss.accept();
                s.setSoTimeout(15_000);
                ExecutorService p = pool;
                if (p == null) {
                    closeQuietly(s);
                    return;
                }
                p.execute(() -> handle(s));
            } catch (Exception e) {
                if (!running) return;
            }
        }
    }

    private static void handle(Socket s) {
        try (Socket sock = s) {
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII));
            String line = in.readLine();
            if (line == null) return;
            // 只读请求行，剩余头部丢弃（不需要任何头部信息）
            while (true) {
                String h = in.readLine();
                if (h == null || h.isEmpty()) break;
            }
            String[] parts = line.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String target = parts[1];
            if (!"GET".equals(method)) {
                sendError(sock, 405, "只读服务");
                return;
            }
            int q = target.indexOf('?');
            String path = q >= 0 ? target.substring(0, q) : target;

            if (path.equals("/env.json") || path.equals("/env")) {
                RoomEnv e = env;
                if (e == null) {
                    sendError(sock, 503, "环境还没准备好");
                    return;
                }
                byte[] body = e.toJson().toString().getBytes(StandardCharsets.UTF_8);
                send(sock, 200, "application/json; charset=utf-8", body, null);
                return;
            }
            if (path.startsWith("/mods/")) {
                String raw = path.substring("/mods/".length());
                String name;
                try {
                    name = URLDecoder.decode(raw, StandardCharsets.UTF_8);
                } catch (Exception ex) {
                    sendError(sock, 400, "文件名编码不对");
                    return;
                }
                // 只允许取清单里的文件：既防目录穿越，也防别人拿这个口子当任意文件服务器
                RoomEnv e = env;
                if (e == null) {
                    sendError(sock, 503, "环境还没准备好");
                    return;
                }
                RoomEnv.ModFile hit = null;
                for (RoomEnv.ModFile m : e.mods) {
                    if (m.name().equals(name)) {
                        hit = m;
                        break;
                    }
                }
                if (hit == null || name.contains("/") || name.contains("\\") || name.contains("..")) {
                    sendError(sock, 404, "不在房间清单里");
                    return;
                }
                Path f = modsDir == null ? null : modsDir.resolve(name);
                if (f == null || !Files.isRegularFile(f)) {
                    sendError(sock, 404, "房主本地也没有这个文件");
                    return;
                }
                long len = Files.size(f);
                try (OutputStream os = new BufferedOutputStream(sock.getOutputStream(), 64 * 1024)) {
                    String head = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: application/octet-stream\r\n"
                            + "Content-Length: " + len + "\r\n"
                            + "X-JWH-Room: 1\r\n"
                            + "X-JWH-File: " + urlEnc(hit.name()) + "\r\n"
                            + "Connection: close\r\n\r\n";
                    os.write(head.getBytes(StandardCharsets.US_ASCII));
                    try (InputStream is = Files.newInputStream(f)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                    }
                    os.flush();
                }
                return;
            }
            sendError(sock, 404, "没有这个接口");
        } catch (Exception ignored) {
            // 房客中途断开是常态，不关心
        }
    }

    private static void sendError(Socket s, int code, String msg) {
        try {
            byte[] body = ("{\"ok\":false,\"error\":\"" + msg + "\"}").getBytes(StandardCharsets.UTF_8);
            send(s, code, "application/json; charset=utf-8", body, null);
        } catch (Exception ignored) {
        }
    }

    private static void send(Socket s, int code, String type, byte[] body, String extraHead) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        sb.append("Content-Type: ").append(type).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("X-JWH-Room: 1\r\n");
        sb.append("Cache-Control: no-store\r\n");
        if (extraHead != null) sb.append(extraHead);
        sb.append("Connection: close\r\n\r\n");
        OutputStream os = s.getOutputStream();
        os.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        os.write(body);
        os.flush();
    }

    private static String reason(int code) {
        return switch (code) {
            case 200 -> "OK";
            case 400 -> "Bad Request";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 503 -> "Service Unavailable";
            default -> "Error";
        };
    }

    private static String urlEnc(String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (Exception ignored) {
        }
    }

    /** 供界面显示：房客该向哪个地址取（房主侧日志/提示用）。 */
    public static String guestHint() {
        return running ? "http://" + RelayService.HOST_IP + ":" + port : "";
    }
}
