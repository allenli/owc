package com.openweb.owc.jsp.taglib;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * TLD {@code <function>} 模型（EL 函数 → public static 方法）。
 *
 * <p>签名格式（TLD {@code <function-signature>}）：{@code 返回类型 方法名(参数类型, ...)}，
 * 例如 {@code java.lang.String escape(java.lang.String)}。解析与校验在此完成：
 * 仅接受 <b>public static</b> 方法；不允许容器命名空间（{@code com.openweb.owc.*} / {@code java.*}）作为函数类。</p>
 */
public final class FunctionInfo {

    private static final java.util.Set<String> FORBIDDEN_PREFIXES = java.util.Set.of(
            "com.openweb.owc.", "java.", "javax.", "jakarta.", "sun.", "jdk.");

    private final String name;
    private final String functionClass;
    private final String functionSignature;
    private volatile Method resolved;

    public FunctionInfo(String name, String functionClass, String functionSignature) {
        this.name = name;
        this.functionClass = functionClass;
        this.functionSignature = functionSignature == null ? "" : functionSignature.trim();
    }

    public String name() {
        return name;
    }

    public String functionClass() {
        return functionClass;
    }

    public String functionSignature() {
        return functionSignature;
    }

    /** 解析签名（不做类加载）。返回 {方法名, 参数类型列表}；语法非法抛 IllegalArgumentException。 */
    public ParsedSignature parse() {
        String sig = functionSignature.trim();
        int open = sig.indexOf('(');
        int close = sig.lastIndexOf(')');
        if (open <= 0 || close < open) {
            throw new IllegalArgumentException("Invalid function-signature for [" + name + "]: " + sig);
        }
        String head = sig.substring(0, open).trim();
        int sp = head.lastIndexOf(' ');
        if (sp <= 0) {
            throw new IllegalArgumentException("Invalid function-signature (missing return type or name): " + sig);
        }
        String returnType = head.substring(0, sp).trim();
        String methodName = head.substring(sp + 1).trim();
        String params = sig.substring(open + 1, close).trim();
        List<String> paramTypes = new ArrayList<>();
        if (!params.isEmpty()) {
            for (String p : params.split(",")) {
                String t = p.trim();
                if (t.endsWith("...")) {
                    t = t.substring(0, t.length() - 3).trim() + "[]";
                }
                paramTypes.add(t);
            }
        }
        return new ParsedSignature(returnType, methodName, paramTypes);
    }

    public record ParsedSignature(String returnType, String methodName, List<String> parameterTypes) {
    }

    /**
     * 解析为 {@link Method}（首次调用时加载类并校验 public static）。失败抛 IllegalArgumentException。
     */
    public Method resolveMethod(ClassLoader loader) {
        Method m = resolved;
        if (m != null) {
            return m;
        }
        if (functionClass == null || functionClass.isBlank()) {
            throw new IllegalArgumentException("function-class is missing for function [" + name + "]");
        }
        for (String prefix : FORBIDDEN_PREFIXES) {
            if (functionClass.startsWith(prefix)) {
                throw new IllegalArgumentException("Forbidden function-class [" + functionClass + "] for function ["
                        + name + "]: container/JDK namespaces are not allowed");
            }
        }
        ParsedSignature ps = parse();
        Class<?> cls;
        try {
            cls = Class.forName(functionClass, false, loader);
        } catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("function-class not found for function [" + name + "]: "
                    + functionClass, e);
        }
        Class<?>[] paramClasses = new Class<?>[ps.parameterTypes().size()];
        for (int i = 0; i < paramClasses.length; i++) {
            paramClasses[i] = loadType(ps.parameterTypes().get(i), loader, name);
        }
        Method found = findMethod(cls, ps.methodName(), paramClasses);
        if (found == null) {
            throw new IllegalArgumentException("No public static method [" + ps.methodName() + "] with signature ["
                    + functionSignature + "] found in " + functionClass + " (function [" + name + "])");
        }
        int mod = found.getModifiers();
        if (!Modifier.isStatic(mod) || !Modifier.isPublic(mod)) {
            throw new IllegalArgumentException("EL function [" + name + "] must resolve to a public static method: "
                    + functionClass + "." + ps.methodName());
        }
        found.setAccessible(true);
        resolved = found;
        return found;
    }

    private static Class<?> loadType(String type, ClassLoader loader, String fn) {
        return switch (type) {
            case "boolean" -> boolean.class;
            case "byte" -> byte.class;
            case "char" -> char.class;
            case "short" -> short.class;
            case "int" -> int.class;
            case "long" -> long.class;
            case "float" -> float.class;
            case "double" -> double.class;
            case "void" -> void.class;
            default -> {
                try {
                    yield Class.forName(type, false, loader);
                } catch (ClassNotFoundException e) {
                    throw new IllegalArgumentException("Function parameter type not found for [" + fn + "]: "
                            + type, e);
                }
            }
        };
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>[] params) {
        for (Method m : cls.getMethods()) {
            if (!m.getName().equals(name) || m.getParameterCount() != params.length) {
                continue;
            }
            Class<?>[] actual = m.getParameterTypes();
            boolean ok = true;
            for (int i = 0; i < params.length; i++) {
                if (actual[i] != params[i]) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return m;
            }
        }
        return null;
    }

    @Override
    public String toString() {
        return "FunctionInfo{" + name + " -> " + functionClass + "#" + functionSignature + "}";
    }
}
