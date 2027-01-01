package com.openweb.owc.jsp.runtime;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import jakarta.el.ELContext;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.jsp.JspWriter;
import jakarta.servlet.jsp.PageContext;
import jakarta.servlet.jsp.el.ExpressionEvaluator;
import jakarta.servlet.jsp.el.VariableResolver;
import jakarta.servlet.jsp.tagext.BodyContent;
import jakarta.servlet.jsp.tagext.JspFragment;
import jakarta.servlet.jsp.tagext.JspTag;

import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.jsp.el.JspElContext;
import com.openweb.owc.jsp.el.JspFunctions;
import com.openweb.owc.jsp.taglib.TaglibRegistry;

/**
 * {@link PageContext} 实现（taglib 模式下的 {@code pageContext} 隐式对象）。
 *
 * <p>继承 JSP 3.1 API：属性四作用域（page/request/session/application）、{@code out}/{@code JspWriter}、
 * 标签父栈（{@code setParent}）、{@code pushBody}/{@code popBody}、include/forward、ELContext。</p>
 */
public class PageContextImpl extends PageContext {

    private final Servlet servlet;
    private final ServletConfig servletConfig;
    private final HttpServletRequest request;
    private final HttpServletResponse response;
    private final HttpSession session;
    private final ServletContext servletContext;
    private final Throwable exception;
    private final JspOptions options;
    private final TaglibRegistry registry;
    private final ClassLoader webappClassLoader;
    private final TagPool tagPool;

    private final Map<String, Object> pageScope = new LinkedHashMap<>();
    private JspWriter baseOut;
    /** page 指令 buffer / autoFlush（JSP 3.1 §JSP.7.1.1）：默认 8KB、autoFlush=true；生成代码在 getOut() 前设置。 */
    private int bufferSize = 8192;
    private boolean autoFlush = true;
    /** tag 文件 JspContext 包装器（见 {@link TagFilePageContext}）；普通页面上下文为 null。 */
    private final PageContextImpl invokingContext;
    private final Deque<JspWriter> outStack = new ArrayDeque<>();
    private final Deque<JspTag> tagStack = new ArrayDeque<>();
    private final Deque<Map<String, JspFragment>> fragmentStack = new ArrayDeque<>();

    private JspFunctions functions = JspFunctions.EMPTY;
    private JspElContext elContext;
    /**
     * JSP 源中 {@code <%@ page import %>}/{@code <%@ tag import %>} 的 import 条目（翻译期确定，含
     * {@code static ...} 与 {@code pkg.*}）：由生成代码经 {@link #setElImports(String[])} 写入，
     * {@link JspElContext} 据此初始化 EL 5.0 {@code ImportHandler}（EL 静态字段/方法访问）。
     */
    private String[] elImports = new String[0];
    private volatile String jspPath = "/";
    /** page 指令 errorPage 目标（已解析为上下文内绝对路径）；null 表示未声明。 */
    private volatile String errorPageURL;
    /** JSP 3.1 errorOnELNotFound（page/tag 指令；默认 false）：未解析标识符 → PropertyNotFoundException。 */
    private volatile boolean errorOnELNotFound;

    private PageContextImpl(Servlet servlet, HttpServletRequest request, HttpServletResponse response,
                            HttpSession session, JspRuntime.Env env) throws IOException {
        this.servlet = servlet;
        this.servletConfig = servlet.getServletConfig();
        this.request = request;
        this.response = response;
        this.session = session;
        this.servletContext = servletConfig == null ? null : servletConfig.getServletContext();
        this.exception = (Throwable) request.getAttribute("jakarta.servlet.error.exception");
        this.options = env == null || env.options() == null ? JspOptions.defaults() : env.options();
        this.registry = env == null ? null : env.registry();
        this.tagPool = env == null ? null : env.tagPool();
        ClassLoader cl = env == null ? null : env.webappClassLoader();
        if (cl == null && servletContext != null) {
            cl = servletContext.getClassLoader();
        }
        this.webappClassLoader = cl;
        this.baseOut = new JspWriterImpl(response.getWriter(), 8192, true);
        this.invokingContext = null;
    }

    /**
     * tag 文件 JspContext 包装器用：复用调用页的 request/response/session/options 等，拥有独立的
     * page scope（{@link #pageScope} 内联初始化 → 每个实例空 map）。
     */
    protected PageContextImpl(PageContextImpl invoking) {
        this.servlet = invoking.servlet;
        this.servletConfig = invoking.servletConfig;
        this.request = invoking.request;
        this.response = invoking.response;
        this.session = invoking.session;
        this.servletContext = invoking.servletContext;
        this.exception = invoking.exception;
        this.options = invoking.options;
        this.registry = invoking.registry;
        this.webappClassLoader = invoking.webappClassLoader;
        this.tagPool = invoking.tagPool;
        this.functions = invoking.functions;
        this.elImports = invoking.elImports;
        this.baseOut = invoking.baseOut;
        this.invokingContext = invoking;
    }

    /** 调用页上下文（tag 文件包装器）或 null。 */
    public PageContextImpl invokingContext() {
        return invokingContext;
    }

    /** tag 文件内 nested tag 返回 SKIP_PAGE 的标记；仅 {@link TagFilePageContext} 会传播到调用页。 */
    public void markSkipPage() {
        // 普通页面上下文无需传播
    }

    /** 由生成的 JSP {@code _jspService} 调用（`this` 是生成的 Servlet 实例）。 */
    public static PageContextImpl create(Servlet servlet, HttpServletRequest request,
                                         HttpServletResponse response, HttpSession session) throws IOException {
        ServletConfig cfg = servlet.getServletConfig();
        ServletContext sc = cfg == null ? null : cfg.getServletContext();
        JspRuntime.Env env = JspRuntime.env(sc);
        return new PageContextImpl(servlet, request, response, session, env);
    }

    // ------------------------------------------------------------------
    // 运行期扩展访问器（生成代码 / TagRuntime 用）
    // ------------------------------------------------------------------

    /**
     * page 指令 {@code buffer}/{@code autoFlush} 生效（生成代码在取 {@code out} 前调用；TCK
     * negativeBufferOverflowExceptionTest：autoFlush=false + 超 8KB → IOException，页面可捕获）。
     */
    public void setBufferConfig(int bufferSize, boolean autoFlush) throws java.io.IOException {
        this.bufferSize = bufferSize;
        this.autoFlush = autoFlush;
        this.baseOut = new JspWriterImpl(response.getWriter(), bufferSize, autoFlush);
    }

    /** 当前 JSP 路径（生成代码设置；用于 {@code <jsp:include page="相对路径">} 解析）。 */
    public void setJspPath(String jspPath) {
        if (jspPath != null && jspPath.startsWith("/")) {
            this.jspPath = jspPath;
        }
    }

    /** page 指令 {@code errorPage}：相对当前 JSP 解析为上下文内绝对路径。 */
    public void setErrorPage(String errorPage) {
        if (errorPage != null && !errorPage.isBlank()) {
            this.errorPageURL = resolveDispatchPath(errorPage.trim());
        }
    }

    /** 相对 page 路径 → 以 / 开头的上下文内路径（相对当前 JSP 目录；阻止越出根）。 */
    private String resolveDispatchPath(String path) {
        if (path == null) {
            return "/";
        }
        String p = path.trim();
        if (p.startsWith("/")) {
            return p;
        }
        String base = jspPath;
        int slash = base.lastIndexOf('/');
        String dir = slash < 0 ? "/" : base.substring(0, slash + 1);
        Path resolved = Path.of(dir + p).normalize();
        String out = resolved.toString().replace('\\', '/');
        if (!out.startsWith("/")) {
            out = "/" + out;
        }
        return out;
    }

    public void setFunctions(JspFunctions functions) {
        this.functions = functions == null ? JspFunctions.EMPTY : functions;
        this.elContext = null;
    }

    /**
     * JSP 页面/tag 文件的 import 列表（生成的 {@code _jspService} 在首次 EL 求值前调用）：用于初始化
     * EL 5.0 {@code ImportHandler}，使 {@code <%@ page import="java.util.Date" %>} 等类可用于 EL 静态访问。
     * 置空缓存的 {@link JspElContext} 使新 import 生效。
     */
    public void setElImports(String[] imports) {
        this.elImports = imports == null ? new String[0] : imports.clone();
        this.elContext = null;
    }

    /** 当前翻译单元的 import 条目（{@link com.openweb.owc.jsp.el.JspElContext} 初始化 ImportHandler 用）。 */
    public String[] elImports() {
        return elImports;
    }

    public JspFunctions functions() {
        return functions;
    }

    /** JSP 3.1 errorOnELNotFound 有效值（page/tag 指令设置；默认 false）。 */
    public boolean isErrorOnELNotFound() {
        return errorOnELNotFound;
    }

    public void setErrorOnELNotFound(boolean errorOnELNotFound) {
        this.errorOnELNotFound = errorOnELNotFound;
    }

    public TaglibRegistry registry() {
        return registry;
    }

    /** classic tag handler 实例池（null / disabled 表示不池化）；由 JspServlet 持有并随 destroy 清理。 */
    public TagPool tagPool() {
        return tagPool;
    }

    public JspOptions options() {
        return options;
    }

    public ClassLoader webappClassLoader() {
        return webappClassLoader;
    }

    /** 当前输出 writer（可能处于 BodyContent/JspFragment 的 push 中）。 */
    @Override
    public JspWriter getOut() {
        if (!outStack.isEmpty()) {
            return outStack.peek();
        }
        return invokingContext != null ? invokingContext.getOut() : baseOut;
    }

    public void pushOut(JspWriter writer) {
        outStack.push(writer);
    }

    public void popOut() {
        if (!outStack.isEmpty()) {
            outStack.pop();
        }
    }

    /** 标签父栈：{@code Tag.setParent} / {@code SimpleTag.setParent} 用。 */
    public JspTag currentParentTag() {
        return tagStack.peek();
    }

    /**
     * 最近的经典 {@code Tag}/{@code BodyTag} 祖先（{@code Tag.setParent(Tag)} 只接受 Tag；
     * 当经典 Tag 嵌套在 SimpleTag / tag 文件内时，按规范传最近的 Tag 祖先，没有则 null）。
     */
    public jakarta.servlet.jsp.tagext.Tag currentParentClassicTag() {
        for (JspTag t : tagStack) {
            if (t instanceof jakarta.servlet.jsp.tagext.Tag tag) {
                return tag;
            }
            if (t instanceof jakarta.servlet.jsp.tagext.SimpleTag simple) {
                // JSP 规范：经典 Tag 嵌套在 SimpleTag 体内时，其 parent 是包装该 SimpleTag 的 TagAdapter。
                return new jakarta.servlet.jsp.tagext.TagAdapter(simple);
            }
        }
        return null;
    }

    public void pushTag(JspTag tag) {
        tagStack.push(tag);
    }

    /** 当前标签嵌套深度（TagRuntime 用于运行期递归 tag 文件的 maxTagDepth 保护）。 */
    public int tagDepth() {
        return tagStack.size();
    }

    public void popTag(JspTag expected) {
        if (!tagStack.isEmpty() && tagStack.peek() == expected) {
            tagStack.pop();
        } else {
            tagStack.remove(expected);
        }
    }

    public Servlet servlet() {
        return servlet;
    }

    // ------------------------------------------------------------------
    // fragment 作用域栈：`<jsp:attribute name="x">` 传入的 fragment 在标签体/ tag 文件内
    // 可被 `<jsp:invoke fragment="x">` 按名查找（pageContext 级；自动随标签体执行出栈）。
    // ------------------------------------------------------------------

    public void pushFragments(String[] names, JspFragment[] fragments) {
        Map<String, JspFragment> frame = new LinkedHashMap<>();
        if (names != null) {
            for (int i = 0; i < names.length; i++) {
                if (names[i] != null) {
                    frame.put(names[i], fragments != null && i < fragments.length ? fragments[i] : null);
                }
            }
        }
        fragmentStack.push(frame);
    }

    public void popFragments() {
        if (!fragmentStack.isEmpty()) {
            fragmentStack.pop();
        }
    }

    /** 按名查找当前 fragment：先查 fragment 作用域栈（内层优先），再查 pageContext 属性（JspFragment）。 */
    public JspFragment lookupFragment(String name) {
        if (name == null) {
            return null;
        }
        for (Map<String, JspFragment> frame : fragmentStack) {
            if (frame.containsKey(name)) {
                return frame.get(name);
            }
        }
        Object v = findAttribute(name);
        return v instanceof JspFragment f ? f : null;
    }

    // ------------------------------------------------------------------
    // JspContext：属性
    // ------------------------------------------------------------------

    @Override
    public void setAttribute(String name, Object value) {
        Objects.requireNonNull(name, "name");
        if (value == null) {
            pageScope.remove(name);
        } else {
            pageScope.put(name, value);
        }
    }

    @Override
    public void setAttribute(String name, Object value, int scope) {
        Objects.requireNonNull(name, "name");
        if (value == null) {
            removeAttribute(name, scope);
            return;
        }
        switch (scope) {
            case PAGE_SCOPE -> pageScope.put(name, value);
            case REQUEST_SCOPE -> request.setAttribute(name, value);
            case SESSION_SCOPE -> {
                if (session == null) {
                    throw new IllegalStateException("Page has no session (session=false)");
                }
                session.setAttribute(name, value);
            }
            case APPLICATION_SCOPE -> {
                if (servletContext != null) {
                    servletContext.setAttribute(name, value);
                }
            }
            default -> throw new IllegalArgumentException("Invalid scope: " + scope);
        }
    }

    @Override
    public Object getAttribute(String name) {
        Objects.requireNonNull(name, "name");
        if (OUT.equals(name)) {
            return getOut();
        }
        return pageScope.get(name);
    }

    @Override
    public Object getAttribute(String name, int scope) {
        Objects.requireNonNull(name, "name");
        if (scope == PAGE_SCOPE && OUT.equals(name)) {
            return getOut();
        }
        return switch (scope) {
            case PAGE_SCOPE -> pageScope.get(name);
            case REQUEST_SCOPE -> request.getAttribute(name);
            case SESSION_SCOPE -> session == null ? null : session.getAttribute(name);
            case APPLICATION_SCOPE -> servletContext == null ? null : servletContext.getAttribute(name);
            default -> throw new IllegalArgumentException("Invalid scope: " + scope);
        };
    }

    @Override
    public Object findAttribute(String name) {
        Objects.requireNonNull(name, "name");
        Object v = pageScope.get(name);
        if (v != null) {
            return v;
        }
        v = request.getAttribute(name);
        if (v != null) {
            return v;
        }
        if (session != null) {
            try {
                v = session.getAttribute(name);
                if (v != null) {
                    return v;
                }
            } catch (IllegalStateException ignored) {
                // 会话已在页面内 invalidate：按 Tomcat 语义跳过 session 作用域，继续查 application
                // （否则 invalidate 后任意未解析 EL 标识符都会让页面 500）。
            }
        }
        return servletContext == null ? null : servletContext.getAttribute(name);
    }

    @Override
    public void removeAttribute(String name) {
        Objects.requireNonNull(name, "name");
        pageScope.remove(name);
        request.removeAttribute(name);
        if (session != null) {
            try {
                session.removeAttribute(name);
            } catch (IllegalStateException ignored) {
                // 已失效会话：按 Tomcat 语义忽略，继续清理 application 作用域。
            }
        }
        if (servletContext != null) {
            servletContext.removeAttribute(name);
        }
    }

    @Override
    public void removeAttribute(String name, int scope) {
        Objects.requireNonNull(name, "name");
        switch (scope) {
            case PAGE_SCOPE -> pageScope.remove(name);
            case REQUEST_SCOPE -> request.removeAttribute(name);
            case SESSION_SCOPE -> {
                if (session != null) {
                    session.removeAttribute(name);
                }
            }
            case APPLICATION_SCOPE -> {
                if (servletContext != null) {
                    servletContext.removeAttribute(name);
                }
            }
            default -> throw new IllegalArgumentException("Invalid scope: " + scope);
        }
    }

    @Override
    public int getAttributesScope(String name) {
        Objects.requireNonNull(name, "name");
        if (pageScope.get(name) != null) {
            return PAGE_SCOPE;
        }
        if (request.getAttribute(name) != null) {
            return REQUEST_SCOPE;
        }
        if (session != null) {
            try {
                if (session.getAttribute(name) != null) {
                    return SESSION_SCOPE;
                }
            } catch (IllegalStateException ignored) {
                // 已失效会话：跳过，继续 application 作用域。
            }
        }
        if (servletContext != null && servletContext.getAttribute(name) != null) {
            return APPLICATION_SCOPE;
        }
        return 0;
    }

    @Override
    public Enumeration<String> getAttributeNamesInScope(int scope) {
        return switch (scope) {
            case PAGE_SCOPE -> Collections.enumeration(new ArrayList<>(pageScope.keySet()));
            case REQUEST_SCOPE -> request.getAttributeNames();
            case SESSION_SCOPE -> session == null ? Collections.emptyEnumeration() : session.getAttributeNames();
            case APPLICATION_SCOPE -> servletContext == null ? Collections.emptyEnumeration()
                    : servletContext.getAttributeNames();
            default -> throw new IllegalArgumentException("Invalid scope: " + scope);
        };
    }

    @Override
    public ExpressionEvaluator getExpressionEvaluator() {
        // JSP 2.0 legacy API（Jakarta Pages 3.1 仍保留）：复用 JspElContext 求值，不做第二套 EL 引擎。
        return LegacyElSupport.evaluator(this);
    }

    @Override
    public VariableResolver getVariableResolver() {
        return LegacyElSupport.variableResolver(this);
    }

    @Override
    public ELContext getELContext() {
        if (elContext == null) {
            elContext = new JspElContext(this, functions);
        }
        return elContext;
    }

    // ------------------------------------------------------------------
    // PageContext
    // ------------------------------------------------------------------

    @Override
    public void initialize(Servlet servlet, ServletRequest request, ServletResponse response,
                           String errorPageURL, boolean needsSession, int bufferSize, boolean autoFlush) {
        throw new UnsupportedOperationException(
                "OWC creates PageContext via PageContextImpl.create(servlet, request, response, session)");
    }

    @Override
    public void release() {
        // forward 已完成（RequestDispatcherImpl 在请求上设置 forwardCompleted）：调用页在 forward
        // 前写入但尚未 flush 的模板缓冲、以及 forward 返回后的剩余输出都必须丢弃（对齐 Tomcat
        // ResponseFacade.finish；TCK implicitImportServletTest：直接 rd.forward 后页面尾部文本不得追加）。
        // 用请求属性而非直接依赖 owc-servlet（owc-jsp 不依赖 owc-servlet）；字符串常量与
        // RequestDispatcherImpl.FORWARD_COMPLETED_ATTRIBUTE 保持一致。
        if (request != null && Boolean.TRUE.equals(
                request.getAttribute("com.openweb.owc.servlet.forwardCompleted"))) {
            if (baseOut instanceof JspWriterImpl bw) {
                bw.discardAndSuppress();
            }
            for (JspWriter w : outStack) {
                if (w instanceof JspWriterImpl jw) {
                    jw.discardAndSuppress();
                }
            }
        }
        outStack.clear();
        tagStack.clear();
        fragmentStack.clear();
        pageScope.clear();
    }

    @Override
    public HttpSession getSession() {
        return session;
    }

    @Override
    public Object getPage() {
        return servlet;
    }

    @Override
    public HttpServletRequest getRequest() {
        return request;
    }

    @Override
    public HttpServletResponse getResponse() {
        return response;
    }

    @Override
    public Exception getException() {
        return exception instanceof Exception e ? e : null;
    }

    @Override
    public ServletConfig getServletConfig() {
        return servletConfig;
    }

    @Override
    public ServletContext getServletContext() {
        return servletContext;
    }

    @Override
    public void forward(String relativeUrlPath) throws ServletException, IOException {
        // forward 前丢弃尚未提交的页面缓冲（不能 flush：否则响应提交后无法 forward）。
        // JSP 3.1 §JSP.5.4：JspWriter.clear() 在 buffer="none" 且已写时抛 IllegalStateException
        // （TCK unbufferedWriteForwardTest），缓冲已 flush 时同样无法 clear → 转为 forward 的 ISE。
        JspWriter out = getOut();
        if (out instanceof JspWriterImpl w) {
            try {
                w.clear();
            } catch (IOException e) {
                throw new IllegalStateException("Cannot forward: JSP output buffer was already flushed", e);
            }
        } else if (out instanceof BodyContentImpl bc) {
            bc.clearBody();
        }
        String target = resolveDispatchPath(relativeUrlPath);
        RequestDispatcher rd = request.getRequestDispatcher(target);
        if (rd == null) {
            throw new ServletException("No RequestDispatcher available for [" + target + "]");
        }
        rd.forward(request, response);
    }

    @Override
    public void include(String relativeUrlPath) throws ServletException, IOException {
        include(relativeUrlPath, true);
    }

    @Override
    public void include(String relativeUrlPath, boolean flush) throws ServletException, IOException {
        JspWriter out = getOut();
        // R7（TCK pageContextIncludeFlushTrueTest）：flush=true 时 pre-flush 只把页面缓冲写入 response
        // writer；被包含输出经 sharedOutResponse 进入当前 JspWriter，include 返回后必须 flush 提交
        // response（JspWriterImpl.flushBuffer 不提交；JspWriterImpl.flush 才 flush 底层 response writer）。
        boolean topLevelFlush = flush && out instanceof JspWriterImpl;
        if (flush && out instanceof JspWriterImpl w) {
            w.flushBuffer();
        }
        String target = resolveDispatchPath(relativeUrlPath);
        RequestDispatcher rd = request.getRequestDispatcher(target);
        if (rd == null) {
            throw new ServletException("No RequestDispatcher available for [" + target + "]");
        }
        // JSP 3.1：被包含资源的输出必须写入调用页当前的 JspWriter（可能是页面 base 缓冲、BodyTag 的
        // BodyContent 或 JspFragment 的捕获 writer），而不是绕过它直写 response。因此始终用
        // sharedOutResponse() 包装：即使 flush=true（base out 已 flush），后续字符仍经当前 out 缓冲输出；
        // BodyTag（EVAL_BODY_BUFFERED）体内 <jsp:include> 的输出现也会进入 BodyContent（可被标签读出/重写），
        // 不再提前直写 response 导致顺序错乱与内容丢失。被包含页内的 forward 清空的也是这份缓冲。
        HttpServletResponse wrapped = sharedOutResponse();
        rd.include(request, wrapped);
        if (topLevelFlush) {
            // flush=true：若 include 内未 forward/提交（正常 include），flush 当前 JspWriter 以提交 response；
            // 若 include 内已 forward 使 response 提交，保持 R6 flush 分支语义直接返回（不丢弃/不重复 flush）。
            if (!response.isCommitted() && getOut() instanceof JspWriterImpl w) {
                w.flush();
            }
            return;
        }
        if (response.isCommitted() && getOut() instanceof JspWriterImpl w) {
            // 被包含资源已 forward（响应已提交）：清除并丢弃包括页尚未输出的缓冲（SVR 8.4 / JSP 5.4）。
            w.discardAndSuppress();
        }
    }

    /** include 共享输出：包装 response，使其 getWriter()/getOutputStream() 写入当前 JspWriter 缓冲。 */
    private HttpServletResponse sharedOutResponse() {
        return new HttpServletResponseWrapper(response) {
            private PrintWriter charWriter;
            private ServletOutputStream byteStream;

            @Override
            public PrintWriter getWriter() {
                if (charWriter == null) {
                    charWriter = new PrintWriter(new Writer() {
                        @Override
                        public void write(char[] cbuf, int off, int len) throws IOException {
                            includeTargetOut().write(cbuf, off, len);
                        }

                        @Override
                        public void write(String str, int off, int len) throws IOException {
                            includeTargetOut().write(str, off, len);
                        }

                        @Override
                        public void flush() {
                            // 不提前 flush 调用页的缓冲（由 <jsp:include> 的 flush 语义决定）。
                        }

                        @Override
                        public void close() {
                            // 不关闭调用页的 JspWriter；由页面生命周期统一 flush。
                        }
                    });
                }
                return charWriter;
            }

            @Override
            public ServletOutputStream getOutputStream() {
                if (byteStream == null) {
                    byteStream = new ServletOutputStream() {
                        @Override
                        public void write(int b) throws IOException {
                            write(new byte[] {(byte) b}, 0, 1);
                        }

                        @Override
                        public void write(byte[] b, int off, int len) throws IOException {
                            String cs = response.getCharacterEncoding();
                            if (cs == null || cs.isBlank()) {
                                cs = "UTF-8";
                            }
                            includeTargetOut().write(new String(b, off, len, java.nio.charset.Charset.forName(cs)));
                        }

                        @Override
                        public boolean isReady() {
                            return true;
                        }

                        @Override
                        public void setWriteListener(jakarta.servlet.WriteListener listener) {
                            // 同步 include 输出无需异步监听器。
                        }
                    };
                }
                return byteStream;
            }

            @Override
            public void resetBuffer() {
                JspWriter current = getOut();
                try {
                    if (current instanceof JspWriterImpl w) {
                        w.clearBuffer();
                    } else if (current instanceof BodyContentImpl bc) {
                        bc.clearBody();
                    }
                } catch (IOException e) {
                    throw new IllegalStateException("Cannot reset include buffer", e);
                }
                super.resetBuffer();
            }

            @Override
            public void flushBuffer() throws IOException {
                JspWriter current = getOut();
                if (current instanceof JspWriterImpl w) {
                    w.flush();
                }
                super.flushBuffer();
            }
        };
    }

    private JspWriter includeTargetOut() {
        return getOut();
    }

    @Override
    public void handlePageException(Exception ex) throws ServletException, IOException {
        handlePageException((Throwable) ex);
    }

    @Override
    public void handlePageException(Throwable t) throws ServletException, IOException {
        Objects.requireNonNull(t, "Throwable");
        if (errorPageURL != null) {
            // 丢弃错误页输出前尚未提交的页面缓冲，再以标准错误属性转发到 errorPage。
            JspWriter current = getOut();
            if (current instanceof JspWriterImpl w) {
                w.clearBuffer();
            } else if (current instanceof BodyContentImpl bc) {
                bc.clearBody();
            }
            request.setAttribute("jakarta.servlet.error.exception", t);
            request.setAttribute("jakarta.servlet.jsp.jspException", t);
            request.setAttribute("jakarta.servlet.error.status_code", Integer.valueOf(500));
            request.setAttribute("jakarta.servlet.error.request_uri", request.getRequestURI());
            request.setAttribute("jakarta.servlet.error.servlet_name", getServletName());
            request.setAttribute("jakarta.servlet.error.message", t.getMessage());
            RequestDispatcher rd = request.getRequestDispatcher(errorPageURL);
            if (rd != null) {
                rd.forward(request, response);
                return;
            }
        }
        if (t instanceof ServletException se) {
            throw se;
        }
        if (t instanceof IOException io) {
            throw io;
        }
        if (t instanceof RuntimeException re) {
            throw re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        throw new ServletException(t);
    }

    private String getServletName() {
        return servletConfig == null ? null : servletConfig.getServletName();
    }

    @Override
    public BodyContent pushBody() {
        BodyContent bc = new BodyContentImpl(getOut(), options.maxBodyBytes());
        outStack.push(bc);
        return bc;
    }

    @Override
    public JspWriter pushBody(Writer writer) {
        JspWriter w = writer == null ? getOut() : new JspWriterImpl(writer, 8192, true);
        outStack.push(w);
        return w;
    }

    @Override
    public JspWriter popBody() {
        return outStack.isEmpty() ? baseOut : outStack.pop();
    }

    public JspWriter baseOut() {
        return baseOut;
    }
}
