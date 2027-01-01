package com.openweb.owc.websocket.client;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Extension;
import jakarta.websocket.HandshakeResponse;

import com.openweb.owc.websocket.WsExtension;
import com.openweb.owc.websocket.WsPerMessageDeflate;
import com.openweb.owc.websocket.WsUpgradeProtocol;

/**
 * RFC 6455 client handshake: opens the TCP/TLS connection, sends the HTTP/1.1 Upgrade request
 * (with {@link ClientEndpointConfig.Configurator#beforeRequest} hooks, subprotocol offer and
 * custom headers), validates {@code 101} + {@code Sec-WebSocket-Accept}, invokes
 * {@link ClientEndpointConfig.Configurator#afterResponse} and leaves the socket positioned at the
 * first WebSocket frame.
 */
final class WsClientHandshake {

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int MAX_HEADER_BYTES = 64 * 1024;

    private WsClientHandshake() {
    }

    /** Result of a successful opening handshake. */
    record Result(Socket socket, BufferedInputStream in, BufferedOutputStream out,
                  String subprotocol, boolean secure, Map<String, List<String>> responseHeaders,
                  List<Extension> negotiatedExtensions) {
    }

    static Result connect(URI uri, ClientEndpointConfig config) throws DeploymentException, IOException {
        URI current = uri;
        for (int redirects = 0; redirects <= 5; redirects++) {
            Attempt attempt = connectOnce(current, config, false);
            if (attempt.redirect != null) {
                current = current.resolve(attempt.redirect);
                continue;
            }
            return attempt.result;
        }
        throw new DeploymentException("Too many WebSocket handshake redirects for " + uri);
    }

    private record Attempt(Result result, String redirect) {
    }

    private static Attempt connectOnce(URI uri, ClientEndpointConfig config, boolean dummy)
            throws DeploymentException, IOException {
        if (uri == null) {
            throw new DeploymentException("URI must not be null");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        boolean secure;
        if ("ws".equals(scheme)) {
            secure = false;
        } else if ("wss".equals(scheme)) {
            secure = true;
        } else {
            throw new DeploymentException("Unsupported WebSocket URI scheme: " + uri);
        }
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            throw new DeploymentException("WebSocket URI has no host: " + uri);
        }
        int port = uri.getPort();
        if (port == -1) {
            port = secure ? 443 : 80;
        }
        String rawPath = uri.getRawPath();
        if (rawPath == null || rawPath.isEmpty()) {
            rawPath = "/";
        }
        String rawQuery = uri.getRawQuery();
        String target = rawPath + (rawQuery == null || rawQuery.isEmpty() ? "" : "?" + rawQuery);

        ClientEndpointConfig.Configurator configurator = config.getConfigurator() != null
                ? config.getConfigurator() : new ClientEndpointConfig.Configurator();
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);

        Map<String, List<String>> headers = new LinkedHashMap<>();
        boolean defaultPort = port == (secure ? 443 : 80);
        headers.put("Host", List.of(defaultPort ? host : host + ":" + port));
        headers.put("Upgrade", List.of("websocket"));
        headers.put("Connection", List.of("Upgrade"));
        headers.put("Sec-WebSocket-Key", List.of(key));
        headers.put("Sec-WebSocket-Version", List.of("13"));
        headers.put("Origin", List.of((secure ? "https://" : "http://") + host
                + (defaultPort ? "" : ":" + port)));
        List<String> preferred = config.getPreferredSubprotocols();
        if (preferred != null && !preferred.isEmpty()) {
            headers.put("Sec-WebSocket-Protocol", List.of(String.join(", ", preferred)));
        }
        // WSC-3.1.3-1 / WSC-3.2.2-1: offer the developer-provided extensions in preference
        // order, including their parameters, via Sec-WebSocket-Extensions before beforeRequest.
        List<Extension> requestedExtensions = config.getExtensions();
        List<Extension> offeredExtensions = new ArrayList<>();
        if (requestedExtensions != null && !requestedExtensions.isEmpty()) {
            List<String> offered = new ArrayList<>();
            for (Extension extension : requestedExtensions) {
                if (extension == null || extension.getName() == null || extension.getName().isEmpty()) {
                    continue;
                }
                // 客户端不实现 permessage-deflate（0.8.x 仅服务端支持，见
                // WsClientContainer.getInstalledExtensions）；若把它写进 offer，服务端会启用
                // RSV1 压缩帧，而客户端解码器不允许 RSV1 → 后续消息必然 1002/损坏。宁可不出价。
                if (WsExtension.sameName(extension, WsPerMessageDeflate.NAME)) {
                    continue;
                }
                offeredExtensions.add(extension);
                offered.add(WsExtension.serialize(extension));
            }
            if (!offered.isEmpty()) {
                headers.put("Sec-WebSocket-Extensions", List.of(String.join(", ", offered)));
            }
        }
        try {
            configurator.beforeRequest(headers);
        } catch (RuntimeException e) {
            throw new DeploymentException("ClientEndpointConfig.Configurator.beforeRequest failed: " + e, e);
        }

        Socket socket = openSocket(host, port, secure, config, uri);
        try {
            OutputStream rawOut = socket.getOutputStream();
            StringBuilder request = new StringBuilder(256);
            request.append("GET ").append(target).append(" HTTP/1.1\r\n");
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                for (String value : entry.getValue()) {
                    if (value == null) {
                        continue;
                    }
                    request.append(entry.getKey()).append(": ").append(value).append("\r\n");
                }
            }
            request.append("\r\n");
            rawOut.write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
            rawOut.flush();

            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            Map<String, List<String>> responseHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            String statusLine = readResponseHead(in, responseHeaders);
            int status = parseStatus(statusLine);
            if (status >= 300 && status <= 399) {
                String location = firstHeader(responseHeaders, "Location");
                if (location != null && !location.isEmpty()) {
                    closeQuietly(socket);
                    return new Attempt(null, location);
                }
            }
            if (status != 101) {
                closeQuietly(socket);
                throw new DeploymentException("WebSocket handshake failed: HTTP " + status
                        + " " + statusLine + " for " + uri);
            }
            String accept = firstHeader(responseHeaders, "Sec-WebSocket-Accept");
            // RFC 6455 §4.2.2 Accept 计算与服务端复用同一实现（WsUpgradeProtocol.acceptKey）。
            String expected = WsUpgradeProtocol.acceptKey(key);
            if (accept == null || !expected.equals(accept.trim())) {
                closeQuietly(socket);
                throw new DeploymentException("WebSocket handshake failed: invalid Sec-WebSocket-Accept"
                        + " (expected " + expected + ", got " + accept + ")");
            }
            String upgrade = firstHeader(responseHeaders, "Upgrade");
            if (upgrade == null || !upgrade.toLowerCase(Locale.ROOT).contains("websocket")) {
                closeQuietly(socket);
                throw new DeploymentException("WebSocket handshake failed: missing Upgrade: websocket");
            }
            String selectedSubprotocol = firstHeader(responseHeaders, "Sec-WebSocket-Protocol");
            selectedSubprotocol = selectedSubprotocol == null ? "" : selectedSubprotocol.trim();
            if (selectedSubprotocol.contains(",")) {
                selectedSubprotocol = selectedSubprotocol.substring(0, selectedSubprotocol.indexOf(',')).trim();
            }
            if (!selectedSubprotocol.isEmpty() && (preferred == null || !preferred.contains(selectedSubprotocol))) {
                closeQuietly(socket);
                throw new DeploymentException("Server selected subprotocol not offered by client: "
                        + selectedSubprotocol);
            }
            // Parse the server-selected extensions (Sec-WebSocket-Extensions) so that
            // Session.getNegotiatedExtensions() reflects the handshake result.
            List<Extension> negotiatedExtensions =
                    WsExtension.parseHeader(firstHeader(responseHeaders, "Sec-WebSocket-Extensions"));
            // RFC 6455 §4.1：服务端只能选择客户端请求过的扩展；拒绝未出价（或客户端不支持的）
            // 扩展，避免客户端在未实现该扩展语义的情况下继续通信（例如未请求的 permessage-deflate）。
            for (Extension negotiated : negotiatedExtensions) {
                boolean offered = offeredExtensions.stream()
                        .anyMatch(candidate -> WsExtension.sameName(candidate, negotiated.getName()));
                if (!offered) {
                    closeQuietly(socket);
                    throw new DeploymentException("WebSocket handshake failed: server selected extension "
                            + "not offered by client: " + negotiated.getName());
                }
            }
            HandshakeResponse response = new Response(responseHeaders);
            try {
                configurator.afterResponse(response);
            } catch (RuntimeException e) {
                closeQuietly(socket);
                throw new DeploymentException("ClientEndpointConfig.Configurator.afterResponse failed: " + e, e);
            }
            return new Attempt(new Result(socket, in, new BufferedOutputStream(rawOut), selectedSubprotocol,
                    secure, responseHeaders, List.copyOf(negotiatedExtensions)), null);
        } catch (IOException | DeploymentException | RuntimeException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    private static Socket openSocket(String host, int port, boolean secure, ClientEndpointConfig config,
                                     URI uri) throws IOException, DeploymentException {
        InetSocketAddress address = new InetSocketAddress(host, port);
        if (address.isUnresolved()) {
            throw new IOException("Cannot resolve WebSocket host: " + host);
        }
        Socket socket;
        if (secure) {
            SSLContext context = config.getSSLContext();
            try {
                if (context == null) {
                    context = SSLContext.getDefault();
                }
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("No default SSLContext", e);
            }
            SSLSocketFactory factory = context.getSocketFactory();
            socket = factory.createSocket();
            try {
                socket.connect(address, CONNECT_TIMEOUT_MS);
                SSLSocket ssl = (SSLSocket) socket;
                SSLParameters parameters = ssl.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                // 无参 createSocket() 创建的 SSLSocket 没有 peerHost，JDK 不会自动发送 SNI；
                // 虚拟主机 TLS 端点（多数生产 wss 服务）会因此拿到默认证书/握手失败。显式设置 SNI
                // （IP 字面量不允许作为 SNI host_name）。
                if (!isIpLiteral(host)) {
                    try {
                        parameters.setServerNames(List.of(new SNIHostName(host)));
                    } catch (IllegalArgumentException ignored) {
                        // 非标准主机名（如含下划线）：保持无 SNI 的原行为，不要让握手因规范化失败。
                    }
                }
                ssl.setSSLParameters(parameters);
                ssl.startHandshake();
            } catch (IOException | RuntimeException e) {
                closeQuietly(socket);
                throw e;
            }
        } else {
            socket = new Socket();
            try {
                socket.connect(address, CONNECT_TIMEOUT_MS);
            } catch (IOException | RuntimeException e) {
                closeQuietly(socket);
                throw e;
            }
        }
        socket.setTcpNoDelay(true);
        return socket;
    }

    private static boolean isIpLiteral(String host) {
        String h = host;
        if (h.startsWith("[") && h.endsWith("]")) {
            return true; // IPv6 字面量
        }
        if (h.indexOf(':') >= 0) {
            return true;
        }
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c != '.' && (c < '0' || c > '9')) {
                return false;
            }
        }
        return !h.isEmpty();
    }

    /** Reads the HTTP response status line + headers byte-by-byte (no over-read into the frame stream). */
    private static String readResponseHead(InputStream in, Map<String, List<String>> headers)
            throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream(512);
        int state = 0;
        while (head.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("WebSocket handshake: connection closed before response headers completed");
            }
            head.write(b);
            if (state == 0 && b == '\r') {
                state = 1;
            } else if (state == 1 && b == '\n') {
                state = 2;
            } else if (state == 2 && b == '\r') {
                state = 3;
            } else if (state == 3 && b == '\n') {
                state = 4;
                break;
            } else {
                state = 0;
            }
        }
        if (state != 4) {
            throw new IOException("WebSocket handshake: response headers too large");
        }
        String raw = head.toString(StandardCharsets.ISO_8859_1);
        String[] lines = raw.split("\r\n");
        String statusLine = lines.length == 0 ? "" : lines[0];
        String lastName = null;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            if ((line.startsWith(" ") || line.startsWith("\t")) && lastName != null) {
                List<String> values = headers.get(lastName);
                if (values != null && !values.isEmpty()) {
                    values.set(values.size() - 1, values.get(values.size() - 1) + " " + line.trim());
                }
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            lastName = name;
        }
        return statusLine;
    }

    private static int parseStatus(String statusLine) throws DeploymentException {
        try {
            String[] parts = statusLine.split(" ", 3);
            if (parts.length < 2 || !parts[0].startsWith("HTTP/")) {
                throw new DeploymentException("Invalid HTTP response status line: " + statusLine);
            }
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw new DeploymentException("Invalid HTTP response status line: " + statusLine, e);
        }
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        List<String> values = headers.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // best effort
        }
    }

    /** {@link HandshakeResponse} view passed to {@code Configurator.afterResponse}. */
    static final class Response implements HandshakeResponse {
        private final Map<String, List<String>> headers;

        Response(Map<String, List<String>> headers) {
            this.headers = headers;
        }

        @Override
        public Map<String, List<String>> getHeaders() {
            return headers;
        }
    }
}
