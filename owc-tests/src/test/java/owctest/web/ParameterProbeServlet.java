package owctest.web;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用：回显 {@code getParameterMap()}（排序、含每个参数的值数组 + 总数），用于验证
 * {@code maxParameterCount} 超限忽略语义（Tomcat 10.1 对齐加固，2026-12-25）。
 */
public class ParameterProbeServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        handle(req, resp);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        handle(req, resp);
    }

    private void handle(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        PrintWriter w = resp.getWriter();
        if ("/ok".equals(req.getServletPath())) {
            w.write("ok");
            return;
        }
        Map<String, String[]> map = new TreeMap<>(req.getParameterMap());
        int total = 0;
        for (String[] values : map.values()) {
            total += values.length;
        }
        w.print("count=" + total + "\n");
        for (Map.Entry<String, String[]> e : map.entrySet()) {
            w.print(e.getKey() + "=" + Arrays.toString(e.getValue()) + "\n");
        }
    }
}
