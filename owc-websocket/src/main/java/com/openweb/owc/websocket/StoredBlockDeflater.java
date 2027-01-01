package com.openweb.owc.websocket;

/**
 * raw DEFLATE（RFC 1951）stored-block（{@code BTYPE=00}）编码器：为协商到
 * {@code server_max_window_bits < 15} 的 permessage-deflate 出站消息生成**与 LZ77 窗口无关**的
 * 合法 DEFLATE 流。
 *
 * <p><b>为什么需要</b>：JDK {@link java.util.zip.Deflater} 的 nowrap 模式固定 15 位（32 KiB）
 * 窗口且没有 windowBits API。若协商的 {@code server_max_window_bits=N<15}，直接用 JDK Deflater
 * 会输出引用超过 N 位历史距离的回引（对仅分配 N 位窗口的客户端解压器非法）。本编码器只输出
 * stored（未压缩）块：块内是字面量，不产生任何 LZ77 回引（距离为 0 → 不大于任何窗口），因此
 * RFC 7692 §7.1.2.1 要求的「服务端压缩窗口 ≤ N」严格成立——解码端即使只分配 8 位窗口也能解压。
 * 代价是压缩率 1:1（每个块 5 字节开销）；这是有意的降级，不是把 15 位窗口冒充成 N 位。</p>
 *
 * <p><b>帧格式</b>（与 zlib 对不可压缩数据 {@code Z_SYNC_FLUSH} 的输出同形）：</p>
 * <pre>
 *   for each chunk (≤ 65535 bytes):
 *      0x00                      ; BFINAL=0, BTYPE=00 (stored), 5 位填充为 0（字节对齐）
 *      LEN  (little-endian u16)  ; chunk length
 *      NLEN (little-endian u16)  ; one's complement of LEN
 *      chunk bytes
 *   ; SYNC_FLUSH 结束标记 = 空 stored 块: 0x00 0x00 0x00 0xFF 0xFF
 *   ; RFC 7692 §7.2.3：发送方剥离末尾 0x00 0x00 0xFF 0xFF（保留空块头字节 0x00），
 *   ; 接收方解压前补回该 4 字节。
 * </pre>
 *
 * <p>全部块 {@code BFINAL=0}（与 zlib SYNC_FLUSH 相同），因此 context takeover 时接收方可跨消息
 * 复用同一个 inflater：每条消息都以字节对齐的新块开始、以空 stored 块收尾，不结束 DEFLATE 流；
 * 同时因为没有回引，{@code no_context_takeover} 与 context takeover 两种模式输出完全一致，
 * 任意消息都可用全新 inflater 独立解压。</p>
 */
public final class StoredBlockDeflater {

    /** 单个 stored 块的最大数据字节数（LEN 为 16 位无符号）。 */
    public static final int MAX_STORED_BLOCK = 65535;

    /** 空 stored 块（SYNC_FLUSH 标记）的完整 5 字节：头 + LEN=0 + NLEN=0xFFFF。 */
    private static final byte[] EMPTY_BLOCK = {0x00, 0x00, 0x00, (byte) 0xFF, (byte) 0xFF};

    /** RFC 7692 §7.2.3 要求发送方剥离的 4 字节尾巴。 */
    private static final int STRIPPED_TAIL = 4;

    private StoredBlockDeflater() {
    }

    /**
     * 将整条消息编码为 raw DEFLATE stored-block 流，并按 RFC 7692 §7.2.3 剥离末尾 4 字节。
     *
     * @param payload 消息载荷（null 视为空）
     * @return 可直接作为 RSV1=1 帧载荷的字节：{@code [块...] + 0x00}（末尾 0x00 为被剥离 4 字节的
     *         空 stored 块头）；空载荷返回单字节 {@code [0x00]}
     */
    public static byte[] deflate(byte[] payload) {
        byte[] data = payload == null ? new byte[0] : payload;
        int blocks = data.length == 0 ? 0 : (data.length + MAX_STORED_BLOCK - 1) / MAX_STORED_BLOCK;
        byte[] out = new byte[blocks * 5 + data.length + EMPTY_BLOCK.length - STRIPPED_TAIL];
        int o = 0;
        for (int off = 0; off < data.length; off += MAX_STORED_BLOCK) {
            int n = Math.min(MAX_STORED_BLOCK, data.length - off);
            out[o++] = 0x00; // BFINAL=0, BTYPE=00（stored），随后 5 位填充为 0 → 整字节 0x00
            out[o++] = (byte) (n & 0xFF);
            out[o++] = (byte) ((n >>> 8) & 0xFF);
            int nlen = ~n & 0xFFFF;
            out[o++] = (byte) (nlen & 0xFF);
            out[o++] = (byte) ((nlen >>> 8) & 0xFF);
            System.arraycopy(data, off, out, o, n);
            o += n;
        }
        // 只保留空 stored 块的头字节 0x00；其余 4 字节（0x00 0x00 0xFF 0xFF）按 RFC 7692 剥离。
        out[o++] = EMPTY_BLOCK[0];
        return out;
    }
}
