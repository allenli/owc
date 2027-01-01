package com.openweb.owc.jsp;

import java.io.IOException;
import java.io.Writer;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.openweb.owc.jsp.taglib.TaglibMapping;
import com.openweb.owc.jsp.taglib.TaglibRegistry;

/**
 * JSP 预编译器（JSP P3）：遍历 webapp 的 JSP 源 → {@link JspCompiler} 翻译 + javac 编译 → 把生成类
 * 写入输出目录（默认 {@code <webapp>/WEB-INF/classes}）并附带清单与行号映射 sidecar。
 *
 * <p>用 {@code owc-cli jspc} 命令调用（或直接通过本类 API）。与运行期 {@link JspServlet} 的语义对齐：</p>
 * <ul>
 *   <li>页面编码解析（{@link JspEncoding}）、{@code jsp-property-group} 有效选项（{@link JspPropertyGroup#resolve}，
 *       含 {@code el-ignored}/{@code scripting-invalid}/{@code trim-directive-whitespaces}/{@code is-xml}/
 *       {@code include-prelude}/{@code include-coda}/{@code page-encoding}）、静态 include 片段；</li>
 *   <li>taglib 模式默认开启（可关）：构建 {@link TaglibRegistry}（扫描 webapp/jar 的 TLD + web.xml taglib 映射），
 *       使引用自定义标签 / tag 文件 / EL 函数的页面可被预编译；</li>
 *   <li>编译 classpath = {@code WEB-INF/classes} + {@code WEB-INF/lib/*.jar} + 额外 {@code --classpath} 条目
 *       + 本模块类加载器（父）；</li>
 *   <li>产物：{@code com/openweb/owc/jsp/generated/<ClassName>.class}、
 *       {@code META-INF/owc-jsp/manifest.properties}、{@code META-INF/owc-jsp/line-maps/*.properties}、
 *       {@code META-INF/owc-jsp/src/*.java}（诊断用）。{@link JspPrecompiledIndex} / {@link JspServlet}
 *       可在运行期直接加载这些预编译类（见 {@link JspPrecompiledIndex}）。</li>
 * </ul>
 *
 * <p><b>编译目标</b>：默认只编译 {@code **\\/*.jsp}（上下文路径）。{@code *.jspf}（静态 include 片段）与
 * {@code *.tag}/{@code *.tagx}（tag 文件）会被发现并在报告中列出；它们随引用它们的页面一起被编译/校验
 * （与 Jasper JspC 语义一致：片段/tag 文件不是独立页面）。需要单独编译它们时用 {@code includePatterns}
 * 显式选择（如 {@code **\\/*.jspf}）。{@code WEB-INF/lib}、{@code WEB-INF/classes} 与隐藏目录被排除。</p>
 *
 * <p><b>边界</b>：预编译不替代运行期部署（web.xml 的 servlet/filter 映射等仍由容器处理）；预编译清单按
 * 上下文路径索引，不做 URL 重写；运行期自动加载预编译产物时若 JSP 源比清单新（development 模式）会回退
 * 为现场编译；property-group 预编译只应用调用方传入/CLI 解析的 web.xml（运行时以部署解析为准）。</p>
 */
public final class JspPrecompiler {

    /** 清单相对输出目录的路径。 */
    public static final String MANIFEST_RESOURCE = "META-INF/owc-jsp/manifest.properties";
    /** 行号映射 sidecar 目录。 */
    public static final String LINE_MAP_DIR = "META-INF/owc-jsp/line-maps";
    /** 生成 Java 源码（诊断）目录。 */
    public static final String SOURCE_DIR = "META-INF/owc-jsp/src";

    private static final String GENERATED_DIR = "com/openweb/owc/jsp/generated";

    /** 单个页面的预编译结果。 */
    public record Outcome(String jspPath, String className, boolean ok, String message,
                          String errorFile, int errorLine, String classFile) {
        /** {@code file:line} 错误位置；未知时 null。 */
        public String errorLocation() {
            return errorFile == null || errorLine <= 0 ? null : errorFile + ":" + errorLine;
        }
    }

    /** 预编译报告。 */
    public record Report(Path webappRoot, Path outDir, boolean validateOnly, List<Outcome> outcomes,
                         List<String> warnings, List<String> fragments, List<String> tagFiles,
                         int compiled, int failed, int skipped) {
        public boolean ok() {
            return failed == 0;
        }
    }

    private record Source(String ctxPath, Path file, String extension) {
    }

    private final Path webappRoot;
    private final Path outDir;
    private final boolean validateOnly;
    private final JspOptions options;
    private final List<String> extraClasspath;
    private final List<JspPropertyGroup> propertyGroups;
    private final List<TaglibMapping> taglibMappings;
    private final List<String> includePatterns;
    private final List<String> warnings = new ArrayList<>();

    private JspPrecompiler(Builder b) {
        this.webappRoot = b.webappRoot;
        this.outDir = b.outDir;
        this.validateOnly = b.validateOnly;
        this.options = b.options == null ? JspOptions.builder().taglibEnabled(true).build() : b.options;
        this.extraClasspath = b.extraClasspath == null ? List.of() : List.copyOf(b.extraClasspath);
        this.propertyGroups = b.propertyGroups == null ? List.of() : List.copyOf(b.propertyGroups);
        this.taglibMappings = b.taglibMappings == null ? List.of() : List.copyOf(b.taglibMappings);
        this.includePatterns = b.includePatterns == null ? List.of() : List.copyOf(b.includePatterns);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 预编译构建器。默认：taglib 开启；输出目录 {@code <webapp>/WEB-INF/classes}；目标 {@code **\\/*.jsp}。 */
    public static final class Builder {
        private Path webappRoot;
        private Path outDir;
        private boolean validateOnly;
        private JspOptions options;
        private List<String> extraClasspath = List.of();
        private List<JspPropertyGroup> propertyGroups = List.of();
        private List<TaglibMapping> taglibMappings = List.of();
        private List<String> includePatterns = List.of();

        public Builder webappRoot(Path webappRoot) {
            this.webappRoot = webappRoot;
            return this;
        }

        public Builder outDir(Path outDir) {
            this.outDir = outDir;
            return this;
        }

        public Builder validateOnly(boolean validateOnly) {
            this.validateOnly = validateOnly;
            return this;
        }

        public Builder options(JspOptions options) {
            this.options = options;
            return this;
        }

        public Builder extraClasspath(List<String> extraClasspath) {
            this.extraClasspath = extraClasspath == null ? List.of() : extraClasspath;
            return this;
        }

        public Builder propertyGroups(List<JspPropertyGroup> propertyGroups) {
            this.propertyGroups = propertyGroups == null ? List.of() : propertyGroups;
            return this;
        }

        public Builder taglibMappings(List<TaglibMapping> taglibMappings) {
            this.taglibMappings = taglibMappings == null ? List.of() : taglibMappings;
            return this;
        }

        /** 编译目标 glob（相对 webapp 根，如 {@code **\\/*.jsp}、{@code admin/**}）；空 = 默认只编译 {@code *.jsp}。 */
        public Builder includePatterns(List<String> includePatterns) {
            this.includePatterns = includePatterns == null ? List.of() : includePatterns;
            return this;
        }

        public Report run() throws IOException {
            if (webappRoot == null) {
                throw new IllegalArgumentException("webappRoot is required");
            }
            return new JspPrecompiler(this).execute();
        }
    }

    // ------------------------------------------------------------------

    private Report execute() throws IOException {
        Path root = webappRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new IOException("webapp directory not found: " + root);
        }
        Path out = (outDir == null ? root.resolve("WEB-INF").resolve("classes") : outDir)
                .toAbsolutePath().normalize();
        if (Files.exists(out) && !Files.isDirectory(out)) {
            throw new IOException("output path is not a directory: " + out);
        }
        List<String> resolvedExtra = new ArrayList<>();
        for (String entry : extraClasspath) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            Path p = Path.of(entry.trim()).toAbsolutePath().normalize();
            if (Files.exists(p)) {
                resolvedExtra.add(p.toString());
            } else {
                warnings.add("classpath entry not found (ignored): " + p);
            }
        }
        List<Source> discovered = discover(root, out);
        List<Pattern> patterns = new ArrayList<>();
        for (String p : includePatterns) {
            if (p != null && !p.isBlank()) {
                patterns.add(globPattern(p));
            }
        }
        List<Source> targets = new ArrayList<>();
        List<String> fragments = new ArrayList<>();
        List<String> tagFiles = new ArrayList<>();
        for (Source s : discovered) {
            boolean target = patterns.isEmpty() ? ".jsp".equals(s.extension()) : matchesAny(patterns, s.ctxPath());
            if (target) {
                targets.add(s);
            } else if (".jspf".equals(s.extension())) {
                fragments.add(s.ctxPath());
            } else {
                tagFiles.add(s.ctxPath());
            }
        }
        targets.sort(Comparator.comparing(Source::ctxPath));
        fragments.sort(Comparator.naturalOrder());
        tagFiles.sort(Comparator.naturalOrder());

        List<Outcome> outcomes = new ArrayList<>();
        List<String> outcomeWarnings = new ArrayList<>();
        Path workDir = Files.createTempDirectory("owc-jspc-");
        ClassLoader prevTccl = Thread.currentThread().getContextClassLoader();
        URLClassLoader webappCl = null;
        try {
            webappCl = buildWebappClassLoader(root, resolvedExtra);
            Thread.currentThread().setContextClassLoader(webappCl);
            TaglibRegistry registry = null;
            if (options.taglibEnabled()) {
                // P3：jspc 一并预扫/校验 TLD（与运行期同一 TaglibRegistry/TldCache）
                registry = TaglibRegistry.build(root, taglibMappings, options, webappCl);
                for (String w : registry.warnings()) {
                    outcomeWarnings.add("TLD: " + w);
                }
            }
            JspCompiler compiler = new JspCompiler(workDir, webappCl, options, registry);
            Properties manifest = new Properties();
            int compiled = 0;
            int failed = 0;
            for (Source src : targets) {
                Outcome outcome = compileOne(src, root, out, workDir, compiler, manifest, outcomeWarnings);
                outcomes.add(outcome);
                if (outcome.ok()) {
                    compiled++;
                } else {
                    failed++;
                }
            }
            if (!validateOnly && !targets.isEmpty()) {
                // 即使本轮全部失败也重写清单（count=0），避免残留上一轮已删除/已失败页面的旧条目
                Path manifestFile = out.resolve(MANIFEST_RESOURCE);
                Files.createDirectories(manifestFile.getParent());
                manifest.setProperty("manifest.version", "1");
                manifest.setProperty("manifest.count", Integer.toString(compiled));
                try (Writer w = Files.newBufferedWriter(manifestFile, StandardCharsets.UTF_8)) {
                    manifest.store(w, "OWC JSP precompiled manifest (owc jspc)");
                }
            }
            warnings.addAll(outcomeWarnings);
            return new Report(root, out, validateOnly, List.copyOf(outcomes), List.copyOf(warnings),
                    List.copyOf(fragments), List.copyOf(tagFiles), compiled, failed,
                    fragments.size() + tagFiles.size());
        } finally {
            Thread.currentThread().setContextClassLoader(prevTccl);
            if (webappCl != null) {
                try {
                    webappCl.close();
                } catch (IOException ignored) {
                    // best effort
                }
            }
            deleteRecursively(workDir);
        }
    }

    private Outcome compileOne(Source src, Path root, Path out, Path workDir, JspCompiler compiler,
                               Properties manifest, List<String> outcomeWarnings) {
        String jspPath = src.ctxPath();
        try {
            JspPropertyGroup.Resolved resolved = JspPropertyGroup.resolve(options, jspPath, propertyGroups);
            byte[] pageBytes = Files.readAllBytes(src.file());
            if (!resolved.options().isXml() && !jspPath.toLowerCase(java.util.Locale.ROOT).endsWith(".jspx")
                    && JspXmlConverter.looksLikeXmlDocument(pageBytes)) {
                resolved = new JspPropertyGroup.Resolved(
                        resolved.options().toBuilder().isXml(true).build(),
                        resolved.pageEncoding(), resolved.preludes(), resolved.codas());
            }
            Charset pageCharset;
            try {
                pageCharset = JspEncoding.resolveCharset(pageBytes, resolved.pageEncoding(), jspPath,
                        resolved.options().isXml());
            } catch (IllegalArgumentException e) {
                throw new JspCompilationException(e.getMessage(), null, e);
            }
            String source = JspEncoding.decode(pageBytes, pageCharset);
            JspOptions pageOptions = resolved.options().toBuilder().pageCharset(pageCharset.name()).build();
            if (resolved.hasFragments()) {
                if (resolved.options().isXml()) {
                    java.util.List<String> preludes = new java.util.ArrayList<>();
                    for (String prelude : resolved.preludes()) {
                        preludes.add(readStaticFragment(root, prelude, pageCharset, "include-prelude", jspPath));
                    }
                    java.util.List<String> codas = new java.util.ArrayList<>();
                    for (String coda : resolved.codas()) {
                        codas.add(readStaticFragment(root, coda, pageCharset, "include-coda", jspPath));
                    }
                    source = JspXmlConverter.injectRootIncludes(source, preludes, codas, jspPath);
                } else {
                    StringBuilder combined = new StringBuilder(source.length() + 256);
                    for (String prelude : resolved.preludes()) {
                        combined.append(readStaticFragment(root, prelude, pageCharset, "include-prelude", jspPath));
                    }
                    combined.append(source);
                    for (String coda : resolved.codas()) {
                        combined.append(readStaticFragment(root, coda, pageCharset, "include-coda", jspPath));
                    }
                    source = combined.toString();
                }
            }
            JspCompiler.CompiledJsp compiled = compiler.compile(jspPath, source,
                    (currentPath, includeFile) -> resolveInclude(root, currentPath, includeFile, pageCharset),
                    pageOptions);
            String className = compiled.className();
            Path generatedDir = findGeneratedDir(workDir, className);
            if (generatedDir == null) {
                return new Outcome(jspPath, className, false,
                        "compiled class not found in work dir for " + className, jspPath, -1, null);
            }
            if (!validateOnly) {
                // 复制页面生成类及其嵌套类（tag 文件处理器 / 匿名 TagBody 等 compiled as <ClassName>$*.class）
                Path classDestDir = out.resolve(GENERATED_DIR);
                Files.createDirectories(classDestDir);
                int copied = copyGeneratedClasses(generatedDir, className, classDestDir);
                if (copied == 0) {
                    return new Outcome(jspPath, className, false,
                            "compiled class not found in work dir for " + className, jspPath, -1, null);
                }
                Path srcDest = out.resolve(SOURCE_DIR).resolve(className + ".java");
                Files.createDirectories(srcDest.getParent());
                Files.writeString(srcDest, compiled.javaSource(), StandardCharsets.UTF_8);
                Path mapDest = out.resolve(LINE_MAP_DIR).resolve(className + ".properties");
                Files.createDirectories(mapDest.getParent());
                JspPrecompiledIndex.writeLineMap(mapDest, compiled.lineMap());
                manifest.setProperty("jsp." + jspPath + ".class", className);
                manifest.setProperty("jsp." + jspPath + ".contentType", compiled.contentType());
                manifest.setProperty("jsp." + jspPath + ".lineMap",
                        LINE_MAP_DIR + "/" + className + ".properties");
                manifest.setProperty("jsp." + jspPath + ".source",
                        SOURCE_DIR + "/" + className + ".java");
            }
            return new Outcome(jspPath, className, true, null, null, -1,
                    validateOnly ? null : GENERATED_DIR + "/" + className + ".class");
        } catch (JspCompilationException e) {
            return new Outcome(jspPath, null, false, e.getMessage(), e.jspFile(), e.jspLine(), null);
        } catch (IOException | RuntimeException e) {
            return new Outcome(jspPath, null, false, "JSP precompile I/O error: " + e, jspPath, -1, null);
        }
    }

    // ------------------------------------------------------------------
    // 发现 / 路径
    // ------------------------------------------------------------------

    private List<Source> discover(Path root, Path out) throws IOException {
        List<Source> sources = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(root) || dir.equals(out)) {
                    return FileVisitResult.CONTINUE;
                }
                Path rel = root.relativize(dir);
                String relStr = rel.toString().replace('\\', '/');
                if (relStr.equals("WEB-INF/lib") || relStr.equals("WEB-INF/classes")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                for (Path seg : rel) {
                    if (seg.toString().startsWith(".")) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!attrs.isRegularFile()) {
                    return FileVisitResult.CONTINUE;
                }
                String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                String ext = null;
                if (name.endsWith(".jsp")) {
                    ext = ".jsp";
                } else if (name.endsWith(".jspf")) {
                    ext = ".jspf";
                } else if (name.endsWith(".tag")) {
                    ext = ".tag";
                } else if (name.endsWith(".tagx")) {
                    ext = ".tagx";
                }
                if (ext != null) {
                    String rel = root.relativize(file).toString().replace('\\', '/');
                    sources.add(new Source("/" + rel, file, ext));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        return sources;
    }

    private static boolean matchesAny(List<Pattern> patterns, String ctxPath) {
        String path = ctxPath.startsWith("/") ? ctxPath.substring(1) : ctxPath;
        for (Pattern p : patterns) {
            if (p.matcher(path).matches()) {
                return true;
            }
        }
        return false;
    }

    /** 极简 glob：{@code *} 不跨 /，{@code **} 跨目录，{@code **}{@code /} 可匹配零层目录，{@code ?} 单字符。 */
    static Pattern globPattern(String glob) {
        String g = glob.trim().replace('\\', '/');
        if (g.startsWith("/")) {
            g = g.substring(1);
        }
        StringBuilder re = new StringBuilder("^");
        for (int i = 0; i < g.length(); i++) {
            char c = g.charAt(i);
            if (c == '*') {
                if (i + 1 < g.length() && g.charAt(i + 1) == '*') {
                    i++;
                    if (i + 1 < g.length() && g.charAt(i + 1) == '/') {
                        i++;
                        re.append("(?:.*/)?");
                    } else {
                        re.append(".*");
                    }
                } else {
                    re.append("[^/]*");
                }
            } else if (c == '?') {
                re.append("[^/]");
            } else {
                re.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(re.append('$').toString());
    }

    private static String resolveInclude(Path root, String currentJspPath, String includeFile,
                                         Charset pageCharset) throws IOException {
        String target;
        if (includeFile.startsWith("/")) {
            target = includeFile;
        } else {
            int slash = currentJspPath.lastIndexOf('/');
            target = currentJspPath.substring(0, slash + 1) + includeFile;
        }
        if (target.contains("..") || target.contains("\\") || target.contains("\0")) {
            throw new IOException("Illegal include path: " + target);
        }
        Path file = root.resolve(target.startsWith("/") ? target.substring(1) : target).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            throw new IOException("Include not found: " + target);
        }
        byte[] bytes = Files.readAllBytes(file);
        Charset cs;
        try {
            cs = JspEncoding.resolveFragmentCharset(bytes, pageCharset, target);
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage(), e);
        }
        return JspEncoding.decode(bytes, cs);
    }

    private String readStaticFragment(Path root, String ctxPath, Charset pageCharset, String kind, String jspPath)
            throws JspCompilationException {
        if (ctxPath == null || ctxPath.isBlank()) {
            return "";
        }
        if (!ctxPath.startsWith("/") || ctxPath.contains("..") || ctxPath.contains("\\")
                || ctxPath.contains("\0")) {
            throw new JspCompilationException("Invalid " + kind + " path [" + ctxPath + "] for " + jspPath
                    + ": must be a context-absolute path without traversal");
        }
        Path file = root.resolve(ctxPath.substring(1)).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            throw new JspCompilationException("jsp-property-group " + kind + " [" + ctxPath
                    + "] not found (" + jspPath + ")");
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            Charset cs = JspEncoding.resolveFragmentCharset(bytes, pageCharset, ctxPath);
            return JspEncoding.decode(bytes, cs);
        } catch (IOException e) {
            throw new JspCompilationException("Cannot read " + kind + " [" + ctxPath + "] for " + jspPath
                    + ": " + e.getMessage(), null, e);
        } catch (IllegalArgumentException e) {
            throw new JspCompilationException(e.getMessage(), null, e);
        }
    }

    // ------------------------------------------------------------------
    // classpath / 产物
    // ------------------------------------------------------------------

    private URLClassLoader buildWebappClassLoader(Path root, List<String> resolvedExtra) throws IOException {
        List<URL> urls = new ArrayList<>();
        Path classes = root.resolve("WEB-INF").resolve("classes");
        if (Files.isDirectory(classes)) {
            urls.add(classes.toUri().toURL());
        }
        Path lib = root.resolve("WEB-INF").resolve("lib");
        if (Files.isDirectory(lib)) {
            try (Stream<Path> jars = Files.list(lib)) {
                for (Path jar : jars.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .sorted().toList()) {
                    urls.add(jar.toUri().toURL());
                }
            }
        }
        for (String entry : resolvedExtra) {
            urls.add(Path.of(entry).toUri().toURL());
        }
        return new URLClassLoader(urls.toArray(new URL[0]), JspPrecompiler.class.getClassLoader());
    }

    /** 找到某页面编译产物目录（含 {@code <ClassName>.class} 的 generated 目录；同时含嵌套类）。 */
    private static Path findGeneratedDir(Path workDir, String className) throws IOException {
        Path jspWork = workDir.resolve("jsp");
        if (!Files.isDirectory(jspWork)) {
            return null;
        }
        String target = className + ".class";
        try (Stream<Path> walk = Files.walk(jspWork)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equals(target))
                    .map(Path::getParent)
                    .findFirst().orElse(null);
        }
    }

    /** 复制 {@code <ClassName>.class} 与全部 {@code <ClassName>$*.class}（嵌套 tag 文件处理器/匿名类）。 */
    private static int copyGeneratedClasses(Path generatedDir, String className, Path classDestDir)
            throws IOException {
        int copied = 0;
        String exact = className + ".class";
        String nestedPrefix = className + "$";
        try (Stream<Path> files = Files.list(generatedDir)) {
            for (Path f : files.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.equals(exact) || (n.startsWith(nestedPrefix) && n.endsWith(".class"));
                    })
                    .sorted().toList()) {
                Files.copy(f, classDestDir.resolve(f.getFileName().toString()),
                        StandardCopyOption.REPLACE_EXISTING);
                copied++;
            }
        }
        return copied;
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort temp cleanup
                }
            }
        } catch (IOException ignored) {
            // best effort temp cleanup
        }
    }

    /** 诊断：默认 include 模式（{@code **}{@code /*.jsp}）。 */
    public static String defaultIncludePattern() {
        return "**/*.jsp";
    }
}
