package owctest.web;

import java.io.IOException;
import java.util.Collection;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;

/**
 * 2026-12-26 P2 审查 F2 回归探针：在读取 body 之前先调 {@code getContentLengthLong()/getContentLength()}，
 * 验证 chunked 流式 multipart 不被整包物化（应返回 -1，随后 getParts() 仍可流式解析）。
 */
public class MultipartContentLengthProbeServlet extends HttpServlet {

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        long clLong = req.getContentLengthLong();
        int clInt = req.getContentLength();
        Collection<Part> parts = req.getParts();
        long clLongAfter = req.getContentLengthLong();
        StringBuilder sb = new StringBuilder();
        sb.append("clLong=").append(clLong).append("|clInt=").append(clInt)
                .append("|clLongAfter=").append(clLongAfter).append("|parts=").append(parts.size());
        for (Part p : parts) {
            sb.append("|").append(p.getName()).append("=").append(p.getSize());
        }
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write(sb.toString());
    }
}
