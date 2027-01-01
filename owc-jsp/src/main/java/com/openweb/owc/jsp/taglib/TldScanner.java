package com.openweb.owc.jsp.taglib;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * TLD 发现（只读 webapp 内文件；<b>绝不</b>按 uri 联网）。
 *
 * <p>发现顺序（后者覆盖前者）：{@code /WEB-INF/**.tld} → {@code WEB-INF/lib/*.jar} 内
 * {@code META-INF/**.tld} → {@code web.xml <jsp-config><taglib>} 的 taglib-uri→taglib-location 映射
 * （location 可为 {@code /WEB-INF/...} 文件或 jar 内资源路径，如 {@code /META-INF/struts-tags.tld}）。</p>
 */
public final class TldScanner {

    /**
     * 单个 TLD 条目实际读取上限（R9-DEPLOY-02）：不再信任 {@link ZipEntry#getSize()} 预检——
     * 中央目录/本地头可被伪造为小值；改为实际流式读取，超过该上限即跳过并告警。
     */
    private static final long MAX_TLD_BYTES = 8L * 1024 * 1024;

    /** TLD 条目实际读取超过 {@link #MAX_TLD_BYTES}（内部信号，转成跳过告警）。 */
    private static final class TldTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        TldTooLargeException(String message) {
            super(message);
        }
    }

    /** 扫描时记录的「来源文件」指纹（development 模式下用于 TLD 变更失效）。 */
    public record Stamp(Path file, long lastModified, long size) {
    }

    public record Result(Map<String, TagLibrary> byUri, List<Stamp> stamps, List<String> warnings,
                         List<String> listenerClasses) {
        public Result {
            listenerClasses = listenerClasses == null ? List.of() : List.copyOf(listenerClasses);
        }
    }

    private final TldParser parser;

    public TldScanner(TldParser parser) {
        this.parser = parser;
    }

    public Result scan(Path webappRoot, List<TaglibMapping> mappings) {
        Map<String, TagLibrary> byUri = new LinkedHashMap<>();
        Map<String, TagLibrary> jarEntryIndex = new LinkedHashMap<>();
        List<Stamp> stamps = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        LinkedHashSet<String> listenerClasses = new LinkedHashSet<>();
        Path webInf = webappRoot.resolve("WEB-INF");

        // 1) /WEB-INF/**.tld（排除 lib/classes/tags 子树）
        if (Files.isDirectory(webInf)) {
            try (Stream<Path> walk = Files.walk(webInf, 4)) {
                List<Path> tldFiles = walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".tld"))
                        .filter(p -> {
                            Path rel = webInf.relativize(p);
                            if (rel.getNameCount() == 0) {
                                return false;
                            }
                            String first = rel.getName(0).toString();
                            return !first.equals("lib") && !first.equals("classes") && !first.equals("tags");
                        })
                        .sorted()
                        .toList();
                for (Path file : tldFiles) {
                    try {
                        stamps.add(stamp(file));
                        // P3：经 TldCache 复用已解析结果（mtime+size 指纹）
                        TagLibrary lib = TldCache.parseFile(parser, file);
                        listenerClasses.addAll(lib.listeners());
                        register(byUri, lib, file.toString(), warnings);
                    } catch (RuntimeException | IOException e) {
                        warnings.add("TLD scan failed for " + file + ": " + e.getMessage());
                    }
                }
            } catch (IOException e) {
                warnings.add("TLD scan failed under WEB-INF: " + e.getMessage());
            }
        }

        // 2) WEB-INF/lib/*.jar 的 META-INF/**.tld
        Path libDir = webInf.resolve("lib");
        if (Files.isDirectory(libDir)) {
            try (Stream<Path> jars = Files.list(libDir)) {
                List<Path> jarFiles = jars.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .sorted()
                        .toList();
                for (Path jar : jarFiles) {
                    stamps.add(stampQuietly(jar));
                    try (ZipFile zf = new ZipFile(jar.toFile())) {
                        Enumeration<? extends ZipEntry> entries = zf.entries();
                        int count = 0;
                        while (entries.hasMoreElements()) {
                            ZipEntry ze = entries.nextElement();
                            if (++count > 200_000) {
                                warnings.add("Jar has too many entries, TLD scan truncated: " + jar);
                                break;
                            }
                            if (ze.isDirectory()) {
                                continue;
                            }
                            String name = ze.getName();
                            if (!name.startsWith("META-INF/") || !name.toLowerCase(Locale.ROOT).endsWith(".tld")) {
                                continue;
                            }
                            final ZipFile zip = zf;
                            final ZipEntry entry = ze;
                            // P3：jar 内 TLD 也走 TldCache（键含 jar 路径 + entry；指纹含 jar mtime/size + entry size）
                            TagLibrary lib;
                            try {
                                lib = TldCache.parseJarEntry(parser, jar, name, ze.getSize(), () -> {
                                    try (InputStream in = zip.getInputStream(entry)) {
                                        return readBounded(in, name);
                                    }
                                });
                            } catch (TldTooLargeException e) {
                                warnings.add("TLD too large in jar, skipped: " + jar + "!" + name);
                                continue;
                            } catch (RuntimeException | IOException e) {
                                warnings.add("TLD scan failed for " + jar + "!" + name + ": " + e.getMessage());
                                continue;
                            }
                            jarEntryIndex.put(name, lib);
                            listenerClasses.addAll(lib.listeners());
                            register(byUri, lib, jar.getFileName() + "!" + name, warnings);
                        }
                    } catch (RuntimeException | IOException e) {
                        warnings.add("TLD scan failed for jar " + jar + ": " + e.getMessage());
                    }
                }
            } catch (IOException e) {
                warnings.add("TLD scan failed under WEB-INF/lib: " + e.getMessage());
            }
        }

        // 3) web.xml <jsp-config><taglib> 映射（最高优先级）
        if (mappings != null) {
            for (TaglibMapping m : mappings) {
                if (m.uri() == null || m.uri().isBlank()) {
                    continue;
                }
                String uri = m.uri().trim();
                String location = m.location() == null ? "" : m.location().trim();
                if (location.isEmpty() || location.contains("..") || location.contains("\\")
                        || location.contains("\0")) {
                    warnings.add("web.xml taglib-location rejected for uri [" + uri + "]: " + location);
                    continue;
                }
                String rel = location.startsWith("/") ? location.substring(1) : location;
                TagLibrary lib = null;
                try {
                    Path file = webappRoot.resolve(rel).normalize();
                    if (file.startsWith(webappRoot) && Files.isRegularFile(file)) {
                        stamps.add(stamp(file));
                        lib = parser.parse(file);
                    } else {
                        lib = jarEntryIndex.get(rel);
                        if (lib == null) {
                            // 可能该 jar 的 TLD 扫描失败/大小写；再按路径在 lib 的 jar 里找一次
                            lib = findInJars(libDir, rel);
                        }
                    }
                } catch (RuntimeException | IOException e) {
                    warnings.add("web.xml taglib mapping failed for uri [" + uri + "] location [" + location
                            + "]: " + e.getMessage());
                }
                if (lib == null) {
                    warnings.add("web.xml taglib-location not found for uri [" + uri + "]: " + location);
                    continue;
                }
                listenerClasses.addAll(lib.listeners());
                byUri.put(uri, lib);
            }
        }
        return new Result(byUri, stamps, warnings, new ArrayList<>(listenerClasses));
    }

    /** 有界读取一个 TLD 条目（实际读取字节上限，不信任 ZipEntry.getSize()）。 */
    private static byte[] readBounded(InputStream in, String name) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        byte[] buffer = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buffer)) > 0) {
            total += n;
            if (total > MAX_TLD_BYTES) {
                throw new TldTooLargeException("TLD entry [" + name + "] exceeds " + MAX_TLD_BYTES + " bytes");
            }
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private TagLibrary findInJars(Path libDir, String rel) {
        if (!Files.isDirectory(libDir)) {
            return null;
        }
        try (Stream<Path> jars = Files.list(libDir)) {
            for (Path jar : jars.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")).toList()) {
                try (ZipFile zf = new ZipFile(jar.toFile())) {
                    ZipEntry ze = zf.getEntry(rel);
                    if (ze == null || ze.isDirectory()) {
                        continue;
                    }
                    final ZipFile zip = zf;
                    final ZipEntry entry = ze;
                    try {
                        return TldCache.parseJarEntry(parser, jar, rel, ze.getSize(), () -> {
                            try (InputStream in = zip.getInputStream(entry)) {
                                return readBounded(in, rel);
                            }
                        });
                    } catch (TldTooLargeException e) {
                        // TLD 实际读取超限：跳过该 jar，尝试下一个
                    }
                } catch (RuntimeException | IOException ignored) {
                    // try next jar
                }
            }
        } catch (IOException ignored) {
            // ignore
        }
        return null;
    }

    private static void register(Map<String, TagLibrary> byUri, TagLibrary lib, String origin,
                                 List<String> warnings) {
        if (lib.uri() != null && !lib.uri().isBlank()) {
            TagLibrary prev = byUri.putIfAbsent(lib.uri(), lib);
            if (prev != null && prev != lib) {
                warnings.add("Duplicate TLD uri [" + lib.uri() + "] from " + origin + " ignored (kept "
                        + prev.origin() + ")");
            }
        } else {
            warnings.add("TLD without <uri> (usable only via web.xml taglib mapping): " + origin);
        }
    }

    private static Stamp stamp(Path file) throws IOException {
        return new Stamp(file, Files.getLastModifiedTime(file).toMillis(), Files.size(file));
    }

    private static Stamp stampQuietly(Path file) {
        try {
            return stamp(file);
        } catch (IOException e) {
            return new Stamp(file, -1L, -1L);
        }
    }
}
