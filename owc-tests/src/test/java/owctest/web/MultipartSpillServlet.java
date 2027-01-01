package owctest.web;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;

/**
 * 测试用：fileSizeThreshold 落盘诊断（2026-12-26）。
 *
 * <p>输出：{@code param=} 文本字段（getParameter）、{@code spillCount=} location 下
 * {@code owc_mp_*} 临时文件数量、每个临时文件的大小/POSIX 权限、以及每个 part 的
 * 大小/文件名/经 {@code getInputStream()} 读到的内容。{@code spillDir} 经 servlet init-param 传入。</p>
 */
public class MultipartSpillServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        StringBuilder sb = new StringBuilder();
        try {
            // 先经 getParameter 触发 multipart 解析（文本字段可能来自落盘 part）
            sb.append("param=").append(req.getParameter("title")).append('\n');
            List<Path> spill = spillFiles(getInitParameter("spillDir"));
            sb.append("spillCount=").append(spill.size()).append('\n');
            for (Path p : spill) {
                sb.append("spill:").append(p.getFileName()).append("|size=").append(Files.size(p));
                try {
                    Set<PosixFilePermission> perms = Files.getPosixFilePermissions(p);
                    boolean ownerOnly = perms.size() == 2
                            && perms.contains(PosixFilePermission.OWNER_READ)
                            && perms.contains(PosixFilePermission.OWNER_WRITE);
                    sb.append("|perms=").append(ownerOnly ? "rw-------" : perms.toString());
                } catch (UnsupportedOperationException e) {
                    sb.append("|perms=n/a");
                }
                sb.append('\n');
            }
            for (Part p : req.getParts()) {
                sb.append("part:").append(p.getName()).append("|size=").append(p.getSize());
                if (p.getSubmittedFileName() != null) {
                    try (InputStream in = p.getInputStream()) {
                        sb.append("|content=").append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
                sb.append('\n');
            }
        } catch (Exception e) {
            sb.append("ERROR:").append(e.getClass().getSimpleName()).append(':').append(e.getMessage());
        }
        resp.getWriter().write(sb.toString());
    }

    /** location 目录下的自动落盘临时文件（按名称排序）。 */
    static List<Path> spillFiles(String dir) throws IOException {
        List<Path> out = new ArrayList<>();
        if (dir == null || dir.isEmpty()) {
            return out;
        }
        Path d = Path.of(dir);
        if (!Files.isDirectory(d)) {
            return out;
        }
        try (Stream<Path> s = Files.list(d)) {
            s.filter(p -> p.getFileName().toString().startsWith("owc_mp_")).sorted().forEach(out::add);
        }
        return out;
    }
}
