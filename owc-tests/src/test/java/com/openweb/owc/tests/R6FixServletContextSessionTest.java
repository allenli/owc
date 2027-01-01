package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.WebXml;
import com.openweb.owc.deployer.WebXmlParser;
import com.openweb.owc.session.DefaultSessionManager;
import com.openweb.owc.session.Session;
import com.openweb.owc.servlet.ApplicationContextImpl;

import jakarta.servlet.http.HttpSession;

/**
 * Round-1 ServletContext / 会话语义单元回归（Servlet 6.0 TCK 对应簇）：
 * <ul>
 *   <li>web.xml {@code version} / {@code <default-context-path>} / {@code <mime-mapping>} 解析；</li>
 *   <li>ServletContext null-name → NPE（getAttribute/getInitParameter/setInitParameter，且在 frozen 之后
 *       仍先抛 NPE；TCK servletcontext40 *WithNullName）；</li>
 *   <li>{@code getRealPath} 前导 {@code /} 可选（TCK GetRealPathTest）；</li>
 *   <li>{@code getEffectiveMajor/MinorVersion} 来自 web.xml version（TCK servletcontext-version）；</li>
 *   <li>{@code getServletContextName()} = display-name；{@code <mime-mapping>} 覆盖内置 MIME 表；</li>
 *   <li>{@code HttpSession.getLastAccessedTime()} 报「上一次访问」时刻（TCK expireHttpSessionTest；当前请求的
 *       getSession(false) 不把返回值推到 t2 之后）。</li>
 * </ul>
 */
class R6FixServletContextSessionTest {

    @TempDir
    Path tempDir;

    private static WebXml parse(String xml) throws Exception {
        return new WebXmlParser().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void webXmlParserReadsVersionMimeMappingDefaultContextPathAndDisplayName() throws Exception {
        WebXml web = parse("""
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="5.0">
                  <display-name>SerJaxSerServletContext</display-name>
                  <default-context-path>/defaultContextPath</default-context-path>
                  <mime-mapping>
                    <extension>class</extension>
                    <mime-type>application/x-java-class</mime-type>
                  </mime-mapping>
                </web-app>
                """);
        assertThat(web.getVersion()).isEqualTo("5.0");
        assertThat(web.getDefaultContextPath()).isEqualTo("/defaultContextPath");
        assertThat(web.getDisplayName()).isEqualTo("SerJaxSerServletContext");
        assertThat(web.getMimeMappings()).containsEntry("class", "application/x-java-class");
    }

    @Test
    void servletContextNullValidationRealPathMimeVersionAndName() throws Exception {
        Path docBase = tempDir.resolve("doc");
        Files.createDirectories(docBase.resolve("dir"));
        ApplicationContextImpl sc = new ApplicationContextImpl("/ctx", "ctx");
        sc.setDocBase(docBase);

        // getRealPath: 前导 '/' 可选，结果一致
        String withSlash = sc.getRealPath("/dir");
        assertThat(withSlash).isNotNull();
        assertThat(sc.getRealPath("dir")).isEqualTo(withSlash);

        // getAttribute/getInitParameter/setInitParameter(null) → NPE（Servlet 6.0 / TCK servletcontext40）
        assertThatThrownBy(() -> sc.getAttribute(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> sc.getInitParameter(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> sc.setInitParameter(null, "v")).isInstanceOf(NullPointerException.class);
        assertThat(sc.setInitParameter("k", "v")).isTrue();
        assertThat(sc.getInitParameter("k")).isEqualTo("v");

        // 有效版本来自 web.xml version（默认 6.0）
        assertThat(sc.getEffectiveMajorVersion()).isEqualTo(6);
        sc.setEffectiveVersion("5.0");
        assertThat(sc.getEffectiveMajorVersion()).isEqualTo(5);
        assertThat(sc.getEffectiveMinorVersion()).isZero();

        // display-name → getServletContextName()
        sc.setContextName("SerJaxSerServletContext");
        assertThat(sc.getServletContextName()).isEqualTo("SerJaxSerServletContext");

        // <mime-mapping> 覆盖内置 MIME 表
        sc.addMimeMapping("class", "application/x-java-class");
        assertThat(sc.getMimeType("/a/b.class")).isEqualTo("application/x-java-class");

        // frozen 之后：null 校验仍先于 ISE；setSessionTimeout → ISE
        sc.freeze();
        assertThatThrownBy(() -> sc.setInitParameter(null, "v")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> sc.getAttribute(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> sc.setSessionTimeout(5)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sessionLastAccessedTimeReportsPreviousAccessNotCurrentRequest() throws Exception {
        DefaultSessionManager manager = new DefaultSessionManager();
        manager.setServletContext(null);
        manager.init();
        manager.start();
        try {
            Session created = manager.createSession();
            HttpSession session = (HttpSession) created;
            long creation = session.getLastAccessedTime();

            long beforeSecond = awaitNextMillis(creation);
            assertThat(manager.findSession(created.id())).isSameAs(created);
            // 第一次 findSession 后，getLastAccessedTime 仍报创建时的访问时刻（不早于创建、不晚于本次请求）
            long firstReported = session.getLastAccessedTime();
            assertThat(firstReported).isBetween(creation, beforeSecond);

            // 同一请求内 set/getAttribute 不改变 lastAccessedTime
            long beforeSet = session.getLastAccessedTime();
            session.setAttribute("x", "y");
            assertThat(session.getAttribute("x")).isEqualTo("y");
            assertThat(session.getLastAccessedTime()).isEqualTo(beforeSet);

            long beforeThird = awaitNextMillis(beforeSecond);
            manager.findSession(created.id());
            // 第二次 findSession 后，getLastAccessedTime 报的是上一请求（第二次请求）的访问时刻 ——
            // 落在 [beforeSecond, beforeThird]；不能是当前时刻（否则 TCK expireHttpSessionTest 的 t3 > t2 失败）。
            long secondReported = session.getLastAccessedTime();
            assertThat(secondReported).isBetween(beforeSecond, beforeThird);
        } finally {
            if (manager.getState() == LifecycleState.STARTED) {
                manager.stop();
            }
            manager.destroy();
        }
    }

    /** FLAKY-02 硬化：等到毫秒时钟确实推进（替代固定 sleep(15)，避免 JVM/主机调度下时间戳相等）。 */
    private static long awaitNextMillis(long previous) throws InterruptedException {
        long now = System.currentTimeMillis();
        while (now <= previous) {
            Thread.sleep(1);
            now = System.currentTimeMillis();
        }
        return now;
    }
}
