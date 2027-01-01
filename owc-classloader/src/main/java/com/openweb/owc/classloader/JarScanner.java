package com.openweb.owc.classloader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Jar/类文件扫描工具（仅供类加载与部署扫描使用，不做注解解释）。
 *
 * <p>同时支持普通文件系统上的 jar 与「打包 WAR（zipfs）」内的嵌套 jar：后者
 * {@code jar.toFile()} 不可用（zipfs 不支持），改用 {@link ZipInputStream} 读取；
 * 普通文件系统仍走 {@link ZipFile} 随机访问，行为不变。</p>
 */
public final class JarScanner {

    /** 单个条目读取的默认硬上限（16 MiB）：任何 readEntry 不得把更大的条目整块读入堆。 */
    public static final int DEFAULT_MAX_ENTRY_BYTES = 16 * 1024 * 1024;
    /** 一轮扫描（共享 {@link ReadBudget}）累计读取字节的默认上限（512 MiB）。 */
    public static final long DEFAULT_MAX_TOTAL_BYTES = 512L * 1024 * 1024;
    /** 一轮扫描累计读取条目数的默认上限。 */
    public static final int DEFAULT_MAX_ENTRIES = 200_000;

    private JarScanner() {
    }

    /**
     * 读取条目超出预算（单条 / 累计字节或条目数）——R9-DEPLOY-02 嵌套 jar zip bomb 防护。
     * 继承 {@link IOException}，调用方（AnnotationScanner 等）沿用原有异常链路转成 DeployException。
     */
    public static final class LimitExceededException extends IOException {
        private static final long serialVersionUID = 1L;

        public LimitExceededException(String message) {
            super(message);
        }
    }

    /**
     * 一次扫描共享的读取预算：单条上限 + 累计字节上限 + 累计条目上限。
     *
     * <p>{@link AnnotationScanner} 用部署配置的 {@code maxExtractedBytes}/{@code maxEntries}
     * 创建预算并在本轮所有 {@code readEntry} 调用间共享；直接调用 {@code readEntry(jar, entry)}
     * 时使用默认预算（单条 16 MiB，累计 512 MiB）。</p>
     */
    public static final class ReadBudget {
        private final long maxTotalBytes;
        private final long maxEntryBytes;
        private final int maxEntries;
        private long bytesRead;
        private int entriesRead;

        public ReadBudget(long maxTotalBytes, int maxEntries) {
            this(maxTotalBytes, maxEntries, DEFAULT_MAX_ENTRY_BYTES);
        }

        public ReadBudget(long maxTotalBytes, int maxEntries, long maxEntryBytes) {
            this.maxTotalBytes = Math.max(0L, maxTotalBytes);
            this.maxEntries = Math.max(0, maxEntries);
            this.maxEntryBytes = Math.max(0L, Math.min(maxEntryBytes, this.maxTotalBytes));
        }

        public long bytesRead() {
            return bytesRead;
        }

        public int entriesRead() {
            return entriesRead;
        }

        /** 在读取一个条目前调用：超条目上限 → LimitExceededException。 */
        void beginEntry(String name) throws LimitExceededException {
            if (entriesRead >= maxEntries) {
                throw new LimitExceededException("Jar scan entry count exceeds limit (" + maxEntries
                        + " entries; zip bomb protection; at " + name + ")");
            }
            entriesRead++;
        }

        /** 本次条目最多允许读取的字节数：单条上限与剩余累计预算取较小值。 */
        long entryAllowance() {
            long remaining = maxTotalBytes - bytesRead;
            return Math.max(0L, Math.min(maxEntryBytes, remaining));
        }

        void consume(long bytes) throws LimitExceededException {
            if (bytes > maxTotalBytes - bytesRead) {
                throw new LimitExceededException("Jar scan read size exceeds limit (" + maxTotalBytes
                        + " bytes; zip bomb protection)");
            }
            bytesRead += bytes;
        }
    }

    /** WEB-INF/lib 下的 jar 文件（按名称排序，保证确定性）。 */
    public static List<Path> webInfLibJars(Path webappRoot) throws IOException {
        Path lib = webappRoot.resolve("WEB-INF").resolve("lib");
        List<Path> jars = new ArrayList<>();
        if (Files.isDirectory(lib)) {
            try (Stream<Path> stream = Files.list(lib)) {
                stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar"))
                        .sorted()
                        .forEach(jars::add);
            }
        }
        return jars;
    }

    /** WEB-INF/classes 下的 .class 文件（排序）。 */
    public static List<Path> webInfClassFiles(Path webappRoot) throws IOException {
        Path classes = webappRoot.resolve("WEB-INF").resolve("classes");
        List<Path> files = new ArrayList<>();
        if (Files.isDirectory(classes)) {
            try (Stream<Path> stream = Files.walk(classes)) {
                stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".class"))
                        .sorted()
                        .forEach(files::add);
            }
        }
        return files;
    }

    /** jar 内的类条目名（排除 module-info.class 与 META-INF 下的多版本类）。 */
    public static List<String> classEntryNames(Path jar) throws IOException {
        List<String> names = new ArrayList<>();
        if (!isDefaultFileSystem(jar)) {
            // 打包 WAR（zipfs）内的嵌套 jar：不能转 java.io.File，改用 ZipInputStream 顺序读取条目。
            try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(jar))) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    String name = entry.getName();
                    if (entry.isDirectory() || !name.endsWith(".class")) {
                        continue;
                    }
                    if (name.equals("module-info.class") || name.startsWith("META-INF/")) {
                        continue;
                    }
                    names.add(name);
                }
            }
            return names;
        }
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !name.endsWith(".class")) {
                    continue;
                }
                if (name.equals("module-info.class") || name.startsWith("META-INF/")) {
                    continue;
                }
                names.add(name);
            }
        }
        return names;
    }

    public static byte[] readEntry(Path jar, String entryName) throws IOException {
        return readEntry(jar, entryName, new ReadBudget(DEFAULT_MAX_TOTAL_BYTES, DEFAULT_MAX_ENTRIES));
    }

    /**
     * 有界读取 jar 内一个条目（R9-DEPLOY-02）：单条与共享 {@code budget} 的累计字节/条目都受限，
     * 不再调用无界的 {@code readAllBytes()}。超限抛 {@link LimitExceededException}。
     */
    public static byte[] readEntry(Path jar, String entryName, ReadBudget budget) throws IOException {
        ReadBudget b = budget == null
                ? new ReadBudget(DEFAULT_MAX_TOTAL_BYTES, DEFAULT_MAX_ENTRIES) : budget;
        if (!isDefaultFileSystem(jar)) {
            try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(jar))) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    if (!entry.isDirectory() && entry.getName().equals(entryName)) {
                        b.beginEntry(entryName);
                        return readBounded(zip, entryName, b);
                    }
                }
            }
            return null;
        }
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(entryName);
            if (entry == null) {
                return null;
            }
            b.beginEntry(entryName);
            try (InputStream in = zip.getInputStream(entry)) {
                return readBounded(in, entryName, b);
            }
        }
    }

    /**
     * 有界读取一个普通文件（如 {@code WEB-INF/classes/**.class}）：与 jar 条目共用同一预算，
     * 避免单个超大 class 文件 {@code Files.readAllBytes()} 直接把堆打满。
     */
    public static byte[] readFile(Path file, ReadBudget budget) throws IOException {
        ReadBudget b = budget == null
                ? new ReadBudget(DEFAULT_MAX_TOTAL_BYTES, DEFAULT_MAX_ENTRIES) : budget;
        String name = file.getFileName() == null ? file.toString() : file.getFileName().toString();
        b.beginEntry(name);
        try (InputStream in = Files.newInputStream(file)) {
            return readBounded(in, name, b);
        }
    }

    /** 读取条目内容直到 EOF，但不超过预算允许的单条/累计字节上限；实际解压字节才计数。 */
    private static byte[] readBounded(InputStream in, String name, ReadBudget budget) throws IOException {
        long allowance = budget.entryAllowance();
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(allowance, 8192L));
        byte[] buffer = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buffer)) > 0) {
            total += n;
            if (total > allowance) {
                throw new LimitExceededException("Jar entry [" + name + "] exceeds read limit ("
                        + allowance + " bytes; zip bomb protection; jar scan budget)");
            }
            out.write(buffer, 0, n);
        }
        budget.consume(total);
        return out.toByteArray();
    }

    /** 含 META-INF/web-fragment.xml 的 jar 列表。 */
    public static List<Path> fragmentJars(Path webappRoot) throws IOException {
        List<Path> result = new ArrayList<>();
        for (Path jar : webInfLibJars(webappRoot)) {
            if (!isDefaultFileSystem(jar)) {
                // 打包 WAR（zipfs）内的嵌套 jar：用顺序读取判断是否含 web-fragment.xml。
                try {
                    if (readEntry(jar, "META-INF/web-fragment.xml") != null) {
                        result.add(jar);
                    }
                } catch (LimitExceededException e) {
                    // 超限不能当作“损坏的 jar 跳过”，必须让部署失败。
                    throw e;
                } catch (IOException e) {
                    // 损坏的 jar 交给部署期诊断（此处跳过）
                }
                continue;
            }
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                if (zip.getEntry("META-INF/web-fragment.xml") != null) {
                    result.add(jar);
                }
            } catch (IOException e) {
                // 损坏的 jar 交给部署期诊断（此处跳过）
            }
        }
        return result;
    }

    public static byte[] readFragment(Path jar) throws IOException {
        return readEntry(jar, "META-INF/web-fragment.xml");
    }

    /** 有界读取 web-fragment.xml（使用调用方共享预算）。 */
    public static byte[] readFragment(Path jar, ReadBudget budget) throws IOException {
        return readEntry(jar, "META-INF/web-fragment.xml", budget);
    }

    /** 是否为普通文件系统（非 zipfs）；zipfs Path 不支持 toFile()。 */
    private static boolean isDefaultFileSystem(Path path) {
        return path.getFileSystem() == FileSystems.getDefault();
    }

    /** 从类文件名推导全限定类名（用于诊断）。 */
    public static String classNameFromEntry(String entryName) {
        String n = entryName;
        if (n.endsWith(".class")) {
            n = n.substring(0, n.length() - 6);
        }
        return n.replace('/', '.');
    }
}
