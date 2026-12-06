package com.jwh.autolan;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * 在完全不依赖任何映射表的前提下，靠"字符串常量 + 结构特征"定位：
 * <pre>
 *   PublishCommand  →  MinecraftServer.publishServer(GameType, boolean, int)
 *                   →  MinecraftServer.isPublished() / getPort()
 *   Minecraft（客户端主类，静态自引用 + java.io.File 字段 + 静态取自身的方法）
 *                   →  取集成服务器实例的无参方法
 * </pre>
 * 原版、Fabric、Quilt、Forge、NeoForge 跑的都是同一份 Minecraft 字节码（加载器只改名字），
 * 所以同一套发现逻辑对全部加载器成立。
 */
final class Discovery {

    static final class Plan {
        String publishCmd;
        String serverClass;
        String publishName;
        String publishDesc;
        String isPublishedName;
        String getPortName;
        String gameTypeGetterName;
        String gameTypeGetterDesc;
        String gameTypeClass;
        String clientClass;
        String clientGetterName;
        String clientGetterDesc;
        String serverGetterName;
        String serverGetterDesc;

        boolean complete() {
            return publishCmd != null && serverClass != null && publishName != null
                    && clientClass != null && clientGetterName != null && serverGetterName != null;
        }

        String describe() {
            return "publishCmd=" + nz(publishCmd)
                    + "\nserverClass=" + nz(serverClass)
                    + "\npublish=" + nz(publishName) + nz(publishDesc)
                    + "\nisPublished=" + nz(isPublishedName)
                    + "\ngetPort=" + nz(getPortName)
                    + "\ngameType=" + nz(gameTypeClass)
                    + "\ngameTypeGetter=" + nz(gameTypeGetterName) + nz(gameTypeGetterDesc)
                    + "\nclientClass=" + nz(clientClass)
                    + "\nclientGetter=" + nz(clientGetterName) + nz(clientGetterDesc)
                    + "\nserverGetter=" + nz(serverGetterName) + nz(serverGetterDesc);
        }

        private static String nz(String s) {
            return s == null ? "-" : s;
        }
    }

    private final ClassSource src;
    private final Map<String, ClassFile> cache = new HashMap<>();
    private final Map<String, Boolean> subCache = new HashMap<>();

    private Discovery(ClassSource src) {
        this.src = src;
    }

    static Plan build(ClassSource src) {
        return new Discovery(src).run();
    }

    private ClassFile cf(String name) {
        if (name == null) {
            return null;
        }
        if (cache.containsKey(name)) {
            return cache.get(name);
        }
        ClassFile r = ClassFile.parse(src.bytes(name));
        cache.put(name, r);
        return r;
    }

    private Plan run() {
        Plan p = new Plan();
        findPublishCommand(p);
        if (p.publishCmd == null) {
            return p;
        }
        ClassFile pub = cf(p.publishCmd);
        if (pub == null) {
            return p;
        }
        for (ClassFile.Ref r : pub.methodRefs) {
            if (r.desc != null && r.desc.endsWith(")Z") && r.desc.contains(";ZI)")) {
                p.serverClass = r.owner;
                p.publishName = r.name;
                p.publishDesc = r.desc;
                break;
            }
        }
        if (p.serverClass == null) {
            return p;
        }
        for (ClassFile.Ref r : pub.methodRefs) {
            if (!related(r.owner, p.serverClass)) {
                continue;
            }
            if ("()Z".equals(r.desc) && p.isPublishedName == null) {
                p.isPublishedName = r.name;
            } else if ("()I".equals(r.desc) && p.getPortName == null) {
                p.getPortName = r.name;
            }
        }
        if (p.publishDesc != null) {
            int a = p.publishDesc.indexOf('(');
            int b = p.publishDesc.indexOf(';');
            if (a >= 0 && b > a + 2) {
                p.gameTypeClass = p.publishDesc.substring(a + 2, b);
            }
        }
        if (p.gameTypeClass != null) {
            String want = "()L" + p.gameTypeClass + ";";
            for (ClassFile.Ref r : pub.methodRefs) {
                if (want.equals(r.desc) && related(r.owner, p.serverClass)) {
                    p.gameTypeGetterName = r.name;
                    p.gameTypeGetterDesc = r.desc;
                    break;
                }
            }
        }
        findClient(p);
        if (p.clientClass != null) {
            findServerGetter(p);
        }
        return p;
    }

    private void findPublishCommand(Plan p) {
        Collection<String> names = src.names();
        for (String nm : names) {
            if (nm.indexOf('$') >= 0 || skip(nm)) {
                continue;
            }
            byte[] b = src.bytes(nm);
            if (b == null) {
                continue;
            }
            if (ClassFile.bytesContain(b, ClassFile.STR_PUBLISH_FAILED)
                    && ClassFile.bytesContain(b, ClassFile.STR_ALLOW_COMMANDS)) {
                p.publishCmd = nm;
                return;
            }
        }
    }

    private void findClient(Plan p) {
        for (String nm : src.names()) {
            if (nm.indexOf('$') >= 0 || skip(nm)) {
                continue;
            }
            byte[] b = src.bytes(nm);
            if (b == null || !ClassFile.bytesContain(b, "Ljava/io/File;")) {
                continue;
            }
            ClassFile c = cf(nm);
            if (c == null || c.name == null) {
                continue;
            }
            String self = "L" + c.name + ";";
            boolean selfStatic = false;
            boolean fileField = false;
            for (ClassFile.Member f : c.fields) {
                if (f.isStatic() && self.equals(f.desc)) {
                    selfStatic = true;
                }
                if ("Ljava/io/File;".equals(f.desc)) {
                    fileField = true;
                }
            }
            if (!selfStatic || !fileField) {
                continue;
            }
            for (ClassFile.Member m : c.methods) {
                if (m.isStatic() && ("()" + self).equals(m.desc)) {
                    p.clientClass = c.name;
                    p.clientGetterName = m.name;
                    p.clientGetterDesc = m.desc;
                    return;
                }
            }
        }
    }

    private void findServerGetter(Plan p) {
        ClassFile c = cf(p.clientClass);
        if (c == null) {
            return;
        }
        for (ClassFile.Member m : c.methods) {
            String d = m.desc;
            if (d == null || !d.startsWith("()L") || !d.endsWith(";")) {
                continue;
            }
            String ret = d.substring(3, d.length() - 1);
            if (isSubtype(ret, p.serverClass)) {
                p.serverGetterName = m.name;
                p.serverGetterDesc = d;
                return;
            }
        }
    }

    /** 同一个继承体系内即可：发布方法可能在子类重写，状态查询留在父类。 */
    private boolean related(String a, String b) {
        return a != null && b != null && (a.equals(b) || isSubtype(a, b) || isSubtype(b, a));
    }

    private boolean isSubtype(String sub, String sup) {        String key = sub + "->" + sup;
        Boolean hit = subCache.get(key);
        if (hit != null) {
            return hit;
        }
        String cur = sub;
        boolean ok = false;
        for (int guard = 0; cur != null && guard < 24; guard++) {
            if (cur.equals(sup)) {
                ok = true;
                break;
            }
            ClassFile c = cf(cur);
            cur = c == null ? null : c.superName;
        }
        subCache.put(key, ok);
        return ok;
    }

    private static boolean skip(String nm) {
        return nm.startsWith("java/") || nm.startsWith("javax/") || nm.startsWith("jdk/")
                || nm.startsWith("sun/") || nm.startsWith("com/sun/") || nm.startsWith("META-INF/")
                || nm.startsWith("org/lwjgl/") || nm.startsWith("com/mojang/blaze3d/");
    }
}
