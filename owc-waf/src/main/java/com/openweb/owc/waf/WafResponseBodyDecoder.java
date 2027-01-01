package com.openweb.owc.waf;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

/**
 * 响应体解压（WAF 响应侧扫描前；OWC-DESIGN-009 §18.6.G / §18.9.C / §18.10 边界修正）。
 *
 * <p>支持 {@code Content-Encoding: gzip} / {@code x-gzip} / {@code deflate}（大小写不敏感；
 * {@code identity} 视为明文）。deflate 按 HTTP 语义先按 zlib 包裹（RFC 1950）解压，失败再按
 * raw deflate（RFC 1951，部分服务器实际发送的形态）重试。解压<strong>有界</strong>：最多保留
 * {@code maxBytes} 字节（与响应扫描窗口一致；默认 64 KiB），读到上限即停止，剩余内容丢弃并标记
 * {@link Result#truncated()} —— 防解压炸弹（压缩比可 >1000:1），且不绕过窗口内检测。</p>
 *
 * <p>非法/截断 gzip·deflate、或其它压缩编码（br/zstd/多编码）不抛出：返回 {@link Result#error()}
 * 描述，由 {@link WafManager} 按 {@code waf.failMode} 与边界策略处理（open：记录并跳过 body 扫描；
 * closed：403）。注意：声明了压缩但响应体为空（如 HEAD/304）按空明文处理，不算错误。</p>
 *
 * <p>br（Brotli）/ zstd 需要外部库（JDK 不内置解压器）；项目保持零外部 WAF 依赖 → 明确按「不支持的
 * 合法编码」跳过 body 扫描并记录，不按 failMode 阻断（见 §18.10 边界）。</p>
 */
final class WafResponseBodyDecoder {

    private static final byte[] EMPTY = new byte[0];
    /** 单次读取/解压缓冲（也决定解压循环的粒度；不随 maxBytes 增长）。 */
    private static final int CHUNK = 8192;

    private WafResponseBodyDecoder() {
    }

    /**
     * 解码结果。
     *
     * @param body        参与 WAF 扫描的字节（identity = 原始字节；成功解压 = 有界前缀；失败 = 空）
     * @param encoding    识别到的压缩编码（{@code "gzip"} / {@code "deflate"}；失败时也保留，便于日志/移除响应头）；
     *                    没有压缩编码或为不支持的编码时为 null
     * @param truncated   解压后内容超过上限被截断（已保留上限字节，仍会扫描）
     * @param error       非 null = 未能解码（非法/截断的压缩体，或不受支持的编码）
     * @param unsupported true = 不受支持的合法压缩编码（不是响应损坏；不按 failMode 阻断）
     */
    record Result(byte[] body, String encoding, boolean truncated, String error, boolean unsupported) {
        boolean ok() {
            return error == null;
        }

        /** 是否成功解压（error==null 且存在压缩编码）——成功后 WAF 响应视图应移除 Content-Encoding/Length。 */
        boolean decoded() {
            return error == null && encoding != null;
        }
    }

    static Result identity(byte[] raw) {
        return new Result(raw == null ? EMPTY : raw, null, false, null, false);
    }

    /**
     * 按 Content-Encoding 解码响应体。
     *
     * @param contentEncoding Content-Encoding 头（可含多个值，逗号分隔；可为 null/空）
     * @param raw             原始响应体字节
     * @param maxBytes        解压后保留上限（字节；&lt;=0 按 1 处理）——与响应体扫描窗口一致
     */
    static Result decode(String contentEncoding, byte[] raw, int maxBytes) {
        byte[] data = raw == null ? EMPTY : raw;
        // 空响应体（HEAD/204/304/未写 body）没有可扫描内容；即使带 Content-Encoding 也不当作损坏的压缩体。
        if (data.length == 0) {
            return new Result(data, null, false, null, false);
        }
        List<String> codings = codings(contentEncoding);
        if (codings.isEmpty()) {
            return identity(data);
        }
        if (codings.size() != 1) {
            // 多编码（如 gzip, br / br, gzip）：不作部分解码（可能误解码），整体跳过并记录。
            return new Result(EMPTY, null, false,
                    "unsupported response Content-Encoding: " + String.join(", ", codings), true);
        }
        String coding = codings.get(0);
        if (isGzip(coding)) {
            return gunzip(data, maxBytes);
        }
        if ("deflate".equals(coding)) {
            return inflateAuto(data, maxBytes);
        }
        return new Result(EMPTY, null, false,
                "unsupported response Content-Encoding: " + coding, true);
    }

    static boolean isGzip(String coding) {
        return "gzip".equals(coding) || "x-gzip".equals(coding);
    }

    // ------------------------------------------------------------------ gzip

    private static Result gunzip(byte[] data, int maxBytes) {
        int cap = Math.max(1, maxBytes);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(cap, CHUNK));
        boolean truncated = false;
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(data))) {
            byte[] buf = new byte[CHUNK];
            int total = 0;
            while (total < cap) {
                int n = gz.read(buf, 0, Math.min(buf.length, cap - total));
                if (n < 0) {
                    break;
                }
                out.write(buf, 0, n);
                total += n;
            }
            if (total >= cap) {
                // 已保留上限字节：再探测 1 字节判断是否还有更多（探测结果不保留；超限部分不扫描）。
                if (gz.read() >= 0) {
                    truncated = true;
                }
            }
        } catch (IOException | RuntimeException e) {
            return new Result(EMPTY, "gzip", false, "invalid gzip response body: " + describe(e), false);
        }
        return new Result(out.toByteArray(), "gzip", truncated, null, false);
    }

    // ------------------------------------------------------------------ deflate

    /**
     * deflate：先按 zlib 包裹解（HTTP 规范形态），失败再按 raw deflate 重试（部分服务器/代理实际发送）。
     * 两次尝试都有界；均失败才报 invalid deflate。
     */
    private static Result inflateAuto(byte[] data, int maxBytes) {
        InflateAttempt zlib = inflate(data, maxBytes, false);
        if (zlib.error == null) {
            return new Result(zlib.body, "deflate", zlib.truncated, null, false);
        }
        InflateAttempt raw = inflate(data, maxBytes, true);
        if (raw.error == null) {
            return new Result(raw.body, "deflate", raw.truncated, null, false);
        }
        // 两种形态都失败：报 zlib 尝试的错误（更贴近规范声明），并注明 raw 亦失败。
        return new Result(EMPTY, "deflate", false,
                "invalid deflate response body: " + zlib.error + " (raw deflate: " + raw.error + ")", false);
    }

    /** 一次有界 inflate 尝试（raw=false → zlib 包裹；raw=true → raw deflate）。 */
    private static InflateAttempt inflate(byte[] data, int maxBytes, boolean raw) {
        int cap = Math.max(1, maxBytes);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(cap, CHUNK));
        Inflater inf = new Inflater(raw);
        try {
            inf.setInput(data);
            byte[] buf = new byte[CHUNK];
            int total = 0;
            while (total < cap) {
                int n;
                try {
                    n = inf.inflate(buf, 0, Math.min(buf.length, cap - total));
                } catch (DataFormatException e) {
                    return InflateAttempt.error(describe(e));
                }
                if (n > 0) {
                    out.write(buf, 0, n);
                    total += n;
                } else if (inf.finished()) {
                    break;
                } else if (inf.needsDictionary()) {
                    return InflateAttempt.error("preset dictionary required");
                } else if (inf.needsInput()) {
                    return InflateAttempt.error("truncated stream");
                } else {
                    // 无进展且无明确状态（防御性防死循环）
                    return InflateAttempt.error("stream stalled");
                }
            }
            boolean truncated = false;
            if (total >= cap) {
                // 已保留上限字节：再探测 1 字节判断是否还有更多（探测结果不保留）。
                try {
                    if (inf.inflate(buf, 0, 1) > 0) {
                        truncated = true;
                    }
                } catch (DataFormatException e) {
                    // 已到输出上限：尾部损坏不影响已保留前缀的扫描（与超限截断同语义）。
                }
            } else if (!inf.finished() && !inf.needsInput() && !inf.needsDictionary()) {
                // 循环只会在 total==cap 或 finished/needsInput/needsDictionary 时退出；此处兜底。
                return InflateAttempt.error("incomplete stream");
            }
            return new InflateAttempt(out.toByteArray(), truncated, null);
        } finally {
            inf.end();
        }
    }

    private static final class InflateAttempt {
        final byte[] body;
        final boolean truncated;
        final String error;

        InflateAttempt(byte[] body, boolean truncated, String error) {
            this.body = body;
            this.truncated = truncated;
            this.error = error;
        }

        static InflateAttempt error(String message) {
            return new InflateAttempt(EMPTY, false, message);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static List<String> codings(String contentEncoding) {
        List<String> out = new ArrayList<>();
        if (contentEncoding == null) {
            return out;
        }
        for (String part : contentEncoding.split(",")) {
            String c = part.trim().toLowerCase(Locale.ROOT);
            if (c.isEmpty() || "identity".equals(c)) {
                continue;
            }
            out.add(c);
        }
        return out;
    }

    private static String describe(Throwable e) {
        String msg = e.getMessage();
        String s = e.getClass().getSimpleName() + (msg == null || msg.isBlank() ? "" : ": " + msg);
        return s.length() > 160 ? s.substring(0, 160) : s;
    }
}
