package com.openweb.owc.connector;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.openweb.owc.core.scheduler.DefaultScheduler;
import com.openweb.owc.core.scheduler.Scheduler;
import com.openweb.owc.http.Headers;
import com.openweb.owc.http.HttpRequestMessage;

/**
 * Phase 6：HTTP 协议升级 SPI（UpgradeProtocol / UpgradeHandler / UpgradeConnection）测试。
 */
class UpgradeProtocolTest {

    private Scheduler scheduler;
    private Http11Connector connector;
    private final AtomicInteger closed = new AtomicInteger();
    private final AtomicInteger opened = new AtomicInteger();

    static final class UpperHandler implements UpgradeHandler {
        private final UpgradeConnection connection;
        private final AtomicInteger closed;
        private final AtomicInteger opened;

        UpperHandler(UpgradeConnection connection, AtomicInteger closed, AtomicInteger opened) {
            this.connection = connection;
            this.closed = closed;
            this.opened = opened;
        }

        @Override
        public void onUpgrade(ByteBuffer initialData) {
            opened.incrementAndGet();
            connection.send(ByteBuffer.wrap("UPGRADED\r\n".getBytes(StandardCharsets.UTF_8)));
            if (initialData.hasRemaining()) {
                onData(initialData);
            }
        }

        @Override
        public void onData(ByteBuffer data) {
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            String upper = new String(bytes, StandardCharsets.UTF_8).toUpperCase(Locale.ROOT);
            connection.send(ByteBuffer.wrap(upper.getBytes(StandardCharsets.UTF_8)));
        }

        @Override
        public void onClose() {
            closed.incrementAndGet();
        }
    }

    final class UpperProtocol implements UpgradeProtocol {
        @Override
        public String name() {
            return "upper";
        }

        @Override
        public boolean accepts(Headers requestHeaders) {
            return "upper".equalsIgnoreCase(requestHeaders.get("Upgrade"));
        }

        @Override
        public UpgradeHandler newHandler(UpgradeConnection connection, ConnectorRequest request) {
            assertThat(request.message().method()).isNotNull();
            return new UpperHandler(connection, closed, opened);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        scheduler = new DefaultScheduler(1);
        connector = new Http11Connector(ConnectorConfig.builder().bindHost("127.0.0.1").port(0).build(), scheduler);
        connector.setAdapter(new EchoRequestAdapter());
        connector.init();
        connector.addUpgradeProtocol(new UpperProtocol());
        connector.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (connector.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
            connector.stop();
        }
        connector.destroy();
        scheduler.shutdown();
    }

    private static String readLine(BufferedInputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) {
                break;
            }
            if (b == '\n') {
                if (prev == '\r') {
                    sb.setLength(sb.length() - 1);
                }
                return sb.toString();
            }
            sb.append((char) b);
            prev = b;
        }
        return sb.toString();
    }

    private static String readExact(BufferedInputStream in, int n) throws Exception {
        byte[] buf = new byte[n];
        int read = 0;
        while (read < n) {
            int x = in.read(buf, read, n - read);
            if (x < 0) {
                break;
            }
            read += x;
        }
        return new String(buf, 0, read, StandardCharsets.UTF_8);
    }

    @Test
    void upgradeProtocolTakesOverConnectionAndReceivesData() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", connector.port())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());

            out.write("GET /up HTTP/1.1\r\nHost: h\r\nUpgrade: upper\r\nConnection: Upgrade\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            assertThat(readLine(in)).isEqualTo("UPGRADED");

            out.write("hello".getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertThat(readExact(in, 5)).isEqualTo("HELLO");

            out.write("bye".getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertThat(readExact(in, 3)).isEqualTo("BYE");
            assertThat(opened.get()).isEqualTo(1);
        }
        // 客户端关闭 → Poller 感知 EOF → handler.onClose
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && closed.get() == 0) {
            Thread.sleep(20);
        }
        assertThat(closed.get()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void dataPipelinedWithUpgradeRequestIsDeliveredAsInitialData() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", connector.port())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());

            // 请求与首个数据块一起到达（initialData 路径）
            out.write(("GET /up HTTP/1.1\r\nHost: h\r\nUpgrade: upper\r\nConnection: Upgrade\r\n\r\n"
                    + "abc").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            assertThat(readLine(in)).isEqualTo("UPGRADED");
            assertThat(readExact(in, 3)).isEqualTo("ABC");
        }
    }

    @Test
    void normalHttpRequestsStillUseAdapterWhenUpgradeNotRequested() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", connector.port())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            out.write("GET /plain HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String statusLine = readLine(in);
            assertThat(statusLine).contains("200");
            assertThat(opened.get()).isZero();
        }
    }
}
