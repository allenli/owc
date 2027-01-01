package com.openweb.owc.websocket;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import jakarta.websocket.Extension;

import org.junit.jupiter.api.Test;

/**
 * RFC 7692 permessage-deflate 协商单元测试（2026-12-25 后续增强）：
 * no_context_takeover 按 offer 回显、窗口位协商/非法值拒绝、context takeover 开关。
 * 2026-12-26 第三轮补充：server_max_window_bits 8–14 的 stored-block 真窗口
 * （严格 BTYPE=00/BFINAL=0 解析、多块、空消息、context takeover 双向兼容）。
 */
class WsPerMessageDeflateTest {

    private static WsPerMessageDeflate.Negotiation negotiate(String offer) {
        return WsPerMessageDeflate.negotiateDetailed(offer);
    }

    @Test
    void legacyOfferWithoutExplicitParametersKeepsBidirectionalNoContextTakeover() {
        for (String offer : List.of("permessage-deflate", "permessage-deflate; client_max_window_bits")) {
            WsPerMessageDeflate.Negotiation n = negotiate(offer);
            assertThat(n).as(offer).isNotNull();
            assertThat(n.serverNoContextTakeover()).isTrue();
            assertThat(n.clientNoContextTakeover()).isTrue();
            assertThat(n.serverMaxWindowBitsNegotiated()).isFalse();
            assertThat(n.clientMaxWindowBitsNegotiated()).isFalse();
            assertThat(n.responseValue()).isEqualTo(
                    "permessage-deflate; server_no_context_takeover; client_no_context_takeover");
            assertThat(n.extension().getParameters())
                    .extracting(Extension.Parameter::getName)
                    .containsExactly("server_no_context_takeover", "client_no_context_takeover");
        }
    }

    @Test
    void explicitNoContextTakeoverParametersAreEchoedOnlyWhenOffered() {
        WsPerMessageDeflate.Negotiation serverOnly = negotiate(
                "permessage-deflate; server_no_context_takeover");
        assertThat(serverOnly.serverNoContextTakeover()).isTrue();
        assertThat(serverOnly.clientNoContextTakeover()).isFalse();
        assertThat(serverOnly.responseValue()).isEqualTo("permessage-deflate; server_no_context_takeover");

        WsPerMessageDeflate.Negotiation clientOnly = negotiate(
                "permessage-deflate; client_no_context_takeover");
        assertThat(clientOnly.serverNoContextTakeover()).isFalse();
        assertThat(clientOnly.clientNoContextTakeover()).isTrue();
        assertThat(clientOnly.responseValue()).isEqualTo("permessage-deflate; client_no_context_takeover");

        WsPerMessageDeflate.Negotiation both = negotiate(
                "permessage-deflate; client_no_context_takeover; server_no_context_takeover");
        assertThat(both.serverNoContextTakeover()).isTrue();
        assertThat(both.clientNoContextTakeover()).isTrue();
        assertThat(both.responseValue())
                .isEqualTo("permessage-deflate; server_no_context_takeover; client_no_context_takeover");

        // 未请求任何 no_context_takeover → 两个方向都允许 context takeover
        WsPerMessageDeflate.Negotiation takeover = negotiate(
                "permessage-deflate; server_max_window_bits=15");
        assertThat(takeover.serverNoContextTakeover()).isFalse();
        assertThat(takeover.clientNoContextTakeover()).isFalse();
    }

    @Test
    void windowBitsAreNegotiatedAndEchoed() {
        WsPerMessageDeflate.Negotiation n = negotiate(
                "permessage-deflate; server_max_window_bits=\"15\"; client_max_window_bits=\"10\"");
        assertThat(n).isNotNull();
        assertThat(n.serverMaxWindowBitsNegotiated()).isTrue();
        assertThat(n.serverMaxWindowBits()).isEqualTo(15);
        assertThat(n.clientMaxWindowBitsNegotiated()).isTrue();
        assertThat(n.clientMaxWindowBits()).isEqualTo(10);
        assertThat(n.responseValue())
                .isEqualTo("permessage-deflate; server_max_window_bits=15; client_max_window_bits=10");
        assertThat(n.extension().getParameters())
                .extracting(Extension.Parameter::getName, Extension.Parameter::getValue)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("server_max_window_bits", "15"),
                        org.assertj.core.groups.Tuple.tuple("client_max_window_bits", "10"));

        // 无值 client_max_window_bits + 另一个显式参数 → 回显 15
        WsPerMessageDeflate.Negotiation valueless = negotiate(
                "permessage-deflate; client_max_window_bits; server_max_window_bits=15");
        assertThat(valueless.clientMaxWindowBitsNegotiated()).isTrue();
        assertThat(valueless.clientMaxWindowBits()).isEqualTo(15);
        assertThat(valueless.responseValue())
                .isEqualTo("permessage-deflate; server_max_window_bits=15; client_max_window_bits=15");
    }

    @Test
    void invalidOffersAreDeclined() {
        List<String> invalid = List.of(
                "permessage-deflate; server_max_window_bits=7",
                "permessage-deflate; server_max_window_bits=16",
                "permessage-deflate; server_max_window_bits=010",
                "permessage-deflate; server_max_window_bits=08",
                "permessage-deflate; server_max_window_bits=abc",
                "permessage-deflate; server_max_window_bits=9x",
                "permessage-deflate; server_max_window_bits",
                "permessage-deflate; client_max_window_bits=7",
                "permessage-deflate; client_max_window_bits=16",
                "permessage-deflate; client_max_window_bits=abc",
                "permessage-deflate; client_max_window_bits=08",
                "permessage-deflate; server_no_context_takeover=1",
                "permessage-deflate; client_no_context_takeover=yes",
                "permessage-deflate; server_no_context_takeover; server_no_context_takeover",
                "permessage-deflate; client_max_window_bits=15; client_max_window_bits=10",
                "permessage-deflate; unknown_param=1",
                "permessage-deflate;",
                "permessage-deflate; =15");
        for (String offer : invalid) {
            assertThat(negotiate(offer)).as("should decline: " + offer).isNull();
        }
    }

    @Test
    void multipleOffersFallBackToFirstAcceptableAndOtherExtensionsAreIgnored() {
        // 第一个 offer 的 server_max_window_bits=7 非法 → 回退到第二个 offer
        WsPerMessageDeflate.Negotiation n = negotiate(
                "x-custom-ext; foo=bar, permessage-deflate; server_max_window_bits=7, "
                        + "permessage-deflate; client_max_window_bits=10");
        assertThat(n).isNotNull();
        assertThat(n.responseValue()).isEqualTo("permessage-deflate; client_max_window_bits=10");

        // server_max_window_bits=10 现在可满足 → 第一个 offer 直接胜出
        WsPerMessageDeflate.Negotiation first = negotiate(
                "permessage-deflate; server_max_window_bits=10, permessage-deflate; client_max_window_bits=10");
        assertThat(first).isNotNull();
        assertThat(first.responseValue()).isEqualTo("permessage-deflate; server_max_window_bits=10");

        assertThat(negotiate("x-webkit-deflate-frame")).isNull();
        assertThat(negotiate("")).isNull();
        assertThat(negotiate(null)).isNull();
    }

    @Test
    void compressorAndDecompressorReuseOrResetContext() throws Exception {
        byte[] payload = "shared lz77 window payload payload payload".repeat(40)
                .getBytes(StandardCharsets.UTF_8);

        // context takeover：复用上下文 → 第二条相同消息显著更短，且必须用同一 inflater 才能解
        try (WsPerMessageDeflate.Compressor compressor = new WsPerMessageDeflate.Compressor(false);
             WsPerMessageDeflate.Decompressor decompressor = new WsPerMessageDeflate.Decompressor(false)) {
            byte[] first = compressor.compress(payload);
            byte[] second = compressor.compress(payload);
            assertThat(second.length).isLessThan(first.length);
            assertThat(decompressor.decompress(first, 1_000_000)).isEqualTo(payload);
            assertThat(decompressor.decompress(second, 1_000_000)).isEqualTo(payload);
        }

        // no_context_takeover：每条消息 reset → 两条压缩结果一致、可各自独立解压
        try (WsPerMessageDeflate.Compressor compressor = new WsPerMessageDeflate.Compressor(true);
             WsPerMessageDeflate.Decompressor decompressor = new WsPerMessageDeflate.Decompressor(true)) {
            byte[] first = compressor.compress(payload);
            byte[] second = compressor.compress(payload);
            assertThat(second).isEqualTo(first);
            assertThat(decompressor.decompress(first, 1_000_000)).isEqualTo(payload);
            assertThat(decompressor.decompress(second, 1_000_000)).isEqualTo(payload);
        }

        // 有界解压：超限 1009
        try (WsPerMessageDeflate.Compressor compressor = new WsPerMessageDeflate.Compressor(true)) {
            byte[] compressed = compressor.compress(payload);
            try (WsPerMessageDeflate.Decompressor decompressor = new WsPerMessageDeflate.Decompressor(true)) {
                org.assertj.core.api.Assertions.assertThatThrownBy(
                                () -> decompressor.decompress(compressed, payload.length - 1))
                        .isInstanceOf(WsProtocolException.class)
                        .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1009));
            }
        }
    }

    // ------------------------------------------------------------------
    // server_max_window_bits 8–14：stored-block 降级（真窗口约束）
    // ------------------------------------------------------------------

    @Test
    void serverMaxWindowBits8To15AreAcceptedAndEchoed() {
        for (int bits = 8; bits <= 15; bits++) {
            WsPerMessageDeflate.Negotiation n = negotiate(
                    "permessage-deflate; server_max_window_bits=" + bits);
            assertThat(n).as("bits=" + bits).isNotNull();
            assertThat(n.serverMaxWindowBitsNegotiated()).isTrue();
            assertThat(n.serverMaxWindowBits()).isEqualTo(bits);
            assertThat(n.serverNoContextTakeover()).isFalse();
            assertThat(n.clientNoContextTakeover()).isFalse();
            assertThat(n.responseValue())
                    .isEqualTo("permessage-deflate; server_max_window_bits=" + bits);
            assertThat(n.extension().getParameters())
                    .extracting(Extension.Parameter::getName, Extension.Parameter::getValue)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple(
                            "server_max_window_bits", Integer.toString(bits)));
        }

        // 引号值 + 与 no_context_takeover 组合：按 offer 回显，窗口值保留
        WsPerMessageDeflate.Negotiation quoted = negotiate(
                "permessage-deflate; server_max_window_bits=\"9\"; server_no_context_takeover; "
                        + "client_no_context_takeover; client_max_window_bits=10");
        assertThat(quoted).isNotNull();
        assertThat(quoted.serverMaxWindowBits()).isEqualTo(9);
        assertThat(quoted.clientMaxWindowBits()).isEqualTo(10);
        assertThat(quoted.serverNoContextTakeover()).isTrue();
        assertThat(quoted.clientNoContextTakeover()).isTrue();
        assertThat(quoted.responseValue()).isEqualTo("permessage-deflate; server_no_context_takeover; "
                + "client_no_context_takeover; server_max_window_bits=9; client_max_window_bits=10");

        // 未协商 server_max_window_bits 时默认 15（保持既有行为）
        WsPerMessageDeflate.Negotiation defaulted = negotiate("permessage-deflate; client_max_window_bits=10");
        assertThat(defaulted).isNotNull();
        assertThat(defaulted.serverMaxWindowBits()).isEqualTo(15);
        assertThat(defaulted.serverMaxWindowBitsNegotiated()).isFalse();
    }

    @Test
    void serverWindowBelow15EmitsOnlyStoredBlocksSoAnyWindowCanDecode() throws Exception {
        int[] sizes = {0, 1, 5, 100, 65534, 65535, 65536, 131070, 131071, 200_000};
        for (int bits = 8; bits <= 14; bits++) {
            for (int size : sizes) {
                byte[] payload = pattern(size);
                byte[] compressed;
                try (WsPerMessageDeflate.Compressor compressor =
                             new WsPerMessageDeflate.Compressor(true, bits)) {
                    compressed = compressor.compress(payload);
                }
                // 每个 DEFLATE 块都是 stored（BTYPE=00、BFINAL=0）→ 无 LZ77 回引/距离，
                // 因此对只分配 bits 位窗口的解压器也合法；长度校验证明 >65535 被拆成多块。
                int blocks = size == 0 ? 0 : (size + StoredBlockDeflater.MAX_STORED_BLOCK - 1)
                        / StoredBlockDeflater.MAX_STORED_BLOCK;
                assertThat(compressed.length).as("bits=%d size=%d", bits, size)
                        .isEqualTo(1 + size + blocks * 5);
                assertStoredBlocksDecodeTo(compressed, payload);

                // 真实 JDK inflate（nowrap，15 位内部窗口，可解任意 ≤15 位窗口的合法流）
                try (WsPerMessageDeflate.Decompressor decompressor =
                             new WsPerMessageDeflate.Decompressor(true)) {
                    assertThat(decompressor.decompress(compressed, size)).isEqualTo(payload);
                }
            }
        }
    }

    @Test
    void storedBlockPathIsHistoryIndependentForBothContextTakeoverModes() throws Exception {
        byte[] first = ("stored-window-9 " + "abc".repeat(300)).getBytes(StandardCharsets.UTF_8);
        byte[] second = ("second-message " + "xyz".repeat(300)).getBytes(StandardCharsets.UTF_8);

        for (boolean noContextTakeover : new boolean[] {true, false}) {
            try (WsPerMessageDeflate.Compressor compressor =
                         new WsPerMessageDeflate.Compressor(noContextTakeover, 9);
                 WsPerMessageDeflate.Decompressor decompressor =
                         new WsPerMessageDeflate.Decompressor(noContextTakeover)) {
                byte[] c1 = compressor.compress(first);
                byte[] c2 = compressor.compress(second);
                byte[] c1Again = compressor.compress(first);
                assertStoredBlocksDecodeTo(c1, first);
                assertStoredBlocksDecodeTo(c2, second);
                assertThat(c1Again).as("stored blocks carry no history").isEqualTo(c1);
                assertThat(decompressor.decompress(c1, 1_000_000)).isEqualTo(first);
                assertThat(decompressor.decompress(c2, 1_000_000)).isEqualTo(second);
                assertThat(decompressor.decompress(c1Again, 1_000_000)).isEqualTo(first);
            }
        }

        // context takeover 下输出与 no_context_takeover 完全一致，且全新 inflater 可独立解每条消息
        byte[] takeover;
        byte[] reset;
        try (WsPerMessageDeflate.Compressor c = new WsPerMessageDeflate.Compressor(false, 8)) {
            takeover = c.compress(first);
        }
        try (WsPerMessageDeflate.Compressor c = new WsPerMessageDeflate.Compressor(true, 8)) {
            reset = c.compress(first);
        }
        assertThat(takeover).isEqualTo(reset);
        try (WsPerMessageDeflate.Decompressor fresh = new WsPerMessageDeflate.Decompressor(true)) {
            assertThat(fresh.decompress(takeover, 1_000_000)).isEqualTo(first);
        }
    }

    @Test
    void window15KeepsJdkLz77DeflaterWhileBelow15DegradesToStoredBlocks() throws Exception {
        byte[] repetitive = "abcdefgh".repeat(500).getBytes(StandardCharsets.UTF_8);
        byte[] at15;
        try (WsPerMessageDeflate.Compressor compressor = new WsPerMessageDeflate.Compressor(true, 15)) {
            at15 = compressor.compress(repetitive);
        }
        assertThat(at15.length).isLessThan(repetitive.length / 4);
        try (WsPerMessageDeflate.Decompressor decompressor = new WsPerMessageDeflate.Decompressor(true)) {
            assertThat(decompressor.decompress(at15, 1_000_000)).isEqualTo(repetitive);
        }

        byte[] at14;
        try (WsPerMessageDeflate.Compressor compressor = new WsPerMessageDeflate.Compressor(true, 14)) {
            at14 = compressor.compress(repetitive);
        }
        assertThat(at14.length).isEqualTo(repetitive.length + 6);
        assertStoredBlocksDecodeTo(at14, repetitive);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> new WsPerMessageDeflate.Compressor(true, 7))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> new WsPerMessageDeflate.Compressor(true, 16))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static byte[] pattern(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 31 + (i >>> 8) * 17 + (i >>> 16) * 7) & 0xFF);
        }
        return data;
    }

    /**
     * 严格解析 RFC 1951 stored-block 流（补回 RFC 7692 的 4 字节尾巴后）：断言每块
     * BFINAL=0、BTYPE=00、填充位为 0、LEN/NLEN 互补、块数据长度 ≤65535，返回拼接后的输出。
     * 由于只允许 stored 块（不含任何 LZ77 回引），解码不需要任何窗口历史 → 任意 ≥8 位窗口可解。
     */
    private static byte[] decodeStoredOnly(byte[] compressed) {
        byte[] in = Arrays.copyOf(compressed, compressed.length + 4);
        in[compressed.length] = 0x00;
        in[compressed.length + 1] = 0x00;
        in[compressed.length + 2] = (byte) 0xFF;
        in[compressed.length + 3] = (byte) 0xFF;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int pos = 0;
        while (pos < in.length) {
            int header = in[pos++] & 0xFF;
            assertThat(header & 0b0000_0111)
                    .as("block header must be BFINAL=0, BTYPE=00 (stored): 0x%02x", header)
                    .isZero();
            assertThat(header & 0b1111_1000)
                    .as("stored block padding bits must be zero: 0x%02x", header)
                    .isZero();
            assertThat(pos + 4).as("truncated stored block LEN/NLEN").isLessThanOrEqualTo(in.length);
            int len = (in[pos] & 0xFF) | ((in[pos + 1] & 0xFF) << 8);
            int nlen = (in[pos + 2] & 0xFF) | ((in[pos + 3] & 0xFF) << 8);
            pos += 4;
            assertThat(len).as("stored block length must be <= 65535").isLessThanOrEqualTo(65535);
            assertThat(nlen).as("NLEN must be one's complement of LEN").isEqualTo((~len) & 0xFFFF);
            assertThat(pos + len).as("truncated stored block data").isLessThanOrEqualTo(in.length);
            out.write(in, pos, len);
            pos += len;
        }
        return out.toByteArray();
    }

    private static void assertStoredBlocksDecodeTo(byte[] compressed, byte[] expected) {
        assertThat(compressed).isNotEmpty();
        // 末尾保留的 0x00 是被剥离 4 字节的空 stored 块头；补回 0x00 0x00 0xFF 0xFF 后是完整流。
        assertThat(compressed[compressed.length - 1]).isZero();
        assertThat(decodeStoredOnly(compressed)).isEqualTo(expected);
    }
}
