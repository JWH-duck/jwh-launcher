package com.jwh.autolan;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** 离线自检用：直接从 jar 读类字节，跑与运行时完全相同的发现逻辑。 */
final class ZipSource implements ClassSource, AutoCloseable {

    private final ZipFile zip;
    private final List<String> names = new ArrayList<>();

    ZipSource(File file) throws IOException {
        this.zip = new ZipFile(file);
        java.util.Enumeration<? extends ZipEntry> en = zip.entries();
        while (en.hasMoreElements()) {
            ZipEntry e = en.nextElement();
            String n = e.getName();
            if (n.endsWith(".class") && !n.startsWith("META-INF/")) {
                names.add(n.substring(0, n.length() - 6));
            }
        }
    }

    @Override
    public Collection<String> names() {
        return names;
    }

    @Override
    public byte[] bytes(String internalName) {
        ZipEntry e = zip.getEntry(internalName + ".class");
        if (e == null) {
            return null;
        }
        try (InputStream in = zip.getInputStream(e)) {
            return Io.readAll(in);
        } catch (IOException ex) {
            return null;
        }
    }

    @Override
    public void close() throws IOException {
        zip.close();
    }
}
