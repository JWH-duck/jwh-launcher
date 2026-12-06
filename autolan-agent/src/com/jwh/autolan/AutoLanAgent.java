package com.jwh.autolan;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 房主自动开局域网。
 *
 * 由启动器以 -javaagent:jwh-autolan.jar=... 注入。对原版、Fabric、Quilt、Forge、NeoForge 通用，
 * 因为加载器只是给同一份 Minecraft 字节码换了名字，agent 按"结构 + 字符串常量"识别，
 * 不依赖任何映射表。
 *
 * 参数（分号分隔，均可省略）：
 *   allow=true|false   开局域网时是否允许作弊（默认 false）
 *   out=<文件路径>      把识别结果和端口写进该文件，供启动器读取
 */
public final class AutoLanAgent {

    private static volatile boolean allowCommands = false;
    private static volatile Path outFile;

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
        if (args == null || args.isBlank()) {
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
            } else if ("out".equalsIgnoreCase(k) && !v.isBlank()) {
                outFile = Path.of(v);
            }
        }
    }

    private static void loop(Instrumentation inst) {
        Discovery.Plan plan = null;
        long lastPlanTry = 0L;
        Object lastServer = null;
        boolean published = false;
        int publishedPort = 0;

        while (true) {
            try {
                Thread.sleep(700L);
            } catch (InterruptedException e) {
                return;
            }
            try {
                if (plan == null || !plan.complete()) {
                    if (System.currentTimeMillis() - lastPlanTry < 3000L) {
                        continue;
                    }
                    lastPlanTry = System.currentTimeMillis();
                    plan = Discovery.build(new InstSource(inst));
                    if (plan.complete()) {
                        log("plan resolved:\n" + plan.describe());
                        emit("PLAN\n" + plan.describe() + "\n");
                    }
                    continue;
                }
                Class<?> clientCls = loadedClass(inst, plan.clientClass);
                Class<?> serverCls = loadedClass(inst, plan.serverClass);
                if (clientCls == null || serverCls == null) {
                    continue;
                }
                Object client = clientCls.getMethod(plan.clientGetterName).invoke(null);
                if (client == null) {
                    continue;
                }
                Object server = clientCls.getMethod(plan.serverGetterName).invoke(client);
                if (server == null) {
                    if (lastServer != null) {
                        log("left world, watching for next one");
                        lastServer = null;
                        published = false;
                        publishedPort = 0;
                        emit("LEFT\n");
                    }
                    continue;
                }
                if (server == lastServer) {
                    continue;
                }
                lastServer = server;
                if (published) {
                    continue;
                }
                int already = alreadyPublishedPort(serverCls, server, plan);
                if (already > 0) {
                    published = true;
                    publishedPort = already;
                    log("lan already open on port " + already);
                    emit("READY port=" + already + "\n");
                    System.out.println("[JWH-AutoLan] READY port=" + already);
                    continue;
                }
                int port = pickPort();
                boolean ok = publish(serverCls, server, plan, port);
                if (ok) {
                    published = true;
                    publishedPort = port;
                    log("lan opened on port " + port);
                    emit("READY port=" + port + "\n");
                    System.out.println("[JWH-AutoLan] READY port=" + port);
                } else {
                    log("publish returned false, will retry");
                    lastServer = null;
                }
            } catch (Throwable e) {
                log("tick error: " + e);
            }
        }
    }

    /** 玩家自己已经开过局域网时，直接沿用它的端口，不重复发布。 */
    private static int alreadyPublishedPort(Class<?> serverCls, Object server, Discovery.Plan plan) {
        if (plan.isPublishedName == null || plan.getPortName == null) {
            return 0;
        }
        try {
            Method isPub = findMethod(serverCls, plan.isPublishedName);
            if (isPub == null) {
                return 0;
            }
            isPub.setAccessible(true);
            Object v = isPub.invoke(server);
            if (!Boolean.TRUE.equals(v)) {
                return 0;
            }
            Method gp = findMethod(serverCls, plan.getPortName);
            if (gp == null) {
                return 0;
            }
            gp.setAccessible(true);
            Object pv = gp.invoke(server);
            return pv instanceof Integer ? (Integer) pv : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean publish(Class<?> serverCls, Object server, Discovery.Plan plan, int port) {
        Class<?> gameTypeCls;
        try {
            gameTypeCls = Class.forName(plan.gameTypeClass.replace('/', '.'), false, serverCls.getClassLoader());
        } catch (Throwable e) {
            log("game type class not found: " + e);
            return false;
        }
        Object gameType = currentGameType(server, gameTypeCls);
        Method pub = findMethod(serverCls, plan.publishName, gameTypeCls, boolean.class, int.class);
        if (pub == null) {
            log("publish method not found");
            return false;
        }
        pub.setAccessible(true);
        final Throwable[] err = new Throwable[1];
        final boolean[] ok = new boolean[1];
        Runnable task = () -> {
            try {
                Object r = pub.invoke(server, gameType, allowCommands, port);
                ok[0] = Boolean.TRUE.equals(r);
            } catch (Throwable t) {
                err[0] = t;
            }
        };
        // 直接在 agent 线程发布：MinecraftServer.execute(Runnable) 在 Fabric/Forge 里是
        // 泛型桥接（实际参数类型是 RunnableTask），外部 Runnable 传进去会 ClassCastException，
        // 所以不走服务器线程派发，改为直接调用 + 失败重试（服务器还在初始化时会抛异常）。
        task.run();
        if (err[0] != null) {
            Throwable c = err[0].getCause() != null ? err[0].getCause() : err[0];
            log("publish threw: " + c);
            return false;
        }
        return ok[0];
    }

    /**
     * 取世界当前的游戏模式。优先按运行时真实类（IntegratedServer 常重写它）找无参返回 GameType 的方法，
     * 找不到才退回枚举第 0 个（SURVIVAL）。
     */
    private static Object currentGameType(Object server, Class<?> gameTypeCls) {
        for (Class<?> c = server.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            Method[] ms = c.getDeclaredMethods();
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

    /** 在类层次里按"名字 + 参数类型"找方法；name 为 null 时只按参数类型找。 */
    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        Class<?> c = cls;
        while (c != null) {
            for (Method m : c.getDeclaredMethods()) {
                if (name != null && !name.equals(m.getName())) {
                    continue;
                }
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != params.length) {
                    continue;
                }
                boolean match = true;
                for (int i = 0; i < ps.length; i++) {
                    if (!ps[i].equals(params[i])) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    return m;
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    /** 只找返回 void 的方法，避免误命中 submit() 之类同名参数的方法。 */
    private static Method findVoidMethod(Class<?> cls, Class<?>... params) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getReturnType() != void.class) {
                    continue;
                }
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != params.length) {
                    continue;
                }
                boolean match = true;
                for (int i = 0; i < ps.length; i++) {
                    if (!ps[i].equals(params[i])) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    return m;
                }
            }
        }
        return null;
    }

    private static int pickPort() {
        for (int i = 0; i < 8; i++) {
            try (ServerSocket s = new ServerSocket(0)) {
                s.setReuseAddress(true);
                return s.getLocalPort();
            } catch (IOException ignored) {
            }
        }
        return 0;
    }

    private static Class<?> loadedClass(Instrumentation inst, String internalName) {
        String fqn = internalName.replace('/', '.');
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c.getName().equals(fqn)) {
                return c;
            }
        }
        return null;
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
            Files.writeString(p, text, StandardCharsets.UTF_8,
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

    /** 未使用，避免编译器把 PrintStream 判为未引用。 */
    @SuppressWarnings("unused")
    private static PrintStream out() {
        return System.out;
    }

    @SuppressWarnings("unused")
    private static boolean isStatic(Method m) {
        return Modifier.isStatic(m.getModifiers());
    }

    @SuppressWarnings("unused")
    private static void touch(OutputStream os) {
    }
}
