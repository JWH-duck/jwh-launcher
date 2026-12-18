import cpw.mods.jarhandling.SecureJar;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 用游戏同款 securejarhandler 逐个打开 mods 里的 jar，
 * 复现 Forge 启动早期 ModDirTransformerDiscoverer 扫描时抛的
 * UnionFileSystem$NoSuchFileException。失败的 jar 就是让游戏起不来的那一个。
 *
 * 用法：java -cp ...;securejarhandler.jar ModJarScanProbe <mods 目录>
 */
public final class ModJarScanProbe {
    public static void main(String[] args) throws Exception {
        Path mods = Path.of(args[0]);
        List<Path> jars = new ArrayList<>();
        try (var s = Files.list(mods)) {
            s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".jar"))
                    .forEach(jars::add);
        }
        int bad = 0;
        for (Path jar : jars) {
            try {
                SecureJar.from(jar);
            } catch (Throwable t) {
                bad++;
                System.out.println("BAD " + jar.getFileName() + " -> " + t);
                Throwable c = t;
                while (c.getCause() != null) {
                    c = c.getCause();
                    System.out.println("    cause: " + c);
                }
                if (t instanceof ExceptionInInitializerError || t instanceof NoClassDefFoundError) {
                    // 静态初始化已失败，后面每个 jar 都会连锁报同一个错，没法再逐个判断
                    System.out.println("TOTAL_ABORT " + jars.size());
                    System.out.println("RESULT ABORT");
                    return;
                }
            }
        }
        System.out.println("TOTAL=" + jars.size() + " BAD=" + bad);
        System.out.println(bad == 0 ? "RESULT PASS" : "RESULT FAIL");
    }
}
