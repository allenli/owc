package com.openweb.owc.deployer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * WAR 解压器：严格防护 Zip Slip（路径穿越）与 zip bomb（条目数 / 解压总量限制）。
 *
 * <p>R9-DEPLOY-02：解压总量 / 条目数采用「外层 + {@code WEB-INF/lib/*.jar} 嵌套内层」统一预算——
 * 每个嵌套 jar 落盘后立即用 {@link PackedWarLimiter#scanNestedJar} 实际流式解压扫描其内层条目并计数
 * （与 packed 模式同一口径），防止默认 {@code unpackWars=true} 下通过嵌套 jar 绕过
 * {@code maxExtractedBytes}/{@code maxEntries}。</p>
 */
public final class WarExtractor {

    public static final long DEFAULT_MAX_TOTAL_BYTES = 512L * 1024 * 1024;
    public static final int DEFAULT_MAX_ENTRIES = 20_000;

    private final long maxTotalBytes;
    private final int maxEntries;

    public WarExtractor() {
        this(DEFAULT_MAX_TOTAL_BYTES, DEFAULT_MAX_ENTRIES);
    }

    public WarExtractor(long maxTotalBytes, int maxEntries) {
        this.maxTotalBytes = maxTotalBytes;
        this.maxEntries = maxEntries;
    }

    /**
     * 解压 WAR 到目标目录。
     *
     * @return 目标目录（绝对规范化路径）
     */
    public Path extract(Path war, Path dest) throws DeployException {
        Path targetRoot = dest.toAbsolutePath().normalize();
        try {
            deleteRecursively(targetRoot);
            Files.createDirectories(targetRoot);
        } catch (IOException e) {
            throw new DeployException("Failed to prepare deployment directory [" + targetRoot + "]: " + e.getMessage(), e);
        }

        long totalBytes = 0;
        int entryCount = 0;
        try (ZipFile zip = new ZipFile(war.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (++entryCount > maxEntries) {
                    throw new DeployException("WAR rejected: too many entries (> " + maxEntries + ")");
                }
                Path target = safeResolve(targetRoot, entry.getName());
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }
                Files.createDirectories(target.getParent());
                try (InputStream in = zip.getInputStream(entry); OutputStream out = Files.newOutputStream(target)) {
                    byte[] buffer = new byte[8192];
                    int n;
                    while ((n = in.read(buffer)) > 0) {
                        totalBytes += n;
                        if (totalBytes > maxTotalBytes) {
                            throw new DeployException("WAR rejected: extracted size exceeds limit ("
                                    + maxTotalBytes + " bytes; zip bomb protection)");
                        }
                        out.write(buffer, 0, n);
                    }
                }
                // R9-DEPLOY-02：按「落盘后的规范化相对路径」识别嵌套 jar（\、.、.. 等条目名归一化后
                // 可能落在 WEB-INF/lib/*.jar，随后会被 JarScanner/Files.list 当作嵌套 jar 读取）。
                String relative = targetRoot.relativize(target).toString().replace('\\', '/');
                if (PackedWarLimiter.isNestedLibJar(relative)) {
                    try (InputStream nestedIn = Files.newInputStream(target)) {
                        PackedWarLimiter.NestedScan nested = PackedWarLimiter.scanNestedJar(
                                nestedIn, totalBytes, entryCount, maxTotalBytes, maxEntries, relative);
                        entryCount += nested.entries();
                        totalBytes += nested.bytes();
                    }
                }
            }
        } catch (DeployException e) {
            cleanup(targetRoot);
            throw e;
        } catch (IOException e) {
            cleanup(targetRoot);
            throw new DeployException("Failed to extract WAR [" + war + "]: " + e.getMessage(), e);
        }
        return targetRoot;
    }

    /**
     * 校验并解析 zip 条目路径：拒绝绝对路径、盘符、反斜杠与 ".." 穿越。
     */
    static Path safeResolve(Path targetRoot, String entryName) throws DeployException {
        if (entryName == null || entryName.isEmpty()) {
            throw new DeployException("WAR rejected: empty entry name");
        }
        String normalized = entryName.replace('\\', '/');
        if (normalized.startsWith("/")) {
            throw new DeployException("WAR rejected: absolute entry path [" + entryName + "]");
        }
        if (normalized.contains(":")) {
            throw new DeployException("WAR rejected: drive-qualified entry path [" + entryName + "]");
        }
        for (String segment : normalized.split("/")) {
            if ("..".equals(segment)) {
                throw new DeployException("WAR rejected: path traversal entry [" + entryName + "]");
            }
        }
        Path resolved = targetRoot.resolve(normalized).normalize();
        if (!resolved.startsWith(targetRoot)) {
            throw new DeployException("WAR rejected: path escapes deployment directory [" + entryName + "]");
        }
        return resolved;
    }

    private void cleanup(Path targetRoot) {
        try {
            deleteRecursively(targetRoot);
        } catch (IOException ignored) {
            // best effort
        }
    }

    public static void deleteRecursively(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(path)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }
}
