package com.openweb.owc.websocket;

import java.io.IOException;
import java.util.List;

import jakarta.websocket.Decoder;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Encoder;
import jakarta.websocket.EndpointConfig;

/**
 * Public bridge exposing the package-private server-side codec registry ({@link WsCodecs}) to the
 * WebSocket client container in {@code com.openweb.owc.websocket.client}.
 *
 * <p>Client Encoder/Decoder semantics (Text / Binary / TextStream / BinaryStream, DecodeException,
 * willDecode=false, EncodeException, init/destroy lifecycle) are identical to the server, so the
 * client reuses the same implementation instead of duplicating it.</p>
 */
public final class WsClientCodecSupport {

    /** Encoded message: {@code isText=true} means {@link #text()} is set, otherwise {@link #binary()} is set. */
    public record Encoded(boolean isText, String text, byte[] binary) {
    }

    private final WsCodecs codecs;

    private WsClientCodecSupport(WsCodecs codecs) {
        this.codecs = codecs;
    }

    public static WsClientCodecSupport create(List<Class<? extends Encoder>> encoders,
                                              List<Class<? extends Decoder>> decoders,
                                              EndpointConfig config) {
        return new WsClientCodecSupport(WsCodecs.create(encoders, decoders, config));
    }

    public static WsClientCodecSupport empty() {
        return new WsClientCodecSupport(WsCodecs.empty());
    }

    /** Wraps an existing package-private {@link WsCodecs} (server Session / WsMessageHandlers). */
    static WsClientCodecSupport of(WsCodecs codecs) {
        return new WsClientCodecSupport(codecs == null ? WsCodecs.empty() : codecs);
    }

    public boolean canEncode(Class<?> type) {
        return type != null && codecs.canEncode(type);
    }

    public boolean canDecodeText(Class<?> type) {
        return type != null && codecs.canDecodeText(type);
    }

    public boolean canDecodeBinary(Class<?> type) {
        return type != null && codecs.canDecodeBinary(type);
    }

    public boolean canDecode(Class<?> type) {
        return type != null && codecs.canDecode(type);
    }

    /**
     * Encodes an object with the matching Encoder. Failures are reported as {@link EncodeException}
     * (no matching Encoder, Encoder returning null, or an Encoder throwing EncodeException); plain
     * IO failures are rethrown as IOException.
     */
    public Encoded encode(Object object) throws IOException, EncodeException {
        try {
            WsCodecs.Encoded encoded = codecs.encode(object);
            return new Encoded(encoded.isText(), encoded.text(), encoded.binary());
        } catch (IOException e) {
            if (e.getCause() instanceof EncodeException encodeException) {
                throw encodeException;
            }
            throw new EncodeException(object, e.getMessage(), e);
        }
    }

    /** Decodes a text message as {@code targetType}; throws {@link WsProtocolException} (1007) on failure. */
    public Object decodeText(Class<?> targetType, String text) throws WsProtocolException {
        return codecs.decodeText(targetType, text);
    }

    /** Decodes a binary message as {@code targetType}; throws {@link WsProtocolException} (1007) on failure. */
    public Object decodeBinary(Class<?> targetType, byte[] data) throws WsProtocolException {
        return codecs.decodeBinary(targetType, data);
    }

    /** Destroys all Encoder/Decoder instances once (called when the session closes). */
    public void destroy() {
        codecs.destroy();
    }
}
