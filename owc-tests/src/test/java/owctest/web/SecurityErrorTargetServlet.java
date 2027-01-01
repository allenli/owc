package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用（2026-12-26 第三轮 M-1：error-page 派发目标的 JSR-250 重算）：类级 {@code @RolesAllowed("admin")}。
 *
 * <p>被 error-page 派发调用时把状态改回 200（以便断言「已认证且具角色才 200」）并输出错误派发上下文；
 * 正常请求到达（直接 GET 映射路径）同样输出标记（初始 REQUEST 也会按 @RolesAllowed 判定）。</p>
 */
@RolesAllowed("admin")
public class SecurityErrorTargetServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setStatus(200);
        resp.setContentType("text/plain;charset=UTF-8");
        StringBuilder sb = new StringBuilder();
        sb.append("tag=error-target\n");
        sb.append("dispatcherType=").append(req.getDispatcherType()).append('\n');
        sb.append("remoteUser=").append(req.getRemoteUser()).append('\n');
        sb.append("authType=").append(req.getAuthType()).append('\n');
        sb.append("isAdmin=").append(req.isUserInRole("admin")).append('\n');
        sb.append("errorStatus=").append(req.getAttribute(RequestDispatcher.ERROR_STATUS_CODE)).append('\n');
        sb.append("errorURI=").append(req.getAttribute(RequestDispatcher.ERROR_REQUEST_URI)).append('\n');
        sb.append("requestURI=").append(req.getRequestURI()).append('\n');
        resp.getWriter().write(sb.toString());
    }
}
