package com.openweb.owc.container;

/**
 * 虚拟主机：持有 Web 应用（Context）集合。
 */
public interface Host extends Container {

    Context addContext(String contextPath, Context context);

    Context findContext(String contextPath);

    Context[] contexts();
}
