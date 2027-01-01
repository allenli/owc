package owctest.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用：直接经 {@code request.getInputStream()} 读取原始请求体（2026-12-26，OWC-DESIGN-012 §8）。
 * 用于验证 HTTP/1.1 流式请求体下 {@code getInputStream()} 从连接器流增量读取（不物化整包 byte[]）。
 */
public class MultipartRawBodyServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        byte[] body = req.getInputStream().readAllBytes();
        resp.getWriter().write("len=" + body.length + "\ncl=" + req.getContentLengthLong()
                + "\nbody=" + new String(body, StandardCharsets.UTF_8));
    }
}
