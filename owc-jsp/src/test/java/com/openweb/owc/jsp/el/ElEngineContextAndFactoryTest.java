package com.openweb.owc.jsp.el;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;

import jakarta.el.ELContext;
import jakarta.el.ELResolver;
import jakarta.el.ExpressionFactory;
import jakarta.el.ImportHandler;
import jakarta.el.ValueExpression;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.jsp.JspApplicationContext;
import jakarta.servlet.jsp.JspWriter;
import jakarta.servlet.jsp.PageContext;
import jakarta.servlet.jsp.el.ExpressionEvaluator;
import jakarta.servlet.jsp.el.VariableResolver;

import com.openweb.owc.jsp.runtime.JspFactoryImpl;
import com.openweb.owc.jsp.runtime.TagRuntime;

import org.glassfish.expressly.ExpressionFactoryImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R5 T11 单测：{@link ElEngine} 的 P2-4 上下文复用（按值比较 {@link JspFunctions}）与
 * ExpressionFactory 固定（不受 TCCL ServiceLoader / 系统属性覆盖）。
 */
class ElEngineContextAndFactoryTest {

    @TempDir
    Path tempDir;

    /** 含 META-INF/services/jakarta.el.ExpressionFactory 的“应用自带 EL 实现”替身。 */
    public static final class AlternateFactory extends ExpressionFactoryImpl {
        public AlternateFactory() {
            super();
        }

        @Override
        public <T> T coerceToType(Object obj, Class<T> type) {
            // 最小哨兵：仅 "42" → Integer 返回 -1，用来检测 OWC 的 TagRuntime.coerce 是否误用
            // newInstance() 选中的替身工厂；其余委托 super，避免影响 EL API ELContext.convertToType
            // 的正常求值路径（EL API 的 convertToType 本身仍走 ExpressionFactory.newInstance()）。
            if (type == Integer.class && "42".equals(obj)) {
                return type.cast(Integer.valueOf(-1));
            }
            return super.coerceToType(obj, type);
        }
    }

    // ------------------------------------------------------------------
    // P2-4：同值不同 JspFunctions 实例复用 PageContext 缓存的 JspElContext
    // ------------------------------------------------------------------

    @Test
    void sameValueDifferentFunctionsInstanceReusesPageContextElContextAndKeepsVariableMapper() {
        StubPageContext pc = new StubPageContext();
        String entry = "fn:upper=java.lang.String#toUpperCase()";
        JspFunctions declared = JspFunctions.of(entry);
        JspFunctions equalButDifferent = JspFunctions.of(entry);
        assertThat(equalButDifferent).isNotSameAs(declared).isEqualTo(declared);
        assertThat(equalButDifferent.hashCode()).isEqualTo(declared.hashCode());

        JspElContext cached = new JspElContext(pc, declared);
        pc.el = cached;
        // JSTL deferred c:set / scriptlet 写入 VariableMapper 的自定义变量。
        cached.getVariableMapper().setVariable("alias",
                new ExpressionFactoryImpl().createValueExpression("fromVM", Object.class));

        // 旧实现按引用相等（jc.functions() == f）→ 同值不同实例会新建 context，丢失 VariableMapper。
        ValueExpression dv = ElEngine.valueExpression("#{alias}", pc, equalButDifferent, Object.class);
        Object aliasValue = dv.getValue(pc.getELContext());
        assertThat(aliasValue).isEqualTo("fromVM");
        assertThat(ElEngine.value("${alias}", pc, equalButDifferent)).isEqualTo("fromVM");

        // 函数表值不同 → 仍回退临时上下文（既有边界；不会误用不匹配的函数表）。
        JspFunctions different = JspFunctions.of("other:x=java.lang.Math#max(int,int)");
        assertThat(ElEngine.value("${alias}", pc, different)).isEmpty();
        // 原缓存上下文未被破坏，后续同值调用仍可见变量。
        assertThat(ElEngine.value("${alias}", pc, JspFunctions.of(entry))).isEqualTo("fromVM");

        // R6-C 负缓存语义回归（并入本用例，不新增测试计数）。
        assertImportHandlerNegativeCacheSemantics();
    }

    @Test
    void jspFunctionsEqualityIsByDeclaredEntriesInOrder() {
        JspFunctions a = JspFunctions.of("a:f=java.lang.Math#max(int,int)", "b:g=java.lang.Math#min(int,int)");
        JspFunctions b = JspFunctions.of("a:f=java.lang.Math#max(int,int)", "b:g=java.lang.Math#min(int,int)");
        JspFunctions reordered = JspFunctions.of("b:g=java.lang.Math#min(int,int)", "a:f=java.lang.Math#max(int,int)");
        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(reordered);
        assertThat(JspFunctions.of()).isEqualTo(JspFunctions.EMPTY);
        assertThat(a).isNotEqualTo("not-functions");
    }

    // ------------------------------------------------------------------
    // R6-C：JspImportHandler 负缓存（未解析标识符缓存）语义回归
    // ------------------------------------------------------------------

    /** 负缓存可命中（重复未解析仍为 null），但动态 import 改变配置后旧否定结果不得压制可解析性。 */
    private static void assertImportHandlerNegativeCacheSemantics() {
        JspElContext ctx = new JspElContext(new StubPageContext(), JspFunctions.EMPTY);
        ImportHandler ih = ctx.getImportHandler();

        // 默认只导入 java.lang + JSP 隐含包：HashMap 解析失败会进负缓存；重复查仍为 null。
        assertThat(ih.resolveClass("HashMap")).isNull();
        assertThat(ih.resolveClass("HashMap")).as("第二次命中负缓存，语义仍为未解析").isNull();
        assertThat(ih.resolveClass("Integer")).as("java.lang 默认导入不受负缓存影响").isEqualTo(Integer.class);
        assertThat(ih.resolveClass("NoSuchTypeForNegativeCacheProbe")).isNull();

        // 运行期 importPackage 改变导入配置（configKey）→ 旧否定结果不得压制新导入。
        ih.importPackage("java.util");
        assertThat(ih.resolveClass("HashMap")).isEqualTo(HashMap.class);
        assertThat(ih.resolveClass("ArrayList")).isEqualTo(java.util.ArrayList.class);

        // 运行期 importClass 同样必须让相关名字可解析。
        assertThat(ih.resolveClass("AtomicLong")).isNull();
        ih.importClass("java.util.concurrent.atomic.AtomicLong");
        assertThat(ih.resolveClass("AtomicLong")).isEqualTo(java.util.concurrent.atomic.AtomicLong.class);
    }

    // ------------------------------------------------------------------
    // JSP 3.1：addELResolver 在首个请求后必须抛 IllegalStateException（即使此前从未创建 JspApplicationContext）
    // ------------------------------------------------------------------

    @Test
    void addElResolverAfterFirstRequestThrowsEvenWhenJspApplicationContextWasCreatedLazily() {
        ELResolver resolver = new ELResolver() {
            @Override
            public Object getValue(ELContext context, Object base, Object property) {
                return null;
            }

            @Override
            public Class<?> getType(ELContext context, Object base, Object property) {
                return null;
            }

            @Override
            public void setValue(ELContext context, Object base, Object property, Object value) {
            }

            @Override
            public boolean isReadOnly(ELContext context, Object base, Object property) {
                return true;
            }

            @Override
            public Class<?> getCommonPropertyType(ELContext context, Object base) {
                return null;
            }
        };

        // 首请求前登记：允许。
        ServletContext before = servletContextStub();
        JspApplicationContext jacBefore = new JspFactoryImpl().getJspApplicationContext(before);
        jacBefore.addELResolver(resolver);

        // 典型顺序：应用从未调用 getJspApplicationContext()，首个请求由 JspServlet 标记已初始化，
        // 之后才调用 getJspApplicationContext().addELResolver(...) → 必须 ISE（不能新建未标记实例放行）。
        ServletContext after = servletContextStub();
        JspFactoryImpl.markApplicationContextInitialized(after);
        JspApplicationContext jacAfter = new JspFactoryImpl().getJspApplicationContext(after);
        assertThatThrownBy(() -> jacAfter.addELResolver(resolver))
                .isInstanceOf(IllegalStateException.class);

        // 已存在的 JspApplicationContext：mark 之后再登记也必须 ISE。
        JspFactoryImpl.markApplicationContextInitialized(before);
        assertThatThrownBy(() -> jacBefore.addELResolver(resolver))
                .isInstanceOf(IllegalStateException.class);
    }

    // ------------------------------------------------------------------
    // T11：ExpressionFactory 固定为容器自带 Expressly，不受应用 TCCL/SPI/系统属性影响
    // ------------------------------------------------------------------

    @Test
    void factoryIsFixedToExpresslyEvenWhenTcclExposesAlternateServiceLoaderFactory() throws Exception {
        Path spi = tempDir.resolve("app-classes/META-INF/services");
        Files.createDirectories(spi);
        Files.writeString(spi.resolve("jakarta.el.ExpressionFactory"),
                AlternateFactory.class.getName() + "\n", StandardCharsets.UTF_8);

        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader appLoader = new URLClassLoader(
                new URL[] {tempDir.resolve("app-classes").toUri().toURL()},
                ElEngineContextAndFactoryTest.class.getClassLoader())) {
            Thread.currentThread().setContextClassLoader(appLoader);
            // 证明覆盖条件生效：API 的 newInstance() 会遵循 TCCL 的 ServiceLoader，选中应用替身。
            assertThat(ExpressionFactory.newInstance()).isExactlyInstanceOf(AlternateFactory.class);
            assertAllOwcElEntryPointsUseExpressly();

            // OWC 内部固定 Expressly：不受 TCCL/SPI 影响，EL 语义照常。
            assertThat(ElEngine.expressionFactory()).isExactlyInstanceOf(ExpressionFactoryImpl.class);
            StubPageContext pc = new StubPageContext();
            assertThat(String.valueOf(ElEngine.value("${2 + 3}", pc, JspFunctions.EMPTY))).isEqualTo("5");
            assertThat(ElEngine.value("${Integer.MAX_VALUE}", pc, JspFunctions.EMPTY)).isEqualTo("2147483647");
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void factoryIsFixedToExpresslyEvenWhenSystemPropertyNamesAlternateFactory() throws Exception {
        String key = "jakarta.el.ExpressionFactory";
        String previous = System.getProperty(key);
        try {
            System.setProperty(key, AlternateFactory.class.getName());
            // 证明覆盖条件生效：FactoryFinder 读系统属性，选中应用替身。
            assertThat(ExpressionFactory.newInstance()).isExactlyInstanceOf(AlternateFactory.class);
            assertAllOwcElEntryPointsUseExpressly();

            assertThat(ElEngine.expressionFactory()).isExactlyInstanceOf(ExpressionFactoryImpl.class);
            StubPageContext pc = new StubPageContext();
            ValueExpression ve = ElEngine.valueExpression("#{2 + 3}", pc, JspFunctions.EMPTY, Object.class);
            Object value = ve.getValue(new JspElContext(pc, JspFunctions.EMPTY));
            assertThat(String.valueOf(value)).isEqualTo("5");
            assertThat(ElEngine.value("${Math.max(2, 3)}", pc, JspFunctions.EMPTY)).isEqualTo("3");
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    /**
     * R5.1：除 ElEngine 外，TagRuntime（TLD 属性强制转换）、JspFactoryImpl（JSP API
     * getExpressionFactory）与 LegacyElSupport（JSP 2.0 legacy EL API）也必须走固定 Expressly 工厂，
     * 不受 TCCL/ServiceLoader/系统属性替身影响。
     */
    @Test
    void tagRuntimeCoercionJspApplicationContextAndLegacyElApiUsePinnedExpresslyFactory() throws Exception {
        Path spi = tempDir.resolve("app-classes-all/META-INF/services");
        Files.createDirectories(spi);
        Files.writeString(spi.resolve("jakarta.el.ExpressionFactory"),
                AlternateFactory.class.getName() + "\n", StandardCharsets.UTF_8);

        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader appLoader = new URLClassLoader(
                new URL[] {tempDir.resolve("app-classes-all").toUri().toURL()},
                ElEngineContextAndFactoryTest.class.getClassLoader())) {
            Thread.currentThread().setContextClassLoader(appLoader);
            // 覆盖条件生效：若仍用 ExpressionFactory.newInstance()，会选中会抛异常的替身。
            assertThat(ExpressionFactory.newInstance()).isExactlyInstanceOf(AlternateFactory.class);

            assertAllOwcElEntryPointsUseExpressly();

            // 行为验证：替身工厂会拒绝 coerceToType；固定 Expressly 工厂仍能完成 EL 强制转换。
            assertThat(TagRuntime.coerce("42", Integer.class, "n")).isEqualTo(42);
            JspApplicationContext jac = new JspFactoryImpl().getJspApplicationContext(servletContextStub());
            assertThat(jac.getExpressionFactory()).isExactlyInstanceOf(ExpressionFactoryImpl.class);
            assertThat(jac.getExpressionFactory().coerceToType("7", Integer.class)).isEqualTo(7);
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    /** 校验 OWC 内部全部 EL 入口当前都使用固定 Expressly 工厂。 */
    private void assertAllOwcElEntryPointsUseExpressly() throws Exception {
        assertThat(ElEngine.expressionFactory()).isExactlyInstanceOf(ExpressionFactoryImpl.class);
        assertThat(TagRuntime.coerce("42", Integer.class, "n")).isEqualTo(42);

        JspApplicationContext jac = new JspFactoryImpl().getJspApplicationContext(servletContextStub());
        assertThat(jac.getExpressionFactory()).isExactlyInstanceOf(ExpressionFactoryImpl.class);

        Field legacyFactory = Class.forName("com.openweb.owc.jsp.runtime.LegacyElSupport")
                .getDeclaredField("FACTORY");
        legacyFactory.setAccessible(true);
        assertThat(legacyFactory.get(null)).isExactlyInstanceOf(ExpressionFactoryImpl.class);
    }

    /** 仅提供 JspFactoryImpl.getJspApplicationContext 需要的属性表接缝的 ServletContext 替身。 */
    private static ServletContext servletContextStub() {
        Map<String, Object> attrs = new HashMap<>();
        return (ServletContext) Proxy.newProxyInstance(
                ElEngineContextAndFactoryTest.class.getClassLoader(),
                new Class<?>[] {ServletContext.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAttribute" -> attrs.get((String) args[0]);
                    case "setAttribute" -> {
                        attrs.put((String) args[0], args[1]);
                        yield null;
                    }
                    case "removeAttribute" -> {
                        attrs.remove((String) args[0]);
                        yield null;
                    }
                    case "getClassLoader" -> ElEngineContextAndFactoryTest.class.getClassLoader();
                    case "toString" -> "StubServletContext";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args != null && args.length == 1 && proxy == args[0];
                    default -> {
                        Class<?> rt = method.getReturnType();
                        if (rt == boolean.class) {
                            yield false;
                        }
                        if (rt == int.class) {
                            yield 0;
                        }
                        if (rt == long.class) {
                            yield 0L;
                        }
                        yield null;
                    }
                });
    }

    // ------------------------------------------------------------------

    /** 最小 PageContext 替身：仅提供 ElEngine/JspElContext 需要的接缝（无 servlet 容器）。 */
    private static final class StubPageContext extends PageContext {
        ELContext el;

        @Override
        public ELContext getELContext() {
            return el;
        }

        @Override
        public void initialize(Servlet servlet, ServletRequest request, ServletResponse response,
                               String errorPageURL, boolean needsSession, int bufferSize, boolean autoFlush) {
        }

        @Override
        public void release() {
        }

        @Override
        public HttpSession getSession() {
            return null;
        }

        @Override
        public Object getPage() {
            return null;
        }

        @Override
        public ServletRequest getRequest() {
            return null;
        }

        @Override
        public ServletResponse getResponse() {
            return null;
        }

        @Override
        public Exception getException() {
            return null;
        }

        @Override
        public ServletConfig getServletConfig() {
            return null;
        }

        @Override
        public ServletContext getServletContext() {
            return null;
        }

        @Override
        public void forward(String relativeUrlPath) throws ServletException, IOException {
        }

        @Override
        public void include(String relativeUrlPath) throws ServletException, IOException {
        }

        @Override
        public void include(String relativeUrlPath, boolean flush) throws ServletException, IOException {
        }

        @Override
        public void handlePageException(Exception e) throws ServletException, IOException {
        }

        @Override
        public void handlePageException(Throwable t) throws ServletException, IOException {
        }

        @Override
        public void setAttribute(String name, Object value) {
        }

        @Override
        public void setAttribute(String name, Object value, int scope) {
        }

        @Override
        public Object getAttribute(String name) {
            return null;
        }

        @Override
        public Object getAttribute(String name, int scope) {
            return null;
        }

        @Override
        public Object findAttribute(String name) {
            return null;
        }

        @Override
        public void removeAttribute(String name) {
        }

        @Override
        public void removeAttribute(String name, int scope) {
        }

        @Override
        public int getAttributesScope(String name) {
            return 0;
        }

        @Override
        public Enumeration<String> getAttributeNamesInScope(int scope) {
            return Collections.emptyEnumeration();
        }

        @Override
        public JspWriter getOut() {
            return null;
        }

        @Override
        public ExpressionEvaluator getExpressionEvaluator() {
            return null;
        }

        @Override
        public VariableResolver getVariableResolver() {
            return null;
        }
    }
}
