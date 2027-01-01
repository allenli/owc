package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * R9-SERVLET-01 回归（Major）：Servlet 6.0 允许重复调用 {@code getReader()}，必须返回同一个 Reader
 * （不抛 ISE、不重置读取位置、内容可继续读）。同时保持 reader/inputStream 的互斥顺序语义：
 * getInputStream() → getReader() ISE；getReader() → getInputStream() ISE；setCharacterEncoding 在
 * getReader() 前生效、之后无效（Servlet 规范/Tomcat：no-op，不抛异常）。
 */
class R9FixServletReaderTest {

    @TempDir
    java.nio.file.Path tempDir;

    private OwcServer server;
    private HttpClient http;

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
            server = null;
        }
    }

    /** 测试用：POST 与 GET 走同一处理（请求体读取用例统一用 POST）。 */
    public abstract static class PostOrGetServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            doGet(req, resp);
        }
    }

    /** 二次 getReader() 返回同一 reader，读取完整 UTF-8 内容。 */
    public static class DoubleReaderServlet extends PostOrGetServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            req.setCharacterEncoding("UTF-8");
            BufferedReader r1 = req.getReader();
            BufferedReader r2 = req.getReader();
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = r1.read()) != -1) {
                sb.append((char) c);
            }
            BufferedReader r3 = req.getReader();
            resp.getWriter().print("same12=" + (r1 == r2) + ";same13=" + (r1 == r3) + ";body=" + sb);
        }
    }

    /** 二次 getReader() 后从同一 reader 的当前位置继续读（不重置）。 */
    public static class PartialReaderServlet extends PostOrGetServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            req.setCharacterEncoding("UTF-8");
            BufferedReader r1 = req.getReader();
            StringBuilder first = new StringBuilder();
            for (int i = 0; i < 5; i++) {
                int c = r1.read();
                if (c < 0) {
                    break;
                }
                first.append((char) c);
            }
            BufferedReader r2 = req.getReader();
            StringBuilder rest = new StringBuilder();
            int c;
            while ((c = r2.read()) != -1) {
                rest.append((char) c);
            }
            resp.getWriter().print("same=" + (r1 == r2) + ";first=" + first + ";rest=" + rest);
        }
    }

    public static class StreamThenReaderServlet extends PostOrGetServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            InputStream in = req.getInputStream();
            String result;
            try {
                req.getReader();
                result = "NO-ISE";
            } catch (IllegalStateException e) {
                result = "ISE";
            }
            // 二次 getInputStream() 仍返回同一流（不触发 getReader 的 ISE 状态）
            result += ";sameStream=" + (in == req.getInputStream());
            resp.getWriter().print("streamThenReader=" + result);
        }
    }

    public static class ReaderThenStreamServlet extends PostOrGetServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            BufferedReader r = req.getReader();
            String result;
            try {
                req.getInputStream();
                result = "NO-ISE";
            } catch (IllegalStateException e) {
                result = "ISE";
            }
            resp.getWriter().print("readerThenStream=" + result + ";sameReader=" + (r == req.getReader()));
        }
    }

    /** setCharacterEncoding 在 getReader() 前生效（UTF-8 中文 → 2 个 char）。 */
    public static class CharsetBeforeReaderServlet extends PostOrGetServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            req.setCharacterEncoding("UTF-8");
            BufferedReader r = req.getReader();
            int count = 0;
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = r.read()) != -1) {
                count++;
                sb.append(String.format("%04x", c));
            }
            resp.getWriter().print("count=" + count + ";hex=" + sb + ";enc=" + req.getCharacterEncoding());
        }
    }

    /**
     * setCharacterEncoding 在 getReader() 之后调用：Servlet 规范/Tomcat 语义为 no-op（不抛异常、不改编码），
     * 已创建的 Reader 仍按默认 ISO-8859-1 解码（UTF-8 中文 6 字节 → 6 个 Latin-1 char）。
     */
    public static class CharsetAfterReaderServlet extends PostOrGetServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            BufferedReader r = req.getReader(); // 默认 ISO-8859-1
            String setResult;
            try {
                req.setCharacterEncoding("UTF-8");
                setResult = "OK";
            } catch (RuntimeException e) {
                setResult = e.getClass().getSimpleName();
            }
            int count = 0;
            int c;
            while ((c = r.read()) != -1) {
                count++;
            }
            resp.getWriter().print("setResult=" + setResult + ";count=" + count
                    + ";sameReader=" + (r == req.getReader()));
        }
    }

    private void start() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("base")).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("double", DoubleReaderServlet.class).addMapping("/double");
                    ctx.addServlet("partial", PartialReaderServlet.class).addMapping("/partial");
                    ctx.addServlet("str", StreamThenReaderServlet.class).addMapping("/stream-then-reader");
                    ctx.addServlet("rdr", ReaderThenStreamServlet.class).addMapping("/reader-then-stream");
                    ctx.addServlet("cb", CharsetBeforeReaderServlet.class).addMapping("/charset-before");
                    ctx.addServlet("ca", CharsetAfterReaderServlet.class).addMapping("/charset-after");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void repeatedGetReaderReturnsSameReaderAndReadsFullBody() throws Exception {
        start();
        HttpResponse<String> d = post("/double", "中文-hello");
        assertThat(d.statusCode()).as("double getReader() must not throw ISE → 200 (body=" + d.body() + ")")
                .isEqualTo(200);
        assertThat(d.body()).isEqualTo("same12=true;same13=true;body=中文-hello");

        HttpResponse<String> p = post("/partial", "HELLO-WORLD");
        assertThat(p.statusCode()).isEqualTo(200);
        assertThat(p.body()).as("second getReader() continues at same position (no reset/ISE)")
                .isEqualTo("same=true;first=HELLO;rest=-WORLD");
    }

    @Test
    void readerAndInputStreamMutualExclusionStillEnforced() throws Exception {
        start();
        HttpResponse<String> s = post("/stream-then-reader", "abc");
        assertThat(s.statusCode()).isEqualTo(200);
        assertThat(s.body()).as("getInputStream() then getReader() → ISE").isEqualTo("streamThenReader=ISE;sameStream=true");

        HttpResponse<String> r = post("/reader-then-stream", "abc");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).as("getReader() then getInputStream() → ISE; repeated getReader() still same")
                .isEqualTo("readerThenStream=ISE;sameReader=true");
    }

    @Test
    void characterEncodingBeforeReaderAppliesAndAfterReaderIsNoOp() throws Exception {
        start();
        // "中文" 的 UTF-8 字节：e4 b8 ad e6 96 87
        HttpResponse<String> before = post("/charset-before", "中文");
        assertThat(before.statusCode()).isEqualTo(200);
        assertThat(before.body()).as("setCharacterEncoding before getReader → UTF-8 decoding (2 chars)")
                .isEqualTo("count=2;hex=4e2d6587;enc=UTF-8");

        HttpResponse<String> after = post("/charset-after", "中文");
        assertThat(after.statusCode()).as("setCharacterEncoding after getReader must not fail the request")
                .isEqualTo(200);
        assertThat(after.body()).as("setCharacterEncoding after getReader is a no-op (ISO-8859-1 default → 6 chars)")
                .isEqualTo("setResult=OK;count=6;sameReader=true");
    }
}
