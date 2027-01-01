package owctest.web.jaspic;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

/** SAM 包装的 response：isWrapped 头始终为 "true"（对齐 TCK wrapping）。 */
public final class JaspicWrappingResponse extends HttpServletResponseWrapper {

    public JaspicWrappingResponse(HttpServletResponse response) {
        super(response);
    }

    @Override
    public String getHeader(String name) {
        if ("isWrapped".equals(name)) {
            return "true";
        }
        return super.getHeader(name);
    }

    @Override
    public void setHeader(String name, String value) {
        if ("isWrapped".equals(name)) {
            super.setHeader(name, "true");
            return;
        }
        super.setHeader(name, value);
    }

    @Override
    public void addHeader(String name, String value) {
        if ("isWrapped".equals(name)) {
            super.addHeader(name, "true");
            return;
        }
        super.addHeader(name, value);
    }
}
