package com.openweb.owc.classloader;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 应用独立类加载器：WEB-INF/classes + WEB-INF/lib/*.jar。
 *
 * <p>委托策略（{@link ClassLoaderPolicy}）：共享 API（java./jakarta./owc 等）parent-first；
 * 应用类 webapp-first（同名类在应用内优先，实现应用间隔离）。关闭时释放 Jar 句柄。</p>
 *
 * <p>打包 WAR 支持（{@code unpackWars=false}，2026-12-26）：当 {@code webappRoot} 位于
 * zipfs（{@code jar:file:...!/}）时，URLClassLoader 无法用默认协议加载 {@code WEB-INF/classes}
 * （jar: URL 不以 / 结尾 → 非 FileLoader）与嵌套 jar（JDK 不支持 nested jar URL）。此时改为
 * 直接经 zipfs 读取 {@code WEB-INF/classes} 下的 .class / 资源，经 {@link ZipInputStream} 顺序读取
 * {@code WEB-INF/lib/*.jar} 的条目：类由 {@link #findClass} 自行 defineClass，资源返回 zipfs URL
 * （{@code WEB-INF/classes} 下，标准 jar: 协议可读）或 {@code owcwar:} 资源 URL（嵌套 jar 内，
 * 自行实现 openStream）。普通展开目录仍走 {@link URLClassLoader} 原路径，行为不变。</p>
 */
public final class WebappClassLoader extends URLClassLoader {

    private static final Logger LOG = LoggerFactory.getLogger(WebappClassLoader.class);

    /** 打包 WAR 内嵌套 jar 条目的资源 URL 协议（仅本类加载器返回；openStream 由 {@link URLStreamHandler} 实现）。 */
    static final String PACKED_RESOURCE_PROTOCOL = "owcwar";

    private final ClassLoaderPolicy policy;
    private final Path webappRoot;
    private final List<Path> jarFiles;
    /** 打包 WAR（zipfs）模式：true 时类/资源加载走 zipfs + 嵌套 jar 自定义实现。 */
    private final boolean packed;
    /** 打包模式下规范化后的 webapp 根（zipfs 绝对路径，如 "/"）；普通模式为 null。 */
    private final Path packedRoot;
    private final Path packedClassesRoot;
    private final List<PackedJar> packedJars;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public WebappClassLoader(Path webappRoot, ClassLoader parent) throws IOException {
        this(webappRoot, parent, DefaultClassLoaderPolicy.INSTANCE);
    }

    public WebappClassLoader(Path webappRoot, ClassLoader parent, ClassLoaderPolicy policy) throws IOException {
        super(buildUrls(webappRoot), parent);
        this.webappRoot = webappRoot;
        this.policy = policy == null ? DefaultClassLoaderPolicy.INSTANCE : policy;
        this.jarFiles = JarScanner.webInfLibJars(webappRoot);
        this.packed = isPacked(webappRoot);
        if (packed) {
            this.packedRoot = webappRoot.toAbsolutePath().normalize();
            this.packedClassesRoot = packedRoot.resolve("WEB-INF").resolve("classes").normalize();
            List<PackedJar> jars = new ArrayList<>();
            for (Path jar : jarFiles) {
                jars.add(new PackedJar(jar));
            }
            this.packedJars = List.copyOf(jars);
        } else {
            this.packedRoot = null;
            this.packedClassesRoot = null;
            this.packedJars = List.of();
        }
    }

    /** zipfs（打包 WAR）上的 Path 不能用 URLClassLoader 的默认 URL 机制；此时 URL 列表为空，由本类自行加载。 */
    private static boolean isPacked(Path webappRoot) {
        return webappRoot.getFileSystem() != FileSystems.getDefault();
    }

    private static URL[] buildUrls(Path webappRoot) throws IOException {
        if (isPacked(webappRoot)) {
            // 打包 WAR：WEB-INF/classes 与嵌套 lib jar 都不是 URLClassLoader 能处理的 file: URL。
            return new URL[0];
        }
        List<URL> urls = new ArrayList<>();
        Path classes = webappRoot.resolve("WEB-INF").resolve("classes");
        if (java.nio.file.Files.isDirectory(classes)) {
            urls.add(classes.toUri().toURL());
        }
        for (Path jar : JarScanner.webInfLibJars(webappRoot)) {
            urls.add(jar.toUri().toURL());
        }
        return urls.toArray(new URL[0]);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> clazz = findLoadedClass(name);
            if (clazz == null) {
                if (name.startsWith("java.") || name.startsWith("jdk.")) {
                    clazz = getParent().loadClass(name);
                } else if (policy.parentFirst(name)) {
                    try {
                        clazz = getParent().loadClass(name);
                    } catch (ClassNotFoundException e) {
                        clazz = findClass(name);
                    }
                } else {
                    try {
                        clazz = findClass(name);
                    } catch (ClassNotFoundException e) {
                        clazz = getParent().loadClass(name);
                    }
                }
            }
            if (resolve) {
                resolveClass(clazz);
            }
            return clazz;
        }
    }

    // ------------------------------------------------------------------
    // 打包 WAR（zipfs）类 / 资源加载
    // ------------------------------------------------------------------

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        if (!packed) {
            return super.findClass(name);
        }
        String entryName = name.replace('.', '/') + ".class";
        byte[] bytes = readPackedClassesFile(entryName);
        if (bytes == null) {
            for (PackedJar jar : packedJars) {
                bytes = jar.readEntry(entryName);
                if (bytes != null) {
                    break;
                }
            }
        }
        if (bytes == null) {
            throw new ClassNotFoundException(name);
        }
        definePackageIfNeeded(name);
        return defineClass(name, bytes, 0, bytes.length);
    }

    @Override
    public URL findResource(String name) {
        if (!packed) {
            return super.findResource(name);
        }
        try {
            URL local = findPackedClassesResource(name);
            if (local != null) {
                return local;
            }
            for (PackedJar jar : packedJars) {
                if (jar.hasEntry(name)) {
                    return jar.entryUrl(name);
                }
            }
        } catch (IOException ignored) {
            // 资源缺失/不可读 → 与 URLClassLoader 语义一致：返回 null
        }
        return null;
    }

    @Override
    public Enumeration<URL> findResources(String name) throws IOException {
        if (!packed) {
            return super.findResources(name);
        }
        List<URL> urls = new ArrayList<>();
        URL local = findPackedClassesResource(name);
        if (local != null) {
            urls.add(local);
        }
        for (PackedJar jar : packedJars) {
            if (jar.hasEntry(name)) {
                urls.add(jar.entryUrl(name));
            }
        }
        return Collections.enumeration(urls);
    }

    /** WEB-INF/classes 下的资源（zipfs 路径 → 标准 jar: URL，可直接 openStream）。 */
    private URL findPackedClassesResource(String name) throws IOException {
        if (name == null || name.isEmpty() || name.startsWith("/")) {
            return null;
        }
        Path file = packedClassesRoot.resolve(name).normalize();
        if (!file.startsWith(packedClassesRoot) || !Files.isRegularFile(file)) {
            return null;
        }
        return file.toUri().toURL();
    }

    private byte[] readPackedClassesFile(String entryName) {
        try {
            Path file = packedClassesRoot.resolve(entryName).normalize();
            if (file.startsWith(packedClassesRoot) && Files.isRegularFile(file)) {
                return Files.readAllBytes(file);
            }
        } catch (IOException ignored) {
            // 缺失 → 继续查 WEB-INF/lib
        }
        return null;
    }

    /** 自行 defineClass 时补齐 Package（getPackage()/getAnnotation 等依赖）；已定义则跳过。 */
    private void definePackageIfNeeded(String className) {
        int dot = className.lastIndexOf('.');
        if (dot <= 0) {
            return;
        }
        String pkg = className.substring(0, dot);
        if (getDefinedPackage(pkg) != null) {
            return;
        }
        try {
            definePackage(pkg, null, null, null, null, null, null, null);
        } catch (IllegalArgumentException ignored) {
            // 并发定义 / 已由父加载器定义 → 忽略
        }
    }

    /**
     * 打包 WAR 的 WEB-INF/lib/*.jar 只读视图：条目索引懒加载 + 按需经 ZipInputStream 读取字节。
     * 不把整个 jar 常驻内存（大应用友好）；也不落盘（WAR 不扩展到 work/deploy）。
     */
    private static final class PackedJar {
        private final Path path;
        private final String name;
        private volatile Map<String, Long> index;

        PackedJar(Path path) {
            this.path = path;
            this.name = path.getFileName() == null ? path.toString() : path.getFileName().toString();
        }

        private Map<String, Long> index() throws IOException {
            Map<String, Long> idx = index;
            if (idx == null) {
                synchronized (this) {
                    idx = index;
                    if (idx == null) {
                        Map<String, Long> built = new LinkedHashMap<>();
                        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(path))) {
                            ZipEntry entry;
                            while ((entry = zip.getNextEntry()) != null) {
                                if (!entry.isDirectory()) {
                                    built.put(entry.getName(), entry.getSize());
                                }
                            }
                        }
                        idx = Collections.unmodifiableMap(built);
                        index = idx;
                    }
                }
            }
            return idx;
        }

        boolean hasEntry(String entryName) {
            try {
                return index().containsKey(entryName);
            } catch (IOException e) {
                return false;
            }
        }

        Long entrySize(String entryName) {
            try {
                return index().get(entryName);
            } catch (IOException e) {
                return null;
            }
        }

        byte[] readEntry(String entryName) {
            try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(path))) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    if (!entry.isDirectory() && entry.getName().equals(entryName)) {
                        return zip.readAllBytes();
                    }
                }
            } catch (IOException ignored) {
                // 损坏/不可读 jar → 视为条目不存在（与原 URLClassLoader 容错一致）
            }
            return null;
        }

        /**
         * 嵌套 jar 条目的资源 URL：{@code owcwar://localhost/<jarName>!/<entry>}，openStream 由自定义
         * handler 从当前 jar 读取（JDK 不支持 nested jar 的 jar: URL，故不能复用标准协议）。
         */
        URL entryUrl(String entryName) throws IOException {
            final String file = "/" + name + "!/" + entryName;
            URLStreamHandler handler = new URLStreamHandler() {
                @Override
                protected URLConnection openConnection(URL url) {
                    return new URLConnection(url) {
                        @Override
                        public void connect() {
                            connected = true;
                        }

                        @Override
                        public InputStream getInputStream() throws IOException {
                            byte[] bytes = readEntry(entryName);
                            if (bytes == null) {
                                throw new FileNotFoundException(url.toExternalForm());
                            }
                            return new ByteArrayInputStream(bytes);
                        }

                        @Override
                        public long getContentLengthLong() {
                            Long size = entrySize(entryName);
                            return size == null ? -1L : size;
                        }
                    };
                }

                @Override
                protected int hashCode(URL url) {
                    return file.hashCode();
                }

                @Override
                protected boolean equals(URL u1, URL u2) {
                    return u1.getProtocol().equals(u2.getProtocol())
                            && u1.getFile().equals(u2.getFile());
                }
            };
            return new URL(PACKED_RESOURCE_PROTOCOL, "localhost", -1, file, handler);
        }
    }

    // ------------------------------------------------------------------
    // 公共访问
    // ------------------------------------------------------------------

    /**
     * 仅在本 webapp 本地类路径（WEB-INF/classes、WEB-INF/lib/*.jar）中查找资源，不回调父加载器。
     * 用于 ServletContainerInitializer 等只应发现应用自带资源的场景。
     */
    public Enumeration<URL> getLocalResources(String name) throws IOException {
        return findResources(name);
    }

    /** 仅在本 webapp 本地类路径中查找单个资源。 */
    public URL getLocalResource(String name) {
        return findResource(name);
    }

    @Override
    public URL getResource(String name) {
        URL url = findResource(name);
        if (url == null) {
            url = getParent().getResource(name);
        }
        return url;
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        List<URL> urls = new ArrayList<>();
        Enumeration<URL> local = findResources(name);
        while (local.hasMoreElements()) {
            urls.add(local.nextElement());
        }
        Enumeration<URL> parent = getParent().getResources(name);
        while (parent.hasMoreElements()) {
            urls.add(parent.nextElement());
        }
        return Collections.enumeration(urls);
    }

    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            super.close();
            LOG.debug("WebappClassLoader closed for {}", webappRoot);
        }
    }

    public boolean isClosed() {
        return closed.get();
    }

    public Path webappRoot() {
        return webappRoot;
    }

    public List<Path> jarFiles() {
        return jarFiles;
    }

    public ClassLoaderPolicy policy() {
        return policy;
    }

    /** 是否为打包 WAR（zipfs）模式（unpackWars=false）。 */
    public boolean isPackedWar() {
        return packed;
    }

    public boolean isLoadedByWebapp(Class<?> clazz) {
        return clazz != null && clazz.getClassLoader() == this;
    }

    @Override
    public String toString() {
        Path name = webappRoot.getFileName();
        return "WebappClassLoader[" + (name == null ? webappRoot : name) + ", closed=" + closed.get() + ']';
    }
}
