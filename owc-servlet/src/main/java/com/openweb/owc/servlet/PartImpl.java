package com.openweb.owc.servlet;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.servlet.http.Part;

/**
 * Multipart {@link Part} 实现（OWC-DESIGN-012，2026-12-25）。
 *
 * <p>内容存储（2026-12-26 起）：大小不超过 {@code MultipartConfigElement.getFileSizeThreshold()} 的 part 驻留内存；
 * 超过阈值的 part 由 {@link MultipartParser} 写入 {@code location} 下的随机临时文件（前缀
 * {@code owc_mp_}，POSIX 权限 600），本类按需从文件读取。自动落盘的临时文件在请求结束时由容器调用
 * {@link #cleanupSpill()} 删除；{@link #write(String)} 显式写出的目标文件不随请求结束删除
 * （由应用或 {@link #delete()} 管理）。</p>
 *
 * <p>嵌套 multipart/mixed（2026-12-26，OWC-DESIGN-012 §8）：本类实现 OWC 扩展接口
 * {@link MultipartPart}；承载嵌套内容的 part 由 {@link MultipartParser} 递归解析后经
 * {@link #setNestedParts(List)} 挂上子 part；{@link #cleanupSpill()} 递归清理子 part 的临时文件。</p>
 */
final class PartImpl implements MultipartPart {

    /** 自动落盘临时文件前缀/后缀（测试与诊断可据此识别；见 docs/design/multipart-design.md）。 */
    static final String SPILL_PREFIX = "owc_mp_";
    static final String SPILL_SUFFIX = ".tmp";

    private final String name;
    private final String submittedFileName;
    private final String contentType;
    private final Map<String, List<String>> headers;
    /** 内存 part 的内容（落盘 part 为 null）。 */
    private final byte[] data;
    /** 落盘 part 的临时文件（内存 part 为 null）。 */
    private final Path tempFile;
    private final long size;
    private final String location;
    /** 该落盘临时文件占用的 JVM 级全局配额（2026-12-26，§8.13；内存 part / 无配额为 null）。 */
    private final MultipartSpillTracker.Reservation spillReservation;
    private Path writtenFile;
    /** 嵌套 multipart/mixed 的子 part（非嵌套 part 为空；2026-12-26）。 */
    private volatile List<PartImpl> nestedParts = Collections.emptyList();
    private volatile boolean nestedMultipart;

    PartImpl(String name, String submittedFileName, String contentType, Map<String, List<String>> headers,
             byte[] data, String location) {
        this(name, submittedFileName, contentType, headers, data == null ? new byte[0] : data, null,
                data == null ? 0 : data.length, location, null);
    }

    private PartImpl(String name, String submittedFileName, String contentType,
                     Map<String, List<String>> headers, byte[] data, Path tempFile, long size, String location,
                     MultipartSpillTracker.Reservation spillReservation) {
        this.name = name == null ? "" : name;
        this.submittedFileName = submittedFileName;
        this.contentType = contentType;
        this.headers = headers == null ? Collections.emptyMap() : headers;
        this.data = data;
        this.tempFile = tempFile;
        this.size = size;
        this.location = location;
        this.spillReservation = spillReservation;
    }

    /** 创建已落盘的 part：内容在 {@code tempFile}（大小 {@code size}），不再持有内存副本。 */
    static PartImpl spilled(String name, String submittedFileName, String contentType,
                            Map<String, List<String>> headers, Path tempFile, long size, String location) {
        return spilled(name, submittedFileName, contentType, headers, tempFile, size, location, null);
    }

    /** 创建已落盘的 part，并携带该临时文件占用的 JVM 级全局落盘配额（2026-12-26，§8.13）。 */
    static PartImpl spilled(String name, String submittedFileName, String contentType,
                            Map<String, List<String>> headers, Path tempFile, long size, String location,
                            MultipartSpillTracker.Reservation spillReservation) {
        return new PartImpl(name, submittedFileName, contentType, headers, null, tempFile, size, location,
                spillReservation);
    }

    // ------------------------------------------------------------------
    // OWC 扩展：嵌套 multipart/mixed（2026-12-26，OWC-DESIGN-012 §8）
    // ------------------------------------------------------------------

    /** 挂载嵌套解析得到的子 part（由 {@link MultipartParser} 调用；仅解析阶段一次设置）。 */
    void setNestedParts(List<PartImpl> children) {
        this.nestedParts = children == null || children.isEmpty() ? Collections.emptyList() : List.copyOf(children);
        this.nestedMultipart = !this.nestedParts.isEmpty();
    }

    @Override
    public boolean isNestedMultipart() {
        return nestedMultipart;
    }

    @Override
    public Collection<Part> getNestedParts() {
        return Collections.unmodifiableList(new ArrayList<>(nestedParts));
    }

    /** 包内：嵌套子 part（清理 / 诊断用）。 */
    List<PartImpl> nestedParts() {
        return nestedParts;
    }

    /** 包内：是否自动落盘（临时文件存储）。 */
    boolean isSpilled() {
        return tempFile != null;
    }

    /** 包内：自动落盘临时文件（内存 part 为 null；嵌套解析 / 诊断用）。 */
    Path tempFile() {
        return tempFile;
    }

    @Override
    public InputStream getInputStream() throws IOException {
        if (tempFile != null) {
            return Files.newInputStream(tempFile);
        }
        return new ByteArrayInputStream(data);
    }

    @Override
    public String getContentType() {
        return contentType;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public String getSubmittedFileName() {
        return submittedFileName;
    }

    @Override
    public long getSize() {
        return size;
    }

    @Override
    public void write(String fileName) throws IOException {
        if (fileName == null || fileName.isEmpty()) {
            throw new IllegalArgumentException("fileName must not be empty");
        }
        Path target = Path.of(fileName);
        if (!target.isAbsolute()) {
            Path base = (location == null || location.isBlank())
                    ? Path.of(System.getProperty("java.io.tmpdir", "."))
                    : Path.of(location);
            target = base.resolve(fileName);
        }
        target = target.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if (tempFile != null) {
            Files.copy(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.write(target, data);
        }
        this.writtenFile = target;
    }

    @Override
    public void delete() throws IOException {
        if (writtenFile != null) {
            Files.deleteIfExists(writtenFile);
            writtenFile = null;
        }
        // 同时删除底层存储（落盘 part 的自动临时文件）；幂等。
        if (tempFile != null) {
            Files.deleteIfExists(tempFile);
        }
        releaseSpillReservation();
        // 嵌套 multipart/mixed 子 part（含其写出文件 / 自动落盘文件）：一并删除（2026-12-26）
        for (PartImpl child : nestedParts) {
            child.delete();
        }
    }

    /**
     * 请求结束时清理自动落盘的临时文件（保留 {@link #write(String)} 显式写出的目标文件）；
     * 幂等，失败仅尽力而为（不打断请求收尾）。由容器在请求完成后调用。
     */
    void cleanupSpill() {
        if (tempFile != null) {
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException | RuntimeException ignored) {
                // best effort：临时目录异常不应影响响应收尾
            }
        }
        releaseSpillReservation();
        // 嵌套 multipart/mixed 的子 part 同样可能自动落盘：递归清理（2026-12-26）
        for (PartImpl child : nestedParts) {
            child.cleanupSpill();
        }
    }

    /** 归还该落盘临时文件占用的 JVM 级全局配额（幂等；§8.13）。 */
    private void releaseSpillReservation() {
        if (spillReservation != null) {
            spillReservation.release();
        }
    }

    @Override
    public String getHeader(String name) {
        if (name == null) {
            return null;
        }
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) {
                List<String> v = e.getValue();
                return v == null || v.isEmpty() ? null : v.get(0);
            }
        }
        return null;
    }

    @Override
    public Collection<String> getHeaders(String name) {
        if (name == null) {
            return Collections.emptyList();
        }
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) {
                return Collections.unmodifiableList(e.getValue());
            }
        }
        return Collections.emptyList();
    }

    @Override
    public Collection<String> getHeaderNames() {
        return Collections.unmodifiableCollection(new ArrayList<>(headers.keySet()));
    }

    /** 内容字节（包内：RequestImpl 用于 multipart 表单字段 → getParameter）；落盘 part 从文件读取。 */
    byte[] bytes() throws IOException {
        if (tempFile != null) {
            return Files.readAllBytes(tempFile);
        }
        return data;
    }

    @Override
    public String toString() {
        return "PartImpl{name='" + name + "', fileName='" + submittedFileName + "', size=" + size
                + (tempFile != null ? ", spilled=true" : "") + "}";
    }
}
