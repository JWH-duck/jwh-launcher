import com.jwh.launcher.util.Http;

import java.nio.file.Files;
import java.nio.file.Path;

public final class DlProbe {
    public static void main(String[] a) throws Exception {
        String[] urls = {
                "https://edge.forgecdn.net/files/7854/442/appleskin-neoforge-mc1.21-3.0.9.jar",
                "https://mediafilez.forgecdn.net/files/7854/442/appleskin-neoforge-mc1.21-3.0.9.jar"
        };
        for (String u : urls) {
            Path dst = Files.createTempFile("dlprobe-", ".jar");
            long t0 = System.currentTimeMillis();
            boolean ok = Http.download(u, dst);
            long ms = System.currentTimeMillis() - t0;
            long size = Files.size(dst);
            System.out.println((ok ? "OK  " : "FAIL") + " size=" + size + " " + ms + "ms failure="
                    + Http.lastFailure() + " " + u);
            try {
                Files.deleteIfExists(dst);
            } catch (Exception ignored) {
            }
        }
    }
}
