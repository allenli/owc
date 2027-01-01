package com.openweb.owc.waf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.openweb.owc.servlet.ResponseImpl;

/**
 * 容器自有的 WAF 拦截响应（不进入应用 error-page、不泄露规则/版本等内部细节）。
 *
 * <p>默认 403 + 最小 HTML 页（含 Request ID）；{@code waf.block.responseFile} 可自定义页面；
 * 附带 {@code X-OWC-WAF: blocked}、{@code X-OWC-Request-Id}、{@code Cache-Control: no-store}。</p>
 */
public final class WafBlockResponse {

    private WafBlockResponse() {
    }

    public static final String HEADER_WAF = "X-OWC-WAF";
    public static final String HEADER_REQUEST_ID = "X-OWC-Request-Id";

    /** 拦截并写出响应（返回 true 表示已写响应，Valve 不再继续）。 */
    public static void write(ResponseImpl response, WafConfig cfg, String requestId, String scope) {
        write(response, cfg, requestId, scope, cfg.blockStatus(), 0);
    }

    /** 拦截并写出响应（自定义状态码/Retry-After；429 登录限速、422 等用）。 */
    public static void write(ResponseImpl response, WafConfig cfg, String requestId, String scope,
                             int status, int retryAfterSeconds) {
        byte[] body = buildBody(cfg, requestId, scope, status, retryAfterSeconds);
        response.setStatus(status);
        response.setContentType("text/html;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader(HEADER_REQUEST_ID, requestId == null ? "" : requestId);
        if (retryAfterSeconds > 0) {
            response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        }
        if (cfg.addHeader()) {
            response.setHeader(HEADER_WAF, "blocked");
        }
        response.writeBodyDirect(body);
        // 标记 committed（容器按 body 直接提交；响应已非 0 字节 → 不会走 fallback error）
        response.markCommitted();
    }

    private static byte[] buildBody(WafConfig cfg, String requestId, String scope,
                                    int status, int retryAfterSeconds) {
        Path custom = cfg.blockResponseFile();
        if (custom != null && Files.isRegularFile(custom)) {
            try {
                byte[] b = Files.readAllBytes(custom);
                if (b.length > 0 && b.length <= 64 * 1024) {
                    return b;
                }
            } catch (IOException ignored) {
                // fallback
            }
        }
        String rid = requestId == null ? "" : requestId.replace("<", "").replace(">", "").replace("&", "");
        String why;
        if ("fail-closed".equals(scope)) {
            why = "WAF engine error (fail-closed)";
        } else if (status == 429) {
            why = "Too many requests. Please retry after " + Math.max(1, retryAfterSeconds) + " seconds.";
        } else if ("blocked".equals(scope)) {
            why = "Request blocked by OWC WAF";
        } else {
            why = "Request rejected by OWC WAF";
        }
        String html = "<!DOCTYPE html>\n<html lang=\"en\">\n<head><meta charset=\"utf-8\"><title>"
                + status + " Forbidden</title></head>\n<body>\n<h1>" + status + " Forbidden</h1>\n"
                + "<p>" + why + "</p>\n<p>Request ID: " + rid + "</p>\n</body>\n</html>\n";
        return html.getBytes(StandardCharsets.UTF_8);
    }
}
