package owctest.web;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;

/** 测试用：统计每个 Context 实际创建的 session 数（按 contextPath）。 */
public class InitSessionCountListener implements HttpSessionListener {

    private static final Map<String, AtomicInteger> CREATED = new ConcurrentHashMap<>();

    public static int created(String contextPath) {
        AtomicInteger count = CREATED.get(contextPath);
        return count == null ? 0 : count.get();
    }

    public static void reset(String contextPath) {
        CREATED.remove(contextPath);
    }

    @Override
    public void sessionCreated(HttpSessionEvent se) {
        String contextPath = se.getSession().getServletContext().getContextPath();
        CREATED.computeIfAbsent(contextPath, k -> new AtomicInteger()).incrementAndGet();
    }
}
