package com.openweb.owc.waf;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 响应钓鱼检测（OWC-DESIGN-009 §6.G，P3，默认在 {@code waf.response.enabled} 时启用）：
 * 检测被注入/篡改的 HTML 中「指向外域」的表单 action、meta refresh、JS 跳转（应用内钓鱼面）。
 *
 * <p>同源（与请求 Host 相等/子域）与 {@code response.phishing.allowedDomains} 白名单不告警；
 * 不检测站外钓鱼站点（边界见设计 §1.3）。高误报场景应保持 detect 或关闭
 * （{@code waf.response.phishing=false}）。</p>
 */
public final class PhishingDetector {

    public record Finding(int ruleId, String code, String message, String matchedVar) {
    }

    private static final Pattern FORM = Pattern.compile("(?is)<form\\b[^>]*>");
    private static final Pattern ACTION = Pattern.compile(
            "(?is)\\baction\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
    private static final Pattern META_REFRESH = Pattern.compile("(?is)<meta\\b[^>]*http-equiv\\s*=\\s*[\"']?refresh[\"']?[^>]*>");
    private static final Pattern CONTENT = Pattern.compile(
            "(?is)\\bcontent\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
    private static final Pattern JS_LOC = Pattern.compile(
            "(?is)\\b(?:window\\.)?location(?:\\.href)?\\s*=\\s*[\"']\\s*((?:https?:)?//[^\"']+)[\"']");
    private static final Pattern JS_CALL = Pattern.compile(
            "(?is)\\b(?:window\\.)?location\\.(?:replace|assign)\\s*\\(\\s*[\"']\\s*((?:https?:)?//[^\"']+)[\"']");
    private static final Pattern URL_IN_REFRESH = Pattern.compile("(?is)url\\s*=\\s*['\"]?([^'\"\\s;>]+)");

    private PhishingDetector() {
    }

    /**
     * @param html         响应体文本（HTML；非 HTML 由调用方跳过）
     * @param requestHost  请求 Host（可能带端口）
     * @param allowed      额外允许的外域（相等或子域）
     */
    public static List<Finding> inspect(String html, String requestHost, List<String> allowed) {
        List<Finding> out = new ArrayList<>();
        if (html == null || html.isEmpty()) {
            return out;
        }
        String host = normalizeHost(requestHost);
        // 1) 外域 <form action>
        Matcher f = FORM.matcher(html);
        while (f.find()) {
            String tag = f.group();
            Matcher a = ACTION.matcher(tag);
            if (!a.find()) {
                continue;
            }
            String action = first(a);
            if (isExternal(action, host, allowed)) {
                out.add(new Finding(991201, "PHISHING-FORM-ACTION",
                        "外域表单 action: " + abbreviate(action, 120), "RESPONSE_BODY"));
                break;
            }
        }
        // 2) meta refresh 外域跳转
        Matcher m = META_REFRESH.matcher(html);
        while (m.find()) {
            String tag = m.group();
            Matcher c = CONTENT.matcher(tag);
            if (!c.find()) {
                continue;
            }
            String content = first(c);
            Matcher u = URL_IN_REFRESH.matcher(content);
            if (u.find() && isExternal(u.group(1), host, allowed)) {
                out.add(new Finding(991202, "PHISHING-META-REFRESH",
                        "meta refresh 外域跳转: " + abbreviate(u.group(1), 120), "RESPONSE_BODY"));
                break;
            }
        }
        // 3) JS 外域跳转（location = / location.replace / assign）
        Matcher j1 = JS_LOC.matcher(html);
        if (j1.find() && isExternal(j1.group(1), host, allowed)) {
            out.add(new Finding(991203, "PHISHING-JS-REDIRECT",
                    "JS 外域跳转: " + abbreviate(j1.group(1), 120), "RESPONSE_BODY"));
        } else {
            Matcher j2 = JS_CALL.matcher(html);
            if (j2.find() && isExternal(j2.group(1), host, allowed)) {
                out.add(new Finding(991203, "PHISHING-JS-REDIRECT",
                        "JS 外域跳转: " + abbreviate(j2.group(1), 120), "RESPONSE_BODY"));
            }
        }
        return out;
    }

    private static String first(Matcher m) {
        for (int i = 1; i <= m.groupCount(); i++) {
            if (m.group(i) != null) {
                return m.group(i).trim();
            }
        }
        return "";
    }

    private static String abbreviate(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    static boolean isExternal(String url, String requestHost, List<String> allowed) {
        if (url == null) {
            return false;
        }
        String u = url.trim();
        if (u.isEmpty()) {
            return false;
        }
        String lower = u.toLowerCase(Locale.ROOT);
        if (lower.startsWith("javascript:") || lower.startsWith("data:")) {
            return true;
        }
        if (!(lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("//"))) {
            return false; // 相对路径 / 同源
        }
        String h = hostOfUrl(u);
        if (h == null || h.isEmpty()) {
            return false;
        }
        if (requestHost != null && (h.equals(requestHost) || h.endsWith("." + requestHost)
                || requestHost.endsWith("." + h))) {
            return false;
        }
        if (allowed != null) {
            for (String a : allowed) {
                String d = normalizeHost(a);
                if (d != null && (h.equals(d) || h.endsWith("." + d))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static String hostOfUrl(String url) {
        String v = url.trim();
        int s = v.indexOf("://");
        if (s >= 0) {
            v = v.substring(s + 3);
        } else if (v.startsWith("//")) {
            v = v.substring(2);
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
            int colon = v.indexOf(':');
            if (colon >= 0) {
                v = v.substring(0, colon);
            }
        }
        return v.toLowerCase(Locale.ROOT);
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return null;
        }
        String v = host.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("[")) {
            int end = v.indexOf(']');
            if (end > 0) {
                return v.substring(0, end + 1);
            }
            return v;
        }
        int colon = v.indexOf(':');
        return colon >= 0 ? v.substring(0, colon) : v;
    }
}
