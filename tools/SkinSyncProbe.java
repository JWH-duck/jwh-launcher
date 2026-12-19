import com.jwh.launcher.auth.LittleSkinSync;
import com.jwh.launcher.config.LauncherConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;

/**
 * 皮肤站同步探针：在临时目录里跑 LittleSkinSync.applyTo，核对
 * 「站点有皮肤 → 写库 + 写生效副本 + 绑定 skinFile」「站点撤皮肤 → 清库 + 清绑定 + 清副本」。
 * 用法：java -cp target\jwh-launcher-1.2.2-shaded.jar;tools SkinSyncProbe <tempMinecraftDir> <apiRoot>
 */
public final class SkinSyncProbe {

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args[0]);
        String api = args[1];

        LauncherConfig cfg = new LauncherConfig();
        cfg.minecraftDir = root.toString();
        LauncherConfig.Account acc = new LauncherConfig.Account();
        acc.type = LauncherConfig.Account.Type.LITTLESKIN;
        acc.displayName = "test";
        acc.uuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
        acc.lsApiRoot = api;
        acc.skinFile = args.length > 2 ? args[2] : "";
        acc.skinSlim = null;
        acc.skinSource = args.length > 3 ? args[3] : "";

        LittleSkinSync.force(acc);
        boolean changed = LittleSkinSync.applyTo(cfg, acc);

        Path lib = root.resolve("skins").resolve("library");
        Path skin = lib.resolve("皮肤站-test.png");
        Path mirror = root.resolve("skins").resolve("aaaaaaaabbbbccccddddeeeeeeeeeeee.png");
        System.out.println("changed=" + changed);
        System.out.println("skinFile=" + acc.skinFile);
        System.out.println("skinSource=" + acc.skinSource);
        System.out.println("slim=" + acc.skinSlim);
        System.out.println("lib=" + (Files.isRegularFile(skin) ? sha(skin) + "/" + Files.size(skin) : "MISSING"));
        System.out.println("mirror=" + (Files.isRegularFile(mirror) ? sha(mirror) + "/" + Files.size(mirror) : "MISSING"));
    }

    private static String sha(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        md.update(Files.readAllBytes(p));
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.substring(0, 12);
    }
}
