package com.jwh.launcher.util;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 下载专用共享线程池。
 *
 * <p>旧实现每次批量下载都新建文件池，而且每个大文件的分段下载又各自新建 8 个线程：
 * 336 个文件的整合包会反复创建/销毁上百个线程，真正在飞的连接却只有 16 条。
 * 这里把两类工作拆成两个常驻池：文件级和分段级互不嵌套，避免互相等待造成死锁。
 * 线程全部是 daemon，启动器退出时不会因为下载池残留而挂住 JVM。
 */
public final class DownloadExecutors {

    private static final int FILE_THREADS = 32;
    private static final int SEGMENT_THREADS = 64;

    private static final ExecutorService FILES =
            Executors.newFixedThreadPool(FILE_THREADS, daemonFactory("jwh-dl-file"));
    private static final ExecutorService SEGMENTS =
            Executors.newFixedThreadPool(SEGMENT_THREADS, daemonFactory("jwh-dl-seg"));

    private DownloadExecutors() {
    }

    /** 文件级下载任务：一个任务负责一个目标文件的完整下载流程。 */
    public static ExecutorService files() {
        return FILES;
    }

    /** 分段下载 worker：只负责 Range 块，不负责文件级编排。 */
    public static ExecutorService segments() {
        return SEGMENTS;
    }

    private static ThreadFactory daemonFactory(String prefix) {
        AtomicInteger seq = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + "-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }
}
