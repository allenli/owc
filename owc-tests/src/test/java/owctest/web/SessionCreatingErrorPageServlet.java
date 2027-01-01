package owctest.web;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

/**
 * 测试用：404 错误页（模拟 LegacyApp errorChain.jsp 那样的应用错误页——它会调用
 * {@code request.getSession()}）。统计每个 Context 被错误页派发命中的次数。
 */
public class SessionCreatingErrorPageServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;
    private static final Map<String, AtomicInteger> HITS = new ConcurrentHashMap<>();

    public static int hits(String contextPath) {
        AtomicInteger count = HITS.get(contextPath);
        return count == null ? 0 : count.get();
    }

    public static void reset(String contextPath) {
        HITS.remove(contextPath);
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String contextPath = getServletContext().getContextPath();
        HITS.computeIfAbsent(contextPath, k -> new AtomicInteger()).incrementAndGet();
        HttpSession session = req.getSession(true);
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("errorPage=session"
                + ";contextPath=" + contextPath
                + ";dispatcherType=" + req.getDispatcherType()
                + ";isError=" + (req.getDispatcherType() == DispatcherType.ERROR)
                + ";errorStatus=" + req.getAttribute(RequestDispatcher.ERROR_STATUS_CODE)
                + ";errorRequestURI=" + req.getAttribute(RequestDispatcher.ERROR_REQUEST_URI)
                + ";session=" + (session != null) + "\n");
    }
}
