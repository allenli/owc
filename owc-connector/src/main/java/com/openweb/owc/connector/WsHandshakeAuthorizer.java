package com.openweb.owc.connector;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;

import com.openweb.owc.http.HttpRequestMessage;

/**
 * WebSocket 握手鉴权门 SPI（R6B-WS-01 方案 A，2026-12-27）。
 *
 * <p>连接器/协议实现（owc-websocket 的 {@code WsUpgradeProtocol}）在<b>匹配到已注册端点之后、
 * 执行 Configurator 钩子 / 写 101（HTTP/1.1）或 200（RFC 8441 扩展 CONNECT）之前</b>调用本门：
 * 由容器层（owc-container {@code ContainerAdapter#authorizeUpgrade}）按目标 Context 的
 * {@code <security-constraint>} / {@code @ServletSecurity} 产物执行与普通 Servlet 请求同源的
 * 身份建立（BASIC/DIGEST/FORM/CLIENT-CERT）+ URL 约束判定。</p>
 *
 * <p>本 SPI 位于 owc-connector（owc-websocket、owc-container、owc-bootstrap 共同依赖），
 * 使容器层无需依赖 WebSocket 模块；未设置 authorizer 时保持既有行为（默认 allow），
 * 以兼容仅使用独立 {@code WsServerContainer} 的测试/嵌入场景。</p>
 *
 * <p><b>覆盖边界（方案 A）</b>：只覆盖 Servlet 安全约束 / 身份建立；<b>不覆盖</b>应用 Servlet Filter
 * 链、Engine Valve（WAF / AccessLog）、{@code ServletRequestListener}（它们仍在容器派发管线内，
 * 预升级路径不经过）；JASPIC provider 配置下握手 fail-closed 403（未实现 validateRequest 握手适配）；
 * 已认证身份不传入 {@code WsSession.getUserPrincipal}（既有边界）。</p>
 */
@FunctionalInterface
public interface WsHandshakeAuthorizer {

    /**
     * 判定一次 WebSocket 握手是否允许继续（写 101/200 并升级）。
     *
     * @return 非 null 判定；{@code allow()} 放行，{@code reject(...)} 拒绝并回普通 HTTP 响应。
     *         抛出运行时异常按 fail-closed 500 处理（调用方兜底）。
     */
    Decision authorize(Request request);

    /**
     * 握手请求的安全相关视图：原始请求 + 连接信息（H1 来自 ConnectorRequest，H2 来自扩展 CONNECT 流）。
     */
    record Request(HttpRequestMessage message, boolean secure, X509Certificate[] peerCertificates,
                   String cipherSuite, Integer keySize,
                   String remoteAddr, int remotePort, String localAddr, int localPort) {

        public Request {
            peerCertificates = peerCertificates == null ? new X509Certificate[0] : peerCertificates;
        }
    }

    /**
     * 鉴权判定：{@code allowed=true} 放行；否则按 {@code status/message/headers/body} 构造拒绝响应
     * （如 401 + {@code WWW-Authenticate}、403、FORM 302 + {@code Location}/{@code Set-Cookie}、503 + Retry-After）。
     */
    record Decision(boolean allowed, int status, String message,
                    Map<String, List<String>> headers, byte[] body) {

        private static final byte[] EMPTY_BODY = new byte[0];

        public Decision {
            headers = headers == null ? Map.of() : headers;
            body = body == null ? EMPTY_BODY : body;
        }

        /** 放行（无约束端点 / 已认证且角色满足）。 */
        public static Decision allow() {
            return new Decision(true, 0, null, Map.of(), EMPTY_BODY);
        }

        public static Decision reject(int status, String message) {
            return reject(status, message, Map.of(), EMPTY_BODY);
        }

        public static Decision reject(int status, String message, Map<String, List<String>> headers) {
            return reject(status, message, headers, EMPTY_BODY);
        }

        public static Decision reject(int status, String message, Map<String, List<String>> headers,
                                      byte[] body) {
            return new Decision(false, status, message, headers, body);
        }
    }
}
