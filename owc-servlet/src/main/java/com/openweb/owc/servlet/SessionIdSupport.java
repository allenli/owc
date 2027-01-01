package com.openweb.owc.servlet;

/**
 * URL 重写会话跟踪（Servlet 6.0 §7.1.3）的唯一解析实现：{@code ;jsessionid=ID} 路径参数。
 *
 * <p>两处调用方——路由前剥离路径参数（{@code ContainerAdapter}）与取
 * {@code HttpServletRequest.getRequestedSessionId()}（{@code RequestImpl}）——都委托本类，
 * 避免各自维护一套扫描/终止符规则：</p>
 * <ul>
 *   <li>参数名大小写不敏感（{@code ;JSESSIONID=} 等价），只识别完整前缀 {@code ;jsessionid=}；</li>
 *   <li>ID 值终止于 {@code ;}、{@code /} 或 {@code ?}（路径段/查询边界）；其余路径参数原样保留；</li>
 *   <li>剥离路径时删除<b>所有</b>出现；提取 ID 时取<b>第一个</b>出现（空值视为无 ID）。</li>
 * </ul>
 *
 * <p>输入为原始（未百分号解码）路径，不做解码；{@code rawRequestPath()} 已去除 query/fragment，
 * 因此真实请求中 {@code ?} 不会出现，终止符集合对两条路径等价。</p>
 */
public final class SessionIdSupport {

    private static final String SESSION_ID_PARAMETER = ";jsessionid=";

    private SessionIdSupport() {
    }

    /** 一次性解析结果：剥离所有 {@code ;jsessionid=} 后的路径 + 第一个会话 ID（不存在为 null）。 */
    public record Parsed(String path, String sessionId) {
    }

    /** 解析原始路径：返回剥离后的路径与第一个 {@code ;jsessionid=} 的值。 */
    public static Parsed parse(String rawPath) {
        if (rawPath == null || rawPath.indexOf(';') < 0) {
            return new Parsed(rawPath, null);
        }
        StringBuilder stripped = new StringBuilder(rawPath.length());
        String sessionId = null;
        boolean sessionIdSeen = false;
        int i = 0;
        while (i < rawPath.length()) {
            char c = rawPath.charAt(i);
            if (c == ';' && rawPath.regionMatches(true, i, SESSION_ID_PARAMETER, 0,
                    SESSION_ID_PARAMETER.length())) {
                int start = i + SESSION_ID_PARAMETER.length();
                int end = start;
                while (end < rawPath.length()) {
                    char e = rawPath.charAt(end);
                    if (e == ';' || e == '/' || e == '?') {
                        break;
                    }
                    end++;
                }
                if (!sessionIdSeen) {
                    sessionIdSeen = true;
                    if (end > start) {
                        sessionId = rawPath.substring(start, end);
                    }
                }
                i = end;
                continue;
            }
            stripped.append(c);
            i++;
        }
        return new Parsed(stripped.toString(), sessionId);
    }

    /** 路由用：移除所有 {@code ;jsessionid=...} 路径参数，保留其余路径/路径参数。 */
    public static String stripPathParameter(String path) {
        return parse(path).path();
    }

    /** 取 requestedSessionId 用：原始路径中第一个 {@code ;jsessionid=} 的非空值，否则 null。 */
    public static String extractSessionId(String rawPath) {
        return parse(rawPath).sessionId();
    }
}
