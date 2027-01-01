package owctest.web;

import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;

/** 测试用：通过 ServletContext 属性把请求参数上限设为 2（`com.openweb.owc.servlet.maxParameterCount`）。 */
public class ParameterLimitAttrListener implements ServletContextListener {

    @Override
    public void contextInitialized(ServletContextEvent sce) {
        sce.getServletContext().setAttribute("com.openweb.owc.servlet.maxParameterCount", "2");
    }

    @Override
    public void contextDestroyed(ServletContextEvent sce) {
    }
}
