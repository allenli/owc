package com.openweb.owc.connector;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import com.openweb.owc.http.HttpRequestMessage;
import com.openweb.owc.http.HttpStatus;
import com.openweb.owc.http.RequestBodySource;

/**
 * Phase 3 验证链路的回显适配器（临时 RequestAdapter 实现，Phase 4 由 ContainerAdapter 取代）。
 *
 * <p>响应：{@code OWC Echo: <METHOD> <requestTarget>\n} + 请求体（UTF-8）。
 * 仅用于冒烟测试与链路验证，不是业务功能。</p>
 */
public final class EchoRequestAdapter implements RequestAdapter {

    @Override
    public void service(ConnectorRequest request, ConnectorResponse response) throws Exception {
        HttpRequestMessage message = request.message();
        byte[] body = readAll(request.body());
        String head = "OWC Echo: " + message.method() + " " + message.requestTarget() + "\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        response.message().status(HttpStatus.OK);
        response.message().headers().set("Content-Type", "text/plain; charset=utf-8");
        response.message().headers().set("X-Echo-Method", message.method().name());
        response.output().write(out.toByteArray());
    }

    static byte[] readAll(RequestBodySource body) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer buffer = ByteBuffer.allocate(4096);
        int n;
        while ((n = body.read(buffer)) != -1) {
            buffer.flip();
            out.write(buffer.array(), buffer.position(), n);
            buffer.clear();
        }
        return out.toByteArray();
    }
}
