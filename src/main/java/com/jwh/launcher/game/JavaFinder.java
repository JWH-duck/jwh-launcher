package com.jwh.launcher.game;

import com.jwh.launcher.util.OSUtil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Java 运行时自动检测：扫描常见安装位置与 PATH，解析版本号。
 */
public class JavaFinder {

    public record JavaRuntime(Path javaExe, int major, String rawVersion) {
        /** 自动选择哨兵项：javaExe 为 null，启动时按游戏版本自动匹配。 */
        public static final JavaRuntime AUTO = new JavaRuntime(null, -1, "auto");

        public boolean isAuto() {
            return javaExe == null;
        }

        public String display() {
            if (javaExe == null) return "自动选择（推荐，按游戏版本自动匹配）";
            return "Java " + major + "  (" + javaExe.getParent().getParent().toString() + ")";
        }
    }

    /**
     * 曾经识别成功过的 java.exe 路径（进程内共享，由 LauncherApp 从配置注入并回写）。
     *
     * <p>装第二个 Java 时安装器经常改写 JAVA_HOME / PATH，老版本会从环境变量里"消失"。
     * 已识别过的路径记在这里，下次扫描只要文件还在就继续纳入，不受环境变量影响。</p>
     */
    private static final List<String> REMEMBERED = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** 注入"已知路径"（通常来自配置文件），并返回当前记住的路径。 */
    public static List<String> remember(List<String> paths) {
        if (paths != null) {
            for (String s : paths) {
                if (s == null || s.isBlank()) continue;
                String v = s.trim();
                if (!REMEMBERED.contains(v)) REMEMBERED.add(v);
            }
        }
        return new ArrayList<>(REMEMBERED);
    }

    public static List<String> remembered() {
        return new ArrayList<>(REMEMBERED);
    }

    /** 启动器自管的运行时目录里的 java 可执行文件（jre-17 / jre-21 / jre-25 …）。 */
    private static List<Path> managedRuntimeExes() {
        List<Path> out = new ArrayList<>();
        try {
            Path root = JavaDownload.runtimeRoot();
            if (!Files.isDirectory(root)) return out;
            try (Stream<Path> s = Files.list(root)) {
                s.filter(Files::isDirectory)
                        .filter(d -> !d.getFileName().toString().startsWith("."))
                        .forEach(d -> {
                            Path exe = d.resolve("bin").resolve(javaExeName());
                            if (Files.isRegularFile(exe)) out.add(exe);
                        });
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 读 &lt;java home&gt;/release 里的 JAVA_VERSION，读不到返回 null（不启动 java 进程）。 */
    public static String readReleaseVersion(Path javaExe) {
        try {
            Path bin = javaExe.getParent();
            Path home = bin == null ? null : bin.getParent();
            if (home == null) return null;
            Path rel = home.resolve("release");
            if (!Files.isRegularFile(rel)) return null;
            for (String line : Files.readAllLines(rel, java.nio.charset.StandardCharsets.UTF_8)) {
                if (!line.startsWith("JAVA_VERSION=")) continue;
                String v = line.substring("JAVA_VERSION=".length()).trim().replace("\"", "").trim();
                return v.isEmpty() ? null : v;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 扫描系统，返回按版本降序的 Java 列表。 */
    public static List<JavaRuntime> find() {
        List<Path> candidates = new ArrayList<>();
        // JAVA_HOME
        String jh = System.getenv("JAVA_HOME");
        if (jh != null && !jh.isBlank()) candidates.add(Path.of(jh, "bin", javaExeName()));
        // 当前运行的 JVM
        candidates.add(Path.of(System.getProperty("java.home"), "bin", javaExeName()));
        // Windows 常见安装目录
        if (OSUtil.isWindows()) {
            collectWindowsCandidates(candidates);
        }
        // mac / linux
        Path[] extras = {
                Path.of("/Library/Java/JavaVirtualMachines"),
                Path.of("/usr/lib/jvm"),
                Path.of("/opt/java")
        };
        for (Path base : extras) {
            if (!Files.isDirectory(base)) continue;
            try (Stream<Path> s = Files.list(base)) {
                s.filter(Files::isDirectory).forEach(d -> {
                    Path j = d.resolve("Contents").resolve("Home").resolve("bin").resolve(javaExeName());
                    if (!Files.exists(j)) j = d.resolve("bin").resolve(javaExeName());
                    if (Files.exists(j)) candidates.add(j);
                });
            } catch (IOException ignored) {
            }
        }

        // 启动器自己下载的运行时（%APPDATA%\JWH-Launcher\runtime\jre-*）：目录在就必须被发现。
        // 不能只靠配置里记过的路径 —— 换机器、配置被重置、或第一次下载后没及时写盘时，
        // 扫描结果里没有它，启动前就会提示「没检测到 Java」并引导玩家再下载一遍。
        for (Path p : managedRuntimeExes()) candidates.add(p);

        // 曾经识别成功过的路径：环境变量被新装的 Java 改掉之后，已装的旧版本仍然要能找到
        for (String s : REMEMBERED) {
            try {
                Path p = Path.of(s.trim());
                if (Files.isRegularFile(p)) candidates.add(p);
            } catch (Exception ignored) {
            }
        }

        List<JavaRuntime> runtimes = new ArrayList<>();
        for (Path p : candidates) {
            try {
                Path real = p.toRealPath();
                if (runtimes.stream().anyMatch(r -> r.javaExe.equals(real))) continue;
                String version = readVersion(real);
                if (version == null) continue;
                int major = parseMajor(version);
                runtimes.add(new JavaRuntime(real, major, version));
            } catch (Exception ignored) {
            }
        }
        runtimes.sort(Comparator.comparingInt((JavaRuntime r) -> r.major).reversed());
        return runtimes;
    }

    /** Windows 全部候选来源：常规目录 + 厂商安装目录（再往下两层）+ 注册表 + PATH。 */
    private static void collectWindowsCandidates(List<Path> candidates) {
        String pf = System.getenv("ProgramFiles");
        String pfX86 = System.getenv("ProgramFiles(x86)");
        String local = System.getenv("LOCALAPPDATA");
        String userHome = System.getProperty("user.home");

        // 1) 常规目录一层：Program Files\Microsoft\jdk-xx、Program Files\(x86)\... 等
        for (String base : new String[]{pf, pfX86,
                local == null ? null : local + "\\Programs",
                pf == null ? null : pf + "\\Microsoft"}) {
            if (base == null) continue;
            try {
                Path b = Path.of(base);
                if (!Files.isDirectory(b)) continue;
                try (Stream<Path> s = Files.list(b)) {
                    s.filter(Files::isDirectory).forEach(d -> probeJdkRoot(d, candidates));
                }
            } catch (IOException ignored) {
            }
        }

        // 2) 厂商容器再往下找两层：
        //    Program Files\Java\jdk-17.0.8\bin\java.exe（Oracle 容器目录，原来只扫一层必漏）
        //    Program Files\Eclipse Adoptium\jdk-21.0.5.11-hotspot\bin\java.exe（Temurin 默认路径）
        //    %LOCALAPPDATA%\Programs\Eclipse Adoptium\...、%USERPROFILE%\.jdks\<name>、
        //    scoop\apps\<app>\current\bin\java.exe
        for (String vendor : vendorContainers(pf, pfX86, local, userHome)) {
            collectDeep(Path.of(vendor), candidates, 2);
        }

        // 3) 注册表（Oracle JavaSoft + Temurin/Microsoft/Azul 等各家安装记录）
        collectRegistryJava(candidates);
        // 4) PATH 里的 java（scoop shims / chocolatey / 自定义安装）
        collectPathJava(candidates);
        // 5) 其它盘与自定义目录：玩家常把 JDK 装在 D:\Java、D:\dev\jdk-21、F:\Program Files\…，
        //    原来只认 C 盘的 Program Files + 注册表，这类机器上就表现为「明明装了 Java，
        //    启动器却说没检测到」——接着就提示去下载，于是多出一份用不上的运行时。
        collectOtherDriveJava(candidates);
    }

    /** 名字看起来像 Java 安装目录的文件夹（盘符根下、目录容器里用它做筛选，避免全盘乱翻）。 */
    private static boolean looksLikeJavaDir(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.contains("java") || n.contains("jdk") || n.contains("jre") || n.contains("jvm")
                || n.contains("jbr") || n.contains("zulu") || n.contains("corretto")
                || n.contains("temurin") || n.contains("adoptium") || n.contains("openjdk")
                || n.contains("graalvm") || n.contains("semeru") || n.contains("program files");
    }

    /** 本机可用盘符（跳过光驱 / 空卷 / 不可访问的网络盘）。 */
    private static List<Path> driveRoots() {
        List<Path> out = new ArrayList<>();
        try {
            for (java.io.File f : java.io.File.listRoots()) {
                try {
                    if (f.getTotalSpace() <= 0) continue;
                    Path p = f.toPath();
                    if (Files.isDirectory(p)) out.add(p);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * 其它盘上的 Java：盘符根下一层里名字像 Java 的目录（含 Program Files / dev / tools 容器），
     * 每个往深处再找两层。只列目录、不开进程，几十毫秒级，不会拖慢启动。
     */
    private static void collectOtherDriveJava(List<Path> candidates) {
        String sys = System.getenv("SystemDrive");   // "C:"
        for (Path drive : driveRoots()) {
            if (sys != null && drive.toString().toLowerCase(java.util.Locale.ROOT)
                    .startsWith(sys.toLowerCase(java.util.Locale.ROOT))) {
                continue;   // 系统盘上面的 collectWindowsCandidates 已经扫得更细
            }
            try (Stream<Path> s = Files.list(drive)) {
                s.filter(Files::isDirectory).forEach(d -> {
                    String n = d.getFileName() == null ? "" : d.getFileName().toString();
                    if (!looksLikeJavaDir(n)) return;
                    probeJdkRoot(d, candidates);
                    collectDeep(d, candidates, 2);
                });
            } catch (Exception ignored) {
            }
            // 常见开发/绿色软件容器：X:\dev\jdk-21、X:\tools\java、X:\env\jbr
            for (String sub : new String[]{"dev", "tools", "env", "soft", "software", "green", "ProgramData"}) {
                collectDeep(drive.resolve(sub), candidates, 2);
            }
        }
    }

    private static String[] vendorContainers(String pf, String pfX86, String local, String userHome) {
        List<String> out = new ArrayList<>();
        // 本启动器自己下载安装的 JRE（%APPDATA%\JWH-Launcher\runtime\jre-17 等）：
        // 这部分不经过安装器，注册表和 PATH 里都没有，只能靠目录扫描认回来。
        String appData = System.getenv("APPDATA");
        String[][] pairs = {
                {appData, "JWH-Launcher\\runtime"},
                {local, "JWHL\\runtime"},
                {pf, "Java"}, {pf, "Eclipse Adoptium"}, {pf, "AdoptOpenJDK"},
                {pf, "Zulu"}, {pf, "BellSoft"}, {pf, "Amazon Corretto"}, {pf, "Semeru"},
                {pf, "Microsoft"}, {pf, "JetBrains"}, {pf, "OpenJDK"}, {pf, "JBR"},
                {pfX86, "Java"}, {pfX86, "Eclipse Adoptium"}, {pfX86, "Zulu"},
                {local == null ? null : local + "\\Programs", "Eclipse Adoptium"},
                {local == null ? null : local + "\\Programs", "Microsoft"},
                {local == null ? null : local + "\\Programs", "BellSoft"},
                {local == null ? null : local + "\\Programs", "Java"},
                {userHome, ".jdks"},
                {userHome, "scoop\\apps"},
        };
        for (String[] p : pairs) {
            if (p[0] == null || p[0].isBlank()) continue;
            out.add(Path.of(p[0], p[1]).toString());
        }
        return out.toArray(new String[0]);
    }

    /** 在给定目录下按深度找 JDK 根（自己 + 子目录 + 子目录的子目录）。 */
    private static void collectDeep(Path dir, List<Path> candidates, int depth) {
        try {
            if (!Files.isDirectory(dir)) return;
            probeJdkRoot(dir, candidates);
            if (depth <= 0) return;
            try (Stream<Path> s = Files.list(dir)) {
                s.filter(Files::isDirectory).forEach(d -> collectDeep(d, candidates, depth - 1));
            }
        } catch (Exception ignored) {
        }
    }

    /** 一个目录本身若是 JDK 根（含 bin/java.exe），就把可执行文件加进候选。 */
    private static void probeJdkRoot(Path dir, List<Path> candidates) {
        for (String rel : new String[]{
                "bin\\" + javaExeName(),
                "jre\\bin\\" + javaExeName(),
                "Contents\\Home\\bin\\" + javaExeName()}) {
            Path exe = dir.resolve(rel);
            if (Files.isRegularFile(exe)) {
                candidates.add(exe);
                return;
            }
        }
    }

    /**
     * 读注册表里各家 JDK 的安装记录。
     *
     * <p>不按具体值名匹配（JavaHome / InstallationPath / Path 各家不同），而是放大到
     * 「该键下任何 REG_SZ 值，只要它是个本地路径且该路径下真有 java.exe」就采纳——
     * 这样 Temurin 的 Eclipse Adoptium 键、微软 JDK 的 Microsoft\JDK 键都能命中。</p>
     */
    private static void collectRegistryJava(List<Path> candidates) {
        String[] roots = {
                "HKLM\\SOFTWARE\\JavaSoft",
                "HKCU\\SOFTWARE\\JavaSoft",
                "HKLM\\SOFTWARE\\WOW6432Node\\JavaSoft",
                "HKLM\\SOFTWARE\\Eclipse Adoptium",
                "HKCU\\SOFTWARE\\Eclipse Adoptium",
                "HKLM\\SOFTWARE\\Eclipse Foundation",
                "HKLM\\SOFTWARE\\AdoptOpenJDK",
                "HKLM\\SOFTWARE\\Microsoft\\JDK",
                "HKLM\\SOFTWARE\\WOW6432Node\\Microsoft\\JDK",
                "HKLM\\SOFTWARE\\Azul Systems",
                "HKLM\\SOFTWARE\\Amazon\\Corretto"
        };
        for (String root : roots) {
            try {
                Process p = new ProcessBuilder("reg.exe", "query", root, "/s")
                        .redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
                if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly();
                for (String line : out.split("\\r?\\n")) {
                    int idx = line.lastIndexOf("REG_SZ");
                    if (idx < 0) continue;
                    String value = line.substring(idx + "REG_SZ".length()).trim();
                    addJavaHomeCandidate(candidates, value);
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** 把注册表里的一个安装目录值转成 java.exe 候选（目录里没有 java.exe 就当没看见）。 */
    private static void addJavaHomeCandidate(List<Path> candidates, String home) {
        try {
            if (home == null || home.isBlank()) return;
            String v = home.replace("\"", "").trim();
            if (!v.toLowerCase(java.util.Locale.ROOT).endsWith("\\bin\\java.exe")) {
                Path h = Path.of(v);
                if (!h.isAbsolute()) return;
                for (String rel : new String[]{"bin\\" + javaExeName(),
                        "jre\\bin\\" + javaExeName(),
                        "Contents\\Home\\bin\\" + javaExeName()}) {
                    Path exe = h.resolve(rel);
                    if (Files.isRegularFile(exe)) {
                        candidates.add(exe);
                        return;
                    }
                }
            } else {
                Path exe = Path.of(v);
                if (Files.isRegularFile(exe)) candidates.add(exe);
            }
        } catch (Exception ignored) {
        }
    }

    /** 扫描 PATH 中所有能解析到 java 的目录（scoop shims / chocolatey / 自定义安装）。 */
    private static void collectPathJava(List<Path> candidates) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) return;
        for (String entry : path.split(java.io.File.pathSeparator)) {
            if (entry == null || entry.isBlank()) continue;
            try {
                Path dir = Path.of(entry.trim());
                if (!Files.isDirectory(dir)) continue;
                Path direct = dir.resolve(javaExeName());
                if (Files.exists(direct)) candidates.add(direct);
                Path underBin = dir.resolve("bin").resolve(javaExeName());
                if (Files.exists(underBin)) candidates.add(underBin);
            } catch (Exception ignored) {
            }
        }
    }

    private static String javaExeName() {
        return OSUtil.isWindows() ? "java.exe" : "java";
    }

    /**
     * 运行 java -version 读取版本字符串。
     *
     * <p>第一次执行 java.exe 时，杀毒软件往往要先做一次扫描，弱一点的机器上会卡十几秒。
     * 原来只等 10 秒，超时就被当成"没有 Java"丢掉，玩家看到的现象就是"明明装了却读不到"。
     * 现在等 30 秒，并且超时后再试一次（第二次没有扫描开销，基本秒回）。</p>
     */
    public static String readVersion(Path javaExe) {
        // 先读 JDK/JRE 自带的 release 文件（JAVA_VERSION="21.0.13"）：毫秒级、不起进程。
        // 起进程读版本在杀毒软件扫首启的机器上单个就要几十秒，一次全盘扫描能把启动前的
        // 解析拖到几分钟，玩家看到的就是「明明装了却检测不到，又被提示去下载」。
        String rel = readReleaseVersion(javaExe);
        if (rel != null) return rel;
        for (int attempt = 0; attempt < 2; attempt++) {
            String v = readVersionOnce(javaExe);
            if (v != null) return v;
        }
        return null;
    }

    private static String readVersionOnce(Path javaExe) {
        try {
            Process p = new ProcessBuilder(javaExe.toString(), "-version")
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            for (String line : out.split("\\r?\\n")) {
                int idx = line.indexOf("version");
                if (idx >= 0) {
                    String v = line.substring(idx + "version".length()).trim();
                    v = v.replace("\"", "");
                    return v;
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析主版本号：1.8.0_402 → 8；21.0.1 → 21。 */
    public static int parseMajor(String version) {
        try {
            if (version.startsWith("1.")) {
                return Integer.parseInt(version.substring(2, version.indexOf('.', 2)));
            }
            int dot = version.indexOf('.');
            return Integer.parseInt(dot > 0 ? version.substring(0, dot) : version);
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 根据 MC 版本推荐的 Java 主版本（兜底表；有版本 JSON 时以 JSON 的 javaVersion 为准）：
     * 1.8 ~ 1.16.5 → 8；1.17 → 16；1.18 ~ 1.20.4 → 17；1.20.5 ~ 1.21.x → 21；1.22+ → 25。
     */
    public static int recommendJavaMajor(String mcVersion) {
        int major = mcMajor(mcVersion);
        if (major < 0) return 21;
        if (major <= 16) return 8;                  // 1.8 ~ 1.16.5
        if (major == 17) return 16;                 // 1.17
        if (major == 18 || major == 19) return 17;  // 1.18 / 1.19
        int minor = minorOf(mcVersion);
        if (major == 20) return minor >= 5 ? 21 : 17;   // 1.20.5+ → 21，1.20 ~ 1.20.4 → 17
        if (major == 21) return 21;                 // 1.21.x
        if (major >= 22) return 25;                 // 1.22+ 需要 Java 25
        return 21;
    }

    /**
     * 取「1.x.y」里的 x 当作 MC 大版本（1.21.1 → 21，1.16.5 → 16）。
     *
     * <p>加载器版本 id 形如 {@code 1.21.1-forge-52.1.21}、{@code fabric-loader-0.20.1-1.21.1}，
     * 直接取第一个数字段只会拿到 1，会把 1.21.1 判成「需要 Java 8」，
     * 所以这里按「1.」前缀取出紧跟的版本号，取不到再退回第一段。
     */
    private static int mcMajor(String v) {
        int[] p = numbersOf(v);
        if (p.length == 0) return -1;
        if (p[0] == 1 && p.length >= 2) return p[1];
        return p[0];
    }

    private static int minorOf(String v) {
        int[] p = numbersOf(v);
        try {
            if (p[0] == 1 && p.length >= 3) return p[2];
            if (p.length >= 2) return p[1];
            return 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 把字符串里连续的阿拉伯数字段拆出来（"1.21.1-forge-52.1.21" → 1,21,1,52,1,21）。 */
    private static int[] numbersOf(String v) {
        if (v == null || v.isBlank()) return new int[0];
        java.util.List<Integer> out = new java.util.ArrayList<>();
        int i = 0;
        while (i < v.length()) {
            if (!Character.isDigit(v.charAt(i))) { i++; continue; }
            int j = i;
            while (j < v.length() && Character.isDigit(v.charAt(j))) j++;
            try {
                out.add(Integer.parseInt(v.substring(i, j)));
            } catch (Exception ignored) {
            }
            i = j;
        }
        int[] r = new int[out.size()];
        for (int k = 0; k < r.length; k++) r[k] = out.get(k);
        return r;
    }
}
