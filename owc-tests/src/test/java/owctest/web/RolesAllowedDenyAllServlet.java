package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.DenyAll;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 测试用：类级 {@code @DenyAll} → 无论是否认证一律 403。 */
@DenyAll
public class RolesAllowedDenyAllServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        RolesAllowedProbeServlet.writeState(req, resp, "denyall-class");
    }
}
