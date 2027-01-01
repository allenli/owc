package com.openweb.owc.demos.springmvc;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.ViewResolverRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Spring MVC 7 演示配置：@EnableWebMvc + 组件扫描 + JSP 视图解析（InternalResourceViewResolver）。
 * 由 web.xml 的 DispatcherServlet（AnnotationConfigWebApplicationContext）加载。
 */
@Configuration
@EnableWebMvc
@ComponentScan(basePackages = "com.openweb.owc.demos.springmvc")
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void configureViewResolvers(ViewResolverRegistry registry) {
        registry.jsp("/", ".jsp");
    }
}
