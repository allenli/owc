package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 测试用：{@code @RolesAllowed({})} —— 空角色列表按最严格解释为拒绝所有（等同 @DenyAll）。 */
@RolesAllowed({})
public class RolesAllowedEmptyServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        RolesAllowedProbeServlet.writeState(req, resp, "empty");
    }
}
