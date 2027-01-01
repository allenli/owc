package owctest.web;

import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;

/** 测试用：通过 ServletContext 属性开启跨 Context 访问（`com.openweb.owc.servlet.crossContext=true`）。 */
public class CrossContextAttrListener implements ServletContextListener {

    @Override
    public void contextInitialized(ServletContextEvent sce) {
        sce.getServletContext().setAttribute("com.openweb.owc.servlet.crossContext", "true");
    }

    @Override
    public void contextDestroyed(ServletContextEvent sce) {
    }
}
