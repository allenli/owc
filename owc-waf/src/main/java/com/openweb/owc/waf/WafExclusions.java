package com.openweb.owc.waf;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 误报排除与白名单（{@code conf/waf/exclusions.json}）。
 *
 * <pre>{@code
 * {
 *   "version": 1,
 *   "allow": [ {"path": "^/health$"}, {"ip": "10.0.0.0/8"} ],
 *   "rules": [
 *     {"ruleIds": [942100], "path": "^/api/search$", "arg": "^q$", "method": "POST",
 *      "reason": "free text search", "expires": "2027-01-31"}
 *   ]
 * }
 * }</pre>
 *
 * <p>匹配语义：allow 条目 → 整个请求跳过 WAF（path 匹配 或 ip 匹配；同一 allow 内多条件需**全部**匹配，
 * 单条件即全匹配）；rules 条目 → 只排除指定规则（ruleIds 为空 = 该 path/method/arg 下全部规则）：
 * path（对 decoded path 做 regex find）、method（精确）、arg（任一参数名 regex）。expires 过期自动失效。</p>
 *
 * <p><strong>内置默认 allow</strong>（{@link #DEFAULT_ALLOWED_PATHS}）：管理台自身 API
 * {@code ^/admin-console/api/}。管理台已有 loopback + admin token 守卫，WAF 不是其访问控制；CRS 会把
 * 管理台写请求的 JSON 正文（整份 server.json、{@code ../} 回滚路径、keyStore 空串等）误判为 SQLi/穿越/
 * 响应拆分而 403。该内置 allow 只在 {@code waf.defaultExclusions=true}（默认）时生效，且<strong>不计入</strong>
 * {@link #allowCount()}（{@code exclusions.json} 的 allow 计数/管理 API 语义不变），仅匹配
 * {@code /admin-console/api/} 前缀（不匹配页面、{@code /waf-demo/*} 或其它路径）。</p>
 */
public final class WafExclusions {

    private record RuleEx(String[] ids, Pattern path, Pattern arg, String method, String reason, LocalDate expires) {
    }

    private record AllowEx(Pattern path, List<IpCidr> ips) {
    }

    /**
     * OWC 内置默认排除的规则（与 OWCA 部署形态相关的已知高误报规则）：
     * <ul>
     *   <li>920350 Host 头为 IP 字面量 —— 按 IP:port 直接访问是 OWC 常见部署方式（127.0.0.1:18084、内网 IP），
     *       CRS 该规则会对每个请求告警（WARNING/3 分）。默认排除；设 {@code waf.defaultExclusions=false} 可关闭。</li>
     * </ul>
     */
    public static final java.util.Set<Integer> DEFAULT_EXCLUDED_RULE_IDS = java.util.Set.of(920350);

    /**
     * 内置默认 allow 的路径 regex（整请求跳过 WAF；仅 {@code waf.defaultExclusions=true} 生效）。
     * 管理台 API：loopback + token 守卫，WAF 不承担其访问控制；避免 CRS 对管理台 JSON 写请求的固定误报。
     */
    public static final String DEFAULT_ALLOW_ADMIN_CONSOLE_PATH = "^/admin-console/api/";
    public static final java.util.List<String> DEFAULT_ALLOWED_PATHS =
            java.util.List.of(DEFAULT_ALLOW_ADMIN_CONSOLE_PATH);

    private final List<RuleEx> rules;
    private final List<AllowEx> allow;
    private final List<String> warnings;
    private final java.util.Set<Integer> builtinExcluded;
    /** 编译后的内置 allow 路径（含 includeBuiltinDefaults 时由 {@link #DEFAULT_ALLOWED_PATHS} 编译）。 */
    private final List<Pattern> builtinAllow;

    private WafExclusions(List<RuleEx> rules, List<AllowEx> allow, List<String> warnings,
                          java.util.Set<Integer> builtinExcluded, List<Pattern> builtinAllow) {
        this.rules = rules == null ? List.of() : rules;
        this.allow = allow == null ? List.of() : allow;
        this.warnings = warnings == null ? List.of() : warnings;
        this.builtinExcluded = builtinExcluded == null ? java.util.Set.of() : builtinExcluded;
        this.builtinAllow = builtinAllow == null ? List.of() : builtinAllow;
    }

    public static WafExclusions empty() {
        return new WafExclusions(List.of(), List.of(), List.of(), java.util.Set.of(), List.of());
    }

    public java.util.Set<Integer> builtinExcluded() {
        return builtinExcluded;
    }

    /** 内置 allow 路径 regex 源码（供 status/文档展示；不含 exclusions.json 的 allow 条目）。 */
    public List<String> builtinAllow() {
        return builtinAllow.stream().map(Pattern::pattern).toList();
    }

    public List<String> warnings() {
        return warnings;
    }

    public int ruleCount() {
        return rules.size();
    }

    public int allowCount() {
        return allow.size();
    }

    public static WafExclusions load(Path file, boolean includeBuiltinDefaults) {
        java.util.Set<Integer> builtin = includeBuiltinDefaults
                ? DEFAULT_EXCLUDED_RULE_IDS : java.util.Set.of();
        List<Pattern> builtinAllow = includeBuiltinDefaults
                ? compileBuiltinAllow() : List.of();
        if (file == null || !Files.isRegularFile(file)) {
            return new WafExclusions(List.of(), List.of(), List.of(), builtin, builtinAllow);
        }
        List<String> warnings = new ArrayList<>();
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return new WafExclusions(List.of(), List.of(), List.of(), builtin, builtinAllow);
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> root = new ObjectMapper().readValue(text, LinkedHashMap.class);
            List<RuleEx> rr = new ArrayList<>();
            Object rulesObj = root.get("rules");
            if (rulesObj instanceof List<?> list) {
                int idx = 0;
                for (Object o : list) {
                    idx++;
                    if (!(o instanceof Map<?, ?> m)) {
                        continue;
                    }
                    LocalDate expires = null;
                    Object ex = m.get("expires");
                    if (ex instanceof String es && !es.isBlank()) {
                        try {
                            expires = LocalDate.parse(es.trim());
                        } catch (Exception e) {
                            warnings.add("exclusions rules[" + idx + "] expires 非法，忽略: " + es);
                        }
                    }
                    if (expires != null && expires.isBefore(LocalDate.now())) {
                        warnings.add("exclusions rules[" + idx + "] 已过期（" + expires + "），自动失效");
                        continue;
                    }
                    String[] ids = null;
                    Object idsObj = m.get("ruleIds");
                    if (idsObj instanceof List<?> idList && !idList.isEmpty()) {
                        ids = new String[idList.size()];
                        for (int i = 0; i < idList.size(); i++) {
                            Object v = idList.get(i);
                            ids[i] = String.valueOf(v);
                        }
                    }
                    Pattern path = compile(m.get("path"), warnings, "rules[" + idx + "].path");
                    Pattern arg = compile(m.get("arg"), warnings, "rules[" + idx + "].arg");
                    String method = m.get("method") instanceof String ms ? ms.trim().toUpperCase(Locale.ROOT) : null;
                    String reason = m.get("reason") instanceof String rs ? rs : "";
                    rr.add(new RuleEx(ids, path, arg, method, reason, expires));
                }
            }
            List<AllowEx> allow = new ArrayList<>();
            Object allowObj = root.get("allow");
            if (allowObj instanceof List<?> list) {
                int idx = 0;
                for (Object o : list) {
                    idx++;
                    if (!(o instanceof Map<?, ?> m)) {
                        continue;
                    }
                    Object ex = m.get("expires");
                    if (ex instanceof String es && !es.isBlank()) {
                        try {
                            LocalDate d = LocalDate.parse(es.trim());
                            if (d.isBefore(LocalDate.now())) {
                                warnings.add("exclusions allow[" + idx + "] 已过期（" + d + "），自动失效");
                                continue;
                            }
                        } catch (Exception e) {
                            warnings.add("exclusions allow[" + idx + "] expires 非法，忽略: " + es);
                        }
                    }
                    Pattern path = compile(m.get("path"), warnings, "allow[" + idx + "].path");
                    List<IpCidr> ips = new ArrayList<>();
                    Object ipObj = m.get("ip");
                    if (ipObj instanceof String ipText) {
                        for (String ip : ipText.split("[,\\s]+")) {
                            IpCidr c = IpCidr.parse(ip);
                            if (c != null) {
                                ips.add(c);
                            }
                        }
                    } else if (ipObj instanceof List<?> ipList) {
                        for (Object io : ipList) {
                            IpCidr c = IpCidr.parse(String.valueOf(io));
                            if (c != null) {
                                ips.add(c);
                            }
                        }
                    }
                    if (path != null || !ips.isEmpty()) {
                        allow.add(new AllowEx(path, ips));
                    }
                }
            }
            return new WafExclusions(rr, allow, warnings, builtin, builtinAllow);
        } catch (Exception e) {
            warnings.add("exclusions.json 解析失败（忽略，全部规则生效）: " + e.getMessage());
            return new WafExclusions(List.of(), List.of(), warnings, builtin, builtinAllow);
        }
    }

    private static List<Pattern> compileBuiltinAllow() {
        List<Pattern> out = new ArrayList<>();
        for (String p : DEFAULT_ALLOWED_PATHS) {
            try {
                out.add(Pattern.compile(p));
            } catch (PatternSyntaxException e) {
                // 内置常量 regex；万一写错则忽略该条（不影响配置 allow 的行为）
            }
        }
        return List.copyOf(out);
    }

    private static Pattern compile(Object v, List<String> warnings, String field) {
        if (!(v instanceof String s) || s.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(s);
        } catch (PatternSyntaxException e) {
            warnings.add("exclusions " + field + " 正则非法: " + e.getMessage());
            return null;
        }
    }

    /** allowlist：整请求跳过 WAF。 */
    public boolean allowRequest(WafRequestContext ctx) {
        // 内置默认 allow（管理台 API；不计入 exclusions.allow 计数）：仅按**规范化后**的 path 前缀匹配
        // （不看 method/ip），故意不看 rawPath——否则 `/admin-console/api/../waf-demo/sqli` 这类原始路径
        // 会在规范化后落到别处时借内置 allow 绕过 WAF。
        for (Pattern p : builtinAllow) {
            if (p.matcher(ctx.path()).find()) {
                return true;
            }
        }
        for (AllowEx a : allow) {
            // R9-WAF-02：配置 allow 也只匹配规范化后的 path，不再匹配 rawPath——否则 `/public/%2e%2e/...`
            // 可在规范化后落到受保护路径时借前缀白名单跳过整个 WAF。
            boolean pathOk = a.path == null || a.path.matcher(ctx.path()).find();
            boolean ipOk = a.ips.isEmpty();
            if (!ipOk) {
                for (IpCidr cidr : a.ips) {
                    if (cidr.matches(ctx.remoteAddr())) {
                        ipOk = true;
                        break;
                    }
                }
            }
            if (pathOk && ipOk) {
                return true;
            }
        }
        return false;
    }

    /** 某条规则在当前请求是否被排除（不参与评分/日志）。 */
    public boolean excludes(WafRule rule, WafRequestContext ctx) {
        if (builtinExcluded.contains(rule.id)) {
            return true;
        }
        for (RuleEx r : rules) {
            if (r.ids != null) {
                boolean idMatch = false;
                for (String id : r.ids) {
                    if (id.equals(String.valueOf(rule.id)) || id.equalsIgnoreCase(rule.family())) {
                        idMatch = true;
                        break;
                    }
                }
                if (!idMatch) {
                    continue;
                }
            }
            if (r.method != null && !r.method.equalsIgnoreCase(ctx.method())) {
                continue;
            }
            // R9-WAF-02：规则排除的 path 同样只匹配规范化 path（rawPath 不参与）。
            if (r.path != null && !r.path.matcher(ctx.path()).find()) {
                continue;
            }
            if (r.arg != null) {
                boolean argHit = false;
                for (WafRequestContext.Value v : ctx.allArgs()) {
                    if (v.name() != null && r.arg.matcher(v.name()).find()) {
                        argHit = true;
                        break;
                    }
                }
                if (!argHit) {
                    continue;
                }
            }
            return true;
        }
        return false;
    }
}
