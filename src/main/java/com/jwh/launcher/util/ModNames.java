package com.jwh.launcher.util;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Mod 名称/描述汉化表（Mod 列表显示）：下载中心列表里的 Mod 名称
 * 显示为「中文名 (原名)」，常用 Mod 的描述也显示中文；未收录的保持 Modrinth/CF
 * 原文。匹配键优先 slug，其次原 title（均小写匹配）。
 */
public final class ModNames {

    private static final Map<String, String> NAMES = new HashMap<>();
    private static final Map<String, String> DESCS = new HashMap<>();
    /** 通用词表：按词切分后逐词翻译，品牌词保留原文（如「Photon Shaders」→「Photon 光影」）。 */
    private static final Map<String, String> WORDS = new HashMap<>();
    /** Modrinth 分类 slug → 中文。 */
    private static final Map<String, String> CATS = new HashMap<>();

    static {
        // ---------- 优化 / 性能 ----------
        put("sodium", "钠");
        put("sodium-extra", "钠扩展");
        put("sodium-extra-fabric", "钠扩展");
        put("rubidium", "铷");
        put("embeddium", "铱");
        put("lithium", "锂");
        put("canary", "金丝雀");
        put("krypton", "氪");
        put("ferrite-core", "铁氧体核心");
        put("ferritecore", "铁氧体核心");
        put("entityculling", "实体渲染机制优化");
        put("entity-culling", "实体渲染机制优化");
        put("cull-leaves", "优化树叶渲染");
        put("cull-less-leaves", "优化树叶渲染");
        put("c2me", "C2ME 区块生成优化");
        put("c2me-fabric", "C2ME 区块生成优化");
        put("modernfix", "现代修复");
        put("modern-fix", "现代修复");
        put("very-many-fixes", "更多修复");
        put("dynamic-fps", "动态帧率");
        put("immediatelyfast", "即时快速");
        put("memoryleakfix", "内存泄漏修复");
        put("memory-leak-fix", "内存泄漏修复");
        put("lazy-language-loader", "懒加载语言");
        put("smoothboot", "Smooth Boot 平滑启动");
        put("starlight", "星光");
        put("lazydfu", "懒 DFU");
        put("fastload", "快速加载");
        put("moreculling", "更多剔除");
        put("particle-core", "粒子核心");
        put("dashloader", "Dash 加载器");
        put("analog-paintings", "模拟油画");
        put("interpolation-fix", "插值修复");
        put("chunk-sending", "区块发送优化");
        put("server-core", "服务端核心优化");
        put("enhanced-block-entities", "增强方块实体");
        put("ebe", "增强方块实体");
        put("translucency-fix", "半透明渲染修复");
        put("fabric-trims", "盔甲纹饰支持");

        // ---------- 光影 / 渲染 ----------
        put("iris", "Iris 光影加载器");
        put("iris-fabric", "Iris 光影加载器");
        put("optifine", "高清修复");
        put("oculus", "Oculus 光影加载器");
        put("shadersmod", "光影模组");
        put("complementary-reimagined", "Complementary Reimagined 光影");
        put("complementary-unbound", "Complementary Unbound 光影");
        put("bsl-shaders", "BSL 光影");
        put("sildurs-vibrant-shaders", "索德斯鲜活光影");
        put("sildurs-enhanced-default", "索德斯增强默认光影");
        put("sora-shaders", "索拉光影");
        put("chocapic13-shaders", "Chocapic13 光影");
        put("ptgi-remastered", "PTGI 重制光影");
        put("seus-renewed", "SEUS 焕新光影");
        put("makeup-ultra-fast-shaders", "MakeUp 极速光影");
        put("kawa-shaders", "Kawa 光影");
        put("rethinking-voxels", "Rethinking Voxels 光影");
        put("solashaders", "Solas 光影");
        put("photon-shader", "Photon 光影");
        put("nostalgia-shader", "Nostalgia 光影");
        put("fabulously-optimized", "妙不可言优化整合");
        put("vanilla-tweaks", "原版微调材质");
        put("continuity", "连接纹理");

        // ---------- API / 前置库 ----------
        put("fabric-api", "Fabric API");
        put("fabric-language-kotlin", "Fabric Kotlin 语言支持");
        put("fabric-language-kotlin-fork", "Fabric Kotlin 语言支持");
        put("quilted-fabric-api", "Quilted Fabric API");
        put("quilt-standard-libraries", "Quilt 标准库");
        put("qsl", "Quilt 标准库");
        put("architectury-api", "Architectury API");
        put("architectury", "Architectury API");
        put("cloth-config", "布料配置 API");
        put("cloth-config2", "布料配置 API");
        put("forge-config-api-port", "Forge 配置 API 移植");
        put("yet-another-config-lib", "YACL 配置库");
        put("yacl", "YACL 配置库");
        put("owo-lib", "owo lib 库");
        put("playeranimator", "玩家动画库");
        put("creativecore", "CreativeCore 核心");
        put("geckolib", "GeckoLib 动画库");
        put("gecko-lib", "GeckoLib 动画库");
        put("iceberg", "Iceberg 冰山");
        put("trinkets", "饰品栏 API");
        put("curios", "好奇饰品栏");
        put("curios-api", "好奇饰品栏 API");
        put("patchouli", "帕秋莉手册");
        put("bookshelf", "书架库");
        put("jei", "JEI 物品管理器");
        put("just-enough-items", "JEI 物品管理器");
        put("roughly-enough-items", "REI 物品管理器");
        put("rei", "REI 物品管理器");
        put("emi", "EMI 物品管理器");
        put("emi-fabric", "EMI 物品管理器");
        put("jade", "Jade 万物附着");
        put("jade-addons", "Jade 万物附着扩展");
        put("wthit", "WTHIT 附着的科技");
        put("hwyla", "HWYLA 附着的科技");
        put("modmenu", "模组菜单");
        put("mod-menu", "模组菜单");
        put("catalogue", "目录");
        put("configured", "配置界面");
        put("controlify", "控制器支持");
        put("puzzles-lib", "谜题库");
        put("citadel", "Citadel 库");
        put("geckolib-fabric", "GeckoLib 动画库");
        put("azurelib", "AzureLib 动画库");
        put("kotlinforforge", "Forge Kotlin 语言支持");
        put("fabric-language-kotlin-fork", "Fabric Kotlin 语言支持");
        put("balm", "Balm 桥接库");
        put("collective", "Collective 合集库");
        put("saturn", "土星优化");
        put("spark", "Spark 性能报告");
        put("spark-fabric", "Spark 性能报告");

        // ---------- 内容 / 玩法 ----------
        put("alexs-mobs", "阿莱克斯的生物");
        put("alexs-caves", "阿莱克斯的洞穴");
        put("alexs-caves-fabric", "阿莱克斯的洞穴");
        put("farmers-delight", "农夫乐事");
        put("farmersdelight", "农夫乐事");
        put("create", "机械动力");
        put("create-fabric", "机械动力");
        put("twilightforest", "暮色森林");
        put("aether", "天境");
        put("iceandfire", "冰与火之歌");
        put("dragon-survival", "龙之生存");
        put("botania", "植物魔法");
        put("blood-magic", "血魔法");
        put("biomesoplenty", "更多生物群系");
        put("terralith", "地形秘境");
        put("betterend", "更好的末地");
        put("betternether", "更好的下界");
        put("oh-the-biomes-weve-gone", "我们的生物群系");
        put("waystones", "路石");
        put("fwaystones", "快速路石");
        put("gravestone", "墓碑");
        put("corpse", "死亡尸体");
        put("tombstone", "坟墓");
        put("xaros-minimap", "Xaero 小地图");
        put("xaeros-minimap", "Xaero 小地图");
        put("xaeros-world-map", "Xaero 世界地图");
        put("journeymap", "旅行地图");
        put("voxelmap", "体素地图");
        put("pl3xmap", "Pl3xMap 网页地图");
        put("squaremap", "SquareMap 网页地图");
        put("dynmap", "Dynmap 网页地图");
        put("camera-utils", "相机工具");
        put("zoomify", "缩放");
        put("not-enough-animations", "更多动画");
        put("first-person-model", "第一人称模型");
        put("betterf3", "更好的 F3");
        put("apple-skin", "苹果皮");
        put("appleskin", "苹果皮");
        put("inventory-profiles-next", "快捷栏切换");
        put("litematica", "投影");
        put("malilib", "MaliLib 库");
        put("tweakeroo", "Tweakeroo 小助手");
        put("minihud", "迷你 HUD");
        put("worldedit", "创世神");
        put("better-advancements", "更好的进度");
        put("carry-on", "携带物品");
        put("creeper-overhaul", "苦力怕翻新");
        put("easy-magic", "简易附魔");
        put("easy-anvils", "简易铁砧");
        put("elevatorid", "电梯");
        put("ironchest", "铁箱子");
        put("mousetweaks", "鼠标手势优化");
        put("right-click-harvest", "右键收获");
        put("sound-physics-remastered", "声音物理重制");
        put("supplementaries", "附属");
        put("quark", "夸克");
        put("charm", "魅力");
        put("custom-splash-screen", "自定义加载画面");
        put("seamless-loading-screen", "无缝加载界面");
        put("yungs-better-mineshafts", "更好的矿井");
        put("yungs-better-strongholds", "更好的要塞");
        put("yungs-better-dungeons", "更好的地牢");
        put("yungs-better-nether-fortresses", "更好的下界堡垒");
        put("yungs-bridges", "更好的桥梁");
        put("yungs-api", "YUNG's API");
        put("entity-model-features", "实体模型特性");
        put("emf", "实体模型特性");
        put("entity-texture-features", "实体纹理特性");
        put("etf", "实体纹理特性");
        put("netherportalfix", "下界传送门修复");
        put("easiervillagertrading", "简化村民交易");
        put("villager-trades", "简化村民交易");
        put("calibrated-access", "校准访问");
        put("polytone", "Polytone 音色");
        put("ambient-environment", "环境音效");
        put("sound-replacements", "音效替换");
        put("mobs-properties", "生物属性");
        put("wandering-trapper", "流浪猎人");

        // ---------- 材质包 ----------
        put("faithful", "Faithful 32x 材质");
        put("faithful-32x", "Faithful 32x 材质");
        put("xekr-vanilla-tweaks", "XeKr 原版高亮");
        put("puredbcraft", "PureBDcraft 材质");
        put("stay-true", "Stay True 材质");
        put("bare-bones", "Bare Bones 材质");
        put("jerms-better-leaves", "Jerm 更好的树叶");
        put("modernity", "Modernity 材质");
        put("john-smith-legacy", "John Smith 遗产材质");
        put("dokucraft", "DokuCraft 材质");
        put("soartex-fanver", "Soartex 粉丝版材质");
        put("mizunos-16-craft", "Mizuno's 16 Craft 材质");
        put("conquest", "Conquest 材质");
        put("excalibur", "Excalibur 材质");
        put("blocks-of-the-past", "过去之块材质");
        put("vanilla-tweaks-textures", "原版微调材质");

        // ---------- 常用描述汉化 ----------
        desc("sodium", "一个高性能的渲染引擎优化模组，大幅提升 Minecraft 帧率与画面流畅度。");
        desc("iris", "现代光影加载器，兼容 OptiFine 光影包，与钠等优化模组搭配使用。");
        desc("optifine", "经典优化模组，提供高清画质、光影支持与游戏性能优化。");
        desc("fabric-api", "Fabric 模组生态的核心 API 前置，绝大多数 Fabric 模组都需要它。");
        desc("jei", "物品管理器，按配方查看物品合成与用途。");
        desc("roughly-enough-items", "物品管理器，支持查看配方与用途，兼容性更好的 REI。");
        desc("emi", "新一代物品管理器，快速、可扩展，支持查看配方与用途。");
        desc("modmenu", "在游戏中查看已安装 Mod 列表与信息的界面模组。");
        desc("create", "以机械动力为核心玩法的大型模组，齿轮传动、自动化机器与更多创意机械。");
        desc("alexs-mobs", "为 Minecraft 添加大量新生物的扩展模组，每个生物都有独特机制。");
        desc("lithium", "轻量级通用优化模组，提升服务端与单机游戏整体性能。");
        desc("entityculling", "利用路径追踪跳过不可见实体/方块渲染，显著提升帧率。");
        desc("cloth-config", "模组配置界面库，许多模组用它提供图形化设置页。");
        desc("patchouli", "模组内嵌的图文手册框架，用于显示模组教程与百科。");
    }

    private static void put(String key, String zh) {
        NAMES.put(key.toLowerCase(Locale.ROOT), zh);
    }

    private static void desc(String key, String zh) {
        DESCS.put(key.toLowerCase(Locale.ROOT), zh);
    }

    private static void w(String key, String zh) {
        WORDS.put(key.toLowerCase(Locale.ROOT), zh);
    }

    private static void cat(String key, String zh) {
        CATS.put(key.toLowerCase(Locale.ROOT), zh);
    }

    // ---------- 通用词表 / 分类表（放静态块尾，便于与精选词表区分） ----------

    static {
        // 类型与形态
        w("shader", "光影");
        w("shaders", "光影");
        w("shaderpack", "光影包");
        w("shaderpacks", "光影包");
        w("resourcepack", "材质包");
        w("resourcepacks", "材质包");
        w("resource", "材质");
        w("pack", "包");
        w("packs", "包");
        w("modpack", "整合包");
        w("modpacks", "整合包");
        w("mod", "模组");
        w("mods", "模组");
        w("texture", "材质");
        w("textures", "材质");
        w("pack.png", "材质包");
        // 性能与体验
        w("performance", "性能");
        w("optimized", "优化");
        w("optimization", "优化");
        w("optimizations", "优化");
        w("fps", "帧率");
        w("memory", "内存");
        w("chunk", "区块");
        w("chunks", "区块");
        w("render", "渲染");
        w("rendering", "渲染");
        w("graphics", "画面");
        w("visual", "视觉");
        w("visuals", "视觉");
        w("effects", "特效");
        w("effect", "特效");
        w("particles", "粒子");
        w("shadows", "阴影");
        w("reflections", "反射");
        w("bloom", "泛光");
        w("fog", "雾");
        w("clouds", "云");
        w("lighting", "光照");
        w("light", "光");
        w("lights", "光照");
        w("smooth", "顺滑");
        w("dynamic", "动态");
        w("fast", "快速");
        w("faster", "更快");
        w("fastload", "快速加载");
        w("speed", "速度");
        w("boost", "加速");
        w("booster", "加速器");
        w("fix", "修复");
        w("fixes", "修复");
        w("bugfix", "修复");
        w("patch", "补丁");
        w("patches", "补丁");
        w("tweak", "微调");
        w("tweaks", "微调");
        w("core", "核心");
        w("engine", "引擎");
        w("framework", "框架");
        w("loader", "加载器");
        w("loading", "加载");
        w("startup", "启动");
        w("config", "配置");
        w("configured", "配置");
        w("options", "选项");
        w("settings", "设置");
        w("profile", "配置");
        w("profiles", "配置");
        w("preset", "预设");
        w("presets", "预设");
        w("debug", "调试");
        w("logger", "日志");
        w("crash", "崩溃");
        w("backup", "备份");
        w("backups", "备份");
        w("save", "存档");
        w("saves", "存档");
        w("sync", "同步");
        w("cloud", "云端");
        w("network", "网络");
        w("connection", "连接");
        w("proxy", "代理");
        w("security", "安全");
        w("permission", "权限");
        w("permissions", "权限");
        w("admin", "管理");
        w("manager", "管理器");
        w("editor", "编辑器");
        w("viewer", "查看器");
        w("browser", "浏览器");
        w("gallery", "图库");
        w("library", "库");
        w("lib", "库");
        w("collection", "合集");
        w("edition", "版");
        w("version", "版本");
        w("beta", "测试版");
        w("alpha", "内测版");
        w("release", "正式版");
        w("lite", "轻量版");
        w("lightweight", "轻量版");
        w("plus", "增强");
        w("extra", "扩展");
        w("extras", "扩展");
        w("expanded", "扩展版");
        w("expansion", "扩展包");
        w("enhanced", "增强");
        w("improved", "改进版");
        w("advanced", "进阶");
        w("complete", "完整版");
        w("full", "完整");
        w("better", "更好的");
        w("best", "最佳");
        w("more", "更多");
        w("simple", "简约");
        w("simply", "简约");
        w("modern", "现代");
        w("classic", "经典");
        w("legacy", "传承版");
        w("remastered", "重制版");
        w("redux", "重制");
        w("revived", "复兴版");
        w("reimagined", "重想版");
        w("unbound", "无界版");
        w("vanilla", "原版");
        w("tools", "工具");
        w("tool", "工具");
        w("utilities", "实用工具");
        w("utility", "实用工具");
        w("api", "API");
        // 世界与内容
        w("world", "世界");
        w("worlds", "世界");
        w("map", "地图");
        w("maps", "地图");
        w("minimap", "小地图");
        w("waypoint", "路径点");
        w("waypoints", "路径点");
        w("hud", "界面");
        w("ui", "界面");
        w("gui", "界面");
        w("menu", "菜单");
        w("screen", "界面");
        w("inventory", "物品栏");
        w("items", "物品");
        w("item", "物品");
        w("blocks", "方块");
        w("block", "方块");
        w("mobs", "生物");
        w("mob", "生物");
        w("biomes", "群系");
        w("biome", "群系");
        w("structures", "结构");
        w("structure", "结构");
        w("caves", "洞穴");
        w("cave", "洞穴");
        w("village", "村庄");
        w("villages", "村庄");
        w("dungeon", "地牢");
        w("dungeons", "地牢");
        w("bosses", "首领");
        w("boss", "首领");
        w("animals", "动物");
        w("pets", "宠物");
        w("dragons", "龙");
        w("dragon", "龙");
        w("ocean", "海洋");
        w("river", "河流");
        w("desert", "沙漠");
        w("jungle", "丛林");
        w("swamp", "沼泽");
        w("mountain", "山地");
        w("mountains", "山地");
        w("snow", "雪");
        w("ice", "冰");
        w("fire", "火焰");
        w("lava", "岩浆");
        w("portal", "传送门");
        w("portals", "传送门");
        w("teleport", "传送");
        w("dimension", "维度");
        w("dimensions", "维度");
        w("nether", "下界");
        w("end", "末地");
        w("overworld", "主世界");
        w("seasons", "季节");
        w("weather", "天气");
        w("night", "夜晚");
        w("day", "白天");
        w("water", "水");
        w("waves", "波浪");
        // 玩法
        w("combat", "战斗");
        w("magic", "魔法");
        w("tech", "科技");
        w("technology", "科技");
        w("storage", "储存");
        w("energy", "能源");
        w("automation", "自动化");
        w("farming", "农业");
        w("food", "食物");
        w("weapons", "武器");
        w("armor", "盔甲");
        w("crafting", "合成");
        w("craft", "合成");
        w("recipes", "配方");
        w("recipe", "配方");
        w("quests", "任务");
        w("quest", "任务");
        w("adventure", "冒险");
        w("survival", "生存");
        w("creative", "创造");
        w("rpg", "RPG");
        w("multiplayer", "多人");
        w("server", "服务器");
        w("client", "客户端");
        w("economy", "经济");
        w("shop", "商店");
        w("trade", "交易");
        w("trading", "交易");
        w("transport", "运输");
        w("vehicles", "载具");
        w("machines", "机器");
        w("machine", "机器");
        w("pipes", "管道");
        w("cables", "线缆");
        w("wires", "电线");
        w("redstone", "红石");
        w("railway", "铁路");
        w("trains", "列车");
        w("boats", "船只");
        w("planes", "飞机");
        w("aircraft", "飞行器");
        w("cars", "汽车");
        w("elevators", "电梯");
        w("bridges", "桥梁");
        w("towers", "塔");
        w("castle", "城堡");
        w("city", "城市");
        w("decoration", "装饰");
        w("decorative", "装饰");
        w("furniture", "家具");
        w("garden", "花园");
        w("plants", "植物");
        w("flowers", "花卉");
        w("trees", "树木");
        w("leaves", "树叶");
        w("grass", "草");
        w("ores", "矿石");
        w("ore", "矿石");
        w("gems", "宝石");
        w("crystals", "水晶");
        w("copper", "铜");
        w("iron", "铁");
        w("gold", "金");
        w("emerald", "绿宝石");
        w("diamond", "钻石");
        w("netherite", "下界合金");
        w("enchanting", "附魔");
        w("enchant", "附魔");
        w("potions", "药水");
        w("brewing", "酿造");
        w("hunger", "饥饿");
        w("thirst", "口渴");
        w("temperature", "温度");
        w("health", "生命");
        w("damage", "伤害");
        w("xp", "经验");
        w("levels", "等级");
        w("skills", "技能");
        w("classes", "职业");
        w("spells", "法术");
        w("rituals", "仪式");
        w("altars", "祭坛");
        // 声音与文字
        w("sound", "音效");
        w("sounds", "音效");
        w("music", "音乐");
        w("voice", "语音");
        w("chat", "聊天");
        w("audio", "音频");
        w("video", "视频");
        w("subtitles", "字幕");
        w("language", "语言");
        w("font", "字体");
        w("fonts", "字体");
        w("translation", "翻译");
        w("localization", "本地化");
        w("command", "命令");
        w("commands", "命令");
        w("keybind", "按键");
        w("keys", "按键");
        w("input", "输入");
        w("controller", "手柄");
        w("mouse", "鼠标");
        w("camera", "相机");
        w("screenshot", "截图");
        w("replay", "回放");
        w("recording", "录制");
        // 光影包/材质包常见风格词
        w("realistic", "写实");
        w("fantasy", "幻想");
        w("cartoon", "卡通");
        w("colorful", "多彩");
        w("vibrant", "鲜活");
        w("pastel", "柔和");
        w("medieval", "中世纪");
        w("modernity", "现代感");
        w("themed", "主题");
        w("simplistic", "极简");
        w("detailed", "细节");
        w("high", "高");
        w("low", "低");
        w("quality", "质量");
        w("resolution", "分辨率");
        w("reflective", "反射");
        w("hdr", "HDR");
        w("pbr", "PBR");
        w("potato", "低配");
        w("favorite", "精选");
        w("official", "官方");
        w("community", "社区");
        w("hd", "高清");
        w("uhd", "超高清");
        w("craft", "工艺");
        w("faithful", "忠实");
        w("bare", "极简");
        w("bones", "骨架");
        w("distant", "遥远");
        w("horizons", "地平线");
        w("horizon", "地平线");
        w("photon", "光子");
        w("bliss", "宁静");
        w("mellow", "柔和");
        w("rethinking", "重思");
        w("voxels", "体素");
        w("complementary", "互补");
        w("duper", "超级");
        w("super", "超级");
        w("sky", "天空");
        w("skyblock", "空岛");
        w("immersive", "沉浸");
        w("realism", "写实");
        w("ambient", "环境");
        w("environment", "环境");
        w("atmosphere", "氛围");
        w("cinematic", "电影感");
        w("stylized", "风格化");
        w("minimal", "极简");
        w("clean", "干净");
        w("crisp", "清晰");
        w("sharp", "锐利");

        // 分类（Modrinth categories 字段）
        cat("optimization", "优化");
        cat("utility", "实用");
        cat("decoration", "装饰");
        cat("worldgen", "世界生成");
        cat("adventure", "冒险");
        cat("mobs", "生物");
        cat("equipment", "装备");
        cat("food", "食物");
        cat("magic", "魔法");
        cat("technology", "科技");
        cat("storage", "储存");
        cat("transportation", "运输");
        cat("library", "前置库");
        cat("cursed", "鬼畜");
        cat("minigame", "小游戏");
        cat("game-mechanics", "游戏机制");
        cat("management", "管理");
        cat("social", "社交");
        cat("economy", "经济");
        cat("combat", "战斗");
        cat("brewing", "酿造");
        cat("harvesting", "采集");
        cat("automation", "自动化");
        cat("energy", "能源");
        cat("redstone", "红石");
        cat("structures", "建筑结构");
        cat("biomes", "生物群系");
        cat("dimensions", "维度");
        cat("mobs", "生物");
        cat("fabric", "Fabric");
        cat("forge", "Forge");
        cat("neoforge", "NeoForge");
        cat("quilt", "Quilt");
        cat("realistic", "写实");
        cat("fantasy", "幻想");
        cat("semi-realistic", "半写实");
        cat("cartoon", "卡通");
        cat("colorful", "多彩");
        cat("low-end", "低配置");
        cat("high-end", "高配置");
        cat("potato", "低配");
        cat("vanilla-like", "原版风格");
        cat("pbr", "PBR");
        cat("reflections", "反射");
        cat("bloom", "泛光");
        cat("shadows", "阴影");
        cat("path-tracing", "路径追踪");
        cat("screenshot", "截图向");
        cat("themed", "主题");
        cat("simplistic", "简约");
        cat("medieval", "中世纪");
        cat("modern", "现代");
        cat("decorative", "装饰");
        cat("audio", "音效");
        cat("minecraft", "原版风");
        cat("challenging", "硬核");
        cat("kitchen-sink", "大杂烩");
        cat("lightweight", "轻量");
        cat("multi-player", "多人");
        cat("quests", "任务");
        cat("sci-fi", "科幻");
        cat("exploration", "探索");
        cat("skyblock", "空岛");
        cat("hardcore", "硬核");
        cat("combat", "战斗");
        cat("blocks", "方块");
        cat("items", "物品");
        cat("entities", "实体");
        cat("fonts", "字体");
        cat("gui", "界面");
        cat("environment", "环境");
        cat("core-shaders", "核心光影");
        cat("mod-support", "模组支持");
        // 光影包官网常见标签（Complementary / BSL 等项目都带这些 slug）
        cat("atmosphere", "氛围");
        cat("atmospheric", "氛围");
        cat("colored-lighting", "彩色光照");
        cat("coloured-lighting", "彩色光照");
        cat("foliage", "植被");
        cat("iris", "Iris");
        cat("optifine", "OptiFine");
        cat("high", "高画质");
        cat("medium", "中画质");
        cat("low", "低画质");
        cat("reflective", "反射");
        cat("water", "水面");
        cat("clouds", "云层");
        cat("sun", "太阳");
        cat("weather", "天气");
        cat("performance", "性能");
        cat("tweak", "微调");
        cat("tweaks", "微调");
        cat("lighting", "光照");
        cat("cursed", "鬼畜");
        cat("survival", "生存");
        cat("vanilla", "原版");
        cat("semi-realistic", "半写实");
    }

    private ModNames() {
    }

    /** 精选中文名（未命中返回 null）。 */
    public static String nameZh(String slug, String title) {
        return lookup(slug, title, NAMES);
    }

    /** 精选中文描述（未命中返回 null）。 */
    public static String descZh(String slug, String title) {
        return lookup(slug, title, DESCS);
    }

    /** 分类中文名（未知分类原样返回）。 */
    public static String categoryZh(String slug) {
        if (slug == null) return "";
        String zh = CATS.get(slug.trim().toLowerCase(Locale.ROOT));
        return zh == null ? slug : zh;
    }

    /** 多个分类拼成「渲染 / 优化」（去重、保持顺序）。 */
    public static String catsZh(java.util.List<String> cats) {
        if (cats == null || cats.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String c : cats) {
            if (c == null || c.isBlank()) continue;
            String zh = categoryZh(c);
            if (zh.isBlank() || sb.indexOf(zh) >= 0) continue;
            if (sb.length() > 0) sb.append(" / ");
            sb.append(zh);
        }
        return sb.toString();
    }

    /**
     * 联网翻译还没回来（或者被限流）时的中文占位简介：
     * 由「标题 + 下载类型 + 官网分类」现拼一句中文，保证卡片上看到的是中文，
     * 机翻结果到了再替换成官网原简介的中文版本。
     */
    public static String summaryZh(String titleZh, java.util.List<String> cats, String kindZh) {
        String kind = (kindZh == null || kindZh.isBlank()) ? "资源" : kindZh;
        String name = titleZh == null || titleZh.isBlank() ? "该项目" : "「" + titleZh + "」";
        String cs = catsZh(cats);
        StringBuilder sb = new StringBuilder(name).append("是").append(kind);
        if (!cs.isBlank()) sb.append("，官网分类：").append(cs);
        sb.append("。点开可看官网配图与完整介绍。");
        return sb.toString();
    }

    /**
     * 下载中心卡片/详情页标题：
     *   精选词表 → 逐词组合（品牌词保留原文） → 原文（光影/材质/整合包补中文类型后缀）。
     * 这样「Photon Shaders」→「光子 光影」、「MakeUp - Ultra Fast」→「MakeUp - 极致 快速」，
     * 词表未收录也不会整条英文；已带类型词（Shaders / Modpack…）不再重复追加。
     */
    public static String title(String slug, String title, String kindZh) {
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) return "";
        String direct = lookup(slug, t, NAMES);
        if (direct != null) return direct;
        String comp = compose(t);
        if (comp != null) return comp;
        if (kindZh != null && !hasTypeWord(t) && !containsCjk(t)) return t + " " + kindZh;
        return t;
    }

    /** 逐词翻译标题；一个词都没命中时返回 null（表示保持原文）。 */
    public static String compose(String title) {
        if (title == null) return null;
        StringBuilder out = new StringBuilder();
        boolean any = false;
        int i = 0;
        int n = title.length();
        while (i < n) {
            char c = title.charAt(i);
            if (isSep(c)) {
                out.append(c);
                i++;
                continue;
            }
            int j = i;
            while (j < n && !isSep(title.charAt(j))) j++;
            String word = title.substring(i, j);
            String zh = wordZh(word);
            if (zh != null) {
                out.append(zh);
                any = true;
            } else {
                out.append(word);
            }
            i = j;
        }
        if (!any) return null;
        String s = out.toString().replaceAll("[ \\t]{2,}", " ").trim();
        // 中文之间多余的空格去掉
        s = s.replaceAll("(?<=[\\u4e00-\\u9fff，、：])\\s+(?=[\\u4e00-\\u9fff，、：])", "");
        return s;
    }

    private static String wordZh(String word) {
        if (word == null || word.isEmpty()) return null;
        // 去掉首尾引号/标点（Xaero's 这类所有格保留撇号）
        String core = word.replaceAll("^[`'\"“”‘’\\(\\[]+|[`'\"“”‘’\\)\\]]+$", "");
        if (core.isEmpty()) return null;
        String key = core.toLowerCase(Locale.ROOT);
        String zh = NAMES.get(key);
        if (zh == null) zh = WORDS.get(key);
        if (zh == null && key.length() > 3 && key.endsWith("s")) {
            zh = WORDS.get(key.substring(0, key.length() - 1));
        }
        if (zh == null && key.startsWith("the ")) zh = WORDS.get(key.substring(4));
        return zh;
    }

    private static boolean isSep(char c) {
        return Character.isWhitespace(c) || c == '-' || c == '–' || c == '—' || c == '|'
                || c == '/' || c == ':' || c == '：' || c == '、' || c == '，' || c == ','
                || c == '.' || c == '(' || c == ')' || c == '[' || c == ']';
    }

    /** 标题里是否已经含有类型词（避免「Photon Shaders 光影」这种重复）。 */
    private static boolean hasTypeWord(String t) {
        String low = t.toLowerCase(Locale.ROOT);
        return low.contains("shader") || low.contains("resource") || low.contains("texture")
                || low.contains("modpack") || low.contains("pack") || containsCjk(t);
    }

    /** 是否含中日韩汉字。 */
    public static boolean containsCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
            if (c >= 0x3400 && c <= 0x4DBF) return true;
        }
        return false;
    }

    /**
     * 显示名称：有汉化 → 中文名；无汉化 → 原名。
     * 早期版本会拼成「中文名 (原名)」，在卡片窄标题里几乎必然被截断成半截英文（实测 Q22），
     * 这里只保留中文名，英文原名在详情页与搜索结果里仍可看到。
     */
    public static String display(String slug, String title) {
        String zh = lookup(slug, title, NAMES);
        if (zh == null) return title == null ? "" : title;
        String t = title == null ? "" : title;
        if (zh.equals(t) || t.contains(zh)) return t;
        return zh;
    }

    /** 描述：有汉化 → 中文描述；无 → 原文。 */
    public static String desc(String slug, String title, String description) {
        String zh = lookup(slug, title, DESCS);
        return zh != null ? zh : (description == null ? "" : description);
    }

    private static String lookup(String slug, String title, Map<String, String> table) {
        if (slug != null && !slug.isBlank()) {
            String v = table.get(slug.toLowerCase(Locale.ROOT));
            if (v != null) return v;
        }
        if (title != null && !title.isBlank()) {
            String v = table.get(title.toLowerCase(Locale.ROOT));
            if (v != null) return v;
        }
        return null;
    }

    /**
     * 中英文搜索支持：输入中文名（如「钠」「小地图」）时，返回汉化表中所有
     * 中文名与关键词匹配的条目对应的英文 slug 列表，用于扩展搜索关键词。
     * 英文关键词通常返回空，由搜索 API 原生处理。
     */
    public static List<String> searchKeys(String query) {
        if (query == null || query.isBlank()) return List.of();
        String q = query.trim().toLowerCase(Locale.ROOT);
        Set<String> out = new LinkedHashSet<>();
        for (Map.Entry<String, String> e : NAMES.entrySet()) {
            String zh = e.getValue().toLowerCase(Locale.ROOT);
            if (zh.contains(q) || q.contains(zh)) {
                out.add(e.getKey());
            }
        }
        return new ArrayList<>(out);
    }
}
