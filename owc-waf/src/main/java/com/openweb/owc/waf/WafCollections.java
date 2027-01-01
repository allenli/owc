package com.openweb.owc.waf;

import java.util.concurrent.ConcurrentHashMap;

/**
 * WAF {@code initcol} 持久集合（2026-12-26 第五轮）：{@code global}/{@code ip} 等命名集合的进程内有界存储。
 *
 * <p>生命周期跟随 {@link WafEngine}（reload / 重启即清空；不落盘、不跨节点）。每个集合最多
 * {@value #MAX_KEYS_PER_COLLECTION} 个键（满后不再新增，防内存被伪造键撑爆）；键/值长度由调用方限制。
 * CRS 4.25.2 仅规则 901320 使用 initcol（默认 {@code ENABLE_DEFAULT_COLLECTIONS} 未启用 → 惰性）；OWC 同时支持
 * 通过 {@code setvar:<collection>.<key>=...} 写集合与 {@code %{<collection>.<key>}} 宏读集合（仅本次请求
 * initcol 过的集合可读写）。</p>
 */
final class WafCollections {

    static final int MAX_KEYS_PER_COLLECTION = 4096;
    /** 2026-12-26 R6 审查 F-m4：键/值长度上限（与 initcol/WafEvalState 一致；防自定义规则/宏写爆内存）。 */
    static final int MAX_KEY_LENGTH = 256;
    static final int MAX_VALUE_LENGTH = 1024;

    private final ConcurrentHashMap<String, ConcurrentHashMap<String, String>> store = new ConcurrentHashMap<>();

    /** 初始化/确保集合键存在；集合已满且为新键 → false（不新增）。 */
    boolean init(String collection, String key) {
        if (collection == null || key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            return false;
        }
        ConcurrentHashMap<String, String> map = store.computeIfAbsent(collection, k -> new ConcurrentHashMap<>());
        // 2026-12-26 R6 F-m4：size 检查与新增必须原子（旧 check-then-put 并发可超 4096）。
        synchronized (map) {
            if (map.containsKey(key)) {
                return true;
            }
            if (map.size() >= MAX_KEYS_PER_COLLECTION) {
                return false;
            }
            map.put(key, "");
            return true;
        }
    }

    String get(String collection, String key) {
        ConcurrentHashMap<String, String> map = collection == null ? null : store.get(collection);
        return map == null || key == null ? null : map.get(key);
    }

    /** 写入集合键（不存在则按上限决定是否新增）；返回是否写入。 */
    boolean set(String collection, String key, String value) {
        if (collection == null || key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            return false;
        }
        String v = value == null ? "" : value;
        if (v.length() > MAX_VALUE_LENGTH) {
            v = v.substring(0, MAX_VALUE_LENGTH);
        }
        ConcurrentHashMap<String, String> map = store.computeIfAbsent(collection, k -> new ConcurrentHashMap<>());
        synchronized (map) {
            if (!map.containsKey(key) && map.size() >= MAX_KEYS_PER_COLLECTION) {
                return false;
            }
            map.put(key, v);
            return true;
        }
    }

    int size(String collection) {
        ConcurrentHashMap<String, String> map = store.get(collection);
        return map == null ? 0 : map.size();
    }

    int totalKeys() {
        int n = 0;
        for (ConcurrentHashMap<String, String> map : store.values()) {
            n += map.size();
        }
        return n;
    }

    void clear() {
        store.clear();
    }
}
