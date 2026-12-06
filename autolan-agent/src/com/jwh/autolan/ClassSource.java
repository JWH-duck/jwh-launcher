package com.jwh.autolan;

import java.util.Collection;

/** 类字节来源：运行时来自 Instrumentation，离线自检来自 jar。 */
interface ClassSource {

    Collection<String> names();

    byte[] bytes(String internalName);
}
