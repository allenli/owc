package com.openweb.owc.jsp.el;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.openweb.owc.jsp.taglib.FunctionInfo;

/**
 * 一个 JSP 翻译单元（页面）可用的 EL 函数表：{@code prefix:name → public static Method}。
 *
 * <p>由 {@code JspTranslator} 根据本页 {@code <%@ taglib %>} 声明的 TLD {@code <function>} 生成；
 * 生成代码里体现为 {@code private static final JspFunctions _OWC_FUNCTIONS = JspFunctions.of(...)}。</p>
 *
 * <p>条目格式：{@code "prefix:name=className#signature"}（如
 * {@code "fn:length=java.lang.String#length(java.lang.Object)"}）。</p>
 */
public final class JspFunctions {

    public static final JspFunctions EMPTY = new JspFunctions(new String[0]);

    private final String[] entries;
    private final Map<String, Method> cache = new ConcurrentHashMap<>();
    private final Map<String, String> failures = new ConcurrentHashMap<>();

    private JspFunctions(String[] entries) {
        this.entries = entries;
    }

    public static JspFunctions of(String... entries) {
        if (entries == null || entries.length == 0) {
            return EMPTY;
        }
        return new JspFunctions(entries.clone());
    }

    /** 同 {@link #of(String...)}（生成代码可读性用）。 */
    public static JspFunctions parse(String... entries) {
        return of(entries);
    }

    public boolean isEmpty() {
        return entries.length == 0;
    }

    /**
     * 解析 {@code prefix:localName} 对应的静态方法。未声明返回 null（EL 会报找不到函数）。
     * 签名不合法/类找不到 → IllegalArgumentException（调用方转 ELException）。
     */
    public Method resolve(String prefix, String localName, ClassLoader loader) {
        String key = prefix + ":" + localName;
        Method m = cache.get(key);
        if (m != null) {
            return m;
        }
        String failure = failures.get(key);
        if (failure != null) {
            throw new IllegalArgumentException(failure);
        }
        for (String e : entries) {
            int eq = e.indexOf('=');
            if (eq <= 0 || !e.substring(0, eq).equals(key)) {
                continue;
            }
            String rhs = e.substring(eq + 1);
            int hash = rhs.indexOf('#');
            if (hash <= 0) {
                continue;
            }
            String className = rhs.substring(0, hash);
            String signature = rhs.substring(hash + 1);
            try {
                FunctionInfo info = new FunctionInfo(localName, className, signature);
                Method resolved = info.resolveMethod(loader);
                cache.put(key, resolved);
                return resolved;
            } catch (RuntimeException ex) {
                failures.put(key, ex.getMessage() == null ? ex.toString() : ex.getMessage());
                throw ex;
            }
        }
        return null;
    }

    /** 已声明条目（诊断）。 */
    public String[] entries() {
        return entries.clone();
    }

    /**
     * 按值相等：条目序列（声明顺序）相同即相等。用于 {@code ElEngine.context()} 判断是否可复用
     * PageContext 缓存的 {@link JspElContext}（同值不同实例不丢 VariableMapper）。
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        return o instanceof JspFunctions other && Arrays.equals(entries, other.entries);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(entries);
    }
}
