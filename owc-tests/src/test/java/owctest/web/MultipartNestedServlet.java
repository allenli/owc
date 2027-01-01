package owctest.web;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;

import com.openweb.owc.servlet.MultipartPart;

/**
 * 测试用：嵌套 multipart/mixed 诊断（2026-12-26，OWC-DESIGN-012 §8）。
 *
 * <p>输出：{@code param=} 顶层表单字段（getParameter）、{@code parts=} 顶层 part 数，以及每个顶层 part
 * 的 name/file/size/contentType/是否嵌套；嵌套 part 经 OWC 扩展 {@link MultipartPart#getNestedParts()}
 * 逐个子 part 输出 name/file/size/contentType/content。</p>
 */
public class MultipartNestedServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("param=").append(req.getParameter("title")).append('\n');
            // 嵌套字段不并入 getParameter（仅顶层 part）——应输出 null
            sb.append("paramNote=").append(req.getParameter("note")).append('\n');
            Collection<Part> parts = req.getParts();
            sb.append("parts=").append(parts.size()).append('\n');
            for (Part p : parts) {
                boolean nested = p instanceof MultipartPart mp && mp.isNestedMultipart();
                sb.append("part:").append(p.getName())
                        .append("|file=").append(p.getSubmittedFileName())
                        .append("|size=").append(p.getSize())
                        .append("|ct=").append(p.getContentType())
                        .append("|nested=").append(nested).append('\n');
                if (p instanceof MultipartPart mp) {
                    for (Part child : mp.getNestedParts()) {
                        sb.append("child:").append(child.getName())
                                .append("|file=").append(child.getSubmittedFileName())
                                .append("|size=").append(child.getSize())
                                .append("|ct=").append(child.getContentType());
                        try (InputStream in = child.getInputStream()) {
                            sb.append("|content=")
                                    .append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                        }
                        sb.append('\n');
                    }
                }
            }
        } catch (Exception e) {
            sb.append("ERROR:").append(e.getClass().getSimpleName()).append(':').append(e.getMessage());
        }
        resp.getWriter().write(sb.toString());
    }
}
