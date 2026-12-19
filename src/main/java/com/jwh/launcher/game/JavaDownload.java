package com.jwh.launcher.game;

import com.jwh.launcher.config.ConfigManager;
import com.jwh.launcher.download.ArtifactProbe;
import com.jwh.launcher.download.Downloader;
import com.jwh.launcher.util.Archive;
import com.jwh.launcher.util.OSUtil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * 启动器内置的 Java 安装。
 *
 * <p>和官网下载的根本差别：这里下的是 <b>JRE zip</b>（约 42 ~ 56 MB），解压到
 * {@code %APPDATA%\JWH-Launcher\runtime\jre-<major>}，全程不需要管理员权限、
 * 不需要玩家跳出启动器，装完直接把路径交回扫描层。JDK MSI 要 168 MB，还要过 UAC，
 * 既慢又容易装不上（装不上就表现为“装完启动器读不到 Java”）。</p>
 *
 * <p>三个源：清华 TUNA（主力，国内实测 2 MB/s 以上）、Adoptium 官方下载入口（兜底）、
 * 本站 {@code /dl/java/}（最后备用）。顺序由 {@link Downloader} 的 {@code SourceRouter} 决定，
 * 任一源返回坏包或连不上会自动换下一个，镜像站把玩家 IP 段拉黑时不会整体失败。</p>
 */
public final class JavaDownload {

    private JavaDownload() {
    }

    /** 一个可下载的 JRE 包。file 必须与镜像上的文件名逐字一致，size 是精确字节数（用于完整性校验）。 */
    private record Pkg(int major, String file, long size) {
    }

    private static Pkg pkgOf(int major) {
        switch (major) {
            case 17:
                return new Pkg(17, "OpenJDK17U-jre_x64_windows_hotspot_17.0.21.1_2.zip", 43_874_958L);
            case 21:
                return new Pkg(21, "OpenJDK21U-jre_x64_windows_hotspot_21.0.13.1_2.zip", 49_108_427L);
            case 25:
                return new Pkg(25, "OpenJDK25U-jre_x64_windows_hotspot_25.0.5.1_2.zip", 58_599_439L);
            default:
                throw new IllegalArgumentException("不支持的 Java 主版本：" + major);
        }
    }

    /** 安装根目录：与配置文件同层，保证普通用户可写（装在 Program Files 会因权限失败）。 */
    public static Path runtimeRoot() {
        Path cfg = ConfigManager.configPath();
        Path dir = cfg.getParent();
        return (dir == null ? cfg : dir).resolve("runtime");
    }

    /** 某个主版本的安装目录（装好后 bin\java.exe 就在这里）。 */
    public static Path installDirOf(int major) {
        return runtimeRoot().resolve("jre-" + major);
    }

    private static List<String> sources(int major, String file) {
        List<String> urls = new ArrayList<>();
        // 1) 清华 TUNA：国内实测 2000+ KB/s，主力源
        urls.add("https://mirrors.tuna.tsinghua.edu.cn/Adoptium/" + major + "/jre/x64/windows/" + file);
        // 2) Adoptium 官方下载入口（307 跳到 release-assets 上的同一个文件），TUNA 故障时兜底
        urls.add("https://api.adoptium.net/v3/binary/latest/" + major
                + "/ga/windows/x64/jre/hotspot/normal/eclipse");
        // 3) 本站备用（/dl/java/ 放上同名 zip 后生效）
        urls.add("https://jwhl.top/dl/java/" + file);
        return urls;
    }

    /**
     * 下载并安装指定主版本的 JRE，返回可直接使用的运行时。
     *
     * <p>可阻塞调用（调用方应在后台线程执行）；progress 用于把当前阶段文字回传 UI。</p>
     */
    public static JavaFinder.JavaRuntime install(int major, Consumer<String> progress) throws Exception {
        Consumer<String> say = progress;
        if (say == null) {
            say = s -> {
            };
        }
        if (!OSUtil.isWindows()) {
            throw new IOException("内置下载目前只支持 Windows；macOS / Linux 请用 brew 或 apt 安装 Java " + major);
        }
        Pkg pkg = pkgOf(major);
        Path root = runtimeRoot();
        Path installDir = installDirOf(major);
        Files.createDirectories(root);

        // 已经装好且版本够用：不重复下载
        Path existing = installDir.resolve("bin").resolve("java.exe");
        if (Files.isRegularFile(existing)) {
            String ver = JavaFinder.readVersion(existing);
            int m = JavaFinder.parseMajor(ver);
            if (m >= major) {
                say.accept("已安装 Java " + m + "，跳过下载");
                return new JavaFinder.JavaRuntime(existing, m, ver);
            }
        }

        Path cache = root.resolve(".cache");
        Files.createDirectories(cache);
        Path zip = cache.resolve(pkg.file());

        say.accept("正在下载 Java " + major + "（约 " + (pkg.size() / 1024 / 1024) + " MB，多源自动切换）…");
        boolean ok = Downloader.fetch(zip, pkg.size(), ArtifactProbe.Kind.ZIP, "Java " + major,
                null, Downloader.Policy.of(120, 900), sources(major, pkg.file()).toArray(new String[0]));
        if (!ok) {
            throw new IOException("下载失败：清华 TUNA / 中科大 / 本站三个源都不可用，"
                    + "可改用官网手动安装（jwhl.top/#java）");
        }
        if (!Files.isRegularFile(zip)) throw new IOException("下载完成但文件不存在");

        Path tmp = root.resolve(".tmp-" + major + "-" + System.nanoTime());
        try {
            say.accept("正在解压…");
            Files.createDirectories(tmp);
            Archive.extract(zip, tmp);

            Path home = findJavaHome(tmp);
            if (home == null) throw new IOException("压缩包结构异常：没有找到 bin/java.exe");

            Path tmpExe = home.resolve("bin").resolve("java.exe");
            String ver = JavaFinder.readVersion(tmpExe);
            int m = JavaFinder.parseMajor(ver);
            if (m < major) {
                throw new IOException("下载到的版本不对：期望 Java " + major
                        + "，实际 " + (ver == null ? "未知" : ver));
            }

            deleteTree(installDir);
            Files.createDirectories(installDir.getParent());
            Files.move(home, installDir, StandardCopyOption.REPLACE_EXISTING);

            Path exe = installDir.resolve("bin").resolve("java.exe");
            if (!Files.isRegularFile(exe)) throw new IOException("安装失败：目标目录里没有 java.exe");
            String finalVer = JavaFinder.readVersion(exe);
            say.accept("Java " + m + " 安装完成");
            return new JavaFinder.JavaRuntime(exe, m, finalVer);
        } finally {
            deleteTree(tmp);
            try {
                Files.deleteIfExists(zip);
            } catch (Exception ignored) {
            }
        }
    }

    /** 在解压结果里定位 JDK/JRE 根（含 bin/java.exe 的目录本身）。 */
    private static Path findJavaHome(Path root) {
        Path direct = root.resolve("bin").resolve("java.exe");
        if (Files.isRegularFile(direct)) return root;
        try (Stream<Path> s = Files.walk(root, 3)) {
            return s.filter(Files::isDirectory)
                    .filter(d -> Files.isRegularFile(d.resolve("bin").resolve("java.exe")))
                    .min(Comparator.comparingInt(d -> d.getNameCount()))
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 这个 java(.exe) 是不是启动器自己下载安装的（位于 runtime/jre-* 里）。 */
    public static boolean isManaged(Path javaExe) {
        return managedHome(javaExe) != null;
    }

    /**
     * 启动器自管运行时的根目录（{@code runtime/jre-21}）；不是自管的返回 null。
     *
     * <p>只认 {@code runtime} 下恰好一层、并且带 bin/java 的目录，避免把玩家自己装的
     * JDK（Program Files / 其它盘）误判成可删目录。</p>
     */
    public static Path managedHome(Path javaExe) {
        try {
            if (javaExe == null) return null;
            Path exe = javaExe.toAbsolutePath().normalize();
            Path bin = exe.getParent();
            Path home = bin == null ? null : bin.getParent();
            if (home == null || bin.getFileName() == null || home.getFileName() == null) return null;
            if (!"bin".equalsIgnoreCase(bin.getFileName().toString())) return null;
            Path root = runtimeRoot().toAbsolutePath().normalize();
            if (!home.startsWith(root) || home.equals(root)) return null;
            if (root.relativize(home).getNameCount() != 1) return null;
            return home;
        } catch (Exception e) {
            return null;
        }
    }

    /** 目录占用体积（字节，尽力而为）。 */
    public static long sizeOf(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return 0;
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (Exception e) {
                    return 0L;
                }
            }).sum();
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 删掉启动器自管的某个 Java（整目录）。只对 {@link #managedHome(Path)} 认定的目录生效，
     * 系统 / 玩家自装的 Java 一律不动，调用方应改走「仅从列表移除」。
     */
    public static boolean removeManaged(Path javaExe) {
        Path home = managedHome(javaExe);
        if (home == null) return false;
        deleteTree(home);
        return !Files.exists(home);
    }

    /** 递归删除目录（不跟随符号链接）；不存在直接返回。 */
    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }
}
