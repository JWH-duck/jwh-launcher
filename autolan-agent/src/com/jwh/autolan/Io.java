package com.jwh.autolan;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Java 8 兼容的小工具。
 *
 * <p>agent 由启动器注入到玩家自己的 JVM 里，实例可能是 Java 8（1.12.2）、17（1.17~1.20.4）
 * 或 21（1.20.5+）。所以这里只能调 Java 8 就存在的 API：{@code InputStream.readAllBytes()}、
 * {@code Files.readString} 这类 11+ 的方法一律不能用，否则老实例会直接
 * UnsupportedClassVersionError / NoSuchMethodError 崩在进游戏之前。</p>
 */
final class Io {

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private Io() {
    }
}
