package com.openweb.owc.classloader;

import java.util.List;

/**
 * 默认委托策略：JDK / Jakarta API / OWC 容器 / 日志实现由父加载器优先加载，其余 webapp-first。
 */
public final class DefaultClassLoaderPolicy implements ClassLoaderPolicy {

    public static final DefaultClassLoaderPolicy INSTANCE = new DefaultClassLoaderPolicy();

    private static final List<String> PARENT_FIRST_PREFIXES = List.of(
            "java.",
            "javax.",
            "jakarta.",
            "jdk.",
            "sun.",
            "com.sun.",
            "org.w3c.",
            "org.xml.",
            "com.openweb.owc.",
            "org.slf4j.",
            "ch.qos.logback."
    );

    @Override
    public boolean parentFirst(String className) {
        if (className == null) {
            return true;
        }
        for (String prefix : PARENT_FIRST_PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
