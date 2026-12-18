package com.jwh.launcher.util;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * 整合包导入工具：把拖入的整合包压缩包（.zip / .jar / .mrpack）解压、
 * 识别目录结构、合并复制到游戏目录。压缩包拖到启动器即可导入。
 * 解压与合并都做了路径穿越防护（拒绝 ../ 与绝对路径条目）。
 */
public final class ModpackImporter {

    /** 解压 zip 到目标目录（防路径穿越：拒绝 ../ 与绝对路径条目）。 */
    public static void unzip(Path zip, Path target) throws Exception {
        try (ZipInputStream zin = new ZipInputStream(new BufferedInputStream(Files.newInputStream(zip)))) {
            ZipEntry en;
            while ((en = zin.getNextEntry()) != null) {
                Path out = target.resolve(en.getName()).normalize();
                if (!out.startsWith(target)) {
                    throw new IOException("整合包内含非法路径条目：" + en.getName());
                }
                if (en.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    Files.copy(zin, out, StandardCopyOption.REPLACE_EXISTING);
                }
                zin.closeEntry();
            }
        }
    }

    /** 剥掉单层包裹目录（整合包常见：整个包套在一个文件夹里）。 */
    public static Path detectRoot(Path tmp) throws Exception {
        try (var s = Files.list(tmp)) {
            List<Path> all = s.toList();
            List<Path> dirs = all.stream().filter(Files::isDirectory).toList();
            List<Path> files = all.stream().filter(Files::isRegularFile).toList();
            if (dirs.size() == 1 && files.isEmpty()) {
                Path inner = dirs.get(0);
                try (var s2 = Files.list(inner)) {
                    if (s2.findAny().isPresent()) return inner;
                }
            }
        }
        return tmp;
    }

    /** 压缩包内是否含 Modrinth 清单 modrinth.index.json（兼容单层包裹目录）；非 zip / 损坏返回 false。 */
    public static boolean looksLikeMrpack(Path file) {
        return hasEntrySuffix(file, "modrinth.index.json");
    }

    /** 压缩包内是否含 CurseForge 清单 manifest.json（兼容单层包裹目录）；非 zip / 损坏返回 false。 */
    public static boolean looksLikeCurseForge(Path file) {
        return hasEntrySuffix(file, "manifest.json");
    }

    /** 遍历中央目录，找名称等于或以 {@code /suffix} 结尾的条目；只读目录不读文件内容，大包也很快。 */
    private static boolean hasEntrySuffix(Path file, String suffix) {
        if (file == null || !(Files.isRegularFile(file) || Files.isDirectory(file))) return false;
        try {
            for (String n : Archive.list(file)) {
                if (n.equals(suffix) || n.endsWith("/" + suffix)) return true;
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    /**
     * 整合包形态，对应业界七类打包方式。
     *
     * <p>判定不看后缀，只看包内清单文件，按优先级命中即停（根目录优先，其次唯一的包裹层目录）。</p>
     */
    public enum PackType {
        /** CurseForge：manifest.json（不含 addons），内容靠 projectID/fileID 从官方 API 下载。 */
        CURSEFORGE,
        /** HMCL：modpack.json，现成文件在 minecraft/ 下。 */
        HMCL,
        /** MultiMC / Prism：mmc-pack.json + instance.cfg，内容在 minecraft/ 下。 */
        MMC,
        /** MCBBS：mcbbs.packmeta，或带 addons 字段的 manifest.json。 */
        MCBBS,
        /** Modrinth：modrinth.index.json。 */
        MODRINTH,
        /** 带启动器的整合包：内层还有 modpack.zip / modpack.mrpack。 */
        LAUNCHER_BUNDLE,
        /** 兜底：整包就是 .minecraft 目录结构（versions / mods / config / libraries）。 */
        COMPRESS,
        /** 无法识别。 */
        UNKNOWN
    }

    /**
     * 判型结果。
     *
     * @param type       形态
     * @param basePrefix 清单所在目录相对压缩包根的前缀（"" = 根，"包名/" = 套了一层文件夹）
     */
    public record Detection(PackType type, String basePrefix) {
        public boolean known() {
            return type != PackType.UNKNOWN;
        }
    }

    /**
     * 判定整合包形态。只看条目清单 + 必要时读 manifest.json 内容，不解压全部文件。
     *
     * <p>容器不限 zip：.7z / .rar 由 {@link Archive} 统一读取。清单不要求恰好在根：
     * 允许包内 0~2 层目录（例如 {@code 包名/minecraft/modpack.json}），按浅到深试用。</p>
     */
    public static Detection detect(Path file) {
        if (file == null || !(Files.isRegularFile(file) || Files.isDirectory(file))) {
            return new Detection(PackType.UNKNOWN, "");
        }
        List<String> names;
        try {
            names = Archive.list(file);
        } catch (Exception e) {
            return new Detection(PackType.UNKNOWN, "");
        }
        String wrap = wrapPrefix(names);
        List<String> bases = candidateBases(names, wrap);
        for (String base : bases) {
            if (names.contains(base + "mcbbs.packmeta")) return new Detection(PackType.MCBBS, base);
            if (names.contains(base + "mmc-pack.json")) return new Detection(PackType.MMC, base);
            if (names.contains(base + "modrinth.index.json")) return new Detection(PackType.MODRINTH, base);
            if (names.contains(base + "manifest.json")) {
                // 只有 addons 是「带 game 的对象」才算 MCBBS 变体。
                // 写成 "addons": [] / {} 的包（部分手动打包、二次转包的整合包）以前会被判成 MCBBS，
                // 然后在 MCBBS 分支里因为取不到 addons.game 直接失败；这类包按 CurseForge 解析才对。
                org.json.JSONObject mf = readJsonEntry(file, base + "manifest.json");
                org.json.JSONObject addons = mf == null ? null : mf.optJSONObject("addons");
                if (addons != null && !addons.optString("game", "").isBlank()) {
                    return new Detection(PackType.MCBBS, base);
                }
                return new Detection(PackType.CURSEFORGE, base);
            }
            if (names.contains(base + "modpack.json")) return new Detection(PackType.HMCL, base);
            if (names.contains(base + "modpack.zip") || names.contains(base + "modpack.mrpack")) {
                return new Detection(PackType.LAUNCHER_BUNDLE, base);
            }
        }
        // 兜底：定位 .minecraft 根（versions 优先，其次唯一的包裹层）
        // 注意 compressBase 用 null 表示「没找到」，空串表示「根目录就是 .minecraft 根」；
        // 旧实现两种都返回空串，导致「整包只有 versions/…」时被 wrapPrefix 误判成
        // 包内还有一层 versions/ 包裹目录，basePrefix 变成 versions/，拖入已解压的目录必失败。
        String cbase = compressBase(names);
        if (cbase == null && !wrap.isEmpty()) cbase = wrap;
        if (cbase == null) cbase = "";
        boolean mcLike = false;
        for (String n : names) {
            if (!n.startsWith(cbase)) continue;
            String rel = n.substring(cbase.length());
            if (rel.startsWith("versions/") || rel.startsWith("mods/") || rel.startsWith("config/")
                    || rel.startsWith("libraries/") || rel.startsWith("saves/")) {
                mcLike = true;
                break;
            }
        }
        if (!cbase.isEmpty() || mcLike) return new Detection(PackType.COMPRESS, cbase);
        return new Detection(PackType.UNKNOWN, "");
    }

    /** 候选清单目录：根 → 唯一包裹层 → 各清单实际所在目录（深度 ≤ 2），按浅到深。 */
    private static List<String> candidateBases(List<String> names, String wrap) {
        List<String> bases = new java.util.ArrayList<>();
        bases.add("");
        if (!wrap.isEmpty()) bases.add(wrap);
        for (String key : List.of("mcbbs.packmeta", "mmc-pack.json", "modrinth.index.json",
                "manifest.json", "modpack.json", "modpack.zip", "modpack.mrpack")) {
            for (String n : names) {
                if (n.equals(key) || n.endsWith("/" + key)) {
                    String b = n.substring(0, n.length() - key.length());
                    if (b.chars().filter(ch -> ch == '/').count() <= 2 && !bases.contains(b)) bases.add(b);
                }
            }
        }
        bases.sort(Comparator.comparingInt(b -> (int) b.chars().filter(ch -> ch == '/').count()));
        return bases;
    }

    /** 无法识别时给一句具体原因，便于用户判断是不是拿错了文件。 */
    public static String explainUnknown(Path file) {
        if (file == null || !(Files.isRegularFile(file) || Files.isDirectory(file))) {
            return "文件不存在或不是文件。";
        }
        List<String> names;
        try {
            names = Archive.list(file);
        } catch (Exception e) {
            return "这个文件不是可识别的压缩包（不是 zip / 7z / rar）。";
        }
        boolean modJson = names.stream().anyMatch(n -> n.endsWith("fabric.mod.json") || n.endsWith("META-INF/mods.toml"));
        boolean hasVersions = names.stream().anyMatch(n -> n.contains("versions/"));
        boolean hasMods = names.stream().anyMatch(n -> n.startsWith("mods/") || n.contains("/mods/"));
        if (modJson && !hasVersions) {
            return "这看起来是一个模组（模组文件不是整合包），请直接把 .jar 放进实例的 mods 目录。";
        }
        if (hasMods && !hasVersions) {
            return "包里有模组目录但没有版本目录，不是完整的 .minecraft 客户端包。";
        }
        return "包内没有找到任何整合包清单（manifest.json / modrinth.index.json / modpack.json / mmc-pack.json / mcbbs.packmeta / versions）。";
    }

    /** 所有非目录条目是否都落在同一个一级目录下（二次压包常见）；返回该前缀（含 /），否则空串。 */
    private static String wrapPrefix(List<String> names) {
        String prefix = null;
        for (String n : names) {
            if (n.endsWith("/")) continue;
            int slash = n.indexOf('/');
            if (slash < 0) return ""; // 根级有文件 → 无包裹层
            String first = n.substring(0, slash + 1);
            if (prefix == null) prefix = first;
            else if (!prefix.equals(first)) return "";
        }
        return prefix == null ? "" : prefix;
    }

    /** 用 versions/&lt;v&gt;/&lt;v&gt;.json 定位 .minecraft 根，返回根前缀（含结尾 /）；找不到返回 null。 */
    private static String compressBase(List<String> names) {
        java.util.regex.Pattern p =
                java.util.regex.Pattern.compile("^(.*?)(versions/([^/]+)/\\3\\.json)$");
        String best = null;
        for (String n : names) {
            java.util.regex.Matcher m = p.matcher(n);
            if (!m.matches()) continue;
            String base = m.group(1);
            if (best == null || base.length() < best.length()) best = base;
        }
        if (best != null) return best;
        // 版本目录名与 json 名不一致（改过文件夹名的包很常见）时按目录退一步定位
        java.util.regex.Pattern loose =
                java.util.regex.Pattern.compile("^(.*?)(versions/[^/]+/[^/]+\\.json)$");
        for (String n : names) {
            java.util.regex.Matcher m = loose.matcher(n);
            if (!m.matches()) continue;
            String base = m.group(1);
            if (best == null || base.length() < best.length()) best = base;
        }
        return best;
    }

    private static org.json.JSONObject readJsonEntry(Path file, String name) {
        try {
            byte[] data = Archive.read(file, name);
            if (data == null) return null;
            return new org.json.JSONObject(new String(data, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * Modrinth 清单里的身份信息：{@code name} 是整合包标题，{@code versionId} 是该版本号。
     *
     * <p>只用于在下载中心定位同名项目，取不到就返回 null，调用方按普通流程继续。</p>
     */
    public record ModrinthMeta(String name, String versionId) {
    }

    /**
     * 读取 modrinth.index.json 的标题与版本号。
     *
     * <p>注意：清单里 {@code files[].downloads} 的 URL 中出现的 id 是包内各个模组的项目 id，
     * 不是这个整合包自己的 id，所以只能靠标题在下载中心按名称匹配。</p>
     */
    public static ModrinthMeta readModrinthMeta(Path file, String basePrefix) {
        try {
            String base = basePrefix == null ? "" : basePrefix;
            byte[] data = Archive.read(file, base + "modrinth.index.json");
            if (data == null) return null;
            org.json.JSONObject idx = new org.json.JSONObject(
                    new String(data, java.nio.charset.StandardCharsets.UTF_8));
            String name = idx.optString("name", "");
            String vid = idx.optString("versionId", "");
            if (name.isBlank()) return null;
            return new ModrinthMeta(name.trim(), vid == null ? "" : vid.trim());
        } catch (Exception ex) {
            return null;
        }
    }

    /** 识别整合包结构类型（用于提示）。 */
    public static String detectType(Path root) {
        if (Files.exists(root.resolve("modrinth.index.json"))) return "Modrinth 整合包";
        if (Files.exists(root.resolve("manifest.json"))) return "CurseForge 整合包";
        if (Files.isDirectory(root.resolve("versions"))) return "版本目录结构整合包";
        if (Files.isDirectory(root.resolve("mods")) || Files.isDirectory(root.resolve("config"))) {
            return ".minecraft 结构整合包";
        }
        return "文件结构整合包";
    }

    /** 把整合包内容合并复制到游戏目录（覆盖同名文件）。 */
    public static void mergeInto(Path src, Path mcDir) throws Exception {
        try (var s = Files.walk(src)) {
            List<Path> all = s.toList();
            for (Path p : all) {
                if (Files.isDirectory(p)) continue;
                Path rel = src.relativize(p);
                Path out = mcDir.resolve(rel.toString()).normalize();
                if (!out.startsWith(mcDir)) {
                    throw new IOException("非法相对路径：" + rel);
                }
                Files.createDirectories(out.getParent());
                Files.copy(p, out, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** 递归删除目录。 */
    public static void deleteRecursively(Path dir) throws Exception {
        if (!Files.exists(dir)) return;
        try (var w = Files.walk(dir)) {
            w.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        }
    }

    private ModpackImporter() {
    }
}
