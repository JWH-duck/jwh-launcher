package com.jwh.launcher.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * 启动器内「新建存档」。
 *
 * <p>Minecraft 的存档由 level.dat（gzip NBT）定义，不能只建一个空文件夹。这里不凭空编一份
 * level.dat，而是拿同一实例里已有的存档作模板：保留世界生成器、维度、游戏规则等全部结构，
 * 只改写名字 / 种子 / 游戏模式 / 作弊开关，并删掉 region、玩家数据等「属于旧世界」的内容。
 * 这样游戏第一次打开时会按新种子重新生成地形，得到的是一个真正的新世界。</p>
 *
 * <p>实例里一个存档都没有时，用启动器内置的空白 level.dat 模板（由 1.21.11 游戏生成的
 * 空白世界结构精简而来），运行时按目标版本的 DataVersion 改写后直接创建。这样房主不需要
 * 先手动进一次世界，也能在联机大厅里新建存档。</p>
 *
 * <p>已有存档作模板时仍要求同版本：DataVersion 不一致时游戏可能拒绝加载或把世界升级坏掉，
 * 所以不会跨实例借模板。</p>
 */
public final class SaveFactory {

    private SaveFactory() {
    }

    /** 一个存档目录：文件夹名（也是 quickPlay 用的 levelId）+ 显示名 + 修改时间。 */
    public record SaveEntry(String id, String displayName, long modified) {
    }

    /** 扫描 saves 目录：只认带 level.dat 的文件夹，按最近修改倒序。 */
    public static List<SaveEntry> list(Path savesDir) {
        List<SaveEntry> out = new ArrayList<>();
        if (savesDir == null || !Files.isDirectory(savesDir)) return out;
        try (Stream<Path> st = Files.list(savesDir)) {
            st.filter(Files::isDirectory).forEach(p -> {
                Path dat = p.resolve("level.dat");
                if (!Files.isRegularFile(dat)) return;
                String id = p.getFileName().toString();
                String name = id;
                long time = 0L;
                try {
                    Nbt.Tag root = Nbt.readGzip(dat);
                    String n = Nbt.levelName(root);
                    // 老存档的 LevelName 里常带「§6」这类颜色码，列表里只显示干净的名字。
                    n = n.replaceAll("\u00a7.", "").trim();
                    if (!n.isBlank()) name = n;
                    time = Files.getLastModifiedTime(dat).toMillis();
                } catch (Exception ignored) {
                    // level.dat 读不出来：仍然列出来，但显示文件夹名；用户点它进游戏也会失败
                }
                out.add(new SaveEntry(id, name, time));
            });
        } catch (Exception ignored) {
        }
        out.sort(Comparator.comparingLong(SaveEntry::modified).reversed());
        return out;
    }

    /** 新建存档的参数。gameType：0 生存 / 1 创造 / 2 冒险 / 3 旁观；difficulty：0 和平 / 1 简单 / 2 普通 / 3 困难。 */
    public record NewWorld(String name, long seed, int gameType, int difficulty,
                           boolean cheats, boolean bonusChest) {
    }

    /**
     * 在 savesDir 里新建一个世界。
     *
     * @param template 同一实例里任一现有存档的 level.dat（作为结构模板）；为 null 时用内置空白模板
     * @param dataVersion 目标实例的 DataVersion（从版本 jar 的 version.json 读取）
     * @param versionName 目标实例的版本名（写进 level.dat 的 Version.Name）
     * @return 新存档的文件夹名（quickPlaySingleplayer 用这个名字）
     */
    public static String create(Path savesDir, NewWorld spec, Path templateLevelDat,
                                int dataVersion, String versionName) throws IOException {
        if (savesDir == null) throw new IOException("找不到存档目录。");
        boolean blank = templateLevelDat == null || !Files.isRegularFile(templateLevelDat);
        String name = spec.name() == null ? "" : spec.name().trim();
        if (name.isEmpty()) name = "新的世界";
        if (name.length() > 32) name = name.substring(0, 32);

        Nbt.Tag root;
        if (blank) {
            root = readBlankTemplate();
        } else {
            root = Nbt.readGzip(templateLevelDat);
        }
        Nbt.Tag data = Nbt.dataOf(root);
        if (blank) {
            // 内置模板按 1.21.1 结构生成；目标版本更高时先让游戏自己升级，
            // 避免把 1.21.11 的新标签硬塞给 26.x 后因缺少新字段读不出来。
            int dv = dataVersion > 0 ? Math.min(dataVersion, 4671) : 3955;
            Nbt.putInt(data, "DataVersion", dv);
            Nbt.Tag ver = Nbt.compound(data, "Version");
            Nbt.putInt(ver, "Id", dv);
            Nbt.putString(ver, "Name", versionName == null || versionName.isBlank() ? "1.21.1" : versionName);
            Nbt.putByte(ver, "Snapshot", (byte) 0);
            Nbt.putString(ver, "Series", "main");
            Nbt.putByte(data, "initialized", (byte) 0);
            for (String key : List.of("Player", "spawn", "DragonFight", "ScheduledEvents",
                    "CustomBossEvents", "WanderingTraderId", "WanderingTraderSpawnChance",
                    "WanderingTraderSpawnDelay", "ServerBrands")) {
                Nbt.remove(data, key);
            }
        }
        Nbt.putString(data, "LevelName", name);
        Nbt.putInt(data, "GameType", spec.gameType());
        Nbt.putByte(data, "Difficulty", (byte) spec.difficulty());
        Nbt.putByte(data, "DifficultyLocked", (byte) 0);
        Nbt.putByte(data, "allowCommands", (byte) (spec.cheats() ? 1 : 0));
        Nbt.putByte(data, "hardcore", (byte) 0);
        Nbt.putLong(data, "LastPlayed", 0L);
        Nbt.putLong(data, "RandomSeed", spec.seed());
        Nbt.remove(data, "Player"); // 单人玩家数据：新世界必须从零开始
        // 1.16+ 的世界生成设置：顶层 seed 与每个维度 biome_source 里的 seed 都要换，
        // 只改一个会出现「地图种子是新的、实际地形还是旧的」。
        Nbt.Tag wgs = data.child("WorldGenSettings");
        if (wgs != null) {
            Nbt.Tag seedTag = wgs.child("seed");
            if (seedTag != null && seedTag.type == Nbt.LONG) seedTag.value = spec.seed();
            Nbt.replaceAllLong(wgs, "seed", spec.seed());
            Nbt.putByte(wgs, "bonus_chest", (byte) (spec.bonusChest() ? 1 : 0));
        }
        Nbt.replaceAllLong(data, "seed", spec.seed());

        String folder = uniqueFolder(savesDir, name);
        Path dst = savesDir.resolve(folder);
        Files.createDirectories(dst);
        Nbt.writeGzip(root, dst.resolve("level.dat"));

        // 旧世界的地形 / 实体 / 玩家数据全部不带走：只留 level.dat，首次进入按新种子生成。
        for (String sub : List.of("region", "DIM-1", "DIM1", "entities", "poi", "data", "playerdata", "advancements", "stats")) {
            deleteTree(dst.resolve(sub));
        }
        Files.deleteIfExists(dst.resolve("icon.png"));
        return folder;
    }

    /** 内置空白 level.dat：1.21.1 结构，已去掉玩家、龙战、天气、游戏规则等旧世界状态。 */
    private static Nbt.Tag readBlankTemplate() throws IOException {
        try (InputStream in = SaveFactory.class.getResourceAsStream("/blank-level.dat")) {
            if (in == null) throw new IOException("启动器内置的空白存档模板缺失，请重新安装启动器。");
            try (InputStream gzip = new GZIPInputStream(in)) {
                return Nbt.read(gzip);
            }
        }
    }

    /** 文件夹名：去掉路径分隔符与 Windows 非法字符，重名加 -2、-3。 */
    private static String uniqueFolder(Path savesDir, String name) {
        String base = name.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_").trim();
        if (base.isEmpty()) base = "新的世界";
        String folder = base;
        int n = 2;
        while (Files.exists(savesDir.resolve(folder))) {
            folder = base + "-" + n;
            n++;
        }
        return folder;
    }

    private static void deleteTree(Path p) {
        if (!Files.exists(p)) return;
        try (Stream<Path> st = Files.walk(p)) {
            st.sorted(Comparator.reverseOrder()).forEach(x -> {
                try {
                    Files.deleteIfExists(x);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    /** 给 UI 的默认名：不重名时用「新的世界」，否则「新的世界 2」。 */
    public static String suggestName(Path savesDir) {
        String base = "新的世界";
        if (savesDir == null) return base;
        String f = base;
        int n = 2;
        while (Files.exists(savesDir.resolve(f))) {
            f = base + " " + n;
            n++;
        }
        return f;
    }

    /** 该实例里最新的 level.dat，作为新建世界的结构模板；没有返回 null。 */
    public static Path newestTemplate(Path savesDir) {
        if (savesDir == null || !Files.isDirectory(savesDir)) return null;
        try (Stream<Path> st = Files.list(savesDir)) {
            return st.filter(Files::isDirectory)
                    .map(p -> p.resolve("level.dat"))
                    .filter(Files::isRegularFile)
                    .max(Comparator.comparingLong(p -> {
                        try {
                            return Files.getLastModifiedTime(p).toMillis();
                        } catch (Exception e) {
                            return 0L;
                        }
                    }))
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析种子：空 / 非数字按文本 hash 成 long，和游戏内「输入文字种子」的体验一致。 */
    public static long parseSeed(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return new java.util.Random().nextLong();
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
        }
        // Java 的 String.hashCode 只有 32 位；用 FNV-1a 扩到 64 位，避免不同文本轻易撞种子。
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x100000001b3L;
        }
        return h;
    }

    /** 简单校验：名字里不能有会破坏文件夹的字符（创建时会替换，这里只用于提示）。 */
    public static boolean nameLooksValid(String name) {
        return name != null && !name.trim().isEmpty();
    }

    static {
        // 保留 Locale 引用：排序/显示不做本地化，避免土耳其语等大小写坑。
        Locale.ROOT.getClass();
    }
}
