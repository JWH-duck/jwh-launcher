package com.jwh.launcher.util;

import com.jwh.launcher.net.RelayService;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;

/**
 * 房主自动开局域网：把内置的 JVM agent 挂到游戏启动命令上。
 *
 * <p>agent 工作在 JVM 层，按“字符串常量 + 结构特征”定位发布入口，不依赖任何映射表，
 * 因此原版、Fabric、Quilt、Forge、NeoForge 共用同一份实现，加载器不需要额外 mod。
 *
 * <p>只在联机房间的房主模式下注入：普通单人启动保持原样，不会莫名其妙开出一个局域网端口。
 */
public final class AutoLanInject {

    /** classpath / 外置资源里的相对路径。 */
    private static final String RES = "autolan/jwh-autolan.jar";
    private static final String FILE = "jwh-autolan.jar";

    private AutoLanInject() {
    }

    /** 把内置 jar 释放到目录下，返回绝对路径。 */
    public static Path export(Path dir) throws IOException {
        Files.createDirectories(dir);
        Path out = dir.resolve(FILE).toAbsolutePath();
        try (InputStream in = Resources.open(RES)) {
            if (in == null) throw new IOException("程序内置的自动开局域网模块缺失：" + RES);
            Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
        }
        return out;
    }

    /**
     * 房主模式下追加 {@code -javaagent}；非房主启动不做任何改动。
     *
     * @param cmd       正在拼装的 java 命令
     * @param configDir 启动器配置目录（agent 与日志放这里）
     */
    public static void appendIfHosting(List<String> cmd, Path configDir) {
        if (cmd == null || configDir == null) return;
        if (!RelayService.isHostingRoom()) return;
        try {
            Path dir = configDir.resolve("autolan");
            Path jar = export(dir);
            Path log = dir.resolve("agent.log");
            // 每次启动游戏都清空：上一局残留的 READY 会让排障时误判成这一局已经开好了，
            // 文件也会随每局不断变长。
            try {
                Files.deleteIfExists(log);
            } catch (IOException ignored) {
            }
            cmd.add("-javaagent:" + jar + "=out=" + log);
        } catch (IOException e) {
            System.err.println("[JWH] 注入自动开局域网失败：" + e.getMessage());
        }
    }

    /** 房主身份表：和 agent 日志同目录，agent 每次轮询从这里读 admin / guest。 */
    public static Path rolesFile(Path configDir) {
        return configDir.resolve("autolan").resolve("roles.txt");
    }

    /** 把当前房间名单的身份写成 agent 可读的纯文本；内容没变就不落盘。 */
    public static synchronized void writeRoles(Map<String, String> roles) {
        Path f = rolesFile(com.jwh.launcher.config.ConfigManager.configPath().getParent());
        StringBuilder sb = new StringBuilder();
        if (roles != null) {
            for (Map.Entry<String, String> e : roles.entrySet()) {
                String name = e.getKey() == null ? "" : e.getKey().trim();
                if (!name.matches("[^\\s=]{1,16}")) continue;
                sb.append(com.jwh.launcher.util.RoomEnv.ROLE_ADMIN.equals(e.getValue())
                        ? "admin" : "guest").append('=').append(name).append('\n');
            }
        }
        try {
            Files.createDirectories(f.getParent());
            String text = sb.toString();
            if (Files.exists(f) && Files.readString(f, StandardCharsets.UTF_8).equals(text)) return;
            Path tmp = f.resolveSibling("roles.txt.tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            System.err.println("[JWH] 写入房间身份表失败：" + e.getMessage());
        }
    }
}
