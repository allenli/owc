package owctest.web;

import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;

/**
 * 回归夹具：经 TLD {@code <listener>}（非 web.xml/web-fragment/@WebListener）注册的监听器。
 * 其 contextInitialized 中调用程序化配置方法必须抛 UnsupportedOperationException（Servlet 6.0 §4.4）。
 */
public class R6TldListener implements ServletContextListener {
    public static final AtomicReference<String> RESULT = new AtomicReference<>("");

    @Override
    public void contextInitialized(ServletContextEvent sce) {
        try {
            sce.getServletContext().setSessionTimeout(2);
            RESULT.set("allowed");
        } catch (UnsupportedOperationException e) {
            RESULT.set("uoe");
        }
    }

    @Override
    public void contextDestroyed(ServletContextEvent sce) {
    }
}
