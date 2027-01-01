package owctest.web;

import java.io.IOException;
import java.security.Principal;
import java.security.cert.X509Certificate;

import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用（2026-12-26 CLIENT-CERT + run-as）：回显认证身份、run-as 视图（principal/remoteUser/roles）与
 * TLS 客户端证书请求属性 {@code jakarta.servlet.request.X509Certificate}。
 */
public class ClientCertProbeServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        handle(req, resp);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        handle(req, resp);
    }

    private void handle(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        resp.setContentType("text/plain;charset=UTF-8");
        if ("forward".equals(req.getParameter("action")) && req.getAttribute("outerRemoteUser") == null) {
            // 嵌套派发：外层 Servlet 有 run-as，转发目标（/public/* 无 run-as）应恢复原始身份；
            // 把外层视图写进请求属性，由目标 Servlet 回显（证明外层确实以 run-as 身份运行）。
            req.setAttribute("outerRemoteUser", String.valueOf(req.getRemoteUser()));
            req.setAttribute("outerIsAdmin", String.valueOf(req.isUserInRole("admin")));
            req.getRequestDispatcher("/public/who").forward(req, resp);
            return;
        }
        StringBuilder sb = new StringBuilder();
        Principal p = req.getUserPrincipal();
        sb.append("authType=").append(req.getAuthType()).append('\n');
        sb.append("remoteUser=").append(req.getRemoteUser()).append('\n');
        sb.append("principal=").append(p == null ? "<null>" : p.getName()).append('\n');
        sb.append("isAdmin=").append(req.isUserInRole("admin")).append('\n');
        sb.append("isUser=").append(req.isUserInRole("user")).append('\n');
        sb.append("isManager=").append(req.isUserInRole("manager")).append('\n');
        sb.append("isStar=").append(req.isUserInRole("*")).append('\n');
        sb.append("isDoubleStar=").append(req.isUserInRole("**")).append('\n');
        Object attr = req.getAttribute("jakarta.servlet.request.X509Certificate");
        sb.append("certAttr=").append(attr == null ? "absent" : "present").append('\n');
        X509Certificate[] certs = attr instanceof X509Certificate[] c ? c : null;
        sb.append("certCount=").append(certs == null ? 0 : certs.length).append('\n');
        sb.append("certCn=").append(certs == null || certs.length == 0 ? "<none>" : commonName(certs[0])).append('\n');
        sb.append("outerRemoteUser=").append(req.getAttribute("outerRemoteUser")).append('\n');
        sb.append("outerIsAdmin=").append(req.getAttribute("outerIsAdmin")).append('\n');
        sb.append("errorStatus=").append(req.getAttribute(RequestDispatcher.ERROR_STATUS_CODE)).append('\n');
        sb.append("uri=").append(req.getRequestURI()).append('\n');
        resp.getWriter().write(sb.toString());
    }

    private static String commonName(X509Certificate cert) {
        try {
            LdapName name = new LdapName(cert.getSubjectX500Principal().getName());
            for (Rdn rdn : name.getRdns()) {
                if ("CN".equalsIgnoreCase(rdn.getType())) {
                    return String.valueOf(rdn.getValue());
                }
            }
        } catch (javax.naming.InvalidNameException | RuntimeException e) {
            return "<parse-error>";
        }
        return "<no-cn>";
    }
}
