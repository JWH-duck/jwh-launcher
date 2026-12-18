package com.jwh.autolan;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 离线自检入口：在不启动游戏的情况下，验证发现逻辑能在指定客户端 jar 上
 * 唯一认出 PublishCommand / MinecraftServer / 客户端主类 / 集成服务器取用点。
 *
 * 用法：java -cp <classes> com.jwh.autolan.OfflineProbe <client.jar> <out.txt>
 */
public final class OfflineProbe {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: OfflineProbe <client.jar> <out.txt>");
            System.exit(2);
        }
        File jar = new File(args[0]);
        Path out = Paths.get(args[1]);
        StringBuilder sb = new StringBuilder();
        sb.append("JAR=").append(jar.getAbsolutePath()).append('\n');
        sb.append("SIZE=").append(jar.length()).append('\n');
        long t0 = System.currentTimeMillis();
        Discovery.Plan plan;
        try (ZipSource src = new ZipSource(jar)) {
            plan = Discovery.build(src);
            sb.append("CLASSES=").append(((ZipSource) src).names().size()).append('\n');
        } catch (Exception e) {
            sb.append("ERROR=").append(e).append('\n');
            Files.write(out, sb.toString().getBytes(StandardCharsets.UTF_8));
            System.exit(1);
            return;
        }
        sb.append("ELAPSED_MS=").append(System.currentTimeMillis() - t0).append('\n');
        sb.append("--- PLAN ---\n").append(plan.describe()).append('\n');
        boolean ok = plan.complete()
                && plan.publishDesc != null
                && plan.publishDesc.endsWith(")Z")
                && plan.clientGetterName != null
                && plan.serverGetterName != null;
        sb.append("--- RESULT ---\n").append(ok ? "PASS" : "FAIL").append('\n');
        Files.write(out, sb.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println(sb);
        System.exit(ok ? 0 : 1);
    }
}
