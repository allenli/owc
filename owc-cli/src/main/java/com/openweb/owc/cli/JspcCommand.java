package com.openweb.owc.cli;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.jsp.JspPrecompiler;

/**
 * {@code owc jspc}：JSP 预编译 / 校验（离线，本地命令；不访问管理 API、不联网）。
 *
 * <pre>
 * owc jspc --webapp DIR [--out DIR] [--classpath LIST] [--validate-only]
 *          [--include PATTERNS] [--webxml FILE] [--no-taglib]
 *          [--el-ignored] [--scripting-invalid] [--trim-directive-whitespaces] [--is-xml]
 * </pre>
 *
 * <p>遍历 webapp 的 {@code *.jsp}/{@code *.jspf}/{@code *.tag}/{@code *.tagx}（排除 {@code WEB-INF/lib}、
 * {@code WEB-INF/classes}、隐藏目录）。默认编译 {@code **}{@code /*.jsp}；{@code .jspf} 片段与 {@code .tag}/
 * {@code .tagx} tag 文件随引用页面一起翻译/校验并在报告中列出（可用 {@code --include} 显式选择单独编译）。
 * taglib 模式默认开启（{@code --no-taglib} 关闭）；若存在 {@code WEB-INF/web.xml}（或 {@code --webxml}），
 * 读取其中的 {@code <jsp-config>}（jsp-property-group + taglib 映射）参与预编译选项。</p>
 *
 * <p>输出目录默认 {@code <webapp>/WEB-INF/classes}：写 {@code com/openweb/owc/jsp/generated/*.class}、
 * {@code META-INF/owc-jsp/manifest.properties}、行号映射 sidecar 与生成 Java 源（诊断）。
 * {@code --validate-only} 只做翻译+编译校验，不写任何文件（临时编译目录在结束时清理）。
 * 退出码：0 成功；1 编译/校验失败（或 IO 错误）；2 用法错误（含未知选项/非法参数值）。</p>
 */
final class JspcCommand {

    static final int EXIT_OK = 0;
    static final int EXIT_ERROR = 1;
    static final int EXIT_USAGE = 2;

    private static final Set<String> KNOWN_OPTIONS = Set.of(
            "webapp", "out", "classpath", "validate-only", "include", "webxml", "taglib", "no-taglib",
            "el-ignored", "scripting-invalid", "trim-directive-whitespaces", "is-xml", "help");

    private JspcCommand() {
    }

    static int run(List<String> rest, CliOptions options, PrintStream out, PrintStream err) {
        if (options.hasFlag("help")) {
            usage(out);
            return EXIT_OK;
        }
        for (String name : options.optionNames()) {
            if (!KNOWN_OPTIONS.contains(name)) {
                return usageError(err, "unknown option '--" + name + "'");
            }
        }
        String webappArg = options.option("webapp");
        if (webappArg == null && !rest.isEmpty()) {
            webappArg = rest.get(0);
        }
        if (webappArg == null || webappArg.isBlank()) {
            return usageError(err, "--webapp DIR is required");
        }
        if (options.has("webapp") && "true".equals(webappArg)) {
            return usageError(err, "--webapp requires a directory argument");
        }
        Path webapp;
        try {
            webapp = Path.of(webappArg).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return usageError(err, "invalid --webapp path: " + e.getMessage());
        }
        if (!Files.isDirectory(webapp)) {
            return usageError(err, "--webapp is not a directory: " + webapp);
        }

        Path outDir = null;
        if (options.has("out")) {
            String outArg = options.option("out");
            if (outArg == null || outArg.isBlank() || "true".equals(outArg)) {
                return usageError(err, "--out requires a directory argument");
            }
            try {
                outDir = Path.of(outArg).toAbsolutePath().normalize();
            } catch (InvalidPathException e) {
                return usageError(err, "invalid --out path: " + e.getMessage());
            }
            if (Files.exists(outDir) && !Files.isDirectory(outDir)) {
                return usageError(err, "--out is not a directory: " + outDir);
            }
        }
        boolean validateOnly = options.hasFlag("validate-only");

        List<String> includePatterns = new ArrayList<>();
        if (options.has("include")) {
            String inc = options.option("include");
            if (inc == null || inc.isBlank() || "true".equals(inc)) {
                return usageError(err, "--include requires a comma-separated glob list");
            }
            for (String part : inc.split(",")) {
                String p = part.trim();
                if (!p.isEmpty()) {
                    includePatterns.add(p);
                }
            }
            if (includePatterns.isEmpty()) {
                return usageError(err, "--include requires a comma-separated glob list");
            }
        }

        List<String> classpath = new ArrayList<>();
        if (options.has("classpath")) {
            String cp = options.option("classpath");
            if (cp == null || cp.isBlank() || "true".equals(cp)) {
                return usageError(err, "--classpath requires a path list");
            }
            Pattern split = Pattern.compile(Pattern.quote(File.pathSeparator) + "|,");
            for (String part : split.split(cp)) {
                String p = part.trim();
                if (p.isEmpty()) {
                    continue;
                }
                Path entry;
                try {
                    entry = Path.of(p).toAbsolutePath().normalize();
                } catch (InvalidPathException e) {
                    return usageError(err, "invalid --classpath entry [" + p + "]: " + e.getMessage());
                }
                if (!Files.exists(entry)) {
                    return usageError(err, "--classpath entry does not exist: " + entry);
                }
                classpath.add(entry.toString());
            }
            if (classpath.isEmpty()) {
                return usageError(err, "--classpath requires a path list");
            }
        }

        JspcWebXml.Config webCfg = JspcWebXml.Config.empty();
        Path webxml = null;
        if (options.has("webxml")) {
            String wx = options.option("webxml");
            if (wx == null || wx.isBlank() || "true".equals(wx)) {
                return usageError(err, "--webxml requires a file argument");
            }
            try {
                webxml = Path.of(wx).toAbsolutePath().normalize();
            } catch (InvalidPathException e) {
                return usageError(err, "invalid --webxml path: " + e.getMessage());
            }
            if (!Files.isRegularFile(webxml)) {
                return usageError(err, "--webxml is not a regular file: " + webxml);
            }
        } else {
            Path auto = webapp.resolve("WEB-INF").resolve("web.xml");
            if (Files.isRegularFile(auto)) {
                webxml = auto;
            }
        }
        if (webxml != null) {
            try {
                webCfg = JspcWebXml.parse(webxml);
            } catch (IOException e) {
                err.println("owc jspc: " + e.getMessage());
                return EXIT_ERROR;
            }
        }

        JspOptions.Builder jspOptions = JspOptions.builder()
                .taglibEnabled(!options.hasFlag("no-taglib"))
                .elIgnored(options.hasFlag("el-ignored"))
                .scriptingInvalid(options.hasFlag("scripting-invalid"))
                .trimDirectiveWhitespaces(options.hasFlag("trim-directive-whitespaces"))
                .isXml(options.hasFlag("is-xml"));

        JspPrecompiler.Report report;
        try {
            report = JspPrecompiler.builder()
                    .webappRoot(webapp)
                    .outDir(outDir)
                    .validateOnly(validateOnly)
                    .options(jspOptions.build())
                    .extraClasspath(classpath)
                    .propertyGroups(webCfg.propertyGroups())
                    .taglibMappings(webCfg.taglibMappings())
                    .includePatterns(includePatterns)
                    .run();
        } catch (IOException | RuntimeException e) {
            err.println("owc jspc: " + e.getMessage());
            return EXIT_ERROR;
        }
        return printReport(report, out, err);
    }

    private static int printReport(JspPrecompiler.Report report, PrintStream out, PrintStream err) {
        for (JspPrecompiler.Outcome o : report.outcomes()) {
            if (o.ok()) {
                out.println("[OK] " + o.jspPath() + " -> " + o.className()
                        + (o.classFile() == null ? "" : " (" + o.classFile() + ")"));
            } else {
                String location = o.errorLocation();
                err.println("[FAIL] " + (location != null ? location : o.jspPath()));
                String message = o.message() == null ? "compile failed" : o.message();
                for (String line : message.split("\n")) {
                    if (!line.isBlank()) {
                        err.println("  " + line.strip());
                    }
                }
                if (o.errorLocation() == null) {
                    err.println("  (no JSP line mapping available)");
                }
            }
        }
        for (String warning : report.warnings()) {
            err.println("[WARN] " + warning);
        }
        String summary = "owc jspc: " + (report.validateOnly() ? "validate-only" : "precompile")
                + " compiled=" + report.compiled() + " failed=" + report.failed()
                + " skipped=" + report.skipped() + " (fragments=" + report.fragments().size()
                + ", tagFiles=" + report.tagFiles().size() + ")";
        if (report.validateOnly()) {
            summary += " (no files written)";
        } else {
            summary += " out=" + report.outDir();
        }
        out.println(summary);
        return report.ok() ? EXIT_OK : EXIT_ERROR;
    }

    private static int usageError(PrintStream err, String message) {
        err.println("owc jspc: " + message);
        usage(err);
        return EXIT_USAGE;
    }

    static void usage(PrintStream out) {
        out.println("""
                Usage: owc jspc --webapp DIR [options]

                Precompile / validate JSP sources of a webapp offline (no server, no network).

                Options:
                  --webapp DIR           Webapp root directory (contains *.jsp, WEB-INF/...)
                  --out DIR              Output directory for compiled classes + manifest
                                         (default: <webapp>/WEB-INF/classes)
                  --classpath LIST       Extra compile classpath entries (path-separator or comma separated)
                  --validate-only        Translate + compile only; write no files (exit 1 on any failure)
                  --include PATTERNS     Comma-separated globs (relative to webapp) for compile targets;
                                         default: **/*.jsp. *.jspf/*.tag/*.tagx are discovered and reported
                                         (compiled with the pages that reference them) unless included here.
                  --webxml FILE          web.xml for <jsp-config> property groups/taglib mappings
                                         (default: <webapp>/WEB-INF/web.xml when present)
                  --no-taglib            Disable taglib mode (TLD/custom tags/EL functions); default: enabled
                  --el-ignored           Treat EL in template text/attributes as literal
                  --scripting-invalid    Reject scriptlets/expressions/declarations
                  --trim-directive-whitespaces  Trim whitespace-only directive lines
                  --is-xml               Treat JSP sources as XML-syntax JSP documents
                  --help                 Show this help

                Output: <out>/com/openweb/owc/jsp/generated/*.class,
                        <out>/META-INF/owc-jsp/manifest.properties,
                        <out>/META-INF/owc-jsp/line-maps/*.properties,
                        <out>/META-INF/owc-jsp/src/*.java (diagnostics).
                Errors are printed as 'file:line: message' with JSP source line numbers.
                Exit codes: 0 ok; 1 compile/validate failure or I/O error; 2 usage error.""");
    }
}
