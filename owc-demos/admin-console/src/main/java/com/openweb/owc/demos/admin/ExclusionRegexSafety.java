package com.openweb.owc.demos.admin;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * WAF 排除项（{@code exclusions.json} 的 {@code rules[].path/arg} 与 {@code allow[].path}）正则安全审查。
 *
 * <p>2027-01-01（CodeQL {@code java/regex-injection} #31/#32 治理）：管理台在保存排除项时会对管理员提交的
 * 正则做语法校验（{@code Pattern.compile}），这里在语法校验之外再拒绝明显的病态正则，避免「保存成功但
 * 运行期对每个请求路径/参数做灾难性回溯（ReDoS）」。实现与 {@code owc-waf} 的 {@code WafRegexSafety}
 * 保持逐行等价（admin-console 只依赖 servlet-api + jackson，不依赖 owc-waf，因此按同一策略独立承载；
 * 两处需同步演进）。</p>
 *
 * <p>JDK {@code java.util.regex} 为回溯引擎，恶意/低质规则可能引发灾难性回溯（ReDoS）。本类做**保守的静态
 * 启发式**（不保证完备；配合 WAF 每请求预算 + 单规则超时熔断兜底）：</p>
 * <ul>
 *   <li><b>经典嵌套量词</b>：被无界量词（{@code *}/{@code +}/{@code {n,}}/{@code {n,m}} m 大）包裹的分组内部，
 *       又对简单原子做了无界量词（如 {@code (a+)+}、{@code (.*)*}、{@code (\w+)+}、{@code (?:x+){2,}}），
 *       且该分组内不含交替 {@code |}（交替嵌套量词多为 CRS 合法模式，如 {@code (?:\d{1,3}\.){3}}，不在此列）；</li>
 *   <li><b>超大显式量词上界</b>：{@code {n,m}} 的 n 或 m &gt; 1000（如 {@code a{1,100000}}）；</li>
 *   <li><b>极长模式</b>：&gt; 32768 字符（CRS 4.25.2 最长约 12.3K，正常的大交替列表不拦）。</li>
 * </ul>
 *
 * <p>经此检查 CRS 4.25.2 全部 @rx 规则通过（skipped 中无 regex-safety）。已知：无法识别 {@code (a|a)+} 类
 * 交替回溯（由 WAF 预算/熔断兜底）；直接手改 exclusions.json 可绕过本校验（WafExclusions 加载时未做
 * 安全审查，属已知残余风险，见任务报告）。</p>
 */
final class ExclusionRegexSafety {

    static final int MAX_PATTERN_CHARS = 32768;
    static final int MAX_QUANTIFIER_BOUND = 1000;
    /** 外/内层 `{n,m}` 上界达到该值视作「大上界」（接近无界）。 */
    private static final int LARGE_BOUND = 100;

    private ExclusionRegexSafety() {
    }

    private static final class Frame {
        /** 组内是否存在「简单原子上的无界量词」（1 字符原子 a/. /\d/[x] 后跟 * + {n,} {n,m≥100}）。 */
        boolean simpleUnbounded;
        /** 组内是否有顶层交替 |。 */
        boolean alternation;
        /** 组内是否出现任意量词（给外层嵌套传播用）。 */
        boolean anyQuantifier;
        /** 组内顶层原子个数（仅当恰为 1 个简单原子且带无界量词时，才视作经典 (a+)+ 的「纯」组）。 */
        int topAtoms;
    }

    /** 返回 null = 通过；否则返回拒绝原因。 */
    static String check(String pattern) {
        if (pattern == null) {
            return null;
        }
        if (pattern.length() > MAX_PATTERN_CHARS) {
            return "模式过长（" + pattern.length() + " > " + MAX_PATTERN_CHARS + "）";
        }
        int n = pattern.length();
        boolean inClass = false;
        int classDepth = 0;
        Deque<Frame> stack = new ArrayDeque<>();
        // 上一个原子是否是「简单原子」（单字符字面量/转义/dot/字符类）：用于判断经典 (a+)+ 形态
        boolean lastSimpleAtom = false;
        for (int i = 0; i < n; i++) {
            char c = pattern.charAt(i);
            if (c == '\\') {
                i++; // 转义：\d \w \s \. 等 = 简单原子
                lastSimpleAtom = true;
                if (!stack.isEmpty()) {
                    stack.peek().topAtoms++;
                }
                continue;
            }
            if (inClass) {
                if (c == ']') {
                    classDepth--;
                    if (classDepth <= 0) {
                        inClass = false;
                        // 字符类计为简单原子（仅当组内容恰为「单个 class+量词」的纯组时才会按 (a+)+ 形态拦截；
                        // CRS 里多原子的 (?:[^:=]+:[^;]+;)*? 等不会命中）
                        lastSimpleAtom = true;
                        if (!stack.isEmpty()) {
                            stack.peek().topAtoms++;
                        }
                    }
                }
                continue;
            }
            if (c == '[') {
                inClass = true;
                classDepth = c == ']' ? 1 : 1;
                continue;
            }
            if (c == '|') {
                if (!stack.isEmpty()) {
                    stack.peek().alternation = true;
                }
                lastSimpleAtom = false;
                continue;
            }
            if (c == '(') {
                int j = i + 1;
                if (j < n && pattern.charAt(j) == '?') {
                    j++;
                    if (j < n) {
                        char d = pattern.charAt(j);
                        if (d == '<') {
                            if (j + 1 < n && (pattern.charAt(j + 1) == '=' || pattern.charAt(j + 1) == '!')) {
                                j += 2;
                            } else {
                                int gt = pattern.indexOf('>', j);
                                j = gt > 0 ? gt + 1 : j + 1;
                            }
                        } else if (d == '=' || d == '!' || d == '>' || d == ':') {
                            j++;
                        }
                        // 其余 (?i) 等 flag 组当作普通内容走到 ')'，不影响括号配对
                    }
                }
                i = Math.max(i, j - 1);
                stack.push(new Frame());
                lastSimpleAtom = false;
                continue;
            }
            if (c == ')') {
                Frame f = stack.isEmpty() ? null : stack.pop();
                boolean quantifiedAfter = false;
                boolean unboundedAfter = false;
                if (i + 1 < n) {
                    char d = pattern.charAt(i + 1);
                    if (d == '*' || d == '+') {
                        quantifiedAfter = true;
                        unboundedAfter = true;
                    } else if (d == '?') {
                        quantifiedAfter = true; // 可选，不是回溯放大
                    } else if (d == '{') {
                        int[] b = parseBound(pattern, i + 1);
                        if (b != null) {
                            quantifiedAfter = true;
                            if (b[0] > MAX_QUANTIFIER_BOUND || b[1] > MAX_QUANTIFIER_BOUND) {
                                return "超大显式量词上界 {" + b[0] + "," + b[1] + "}";
                            }
                            unboundedAfter = b[1] < 0 || b[1] >= LARGE_BOUND;
                        }
                    }
                }
                // 「纯」组：组内顶层恰一个简单原子 + 无界量词（a+ / .* / \w+ / 嵌套纯组）；如 (a+)、((a+))
                boolean pure = f != null && f.topAtoms == 1 && f.simpleUnbounded && !f.alternation;
                if (f != null && unboundedAfter && pure) {
                    return "嵌套量词（简单原子无界量词被无界分组量词包裹，如 (a+)+）";
                }
                if (f != null && !stack.isEmpty()) {
                    Frame parent = stack.peek();
                    parent.topAtoms++;
                    if (f.alternation) {
                        // 子组内出现交替 → 父组也视为含交替（CRS 合法复杂交替模式不按 (a+)+ 处理）
                        parent.alternation = true;
                    }
                    if (f.simpleUnbounded && pure) {
                        parent.simpleUnbounded = true;
                    }
                    if (quantifiedAfter) {
                        parent.anyQuantifier = true;
                    }
                }
                lastSimpleAtom = false;
                continue;
            }
            if (c == '*' || c == '+' || c == '?') {
                if (!stack.isEmpty()) {
                    Frame cur = stack.peek();
                    cur.anyQuantifier = true;
                    if (c != '?' && lastSimpleAtom) {
                        cur.simpleUnbounded = true;
                    }
                }
                lastSimpleAtom = false;
                continue;
            }
            if (c == '{') {
                int[] b = parseBound(pattern, i);
                if (b != null) {
                    if (b[0] > MAX_QUANTIFIER_BOUND || b[1] > MAX_QUANTIFIER_BOUND) {
                        return "超大显式量词上界 {" + b[0] + "," + b[1] + "}";
                    }
                    boolean unbounded = b[1] < 0 || b[1] >= LARGE_BOUND;
                    if (!stack.isEmpty()) {
                        Frame cur = stack.peek();
                        cur.anyQuantifier = true;
                        if (unbounded && lastSimpleAtom) {
                            cur.simpleUnbounded = true;
                        }
                    }
                    i = b[2] - 1;
                    lastSimpleAtom = false;
                    continue;
                }
                // 字面 `{`
                lastSimpleAtom = true;
                continue;
            }
            // 普通原子：单字符（除量词/分组）视作简单原子；`)` 后等已处理
            lastSimpleAtom = true;
            if (!stack.isEmpty()) {
                stack.peek().topAtoms++;
            }
        }
        return null;
    }

    /**
     * 解析 {@code {n}}、{@code {n,}}、{@code {n,m}}；返回 {@code [min, max, endIndexAfterBrace]}，
     * max = -1 表示无上界；不是量词（字面 `{`）返回 null。
     */
    private static int[] parseBound(String p, int idx) {
        int n = p.length();
        int j = idx + 1;
        if (j >= n || !Character.isDigit(p.charAt(j))) {
            return null;
        }
        int a = 0;
        while (j < n && Character.isDigit(p.charAt(j))) {
            a = a * 10 + (p.charAt(j) - '0');
            if (a > 1_000_000) {
                return new int[] {a, a, j};
            }
            j++;
        }
        if (j >= n) {
            return null;
        }
        if (p.charAt(j) == '}') {
            return new int[] {a, a, j + 1};
        }
        if (p.charAt(j) != ',') {
            return null;
        }
        j++;
        if (j < n && p.charAt(j) == '}') {
            return new int[] {a, -1, j + 1};
        }
        int b = 0;
        int startB = j;
        while (j < n && Character.isDigit(p.charAt(j))) {
            b = b * 10 + (p.charAt(j) - '0');
            if (b > 1_000_000) {
                return new int[] {a, b, j};
            }
            j++;
        }
        if (j >= n || p.charAt(j) != '}' || j == startB) {
            return null;
        }
        return new int[] {a, b, j + 1};
    }
}
