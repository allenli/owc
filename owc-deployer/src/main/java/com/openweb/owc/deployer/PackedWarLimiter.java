package com.openweb.owc.deployer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * packed WAR（{@code unpackWars=false}，zipfs 只读挂载、不解压）的部署期上限校验。
 *
 * <p>背景：{@code WarExtractor} 只在解压路径执行 {@code maxEntries} / {@code maxExtractedBytes}
 * 防护；packed 模式不运行解压器，zipfs 会按需读取条目，因此注解扫描 / 类加载 / 嵌套 jar 遍历
 * 可能被超大 WAR 或 zip bomb 拖垮。本类在挂载 zipfs 之后、任何扫描/加载之前，对 WAR 做一次
 * <b>只读结构 + 有界解压</b>的预检：</p>
 * <ul>
 *   <li><b>外层条目</b>（与 {@link WarExtractor} 相同口径）：遍历 zip 中央目录，每个条目（含目录条目）
 *       计入 {@code maxEntries}；普通文件 <b>实际流式解压读取</b>并计入 {@code maxExtractedBytes}
 *       （<b>不信任可伪造的 {@code ZipEntry.getSize()}</b>——2026-12-26 第三轮审查 B-2：伪造小 size 的
 *       zip bomb 曾可绕过）；</li>
 *   <li><b>嵌套 jar</b>（{@code WEB-INF/lib/*.jar}，即 {@code JarScanner}/{@code AnnotationScanner}/
 *       {@code WebappClassLoader} 会遍历的 jar）：用 {@link ZipInputStream} 逐条 <b>实际读取/解压</b>其内容，
 *       把内层条目数计入 {@code maxEntries}、实际解压字节计入 {@code maxExtractedBytes}；嵌套 jar 自身的
 *       容器字节不计。超限立即中止，不会等整包读完。</li>
 * </ul>
 *
 * <p>因此界内 WAR 的扫描/加载工作量有上界：外层未压缩总大小 + 嵌套 jar 内层解压总字节
 * ≤ {@code maxExtractedBytes}，外层条目数 + 嵌套 jar 内层条目数 ≤ {@code maxEntries}。</p>
 *
 * <p>R9-DEPLOY-02：同一口径现在也适用于 <b>unpack</b> 路径——{@link WarExtractor} 解压
 * {@code WEB-INF/lib/*.jar} 后调用本类的嵌套扫描（{@link #scanNestedJar}）把内层实际解压字节/条目
 * 计入同一预算；因此默认 {@code unpackWars=true} 不再能通过嵌套 jar 绕过限额。这里的
 * {@link #scanNestedJar}/{@link #isNestedLibJar} 为两条路径共用。</p>
 *
 * <p>错误消息沿用 {@link WarExtractor} 风格并包含上限数值，便于诊断。超限抛出
 * {@link DeployException}，由 {@link HostDeployer} 关闭 zipfs 并把部署状态置为 FAILED。</p>
 */
final class PackedWarLimiter {

    private static final int BUFFER_SIZE = 8192;

    private PackedWarLimiter() {
    }

    /**
     * 校验 packed WAR 是否在上限内；超限抛 {@link DeployException}（消息含上限值）。
     *
     * @param war            WAR 文件（真实文件系统路径）
     * @param maxTotalBytes  允许的总解压字节上限（{@code DeployerConfig.maxExtractedBytes()}）
     * @param maxEntries     允许的条目数上限（{@code DeployerConfig.maxEntries()}）
     */
    static void validate(Path war, long maxTotalBytes, int maxEntries) throws DeployException {
        long totalBytes = 0;
        int entryCount = 0;
        byte[] buffer = new byte[BUFFER_SIZE];
        try (ZipFile zip = new ZipFile(war.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (++entryCount > maxEntries) {
                    throw tooManyEntries(maxEntries, "packed WAR");
                }
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (isNestedLibJar(name)) {
                    NestedScan nested;
                    try (InputStream in = zip.getInputStream(entry)) {
                        nested = scanNestedJar(in, totalBytes, entryCount, maxTotalBytes, maxEntries,
                                normalizeEntryName(name));
                    }
                    entryCount += nested.entries();
                    totalBytes += nested.bytes();
                } else {
                    // 2026-12-26 第三轮审查 B-2：不得信任 ZipEntry.getSize()（中央目录/本地头可被伪造为小值 →
                    // zip bomb 绕过）。外层普通条目也**实际流式解压读取**并计数（同嵌套 jar / WarExtractor 口径）。
                    try (InputStream in = zip.getInputStream(entry)) {
                        int n;
                        while ((n = in.read(buffer)) > 0) {
                            totalBytes += n;
                            if (totalBytes > maxTotalBytes) {
                                throw tooLarge(maxTotalBytes, "packed WAR");
                            }
                        }
                    }
                }
            }
        } catch (DeployException e) {
            throw e;
        } catch (IOException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new DeployException("Failed to validate packed WAR [" + war + "]: " + message, e);
        }
    }

    /**
     * 是否为本类加载器/注解扫描会遍历的嵌套 jar（直接位于 WEB-INF/lib 下的 *.jar）。
     *
     * <p>R9-DEPLOY-02：按规范化后的条目名判断（{@code \} → {@code /}、去掉 {@code .}/{@code ..} 段），
     * 防止 {@code WEB-INF/./lib/bomb.jar} 或 {@code WEB-INF/lib/../lib/bomb.jar} 解压后被
     * {@code Files.list(WEB-INF/lib)} 当成普通嵌套 jar，却逃过内层预算统计。</p>
     */
    static boolean isNestedLibJar(String entryName) {
        if (entryName == null) {
            return false;
        }
        String normalized = normalizeEntryName(entryName);
        if (!normalized.startsWith("WEB-INF/lib/") || !normalized.endsWith(".jar")) {
            return false;
        }
        String rest = normalized.substring("WEB-INF/lib/".length());
        return !rest.isEmpty() && rest.indexOf('/') < 0;
    }

    /** 规范化 zip 条目名（仅用于识别嵌套 jar / 预算统计，不用于文件落盘路径）。 */
    static String normalizeEntryName(String entryName) {
        if (entryName == null) {
            return "";
        }
        String slashed = entryName.replace('\\', '/');
        java.util.ArrayDeque<String> parts = new java.util.ArrayDeque<>();
        for (String segment : slashed.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!parts.isEmpty()) {
                    parts.removeLast();
                }
                continue;
            }
            parts.addLast(segment);
        }
        String normalized = String.join("/", parts);
        return slashed.endsWith("/") && !normalized.isEmpty() ? normalized + "/" : normalized;
    }

    record NestedScan(int entries, long bytes) {
    }

    /**
     * 顺序读取一个嵌套 jar 的全部条目：条目数 + 实际解压字节计入同一预算；超限立即中止。
     * 注意：{@link ZipInputStream} 跳过条目时也会解压数据，这里显式读取并计数（实际读取量即预算消耗量），
     * 既防止嵌套 jar 内的 zip bomb，也避免依赖可能被伪造的 {@code ZipEntry.getSize()}。
     */
    static NestedScan scanNestedJar(InputStream in, long outerBytes, int outerEntries,
                                    long maxTotalBytes, int maxEntries, String jarName)
            throws IOException, DeployException {
        int entries = 0;
        long bytes = 0;
        byte[] buffer = new byte[BUFFER_SIZE];
        try (ZipInputStream nested = new ZipInputStream(in)) {
            ZipEntry entry;
            while ((entry = nested.getNextEntry()) != null) {
                if (outerEntries + entries + 1 > maxEntries) {
                    throw tooManyEntries(maxEntries, "nested jar " + jarName);
                }
                entries++;
                int n;
                while ((n = nested.read(buffer)) > 0) {
                    bytes += n;
                    if (outerBytes + bytes > maxTotalBytes) {
                        throw tooLarge(maxTotalBytes, "nested jar " + jarName);
                    }
                }
            }
        }
        return new NestedScan(entries, bytes);
    }

    private static DeployException tooManyEntries(int maxEntries, String where) {
        return new DeployException("WAR rejected: too many entries (> " + maxEntries
                + "; zip bomb protection; " + where + ")");
    }

    private static DeployException tooLarge(long maxTotalBytes, String where) {
        return new DeployException("WAR rejected: extracted size exceeds limit (" + maxTotalBytes
                + " bytes; zip bomb protection; " + where + ")");
    }
}
