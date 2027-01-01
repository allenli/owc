package com.openweb.owc.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class WsFrameCodecTest {

    private static byte[] masked(int opcode, boolean fin, byte[] payload) {
        return WsFrameEncoder.encodeMasked(fin, opcode, payload, new byte[] {0x12, 0x34, 0x56, 0x78});
    }

    @Test
    void maskedClientFrameRoundTrip() throws Exception {
        byte[] payload = "hello ws".getBytes(StandardCharsets.UTF_8);
        byte[] encoded = masked(WsFrame.OP_TEXT, true, payload);
        assertThat((encoded[1] & 0x80)).isNotZero(); // MASK bit set
        WsFrameDecoder decoder = new WsFrameDecoder();
        decoder.append(encoded);
        WsFrame frame = decoder.next();
        assertThat(frame).isNotNull();
        assertThat(frame.fin()).isTrue();
        assertThat(frame.opcode()).isEqualTo(WsFrame.OP_TEXT);
        assertThat(new String(frame.payload(), StandardCharsets.UTF_8)).isEqualTo("hello ws");
        assertThat(decoder.next()).isNull();
    }

    @Test
    void supports16BitAnd64BitLengthsAndIncrementalFeed() throws Exception {
        byte[] medium = new byte[300];
        java.util.Arrays.fill(medium, (byte) 'm');
        WsFrameDecoder decoder = new WsFrameDecoder();
        byte[] encoded = masked(WsFrame.OP_BINARY, true, medium);
        // 逐字节喂入：只有完整后才解出
        for (int i = 0; i < encoded.length - 1; i++) {
            decoder.append(new byte[] {encoded[i]});
            assertThat(decoder.next()).isNull();
        }
        decoder.append(new byte[] {encoded[encoded.length - 1]});
        WsFrame frame = decoder.next();
        assertThat(frame).isNotNull();
        assertThat(frame.payload()).hasSize(300);
        assertThat(frame.opcode()).isEqualTo(WsFrame.OP_BINARY);

        byte[] large = new byte[70_000];
        java.util.Arrays.fill(large, (byte) 'L');
        byte[] encodedLarge = masked(WsFrame.OP_BINARY, true, large);
        assertThat(encodedLarge.length).isEqualTo(70_000 + 2 + 8 + 4);
        WsFrameDecoder largeDecoder = new WsFrameDecoder();
        largeDecoder.append(encodedLarge);
        WsFrame largeFrame = largeDecoder.next();
        assertThat(largeFrame).isNotNull();
        assertThat(largeFrame.payload()).hasSize(70_000);
    }

    @Test
    void serverFrameIsUnmaskedWithCorrectHeader() throws Exception {
        byte[] encoded = WsFrameEncoder.encode(true, WsFrame.OP_TEXT, "hi".getBytes(StandardCharsets.UTF_8));
        assertThat(encoded[0] & 0xFF).isEqualTo(0x81);
        assertThat(encoded[1] & 0x80).isZero(); // 不掩码
        assertThat(encoded[1] & 0x7F).isEqualTo(2);
        assertThat(encoded[2]).isEqualTo((byte) 'h');

        byte[] close = WsFrameEncoder.close(1000, "bye");
        assertThat(close[0] & 0x0F).isEqualTo(WsFrame.OP_CLOSE);
        assertThat(((close[2] & 0xFF) << 8) | (close[3] & 0xFF)).isEqualTo(1000);
    }

    @Test
    void rejectsRsvBitsSet() {
        byte[] frame = {(byte) 0xC1, (byte) 0x80, 0x12, 0x34, 0x56, 0x78};
        WsFrameDecoder decoder = new WsFrameDecoder();
        decoder.append(frame);
        assertThatThrownBy(decoder::next).isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1002));
    }

    @Test
    void rejectsUnmaskedClientFrame() {
        byte[] frame = {(byte) 0x81, 0x01, 'a'};
        WsFrameDecoder decoder = new WsFrameDecoder();
        decoder.append(frame);
        assertThatThrownBy(decoder::next).isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1002));
    }

    @Test
    void rejectsFragmentedOrOversizedControlFrame() {
        // ping 且 FIN=0
        WsFrameDecoder d1 = new WsFrameDecoder();
        d1.append(new byte[] {0x09, (byte) 0x80, 1, 2, 3, 4});
        assertThatThrownBy(d1::next).isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1002));

        // ping 且载荷 >125（126 扩展长度）
        WsFrameDecoder d2 = new WsFrameDecoder();
        d2.append(new byte[] {(byte) 0x89, (byte) (0x80 | 126), 0x00, (byte) 200, 1, 2, 3, 4});
        assertThatThrownBy(d2::next).isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1002));
    }

    @Test
    void rejectsUnknownOpcodeAndNonMinimalLength() {
        WsFrameDecoder d1 = new WsFrameDecoder();
        d1.append(new byte[] {0x03, (byte) 0x80, 1, 2, 3, 4});
        assertThatThrownBy(d1::next).isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1002));

        // 长度 5 却用 16 位扩展长度编码（非最小编码）
        WsFrameDecoder d2 = new WsFrameDecoder();
        d2.append(new byte[] {(byte) 0x81, (byte) (0x80 | 126), 0x00, 0x05, 1, 2, 3, 4});
        assertThatThrownBy(d2::next).isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1002));
    }

    @Test
    void closeReasonTruncationKeepsValidUtf8() throws Exception {
        // R7 SR-2: 123-byte limit must not split a multi-byte UTF-8 character.
        String reason = "中".repeat(50); // 150 bytes; naive cut at 123 would split char #41
        byte[] frame = WsFrameEncoder.close(1000, reason);
        WsFrameDecoder decoder = new WsFrameDecoder();
        decoder.setExpectMasked(false);
        decoder.append(frame);
        WsFrame decoded = decoder.next();
        assertThat(decoded.opcode()).isEqualTo(WsFrame.OP_CLOSE);
        byte[] payload = decoded.payload();
        assertThat(payload.length).isLessThanOrEqualTo(125);
        String text = new String(payload, 2, payload.length - 2, java.nio.charset.StandardCharsets.UTF_8);
        assertThat(text).isEqualTo("中".repeat((payload.length - 2) / 3));
        // Strict decode must not fail: the truncated bytes are a valid UTF-8 prefix.
        java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(payload, 2, payload.length - 2));
        // A reason that fits within 123 bytes is not truncated.
        byte[] shortPayload = WsFrameEncoder.closePayload(1000, "bye");
        assertThat(shortPayload.length).isEqualTo(5);
        assertThat(new String(shortPayload, 2, 3, java.nio.charset.StandardCharsets.UTF_8))
                .isEqualTo("bye");
    }
}
