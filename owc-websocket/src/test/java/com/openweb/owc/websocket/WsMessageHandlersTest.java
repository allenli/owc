package com.openweb.owc.websocket;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.DecodeException;
import jakarta.websocket.Decoder;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;

import org.junit.jupiter.api.Test;

/**
 * Regression tests for the shared {@link WsMessageHandlers} dispatcher: generic
 * {@code MessageHandler.Whole<T>/Partial<T>} type-argument resolution (the shape used by the TCK's
 * {@code ClientEndpoint<T extends Object> implements MessageHandler.Whole<T>} handler) and custom
 * Decoder precedence for {@code Reader}/{@code InputStream} handlers.
 */
class WsMessageHandlersTest {

    private static WsClientCodecSupport codecs(Class<? extends Decoder>... decoders) {
        EndpointConfig config = ClientEndpointConfig.Builder.create().build();
        return WsClientCodecSupport.create(List.of(), List.of(decoders), config);
    }

    // ------------------------------------------------------------------
    // Generic MessageHandler.Whole<T> / Partial<T> inference
    // ------------------------------------------------------------------

    /** Mirrors the TCK common client endpoint: generic base implementing Whole<T>; T erased at runtime. */
    abstract static class GenericWholeEndpoint<T> implements MessageHandler.Whole<T> {
        final List<Object> messages = new ArrayList<>();

        @Override
        public void onMessage(T message) {
            messages.add(message);
        }
    }

    static final class StringGenericEndpoint extends GenericWholeEndpoint<String> {
    }

    static final class ByteBufferGenericEndpoint extends GenericWholeEndpoint<ByteBuffer> {
    }

    static final class Bean {
        final String value;

        Bean(String value) {
            this.value = value;
        }
    }

    static final class BeanGenericEndpoint extends GenericWholeEndpoint<Bean> {
    }

    abstract static class GenericPartialEndpoint<T> implements MessageHandler.Partial<T> {
        final List<Object> messages = new ArrayList<>();
        final List<Boolean> lasts = new ArrayList<>();

        @Override
        public void onMessage(T message, boolean last) {
            messages.add(message);
            lasts.add(last);
        }
    }

    static final class ByteBufferGenericPartialEndpoint extends GenericPartialEndpoint<ByteBuffer> {
    }

    static final class BeanTextDecoder implements Decoder.Text<Bean> {
        @Override
        public Bean decode(String s) throws DecodeException {
            return new Bean("text:" + s);
        }

        @Override
        public boolean willDecode(String s) {
            return true;
        }
    }

    static final class BeanBinaryDecoder implements Decoder.Binary<Bean> {
        @Override
        public Bean decode(ByteBuffer bytes) throws DecodeException {
            byte[] data = new byte[bytes.remaining()];
            bytes.duplicate().get(data);
            return new Bean("binary:" + new String(data, StandardCharsets.UTF_8));
        }

        @Override
        public boolean willDecode(ByteBuffer bytes) {
            return true;
        }
    }

    @Test
    void genericWholeHandlerResolvesTypeArgumentFromSuperclassChain() throws Exception {
        WsMessageHandlers handlers = new WsMessageHandlers(codecs(), t -> { });
        StringGenericEndpoint text = new StringGenericEndpoint();
        ByteBufferGenericEndpoint binary = new ByteBufferGenericEndpoint();
        handlers.add(text);
        handlers.add(binary);

        handlers.dispatchText("hello");
        handlers.dispatchBinary("world".getBytes(StandardCharsets.UTF_8));

        assertThat(text.messages).containsExactly("hello");
        assertThat(binary.messages).hasSize(1);
        ByteBuffer received = (ByteBuffer) binary.messages.get(0);
        byte[] bytes = new byte[received.remaining()];
        received.duplicate().get(bytes);
        assertThat(new String(bytes, StandardCharsets.UTF_8)).isEqualTo("world");
    }

    @Test
    void genericHandlerWithTextDecoderUsesDecoderNotRawString() throws Exception {
        WsMessageHandlers handlers = new WsMessageHandlers(codecs(BeanTextDecoder.class), t -> { });
        BeanGenericEndpoint endpoint = new BeanGenericEndpoint();
        handlers.add(endpoint);

        handlers.dispatchText("payload");

        assertThat(endpoint.messages).hasSize(1);
        assertThat(((Bean) endpoint.messages.get(0)).value).isEqualTo("text:payload");
    }

    @Test
    void genericHandlerWithBinaryDecoderUsesDecoderNotRawBytes() throws Exception {
        WsMessageHandlers handlers = new WsMessageHandlers(codecs(BeanBinaryDecoder.class), t -> { });
        BeanGenericEndpoint endpoint = new BeanGenericEndpoint();
        handlers.add(endpoint);

        handlers.dispatchBinary("payload".getBytes(StandardCharsets.UTF_8));

        assertThat(endpoint.messages).hasSize(1);
        assertThat(((Bean) endpoint.messages.get(0)).value).isEqualTo("binary:payload");
    }

    @Test
    void genericPartialHandlerResolvesTypeArgument() throws Exception {
        WsMessageHandlers handlers = new WsMessageHandlers(codecs(), t -> { });
        ByteBufferGenericPartialEndpoint endpoint = new ByteBufferGenericPartialEndpoint();
        handlers.add(endpoint);

        handlers.dispatchPartialBinary("part1".getBytes(StandardCharsets.UTF_8), false);
        handlers.dispatchPartialBinary("part2".getBytes(StandardCharsets.UTF_8), true);

        assertThat(endpoint.messages).hasSize(2);
        assertThat(endpoint.lasts).containsExactly(false, true);
        assertThat(endpoint.messages.get(0)).isInstanceOf(ByteBuffer.class);
    }

    // ------------------------------------------------------------------
    // Reader / InputStream decoder precedence (session11 annotated*ClientTest)
    // ------------------------------------------------------------------

    static final class ReaderDecoder implements Decoder.Text<Reader> {
        @Override
        public Reader decode(String s) throws DecodeException {
            return new StringReader("Reader decoder" + s);
        }

        @Override
        public boolean willDecode(String s) {
            return true;
        }
    }

    static final class InputStreamDecoder implements Decoder.Binary<InputStream> {
        @Override
        public InputStream decode(ByteBuffer bytes) throws DecodeException {
            byte[] data = new byte[bytes.remaining()];
            bytes.duplicate().get(data);
            return new ByteArrayInputStream(("InputStream decoder" + new String(data, StandardCharsets.UTF_8))
                    .getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public boolean willDecode(ByteBuffer bytes) {
            return true;
        }
    }

    private static String readAll(Reader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = reader.read()) != -1) {
            sb.append((char) c);
        }
        return sb.toString();
    }

    private static String readAll(InputStream in) throws IOException {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }

    @Test
    void registeredReaderDecoderTakesPrecedenceOverBuiltinStringReader() throws Exception {
        WsMessageHandlers handlers = new WsMessageHandlers(codecs(ReaderDecoder.class), t -> { });
        List<String> received = new ArrayList<>();
        handlers.add(Reader.class, (MessageHandler.Whole<Reader>) reader -> {
            try {
                received.add(readAll(reader));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });

        handlers.dispatchText("payload");

        assertThat(received).containsExactly("Reader decoderpayload");
    }

    @Test
    void registeredInputStreamDecoderTakesPrecedenceOverBuiltinByteArrayInputStream() throws Exception {
        WsMessageHandlers handlers = new WsMessageHandlers(codecs(InputStreamDecoder.class), t -> { });
        List<String> received = new ArrayList<>();
        handlers.add(InputStream.class, (MessageHandler.Whole<InputStream>) in -> {
            try {
                received.add(readAll(in));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });

        handlers.dispatchBinary("payload".getBytes(StandardCharsets.UTF_8));

        assertThat(received).containsExactly("InputStream decoderpayload");
    }

    @Test
    void readerAndInputStreamFallBackToBuiltinStreamsWithoutDecoder() throws Exception {
        WsMessageHandlers handlers = new WsMessageHandlers(codecs(), t -> { });
        List<String> texts = new ArrayList<>();
        List<String> binaries = new ArrayList<>();
        handlers.add(Reader.class, (MessageHandler.Whole<Reader>) reader -> {
            try {
                texts.add(readAll(reader));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        handlers.add(InputStream.class, (MessageHandler.Whole<InputStream>) in -> {
            try {
                binaries.add(readAll(in));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });

        handlers.dispatchText("plain-text");
        handlers.dispatchBinary("plain-binary".getBytes(StandardCharsets.UTF_8));

        assertThat(texts).containsExactly("plain-text");
        assertThat(binaries).containsExactly("plain-binary");
    }
}
