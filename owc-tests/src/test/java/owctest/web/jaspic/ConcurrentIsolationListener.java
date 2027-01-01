package owctest.web.jaspic;

import jakarta.security.auth.message.config.AuthConfigFactory;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;

/** 注册 {@link ConcurrentIsolationSam} 的测试 listener。 */
public class ConcurrentIsolationListener implements ServletContextListener {
    @Override
    public void contextInitialized(ServletContextEvent sce) {
        AuthConfigFactory.getFactory().registerServerAuthModule(new ConcurrentIsolationSam(), sce.getServletContext());
    }
}
