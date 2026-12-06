package com.jwh.autolan;

import java.io.File;

/** 临时诊断：打印某个类常量池里的全部方法引用。 */
public final class RefDump {

    public static void main(String[] args) throws Exception {
        File jar = new File(args[0]);
        String cls = args[1];
        try (ZipSource src = new ZipSource(jar)) {
            ClassFile cf = ClassFile.parse(src.bytes(cls));
            if (cf == null) {
                System.out.println("no class " + cls);
                return;
            }
            System.out.println("SELF=" + cf.name + " SUPER=" + cf.superName);
            for (ClassFile.Ref r : cf.methodRefs) {
                if (r.owner.contains("Minecraft") || "guo".equals(r.owner) || r.desc.endsWith(")Z") || r.desc.endsWith(")I")) {
                    System.out.println(r.owner + " :: " + r.name + " " + r.desc);
                }
            }
        }
    }
}
