package owctest.web.jaspic;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

/** SAM 包装的 request：始终暴露 isWrapped=true（对齐 TCK wrapping）。 */
public final class JaspicWrappingRequest extends HttpServletRequestWrapper {

    public JaspicWrappingRequest(HttpServletRequest request) {
        super(request);
    }

    @Override
    public Object getAttribute(String name) {
        if ("isWrapped".equals(name)) {
            return Boolean.TRUE;
        }
        return super.getAttribute(name);
    }
}
