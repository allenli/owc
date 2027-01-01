package owctest.web;

import java.io.IOException;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用：不主动创建 session 的 500 错误页——容器错误页派发本身不得产生 session
 * （{@code request.getSession(false)} 必须为 null，响应不得出现 Set-Cookie: JSESSIONID）。
 */
public class PlainErrorPageServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        boolean existing = req.getSession(false) != null;
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("errorPage=plain"
                + ";contextPath=" + getServletContext().getContextPath()
                + ";dispatcherType=" + req.getDispatcherType()
                + ";isError=" + (req.getDispatcherType() == DispatcherType.ERROR)
                + ";errorStatus=" + req.getAttribute(RequestDispatcher.ERROR_STATUS_CODE)
                + ";errorRequestURI=" + req.getAttribute(RequestDispatcher.ERROR_REQUEST_URI)
                + ";sessionExisting=" + existing + "\n");
    }
}
