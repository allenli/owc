package com.openweb.owc.jsp.el;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.el.ArrayELResolver;
import jakarta.el.BeanELResolver;
import jakarta.el.CompositeELResolver;
import jakarta.el.ELContext;
import jakarta.el.ELException;
import jakarta.el.ELResolver;
import jakarta.el.FunctionMapper;
import jakarta.el.ImportHandler;
import jakarta.el.ListELResolver;
import jakarta.el.MapELResolver;
import jakarta.el.PropertyNotFoundException;
import jakarta.el.PropertyNotWritableException;
import jakarta.el.ResourceBundleELResolver;
import jakarta.el.StaticFieldELResolver;
import jakarta.el.ValueExpression;
import jakarta.el.VariableMapper;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.jsp.JspContext;
import jakarta.servlet.jsp.PageContext;
import jakarta.servlet.jsp.el.ImportELResolver;

import org.glassfish.expressly.stream.StreamELResolver;

import com.openweb.owc.jsp.runtime.JspFactoryImpl;
import com.openweb.owc.jsp.runtime.PageContextImpl;

/**
 * JSP EL 5.0 的上下文：隐式对象 / 作用域属性 / 标准 resolver 链 + TLD 函数映射。
 *
 * <p>ELResolver 链顺序（对齐 EL 5.0 {@code StandardELContext} 标准链 + JSP 3.1 集成链）：</p>
 * <ol>
 *   <li>{@link ImplicitObjectResolver}：JSP 隐含对象（pageContext、*Scope、param/paramValues、
 *       header/headerValues、cookie、initParam）；</li>
 *   <li>{@code JspApplicationContext.addELResolver()} 登记的应用 resolver（JSP 3.1，须先于 JSP 作用域解析）；</li>
 *   <li>Expressly {@link StreamELResolver}（Collection/数组 {@code .stream()}）；</li>
 *   <li>{@link StaticFieldELResolver}：EL 5.0 静态字段/方法（{@code ${Integer.MAX_VALUE}}、
 *       {@code ${Integer.parseInt('42')}}；base 为 ImportHandler 解析出的 {@code ELClass}）——
 *       仅当 {@code jsp.el.static-access.enabled=true}（默认）时加入；</li>
 *   <li>Map / ResourceBundle / List / Array / Bean 属性解析；</li>
 *   <li>{@link ScopedAttributeResolver}：page→request→session→application 作用域属性（<b>命中才置 resolved</b>）；</li>
 *   <li>{@code jakarta.servlet.jsp.el.ImportELResolver}：按 {@link ImportHandler} 解析已导入类名与 static import
 *       字段（{@code Integer} → ELClass，继续由 StaticFieldELResolver 解析 {@code MAX_VALUE}）——
 *       仅当 {@code jsp.el.static-access.enabled=true}（默认）时加入；关闭时 ImportHandler 仍可 seed/API
 *       可访问但不参与解析；</li>
 *   <li>{@code NotFoundResolver}：未解析顶层标识符 → {@code errorOnELNotFound=true} 抛
 *       PropertyNotFoundException，否则置 resolved 返回 null（JSP 空串语义）。</li>
 * </ol>
 *
 * <p>关闭静态访问（{@code jsp.el.static-access.enabled=false}）时，链中不再有
 * {@link StaticFieldELResolver} 与 {@code ImportELResolver}：{@code ${Integer.MAX_VALUE}} /
 * {@code ${Integer.parseInt('42')}} / {@code ${Math.max(2,3)}} 等顶层导入类名会落到链尾
 * {@code NotFoundResolver}（默认空串；{@code errorOnELNotFound=true} 时为 PropertyNotFoundException），
 * 不抛 500；bean/作用域/map/list/array/stream/函数/表达式/隐式对象不受影响。</p>
 *
 * <p>导入来源（EL 5.0 ImportHandler 由容器初始化）：默认 {@code java.lang.*}（EL 规范）、JSP 3.1 隐含包
 * （{@code jakarta.servlet.*}/{@code jakarta.servlet.http.*}/{@code jakarta.servlet.jsp.*}，JSP:SPEC:35）、
 * 以及 JSP 源文件 {@code <%@ page import %>}/{@code <%@ tag import %>}（含 {@code static ...}）。
 * 导入只用于 EL 静态字段/方法解析，等价于 JSP 源中已声明的 Java import。</p>
 *
 * <p>安全要点（见 docs/design/jsp-taglib-design.md §10；R4 起静态访问按 EL 5.0 规范默认启用，
 * R5 起可用 {@code jsp.el.static-access.enabled=false} 关闭）：</p>
 * <ul>
 *   <li><b>受信模板模型，不是完整沙箱：</b>JSP 仍可执行 scriptlet/声明/表达式中的任意 Java 代码，
 *       本开关只收窄 EL 的静态字段/方法解析面，不能用来安全执行不可信 JSP 源码；不可信模板应禁用 JSP
 *       或在隔离环境执行；</li>
 *   <li>隐式对象只暴露 JSP 规范列表（pageContext、*Scope、param/paramValues、header/headerValues、cookie、initParam）；
 *       不暴露 request/response 之外的容器内部对象；</li>
 *   <li>静态访问只经规范 {@link StaticFieldELResolver} + {@link ImportHandler}：仅 public static 字段/方法与
 *       public 具体类（{@code ImportHandler} 拒绝 abstract/interface/非 public 类作为导入类），不接受表达式中的
 *       任意类名，不新增自研反射路径；{@code getClass}/{@code class} 仍不可达（EL API 限制）；</li>
 *   <li>导入只来自翻译期确定的 JSP 源（{@code <%@ page import %>}/{@code <%@ tag import %>}）与容器隐含包，
 *       不来自请求参数/数据；OWC 不对请求数据做 EL 二次求值；</li>
 *   <li>EL 函数只来自 TLD {@code <function>} 声明（{@link JspFunctions}）。</li>
 *   <li>{@code jsp.el.static-access.enabled=false}（纵深防御，非沙箱）→ 不加 {@link StaticFieldELResolver} /
 *       {@code ImportELResolver}，静态访问与导入类解析按未解析语义处理；实例化时按 page 的有效
 *       {@code JspOptions} 固定（非 {@code PageContextImpl} 的测试/外部上下文保持默认启用）；</li>
 * </ul>
 */
public final class JspElContext extends ELContext {

    private final PageContext pageContext;
    private final ELResolver resolver;
    private final FunctionMapper functionMapper;
    private final VariableMapper variableMapper = new SimpleVariableMapper();
    private final JspFunctions functions;
    private final JspImportHandler importHandler;

    public JspElContext(PageContext pageContext, JspFunctions functions) {
        this.pageContext = pageContext;
        this.functions = functions == null ? JspFunctions.EMPTY : functions;
        ClassLoader loader = resolveClassLoader(pageContext);
        this.functionMapper = new TldFunctionMapper(this.functions, loader);
        this.importHandler = new JspImportHandler(loader);
        seedImportHandler(this.importHandler, pageContext);
        // R5：EL 5.0 静态访问/导入类解析默认启用；page 的有效 JspOptions 显式关闭时不加
        // StaticFieldELResolver / ImportELResolver（ImportHandler 仍 seed，API 可访问但不参与解析）。
        // 非 PageContextImpl 的上下文（单测/外部）保持默认启用，避免破坏直接构造 JspElContext 的调用方。
        boolean staticAccessEnabled = !(pageContext instanceof PageContextImpl impl)
                || impl.options().staticAccessEnabled();

        CompositeELResolver composite = new CompositeELResolver();
        composite.add(new ImplicitObjectResolver(pageContext));
        // JSP 3.1：应用通过 JspApplicationContext.addELResolver() 登记的 ELResolver 参与 EL 求值
        //（须在作用域解析器之前：ScopedAttributeResolver 命中才置 resolved，应用 resolver 仍先于 JSP
        // 作用域解析得到机会，否则应用 resolver 永远处理不到 ${Foo}）。TCK addELResolverTest。
        for (ELResolver appResolver : JspFactoryImpl.applicationResolvers(resolveServletContext(pageContext))) {
            composite.add(appResolver);
        }
        // EL 5.0 集合操作：Collection/数组的 .stream()（Expressly 标准链成员；缺它则数组 .stream() 失败）。
        composite.add(new StreamELResolver());
        // EL 5.0 静态字段/方法（EL 3.0+）：${Integer.MAX_VALUE}/${Integer.parseInt('42')}；base 为 ELClass。
        // 与 StandardELContext 一致的顺序：Stream → StaticField → Map/ResourceBundle/List/Array/Bean。
        if (staticAccessEnabled) {
            composite.add(new StaticFieldELResolver());
        }
        composite.add(new MapELResolver());
        composite.add(new ResourceBundleELResolver());
        composite.add(new ListELResolver());
        composite.add(new ArrayELResolver());
        composite.add(new BeanELResolver());
        // JSP 作用域属性在 bean/property 之后：未命中不置 resolved，让 ImportELResolver 处理导入类名
        //（"Integer" 在 Scoped 未命中 → ImportELResolver → ELClass → StaticFieldELResolver 解析 MAX_VALUE）。
        composite.add(new ScopedAttributeResolver(pageContext));
        // EL 5.0 ImportHandler（JSP 3.1 容器初始化：page/tag import + 隐含包 + java.lang 默认）。
        // static-access 关闭时不加入：导入类名/static import 字段不可解析（落到 NotFoundResolver）。
        if (staticAccessEnabled) {
            composite.add(new ImportELResolver());
        }
        // 链尾：未解析顶层标识符。errorOnELNotFound=true → PropertyNotFoundException；否则 null（空串）。
        composite.add(new NotFoundResolver(pageContext));
        this.resolver = composite;
        putContext(PageContext.class, pageContext);
        // JSP 集成约定：标签/库可经 ELContext.getContext(JspContext.class) 取当前 JspContext。
        putContext(JspContext.class, pageContext);
    }

    /**
     * 初始化 EL 5.0 {@link ImportHandler}：JSP 隐含包 + JSP 源中 {@code <%@ page import %>} /
     * {@code <%@ tag import %>} 的类、包与 static 导入（{@code java.lang.*} 由 ImportHandler 构造器默认导入）。
     */
    private static void seedImportHandler(ImportHandler handler, PageContext pageContext) {
        // JSP 3.1 JSP:SPEC:35：java.lang.*、jakarta.servlet.*、jakarta.servlet.http.*、jakarta.servlet.jsp.*
        // 为 JSP 隐含 import（java.lang.* 已由 ImportHandler 构造器导入）。
        handler.importPackage("jakarta.servlet");
        handler.importPackage("jakarta.servlet.http");
        handler.importPackage("jakarta.servlet.jsp");
        if (!(pageContext instanceof PageContextImpl impl)) {
            return;
        }
        for (String raw : impl.elImports()) {
            if (raw == null) {
                continue;
            }
            String imp = raw.trim();
            if (imp.isEmpty()) {
                continue;
            }
            try {
                if (imp.startsWith("static ")) {
                    String target = imp.substring("static ".length()).trim();
                    if (!target.isEmpty()) {
                        handler.importStatic(target);
                    }
                } else if (imp.endsWith(".*")) {
                    handler.importPackage(imp.substring(0, imp.length() - 2));
                } else {
                    handler.importClass(imp);
                }
            } catch (ELException ignored) {
                // 单个 import 不能被 EL 导入（如非法类名）不阻断页面；Java 编译期仍校验 import 本身。
            }
        }
    }

    private static ServletContext resolveServletContext(PageContext pageContext) {
        try {
            return pageContext.getServletContext();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static ClassLoader resolveClassLoader(PageContext pageContext) {
        try {
            ServletContext sc = pageContext.getServletContext();
            if (sc != null && sc.getClassLoader() != null) {
                return sc.getClassLoader();
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        return tccl != null ? tccl : JspElContext.class.getClassLoader();
    }

    public PageContext pageContext() {
        return pageContext;
    }

    /** 本上下文构建时绑定的 TLD 函数表（{@code ElEngine} 复用 PageContext 缓存上下文时校验）。 */
    JspFunctions functions() {
        return functions;
    }

    @Override
    public ELResolver getELResolver() {
        return resolver;
    }

    @Override
    public FunctionMapper getFunctionMapper() {
        return functionMapper;
    }

    @Override
    public VariableMapper getVariableMapper() {
        return variableMapper;
    }

    /**
     * EL 5.0 容器初始化的 ImportHandler（{@code java.lang.*} + JSP 隐含包 + page/tag import）。
     * 页面 scriptlet 仍可经该 API 追加 importClass/importPackage/importStatic。
     */
    @Override
    public ImportHandler getImportHandler() {
        return importHandler;
    }

    // ------------------------------------------------------------------

    /** EL 函数 → TLD 声明的 public static 方法（只查 JspFunctions；未声明返回 null）。 */
    private static final class TldFunctionMapper extends FunctionMapper {
        private final JspFunctions functions;
        private final ClassLoader loader;

        TldFunctionMapper(JspFunctions functions, ClassLoader loader) {
            this.functions = functions;
            this.loader = loader;
        }

        @Override
        public Method resolveFunction(String prefix, String localName) {
            if (prefix == null || localName == null) {
                return null;
            }
            try {
                return functions.resolve(prefix, localName, loader);
            } catch (IllegalArgumentException e) {
                throw new ELException("EL function [" + prefix + ":" + localName + "] resolution failed: "
                        + e.getMessage(), e);
            }
        }
    }

    private static final class SimpleVariableMapper extends VariableMapper {
        private final Map<String, ValueExpression> vars = new LinkedHashMap<>();

        @Override
        public ValueExpression resolveVariable(String variable) {
            return vars.get(variable);
        }

        @Override
        public ValueExpression setVariable(String variable, ValueExpression expression) {
            if (expression == null) {
                return vars.remove(variable);
            }
            return vars.put(variable, expression);
        }
    }

    // ------------------------------------------------------------------
    // 隐式对象
    // ------------------------------------------------------------------

    private static final class ImplicitObjectResolver extends ELResolver {
        private final PageContext pc;

        ImplicitObjectResolver(PageContext pc) {
            this.pc = pc;
        }

        @Override
        public Object getValue(ELContext context, Object base, Object property) {
            if (base != null || !(property instanceof String name)) {
                return null;
            }
            switch (name) {
                case "pageContext" -> {
                    context.setPropertyResolved(true);
                    return pc;
                }
                case "pageScope" -> {
                    context.setPropertyResolved(true);
                    return scopeMap(PageContext.PAGE_SCOPE);
                }
                case "requestScope" -> {
                    context.setPropertyResolved(true);
                    return scopeMap(PageContext.REQUEST_SCOPE);
                }
                case "sessionScope" -> {
                    context.setPropertyResolved(true);
                    return scopeMap(PageContext.SESSION_SCOPE);
                }
                case "applicationScope" -> {
                    context.setPropertyResolved(true);
                    return scopeMap(PageContext.APPLICATION_SCOPE);
                }
                case "param" -> {
                    context.setPropertyResolved(true);
                    return paramMap();
                }
                case "paramValues" -> {
                    context.setPropertyResolved(true);
                    return pc.getRequest() == null ? Map.of()
                            : pc.getRequest().getParameterMap();
                }
                case "header" -> {
                    context.setPropertyResolved(true);
                    return headerMap();
                }
                case "headerValues" -> {
                    context.setPropertyResolved(true);
                    return headerValuesMap();
                }
                case "cookie" -> {
                    context.setPropertyResolved(true);
                    return cookieMap();
                }
                case "initParam" -> {
                    context.setPropertyResolved(true);
                    return initParamMap();
                }
                default -> {
                    return null;
                }
            }
        }

        private HttpServletRequest httpRequest() {
            jakarta.servlet.ServletRequest r = pc.getRequest();
            return r instanceof HttpServletRequest h ? h : null;
        }

        private Map<String, Object> scopeMap(int scope) {
            Map<String, Object> map = new LinkedHashMap<>();
            Enumeration<String> names = pc.getAttributeNamesInScope(scope);
            if (names != null) {
                while (names.hasMoreElements()) {
                    String name = names.nextElement();
                    map.put(name, pc.getAttribute(name, scope));
                }
            }
            return map;
        }

        private Map<String, String> paramMap() {
            return ElImplicitObjects.paramMap(httpRequest());
        }

        private Map<String, String> headerMap() {
            return ElImplicitObjects.headerMap(httpRequest());
        }

        private Map<String, String[]> headerValuesMap() {
            return ElImplicitObjects.headerValuesMap(httpRequest());
        }

        private Map<String, Cookie> cookieMap() {
            return ElImplicitObjects.cookieMap(httpRequest());
        }

        private Map<String, String> initParamMap() {
            return ElImplicitObjects.initParamMap(pc.getServletContext());
        }

        @Override
        public Class<?> getType(ELContext context, Object base, Object property) {
            if (base == null && property instanceof String name && isImplicit(name)) {
                context.setPropertyResolved(true);
                return Object.class;
            }
            return null;
        }

        @Override
        public void setValue(ELContext context, Object base, Object property, Object value) {
            if (base == null && property instanceof String name && isImplicit(name)) {
                context.setPropertyResolved(true);
                throw new PropertyNotWritableException("JSP EL implicit object is read-only: " + name);
            }
        }

        @Override
        public boolean isReadOnly(ELContext context, Object base, Object property) {
            if (base == null && property instanceof String name && isImplicit(name)) {
                context.setPropertyResolved(true);
                return true;
            }
            return false;
        }

        @Override
        public java.util.Iterator<java.beans.FeatureDescriptor> getFeatureDescriptors(ELContext context, Object base) {
            return null;
        }

        @Override
        public Class<?> getCommonPropertyType(ELContext context, Object base) {
            return base == null ? String.class : null;
        }

        private static boolean isImplicit(String name) {
            return switch (name) {
                case "pageContext", "pageScope", "requestScope", "sessionScope", "applicationScope",
                     "param", "paramValues", "header", "headerValues", "cookie", "initParam" -> true;
                default -> false;
            };
        }
    }

    // ------------------------------------------------------------------
    // 作用域属性（page → request → session → application 顺序搜索）
    // ------------------------------------------------------------------

    private static final class ScopedAttributeResolver extends ELResolver {
        private final PageContext pc;

        ScopedAttributeResolver(PageContext pc) {
            this.pc = pc;
        }

        @Override
        public Object getValue(ELContext context, Object base, Object property) {
            if (base != null || !(property instanceof String name)) {
                return null;
            }
            Object found = pc.findAttribute(name);
            if (found == null) {
                // 未命中不置 resolved：后面的 ImportELResolver（导入类名 → ELClass，如 ${Integer.MAX_VALUE}
                // 的 "Integer"）与链尾 NotFoundResolver（errorOnELNotFound / 未定义标识符 → null）负责收尾。
                // 若在此吞掉顶层标识符，静态字段/方法永远到不了 ImportHandler（旧实现的边界根因）。
                return null;
            }
            context.setPropertyResolved(true);
            return found;
        }

        @Override
        public Class<?> getType(ELContext context, Object base, Object property) {
            if (base == null && property instanceof String) {
                context.setPropertyResolved(true);
                return Object.class;
            }
            return null;
        }

        @Override
        public void setValue(ELContext context, Object base, Object property, Object value) {
            if (base != null || !(property instanceof String name)) {
                return;
            }
            int scope = PageContext.PAGE_SCOPE;
            if (pc.getAttribute(name, PageContext.PAGE_SCOPE) != null) {
                scope = PageContext.PAGE_SCOPE;
            } else if (pc.getAttribute(name, PageContext.REQUEST_SCOPE) != null) {
                scope = PageContext.REQUEST_SCOPE;
            } else if (pc.getSession() != null && pc.getAttribute(name, PageContext.SESSION_SCOPE) != null) {
                scope = PageContext.SESSION_SCOPE;
            } else if (pc.getAttribute(name, PageContext.APPLICATION_SCOPE) != null) {
                scope = PageContext.APPLICATION_SCOPE;
            }
            pc.setAttribute(name, value, scope);
            context.setPropertyResolved(true);
        }

        @Override
        public boolean isReadOnly(ELContext context, Object base, Object property) {
            if (base == null && property instanceof String) {
                // 顶层变量可写（赋值写回 page/已有作用域）；必须置 resolved，否则
                // ValueExpression.isReadOnly()/标签库会得到 PropertyNotFoundException。
                context.setPropertyResolved(true);
                return false;
            }
            return false;
        }

        @Override
        public java.util.Iterator<java.beans.FeatureDescriptor> getFeatureDescriptors(ELContext context, Object base) {
            return null;
        }

        @Override
        public Class<?> getCommonPropertyType(ELContext context, Object base) {
            return base == null ? String.class : null;
        }
    }

    // ------------------------------------------------------------------
    // 链尾：未解析顶层标识符（JSP 3.1 errorOnELNotFound / null 语义）
    // ------------------------------------------------------------------

    /**
     * 对齐 JSP API {@code NotFoundELResolver} 的语义：顶层标识符未被任何 resolver 解析时，
     * 默认（{@code errorOnELNotFound=false}）置 resolved 返回 null → 模板输出空串、
     * {@code ${empty undefinedVar}} 为 true；{@code errorOnELNotFound=true} → PropertyNotFoundException。
     *
     * <p>放在 ImportELResolver 之后：导入类名与 static import 字段先得到解析机会。实时读取
     * {@link PageContextImpl#isErrorOnELNotFound()}（tag 文件可在运行期切换该标志）。</p>
     */
    private static final class NotFoundResolver extends ELResolver {
        private final PageContext pc;

        NotFoundResolver(PageContext pc) {
            this.pc = pc;
        }

        @Override
        public Object getValue(ELContext context, Object base, Object property) {
            if (base != null || !(property instanceof String name)) {
                return null;
            }
            if (pc instanceof PageContextImpl impl && impl.isErrorOnELNotFound()) {
                context.setPropertyResolved(true);
                throw new PropertyNotFoundException("EL identifier [" + name
                        + "] was not found and errorOnELNotFound is true");
            }
            // JSP EL 语义：顶层标识符找不到时解析为 null（不抛 PropertyNotFound）——${undefinedVar}
            // 得到空串（与 Tomcat 一致）；否则真实页面里常见的 ${contextPath} 等会 500。
            context.setPropertyResolved(true);
            return null;
        }

        @Override
        public Class<?> getType(ELContext context, Object base, Object property) {
            return null;
        }

        @Override
        public void setValue(ELContext context, Object base, Object property, Object value) {
            // 顶层赋值由链中更早的 ScopedAttributeResolver 处理（已置 resolved）。
        }

        @Override
        public boolean isReadOnly(ELContext context, Object base, Object property) {
            return false;
        }

        @Override
        public Class<?> getCommonPropertyType(ELContext context, Object base) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // EL 5.0 ImportHandler：JSP 语义下的容错
    // ------------------------------------------------------------------

    /**
     * Jakarta EL API 5.0.1 的 {@link ImportHandler} 在解析包内类时，对 abstract/interface/非 public 类
     * 直接抛 {@link ELException}；JSP/Tomcat 的语义是这类名字在包扫描时按"未解析"处理（例如
     * JSP:SPEC:35 的 {@code ${AsyncContext.ASYNC_CONTEXT_PATH}}：AsyncContext 是接口，结果为 null/空串
     * 而不是 500）。这里把该类 ELException 归一为未解析，让链尾 {@link NotFoundResolver} 按
     * {@code errorOnELNotFound} 决定 null 或 PropertyNotFoundException；public 具体类（Integer、Math、
     * Long、java.util.Collections、页面 import 的普通类）不受影响。
     */
    static final class JspImportHandler extends ImportHandler {
        /** 每 ClassLoader 的负缓存上限；纯否定结果，超限清空（不缓存 Class，避免 ClassLoader 泄漏）。 */
        private static final int NEGATIVE_CACHE_MAX = 4096;
        /**
         * R6-C：未解析标识符的 ImportHandler 负缓存。
         * 每次未解析顶层标识符（如 {@code ${request.requestURI}}）都会对 java.lang/jakarta.servlet* 4 个
         * 包调用 Class.forName 失败——无缓存时约 0.5ms/请求（JSP EL 页实测 3.9× 回退）。
         * 键 = (ClassLoader, 本 handler 的导入配置, name)：配置含 java.lang 隐式包 + seed 的 JSP 隐含包 +
         * page/tag import 的类/包/static import；脚本通过 ImportHandler 动态 import 会更新配置键，
         * 不会误用旧否定结果；不同应用 ClassLoader 互不串。
         */
        private static final Map<ClassLoader, ConcurrentHashMap<String, Boolean>> NEGATIVE_CACHE =
                Collections.synchronizedMap(new WeakHashMap<>());
        private static final String IMPLICIT_JAVA_LANG = "java.lang";

        private final ClassLoader loader;
        /**
         * import 调用顺序日志（p:/c:/s: 前缀）。解析结果依赖顺序：包扫描按 importPackage 顺序命中，
         * 同名简单类/静态成员按最后一次 importClass/importStatic 覆盖。因此 configKey 必须保留调用顺序
         * （排序会丢失顺序 → 两个 import 集合相同但顺序不同的页面共用同一键，可能互相污染负缓存）。
         */
        private final List<String> importLog = new ArrayList<>();
        private volatile String configKey;

        JspImportHandler(ClassLoader loader) {
            this.loader = loader != null ? loader : JspElContext.class.getClassLoader();
        }

        @Override
        public void importPackage(String name) {
            super.importPackage(name);
            // 父类 ImportHandler 构造器会调用 importPackage("java.lang")，此时子类字段尚未初始化；跳过即可
            // （configKey 固定包含 java.lang 隐式包）。构造完成后的 seed/动态 import 都被跟踪。
            if (importLog != null) {
                synchronized (this) {
                    importLog.add("p:" + name);
                    configKey = null;
                }
            }
        }

        @Override
        public void importClass(String name) throws ELException {
            super.importClass(name);
            synchronized (this) {
                importLog.add("c:" + name);
                configKey = null;
            }
        }

        @Override
        public void importStatic(String name) throws ELException {
            super.importStatic(name);
            synchronized (this) {
                importLog.add("s:" + name);
                configKey = null;
            }
        }

        @Override
        public Class<?> resolveClass(String name) {
            if (name == null || name.isEmpty()) {
                return null;
            }
            if (isNegative("c", name)) {
                return null;
            }
            Class<?> resolved;
            try {
                resolved = super.resolveClass(name);
            } catch (ELException e) {
                resolved = null;
            }
            if (resolved == null) {
                rememberNegative("c", name);
            }
            return resolved;
        }

        @Override
        public Class<?> resolveStatic(String name) {
            if (name == null || name.isEmpty()) {
                return null;
            }
            if (isNegative("s", name)) {
                return null;
            }
            Class<?> resolved;
            try {
                resolved = super.resolveStatic(name);
            } catch (ELException e) {
                resolved = null;
            }
            if (resolved == null) {
                rememberNegative("s", name);
            }
            return resolved;
        }

        private boolean isNegative(String kind, String name) {
            ConcurrentHashMap<String, Boolean> cache = negativeCache();
            return cache.containsKey(configKey() + '\u0000' + kind + '\u0000' + name);
        }

        private void rememberNegative(String kind, String name) {
            ConcurrentHashMap<String, Boolean> cache = negativeCache();
            if (cache.size() >= NEGATIVE_CACHE_MAX) {
                cache.clear();
            }
            cache.put(configKey() + '\u0000' + kind + '\u0000' + name, Boolean.TRUE);
        }

        private ConcurrentHashMap<String, Boolean> negativeCache() {
            synchronized (NEGATIVE_CACHE) {
                ConcurrentHashMap<String, Boolean> cache = NEGATIVE_CACHE.get(loader);
                if (cache == null) {
                    cache = new ConcurrentHashMap<>();
                    NEGATIVE_CACHE.put(loader, cache);
                }
                return cache;
            }
        }

        private String configKey() {
            String k = configKey;
            if (k == null) {
                synchronized (this) {
                    k = configKey;
                    if (k == null) {
                        List<String> parts = new ArrayList<>();
                        parts.add("p:" + IMPLICIT_JAVA_LANG);
                        // 保留 import 调用顺序（不要排序）：ImportHandler 按顺序扫描包/按最后导入解析同名类。
                        parts.addAll(importLog);
                        k = String.join("\u0001", parts);
                        configKey = k;
                    }
                }
            }
            return k;
        }
    }
}
