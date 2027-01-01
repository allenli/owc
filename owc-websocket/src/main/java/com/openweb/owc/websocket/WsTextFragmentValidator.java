package com.openweb.owc.websocket;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Incremental strict UTF-8 validator for fragmented text messages (server {@link WsConnection} and
 * client {@code WsClientSession} share it).
 *
 * <p>RFC 6455 §8.1 / WSC-4.1: the container must fail the connection (1007) on invalid UTF-8 and
 * must never hand application code a String containing fabricated replacement characters. A UTF-8
 * code point may be split across WebSocket fragments, which is valid on the wire; therefore the
 * bytes of an incomplete trailing character are carried over to the next fragment and only the
 * complete characters are returned for String/partial-handler delivery.</p>
 */
public final class WsTextFragmentValidator {

    /** Incomplete trailing bytes (at most 3) carried to the next fragment. */
    private byte[] pending = new byte[0];

    /**
     * Feeds the next fragment.
     *
     * @param fragment bytes of the frame payload
     * @param last     whether this frame finishes the fragmented text message
     * @return the complete characters completed by this fragment (possibly empty)
     * @throws WsProtocolException 1007 when the accumulated bytes are not valid UTF-8
     */
    public String accept(byte[] fragment, boolean last) throws WsProtocolException {
        byte[] data;
        if (pending.length == 0) {
            data = fragment;
        } else {
            data = Arrays.copyOf(pending, pending.length + fragment.length);
            System.arraycopy(fragment, 0, data, pending.length, fragment.length);
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer in = ByteBuffer.wrap(data);
        CharBuffer out = CharBuffer.allocate(data.length + 2);
        CoderResult result = decoder.decode(in, out, last);
        if (result.isError()) {
            throw invalid();
        }
        if (last) {
            CoderResult flushed = decoder.flush(out);
            if (flushed.isError()) {
                throw invalid();
            }
            if (in.hasRemaining()) {
                // endOfInput=true with an incomplete trailing character is a malformed sequence.
                throw invalid();
            }
            pending = new byte[0];
        } else {
            pending = Arrays.copyOfRange(data, in.position(), data.length);
        }
        out.flip();
        return out.toString();
    }

    private static WsProtocolException invalid() {
        return new WsProtocolException(1007, "invalid UTF-8 in text message");
    }
}
