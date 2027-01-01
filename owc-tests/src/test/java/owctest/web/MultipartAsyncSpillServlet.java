package owctest.web;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;

/**
 * 测试用：异步处理 multipart（2026-12-26）。{@code startAsync()} 后延迟 250ms 才读取 Part：
 * 验证异步处理期间 {@code fileSizeThreshold} 落盘的临时文件仍然可用（{@code duringSpill > 0} 且内容正确），
 * 并且只有异步 complete、请求真正结束后才被清理。
 */
public class MultipartAsyncSpillServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) {
        resp.setContentType("text/plain;charset=UTF-8");
        String dir = getInitParameter("spillDir");
        AsyncContext ctx = req.startAsync();
        ctx.start(() -> {
            String out;
            try {
                Thread.sleep(250);
                Part file = req.getPart("file");
                String content;
                try (InputStream in = file.getInputStream()) {
                    content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                out = "param=" + req.getParameter("title")
                        + "\nduringSpill=" + MultipartSpillServlet.spillFiles(dir).size()
                        + "\nsize=" + file.getSize()
                        + "\ncontent=" + content;
            } catch (Exception e) {
                out = "ERROR:" + e.getClass().getSimpleName() + ":" + e.getMessage();
            }
            try {
                resp.getWriter().write(out);
            } catch (IOException ignored) {
                // 响应写入失败时仍完成异步请求，避免挂起
            } finally {
                ctx.complete();
            }
        });
    }
}
