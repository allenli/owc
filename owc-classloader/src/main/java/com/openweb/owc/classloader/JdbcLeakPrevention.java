package com.openweb.owc.classloader;

import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Enumeration;

/**
 * JDBC 驱动泄漏清理执行器（2026-12-26）。
 *
 * <p>JDK 9+ 的 {@link DriverManager#getDrivers()} / {@link DriverManager#deregisterDriver(Driver)}
 * 是 {@code @CallerSensitive}：按「调用者类加载器」（{@code Reflection.getCallerClass()}）而不是 TCCL
 * 过滤驱动。容器自身类加载器（父加载器）看不到由 {@link WebappClassLoader} 加载的应用驱动，因此
 * {@link LeakDetector} 用 webapp 类加载器的子加载器定义本类并调用，使 DriverManager 的调用者
 * 对 webapp 驱动可见，从而真正注销泄漏的驱动。</p>
 *
 * <p>本类不应由容器类加载器直接调用（那样调用者仍是容器加载器）；仅由 {@link LeakDetector} 在
 * 独立子加载器中定义后反射调用。</p>
 */
public final class JdbcLeakPrevention {

    private JdbcLeakPrevention() {
    }

    /**
     * 注销由 {@code webappClassLoader}（或其子加载器）加载的 JDBC 驱动。
     *
     * @return 注销的驱动数量
     */
    public static int deregisterWebappDrivers(ClassLoader webappClassLoader) {
        int count = 0;
        if (webappClassLoader == null) {
            return 0;
        }
        Enumeration<Driver> drivers = DriverManager.getDrivers();
        while (drivers.hasMoreElements()) {
            Driver driver = drivers.nextElement();
            if (!isWebappDriver(driver, webappClassLoader)) {
                continue;
            }
            try {
                DriverManager.deregisterDriver(driver);
                count++;
            } catch (SQLException e) {
                // 单个驱动注销失败不影响其余：由调用方汇总（LeakDetector 会记 WARN）
            }
        }
        return count;
    }

    private static boolean isWebappDriver(Driver driver, ClassLoader webappClassLoader) {
        ClassLoader cl = driver.getClass().getClassLoader();
        while (cl != null) {
            if (cl == webappClassLoader) {
                return true;
            }
            cl = cl.getParent();
        }
        return false;
    }
}
