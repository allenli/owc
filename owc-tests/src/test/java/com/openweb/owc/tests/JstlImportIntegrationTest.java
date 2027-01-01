package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.jsp.JspServlet;

/**
 * JSTL 3.0 的 {@code <c:import>}（2026-12-25，JSP P2 剩余）：使用真实 JSTL 实现 jar 的 ImportTag，
 * 覆盖上下文内导入 + {@code <c:param>} 传参 + {@code var}/{@code scope}。
 */
class JstlImportIntegrationTest {

    @TempDir
    Path tempDir;

    private Path webappRoot;
    private Path workDir;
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

    private void copyJarToWebapp(String className) throws Exception {
        Class<?> cls = Class.forName(className);
        Path src = Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path dst = webappRoot.resolve("WEB-INF/lib").resolve(src.getFileName().toString());
        Files.createDirectories(dst.getParent());
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }

    private void start(Map<String, String> files) throws Exception {
        webappRoot = tempDir.resolve("webapp");
        workDir = tempDir.resolve("work");
        Files.createDirectories(webappRoot);
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path f = webappRoot.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue(), StandardCharsets.UTF_8);
        }
        // 真实 JSTL 3.0 API + 实现（含 c:import 的 ImportTag / ImportSupport / c.tld）
        copyJarToWebapp("jakarta.servlet.jsp.jstl.core.Config");
        copyJarToWebapp("org.apache.taglibs.standard.functions.Functions");
        JspOptions options = JspOptions.builder().development(true).taglibEnabled(true).build();
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .context(ctx -> ctx.addWelcomeFile("index.jsp"))
                .webapp(ctx -> {
                    JspServlet jsp = new JspServlet(webappRoot, workDir, options);
                    ctx.addServlet("jsp", jsp).addMapping("*.jsp");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void cImportIncludesContextRelativeResourceWithParamsAndVar() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("frag.jsp", "FRAG:${param.x}:${param.y}");
        files.put("import.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="c" uri="jakarta.tags.core" %><c:import url="/frag.jsp"><c:param name="x" value="Ada"/><c:param name="y" value="Lovelace"/></c:import>
                """);
        files.put("importvar.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="c" uri="jakarta.tags.core" %><c:import url="/frag.jsp" var="v" scope="page"><c:param name="x" value="V"/><c:param name="y" value="W"/></c:import>VAR=[<c:out value="${v}"/>]
                """);
        start(files);

        HttpResponse<String> res = get("/import.jsp");
        assertThat(res.statusCode()).as("body: " + res.body()).isEqualTo(200);
        assertThat(res.body().strip()).isEqualTo("FRAG:Ada:Lovelace");

        HttpResponse<String> var = get("/importvar.jsp");
        assertThat(var.statusCode()).as("body: " + var.body()).isEqualTo(200);
        assertThat(var.body()).contains("VAR=[FRAG:V:W]");
    }
}
