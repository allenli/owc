package com.openweb.owc.demos.springboot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.support.SpringBootServletInitializer;

/**
 * Spring Boot 3.5 WAR 演示：继承 SpringBootServletInitializer（WAR 部署到外部 Servlet 容器 / OWC）。
 *
 * <p>Spring Boot 的 SpringServletContainerInitializer（spring-web）会在部署时回调
 * {@link #configure(SpringApplicationBuilder)} 启动应用上下文；不内嵌 Tomcat。</p>
 */
@SpringBootApplication
public class Application extends SpringBootServletInitializer {

    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
    }

    @Override
    protected SpringApplicationBuilder configure(SpringApplicationBuilder builder) {
        return builder.sources(Application.class);
    }
}
