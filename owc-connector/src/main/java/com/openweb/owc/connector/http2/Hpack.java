package com.openweb.owc.connector.http2;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * HPACK（RFC 7541）头压缩编解码（HTTP/2 用；OWC-DESIGN-013，2026-12-25）。
 *
 * <p>解码器维护动态表（支持 {@code dynamic table size update} 与 Huffman 解码）；
 * 编码器为无状态（仅静态表 + literal without indexing，不做动态表索引），因此可被多个
 * 响应线程并发使用而无需加锁，且对端始终可解。</p>
 */
public final class Hpack {

    private Hpack() {
    }

    /** 一个头字段（name 应为小写；伪头以 ':' 开头）。 */
    public record Header(String name, String value) {
    }

    /** 静态表（索引 1..61；STATIC[0] 为占位）。 */
    private static final String[][] STATIC = {
            {"", ""},
            {":authority", ""},
            {":method", "GET"},
            {":method", "POST"},
            {":path", "/"},
            {":path", "/index.html"},
            {":scheme", "http"},
            {":scheme", "https"},
            {":status", "200"},
            {":status", "204"},
            {":status", "206"},
            {":status", "304"},
            {":status", "400"},
            {":status", "404"},
            {":status", "500"},
            {"accept-charset", ""},
            {"accept-encoding", "gzip, deflate"},
            {"accept-language", ""},
            {"accept-ranges", ""},
            {"accept", ""},
            {"access-control-allow-origin", ""},
            {"age", ""},
            {"allow", ""},
            {"authorization", ""},
            {"cache-control", ""},
            {"content-disposition", ""},
            {"content-encoding", ""},
            {"content-language", ""},
            {"content-length", ""},
            {"content-location", ""},
            {"content-range", ""},
            {"content-type", ""},
            {"cookie", ""},
            {"date", ""},
            {"etag", ""},
            {"expect", ""},
            {"expires", ""},
            {"from", ""},
            {"host", ""},
            {"if-match", ""},
            {"if-modified-since", ""},
            {"if-none-match", ""},
            {"if-range", ""},
            {"if-unmodified-since", ""},
            {"last-modified", ""},
            {"link", ""},
            {"location", ""},
            {"max-forwards", ""},
            {"proxy-authenticate", ""},
            {"proxy-authorization", ""},
            {"range", ""},
            {"referer", ""},
            {"refresh", ""},
            {"retry-after", ""},
            {"server", ""},
            {"set-cookie", ""},
            {"strict-transport-security", ""},
            {"transfer-encoding", ""},
            {"user-agent", ""},
            {"vary", ""},
            {"via", ""},
            {"www-authenticate", ""},
    };

    /** Huffman 码（RFC 7541 附录 B；下标 0..256，256 为 EOS；值按 LSB 对齐）。 */
    private static final int[] HUFFMAN_CODES = {8184, 8388568, 268435426, 268435427, 268435428, 268435429, 268435430, 268435431, 268435432, 16777194, 1073741820, 268435433, 268435434, 1073741821, 268435435, 268435436, 268435437, 268435438, 268435439, 268435440, 268435441, 268435442, 1073741822, 268435443, 268435444, 268435445, 268435446, 268435447, 268435448, 268435449, 268435450, 268435451, 20, 1016, 1017, 4090, 8185, 21, 248, 2042, 1018, 1019, 249, 2043, 250, 22, 23, 24, 0, 1, 2, 25, 26, 27, 28, 29, 30, 31, 92, 251, 32764, 32, 4091, 1020, 8186, 33, 93, 94, 95, 96, 97, 98, 99, 100, 101, 102, 103, 104, 105, 106, 107, 108, 109, 110, 111, 112, 113, 114, 252, 115, 253, 8187, 524272, 8188, 16380, 34, 32765, 3, 35, 4, 36, 5, 37, 38, 39, 6, 116, 117, 40, 41, 42, 7, 43, 118, 44, 8, 9, 45, 119, 120, 121, 122, 123, 32766, 2044, 16381, 8189, 268435452, 1048550, 4194258, 1048551, 1048552, 4194259, 4194260, 4194261, 8388569, 4194262, 8388570, 8388571, 8388572, 8388573, 8388574, 16777195, 8388575, 16777196, 16777197, 4194263, 8388576, 16777198, 8388577, 8388578, 8388579, 8388580, 2097116, 4194264, 8388581, 4194265, 8388582, 8388583, 16777199, 4194266, 2097117, 1048553, 4194267, 4194268, 8388584, 8388585, 2097118, 8388586, 4194269, 4194270, 16777200, 2097119, 4194271, 8388587, 8388588, 2097120, 2097121, 4194272, 2097122, 8388589, 4194273, 8388590, 8388591, 1048554, 4194274, 4194275, 4194276, 8388592, 4194277, 4194278, 8388593, 67108832, 67108833, 1048555, 524273, 4194279, 8388594, 4194280, 33554412, 67108834, 67108835, 67108836, 134217694, 134217695, 67108837, 16777201, 33554413, 524274, 2097123, 67108838, 134217696, 134217697, 67108839, 134217698, 16777202, 2097124, 2097125, 67108840, 67108841, 268435453, 134217699, 134217700, 134217701, 1048556, 16777203, 1048557, 2097126, 4194281, 2097127, 2097128, 8388595, 4194282, 4194283, 33554414, 33554415, 16777204, 16777205, 67108842, 8388596, 67108843, 134217702, 67108844, 67108845, 134217703, 134217704, 134217705, 134217706, 134217707, 268435454, 134217708, 134217709, 134217710, 134217711, 134217712, 67108846, 1073741823};

    /** Huffman 码长（bit）。 */
    private static final int[] HUFFMAN_LENGTHS = {13, 23, 28, 28, 28, 28, 28, 28, 28, 24, 30, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 28, 6, 10, 10, 12, 13, 6, 8, 11, 10, 10, 8, 11, 8, 6, 6, 6, 5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 7, 8, 15, 6, 12, 10, 13, 6, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 8, 7, 8, 13, 19, 13, 14, 6, 15, 5, 6, 5, 6, 5, 6, 6, 6, 5, 7, 7, 6, 6, 6, 5, 6, 7, 6, 5, 5, 6, 7, 7, 7, 7, 7, 15, 11, 14, 13, 28, 20, 22, 20, 20, 22, 22, 22, 23, 22, 23, 23, 23, 23, 23, 24, 23, 24, 24, 22, 23, 24, 23, 23, 23, 23, 21, 22, 23, 22, 23, 23, 24, 22, 21, 20, 22, 22, 23, 23, 21, 23, 22, 22, 24, 21, 22, 23, 23, 21, 21, 22, 21, 23, 22, 23, 23, 20, 22, 22, 22, 23, 22, 22, 23, 26, 26, 20, 19, 22, 23, 22, 25, 26, 26, 26, 27, 27, 26, 24, 25, 19, 21, 26, 27, 27, 26, 27, 24, 21, 21, 26, 26, 28, 27, 27, 27, 20, 24, 20, 21, 22, 21, 21, 23, 22, 22, 25, 25, 24, 24, 26, 23, 26, 27, 26, 26, 27, 27, 27, 27, 27, 28, 27, 27, 27, 27, 27, 26, 30};

    static int staticSize() {
        return STATIC.length - 1;
    }

    static String staticName(int index) {
        return STATIC[index][0];
    }

    static String staticValue(int index) {
        return STATIC[index][1];
    }

    // ==================================================================
    // Huffman 解码（trie）
    // ==================================================================

    private static final class Node {
        final Node[] child = new Node[2];
        int symbol = -1;
    }

    private static final Node HUFFMAN_ROOT = buildHuffmanTrie();

    private static Node buildHuffmanTrie() {
        Node root = new Node();
        for (int sym = 0; sym < HUFFMAN_CODES.length; sym++) {
            int code = HUFFMAN_CODES[sym];
            int len = HUFFMAN_LENGTHS[sym];
            Node node = root;
            for (int i = len - 1; i >= 0; i--) {
                int bit = (code >>> i) & 1;
                if (node.child[bit] == null) {
                    node.child[bit] = new Node();
                }
                node = node.child[bit];
            }
            node.symbol = sym;
        }
        return root;
    }

    /** Huffman 解码；EOS 或非法填充 → IllegalArgumentException。 */
    public static String huffmanDecode(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        Node node = HUFFMAN_ROOT;
        int pendingBits = 0;
        int pendingValue = 0;
        for (byte raw : data) {
            int b = raw & 0xff;
            for (int i = 7; i >= 0; i--) {
                int bit = (b >>> i) & 1;
                node = node.child[bit];
                if (node == null) {
                    throw new IllegalArgumentException("Invalid Huffman code");
                }
                pendingBits++;
                pendingValue = (pendingValue << 1) | bit;
                if (node.symbol >= 0) {
                    if (node.symbol == 256) {
                        throw new IllegalArgumentException("Huffman EOS symbol in string");
                    }
                    sb.append((char) node.symbol);
                    node = HUFFMAN_ROOT;
                    pendingBits = 0;
                    pendingValue = 0;
                }
            }
        }
        if (node != HUFFMAN_ROOT) {
            // 合法填充：<=7 位且全为 1（EOS 前缀）
            if (pendingBits > 7 || (pendingValue != (1 << pendingBits) - 1)) {
                throw new IllegalArgumentException("Invalid Huffman padding");
            }
        }
        return sb.toString();
    }

    // ==================================================================
    // 解码器（有状态：动态表）
    // ==================================================================

    /** HPACK 解码器（每连接一个；仅在读帧线程使用）。 */
    public static final class Decoder {
        private static final int DEFAULT_MAX_TABLE_SIZE = 4096;
        /** 我方宣告的 SETTINGS_HEADER_TABLE_SIZE（默认 4096；对端 size update 不得超过此上限）。 */
        private int settingsMaxTableSize = DEFAULT_MAX_TABLE_SIZE;
        private int maxTableSize = DEFAULT_MAX_TABLE_SIZE;
        private int tableSize;
        private final List<Header> dynamicTable = new ArrayList<>();

        /** 解码一个完整 header block（HEADERS / CONTINUATION 拼好的字节）。 */
        public List<Header> decode(byte[] block) {
            List<Header> out = new ArrayList<>(16);
            int i = 0;
            boolean sawField = false;
            while (i < block.length) {
                int b = block[i] & 0xff;
                if ((b & 0x80) != 0) {
                    sawField = true;
                    int[] pos = {i};
                    int index = readInt(block, pos, 7);
                    out.add(lookup(index));
                    i = pos[0];
                } else if ((b & 0xC0) == 0x40) {
                    sawField = true;
                    int[] pos = {i};
                    int nameIdx = readInt(block, pos, 6);
                    String name = nameIdx == 0 ? readString(block, pos) : lookup(nameIdx).name();
                    String value = readString(block, pos);
                    Header h = new Header(name, value);
                    out.add(h);
                    addDynamic(h);
                    i = pos[0];
                } else if ((b & 0xF0) == 0x00 || (b & 0xF0) == 0x10) {
                    sawField = true;
                    int[] pos = {i};
                    int nameIdx = readInt(block, pos, 4);
                    String name = nameIdx == 0 ? readString(block, pos) : lookup(nameIdx).name();
                    String value = readString(block, pos);
                    out.add(new Header(name, value));
                    i = pos[0];
                } else if ((b & 0xE0) == 0x20) {
                    // 2026-12-26 R6 审查 H1（Blocker）：RFC 7541 §4.2/§6.3 —— size update 仅允许在 header block
                    // 开头（字段表示之前），且不得超过我方 SETTINGS_HEADER_TABLE_SIZE（默认 4096）。旧实现
                    // 接受任意非负值（1,000,000）→ 动态表无界 + ArrayList.add(0) O(n²) 卡死 Poller。
                    if (sawField) {
                        throw new IllegalArgumentException("HPACK dynamic table size update after header field");
                    }
                    int[] pos = {i};
                    int newSize = readInt(block, pos, 5);
                    if (newSize > settingsMaxTableSize) {
                        throw new IllegalArgumentException("HPACK dynamic table size update " + newSize
                                + " exceeds SETTINGS_HEADER_TABLE_SIZE " + settingsMaxTableSize);
                    }
                    applySizeUpdate(newSize);
                    i = pos[0];
                } else {
                    throw new IllegalArgumentException("Invalid HPACK representation: 0x" + Integer.toHexString(b));
                }
            }
            return out;
        }

        private Header lookup(int index) {
            if (index <= 0) {
                throw new IllegalArgumentException("Invalid HPACK index: " + index);
            }
            if (index <= 61) {
                return new Header(STATIC[index][0], STATIC[index][1]);
            }
            int dyn = index - 62;
            if (dyn < 0 || dyn >= dynamicTable.size()) {
                throw new IllegalArgumentException("HPACK index out of range: " + index);
            }
            return dynamicTable.get(dyn);
        }

        private void addDynamic(Header h) {
            int size = h.name().length() + h.value().length() + 32;
            if (size > maxTableSize) {
                dynamicTable.clear();
                tableSize = 0;
                return;
            }
            dynamicTable.add(0, h);
            tableSize += size;
            evict();
        }

        /**
         * 设置解码器允许的动态表上限（对应我方 SETTINGS_HEADER_TABLE_SIZE / 测试用）：既更新允许上限也立即收缩当前表。
         * 解码中的 size update 走 {@link #applySizeUpdate(int)}，只改当前表大小、不改允许上限。
         */
        public void setMaxTableSize(int newSize) {
            if (newSize < 0) {
                throw new IllegalArgumentException("Negative HPACK table size");
            }
            settingsMaxTableSize = newSize;
            maxTableSize = newSize;
            evict();
        }

        private void applySizeUpdate(int newSize) {
            maxTableSize = newSize;
            evict();
        }

        private void evict() {
            while (tableSize > maxTableSize && !dynamicTable.isEmpty()) {
                Header last = dynamicTable.remove(dynamicTable.size() - 1);
                tableSize -= last.name().length() + last.value().length() + 32;
            }
        }

        private static int readInt(byte[] block, int[] pos, int prefixBits) {
            int mask = (1 << prefixBits) - 1;
            int value = block[pos[0]] & mask;
            pos[0]++;
            if (value < mask) {
                return value;
            }
            int shift = 0;
            while (true) {
                if (pos[0] >= block.length) {
                    throw new IllegalArgumentException("Truncated HPACK integer");
                }
                int b = block[pos[0]++] & 0xff;
                value += (b & 0x7f) << shift;
                if ((b & 0x80) == 0) {
                    return value;
                }
                shift += 7;
                if (shift > 28) {
                    throw new IllegalArgumentException("HPACK integer overflow");
                }
            }
        }

        private static String readString(byte[] block, int[] pos) {
            if (pos[0] >= block.length) {
                throw new IllegalArgumentException("Truncated HPACK string");
            }
            int b = block[pos[0]] & 0xff;
            boolean huffman = (b & 0x80) != 0;
            int len = readInt(block, pos, 7);
            if (len < 0 || pos[0] + len > block.length) {
                throw new IllegalArgumentException("Truncated HPACK string data");
            }
            byte[] bytes = new byte[len];
            System.arraycopy(block, pos[0], bytes, 0, len);
            pos[0] += len;
            return huffman ? huffmanDecode(bytes) : new String(bytes, StandardCharsets.ISO_8859_1);
        }
    }

    // ==================================================================
    // 编码器（无状态：静态表 + literal without indexing，不做动态表）
    // ==================================================================

    /** HPACK 编码器（无状态、线程安全；不写动态表、不用 Huffman）。 */
    public static final class Encoder {

        /** 编码一组头字段（调用方保证 name 小写；:status 等伪头在首位）。 */
        public byte[] encode(List<Header> headers) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(128);
            for (Header h : headers) {
                String name = h.name();
                String value = h.value() == null ? "" : h.value();
                int full = -1;
                int nameOnly = -1;
                for (int i = 1; i < STATIC.length; i++) {
                    if (STATIC[i][0].equals(name)) {
                        if (STATIC[i][1].equals(value)) {
                            full = i;
                            break;
                        }
                        if (nameOnly < 0) {
                            nameOnly = i;
                        }
                    }
                }
                if (full > 0) {
                    writeInt(out, 0x80, 7, full);
                } else if (nameOnly > 0) {
                    writeInt(out, 0x00, 4, nameOnly);
                    writeString(out, value);
                } else {
                    writeInt(out, 0x00, 4, 0);
                    writeString(out, name);
                    writeString(out, value);
                }
            }
            return out.toByteArray();
        }

        private static void writeInt(ByteArrayOutputStream out, int firstMask, int prefixBits, int value) {
            int mask = (1 << prefixBits) - 1;
            if (value < mask) {
                out.write(firstMask | value);
                return;
            }
            out.write(firstMask | mask);
            int v = value - mask;
            while (v >= 0x80) {
                out.write((v & 0x7f) | 0x80);
                v >>>= 7;
            }
            out.write(v);
        }

        private static void writeString(ByteArrayOutputStream out, String value) {
            byte[] bytes = value.getBytes(StandardCharsets.ISO_8859_1);
            writeInt(out, 0x00, 7, bytes.length);
            out.writeBytes(bytes);
        }
    }
}
