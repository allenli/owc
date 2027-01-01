package owctest;

/** TldParserTest 用的 EL 函数目标类（不能放 com.openweb.owc.* —— 那是禁止命名空间）。 */
public final class FnHelper {

    private FnHelper() {
    }

    public static String twice(String s) {
        return s + s;
    }

    public static int sum(int a, int b) {
        return a + b;
    }
}
