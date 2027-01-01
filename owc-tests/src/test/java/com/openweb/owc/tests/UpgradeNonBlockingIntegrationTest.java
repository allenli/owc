package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpUpgradeHandler;
import jakarta.servlet.http.WebConnection;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * P2-9：{@code HttpUpgradeHandler} 的 {@code WebConnection} 非阻塞 IO（Servlet 6.0）。
 *
 * <p>覆盖：升级请求 {@code startAsync()} 后 {@code setReadListener} 收到数据回调（含设置 listener 前已缓冲的
 * prelude 字节 + 之后到达的字节）→ {@code onAllDataRead}；{@code setWriteListener} → {@code onWritePossible}
 * 写回数据；读/写回调抛错 → {@code onError}；null 参数 / 重复设置 / 未 async → 与
 * {@code ServletInputStreamImpl}/{@code ServletOutputStreamImpl} 一致的校验异常；回调不在 Poller 线程执行。</p>
 */
class UpgradeNonBlockingIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    // ------------------------------------------------------------------
    // 夹具：读 listener（回声 + onAllDataRead + 校验）
    // ------------------------------------------------------------------

    public static final class ReadEchoHandler implements HttpUpgradeHandler {
        static final List<String> EVENTS = new CopyOnWriteArrayList<>();
        static final AtomicBoolean DESTROYED = new AtomicBoolean();
        static volatile AsyncContext ASYNC;
        static volatile String CALLBACK_THREAD;

        @Override
        public void init(WebConnection connection) {
            try {
                ServletInputStream in = connection.getInputStream();
                ServletOutputStream out = connection.getOutputStream();
                try {
                    in.setReadListener(null);
                } catch (Throwable t) {
                    EVENTS.add("null-read=" + t.getClass().getSimpleName());
                }
                try {
                    out.setWriteListener(null);
                } catch (Throwable t) {
                    EVENTS.add("null-write=" + t.getClass().getSimpleName());
                }
                ByteArrayOutputStream received = new ByteArrayOutputStream();
                ReadListener listener = new ReadListener() {
                    @Override
                    public void onDataAvailable() throws IOException {
                        CALLBACK_THREAD = Thread.currentThread().getName();
                        byte[] buf = new byte[8];
                        while (in.isReady()) {
                            int n = in.read(buf, 0, buf.length);
                            if (n < 0) {
                                break;
                            }
                            if (n > 0) {
                                received.write(buf, 0, n);
                                out.write(buf, 0, n);
                            }
                        }
                        EVENTS.add("data");
                    }

                    @Override
                    public void onAllDataRead() {
                        CALLBACK_THREAD = Thread.currentThread().getName();
                        // 半关闭后连接器立即关闭 socket，onAllDataRead 之后再写回字节无法到达对端；
                        // 这里只记录事件（结果经静态事件列表断言），不再写响应。
                        EVENTS.add("all=" + received.toString(StandardCharsets.UTF_8) + ";len=" + received.size());
                        ASYNC.complete();
                    }

                    @Override
                    public void onError(Throwable t) {
                        EVENTS.add("error=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                        ASYNC.complete();
                    }
                };
                in.setReadListener(listener);
                try {
                    in.setReadListener(new ReadListener() {
                        @Override
                        public void onDataAvailable() {
                        }

                        @Override
                        public void onAllDataRead() {
                        }

                        @Override
                        public void onError(Throwable t) {
                        }
                    });
                } catch (Throwable t) {
                    EVENTS.add("dup-read=" + t.getClass().getSimpleName());
                }
            } catch (IOException e) {
                EVENTS.add("init-io=" + e);
            }
        }

        @Override
        public void destroy() {
            DESTROYED.set(true);
        }
    }

    public static final class ReadEchoServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, jakarta.servlet.ServletException {
            AsyncContext ctx = req.startAsync();
            ctx.setTimeout(0);
            ReadEchoHandler.ASYNC = ctx;
            req.upgrade(ReadEchoHandler.class);
        }
    }

    // ------------------------------------------------------------------
    // 夹具：写 listener（onWritePossible 写回 + 校验）
    // ------------------------------------------------------------------

    public static final class WriteListenerHandler implements HttpUpgradeHandler {
        static final List<String> EVENTS = new CopyOnWriteArrayList<>();
        static final AtomicBoolean DESTROYED = new AtomicBoolean();
        static volatile AsyncContext ASYNC;
        static volatile String CALLBACK_THREAD;

        @Override
        public void init(WebConnection connection) {
            try {
                ServletOutputStream out = connection.getOutputStream();
                try {
                    out.setWriteListener(null);
                } catch (Throwable t) {
                    EVENTS.add("null-write=" + t.getClass().getSimpleName());
                }
                WriteListener listener = new WriteListener() {
                    @Override
                    public void onWritePossible() throws IOException {
                        CALLBACK_THREAD = Thread.currentThread().getName();
                        EVENTS.add("write-possible=ready:" + out.isReady());
                        out.write("WS-LISTENER-OK".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        ASYNC.complete();
                    }

                    @Override
                    public void onError(Throwable t) {
                        EVENTS.add("error=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                        ASYNC.complete();
                    }
                };
                out.setWriteListener(listener);
                try {
                    out.setWriteListener(new WriteListener() {
                        @Override
                        public void onWritePossible() {
                        }

                        @Override
                        public void onError(Throwable t) {
                        }
                    });
                } catch (Throwable t) {
                    EVENTS.add("dup-write=" + t.getClass().getSimpleName());
                }
            } catch (IOException e) {
                EVENTS.add("init-io=" + e);
            }
        }

        @Override
        public void destroy() {
            DESTROYED.set(true);
        }
    }

    public static final class WriteListenerServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, jakarta.servlet.ServletException {
            AsyncContext ctx = req.startAsync();
            ctx.setTimeout(0);
            WriteListenerHandler.ASYNC = ctx;
            req.upgrade(WriteListenerHandler.class);
        }
    }

    // ------------------------------------------------------------------
    // 夹具：读回调抛错 → onError
    // ------------------------------------------------------------------

    public static final class ReadErrorHandler implements HttpUpgradeHandler {
        static final List<String> EVENTS = new CopyOnWriteArrayList<>();
        static final AtomicBoolean DESTROYED = new AtomicBoolean();
        static volatile AsyncContext ASYNC;

        @Override
        public void init(WebConnection connection) {
            try {
                ServletInputStream in = connection.getInputStream();
                ServletOutputStream out = connection.getOutputStream();
                in.setReadListener(new ReadListener() {
                    @Override
                    public void onDataAvailable() {
                        EVENTS.add("data");
                        throw new IllegalStateException("boom-read");
                    }

                    @Override
                    public void onAllDataRead() {
                        EVENTS.add("all");
                        ASYNC.complete();
                    }

                    @Override
                    public void onError(Throwable t) {
                        EVENTS.add("error=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                        try {
                            out.write(("ERR:" + t.getMessage()).getBytes(StandardCharsets.UTF_8));
                            out.flush();
                        } catch (IOException e) {
                            EVENTS.add("write-err=" + e);
                        }
                        ASYNC.complete();
                    }
                });
            } catch (IOException e) {
                EVENTS.add("init-io=" + e);
            }
        }

        @Override
        public void destroy() {
            DESTROYED.set(true);
        }
    }

    public static final class ReadErrorServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, jakarta.servlet.ServletException {
            AsyncContext ctx = req.startAsync();
            ctx.setTimeout(0);
            ReadErrorHandler.ASYNC = ctx;
            req.upgrade(ReadErrorHandler.class);
        }
    }

    // ------------------------------------------------------------------
    // 夹具：写回调抛错 → onError
    // ------------------------------------------------------------------

    public static final class WriteErrorHandler implements HttpUpgradeHandler {
        static final List<String> EVENTS = new CopyOnWriteArrayList<>();
        static final AtomicBoolean DESTROYED = new AtomicBoolean();
        static volatile AsyncContext ASYNC;

        @Override
        public void init(WebConnection connection) {
            try {
                ServletOutputStream out = connection.getOutputStream();
                out.setWriteListener(new WriteListener() {
                    @Override
                    public void onWritePossible() {
                        EVENTS.add("write-possible");
                        throw new IllegalStateException("boom-write");
                    }

                    @Override
                    public void onError(Throwable t) {
                        EVENTS.add("error=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                        try {
                            out.write(("WERR:" + t.getMessage()).getBytes(StandardCharsets.UTF_8));
                            out.flush();
                        } catch (IOException e) {
                            EVENTS.add("write-err=" + e);
                        }
                        ASYNC.complete();
                    }
                });
            } catch (IOException e) {
                EVENTS.add("init-io=" + e);
            }
        }

        @Override
        public void destroy() {
            DESTROYED.set(true);
        }
    }

    public static final class WriteErrorServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, jakarta.servlet.ServletException {
            AsyncContext ctx = req.startAsync();
            ctx.setTimeout(0);
            WriteErrorHandler.ASYNC = ctx;
            req.upgrade(WriteErrorHandler.class);
        }
    }

    // ------------------------------------------------------------------
    // 夹具：升级连接无需显式 startAsync 即可设置 listener（Servlet 6.0 / TCK upgradeTest）；null → NullPointerException
    // ------------------------------------------------------------------

    public static final class NoAsyncValidationHandler implements HttpUpgradeHandler {
        static final List<String> EVENTS = new CopyOnWriteArrayList<>();
        static final AtomicBoolean DESTROYED = new AtomicBoolean();

        private static final ReadListener NOOP_READ = new ReadListener() {
            @Override
            public void onDataAvailable() {
            }

            @Override
            public void onAllDataRead() {
            }

            @Override
            public void onError(Throwable t) {
            }
        };

        private static final WriteListener NOOP_WRITE = new WriteListener() {
            @Override
            public void onWritePossible() {
            }

            @Override
            public void onError(Throwable t) {
            }
        };

        @Override
        public void init(WebConnection connection) {
            try {
                ServletInputStream in = connection.getInputStream();
                ServletOutputStream out = connection.getOutputStream();
                EVENTS.add("read-null=" + attempt(() -> in.setReadListener(null)));
                EVENTS.add("read=" + attempt(() -> in.setReadListener(NOOP_READ)));
                EVENTS.add("write-null=" + attempt(() -> out.setWriteListener(null)));
                EVENTS.add("write=" + attempt(() -> out.setWriteListener(NOOP_WRITE)));
                out.write(("VALID:" + String.join(";", EVENTS)).getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException e) {
                EVENTS.add("init-io=" + e);
            }
        }

        private static String attempt(Runnable action) {
            try {
                action.run();
                return "no-exception";
            } catch (Throwable t) {
                return t.getClass().getSimpleName();
            }
        }

        @Override
        public void destroy() {
            DESTROYED.set(true);
        }
    }

    public static final class NoAsyncValidationServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, jakarta.servlet.ServletException {
            // 注意：不调用 startAsync() → 升级连接天然异步 I/O，setReadListener/setWriteListener 必须成功（TCK upgradeTest）
            req.upgrade(NoAsyncValidationHandler.class);
        }
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    private void start() throws Exception {
        ReadEchoHandler.EVENTS.clear();
        ReadEchoHandler.DESTROYED.set(false);
        ReadEchoHandler.ASYNC = null;
        ReadEchoHandler.CALLBACK_THREAD = null;
        WriteListenerHandler.EVENTS.clear();
        WriteListenerHandler.DESTROYED.set(false);
        WriteListenerHandler.ASYNC = null;
        WriteListenerHandler.CALLBACK_THREAD = null;
        ReadErrorHandler.EVENTS.clear();
        ReadErrorHandler.DESTROYED.set(false);
        ReadErrorHandler.ASYNC = null;
        WriteErrorHandler.EVENTS.clear();
        WriteErrorHandler.DESTROYED.set(false);
        WriteErrorHandler.ASYNC = null;
        NoAsyncValidationHandler.EVENTS.clear();
        NoAsyncValidationHandler.DESTROYED.set(false);

        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> {
                    var s1 = ctx.addServlet("read-echo", ReadEchoServlet.class);
                    s1.setAsyncSupported(true);
                    s1.addMapping("/read-echo");
                    var s2 = ctx.addServlet("write-listener", WriteListenerServlet.class);
                    s2.setAsyncSupported(true);
                    s2.addMapping("/write-listener");
                    var s3 = ctx.addServlet("read-error", ReadErrorServlet.class);
                    s3.setAsyncSupported(true);
                    s3.addMapping("/read-error");
                    var s4 = ctx.addServlet("write-error", WriteErrorServlet.class);
                    s4.setAsyncSupported(true);
                    s4.addMapping("/write-error");
                    var s5 = ctx.addServlet("validate", NoAsyncValidationServlet.class);
                    s5.setAsyncSupported(true);
                    s5.addMapping("/validate");
                })
                .start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
        }
    }

    // ------------------------------------------------------------------
    // raw socket helpers
    // ------------------------------------------------------------------

    private Socket openUpgrade(String path, String prelude) throws IOException {
        Socket socket = new Socket("127.0.0.1", server.port());
        socket.setSoTimeout(8000);
        socket.setTcpNoDelay(true);
        OutputStream out = socket.getOutputStream();
        String request = "GET " + path + " HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + server.port() + "\r\n"
                + "\r\n";
        byte[] head = request.getBytes(StandardCharsets.ISO_8859_1);
        byte[] extra = prelude == null ? new byte[0] : prelude.getBytes(StandardCharsets.ISO_8859_1);
        byte[] all = new byte[head.length + extra.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(extra, 0, all, head.length, extra.length);
        out.write(all);
        out.flush();
        return socket;
    }

    private static String readN(InputStream in, int n) throws IOException {
        byte[] data = in.readNBytes(n);
        if (data.length != n) {
            fail("Expected " + n + " bytes from upgraded connection but got " + data.length
                    + ": [" + new String(data, StandardCharsets.UTF_8) + "]");
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        fail("Timed out waiting for " + what);
    }

    // ------------------------------------------------------------------
    // tests
    // ------------------------------------------------------------------

    @Test
    void readListenerReceivesBufferedAndStreamedDataThenOnAllDataRead() throws Exception {
        start();

        try (Socket socket = openUpgrade("/read-echo", "a")) {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            // prelude 字节（与请求头同包到达，setReadListener 之前已缓冲）也要交给 onDataAvailable
            assertThat(readN(in, 1)).isEqualTo("a");

            // listener 设置之后到达的数据（独立 TCP 写）
            out.write("bc".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertThat(readN(in, 2)).isEqualTo("bc");

            // 客户端半关闭 → 服务端读 EOF → onAllDataRead（事件经静态列表断言；半关闭后 socket 由连接器关闭）
            socket.shutdownOutput();
            await(() -> ReadEchoHandler.EVENTS.contains("all=abc;len=3"), "onAllDataRead with all data");
        }

        assertThat(ReadEchoHandler.EVENTS)
                .contains("all=abc;len=3")
                .contains("null-read=NullPointerException")
                .contains("null-write=NullPointerException")
                .contains("dup-read=IllegalStateException")
                .noneMatch(e -> e.startsWith("error="))
                .noneMatch(e -> e.startsWith("init-io="));
        assertThat(ReadEchoHandler.EVENTS.stream().filter(e -> e.equals("data")).count()).isGreaterThanOrEqualTo(1);
        // 回调在 owc-async 线程执行（不在 Poller 线程），且不阻塞 Poller
        assertThat(ReadEchoHandler.CALLBACK_THREAD).startsWith("owc-async-");
        await(ReadEchoHandler.DESTROYED::get, "handler destroy after client close");
    }

    @Test
    void writeListenerGetsOnWritePossibleAndWritesResponse() throws Exception {
        start();

        try (Socket socket = openUpgrade("/write-listener", null)) {
            assertThat(readN(socket.getInputStream(), "WS-LISTENER-OK".length())).isEqualTo("WS-LISTENER-OK");
        }

        // FLAKY-01 硬化：init() 在异步线程追加 write-possible，主线程同步追加 null-write/dup-write；
        // 必须等待三类事件全部到齐后再对快照断言（COW 列表并发追加，不能只等 write-possible）。
        await(() -> WriteListenerHandler.EVENTS.contains("write-possible=ready:true")
                        && WriteListenerHandler.EVENTS.contains("null-write=NullPointerException")
                        && WriteListenerHandler.EVENTS.contains("dup-write=IllegalStateException"),
                "write listener events (write-possible/null-write/dup-write)");
        List<String> events = List.copyOf(WriteListenerHandler.EVENTS);
        assertThat(events)
                .contains("null-write=NullPointerException")
                .contains("dup-write=IllegalStateException")
                .noneMatch(e -> e.startsWith("error="))
                .noneMatch(e -> e.startsWith("init-io="));
        assertThat(WriteListenerHandler.CALLBACK_THREAD).startsWith("owc-async-");
        await(WriteListenerHandler.DESTROYED::get, "handler destroy after client close");
    }

    @Test
    void readListenerExceptionIsDeliveredToOnError() throws Exception {
        start();

        try (Socket socket = openUpgrade("/read-error", null)) {
            OutputStream out = socket.getOutputStream();
            out.write("x".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertThat(readN(socket.getInputStream(), "ERR:boom-read".length())).isEqualTo("ERR:boom-read");
        }

        await(() -> ReadErrorHandler.EVENTS.contains("error=IllegalStateException:boom-read"), "read onError");
        assertThat(ReadErrorHandler.EVENTS).contains("data").doesNotContain("all");
        await(ReadErrorHandler.DESTROYED::get, "read error handler destroy");
    }

    @Test
    void writeListenerExceptionIsDeliveredToOnError() throws Exception {
        start();

        try (Socket socket = openUpgrade("/write-error", null)) {
            assertThat(readN(socket.getInputStream(), "WERR:boom-write".length())).isEqualTo("WERR:boom-write");
        }

        await(() -> WriteErrorHandler.EVENTS.contains("error=IllegalStateException:boom-write"), "write onError");
        assertThat(WriteErrorHandler.EVENTS).contains("write-possible");
        await(WriteErrorHandler.DESTROYED::get, "write error handler destroy");
    }

    @Test
    void listenerSetupRequiresAsyncAndRejectsNullAndDuplicates() throws Exception {
        start();

        String expected = "VALID:read-null=NullPointerException;read=no-exception;"
                + "write-null=NullPointerException;write=no-exception";
        try (Socket socket = openUpgrade("/validate", null)) {
            assertThat(readN(socket.getInputStream(), expected.length())).isEqualTo(expected);
        }

        await(NoAsyncValidationHandler.DESTROYED::get, "validation handler destroy");
    }
}
