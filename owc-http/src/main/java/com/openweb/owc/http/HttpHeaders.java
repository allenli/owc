package com.openweb.owc.http;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;

/**
 * {@link Headers} 默认实现（LinkedHashMap，名称小写归一化查找，保留首次出现的大小写）。
 *
 * <p>2026-12-26 性能优化（Tier 1，不改语义）：{@link #normalize(CharSequence)} 对「已是 ASCII 小写」
 * 的名称直接返回原串（不再每次都 {@code toLowerCase}）；{@code Entry} 保存规范化 key，供同包
 * {@link Http11ResponseWriter} 遍历时复用；{@link #values(String)} 的只读视图按 Entry 缓存。</p>
 */
public final class HttpHeaders implements Headers {

    /** 头部条目。包内可见（{@link Http11ResponseWriter} 同包直接遍历，避免 names()/values() 的临时分配）。 */
    static final class Entry {
        /** 首次插入时的大小写原文（输出时保留）。 */
        final String name;
        /** 规范化（小写）key；与 map 的 key 相同。 */
        final String key;
        /** 原始可变值列表（仅本类写入）。 */
        final List<String> values = new ArrayList<>(2);
        private List<String> readOnly;

        private Entry(String name, String key) {
            this.name = name;
            this.key = key;
        }

        List<String> readOnlyValues() {
            List<String> view = readOnly;
            if (view == null) {
                view = Collections.unmodifiableList(values);
                readOnly = view;
            }
            return view;
        }
    }

    private final LinkedHashMap<String, Entry> map = new LinkedHashMap<>();

    @Override
    public void add(CharSequence name, String value) {
        String key = normalize(name);
        // 2026-12-26 性能优化（Tier 1.5）：get/put 替代 computeIfAbsent（避免 lambda/捕获分配与 computeIfAbsent 开销）
        Entry entry = map.get(key);
        if (entry == null) {
            entry = new Entry(name.toString(), key);
            map.put(key, entry);
        }
        entry.values.add(value);
    }

    @Override
    public void set(CharSequence name, String value) {
        String key = normalize(name);
        Entry entry = map.get(key);
        if (entry == null) {
            entry = new Entry(name.toString(), key);
            map.put(key, entry);
        } else {
            entry.values.clear();
        }
        entry.values.add(value);
    }

    @Override
    public String get(String name) {
        Entry entry = map.get(normalize(name));
        return (entry == null || entry.values.isEmpty()) ? null : entry.values.get(0);
    }

    @Override
    public List<String> values(String name) {
        Entry entry = map.get(normalize(name));
        if (entry == null) {
            return Collections.emptyList();
        }
        return entry.readOnlyValues();
    }

    @Override
    public boolean contains(String name) {
        return map.containsKey(normalize(name));
    }

    @Override
    public void remove(String name) {
        map.remove(normalize(name));
    }

    @Override
    public List<String> names() {
        List<String> names = new ArrayList<>(map.size());
        for (Entry entry : map.values()) {
            names.add(entry.name);
        }
        return names;
    }

    @Override
    public int size() {
        return map.size();
    }

    @Override
    public void clear() {
        map.clear();
    }

    /** 包内只读视图：按插入顺序返回条目（供 {@link Http11ResponseWriter} 单遍遍历；调用方不得修改）。 */
    Collection<Entry> entries() {
        return map.values();
    }

    /** 零分配遍历（2026-12-26 性能优化）：直接遍历条目，不构造 names()/values() 临时对象。 */
    @Override
    public void forEachHeader(BiConsumer<String, String> action) {
        for (Entry entry : map.values()) {
            for (String value : entry.values) {
                action.accept(entry.name, value);
            }
        }
    }

    /**
     * 规范化（小写）头部名。
     *
     * <p>快路径：全部字符为 ASCII 且不含 {@code A-Z} 时直接返回原串（与
     * {@code toLowerCase(Locale.ROOT)} 结果相同，不产生新对象）；含 {@code A-Z} 或非 ASCII 时
     * 仍走 {@code toLowerCase(Locale.ROOT)}（与旧实现完全一致）。</p>
     */
    private static String normalize(CharSequence name) {
        int len = name.length();
        for (int i = 0; i < len; i++) {
            char c = name.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                return name.toString().toLowerCase(Locale.ROOT);
            }
            if (c >= 0x80) {
                return name.toString().toLowerCase(Locale.ROOT);
            }
        }
        return name instanceof String s ? s : name.toString();
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        for (Entry entry : map.values()) {
            for (String value : entry.values) {
                sb.append(entry.name).append(": ").append(value).append("\r\n");
            }
        }
        return sb.toString();
    }
}
