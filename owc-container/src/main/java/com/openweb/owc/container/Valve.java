package com.openweb.owc.container;

import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;

/**
 * 容器级责任链节点（Pipeline/Valve）。与 Servlet Filter 分层：Valve 处理容器路由/错误边界。
 */
public interface Valve {

    Valve next();

    void setNext(Valve valve);

    void invoke(RequestImpl request, ResponseImpl response) throws Exception;
}
