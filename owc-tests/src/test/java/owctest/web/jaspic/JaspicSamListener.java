package owctest.web.jaspic;

import jakarta.security.auth.message.config.AuthConfigFactory;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;

/** 对齐 TCK SamAutoRegistrationListener：contextInitialized 用 AuthConfigFactory.registerServerAuthModule 注册 SAM。 */
public class JaspicSamListener implements ServletContextListener {

    @Override
    public void contextInitialized(ServletContextEvent sce) {
        AuthConfigFactory.getFactory().registerServerAuthModule(new JaspicTestSam(), sce.getServletContext());
    }
}
