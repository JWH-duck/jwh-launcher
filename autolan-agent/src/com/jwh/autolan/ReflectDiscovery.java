package com.jwh.autolan;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * 纯反射识别：只靠已经加载的 Class 对象的结构，不去读 class 字节。
 *
 * <p>为什么不用字节：Fabric 的类加载器不对外暴露 {@code /net/minecraft/xxx.class} 资源，
 * {@code Class#getResourceAsStream} 拿到 null，字节方案在整合包里一个类都认不出来
 * （真机实测：遍历到 24917 个类，publishCmd 一直是空的）。反射对原版、Fabric、Forge、
 * NeoForge 全部成立，因为加载器只改名字，不改结构。</p>
 *
 * <p>识别链：</p>
 * <pre>
 *   publish(GameType, boolean, int) : boolean    ← 参数 0 是枚举、参数 1 boolean、参数 2 int
 *     → 该方法所在类 = MinecraftServer
 *     → 参数 0 的类型 = GameType
 *   客户端主类：静态自引用字段 + java.io.File 字段 + 静态无参返回自身的方法
 *   服务器取用点：客户端类里无参、非静态、返回 MinecraftServer（或其子类）的方法
 * </pre>
 */
final class ReflectDiscovery {

    static final class Plan {
        Class<?> clientCls;
        Method clientGetter;
        Class<?> serverCls;
        Method serverGetter;
        Class<?> gameTypeCls;
        Method publish;
        Class<?> commandsCls;
        Method commandsGetter;
        Method sourceGetter;
        Method perform;

        int nameCount;
        int candCount;
        String stage = "?";
        String cmdStage = "?";
        List<Class<?>> loaded = new ArrayList<>();
        Instrumentation inst;

        boolean ok() {
            return publish != null && serverCls != null && gameTypeCls != null
                    && clientCls != null && clientGetter != null && serverGetter != null;
        }

        boolean hasCommands() {
            return commandsGetter != null && sourceGetter != null && perform != null;
        }

        String describe() {
            return "server=" + name(serverCls)
                    + " publish=" + name(serverCls) + "#" + (publish == null ? "-" : publish.getName())
                    + "(" + name(gameTypeCls) + ",Z,I)Z"
                    + " client=" + name(clientCls) + "#" + (clientGetter == null ? "-" : clientGetter.getName())
                    + " serverGetter=" + (serverGetter == null ? "-" : serverGetter.getName())
                    + " cmd=" + (hasCommands() ? perform.getName() : "-")
                    + "/" + cmdStage
                    + " cands=" + candCount;
        }

        private static String name(Class<?> c) {
            return c == null ? "-" : c.getName();
        }
    }

    private ReflectDiscovery() {
    }

    /**
     * 只扫「Minecraft 自己的类」：混淆原版类没有包名，intermediary / 官方名都在 {@code net.minecraft.}
     * 下面。整合包那两万多个 mod 类因此完全不参与反射，识别一次在一秒内完成。
     */
    static Plan build(Instrumentation inst) {
        Plan p = new Plan();
        p.inst = inst;
        if (inst == null) {
            return p;
        }
        Class<?>[] all = inst.getAllLoadedClasses();
        p.nameCount = all == null ? 0 : all.length;
        List<Class<?>> cands = new ArrayList<>();
        if (all != null) {
            for (Class<?> c : all) {
                if (c == null || c.isArray() || c.isPrimitive()) {
                    continue;
                }
                String n = c.getName();
                if (n.indexOf('.') < 0 || n.startsWith("net.minecraft.")) {
                    cands.add(c);
                }
            }
        }
        p.candCount = cands.size();
        p.loaded = cands;

        p.stage = "publish";
        findPublish(p, cands);
        if (p.publish == null) {
            return p;
        }
        p.stage = "client";
        findClient(p, cands);
        if (p.clientCls == null) {
            return p;
        }
        p.stage = "serverGetter";
        findServerGetter(p);
        p.stage = "commands";
        findCommands(p);
        p.stage = p.ok() ? "ok" : "serverGetter";
        return p;
    }

    /** {@code publishServer(GameType, boolean, int) : boolean}：参数形状足够唯一，不依赖方法名。 */
    private static void findPublish(Plan p, List<Class<?>> cands) {
        for (Class<?> c : cands) {
            Method[] ms;
            try {
                ms = c.getDeclaredMethods();
            } catch (Throwable e) {
                continue;
            }
            for (Method m : ms) {
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 3 || ps[1] != boolean.class || ps[2] != int.class
                        || m.getReturnType() != boolean.class || !ps[0].isEnum()) {
                    continue;
                }
                p.serverCls = c;
                p.gameTypeCls = ps[0];
                p.publish = m;
                return;
            }
        }
    }

    /** 客户端主类：静态自引用字段 + {@code java.io.File} 字段 + 静态无参取自身的方法。 */
    private static void findClient(Plan p, List<Class<?>> cands) {
        for (Class<?> c : cands) {
            if (c == p.serverCls) {
                continue;
            }
            Field[] fs;
            Method[] ms;
            try {
                fs = c.getDeclaredFields();
                ms = c.getDeclaredMethods();
            } catch (Throwable e) {
                continue;
            }
            boolean selfField = false;
            boolean fileField = false;
            for (Field f : fs) {
                if (Modifier.isStatic(f.getModifiers()) && f.getType() == c) {
                    selfField = true;
                } else if (f.getType() == File.class) {
                    fileField = true;
                }
            }
            if (!selfField || !fileField) {
                continue;
            }
            for (Method m : ms) {
                if (Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 0
                        && m.getReturnType() == c) {
                    p.clientCls = c;
                    p.clientGetter = m;
                    return;
                }
            }
        }
    }

    /** 客户端里取集成服务器的方法：无参、非静态、返回 MinecraftServer 或其子类。 */
    private static void findServerGetter(Plan p) {
        Method[] ms;
        try {
            ms = p.clientCls.getDeclaredMethods();
        } catch (Throwable e) {
            return;
        }
        for (Method m : ms) {
            if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            Class<?> r = m.getReturnType();
            if (r == p.serverCls || p.serverCls.isAssignableFrom(r)) {
                p.serverGetter = m;
                return;
            }
        }
    }

    /**
     * 命令桥：{@code server.getCommands()} 返回的对象上必有一个 {@code (源, String)->int} 的方法
     * （performCommand / performPrefixedCommand 都符合，任取一个即可）；源则是 server 上无参、
     * 返回该方法第一个参数类型的方法（createCommandSourceStack）。全部按签名找，不认方法名，
     * Fabric / Forge / NeoForge 的映射差异都不影响。
     */
    private static void findCommands(Plan p) {
        int noarg = 0;
        int perfHits = 0;
        String diag = "";
        for (Method m : methodsOf(p.serverCls)) {
            if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            noarg++;
            Class<?> r = m.getReturnType();
            Method perform = null;
            Class<?> srcGuess = null;
            for (Method pm : methodsOf(r)) {
                Class<?>[] ps = pm.getParameterTypes();
                if (ps.length == 2 && (ps[0] == String.class || ps[1] == String.class)) {
                    if (diag.length() < 700) {
                        diag += " " + ps[0].getSimpleName() + "," + ps[1].getSimpleName()
                                + "->" + pm.getReturnType().getSimpleName();
                    }
                }
                if (ps.length != 2 || pm.getReturnType() != int.class
                        || Modifier.isStatic(pm.getModifiers())) {
                    continue;
                }
                Class<?> srcCls;
                if (ps[1] == String.class) {
                    srcCls = ps[0];
                } else if (ps[0] == String.class) {
                    srcCls = ps[1];
                } else {
                    continue;
                }
                if (srcCls == String.class || srcCls.isPrimitive()) {
                    continue;
                }
                perform = pm;
                srcGuess = srcCls;
                break;
            }
            if (perform == null) {
                continue;
            }
            perfHits++;
            Class<?> srcCls = srcGuess;
            Method source = null;
            for (Method sm : methodsOf(p.serverCls)) {
                if (sm.getParameterCount() != 0 || Modifier.isStatic(sm.getModifiers())) {
                    continue;
                }
                Class<?> sr = sm.getReturnType();
                if (sr == srcCls || srcCls.isAssignableFrom(sr)) {
                    source = sm;
                    break;
                }
            }
            if (source == null) {
                p.cmdStage = "noSource perf=" + perfHits + " src=" + srcCls.getName();
                continue;
            }
            p.commandsCls = r;
            p.commandsGetter = m;
            p.sourceGetter = source;
            p.perform = perform;
            p.cmdStage = "ok";
            return;
        }
        if (findCommandsGlobal(p)) {
            p.cmdStage = "global ok";
            return;
        }
        if (findPrefixedCommand(p)) {
            p.cmdStage = "prefixed ok";
            return;
        }
        p.cmdStage = "noarg=" + noarg + " perf=" + perfHits + (diag.isEmpty() ? "" : " |" + diag);
    }

    /**
     * 兜底：服务器取 Commands 的入口不一定是无参 getter（有的映射把它放在字段里，或经调度器返回）。
     * 先收集服务器全部无参返回值类型，再全局扫「一个 String 参数 + 另一个类型 + 返回 int」的方法，
     * 只有另一个参数类型正好是服务器能产出的源类型、且服务器有方法返回该命令对象时才认。
     */
    /**
     * 1.21.11 起原版把入口改成 {@code performPrefixedCommand(CommandSourceStack,String):void}，
     * 不再有 (源, String)->int。这里按「类里有 CommandDispatcher 字段 / getter」认命令容器，
     * 再找 (源, String)->void 的方法。
     */
    private static boolean findPrefixedCommand(Plan p) {
        java.util.Set<Class<?>> rets = new java.util.HashSet<>();
        for (Method m : methodsOf(p.serverCls)) {
            if (m.getParameterCount() == 0 && !Modifier.isStatic(m.getModifiers())) {
                rets.add(m.getReturnType());
            }
        }
        Class<?>[] all = p.inst != null ? p.inst.getAllLoadedClasses()
                : p.loaded.toArray(new Class<?>[0]);
        if (all == null) return false;
        for (Class<?> c : all) {
            if (c == null || c.isArray() || c.isPrimitive()) continue;
            if (!hasDispatcher(c)) continue;
            for (Method pm : methodsOf(c)) {
                Class<?>[] ps = pm.getParameterTypes();
                if (ps.length != 2 || pm.getReturnType() != void.class
                        || Modifier.isStatic(pm.getModifiers())) continue;
                Class<?> src;
                if (ps[1] == String.class) src = ps[0];
                else if (ps[0] == String.class) src = ps[1];
                else continue;
                if (!rets.contains(src)) continue;
                Method getter = findNoArgReturning(p.serverCls, c);
                Method source = findNoArgReturning(p.serverCls, src);
                if (getter == null || source == null) continue;
                p.commandsCls = c;
                p.commandsGetter = getter;
                p.sourceGetter = source;
                p.perform = pm;
                return true;
            }
        }
        return false;
    }

    private static boolean hasDispatcher(Class<?> c) {
        try {
            for (Field f : c.getDeclaredFields()) {
                if ("com.mojang.brigadier.CommandDispatcher".equals(f.getType().getName())) return true;
            }
        } catch (Throwable ignored) {
        }
        for (Method m : methodsOf(c)) {
            if (m.getParameterCount() == 0
                    && "com.mojang.brigadier.CommandDispatcher".equals(m.getReturnType().getName())) {
                return true;
            }
        }
        return false;
    }

    private static Method findNoArgReturning(Class<?> owner, Class<?> want) {
        for (Method m : methodsOf(owner)) {
            if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers())) continue;
            Class<?> r = m.getReturnType();
            if (r == want || want.isAssignableFrom(r)) return m;
        }
        return null;
    }

    private static boolean findCommandsGlobal(Plan p) {
        java.util.Set<Class<?>> rets = new java.util.HashSet<>();
        for (Method m : methodsOf(p.serverCls)) {
            if (m.getParameterCount() == 0 && !Modifier.isStatic(m.getModifiers())) {
                rets.add(m.getReturnType());
            }
        }
        Class<?>[] all = p.inst != null ? p.inst.getAllLoadedClasses()
                : p.loaded.toArray(new Class<?>[0]);
        if (all == null) return false;
        for (Class<?> c : all) {
            if (c == null || c.isArray() || c.isPrimitive()) continue;
            String cn = c.getName();
            if (cn.indexOf('.') >= 0 && !cn.startsWith("net.minecraft.")) continue;
            for (Method pm : methodsOf(c)) {
                Class<?>[] ps = pm.getParameterTypes();
                if (ps.length != 2 || pm.getReturnType() != int.class
                        || Modifier.isStatic(pm.getModifiers())) {
                    continue;
                }
                Class<?> src;
                if (ps[1] == String.class) src = ps[0];
                else if (ps[0] == String.class) src = ps[1];
                else continue;
                if (!rets.contains(src)) continue;
                Method getter = null;
                for (Method sm : methodsOf(p.serverCls)) {
                    if (sm.getParameterCount() != 0 || Modifier.isStatic(sm.getModifiers())) continue;
                    Class<?> r = sm.getReturnType();
                    if (r == c || c.isAssignableFrom(r)) {
                        getter = sm;
                        break;
                    }
                }
                if (getter == null) continue;
                Method source = null;
                for (Method sm : methodsOf(p.serverCls)) {
                    if (sm.getParameterCount() != 0 || Modifier.isStatic(sm.getModifiers())) continue;
                    Class<?> r = sm.getReturnType();
                    if (r == src || src.isAssignableFrom(r)) {
                        source = sm;
                        break;
                    }
                }
                if (source == null) continue;
                p.commandsCls = c;
                p.commandsGetter = getter;
                p.sourceGetter = source;
                p.perform = pm;
                return true;
            }
        }
        return false;
    }

    /** 启动早期 Commands 类可能还没加载；世界起来后按需重扫一次。 */
    static void refreshCommands(Plan p) {
        if (p == null || p.serverCls == null) return;
        findCommands(p);
    }

    private static List<Method> methodsOf(Class<?> c) {
        List<Method> out = new ArrayList<>();
        if (c == null) {
            return out;
        }
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                for (Method m : k.getDeclaredMethods()) {
                    out.add(m);
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }
}
