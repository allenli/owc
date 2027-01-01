package owctest.web;

import jakarta.servlet.annotation.MultipartConfig;
import jakarta.servlet.annotation.WebServlet;

/** 测试用：@WebServlet + @MultipartConfig 注解（扫描 → ServletDef.multipartConfig → 注册）。 */
@WebServlet("/annotated")
@MultipartConfig(location = "", maxFileSize = 8, maxRequestSize = 400, fileSizeThreshold = 0)
public class AnnotatedMultipartServlet extends MultipartEchoServlet {

    private static final long serialVersionUID = 1L;
}
