package com.jwh.launcher.plugin;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 玩家名单：从游戏目录的 <code>logs/latest.log</code> 里读「谁进来了、谁走了」，
 * 再加上 <code>usercache.json</code> 里见过的名字，给传送面板当候选。
 *
 * <p>这样玩家点名字就行，不用像手打指令那样记玩家 ID——效果等同原版聊天框里
 * 敲 <code>/tp </code> 之后弹出的玩家名补全。</p>
 *
 * <p>只读文件，不往游戏目录写任何东西，也不依赖加载器。</p>
 */
final class PlayerRoster {

    /**
     * 进/出世界的日志行。同一个事件在不同来源里长得不一样，所以几种都认：
     * <ul>
     *   <li><code>[minecraft/PlayerList]: Steve[local:E:1234] logged in with entity id 7 at (…)</code>——不随语言变</li>
     *   <li><code>[minecraft/MinecraftServer]: Steve joined the game</code>（英文客户端）</li>
     *   <li><code>[minecraft/MinecraftServer]: Steve加入了游戏</code>（中文客户端）</li>
     * </ul>
     */
    private static final Pattern[] JOIN = {
            Pattern.compile("([A-Za-z0-9_]{1,16})(?:\\[[^\\]]*\\])? logged in with entity id"),
            Pattern.compile("([A-Za-z0-9_]{1,16}) joined the game"),
            Pattern.compile("([A-Za-z0-9_]{1,16})加入了游戏"),
    };

    private static final Pattern[] LEFT = {
            Pattern.compile("([A-Za-z0-9_]{1,16})(?:\\[[^\\]]*\\])? lost connection"),
            Pattern.compile("([A-Za-z0-9_]{1,16}) left the game"),
            Pattern.compile("([A-Za-z0-9_]{1,16})离开了游戏"),
    };

    private static final int MAX_NAMES = 12;

    /** 外部塞进来的名字也要过一遍白名单：这些字会直接拼进指令，不能有空格/怪字符。 */
    private static final Pattern NAME_OK = Pattern.compile("[A-Za-z0-9_]{1,16}");

    private final Path log;
    private final Path usercache;

    private final LinkedHashSet<String> online = new LinkedHashSet<>();
    private final LinkedHashSet<String> known = new LinkedHashSet<>();

    private volatile List<String> snapshot = List.of();
    private volatile boolean running;
    private Thread thread;
    private long pos = -1L;
    private final long startedAt = System.currentTimeMillis();

    PlayerRoster(Path gameDir) {
        this.log = gameDir == null ? null : gameDir.resolve("logs").resolve("latest.log");
        this.usercache = gameDir == null ? null : gameDir.resolve("usercache.json");
    }

    void start() {
        if (running) {
            return;
        }
        running = true;
        thread = new Thread(this::loop, "jwh-player-roster");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) {
            t.interrupt();
        }
    }

    /** 当前候选名单：在线玩家排前面，其后是历史上进过世界的名字。 */
    List<String> snapshot() {
        return snapshot;
    }

    private void loop() {
        while (running) {
            try {
                pulse();
            } catch (Throwable ignored) {
                // 日志被占用/正在滚动时读一半失败，下一轮再来
            }
            try {
                Thread.sleep(2000L);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private synchronized void pulse() {
        readLog();
        readCache();
        refresh();
    }

    /**
     * 启动器把游戏 stdout 一行行读出来时会顺手喂进来——比等日志落盘快，
     * 而且这种把游戏输出直接接管的启动方式下，游戏目录里可能压根没有 latest.log。
     */
    void acceptLine(String line) {
        if (line == null || line.isEmpty()) {
            return;
        }
        String in = matchName(JOIN, line);
        if (in != null) {
            synchronized (this) {
                online.add(in);
                known.add(in);
                refresh();
            }
            return;
        }
        String out = matchName(LEFT, line);
        if (out != null) {
            synchronized (this) {
                online.remove(out);
                known.add(out);
                refresh();
            }
        }
    }

    /**
     * 从外部来源补名字（联机大厅房间后台的在线成员）。
     *
     * <p>房客端的客户端不会为「已经在线的人」打 join 日志，光靠日志这一栏永远是空的——
     * 只有把自己所在房间的成员名单并进来，传送面板才会跟房主看到的一样。</p>
     *
     * <p>这些名字按「在线」处理（排在候选表前面），非法字符一律丢掉，免得拼进指令出怪事。</p>
     */
    synchronized void addKnown(java.util.Collection<String> names) {
        if (names == null || names.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (String raw : names) {
            if (raw == null) {
                continue;
            }
            String n = raw.trim();
            if (!NAME_OK.matcher(n).matches()) {
                continue;
            }
            if (online.add(n)) {
                changed = true;
            }
            known.add(n);
        }
        if (changed) {
            refresh();
        }
    }

    private static String matchName(Pattern[] patterns, String line) {        for (Pattern p : patterns) {
            Matcher m = p.matcher(line);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    /** 在线在前、见过的名字在后，最多 {@link #MAX_NAMES} 个。 */
    private void refresh() {
        List<String> out = new ArrayList<>(online);
        for (String n : known) {
            if (!out.contains(n) && out.size() < MAX_NAMES) {
                out.add(n);
            }
        }
        snapshot = out;
    }

    private void readLog() {
        try {
            if (log == null || !Files.isRegularFile(log)) {
                return;
            }
            // 旧日志（上一局留下的）不能当这一局的在线名单用，否则一开局就显示一堆早就不在线的名字
            if (Files.getLastModifiedTime(log).toMillis() < startedAt - 300_000L) {
                return;
            }
            long len = Files.size(log);
            if (pos < 0L || len < pos) {
                // 刚启动或日志被轮转：从头读一遍
                pos = 0L;
                online.clear();
            }
            if (len == pos) {
                return;
            }
            try (RandomAccessFile raf = new RandomAccessFile(log.toFile(), "r")) {
                raf.seek(pos);
                long room = len - pos;
                byte[] buf = new byte[(int) Math.min(room, 1 << 20)];
                int n = raf.read(buf);
                if (n <= 0) {
                    return;
                }
                // 只消费到最后一个换行，半行留到下一轮
                int cut = -1;
                for (int i = n - 1; i >= 0; i--) {
                    if (buf[i] == '\n') {
                        cut = i + 1;
                        break;
                    }
                }
                if (cut <= 0) {
                    return;
                }
                pos += cut;
                String text = new String(buf, 0, cut, StandardCharsets.UTF_8);
                for (String line : text.split("\n")) {
                    String in = matchName(JOIN, line);
                    if (in != null) {
                        online.add(in);
                        known.add(in);
                        continue;
                    }
                    String out = matchName(LEFT, line);
                    if (out != null) {
                        online.remove(out);
                        known.add(out);
                    }
                }
            }
        } catch (Throwable ignored) {
            // 读不到就当这轮没数据
        }
    }

    private void readCache() {
        try {
            if (usercache == null || !Files.isRegularFile(usercache)) {
                return;
            }
            String s = Files.readString(usercache, StandardCharsets.UTF_8);
            Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"([A-Za-z0-9_]{1,16})\"").matcher(s);
            while (m.find()) {
                known.add(m.group(1));
            }
        } catch (Throwable ignored) {
            // cache 损坏就只靠日志
        }
    }
}
