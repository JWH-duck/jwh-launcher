package com.jwh.autolan;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 运行时类字节来源：已加载类 + 各自 ClassLoader 的 class 资源。 */
final class InstSource implements ClassSource {

    private final List<String> names = new ArrayList<>();
    private final Map<String, Class<?>> byName = new HashMap<>();
    private final Map<String, byte[]> bytes = new HashMap<>();
    private final java.util.Set<String> seen = new java.util.HashSet<>();

    InstSource(Instrumentation inst) {
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c == null || c.isArray() || c.isPrimitive()) {
                continue;
            }
            String n = c.getName().replace('.', '/');
            if (seen.add(n)) {
                names.add(n);
                byName.put(n, c);
            }
        }
    }

    @Override
    public Collection<String> names() {
        return names;
    }

    @Override
    public byte[] bytes(String internalName) {
        if (bytes.containsKey(internalName)) {
            return bytes.get(internalName);
        }
        Class<?> c = byName.get(internalName);
        byte[] b = null;
        if (c != null) {
            try (InputStream in = c.getResourceAsStream("/" + internalName + ".class")) {
                if (in != null) {
                    b = in.readAllBytes();
                }
            } catch (Throwable ignored) {
            }
        }
        bytes.put(internalName, b);
        return b;
    }
}
