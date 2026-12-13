package com.jwh.launcher.download;

import com.jwh.launcher.util.Http;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 并发下载管理器：断点续传 + 已存在文件跳过 + 进度回调 + 失败重试。
 */
public class DownloadManager implements com.jwh.launcher.util.Http.DownloadControl {

    /** 单个下载任务。 */
    /** 下载任务。fallbackUrl 为镜像下载失败后的官方源兜底（可为 null）；
     *  extraUrls 为第三及以后的兜底源（如 Maven Central 直连），可为空。 */
    public record Task(String url, Path target, long expectedSize, String label, String fallbackUrl,
                       List<String> extraUrls) {
        public Task(String url, Path target, long expectedSize, String label, String fallbackUrl) {
            this(url, target, expectedSize, label, fallbackUrl, java.util.List.of());
        }

        public Task {
            if (extraUrls == null) extraUrls = java.util.List.of();
        }
    }

    public interface ProgressListener {
        /** done/total 为任务数；label 为当前正在下载的文件描述。 */
        void onProgress(int done, int total, long bytesDone, String label);

        void onFinish(boolean success, int failed);
    }

    private final int threads;
    private final ProgressListener listener;
    private final int readTimeoutSec;
    private final int budgetSec;
    private final com.jwh.launcher.util.Http.DownloadControl externalCtl;
    /** 是否允许 Modrinth 链接展开成自有中继；本地包原地安装时关闭。 */
    private final boolean allowRelay;
    private final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
    // 队列级状态（run 内复用；并发时 currentLabel/currentTarget 为最近开始任务，仅用于进度展示）
    private final java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicLong completedBytes = new java.util.concurrent.atomic.AtomicLong();
    private volatile int total;
    /** 每个正在下载任务已落盘的字节：任务完成/失败时移除，避免多文件队列的字节进度在
     *  某个文件完成时突然倒退。 */
    private final java.util.Map<Task, Long> activeBytes = new java.util.concurrent.ConcurrentHashMap<>();

    public DownloadManager(int threads, ProgressListener listener) {
        this(threads, listener, 150, 300, null);
    }

    /** @param readTimeoutSec 单次读超时（秒），小文件用短值快速踢出坏节点
     *  @param budgetSec      单文件总时间预算（秒）：超过即放弃该文件继续下一个，
     *                        避免个别坏文件（节点挂起/镜像 404）占死全部下载线程、整批卡死 */
    public DownloadManager(int threads, ProgressListener listener, int readTimeoutSec, int budgetSec) {
        this(threads, listener, readTimeoutSec, budgetSec, null);
    }

    /** @param externalCtl 可选外部取消源（UI 取消按钮的控制对象）：其取消状态与本队列合并生效 */
    public DownloadManager(int threads, ProgressListener listener, int readTimeoutSec, int budgetSec,
                           com.jwh.launcher.util.Http.DownloadControl externalCtl) {
        this(threads, listener, readTimeoutSec, budgetSec, externalCtl, true);
    }

    /**
     * @param allowRelay 是否允许 Modrinth 链接走自有中继。本地整合包原地安装传 false：
     *                   玩家拖进来的包由玩家自己的网络直连官方源下载，不经中继。
     */
    public DownloadManager(int threads, ProgressListener listener, int readTimeoutSec, int budgetSec,
                           com.jwh.launcher.util.Http.DownloadControl externalCtl, boolean allowRelay) {
        this.threads = Math.max(1, threads);
        this.listener = listener;
        this.readTimeoutSec = Math.max(5, readTimeoutSec);
        this.budgetSec = Math.max(10, budgetSec);
        this.externalCtl = externalCtl;
        this.allowRelay = allowRelay;
    }

    /** 请求取消整个下载队列：正在下载的文件在下个检查点中止并删除未完整文件。 */
    public void cancel() {
        cancelled.set(true);
    }

    @Override
    public boolean isCancelled() {
        return cancelled.get() || (externalCtl != null && externalCtl.isCancelled());
    }

    /** 进度回调节流：Http 每写一个数据块都会回调 onBytes，而当前实现要统计
     *  target / .part / 所有 .segN，一次 195MB 的整合包就是 2 万次以上 stat，
     *  且全部在下载线程里同步做——这是「导入整合包比同类启动器慢很多」的主因之一。
     *  界面刷新到 200ms 一次已经足够，多出来的回调只是白烧 IO。 */
    private final java.util.concurrent.atomic.AtomicLong lastBytesCb =
            new java.util.concurrent.atomic.AtomicLong();

    @Override
    public void onBytes(long ignored) {
        // 兼容旧调用：真正的单任务进度由 TaskControl 报告，避免并发时把别的文件大小算进来
    }

    /** 单个下载任务的进度控制：只统计该任务自己的 target/.part/.segN，并发时不串台。 */
    private final class TaskControl implements Http.DownloadControl {
        private final Task task;

        TaskControl(Task task) {
            this.task = task;
        }

        @Override
        public boolean isCancelled() {
            return DownloadManager.this.isCancelled();
        }

        @Override
        public void cancel() {
            DownloadManager.this.cancel();
        }

        @Override
        public void onBytes(long ignored) {
            if (listener == null) return;
            // 先按 200ms 节流，再 stat：旧实现每个数据块都先 diskBytes() 扫
            // target/.part/所有 .segN，再判断是否到 200ms。195MB 包会产生 2 万次
            // 无效目录遍历，而且全部发生在下载线程里——这是导入慢的一大来源。
            long now = System.currentTimeMillis();
            long last = lastBytesCb.get();
            if (now - last < 200L) return;
            if (!lastBytesCb.compareAndSet(last, now)) return;
            activeBytes.put(task, diskBytes(task.target()));
            report(task);
        }
    }

    /** 调用方已完成节流；这里只负责把当前总进度推给 UI。 */
    private void report(Task task) {
        if (listener == null) return;
        listener.onProgress(done.get(), total,
                completedBytes.get() + activeTotal(), task.label());
    }

    /** 当前所有在飞任务已落盘字节之和。 */
    private long activeTotal() {
        long n = 0;
        for (Long v : activeBytes.values()) {
            if (v != null) n += v;
        }
        return n;
    }

    /** 该任务当前落盘的字节：target / .part / .probe / 所有 .segN 取「已落盘的最大一种形态」。
     *  分段合并时 .part 与 .segN 会同时存在，直接相加会显示超过 100%；取最大值才是真实进度。 */
    private long diskBytes(Path target) {
        long best = Math.max(sizeOf(target), sizeOf(target.resolveSibling(target.getFileName() + ".part")));
        best = Math.max(best, sizeOf(target.resolveSibling(target.getFileName() + ".probe")));
        Path dir = target.getParent();
        if (dir == null) return best;
        String prefix = target.getFileName() + ".seg";
        long segTotal = 0;
        try (var s = Files.list(dir)) {
            segTotal = s.filter(p -> {
                String fn = p.getFileName().toString();
                if (!fn.startsWith(prefix)) return false;
                String rest = fn.substring(prefix.length());
                if (rest.isEmpty()) return false;
                for (int i = 0; i < rest.length(); i++) {
                    if (!Character.isDigit(rest.charAt(i))) return false;
                }
                return true;
            }).mapToLong(this::sizeOf).sum();
        } catch (Exception ignore) {
            // 目录暂时读不到时按已有 target/.part/.probe 计数，下一轮回调会补齐
        }
        return Math.max(best, segTotal);
    }

    /** 阻塞执行下载队列，返回失败的任务列表。 */
    public List<Task> run(List<Task> tasks) {
        done.set(0);
        completedBytes.set(0);
        activeBytes.clear();
        this.total = tasks.size();
        List<Task> failed = java.util.Collections.synchronizedList(new ArrayList<>());

        if (total == 0) {
            if (listener != null) listener.onFinish(true, 0);
            return failed;
        }

        // 海量小文件（assets 等动辄上千）时固定 8 线程每文件串行太慢：
        // 文件数远超线程数则自动扩容并发。这里不再按 threads*2 封顶——336 个文件的
        // 整合包在 threads=8 时只会扩到 16，千兆宽带上仍有大量空闲；直接按任务数
        // 扩到 32，线程池本身由 DownloadExecutors 共享，不会每批重建线程。
        int poolSize = Math.min(threads, total);
        if (total > threads) {
            poolSize = Math.min(32, Math.min(total, Math.max(threads, threads * 4)));
        }
        // 共享线程池 + 每批固定数量的 worker 循环：worker 数量仍由 poolSize 控制，
        // 不会因为共享池有 32 条线程就让单文件下载或低并发场景也跑 32 路。
        ExecutorService pool = com.jwh.launcher.util.DownloadExecutors.files();
        List<Future<?>> futures = new ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger cursor = new java.util.concurrent.atomic.AtomicInteger();
        for (int w = 0; w < poolSize; w++) {
            futures.add(pool.submit(() -> {
                while (!cancelled.get()) {
                    int idx = cursor.getAndIncrement();
                    if (idx >= tasks.size()) return;
                    Task t = tasks.get(idx);
                    boolean ok = false;
                    try {
                        ok = downloadOne(t);
                    } catch (Throwable e) {
                        // Downloader 已经兜了一层；这里再兜住队列层自身的异常，
                        // 任何单文件异常都必须计入 failed，不能 Future 吞掉后显示“全部成功”
                        DownloadLog.fail(t.label(), java.util.List.of(
                                t.url() == null ? "" : t.url()),
                                "fatal:" + e.getClass().getSimpleName() + ":" + e.getMessage());
                        activeBytes.remove(t);
                    }
                    if (!ok) failed.add(t);
                }
            }));
        }
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (Exception e) {
                // 单任务异常已在内部捕获
            }
        }
        // 取消/时间预算耗尽时，worker 可能还没领到后面的任务就退出了。
        // 这些任务既没下载、也不会出现在 failed 里，必须补记为失败，
        // 否则界面会把「只下了一部分」当成全部成功（旧实现就有这个漏洞）。
        int handedOut = Math.min(cursor.get(), tasks.size());
        for (int i = handedOut; i < tasks.size(); i++) {
            failed.add(tasks.get(i));
        }
        if (listener != null) listener.onFinish(failed.isEmpty(), failed.size());
        return failed;
    }

    private boolean downloadOne(Task t) {
        if (cancelled.get()) {
            activeBytes.remove(t);
            cleanupPartial(t.target());
            return false;
        }
        TaskControl taskCtl = new TaskControl(t);
        if (listener != null) {
            activeBytes.put(t, diskBytes(t.target()));
            listener.onProgress(done.get(), total, completedBytes.get() + activeTotal(), t.label());
        }
        long before = sizeOf(t.target());
        // 源顺序、超时分级、重试次数、完成判定统一交给 Downloader。
        // 这里只保留并发、进度与批量时间预算，不再自己实现第二套策略
        // （历史上就是这一套与 GameInstaller.downloadAny 各写一套、结论相反，
        //   才导致同一个坏源在不同入口反复发作）。
        java.util.List<String> urls = new java.util.ArrayList<>();
        if (t.url() != null) urls.add(t.url());
        if (t.fallbackUrl() != null && !t.fallbackUrl().equals(t.url())) urls.add(t.fallbackUrl());
        for (String x : t.extraUrls()) {
            if (x != null && !x.isBlank() && !urls.contains(x)) urls.add(x);
        }
        ArtifactProbe.Kind kind = ArtifactProbe.Kind.of(t.target(), t.expectedSize());
        boolean ok;
        try {
            ok = Downloader.fetch(t.target(), t.expectedSize(), kind, t.label(), taskCtl,
                    Downloader.Policy.of(readTimeoutSec, budgetSec), allowRelay, urls.toArray(new String[0]));
        } finally {
            // 无论 Downloader 是否抛出运行时异常，都要把任务从在飞集合移除，避免进度一直背着它
            activeBytes.remove(t);
        }
        if (ok) {
            completedBytes.addAndGet(Math.max(0, sizeOf(t.target()) - before));
            int d = done.incrementAndGet();
            if (listener != null) {
                listener.onProgress(d, total, completedBytes.get() + activeTotal(), t.label());
            }
            return true;
        }
        if (listener != null) {
            listener.onProgress(done.get(), total, completedBytes.get() + activeTotal(), t.label() + " ✗");
        }
        return false;
    }

    /** 删除未下载完整的文件（.part 断点残留、.segN 分段残留、半截 target），取消时调用。 */
    private void cleanupPartial(Path target) {
        try {
            Files.deleteIfExists(target);
        } catch (Exception ignored) {
        }
        try {
            Files.deleteIfExists(target.resolveSibling(target.getFileName() + ".part"));
        } catch (Exception ignored) {
        }
        Path dir = target.getParent();
        if (dir == null) return;
        String prefix = target.getFileName() + ".seg";
        try (var s = Files.list(dir)) {
            s.filter(p -> {
                String fn = p.getFileName().toString();
                if (!fn.startsWith(prefix)) return false;
                String rest = fn.substring(prefix.length());
                if (rest.isEmpty()) return false;
                for (int i = 0; i < rest.length(); i++) {
                    if (!Character.isDigit(rest.charAt(i))) return false;
                }
                return true;
            }).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    private long sizeOf(Path p) {
        try {
            return java.nio.file.Files.exists(p) ? java.nio.file.Files.size(p) : 0;
        } catch (Exception e) {
            return 0;
        }
    }
}
