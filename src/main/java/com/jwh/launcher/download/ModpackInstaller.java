package com.jwh.launcher.download;

import com.jwh.launcher.config.LauncherConfig;
import com.jwh.launcher.game.GameInstaller;
import com.jwh.launcher.game.InstanceMeta;
import com.jwh.launcher.loader.FabricQuiltInstaller;
import com.jwh.launcher.loader.ForgeInstaller;
import com.jwh.launcher.util.Http;
import com.jwh.launcher.util.IntegrityGuard;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 整合包（Modrinth .mrpack）安装器。
 * 流程：下载 .mrpack → 解析 modrinth.index.json →
 * 先装好依赖加载器（或原版）作为基础版本 → 复制为独立实例 →
 * 按 index.files 下载 mods / 配置等文件 → 释放 overrides 覆盖。
 * 支持两种入口：在线（下载中心）与本地文件（拖入 .mrpack 导入）。
 */
public class ModpackInstaller {

    public interface Listener {
        /** step 为当前阶段描述；done/total 为当前阶段进度。 */
        void onProgress(String step, int done, int total);

        /** 当前阶段真实字节进度（下载大文件时优先用于进度条；总字节未知时不回调）。 */
        default void onBytes(String step, long bytesDone, long bytesTotal) {
        }
    }

    private final LauncherConfig config;
    /** 是否允许 Modrinth 文件走自有中继。拖入的本地包原地安装关闭，走玩家自己的网络。 */
    private boolean allowRelay = true;

    public ModpackInstaller(LauncherConfig config) {
        this.config = config;
    }

    /** 本地包原地安装时关闭中继：玩家的流量不进自有服务器。 */
    public void setAllowRelay(boolean allow) {
        this.allowRelay = allow;
    }

    /**
     * 在线安装整合包（下载中心用）。
     * @return 安装后的独立版本 id（主页可直接启动）
     */
    /** 当前下载控制（取消标志）；null 表示不可取消。 */
    private com.jwh.launcher.util.Http.DownloadControl ctl;

    public void setDownloadControl(com.jwh.launcher.util.Http.DownloadControl c) {
        this.ctl = c;
    }

    public String install(String projectId, ModrinthApi.Version version, Listener listener) throws Exception {
        ModrinthApi api = new ModrinthApi();
        ModrinthApi.Project proj = api.project(projectId);
        ModrinthApi.File mrpack = version.primaryFile();
        if (mrpack == null) {
            throw new IllegalStateException("该整合包版本没有可下载的文件。");
        }
        String packId = sanitize(proj.slug());
        if (packId.isBlank()) {
            throw new IllegalStateException("整合包 slug 无效，无法创建版本目录。");
        }

        // 1. 下载 .mrpack（大整合包可达 100MB+；用户网络实测慢速波动 30-150KB/s，
        // 预算按大小放宽：30KB/s 悲观速率 + 300s 余量（失败不删半截、可续传，放宽只防误杀）
        Path tmp = Files.createTempFile("mrpack-", ".mrpack");
        try {
            if (listener != null) listener.onProgress("下载整合包文件 " + mrpack.filename(), 0, 1);
            if (ctl != null && ctl.isCancelled()) throw new IOException("整合包安装已取消");
            final long packSize = Math.max(1, mrpack.size());
            int budgetSec = (int) Math.min(7200, Math.max(900, packSize / 30_000L + 300));
            DownloadManager dm = new DownloadManager(1, new DownloadManager.ProgressListener() {
                @Override
                public void onProgress(int done, int total, long bytes, String label) {
                    if (listener != null) {
                        listener.onProgress("下载整合包文件 " + mrpack.filename(), done, total);
                        // 单文件按真实字节推进整体进度（0→100 连续，不虚报）
                        listener.onBytes("下载整合包文件 " + mrpack.filename(), bytes, packSize);
                    }
                }

                @Override
                public void onFinish(boolean success, int failed) {
                }
            }, 60, budgetSec, ctl);
            List<DownloadManager.Task> failed = dm.run(java.util.List.of(
                    new DownloadManager.Task(mrpack.url(), tmp, packSize, mrpack.filename(), null)));
            if (!failed.isEmpty()) {
                if (ctl != null && ctl.isCancelled()) throw new IOException("整合包安装已取消");
                StringBuilder sb = new StringBuilder("整合包文件下载失败：");
                int shown = 0;
                for (DownloadManager.Task t : failed) {
                    if (shown++ >= 4) break;
                    sb.append("\n· ").append(t.label());
                }
                if (failed.size() > 4) sb.append("\n· 等 ").append(failed.size()).append(" 个文件");
                sb.append("\n已自动切换过备用下载源，请检查网络后重试。");
                throw new IOException(sb.toString());
            }
            return installFromLocalFile(tmp, packId, listener);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * 下载中心点「安装」，但玩家手里已经有这个包：直接用他的文件，不再重复下载这几百 KB。
     * 文件不可用或读不出名称时回退到在线安装。
     */
    public String install(ModrinthApi.Version version, Path localMrpack, Listener listener) throws Exception {
        if (localMrpack == null || !Files.isRegularFile(localMrpack)) {
            return install(version.projectId(), version, listener);
        }
        String packId;
        try {
            packId = packIdOf(localMrpack);
        } catch (Exception ex) {
            return install(version.projectId(), version, listener);
        }
        if (packId == null || packId.isBlank()) {
            return install(version.projectId(), version, listener);
        }
        return installFromLocalFile(localMrpack, packId, listener);
    }

    /** 读 .mrpack 里 modrinth.index.json 的 name 并清洗成实例目录 id。 */
    private String packIdOf(Path mrpackFile) throws Exception {
        try (ZipFile zf = new ZipFile(mrpackFile.toFile())) {
            ZipEntry idx = findEntry(zf, "modrinth.index.json");
            if (idx == null) {
                throw new IllegalStateException("整合包格式损坏（缺少 modrinth.index.json）。");
            }
            try (InputStream in = zf.getInputStream(idx)) {
                JSONObject index = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                String name = index.optString("name", "");
                if (name.isBlank()) {
                    throw new IllegalStateException("整合包未声明名称，无法安装。");
                }
                return sanitize(name);
            }
        }
    }

    /**
     * 从本地 .mrpack 文件安装整合包（拖入导入用）。
     * packId 由包内 modrinth.index.json 的 name 生成。
     * @return 安装后的独立版本 id
     */
    public String installLocal(Path mrpackFile, Listener listener) throws Exception {
        String packId = packIdOf(mrpackFile);
        if (packId == null || packId.isBlank()) {
            throw new IllegalStateException("整合包名称无效，无法创建版本目录。");
        }
        return installFromLocalFile(mrpackFile, packId, listener);
    }

    /**
     * 安装核心：解析本地 .mrpack → 装依赖加载器 → 建独立实例 → 下载内容 → 释放 overrides。
     */
    private String installFromLocalFile(Path mrpack, String packId, Listener listener) throws Exception {
        // 同名实例已存在时自动加 -2 / -3 后缀，而不是直接报「已安装」：
        // 两次导入不同整合包、只是清洗后的实例名撞车（中文名会清洗成 _____）时，
        // 旧实现会把玩家拦下并提示一个他根本没装过的名字。
        {
            String base = packId;
            int n = 2;
            Path p = config.versionsPath().resolve(packId);
            while (n < 100 && Files.exists(p.resolve(packId + ".json"))) {
                packId = base + "-" + n++;
                p = config.versionsPath().resolve(packId);
            }
        }
        Path vd = config.versionsPath().resolve(packId);

        // 2. 解析 mrpack（zip）：读 modrinth.index.json；overrides（地图/配置/资源包）暂存内存，
        //    在基础版本复制完成后才释放（此前版本先释放再被清空目录，导致整合包地图与配置丢失）
        JSONObject index = null;
        java.util.Map<String, byte[]> overrides = new java.util.LinkedHashMap<>();
        try (ZipFile zf = new ZipFile(mrpack.toFile())) {
            String wrap = commonWrapPrefix(zf);
            for (java.util.Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String n = e.getName().replace('\\', '/');
                if (!wrap.isEmpty() && n.startsWith(wrap)) n = n.substring(wrap.length());
                if ("modrinth.index.json".equals(n)) {
                    try (InputStream in = zf.getInputStream(e)) {
                        index = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                } else if (n.startsWith("overrides/") || n.startsWith("client-overrides/")) {
                    // 标准 mrpack：overrides 与 client-overrides 都铺到实例目录；
                    // client-overrides 在后，同名覆盖前者。key 存归一化后的相对路径。
                    String rel = n.startsWith("client-overrides/")
                            ? n.substring("client-overrides/".length())
                            : n.substring("overrides/".length());
                    try (InputStream in = zf.getInputStream(e)) {
                        overrides.put(rel, in.readAllBytes());
                    }
                }
            }
        }
        if (index == null) {
            throw new IllegalStateException("整合包格式损坏（缺少 modrinth.index.json）。");
        }
        // 3. 依赖解析：MC 版本 + 加载器
        JSONObject deps = index.optJSONObject("dependencies");
        String mc = deps == null ? "" : deps.optString("minecraft", "");
        if (mc.isBlank()) {
            throw new IllegalStateException("整合包未声明 Minecraft 版本，无法安装。");
        }
        // 依赖加载器阶段明确提示（首次安装 Forge/Fabric 联网较慢，避免看起来像卡死）
        if (listener != null) listener.onProgress("解析依赖（整合包要求 " + mc + "）", 0, 1);
        String fab = deps == null ? "" : deps.optString("fabric-loader", "");
        String quilt = deps == null ? "" : deps.optString("quilt-loader", "");
        String forge = deps == null ? "" : deps.optString("forge", "");
        String neo = deps == null ? "" : deps.optString("neoforge", "");
        LoaderKind kind = !fab.isBlank() ? LoaderKind.FABRIC
                : !quilt.isBlank() ? LoaderKind.QUILT
                : !forge.isBlank() ? LoaderKind.FORGE
                : !neo.isBlank() ? LoaderKind.NEOFORGE
                : LoaderKind.VANILLA;
        String loaderVer = !fab.isBlank() ? stripVer(fab)
                : !quilt.isBlank() ? stripVer(quilt)
                : !forge.isBlank() ? stripVer(forge)
                : !neo.isBlank() ? stripVer(neo)
                : "";

        // 4. 装基础版本 → 复制为独立整合包实例（libraries / assets 共享，无需复制）
        Instance inst = createInstance(mc, kind, loaderVer, packId, listener);
        vd = inst.versionDir();
        // 清单里的原始名称写进实例元数据：目录 id 是清洗后的小写串，主页列表要显示这个原名
        InstanceMeta.writeImport(config, packId, index.optString("name", ""), "Modrinth");
        // 5. 释放整合包 overrides（地图存档 saves / 配置 config / 资源包等）→ 实例目录
        int ovTotal = overrides.size();
        int ovDone = 0;
        for (java.util.Map.Entry<String, byte[]> e : overrides.entrySet()) {
            Path out = vd.resolve(e.getKey()).normalize();
            if (!out.startsWith(vd)) continue;
            Files.createDirectories(out.getParent());
            Files.write(out, e.getValue());
            ovDone++;
            if (listener != null && (ovDone % 20 == 0 || ovDone == Math.max(ovTotal, 1))) {
                listener.onProgress("释放整合包配置 " + ovDone + "/" + Math.max(ovTotal, 1), ovDone, Math.max(ovTotal, 1));
            }
        }

        // 5. 下载 index.files 里的内容（mods / config / 资源包等）：并发 + 单文件 90s 预算快速踢出
        //    取用顺序：包内自带 → 本地文件缓存命中 → 才联网下载。
        //    清单里同一个文件通常给了 2~3 条地址（CurseForge 两条 + Modrinth CDN），
        //    过去只取第一条，官方 CF 域名一慢就整批被拖住；现在全部交给下载器按本机
        //    实测速度排序、失败自动换源，早已 410 的备用地址会被淘汰掉。
        //
        //    清单也留在实例里：以后启动前/「修复文件」可以按 SHA-1 重新校验，
        //    坏一个文件只重下那一个，不必整包重导。
        try {
            ModpackRepair.writeManifest(vd, index);
        } catch (Exception e) {
            // 清单写不进去不阻断安装，只是以后没法按清单自检；下载本身仍会逐个校验
            DownloadLog.record("IO", "pack-manifest", null, "", 0,
                    "整合包清单写入失败：" + IntegrityGuard.rootMessage(e));
        }
        JSONArray files = index.optJSONArray("files");
        int total = files == null ? 0 : files.length();
        List<DownloadManager.Task> contentTasks = new ArrayList<>();
        java.util.Map<Path, String> shaOfTarget = new java.util.HashMap<>();
        ModFileCache cache = new ModFileCache(config.minecraftPath().resolve("jwh-cache"));
        int fromPack = 0;
        int fromCache = 0;
        if (files != null) {
            for (int i = 0; i < files.length(); i++) {
                JSONObject fo = files.optJSONObject(i);
                if (fo == null) continue;
                String path = fo.optString("path", "");
                JSONArray dl = fo.optJSONArray("downloads");
                if (path.isBlank() || dl == null || dl.length() == 0) continue;
                Path dest = vd.resolve(path).normalize();
                if (!dest.startsWith(vd)) continue;
                JSONObject hashes = fo.optJSONObject("hashes");
                String sha1 = hashes == null ? "" : hashes.optString("sha1", "");
                long size = fo.optLong("fileSize", -1);
                // 包内已带（overrides 里带了同名文件）：内容与清单一致才直接用；
                // 旧逻辑只看「文件在、大小>0」，坏文件会被当成包内自带一路放行。
                if (Files.isRegularFile(dest) && Files.size(dest) > 0) {
                    if (contentOk(dest, sha1, size)) {
                        fromPack++;
                        continue;
                    }
                    try {
                        Files.deleteIfExists(dest);
                    } catch (IOException e) {
                        throw new IOException("实例里已有同名文件但内容损坏，且无法删除：" + dest.getFileName()
                                + "（" + IntegrityGuard.rootMessage(e) + "）", e);
                    }
                    DownloadLog.record("BAD", "existing:" + path, dest, "", 0, "sha1-mismatch; re-acquire");
                }
                // 本地缓存：这台机器装过同一个包（或装过用到同一份文件的包），就不必再下一遍。
                // lookup/materialize 都会按 SHA-1 校验缓存内容，坏缓存不会铺进实例。
                Path hit = cache.lookup(sha1, size);
                if (hit != null && cache.materialize(hit, dest, sha1)) {
                    fromCache++;
                    // 从缓存铺到实例也要真拷 1.6GB，没有进度会像卡死
                    if (listener != null && fromCache % 25 == 0) {
                        listener.onProgress("本地缓存已有 " + fromCache + " 个，正在铺到实例", fromCache, total);
                    }
                    continue;
                }
                if (ctl != null && ctl.isCancelled()) throw new IOException("整合包安装已取消");
                List<String> extra = new ArrayList<>();
                for (int k = 2; k < dl.length(); k++) extra.add(dl.getString(k));
                contentTasks.add(new DownloadManager.Task(dl.getString(0), dest, size, path,
                        dl.length() > 1 ? dl.getString(1) : null, extra));
                if (!sha1.isBlank()) shaOfTarget.put(dest, sha1);
            }
        }
        if (!contentTasks.isEmpty()) {
            // 本地包原地安装时先说明下载来源，玩家才知道这份流量是启动器内直连官方源、没绕中继。
            // 说明单独发一条，进度条上的文案保持短，避免把进度条顶变形
            if (!allowRelay && listener != null) {
                // 文案保持短：进度弹窗宽度是固定的，长句会把进度条挤变形。
                // 「为什么还要下载」的解释放在完成提示与日志里，不塞进这一行。
                String head = "本地整合包：自带 " + fromPack + " · 缓存 " + fromCache
                        + " · 待下载 " + contentTasks.size();
                listener.onProgress(head, 0, contentTasks.size());
            }
            String prefix = allowRelay ? "下载整合包内容 " : "启动器内直连下载 ";
            DownloadManager.ProgressListener dlProgress = new DownloadManager.ProgressListener() {
                @Override
                public void onProgress(int d, int t, long bytes, String label) {
                    if (listener != null) {
                        // 大文件下载中界面持续显示当前字节，避免「计数停在 27/47 像卡死」
                        String extra = bytes > 0 ? " · " + fmtBytes(bytes) : "";
                        listener.onProgress(prefix + d + "/" + t + extra, d, t);
                    }
                }

                @Override
                public void onFinish(boolean success, int failed) {
                }
            };
            DownloadManager dm = new DownloadManager(Math.max(1, config.downloadThreads),
                    dlProgress, 150, 5400, ctl, allowRelay);
            List<DownloadManager.Task> failed = dm.run(contentTasks);
            List<DownloadManager.Task> bad = verifyTasks(contentTasks, shaOfTarget);
            for (DownloadManager.Task t : bad) {
                DownloadLog.record("BAD", t.label(), t.target(), t.url(), 0, "sha1-mismatch; re-download");
                try {
                    Files.deleteIfExists(t.target());
                } catch (IOException ignored) {
                }
            }

            // 第一轮失败/哈希不符的再单独跑一遍：失败多是瞬时抖动或节点轮换，重跑会命中另一条中继；
            // 整批重跑要重下 400+ 个文件，代价不可接受，所以只重试这一小批。
            List<DownloadManager.Task> retry = union(failed, bad);
            if (!retry.isEmpty() && (ctl == null || !ctl.isCancelled())) {
                if (listener != null) {
                    listener.onProgress("重新下载 " + retry.size() + " 个未通过校验的文件", 0, retry.size());
                }
                failed = dm.run(retry);
                bad = verifyTasks(contentTasks, shaOfTarget);
            }

            // 仍有坏文件时改用单线程重下：慢速移动硬盘/机械盘上多线程并发写是
            // 「长度正确、字节被改写」的已知诱因，单线程能把这类盘救回来。
            if (!bad.isEmpty() || !failed.isEmpty()) {
                List<DownloadManager.Task> stubborn = union(failed, bad);
                if (!stubborn.isEmpty() && (ctl == null || !ctl.isCancelled())) {
                    if (listener != null) {
                        listener.onProgress("检测到 " + stubborn.size() + " 个文件写入后内容不符，改用单线程重下", 0, stubborn.size());
                    }
                    for (DownloadManager.Task t : stubborn) {
                        try {
                            Files.deleteIfExists(t.target());
                        } catch (IOException ignored) {
                        }
                    }
                    DownloadManager slow = new DownloadManager(1, dlProgress, 150, 5400, ctl, allowRelay);
                    failed = slow.run(stubborn);
                    bad = verifyTasks(contentTasks, shaOfTarget);
                }
            }
            // 下成功的按 sha1 收进本地缓存：同一个包再导入、或删了实例重装时这部分不再下载
            if (ctl == null || !ctl.isCancelled()) {
                int cached = 0;
                int skipped = 0;
                for (DownloadManager.Task t : contentTasks) {
                    if (failed.contains(t) || bad.contains(t)) continue;
                    String sha1 = shaOfTarget.get(t.target());
                    if (sha1 == null) continue;
                    if (cache.store(t.target(), sha1)) {
                        cached++;
                        if (listener != null && cached % 40 == 0) {
                            listener.onProgress("建立本地缓存 " + cached + "/" + contentTasks.size(),
                                    cached, contentTasks.size());
                        }
                    } else {
                        skipped++;
                    }
                }
                // 缓存建不成不影响本次安装：文件已经铺在实例里，下次重装只是仍要下载
                if (skipped > 0) {
                    DownloadLog.record("IO", "cache-store", null, "",
                            0, skipped + " 个文件未能写入缓存（磁盘空间、权限或内容校验失败）");
                }
            }
            List<DownloadManager.Task> stillBad = union(failed, bad);
            if (!stillBad.isEmpty()) {
                if (ctl != null && ctl.isCancelled()) throw new IOException("整合包安装已取消");
                StringBuilder sb = new StringBuilder("整合包内容校验失败：")
                        .append(stillBad.size()).append(" 个文件下载后仍与清单 SHA-1 对不上。\n");
                int shown = 0;
                for (DownloadManager.Task t : stillBad) {
                    if (shown++ >= 6) break;
                    sb.append("· ").append(t.label()).append('\n');
                }
                if (stillBad.size() > 6) sb.append("· …共 ").append(stillBad.size()).append(" 个\n");
                sb.append("\n这不是 Mod 冲突：文件长度可能完全正确，但内容在写入磁盘时被改坏了。\n")
                        .append("实例已保留，请在主页对该版本点「修复文件」重试；若反复出现，请把实例移到内置硬盘，")
                        .append("或先对所在磁盘运行 chkdsk <盘符>: /f。");
                throw new IOException(sb.toString());
            }
        }
        // 6. 全部内容已逐个校验通过，把清单标记成 verified，启动前不再重复全量读盘
        try {
            ModpackRepair.markVerified(vd);
        } catch (IOException e) {
            DownloadLog.record("IO", "pack-manifest", null, "", 0,
                    "整合包清单标记失败：" + IntegrityGuard.rootMessage(e));
        }

        // 7. 清理：本次安装临时新建的基础版本（无 mods 的空壳实例）不再保留，
        //    避免主页出现「一个装了 mod、一个没装」的两个重复版本
        if (!inst.baseExisted()) {
            deleteDir(config.versionsPath().resolve(inst.baseId()));
        }
        if (listener != null) {
            String done;
            if (contentTasks.isEmpty()) {
                done = "整合包安装完成：包内自带 " + fromPack + " 个 + 本地缓存 " + fromCache + " 个，无需联网";
            } else if (fromCache > 0) {
                done = "整合包安装完成：包内 " + fromPack + " · 缓存 " + fromCache
                        + " · 新下载 " + contentTasks.size() + " 个";
            } else if (fromPack > 0) {
                done = "整合包安装完成：包内自带 " + fromPack + " 个，下载 " + contentTasks.size() + " 个";
            } else {
                done = "整合包安装完成：下载 " + contentTasks.size() + " 个内容文件";
            }
            listener.onProgress(done, total, total);
        }
        return packId;
    }

    // ---------- 实例创建（所有整合包格式共用） ----------

    /** 加载器种类；VANILLA 表示整合包未要求加载器。 */
    public enum LoaderKind { VANILLA, FABRIC, QUILT, FORGE, NEOFORGE }

    /** 已建好的整合包实例：后续铺 overrides、下载内容与收尾都用它。 */
    public record Instance(Path versionDir, String baseId, boolean baseExisted) {
    }

    /**
     * 建实例：装好基础版本（原版 / 加载器）→ 完整性校验与父版本补装 → 复制为独立实例目录 →
     * 版本 JSON 改名并把 id 改成实例名。
     *
     * <p>packId 须已清洗（小写字母数字）且未安装；调用方负责铺 overrides 与下载内容，
     * 并在 {@code baseExisted=false} 时删除本次新建的基础版本空壳。</p>
     */
    public Instance createInstance(String mc, LoaderKind kind, String loaderVer, String packId,
                                   Listener listener) throws Exception {
        Path vd = config.versionsPath().resolve(packId);
        if (Files.exists(vd.resolve(packId + ".json"))) {
            throw new IllegalStateException("整合包「" + packId + "」已安装（主页已有版本 " + packId + "）。");
        }
        String lv = loaderVer == null ? "" : loaderVer;
        // 要在装之前记录，否则装完再查一定"已存在"，空壳版本永远删不掉
        java.util.Set<String> before = new java.util.HashSet<>();
        try (var s = Files.list(config.versionsPath())) {
            s.forEach(p -> before.add(p.getFileName().toString()));
        } catch (Exception ignored) {
        }
        String baseId = switch (kind) {
            case FABRIC -> installFabric(FabricQuiltInstaller.Platform.FABRIC, mc, lv, listener);
            case QUILT -> installFabric(FabricQuiltInstaller.Platform.QUILT, mc, lv, listener);
            case FORGE -> installForge(ForgeInstaller.Platform.FORGE, mc, lv, listener);
            case NEOFORGE -> installForge(ForgeInstaller.Platform.NEOFORGE, mc, lv, listener);
            default -> installVanilla(mc, listener);
        };
        Path baseDir = config.versionsPath().resolve(baseId);
        boolean baseExisted = before.contains(baseId);
        if (!Files.exists(baseDir.resolve(baseId + ".json"))) {
            throw new IllegalStateException("基础版本 " + baseId + " 安装不完整，无法继续。");
        }
        // Forge/NeoForge 版本 json 采用 inheritsFrom 继承原版（版本目录本身不含自己的 jar）：
        // 完整性标准是父版本 json+jar 齐备；缺失则自动补装父版本（原版）。
        JSONObject baseJson = new JSONObject(
                Files.readString(baseDir.resolve(baseId + ".json"), StandardCharsets.UTF_8));
        String parent = baseJson.optString("inheritsFrom", "");
        if (!parent.isBlank()) {
            Path pdir = config.versionsPath().resolve(parent);
            if (!Files.exists(pdir.resolve(parent + ".json")) || !Files.exists(pdir.resolve(parent + ".jar"))) {
                if (listener != null) listener.onProgress("补装基础原版 " + parent, 0, 1);
                new GameInstaller(config).install(parent, null, (step, done, total) -> {
                    if (listener != null) listener.onProgress(step, done, total);
                });
            }
        } else if (!Files.exists(baseDir.resolve(baseId + ".jar"))) {
            // 独立版本（原版）：本目录 jar 缺失 → 补装
            if (listener != null) listener.onProgress("补全版本文件 " + baseId, 0, 1);
            new GameInstaller(config).install(baseId, null, (step, done, total) -> {
                if (listener != null) listener.onProgress(step, done, total);
            });
        }
        // 补齐基础版本缺失的依赖库（老 Forge 的 nashorn 等经镜像下载），保证实例启动不缺库
        if (listener != null) listener.onProgress("修复基础版本依赖 " + baseId, 0, 1);
        new GameInstaller(config).repair(baseId, (step, done, total) -> {
            if (listener != null) listener.onProgress(step, done, total);
        });
        if (Files.exists(vd)) {
            deleteDir(vd);
        }
        Files.createDirectories(vd);
        copyDir(baseDir, vd);
        Files.move(vd.resolve(baseId + ".json"), vd.resolve(packId + ".json"),
                StandardCopyOption.REPLACE_EXISTING);
        // 继承版本（Forge/NeoForge）目录不含自己的 jar：存在才复制，避免 move 抛 NoSuchFileException
        Path baseJar = vd.resolve(baseId + ".jar");
        if (Files.exists(baseJar)) {
            Files.move(baseJar, vd.resolve(packId + ".jar"),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        // 版本 JSON 的 id 与实例名保持一致（启动参数 / 日志识别用）
        JSONObject vj = new JSONObject(Files.readString(vd.resolve(packId + ".json"), StandardCharsets.UTF_8));
        vj.put("id", packId);
        Files.writeString(vd.resolve(packId + ".json"), vj.toString(), StandardCharsets.UTF_8);
        return new Instance(vd, baseId, baseExisted);
    }

    // ---------- 基础版本安装 ----------

    private String installFabric(FabricQuiltInstaller.Platform p, String mc, String loaderVersion,
                                 Listener listener) throws Exception {
        if (listener != null) listener.onProgress("安装 " + (p == FabricQuiltInstaller.Platform.FABRIC ? "Fabric" : "Quilt") + " 加载器", 0, 1);
        FabricQuiltInstaller inst = new FabricQuiltInstaller(config);
        return inst.install(p, mc, loaderVersion.isBlank() ? null : loaderVersion,
                (step, done, total) -> {
                    if (listener != null) listener.onProgress(step, done, total);
                });
    }

    private String installForge(ForgeInstaller.Platform p, String mc, String loaderVersion,
                                Listener listener) throws Exception {
        if (listener != null) listener.onProgress("安装 " + (p == ForgeInstaller.Platform.FORGE ? "Forge" : "NeoForge") + " 加载器", 0, 1);
        ForgeInstaller inst = new ForgeInstaller(config);
        return inst.install(p, mc, loaderVersion.isBlank() ? null : loaderVersion,
                javaExe(), line -> {
                    if (listener != null) listener.onProgress(line, 0, 1);
                }, (step, done, total) -> {
                    if (listener != null) listener.onProgress(step, done, total);
                });
    }

    private String installVanilla(String mc, Listener listener) throws Exception {
        if (listener != null) listener.onProgress("安装原版 " + mc, 0, 1);
        new GameInstaller(config).install(mc, null, (step, done, total) -> {
            if (listener != null) listener.onProgress(step, done, total);
        });
        return mc;
    }

    private Path javaExe() {
        try {
            if (config.javaPath != null && !config.javaPath.isBlank() && Files.exists(Path.of(config.javaPath))) {
                return Path.of(config.javaPath);
            }
        } catch (Exception ignored) {
        }
        var runtimes = com.jwh.launcher.game.JavaFinder.find();
        if (!runtimes.isEmpty()) return runtimes.get(0).javaExe();
        return Path.of("java");
    }

    // ---------- 工具 ----------

    /** 依赖版本约束（如 >=0.14.23、0.16.10）→ 去掉符号前缀取纯版本号。 */
    private static String stripVer(String s) {
        if (s == null) return "";
        String t = s.trim();
        int i = 0;
        while (i < t.length() && !Character.isDigit(t.charAt(i))) i++;
        return t.substring(i).trim();
    }

    /** slug → 版本目录名（小写字母数字连字符，防路径注入）。 */
    private static String sanitize(String slug) {
        if (slug == null) return "";
        return slug.toLowerCase().replaceAll("[^a-z0-9._-]", "_");
    }

    /** 在压缩包内查找名称等于或以 {@code /suffix} 结尾的条目（兼容单层包裹目录）。 */
    private static ZipEntry findEntry(ZipFile zf, String suffix) {
        Enumeration<? extends ZipEntry> en = zf.entries();
        while (en.hasMoreElements()) {
            String n = en.nextElement().getName().replace('\\', '/');
            if (n.equals(suffix) || n.endsWith("/" + suffix)) return zf.getEntry(n);
        }
        return null;
    }

    /**
     * 若所有非目录条目都落在同一个单层子目录下（二次压包常见的包裹层），返回该目录前缀（含结尾 /）；
     * 根级存在文件或分属多个首目录时返回空串（标准 mrpack 无包裹层）。
     */
    private static String commonWrapPrefix(ZipFile zf) {
        String prefix = null;
        Enumeration<? extends ZipEntry> en = zf.entries();
        while (en.hasMoreElements()) {
            String n = en.nextElement().getName().replace('\\', '/');
            if (n.isEmpty() || n.endsWith("/")) continue;
            int slash = n.indexOf('/');
            if (slash < 0) return ""; // 根级有文件 → 无包裹层
            String first = n.substring(0, slash + 1);
            if (prefix == null) prefix = first;
            else if (!prefix.equals(first)) return "";
        }
        return prefix == null ? "" : prefix;
    }

    private static void copyDir(Path src, Path dst) throws IOException {
        try (var s = Files.walk(src)) {
            s.forEach(p -> {
                try {
                    Path rel = src.relativize(p);
                    Path out = dst.resolve(rel);
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(out);
                    } else {
                        Files.createDirectories(out.getParent());
                        Files.copy(p, out, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
        }
    }

    private static void deleteDir(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        }
    }

    /** 文件存在、大小符合且 SHA-1 与清单一致。清单没给 sha1 时只要求存在且非空。 */
    private static boolean contentOk(Path p, String sha1, long size) {
        try {
            if (!Files.isRegularFile(p) || Files.size(p) == 0) return false;
            if (size > 0 && Files.size(p) != size) return false;
            if (sha1 == null || sha1.isBlank()) return true;
            return IntegrityGuard.sha1Matches(p, sha1);
        } catch (Exception e) {
            return false;
        }
    }

    /** 按 shaOfTarget 校验本轮下载任务，返回内容不对/缺失的任务。 */
    private static List<DownloadManager.Task> verifyTasks(List<DownloadManager.Task> tasks,
                                                          java.util.Map<Path, String> shaOfTarget) {
        List<DownloadManager.Task> bad = new ArrayList<>();
        for (DownloadManager.Task t : tasks) {
            String sha1 = shaOfTarget.get(t.target());
            if (sha1 == null || sha1.isBlank()) continue;
            if (!contentOk(t.target(), sha1, t.expectedSize())) bad.add(t);
        }
        return bad;
    }

    /** 两个任务清单取并集（Task 是 record，按字段相等去重）。 */
    private static List<DownloadManager.Task> union(List<DownloadManager.Task> a,
                                                    List<DownloadManager.Task> b) {
        List<DownloadManager.Task> out = new ArrayList<>();
        for (DownloadManager.Task t : a) if (!out.contains(t)) out.add(t);
        for (DownloadManager.Task t : b) if (!out.contains(t)) out.add(t);
        return out;
    }

    /** 字节 → 人类可读大小（下载中进度展示用）。 */
    private static String fmtBytes(long b) {
        if (b >= 1024L * 1024L) return String.format("%.1fMB", b / (1024.0 * 1024.0));
        if (b >= 1024L) return String.format("%.0fKB", b / 1024.0);
        return b + "B";
    }
}
