package com.jwh.launcher.net;

import com.jwh.launcher.util.RoomEnv;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 房客端：向房主拉「房间环境」与 Mod 文件。
 *
 * <p>陶瓦通道建好后房客能直连房主虚拟网地址（{@link RelayService#HOST_IP}），
 * 房主的 {@link RoomEnvServer} 在这一小段端口里监听，这里逐个探测，第一个回的算数。</p>
 */
public final class RoomEnvClient {

    /** 一次探测结果：取文件的基地址 + 房主环境。 */
    public record Probe(String baseUrl, RoomEnv env) {
    }

    public interface Progress {
        void onBytes(long done, long total, String name);
    }

    private RoomEnvClient() {
    }

    /**
     * 探测房主的环境服务。
     *
     * @return 探到返回结果；房主没开服务 / 通道还没通返回 null（不抛异常，界面按 null 降级提示）
     */
    public static Probe probe(String hostIp, int timeoutMs) {
        for (int i = 0; i < RoomEnvServer.PORT_COUNT; i++) {
            int port = RoomEnvServer.BASE_PORT + i;
            try {
                String base = "http://" + hostIp + ":" + port;
                HttpURLConnection c = open(base + "/env.json", timeoutMs / 2, timeoutMs);
                try {
                    if (c.getResponseCode() != 200) continue;
                    if (!"1".equals(c.getHeaderField("X-JWH-Room"))) continue;
                    String text = readText(c);
                    JSONObject o = new JSONObject(text);
                    RoomEnv env = RoomEnv.fromJson(o);
                    if (env == null || env.mcVersion.isBlank()) continue;
                    return new Probe(base, env);
                } finally {
                    c.disconnect();
                }
            } catch (Exception ignored) {
                // 端口没开 / 不是我们的服务 / 超时：继续试下一个
            }
        }
        return null;
    }

    /**
     * 从房主取一个 Mod 文件到目标路径（先写 .part 再改名，断在半路不会留下半个 jar 被当成可用文件）。
     */
    public static void download(String baseUrl, RoomEnv.ModFile m, Path dst, Progress cb) throws IOException {
        Files.createDirectories(dst.getParent());
        Path part = dst.resolveSibling(dst.getFileName() + ".part");
        HttpURLConnection c = open(baseUrl + "/mods/" + URLEncoder.encode(m.name(), StandardCharsets.UTF_8),
                4000, 30 * 60 * 1000);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("房主那边没有这个文件（HTTP " + code + "）");
            long total = c.getContentLengthLong();
            if (total <= 0) total = m.size();
            long done = 0;
            try (InputStream in = c.getInputStream()) {
                Files.createDirectories(part.getParent());
                try (java.io.OutputStream out = Files.newOutputStream(part)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    long lastReport = 0;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        if (cb != null && (done - lastReport > 1024 * 1024 || done == total)) {
                            lastReport = done;
                            cb.onBytes(done, total, m.name());
                        }
                    }
                }
            }
            Files.move(part, dst, StandardCopyOption.REPLACE_EXISTING);
            if (cb != null) cb.onBytes(total, total, m.name());
        } finally {
            c.disconnect();
        }
    }

    /** 校验：房主给的文件大小与清单对不上就说明传输被截断了。 */
    public static boolean sizeOk(Path p, RoomEnv.ModFile m) {
        try {
            return m.size() <= 0 || Files.size(p) == m.size();
        } catch (Exception e) {
            return false;
        }
    }

    private static HttpURLConnection open(String url, int connectMs, int readMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) java.net.URI.create(url).toURL().openConnection();
        c.setConnectTimeout(test(connectMs));
        c.setReadTimeout(test(readMs));
        c.setUseCaches(false);
        c.setRequestProperty("Accept", "*/*");
        return c;
    }

    private static int test(int ms) {
        return ms < 200 ? 200 : ms;
    }

    private static String readText(HttpURLConnection c) throws IOException {
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 512 * 1024) break; // 环境描述不可能这么大，防对方乱塞
            }
            return bos.toString(StandardCharsets.UTF_8);
        }
    }
}
