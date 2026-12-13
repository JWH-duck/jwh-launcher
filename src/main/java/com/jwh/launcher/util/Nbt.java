package com.jwh.launcher.util;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 极简 NBT 读写：只做启动器「复制模板 level.dat、改名字/种子/模式」需要的那部分。
 *
 * <p>不追求通用性，但要求「读进来再写回去」字节语义不变：类型、顺序、数组长度都原样保留，
 * 只改调用方点名的那几个标签。Minecraft 的 level.dat 是 gzip 包着的未命名 Compound，
 * 里面嵌套很深，任何一处类型写错都会让存档直接读不出来，所以这里不做结构假设。</p>
 */
public final class Nbt {

    private Nbt() {
    }

    public static final byte END = 0;
    public static final byte BYTE = 1;
    public static final byte SHORT = 2;
    public static final byte INT = 3;
    public static final byte LONG = 4;
    public static final byte FLOAT = 5;
    public static final byte DOUBLE = 6;
    public static final byte BYTE_ARRAY = 7;
    public static final byte STRING = 8;
    public static final byte LIST = 9;
    public static final byte COMPOUND = 10;
    public static final byte INT_ARRAY = 11;
    public static final byte LONG_ARRAY = 12;

    /** 一个标签：类型 + 名字 + 负载。Compound 的负载是 List&lt;Tag&gt;，List 的负载是 List&lt;Tag&gt;。 */
    public static final class Tag {
        public byte type;
        public String name;
        public Object value;

        Tag(byte type, String name, Object value) {
            this.type = type;
            this.name = name == null ? "" : name;
            this.value = value;
        }

        public List<Tag> children() {
            if (value instanceof List<?> l) {
                @SuppressWarnings("unchecked")
                List<Tag> out = (List<Tag>) l;
                return out;
            }
            return List.of();
        }

        public Tag child(String n) {
            for (Tag t : children()) {
                if (t.name.equals(n)) return t;
            }
            return null;
        }

        public String string(String def) {
            return value instanceof String s ? s : def;
        }

        public int integer(int def) {
            if (value instanceof Number n) return n.intValue();
            return def;
        }

        public long asLong(long def) {
            if (value instanceof Number n) return n.longValue();
            return def;
        }

        public byte asByte(byte def) {
            if (value instanceof Number n) return n.byteValue();
            return def;
        }
    }

    /** 从 gzip 文件读根 Compound。 */
    public static Tag readGzip(java.nio.file.Path file) throws IOException {
        try (InputStream fin = java.nio.file.Files.newInputStream(file);
             InputStream gin = new GZIPInputStream(new BufferedInputStream(fin))) {
            return read(gin);
        }
    }

    public static Tag read(InputStream raw) throws IOException {
        DataInputStream in = new DataInputStream(raw);
        byte type = in.readByte();
        if (type != COMPOUND) throw new IOException("level.dat 根标签不是 Compound（type=" + type + "）");
        String name = in.readUTF();
        return readPayload(in, type, name);
    }

    private static Tag readPayload(DataInputStream in, byte type, String name) throws IOException {
        switch (type) {
            case BYTE:
                return new Tag(type, name, in.readByte());
            case SHORT:
                return new Tag(type, name, in.readShort());
            case INT:
                return new Tag(type, name, in.readInt());
            case LONG:
                return new Tag(type, name, in.readLong());
            case FLOAT:
                return new Tag(type, name, in.readFloat());
            case DOUBLE:
                return new Tag(type, name, in.readDouble());
            case BYTE_ARRAY: {
                int len = in.readInt();
                if (len < 0 || len > 64 * 1024 * 1024) throw new IOException("ByteArray 长度异常：" + len);
                byte[] b = new byte[len];
                in.readFully(b);
                return new Tag(type, name, b);
            }
            case STRING:
                return new Tag(type, name, in.readUTF());
            case LIST: {
                byte elem = in.readByte();
                int len = in.readInt();
                if (len < 0 || len > 16 * 1024 * 1024) throw new IOException("List 长度异常：" + len);
                List<Tag> list = new ArrayList<>(Math.min(len, 64));
                for (int i = 0; i < len; i++) {
                    list.add(readPayload(in, elem, ""));
                }
                ListPayload lp = new ListPayload(elem, list);
                return new Tag(type, name, lp);
            }
            case COMPOUND: {
                List<Tag> list = new ArrayList<>();
                while (true) {
                    byte t = in.readByte();
                    if (t == END) break;
                    String n = in.readUTF();
                    list.add(readPayload(in, t, n));
                }
                return new Tag(type, name, list);
            }
            case INT_ARRAY: {
                int len = in.readInt();
                if (len < 0 || len > 16 * 1024 * 1024) throw new IOException("IntArray 长度异常：" + len);
                int[] arr = new int[len];
                for (int i = 0; i < len; i++) arr[i] = in.readInt();
                return new Tag(type, name, arr);
            }
            case LONG_ARRAY: {
                int len = in.readInt();
                if (len < 0 || len > 16 * 1024 * 1024) throw new IOException("LongArray 长度异常：" + len);
                long[] arr = new long[len];
                for (int i = 0; i < len; i++) arr[i] = in.readLong();
                return new Tag(type, name, arr);
            }
            default:
                throw new EOFException("未知 NBT 类型：" + type);
        }
    }

    /** List 的负载：元素类型 + 元素（元素无名字）。 */
    public static final class ListPayload {
        public final byte elemType;
        public final List<Tag> items;

        ListPayload(byte elemType, List<Tag> items) {
            this.elemType = elemType;
            this.items = items;
        }
    }

    /** 写回 gzip 文件（先用临时文件，成功后替换，避免写一半把模板弄坏）。 */
    public static void writeGzip(Tag root, java.nio.file.Path file) throws IOException {
        java.nio.file.Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (OutputStream fout = java.nio.file.Files.newOutputStream(tmp);
             OutputStream gout = new GZIPOutputStream(new BufferedOutputStream(fout))) {
            write(root, gout);
        }
        try {
            java.nio.file.Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            java.nio.file.Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static void write(Tag root, OutputStream raw) throws IOException {
        DataOutputStream out = new DataOutputStream(raw);
        out.writeByte(root.type);
        out.writeUTF(root.name);
        writePayload(out, root);
        out.flush();
    }

    private static void writePayload(DataOutputStream out, Tag tag) throws IOException {
        switch (tag.type) {
            case BYTE -> out.writeByte(((Number) tag.value).byteValue());
            case SHORT -> out.writeShort(((Number) tag.value).shortValue());
            case INT -> out.writeInt(((Number) tag.value).intValue());
            case LONG -> out.writeLong(((Number) tag.value).longValue());
            case FLOAT -> out.writeFloat(((Number) tag.value).floatValue());
            case DOUBLE -> out.writeDouble(((Number) tag.value).doubleValue());
            case BYTE_ARRAY -> {
                byte[] b = (byte[]) tag.value;
                out.writeInt(b.length);
                out.write(b);
            }
            case STRING -> out.writeUTF((String) tag.value);
            case LIST -> {
                ListPayload lp = (ListPayload) tag.value;
                out.writeByte(lp.elemType);
                out.writeInt(lp.items.size());
                for (Tag t : lp.items) writePayload(out, t);
            }
            case COMPOUND -> {
                for (Tag t : tag.children()) {
                    out.writeByte(t.type);
                    out.writeUTF(t.name);
                    writePayload(out, t);
                }
                out.writeByte(END);
            }
            case INT_ARRAY -> {
                int[] a = (int[]) tag.value;
                out.writeInt(a.length);
                for (int v : a) out.writeInt(v);
            }
            case LONG_ARRAY -> {
                long[] a = (long[]) tag.value;
                out.writeInt(a.length);
                for (long v : a) out.writeLong(v);
            }
            default -> throw new IOException("无法写出 NBT 类型：" + tag.type);
        }
    }

    // ------------------------------------------------------------ 便捷修改

    /** 取/建 Compound 子标签。 */
    public static Tag compound(Tag parent, String name) {
        Tag t = parent.child(name);
        if (t != null && t.type == COMPOUND) return t;
        Tag n = new Tag(COMPOUND, name, new ArrayList<Tag>());
        parent.children().add(n);
        return n;
    }

    public static void putString(Tag parent, String name, String value) {
        set(parent, new Tag(STRING, name, value == null ? "" : value));
    }

    public static void putInt(Tag parent, String name, int value) {
        set(parent, new Tag(INT, name, value));
    }

    public static void putLong(Tag parent, String name, long value) {
        set(parent, new Tag(LONG, name, value));
    }

    public static void putByte(Tag parent, String name, byte value) {
        set(parent, new Tag(BYTE, name, value));
    }

    public static void remove(Tag parent, String name) {
        parent.children().removeIf(t -> t.name.equals(name));
    }

    private static void set(Tag parent, Tag tag) {
        List<Tag> list = parent.children();
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).name.equals(tag.name)) {
                list.set(i, tag);
                return;
            }
        }
        list.add(tag);
    }

    /** 把 compound 里所有名为 seed 的 Long 标签改掉（WorldGenSettings 与各维度 biome_source 都会带）。 */
    public static int replaceAllLong(Tag tag, String name, long value) {
        int n = 0;
        if (tag.type == COMPOUND) {
            for (Tag t : tag.children()) {
                if (t.name.equals(name) && t.type == LONG) {
                    t.value = value;
                    n++;
                } else {
                    n += replaceAllLong(t, name, value);
                }
            }
        } else if (tag.type == LIST) {
            for (Tag t : tag.children()) n += replaceAllLong(t, name, value);
        }
        return n;
    }

    /** 读取模板 level.dat 里的 Data 节点；没有就报错，别拿半个存档去启动。 */
    public static Tag dataOf(Tag root) throws IOException {
        Tag data = root.child("Data");
        if (data == null || data.type != COMPOUND) throw new IOException("level.dat 缺少 Data 节点");
        return data;
    }

    /** 给外部看的一行：Data/Version/Name，便于日志确认版本。 */
    public static String versionName(Tag root) {
        Tag data = root.child("Data");
        if (data == null) return "";
        Tag v = data.child("Version");
        if (v == null) return "";
        Tag name = v.child("Name");
        return name == null ? "" : name.string("");
    }

    /** level.dat 里的名字（游戏内存档列表显示的那个）。 */
    public static String levelName(Tag root) {
        Tag data = root.child("Data");
        if (data == null) return "";
        Tag name = data.child("LevelName");
        return name == null ? "" : name.string("");
    }

    static {
        // 保证字符串按 NBT 的「modified UTF-8」写：DataOutputStream.writeUTF 用的就是这套，
        // 这里显式引用一下常量，避免有人误以为改成了 StandardCharsets.UTF_8。
        java.util.Objects.requireNonNull(StandardCharsets.UTF_8);
    }
}
