package com.openweb.owc.waf;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 规则算子求值（CRS 子集 + OWC 自研 {@code @owcSqli}/{@code @owcXss}）。
 */
public final class WafOperators {

    private WafOperators() {
    }

    /**
     * @param rule   当前规则（operator/pattern/phrases/capture）
     * @param value  已变换后的变量值
     * @param state  TX 状态（capture 写 TX.0..N）
     * @param ctx    请求上下文（ipMatch 用 remoteAddr）
     * @return operator 是否命中（未考虑 rule.negated）
     */
    public static boolean evaluate(WafRule rule, String value, WafEvalState state, WafRequestContext ctx) {
        String v = value == null ? "" : value;
        String arg = rule.operatorArg == null ? "" : rule.operatorArg;
        if (arg.contains("%{")) {
            arg = expandMacros(arg, state, ctx);
        }
        switch (rule.operator) {
            case "rx": {
                Pattern p = rule.pattern;
                if (p == null) {
                    return false;
                }
                Matcher m = p.matcher(v);
                boolean hit = m.find();
                if (hit && rule.capture) {
                    try {
                        state.setTx("tx.0", m.group(0));
                        for (int i = 1; i <= m.groupCount() && i <= 9; i++) {
                            String g = m.group(i);
                            if (g != null) {
                                state.setTx("tx." + i, g);
                            }
                        }
                    } catch (RuntimeException ignored) {
                        // 忽略 capture 失败
                    }
                }
                return hit;
            }
            case "pm":
            case "pmFromFile": {
                List<String> phrases = rule.phrases;
                if (phrases == null || phrases.isEmpty()) {
                    return false;
                }
                String lv = v.toLowerCase(Locale.ROOT);
                List<String> lower = rule.phrasesLower;
                if (lower != null) {
                    // 性能：短语已在导入期预小写（避免每个值 × 每条短语重复 toLowerCase，含 2000+ 行数据文件）
                    for (String ph : lower) {
                        int idx = ph.isEmpty() ? -1 : lv.indexOf(ph);
                        if (idx >= 0) {
                            capturePhrase(rule, state, v, idx, ph.length());
                            return true;
                        }
                    }
                    return false;
                }
                for (String ph : phrases) {
                    if (ph == null || ph.isEmpty()) {
                        continue;
                    }
                    String lph = ph.toLowerCase(Locale.ROOT);
                    int idx = lv.indexOf(lph);
                    if (idx >= 0) {
                        capturePhrase(rule, state, v, idx, lph.length());
                        return true;
                    }
                }
                return false;
            }
            case "contains":
                return v.toLowerCase(Locale.ROOT).contains(arg.toLowerCase(Locale.ROOT));
            case "containsWord": {
                String lv = v.toLowerCase(Locale.ROOT);
                String la = arg.toLowerCase(Locale.ROOT);
                int from = 0;
                while (true) {
                    int idx = lv.indexOf(la, from);
                    if (idx < 0) {
                        return false;
                    }
                    boolean leftOk = idx == 0 || !isWordChar(lv.charAt(idx - 1));
                    int end = idx + la.length();
                    boolean rightOk = end >= lv.length() || !isWordChar(lv.charAt(end));
                    if (leftOk && rightOk) {
                        return true;
                    }
                    from = idx + 1;
                }
            }
            case "beginsWith":
                return v.toLowerCase(Locale.ROOT).startsWith(arg.toLowerCase(Locale.ROOT));
            case "endsWith":
                return v.toLowerCase(Locale.ROOT).endsWith(arg.toLowerCase(Locale.ROOT));
            case "streq":
                return v.equals(arg) || v.equalsIgnoreCase(arg);
            case "eq":
                return cmp(v, arg) == 0;
            case "ge":
                return cmp(v, arg) >= 0;
            case "gt":
                return cmp(v, arg) > 0;
            case "le":
                return cmp(v, arg) <= 0;
            case "lt":
                return cmp(v, arg) < 0;
            case "within": {
                for (String w : arg.trim().split("\\s+")) {
                    if (w.equalsIgnoreCase(v.trim())) {
                        return true;
                    }
                }
                return false;
            }
            case "ipMatch": {
                for (IpCidr cidr : IpCidr.parseList(arg)) {
                    if (cidr.matches(ctx == null ? "" : ctx.remoteAddr())) {
                        return true;
                    }
                }
                return false;
            }
            case "validateByteRange":
                return validateByteRange(v, arg);
            case "validateUtf8Encoding":
                return !validUtf8(v);
            case "validateUrlEncoding":
                return !validUrlEncoding(v);
            case "unconditionalMatch":
                return true;
            case "owcSqli":
                return OwcSqli.detect(v);
            case "owcXss":
                return OwcXss.detect(v);
            default:
                return false;
        }
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    /** @pm/@pmFromFile 的 {@code capture}：TX.0 = 命中的短语在原始值中的片段（§18.12，932180 的 logdata 用）。 */
    private static void capturePhrase(WafRule rule, WafEvalState state, String original, int index, int length) {
        if (rule == null || !rule.capture || state == null) {
            return;
        }
        int start = Math.max(0, Math.min(index, original.length()));
        int end = Math.max(start, Math.min(original.length(), index + length));
        state.setTx("tx.0", original.substring(start, end));
    }

    /**
     * 算子参数宏展开：先展开 {@code %{tx.*}}（{@link WafEvalState#expand}），再支持链式规则用到的
     * 请求侧宏 {@code %{request_headers.<name>}}（Host 等请求头）、{@code %{ARGS.<name>}}（参数值）与
     * {@code %{remote_addr}}；未识别的宏原样保留（与既有行为一致）。
     */
    static String expandMacros(String s, WafEvalState state, WafRequestContext ctx) {
        String out = state == null ? s : state.expand(s);
        if (ctx == null || out == null || !out.contains("%{")) {
            return out == null ? "" : out;
        }
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < out.length()) {
            int start = out.indexOf("%{", i);
            if (start < 0) {
                sb.append(out, i, out.length());
                break;
            }
            sb.append(out, i, start);
            int end = out.indexOf('}', start + 2);
            if (end < 0) {
                sb.append(out, start, out.length());
                break;
            }
            String name = out.substring(start + 2, end).trim();
            String lower = name.toLowerCase(Locale.ROOT);
            String val = null;
            if (lower.startsWith("request_headers.") || lower.startsWith("request_header.")) {
                int dot = name.indexOf('.');
                val = ctx.firstHeader(name.substring(dot + 1));
            } else if (lower.startsWith("args.")) {
                String argName = name.substring("args.".length());
                for (WafRequestContext.Value av : ctx.allArgs()) {
                    if (av.name() != null && av.name().equalsIgnoreCase(argName)) {
                        val = av.value();
                        break;
                    }
                }
            } else if ("remote_addr".equals(lower)) {
                val = ctx.remoteAddr();
            }
            if (val == null) {
                sb.append(out, start, end + 1);
            } else {
                sb.append(val);
            }
            i = end + 1;
        }
        return sb.toString();
    }

    private static double cmp(String value, String arg) {
        return num(value) - num(arg);
    }

    private static double num(String s) {
        if (s == null) {
            return 0;
        }
        String t = s.trim();
        if (t.isEmpty()) {
            return 0;
        }
        try {
            return Double.parseDouble(t);
        } catch (NumberFormatException e) {
            // ModSecurity：非数字字符串按 0 处理（或长度比较由 t:length 处理）
            return 0;
        }
    }

    private static boolean validateByteRange(String v, String arg) {
        boolean[] allowed = new boolean[256];
        for (String part : arg.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) {
                continue;
            }
            int dash = p.indexOf('-');
            try {
                int lo;
                int hi;
                if (dash < 0) {
                    lo = Integer.parseInt(p);
                    hi = lo;
                } else {
                    lo = Integer.parseInt(p.substring(0, dash).trim());
                    hi = Integer.parseInt(p.substring(dash + 1).trim());
                }
                lo = Math.max(0, lo);
                hi = Math.min(255, hi);
                for (int i = lo; i <= hi; i++) {
                    allowed[i] = true;
                }
            } catch (NumberFormatException ignored) {
                // ignore malformed part
            }
        }
        byte[] bytes = v.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (byte b : bytes) {
            if (!allowed[b & 0xff]) {
                return true; // 含范围外字节 → 命中
            }
        }
        return false;
    }

    /**
     * 值是否为「解码后的合法 UTF-8 文本」的 OWC 近似：Java String 已经过 UTF-8 解码
     * （无效字节变为 U+FFFD，非法代理对保留孤立代理项）→ 含 U+FFFD 或未配对代理项即判非法。
     * 对应 ModSecurity @validateUtf8Encoding（对原始字节校验；Java 字符串层等价近似）。
     */
    private static boolean validUtf8(String v) {
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '\uFFFD') {
                return false;
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= v.length() || !Character.isLowSurrogate(v.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean validUrlEncoding(String v) {
        for (int i = 0; i < v.length(); i++) {
            if (v.charAt(i) != '%') {
                continue;
            }
            if (i + 2 >= v.length() || !isHex(v.charAt(i + 1)) || !isHex(v.charAt(i + 2))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }
}
