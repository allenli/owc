package com.openweb.owc.jsp.taglib;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.openweb.owc.jsp.JspOptions;

/**
 * 每个 JspServlet/Context 一份的 TLD 注册表：uri → {@link TagLibrary}。
 *
 * <p>由 {@link TldScanner} 构建；{@link #resolve(String)} 是翻译期 {@code <%@ taglib uri=... %>} 的唯一解析入口
 * （只查本地注册表 + 可选旧 URI 别名，**不联网**）。</p>
 */
public final class TaglibRegistry {

    private final Map<String, TagLibrary> byUri;
    private final List<TldScanner.Stamp> stamps;
    private final List<String> warnings;
    private final Path webappRoot;
    private final JspOptions options;
    private final TldParser parser;
    /** webapp 类加载器（TEI / TagLibraryValidator 类加载用；可为 null → TCCL）。 */
    private final ClassLoader classLoader;

    private TaglibRegistry(Map<String, TagLibrary> byUri, List<TldScanner.Stamp> stamps, List<String> warnings,
                           Path webappRoot, JspOptions options, TldParser parser, ClassLoader classLoader) {
        this.byUri = Map.copyOf(byUri);
        this.stamps = List.copyOf(stamps);
        this.warnings = List.copyOf(warnings);
        this.webappRoot = webappRoot;
        this.options = options;
        this.parser = parser;
        this.classLoader = classLoader;
    }

    public static TaglibRegistry build(Path webappRoot, List<TaglibMapping> mappings, JspOptions options) {
        return build(webappRoot, mappings, options, null);
    }

    public static TaglibRegistry build(Path webappRoot, List<TaglibMapping> mappings, JspOptions options,
                                       ClassLoader classLoader) {
        TldParser parser = new TldParser(options.maxTldBytes(), options.maxTags());
        TldScanner.Result result = new TldScanner(parser).scan(webappRoot.toAbsolutePath().normalize(), mappings);
        return new TaglibRegistry(result.byUri(), result.stamps(), result.warnings(),
                webappRoot.toAbsolutePath().normalize(), options, parser, classLoader);
    }

    /** TEI / TagLibraryValidator 类加载用（可空 → 调用方回退 TCCL）。 */
    public ClassLoader classLoader() {
        return classLoader;
    }

    /**
     * 解析 {@code <%@ taglib uri="..." %>} 的 uri：
     * ① 注册表（TLD {@code <uri>} / web.xml taglib-uri / jar 扫描）→ ② {@code /} 开头的 TLD 文件路径（惰性解析）
     * → ③ 旧 JSTL URI 别名。**绝不**按 http(s) URI 联网；未命中返回 null（翻译期报错）。
     */
    public TagLibrary resolve(String uri) {
        if (uri == null) {
            return null;
        }
        String u = uri.trim();
        if (u.isEmpty()) {
            return null;
        }
        TagLibrary lib = byUri.get(u);
        if (lib != null) {
            return lib;
        }
        // 直接指向 TLD 文件的 uri（以 / 开头 + .tld，或路径存在）
        if (u.startsWith("/") && !u.contains("..") && !u.contains("\\") && !u.contains("\0")) {
            Path file = webappRoot.resolve(u.substring(1)).normalize();
            if (file.startsWith(webappRoot) && Files.isRegularFile(file)) {
                // JSP 1.1 兼容打包（TCK tldres/tldResourcePathJsp11Test）：uri 直接指向 WEB-INF/lib 下的 JAR，
                // TLD 位于 JAR 的 META-INF/**.tld（无 <uri>）。不能用 XML 解析器直接读 JAR 字节。
                if (file.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                    TagLibrary jarLib = resolveJarTld(file);
                    if (jarLib != null) {
                        return jarLib;
                    }
                }
                try {
                    return TldCache.parseFile(parser, file);
                } catch (IOException | RuntimeException e) {
                    throw new IllegalArgumentException("Cannot parse TLD at [" + u + "]: " + e.getMessage(), e);
                }
            }
        }
        // 旧 JSTL URI → 新 URI 别名（仅当目标库已注册）
        String alias = options.uriAliases().get(u);
        if (alias != null) {
            lib = byUri.get(alias);
            if (lib != null) {
                return lib;
            }
        }
        return null;
    }

    /** 从 WEB-INF/lib 下的 JAR 读取 TLD（META-INF/**.tld，优先 META-INF/taglib.tld）：JSP 1.1 打包兼容。 */
    private TagLibrary resolveJarTld(Path jar) {
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile())) {
            java.util.List<String> entries = new java.util.ArrayList<>();
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                java.util.zip.ZipEntry ze = en.nextElement();
                if (ze.isDirectory()) {
                    continue;
                }
                String n = ze.getName();
                if (n.startsWith("META-INF/") && n.toLowerCase(java.util.Locale.ROOT).endsWith(".tld")) {
                    entries.add(n);
                }
            }
            entries.sort((a, b) -> {
                boolean at = a.equalsIgnoreCase("META-INF/taglib.tld");
                boolean bt = b.equalsIgnoreCase("META-INF/taglib.tld");
                return at == bt ? a.compareTo(b) : (at ? -1 : 1);
            });
            for (String entryName : entries) {
                java.util.zip.ZipEntry ze = zf.getEntry(entryName);
                if (ze == null) {
                    continue;
                }
                try {
                    final java.util.zip.ZipFile zip = zf;
                    final java.util.zip.ZipEntry entry = ze;
                    return TldCache.parseJarEntry(parser, jar, entryName, ze.getSize(), () -> {
                        try (java.io.InputStream in = zip.getInputStream(entry)) {
                            return in.readAllBytes();
                        }
                    });
                } catch (RuntimeException | IOException ignored) {
                    // 尝试 JAR 内下一个 TLD
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // 非可读 JAR → 按未找到处理（后续走 XML 解析/报错）
        }
        return null;
    }

    // ------------------------------------------------------------------
    // tag 文件（.tag）访问：翻译期由 tag 文件标签/`<%@ taglib tagdir=... %>` 使用
    // ------------------------------------------------------------------

    /** 安全解析 webapp 内路径（拒绝越界/穿越）；返回 null 表示非法路径。 */
    private Path resolveWebappFile(String contextPath) {
        if (contextPath == null || contextPath.isBlank() || !contextPath.startsWith("/")
                || contextPath.contains("..") || contextPath.contains("\\") || contextPath.contains("\0")) {
            return null;
        }
        try {
            Path resolved = webappRoot.resolve(contextPath.substring(1)).normalize();
            return resolved.startsWith(webappRoot) ? resolved : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 读取 tag 文件内容（2026-12-26 扩展）：
     * <ul>
     *   <li>{@code /WEB-INF/tags/**.tag|.tagx}：webapp 目录（归一化在 webappRoot 内）；</li>
     *   <li>{@code /META-INF/tags/**.tag|.tagx}：{@code WEB-INF/lib/*.jar} 内资源（jar 打包的 tag 文件）；
     *       也允许 webapp 根下同名文件（很少见）。</li>
     * </ul>
     * 大小受 {@code jsp.taglib.max-tld-bytes} 限额。编码：pageEncoding 指令 → XML 声明 → UTF-8。
     */
    public String readTagFile(String tagFilePath) {
        byte[] bytes;
        boolean jarPath = tagFilePath != null && tagFilePath.startsWith("/META-INF/tags/");
        if (jarPath) {
            bytes = readJarTagFile(tagFilePath);
            if (bytes == null) {
                bytes = readWebappTagFile(tagFilePath, true);
            }
        } else {
            bytes = readWebappTagFile(tagFilePath, false);
        }
        java.nio.charset.Charset cs;
        try {
            cs = com.openweb.owc.jsp.JspEncoding.resolveTagFileCharset(bytes, tagFilePath);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Cannot decode tag file [" + tagFilePath + "]: " + e.getMessage(), e);
        }
        return com.openweb.owc.jsp.JspEncoding.decode(bytes, cs);
    }

    private byte[] readWebappTagFile(String tagFilePath, boolean jarPathAllowed) {
        Path file = resolveWebappFile(tagFilePath);
        Path tagsRoot = webappRoot.resolve("WEB-INF").resolve("tags").normalize();
        if (file == null || !file.startsWith(tagsRoot)) {
            if (jarPathAllowed) {
                throw new IllegalArgumentException("Tag file [" + tagFilePath + "] not found in any jar under "
                        + "/META-INF/tags/");
            }
            throw new IllegalArgumentException("Tag file path [" + tagFilePath + "] must be under /WEB-INF/tags/");
        }
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("Tag file [" + tagFilePath + "] not found in webapp");
        }
        try {
            long size = Files.size(file);
            if (size > options.maxTldBytes()) {
                throw new IllegalArgumentException("Tag file [" + tagFilePath + "] too large: " + size
                        + " bytes (limit " + options.maxTldBytes() + ")");
            }
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read tag file [" + tagFilePath + "]: " + e.getMessage(), e);
        }
    }

    /** 在 {@code WEB-INF/lib/*.jar} 中查找 {@code /META-INF/tags/**} tag 文件（.tag/.tagx）。 */
    private byte[] readJarTagFile(String tagFilePath) {
        String entryName = tagFilePath.substring(1); // 去掉前导 /
        Path libDir = webappRoot.resolve("WEB-INF").resolve("lib");
        if (!Files.isDirectory(libDir)) {
            return null;
        }
        try (java.util.stream.Stream<Path> jars = Files.list(libDir)) {
            List<Path> jarFiles = jars.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar"))
                    .sorted()
                    .toList();
            for (Path jar : jarFiles) {
                try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile())) {
                    java.util.zip.ZipEntry ze = zf.getEntry(entryName);
                    if (ze == null || ze.isDirectory()) {
                        continue;
                    }
                    if (ze.getSize() > options.maxTldBytes()) {
                        throw new IllegalArgumentException("Tag file [" + tagFilePath + "] in " + jar.getFileName()
                                + " too large: " + ze.getSize() + " bytes (limit " + options.maxTldBytes() + ")");
                    }
                    try (java.io.InputStream in = zf.getInputStream(ze)) {
                        byte[] bytes = in.readNBytes(options.maxTldBytes() + 1);
                        if (bytes.length > options.maxTldBytes()) {
                            throw new IllegalArgumentException("Tag file [" + tagFilePath + "] in "
                                    + jar.getFileName() + " too large (limit " + options.maxTldBytes() + ")");
                        }
                        return bytes;
                    }
                } catch (IOException ignored) {
                    // try next jar
                }
            }
        } catch (IOException ignored) {
            // ignore
        }
        return null;
    }

    /**
     * 列出 tag 目录（{@code <%@ taglib prefix="t" tagdir="/WEB-INF/tags" %>}）下的 {@code *.tag} 文件，
     * 返回以 {@code /} 开头的上下文路径（排序）。
     */
    public List<String> listTagFiles(String tagdir) {
        if (tagdir == null || tagdir.isBlank()) {
            return List.of();
        }
        String dir = tagdir.trim();
        if (!dir.startsWith("/WEB-INF/tags") || dir.contains("..") || dir.contains("\\") || dir.contains("\0")) {
            throw new IllegalArgumentException("tagdir [" + tagdir + "] must be under /WEB-INF/tags");
        }
        Path dirPath = resolveWebappFile(dir);
        Path tagsRoot = webappRoot.resolve("WEB-INF").resolve("tags").normalize();
        if (dirPath == null || !(dirPath.equals(tagsRoot) || dirPath.startsWith(tagsRoot))) {
            throw new IllegalArgumentException("tagdir [" + tagdir + "] must be under /WEB-INF/tags");
        }
        if (!Files.isDirectory(dirPath)) {
            throw new IllegalArgumentException("tagdir [" + tagdir + "] is not a directory in webapp");
        }
        try (java.util.stream.Stream<Path> files = Files.list(dirPath)) {
            return files.filter(Files::isRegularFile)
                    .filter(f -> {
                        String n = f.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                        return n.endsWith(".tag") || n.endsWith(".tagx");
                    })
                    .sorted()
                    .map(f -> dir.endsWith("/") ? dir + f.getFileName() : dir + "/" + f.getFileName())
                    .toList();
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot list tagdir [" + tagdir + "]: " + e.getMessage(), e);
        }
    }

    /** 读取 webapp 内文本资源（如 tagdir 的 {@code implicit.tld}）；不存在/越界/非法编码返回 null。 */
    public String readResource(String contextPath) {
        if (contextPath == null || contextPath.isEmpty() || contextPath.contains("..")
                || contextPath.contains("\\") || contextPath.contains("\0")) {
            return null;
        }
        Path file = resolveWebappFile(contextPath);
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            return Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * tagdir 的 {@code implicit.tld} 读取 + 校验单一入口（JSP 7.3.6.2）：实际校验委托
     * {@link TldParser#validateImplicitTld(String, String, String)}（共享实现，TaglibJspTranslator 不再自带副本）。
     *
     * @return implicit.tld 声明的 JSP 版本；文件缺失返回 null（翻译期按 JSP 2.0 处理）
     * @throws IllegalArgumentException implicit.tld 存在但缺失/非法 version、或含非隐式 TLD 允许的元素
     */
    public String readImplicitTld(String tagdir, String jspPath) {
        String implicitPath = (tagdir.endsWith("/") ? tagdir : tagdir + "/") + "implicit.tld";
        String implicit = readResource(implicitPath);
        return implicit == null ? null : TldParser.validateImplicitTld(implicit, tagdir, jspPath);
    }

    /** 已知 uri 清单（诊断）。 */
    public Map<String, TagLibrary> libraries() {
        return byUri;
    }

    public List<String> warnings() {
        return warnings;
    }

    public List<TldScanner.Stamp> stamps() {
        return stamps;
    }

    /** development 模式：来源 TLD 文件 / jar 的 mtime/size 变化 → 需要重建注册表。 */
    public boolean isStale() {
        for (TldScanner.Stamp s : stamps) {
            try {
                if (!Files.exists(s.file())
                        || Files.getLastModifiedTime(s.file()).toMillis() != s.lastModified()
                        || Files.size(s.file()) != s.size()) {
                    return true;
                }
            } catch (IOException e) {
                return true;
            }
        }
        return false;
    }
}
