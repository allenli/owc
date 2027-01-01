package owctest.web.jaspic;

import java.util.EnumSet;

import jakarta.security.auth.message.config.AuthConfigFactory;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;

/** wrapping 测试：在 contextInitialized 中程序化注册 Filter（同时注册 SAM）。 */
public class JaspicWrappingListener implements ServletContextListener {

    @Override
    public void contextInitialized(ServletContextEvent sce) {
        sce.getServletContext().addFilter("jaspicProgrammaticFilter", JaspicProgrammaticFilter.class)
                .addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), true, "/protected/*");
        AuthConfigFactory.getFactory().registerServerAuthModule(new JaspicTestSam(), sce.getServletContext());
    }
}
