package com.openweb.owc.jsp;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 页面脚本局部变量提升（BodyTag / 迭代标签的标签体捕获修复）。
 *
 * <p>背景：taglib 模式下，自定义标签的 body 被翻译成匿名 {@code TagBody} 内部类
 * （{@code TagRuntime.execute(..., new TagBody() { public void invoke(JspWriter out) { ... } })}）。
 * 页面脚本（{@code <% %>} / {@code <%= %>}）里的方法级局部变量若在标签体内被赋值或读取，
 * 就会被匿名类捕获；JSP 规范（Jasper 把标签体内联进同一 {@code _jspService} 方法作用域）下这是合法的，
 * 但 Java 要求被内部类捕获的局部变量是 final / effectively final：
 * <ul>
 *   <li>在标签体内对页面局部变量赋值 → 非 effectively final，javac 报
 *       “local variables referenced from an inner class must be final or effectively final”；</li>
 *   <li>页面局部变量在标签体外被重复赋值、标签体内读取 → 同样报错。</li>
 * </ul>
 *
 * <p>修复：仅当页面中存在这种“跨 {@code TagBody} 边界”的局部变量时才启用新 codegen——
 * 在 {@code _jspService} 内生成 per-request 的局部持有类 {@code _OwcPageLocals}（每次请求新建，
 * 不放到 servlet 实例字段上，因此并发请求互不干扰），把需要跨边界的页面局部变量提升为持有对象字段，
 * 并把它们的声明（{@code int beg = expr;} → {@code _owcLocals._owcV1 = expr;}）与所有词法引用
 * （{@code beg} → {@code _owcLocals._owcV1}）按 Java 作用域解析后重写。标签体仍是匿名
 * {@code TagBody} 内部类，{@code TagRuntime} 的 BodyTag 生命周期
 * （EVAL_BODY_BUFFERED / setBodyContent / doInitBody / 多轮 doAfterBody + BodyContent::clearBody）
 * 完全不变；只有变量存储位置从栈帧改到 per-request 持有对象，因此标签体内外的赋值/读取看到同一份状态。
 *
 * <p>保守性：
 * <ul>
 *   <li>只处理生成代码里由 {@code new ...TagBody() {...}} 引入的捕获边界（页面脚本自己的 lambda /
 *       匿名类捕获规则仍由 javac 按 Java 语义处理，行为不变）；</li>
 *   <li>未跨 {@code TagBody} 边界、或捕获时仍是 effectively final 的局部变量保持原样；</li>
 *   <li>页面没有 {@code TagBody}（无标签/无 body）时直接原样返回，不改变任何已有页面输出；</li>
 *   <li>最终 / 参数 / catch / try-with-resources / enhanced-for / 多声明符 / {@code var} 等
 *       无法安全提升的声明仍保留为局部变量，不强行改写。</li>
 * </ul>
 *
 * <p><b>tag 文件 {@code doTag}（2026-12-30）：</b>同一捕获边界也存在于 tag 文件生成的嵌套 SimpleTag 的
 * {@code doTag()} 内（tag 文件体里的自定义标签/片段同样生成匿名 {@code TagBody}）。{@link #hoistTagFile(String)}
 * 供 {@code TagFileEmitter} 接入 tag 文件 doTag，重写规则与页面完全一致；区别只在隐式名字前导集合：
 * tag 文件隐式对象为 {@code jspContext} / {@code _owcBody} 等（无页面隐式对象 {@code page}/{@code exception}/
 * {@code _owcHandled}）。前导名字仅用于标记对方法外层隐式对象的未声明引用；脚本里显式声明的局部变量会
 * 覆盖同名前导项并照常参与提升，因此页面/tag 文件对显式局部声明的处理相同。
 * 已知语义边界：本类只重写 {@code doTag} 方法体内声明的局部变量；tag 文件的 {@code <%@ attribute %>}
 * 绑定变量（{@code _a_*} / {@code _old_*} 字段）、{@code <%! %>} 声明的成员字段、{@code <%@ variable %>}
 * 的 page scope 属性不是局部变量，不参与提升（它们本来就能被内部类直接访问）；由 {@code TagBody} 之外
 * 的 Java lambda / 匿名类捕获的变量仍按 javac 语义处理，不在此修复范围。</p>
 *
 * <p>分析器是一个针对生成代码的轻量 Java 词法/作用域扫描器：不依赖外部解析器；注释、字符串、
 * 字符/文本块字面量都被正确跳过，按花括号维护词法作用域，在语句起点识别局部变量声明（类型 + 名称 +
 * 可选初始化器），并解析括号/泛型以区分成员访问、方法调用与类型名。
 */
final class PageLocalHoister {

    /** 提升结果：重写后的 {@code _jspService} body 代码 + 需要放进 {@code _OwcPageLocals} 的字段声明。 */
    static final class Result {
        private final String code;
        private final List<String> fields;

        private Result(String code, List<String> fields) {
            this.code = code;
            this.fields = fields;
        }

        String code() {
            return code;
        }

        List<String> fields() {
            return fields;
        }
    }

    private static final Result UNCHANGED_EMPTY = new Result("", List.of());

    private PageLocalHoister() {
    }

    /**
     * 扫描生成代码并提升跨 {@code TagBody} 边界且非 effectively final 的页面局部变量。
     *
     * @param code {@code _jspService} 中 {@code try { ... }} 内的页面主体代码（由翻译器拼好）
     * @return 重写后的代码与持有字段声明；若无需提升则原样返回（{@link #fields()} 为空）。
     */
    static Result hoist(String code) {
        return hoist(code, false);
    }

    /**
     * tag 文件 {@code doTag} 的等价入口（{@code TagFileEmitter} 调用）：捕获边界与页面相同，
     * 隐式名字前导集合按 tag 文件（JSP.7.1.2：{@code jspContext}/{@code _owcBody} 等，无 {@code page}）。
     *
     * @param code tag 文件 doTag 的生成代码（含行标记，{@code try { ... }} 内层）
     * @return 重写后的代码与持有字段声明；若无需提升则原样返回（{@link #fields()} 为空）。
     */
    static Result hoistTagFile(String code) {
        return hoist(code, true);
    }

    private static Result hoist(String code, boolean tagFile) {
        if (code == null || code.isEmpty() || !code.contains("TagBody")) {
            return new Result(code == null ? "" : code, List.of());
        }
        return new Analyzer(code, tagFile).run();
    }

    // ------------------------------------------------------------------
    // 词法单元
    // ------------------------------------------------------------------

    private static final int ID = 0;
    private static final int KW = 1;
    private static final int NUM = 2;
    private static final int STR = 3;
    private static final int CHR = 4;
    private static final int OP = 5;

    private static final class Tok {
        final int kind;
        final String text;
        final int start;
        final int end;

        Tok(int kind, String text, int start, int end) {
            this.kind = kind;
            this.text = text;
            this.start = start;
            this.end = end;
        }

        @Override
        public String toString() {
            return text;
        }
    }

    private static final Set<String> KEYWORDS = new HashSet<>(Arrays.asList(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
            "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
            "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
            "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp",
            "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void",
            "volatile", "while", "true", "false", "null", "_", "yield"));

    private static final String[] MULTI_OPS = {
            ">>>=", "<<=", ">>=", "...", "->", "::", "==", "!=", "<=", ">=", "&&", "||", "++", "--",
            "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^="
    };

    private static List<Tok> tokenize(String s) {
        List<Tok> out = new ArrayList<>();
        int n = s.length();
        int i = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '/') {
                i += 2;
                while (i < n && s.charAt(i) != '\n' && s.charAt(i) != '\r') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                int e = s.indexOf("*/", i + 2);
                i = e < 0 ? n : e + 2;
                continue;
            }
            if (c == '"') {
                int st = i;
                if (s.startsWith("\"\"\"", i)) {
                    i += 3;
                    while (i < n) {
                        if (s.startsWith("\"\"\"", i) && !isEscaped(s, i)) {
                            i += 3;
                            break;
                        }
                        i++;
                    }
                } else {
                    i++;
                    while (i < n) {
                        char d = s.charAt(i);
                        if (d == '\\') {
                            i += 2;
                            continue;
                        }
                        i++;
                        if (d == '"') {
                            break;
                        }
                    }
                }
                out.add(new Tok(STR, s.substring(st, Math.min(i, n)), st, Math.min(i, n)));
                continue;
            }
            if (c == '\'') {
                int st = i;
                i++;
                while (i < n) {
                    char d = s.charAt(i);
                    if (d == '\\') {
                        i += 2;
                        continue;
                    }
                    i++;
                    if (d == '\'') {
                        break;
                    }
                }
                out.add(new Tok(CHR, s.substring(st, Math.min(i, n)), st, Math.min(i, n)));
                continue;
            }
            if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1)))) {
                int st = i;
                i++;
                while (i < n) {
                    char d = s.charAt(i);
                    if (Character.isLetterOrDigit(d) || d == '_' || d == '.') {
                        i++;
                    } else if ((d == '+' || d == '-') && i > st
                            && (s.charAt(i - 1) == 'e' || s.charAt(i - 1) == 'E')) {
                        i++;
                    } else {
                        break;
                    }
                }
                out.add(new Tok(NUM, s.substring(st, i), st, i));
                continue;
            }
            if (Character.isJavaIdentifierStart(c)) {
                int st = i;
                i++;
                while (i < n && Character.isJavaIdentifierPart(s.charAt(i))) {
                    i++;
                }
                String word = s.substring(st, i);
                out.add(new Tok(KEYWORDS.contains(word) ? KW : ID, word, st, i));
                continue;
            }
            String op = null;
            for (String cand : MULTI_OPS) {
                if (s.startsWith(cand, i)) {
                    op = cand;
                    break;
                }
            }
            if (op != null) {
                out.add(new Tok(OP, op, i, i + op.length()));
                i += op.length();
                continue;
            }
            out.add(new Tok(OP, String.valueOf(c), i, i + 1));
            i++;
        }
        return out;
    }

    private static boolean isEscaped(String s, int at) {
        int backslashes = 0;
        for (int i = at - 1; i >= 0 && s.charAt(i) == '\\'; i--) {
            backslashes++;
        }
        return (backslashes & 1) == 1;
    }

    private static int[] matchBrackets(List<Tok> toks, String open, String close) {
        int[] match = new int[toks.size()];
        Arrays.fill(match, -1);
        Deque<Integer> st = new ArrayDeque<>();
        for (int i = 0; i < toks.size(); i++) {
            String t = toks.get(i).text;
            if (toks.get(i).kind == OP && t.equals(open)) {
                st.push(i);
            } else if (toks.get(i).kind == OP && t.equals(close) && !st.isEmpty()) {
                int o = st.pop();
                match[o] = i;
                match[i] = o;
            }
        }
        return match;
    }

    // ------------------------------------------------------------------
    // 作用域 / 变量
    // ------------------------------------------------------------------

    private static final class Var {
        final String name;
        final int declTok;
        final int tagDepth;
        final String type;
        final boolean hoistable;
        final boolean hasInitializer;
        final int declStart; // offset of type start
        final int declNameEnd; // offset after variable name (incl. trailing [] if any)
        boolean captured;
        boolean assignedInCapture;
        int assignedOutside;
        boolean hoisted;
        String fieldName;
        /** Array-initializer shorthand `{...}` 的首 `{` 偏移；无则 -1（提升时需补 `new Type[]`）。 */
        int arrayInitStart = -1;

        Var(String name, int declTok, int tagDepth, String type, boolean hoistable, boolean hasInitializer,
            int declStart, int declNameEnd) {
            this.name = name;
            this.declTok = declTok;
            this.tagDepth = tagDepth;
            this.type = type;
            this.hoistable = hoistable;
            this.hasInitializer = hasInitializer;
            this.declStart = declStart;
            this.declNameEnd = declNameEnd;
        }
    }

    private static final class Scope {
        final Scope parent;
        final int tagDepth;
        final Map<String, Var> vars = new HashMap<>();

        Scope(Scope parent, int tagDepth) {
            this.parent = parent;
            this.tagDepth = tagDepth;
        }

        Var lookup(String name) {
            for (Scope s = this; s != null; s = s.parent) {
                Var v = s.vars.get(name);
                if (v != null) {
                    return v;
                }
            }
            return null;
        }
    }

    private static final class Ref {
        final int tok;
        final Var var;

        Ref(int tok, Var var) {
            this.tok = tok;
            this.var = var;
        }
    }

    /** 单个声明的解析结果（注册前）。 */
    private static final class DeclVar {
        final String name;
        final int nameTok;
        final String typeText;
        final int typeStart;
        final int nameEnd;
        final boolean hasInitializer;
        final boolean hoistable;

        DeclVar(String name, int nameTok, String typeText, int typeStart, int nameEnd,
                boolean hasInitializer, boolean hoistable) {
            this.name = name;
            this.nameTok = nameTok;
            this.typeText = typeText;
            this.typeStart = typeStart;
            this.nameEnd = nameEnd;
            this.hasInitializer = hasInitializer;
            this.hoistable = hoistable;
        }
    }

    // ------------------------------------------------------------------
    // 分析器
    // ------------------------------------------------------------------

    private static final class Analyzer {
        private final String code;
        private final List<Tok> toks;
        private final int n;
        private final int[] paren;
        private final int[] brace;
        private final int[] square;
        private final boolean tagFile;

        private final Deque<Scope> scopes = new ArrayDeque<>();
        private final List<Var> vars = new ArrayList<>();
        private final List<Ref> refs = new ArrayList<>();
        private final List<String> pendingParams = new ArrayList<>();
        private final Deque<String> parenKinds = new ArrayDeque<>();
        private final Map<Integer, List<Scope>> popBefore = new HashMap<>();
        private final Map<Integer, List<Scope>> popAfter = new HashMap<>();

        private Scope scope;
        private boolean stmtStart = true;

        Analyzer(String code, boolean tagFile) {
            this.code = code;
            this.tagFile = tagFile;
            this.toks = tokenize(code);
            this.n = toks.size();
            this.paren = matchBrackets(toks, "(", ")");
            this.brace = matchBrackets(toks, "{", "}");
            this.square = matchBrackets(toks, "[", "]");
        }

        Result run() {
            Scope root = new Scope(null, 0);
            seedPrelude(root);
            scopes.push(root);
            scope = root;

            int i = 0;
            while (i < n) {
                popScheduled(popBefore, i);
                Tok t = toks.get(i);
                String tx = t.text;

                // ---- 语句起点：尝试解析局部变量声明 ----
                // 语句起点（块内 / for-init / try 资源 / catch 参数）：尝试解析局部变量声明。
                // 注意：匿名 TagBody 类体可以出现在方法调用实参的括号内（if (TagRuntime.execute(..., new TagBody(){...}))），
                // 因此不能用“外层括号栈为空”来限制块内声明；stmtStart 本身已保证只在语句起点尝试。
                if (stmtStart) {
                    int next = tryDeclaration(i);
                    if (next > i) {
                        i = next;
                        stmtStart = false;
                        continue;
                    }
                }

                // ---- 标识符引用解析 ----
                if (t.kind == ID) {
                    boolean memberName = i > 0 && (toks.get(i - 1).text.equals(".")
                            || toks.get(i - 1).text.equals("::"));
                    boolean methodName = i + 1 < n && toks.get(i + 1).text.equals("(");
                    boolean newType = i > 0 && toks.get(i - 1).text.equals("new");
                    if (!memberName && !methodName && !newType) {
                        Var v = scope.lookup(tx);
                        if (v != null) {
                            refs.add(new Ref(i, v));
                            if (scope.tagDepth > v.tagDepth) {
                                v.captured = true;
                            }
                            if (isAssignmentTarget(code, t)) {
                                if (scope.tagDepth > v.tagDepth) {
                                    v.assignedInCapture = true;
                                } else {
                                    v.assignedOutside++;
                                }
                            }
                        }
                    }
                }

                if (tx.equals("{")) {
                    boolean tagBody = isTagBodyBrace(i);
                    Scope child = new Scope(scope, scope.tagDepth + (tagBody ? 1 : 0));
                    // 新块的方法/构造器形参（anon class 的方法、生成的 invoke(JspWriter out) 等）
                    for (String p : paramsBeforeBrace(i)) {
                        child.vars.put(p, new Var(p, -1, child.tagDepth, null, false, true, -1, -1));
                    }
                    for (String p : pendingParams) {
                        child.vars.put(p, new Var(p, -1, child.tagDepth, null, false, true, -1, -1));
                    }
                    pendingParams.clear();
                    scopes.push(child);
                    scope = child;
                    stmtStart = true;
                    i++;
                    continue;
                }
                if (tx.equals("}")) {
                    List<Scope> after = popAfter.get(i);
                    if (scopes.size() > 1) {
                        Scope popped = scopes.pop();
                        scope = scopes.peek();
                        if (popped != scope && after != null) {
                            // 同层 lambda 块的额外交互在下面统一处理
                        }
                    }
                    popScheduled(popAfter, i);
                    stmtStart = true;
                    i++;
                    continue;
                }
                if (tx.equals("(")) {
                    String prev = i > 0 ? toks.get(i - 1).text : "";
                    String kind = "other";
                    if (prev.equals("for")) {
                        kind = "for";
                    } else if (prev.equals("try")) {
                        kind = "try";
                    } else if (prev.equals("catch")) {
                        kind = "catch";
                    }
                    parenKinds.push(kind);
                    stmtStart = kind.equals("for") || kind.equals("try") || kind.equals("catch");
                    i++;
                    continue;
                }
                if (tx.equals(")")) {
                    String kind = parenKinds.isEmpty() ? "other" : parenKinds.pop();
                    if (kind.equals("catch")) {
                        String name = lastIdentifier(paren[i] + 1, i);
                        if (name != null) {
                            pendingParams.add(name);
                        }
                    } else if (kind.equals("try")) {
                        for (String name : resourceNames(paren[i] + 1, i)) {
                            pendingParams.add(name);
                        }
                    }
                    stmtStart = false;
                    i++;
                    continue;
                }
                if (tx.equals(";") || tx.equals(":")) {
                    stmtStart = true;
                    i++;
                    continue;
                }
                if (tx.equals("->")) {
                    if (!isSwitchArrow(i)) {
                        handleLambda(i);
                    }
                    stmtStart = false;
                    i++;
                    continue;
                }
                stmtStart = false;
                i++;
            }

            // ---- 判定需要提升的变量 ----
            List<Var> hoisted = new ArrayList<>();
            for (Var v : vars) {
                if (!v.captured || !v.hoistable) {
                    continue;
                }
                boolean needs;
                if (v.assignedInCapture) {
                    needs = true;
                } else if (v.hasInitializer) {
                    needs = v.assignedOutside > 0;
                } else {
                    needs = v.assignedOutside != 1;
                }
                if (needs) {
                    v.hoisted = true;
                    hoisted.add(v);
                }
            }
            if (hoisted.isEmpty()) {
                return new Result(code, List.of());
            }

            // ---- 分配唯一字段名（避免同名遮蔽冲突）----
            int idx = 0;
            List<String> fields = new ArrayList<>();
            for (Var v : hoisted) {
                v.fieldName = "_owcV" + (++idx);
                fields.add(v.type + " " + v.fieldName);
            }

            // ---- 生成编辑：声明处 + 引用处 ----
            List<int[]> edits = new ArrayList<>(); // {start, end, replaceIndex}
            List<String> replacements = new ArrayList<>();
            for (Var v : hoisted) {
                String repl = "_owcLocals." + v.fieldName;
                if (v.declTok >= 0 && v.declStart >= 0 && v.declNameEnd > v.declStart) {
                    // 声明 `Type name` → `_owcLocals.field`（保留初始化器 `= expr` 与尾随 `;`）
                    edits.add(new int[]{v.declStart, v.declNameEnd, replacements.size()});
                    replacements.add(repl);
                    if (v.arrayInitStart >= 0) {
                        // `= { ... }` → `= new Type[] { ... }`（字段赋值不是数组声明，速记不合法）
                        edits.add(new int[]{v.arrayInitStart, v.arrayInitStart, replacements.size()});
                        replacements.add("new " + v.type);
                    }
                }
            }
            for (Ref r : refs) {
                Var v = r.var;
                if (!v.hoisted) {
                    continue;
                }
                Tok t = toks.get(r.tok);
                int s = t.start;
                // 前缀 ++x / --x 也要改写为 ++_owcLocals.x
                if (s >= 2 && (code.substring(s - 2, s).equals("++") || code.substring(s - 2, s).equals("--"))) {
                    // 保持原 token 位置不变，仅替换标识符本身即可：++_owcLocals.x
                }
                edits.add(new int[]{t.start, t.end, replacements.size()});
                replacements.add("_owcLocals." + v.fieldName);
            }
            edits.sort((a, b) -> Integer.compare(a[0], b[0]));
            StringBuilder out = new StringBuilder(code.length() + 128);
            int pos = 0;
            for (int[] e : edits) {
                if (e[0] < pos) {
                    // 理论不会重叠（声明名 token 不作为引用记录）；保守跳过
                    continue;
                }
                out.append(code, pos, e[0]);
                out.append(replacements.get(e[2]));
                pos = e[1];
            }
            out.append(code, pos, code.length());
            return new Result(out.toString(), fields);
        }

        private void popScheduled(Map<Integer, List<Scope>> map, int i) {
            List<Scope> list = map.remove(i);
            if (list == null) {
                return;
            }
            for (Scope s : list) {
                if (scopes.size() > 1 && scopes.contains(s)) {
                    while (scopes.size() > 1 && scopes.peek() != s) {
                        scopes.pop();
                    }
                    if (scopes.peek() == s) {
                        scopes.pop();
                    }
                    scope = scopes.peek();
                }
            }
        }

        private void seedPrelude(Scope root) {
            // 页面 _jspService 与 tag 文件 doTag 的隐式/预声明名字不同：
            // 页面有 page/exception/_owcHandled 与 @page 的 session/pageContext；tag 文件有 jspContext/_owcBody，
            // 没有 page/exception（JSP 3.1 §JSP.7.1.2/§JSP.7.1.3）。这些名字由外层方法声明，不应被当成局部变量提升。
            // 注意：前导项只用于标记未声明的隐式引用；本方法体里显式声明同名局部变量时 tryDeclaration 会覆盖它，
            // 该局部变量仍按普通规则参与提升（tag 文件里没有 page/exception，这类同名脚本变量是合法局部变量）。
            String[] prelude = tagFile
                    ? new String[]{"request", "response", "session", "pageContext", "out", "application",
                            "config", "jspContext", "_owcBody", "_owcLocals", "_OWC_FUNCTIONS"}
                    : new String[]{"request", "response", "session", "pageContext", "out", "application",
                            "config", "page", "exception", "_owcHandled", "_owcLocals", "_OWC_FUNCTIONS"};
            for (String p : prelude) {
                root.vars.put(p, new Var(p, -1, 0, null, false, true, -1, -1));
            }
        }

        private boolean isTagBodyBrace(int i) {
            if (i < 1 || !toks.get(i - 1).text.equals(")")) {
                return false;
            }
            int open = paren[i - 1];
            if (open < 1) {
                return false;
            }
            Tok type = toks.get(open - 1);
            return type.kind == ID && (type.text.equals("TagBody") || type.text.endsWith(".TagBody"));
        }

        /** 新块 `{` 之前若是方法/构造器声明头，返回其参数名；匿名构造器调用（new Foo(x) {）不算。 */
        private List<String> paramsBeforeBrace(int braceIdx) {
            List<String> names = new ArrayList<>();
            int p = braceIdx - 1;
            int close = -1;
            if (p >= 0 && toks.get(p).text.equals(")")) {
                close = p;
            } else if (p >= 0 && toks.get(p).kind == ID) {
                // 可能是 throws A, B
                int j = p;
                while (j >= 0 && (toks.get(j).kind == ID || toks.get(j).text.equals(".") || toks.get(j).text.equals(","))) {
                    if (toks.get(j).text.equals("throws")) {
                        break;
                    }
                    j--;
                }
                if (j >= 0 && toks.get(j).text.equals("throws")) {
                    int q = j - 1;
                    if (q >= 0 && toks.get(q).text.equals(")")) {
                        close = q;
                    }
                }
            }
            if (close < 0) {
                return names;
            }
            int open = paren[close];
            if (open < 1) {
                return names;
            }
            int nameIdx = open - 1;
            Tok nameTok = toks.get(nameIdx);
            if (nameTok.kind != ID) {
                return names;
            }
            if (nameTok.text.equals("if") || nameTok.text.equals("for") || nameTok.text.equals("while")
                    || nameTok.text.equals("switch") || nameTok.text.equals("catch")
                    || nameTok.text.equals("synchronized")) {
                return names;
            }
            if (precededByNew(nameIdx)) {
                return names;
            }
            // 参数列表按顶层逗号切分，取每段最后一个标识符
            int segStart = open + 1;
            int depthParen = 0;
            int depthSquare = 0;
            int depthAngle = 0;
            for (int k = open + 1; k <= close; k++) {
                boolean end = k == close;
                if (!end) {
                    Tok tk = toks.get(k);
                    if (tk.text.equals("(")) {
                        depthParen++;
                    } else if (tk.text.equals(")")) {
                        depthParen--;
                    } else if (tk.text.equals("[")) {
                        depthSquare++;
                    } else if (tk.text.equals("]")) {
                        depthSquare--;
                    } else if (tk.text.equals("<")) {
                        depthAngle++;
                    } else if (tk.text.equals(">") && depthAngle > 0) {
                        depthAngle--;
                    } else if (tk.text.equals(",") && depthParen == 0 && depthSquare == 0 && depthAngle == 0) {
                        end = true;
                    }
                }
                if (end) {
                    String nm = lastIdentifier(segStart, k);
                    if (nm != null) {
                        names.add(nm);
                    }
                    segStart = k + 1;
                }
            }
            return names;
        }

        private boolean precededByNew(int idx) {
            int j = idx - 1;
            while (j >= 0) {
                Tok t = toks.get(j);
                if (t.kind == ID || t.text.equals(".") || t.text.equals(">") || t.text.equals("?")) {
                    j--;
                } else {
                    break;
                }
            }
            return j >= 0 && toks.get(j).text.equals("new");
        }

        private String lastIdentifier(int from, int toExclusive) {
            String last = null;
            for (int k = toExclusive - 1; k >= from; k--) {
                Tok t = toks.get(k);
                if (t.kind == ID) {
                    last = t.text;
                    break;
                }
                if (!(t.text.equals("]") || t.text.equals(">") || t.text.equals("?") || t.text.equals(".")
                        || t.kind == KW && (t.text.equals("final") || t.text.equals("extends")))) {
                    break;
                }
            }
            return last;
        }

        private List<String> resourceNames(int from, int toExclusive) {
            List<String> names = new ArrayList<>();
            int segStart = from;
            int depthParen = 0;
            int depthSquare = 0;
            int depthBrace = 0;
            for (int k = from; k <= toExclusive; k++) {
                boolean sep = k == toExclusive;
                if (!sep) {
                    Tok tk = toks.get(k);
                    if (tk.text.equals("(")) {
                        depthParen++;
                    } else if (tk.text.equals(")")) {
                        depthParen--;
                    } else if (tk.text.equals("[")) {
                        depthSquare++;
                    } else if (tk.text.equals("]")) {
                        depthSquare--;
                    } else if (tk.text.equals("{")) {
                        depthBrace++;
                    } else if (tk.text.equals("}")) {
                        depthBrace--;
                    } else if (tk.text.equals(";") && depthParen == 0 && depthSquare == 0 && depthBrace == 0) {
                        sep = true;
                    }
                }
                if (sep) {
                    int eq = -1;
                    int depth = 0;
                    for (int m = segStart; m < k; m++) {
                        String mt = toks.get(m).text;
                        if (mt.equals("(") || mt.equals("[") || mt.equals("{")) {
                            depth++;
                        } else if (mt.equals(")") || mt.equals("]") || mt.equals("}")) {
                            depth--;
                        } else if (mt.equals("=") && depth == 0) {
                            eq = m;
                            break;
                        }
                    }
                    int end = eq < 0 ? k : eq;
                    String nm = lastIdentifier(segStart, end);
                    if (nm != null) {
                        names.add(nm);
                    }
                    segStart = k + 1;
                }
            }
            return names;
        }

        private boolean isSwitchArrow(int arrowIdx) {
            for (int j = arrowIdx - 1; j >= 0; j--) {
                String tx = toks.get(j).text;
                if (tx.equals(";") || tx.equals("{") || tx.equals("}")) {
                    return false;
                }
                if (tx.equals("case") || tx.equals("default")) {
                    return true;
                }
                if (tx.equals("->")) {
                    return false;
                }
            }
            return false;
        }

        private void handleLambda(int arrowIdx) {
            List<String> names = new ArrayList<>();
            int p = arrowIdx - 1;
            if (p >= 0 && toks.get(p).text.equals(")")) {
                int open = paren[p];
                if (open >= 0) {
                    int segStart = open + 1;
                    for (int k = open + 1; k <= p; k++) {
                        if (k == p || toks.get(k).text.equals(",")) {
                            String nm = lastIdentifier(segStart, k);
                            if (nm != null) {
                                names.add(nm);
                            }
                            segStart = k + 1;
                        }
                    }
                }
            } else if (p >= 0 && toks.get(p).kind == ID) {
                names.add(toks.get(p).text);
            }
            Scope lambda = new Scope(scope, scope.tagDepth);
            for (String nm : names) {
                lambda.vars.put(nm, new Var(nm, -1, scope.tagDepth, null, false, true, -1, -1));
            }
            scopes.push(lambda);
            scope = lambda;
            int next = arrowIdx + 1;
            if (next < n && toks.get(next).text.equals("{")) {
                int close = brace[next];
                if (close > next) {
                    popAfter.computeIfAbsent(close, k -> new ArrayList<>()).add(lambda);
                }
            } else {
                // 表达式 lambda：扫描到顶层逗号/分号/闭括号，或括号内表达式结束处
                int k = next;
                int end = n;
                while (k < n) {
                    String tx = toks.get(k).text;
                    if (tx.equals("(") || tx.equals("[") || tx.equals("{")) {
                        int m = tx.equals("(") ? paren[k] : tx.equals("[") ? square[k] : brace[k];
                        if (m >= 0) {
                            k = m + 1;
                            continue;
                        }
                    }
                    if (tx.equals(",") || tx.equals(";") || tx.equals(")") || tx.equals("]") || tx.equals("}")) {
                        end = k;
                        break;
                    }
                    k++;
                }
                popBefore.computeIfAbsent(end, x -> new ArrayList<>()).add(lambda);
            }
        }

        // ---------------- 声明解析 ----------------

        private static boolean isPrimitive(String s) {
            return s.equals("int") || s.equals("long") || s.equals("short") || s.equals("byte")
                    || s.equals("char") || s.equals("boolean") || s.equals("float") || s.equals("double");
        }

        /**
         * 在语句起点解析局部变量声明。成功时注册变量并返回“类型+名称已消费完”的下一个 token 下标
         * （初始化器/分号留给主循环继续做引用解析）；不是声明返回 -1。
         */
        private int tryDeclaration(int start) {
            int j = start;
            boolean annotated = false;
            while (j < n && toks.get(j).text.equals("@")) {
                annotated = true;
                j++;
                while (j < n && (toks.get(j).kind == ID || toks.get(j).text.equals("."))) {
                    j++;
                }
                if (j < n && toks.get(j).text.equals("(")) {
                    int m = paren[j];
                    if (m < 0) {
                        return -1;
                    }
                    j = m + 1;
                }
            }
            boolean isFinal = false;
            while (j < n && toks.get(j).text.equals("final")) {
                isFinal = true;
                j++;
            }
            if (j >= n) {
                return -1;
            }
            int typeStartTok = j;
            boolean isVarType = false;
            int k = j;
            if (isPrimitive(toks.get(k).text)) {
                k++;
            } else if (toks.get(k).kind == ID) {
                if (toks.get(k).text.equals("var")) {
                    isVarType = true;
                }
                k++;
                while (true) {
                    if (k < n && toks.get(k).text.equals("<")) {
                        int g = skipAngles(k);
                        if (g < 0) {
                            break;
                        }
                        k = g;
                    }
                    if (k + 1 < n && toks.get(k).text.equals(".") && toks.get(k + 1).kind == ID) {
                        k += 2;
                        continue;
                    }
                    break;
                }
            } else {
                return -1;
            }
            while (k + 1 < n && toks.get(k).text.equals("[") && toks.get(k + 1).text.equals("]")) {
                k += 2;
            }
            int typeEndTok = k;
            if (k >= n || toks.get(k).kind != ID) {
                return -1;
            }
            int nameIdx = k;
            String name = toks.get(nameIdx).text;
            int afterName = nameIdx + 1;
            int extraArrays = 0;
            while (afterName + 1 < n && toks.get(afterName).text.equals("[")
                    && toks.get(afterName + 1).text.equals("]")) {
                extraArrays++;
                afterName += 2;
            }
            if (afterName >= n) {
                return -1;
            }
            String typeText = code.substring(toks.get(typeStartTok).start, toks.get(typeEndTok - 1).end)
                    + "[]".repeat(extraArrays);
            int declStart = toks.get(typeStartTok).start;
            int nameEnd = toks.get(afterName - 1).end;
            boolean baseHoistable = !annotated && !isFinal && !isVarType;
            String after = toks.get(afterName).text;
            if (after.equals(":")) {
                // enhanced-for 变量：不提升；注册为非可提升局部（压制外层同名变量误判）
                scope.vars.put(name, new Var(name, nameIdx, scope.tagDepth, null, false, true, -1, -1));
                return afterName; // 让主循环继续处理 `:` 与集合表达式
            }
            if (after.equals(",")) {
                // 多声明符（int a = 1, b = 2;）：保守不提升；解析其余名称并跳过到 `;`
                List<String> names = new ArrayList<>();
                names.add(name);
                int m = afterName;
                while (m < n && toks.get(m).text.equals(",")) {
                    m++;
                    while (m + 1 < n && toks.get(m).text.equals("[") && toks.get(m + 1).text.equals("]")) {
                        m += 2;
                    }
                    if (m >= n || toks.get(m).kind != ID) {
                        break;
                    }
                    names.add(toks.get(m).text);
                    m++;
                    while (m + 1 < n && toks.get(m).text.equals("[") && toks.get(m + 1).text.equals("]")) {
                        m += 2;
                    }
                    if (m < n && toks.get(m).text.equals("=")) {
                        // 跳过初始化器到顶层 `,` 或 `;`
                        int depth = 0;
                        int q = m + 1;
                        while (q < n) {
                            String qt = toks.get(q).text;
                            if (qt.equals("(") || qt.equals("[") || qt.equals("{")) {
                                depth++;
                            } else if (qt.equals(")") || qt.equals("]") || qt.equals("}")) {
                                if (depth == 0) {
                                    break;
                                }
                                depth--;
                            } else if (depth == 0 && (qt.equals(";") || qt.equals(","))) {
                                break;
                            }
                            q++;
                        }
                        m = q;
                        if (m < n && toks.get(m).text.equals(",")) {
                            continue;
                        }
                        break;
                    }
                }
                for (String nm : names) {
                    scope.vars.put(nm, new Var(nm, -1, scope.tagDepth, null, false, true, -1, -1));
                }
                return m;
            }
            boolean hasInit = after.equals("=");
            if (!hasInit && !after.equals(";") && !after.equals(")")) {
                return -1;
            }
            Var v = new Var(name, nameIdx, scope.tagDepth, typeText, baseHoistable, hasInit, declStart, nameEnd);
            if (hasInit && afterName + 1 < n && toks.get(afterName + 1).text.equals("{")) {
                // `int[] a = {1, 2};`：数组初始化器速记只允许出现在声明中；提升成字段赋值后必须改写为
                // `new int[]{1, 2}`，否则生成 `_owcLocals.x = {1, 2};` 编译失败。
                v.arrayInitStart = toks.get(afterName + 1).start;
            }
            scope.vars.put(name, v);
            vars.add(v);
            return afterName;
        }

        private int skipAngles(int openIdx) {
            int depth = 0;
            for (int k = openIdx; k < n; k++) {
                String tx = toks.get(k).text;
                if (tx.equals("<")) {
                    depth++;
                } else if (tx.equals(">")) {
                    depth--;
                    if (depth == 0) {
                        return k + 1;
                    }
                } else if (tx.equals(";") || tx.equals("{") || tx.equals("}")) {
                    return -1;
                }
            }
            return -1;
        }
    }

    /** 判断某标识符 token 是否为赋值目标（含复合赋值、前后缀 ++/--）。 */
    private static boolean isAssignmentTarget(String code, Tok t) {
        int e = t.end;
        while (e < code.length() && Character.isWhitespace(code.charAt(e))) {
            e++;
        }
        String rest = code.substring(e, Math.min(code.length(), e + 4));
        if (rest.startsWith(">>>=") || rest.startsWith(">>=") || rest.startsWith("<<=")
                || rest.startsWith("+=") || rest.startsWith("-=") || rest.startsWith("*=")
                || rest.startsWith("/=") || rest.startsWith("%=") || rest.startsWith("&=")
                || rest.startsWith("|=") || rest.startsWith("^=")) {
            return true;
        }
        if (rest.startsWith("=") && !rest.startsWith("==")) {
            return true;
        }
        if (rest.startsWith("++") || rest.startsWith("--")) {
            return true;
        }
        int s = t.start;
        while (s > 0 && Character.isWhitespace(code.charAt(s - 1))) {
            s--;
        }
        if (s >= 2) {
            String before = code.substring(s - 2, s);
            if (before.equals("++") || before.equals("--")) {
                return true;
            }
        }
        return false;
    }
}
