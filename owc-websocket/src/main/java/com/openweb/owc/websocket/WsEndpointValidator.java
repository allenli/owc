package com.openweb.owc.websocket;

import java.io.InputStream;
import java.io.Reader;
import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.websocket.CloseReason;
import jakarta.websocket.Decoder;
import jakarta.websocket.DeploymentException;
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
 * WebSocket 2.1 部署期端点校验（WSC-4.3-1 / WSC-4.5 / WSC-5.2.1）。
 *
 * <p>只校验 {@code @ServerEndpoint} 注解端点类的注解/方法签名（不做运行时调用）。非法配置抛出
 * {@link DeploymentException}，由部署器将整个应用置为 FAILED 并撤回全部端点（negdep WAR 依赖此行为）：</p>
 * <ul>
 *   <li>{@code @ServerEndpoint} 路径：必须以 {@code /} 开头、模板合法、非空（malformedpath）；</li>
 *   <li>{@code @OnOpen}/{@code @OnClose}/{@code @OnError} 各至多一个且参数类型合法
 *       （@OnClose 只允许 Session/CloseReason/@PathParam；@OnError 必须含 Throwable 且至多一个，
 *       不允许 CloseReason 等额外参数；@OnOpen 不允许未注解的额外参数）；</li>
 *   <li>@PathParam 只允许 String、Java 基本类型或包装类型（WSC-4.3-1）；</li>
 *   <li>@OnMessage：每类（text/binary 的 whole/partial、pong）至多一个处理器；不允许重复
 *       text/binary 处理器；PongMessage/Reader/InputStream 不能作为 partial 消息；partial 标志必须是
 *       boolean 且位于数据参数之后；非内建类型必须由端点声明的 Decoder 支持；</li>
 *   <li>端点类必须 public、非 abstract、有 public 无参构造器（@ServerEndpoint 未指定自定义
 *       Configurator 时由默认 Configurator 实例化）。</li>
 * </ul>
 */
final class WsEndpointValidator {

    private WsEndpointValidator() {
    }

    /** 校验一个 @ServerEndpoint 注解类（含继承的注解方法）。 */
    static void validateAnnotated(Class<?> endpointClass, List<Class<? extends Decoder>> decoders,
                                  boolean customConfigurator) throws DeploymentException {
        ServerEndpoint annotation = endpointClass.getAnnotation(ServerEndpoint.class);
        if (annotation == null) {
            throw new DeploymentException(endpointClass.getName() + " is not annotated with @ServerEndpoint");
        }
        String path = annotation.value();
        validatePath(path, endpointClass.getName());
        validateEndpointClass(endpointClass, customConfigurator, "@ServerEndpoint");
        validateHandlers(endpointClass, decoders);
    }

    /** 端点类可实例化性：public、非 abstract/接口；默认 Configurator 直连实例化时须 public 无参构造器。 */
    private static void validateEndpointClass(Class<?> endpointClass, boolean customConfigurator,
                                              String kind) throws DeploymentException {
        int mods = endpointClass.getModifiers();
        if (!Modifier.isPublic(mods) || Modifier.isAbstract(mods) || endpointClass.isInterface()) {
            throw new DeploymentException(kind + " class must be public and concrete: "
                    + endpointClass.getName());
        }
        if (!customConfigurator) {
            try {
                Constructor<?> ctor = endpointClass.getConstructor();
                if (!Modifier.isPublic(ctor.getModifiers())) {
                    throw new NoSuchMethodException();
                }
            } catch (NoSuchMethodException e) {
                throw new DeploymentException(kind + " class must have a public no-arg constructor: "
                        + endpointClass.getName());
            }
        }
    }

    /** 校验 @OnOpen/@OnClose/@OnError/@OnMessage 方法集合（注解端点与“注解方法 POJO”程序化端点共用）。 */
    private static void validateHandlers(Class<?> endpointClass,
                                         List<Class<? extends Decoder>> decoders) throws DeploymentException {
        List<Method> methods = annotatedMethods(endpointClass);
        int onOpen = 0;
        int onClose = 0;
        int onError = 0;
        int textWhole = 0;
        int textPartial = 0;
        int binaryWhole = 0;
        int binaryPartial = 0;
        int pong = 0;
        List<Class<? extends Decoder>> declaredDecoders = decoders == null ? List.of() : decoders;
        for (Method method : methods) {
            if (method.isAnnotationPresent(OnOpen.class)) {
                onOpen++;
                validateOnOpen(method, endpointClass);
            }
            if (method.isAnnotationPresent(OnClose.class)) {
                onClose++;
                validateOnClose(method, endpointClass);
            }
            if (method.isAnnotationPresent(OnError.class)) {
                onError++;
                validateOnError(method, endpointClass);
            }
            if (method.isAnnotationPresent(OnMessage.class)) {
                MessageKind kind = validateOnMessage(method, endpointClass, declaredDecoders);
                switch (kind) {
                    case TEXT_WHOLE -> textWhole++;
                    case TEXT_PARTIAL -> textPartial++;
                    case BINARY_WHOLE -> binaryWhole++;
                    case BINARY_PARTIAL -> binaryPartial++;
                    case PONG -> pong++;
                    default -> {
                    }
                }
            }
        }
        if (onOpen > 1) {
            throw new DeploymentException("Multiple @OnOpen methods on " + endpointClass.getName());
        }
        if (onClose > 1) {
            throw new DeploymentException("Multiple @OnClose methods on " + endpointClass.getName());
        }
        if (onError > 1) {
            throw new DeploymentException("Multiple @OnError methods on " + endpointClass.getName());
        }
        if (pong > 1) {
            throw new DeploymentException("Multiple @OnMessage(PongMessage) methods on "
                    + endpointClass.getName());
        }
        if (textWhole > 1 || textPartial > 1 || (textWhole > 0 && textPartial > 0)) {
            throw new DeploymentException("Multiple text @OnMessage handlers on " + endpointClass.getName());
        }
        if (binaryWhole > 1 || binaryPartial > 1 || (binaryWhole > 0 && binaryPartial > 0)) {
            throw new DeploymentException("Multiple binary @OnMessage handlers on " + endpointClass.getName());
        }
    }

    /**
     * 校验程序化 {@code ServerEndpointConfig} 的端点类：可以是非注解的 {@link Endpoint} 子类，
     * 也可以是 @ServerEndpoint 注解类；否则抛 DeploymentException。
     */
    static void validateProgrammatic(Class<?> endpointClass, List<Class<? extends Decoder>> decoders,
                                     boolean customConfigurator) throws DeploymentException {
        if (endpointClass == null) {
            throw new DeploymentException("ServerEndpointConfig.endpointClass must not be null");
        }
        if (endpointClass.isAnnotationPresent(ServerEndpoint.class)) {
            validateAnnotated(endpointClass, decoders, customConfigurator);
            return;
        }
        if (Endpoint.class.isAssignableFrom(endpointClass)) {
            validateEndpointClass(endpointClass, customConfigurator, "Programmatic endpoint");
            return;
        }
        // OWC 兼容：程序化 ServerEndpointConfig 也可指向「@OnOpen/@OnMessage/... 注解方法 POJO」
        // （owc-tests 的 Prog*Endpoint/H2ProgEndpoint 依赖此形态）。它不是第二条校验路径：
        // 仍走同一 validateEndpointClass + validateHandlers（@OnOpen/@OnMessage 参数/Decoder 规则一致）。
        if (hasHandlerAnnotations(endpointClass)) {
            validateEndpointClass(endpointClass, customConfigurator, "Programmatic endpoint");
            validateHandlers(endpointClass, decoders);
            return;
        }
        throw new DeploymentException(endpointClass.getName()
                + " must extend jakarta.websocket.Endpoint or be annotated with @ServerEndpoint");
    }

    /** 校验 ServerEndpointConfig 的路径（非空、以 / 开头、URI 模板合法）。 */
    static void validatePath(String path, String endpointDescription) throws DeploymentException {
        if (path == null || path.isEmpty()) {
            throw new DeploymentException("WebSocket path must not be empty (" + endpointDescription + ")");
        }
        if (!path.startsWith("/")) {
            throw new DeploymentException("WebSocket path must start with '/': " + path
                    + " (" + endpointDescription + ")");
        }
        if (path.indexOf('?') >= 0 || path.indexOf('#') >= 0 || path.contains("//")
                || path.chars().anyMatch(Character::isWhitespace)) {
            throw new DeploymentException("Malformed WebSocket path: " + path
                    + " (" + endpointDescription + ")");
        }
        String[] segments = path.split("/", -1);
        List<String> paramNames = new ArrayList<>();
        for (int i = 1; i < segments.length; i++) {
            String segment = segments[i];
            if (segment.isEmpty()) {
                continue;
            }
            if (segment.indexOf('{') >= 0 || segment.indexOf('}') >= 0) {
                if (!segment.startsWith("{") || !segment.endsWith("}") || segment.length() <= 2
                        || segment.indexOf('{', 1) >= 0 || segment.indexOf('}') != segment.length() - 1
                        || segment.substring(1, segment.length() - 1).isBlank()) {
                    throw new DeploymentException("Malformed URI template segment '" + segment
                            + "' in WebSocket path " + path + " (" + endpointDescription + ")");
                }
                String name = segment.substring(1, segment.length() - 1);
                if (paramNames.contains(name)) {
                    throw new DeploymentException("Duplicate path parameter '" + name
                            + "' in WebSocket path " + path + " (" + endpointDescription + ")");
                }
                paramNames.add(name);
            }
        }
    }

    // ------------------------------------------------------------------
    // @OnOpen / @OnClose / @OnError
    // ------------------------------------------------------------------

    private static void validateOnOpen(Method method, Class<?> endpointClass) throws DeploymentException {
        int sessions = 0;
        int configs = 0;
        for (Parameter parameter : method.getParameters()) {
            if (isPathParam(parameter)) {
                validatePathParamType(method, parameter, endpointClass);
            } else if (Session.class.isAssignableFrom(parameter.getType())) {
                sessions++;
            } else if (EndpointConfig.class.isAssignableFrom(parameter.getType())) {
                configs++;
            } else {
                throw new DeploymentException("Invalid @OnOpen parameter type "
                        + parameter.getType().getName() + " on " + method + " (" + endpointClass.getName() + ")");
            }
        }
        if (sessions > 1 || configs > 1) {
            throw new DeploymentException("Duplicate Session/EndpointConfig parameter in @OnOpen method "
                    + method + " (" + endpointClass.getName() + ")");
        }
    }

    private static void validateOnClose(Method method, Class<?> endpointClass) throws DeploymentException {
        int sessions = 0;
        int reasons = 0;
        for (Parameter parameter : method.getParameters()) {
            if (isPathParam(parameter)) {
                validatePathParamType(method, parameter, endpointClass);
            } else if (Session.class.isAssignableFrom(parameter.getType())) {
                sessions++;
            } else if (CloseReason.class.isAssignableFrom(parameter.getType())) {
                reasons++;
            } else {
                throw new DeploymentException("Invalid @OnClose parameter type "
                        + parameter.getType().getName() + " on " + method + " (" + endpointClass.getName() + ")");
            }
        }
        if (sessions > 1 || reasons > 1) {
            throw new DeploymentException("Duplicate Session/CloseReason parameter in @OnClose method "
                    + method + " (" + endpointClass.getName() + ")");
        }
    }

    private static void validateOnError(Method method, Class<?> endpointClass) throws DeploymentException {
        int sessions = 0;
        int throwables = 0;
        for (Parameter parameter : method.getParameters()) {
            if (isPathParam(parameter)) {
                validatePathParamType(method, parameter, endpointClass);
            } else if (Session.class.isAssignableFrom(parameter.getType())) {
                sessions++;
            } else if (Throwable.class.isAssignableFrom(parameter.getType())) {
                throwables++;
            } else {
                throw new DeploymentException("Invalid @OnError parameter type "
                        + parameter.getType().getName() + " on " + method + " (" + endpointClass.getName() + ")");
            }
        }
        if (sessions > 1) {
            throw new DeploymentException("Duplicate Session parameter in @OnError method " + method
                    + " (" + endpointClass.getName() + ")");
        }
        if (throwables != 1) {
            throw new DeploymentException("@OnError method must declare exactly one Throwable parameter: "
                    + method + " (" + endpointClass.getName() + ")");
        }
    }

    // ------------------------------------------------------------------
    // @OnMessage
    // ------------------------------------------------------------------

    private enum MessageKind {
        TEXT_WHOLE, TEXT_PARTIAL, BINARY_WHOLE, BINARY_PARTIAL, PONG, NONE
    }

    private static MessageKind validateOnMessage(Method method, Class<?> endpointClass,
                                                  List<Class<? extends Decoder>> decoders)
            throws DeploymentException {
        List<Parameter> data = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            Class<?> type = parameter.getType();
            if (isPathParam(parameter)) {
                validatePathParamType(method, parameter, endpointClass);
            } else if (Session.class.isAssignableFrom(type) || EndpointConfig.class.isAssignableFrom(type)) {
                // injectable
            } else {
                data.add(parameter);
            }
        }
        if (data.isEmpty()) {
            throw new DeploymentException("@OnMessage method has no message parameter: " + method
                    + " (" + endpointClass.getName() + ")");
        }
        boolean partial = false;
        Class<?> dataType;
        if (data.size() == 1) {
            dataType = data.get(0).getType();
        } else if (data.size() == 2 && isBoolean(data.get(1).getType())) {
            partial = true;
            dataType = data.get(0).getType();
        } else {
            throw new DeploymentException("Invalid @OnMessage parameters (only one data parameter plus an "
                    + "optional trailing boolean last flag are allowed): " + method
                    + " (" + endpointClass.getName() + ")");
        }

        if (dataType == PongMessage.class) {
            if (partial) {
                throw new DeploymentException("PongMessage @OnMessage cannot be a partial message handler: "
                        + method + " (" + endpointClass.getName() + ")");
            }
            return MessageKind.PONG;
        }
        if (dataType == Reader.class || dataType == InputStream.class) {
            if (partial) {
                throw new DeploymentException(("Reader/InputStream @OnMessage cannot be a partial message "
                        + "handler: ") + method + " (" + endpointClass.getName() + ")");
            }
            return dataType == Reader.class ? MessageKind.TEXT_WHOLE : MessageKind.BINARY_WHOLE;
        }
        if (dataType == String.class) {
            return partial ? MessageKind.TEXT_PARTIAL : MessageKind.TEXT_WHOLE;
        }
        if (dataType == byte[].class || dataType == ByteBuffer.class) {
            return partial ? MessageKind.BINARY_PARTIAL : MessageKind.BINARY_WHOLE;
        }
        if (isPrimitiveOrWrapper(dataType)) {
            if (partial) {
                throw new DeploymentException("Primitive/boxed @OnMessage type cannot be a partial handler: "
                        + dataType.getName() + " on " + method + " (" + endpointClass.getName() + ")");
            }
            return MessageKind.TEXT_WHOLE;
        }

        // 自定义类型：必须由端点声明的 Decoder 支持（整消息或 partial 均可）。
        boolean decodeText = canDecode(decoders, dataType, true);
        boolean decodeBinary = canDecode(decoders, dataType, false);
        if (!decodeText && !decodeBinary) {
            throw new DeploymentException("No Decoder for @OnMessage parameter type "
                    + dataType.getName() + " on " + method + " (" + endpointClass.getName() + ")");
        }
        // partial 自定义类型需要对应 Decoder.Text/Binary；stream Decoder 也可逐帧解码。
        if (decodeBinary && !decodeText) {
            return partial ? MessageKind.BINARY_PARTIAL : MessageKind.BINARY_WHOLE;
        }
        return partial ? MessageKind.TEXT_PARTIAL : MessageKind.TEXT_WHOLE;
    }

    private static boolean canDecode(List<Class<? extends Decoder>> decoders, Class<?> targetType,
                                     boolean text) {
        Class<?> textInterface = Decoder.Text.class;
        Class<?> textStream = Decoder.TextStream.class;
        Class<?> binaryInterface = Decoder.Binary.class;
        Class<?> binaryStream = Decoder.BinaryStream.class;
        for (Class<? extends Decoder> decoder : decoders) {
            if (text) {
                if (matches(decoder, textInterface, targetType) || matches(decoder, textStream, targetType)) {
                    return true;
                }
            } else {
                if (matches(decoder, binaryInterface, targetType)
                        || matches(decoder, binaryStream, targetType)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matches(Class<?> decoder, Class<?> api, Class<?> targetType) {
        Class<?> decoded = WsCodecs.findTypeArgument(decoder, api);
        return decoded != null && targetType.isAssignableFrom(decoded);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static boolean isPathParam(Parameter parameter) {
        for (Annotation annotation : parameter.getAnnotations()) {
            if (annotation instanceof PathParam) {
                return true;
            }
        }
        return false;
    }

    private static void validatePathParamType(Method method, Parameter parameter, Class<?> endpointClass)
            throws DeploymentException {
        Class<?> type = parameter.getType();
        if (!isPathParamType(type)) {
            throw new DeploymentException("@PathParam parameter type must be String, a primitive, or a "
                    + "boxed primitive: " + type.getName() + " on " + method + " (" + endpointClass.getName() + ")");
        }
    }

    static boolean isPathParamType(Class<?> type) {
        return type == String.class || isPrimitiveOrWrapper(type);
    }

    private static boolean isBoolean(Class<?> type) {
        return type == boolean.class || type == Boolean.class;
    }

    private static boolean isPrimitiveOrWrapper(Class<?> type) {
        return type.isPrimitive() || type == Boolean.class || type == Byte.class || type == Short.class
                || type == Character.class || type == Integer.class || type == Long.class
                || type == Float.class || type == Double.class;
    }

    private static boolean hasHandlerAnnotations(Class<?> endpointClass) {
        for (Class<?> current = endpointClass; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                if (method.isAnnotationPresent(OnOpen.class) || method.isAnnotationPresent(OnMessage.class)
                        || method.isAnnotationPresent(OnClose.class)
                        || method.isAnnotationPresent(OnError.class)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 收集端点类及其父类中带 WebSocket 生命周期注解的方法。
     *
     * <p>WSC-4.8.1：子类覆写父类的同一方法并重新注解（相同方法名/参数签名）视为一个处理器
     * （与客户端 {@code WsClientEndpointDispatcher.collectMethods} 及 TCK inheritance 用例一致）；
     * 子类中「额外新增」的注解方法才是重复注解 → 校验阶段报 DeploymentException。父类 private
     * 方法不被继承，忽略（与客户端一致）。</p>
     */
    private static List<Method> annotatedMethods(Class<?> endpointClass) {
        List<Method> result = new ArrayList<>();
        Set<String> seenOverrides = new HashSet<>();
        for (Class<?> current = endpointClass; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                if (current != endpointClass && Modifier.isPrivate(method.getModifiers())) {
                    continue;
                }
                if (!method.isAnnotationPresent(OnOpen.class) && !method.isAnnotationPresent(OnClose.class)
                        && !method.isAnnotationPresent(OnError.class)
                        && !method.isAnnotationPresent(OnMessage.class)) {
                    continue;
                }
                // 子类先扫描：同一方法名/参数签名的父类注解方法视为被覆写，不再重复计数。
                if (!seenOverrides.add(method.getName() + "(" + overrideSignature(method) + ")")) {
                    continue;
                }
                result.add(method);
            }
        }
        return result;
    }

    /** 覆写判定用的参数签名（与注解存在与否无关；仅按方法名 + 参数类型）。 */
    private static String overrideSignature(Method method) {
        StringBuilder sb = new StringBuilder();
        for (Class<?> type : method.getParameterTypes()) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(type.getName());
        }
        return sb.toString();
    }
}
