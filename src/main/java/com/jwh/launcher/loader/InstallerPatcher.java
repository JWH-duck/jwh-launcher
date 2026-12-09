package com.jwh.launcher.loader;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 老 Forge / NeoForge 官方安装器补丁。
 *
 * <p>背景：官方安装器启动预热阶段会逐个解析 6 个域名并把 IP 打印到日志。
 * {@code DownloadUtils.getIps(host)} 在 {@code UnknownHostException} 时返回 {@code null}，
 * 而 {@code SimpleInstaller.main} 预热日志代码未判空直接 {@code .stream()}，触发 NPE，
 * 安装窗口在弹出之前就崩溃。国内网络下 {@code authserver.mojang.com} 常只返回 CNAME、
 * 末端无 A 记录，最容易踩中这条路径。
 *
 * <p>这里用 ASM 把 {@code getIps} 的失败分支改为返回 {@link java.util.Collections#emptyList()}，
 * 预热循环拿到空列表即可继续，其余方法与 jar 条目原样保留。补丁失败、安装器不含目标类、
 * 或补丁产物校验不过时，回退原始安装器 jar，不阻断安装流程。
 */
public final class InstallerPatcher {

    private static final String TARGET_CLASS = "net/minecraftforge/installer/DownloadUtils.class";

    /** NeoForge 官方 maven 主机在国内大面积不可达（实测 connect 直接失败），改写到官方 CDN。 */
    private static final String NF_HOST_OLD = "maven.neoforged.net";
    private static final String NF_HOST_NEW = "neoforged.forgecdn.net";

    /** 安装器里按 maven 坐标下载的清单文件：URL 全部硬编码在这两个 JSON 里。 */
    private static final String[] URL_JSON_ENTRIES = {"install_profile.json", "version.json"};

    /** 官方安装器带 JAR 签名；改写过的条目会让签名校验失败，必须连同摘要一起剥掉。 */
    private static final java.util.regex.Pattern SIGNATURE_FILE = java.util.regex.Pattern.compile(
            "^META-INF/(?:[^/]+\\.(?:SF|RSA|DSA|EC)|SIG-[^/]+)$",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private InstallerPatcher() {
    }

    /**
     * 返回应被拉起的安装器 jar：能补丁则返回补丁副本，否则返回原 jar。
     * 补丁副本与原 jar 同目录，文件名追加 {@code -jwhpatched}，并按原包修改时间幂等复用。
     */
    public static Path patch(Path installerJar) {
        try {
            if (!Files.isRegularFile(installerJar)) return installerJar;
            Map<String, byte[]> entries = readEntries(installerJar);
            boolean rewriteHost = containsInScanned(entries, NF_HOST_OLD);
            if (!entries.containsKey(TARGET_CLASS) && !rewriteHost) return installerJar;

            Path patched = installerJar.resolveSibling(
                    installerJar.getFileName().toString().replaceAll("\\.jar$", "") + "-jwhpatched.jar");

            // 幂等复用：副本已存在、体积正常、不比原包旧，且已是「去签名」的合法补丁包。
            // 旧版本补丁保留了 .SF/.RSA（会导致 SHA-384 digest error），这里判不过会自动重做。
            if (Files.isRegularFile(patched)
                    && Files.size(patched) > 100_000L
                    && Files.getLastModifiedTime(patched).toMillis()
                            >= Files.getLastModifiedTime(installerJar).toMillis()
                    && isPatchedUsable(patched)
                    && (!rewriteHost || !containsInJson(readEntries(patched), NF_HOST_OLD))) {
                return patched;
            }

            byte[] orig = entries.get(TARGET_CLASS);
            if (orig != null) {
                ClassReader cr = new ClassReader(orig);
                ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_FRAMES);
                cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                    @Override
                    public MethodVisitor visitMethod(int access, String name, String desc,
                                                     String sig, String[] ex) {
                        MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                        if ("getIps".equals(name)
                                && "(Ljava/lang/String;)Ljava/util/List;".equals(desc)) {
                            return new GetIpsVisitor(mv);
                        }
                        return mv;
                    }
                }, 0);
                entries.put(TARGET_CLASS, cw.toByteArray());
            }

            // NeoForge 下载源改写：官方 maven.neoforged.net 国内常直接连接失败（实测 15s 无响应），
            // 官方 CDN neoforged.forgecdn.net 是同一棵 maven 树（sha1 与清单逐字节一致，已实测），
            // 换掉主机名即可让安装器自己那套下载走通，不必逐个预热。
            if (rewriteHost) {
                for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                    String n = e.getKey();
                    if (n.endsWith(".class")) {
                        byte[] b = rewriteClassLdc(e.getValue(), NF_HOST_OLD, NF_HOST_NEW);
                        if (b != null) e.setValue(b);
                    } else if (isUrlJson(n)) {
                        e.setValue(rewriteText(e.getValue(), NF_HOST_OLD, NF_HOST_NEW));
                    }
                }
            }
            // 改了字节就必须去掉签名：否则 JVM 抛 SecurityException: SHA-384 digest error，
            // 安装器在创建窗口之前就退出（表现为"装 Forge 没反应/失败"）。
            byte[] mf = entries.get("META-INF/MANIFEST.MF");
            if (mf != null) {
                entries.put("META-INF/MANIFEST.MF", stripDigests(mf));
            }

            writeEntries(patched, entries);
            if (!isPatchedUsable(patched)) {
                Files.deleteIfExists(patched);
                return installerJar;
            }
            return patched;
        } catch (Exception e) {
            // 补丁是优化项，任何异常都回退原包，不能让补丁本身阻断安装。
            return installerJar;
        }
    }

    /** 扫描会被改写的条目（.class 与两份清单 json），判断包内是否还含目标字符串。 */
    private static boolean containsInScanned(Map<String, byte[]> entries, String needle) {
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            String n = e.getKey();
            if (!n.endsWith(".class") && !isUrlJson(n)) continue;
            // 仅做 ASCII 子串查找，按 ISO-8859-1 解码不会误判也不会抛
            if (new String(e.getValue(), java.nio.charset.StandardCharsets.ISO_8859_1)
                    .contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUrlJson(String name) {
        for (String s : URL_JSON_ENTRIES) {
            if (s.equals(name)) return true;
        }
        return false;
    }

    /**
     * 只查两份清单 JSON 是否还含旧主机。
     * 不能用「扫描全部 class 字节」判幂等：ASM 重写后旧字符串会作为孤儿常量留在常量池里
     * （LDC 已指向新值、不影响运行），按字节判断会永远判成「未改写」，每次安装都白重打一遍包。
     */
    private static boolean containsInJson(Map<String, byte[]> entries, String needle) {
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!isUrlJson(e.getKey())) continue;
            if (new String(e.getValue(), java.nio.charset.StandardCharsets.ISO_8859_1)
                    .contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] rewriteText(byte[] raw, String from, String to) {
        String text = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        if (!text.contains(from)) return raw;
        return text.replace(from, to).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 把类里所有含目标主机的 LDC 字符串常量替换掉；不含则返回 null（该条目原样保留）。 */
    private static byte[] rewriteClassLdc(byte[] raw, String from, String to) {
        if (!new String(raw, java.nio.charset.StandardCharsets.ISO_8859_1).contains(from)) return null;
        try {
            ClassReader cr = new ClassReader(raw);
            ClassWriter cw = new ClassWriter(cr, 0);
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc,
                                                 String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitLdcInsn(Object value) {
                            if (value instanceof String && ((String) value).contains(from)) {
                                super.visitLdcInsn(((String) value).replace(from, to));
                            } else {
                                super.visitLdcInsn(value);
                            }
                        }
                    };
                }
            }, 0);
            return cw.toByteArray();
        } catch (Exception e) {
            return null; // 单个类改写失败不连累其余条目，域名替换退化为只改 JSON
        }
    }

    private static Map<String, byte[]> readEntries(Path jar) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                // 签名块（.SF/.RSA/.DSA/.EC）一律丢弃：类被改写过，原签名必然对不上。
                if (SIGNATURE_FILE.matcher(e.getName()).matches()) continue;
                try (InputStream s = zf.getInputStream(e)) {
                    entries.put(e.getName(), s.readAllBytes());
                }
            }
        }
        return entries;
    }

    /** 去掉清单里的摘要属性（*-Digest / Digest-Manifest 等），避免残留自校验信息。 */
    private static byte[] stripDigests(byte[] manifest) {
        String text = new String(manifest, java.nio.charset.StandardCharsets.UTF_8);
        String[] lines = text.split("\r\n|\n|\r", -1);
        StringBuilder sb = new StringBuilder();
        boolean skip = false;
        for (String line : lines) {
            if (line.startsWith(" ") || line.startsWith("\t")) { // 属性续行
                if (!skip) sb.append(line).append("\r\n");
                continue;
            }
            skip = false;
            String t = line.trim();
            if (t.isEmpty()) {
                sb.append("\r\n");
                continue;
            }
            int colon = t.indexOf(':');
            String key = colon > 0 ? t.substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT) : "";
            if (key.endsWith("-digest") || key.equals("digest-manifest")
                    || key.equals("digest-manifest-main-attributes")) {
                skip = true;
                continue;
            }
            sb.append(line).append("\r\n");
        }
        return sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 补丁包是否可用：合法 zip、没有签名块、清单里没有残留摘要。 */
    private static boolean isPatchedUsable(Path p) {
        try (ZipFile zf = new ZipFile(p.toFile())) {
            boolean hasEntry = false;
            boolean hasTarget = false;
            String manifest = null;
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                hasEntry = true;
                String n = e.getName();
                if (SIGNATURE_FILE.matcher(n).matches()) return false;
                if (TARGET_CLASS.equals(n)) hasTarget = true;
                if ("META-INF/MANIFEST.MF".equalsIgnoreCase(n)) {
                    try (InputStream s = zf.getInputStream(e)) {
                        manifest = new String(s.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    }
                }
            }
            if (!hasEntry || !hasTarget || manifest == null) return false;
            return !manifest.toLowerCase(java.util.Locale.ROOT).contains("-digest");
        } catch (Exception e) {
            return false;
        }
    }

    private static void writeEntries(Path out, Map<String, byte[]> entries) throws Exception {
        try (ZipOutputStream zo = new ZipOutputStream(new FileOutputStream(out.toFile()))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zo.putNextEntry(new ZipEntry(e.getKey()));
                zo.write(e.getValue());
                zo.closeEntry();
            }
        }
    }

    /** 重写 getIps：解析成功返回 IP 列表，失败返回空列表（不再返回 null）。 */
    private static final class GetIpsVisitor extends MethodVisitor {
        GetIpsVisitor(MethodVisitor mv) {
            super(Opcodes.ASM9, mv);
        }

        // 丢弃原方法体，全部在 visitCode 里重新生成。
        @Override public void visitInsn(int op) {}
        @Override public void visitIntInsn(int op, int v) {}
        @Override public void visitVarInsn(int op, int slot) {}
        @Override public void visitTypeInsn(int op, String t) {}
        @Override public void visitFieldInsn(int op, String o, String n, String d) {}
        @Override public void visitMethodInsn(int op, String o, String n, String d, boolean itf) {}
        @Override public void visitInvokeDynamicInsn(String n, String d, Handle b, Object... a) {}
        @Override public void visitJumpInsn(int op, Label l) {}
        @Override public void visitLabel(Label l) {}
        @Override public void visitLdcInsn(Object v) {}
        @Override public void visitIincInsn(int slot, int inc) {}
        @Override public void visitTableSwitchInsn(int min, int max, Label d, Label... l) {}
        @Override public void visitLookupSwitchInsn(Label d, int[] k, Label... l) {}
        @Override public void visitMultiANewArrayInsn(String d, int n) {}
        @Override public void visitFrame(int t, int na, Object[] a, int nn, Object[] b) {}
        @Override public void visitTryCatchBlock(Label s, Label e, Label h, String t) {}
        @Override public void visitLocalVariable(String n, String d, String sig, Label s, Label e, int slot) {}
        @Override public void visitLineNumber(int l, Label s) {}
        @Override public void visitMaxs(int m, int n) {}
        @Override public void visitEnd() {}

        @Override
        public void visitCode() {
            mv.visitCode();
            Label tryStart = new Label(), tryEnd = new Label(), catchLabel = new Label();

            mv.visitLabel(tryStart);
            // InetAddress[] all = InetAddress.getAllByName(host);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/net/InetAddress", "getAllByName",
                    "(Ljava/lang/String;)[Ljava/net/InetAddress;", false);
            mv.visitVarInsn(Opcodes.ASTORE, 1);
            // List<String> out = new ArrayList<>();
            mv.visitTypeInsn(Opcodes.NEW, "java/util/ArrayList");
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "()V", false);
            mv.visitVarInsn(Opcodes.ASTORE, 2);
            // for (i = 0; i < all.length; i++) out.add(all[i].getHostAddress());
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitInsn(Opcodes.ARRAYLENGTH);
            mv.visitVarInsn(Opcodes.ISTORE, 3);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitVarInsn(Opcodes.ISTORE, 4);
            Label loop = new Label(), endLoop = new Label();
            mv.visitLabel(loop);
            mv.visitVarInsn(Opcodes.ILOAD, 4);
            mv.visitVarInsn(Opcodes.ILOAD, 3);
            mv.visitJumpInsn(Opcodes.IF_ICMPGE, endLoop);
            // 先压 receiver（List），再压参数（String）：invokeinterface 栈序要求。
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitVarInsn(Opcodes.ILOAD, 4);
            mv.visitInsn(Opcodes.AALOAD);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/net/InetAddress", "getHostAddress",
                    "()Ljava/lang/String;", false);
            mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "add",
                    "(Ljava/lang/Object;)Z", true);
            mv.visitInsn(Opcodes.POP);
            mv.visitIincInsn(4, 1);
            mv.visitJumpInsn(Opcodes.GOTO, loop);
            mv.visitLabel(endLoop);
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitLabel(tryEnd);

            // catch (UnknownHostException e) { return Collections.emptyList(); }
            mv.visitLabel(catchLabel);
            mv.visitVarInsn(Opcodes.ASTORE, 5);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/Collections", "emptyList",
                    "()Ljava/util/List;", false);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitTryCatchBlock(tryStart, tryEnd, catchLabel, "java/net/UnknownHostException");
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }
    }

    /** 安装器预热阶段会解析的 6 个域名（与官方 installer main 中的列表一致）。 */
    public static List<String> preflightHosts() {
        List<String> hosts = new ArrayList<>();
        hosts.add("files.minecraftforge.net");
        hosts.add("maven.minecraftforge.net");
        hosts.add("libraries.minecraft.net");
        hosts.add("launchermeta.mojang.com");
        hosts.add("piston-meta.mojang.com");
        hosts.add("authserver.mojang.com");
        return hosts;
    }
}
