package com.openweb.owc.demos.struts;

import org.apache.struts2.ServletActionContext;
import org.apache.struts2.interceptor.parameter.StrutsParameter;

/**
 * Apache Struts 7 演示：dispatcher 结果转发到 JSP（struts-hello.jsp）。
 * {@code GET /hello?name=...} → 设置 request 属性 → forward → JSP 渲染。
 */
public class PageAction {

    private String name = "world";

    public String getName() {
        return name;
    }

    @StrutsParameter
    public void setName(String name) {
        if (name != null && !name.isEmpty()) {
            this.name = name;
        }
    }

    public String execute() {
        var req = ServletActionContext.getRequest();
        req.setAttribute("message", "Hello, " + name + " from Apache Struts 2 (JSP result)");
        req.setAttribute("name", name);
        req.setAttribute("from", "struts2-dispatcher-result");
        return "success";
    }
}
