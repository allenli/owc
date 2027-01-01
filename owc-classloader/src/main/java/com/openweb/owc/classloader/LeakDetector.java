package com.openweb.owc.classloader;

import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Enumeration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 类加载器泄漏防护（应用卸载时同步调用；{@code HostDeployer} 亦按
 * {@code owc.leakDetectIntervalMs}（默认 60s）周期调用）。
 *
 * <p>清理 JDBC 驱动注册、ThreadLocal 残留（JDK 允许反射时生效），并提供
 * WeakReference 回收校验用于泄漏测试。</p>
 */
public final class LeakDetector {

    private static final Logger LOG = LoggerFactory.getLogger(LeakDetector.class);

    private LeakDetector() {
    }

    /** 一次 cleanup 的统计（周期泄漏检测日志/指标用）。 */
    public record CleanupReport(int driversDeregistered, int threadLocalsCleared) {
        public int total() {
            return driversDeregistered + threadLocalsCleared;
        }
    }

    /** 统一清理入口（卸载/停止时调用）。 */
    public static void cleanup(ClassLoader webappClassLoader) {
        cleanupWithReport(webappClassLoader);
    }

    /**
     * 统一清理入口并返回清理统计（周期泄漏检测用；{@code null} → 全 0）。
     *
     * <p>与 {@link #cleanup(ClassLoader)} 行为一致，只是把清理到的 JDBC 驱动数 / ThreadLocal 条目数
     * 返回给调用方（用于 WARN 日志与指标）。</p>
     */
    public static CleanupReport cleanupWithReport(ClassLoader webappClassLoader) {
        if (webappClassLoader == null) {
            return new CleanupReport(0, 0);
        }
        int drivers = deregisterJdbcDrivers(webappClassLoader);
        int locals = clearThreadLocalReferences(webappClassLoader);
        return new CleanupReport(drivers, locals);
    }

    /**
     * 注销由 webapp 类加载器加载的 JDBC Driver。
     *
     * <p>JDK 9+ 的 {@link DriverManager#getDrivers()} / {@link DriverManager#deregisterDriver(Driver)}
     * 按「调用者类加载器」过滤（{@code @CallerSensitive}），而不是 TCCL。因此先把
     * {@link JdbcLeakPrevention} 定义在 webapp 类加载器的子加载器中（能看见 webapp 驱动）再调用；
     * 这样容器进程（JDK 21）也能真正注销应用泄漏的驱动。helper 不可用时回退旧 TCCL 逻辑。</p>
     *
     * @return 注销的驱动数量
     */
    public static int deregisterJdbcDrivers(ClassLoader webappClassLoader) {
        if (webappClassLoader == null) {
            return 0;
        }
        int count = deregisterViaWebappCaller(webappClassLoader);
        if (count >= 0) {
            return count;
        }
        // 回退（旧 JDK 或 helper 不可用）：TCCL 方式
        count = 0;
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try {
            Thread.currentThread().setContextClassLoader(webappClassLoader);
            Enumeration<Driver> drivers = DriverManager.getDrivers();
            while (drivers.hasMoreElements()) {
                Driver driver = drivers.nextElement();
                if (driver.getClass().getClassLoader() == webappClassLoader) {
                    try {
                        DriverManager.deregisterDriver(driver);
                        count++;
                    } catch (SQLException e) {
                        LOG.warn("Failed to deregister JDBC driver {}: {}", driver.getClass().getName(), e.toString());
                    }
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
        return count;
    }

    /** 在 webapp 子加载器中定义并调用 {@link JdbcLeakPrevention}；失败返回 -1（触发回退）。 */
    private static int deregisterViaWebappCaller(ClassLoader webappClassLoader) {
        try {
            ClassLoader callerLoader = new WebappCallerClassLoader(webappClassLoader);
            Class<?> helper = Class.forName(
                    "com.openweb.owc.classloader.JdbcLeakPrevention", true, callerLoader);
            Method method = helper.getMethod("deregisterWebappDrivers", ClassLoader.class);
            Object result = method.invoke(null, webappClassLoader);
            return result instanceof Integer i ? i : -1;
        } catch (Throwable t) {
            LOG.debug("Webapp-caller JDBC cleanup unavailable ({}); falling back to TCCL scan", t.toString());
            return -1;
        }
    }

    /**
     * webapp 类加载器的子加载器：只自行定义 {@code JdbcLeakPrevention}（不委托父加载器），
     * 其余类一律委托 webapp 类加载器 → DriverManager 的调用者可见 webapp 驱动。
     */
    private static final class WebappCallerClassLoader extends ClassLoader {
        private static final String HELPER = "com.openweb.owc.classloader.JdbcLeakPrevention";

        WebappCallerClassLoader(ClassLoader webappClassLoader) {
            super(webappClassLoader);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (HELPER.equals(name)) {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null) {
                        byte[] bytes = helperBytes();
                        if (bytes == null) {
                            throw new ClassNotFoundException(name);
                        }
                        loaded = defineClass(name, bytes, 0, bytes.length);
                    }
                    if (resolve) {
                        resolveClass(loaded);
                    }
                    return loaded;
                }
            }
            return super.loadClass(name, resolve);
        }

        private static byte[] helperBytes() {
            try (InputStream in = LeakDetector.class.getResourceAsStream("JdbcLeakPrevention.class")) {
                return in == null ? null : in.readAllBytes();
            } catch (IOException e) {
                return null;
            }
        }
    }

    /**
     * 清理线程 ThreadLocal 中由 webapp 类加载器加载的键（best-effort：JVM 未开放 java.lang 时跳过）。
     *
     * @return 清理的条目数
     */
    public static int clearThreadLocalReferences(ClassLoader webappClassLoader) {
        int cleared = 0;
        try {
            Field threadLocalsField = Thread.class.getDeclaredField("threadLocals");
            threadLocalsField.setAccessible(true);
            Field inheritableField = null;
            try {
                inheritableField = Thread.class.getDeclaredField("inheritableThreadLocals");
                inheritableField.setAccessible(true);
            } catch (NoSuchFieldException ignored) {
                // 忽略
            }
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                cleared += clearMap(threadLocalsField.get(thread), webappClassLoader);
                if (inheritableField != null) {
                    cleared += clearMap(inheritableField.get(thread), webappClassLoader);
                }
            }
        } catch (Throwable t) {
            LOG.debug("ThreadLocal cleanup unavailable on this JVM: {}", t.toString());
        }
        return cleared;
    }

    private static int clearMap(Object threadLocalMap, ClassLoader webappClassLoader) throws Exception {
        if (threadLocalMap == null) {
            return 0;
        }
        int cleared = 0;
        Field tableField = threadLocalMap.getClass().getDeclaredField("table");
        tableField.setAccessible(true);
        Object[] table = (Object[]) tableField.get(threadLocalMap);
        if (table == null) {
            return 0;
        }
        for (Object entry : table) {
            if (entry == null) {
                continue;
            }
            Field referentField = entry.getClass().getDeclaredField("referent");
            referentField.setAccessible(true);
            Object key = referentField.get(entry);
            if (key instanceof ThreadLocal<?> threadLocal
                    && threadLocal.getClass().getClassLoader() == webappClassLoader) {
                Field valueField = entry.getClass().getDeclaredField("value");
                valueField.setAccessible(true);
                valueField.set(entry, null);
                cleared++;
            }
        }
        return cleared;
    }

    /**
     * 轮询 GC 验证引用是否已回收（泄漏测试用）。
     */
    public static boolean isGarbageCollected(WeakReference<?> reference, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (reference.get() == null) {
                return true;
            }
            System.gc();
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return reference.get() == null;
    }
}
