package com.openweb.owc.websocket;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import jakarta.websocket.CloseReason;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.PongMessage;
import jakarta.websocket.Session;
import jakarta.websocket.server.PathParam;
import jakarta.websocket.server.ServerEndpoint;

/**
 * {@code @ServerEndpoint} 注解端点的反射调用器（每连接一个端点实例，由 Configurator.getEndpointInstance 创建）。
 *
 * <p>支持的方法签名：@OnOpen(Session[, EndpointConfig])、@OnClose([Session,] CloseReason)、
 * @OnError([Session,] Throwable)；方法参数可注入 Session / EndpointConfig / {@code @PathParam}。</p>
 *
 * <p>@OnMessage：</p>
 * <ul>
 *   <li>整体消息：{@code (String | Reader | byte[] | ByteBuffer | InputStream)}（可带 Session /
 *       EndpointConfig / PathParam 参数）；或自定义类型（由端点声明的 {@code Decoder.Text<T>} /
 *       {@code Decoder.Binary<T>} / {@code Decoder.TextStream<T>} / {@code Decoder.BinaryStream<T>}
 *       解码）。返回值自动回发（String / byte[] / ByteBuffer，或可编码的自定义对象）。</li>
 *   <li>部分消息：带 {@code boolean last} 参数的 {@code (String | byte[] | ByteBuffer, boolean)} 变体
 *       （如 {@code (Session, byte[], boolean)}）；未压缩消息逐帧调用，末帧 last=true。自定义类型
 *       {@code (MyType, boolean)} 每帧用 Decoder 解码后投递。</li>
 *   <li>PongMessage：参数为 {@link PongMessage} 的方法在收到 PONG 帧时调用。</li>
 * </ul>
 *
 * <p>Reader/InputStream 参数：OWC 在内存中缓冲整条消息后以 {@link StringReader} /
 * {@link ByteArrayInputStream} 投递（应用可流式读取；非增量回调）。</p>
 */
final class WsAnnotatedEndpoint {

    private final Object instance;
    private final WsSession session;
    private final Map<String, String> pathParams;
    private final EndpointConfig endpointConfig;
    private final WsCodecs codecs;
    /** @OnMessage(maxMessageSize) limits (bytes) for this endpoint; -1 = no per-method limit. */
    private long textMaxMessageSize = -1;
    private long binaryMaxMessageSize = -1;

    private Method onOpen;
    private Method onClose;
    private Method onError;
    private Method onPong;

    /** 整体消息处理器：基本类型（含 Reader/InputStream）或经 Decoder 解码的自定义类型。 */
    private Target wholeText;
    private Target wholeBinary;
    /** 部分消息处理器（String / byte[] / ByteBuffer）。 */
    private Method partialText;
    private Method partialBinary;
    /** 自定义类型部分消息处理器（Decoder.Text/Binary / TextStream/BinaryStream，逐帧解码）。 */
    private Target partialTextCustom;
    private Target partialBinaryCustom;

    private record Target(Method method, Class<?> dataType, boolean custom, boolean text, boolean builtin) {
    }

    private record MsgMethod(Method method, Class<?> dataType, boolean partial, long maxMessageSize) {
    }

    /** 一次回调投递的上下文（供参数解析）。 */
    private record Delivery(CloseReason reason, Throwable error, String text, byte[] data,
                            Object decoded, boolean last, PongMessage pong) {
    }

    WsAnnotatedEndpoint(WsEndpoint definition, WsSession session, WsCodecs codecs,
                        EndpointConfig endpointConfig, Object instance) {
        this.session = session;
        this.pathParams = session.getPathParameters();
        this.codecs = codecs == null ? WsCodecs.empty() : codecs;
        this.endpointConfig = endpointConfig;
        this.instance = instance;
        scan(definition.endpointClass());
    }

    private void scan(Class<?> endpointClass) {
        List<Method> methods = new ArrayList<>();
        Class<?> current = endpointClass;
        while (current != null && current != Object.class) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                methods.add(method);
            }
            current = current.getSuperclass();
        }
        List<MsgMethod> messages = new ArrayList<>();
        for (Method method : methods) {
            if (method.isAnnotationPresent(OnOpen.class) && onOpen == null) {
                onOpen = method;
            }
            if (method.isAnnotationPresent(OnClose.class) && onClose == null) {
                onClose = method;
            }
            if (method.isAnnotationPresent(OnError.class) && onError == null) {
                onError = method;
            }
            if (method.isAnnotationPresent(OnMessage.class)) {
                MsgMethod parsed = analyzeMessage(method);
                if (parsed != null) {
                    messages.add(parsed);
                }
            }
        }
        // 第一遍：基本类型（String/Reader、byte[]/ByteBuffer/InputStream）与 PongMessage 优先
        for (MsgMethod m : messages) {
            Class<?> type = m.dataType;
            if (type == PongMessage.class) {
                if (!m.partial && onPong == null) {
                    onPong = m.method;
                }
                continue;
            }
            if (type == String.class || (type == Reader.class && !m.partial)) {
                if (m.partial) {
                    if (partialText == null) {
                        partialText = m.method;
                    }
                } else if (wholeText == null) {
                    wholeText = new Target(m.method, type, false, true, false);
                }
                textMaxMessageSize = mergeMax(textMaxMessageSize, m.maxMessageSize());
            } else if (type == byte[].class || type == ByteBuffer.class
                    || (type == InputStream.class && !m.partial)) {
                if (m.partial) {
                    if (partialBinary == null) {
                        partialBinary = m.method;
                    }
                } else if (wholeBinary == null) {
                    wholeBinary = new Target(m.method, type, false, false, false);
                }
                binaryMaxMessageSize = mergeMax(binaryMaxMessageSize, m.maxMessageSize());
            }
        }
        // 第二遍：自定义类型（Decoder）；整消息与 Partial 均支持
        for (MsgMethod m : messages) {
            Class<?> type = m.dataType;
            boolean basic = type == String.class || type == Reader.class || type == byte[].class
                    || type == ByteBuffer.class || type == InputStream.class || type == PongMessage.class;
            if (basic) {
                continue;
            }
            if (m.partial) {
                if (partialTextCustom == null && codecs.canDecodeText(type)) {
                    partialTextCustom = new Target(m.method, type, true, true, false);
                }
                if (partialBinaryCustom == null && codecs.canDecodeBinary(type)) {
                    partialBinaryCustom = new Target(m.method, type, true, false, false);
                }
                if (partialTextCustom == null && WsPrimitiveCodecs.isSupported(type)) {
                    // Built-in default decoder for primitive types and their wrappers (WSC-4.7-3).
                    partialTextCustom = new Target(m.method, type, false, true, true);
                }
            } else {
                if (wholeText == null && codecs.canDecodeText(type)) {
                    wholeText = new Target(m.method, type, true, true, false);
                }
                if (wholeBinary == null && codecs.canDecodeBinary(type)) {
                    wholeBinary = new Target(m.method, type, true, false, false);
                }
                if (wholeText == null && WsPrimitiveCodecs.isSupported(type)) {
                    // Built-in default decoder for primitive types and their wrappers (WSC-4.7-3).
                    wholeText = new Target(m.method, type, false, true, true);
                }
            }
            if (codecs.canDecodeText(type) || WsPrimitiveCodecs.isSupported(type)) {
                textMaxMessageSize = mergeMax(textMaxMessageSize, m.maxMessageSize());
            }
            if (codecs.canDecodeBinary(type)) {
                binaryMaxMessageSize = mergeMax(binaryMaxMessageSize, m.maxMessageSize());
            }
        }
    }

    private static long mergeMax(long current, long declared) {
        if (declared <= 0) {
            return current;
        }
        return current <= 0 ? declared : Math.min(current, declared);
    }

    /** Per-endpoint @OnMessage(maxMessageSize) limit for text/binary messages; -1 = not declared. */
    long maxMessageSize(boolean text) {
        return text ? textMaxMessageSize : binaryMaxMessageSize;
    }

    private static MsgMethod analyzeMessage(Method method) {
        long maxMessageSize = -1;
        OnMessage onMessage = method.getAnnotation(OnMessage.class);
        if (onMessage != null) {
            maxMessageSize = onMessage.maxMessageSize();
        }
        Class<?>[] types = method.getParameterTypes();
        Annotation[][] annotations = method.getParameterAnnotations();
        List<Class<?>> candidates = new ArrayList<>();
        for (int i = 0; i < types.length; i++) {
            if (hasPathParam(annotations[i])) {
                continue;
            }
            Class<?> type = types[i];
            if (Session.class.isAssignableFrom(type) || EndpointConfig.class.isAssignableFrom(type)
                    || CloseReason.class.isAssignableFrom(type) || Throwable.class.isAssignableFrom(type)) {
                continue;
            }
            candidates.add(type);
        }
        if (candidates.isEmpty()) {
            return null;
        }
        Class<?> dataType;
        boolean partial;
        if (candidates.size() == 1) {
            dataType = candidates.get(0);
            partial = false;
        } else if (candidates.size() == 2) {
            Class<?> last = candidates.get(1);
            Class<?> first = candidates.get(0);
            if (last != boolean.class && last != Boolean.class) {
                return null;
            }
            if (first == boolean.class || first == Boolean.class) {
                return null;
            }
            dataType = first;
            partial = true;
        } else {
            return null;
        }
        return new MsgMethod(method, dataType, partial, maxMessageSize);
    }

    private static boolean hasPathParam(Annotation[] annotations) {
        for (Annotation annotation : annotations) {
            if (annotation instanceof PathParam) {
                return true;
            }
        }
        return false;
    }

    boolean hasTextHandler() {
        return wholeText != null;
    }

    boolean hasBinaryHandler() {
        return wholeBinary != null;
    }

    boolean hasPartialTextHandler() {
        return partialText != null || partialTextCustom != null;
    }

    boolean hasPartialBinaryHandler() {
        return partialBinary != null || partialBinaryCustom != null;
    }

    boolean hasPongHandler() {
        return onPong != null;
    }

    void open() {
        if (onOpen != null) {
            invoke(onOpen, new Delivery(null, null, null, null, null, true, null));
        } else if (instance instanceof Endpoint endpoint) {
            // 程序化端点（ServerEndpointConfig.endpointClass extends Endpoint）：由应用在
            // onOpen 中通过 Session.addMessageHandler(...) 注册处理器；消息经 WsSession 分发。
            try {
                endpoint.onOpen(session, endpointConfig);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException("Programmatic Endpoint.onOpen failed", e);
            }
        }
    }

    void messageText(String text) throws WsProtocolException {
        Target target = wholeText;
        if (target == null) {
            return;
        }
        Object result;
        if (target.custom) {
            Object decoded = codecs.decodeText(target.dataType, text);
            result = invoke(target.method, new Delivery(null, null, null, null, decoded, true, null));
        } else if (target.builtin) {
            Object decoded = WsPrimitiveCodecs.decode(target.dataType, text);
            result = invoke(target.method, new Delivery(null, null, null, null, decoded, true, null));
        } else {
            result = invoke(target.method, new Delivery(null, null, text, null, null, true, null));
        }
        sendResult(result);
    }

    void messageBinary(byte[] data) throws WsProtocolException {
        Target target = wholeBinary;
        if (target == null) {
            return;
        }
        Object result;
        if (target.custom) {
            Object decoded = codecs.decodeBinary(target.dataType, data);
            result = invoke(target.method, new Delivery(null, null, null, null, decoded, true, null));
        } else {
            result = invoke(target.method, new Delivery(null, null, null, data, null, true, null));
        }
        sendResult(result);
    }

    void messageTextPartial(String partial, boolean last) throws WsProtocolException {
        if (partialText != null) {
            Object result = invoke(partialText, new Delivery(null, null, partial, null, null, last, null));
            sendResult(result);
        }
        if (partialTextCustom != null) {
            Object decoded = partialTextCustom.builtin
                    ? WsPrimitiveCodecs.decode(partialTextCustom.dataType, partial)
                    : codecs.decodeText(partialTextCustom.dataType, partial);
            Object result = invoke(partialTextCustom.method,
                    new Delivery(null, null, null, null, decoded, last, null));
            sendResult(result);
        }
    }

    void messageBinaryPartial(byte[] partial, boolean last) throws WsProtocolException {
        if (partialBinary != null) {
            Object result = invoke(partialBinary, new Delivery(null, null, null, partial, null, last, null));
            sendResult(result);
        }
        if (partialBinaryCustom != null) {
            Object decoded = codecs.decodeBinary(partialBinaryCustom.dataType, partial);
            Object result = invoke(partialBinaryCustom.method,
                    new Delivery(null, null, null, null, decoded, last, null));
            sendResult(result);
        }
    }

    /** 收到 PONG 帧：调用 @OnMessage(PongMessage...) 方法。 */
    void messagePong(byte[] payload) {
        if (onPong == null) {
            return;
        }
        Object result = invoke(onPong,
                new Delivery(null, null, null, null, null, true, new WsPongMessage(payload)));
        sendResult(result);
    }

    /** @OnMessage 返回非 null 值时自动回发：String / byte[] / ByteBuffer 直接发，其它类型走 Encoder。 */
    private void sendResult(Object result) {
        if (result == null) {
            return;
        }
        try {
            if (result instanceof String text) {
                session.connection().sendText(text);
            } else if (result instanceof byte[] data) {
                session.connection().sendBinary(data);
            } else if (result instanceof ByteBuffer buffer) {
                ByteBuffer dup = buffer.duplicate();
                byte[] bytes = new byte[dup.remaining()];
                dup.get(bytes);
                session.connection().sendBinary(bytes);
            } else if (result instanceof Number || result instanceof Boolean
                    || result instanceof Character) {
                // 基本类型/包装类型返回值按文本发送（WSC-4.7-2，例如返回 int 0 → "0"）。
                session.connection().sendText(String.valueOf(result));
            } else {
                session.getBasicRemote().sendObject(result);
            }
        } catch (IOException | EncodeException e) {
            throw new RuntimeException("Sending @OnMessage return value failed: " + e.getMessage(), e);
        }
    }

    void close(CloseReason reason) {
        if (onClose != null) {
            invoke(onClose, new Delivery(reason, null, null, null, null, true, null));
        } else if (instance instanceof Endpoint endpoint) {
            endpoint.onClose(session, reason);
        }
    }

    void error(Throwable error) {
        if (onError != null) {
            invoke(onError, new Delivery(null, error, null, null, null, true, null));
        } else if (instance instanceof Endpoint endpoint) {
            endpoint.onError(session, error);
        }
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
            // @OnMessage/@OnOpen 等方法声明的受检异常（IOException / EncodeException / ...）必须
            // 原样交给 @OnError（TCK pathparam OnIOE 断言 Throwable.getMessage() == "TCK INTENDED ERROR"），
            // 不能包一层改变消息的 RuntimeException。这里用泛型 sneaky-throw 保留原始异常类型。
            WsAnnotatedEndpoint.<RuntimeException>sneakyThrow(target);
            return null;
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot invoke WebSocket endpoint method: " + method, e);
        }
    }

    /** 抛出受检异常而不改变其运行时类型/消息（调用方 onData 以 Throwable 捕获并交给 @OnError）。 */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(Throwable throwable) throws E {
        throw (E) throwable;
    }

    private Object[] resolveArgs(Method method, Delivery delivery) {
        Parameter[] parameters = method.getParameters();
        Object[] args = new Object[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            Parameter parameter = parameters[i];
            Class<?> type = parameter.getType();
            PathParam pathParam = parameter.getAnnotation(PathParam.class);
            if (pathParam != null) {
                args[i] = convertPathParam(type, lookupPathParam(pathParam.value()));
            } else if (Session.class.isAssignableFrom(type)) {
                args[i] = session;
            } else if (EndpointConfig.class.isAssignableFrom(type)) {
                args[i] = endpointConfig;
            } else if (CloseReason.class.isAssignableFrom(type)) {
                args[i] = delivery.reason;
            } else if (Throwable.class.isAssignableFrom(type)) {
                args[i] = delivery.error;
            } else if (delivery.decoded != null && WsPrimitiveCodecs.isCompatible(type, delivery.decoded)) {
                args[i] = delivery.decoded;
            } else if (type == boolean.class || type == Boolean.class) {
                args[i] = delivery.last;
            } else if (PongMessage.class.isAssignableFrom(type)) {
                args[i] = delivery.pong;
            } else if (type == Reader.class) {
                args[i] = new StringReader(delivery.text == null ? "" : delivery.text);
            } else if (type == InputStream.class) {
                args[i] = new ByteArrayInputStream(delivery.data == null ? new byte[0] : delivery.data);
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

    /**
     * @PathParam 名称查找：先按注解值精确匹配模板变量名；若模板中不存在，且注解值写成
     * {@code {name}} 形式（TCK WSFullBooleanAndSessionAndPathParamServer 的写法），去掉花括号再查找。
     */
    private String lookupPathParam(String name) {
        if (name == null) {
            return null;
        }
        String value = pathParams.get(name);
        if (value == null && name.length() > 2 && name.startsWith("{") && name.endsWith("}")) {
            value = pathParams.get(name.substring(1, name.length() - 1));
        }
        return value;
    }

    /**
     * @PathParam 值转换（WSC-4.3-1）：允许 String、Java 基本类型及其包装类型。
     * 模板参数值来自 URI 路径段（已做百分号解码）。
     */
    private static Object convertPathParam(Class<?> type, String value) {
        if (type == String.class || type == Object.class) {
            return value;
        }
        if (type == boolean.class || type == Boolean.class) {
            if (value == null) {
                return type == boolean.class ? Boolean.FALSE : null;
            }
            return Boolean.parseBoolean(value);
        }
        if (type == char.class || type == Character.class) {
            if (value == null || value.isEmpty()) {
                return type == char.class ? '\0' : null;
            }
            return value.charAt(0);
        }
        if (value == null) {
            return type.isPrimitive() ? defaultPrimitive(type) : null;
        }
        try {
            if (type == byte.class || type == Byte.class) {
                return Byte.valueOf(value);
            }
            if (type == short.class || type == Short.class) {
                return Short.valueOf(value);
            }
            if (type == int.class || type == Integer.class) {
                return Integer.valueOf(value);
            }
            if (type == long.class || type == Long.class) {
                return Long.valueOf(value);
            }
            if (type == float.class || type == Float.class) {
                return Float.valueOf(value);
            }
            if (type == double.class || type == Double.class) {
                return Double.valueOf(value);
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Cannot convert @PathParam value '" + value
                    + "' to " + type.getSimpleName(), e);
        }
        return value;
    }

    private static Object defaultPrimitive(Class<?> type) {
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == char.class) {
            return '\0';
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        return null;
    }
}
