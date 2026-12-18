import java.nio.file.*;
import java.util.zip.*;
import com.jwh.launcher.util.ModpackImporter;

public class PackProbe {
    static void zip(Path out, String name, String content) throws Exception {
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(out))) {
            z.putNextEntry(new ZipEntry(name));
            z.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            z.closeEntry();
        }
    }

    public static void main(String[] a) throws Exception {
        Path dir = Files.createTempDirectory("packprobe");
        Path p1 = dir.resolve("empty-addons.zip");
        zip(p1, "manifest.json", "{\"name\":\"kongaddons\",\"minecraft\":{\"version\":\"1.20.1\",\"modLoaders\":[{\"id\":\"fabric-0.15.11\",\"primary\":true}]},\"addons\":[],\"files\":[]}");
        Path p2 = dir.resolve("empty-obj.zip");
        zip(p2, "manifest.json", "{\"name\":\"kongobj\",\"minecraft\":{\"version\":\"1.19.2\",\"modLoaders\":[{\"id\":\"forge-43.2.0\"}]},\"addons\":{}}");
        Path p3 = dir.resolve("mcbbs.zip");
        zip(p3, "manifest.json", "{\"name\":\"mcbbs\",\"addons\":{\"game\":\"1.19.2\",\"forge\":\"43.2.0\"}}");
        Path p4 = dir.resolve("cf.zip");
        zip(p4, "manifest.json", "{\"name\":\"cf\",\"minecraft\":{\"version\":\"1.21.1\",\"modLoaders\":[{\"id\":\"neoforge-21.1.72\"}]},\"files\":[]}");
        Path p5 = dir.resolve("addons-array-full.zip");
        zip(p5, "manifest.json", "{\"name\":\"arr\",\"minecraft\":{\"version\":\"1.12.2\",\"modLoaders\":[{\"id\":\"forge-14.23.5.2860\"}]},\"addons\":[{\"game\":\"1.12.2\"}]}");
        System.out.println("1 empty-array      -> " + ModpackImporter.detect(p1));
        System.out.println("2 empty-object     -> " + ModpackImporter.detect(p2));
        System.out.println("3 mcbbs-object     -> " + ModpackImporter.detect(p3));
        System.out.println("4 curseforge       -> " + ModpackImporter.detect(p4));
        System.out.println("5 addons-as-array  -> " + ModpackImporter.detect(p5));
    }
}
