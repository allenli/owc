package com.openweb.owc.classloader;

/**
 * 类加载委托策略（应用隔离的核心策略点）。
 */
public interface ClassLoaderPolicy {

    /**
     * 该类是否必须由父加载器优先加载（共享 API / JDK / 容器内部类）。
     * 未列出的类默认 webapp-first（子优先），实现应用依赖隔离。
     */
    boolean parentFirst(String className);

    /** 资源查找是否优先委派父加载器。 */
    default boolean delegateResource(String resourceName) {
        return false;
    }
}
