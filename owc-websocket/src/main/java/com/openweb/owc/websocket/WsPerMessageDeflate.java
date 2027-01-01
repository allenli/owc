package com.openweb.owc.websocket;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import jakarta.websocket.Extension;

/**
 * RFC 7692 {@code permessage-deflate} 扩展：握手协商 + 消息级 raw DEFLATE 压缩/解压。
 *
 * <p><b>协商（RFC 7692 §7.1）</b>：逐个解析客户端 offer（多 offer、引号值、参数去重、未知参数拒绝）。
 * 服务端支持 {@code server_no_context_takeover} / {@code client_no_context_takeover} /
 * {@code server_max_window_bits}（8–15，回显所接受的值）/ {@code client_max_window_bits}
 * （8–15，回显 15 或客户端 hint）。
 * 非法值（窗口位 &lt;8 或 &gt;15、前导零、无值/带值的 no_context_takeover 反转、重复/未知参数）
 * 一律拒绝该 offer（继续尝试后续 offer）。</p>
 *
 * <p><b>协商策略</b>（RFC 7692 允许服务端自行选择是否使用 context takeover）：</p>
 * <ul>
 *   <li><b>兼容模式</b>：offer 没有显式扩展参数（仅 {@code permessage-deflate}，或仅无值
 *       {@code client_max_window_bits}）时，沿用 OWC 既有行为，回应
 *       {@code permessage-deflate; server_no_context_takeover; client_no_context_takeover}
 *       （RFC 允许服务端无条件下发 {@code client_no_context_takeover}）；不使用 context takeover。</li>
 *   <li><b>RFC 显式参数模式</b>：offer 带任一显式参数时按 offer 精确协商：
 *       {@code server_no_context_takeover} / {@code client_no_context_takeover} 仅在客户端
 *       offer 中请求时才回显；未请求的方向允许 context takeover（服务端复用 Deflater/Inflater 状态）。
 *       {@code server_max_window_bits=N} 接受 8–15 并回显 N：N=15 走 JDK {@link Deflater}
 *       （15 位窗口）；N&lt;15 时服务端出站改用 {@link StoredBlockDeflater}（仅 stored block 的
 *       合法 raw DEFLATE，不回引 → 不依赖任何 LZ77 历史距离，任意 ≥8 位的窗口解压器可解，
 *       压缩率 1:1 的真实降级）。
 *       {@code client_max_window_bits[=N]} 回显 N（无值时回显 15，JDK Inflater 可正确解压 ≤15 位窗口）。</li>
 * </ul>
 *
 * <p><b>消息载荷约定（RFC 7692 §7.2.3）</b>：发送方压缩后剥离末尾 {@code 0x00 0x00 0xFF 0xFF}；
 * 接收方解压前补回该 4 字节。解压输出有界：最多产出 {@code maxMessageSize} 字节，
 * 超出立即以 1009 关闭（防 zip 膨胀）；非法 DEFLATE 数据以 1007 关闭。
 * context takeover 时 {@link Compressor}/{@link Decompressor} 复用同一 DEFLATE 上下文；
 * 否则每条消息前 {@code reset()}。</p>
 */
public final class WsPerMessageDeflate {

    public static final String NAME = "permessage-deflate";

    /** 兼容模式的 101 响应值（既有行为：双向 no_context_takeover）。 */
    public static final String RESPONSE_VALUE =
            "permessage-deflate; server_no_context_takeover; client_no_context_takeover";

    private static final byte[] DEFLATE_TAIL = {0x00, 0x00, (byte) 0xFF, (byte) 0xFF};
    private static final byte[] EMPTY = new byte[0];

    /** 兼容模式协商结果（两个 no_context_takeover 参数）。 */
    public static final Extension NEGOTIATED_EXTENSION = new NegotiatedExtension(List.of(
            new Param("server_no_context_takeover", null),
            new Param("client_no_context_takeover", null)));

    private WsPerMessageDeflate() {
    }

    // ------------------------------------------------------------------
    // 协商
    // ------------------------------------------------------------------

    /** 协商结果：方向性的 context takeover 开关 + 窗口位 + 响应头值 + {@link Extension} 视图。 */
    public static final class Negotiation {

        private final boolean serverNoContextTakeover;
        private final boolean clientNoContextTakeover;
        private final boolean serverMaxWindowBitsNegotiated;
        private final boolean clientMaxWindowBitsNegotiated;
        private final int serverMaxWindowBits;
        private final int clientMaxWindowBits;
        private final String responseValue;
        private final Extension extension;

        private Negotiation(boolean serverNoContextTakeover, boolean clientNoContextTakeover,
                            boolean serverMaxWindowBitsNegotiated, boolean clientMaxWindowBitsNegotiated,
                            int serverMaxWindowBits, int clientMaxWindowBits,
                            boolean legacy) {
            this.serverNoContextTakeover = serverNoContextTakeover;
            this.clientNoContextTakeover = clientNoContextTakeover;
            this.serverMaxWindowBitsNegotiated = serverMaxWindowBitsNegotiated;
            this.clientMaxWindowBitsNegotiated = clientMaxWindowBitsNegotiated;
            this.serverMaxWindowBits = serverMaxWindowBits;
            this.clientMaxWindowBits = clientMaxWindowBits;
            if (legacy) {
                this.responseValue = RESPONSE_VALUE;
                this.extension = NEGOTIATED_EXTENSION;
            } else {
                List<Extension.Parameter> params = new ArrayList<>();
                StringBuilder sb = new StringBuilder(NAME);
                if (serverNoContextTakeover) {
                    params.add(new Param("server_no_context_takeover", null));
                    sb.append("; server_no_context_takeover");
                }
                if (clientNoContextTakeover) {
                    params.add(new Param("client_no_context_takeover", null));
                    sb.append("; client_no_context_takeover");
                }
                if (serverMaxWindowBitsNegotiated) {
                    params.add(new Param("server_max_window_bits", Integer.toString(serverMaxWindowBits)));
                    sb.append("; server_max_window_bits=").append(serverMaxWindowBits);
                }
                if (clientMaxWindowBitsNegotiated) {
                    params.add(new Param("client_max_window_bits", Integer.toString(clientMaxWindowBits)));
                    sb.append("; client_max_window_bits=").append(clientMaxWindowBits);
                }
                this.responseValue = sb.toString();
                this.extension = new NegotiatedExtension(List.copyOf(params));
            }
        }

        /** 服务端必须每条消息使用空 LZ77 窗口（不回显/不请求 context takeover）。 */
        public boolean serverNoContextTakeover() {
            return serverNoContextTakeover;
        }

        /** 客户端必须每条消息使用空 LZ77 窗口。 */
        public boolean clientNoContextTakeover() {
            return clientNoContextTakeover;
        }

        /** 协商的 server_max_window_bits（8–15；未协商时为 15；&lt;15 时出站走 stored-block 降级）。 */
        public int serverMaxWindowBits() {
            return serverMaxWindowBits;
        }

        /** 协商的 client_max_window_bits（未协商时为 15）。 */
        public int clientMaxWindowBits() {
            return clientMaxWindowBits;
        }

        public boolean serverMaxWindowBitsNegotiated() {
            return serverMaxWindowBitsNegotiated;
        }

        public boolean clientMaxWindowBitsNegotiated() {
            return clientMaxWindowBitsNegotiated;
        }

        /** 101 响应中 {@code Sec-WebSocket-Extensions} 的值。 */
        public String responseValue() {
            return responseValue;
        }

        /** 会话 {@code getNegotiatedExtensions()} 使用的扩展描述。 */
        public Extension extension() {
            return extension;
        }

        @Override
        public String toString() {
            return responseValue;
        }
    }

    /**
     * 解析客户端 {@code Sec-WebSocket-Extensions} offer，决定是否接受 permessage-deflate。
     *
     * @return 协商得到的 {@link Extension}；不接受（未 offer / 仅其它扩展 / offer 非法）返回 null
     */
    public static Extension negotiate(String clientHeader) {
        Negotiation negotiation = negotiateDetailed(clientHeader);
        return negotiation == null ? null : negotiation.extension();
    }

    /**
     * 解析客户端 {@code Sec-WebSocket-Extensions} offer，返回完整协商结果（含 context takeover 开关）。
     *
     * @return 协商结果；不接受（未 offer / 仅其它扩展 / offer 非法）返回 null
     */
    public static Negotiation negotiateDetailed(String clientHeader) {
        if (clientHeader == null || clientHeader.isBlank()) {
            return null;
        }
        for (String offer : splitTopLevel(clientHeader, ',')) {
            List<String> parts = splitTopLevel(offer, ';');
            if (parts.isEmpty()) {
                continue;
            }
            String name = parts.get(0).trim();
            if (!NAME.equalsIgnoreCase(name)) {
                continue; // 其它扩展：忽略
            }
            Negotiation negotiation = negotiateOffer(parts.subList(1, parts.size()));
            if (negotiation != null) {
                return negotiation;
            }
        }
        return null;
    }

    private static Negotiation negotiateOffer(List<String> rawParams) {
        boolean offeredServerNo = false;
        boolean offeredClientNo = false;
        boolean offeredServerBits = false;
        boolean offeredClientBits = false;
        int requestedServerBits = 15;
        int requestedClientBits = 15;
        boolean explicit = false;
        Set<String> seen = new HashSet<>();
        for (String raw : rawParams) {
            String[] kv = parseParam(raw);
            if (kv == null) {
                return null;
            }
            String name = kv[0].toLowerCase(Locale.ROOT);
            String value = kv[1];
            if (!seen.add(name)) {
                return null; // 重复参数
            }
            switch (name) {
                case "server_no_context_takeover" -> {
                    if (value != null) {
                        return null;
                    }
                    offeredServerNo = true;
                    explicit = true;
                }
                case "client_no_context_takeover" -> {
                    if (value != null) {
                        return null;
                    }
                    offeredClientNo = true;
                    explicit = true;
                }
                case "server_max_window_bits" -> {
                    Integer bits = parseBits(value);
                    if (bits == null) {
                        return null; // 无值 / 非数字 / 前导零 / 越界（<8 或 >15）→ 拒绝该 offer
                    }
                    offeredServerBits = true;
                    explicit = true;
                    requestedServerBits = bits;
                }
                case "client_max_window_bits" -> {
                    offeredClientBits = true;
                    if (value == null) {
                        // 无值：仅作为 hint；若 offer 没有其它显式参数则走兼容模式（不回显该参数）。
                        continue;
                    }
                    Integer bits = parseBits(value);
                    if (bits == null) {
                        return null;
                    }
                    requestedClientBits = bits;
                    explicit = true;
                }
                default -> {
                    return null; // RFC 7692 §7.1：未知参数必须拒绝该 offer
                }
            }
        }
        if (!explicit) {
            // 兼容模式：既有行为（双向 no_context_takeover；无值 client_max_window_bits 不回显）。
            return new Negotiation(true, true, false, false, 15, 15, true);
        }
        // RFC 显式参数模式：仅回显客户端请求的 no_context_takeover；未请求方向启用 context takeover。
        return new Negotiation(offeredServerNo, offeredClientNo, offeredServerBits, offeredClientBits,
                offeredServerBits ? requestedServerBits : 15,
                offeredClientBits ? requestedClientBits : 15, false);
    }

    private static Integer parseBits(String value) {
        if (value == null || value.isEmpty() || value.length() > 2) {
            return null;
        }
        if (value.length() > 1 && value.charAt(0) == '0') {
            return null; // 不允许前导零
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
        }
        try {
            int bits = Integer.parseInt(value);
            return bits >= 8 && bits <= 15 ? bits : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String[] parseParam(String raw) {
        int eq = -1;
        boolean quoted = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            } else if (c == '=' && !quoted) {
                eq = i;
                break;
            }
        }
        String name = (eq < 0 ? raw : raw.substring(0, eq)).trim();
        if (name.isEmpty()) {
            return null;
        }
        String value = eq < 0 ? null : raw.substring(eq + 1).trim();
        if (value != null) {
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
            } else if (value.isEmpty() || value.indexOf('"') >= 0) {
                return null;
            }
        }
        return new String[] {name, value};
    }

    private static List<String> splitTopLevel(String value, char separator) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"') {
                quoted = !quoted;
                current.append(c);
            } else if (c == '\\' && quoted && i + 1 < value.length()) {
                current.append(c).append(value.charAt(++i));
            } else if (c == separator && !quoted) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts;
    }

    // ------------------------------------------------------------------
    // 压缩 / 解压（无状态便捷入口：每条消息新建上下文）
    // ------------------------------------------------------------------

    /**
     * 压缩一条完整消息（raw DEFLATE + SYNC_FLUSH 后剥离 4 字节尾巴）。每次调用独立上下文。
     */
    public static byte[] compress(byte[] payload) {
        try (Compressor compressor = new Compressor(true)) {
            return compressor.compress(payload);
        }
    }

    /**
     * 有界解压一条完整消息：补回 DEFLATE 尾巴后 inflate，输出超过 {@code maxMessageSize} 立即 1009。
     *
     * @throws WsProtocolException 1007（非法压缩数据）或 1009（解压后超限）
     */
    public static byte[] decompress(byte[] payload, int maxMessageSize) throws WsProtocolException {
        try (Decompressor decompressor = new Decompressor(true)) {
            return decompressor.decompress(payload, maxMessageSize);
        }
    }

    /**
     * 一条连接的出站压缩上下文：{@code noContextTakeover=true} 时每条消息前 reset，
     * 否则复用 LZ77 窗口（server context takeover）。
     *
     * <p>窗口位：{@code serverMaxWindowBits=15}（默认）使用 JDK {@link Deflater}（32 KiB 窗口）；
     * 8–14 时改用 {@link StoredBlockDeflater} 输出仅含 stored block 的合法 raw DEFLATE 流
     * （无 LZ77 回引 → 实际历史距离为 0，满足协商窗口；stored block 无历史，因此两种
     * context takeover 模式的输出一致，且跨消息复用 inflater 的客户端仍可正常解压）。</p>
     */
    public static final class Compressor implements AutoCloseable {

        private final boolean noContextTakeover;
        private final Deflater deflater;
        private final boolean storedBlocks;
        private boolean ended;

        /** 15 位窗口（JDK Deflater）压缩上下文；等价于 {@code Compressor(noContextTakeover, 15)}。 */
        public Compressor(boolean noContextTakeover) {
            this(noContextTakeover, 15);
        }

        /**
         * @param noContextTakeover   true 时每条消息重置（stored-block 路径无状态，输出本就一致）
         * @param serverMaxWindowBits 协商的 server_max_window_bits（8–15）；&lt;15 走 stored-block 降级
         * @throws IllegalArgumentException 窗口位不在 8–15 时
         */
        public Compressor(boolean noContextTakeover, int serverMaxWindowBits) {
            if (serverMaxWindowBits < 8 || serverMaxWindowBits > 15) {
                throw new IllegalArgumentException(
                        "server_max_window_bits must be 8..15, got " + serverMaxWindowBits);
            }
            this.noContextTakeover = noContextTakeover;
            this.storedBlocks = serverMaxWindowBits < 15;
            this.deflater = storedBlocks ? null : new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        }

        /** 压缩一条完整消息；必须与发送顺序一致（同一上下文跨消息复用）。 */
        public synchronized byte[] compress(byte[] payload) {
            if (ended) {
                throw new IllegalStateException("permessage-deflate compressor is closed");
            }
            byte[] data = payload == null ? EMPTY : payload;
            if (storedBlocks) {
                // 只发 stored block：无 LZ77 回引，对任何 ≥8 位窗口的 inflater 合法；无状态。
                return StoredBlockDeflater.deflate(data);
            }
            if (noContextTakeover) {
                deflater.reset();
            }
            deflater.setInput(data);
            byte[] raw = deflateSyncFlush(deflater, data.length);
            return stripTail(raw);
        }

        @Override
        public synchronized void close() {
            if (!ended) {
                ended = true;
                if (deflater != null) {
                    deflater.end();
                }
            }
        }
    }

    /**
     * 一条连接的入站解压上下文：{@code noContextTakeover=true} 时每条消息前 reset，
     * 否则复用 LZ77 窗口（client context takeover，RFC 7692 §7.2.2 要求必须复用）。
     */
    public static final class Decompressor implements AutoCloseable {

        private final boolean noContextTakeover;
        private final Inflater inflater;
        private boolean ended;

        public Decompressor(boolean noContextTakeover) {
            this.noContextTakeover = noContextTakeover;
            this.inflater = new Inflater(true);
        }

        /** 有界解压一条完整消息；{@code maxMessageSize} 为解压后字节上限。 */
        public synchronized byte[] decompress(byte[] payload, int maxMessageSize) throws WsProtocolException {
            if (ended) {
                throw new IllegalStateException("permessage-deflate decompressor is closed");
            }
            if (noContextTakeover) {
                inflater.reset();
            }
            byte[] data = payload == null ? EMPTY : payload;
            byte[] input = new byte[data.length + DEFLATE_TAIL.length];
            System.arraycopy(data, 0, input, 0, data.length);
            System.arraycopy(DEFLATE_TAIL, 0, input, data.length, DEFLATE_TAIL.length);
            inflater.setInput(input);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(32, Math.min(data.length * 2, 4096)));
            byte[] buf = new byte[4096];
            while (true) {
                int n;
                try {
                    n = inflater.inflate(buf);
                } catch (DataFormatException e) {
                    throw new WsProtocolException(1007, "invalid compressed message payload");
                }
                if (n > 0) {
                    if ((long) out.size() + n > maxMessageSize) {
                        throw new WsProtocolException(1009,
                                "message too big after decompression (limit " + maxMessageSize + ")");
                    }
                    out.write(buf, 0, n);
                    continue;
                }
                if (inflater.finished() || inflater.needsInput()) {
                    break;
                }
                if (inflater.needsDictionary()) {
                    throw new WsProtocolException(1007, "invalid compressed message payload (dictionary required)");
                }
                break;
            }
            return out.toByteArray();
        }

        @Override
        public synchronized void close() {
            if (!ended) {
                ended = true;
                inflater.end();
            }
        }
    }

    private static byte[] deflateSyncFlush(Deflater deflater, int hint) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(16, Math.min(hint, 8192)));
        byte[] buf = new byte[8192];
        while (true) {
            int n = deflater.deflate(buf, 0, buf.length, Deflater.SYNC_FLUSH);
            if (n > 0) {
                out.write(buf, 0, n);
            }
            if (n == 0) {
                break;
            }
            if (deflater.needsInput() && n < buf.length) {
                break;
            }
        }
        return out.toByteArray();
    }

    private static byte[] stripTail(byte[] raw) {
        if (raw.length >= DEFLATE_TAIL.length && endsWithTail(raw)) {
            return Arrays.copyOf(raw, raw.length - DEFLATE_TAIL.length);
        }
        return raw;
    }

    private static boolean endsWithTail(byte[] raw) {
        int o = raw.length - DEFLATE_TAIL.length;
        for (int i = 0; i < DEFLATE_TAIL.length; i++) {
            if (raw[o + i] != DEFLATE_TAIL[i]) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // Extension 描述
    // ------------------------------------------------------------------

    /** 协商结果的 jakarta.websocket.Extension 视图：name + 协商参数。 */
    public static final class NegotiatedExtension implements Extension {

        private final List<Parameter> parameters;

        private NegotiatedExtension(List<Parameter> parameters) {
            this.parameters = List.copyOf(parameters);
        }

        @Override
        public String getName() {
            return NAME;
        }

        @Override
        public List<Parameter> getParameters() {
            return parameters;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(NAME);
            for (Parameter p : parameters) {
                sb.append("; ").append(p);
            }
            return sb.toString();
        }
    }

    /** Extension.Parameter 简单实现（无值参数的 value 为 null）。 */
    public static final class Param implements Extension.Parameter {

        private final String name;
        private final String value;

        public Param(String name, String value) {
            this.name = name;
            this.value = value;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getValue() {
            return value;
        }

        @Override
        public String toString() {
            return value == null ? name : name + "=" + value;
        }
    }
}
