package com.openweb.owc.http;

import java.util.List;
import java.util.function.BiConsumer;

/**
 * HTTP 头部容器：名称大小写不敏感、保持插入顺序、支持多值。
 */
public interface Headers {

    void add(CharSequence name, String value);

    void set(CharSequence name, String value);

    String get(String name);

    List<String> values(String name);

    boolean contains(String name);

    void remove(String name);

    /** 已出现的头部名（按首次插入顺序，保留原始大小写）。 */
    List<String> names();

    int size();

    void clear();

    /**
     * 按插入顺序遍历所有 (name, value) 对（多值头逐值回调；name 保留首次出现的大小写）。
     * 默认实现基于 {@link #names()}/{@link #values(String)}；{@link HttpHeaders} 覆写为零分配遍历。
     * 2026-12-26 性能优化（Tier 1）新增（内部接口，default 方法，兼容既有实现）。
     */
    default void forEachHeader(BiConsumer<String, String> action) {
        for (String name : names()) {
            for (String value : values(name)) {
                action.accept(name, value);
            }
        }
    }
}
