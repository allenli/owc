package com.openweb.owc.container;

import java.util.List;

import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.session.SessionManager;

/**
 * Web 应用（Servlet 上下文）容器。
 */
public interface Context extends Container {

    /** Context 路径（"" 表示根上下文，"/app" 表示子上下文）。 */
    String path();

    ApplicationContextImpl servletContext();

    SessionManager sessionManager();

    List<String> welcomeFiles();
}
