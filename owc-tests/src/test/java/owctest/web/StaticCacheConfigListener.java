package owctest.web;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;

/**
 * 测试用：把 web.xml 的 context-param（{@code owc.cache.*}）转成 ServletContext 属性
 * （{@code com.openweb.owc.servlet.*}），验证静态资源缓存的「ServletContext 属性优先于 init-param」配置路径。
 */
public class StaticCacheConfigListener implements ServletContextListener {

    @Override
    public void contextInitialized(ServletContextEvent sce) {
        ServletContext c = sce.getServletContext();
        forward(c, "owc.cache.cachingAllowed", "com.openweb.owc.servlet.cachingAllowed");
        forward(c, "owc.cache.cacheMaxSize", "com.openweb.owc.servlet.cacheMaxSize");
        forward(c, "owc.cache.cacheTtl", "com.openweb.owc.servlet.cacheTtl");
        forward(c, "owc.cache.cacheObjectMaxSize", "com.openweb.owc.servlet.cacheObjectMaxSize");
    }

    private static void forward(ServletContext c, String from, String to) {
        String v = c.getInitParameter(from);
        if (v != null) {
            c.setAttribute(to, v);
        }
    }

    @Override
    public void contextDestroyed(ServletContextEvent sce) {
        // no-op
    }
}
