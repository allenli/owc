package com.openweb.owc.jsp;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * JSP 编译器：JSP → Java 源码（{@link JspTranslator}）→ JDK javac 编译 → 类加载。
 *
 * <p>自研编译器管线，仅使用 JDK 自带 {@code javax.tools.JavaCompiler}（不引入 ECJ/Jasper）。</p>
 */
public final class JspCompiler {

    private final Path workDir;
    private final ClassLoader parentClassLoader;
    private final JspOptions options;
    private final com.openweb.owc.jsp.taglib.TaglibRegistry registry;

    /**
     * 编译结果：类名、生成的 Java 源码、页面 contentType、已加载的 Servlet 类；
     * 2026-12-26 P3 新增 {@code lineMap}（生成 Java 行 → JSP 源行；供编译错误/运行期异常映射）。
     */
    public record CompiledJsp(String className, String javaSource, String contentType, Class<?> servletClass,
                              JspLineMap lineMap) {
        public CompiledJsp(String className, String javaSource, String contentType, Class<?> servletClass) {
            this(className, javaSource, contentType, servletClass, JspLineMap.EMPTY);
        }
    }

    public JspCompiler(Path workDir) {
        this(workDir, JspCompiler.class.getClassLoader(), JspOptions.defaults(), null);
    }

    public JspCompiler(Path workDir, ClassLoader parentClassLoader) {
        this(workDir, parentClassLoader, JspOptions.defaults(), null);
    }

    public JspCompiler(Path workDir, ClassLoader parentClassLoader, JspOptions options,
                       com.openweb.owc.jsp.taglib.TaglibRegistry registry) {
        this.workDir = workDir.toAbsolutePath().normalize();
        this.parentClassLoader = parentClassLoader == null
                ? JspCompiler.class.getClassLoader() : parentClassLoader;
        this.options = options == null ? JspOptions.defaults() : options;
        this.registry = registry;
    }

    public Path workDir() {
        return workDir;
    }

    public CompiledJsp compile(String jspPath, String jspSource, JspTranslator.IncludeResolver resolver)
            throws JspCompilationException {
        return compile(jspPath, jspSource, resolver, options);
    }

    /**
     * 用「有效 options」（如 jsp-property-group 覆盖后的 el-ignored / scripting-invalid）翻译并编译一个 JSP。
     */
    public CompiledJsp compile(String jspPath, String jspSource, JspTranslator.IncludeResolver resolver,
                               JspOptions effectiveOptions) throws JspCompilationException {
        JspOptions eff = effectiveOptions == null ? options : effectiveOptions;
        JspTranslator.Result translated;
        try {
            translated = JspTranslator.translate(jspPath, jspSource, resolver, eff, registry);
        } catch (RuntimeException e) {
            String where = jspPath;
            JspCompilationException ex;
            if (e instanceof JspTranslationException te && te.jspLine() > 0) {
                where = te.jspFile() + ":" + te.jspLine();
                ex = new JspCompilationException("JSP translation failed for " + where + ": " + e.getMessage(),
                        null, e);
                ex.withJspLocation(te.jspFile(), te.jspLine());
            } else {
                ex = new JspCompilationException("JSP translation failed for " + jspPath + ": " + e.getMessage(),
                        null, e);
                ex.withJspLocation(jspPath, -1);
            }
            throw ex;
        }
        String hash = shortHash(jspPath);
        Path baseDir = workDir.resolve("jsp").resolve(hash);
        Path srcDir = baseDir.resolve("src");
        Path classesDir = baseDir.resolve("classes");
        try {
            Files.createDirectories(classesDir);
        } catch (IOException e) {
            throw new JspCompilationException("Cannot create JSP work dir [" + classesDir + "]: " + e, e);
        }
        Path sourceFile = srcDir.resolve("com").resolve("openweb").resolve("owc").resolve("jsp")
                .resolve("generated").resolve(translated.className() + ".java");
        try {
            Files.createDirectories(sourceFile.getParent());
            Files.writeString(sourceFile, translated.javaSource(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new JspCompilationException("Cannot write generated JSP source: " + e, e);
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new JspCompilationException("JDK JavaCompiler unavailable (OWC requires a JDK to compile JSP)");
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager =
                     compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            List<String> options = new ArrayList<>();
            options.add("-d");
            options.add(classesDir.toString());
            options.add("-encoding");
            options.add("UTF-8");
            options.add("-proc:none");
            options.add("-nowarn");
            String classpath = buildClasspath();
            if (!classpath.isEmpty()) {
                options.add("-classpath");
                options.add(classpath);
            }
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjects(sourceFile.toFile());
            Boolean ok = compiler.getTask(null, fileManager, diagnostics, options, null, units).call();
            if (!Boolean.TRUE.equals(ok)) {
                StringBuilder message = new StringBuilder("JSP compilation failed for " + jspPath + ":");
                String firstFile = null;
                int firstLine = -1;
                for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
                    if (diagnostic.getKind() != Diagnostic.Kind.ERROR) {
                        continue;
                    }
                    long generatedLine = diagnostic.getLineNumber();
                    // P3：javac 诊断行（生成 Java）→ JSP 源行；未映射时保留生成行号并标注
                    JspLineMap.SourcePos pos = translated.lineMap()
                            .mapNearest((int) Math.max(0, Math.min(Integer.MAX_VALUE, generatedLine)));
                    String text = diagnostic.getMessage(Locale.ROOT);
                    if (pos != null) {
                        message.append("\n  ").append(pos.file()).append(':').append(pos.line()).append(": ")
                                .append(text);
                        if (firstLine < 0) {
                            firstFile = pos.file();
                            firstLine = pos.line();
                        }
                    } else {
                        message.append("\n  ").append(jspPath).append(" (generated Java line ")
                                .append(generatedLine).append("): ").append(text);
                        if (firstFile == null) {
                            firstFile = jspPath;
                        }
                    }
                }
                JspCompilationException ex = new JspCompilationException(message.toString(),
                        translated.javaSource());
                if (firstFile != null) {
                    ex.withJspLocation(firstFile, firstLine);
                }
                throw ex;
            }
        } catch (IOException e) {
            throw new JspCompilationException("JSP compilation I/O error: " + e.getMessage(),
                    translated.javaSource(), e);
        }

        try {
            URLClassLoader loader = new URLClassLoader(new URL[] {classesDir.toUri().toURL()}, parentClassLoader);
            Class<?> servletClass = loader.loadClass("com.openweb.owc.jsp.generated." + translated.className());
            return new CompiledJsp(translated.className(), translated.javaSource(),
                    translated.contentType(), servletClass, translated.lineMap());
        } catch (Exception e) {
            throw new JspCompilationException("Cannot load compiled JSP class: " + e, translated.javaSource(), e);
        }
    }

    private String buildClasspath() {
        Set<String> entries = new LinkedHashSet<>();
        String system = System.getProperty("java.class.path");
        if (system != null) {
            for (String entry : system.split(File.pathSeparator)) {
                if (!entry.isEmpty()) {
                    entries.add(entry);
                }
            }
        }
        ClassLoader current = parentClassLoader;
        while (current != null) {
            if (current instanceof URLClassLoader urlClassLoader) {
                for (URL url : urlClassLoader.getURLs()) {
                    if ("file".equals(url.getProtocol())) {
                        try {
                            entries.add(new File(url.toURI()).getPath());
                        } catch (Exception ignored) {
                            entries.add(url.getPath());
                        }
                    }
                }
            }
            current = current.getParent();
        }
        return String.join(File.pathSeparator, entries);
    }

    private static String shortHash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
