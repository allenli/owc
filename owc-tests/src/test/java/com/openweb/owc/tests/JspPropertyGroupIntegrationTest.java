package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * jsp-property-group（2026-12-25）：web.xml {@code <jsp-config><jsp-property-group>} 的 {@code el-ignored} /
 * {@code scripting-invalid} 按 URL 生效（P1 旧 translator 与 taglib 模式；真实 deploy 路径 → HostDeployer → JspServlet）。
 */
class JspPropertyGroupIntegrationTest {

    private static final String WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <jsp-config>
                <jsp-property-group>
                  <url-pattern>/pg/*</url-pattern>
                  <el-ignored>true</el-ignored>
                  <scripting-invalid>true</scripting-invalid>
                  <page-encoding>UTF-8</page-encoding>
                  <trim-directive-whitespaces>true</trim-directive-whitespaces>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/pg2/*</url-pattern>
                  <el-ignored>false</el-ignored>
                </jsp-property-group>
              </jsp-config>
            </web-app>
            """;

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

    private void writeApp(String appName, Map<String, String> files) throws IOException {
        Path app = tempDir.resolve("base").resolve("apps").resolve(appName);
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path f = app.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue(), StandardCharsets.UTF_8);
        }
        Files.createDirectories(app);
    }

    private void startServer(JspOptions jspOptions) throws Exception {
        Path baseDir = tempDir.resolve("base");
        server = OwcServerBuilder.create().baseDir(baseDir).port(0)
                .deploy(baseDir.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).jspOptions(jspOptions).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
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

    private static Map<String, String> baseFiles() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", WEB_XML);
        files.put("plain/ok.jsp", "A:${1+1}:B");
        files.put("plain/script.jsp", "<% out.print(\"ok\"); %>");
        files.put("pg/literal.jsp", "A:${1+1}:B");
        files.put("pg/script.jsp", "<% out.print(\"x\"); %>");
        files.put("pg/expr.jsp", "<%= 1+1 %>");
        files.put("pg/decl.jsp", "<%! int x = 1; %>");
        files.put("pg2/keep.jsp", "A:${1+1}:B");
        return files;
    }

    @Test
    void elIgnoredAndScriptingInvalidApplyInLegacyTranslator() throws Exception {
        writeApp("pgapp", baseFiles());
        startServer(JspOptions.builder().development(true).taglibEnabled(false).build());
        awaitDeployed("/pgapp/plain/ok.jsp");

        // 未匹配 property-group 的 JSP：${} 正常求值；scriptlet 正常执行
        HttpResponse<String> plain = get("/pgapp/plain/ok.jsp");
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.body()).isEqualTo("A:2:B");
        HttpResponse<String> plainScript = get("/pgapp/plain/script.jsp");
        assertThat(plainScript.statusCode()).isEqualTo(200);
        assertThat(plainScript.body()).isEqualTo("ok");

        // /pg/*：el-ignored → ${1+1} 按字面量输出（不求值）
        HttpResponse<String> literal = get("/pgapp/pg/literal.jsp");
        assertThat(literal.statusCode()).isEqualTo(200);
        assertThat(literal.body()).isEqualTo("A:${1+1}:B");

        // /pg/*：scripting-invalid → scriptlet / expression / declaration 均 500
        assertThat(get("/pgapp/pg/script.jsp").statusCode()).isEqualTo(500);
        assertThat(get("/pgapp/pg/expr.jsp").statusCode()).isEqualTo(500);
        assertThat(get("/pgapp/pg/decl.jsp").statusCode()).isEqualTo(500);

        // 另一个 group（/pg2/*，el-ignored=false）不继承 /pg/* 的 el-ignored
        HttpResponse<String> pg2 = get("/pgapp/pg2/keep.jsp");
        assertThat(pg2.statusCode()).isEqualTo(200);
        assertThat(pg2.body()).isEqualTo("A:2:B");
    }

    @Test
    void elIgnoredAndScriptingInvalidApplyInTaglibModeAndToAttributes() throws Exception {
        Map<String, String> files = baseFiles();
        String beanPage = """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:useBean id="p" class="owctest.beans.PersonBean"/><jsp:setProperty name="p" property="name" value="${1+1}"/><jsp:getProperty name="p" property="name"/>
                """;
        files.put("plain/attr.jsp", beanPage);
        files.put("pg/attr.jsp", beanPage);
        files.put("pg/action-scriptlet.jsp", "<jsp:scriptlet>out.print(\"x\");</jsp:scriptlet>");
        writeApp("pgapp", files);
        startServer(JspOptions.builder().development(true).taglibEnabled(true).build());
        awaitDeployed("/pgapp/plain/ok.jsp");

        assertThat(get("/pgapp/plain/ok.jsp").body()).isEqualTo("A:2:B");
        assertThat(get("/pgapp/plain/script.jsp").body()).isEqualTo("ok");
        assertThat(get("/pgapp/pg/literal.jsp").body()).isEqualTo("A:${1+1}:B");
        assertThat(get("/pgapp/pg2/keep.jsp").body()).isEqualTo("A:2:B");
        assertThat(get("/pgapp/pg/script.jsp").statusCode()).isEqualTo(500);
        assertThat(get("/pgapp/pg/expr.jsp").statusCode()).isEqualTo(500);
        // scripting-invalid 也覆盖 <jsp:scriptlet>/<jsp:expression>/<jsp:declaration> 标准动作
        assertThat(get("/pgapp/pg/action-scriptlet.jsp").statusCode()).isEqualTo(500);

        // el-ignored 作用于属性值：<jsp:setProperty value="${1+1}"> 按字面量（未匹配页面正常求值 → 2）
        HttpResponse<String> plainAttr = get("/pgapp/plain/attr.jsp");
        assertThat(plainAttr.statusCode()).isEqualTo(200);
        assertThat(plainAttr.body().strip()).isEqualTo("2");
        HttpResponse<String> pgAttr = get("/pgapp/pg/attr.jsp");
        assertThat(pgAttr.statusCode()).isEqualTo(200);
        assertThat(pgAttr.body().strip()).isEqualTo("${1+1}");
    }
}
