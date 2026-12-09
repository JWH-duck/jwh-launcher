package com.jwh.launcher.ui;

/**
 * 整合包导入的总进度折算器。
 *
 * <p>安装器按"阶段 + 当前阶段 done/total"上报，但各分支的步骤顺序并不一致
 * （CurseForge / HMCL 是先解压再解析，Modrinth 与本地 .mrpack 是先装原版与加载器再下载内容），
 * 单靠固定区间会把条子钉在某一处不动。这里改成"滚动预算"：</p>
 *
 * <ul>
 *   <li>每次进入一个新的阶段类别，就从"剩余进度"里划出一段窗口，
 *       重量级类别（下载内容、装原版/加载器）划得多，轻量类别（解析清单）划得少；</li>
 *   <li>阶段内按 done/total 走，没有分母的步骤按文本变化小幅推进；</li>
 *   <li>调用方在导入期间定时 {@link #tick()}，让长时间没有回调的阶段也能缓慢前进；</li>
 *   <li>进度只增不减，收到"安装完成"直接到 100%。</li>
 * </ul>
 */
public final class PackProgress {

    private static final double CREEP = 0.004;
    private static final double TICK_STEP = 0.0035;
    private static final double TICK_CAP = 0.995;

    private double last = 0.0;
    private String lastStep = "";
    private String lastClass = "";
    private double stageLo = 0.0;
    private double stageHi = 0.0;

    /** 新的导入开始时清零。 */
    public synchronized void reset() {
        last = 0.0;
        lastStep = "";
        lastClass = "";
        stageLo = 0.0;
        stageHi = 0.0;
    }

    /** 当前总进度。 */
    public synchronized double current() {
        return last;
    }

    /** 定时器调用：长时间没有真实回调时也缓慢前进，避免进度条看起来卡死。 */
    public synchronized double tick() {
        if (last >= TICK_CAP) return last;
        last = Math.min(TICK_CAP, last + TICK_STEP);
        return last;
    }

    /**
     * 吸收一次安装器回调，返回应显示的总进度（0..1）。
     *
     * @param step  阶段描述（安装器原样上报的文本）
     * @param done  当前阶段已完成量
     * @param total 当前阶段总量，&lt;= 0 表示该阶段没有分母
     */
    public synchronized double advance(String step, int done, int total) {
        if (step == null || step.isBlank()) return last;
        if (step.contains("安装完成")) {
            lastStep = step;
            last = 1.0;
            return last;
        }
        String cls = classify(step);
        if (!cls.equals(lastClass)) {
            // 换阶段：从剩余进度里划一块给这个阶段
            lastClass = cls;
            stageLo = last;
            stageHi = last + weight(cls) * (1.0 - last);
            lastStep = step;
        }
        if (total > 0 && done >= 0) {
            double f = Math.min(1.0, Math.max(0.0, (double) done / total));
            last = Math.max(last, stageLo + (stageHi - stageLo) * f);
        } else if (!step.equals(lastStep)) {
            last = Math.max(last, Math.min(stageHi, last + CREEP));
        }
        lastStep = step;
        return last;
    }

    private static String classify(String step) {
        if (step.startsWith("解压整合包")) return "unpackOuter";
        if (step.contains("解析") || step.contains("查询") || step.contains("清单")
                || step.contains("读取") || step.contains("依赖")) return "parse";
        if (step.contains("释放") || step.contains("解压") || step.contains("解包")) return "unpackInner";
        if (step.contains("下载整合包")) return "download";
        return "final";
    }

    private static double weight(String cls) {
        return switch (cls) {
            case "parse" -> 0.05;
            case "unpackOuter" -> 0.18;
            case "unpackInner" -> 0.16;
            case "download" -> 0.55;
            default -> 0.35;
        };
    }
}
