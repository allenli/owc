package com.openweb.owc.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/** R7 SR-2: incremental UTF-8 validation for fragmented text messages (RFC 6455 §8.1). */
class WsTextFragmentValidatorTest {

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void multiByteCharacterSplitAcrossFragmentsIsCarriedOverWithoutReplacementChars() throws Exception {
        byte[] zhong = bytes("中"); // E4 B8 AD (3 bytes)
        WsTextFragmentValidator validator = new WsTextFragmentValidator();

        // first fragment: 'a' + first byte of 中; second: last 2 bytes of 中; third: 'b'
        byte[] first = new byte[] {'a', zhong[0]};
        byte[] second = new byte[] {zhong[1], zhong[2]};
        assertThat(validator.accept(first, false)).isEqualTo("a");
        assertThat(validator.accept(second, false)).isEqualTo("中");
        assertThat(validator.accept(new byte[] {'b'}, true)).isEqualTo("b");
    }

    @Test
    void fourByteCodePointCanBeSplitAcrossThreeFragments() throws Exception {
        byte[] emoji = bytes("\uD83D\uDE00"); // F0 9F 98 80
        WsTextFragmentValidator validator = new WsTextFragmentValidator();
        assertThat(validator.accept(new byte[] {emoji[0]}, false)).isEmpty();
        assertThat(validator.accept(new byte[] {emoji[1], emoji[2]}, false)).isEmpty();
        assertThat(validator.accept(new byte[] {emoji[3]}, true)).isEqualTo("\uD83D\uDE00");
    }

    @Test
    void invalidUtf8InAnyFragmentFailsWith1007() {
        WsTextFragmentValidator validator = new WsTextFragmentValidator();
        assertThatThrownBy(() -> validator.accept(new byte[] {'a', (byte) 0xFF}, false))
                .isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1007));

        WsTextFragmentValidator truncatedLead = new WsTextFragmentValidator();
        assertThatCode(() -> truncatedLead.accept(new byte[] {(byte) 0xE4}, false))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> truncatedLead.accept(new byte[] {0x41}, true))
                .isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1007));
    }

    @Test
    void incompleteTrailingSequenceOnLastFragmentFailsWith1007() {
        WsTextFragmentValidator validator = new WsTextFragmentValidator();
        assertThatThrownBy(() -> validator.accept(new byte[] {'a', (byte) 0xE4, (byte) 0xB8}, true))
                .isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1007));
    }

    @Test
    void plainAndEmptyFragmentsStillConcatenate() throws Exception {
        WsTextFragmentValidator validator = new WsTextFragmentValidator();
        assertThat(validator.accept(new byte[0], false)).isEmpty();
        assertThat(validator.accept(bytes("ab"), false)).isEqualTo("ab");
        assertThat(validator.accept(new byte[0], true)).isEmpty();
    }
}
