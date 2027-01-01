package com.openweb.owc.servlet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.PushBuilder;

import com.openweb.owc.session.SessionManager;

/**
 * Servlet 6.0 {@link PushBuilder} 实现（OWC HTTP/2 服务端推送，RFC 9113 §8.4）。
 *
 * <p>每次 {@code HttpServletRequest.newPushBuilder()} 返回独立实例；仅当请求经支持 push 的 HTTP/2 连接到达时
 * 才可取得（{@link RequestData#pushHandler()} 非 null）。{@link #push()} 通过该回调把 PUSH_PROMISE 与推送
 * 请求交给连接器 {@code Http2Handler}：连接器分配偶数流号、发送 PUSH_PROMISE，并把推送流按普通请求派发到
 * 容器管线（DefaultServlet 等），响应经同一 HTTP/2 连接以独立流写回。本类不做任何伪造/本地应答。</p>
 *
 * <p>初始化语义（Jakarta Servlet PushBuilder Javadoc）：method=GET；复制当前请求头但排除条件头（RFC 7232）、
 * Range、Expect、Referer 以及连接级头；Referer 设为当前请求 URL + 查询串；Cookie 由请求 Cookie 与关联响应
 * {@code addCookie}（maxAge<=0 移除）合成；sessionId 取当前会话（含新建会话）或 requested session id，并按
 * 原请求的会话来源（Cookie / URL 重写）在 push 时携带；Authorization 按规范先从请求头排除，
 * 仅当当前请求已认证（userPrincipal 非空）时以等价凭据补回（未认证请求携带的 Authorization 不复制）。
 * push() 返回前清除 path 与条件头；其余状态保留供复用。</p>
 */
final class PushBuilderImpl implements PushBuilder {

    /** RFC 7232 条件请求头（push() 后清除；初始化时不复制）。 */
    private static final Set<String> CONDITIONAL = Set.of(
            "if-match", "if-none-match", "if-modified-since", "if-unmodified-since", "if-range");

    /** 初始化时不从当前请求复制的头（条件头 / Range / Expect / Referer / 连接级 / 由本类重新生成的头）。 */
    private static final Set<String> INITIAL_EXCLUDE = Set.of(
            "if-match", "if-none-match", "if-modified-since", "if-unmodified-since", "if-range",
            "range", "expect", "referer",
            "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade",
            "http2-settings", "te", "host", "content-length", "cookie", "authorization");

    private static final Set<String> FORBIDDEN_METHODS = Set.of(
            "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE");

    private final RequestImpl request;
    private final RequestData data;
    private final ResponseImpl response;
    private final SessionManager sessionManager;

    private String method = "GET";
    private String path;
    private String queryString;
    private String sessionId;
    /** 会话来源是否与原请求一致为 URL 重写（{@code ;jsessionid=}）；否则使用 Cookie。 */
    private final boolean sessionFromUrl;
    private final Map<String, List<String>> headers = new LinkedHashMap<>();

    PushBuilderImpl(RequestImpl request, RequestData data, ResponseImpl response, SessionManager sessionManager) {
        this.request = request;
        this.data = data;
        this.response = response;
        this.sessionManager = sessionManager;
        this.sessionFromUrl = request.isRequestedSessionIdFromURL();
        initHeaders();
        initCookieHeader();
        initSessionId();
    }

    // ------------------------------------------------------------------
    // 初始化
    // ------------------------------------------------------------------

    private void initHeaders() {
        List<String> requestCookies = null;
        List<String> authorizationValues = null;
        for (Map.Entry<String, List<String>> entry : data.headers().entrySet()) {
            String name = entry.getKey();
            if (name == null) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("cookie")) {
                requestCookies = entry.getValue();
                continue;
            }
            // Authorization：Servlet PushBuilder Javadoc 明确将其从复制集合中排除（未认证请求携带的
            // Authorization 不得进入 PushBuilder）；仅当当前请求已认证时，以等价凭据补回（见 initHeaders 末尾）。
            if (lower.equals("authorization")) {
                authorizationValues = entry.getValue();
                continue;
            }
            if (INITIAL_EXCLUDE.contains(lower)) {
                continue;
            }
            List<String> values = entry.getValue();
            if (values == null || values.isEmpty()) {
                continue;
            }
            headers.put(lower, new ArrayList<>(values));
        }
        // Authorization：仅已认证请求补回等价凭据（未认证而携带的 Authorization 不复制）。
        if (request.getUserPrincipal() != null && authorizationValues != null && !authorizationValues.isEmpty()) {
            headers.put("authorization", new ArrayList<>(authorizationValues));
        }
        // Referer = requestURL + (queryString ? "?" + queryString : "")，替换原请求的 Referer。
        StringBuffer url = request.getRequestURL();
        String q = request.getQueryString();
        if (q != null && !q.isEmpty()) {
            url.append('?').append(q);
        }
        headers.put("referer", new ArrayList<>(List.of(url.toString())));
        // 保存请求 Cookie 供 initCookieHeader 合成（临时挂在字段上）。
        this.requestCookies = requestCookies;
    }

    private List<String> requestCookies;

    /**
     * Cookie 头 = 请求 Cookie，随后叠加响应 {@code Set-Cookie}：maxAge 为正 → 覆盖/新增；maxAge<=0（含未设
     * Max-Age 的会话 Cookie）→ 从 builder 移除（Servlet PushBuilder Javadoc）。会话 Cookie 的 JSESSIONID 由
     * push() 按 sessionId 重新写入（若为 cookie 来源），因此这里移除后仍会正确携带。
     */
    private void initCookieHeader() {
        LinkedHashMap<String, String> jar = new LinkedHashMap<>();
        if (requestCookies != null) {
            for (String value : requestCookies) {
                if (value == null) {
                    continue;
                }
                for (String part : value.split(";")) {
                    int eq = part.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String n = part.substring(0, eq).trim();
                    String v = part.substring(eq + 1).trim();
                    if (!n.isEmpty()) {
                        jar.put(n, v);
                    }
                }
            }
        }
        if (response != null) {
            for (String sc : response.getHeaders("Set-Cookie")) {
                if (sc == null) {
                    continue;
                }
                int semi = sc.indexOf(';');
                String pair = semi >= 0 ? sc.substring(0, semi) : sc;
                String attrs = semi >= 0 ? sc.substring(semi + 1) : "";
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String n = pair.substring(0, eq).trim();
                String v = pair.substring(eq + 1).trim();
                long maxAge = maxAgeOf(attrs);
                if (maxAge > 0) {
                    jar.put(n, v);
                } else {
                    jar.remove(n);
                }
            }
        }
        if (jar.isEmpty()) {
            headers.remove("cookie");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : jar.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        headers.put("cookie", new ArrayList<>(List.of(sb.toString())));
    }

    /** 解析 Set-Cookie 属性中的 Max-Age；缺失（会话 Cookie）→ -1。 */
    private static long maxAgeOf(String attrs) {
        if (attrs == null || attrs.isEmpty()) {
            return -1L;
        }
        for (String a : attrs.split(";")) {
            String t = a.trim();
            int eq = t.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            if (t.substring(0, eq).trim().equalsIgnoreCase("max-age")) {
                try {
                    return Long.parseLong(t.substring(eq + 1).trim());
                } catch (NumberFormatException ignored) {
                    return -1L;
                }
            }
        }
        return -1L;
    }

    private void initSessionId() {
        HttpSession session = request.getSession(false);
        if (session != null) {
            this.sessionId = session.getId();
        } else {
            this.sessionId = request.getRequestedSessionId();
        }
    }

    // ------------------------------------------------------------------
    // PushBuilder API
    // ------------------------------------------------------------------

    @Override
    public PushBuilder method(String method) {
        if (method == null) {
            throw new NullPointerException("method");
        }
        if (method.isEmpty() || FORBIDDEN_METHODS.contains(method.toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Unsupported push method: " + method);
        }
        this.method = method;
        return this;
    }

    @Override
    public PushBuilder queryString(String queryString) {
        this.queryString = queryString;
        return this;
    }

    @Override
    public PushBuilder sessionId(String sessionId) {
        this.sessionId = sessionId;
        return this;
    }

    @Override
    public PushBuilder setHeader(String name, String value) {
        if (name == null) {
            throw new NullPointerException("name");
        }
        headers.put(lower(name), new ArrayList<>(List.of(value == null ? "" : value)));
        return this;
    }

    @Override
    public PushBuilder addHeader(String name, String value) {
        if (name == null) {
            throw new NullPointerException("name");
        }
        headers.computeIfAbsent(lower(name), k -> new ArrayList<>()).add(value == null ? "" : value);
        return this;
    }

    @Override
    public PushBuilder removeHeader(String name) {
        if (name != null) {
            headers.remove(lower(name));
        }
        return this;
    }

    @Override
    public PushBuilder path(String path) {
        this.path = path;
        return this;
    }

    @Override
    public void push() {
        String rawPath = this.path;
        if (rawPath == null) {
            throw new IllegalStateException(
                    "path(String) must be called before push()");
        }
        try {
            String pathPart = rawPath;
            String pathQuery = null;
            int q = rawPath.indexOf('?');
            if (q >= 0) {
                pathPart = rawPath.substring(0, q);
                pathQuery = rawPath.substring(q + 1);
            }
            String contextPath = data.contextPath() == null ? "" : data.contextPath();
            String target;
            if (pathPart.startsWith("/")) {
                target = pathPart;
            } else {
                target = (contextPath.isEmpty() ? "" : contextPath) + "/" + pathPart;
            }
            String mergedQuery = mergeQuery(pathQuery, this.queryString);
            Map<String, List<String>> out = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                out.put(e.getKey(), new ArrayList<>(e.getValue()));
            }
            String sid = this.sessionId;
            if (sid != null && !sid.isEmpty()) {
                if (sessionFromUrl) {
                    target = target + ";jsessionid=" + sid;
                } else {
                    addSessionCookie(out, sid);
                }
            }
            if (mergedQuery != null && !mergedQuery.isEmpty()) {
                target = target + "?" + mergedQuery;
            }
            RequestData.PushHandler handler = data.pushHandler();
            if (handler != null) {
                handler.push(this.method, target, null, out);
            }
        } finally {
            // push() 返回前：path 与条件头清空；其余状态保留（可复用）。
            this.path = null;
            for (String c : CONDITIONAL) {
                headers.remove(c);
            }
        }
    }

    private void addSessionCookie(Map<String, List<String>> out, String sid) {
        String cookieName = request.pushSessionCookieName();
        LinkedHashMap<String, String> jar = new LinkedHashMap<>();
        List<String> existing = out.get("cookie");
        if (existing != null) {
            for (String value : existing) {
                if (value == null) {
                    continue;
                }
                for (String part : value.split(";")) {
                    int eq = part.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String n = part.substring(0, eq).trim();
                    if (!n.isEmpty()) {
                        jar.put(n, part.substring(eq + 1).trim());
                    }
                }
            }
        }
        jar.put(cookieName, sid);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : jar.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        out.put("cookie", new ArrayList<>(List.of(sb.toString())));
    }

    private static String mergeQuery(String pathQuery, String queryString) {
        boolean hasPath = pathQuery != null && !pathQuery.isEmpty();
        boolean hasQuery = queryString != null && !queryString.isEmpty();
        if (!hasPath) {
            return hasQuery ? queryString : null;
        }
        if (!hasQuery) {
            return pathQuery;
        }
        return pathQuery + "&" + queryString;
    }

    private static String lower(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    @Override
    public String getMethod() {
        return method;
    }

    @Override
    public String getQueryString() {
        return queryString;
    }

    @Override
    public String getSessionId() {
        return sessionId;
    }

    @Override
    public Set<String> getHeaderNames() {
        return Collections.unmodifiableSet(new java.util.LinkedHashSet<>(headers.keySet()));
    }

    @Override
    public String getHeader(String name) {
        if (name == null) {
            return null;
        }
        List<String> values = headers.get(lower(name));
        if (values == null || values.isEmpty()) {
            return null;
        }
        if (values.size() == 1) {
            return values.get(0);
        }
        return String.join(", ", values);
    }

    @Override
    public String getPath() {
        return path;
    }
}
