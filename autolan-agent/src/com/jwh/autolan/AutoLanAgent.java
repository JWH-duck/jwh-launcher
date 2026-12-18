package com.jwh.autolan;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

/**
 * 房主自动开局域网。
 *
 * <p>由启动器以 {@code -javaagent:jwh-autolan.jar=...} 注入。对原版、Fabric、Quilt、Forge、
 * NeoForge 通用：识别全程走反射，不读 class 字节（Fabric 的类加载器不暴露 class 资源）。</p>
 *
 * <p>参数（分号分隔，均可省略）：</p>
 * <pre>
 *   allow=true|false   开局域网时是否允许作弊（默认 false）
 *   out=&lt;文件路径&gt;      把识别结果和端口写进该文件，供启动器读取
 * </pre>
 */
public final class AutoLanAgent {

    // 联机房间默认开指令：游客靠「不 op」限制，管理员靠 op 获得指令权限。
    // 若这里是 false，房主自己选的管理员也无法使用指令，权限分配就失效了。
    private static volatile boolean allowCommands = true;
    private static volatile Path outFile;
    private static int publishFails = 0;
    private static volatile String lastPublishErr = "";
    private static long lastRoleCheck = 0L;
    private static long lastCmdTry = 0L;
    private static String lastRoleText = null;
    private static long roleRetryUntil = 0L;
    private static long lastRoleLog = 0L;

    public static void premain(String args, Instrumentation inst) {
        parseArgs(args);
        log("agent loaded, args=" + (args == null ? "" : args));
        Thread t = new Thread(() -> loop(inst), "jwh-autolan");
        t.setDaemon(true);
        t.start();
    }

    public static void agentmain(String args, Instrumentation inst) {
        premain(args, inst);
    }

    private static void parseArgs(String args) {
        if (args == null || args.trim().isEmpty()) {
            return;
        }
        for (String kv : args.split(";")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = kv.substring(0, eq).trim();
            String v = kv.substring(eq + 1).trim();
            if ("allow".equalsIgnoreCase(k)) {
                allowCommands = Boolean.parseBoolean(v);
            } else if ("out".equalsIgnoreCase(k) && !v.trim().isEmpty()) {
                outFile = Paths.get(v);
            }
        }
    }

    private static void loop(Instrumentation inst) {
        ReflectDiscovery.Plan plan = null;
        long lastPlanTry = 0L;
        Object lastServer = null;
        int diagTries = 0;

        while (true) {
            try {
                Thread.sleep(700L);
            } catch (InterruptedException e) {
                return;
            }
            try {
                if (plan == null || !plan.ok()) {
                    if (System.currentTimeMillis() - lastPlanTry < 3000L) {
                        continue;
                    }
                    lastPlanTry = System.currentTimeMillis();
                    plan = ReflectDiscovery.build(inst);
                    if (plan.ok()) {
                        log("plan resolved: " + plan.describe());
                        emit("PLAN " + plan.describe() + "\n");
                    } else if (++diagTries % 4 == 1) {
                        // 认不出来时必须留证据：卡在哪一步、这一轮有多少候选类。
                        log("plan incomplete @" + plan.stage + " names=" + plan.nameCount
                                + " | " + plan.describe());
                    }
                    continue;
                }

                Object client = invoke(plan.clientGetter, null);
                if (client == null) {
                    continue;
                }
                Object server = invoke(plan.serverGetter, client);
                if (server == null) {
                    if (lastServer != null) {
                        log("left world, watching for next one");
                        lastServer = null;
                        emit("LEFT\n");
                    }
                    continue;
                }
                if (!plan.hasCommands() && System.currentTimeMillis() - lastCmdTry > 3000L) {
                    lastCmdTry = System.currentTimeMillis();
                    ReflectDiscovery.refreshCommands(plan);
                    log("command bridge retry: " + plan.cmdStage
                            + (plan.hasCommands() ? " ok" : ""));
                }
                if (server == lastServer) {
                    syncRoles(plan, server);
                    continue;
                }
                // 每换一个世界/重新进存档都重新开一次：房主退出存档再进来时服务器是另一个实例，
                // 旧实现用一个 published 标志挡住，第二次就再也不开了。
                lastServer = server;
                lastRoleText = null;
                roleRetryUntil = 0L;
                int port = pickPort();
                if (port <= 0) {
                    lastServer = null;
                    continue;
                }
                if (publish(plan, server, port)) {
                    publishFails = 0;
                    log("lan opened on port " + port);
                    emit("READY port=" + port + "\n");
                    System.out.println("[JWH-AutoLan] READY port=" + port);
                } else {
                    // 世界还在初始化（客户端连接尚未建好）时必然失败，这是正常过程，不是故障：
                    // 只在前几次留一行证据，后面静默重试，避免把游戏 stdout 刷成异常墙。
                    if (++publishFails <= 2) {
                        log("publish not ready yet, retry in 2s (world still starting) | " + lastPublishErr);
                    }
                    lastServer = null;
                    try {
                        Thread.sleep(2000L);
                    } catch (InterruptedException ignored) {
                    }
                }
            } catch (Throwable e) {
                log("tick error: " + e);
            }
        }
    }

    private static Object invoke(Method m, Object target) throws Exception {
        try {
            m.setAccessible(true);
        } catch (Throwable ignored) {
        }
        return m.invoke(target);
    }

    /** 角色表默认和 agent 日志同目录：roles.txt。 */
    private static Path roleFile() {
        if (outFile == null) return null;
        Path dir = outFile.getParent();
        return dir == null ? Paths.get("roles.txt") : dir.resolve("roles.txt");
    }

    /**
     * 房主身份同步：读 roles.txt（admin=名字 / guest=名字），用服务端控制台权限执行 op / deop。
     * 角色表一直保留，每 5 秒对账一次：这样房客晚进世界、或中途掉线重进，身份也能补上；
     * 只有名单变化或每 30 秒才写一条日志，避免刷屏。
     */
    private static void syncRoles(ReflectDiscovery.Plan plan, Object server) {
        long now = System.currentTimeMillis();
        if (now - lastRoleCheck < 5000L) return;
        lastRoleCheck = now;
        Path f = roleFile();
        if (f == null || !Files.exists(f)) return;
        String text;
        try {
            text = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return;
        }
        boolean changed = !text.equals(lastRoleText);
        lastRoleText = text;
        if (changed) {
            roleRetryUntil = now + 6000L;
            log("roles loaded: " + summarize(text));
        }
        if (!plan.hasCommands()) {
            if (changed) log("roles: command bridge unavailable, skip");
            return;
        }
        Object commands;
        Object source;
        try {
            commands = invoke(plan.commandsGetter, server);
            source = invoke(plan.sourceGetter, server);
        } catch (Throwable e) {
            log("roles: command source failed: " + e);
            return;
        }
        if (commands == null || source == null) {
            if (changed) log("roles: command source null, skip");
            return;
        }
        try {
            plan.perform.setAccessible(true);
        } catch (Throwable ignored) {
        }
        for (String line : text.split("\\R")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String role = line.substring(0, eq).trim();
            String name = line.substring(eq + 1).trim();
            if (!name.matches("[^\\s=]{1,16}")) continue;
            boolean admin = "admin".equalsIgnoreCase(role);
            String cmd = (admin ? "op " : "deop ") + name;
            try {
                Object r = plan.perform.invoke(commands, source, cmd);
                if (changed || now - lastRoleLog >= 30000L) {
                    log("role " + name + " -> " + (admin ? "admin" : "guest") + " | " + cmd + " => " + r);
                    lastRoleLog = now;
                }
            } catch (Throwable t) {
                // 单个名字失败（未进过服、档案没缓存等）不能拖累其他房客的身份同步。
                Throwable c = t.getCause() != null ? t.getCause() : t;
                log("role " + name + " failed: " + c);
            }
        }
    }

    private static String summarize(String text) {
        int admin = 0;
        int guest = 0;
        for (String line : text.split("\\R")) {
            if (line.startsWith("admin=")) admin++;
            else if (line.startsWith("guest=")) guest++;
        }
        return "admin=" + admin + ", guest=" + guest;
    }

    private static boolean publish(ReflectDiscovery.Plan plan, Object server, int port) {
        Object gameType = currentGameType(server, plan.gameTypeCls);
        try {
            plan.publish.setAccessible(true);
            Object r = plan.publish.invoke(server, gameType, allowCommands, port);
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            // 起步阶段（客户端还没连上集成服务器）必定抛一次 NPE，属于正常时序，
            // 异常原文留给外层按次数打印，这里不单独刷屏。
            lastPublishErr = String.valueOf(c);
            return false;
        }
    }

    /**
     * 取世界当前的游戏模式。优先按运行时真实类（IntegratedServer 常重写它）找无参返回 GameType 的方法，
     * 找不到才退回枚举第 0 个（SURVIVAL）。
     */
    private static Object currentGameType(Object server, Class<?> gameTypeCls) {
        for (Class<?> c = server.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            Method[] ms;
            try {
                ms = c.getDeclaredMethods();
            } catch (Throwable e) {
                continue;
            }
            for (Method m : ms) {
                if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers())) {
                    continue;
                }
                if (m.getReturnType() != gameTypeCls) {
                    continue;
                }
                try {
                    m.setAccessible(true);
                    Object v = m.invoke(server);
                    if (v != null) {
                        return v;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        Object[] consts = gameTypeCls.getEnumConstants();
        return consts != null && consts.length > 0 ? consts[0] : null;
    }

    /**
     * 优先占 25565 起的默认端口段：玩家和房客侧对「局域网默认端口」的预期都落在这里，
     * 占了随机高位端口虽然也能连，但排查和手工直连都别扭。段内全被占才退回随机端口。
     */
    private static int pickPort() {
        for (int p = 25565; p < 25565 + 12; p++) {
            try (ServerSocket s = new ServerSocket(p)) {
                s.setReuseAddress(true);
                return p;
            } catch (IOException busy) {
                // 被占就试下一个
            }
        }
        for (int i = 0; i < 8; i++) {
            try (ServerSocket s = new ServerSocket(0)) {
                s.setReuseAddress(true);
                return s.getLocalPort();
            } catch (IOException ignored) {
            }
        }
        return 0;
    }

    private static synchronized void emit(String text) {
        if (outFile == null) {
            return;
        }
        try {
            Path p = outFile;
            if (p.getParent() != null) {
                Files.createDirectories(p.getParent());
            }
            Files.write(p, text.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
        }
    }

    private static void log(String msg) {
        System.out.println("[JWH-AutoLan] " + msg);
        emit("LOG " + msg + "\n");
    }

    private AutoLanAgent() {
    }

    @SuppressWarnings("unused")
    private static Field unusedField() {
        return null;
    }
}
