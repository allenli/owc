package com.openweb.owc.jsp;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSP P3：生成 Java 源码行号 → JSP 源（文件 + 1-based 行号）映射。
 *
 * <p>翻译器在生成 Java 源码的同一行末尾追加轻量注释标记（不改变可执行代码），例如
 * {@code out.print(x); //@OWC-JSP:0:12}；{@link Builder#parse(String)} 扫描这些标记构建映射：</p>
 * <ul>
 *   <li>{@code //@OWC-JSP:<fileId>:<line>}（行尾）：该生成 Java 行精确对应 JSP 行；</li>
 *   <li>{@code //@OWC-JSP-RUN:<fileId>:<startLine>}（独占一行）：后续生成行按行号顺序映射
 *       （用于含 Java 文本块的多行脚本，逐行行尾注释会破坏文本块）；{@code //@OWC-JSP-END} 结束；</li>
 *   <li>{@code //@OWC-JSP-REGION:<fileId>:<line>}（独占一行）：后续生成行映射到同一 JSP 行
 *       （用于自定义标签/标准动作展开出的多行样板代码），{@code //@OWC-JSP-END} 结束。</li>
 * </ul>
 *
 * <p>映射覆盖：页面/静态 include 片段/tag 文件中的 scriptlet、表达式、声明、{@code <jsp:text>} 中的 EL、
 * 带 EL/脚本表达式的标签属性（近似到标签起始行），以及自定义标签/标准动作展开的生成代码（近似到标签起始行）。
 * 编译错误用 {@link #mapNearest(int)}（javac 诊断行 → JSP 源行）；运行期异常用
 * {@link #mapThrowable(Throwable, String)}（只认 {@code com.openweb.owc.jsp.generated.*} 栈帧）。</p>
 *
 * <p>边界：XML 语法（{@code is-xml}/`.tagx`）与 {@code trim-directive-whitespaces} 在翻译前改写了源文本，
 * 映射基于改写后的行号（可能与原始文件行号有偏移）；{@code include-prelude}/{@code include-coda} 静态拼接
 * 进页面源，映射行号相对拼接后的页面源（未按片段拆分）。</p>
 */
public final class JspLineMap {

    /** JSP 源位置（文件为上下文路径，如 {@code /hello.jsp} / {@code /WEB-INF/tags/x.tag}）。 */
    public record SourcePos(String file, int line) {
        public String display() {
            return (file == null || file.isEmpty() ? "<jsp>" : file) + ":" + line;
        }
    }

    static final String EXACT_PREFIX = "//@OWC-JSP:";
    static final String RUN_PREFIX = "//@OWC-JSP-RUN:";
    static final String REGION_PREFIX = "//@OWC-JSP-REGION:";
    static final String END_MARKER = "//@OWC-JSP-END";

    private static final String GENERATED_PACKAGE = "com.openweb.owc.jsp.generated.";

    /** 空映射（单测/未启用映射的场景）。 */
    public static final JspLineMap EMPTY = new JspLineMap(new String[0], new int[] { -1 }, new int[] { 0 });

    private final String[] files;
    /** 1-based：生成 Java 行 → files 下标；-1 未映射。 */
    private final int[] fileByLine;
    private final int[] jspLineByLine;

    private JspLineMap(String[] files, int[] fileByLine, int[] jspLineByLine) {
        this.files = files;
        this.fileByLine = fileByLine;
        this.jspLineByLine = jspLineByLine;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 由「生成 Java 行 → JSP 源位置」显式映射重建（读取预编译产物 sidecar 行号表用）。 */
    static JspLineMap fromMappings(Map<Integer, SourcePos> mappings) {
        if (mappings == null || mappings.isEmpty()) {
            return EMPTY;
        }
        int max = 0;
        for (Integer key : mappings.keySet()) {
            if (key != null && key > max) {
                max = key;
            }
        }
        if (max <= 0) {
            return EMPTY;
        }
        List<String> fileList = new ArrayList<>();
        Map<String, Integer> ids = new LinkedHashMap<>();
        int[] fileByLine = new int[max + 1];
        int[] lineByLine = new int[max + 1];
        java.util.Arrays.fill(fileByLine, -1);
        for (Map.Entry<Integer, SourcePos> e : mappings.entrySet()) {
            Integer key = e.getKey();
            SourcePos pos = e.getValue();
            if (key == null || key < 1 || key > max || pos == null) {
                continue;
            }
            String file = pos.file() == null ? "" : pos.file();
            Integer fid = ids.get(file);
            if (fid == null) {
                fid = fileList.size();
                fileList.add(file);
                ids.put(file, fid);
            }
            fileByLine[key] = fid;
            lineByLine[key] = pos.line();
        }
        return new JspLineMap(fileList.toArray(new String[0]), fileByLine, lineByLine);
    }

    /** 精确映射：生成 Java 行号（1-based）→ JSP 源位置；未映射返回 null。 */
    public SourcePos map(int javaLine) {
        if (javaLine < 1 || javaLine >= fileByLine.length) {
            return null;
        }
        int fid = fileByLine[javaLine];
        if (fid < 0 || fid >= files.length) {
            return null;
        }
        return new SourcePos(files[fid], jspLineByLine[javaLine]);
    }

    /**
     * 就近映射：精确未命中时优先向前、再向后找最近的有映射生成行（javac 诊断常落在语句续行/样板行上）。
     */
    public SourcePos mapNearest(int javaLine) {
        int max = fileByLine.length - 1;
        if (max <= 0 || files.length == 0) {
            return null;
        }
        int clamped = Math.max(1, Math.min(javaLine, max));
        SourcePos hit = map(clamped);
        if (hit != null) {
            return hit;
        }
        for (int d = 1; d <= max; d++) {
            int lo = clamped - d;
            if (lo >= 1) {
                hit = map(lo);
                if (hit != null) {
                    return hit;
                }
            }
            int hi = clamped + d;
            if (hi <= max) {
                hit = map(hi);
                if (hit != null) {
                    return hit;
                }
            }
        }
        return null;
    }

    /**
     * 栈帧映射：只接受本引擎生成类（{@code com.openweb.owc.jsp.generated.*}）的栈帧，其它类（JDK、runtime、
     * 应用类）返回 null。{@code generatedClassName} 非空时只认该页面生成类及其嵌套类（tag 文件处理器）。
     */
    public SourcePos map(StackTraceElement element, String generatedClassName) {
        if (element == null || element.getLineNumber() <= 0 || !isGeneratedFrame(element, generatedClassName)) {
            return null;
        }
        return mapNearest(element.getLineNumber());
    }

    public SourcePos map(StackTraceElement element) {
        return map(element, null);
    }

    /** 异常（含 cause 链）中第一个可映射的生成类栈帧 → JSP 源位置；无则 null。 */
    public SourcePos mapThrowable(Throwable error, String generatedClassName) {
        if (error == null) {
            return null;
        }
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 32) {
            for (StackTraceElement element : current.getStackTrace()) {
                SourcePos pos = map(element, generatedClassName);
                if (pos != null) {
                    return pos;
                }
            }
            current = current.getCause();
        }
        return null;
    }

    public SourcePos mapThrowable(Throwable error) {
        return mapThrowable(error, null);
    }

    /**
     * 把异常栈里可映射的生成类栈帧替换为 {@code JSP 源文件:行号}（只用于服务端日志/诊断，不写回客户端）。
     */
    public String formatThrowable(Throwable error, String generatedClassName) {
        if (error == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        String indent = "";
        while (current != null && depth++ < 32) {
            sb.append(indent).append(current.getClass().getName());
            if (current.getMessage() != null) {
                sb.append(": ").append(current.getMessage());
            }
            sb.append('\n');
            for (StackTraceElement element : current.getStackTrace()) {
                SourcePos pos = map(element, generatedClassName);
                if (pos != null) {
                    sb.append(indent).append("\tat ").append(pos.display()).append(" (")
                            .append(element.getClassName()).append('.').append(element.getMethodName())
                            .append(")\n");
                } else {
                    sb.append(indent).append("\tat ").append(element).append('\n');
                }
            }
            current = current.getCause();
            indent = indent + "Caused by: ";
        }
        return sb.toString();
    }

    public String formatThrowable(Throwable error) {
        return formatThrowable(error, null);
    }

    /** 已映射的生成 Java 行数（诊断/测试）。 */
    public int mappedLineCount() {
        int n = 0;
        for (int i = 1; i < fileByLine.length; i++) {
            if (fileByLine[i] >= 0) {
                n++;
            }
        }
        return n;
    }

    /** 全部映射（生成 Java 行号 → JSP 源位置；只读快照）。 */
    public Map<Integer, SourcePos> mappings() {
        Map<Integer, SourcePos> out = new LinkedHashMap<>();
        for (int i = 1; i < fileByLine.length; i++) {
            SourcePos pos = map(i);
            if (pos != null) {
                out.put(i, pos);
            }
        }
        return Collections.unmodifiableMap(out);
    }

    private static boolean isGeneratedFrame(StackTraceElement element, String generatedClassName) {
        String cn = element.getClassName();
        if (cn == null || !cn.startsWith(GENERATED_PACKAGE)) {
            return false;
        }
        if (generatedClassName == null || generatedClassName.isEmpty()) {
            return true;
        }
        String full = GENERATED_PACKAGE + generatedClassName;
        return cn.equals(full) || cn.startsWith(full + "$");
    }

    // ------------------------------------------------------------------
    // 标记生成与解析
    // ------------------------------------------------------------------

    /** 标记构建器：翻译器用它生成行标记，并在翻译结束调用 {@link #parse(String)} 得到映射。 */
    public static final class Builder {

        private final List<String> files = new ArrayList<>();
        private final Map<String, Integer> fileIds = new LinkedHashMap<>();

        private Builder() {
        }

        public int fileId(String file) {
            String key = file == null ? "" : file;
            Integer existing = fileIds.get(key);
            if (existing != null) {
                return existing;
            }
            int id = files.size();
            files.add(key);
            fileIds.put(key, id);
            return id;
        }

        private String spec(String file, int line) {
            return fileId(file) + ":" + line;
        }

        /** 行尾精确标记（前置空格；追加在生成语句/原始脚本行末尾）。 */
        public String exactSuffix(String file, int line) {
            return " " + EXACT_PREFIX + spec(file, line);
        }

        /** 独占一行的 RUN 标记：后续生成行按行号顺序映射到 JSP 行。 */
        public String runMarker(String file, int line) {
            return RUN_PREFIX + spec(file, line) + "\n";
        }

        /** 独占一行的 REGION 标记：后续生成行都映射到同一 JSP 行，直到下一个标记或 END。 */
        public String regionMarker(String file, int line) {
            return REGION_PREFIX + spec(file, line) + "\n";
        }

        /** 结束 RUN/REGION 区间。 */
        public String endMarker() {
            return END_MARKER + "\n";
        }

        /**
         * 给一段原始 JSP 代码（scriptlet/表达式/声明）的每一行追加行尾精确标记。
         * 若代码含 Java 文本块（{@code """}），逐行追加注释会改变文本块内容 → 退化为 RUN 标记。
         *
         * @param code      原始 Java 代码（可含换行，可不以换行结尾）
         * @param firstLine 代码第一行对应的 JSP 源行号（1-based）
         * @return 带标记的代码，保证以换行结尾（与原 {@code append(raw).append('\n')} 行数一致）
         */
        public String annotate(String code, int firstLine, String file) {
            String raw = code == null ? "" : code;
            if (raw.isEmpty()) {
                return " " + EXACT_PREFIX + spec(file, firstLine) + "\n";
            }
            if (raw.contains("\"\"\"")) {
                StringBuilder sb = new StringBuilder(raw.length() + 64);
                sb.append(runMarker(file, firstLine));
                sb.append(raw);
                if (!raw.endsWith("\n")) {
                    sb.append('\n');
                }
                sb.append(endMarker());
                return sb.toString();
            }
            StringBuilder sb = new StringBuilder(raw.length() + 64 * (raw.length() / 8 + 1));
            int i = 0;
            int line = firstLine;
            int n = raw.length();
            while (i <= n) {
                int nl = raw.indexOf('\n', i);
                String part;
                if (nl < 0) {
                    part = raw.substring(i);
                    i = n + 1;
                } else {
                    part = raw.substring(i, nl);
                    i = nl + 1;
                }
                if (part.endsWith("\r")) {
                    part = part.substring(0, part.length() - 1);
                }
                sb.append(part).append(" ").append(EXACT_PREFIX).append(spec(file, line)).append('\n');
                line++;
                if (i > n) {
                    break;
                }
            }
            return sb.toString();
        }

        /** 扫描带标记的生成 Java 源码，建立「生成 Java 行 → JSP 源行」映射。 */
        public JspLineMap parse(String javaSource) {
            String[] sourceFiles = files.toArray(new String[0]);
            String[] lines = (javaSource == null ? "" : javaSource).split("\n", -1);
            int n = lines.length;
            int[] fileByLine = new int[n + 1];
            int[] lineByLine = new int[n + 1];
            java.util.Arrays.fill(fileByLine, -1);
            int regionFile = -1;
            int regionLine = 0;
            int runFile = -1;
            int runLine = 0;
            int runOffset = 0;
            for (int ln = 1; ln <= n; ln++) {
                String raw = lines[ln - 1];
                String s = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
                String t = s.trim();
                if (t.equals(END_MARKER)) {
                    regionFile = -1;
                    runFile = -1;
                    continue;
                }
                if (t.startsWith(RUN_PREFIX) || t.startsWith(REGION_PREFIX)) {
                    boolean run = t.startsWith(RUN_PREFIX);
                    String rest = t.substring((run ? RUN_PREFIX : REGION_PREFIX).length());
                    int[] parsed = parseSpec(rest.trim());
                    if (parsed != null) {
                        if (run) {
                            runFile = parsed[0];
                            runLine = parsed[1];
                            runOffset = 0;
                            regionFile = -1;
                        } else {
                            regionFile = parsed[0];
                            regionLine = parsed[1];
                            runFile = -1;
                        }
                    }
                    continue;
                }
                int idx = s.lastIndexOf(EXACT_PREFIX);
                boolean exact = false;
                if (idx >= 0) {
                    int[] parsed = parseSpec(s.substring(idx + EXACT_PREFIX.length()).trim());
                    if (parsed != null) {
                        fileByLine[ln] = parsed[0];
                        lineByLine[ln] = parsed[1];
                        exact = true;
                    }
                }
                if (exact) {
                    continue;
                }
                if (regionFile >= 0) {
                    fileByLine[ln] = regionFile;
                    lineByLine[ln] = regionLine;
                } else if (runFile >= 0) {
                    fileByLine[ln] = runFile;
                    lineByLine[ln] = runLine + runOffset;
                    runOffset++;
                }
            }
            return new JspLineMap(sourceFiles, fileByLine, lineByLine);
        }

        private static int[] parseSpec(String text) {
            int colon = text.indexOf(':');
            if (colon <= 0) {
                return null;
            }
            try {
                int fid = Integer.parseInt(text.substring(0, colon).trim());
                int line = Integer.parseInt(text.substring(colon + 1).trim());
                if (fid < 0 || line <= 0) {
                    return null;
                }
                return new int[] { fid, line };
            } catch (NumberFormatException e) {
                return null;
            }
        }

        /** 源文本 offset → 1-based 行号。 */
        public static int lineAt(String source, int offset) {
            if (source == null || source.isEmpty()) {
                return 1;
            }
            int end = Math.max(0, Math.min(offset, source.length()));
            int line = 1;
            for (int i = 0; i < end; i++) {
                if (source.charAt(i) == '\n') {
                    line++;
                }
            }
            return line;
        }
    }
}
