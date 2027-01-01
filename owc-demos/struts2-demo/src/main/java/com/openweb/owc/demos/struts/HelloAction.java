package com.openweb.owc.demos.struts;

import java.time.Instant;
import org.apache.struts2.interceptor.parameter.StrutsParameter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Apache Struts 7 演示：纯 POJO Action（不继承 ActionSupport）。
 * {@code GET /api/hello?name=...} → success → json 结果（root=payload）。
 */
public class HelloAction {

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

    /** json 结果序列化的根对象（struts.xml: {@code <param name="root">payload</param>}）。 */
    public Map<String, Object> getPayload() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", "Hello, " + name + " from Apache Struts 2");
        body.put("framework", "Apache Struts 2 (struts2-core 7.5.1 + struts2-json-plugin)");
        body.put("name", name);
        body.put("time", Instant.now().toString());
        body.put("action", "HelloAction#execute");
        return body;
    }

    public String execute() {
        return "success";
    }
}
