package com.openweb.owc.servlet;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Multipart 落盘临时文件的 JVM 级（跨并发请求 / 跨 Context）字节配额跟踪器
 * （2026-12-26，OWC-DESIGN-012 §8.13）。
 *
 * <p>与单请求配额 {@code owc.multipart.maxSpillBytes}（{@link MultipartParser.SpillQuota}）互补：
 * 本类限制同一 JVM 内所有在途上传请求当前占用临时文件的<b>实际字节总数</b>，防止多个并发上传
 * 各自低于单请求配额、合计却打满磁盘。上限取系统属性 {@code owc.multipart.maxTotalSpillBytes}
 * （默认 256 MiB；{@code <= 0} 不限制，见 {@link MultipartSettings#maxTotalSpillBytes()}）。</p>
 *
 * <p>计数语义：</p>
 * <ul>
 *   <li>bytes 在真正写入临时文件前 {@link Reservation#add(long) 预留}（含超过 {@code fileSizeThreshold}
 *       时从内存搬到临时文件的字节、CTE 解码重写的新临时文件）；</li>
 *   <li>超过上限 → 立即抛 {@code IllegalStateException("Multipart total spill size ... exceeds
 *       maxTotalSpillBytes N")}（与该请求超 maxSpillBytes / maxFileSize 同语义：如实失败、清理临时文件，
 *       不静默丢弃）；</li>
 *   <li>临时文件被删除（{@code PartImpl.cleanupSpill()} / {@code Part.delete()} / 解析失败 abort /
 *       CTE 中间文件删除 / 容器请求收尾）时经 {@link Reservation#release()} 归还；释放幂等
 *       （同一 Reservation 重复 release 只扣一次）；</li>
 *   <li>进程被强杀后残留文件不在此计数（启动 / 首次使用清扫仍由 {@link MultipartTempFiles} 负责）。</li>
 * </ul>
 *
 * <p>线程安全：{@link AtomicLong} + CAS；所有请求 / Context 共享同一计数器。诊断用
 * {@link #inUseBytes()}；测试用 {@link #resetForTests()} 清空（正常请求流程不得调用）。</p>
 */
public final class MultipartSpillTracker {

    private static final AtomicLong IN_USE = new AtomicLong();

    private MultipartSpillTracker() {
    }

    /** 当前 JVM 内所有在途 multipart 临时文件已预留 / 占用的字节数（诊断 / 测试用）。 */
    public static long inUseBytes() {
        return IN_USE.get();
    }

    /** 当前全局配额上限（字节）；{@code <= 0} 表示不限制。 */
    public static long limitBytes() {
        return MultipartSettings.maxTotalSpillBytes();
    }

    /**
     * 新建一个从 0 开始的预留句柄；调用 {@link Reservation#add(long)} 逐段占用，用完
     * {@link Reservation#release()} 归还（幂等）。不占用配额时无需 release。
     */
    static Reservation newReservation() {
        return new Reservation();
    }

    /** 一次性预留 bytes 字节（超限 → IllegalStateException）；返回的句柄须在删除临时文件时 release。 */
    static Reservation acquire(long bytes) {
        Reservation r = new Reservation();
        r.add(bytes);
        return r;
    }

    private static void reserveBytes(long bytes) {
        if (bytes <= 0) {
            return;
        }
        long limit = MultipartSettings.maxTotalSpillBytes();
        while (true) {
            long current = IN_USE.get();
            long next = current + bytes;
            if (next < current) {
                throw new IllegalStateException("Multipart total spill size overflow (inUse=" + current
                        + ", add=" + bytes + ")");
            }
            if (limit > 0 && next > limit) {
                throw new IllegalStateException("Multipart total spill size " + next
                        + " exceeds maxTotalSpillBytes " + limit);
            }
            if (IN_USE.compareAndSet(current, next)) {
                return;
            }
        }
    }

    private static void releaseBytes(long bytes) {
        if (bytes <= 0) {
            return;
        }
        while (true) {
            long current = IN_USE.get();
            long next = Math.max(0L, current - bytes);
            if (IN_USE.compareAndSet(current, next)) {
                return;
            }
        }
    }

    /**
     * 清空全局计数（仅供测试 / 嵌入式重新初始化使用；正常请求流程无需调用）。
     * 注意：不会删除磁盘上已有的临时文件。
     */
    public static void resetForTests() {
        IN_USE.set(0L);
    }

    /**
     * 一次（或一组）临时文件落盘所占用的全局配额（可累加；{@link #release()} 幂等）。
     * 单线程使用（PartDraft 解析线程 / PartImpl 清理），内部同步以保证 release 与 add 不竞争。
     */
    static final class Reservation {
        private long bytes;
        private boolean released;

        private Reservation() {
        }

        /** 追加预留 bytes（超过全局上限 → IllegalStateException，不改变已占用）。 */
        synchronized void add(long n) {
            if (n <= 0) {
                return;
            }
            if (released) {
                throw new IllegalStateException("Multipart spill reservation already released");
            }
            reserveBytes(n);
            bytes += n;
        }

        /** 当前已预留字节数。 */
        synchronized long bytes() {
            return bytes;
        }

        /** 归还全部已预留字节（幂等）。 */
        void release() {
            long n;
            synchronized (this) {
                if (released) {
                    return;
                }
                released = true;
                n = bytes;
                bytes = 0;
            }
            releaseBytes(n);
        }
    }
}
