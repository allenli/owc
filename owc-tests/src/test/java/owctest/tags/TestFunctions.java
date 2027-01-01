package owctest.tags;

/**
 * OWC JSP taglib 集成测试用的 EL 函数（TLD &lt;function&gt; 的 function-class）。
 */
public final class TestFunctions {

    private TestFunctions() {
    }

    public static String shout(String s) {
        return s == null ? "" : s.toUpperCase() + "!";
    }

    public static int add(int a, int b) {
        return a + b;
    }

    public static String wrap(String s, String prefix, String suffix) {
        return prefix + s + suffix;
    }
}
