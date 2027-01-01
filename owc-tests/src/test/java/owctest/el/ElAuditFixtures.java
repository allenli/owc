package owctest.el;

import java.util.ListResourceBundle;

/** EL 集成审计测试夹具（测试源码，父加载器/编译期可见，不进发行包）。 */
public final class ElAuditFixtures {

    private ElAuditFixtures() {
    }

    /** 普通 JavaBean：EL BeanELResolver 属性/方法调用目标。 */
    public static final class Person {
        private final String name;
        private final int age;

        public Person(String name, int age) {
            this.name = name;
            this.age = age;
        }

        public String getName() {
            return name;
        }

        public int getAge() {
            return age;
        }

        public String greet(String who) {
            return "hi " + who + " from " + name;
        }
    }

    /** TLD <function> 目标（public static）。 */
    public static String shout(String s) {
        return s == null ? "!" : s.toUpperCase() + "!";
    }

    /** EL 5.0 静态字段访问 / 页面 import 夹具：{@code ${ElAuditFixtures.GREETING}} → hello-static。 */
    public static final String GREETING = "hello-static";

    /** ResourceBundleELResolver 目标：${bundle.greeting} → hello-from-bundle。 */
    public static final class AuditBundle extends ListResourceBundle {
        @Override
        protected Object[][] getContents() {
            return new Object[][] {
                    {"greeting", "hello-from-bundle"},
                    {"nested", "nested-value"}
            };
        }
    }
}
