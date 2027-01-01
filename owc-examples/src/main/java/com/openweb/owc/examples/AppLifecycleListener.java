package com.openweb.owc.examples;

import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;

/**
 * 示例监听器：上下文启动/销毁与请求进入/退出计数。
 */
public class AppLifecycleListener implements ServletContextListener, ServletRequestListener {

    private final AtomicInteger requests = new AtomicInteger();

    @Override
    public void contextInitialized(ServletContextEvent event) {
        event.getServletContext().setAttribute("example.startup", System.currentTimeMillis());
        event.getServletContext().setAttribute("example.requests", requests);
    }

    @Override
    public void contextDestroyed(ServletContextEvent event) {
        event.getServletContext().removeAttribute("example.requests");
    }

    @Override
    public void requestInitialized(ServletRequestEvent event) {
        requests.incrementAndGet();
    }

    @Override
    public void requestDestroyed(ServletRequestEvent event) {
        // 无操作
    }
}
