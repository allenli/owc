package owctest.web;

import java.io.IOException;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;

/** 测试用：Part.write / delete —— 把上传文件写到 MultipartConfigElement.location 下，并按 del=1 删除。 */
public class MultipartWriteServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        try {
            Part file = req.getPart("file");
            if (file == null) {
                resp.getWriter().write("no-file");
                return;
            }
            file.write("written.txt");
            String del = req.getParameter("del");
            if ("1".equals(del)) {
                file.delete();
            }
            resp.getWriter().write("written=" + file.getSize() + ";del=" + del + ";name=" + file.getSubmittedFileName());
        } catch (Exception e) {
            resp.getWriter().write("ERROR:" + e.getClass().getSimpleName() + ":" + e.getMessage());
        }
    }
}
