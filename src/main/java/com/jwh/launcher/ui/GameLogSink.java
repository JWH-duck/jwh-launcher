package com.jwh.launcher.ui;

import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.scene.control.TextArea;
import javafx.util.Duration;

import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 游戏输出日志的「落屏器」。
 *
 * <p>为什么需要它：mod 多的整合包（实测 364~456 个 jar）一次加载会往 stdout 打几万行，
 * 以前每读到一行就 {@code Platform.runLater(() -> textArea.appendText(line))}，
 * 等于给 FX 线程塞几万个任务，同时不断撑大 TextArea 的文本模型 —— 表现就是
 * 「启动器点了启动之后整窗卡住、拖动都掉帧」。游戏那边的 stdout 管道也会被拖慢。</p>
 *
 * <p>这里做三件事：</p>
 * <ol>
 *   <li>后台线程只入队（{@link #append}），不碰 UI；</li>
 *   <li>FX 线程每 {@link #FLUSH_MS} 毫秒把攒下的行合并成一段，一次 appendText；</li>
 *   <li>文本超过 {@link #MAX_CHARS} 就把最旧的一半裁掉，控件永远不会涨到几 MB。</li>
 * </ol>
 */
public final class GameLogSink {

    /** 合并窗口：250ms 一次落屏，既能实时看到进度，又把 FX 任务数降两个数量级。 */
    private static final long FLUSH_MS = 250L;
    /** 超过这个字符数就裁剪（约 30 万字符，足够看清一整次启动的来龙去脉）。 */
    private static final int MAX_CHARS = 300_000;
    /** 裁剪时保留的头部字符数：启动命令、版本、Java 选择这些排查最关键的行都在最前面。 */
    private static final int KEEP_HEAD = 40_000;
    /** 裁剪时保留的尾部字符数：真正的报错通常靠近结尾。 */
    private static final int KEEP_TAIL = 120_000;

    private final TextArea area;
    private final ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
    private final Timeline pump;
    /** 控件里当前的字符数（粗略记账，只在 flush 里更新）。 */
    private int written = 0;
    private volatile boolean started = false;
    /** 队列积压上限：超过就丢弃并计数，保证 FX 线程永远不会被日志打爆（Windows 判定"未响应"的那条线）。 */
    private static final int MAX_QUEUE = 200_000;
    private final java.util.concurrent.atomic.AtomicInteger dropped = new java.util.concurrent.atomic.AtomicInteger();

    public GameLogSink(TextArea area) {
        this.area = area == null ? new TextArea() : area;
        this.pump = new Timeline(new KeyFrame(Duration.millis(FLUSH_MS), e -> flush()));
        this.pump.setCycleCount(Animation.INDEFINITE);
    }

    /** 在 FX 线程调用一次，开启合并落屏。 */
    public void start() {
        if (started) return;
        started = true;
        written = this.area.getLength();
        pump.play();
    }

    /** 任意线程可调：只入队，不产生 FX 任务。 */
    public void append(String line) {
        if (line == null) return;
        // 背压：极端情况（游戏把一秒几千行直接怼出来）宁可丢显示、也不让 UI 线程被拖死。
        // 磁盘上的日志文件是完整的，丢的只是窗口里这一段。
        if (queue.size() >= MAX_QUEUE) {
            dropped.incrementAndGet();
            return;
        }
        queue.add(line);
    }

    /** 任意线程可调：追加一整段（已带换行的文本）。 */
    public void appendBlock(String block) {
        if (block == null || block.isEmpty()) return;
        queue.add(block.endsWith("\n") ? block : block + "\n");
    }

    /** FX 线程：清空控件与队列（「清空日志」/ 新一次启动）。 */
    public void reset() {
        queue.clear();
        area.clear();
        written = 0;
    }

    /** FX 线程：立刻落屏（启动失败等关键节点用它，避免等 250ms）。 */
    public void flushNow() {
        flush();
    }

    /** FX 线程：把队列里攒下的内容一次写进控件。 */
    private void flush() {
        String batch = drain();
        if (batch == null) return;
        if (written + batch.length() > MAX_CHARS) {
            String all = area.getText() + batch;
            int headEnd = Math.min(KEEP_HEAD, all.length());
            int hnl = all.lastIndexOf('\n', headEnd);
            if (hnl < 0) hnl = headEnd - 1;
            int tailStart = Math.max(hnl + 1, all.length() - KEEP_TAIL);
            int tnl = all.indexOf('\n', tailStart);
            if (tnl < 0) tnl = tailStart;
            int omitted = Math.max(0, tnl - (hnl + 1));
            String keep = all.substring(0, hnl + 1)
                    + "\n……（中间 " + omitted + " 个字符已省略，完整日志见 logs 目录）……\n"
                    + all.substring(tnl + 1);
            area.setText(keep);
            written = keep.length();
            return;
        }
        area.appendText(batch);
        written += batch.length();
    }

    private String drain() {
        StringBuilder sb = null;
        int skipped = dropped.getAndSet(0);
        if (skipped > 0) {
            sb = new StringBuilder(1024);
            sb.append("[JWH] 日志输出过快，界面上省略了 ").append(skipped)
                    .append(" 行（完整内容仍在 logs 目录的日志文件里）\n");
        }
        String line;
        while ((line = queue.poll()) != null) {
            if (sb == null) sb = new StringBuilder(1024);
            sb.append(line);
            if (!line.endsWith("\n")) sb.append('\n');
        }
        return sb == null ? null : sb.toString();
    }
}
