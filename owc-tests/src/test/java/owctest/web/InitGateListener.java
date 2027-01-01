package owctest.web;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;

/**
 * 测试用：在 {@code contextInitialized} 中卡住（模拟 context 初始化慢/失败窗口）。
 * 测试线程等 {@link #isEntered} 后发送请求；{@link #release} 放行；{@code initGate.fail=true} → 初始化失败。
 */
public class InitGateListener implements ServletContextListener {

    private static final Map<String, CountDownLatch> ENTERED = new ConcurrentHashMap<>();
    private static final Map<String, CountDownLatch> RELEASE = new ConcurrentHashMap<>();

    public static boolean isEntered(String contextPath) {
        CountDownLatch latch = ENTERED.get(contextPath);
        return latch != null && latch.getCount() == 0;
    }

    public static void release(String contextPath) {
        RELEASE.computeIfAbsent(contextPath, k -> new CountDownLatch(1)).countDown();
    }

    public static void reset(String contextPath) {
        ENTERED.remove(contextPath);
        RELEASE.remove(contextPath);
    }

    @Override
    public void contextInitialized(ServletContextEvent sce) {
        ServletContext sc = sce.getServletContext();
        String contextPath = sc.getContextPath();
        ENTERED.computeIfAbsent(contextPath, k -> new CountDownLatch(1)).countDown();
        try {
            RELEASE.computeIfAbsent(contextPath, k -> new CountDownLatch(1)).await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if ("true".equalsIgnoreCase(sc.getInitParameter("initGate.fail"))) {
            throw new IllegalStateException("init gate failure for " + contextPath);
        }
    }

    @Override
    public void contextDestroyed(ServletContextEvent sce) {
    }
}
