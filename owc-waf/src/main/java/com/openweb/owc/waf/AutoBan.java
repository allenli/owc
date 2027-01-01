package com.openweb.owc.waf;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 自动封禁（OWC-DESIGN-009，P3）：同一客户端 IP 在窗口内累计 N 次「阻断级」命中 → 临时封禁 T 秒。
 * 有界内存（LRU + TTL）；重启清空；检测模式默认不计（{@code autoban.countInDetect=false}）。
 */
public final class AutoBan {

    private final WafFeatureConfig.Autoban cfg;
    private final LinkedHashMap<String, Entry> state;

    private static final class Entry {
        final ArrayDeque<Long> hits = new ArrayDeque<>();
        long bannedUntil;
    }

    public AutoBan(WafFeatureConfig.Autoban cfg) {
        this.cfg = cfg;
        this.state = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
                return size() > cfg.maxKeys;
            }
        };
    }

    public synchronized boolean isBanned(String ip) {
        if (ip == null) {
            return false;
        }
        Entry e = state.get(ip);
        return e != null && e.bannedUntil > System.currentTimeMillis();
    }

    /** 记录一次违规（窗口内计数）；返回 true = 本次触发/仍处于封禁。 */
    public synchronized boolean recordViolation(String ip) {
        if (ip == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        Entry e = state.computeIfAbsent(ip, k -> new Entry());
        long cutoff = now - cfg.windowSeconds * 1000L;
        while (!e.hits.isEmpty() && e.hits.peekFirst() < cutoff) {
            e.hits.pollFirst();
        }
        e.hits.addLast(now);
        if (e.hits.size() >= cfg.threshold) {
            e.bannedUntil = now + cfg.banSeconds * 1000L;
            e.hits.clear();
            return true;
        }
        return e.bannedUntil > now;
    }

    public synchronized int bannedCount() {
        long now = System.currentTimeMillis();
        int n = 0;
        for (Entry e : state.values()) {
            if (e.bannedUntil > now) {
                n++;
            }
        }
        return n;
    }

    public synchronized void clear() {
        state.clear();
    }

    public synchronized Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", cfg.enabled);
        m.put("threshold", cfg.threshold);
        m.put("windowSeconds", cfg.windowSeconds);
        m.put("banSeconds", cfg.banSeconds);
        m.put("countInDetect", cfg.countInDetect);
        m.put("trackedIps", state.size());
        m.put("bannedIps", bannedCount());
        return m;
    }
}
