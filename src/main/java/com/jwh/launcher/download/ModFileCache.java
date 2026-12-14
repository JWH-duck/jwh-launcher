package com.jwh.launcher.download;

import com.jwh.launcher.util.IntegrityGuard;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 整合包内容文件缓存（按清单里的 sha1 存放）。
 *
 * <p>为什么需要：清单式整合包（.mrpack / CurseForge 导出包）本身不带 mods，
 * 包里只有一份文件清单，一个 1.2GB 的整合包每次导入都要重新下载 400+ 个 jar。
 * 玩家删掉实例重装、或者同一个包导到两个实例，都会把这份流量重复跑一遍。</p>
 *
 * <p>缓存怎么用：下载完成的文件按 sha1 存一份到 {@code <游戏目录>/jwh-cache/modfiles}，
 * 下次导入先在缓存里找，命中就直接铺进实例。铺进去的仍是实例自己的文件，
 * 不做「多实例共用一个目录」，版本隔离语义不变。</p>
 *
 * <p>一律用真实复制，不用硬链接：硬链接会让缓存与实例共享同一份内容，
 * 玩家或工具改动实例里的 jar 会写穿缓存，下次别的实例就装进一个被改过的文件。
 * 1.6GB 的整合包复制一遍是十几秒，比起重新下载几分钟仍是数量级的改善。</p>
 */
public final class ModFileCache {

    /** sha1 至少 8 位才当作有效键，避免清单里写了个占位串时把缓存搞乱。 */
    private static final int MIN_KEY_LEN = 8;

    private final Path root;

    public ModFileCache(Path cacheRoot) {
        this.root = cacheRoot == null ? null : cacheRoot.resolve("modfiles");
    }

    /** 缓存文件落点：modfiles/<sha1 前两位>/<sha1>，两层避免单目录塞几十万个文件。 */
    private Path pathOf(String sha1) {
        return root.resolve(sha1.substring(0, 2)).resolve(sha1);
    }

    /**
     * 查缓存。大小不一致，或内容 SHA-1 与清单对不上，都视为坏文件并顺手删掉，
     * 返回 null 让调用方重新下载。只比大小会放过「长度正确、字节被写坏」的文件。
     *
     * @param sha1     清单里的 sha1，为 null 或过短时直接不命中
     * @param expected 清单声明的大小，&lt;0 表示未知（此时不做大小校验）
     * @return 可用的缓存文件路径，或 null
     */
    public Path lookup(String sha1, long expected) {
        if (root == null || sha1 == null || sha1.length() < MIN_KEY_LEN) return null;
        Path p = pathOf(sha1);
        try {
            if (!Files.isRegularFile(p)) return null;
            if (expected > 0 && Files.size(p) != expected) {
                Files.deleteIfExists(p);
                return null;
            }
            if (!IntegrityGuard.sha1Matches(p, sha1)) {
                Files.deleteIfExists(p);
                return null;
            }
            return p;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 把刚下载完的文件收进缓存：真实复制一份，与实例文件互不影响。
     * 收之前先按清单 SHA-1 校验源文件；缓存里已有同名文件时也校验内容，
     * 坏缓存会被删掉重写，不能因为「文件名对」就一直留着。
     *
     * @return 缓存里确实有这个正确文件时返回 true
     */
    public boolean store(Path downloaded, String sha1) {
        if (root == null || sha1 == null || sha1.length() < MIN_KEY_LEN) return false;
        if (downloaded == null || !Files.isRegularFile(downloaded)) return false;
        Path dst = pathOf(sha1);
        try {
            if (Files.isRegularFile(dst)) {
                if (IntegrityGuard.sha1Matches(dst, sha1)) return true;
                Files.deleteIfExists(dst);
            }
            if (!IntegrityGuard.sha1Matches(downloaded, sha1)) return false;
            Files.createDirectories(dst.getParent());
            Files.copy(downloaded, dst, StandardCopyOption.REPLACE_EXISTING);
            return IntegrityGuard.sha1Matches(dst, sha1);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 把缓存文件铺到实例目标路径。目标已存在且内容正确时不动它；
     * 目标存在但 SHA-1 不对时删掉重铺。复制完成后再校验一次落盘内容。
     *
     * @return 铺成功且内容正确时返回 true
     */
    public boolean materialize(Path cached, Path dest, String sha1) {
        if (cached == null || dest == null) return false;
        try {
            if (Files.isRegularFile(dest) && Files.size(dest) > 0) {
                if (sha1 == null || sha1.isBlank() || IntegrityGuard.sha1Matches(dest, sha1)) return true;
                Files.deleteIfExists(dest);
            }
            if (dest.getParent() != null) Files.createDirectories(dest.getParent());
            Files.copy(cached, dest, StandardCopyOption.REPLACE_EXISTING);
            if (!Files.isRegularFile(dest) || Files.size(dest) == 0) return false;
            return sha1 == null || sha1.isBlank() || IntegrityGuard.sha1Matches(dest, sha1);
        } catch (Exception e) {
            return false;
        }
    }

    /** 兼容旧调用：没有期望 SHA-1 时只校验文件存在且非空。 */
    public boolean materialize(Path cached, Path dest) {
        return materialize(cached, dest, null);
    }

    /** 缓存根目录（首次写入前可能不存在）。 */
    public Path root() {
        return root;
    }
}
