package com.jwh.launcher.game;

import com.jwh.launcher.config.LauncherConfig;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 实例显示名（存放在 {@code versions/<id>/.jwh-instance.json}）。
 *
 * <p>只影响界面展示：版本 id、目录名、启动参数、联机房间、更新比对一律仍按 id 走，
 * 所以改名不会影响已建存档与既有实例。放在实例目录内而不是全局配置里，
 * 实例被删除或整包搬走时名字自然跟随。</p>
 *
 * <p>字段：{@code name} 为自定义名（空 = 没自定义过）；{@code packName} 为整合包导入时的原名
 * （中文名也保留，目录 id 仍是清洗后的小写串）；{@code source} 为导入格式（CurseForge/Modrinth/HMCL 等）。</p>
 */
public final class InstanceMeta {

    /** 元数据文件名（实例目录内）。 */
    public static final String FILE = ".jwh-instance.json";

    private InstanceMeta() {
    }

    /** 一条实例元数据。 */
    public record Meta(String name, String packName, String source) {
        /** 是否设置过自定义名。 */
        public boolean hasCustomName() {
            return name != null && !name.isBlank();
        }

        /** 最终用于展示的名称：自定义名优先，其次整合包原名；都没有返回 null。 */
        public String effectiveName() {
            if (hasCustomName()) return name.trim();
            return packName == null || packName.isBlank() ? null : packName.trim();
        }
    }

    public static Path file(LauncherConfig cfg, String id) {
        return cfg.versionsPath().resolve(id).resolve(FILE);
    }

    /** 读取元数据；实例没有该文件或文件损坏时返回 null。 */
    public static Meta read(LauncherConfig cfg, String id) {
        if (cfg == null || id == null || id.isBlank()) return null;
        Path f = file(cfg, id);
        if (!Files.isRegularFile(f)) return null;
        try {
            JSONObject o = new JSONObject(Files.readString(f, StandardCharsets.UTF_8));
            return new Meta(o.optString("name", ""), o.optString("packName", ""), o.optString("source", ""));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 整合包导入时调用：把整合包清单里的原名记下来，实例列表直接显示它，
     * 不再退化成目录 id（此前玩家看到的「不显示整合包名称」就是这个原因）。
     *
     * @param packName 整合包清单里的名称（允许中文/空格，不做清洗）
     * @param source   导入格式，如 CurseForge / Modrinth / HMCL / MCBBS / MultiMC
     */
    public static void writeImport(LauncherConfig cfg, String id, String packName, String source) {
        if (packName == null || packName.isBlank()) return;
        write(cfg, id, "", packName.trim(), source);
    }

    /** 设置自定义名；{@code name} 为空白时视为恢复默认（只保留整合包原名）。 */
    public static void rename(LauncherConfig cfg, String id, String name) {
        Meta old = read(cfg, id);
        String pack = old == null ? "" : old.packName();
        String src = old == null ? "" : old.source();
        write(cfg, id, name == null ? "" : name.trim(), pack, src);
    }

    private static void write(LauncherConfig cfg, String id, String name, String pack, String source) {
        if (cfg == null || id == null || id.isBlank()) return;
        // 实例目录不存在就什么都不写：避免改名一个已删除的实例时顺手建出一个空目录
        if (!Files.isDirectory(cfg.versionsPath().resolve(id))) return;
        Path f = file(cfg, id);
        try {
            String n = name == null ? "" : name.trim();
            String p = pack == null ? "" : pack.trim();
            if (n.isEmpty() && p.isEmpty()) {
                // 没有任何名称信息就不要留空文件，实例回到纯 id 显示
                Files.deleteIfExists(f);
                return;
            }
            Files.createDirectories(f.getParent());
            JSONObject o = new JSONObject();
            o.put("name", n);
            o.put("packName", p);
            o.put("source", source == null ? "" : source);
            o.put("updatedAt", LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
            Files.writeString(f, o.toString(2), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            // 名字写不进去不影响启动，只是列表退化为默认名称
        }
    }
}
