package com.openweb.owc.websocket.client;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.websocket.CloseReason;
import jakarta.websocket.ClientEndpoint;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.PongMessage;
import jakarta.websocket.Session;

import com.openweb.owc.websocket.WsClientCodecSupport;
import com.openweb.owc.websocket.WsPrimitiveCodecs;

/**
 * Client-side endpoint dispatcher: validates {@code @ClientEndpoint} annotations at
 * {@code connectToServer} time (throwing {@link DeploymentException} for invalid method
 * combinations, as required by WSC-4.7/WSC-5.2.1) and dispatches runtime events to
 * either the annotated methods or the programmatic {@link Endpoint} callbacks.
 */
final class WsClientEndpointDispatcher {

    /** Thrown by {@link #onText}/{@link #onBinary} when a Decoder rejects/fails (1007). */
    static final class DecodeFailure extends RuntimeException {
        DecodeFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class Target {
        final Method method;
        final Class<?> dataType;
        final boolean custom;
        final boolean builtin;

        Target(Method method, Class<?> dataType, boolean custom, boolean builtin) {
            this.method = method;
            this.dataType = dataType;
            this.custom = custom;
            this.builtin = builtin;
        }
    }

    private record MsgMethod(Method method, Class<?> dataType, boolean partial, boolean custom,
                             boolean pong, boolean text, boolean builtin, long maxMessageSize) {
    }

    /** Validated method model produced by {@link #analyze} before the handshake. */
    static final class Model {
        Method onOpen;
        Method onClose;
        Method onError;
        Method onPong;
        Target wholeText;
        Target wholeBinary;
        Target partialText;
        Target partialBinary;
        long textMaxMessageSize = -1;
        long binaryMaxMessageSize = -1;

        long maxMessageSize(boolean text) {
            return text ? textMaxMessageSize : binaryMaxMessageSize;
        }
    }

    private final Model model;
    private final Object instance;
    private final Endpoint programmatic;
    private final Session session;
    private final EndpointConfig config;
    private final WsClientCodecSupport codecs;

    WsClientEndpointDispatcher(Model model, Object instance, Session session, EndpointConfig config,
                               WsClientCodecSupport codecs) {
        this.model = model;
        this.instance = instance;
        this.programmatic = instance instanceof Endpoint endpoint ? endpoint : null;
        this.session = session;
        this.config = config;
        this.codecs = codecs;
    }

    // ------------------------------------------------------------------
    // Deployment-time annotation validation (WSC-4.7 / WSC-5.2.1)
    // ------------------------------------------------------------------

    static Model analyze(Class<?> endpointClass, WsClientCodecSupport codecs) throws DeploymentException {
        Model model = new Model();
        List<Method> methods = collectMethods(endpointClass);
        int openCount = 0;
        int closeCount = 0;
        int errorCount = 0;
        List<MsgMethod> messages = new ArrayList<>();
        for (Method method : methods) {
            if (method.isAnnotationPresent(OnOpen.class)) {
                openCount++;
                validateLifecycle(method, "@OnOpen", Session.class, EndpointConfig.class);
                model.onOpen = method;
            }
            if (method.isAnnotationPresent(OnClose.class)) {
                closeCount++;
                validateLifecycle(method, "@OnClose", Session.class, CloseReason.class);
                model.onClose = method;
            }
            if (method.isAnnotationPresent(OnError.class)) {
                errorCount++;
                validateLifecycle(method, "@OnError", Session.class, Throwable.class);
                model.onError = method;
            }
            if (method.isAnnotationPresent(OnMessage.class)) {
                messages.add(analyzeMessage(method, codecs));
            }
        }
        if (openCount > 1) {
            throw new DeploymentException("Multiple @OnOpen methods on client endpoint " + endpointClass.getName());
        }
        if (closeCount > 1) {
            throw new DeploymentException("Multiple @OnClose methods on client endpoint " + endpointClass.getName());
        }
        if (errorCount > 1) {
            throw new DeploymentException("Multiple @OnError methods on client endpoint " + endpointClass.getName());
        }
        boolean text = false;
        boolean binary = false;
        boolean pong = false;
        for (MsgMethod message : messages) {
            if (message.pong) {
                if (pong) {
                    throw new DeploymentException("Multiple @OnMessage pong handlers on " + endpointClass.getName());
                }
                pong = true;
                model.onPong = message.method;
            } else if (message.text) {
                if (text) {
                    throw new DeploymentException("Multiple @OnMessage text handlers on " + endpointClass.getName());
                }
                text = true;
                Target target = new Target(message.method, message.dataType, message.custom, message.builtin);
                if (message.partial) {
                    model.partialText = target;
                } else {
                    model.wholeText = target;
                }
                model.textMaxMessageSize = mergeMax(model.textMaxMessageSize, message.maxMessageSize);
            } else {
                if (binary) {
                    throw new DeploymentException("Multiple @OnMessage binary handlers on " + endpointClass.getName());
                }
                binary = true;
                Target target = new Target(message.method, message.dataType, message.custom, message.builtin);
                if (message.partial) {
                    model.partialBinary = target;
                } else {
                    model.wholeBinary = target;
                }
                model.binaryMaxMessageSize = mergeMax(model.binaryMaxMessageSize, message.maxMessageSize);
            }
        }
        return model;
    }

    private static long mergeMax(long current, long declared) {
        if (declared <= 0) {
            return current;
        }
        return current <= 0 ? declared : Math.min(current, declared);
    }

    /** Collects annotated methods, ignoring superclass methods overridden by a subclass. */
    private static List<Method> collectMethods(Class<?> endpointClass) {
        List<Method> methods = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Class<?> current = endpointClass; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                if (current != endpointClass && Modifier.isPrivate(method.getModifiers())) {
                    continue;
                }
                String key = method.getName() + "(" + signature(method) + ")";
                if (!seen.add(key)) {
                    continue; // overridden by a subclass method
                }
                methods.add(method);
            }
        }
        return methods;
    }

    private static String signature(Method method) {
        StringBuilder sb = new StringBuilder();
        for (Class<?> type : method.getParameterTypes()) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(type.getName());
        }
        return sb.toString();
    }

    private static void validateLifecycle(Method method, String annotation, Class<?> first,
                                          Class<?> second) throws DeploymentException {
        Class<?>[] types = method.getParameterTypes();
        if (types.length > 2) {
            throw new DeploymentException(annotation + " method has too many parameters: " + method);
        }
        boolean usedFirst = false;
        boolean usedSecond = false;
        for (Class<?> type : types) {
            if (type == first) {
                if (usedFirst) {
                    throw new DeploymentException("Duplicate " + first.getSimpleName() + " parameter on " + method);
                }
                usedFirst = true;
            } else if (type == second) {
                if (usedSecond) {
                    throw new DeploymentException("Duplicate " + second.getSimpleName() + " parameter on " + method);
                }
                usedSecond = true;
            } else {
                throw new DeploymentException("Invalid parameter type " + type.getName() + " on " + method);
            }
        }
    }

    private static MsgMethod analyzeMessage(Method method, WsClientCodecSupport codecs)
            throws DeploymentException {
        Class<?>[] types = method.getParameterTypes();
        Annotation[][] annotations = method.getParameterAnnotations();
        long maxMessageSize = -1;
        OnMessage onMessage = method.getAnnotation(OnMessage.class);
        if (onMessage != null) {
            maxMessageSize = onMessage.maxMessageSize();
        }
        // Candidate message parameters = everything except Session / EndpointConfig / @PathParam.
        List<Class<?>> candidates = new ArrayList<>();
        for (int i = 0; i < types.length; i++) {
            Class<?> type = types[i];
            boolean pathParam = false;
            for (Annotation annotation : annotations[i]) {
                if (annotation.annotationType().getSimpleName().equals("PathParam")) {
                    pathParam = true;
                }
            }
            if (pathParam) {
                continue;
            }
            if (type == Session.class || type == EndpointConfig.class) {
                continue;
            }
            candidates.add(type);
        }
        Class<?> payload;
        boolean partial;
        if (candidates.size() == 1) {
            payload = candidates.get(0);
            partial = false;
        } else if (candidates.size() == 2) {
            Class<?> last = candidates.get(1);
            Class<?> first = candidates.get(0);
            if (last != boolean.class && last != Boolean.class) {
                throw new DeploymentException("@OnMessage has more than one message payload parameter: " + method);
            }
            if (first == boolean.class || first == Boolean.class) {
                throw new DeploymentException("@OnMessage has more than one boolean parameter: " + method);
            }
            payload = first;
            partial = true;
        } else if (candidates.isEmpty()) {
            throw new DeploymentException("@OnMessage has no message payload parameter: " + method);
        } else {
            throw new DeploymentException("@OnMessage has an invalid parameter list: " + method);
        }
        if (payload == PongMessage.class) {
            if (partial) {
                throw new DeploymentException("@OnMessage partial methods cannot use PongMessage: " + method);
            }
            return new MsgMethod(method, payload, false, false, true, false, false, maxMessageSize);
        }
        boolean text;
        boolean custom = false;
        boolean builtin = false;
        if (payload == String.class) {
            text = true;
        } else if (payload == Reader.class) {
            if (partial) {
                throw new DeploymentException("@OnMessage partial methods cannot use Reader: " + method);
            }
            text = true;
        } else if (payload == byte[].class || payload == ByteBuffer.class) {
            text = false;
        } else if (payload == InputStream.class) {
            if (partial) {
                throw new DeploymentException("@OnMessage partial methods cannot use InputStream: " + method);
            }
            text = false;
        } else if (codecs.canDecodeText(payload)) {
            text = true;
            custom = true;
        } else if (codecs.canDecodeBinary(payload)) {
            text = false;
            custom = true;
        } else if (WsPrimitiveCodecs.isSupported(payload)) {
            // Built-in default decoder for primitive types and their wrappers (WSC-4.7-3).
            text = true;
            builtin = true;
        } else {
            throw new DeploymentException("No Decoder for @OnMessage message type "
                    + payload.getName() + " on " + method);
        }
        return new MsgMethod(method, payload, partial, custom, false, text, builtin, maxMessageSize);
    }

    /** Per-endpoint @OnMessage(maxMessageSize) limit for text/binary messages; -1 = not declared. */
    long maxMessageSize(boolean text) {
        return model == null ? -1 : model.maxMessageSize(text);
    }

    // ------------------------------------------------------------------
    // Runtime callbacks
    // ------------------------------------------------------------------

    void open() {
        if (programmatic != null) {
            programmatic.onOpen(session, config);
            return;
        }
        if (model != null && model.onOpen != null) {
            invoke(model.onOpen, new Delivery(null, null, null, null, null, true, null));
        }
    }

    void onText(String text) {
        if (model == null) {
            return;
        }
        Target target = model.wholeText;
        if (target == null) {
            return;
        }
        Object decoded = null;
        if (target.custom) {
            decoded = decodeText(target.dataType, text);
        } else if (target.builtin) {
            decoded = decodeBuiltin(target.dataType, text);
        }
        sendResult(invoke(target.method, new Delivery(null, null, text, null, decoded, true, null)));
    }

    void onBinary(byte[] data) {
        if (model == null) {
            return;
        }
        Target target = model.wholeBinary;
        if (target == null) {
            return;
        }
        Object decoded = null;
        if (target.custom) {
            decoded = decodeBinary(target.dataType, data);
        }
        sendResult(invoke(target.method, new Delivery(null, null, null, data, decoded, true, null)));
    }

    void onPartialText(String text, boolean last) {
        if (model == null || model.partialText == null) {
            return;
        }
        Target target = model.partialText;
        Object decoded = null;
        if (target.custom) {
            decoded = decodeText(target.dataType, text);
        } else if (target.builtin) {
            decoded = decodeBuiltin(target.dataType, text);
        }
        sendResult(invoke(target.method, new Delivery(null, null, text, null, decoded, last, null)));
    }

    void onPartialBinary(byte[] data, boolean last) {
        if (model == null || model.partialBinary == null) {
            return;
        }
        Target target = model.partialBinary;
        Object decoded = null;
        if (target.custom) {
            decoded = decodeBinary(target.dataType, data);
        }
        sendResult(invoke(target.method, new Delivery(null, null, null, data, decoded, last, null)));
    }

    void onPong(byte[] payload) {
        if (model == null || model.onPong == null) {
            return;
        }
        PongMessage pong = new PongMessage() {
            @Override
            public ByteBuffer getApplicationData() {
                return ByteBuffer.wrap(payload == null ? new byte[0] : payload);
            }
        };
        sendResult(invoke(model.onPong, new Delivery(null, null, null, null, null, true, pong)));
    }

    void onClose(CloseReason reason) {
        if (programmatic != null) {
            programmatic.onClose(session, reason);
            return;
        }
        if (model != null && model.onClose != null) {
            invoke(model.onClose, new Delivery(reason, null, null, null, null, true, null));
        }
    }

    void onError(Throwable error) {
        if (programmatic != null) {
            programmatic.onError(session, error);
            return;
        }
        if (model != null && model.onError != null) {
            try {
                invoke(model.onError, new Delivery(null, error, null, null, null, true, null));
            } catch (Throwable ignored) {
                // @OnError must not throw back into the container
            }
        }
    }

    private Object decodeText(Class<?> type, String text) {
        try {
            return codecs.decodeText(type, text);
        } catch (com.openweb.owc.websocket.WsProtocolException e) {
            throw new DecodeFailure(e.getMessage(), e);
        }
    }

    private Object decodeBuiltin(Class<?> type, String text) {
        try {
            return WsPrimitiveCodecs.decode(type, text);
        } catch (RuntimeException e) {
            throw new DecodeFailure("Cannot decode text as " + type.getName() + ": " + e.getMessage(), e);
        }
    }

    private Object decodeBinary(Class<?> type, byte[] data) {
        try {
            return codecs.decodeBinary(type, data);
        } catch (com.openweb.owc.websocket.WsProtocolException e) {
            throw new DecodeFailure(e.getMessage(), e);
        }
    }

    private void sendResult(Object result) {
        if (result == null) {
            return;
        }
        try {
            if (result instanceof String text) {
                session.getBasicRemote().sendText(text);
            } else if (result instanceof byte[] data) {
                session.getBasicRemote().sendBinary(ByteBuffer.wrap(data));
            } else if (result instanceof ByteBuffer buffer) {
                ByteBuffer dup = buffer.duplicate();
                byte[] bytes = new byte[dup.remaining()];
                dup.get(bytes);
                session.getBasicRemote().sendBinary(ByteBuffer.wrap(bytes));
            } else {
                session.getBasicRemote().sendObject(result);
            }
        } catch (IOException | EncodeException e) {
            throw new RuntimeException("Sending @OnMessage return value failed: " + e.getMessage(), e);
        }
    }

    private record Delivery(CloseReason reason, Throwable error, String text, byte[] data,
                            Object decoded, boolean last, PongMessage pong) {
    }

    private Object invoke(Method method, Delivery delivery) {
        Object[] args = resolveArgs(method, delivery);
        try {
            method.setAccessible(true);
            return method.invoke(instance, args);
        } catch (InvocationTargetException e) {
            Throwable target = e.getTargetException();
            if (target instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (target instanceof Error err) {
                throw err;
            }
            throw new RuntimeException("WebSocket client endpoint method threw: " + method, target);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot invoke WebSocket client endpoint method: " + method, e);
        }
    }

    private Object[] resolveArgs(Method method, Delivery delivery) {
        Parameter[] parameters = method.getParameters();
        Object[] args = new Object[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            Parameter parameter = parameters[i];
            Class<?> type = parameter.getType();
            if (Session.class.isAssignableFrom(type)) {
                args[i] = session;
            } else if (EndpointConfig.class.isAssignableFrom(type)) {
                args[i] = config;
            } else if (CloseReason.class.isAssignableFrom(type)) {
                args[i] = delivery.reason;
            } else if (Throwable.class.isAssignableFrom(type)) {
                args[i] = delivery.error;
            } else if (type == boolean.class || type == Boolean.class) {
                args[i] = delivery.last;
            } else if (PongMessage.class.isAssignableFrom(type)) {
                args[i] = delivery.pong;
            } else if (type == Reader.class) {
                args[i] = new StringReader(delivery.text == null ? "" : delivery.text);
            } else if (type == InputStream.class) {
                args[i] = new ByteArrayInputStream(delivery.data == null ? new byte[0] : delivery.data);
            } else if (delivery.decoded != null && WsPrimitiveCodecs.isCompatible(type, delivery.decoded)) {
                args[i] = delivery.decoded;
            } else if (type == String.class) {
                args[i] = delivery.text;
            } else if (type == byte[].class) {
                args[i] = delivery.data;
            } else if (type == ByteBuffer.class) {
                args[i] = delivery.data == null ? null : ByteBuffer.wrap(delivery.data);
            } else {
                args[i] = null;
            }
        }
        return args;
    }
}
