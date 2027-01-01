package com.openweb.owc.websocket;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import jakarta.websocket.MessageHandler;
import jakarta.websocket.PongMessage;

/**
 * Shared {@link MessageHandler} registry + dispatcher used by the server {@link WsSession} and the
 * client {@code WsClientSession}. Single source for: typed/legacy handler inference, duplicate-type
 * detection ({@code IllegalStateException}), whole/partial dispatch, Decoder/primitive conversion and
 * PongMessage delivery.
 *
 * <p>Handlers that throw are reported through the supplied error sink (the owning connection's
 * {@code @OnError} path) and do not break delivery to other handlers. Decoder failures surface as
 * {@link WsProtocolException} (1007) so the connection can close with the correct code.</p>
 */
public final class WsMessageHandlers {

    private static final class HandlerSpec {
        final MessageHandler handler;
        final Class<?> targetType; // null = legacy reflection fallback
        final boolean partial;

        HandlerSpec(MessageHandler handler, Class<?> targetType, boolean partial) {
            this.handler = handler;
            this.targetType = targetType;
            this.partial = partial;
        }
    }

    private final WsClientCodecSupport codecs;
    private final Consumer<Throwable> errorSink;
    private final Set<MessageHandler> handlers = ConcurrentHashMap.newKeySet();
    private final Map<MessageHandler, HandlerSpec> specs = new ConcurrentHashMap<>();
    private final Set<String> keys = ConcurrentHashMap.newKeySet();

    public WsMessageHandlers(WsClientCodecSupport codecs, Consumer<Throwable> errorSink) {
        this.codecs = codecs == null ? WsClientCodecSupport.empty() : codecs;
        this.errorSink = errorSink == null ? t -> { } : errorSink;
    }

    // ------------------------------------------------------------------
    // Registration (Session.addMessageHandler / removeMessageHandler)
    // ------------------------------------------------------------------

    public void add(MessageHandler handler) throws IllegalStateException {
        if (handler == null) {
            throw new IllegalArgumentException("handler must not be null");
        }
        boolean partial = handler instanceof MessageHandler.Partial;
        Class<?> target = inferHandlerType(handler, partial);
        register(handler, target, partial);
    }

    public <T> void add(Class<T> clazz, MessageHandler.Whole<T> handler) {
        if (handler == null) {
            throw new IllegalArgumentException("handler must not be null");
        }
        if (clazz == null) {
            throw new IllegalArgumentException("message type must not be null");
        }
        register(handler, clazz, false);
    }

    public <T> void add(Class<T> clazz, MessageHandler.Partial<T> handler) {
        if (handler == null) {
            throw new IllegalArgumentException("handler must not be null");
        }
        if (clazz == null) {
            throw new IllegalArgumentException("message type must not be null");
        }
        register(handler, clazz, true);
    }

    private void register(MessageHandler handler, Class<?> targetType, boolean partial) {
        Class<?> target = targetType == Object.class ? null : targetType;
        boolean basic = target == null || target == String.class || target == byte[].class
                || target == ByteBuffer.class || target == PongMessage.class
                || target == Reader.class || target == InputStream.class
                || WsPrimitiveCodecs.isSupported(target);
        if (!basic) {
            if (!codecs.canDecode(target)) {
                throw new IllegalArgumentException("No Decoder registered for message type " + target.getName());
            }
        } else if (partial && (target == PongMessage.class || target == Reader.class
                || target == InputStream.class)) {
            throw new IllegalArgumentException("MessageHandler.Partial does not support " + target.getName());
        }
        String key = (target == null ? "?" : target.getName()) + ":" + partial;
        if (!keys.add(key)) {
            throw new IllegalStateException("A message handler for " + (target == null ? "?" : target.getName())
                    + (partial ? " (partial)" : "") + " is already registered");
        }
        handlers.add(handler);
        specs.put(handler, new HandlerSpec(handler, target, partial));
    }

    public void remove(MessageHandler handler) {
        if (handler == null) {
            return;
        }
        HandlerSpec spec = specs.remove(handler);
        if (spec != null) {
            Class<?> target = spec.targetType;
            keys.remove((target == null ? "?" : target.getName()) + ":" + spec.partial);
        }
        handlers.remove(handler);
    }

    public Set<MessageHandler> handlers() {
        return Collections.unmodifiableSet(handlers);
    }

    private static Class<?> inferHandlerType(MessageHandler handler, boolean partial) {
        // A handler such as the TCK's generic `ClientEndpoint<T> implements MessageHandler.Whole<T>`
        // exposes only the erased `onMessage(Object)` method; resolve the actual type argument from
        // the MessageHandler.Whole<T>/Partial<T> generic interface chain before falling back to
        // reflective method scanning (WSC-2.1.1 / Session.addMessageHandler(MessageHandler)).
        Class<?> resolved = WsCodecs.findTypeArgument(handler.getClass(),
                partial ? MessageHandler.Partial.class : MessageHandler.Whole.class);
        if (resolved != null && resolved != Object.class) {
            return resolved;
        }
        Class<?> fallback = null;
        for (Method method : handler.getClass().getMethods()) {
            if (!method.getName().equals("onMessage")) {
                continue;
            }
            Class<?>[] types = method.getParameterTypes();
            Class<?> candidate = null;
            if (partial && types.length == 2 && (types[1] == boolean.class || types[1] == Boolean.class)) {
                candidate = types[0];
            } else if (!partial && types.length == 1) {
                candidate = types[0];
            }
            if (candidate == null) {
                continue;
            }
            if (!method.isBridge() && !method.isSynthetic()) {
                return candidate;
            }
            if (fallback == null) {
                fallback = candidate;
            }
        }
        return fallback;
    }

    // ------------------------------------------------------------------
    // Dispatch
    // ------------------------------------------------------------------

    /** Whole text message (already decompressed / UTF-8 validated). */
    public void dispatchText(String text) throws WsProtocolException {
        for (HandlerSpec spec : specs.values()) {
            if (spec.partial) {
                continue;
            }
            try {
                if (spec.targetType == null) {
                    invokeLegacyWhole(spec.handler, text);
                } else if (spec.targetType == String.class) {
                    invokeWhole(spec.handler, text);
                } else if (spec.targetType == Reader.class) {
                    // A user Decoder registered for Reader takes precedence over the built-in
                    // StringReader delivery (session11 annotated*ReaderClientTest).
                    if (codecs.canDecodeText(Reader.class)) {
                        invokeWhole(spec.handler, codecs.decodeText(Reader.class, text));
                    } else {
                        invokeWhole(spec.handler, new StringReader(text));
                    }
                } else if (spec.targetType == byte[].class || spec.targetType == ByteBuffer.class
                        || spec.targetType == InputStream.class) {
                    // binary handler does not receive text
                } else if (codecs.canDecodeText(spec.targetType)) {
                    invokeWhole(spec.handler, codecs.decodeText(spec.targetType, text));
                } else if (WsPrimitiveCodecs.isSupported(spec.targetType)) {
                    invokeWhole(spec.handler, WsPrimitiveCodecs.decode(spec.targetType, text));
                }
            } catch (WsProtocolException e) {
                throw e;
            } catch (RuntimeException e) {
                errorSink.accept(e);
            }
        }
    }

    /** Whole binary message (already decompressed). */
    public void dispatchBinary(byte[] data) throws WsProtocolException {
        for (HandlerSpec spec : specs.values()) {
            if (spec.partial) {
                continue;
            }
            try {
                if (spec.targetType == null) {
                    invokeLegacyWhole(spec.handler, data);
                } else if (spec.targetType == byte[].class) {
                    invokeWhole(spec.handler, data);
                } else if (spec.targetType == ByteBuffer.class) {
                    invokeWhole(spec.handler, ByteBuffer.wrap(data));
                } else if (spec.targetType == InputStream.class) {
                    // A user Decoder registered for InputStream takes precedence over the built-in
                    // ByteArrayInputStream delivery (session11 annotated*InputStreamClientTest).
                    if (codecs.canDecodeBinary(InputStream.class)) {
                        invokeWhole(spec.handler, codecs.decodeBinary(InputStream.class, data));
                    } else {
                        invokeWhole(spec.handler, new ByteArrayInputStream(data));
                    }
                } else if (spec.targetType == String.class || spec.targetType == Reader.class) {
                    // text handler does not receive binary
                } else if (codecs.canDecodeBinary(spec.targetType)) {
                    invokeWhole(spec.handler, codecs.decodeBinary(spec.targetType, data));
                }
            } catch (WsProtocolException e) {
                throw e;
            } catch (RuntimeException e) {
                errorSink.accept(e);
            }
        }
    }

    /** Partial text frame; {@code last} = this frame finishes the message. */
    public void dispatchPartialText(String text, boolean last) throws WsProtocolException {
        for (HandlerSpec spec : specs.values()) {
            if (!spec.partial) {
                continue;
            }
            try {
                if (spec.targetType == null) {
                    invokeLegacyPartial(spec.handler, text, last);
                } else if (spec.targetType == String.class) {
                    invokePartial(spec.handler, text, last);
                } else if (spec.targetType != Reader.class && spec.targetType != InputStream.class
                        && spec.targetType != PongMessage.class
                        && codecs.canDecodeText(spec.targetType)) {
                    invokePartial(spec.handler, codecs.decodeText(spec.targetType, text), last);
                } else if (spec.targetType != Reader.class && spec.targetType != InputStream.class
                        && spec.targetType != PongMessage.class
                        && WsPrimitiveCodecs.isSupported(spec.targetType)) {
                    invokePartial(spec.handler, WsPrimitiveCodecs.decode(spec.targetType, text), last);
                }
            } catch (WsProtocolException e) {
                throw e;
            } catch (RuntimeException e) {
                errorSink.accept(e);
            }
        }
    }

    /** Partial binary frame; {@code last} = this frame finishes the message. */
    public void dispatchPartialBinary(byte[] data, boolean last) throws WsProtocolException {
        for (HandlerSpec spec : specs.values()) {
            if (!spec.partial) {
                continue;
            }
            try {
                if (spec.targetType == null) {
                    invokeLegacyPartial(spec.handler, data, last);
                } else if (spec.targetType == byte[].class) {
                    invokePartial(spec.handler, data, last);
                } else if (spec.targetType == ByteBuffer.class) {
                    invokePartial(spec.handler, ByteBuffer.wrap(data), last);
                } else if (spec.targetType != String.class && spec.targetType != Reader.class
                        && spec.targetType != InputStream.class
                        && spec.targetType != PongMessage.class
                        && codecs.canDecodeBinary(spec.targetType)) {
                    invokePartial(spec.handler, codecs.decodeBinary(spec.targetType, data), last);
                }
            } catch (WsProtocolException e) {
                throw e;
            } catch (RuntimeException e) {
                errorSink.accept(e);
            }
        }
    }

    /** PONG frame: typed/legacy {@code Whole<PongMessage>} handlers. */
    public void dispatchPong(byte[] payload) {
        PongMessage pong = new PongMessage() {
            @Override
            public ByteBuffer getApplicationData() {
                return ByteBuffer.wrap(payload == null ? new byte[0] : payload);
            }
        };
        for (HandlerSpec spec : specs.values()) {
            if (spec.partial) {
                continue;
            }
            try {
                if (spec.targetType == null) {
                    invokeLegacyPong(spec.handler, pong);
                } else if (spec.targetType == PongMessage.class) {
                    invokeWhole(spec.handler, pong);
                }
            } catch (RuntimeException e) {
                errorSink.accept(e);
            }
        }
    }

    // ------------------------------------------------------------------
    // Invocation
    // ------------------------------------------------------------------

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void invokeWhole(MessageHandler handler, Object value) {
        try {
            ((MessageHandler.Whole) handler).onMessage(value);
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void invokePartial(MessageHandler handler, Object value, boolean last) {
        try {
            ((MessageHandler.Partial) handler).onMessage(value, last);
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private void invokeLegacyPong(MessageHandler handler, PongMessage pong) {
        for (Method method : handler.getClass().getMethods()) {
            if (!method.getName().equals("onMessage")) {
                continue;
            }
            Class<?>[] parameterTypes = method.getParameterTypes();
            if (parameterTypes.length != 1) {
                continue;
            }
            Class<?> type = parameterTypes[0];
            if (type != PongMessage.class && (type == Object.class || !type.isAssignableFrom(PongMessage.class))) {
                continue;
            }
            invokeReflectively(method, handler, pong);
            return;
        }
    }

    private void invokeLegacyWhole(MessageHandler handler, Object payload) {
        Method fallback = null;
        for (Method method : handler.getClass().getMethods()) {
            if (!method.getName().equals("onMessage")) {
                continue;
            }
            Class<?>[] parameterTypes = method.getParameterTypes();
            if (parameterTypes.length == 1 && parameterTypes[0].isInstance(payload)) {
                if (parameterTypes[0] != Object.class) {
                    invokeReflectively(method, handler, payload);
                    return;
                }
                if (fallback == null) {
                    fallback = method;
                }
            }
        }
        if (fallback != null) {
            invokeReflectively(fallback, handler, payload);
        }
    }

    private void invokeLegacyPartial(MessageHandler handler, Object payload, boolean last) {
        Method fallback = null;
        for (Method method : handler.getClass().getMethods()) {
            if (!method.getName().equals("onMessage")) {
                continue;
            }
            Class<?>[] parameterTypes = method.getParameterTypes();
            if (parameterTypes.length == 2
                    && (parameterTypes[1] == boolean.class || parameterTypes[1] == Boolean.class)
                    && parameterTypes[0].isInstance(payload)) {
                if (parameterTypes[0] != Object.class) {
                    invokeReflectively(method, handler, payload, last);
                    return;
                }
                if (fallback == null) {
                    fallback = method;
                }
            }
        }
        if (fallback != null) {
            invokeReflectively(fallback, handler, payload, last);
        }
    }

    private void invokeReflectively(Method method, Object handler, Object... args) {
        try {
            method.setAccessible(true);
            method.invoke(handler, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getTargetException();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new RuntimeException(cause);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }
}
