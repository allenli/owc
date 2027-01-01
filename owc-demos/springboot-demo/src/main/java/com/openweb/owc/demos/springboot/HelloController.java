package com.openweb.owc.demos.springboot;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.boot.SpringBootVersion;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Spring Boot 3 演示：@RestController JSON 响应。
 * {@code GET /api/hello?name=OWC}、{@code GET /api/hello/OWC}、{@code GET /api/time}、{@code GET /api/info}。
 */
@RestController
@RequestMapping("/api")
public class HelloController {

    @GetMapping("/hello")
    public Map<String, Object> hello(@RequestParam(defaultValue = "world") String name,
                                     HttpServletRequest request) {
        return body(name, request);
    }

    @GetMapping("/hello/{name}")
    public Map<String, Object> helloPath(@PathVariable String name, HttpServletRequest request) {
        return body(name, request);
    }

    @GetMapping("/time")
    public Map<String, Object> time() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("now", Instant.now().toString());
        body.put("framework", "Spring Boot " + SpringBootVersion.getVersion());
        body.put("author", "OpenWeb Container Project");
        return body;
    }

    private Map<String, Object> body(String name, HttpServletRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", "Hello, " + name + " from Spring Boot");
        body.put("framework", "Spring Boot " + SpringBootVersion.getVersion());
        body.put("name", name);
        body.put("contextPath", request.getContextPath());
        body.put("uri", request.getRequestURI());
        body.put("time", Instant.now().toString());
        body.put("author", "OpenWeb Container Project");
        return body;
    }
}
