package com.openweb.owc.deployer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;

import jakarta.servlet.DispatcherType;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WebXmlParserTest {

    @TempDir
    Path tempDir;

    private static final String FULL_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <display-name>Demo App</display-name>
              <context-param>
                <param-name>app.mode</param-name>
                <param-value>prod</param-value>
              </context-param>
              <listener><listener-class>demo.AppListener</listener-class></listener>
              <filter>
                <filter-name>auth</filter-name>
                <filter-class>demo.AuthFilter</filter-class>
                <init-param><param-name>realm</param-name><param-value>admin</param-value></init-param>
                <async-supported>true</async-supported>
              </filter>
              <filter-mapping>
                <filter-name>auth</filter-name>
                <url-pattern>/*</url-pattern>
                <dispatcher>REQUEST</dispatcher>
                <dispatcher>FORWARD</dispatcher>
              </filter-mapping>
              <servlet>
                <servlet-name>hello</servlet-name>
                <servlet-class>demo.HelloServlet</servlet-class>
                <init-param><param-name>greeting</param-name><param-value>hi</param-value></init-param>
                <load-on-startup>2</load-on-startup>
                <async-supported>true</async-supported>
              </servlet>
              <servlet-mapping><servlet-name>hello</servlet-name><url-pattern>/hello</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>hello</servlet-name><url-pattern>/hi/*</url-pattern></servlet-mapping>
              <session-config><session-timeout>15</session-timeout></session-config>
              <welcome-file-list>
                <welcome-file>index.html</welcome-file>
                <welcome-file>home</welcome-file>
              </welcome-file-list>
              <error-page><error-code>404</error-code><location>/err404</location></error-page>
              <error-page>
                <exception-type>java.lang.IllegalStateException</exception-type>
                <location>/err500</location>
              </error-page>
            </web-app>
            """;

    private WebXml parse(String xml) throws DeployException {
        return new WebXmlParser().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void parsesFullWebXml() throws Exception {
        WebXml web = parse(FULL_WEB_XML);

        assertThat(web.getDisplayName()).isEqualTo("Demo App");
        assertThat(web.getContextParams()).containsEntry("app.mode", "prod");
        assertThat(web.getListeners()).containsExactly("demo.AppListener");
        assertThat(web.getServlets()).containsKey("hello");
        WebXml.ServletDef servlet = web.getServlets().get("hello");
        assertThat(servlet.getClassName()).isEqualTo("demo.HelloServlet");
        assertThat(servlet.getInitParams()).containsEntry("greeting", "hi");
        assertThat(servlet.getLoadOnStartup()).isEqualTo(2);
        assertThat(servlet.isAsyncSupported()).isTrue();
        assertThat(servlet.getMappings()).containsExactlyInAnyOrder("/hello", "/hi/*");

        WebXml.FilterDef filter = web.getFilters().get("auth");
        assertThat(filter).isNotNull();
        assertThat(filter.getClassName()).isEqualTo("demo.AuthFilter");
        assertThat(filter.getInitParams()).containsEntry("realm", "admin");
        assertThat(filter.isAsyncSupported()).isTrue();
        assertThat(filter.getUrlMappings()).hasSize(1);
        assertThat(filter.getUrlMappings().get(0).pattern()).isEqualTo("/*");
        assertThat(filter.getUrlMappings().get(0).dispatchers())
                .containsExactlyInAnyOrder(DispatcherType.REQUEST, DispatcherType.FORWARD);

        assertThat(web.getSessionTimeoutMinutes()).isEqualTo(15);
        assertThat(web.getWelcomeFiles()).containsExactly("index.html", "home");
        assertThat(web.getErrorPages()).hasSize(2);
        assertThat(web.getErrorPages().get(0).getErrorCode()).isEqualTo(404);
        assertThat(web.getErrorPages().get(0).getLocation()).isEqualTo("/err404");
        assertThat(web.getErrorPages().get(1).getExceptionType()).isEqualTo("java.lang.IllegalStateException");
    }

    @Test
    void parsesMinimalDescriptorAndMetadataComplete() throws Exception {
        WebXml web = parse("""
                <?xml version="1.0"?>
                <web-app metadata-complete="true">
                  <servlet><servlet-name>a</servlet-name><servlet-class>demo.A</servlet-class></servlet>
                  <servlet-mapping><servlet-name>a</servlet-name><url-pattern>/a</url-pattern></servlet-mapping>
                </web-app>
                """);
        assertThat(web.isMetadataComplete()).isTrue();
        assertThat(web.getServlets().get("a").getLoadOnStartup()).isEqualTo(-1);
        assertThat(web.getServlets().get("a").isAsyncSupported()).isFalse();
        assertThat(web.getServlets().get("a").getMappings()).containsExactly("/a");
        assertThat(web.getErrorPages()).isEmpty();
        assertThat(web.getSessionTimeoutMinutes()).isNull();
    }

    @Test
    void servletMappingBeforeServletDefinitionIsMerged() throws Exception {
        WebXml web = parse("""
                <web-app>
                  <servlet-mapping><servlet-name>late</servlet-name><url-pattern>/late</url-pattern></servlet-mapping>
                  <servlet><servlet-name>late</servlet-name><servlet-class>demo.Late</servlet-class></servlet>
                </web-app>
                """);
        assertThat(web.getServlets()).containsKey("late");
        assertThat(web.getServlets().get("late").getMappings()).containsExactly("/late");
        assertThat(web.getServlets().get("late").getClassName()).isEqualTo("demo.Late");
    }

    @Test
    void rejectsDoctypeAndExternalEntities() throws Exception {
        Path secret = tempDir.resolve("secret.txt");
        Files.writeString(secret, "TOP-SECRET-DATA");
        String xxe = """
                <?xml version="1.0"?>
                <!DOCTYPE web-app [<!ENTITY xxe SYSTEM "file://%s">]>
                <web-app><display-name>&xxe;</display-name></web-app>
                """.formatted(secret.toAbsolutePath());

        assertThatThrownBy(() -> parse(xxe)).isInstanceOf(DeployException.class);
    }

    @Test
    void rejectsBillionLaughsEntityExpansion() {
        String bombs = """
                <?xml version="1.0"?>
                <!DOCTYPE lolz [
                  <!ENTITY lol "lol">
                  <!ENTITY lol1 "&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;">
                  <!ENTITY lol2 "&lol1;&lol1;&lol1;&lol1;&lol1;&lol1;&lol1;&lol1;&lol1;&lol1;">
                ]>
                <web-app><display-name>&lol2;</display-name></web-app>
                """;
        assertThatThrownBy(() -> parse(bombs)).isInstanceOf(DeployException.class);
    }

    @Test
    void rejectsMalformedXml() {
        assertThatThrownBy(() -> parse("<web-app><servlet>")).isInstanceOf(DeployException.class);
    }
}
