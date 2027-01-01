package com.openweb.owc.jsp;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * 预编译 JSP 清单（{@code META-INF/owc-jsp/manifest.properties}）的读取/行号映射 sidecar 解析（JSP P3）。
 *
 * <p>{@link JspPrecompiler} 写出；{@link JspServlet} 在 webapp 的 {@code WEB-INF/classes}（或显式指定的
 * 输出目录）发现清单后，可绕过现场翻译/javac 直接加载预编译生成类 + 行号映射。清单不存在/为空时
 * {@link #isEmpty()} 为 true，运行期行为与未预编译完全一致。</p>
 */
public final class JspPrecompiledIndex {

    /** 一条预编译页面记录。 */
    public record Entry(String jspPath, String className, String contentType, String lineMapResource) {
    }

    private static final JspPrecompiledIndex EMPTY = new JspPrecompiledIndex(null, Map.of(), -1L);

    private final Path baseDir;
    private final Map<String, Entry> entries;
    private final long lastModified;

    private JspPrecompiledIndex(Path baseDir, Map<String, Entry> entries, long lastModified) {
        this.baseDir = baseDir;
        this.entries = entries;
        this.lastModified = lastModified;
    }

    public static JspPrecompiledIndex empty() {
        return EMPTY;
    }

    /** 从输出目录（含 {@code META-INF/owc-jsp/manifest.properties}）加载索引；不存在/损坏 → 空索引。 */
    public static JspPrecompiledIndex load(Path classesDir) {
        if (classesDir == null) {
            return EMPTY;
        }
        Path dir = classesDir.toAbsolutePath().normalize();
        Path manifest = dir.resolve(JspPrecompiler.MANIFEST_RESOURCE);
        if (!Files.isRegularFile(manifest)) {
            return new JspPrecompiledIndex(dir, Map.of(), -1L);
        }
        try {
            long mtime = Files.getLastModifiedTime(manifest).toMillis();
            Properties props = new Properties();
            try (Reader reader = Files.newBufferedReader(manifest, StandardCharsets.UTF_8)) {
                props.load(reader);
            }
            Map<String, Entry> loaded = new LinkedHashMap<>();
            for (String key : props.stringPropertyNames()) {
                if (!key.startsWith("jsp.") || !key.endsWith(".class")) {
                    continue;
                }
                String jspPath = key.substring("jsp.".length(), key.length() - ".class".length());
                if (jspPath.isEmpty()) {
                    continue;
                }
                String className = props.getProperty(key);
                if (className == null || className.isBlank()) {
                    continue;
                }
                String contentType = props.getProperty("jsp." + jspPath + ".contentType", "text/html;charset=UTF-8");
                String lineMap = props.getProperty("jsp." + jspPath + ".lineMap");
                loaded.put(jspPath, new Entry(jspPath, className.trim(), contentType, lineMap));
            }
            return new JspPrecompiledIndex(dir, Collections.unmodifiableMap(loaded), mtime);
        } catch (IOException | RuntimeException e) {
            return new JspPrecompiledIndex(dir, Map.of(), -1L);
        }
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public int size() {
        return entries.size();
    }

    public Path baseDir() {
        return baseDir;
    }

    /** 清单文件最后修改时间（毫秒）；空索引为 -1。development 模式下与 JSP 源 mtime 比较判断是否过期。 */
    public long lastModified() {
        return lastModified;
    }

    public Entry lookup(String jspPath) {
        return jspPath == null ? null : entries.get(jspPath);
    }

    public Map<String, Entry> entries() {
        return entries;
    }

    /** 读取一条记录的行号映射 sidecar；缺失/损坏 → {@link JspLineMap#EMPTY}。 */
    public JspLineMap lineMap(Entry entry) {
        if (entry == null || entry.lineMapResource() == null || baseDir == null) {
            return JspLineMap.EMPTY;
        }
        Path file = baseDir.resolve(entry.lineMapResource()).normalize();
        if (!file.startsWith(baseDir) || !Files.isRegularFile(file)) {
            return JspLineMap.EMPTY;
        }
        try {
            return readLineMap(file);
        } catch (IOException | RuntimeException e) {
            return JspLineMap.EMPTY;
        }
    }

    // ------------------------------------------------------------------
    // 行号映射 sidecar 读写（properties：line.<javaLine>.file / .line）
    // ------------------------------------------------------------------

    static void writeLineMap(Path file, JspLineMap map) throws IOException {
        Properties props = new Properties();
        JspLineMap m = map == null ? JspLineMap.EMPTY : map;
        for (Map.Entry<Integer, JspLineMap.SourcePos> e : m.mappings().entrySet()) {
            String prefix = "line." + e.getKey() + ".";
            props.setProperty(prefix + "file", e.getValue().file() == null ? "" : e.getValue().file());
            props.setProperty(prefix + "line", Integer.toString(e.getValue().line()));
        }
        try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            props.store(writer, "OWC JSP line map");
        }
    }

    static JspLineMap readLineMap(Path file) throws IOException {
        Properties props = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(reader);
        }
        Map<Integer, JspLineMap.SourcePos> mappings = new LinkedHashMap<>();
        for (String key : props.stringPropertyNames()) {
            if (!key.startsWith("line.") || !key.endsWith(".file")) {
                continue;
            }
            String middle = key.substring("line.".length(), key.length() - ".file".length());
            int javaLine;
            try {
                javaLine = Integer.parseInt(middle);
            } catch (NumberFormatException e) {
                continue;
            }
            String jspFile = props.getProperty(key);
            String lineText = props.getProperty("line." + middle + ".line");
            if (lineText == null) {
                continue;
            }
            try {
                int jspLine = Integer.parseInt(lineText.trim());
                if (jspLine > 0) {
                    mappings.put(javaLine, new JspLineMap.SourcePos(jspFile == null ? "" : jspFile, jspLine));
                }
            } catch (NumberFormatException ignored) {
                // skip malformed entry
            }
        }
        return JspLineMap.fromMappings(mappings);
    }
}
