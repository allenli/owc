package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ApplicationContextImpl;

/**
 * forward/include 必须保留调用方传入的 request/response 包装器（Servlet 规范 / Tomcat 语义）。
 *
 * <p>回归背景（LegacyApp 实测）：应用 {@code GZipFilter} 对 {@code Accept-Encoding: gzip}
 * 用 {@code HttpServletResponseWrapper} 缓存输出，Struts 再 forward 到 JSP。原实现
 * {@code RequestDispatcherImpl.forward/include} 先把 response 解包到底层 {@code ResponseImpl}，
 * 应用包装器被剥离 → JSP 直接写底层 response（writerObtained=true）→ GZipFilter 事后
 * {@code response.getOutputStream()} 抛 {@code IllegalStateException: getWriter() has already
 * been called for this response} → 500 错误页。请求包装器同理（{@code XssFilter} 等）。</p>
 */
class RequestDispatcherWrapperIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    private void start() throws Exception {
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(tempDir).port(0);
        builder.webapp((ApplicationContextImpl ctx) -> {
            var capture = ctx.addFilter("capture", CapturingFilter.class);
            capture.addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), false, "/*");
            var reqWrap = ctx.addFilter("reqWrap", RequestWrappingFilter.class);
            reqWrap.addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), false, "/*");

            ctx.addServlet("forward", ForwardServlet.class).addMapping("/from");
            ctx.addServlet("dest", DestServlet.class).addMapping("/dest");
            ctx.addServlet("include", IncludeServlet.class).addMapping("/inc");
            ctx.addServlet("frag", FragmentServlet.class).addMapping("/frag");
            ctx.addServlet("reqForward", ReqForwardServlet.class).addMapping("/fwdreq");
            ctx.addServlet("reqInclude", ReqIncludeServlet.class).addMapping("/increq");
            ctx.addServlet("echo", EchoServlet.class).addMapping("/echo");
        });
        server = builder.start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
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

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ==================================================================

    @Test
    void forwardKeepsFilterResponseWrapper() throws Exception {
        start();
        // 无包装：普通 forward 直通
        HttpResponse<String> plain = get("/from");
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.body()).isEqualTo("dest-body");

        // 有 Filter 响应包装器（gzip 式：缓存后由 Filter 写底层输出）：目标 Servlet 的输出应进入包装器缓冲，
        // 而不是直接写底层 response。原实现会因解包 response 导致 500（getWriter 已调用 → getOutputStream 抛错）。
        HttpResponse<String> wrapped = get("/from", "X-Capture", "1");
        assertThat(wrapped.statusCode()).isEqualTo(200);
        assertThat(wrapped.headers().firstValue("X-Captured-Length")).contains("9");
        assertThat(wrapped.body()).isEqualTo("dest-body");
    }

    @Test
    void includeKeepsFilterResponseWrapper() throws Exception {
        start();
        HttpResponse<String> plain = get("/inc");
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.body()).isEqualTo("before|frag|after");

        HttpResponse<String> wrapped = get("/inc", "X-Capture", "1");
        assertThat(wrapped.statusCode()).isEqualTo(200);
        assertThat(wrapped.headers().firstValue("X-Captured-Length")).contains("17");
        assertThat(wrapped.body()).isEqualTo("before|frag|after");
    }

    @Test
    void forwardAndIncludeKeepFilterRequestWrapper() throws Exception {
        start();
        // request 包装器（如 XssFilter 的 HttpServletRequestWrapper）也必须贯穿 forward / include
        HttpResponse<String> fwd = get("/fwdreq", "X-Wrap-Req", "1");
        assertThat(fwd.statusCode()).isEqualTo(200);
        assertThat(fwd.body()).isEqualTo("wrapped=wrapped-yes;dispatcher=FORWARD");

        HttpResponse<String> inc = get("/increq", "X-Wrap-Req", "1");
        assertThat(inc.statusCode()).isEqualTo(200);
        assertThat(inc.body()).isEqualTo("wrapped=wrapped-yes;dispatcher=INCLUDE");

        // 无包装时保持原样
        assertThat(get("/fwdreq").body()).isEqualTo("wrapped=null;dispatcher=FORWARD");
        assertThat(get("/increq").body()).isEqualTo("wrapped=null;dispatcher=INCLUDE");
    }

    // ==================================================================
    // 测试用 Filter / Servlet / Wrapper
    // ==================================================================

    /** 类似 GZipFilter：用响应包装器缓存输出，链结束后再对底层 response 调用 getOutputStream() 写回。 */
    public static class CapturingFilter implements Filter {
        @Override
        public void init(FilterConfig filterConfig) {
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            HttpServletRequest req = (HttpServletRequest) request;
            if (!"1".equals(req.getHeader("X-Capture"))) {
                chain.doFilter(request, response);
                return;
            }
            HttpServletResponse resp = (HttpServletResponse) response;
            BufferingResponseWrapper wrapper = new BufferingResponseWrapper(resp);
            chain.doFilter(request, wrapper);
            byte[] captured = wrapper.captured();
            resp.setHeader("X-Captured-Length", String.valueOf(captured.length));
            resp.setContentType("text/plain;charset=UTF-8");
            resp.setContentLength(captured.length);
            resp.getOutputStream().write(captured);
        }
    }

    /** 类似 GZipFilter 的 Wrapper（HttpServletResponseWrapper）：getWriter/getOutputStream 二选一，写自己的缓冲。 */
    public static class BufferingResponseWrapper extends HttpServletResponseWrapper {
        private static final int NONE = 0;
        private static final int WRITER = 1;
        private static final int STREAM = 2;

        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private int type = NONE;
        private PrintWriter writer;
        private ServletOutputStream stream;

        public BufferingResponseWrapper(HttpServletResponse response) {
            super(response);
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            if (type == STREAM) {
                throw new IllegalStateException("getOutputStream() has already been called for this response");
            }
            if (type == WRITER) {
                return writer;
            }
            type = WRITER;
            writer = new PrintWriter(new OutputStreamWriter(buffer, getCharacterEncoding()), true);
            return writer;
        }

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            if (type == WRITER) {
                throw new IllegalStateException("getWriter() has already been called for this response");
            }
            if (type == STREAM) {
                return stream;
            }
            type = STREAM;
            stream = new ServletOutputStream() {
                @Override
                public void write(int b) {
                    buffer.write(b);
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setWriteListener(WriteListener writeListener) {
                }
            };
            return stream;
        }

        @Override
        public void flushBuffer() throws IOException {
            if (writer != null) {
                writer.flush();
            }
            if (stream != null) {
                stream.flush();
            }
        }

        byte[] captured() throws IOException {
            flushBuffer();
            return buffer.toByteArray();
        }
    }

    /** 包装 request：为下游提供额外的 X-Wrapped 头（验证 request 包装器贯穿 forward/include）。 */
    public static class RequestWrappingFilter implements Filter {
        @Override
        public void init(FilterConfig filterConfig) {
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            HttpServletRequest req = (HttpServletRequest) request;
            if (!"1".equals(req.getHeader("X-Wrap-Req"))) {
                chain.doFilter(request, response);
                return;
            }
            chain.doFilter(new HttpServletRequestWrapper(req) {
                @Override
                public String getHeader(String name) {
                    if ("X-Wrapped".equalsIgnoreCase(name)) {
                        return "wrapped-yes";
                    }
                    return super.getHeader(name);
                }
            }, response);
        }
    }

    public static class ForwardServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            req.getRequestDispatcher("/dest").forward(req, resp);
        }
    }

    public static class DestServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("dest-body");
        }
    }

    public static class IncludeServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("before|");
            req.getRequestDispatcher("/frag").include(req, resp);
            w.print("|after");
        }
    }

    public static class FragmentServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().print("frag");
        }
    }

    public static class ReqForwardServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            req.getRequestDispatcher("/echo").forward(req, resp);
        }
    }

    public static class ReqIncludeServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            req.getRequestDispatcher("/echo").include(req, resp);
        }
    }

    public static class EchoServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("wrapped=" + req.getHeader("X-Wrapped") + ";dispatcher=" + req.getDispatcherType());
        }
    }
}
