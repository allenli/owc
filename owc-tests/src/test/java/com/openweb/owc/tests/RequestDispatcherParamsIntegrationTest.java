package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;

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
import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.jsp.JspServlet;

/**
 * 回归：{@code <jsp:include>}/{@code <jsp:forward>} 的 {@code <jsp:param>} /
 * {@code RequestDispatcher.include/forward} 目标 query 参数作用域。
 *
 * <p>缺陷（jsp-taglib-design.md §19.4）：{@code StandardContext.dispatch} 先覆盖
 * {@code queryString} 再 {@code addQueryParameters}，而 {@code RequestImpl} 在参数未解析时
 * 按被覆盖的 queryString 重建参数 map，且 include 返回后不恢复参数 →
 * include 的参数泄漏到调用页面；若调用页此前未读参数，原请求参数还会丢失。</p>
 *
 * <p>修复后的语义：</p>
 * <ul>
 *   <li>include/forward 目标看到「原始请求参数 + 本次派发附加参数（目标 query）」，原参数
 *       无论派发前是否已解析都保留；</li>
 *   <li>include 返回后调用页面只见原始请求参数（不泄漏）、{@code getQueryString()} 恢复原值；</li>
 *   <li>嵌套 include 每层只看到自己的附加参数 + 外层附加参数 + 原始参数；</li>
 *   <li>forward 目标看到合并参数（forward 不返回）；</li>
 *   <li>{@code getQueryString()} 在 forward 内为目标 query（有目标 query 时），目标无 query 时保持原 query；
 *       include 内按 Servlet 6.0 §8.3 保持<b>调用方原 query</b>（目标 query 经 jakarta.servlet.include.query_string 暴露）。</li>
 * </ul>
 */
class RequestDispatcherParamsIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path webappRoot;
    private Path workDir;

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
    // Servlet RequestDispatcher.include / forward（带 query）
    // ------------------------------------------------------------------

    @Test
    void servletDispatcherIncludeAndForwardKeepParamsScoped() throws Exception {
        ForwardServlet.lastAfter = null;
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .webapp(ctx -> {
                    ctx.addServlet("frag", new FragServlet()).addMapping("/frag");
                    ctx.addServlet("incReadFirst", new IncludeServlet(true, "/frag?x=1")).addMapping("/inc-read-first");
                    ctx.addServlet("incLazy", new IncludeServlet(false, "/frag?x=1")).addMapping("/inc-lazy");
                    ctx.addServlet("incCollide", new IncludeServlet(false, "/frag?x=1&a=9")).addMapping("/inc-collide");
                    ctx.addServlet("fwd", new ForwardServlet()).addMapping("/fwd");
                    ctx.addServlet("after", new AfterServlet()).addMapping("/after");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        final String frag = "F:a=1;b=2;x=1;p=null;aAll=[1, 3];q=a=1&b=2&a=3;mapHasX=true;"
                + "names=[a, b, x];dispatcher=INCLUDE";
        final String after = "AFTER:a=1;b=2;x=null;p=null;aAll=[1, 3];q=a=1&b=2&a=3;"
                + "mapHasX=false;names=[a, b];dispatcher=REQUEST";

        // 1) 先读参数再 include：原参数保留、include 参数不泄漏、getQueryString 恢复
        HttpResponse<String> readFirst = get("/inc-read-first?a=1&b=2&a=3");
        assertThat(readFirst.statusCode()).isEqualTo(200);
        assertThat(readFirst.body())
                .isEqualTo("BEFORE:a=1;b=2;x=null;p=null|" + frag + "|" + after);

        // 2) 先 include 再读参数（参数尚未解析）：原参数不能丢，include 参数不能泄漏
        HttpResponse<String> lazy = get("/inc-lazy?a=1&b=2&a=3");
        assertThat(lazy.statusCode()).isEqualTo(200);
        assertThat(lazy.body()).isEqualTo("BEFORE:unread|" + frag + "|" + after);
        // 返回后的 AFTER 段必须没有 x（frag 内的 mapHasX=true 是 include 目标视图，属预期）
        assertThat(lazy.body()).endsWith("|" + after);

        // 2b) 同名参数：派发目标 query 指定的参数优先于原参数（Servlet 规范），返回后恢复原值
        HttpResponse<String> collide = get("/inc-collide?a=1&b=2&a=3");
        assertThat(collide.statusCode()).isEqualTo(200);
        assertThat(collide.body()).isEqualTo("BEFORE:unread|"
                + "F:a=9;b=2;x=1;p=null;aAll=[9, 1, 3];q=a=1&b=2&a=3;mapHasX=true;"
                + "names=[a, b, x];dispatcher=INCLUDE|"
                + "AFTER:a=1;b=2;x=null;p=null;aAll=[1, 3];q=a=1&b=2&a=3;"
                + "mapHasX=false;names=[a, b];dispatcher=REQUEST");

        // 3) POST 表单参数（body）作为原参数同样保留，且不被 include 参数覆盖/污染
        HttpRequest post = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/inc-lazy?a=1"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("p=4&a=5"))
                .build();
        HttpResponse<String> postRes = http.send(post, HttpResponse.BodyHandlers.ofString());
        assertThat(postRes.statusCode()).isEqualTo(200);
        assertThat(postRes.body()).isEqualTo("BEFORE:unread|"
                + "F:a=1;b=null;x=1;p=4;aAll=[1, 5];q=a=1;mapHasX=true;"
                + "names=[a, p, x];dispatcher=INCLUDE|"
                + "AFTER:a=1;b=null;x=null;p=4;aAll=[1, 5];q=a=1;"
                + "mapHasX=false;names=[a, p];dispatcher=REQUEST");

        // 4) forward 目标看到原始参数 + 目标 query；forward 返回后状态恢复
        HttpResponse<String> fwd = get("/fwd?a=1&b=2&a=3");
        assertThat(fwd.statusCode()).isEqualTo(200);
        assertThat(fwd.body()).isEqualTo("F:a=1;b=2;x=1;p=null;aAll=[1, 3];q=x=1;mapHasX=true;"
                + "names=[a, b, x];dispatcher=FORWARD");

        HttpResponse<String> afterFwd = get("/after");
        assertThat(afterFwd.statusCode()).isEqualTo(200);
        assertThat(afterFwd.body())
                .isEqualTo("a=1;b=2;x=null;q=a=1&b=2&a=3;mapHasX=false;dispatcher=REQUEST");
    }

    // ------------------------------------------------------------------
    // JSP <jsp:include> / <jsp:forward>（<jsp:param>）
    // ------------------------------------------------------------------

    @Test
    void jspIncludeMergesParamsAndDoesNotLeak() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("frag.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "F:a=<%= request.getParameter(\"a\") == null ? \"null\" : request.getParameter(\"a\") %>;"
                + "b=<%= request.getParameter(\"b\") == null ? \"null\" : request.getParameter(\"b\") %>;"
                + "x=<%= request.getParameter(\"x\") == null ? \"null\" : request.getParameter(\"x\") %>;"
                + "aAll=<%= java.util.Arrays.toString(request.getParameterValues(\"a\")) %>;"
                + "q=<%= request.getQueryString() %>;"
                + "names=<%= new java.util.TreeSet<>(java.util.Collections.list(request.getParameterNames())) %>;"
                + "dispatcher=<%= request.getDispatcherType() %>");
        files.put("inc-lazy.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "A[<jsp:include page=\"frag.jsp\"><jsp:param name=\"x\" value=\"1\"/></jsp:include>]"
                + "B:a=<%= request.getParameter(\"a\") == null ? \"null\" : request.getParameter(\"a\") %>;"
                + "b=<%= request.getParameter(\"b\") == null ? \"null\" : request.getParameter(\"b\") %>;"
                + "x=<%= request.getParameter(\"x\") == null ? \"null\" : request.getParameter(\"x\") %>;"
                + "q=<%= request.getQueryString() %>;"
                + "all=<%= java.util.Arrays.toString(request.getParameterValues(\"a\")) %>;"
                + "names=<%= new java.util.TreeSet<>(java.util.Collections.list(request.getParameterNames())) %>");
        // EL 读取（先读参数再 include）：include 内 EL 看到合并参数，返回后 EL 不见 x
        files.put("inc-el.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "B:${param.a}/${param.b}|<jsp:include page=\"frag.jsp\"><jsp:param name=\"x\" value=\"1\"/></jsp:include>|"
                + "A:${param.a}/${param.b}/[${param.x}];q=${param.a == '1' ? 'ok' : 'bad'}");
        // 无 <jsp:param> 的 include：目标 query 为空 → getQueryString 保持原 query
        files.put("plaininc.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "P[<jsp:include page=\"frag.jsp\"/>]"
                + "Q:a=<%= request.getParameter(\"a\") == null ? \"null\" : request.getParameter(\"a\") %>;"
                + "x=<%= request.getParameter(\"x\") == null ? \"null\" : request.getParameter(\"x\") %>;"
                + "q=<%= request.getQueryString() %>");
        // 同名参数：<jsp:param name="a" value="9"/> 优先于原请求的 a=1（Servlet/JSP 规范）；返回后恢复 a=1
        files.put("inc-collide.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "C[<jsp:include page=\"frag.jsp\"><jsp:param name=\"x\" value=\"1\"/>"
                + "<jsp:param name=\"a\" value=\"9\"/></jsp:include>]"
                + "C2:a=<%= request.getParameter(\"a\") == null ? \"null\" : request.getParameter(\"a\") %>;"
                + "aAll=<%= java.util.Arrays.toString(request.getParameterValues(\"a\")) %>;"
                + "x=<%= request.getParameter(\"x\") == null ? \"null\" : request.getParameter(\"x\") %>;"
                + "q=<%= request.getQueryString() %>");
        startJsp(files);

        final String frag = "F:a=1;b=2;x=1;aAll=[1, 3];q=a=1&b=2&a=3;names=[a, b, x];dispatcher=INCLUDE";

        // 先 include 后读（原缺陷复现路径：参数未解析时原参数丢失、x 泄漏）
        HttpResponse<String> lazy = get("/inc-lazy.jsp?a=1&b=2&a=3");
        assertThat(lazy.statusCode()).isEqualTo(200);
        assertThat(lazy.body()).isEqualTo("A[" + frag + "]"
                + "B:a=1;b=2;x=null;q=a=1&b=2&a=3;all=[1, 3];names=[a, b]");

        // 先读参数再 include（EL 路径）
        HttpResponse<String> el = get("/inc-el.jsp?a=1&b=2&a=3");
        assertThat(el.statusCode()).isEqualTo(200);
        assertThat(el.body()).isEqualTo("B:1/2|" + frag + "|A:1/2/[];q=ok");

        // 无附加参数 include：目标看到原参数 + 原 query；返回后原样
        HttpResponse<String> plain = get("/plaininc.jsp?a=1&b=2");
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.body()).isEqualTo("P[F:a=1;b=2;x=null;aAll=[1];q=a=1&b=2;"
                + "names=[a, b];dispatcher=INCLUDE]Q:a=1;x=null;q=a=1&b=2");

        // 同名参数：include 内可见合并值（a=9 优先，aAll=[9, 1, 3]）；返回后 a=1、x 不可见
        HttpResponse<String> collide = get("/inc-collide.jsp?a=1&b=2&a=3");
        assertThat(collide.statusCode()).isEqualTo(200);
        assertThat(collide.body()).isEqualTo("C[F:a=9;b=2;x=1;aAll=[9, 1, 3];q=a=1&b=2&a=3;"
                + "names=[a, b, x];dispatcher=INCLUDE]"
                + "C2:a=1;aAll=[1, 3];x=null;q=a=1&b=2&a=3");
    }

    @Test
    void jspNestedIncludesAreScopedAndForwardMergesParams() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("frag.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "F:a=<%= request.getParameter(\"a\") == null ? \"null\" : request.getParameter(\"a\") %>;"
                + "b=<%= request.getParameter(\"b\") == null ? \"null\" : request.getParameter(\"b\") %>;"
                + "x=<%= request.getParameter(\"x\") == null ? \"null\" : request.getParameter(\"x\") %>;"
                + "aAll=<%= java.util.Arrays.toString(request.getParameterValues(\"a\")) %>;"
                + "q=<%= request.getQueryString() %>;"
                + "names=<%= new java.util.TreeSet<>(java.util.Collections.list(request.getParameterNames())) %>;"
                + "dispatcher=<%= request.getDispatcherType() %>");
        files.put("leaf.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "L:a=<%= request.getParameter(\"a\") == null ? \"null\" : request.getParameter(\"a\") %>;"
                + "b=<%= request.getParameter(\"b\") == null ? \"null\" : request.getParameter(\"b\") %>;"
                + "y=<%= request.getParameter(\"y\") == null ? \"null\" : request.getParameter(\"y\") %>;"
                + "z=<%= request.getParameter(\"z\") == null ? \"null\" : request.getParameter(\"z\") %>;"
                + "q=<%= request.getQueryString() %>");
        files.put("mid.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "M[<jsp:include page=\"leaf.jsp\"><jsp:param name=\"z\" value=\"3\"/></jsp:include>]"
                + "M2:a=<%= request.getParameter(\"a\") == null ? \"null\" : request.getParameter(\"a\") %>;"
                + "b=<%= request.getParameter(\"b\") == null ? \"null\" : request.getParameter(\"b\") %>;"
                + "y=<%= request.getParameter(\"y\") == null ? \"null\" : request.getParameter(\"y\") %>;"
                + "z=<%= request.getParameter(\"z\") == null ? \"null\" : request.getParameter(\"z\") %>;"
                + "q=<%= request.getQueryString() %>");
        files.put("nested.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "N[<jsp:include page=\"mid.jsp\"><jsp:param name=\"y\" value=\"2\"/></jsp:include>]"
                + "发布验证:a=<%= request.getParameter(\"a\") == null ? \"null\" : request.getParameter(\"a\") %>;"
                + "b=<%= request.getParameter(\"b\") == null ? \"null\" : request.getParameter(\"b\") %>;"
                + "y=<%= request.getParameter(\"y\") == null ? \"null\" : request.getParameter(\"y\") %>;"
                + "z=<%= request.getParameter(\"z\") == null ? \"null\" : request.getParameter(\"z\") %>;"
                + "q=<%= request.getQueryString() %>");
        files.put("fwd.jsp", "pre<jsp:forward page=\"frag.jsp\"><jsp:param name=\"x\" value=\"1\"/></jsp:forward>post");
        files.put("fwd-collide.jsp", "fc<jsp:forward page=\"frag.jsp\"><jsp:param name=\"x\" value=\"1\"/>"
                + "<jsp:param name=\"a\" value=\"9\"/></jsp:forward>");
        files.put("fwd-query.jsp", "ff<jsp:forward page=\"frag.jsp?y=8\"/>");
        startJsp(files);

        // 嵌套 include：leaf 见 a,b,y,z；mid 返回后只见 a,b,y；nested 返回后只见原参数
        HttpResponse<String> nested = get("/nested.jsp?a=1&b=2");
        assertThat(nested.statusCode()).isEqualTo(200);
        assertThat(nested.body()).isEqualTo(
                "N[M[L:a=1;b=2;y=2;z=3;q=a=1&b=2]"
                        + "M2:a=1;b=2;y=2;z=null;q=a=1&b=2]"
                        + "发布验证:a=1;b=2;y=null;z=null;q=a=1&b=2");

        // <jsp:forward> + <jsp:param>：目标看到原参数 + x，getQueryString=目标 query
        HttpResponse<String> fwd = get("/fwd.jsp?a=1&b=2&a=3");
        assertThat(fwd.statusCode()).isEqualTo(200);
        assertThat(fwd.body()).isEqualTo(
                "F:a=1;b=2;x=1;aAll=[1, 3];q=x=1;names=[a, b, x];dispatcher=FORWARD");

        // <jsp:forward> 目标自带 query：原参数与目标 query 合并
        HttpResponse<String> fwdQuery = get("/fwd-query.jsp?a=1&b=2&a=3");
        assertThat(fwdQuery.statusCode()).isEqualTo(200);
        assertThat(fwdQuery.body()).isEqualTo(
                "F:a=1;b=2;x=null;aAll=[1, 3];q=y=8;names=[a, b, y];dispatcher=FORWARD");

        // <jsp:forward> 同名参数：目标参数优先（a=9；aAll=[9, 1, 3]）
        HttpResponse<String> fwdCollide = get("/fwd-collide.jsp?a=1&b=2&a=3");
        assertThat(fwdCollide.statusCode()).isEqualTo(200);
        assertThat(fwdCollide.body()).isEqualTo(
                "F:a=9;b=2;x=1;aAll=[9, 1, 3];q=x=1&a=9;names=[a, b, x];dispatcher=FORWARD");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private void startJsp(Map<String, String> files) throws Exception {
        webappRoot = tempDir.resolve("webapp");
        workDir = tempDir.resolve("work");
        Files.createDirectories(webappRoot);
        for (Map.Entry<String, String> entry : files.entrySet()) {
            Path file = webappRoot.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
        }
        JspOptions options = JspOptions.builder().development(true).taglibEnabled(true).build();
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .webapp(ctx -> {
                    JspServlet jsp = new JspServlet(webappRoot, workDir, options);
                    ctx.addServlet("jsp", jsp).addMapping("*.jsp");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String val(HttpServletRequest req, String name) {
        String v = req.getParameter(name);
        return v == null ? "null" : v;
    }

    // ------------------------------------------------------------------
    // 测试用 Servlet
    // ------------------------------------------------------------------

    public static class FragServlet extends HttpServlet {
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("F:a=" + val(req, "a") + ";b=" + val(req, "b") + ";x=" + val(req, "x")
                    + ";p=" + val(req, "p")
                    + ";aAll=" + Arrays.toString(req.getParameterValues("a"))
                    + ";q=" + req.getQueryString()
                    + ";mapHasX=" + req.getParameterMap().containsKey("x")
                    + ";names=" + new TreeSet<>(Collections.list(req.getParameterNames()))
                    + ";dispatcher=" + req.getDispatcherType());
        }
    }

    public static class IncludeServlet extends HttpServlet {
        private final boolean readFirst;
        private final String target;

        public IncludeServlet(boolean readFirst, String target) {
            this.readFirst = readFirst;
            this.target = target;
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                throws ServletException, IOException {
            handle(req, resp);
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp)
                throws ServletException, IOException {
            handle(req, resp);
        }

        private void handle(HttpServletRequest req, HttpServletResponse resp)
                throws ServletException, IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            if (readFirst) {
                w.print("BEFORE:a=" + val(req, "a") + ";b=" + val(req, "b") + ";x=" + val(req, "x")
                        + ";p=" + val(req, "p") + "|");
            } else {
                w.print("BEFORE:unread|");
            }
            req.getRequestDispatcher(target).include(req, resp);
            w.print("|AFTER:a=" + val(req, "a") + ";b=" + val(req, "b") + ";x=" + val(req, "x")
                    + ";p=" + val(req, "p")
                    + ";aAll=" + Arrays.toString(req.getParameterValues("a"))
                    + ";q=" + req.getQueryString()
                    + ";mapHasX=" + req.getParameterMap().containsKey("x")
                    + ";names=" + new TreeSet<>(Collections.list(req.getParameterNames()))
                    + ";dispatcher=" + req.getDispatcherType());
        }
    }

    public static class ForwardServlet extends HttpServlet {
        static volatile String lastAfter;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                throws ServletException, IOException {
            req.getRequestDispatcher("/frag?x=1").forward(req, resp);
            // forward 返回后（响应已提交）：请求字段恢复为原请求
            lastAfter = "a=" + val(req, "a") + ";b=" + val(req, "b") + ";x=" + val(req, "x")
                    + ";q=" + req.getQueryString()
                    + ";mapHasX=" + req.getParameterMap().containsKey("x")
                    + ";dispatcher=" + req.getDispatcherType();
        }
    }

    public static class AfterServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print(ForwardServlet.lastAfter == null ? "none" : ForwardServlet.lastAfter);
        }
    }
}
