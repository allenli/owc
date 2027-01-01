package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.jsp.JspOptions;

/**
 * {@code <c:import>} 补全（2026-12-26，JSP P2 第二批 / B9）：使用真实 JSTL 3.0 实现 jar，
 * 覆盖外部绝对 URL（http）、{@code context} 跨上下文、{@code charEncoding}。
 *
 * <p>说明：{@code c:import} 的外部 URL 抓取属于应用自身行为（JSTL 语义），容器不做额外 SSRF 拦截；
 * 是否允许外连由应用/网络策略决定（见设计文档 §19 风险说明）。</p>
 */
class JstlImportP2IntegrationTest {

    private static final Charset GBK = Charset.forName("GBK");

    @TempDir
    Path tempDir;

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
        }
    }

    private void writeApp(String appName, Map<String, byte[]> files) throws Exception {
        Path app = tempDir.resolve("base").resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF/lib"));
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            Path f = app.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.write(f, e.getValue());
        }
        // 真实 JSTL 3.0 API + 实现（c.tld / ImportSupport / ImportTag 等）
        for (String cls : new String[] {"jakarta.servlet.jsp.jstl.core.Config",
                "org.apache.taglibs.standard.functions.Functions"}) {
            Class<?> c = Class.forName(cls);
            Path src = Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI());
            Files.copy(src, app.resolve("WEB-INF/lib").resolve(src.getFileName().toString()),
                    StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private void start() throws Exception {
        Path baseDir = tempDir.resolve("base");
        Files.createDirectories(baseDir.resolve("apps"));
        JspOptions options = JspOptions.builder().development(true).taglibEnabled(true).build();
        server = OwcServerBuilder.create().baseDir(baseDir).port(0)
                .deploy(baseDir.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).jspOptions(options).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private String text(String path) throws Exception {
        HttpResponse<String> res = get(path);
        assertThat(res.statusCode()).as("status for body: " + res.body()).isEqualTo(200);
        return res.body().strip();
    }

    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (get(path).statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    @Test
    void cImportSupportsExternalUrlContextAndCharEncoding() throws Exception {
        Map<String, byte[]> imp = new LinkedHashMap<>();
        imp.put("frag.jsp", utf8("FRAG:${param.x}:${param.y}"));
        imp.put("frag-gbk.jsp", ("<%@ page contentType=\"text/plain;charset=GBK\" %>GBK中文:${param.x}")
                .getBytes(GBK));
        imp.put("import-external.jsp", utf8("""
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="c" uri="jakarta.tags.core" %><c:import url="http://${pageContext.request.serverName}:${pageContext.request.serverPort}/impapp/frag.jsp"><c:param name="x" value="E"/><c:param name="y" value="Y"/></c:import>
                """));
        imp.put("import-char.jsp", utf8("""
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="c" uri="jakarta.tags.core" %><c:import url="http://${pageContext.request.serverName}:${pageContext.request.serverPort}/impapp/frag-gbk.jsp" charEncoding="GBK"><c:param name="x" value="C"/></c:import>
                """));
        imp.put("import-context.jsp", utf8("""
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="c" uri="jakarta.tags.core" %><c:import url="/other-frag.jsp" context="/other"><c:param name="x" value="X"/></c:import>
                """));
        imp.put("import-context-bad.jsp", utf8("""
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="c" uri="jakarta.tags.core" %><c:import url="/other-frag.jsp" context="/no-such-context"/>
                """));
        imp.put("import-context-closed.jsp", utf8("""
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="c" uri="jakarta.tags.core" %><c:import url="/closed-frag.jsp" context="/closed"/>
                """));
        Map<String, byte[]> other = new LinkedHashMap<>();
        // 目标 Context 显式允许跨 Context 访问（context-param；默认拒绝）
        other.put("WEB-INF/web.xml", utf8("""
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <context-param><param-name>owc.crossContext</param-name><param-value>true</param-value></context-param>
                </web-app>
                """));
        other.put("other-frag.jsp", utf8("OTHER:${param.x}"));
        Map<String, byte[]> closed = new LinkedHashMap<>();
        // 默认允许跨 Context；显式 opt-out（Servlet 6.0 / TCK 语义）→ getContext 返回 null。
        closed.put("WEB-INF/web.xml", utf8("""
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <context-param><param-name>owc.crossContext</param-name><param-value>false</param-value></context-param>
                </web-app>
                """));
        closed.put("closed-frag.jsp", utf8("CLOSED"));
        writeApp("impapp", imp);
        writeApp("other", other);
        writeApp("closed", closed);
        start();
        awaitDeployed("/impapp/frag.jsp");

        // 外部绝对 URL（http://127.0.0.1:<port>/...）：JSTL 直接打开连接读取 + <c:param>
        assertThat(text("/impapp/import-external.jsp")).isEqualTo("FRAG:E:Y");
        // charEncoding=GBK：外部 URL 的响应字节按 GBK 解码后写入当前页面（UTF-8）
        assertThat(text("/impapp/import-char.jsp")).isEqualTo("GBK中文:C");
        // context="/other"：跨上下文导入（ServletContext.getContext + 跨 Context RequestDispatcher）
        assertThat(text("/impapp/import-context.jsp")).isEqualTo("OTHER:X");
        // 不存在的 context → 明确 JspTagException → 500
        assertThat(get("/impapp/import-context-bad.jsp").statusCode()).isEqualTo(500);
        // 未显式开启 owc.crossContext 的 Context → getContext 返回 null → 500（安全默认：拒绝跨上下文）
        assertThat(get("/impapp/import-context-closed.jsp").statusCode()).isEqualTo(500);
    }
}
