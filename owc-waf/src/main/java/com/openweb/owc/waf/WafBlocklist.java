package com.openweb.owc.waf;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 威胁情报 blocklist（OWC-DESIGN-009 §6.D，P3）：本地 JSON 数据文件（规则/数据内容，可来自威胁情报源或手工维护）。
 *
 * <pre>{@code
 * {
 *   "version": 1, "source": "internal-cti", "updatedAt": "2026-12-25T00:00:00Z",
 *   "ips": ["203.0.113.7", "198.51.100.0/24"],
 *   "domains": ["phish.example", "malware.test"],
 *   "userAgents": ["sqlmap", "masscan"],
 *   "paths": ["^/wp-admin", "/phpmyadmin"],
 *   "hashes": ["<sha256 of request body>"]
 * }
 * }</pre>
 *
 * <p>匹配：ips → 客户端 IP（remoteAddr，不做 XFF）；domains → Host 或 Referer 主机名（相等或子域）；
 * userAgents → UA 子串（不区分大小写）；paths → 请求 path 正则 find；hashes → 请求体 SHA-256。
 * 命中优先级：IP → 哈希 → 域名 → UA → 路径。</p>
 */
public final class WafBlocklist {

    public record Hit(int ruleId, String code, String message, String matchedVar) {
    }

    private final List<IpCidr> ips = new ArrayList<>();
    private final Set<String> domains = new LinkedHashSet<>();
    private final List<String> userAgents = new ArrayList<>();
    private final List<Pattern> paths = new ArrayList<>();
    private final Set<String> hashes = new LinkedHashSet<>();
    private final List<String> warnings = new ArrayList<>();
    private final String source;
    private final String updatedAt;

    private WafBlocklist(String source, String updatedAt) {
        this.source = source == null ? "" : source;
        this.updatedAt = updatedAt == null ? "" : updatedAt;
    }

    public static WafBlocklist load(Path file) {
        WafBlocklist bl = new WafBlocklist("", "");
        if (file == null || !Files.isRegularFile(file)) {
            if (file != null) {
                bl.warnings.add("blocklist 文件不存在: " + file);
            }
            return bl;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return bl;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> root = new ObjectMapper().readValue(text, LinkedHashMap.class);
            WafBlocklist b = new WafBlocklist(str(root.get("source")), str(root.get("updatedAt")));
            b.warnings.addAll(bl.warnings);
            for (Object o : list(root.get("ips"))) {
                IpCidr c = IpCidr.parse(String.valueOf(o));
                if (c != null) {
                    b.ips.add(c);
                } else {
                    b.warnings.add("blocklist ips 非法条目: " + o);
                }
            }
            for (Object o : list(root.get("domains"))) {
                String d = String.valueOf(o).trim().toLowerCase(Locale.ROOT);
                if (!d.isEmpty()) {
                    b.domains.add(d);
                }
            }
            for (Object o : list(root.get("userAgents"))) {
                String s = String.valueOf(o).trim();
                if (!s.isEmpty()) {
                    b.userAgents.add(s.toLowerCase(Locale.ROOT));
                }
            }
            for (Object o : list(root.get("paths"))) {
                String s = String.valueOf(o).trim();
                if (s.isEmpty()) {
                    continue;
                }
                try {
                    b.paths.add(Pattern.compile(s));
                } catch (PatternSyntaxException e) {
                    b.warnings.add("blocklist paths 正则非法: " + s);
                }
            }
            for (Object o : list(root.get("hashes"))) {
                String s = String.valueOf(o).trim().toLowerCase(Locale.ROOT);
                if (s.matches("[0-9a-f]{64}")) {
                    b.hashes.add(s);
                } else {
                    b.warnings.add("blocklist hashes 非法（需 sha256 hex）: " + o);
                }
            }
            return b;
        } catch (Exception e) {
            bl.warnings.add("blocklist 解析失败: " + e.getMessage());
            return bl;
        }
    }

    private static List<?> list(Object o) {
        return o instanceof List<?> l ? l : List.of();
    }

    private static String str(Object o) {
        return o instanceof String s ? s : "";
    }

    public List<String> warnings() {
        return warnings;
    }

    public int size() {
        return ips.size() + domains.size() + userAgents.size() + paths.size() + hashes.size();
    }

    public int ipCount() { return ips.size(); }
    public int domainCount() { return domains.size(); }
    public int uaCount() { return userAgents.size(); }
    public int pathCount() { return paths.size(); }
    public int hashCount() { return hashes.size(); }
    public String source() { return source; }
    public String updatedAt() { return updatedAt; }

    /** 匹配；无命中返回 null。 */
    public Hit match(WafRequestContext ctx) {
        // 1) IP
        for (IpCidr c : ips) {
            if (c.matches(ctx.remoteAddr())) {
                return new Hit(991001, "THREAT-IP", "Threat intel blocklist: client IP " + ctx.remoteAddr(),
                        "REMOTE_ADDR");
            }
        }
        // 2) body hash
        if (!hashes.isEmpty() && ctx.body().length > 0) {
            String h = sha256(ctx.body());
            if (hashes.contains(h)) {
                return new Hit(991005, "THREAT-HASH", "Threat intel blocklist: request body sha256 " + h, "REQUEST_BODY");
            }
        }
        // 3) domains: Host / Referer
        if (!domains.isEmpty()) {
            String host = hostOf(ctx.firstHeader("host"));
            if (host != null && domainHit(host)) {
                return new Hit(991002, "THREAT-DOMAIN", "Threat intel blocklist: Host " + host, "REQUEST_HEADERS:Host");
            }
            String ref = ctx.firstHeader("referer");
            if (ref != null) {
                String rh = hostOf(ref);
                if (rh != null && domainHit(rh)) {
                    return new Hit(991002, "THREAT-DOMAIN", "Threat intel blocklist: Referer host " + rh,
                            "REQUEST_HEADERS:Referer");
                }
            }
        }
        // 4) user-agent
        if (!userAgents.isEmpty()) {
            String ua = ctx.firstHeader("user-agent");
            if (ua != null) {
                String l = ua.toLowerCase(Locale.ROOT);
                for (String p : userAgents) {
                    if (l.contains(p)) {
                        return new Hit(991003, "THREAT-UA", "Threat intel blocklist: User-Agent matched '" + p + "'",
                                "REQUEST_HEADERS:User-Agent");
                    }
                }
            }
        }
        // 5) path regex
        for (Pattern p : paths) {
            if (p.matcher(ctx.path()).find()) {
                return new Hit(991004, "THREAT-PATH", "Threat intel blocklist: path matched " + p.pattern(),
                        "REQUEST_URI");
            }
        }
        return null;
    }

    private boolean domainHit(String host) {
        for (String d : domains) {
            if (host.equals(d) || host.endsWith("." + d)) {
                return true;
            }
        }
        return false;
    }

    private static String hostOf(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        int scheme = v.indexOf("://");
        if (scheme >= 0) {
            v = v.substring(scheme + 3);
        }
        int slash = v.indexOf('/');
        if (slash >= 0) {
            v = v.substring(0, slash);
        }
        int at = v.lastIndexOf('@');
        if (at >= 0) {
            v = v.substring(at + 1);
        }
        if (v.startsWith("[")) {
            int end = v.indexOf(']');
            if (end > 0) {
                v = v.substring(0, end + 1);
            }
        } else {
            int colon = v.lastIndexOf(':');
            if (colon > 0 && v.indexOf(':') == colon) {
                v = v.substring(0, colon);
            }
        }
        return v.isEmpty() ? null : v.toLowerCase(Locale.ROOT);
    }

    static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte x : d) {
                sb.append(String.format("%02x", x & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
