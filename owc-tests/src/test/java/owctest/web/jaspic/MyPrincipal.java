package owctest.web.jaspic;

import java.io.Serializable;
import java.security.Principal;

/** 自定义 Principal（测试容器是否原样保留 getUserPrincipal() 返回的实例类型）。 */
public final class MyPrincipal implements Principal, Serializable {

    private static final long serialVersionUID = 1L;
    private final String name;

    public MyPrincipal(String name) {
        this.name = name;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public String toString() {
        return "MyPrincipal[" + name + "]";
    }
}
