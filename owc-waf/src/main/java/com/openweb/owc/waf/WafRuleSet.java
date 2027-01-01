package com.openweb.owc.waf;

import java.util.List;

/** 已加载的规则集快照（只读；由 {@link WafRuleSetLoader} 构造）。 */
public final class WafRuleSet {

    private final String name;
    private final String version;
    private final String source;
    private final String sourceSha256;
    private final String engineMin;
    private final String license;
    private final List<String> files;
    private final List<WafRule> rules;
    private final List<SecRuleParser.Skipped> skipped;
    private final List<String> warnings;
    private final long loadedAtMs;
    private final boolean builtin;

    public WafRuleSet(String name, String version, String source, String sourceSha256, String engineMin,
                      String license, List<String> files, List<WafRule> rules,
                      List<SecRuleParser.Skipped> skipped, List<String> warnings, long loadedAtMs,
                      boolean builtin) {
        this.name = name;
        this.version = version;
        this.source = source;
        this.sourceSha256 = sourceSha256;
        this.engineMin = engineMin;
        this.license = license;
        this.files = List.copyOf(files);
        this.rules = List.copyOf(rules);
        this.skipped = List.copyOf(skipped);
        this.warnings = List.copyOf(warnings);
        this.loadedAtMs = loadedAtMs;
        this.builtin = builtin;
    }

    public String name() { return name; }
    public String version() { return version; }
    public String source() { return source; }
    public String sourceSha256() { return sourceSha256; }
    public String engineMin() { return engineMin; }
    public String license() { return license; }
    public List<String> files() { return files; }
    public List<WafRule> rules() { return rules; }
    public List<SecRuleParser.Skipped> skipped() { return skipped; }
    public List<String> warnings() { return warnings; }
    public long loadedAtMs() { return loadedAtMs; }
    public boolean builtin() { return builtin; }

    /** 参与匹配的规则数（不含 SecMarker）。 */
    public int includedCount() {
        int n = 0;
        for (WafRule r : rules) {
            if (!r.isMarker()) {
                n++;
            }
        }
        return n;
    }

    public int skippedCount() {
        return skipped.size();
    }

    public int markerCount() {
        int n = 0;
        for (WafRule r : rules) {
            if (r.isMarker()) {
                n++;
            }
        }
        return n;
    }

    /** 按原因归类的 skipped 摘要（用于 status/日志）。 */
    public java.util.Map<String, Integer> skippedByReason() {
        java.util.Map<String, Integer> m = new java.util.LinkedHashMap<>();
        for (SecRuleParser.Skipped s : skipped) {
            String key = s.reason();
            int idx = key.indexOf('（');
            if (idx > 0) {
                key = key.substring(0, idx);
            }
            m.merge(key, 1, Integer::sum);
        }
        return m;
    }
}
