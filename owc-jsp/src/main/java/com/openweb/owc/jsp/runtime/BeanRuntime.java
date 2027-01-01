package com.openweb.owc.jsp.runtime;

import java.beans.BeanInfo;
import java.beans.IntrospectionException;
import java.beans.Introspector;
import java.beans.PropertyEditor;
import java.beans.PropertyDescriptor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.jsp.JspException;
import jakarta.servlet.jsp.PageContext;

/**
 * {@code <jsp:useBean>} / {@code <jsp:setProperty>} / {@code <jsp:getProperty>} 的 JavaBeans 运行时。
 *
 * <p>语义（对齐 JSP 3.1 §JSP.5.3/§JSP.5.4 的常用子集）：</p>
 * <ul>
 *   <li>bean 通过 {@link PageContext#findAttribute(String)} 按名查找（page → request → session → application）；</li>
 *   <li>{@code property="*"}：请求参数名与 bean 的可写属性名匹配 → 逐个赋值；</li>
 *   <li>{@code param="p"}：取 {@code request.getParameter("p")}；参数不存在 → 不修改属性（规范行为）；</li>
 *   <li>{@code value}：支持字面量 / {@code ${}} / {@code <%= %>}；先转换到属性类型再 setter；</li>
 *   <li>{@code property="x"} 且既无 {@code param} 也无 {@code value}：等同 {@code param="x"}；</li>
 *   <li>{@code getProperty}：输出 getter 值的字符串；值为 {@code null} 时输出空串（Tomcat 的
 *       {@code JspRuntimeLibrary.toString} 行为）。</li>
 * </ul>
 *
 * <p>类型转换复用 {@link TagRuntime#coerce(Object, Class, String)}（String / primitive / wrapper / char /
 * enum / BigDecimal / BigInteger）。错误统一抛 {@link JspException}（Servlet 边界包装为
 * {@code ServletException} → 500）。</p>
 *
 * <p>只支持简单属性（不支持索引属性 {@code list[0]} / 嵌套 {@code a.b}）。</p>
 */
public final class BeanRuntime {

    private BeanRuntime() {
    }

    /**
     * {@code <jsp:useBean beanName="...">}：按 JSP 规范以 {@link java.beans.Beans#instantiate} 语义创建 bean
     * （beanName 为全限定类名 → 实例化；否则按序列化资源 &lt;beanName&gt;.ser 反序列化）。
     * TCK usebean#positiveBeanNameTypeCastTest（beanName=NewCounter, type=Counter）。
     */
    public static Object createBeanByBeanName(PageContext pageContext, String beanName) throws JspException {
        if (beanName == null || beanName.isBlank()) {
            throw new JspException("<jsp:useBean> beanName is blank");
        }
        ClassLoader cl = null;
        try {
            if (pageContext != null && pageContext.getServletContext() != null) {
                cl = pageContext.getServletContext().getClassLoader();
            }
        } catch (RuntimeException ignored) {
            // fall through to TCCL
        }
        if (cl == null) {
            cl = Thread.currentThread().getContextClassLoader();
        }
        if (cl == null) {
            cl = BeanRuntime.class.getClassLoader();
        }
        try {
            return java.beans.Beans.instantiate(cl, beanName.trim());
        } catch (Exception | LinkageError e) {
            throw new JspException("Cannot create bean with beanName [" + beanName + "]: " + e, e);
        }
    }

    /** {@code <jsp:setProperty name="bean" property="*"/>}。 */
    public static void setPropertyAll(PageContext pageContext, String beanName) throws JspException {
        Object bean = requireBean(pageContext, beanName);
        HttpServletRequest request = requireRequest(pageContext);
        Map<String, PropertyDescriptor> writable = writableProperties(bean.getClass());
        // 按请求参数顺序遍历：只处理与可写属性同名的参数
        for (Map.Entry<String, String[]> entry : request.getParameterMap().entrySet()) {
            PropertyDescriptor pd = writable.get(entry.getKey());
            if (pd == null) {
                continue;
            }
            String[] values = entry.getValue();
            String value = values == null || values.length == 0 ? null : values[0];
            if (value != null) {
                setOne(bean, pd, value, beanName, pd.getName());
            }
        }
    }

    /**
     * {@code <jsp:setProperty name="bean" property="x" param="p"/>}（{@code param} 为 null 时用属性名）。
     * 请求参数不存在 → 不修改属性（JSP 规范）；存在但类型转换失败 → {@link JspException}。
     */
    public static void setPropertyFromParam(PageContext pageContext, String beanName, String property,
                                            String paramName) throws JspException {
        Object bean = requireBean(pageContext, beanName);
        PropertyDescriptor pd = requireWritable(bean.getClass(), property, beanName);
        HttpServletRequest request = requireRequest(pageContext);
        String p = paramName == null || paramName.isEmpty() ? property : paramName;
        String value = request.getParameter(p);
        if (value == null) {
            return;
        }
        setOne(bean, pd, value, beanName, property);
    }

    /** {@code <jsp:setProperty name="bean" property="x" value="..."/>}。 */
    public static void setPropertyValue(PageContext pageContext, String beanName, String property, Object value)
            throws JspException {
        Object bean = requireBean(pageContext, beanName);
        PropertyDescriptor pd = requireWritable(bean.getClass(), property, beanName);
        setOne(bean, pd, value, beanName, property);
    }

    /** {@code <jsp:getProperty name="bean" property="x"/>}：getter 值转字符串（null → "null"，同 out.print）。 */
    public static String getPropertyString(PageContext pageContext, String beanName, String property)
            throws JspException {
        Object bean = requireBean(pageContext, beanName);
        if (property == null || property.isBlank()) {
            throw new JspException("<jsp:getProperty> requires a property name");
        }
        PropertyDescriptor pd = readableProperties(bean.getClass()).get(property);
        if (pd == null || pd.getReadMethod() == null) {
            throw new JspException("No readable property [" + property + "] on bean [" + beanName + "] of type "
                    + bean.getClass().getName());
        }
        Method getter = pd.getReadMethod();
        try {
            getter.setAccessible(true);
            Object value = getter.invoke(bean);
            return String.valueOf(value);
        } catch (InvocationTargetException e) {
            throw new JspException("Getter for property [" + property + "] on bean [" + beanName + "] threw "
                    + e.getCause(), e.getCause());
        } catch (Exception e) {
            throw new JspException("Cannot read property [" + property + "] on bean [" + beanName + "]: " + e, e);
        }
    }

    /**
     * {@code <jsp:useBean beanName="...">}：按 JSP 规范用 {@link java.beans.Beans#instantiate(ClassLoader, String)}
     * 解析 beanName（类名或 {@code *.ser} 序列化资源；首个 '.' 前的路径相对 webapp classloader）。
     * beanName 是请求期表达式，调用方先求值为 String 再传入。
     */
    public static Object instantiateBean(PageContext pageContext, String beanName) throws JspException {
        if (beanName == null || beanName.isBlank()) {
            throw new JspException("<jsp:useBean> beanName must not be empty");
        }
        try {
            ClassLoader cl = pageContext instanceof PageContextImpl pc ? pc.webappClassLoader() : null;
            if (cl == null) {
                cl = Thread.currentThread().getContextClassLoader();
            }
            return java.beans.Beans.instantiate(cl, beanName.trim());
        } catch (Exception e) {
            throw new JspException("Cannot instantiate bean from beanName [" + beanName + "]: " + e, e);
        }
    }

    // ------------------------------------------------------------------

    private static Object requireBean(PageContext pageContext, String beanName) throws JspException {
        if (beanName == null || beanName.isBlank()) {
            throw new JspException("Bean name is required");
        }
        Object bean = pageContext.findAttribute(beanName);
        if (bean == null) {
            throw new JspException("Bean [" + beanName + "] not found in page/request/session/application scope");
        }
        return bean;
    }

    private static HttpServletRequest requireRequest(PageContext pageContext) throws JspException {
        if (pageContext.getRequest() instanceof HttpServletRequest http) {
            return http;
        }
        throw new JspException("jsp:setProperty requires an HttpServletRequest");
    }

    private static Map<String, PropertyDescriptor> writableProperties(Class<?> type) throws JspException {
        Map<String, PropertyDescriptor> map = new LinkedHashMap<>();
        for (PropertyDescriptor pd : describe(type)) {
            if (pd.getWriteMethod() != null && pd.getPropertyType() != null) {
                map.put(pd.getName(), pd);
            }
        }
        return map;
    }

    private static Map<String, PropertyDescriptor> readableProperties(Class<?> type) throws JspException {
        Map<String, PropertyDescriptor> map = new LinkedHashMap<>();
        for (PropertyDescriptor pd : describe(type)) {
            if (pd.getReadMethod() != null) {
                map.put(pd.getName(), pd);
            }
        }
        return map;
    }

    private static PropertyDescriptor[] describe(Class<?> type) throws JspException {
        try {
            BeanInfo info = Introspector.getBeanInfo(type, Object.class);
            return info.getPropertyDescriptors();
        } catch (IntrospectionException e) {
            throw new JspException("Cannot introspect bean type [" + type.getName() + "]: " + e.getMessage(), e);
        }
    }

    private static PropertyDescriptor requireWritable(Class<?> type, String property, String beanName)
            throws JspException {
        if (property == null || property.isBlank()) {
            throw new JspException("Property name is required for bean [" + beanName + "]");
        }
        PropertyDescriptor pd = writableProperties(type).get(property);
        if (pd == null) {
            throw new JspException("No writable property [" + property + "] on bean [" + beanName + "] of type "
                    + type.getName());
        }
        return pd;
    }

    private static void setOne(Object bean, PropertyDescriptor pd, Object raw, String beanName, String property)
            throws JspException {
        Class<?> propertyType = pd.getPropertyType();
        Object converted;
        Class<?> editorClass = pd.getPropertyEditorClass();
        if (editorClass != null && raw != null) {
            // JSP 规范：属性描述器声明了 PropertyEditor 时，用编辑器把字符串值转为属性值。
            try {
                PropertyEditor editor = (PropertyEditor) editorClass.getDeclaredConstructor().newInstance();
                editor.setAsText(raw instanceof String s ? s : String.valueOf(raw));
                converted = editor.getValue();
            } catch (Exception e) {
                throw new JspException("PropertyEditor [" + editorClass.getName() + "] failed for property ["
                        + property + "] on bean [" + beanName + "]: " + e, e);
            }
        } else {
            converted = TagRuntime.coerce(raw, propertyType, "bean property " + beanName + "." + property);
        }
        Method setter = pd.getWriteMethod();
        if (setter == null) {
            throw new JspException("No writable property [" + property + "] on bean [" + beanName + "]");
        }
        try {
            setter.setAccessible(true);
            setter.invoke(bean, converted);
        } catch (InvocationTargetException e) {
            throw new JspException("Setter for property [" + property + "] on bean [" + beanName + "] threw "
                    + e.getCause(), e.getCause());
        } catch (Exception e) {
            throw new JspException("Cannot set property [" + property + "] on bean [" + beanName + "]: " + e, e);
        }
    }
}
