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

        int nameCount;
        int candCount;
        String stage = "?";

        boolean ok() {
            return publish != null && serverCls != null && gameTypeCls != null
                    && clientCls != null && clientGetter != null && serverGetter != null;
        }

        String describe() {
            return "server=" + name(serverCls)
                    + " publish=" + name(serverCls) + "#" + (publish == null ? "-" : publish.getName())
                    + "(" + name(gameTypeCls) + ",Z,I)Z"
                    + " client=" + name(clientCls) + "#" + (clientGetter == null ? "-" : clientGetter.getName())
                    + " serverGetter=" + (serverGetter == null ? "-" : serverGetter.getName())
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
}
