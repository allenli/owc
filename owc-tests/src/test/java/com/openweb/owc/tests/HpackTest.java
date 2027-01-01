package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.openweb.owc.connector.http2.Hpack;

/**
 * HPACK（RFC 7541）编解码测试：RFC 附录 C 的官方示例向量 + 编码往返。
 */
class HpackTest {

    private static byte[] hex(String s) {
        return HexFormat.of().parseHex(s.replace(" ", ""));
    }

    private static List<String> flat(List<Hpack.Header> headers) {
        List<String> out = new ArrayList<>();
        for (Hpack.Header h : headers) {
            out.add(h.name() + ": " + h.value());
        }
        return out;
    }

    @Test
    void decodesRfcC3RequestSequenceWithoutHuffman() {
        Hpack.Decoder d = new Hpack.Decoder();
        // C.3.1
        List<Hpack.Header> r1 = d.decode(hex("828684410f7777772e6578616d706c652e636f6d"));
        assertThat(flat(r1)).containsExactly(
                ":method: GET", ":scheme: http", ":path: /", ":authority: www.example.com");
        // C.3.2（引用动态表中的 :authority）
        List<Hpack.Header> r2 = d.decode(hex("828684be58086e6f2d6361636865"));
        assertThat(flat(r2)).containsExactly(
                ":method: GET", ":scheme: http", ":path: /", ":authority: www.example.com",
                "cache-control: no-cache");
        // C.3.3
        List<Hpack.Header> r3 = d.decode(hex("828785bf400a637573746f6d2d6b65790c637573746f6d2d76616c7565"));
        assertThat(flat(r3)).containsExactly(
                ":method: GET", ":scheme: https", ":path: /index.html", ":authority: www.example.com",
                "custom-key: custom-value");
    }

    @Test
    void decodesRfcC6ResponseSequenceWithHuffmanAndDynamicTable() {
        Hpack.Decoder d = new Hpack.Decoder();
        d.setMaxTableSize(256); // RFC C.6：SETTINGS_HEADER_TABLE_SIZE = 256
        // C.6.1
        List<Hpack.Header> r1 = d.decode(hex(
                "488264025885aec3771a4b6196d07abe941054d444a8200595040b8166e082a62d1bff6e919d29ad171863c78f0b97c8e9ae82ae43d3"));
        assertThat(flat(r1)).containsExactly(
                ":status: 302",
                "cache-control: private",
                "date: Mon, 21 Oct 2013 20:13:21 GMT",
                "location: https://www.example.com");
        // C.6.2
        List<Hpack.Header> r2 = d.decode(hex("4883640effc1c0bf"));
        assertThat(flat(r2)).containsExactly(
                ":status: 307",
                "cache-control: private",
                "date: Mon, 21 Oct 2013 20:13:21 GMT",
                "location: https://www.example.com");
        // C.6.3
        List<Hpack.Header> r3 = d.decode(hex(
                "88c16196d07abe941054d444a8200595040b8166e084a62d1bffc05a839bd9ab77ad94e7821dd7f2e6c7b335dfdfcd5b3960d5af27087f3672c1ab270fb5291f9587316065c003ed4ee5b1063d5007"));
        assertThat(flat(r3)).containsExactly(
                ":status: 200",
                "cache-control: private",
                "date: Mon, 21 Oct 2013 20:13:22 GMT",
                "location: https://www.example.com",
                "content-encoding: gzip",
                "set-cookie: foo=ASDJKHQKBZXOQWEOPIUAXQWEOIU; max-age=3600; version=1");
    }

    @Test
    void decodesHuffmanKnownVector() {
        // RFC 7541 C.4.1：www.example.com 的 Huffman 编码
        assertThat(Hpack.huffmanDecode(hex("f1e3c2e5f23a6ba0ab90f4ff"))).isEqualTo("www.example.com");
    }

    @Test
    void encoderUsesStaticTableAndRoundTrips() {
        Hpack.Encoder e = new Hpack.Encoder();
        // 全静态匹配 → 单字节索引（:status 200 → 静态表 8 → 0x88；:method GET → 0x82）
        assertThat(e.encode(List.of(new Hpack.Header(":status", "200")))).containsExactly((byte) 0x88);
        assertThat(e.encode(List.of(new Hpack.Header(":method", "GET")))).containsExactly((byte) 0x82);

        List<Hpack.Header> headers = List.of(
                new Hpack.Header(":status", "200"),
                new Hpack.Header("content-type", "text/plain; charset=utf-8"),
                new Hpack.Header("content-length", "12345"),
                new Hpack.Header("cache-control", "public, max-age=3600"),
                new Hpack.Header("x-custom-header", "hello-world"),
                new Hpack.Header("set-cookie", "a=1; Path=/"),
                new Hpack.Header("set-cookie", "b=2; Path=/"));
        byte[] encoded = e.encode(headers);
        Hpack.Decoder d = new Hpack.Decoder();
        assertThat(d.decode(encoded)).isEqualTo(headers);
    }

    @Test
    void rejectsDynamicTableSizeUpdateAboveDefaultSettingsLimit() {
        // 2026-12-26 R6 H1：size update 4096（合法上限）可接受；4097（超默认 SETTINGS 4096）必须拒绝。
        Hpack.Decoder ok = new Hpack.Decoder();
        ok.decode(new byte[]{0x3f, (byte) 0xe1, 0x1f}); // 31 + 97 + (31 << 7) = 4096
        Hpack.Decoder bad = new Hpack.Decoder();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> bad.decode(new byte[]{0x3f, (byte) 0xe2, 0x1f})) // 4097
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds SETTINGS_HEADER_TABLE_SIZE");
    }

    @Test
    void rejectsDynamicTableSizeUpdateAfterHeaderField() {
        // RFC 7541 §4.2：size update 只能出现在 header block 开头（首个字段表示之前）。
        Hpack.Decoder d = new Hpack.Decoder();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> d.decode(new byte[]{(byte) 0x82, 0x3f, (byte) 0xe1, 0x1f}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("after header field");
    }

}
