package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import jakarta.servlet.RequestDispatcher;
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
import com.openweb.owc.deployer.DeployerConfig;

/**
 * R7-A2（R6 S-11）：getRequestURI()/getRequestURL() 返回原始 request-target path；
 * 路由/安全约束/Filter 匹配继续使用解码/规范化路径；FORWARD/ERROR_REQUEST_URI 同源原始。
 */
class R7FixRequestUriIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    // ------------------------------------------------------------------
    // 夹具：回显 request URI / pathInfo / URL / forward/error/include 属性
    // ------------------------------------------------------------------

    public static class EchoUriServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
            resp.setContentType("text/plain;charset=UTF-8");
            StringBuilder sb = new StringBuilder();
            sb.append("uri=").append(req.getRequestURI()).append('\n');
            sb.append("pathInfo=").append(req.getPathInfo()).append('\n');
            sb.append("servletPath=").append(req.getServletPath()).append('\n');
            sb.append("query=").append(req.getQueryString()).append('\n');
            sb.append("url=").append(req.getRequestURL()).append('\n');
            sb.append("pathTranslated=").append(req.getPathTranslated()).append('\n');
            sb.append("fwdUri=").append(req.getAttribute(RequestDispatcher.FORWARD_REQUEST_URI)).append('\n');
            sb.append("fwdQuery=").append(req.getAttribute(RequestDispatcher.FORWARD_QUERY_STRING)).append('\n');
            sb.append("errUri=").append(req.getAttribute(RequestDispatcher.ERROR_REQUEST_URI)).append('\n');
            sb.append("incUri=").append(req.getAttribute(RequestDispatcher.INCLUDE_REQUEST_URI)).append('\n');
            sb.append("incQuery=").append(req.getAttribute(RequestDispatcher.INCLUDE_QUERY_STRING)).append('\n');
            if ("/doinc".equals(req.getPathInfo())) {
                req.getRequestDispatcher("/echo/inc?y=2").include(req, resp);
                sb.append("afterIncUri=").append(req.getRequestURI()).append('\n');
                sb.append("afterIncQuery=").append(req.getQueryString()).append('\n');
            }
            resp.getWriter().write(sb.toString());
        }
    }

    public static class FwdServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
            req.getRequestDispatcher("/echo/to?from=fwd").forward(req, resp);
        }
    }

    public static class ErrServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            throw new RuntimeException("r7-boom");
        }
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

    private static class RawResponse {
        int status;
        String body;
    }

    /** 原始 socket 请求（不经过客户端 URI 规范化），确保 %20/%3F/../ // 原样发送。 */
    private RawResponse rawGet(String rawTarget) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            String req = "GET " + rawTarget + " HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                    + "\r\nConnection: close\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.ISO_8859_1));
            String statusLine = in.readLine();
            RawResponse r = new RawResponse();
            r.status = statusLine == null ? 0 : Integer.parseInt(statusLine.split(" ")[1]);
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                // skip headers
            }
            StringBuilder body = new StringBuilder();
            char[] buf = new char[2048];
            int n;
            while ((n = in.read(buf)) >= 0) {
                body.append(buf, 0, n);
            }
            r.body = body.toString();
            return r;
        }
    }

    private void startProgrammatic(Path base) throws Exception {
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .context(c -> c.addErrorPage(500, "/echo/errpage"))
                .webapp(ctx -> {
                    var echo = ctx.addServlet("echo", EchoUriServlet.class);
                    echo.addMapping("/echo/*");
                    echo.addMapping("/admin/*");
                    echo.addMapping("/secure/*");
                    ctx.addServlet("fwd", FwdServlet.class).addMapping("/fwd/*");
                    ctx.addServlet("err", ErrServlet.class).addMapping("/err/*");
                }).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Test
    void requestUriIsRawWhilePathInfoAndRoutingRemainDecoded() throws Exception {
        startProgrammatic(tempDir.resolve("s11"));

        // %20：requestURI 原始；pathInfo 解码；getRequestURL 原始
        RawResponse r20 = rawGet("/echo/a%20b?x=1");
        assertThat(r20.status).isEqualTo(200);
        assertThat(r20.body).contains("uri=/echo/a%20b\n");
        assertThat(r20.body).contains("pathInfo=/a b\n");
        assertThat(r20.body).contains("servletPath=/echo\n");
        assertThat(r20.body).contains("query=x=1\n");
        assertThat(r20.body).contains("url=http://127.0.0.1:" + server.port() + "/echo/a%20b\n");

        // %3F：不得变成 query 分隔符；query 为 null；路径部分保持 %3F
        RawResponse r3f = rawGet("/echo/a%3Fb");
        assertThat(r3f.status).isEqualTo(200);
        assertThat(r3f.body).contains("uri=/echo/a%3Fb\n");
        assertThat(r3f.body).contains("pathInfo=/a?b\n");
        assertThat(r3f.body).contains("query=null\n");
        assertThat(r3f.body).contains("url=http://127.0.0.1:" + server.port() + "/echo/a%3Fb\n");

        // dot-segment：不折叠（公开 URI 原始）；pathInfo 用规范化后的值
        RawResponse rdot = rawGet("/echo/x/../y");
        assertThat(rdot.status).isEqualTo(200);
        assertThat(rdot.body).contains("uri=/echo/x/../y\n");
        assertThat(rdot.body).contains("pathInfo=/y\n");
        assertThat(rdot.body).contains("url=http://127.0.0.1:" + server.port() + "/echo/x/../y\n");

        // 双斜杠：保留原始 //
        RawResponse rsl = rawGet("/echo//a");
        assertThat(rsl.status).isEqualTo(200);
        assertThat(rsl.body).contains("uri=/echo//a\n");
        assertThat(rsl.body).contains("pathInfo=/a\n");

        // forward：目标 requestURI 为派发目标；FORWARD_REQUEST_URI/FORWARD_QUERY_STRING 来自原始请求
        RawResponse rf = rawGet("/fwd/a%20b?x=1");
        assertThat(rf.status).isEqualTo(200);
        assertThat(rf.body).contains("uri=/echo/to\n");
        assertThat(rf.body).contains("fwdUri=/fwd/a%20b\n");
        assertThat(rf.body).contains("fwdQuery=x=1\n");
        assertThat(rf.body).contains("query=from=fwd\n");

        // error page：ERROR_REQUEST_URI 为原始请求 URI；目标 requestURI 为错误页路径
        RawResponse re = rawGet("/err/a%20b?x=1");
        assertThat(re.status).isEqualTo(500);
        assertThat(re.body).contains("uri=/echo/errpage\n");
        assertThat(re.body).contains("errUri=/err/a%20b\n");

        // include：目标属性正确，include 返回后原请求 URI/query 恢复
        RawResponse ri = rawGet("/echo/doinc?mode=include");
        assertThat(ri.status).isEqualTo(200);
        assertThat(ri.body).contains("uri=/echo/doinc\n");
        assertThat(ri.body).contains("incUri=/echo/inc\n");
        assertThat(ri.body).contains("incQuery=y=2\n");
        assertThat(ri.body).contains("afterIncUri=/echo/doinc\n");
        assertThat(ri.body).contains("afterIncQuery=mode=include\n");
    }

    // ------------------------------------------------------------------
    // 部署型应用：原始编码/点段路径下的安全约束、FORM 登录回跳、DIGEST 的 uri 匹配
    // ------------------------------------------------------------------

    private static String basic(String user, String pass) {
        return "Basic " + java.util.Base64.getEncoder().encodeToString((user + ":" + pass)
                .getBytes(StandardCharsets.UTF_8));
    }

    /** FORM 302 Location 按 Servlet 6.0 §5.5 为绝对 URL（TCK secform 客户端按 URL 解析 Location）。 */
    private String absolute(String path) {
        return "http://127.0.0.1:" + server.port() + path;
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void securityConstraintsAndFormRedirectWorkWithEncodedPaths() throws Exception {
        Path base = tempDir.resolve("deploy-base");
        Files.createDirectories(base.resolve("conf"));
        Files.writeString(base.resolve("conf").resolve("realm.properties"), "alice=secret,admin\n",
                StandardCharsets.UTF_8);
        Path app = base.resolve("apps").resolve("uritest");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>e</servlet-name><servlet-class>com.openweb.owc.tests.R7FixRequestUriIntegrationTest$EchoUriServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>e</servlet-name><url-pattern>/echo/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>e</servlet-name><url-pattern>/admin/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>e</servlet-name><url-pattern>/secure/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>admin</web-resource-name>
                      <url-pattern>/admin/*</url-pattern><url-pattern>/secure/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config><auth-method>FORM</auth-method><realm-name>R7</realm-name>
                    <form-login-config><form-login-page>/login.html</form-login-page><form-error-page>/error.html</form-error-page></form-login-config>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <session-config><cookie-config><name>JSESSIONID</name><domain>example.test</domain><max-age>3600</max-age></cookie-config></session-config>
                </web-app>
                """, StandardCharsets.UTF_8);
        Files.writeString(app.resolve("login.html"), "<html>login</html>", StandardCharsets.UTF_8);
        Files.writeString(app.resolve("error.html"), "<html>error</html>", StandardCharsets.UTF_8);

        server = OwcServerBuilder.create().baseDir(base).port(0).deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build()).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();

        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && get("/uritest/login.html").statusCode() == 404) {
            Thread.sleep(100);
        }
        assertThat(get("/uritest/login.html").statusCode()).isEqualTo(200);

        // 编码后的受保护路径：/ad%6din/x 解码为 /admin/x → 必须命中 /admin/* 约束（302 登录页，而非放行 200）
        HttpResponse<String> encodedAnon = get("/uritest/ad%6din/x");
        assertThat(encodedAnon.statusCode()).as("decoded path must still hit /admin/* constraint").isEqualTo(302);
        assertThat(encodedAnon.headers().firstValue("location").orElse("")).isEqualTo(absolute("/uritest/login.html"));
        // M13/S-13：cookie-config domain/max-age 写入 Set-Cookie
        List<String> setCookies = encodedAnon.headers().allValues("set-cookie");
        assertThat(setCookies).isNotEmpty();
        assertThat(setCookies.get(0)).contains("Domain=example.test").contains("Max-Age=3600");
        String adminSession = setCookies.get(0).split(";", 2)[0];

        // 受保护路径 /secure/a%20b 匿名 → 保存原始编码目标
        HttpResponse<String> secureAnon = get("/uritest/secure/a%20b?x=1");
        assertThat(secureAnon.statusCode()).isEqualTo(302);
        String secureSession = secureAnon.headers().allValues("set-cookie").get(0).split(";", 2)[0];

        // FORM 登录：回跳目标必须是原始编码路径 + query（不得解码/规范化）
        HttpResponse<String> login = post("/uritest/j_security_check", "j_username=alice&j_password=secret",
                "Cookie", secureSession);
        assertThat(login.statusCode()).isEqualTo(302);
        assertThat(login.headers().firstValue("location").orElse(""))
                .as("FORM saved target must preserve raw request URI")
                .isEqualTo(absolute("/uritest/secure/a%20b?x=1"));
        String secureAuthSession = login.headers().allValues("set-cookie").stream()
                .filter(c -> c.startsWith("JSESSIONID=")).map(c -> c.split(";", 2)[0])
                .findFirst().orElse(secureSession);

        // 带会话访问原始编码路径：约束通过，Echo 看到原始 URI 与解码 pathInfo
        HttpResponse<String> ok = get("/uritest/secure/a%20b?x=1", "Cookie", secureAuthSession);
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).contains("uri=/uritest/secure/a%20b\n");
        assertThat(ok.body()).contains("pathInfo=/a b\n");

        // S-12：已部署 docBase + pathInfo 非 null → getPathTranslated() 返回真实路径
        HttpResponse<String> translated = get("/uritest/echo/hello");
        assertThat(translated.statusCode()).isEqualTo(200);
        assertThat(translated.body()).contains("pathInfo=/hello\n");
        String real = translated.body().lines().filter(l -> l.startsWith("pathTranslated="))
                .findFirst().orElse("");
        assertThat(real).as("getPathTranslated must resolve under docBase").endsWith("/hello");

        // 原始编码的 admin 路径：FORM 回跳同样保留 %6d；解码后映射/约束仍命中 /admin/*
        HttpResponse<String> adminLogin = post("/uritest/j_security_check",
                "j_username=alice&j_password=secret", "Cookie", adminSession);
        assertThat(adminLogin.statusCode()).isEqualTo(302);
        assertThat(adminLogin.headers().firstValue("location").orElse(""))
                .isEqualTo(absolute("/uritest/ad%6din/x"));
        String adminAuthSession = adminLogin.headers().allValues("set-cookie").stream()
                .filter(c -> c.startsWith("JSESSIONID=")).map(c -> c.split(";", 2)[0])
                .findFirst().orElse(adminSession);
        HttpResponse<String> adminOk = get("/uritest/ad%6din/x", "Cookie", adminAuthSession);
        assertThat(adminOk.statusCode()).isEqualTo(200);
        assertThat(adminOk.body()).contains("uri=/uritest/ad%6din/x\n");
        assertThat(adminOk.body()).contains("pathInfo=/x\n");
    }
}
