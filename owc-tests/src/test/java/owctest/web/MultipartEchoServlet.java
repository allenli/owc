package owctest.web;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;

/**
 * 测试用：multipart echo —— 输出 title（getParameter）、parts 摘要、getPart(name)、文件内容。
 * 另捕获 ServletException / IllegalStateException 以便断言错误路径。
 */
public class MultipartEchoServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        StringBuilder sb = new StringBuilder();
        try {
            String title = req.getParameter("title");
            sb.append("title=").append(title == null ? "<null>" : title).append('\n');
            Collection<Part> parts = req.getParts();
            sb.append("parts=").append(parts.size()).append('\n');
            for (Part p : parts) {
                sb.append("part:").append(p.getName())
                        .append("|file=").append(p.getSubmittedFileName())
                        .append("|size=").append(p.getSize())
                        .append("|ct=").append(p.getContentType());
                if (p.getSubmittedFileName() != null) {
                    try (InputStream in = p.getInputStream()) {
                        sb.append("|content=").append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
                sb.append('\n');
            }
            Part named = req.getPart("file");
            sb.append("named=").append(named == null ? "<null>" : named.getSubmittedFileName()).append('\n');
            sb.append("missing=").append(req.getPart("no-such-part") == null ? "null" : "found").append('\n');
        } catch (ServletException e) {
            sb.append("SERVLET_EXCEPTION:").append(e.getClass().getSimpleName()).append(':')
                    .append(e.getMessage()).append('\n');
        } catch (IllegalStateException e) {
            sb.append("ILLEGAL_STATE:").append(e.getMessage()).append('\n');
        }
        resp.getWriter().write(sb.toString());
    }
}
