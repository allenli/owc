package com.openweb.owc.jsp;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Map;

/**
 * JSP EL 子集求值器（${...}）。
 *
 * <p>支持：字面量（字符串/数字/布尔/null）、标识符、属性/下标访问、算术 + - * / %、
 * 比较 == != &lt; &gt; &lt;= &gt;=、逻辑 &amp;&amp; || !、empty、三元 ? :、括号。
 * 隐式对象与作用域解析由 {@link Context} 提供（{@link ElRuntime} 以 request/session/application 实现）。</p>
 *
 * <p><b>legacy-only（R5.1 定位）：</b>本类仅用于显式 {@code jsp.taglib.enabled=false} 的 0.8.x
 * 旧翻译器 {@link JspTranslator} 的模板 EL 子集（默认路径由 {@code ElEngine} → Expressly 提供）。
 * 它不是 EL 5.0 完整实现、不参与 EL 5.0 TCK 350/350、也不再由 {@code jsp.el.engine} 选择
 * （该无效配置键已在 R5.1 删除）；不要将其视为默认或可回退的 EL 引擎。</p>
 */
public final class ElEvaluator {

    /** 标识符 / 属性 / 下标解析钩子。 */
    public interface Context {
        Object identifier(String name);

        Object property(Object base, String name);

        Object index(Object base, Object key);
    }

    private final String source;
    private final Context context;
    private int pos;

    private ElEvaluator(String source, Context context) {
        this.source = source;
        this.context = context;
    }

    public static Object evaluate(String expression, Context context) {
        if (expression == null) {
            return null;
        }
        ElEvaluator evaluator = new ElEvaluator(expression, context);
        Object value = evaluator.parseExpression();
        evaluator.skipWhitespace();
        if (evaluator.pos < evaluator.source.length()) {
            throw new IllegalArgumentException("Unexpected EL token at " + evaluator.pos + " in: " + expression);
        }
        return value;
    }

    // ------------------------------------------------------------------
    // 递归下降
    // ------------------------------------------------------------------

    private Object parseExpression() {
        Object condition = parseOr();
        skipWhitespace();
        if (peek() == '?') {
            pos++;
            Object whenTrue = parseExpression();
            skipWhitespace();
            expect(':');
            Object whenFalse = parseExpression();
            return truthy(condition) ? whenTrue : whenFalse;
        }
        return condition;
    }

    private Object parseOr() {
        Object left = parseAnd();
        while (true) {
            skipWhitespace();
            if (match("||")) {
                Object right = parseAnd();
                left = truthy(left) || truthy(right);
            } else {
                return left;
            }
        }
    }

    private Object parseAnd() {
        Object left = parseEquality();
        while (true) {
            skipWhitespace();
            if (match("&&")) {
                Object right = parseEquality();
                left = truthy(left) && truthy(right);
            } else {
                return left;
            }
        }
    }

    private Object parseEquality() {
        Object left = parseRelational();
        while (true) {
            skipWhitespace();
            if (match("==")) {
                left = equal(left, parseRelational());
            } else if (match("!=")) {
                left = !equal(left, parseRelational());
            } else {
                return left;
            }
        }
    }

    private Object parseRelational() {
        Object left = parseAdditive();
        while (true) {
            skipWhitespace();
            if (match("<=")) {
                left = compare(left, parseAdditive()) <= 0;
            } else if (match(">=")) {
                left = compare(left, parseAdditive()) >= 0;
            } else if (peek() == '<' && peek(1) != '=') {
                pos++;
                left = compare(left, parseAdditive()) < 0;
            } else if (peek() == '>' && peek(1) != '=') {
                pos++;
                left = compare(left, parseAdditive()) > 0;
            } else {
                return left;
            }
        }
    }

    private Object parseAdditive() {
        Object left = parseMultiplicative();
        while (true) {
            skipWhitespace();
            if (peek() == '+') {
                pos++;
                left = plus(left, parseMultiplicative());
            } else if (peek() == '-') {
                pos++;
                left = arithmetic(left, parseMultiplicative(), '-');
            } else {
                return left;
            }
        }
    }

    private Object parseMultiplicative() {
        Object left = parseUnary();
        while (true) {
            skipWhitespace();
            if (peek() == '*') {
                pos++;
                left = arithmetic(left, parseUnary(), '*');
            } else if (peek() == '/') {
                pos++;
                left = arithmetic(left, parseUnary(), '/');
            } else if (peek() == '%') {
                pos++;
                left = arithmetic(left, parseUnary(), '%');
            } else {
                return left;
            }
        }
    }

    private Object parseUnary() {
        skipWhitespace();
        if (peek() == '!') {
            pos++;
            return !truthy(parseUnary());
        }
        if (peek() == '-') {
            pos++;
            Object value = parseUnary();
            if (value instanceof Long l) {
                return -l;
            }
            if (value instanceof Integer i) {
                return -(long) i;
            }
            return -number(value);
        }
        if (matchKeyword("empty")) {
            Object value = parseUnary();
            return isEmpty(value);
        }
        return parsePostfix();
    }

    private Object parsePostfix() {
        Object value = parsePrimary();
        while (true) {
            skipWhitespace();
            if (peek() == '.') {
                pos++;
                skipWhitespace();
                String name = identifier();
                value = context.property(value, name);
            } else if (peek() == '[') {
                pos++;
                Object key = parseExpression();
                skipWhitespace();
                expect(']');
                value = context.index(value, key);
            } else {
                return value;
            }
        }
    }

    private Object parsePrimary() {
        skipWhitespace();
        char c = peek();
        if (c == '(') {
            pos++;
            Object value = parseExpression();
            skipWhitespace();
            expect(')');
            return value;
        }
        if (c == '\'' || c == '"') {
            return string();
        }
        if (c == '-' || (c >= '0' && c <= '9')) {
            return numberLiteral();
        }
        if (c == '_' || Character.isLetter(c)) {
            String name = identifier();
            return switch (name) {
                case "true" -> Boolean.TRUE;
                case "false" -> Boolean.FALSE;
                case "null" -> null;
                default -> context.identifier(name);
            };
        }
        throw new IllegalArgumentException("Unexpected EL character '" + c + "' at " + pos + " in: " + source);
    }

    // ------------------------------------------------------------------
    // 词法辅助
    // ------------------------------------------------------------------

    private String identifier() {
        int start = pos;
        while (pos < source.length()) {
            char c = source.charAt(pos);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '$') {
                pos++;
            } else {
                break;
            }
        }
        if (start == pos) {
            throw new IllegalArgumentException("Expected identifier at " + pos + " in: " + source);
        }
        return source.substring(start, pos);
    }

    private Object numberLiteral() {
        int start = pos;
        if (peek() == '-') {
            pos++;
        }
        boolean floating = false;
        while (pos < source.length() && (Character.isDigit(source.charAt(pos)) || source.charAt(pos) == '.')) {
            if (source.charAt(pos) == '.') {
                floating = true;
            }
            pos++;
        }
        String text = source.substring(start, pos);
        if (floating) {
            return Double.parseDouble(text);
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return Double.parseDouble(text);
        }
    }

    private String string() {
        char quote = source.charAt(pos++);
        StringBuilder sb = new StringBuilder();
        while (pos < source.length()) {
            char c = source.charAt(pos++);
            if (c == '\\' && pos < source.length()) {
                char next = source.charAt(pos++);
                switch (next) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    default -> sb.append(next);
                }
            } else if (c == quote) {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        throw new IllegalArgumentException("Unterminated EL string in: " + source);
    }

    private void skipWhitespace() {
        while (pos < source.length() && Character.isWhitespace(source.charAt(pos))) {
            pos++;
        }
    }

    private char peek() {
        return pos < source.length() ? source.charAt(pos) : '\0';
    }

    private char peek(int offset) {
        return pos + offset < source.length() ? source.charAt(pos + offset) : '\0';
    }

    private boolean match(String token) {
        if (source.startsWith(token, pos)) {
            pos += token.length();
            return true;
        }
        return false;
    }

    private boolean matchKeyword(String keyword) {
        if (!source.startsWith(keyword, pos)) {
            return false;
        }
        int end = pos + keyword.length();
        if (end < source.length() && (Character.isLetterOrDigit(source.charAt(end)) || source.charAt(end) == '_')) {
            return false;
        }
        pos = end;
        return true;
    }

    private void expect(char expected) {
        if (peek() != expected) {
            throw new IllegalArgumentException("Expected '" + expected + "' at " + pos + " in: " + source);
        }
        pos++;
    }

    // ------------------------------------------------------------------
    // 语义辅助
    // ------------------------------------------------------------------

    public static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0;
        }
        if (value instanceof CharSequence s) {
            return s.length() > 0;
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        if (value.getClass().isArray()) {
            return Array.getLength(value) > 0;
        }
        return true;
    }

    public static boolean isEmpty(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof CharSequence s) {
            return s.length() == 0;
        }
        if (value instanceof Collection<?> c) {
            return c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return m.isEmpty();
        }
        if (value.getClass().isArray()) {
            return Array.getLength(value) == 0;
        }
        return false;
    }

    private static double number(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (value == null) {
            return 0;
        }
        try {
            return Double.parseDouble(value.toString().trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Object plus(Object left, Object right) {
        if (left instanceof String || right instanceof String) {
            return stringify(left) + stringify(right);
        }
        return arithmetic(left, right, '+');
    }

    /** 数值运算：整型操作数（+,-,*,%,整除的 /）保持 Long；否则 Double。 */
    private static Object arithmetic(Object left, Object right, char op) {
        if (isIntegral(left) && isIntegral(right)) {
            // 整型操作数直接用 long 值计算：既避免大整数先转 double 再窄化回 long 的精度丢失，
            // 也避免对受 EL 输入影响的 double 做 (long) 窄化转换（CodeQL java/tainted-numeric-cast）。
            long l = ((Number) left).longValue();
            long r = ((Number) right).longValue();
            switch (op) {
                case '+':
                    return l + r;
                case '-':
                    return l - r;
                case '*':
                    return l * r;
                case '/':
                    // 非整除回退 double（如 10/4 → 2.5）；除零沿用 double 语义（±Infinity / NaN）。
                    if (r != 0 && l % r == 0) {
                        return l / r;
                    }
                    return (double) l / (double) r;
                case '%':
                    // 除零保留原行为（double NaN → long 0）；其余用 long 取余，避免 double 精度丢失。
                    return r == 0 ? 0L : l % r;
                default:
                    throw new IllegalArgumentException("unsupported operator " + op);
            }
        }
        double l = number(left);
        double r = number(right);
        return switch (op) {
            case '+' -> l + r;
            case '-' -> l - r;
            case '*' -> l * r;
            case '/' -> l / r;
            case '%' -> l % r;
            default -> throw new IllegalArgumentException("unsupported operator " + op);
        };
    }

    private static boolean isIntegral(Object value) {
        return value instanceof Long || value instanceof Integer || value instanceof Short
                || value instanceof Byte;
    }

    private static boolean equal(Object left, Object right) {
        if (left == null || right == null) {
            return left == right;
        }
        if (left instanceof Number && right instanceof Number) {
            return ((Number) left).doubleValue() == ((Number) right).doubleValue();
        }
        return left.equals(right) || stringify(left).equals(stringify(right));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compare(Object left, Object right) {
        if (left instanceof Number && right instanceof Number) {
            return Double.compare(((Number) left).doubleValue(), ((Number) right).doubleValue());
        }
        if (left instanceof Comparable && right != null && left.getClass().isInstance(right)) {
            return ((Comparable) left).compareTo(right);
        }
        return stringify(left).compareTo(stringify(right));
    }

    public static String stringify(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 反射式属性访问（Map/List/数组/bean getter/公开字段）。 */
    public static Object accessProperty(Object base, String name) {
        if (base == null || name == null) {
            return null;
        }
        if (base instanceof Map<?, ?> map) {
            return map.get(name);
        }
        if (base instanceof Collection<?> collection) {
            int index = Integer.parseInt(name);
            int i = 0;
            for (Object item : collection) {
                if (i++ == index) {
                    return item;
                }
            }
            return null;
        }
        if (base.getClass().isArray()) {
            return Array.get(base, Integer.parseInt(name));
        }
        String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        String boolGetter = "is" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (Method method : base.getClass().getMethods()) {
            if (method.getParameterCount() == 0
                    && (method.getName().equals(getter) || method.getName().equals(boolGetter))) {
                try {
                    return method.invoke(base);
                } catch (Exception e) {
                    throw new IllegalStateException("EL property access failed: " + name + " on "
                            + base.getClass().getName(), e);
                }
            }
        }
        try {
            java.lang.reflect.Field field = base.getClass().getField(name);
            return field.get(base);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 下标访问（Map/List/数组/字符串）。 */
    public static Object accessIndex(Object base, Object key) {
        if (base == null) {
            return null;
        }
        if (base instanceof Map<?, ?> map) {
            return map.get(key);
        }
        int index = key instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(key));
        if (base instanceof java.util.List<?> list) {
            return index >= 0 && index < list.size() ? list.get(index) : null;
        }
        if (base.getClass().isArray()) {
            return index >= 0 && index < Array.getLength(base) ? Array.get(base, index) : null;
        }
        if (base instanceof String s) {
            return index >= 0 && index < s.length() ? String.valueOf(s.charAt(index)) : null;
        }
        return null;
    }
}
