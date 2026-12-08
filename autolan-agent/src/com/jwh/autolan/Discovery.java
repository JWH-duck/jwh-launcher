package com.jwh.autolan;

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
        /** 诊断用：这一轮扫了多少个候选类、停在哪一步。 */
        int nameCount;
        String stage = "?";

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
        p.nameCount = src.names().size();
        p.stage = "publishCmd";
        if (!findPublishCommand(p)) {
            return p;
        }
        ClassFile pub = cf(p.publishCmd);
        if (pub == null) {
            p.stage = "publishCmdBytesMissing";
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
            p.stage = "serverGetter";
            findServerGetter(p);
        }
        p.stage = p.complete() ? "ok" : "serverGetter";
        return p;
    }

    /**
     * 找 PublishCommand：光有两条字符串常量的类不止一个（服务器主类自己就带），
     * 所以候选必须能引出 {@code publishServer(GameType, boolean, int)} 才算命中，否则继续往下扫。
     */
    private boolean findPublishCommand(Plan p) {
        // 官方 / SRG / intermediary 映射下都有名字，先直接试一次，省掉整个包扫描。
        if (tryPublishCmd(p, "net/minecraft/server/commands/PublishCommand")) {
            return true;
        }
        for (String nm : src.names()) {
            if (nm.indexOf('$') >= 0 || skip(nm)) {
                continue;
            }
            if (tryPublishCmd(p, nm)) {
                return true;
            }
        }
        return false;
    }

    private boolean tryPublishCmd(Plan p, String nm) {
        byte[] b = src.bytes(nm);
        if (!looksLikePublishCommand(b)) {
            return false;
        }
        ClassFile c = cf(nm);
        if (c == null) {
            return false;
        }
        for (ClassFile.Ref r : c.methodRefs) {
            if (r.desc != null && r.desc.endsWith(")Z") && r.desc.contains(";ZI)")) {
                p.publishCmd = nm;
                p.serverClass = r.owner;
                p.publishName = r.name;
                p.publishDesc = r.desc;
                return true;
            }
        }
        return false;
    }

    private static boolean looksLikePublishCommand(byte[] b) {
        return b != null
                && ClassFile.bytesContain(b, ClassFile.STR_PUBLISH_FAILED)
                && ClassFile.bytesContain(b, ClassFile.STR_ALLOW_COMMANDS);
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

    /**
     * 只扫 Minecraft 自己的类。
     *
     * <p>同一个类在不同环境下的名字不一样：原版 jar 是混淆短名（没有包，例如 {@code gsc}），
     * Fabric 运行时是 intermediary（{@code net/minecraft/class_310}），Forge / NeoForge 是官方名
     * （{@code net/minecraft/server/commands/PublishCommand}）。三种都要放行。
     * 真正要挡掉的是整合包里成百上千个 mod 与前置库的类（{@code com/}、{@code org/}、{@code io/}、
     * {@code dev/}、{@code net/} 下的第三方包），逐个读它们的 class 字节，才是「进世界以后
     * 几分钟都不开局域网」的原因。</p>
     */
    private static boolean skip(String nm) {
        if (nm.startsWith("net/minecraft/")) {
            return false;                       // intermediary / 官方名 / SRG
        }
        if (nm.indexOf('/') < 0) {
            return false;                       // 混淆原版类：没有包名
        }
        if (nm.startsWith("com/mojang/")) {
            return nm.startsWith("com/mojang/blaze3d/");
        }
        return true;                            // 其余带包名的都是加载器 / mod / 前置库
    }
}
