package com.openweb.owc.jsp.taglib;

/**
 * web.xml {@code <jsp-config><taglib>} 的映射项（taglib-uri → taglib-location）。
 *
 * <p>由 {@code owc-deployer} 的 WebXml 模型转换后传给 JspServlet（owc-jsp 不依赖 owc-deployer）。</p>
 */
public record TaglibMapping(String uri, String location) {
}
