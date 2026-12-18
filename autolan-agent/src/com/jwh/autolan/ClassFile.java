package com.jwh.autolan;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 极简 class 文件解析：只取常量池、父类、接口、字段表、方法表，以及常量池里的方法引用。
 * 目的是在不依赖任何映射表的前提下，按"结构 + 字符串常量"认出 Minecraft 的局域网发布入口。
 */
final class ClassFile {

    static final String STR_PUBLISH_FAILED = "commands.publish.failed";
    static final String STR_ALLOW_COMMANDS = "allowCommands";

    int access;
    String name;
    String superName;
    final List<String> interfaces = new ArrayList<>();
    final List<String> strings = new ArrayList<>();
    final List<Member> fields = new ArrayList<>();
    final List<Member> methods = new ArrayList<>();
    final List<Ref> methodRefs = new ArrayList<>();

    static final class Member {
        final int access;
        final String name;
        final String desc;

        Member(int access, String name, String desc) {
            this.access = access;
            this.name = name;
            this.desc = desc;
        }

        boolean isStatic() {
            return (access & 0x0008) != 0;
        }

        boolean isPublic() {
            return (access & 0x0001) != 0;
        }
    }

    static final class Ref {
        final String owner;
        final String name;
        final String desc;

        Ref(String owner, String name, String desc) {
            this.owner = owner;
            this.name = name;
            this.desc = desc;
        }
    }

    private ClassFile() {
    }

    static ClassFile parse(byte[] b) {
        if (b == null || b.length < 10 || (b[0] & 0xff) != 0xCA || (b[1] & 0xff) != 0xFE) {
            return null;
        }
        ClassFile cf = new ClassFile();
        int n = u2(b, 8);
        int i = 10;
        Object[] cp = new Object[n];
        int k = 1;
        while (k < n) {
            int tag = b[i++] & 0xff;
            switch (tag) {
                case 1: {
                    int len = u2(b, i);
                    i += 2;
                    String s = new String(b, i, len, StandardCharsets.UTF_8);
                    cp[k] = s;
                    cf.strings.add(s);
                    i += len;
                    break;
                }
                case 7:
                case 8:
                case 16:
                case 19:
                case 20: {
                    int idx = u2(b, i);
                    i += 2;
                    cp[k] = new int[]{tag, idx};
                    break;
                }
                case 15:
                    i += 3;
                    break;
                case 3:
                case 4:
                    i += 4;
                    break;
                case 5:
                case 6: {
                    i += 8;
                    k++;
                    break;
                }
                case 9:
                case 10:
                case 11:
                case 12:
                case 17:
                case 18: {
                    int a = u2(b, i);
                    int c = u2(b, i + 2);
                    i += 4;
                    cp[k] = new int[]{tag, a, c};
                    break;
                }
                default:
                    return null;
            }
            k++;
        }
        cf.access = u2(b, i);
        i += 2;
        int thisIdx = u2(b, i);
        i += 2;
        int superIdx = u2(b, i);
        i += 2;
        cf.name = className(cp, thisIdx);
        cf.superName = superIdx == 0 ? null : className(cp, superIdx);
        int ifc = u2(b, i);
        i += 2;
        for (int j = 0; j < ifc; j++) {
            cf.interfaces.add(className(cp, u2(b, i)));
            i += 2;
        }
        i = members(b, i, cp, cf.fields);
        i = members(b, i, cp, cf.methods);
        for (int q = 1; q < n; q++) {
            Object e = cp[q];
            if (!(e instanceof int[])) {
                continue;
            }
            int[] arr = (int[]) e;
            if (arr[0] != 10 && arr[0] != 11) {
                continue;
            }
            Object nte = cp[arr[2]];
            if (!(nte instanceof int[]) || ((int[]) nte)[0] != 12) {
                continue;
            }
            int[] nt = (int[]) nte;
            cf.methodRefs.add(new Ref(className(cp, arr[1]), str(cp, nt[1]), str(cp, nt[2])));
        }
        return cf;
    }

    private static int members(byte[] b, int i, Object[] cp, List<Member> out) {
        int cnt = u2(b, i);
        i += 2;
        for (int j = 0; j < cnt; j++) {
            int a = u2(b, i);
            int ni = u2(b, i + 2);
            int di = u2(b, i + 4);
            int an = u2(b, i + 6);
            i += 8;
            out.add(new Member(a, str(cp, ni), str(cp, di)));
            for (int q = 0; q < an; q++) {
                long len = u4(b, i + 2);
                i += 6 + (int) len;
            }
        }
        return i;
    }

    private static String className(Object[] cp, int idx) {
        if (idx <= 0 || idx >= cp.length) {
            return null;
        }
        Object e = cp[idx];
        if (!(e instanceof int[])) {
            return null;
        }
        int[] arr = (int[]) e;
        if (arr[0] != 7) {
            return null;
        }
        return str(cp, arr[1]);
    }

    private static String str(Object[] cp, int idx) {
        if (idx <= 0 || idx >= cp.length) {
            return null;
        }
        Object e = cp[idx];
        return e instanceof String ? (String) e : null;
    }

    private static int u2(byte[] b, int i) {
        return ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff);
    }

    private static long u4(byte[] b, int i) {
        return ((long) (b[i] & 0xff) << 24) | ((b[i + 1] & 0xff) << 16) | ((b[i + 2] & 0xff) << 8) | (b[i + 3] & 0xff);
    }

    static boolean bytesContain(byte[] haystack, String needle) {
        byte[] n = needle.getBytes(StandardCharsets.UTF_8);
        outer:
        for (int i = 0; i <= haystack.length - n.length; i++) {
            for (int j = 0; j < n.length; j++) {
                if (haystack[i + j] != n[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
