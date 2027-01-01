package com.openweb.owc.websocket;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.Writer;
import java.lang.reflect.Constructor;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.websocket.DecodeException;
import jakarta.websocket.Decoder;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Encoder;
import jakarta.websocket.EndpointConfig;

/**
 * 一条 WebSocket 连接的 Encoder/Decoder 实例集合（每连接实例化一次；{@code init()} 在
 * {@code @OnOpen} 之前调用，{@code destroy()} 在关闭时调用一次）。
 *
 * <p>Encoder/Decoder 的目标类型通过反射解析其实现的 {@code Encoder.Text<T>} /
 * {@code Encoder.Binary<T>} / {@code Encoder.TextStream<T>} / {@code Encoder.BinaryStream<T>} /
 * {@code Decoder.Text<T>} / {@code Decoder.Binary<T>} / {@code Decoder.TextStream<T>} /
 * {@code Decoder.BinaryStream<T>} 泛型实参得到（支持直接实现、继承基类与接口）；选择时按
 * 「参数类型可赋值」匹配；整消息 Encoder/Decoder 优先于 Stream 变体。</p>
 *
 * <p><b>Stream 变体</b>：{@code Encoder.TextStream} 写入 {@link Writer}（缓冲为 String 后发送文本帧）；
 * {@code Encoder.BinaryStream} 写入 {@link ByteArrayOutputStream}（发送二进制帧）；
 * {@code Decoder.TextStream}/{@code BinaryStream} 从 {@link Reader}/{@link InputStream} 解码。
 * 由于 OWC 在内存中完整缓冲一条消息后再分发，Stream 变体以「整条消息的 Reader/InputStream」调用
 * （对应用透明地流式读取；非增量解码）。</p>
 */
final class WsCodecs {

    private static final Logger LOG = LoggerFactory.getLogger(WsCodecs.class);

    private static final WsCodecs EMPTY = new WsCodecs(List.of(), List.of(), List.of(), List.of());

    private final List<EncoderBinding> encoders;
    private final List<DecoderBinding> decoders;
    private final List<Encoder> encoderInstances;
    private final List<Decoder> decoderInstances;

    private record EncoderBinding(Encoder encoder, Class<?> targetType, boolean text, boolean stream) {
    }

    private record DecoderBinding(Decoder decoder, Class<?> targetType, boolean text, boolean stream) {
    }

    /** 编码结果：文本（text=true 时 text 非空）或二进制（binary 非空）。 */
    record Encoded(boolean isText, String text, byte[] binary) {
    }

    private WsCodecs(List<EncoderBinding> encoders, List<DecoderBinding> decoders,
                     List<Encoder> encoderInstances, List<Decoder> decoderInstances) {
        this.encoders = encoders;
        this.decoders = decoders;
        this.encoderInstances = encoderInstances;
        this.decoderInstances = decoderInstances;
    }

    static WsCodecs empty() {
        return EMPTY;
    }

    /** 实例化端点的 Encoder/Decoder 类并调用 init(config)；个别类失败时跳过并告警。 */
    static WsCodecs create(List<Class<? extends Encoder>> encoderClasses,
                           List<Class<? extends Decoder>> decoderClasses,
                           EndpointConfig config) {
        List<EncoderBinding> encoders = new ArrayList<>();
        List<Encoder> encoderInstances = new ArrayList<>();
        if (encoderClasses != null) {
            for (Class<? extends Encoder> cls : encoderClasses) {
                try {
                    Object raw = instantiate(cls);
                    if (!(raw instanceof Encoder encoder)) {
                        continue;
                    }
                    encoder.init(config);
                    encoderInstances.add(encoder);
                    boolean any = false;
                    Class<?> text = findTypeArgument(cls, Encoder.Text.class);
                    if (text != null) {
                        encoders.add(new EncoderBinding(encoder, text, true, false));
                        any = true;
                    }
                    Class<?> binary = findTypeArgument(cls, Encoder.Binary.class);
                    if (binary != null) {
                        encoders.add(new EncoderBinding(encoder, binary, false, false));
                        any = true;
                    }
                    Class<?> textStream = findTypeArgument(cls, Encoder.TextStream.class);
                    if (textStream != null) {
                        encoders.add(new EncoderBinding(encoder, textStream, true, true));
                        any = true;
                    }
                    Class<?> binaryStream = findTypeArgument(cls, Encoder.BinaryStream.class);
                    if (binaryStream != null) {
                        encoders.add(new EncoderBinding(encoder, binaryStream, false, true));
                        any = true;
                    }
                    if (!any) {
                        LOG.warn("Encoder {} does not implement Encoder.Text/Binary/TextStream/BinaryStream; ignored",
                                cls.getName());
                    }
                } catch (Throwable t) {
                    LOG.warn("Cannot initialize WebSocket encoder {}: {}", cls.getName(), t.toString());
                }
            }
        }
        List<DecoderBinding> decoders = new ArrayList<>();
        List<Decoder> decoderInstances = new ArrayList<>();
        if (decoderClasses != null) {
            for (Class<? extends Decoder> cls : decoderClasses) {
                try {
                    Object raw = instantiate(cls);
                    if (!(raw instanceof Decoder decoder)) {
                        continue;
                    }
                    decoder.init(config);
                    decoderInstances.add(decoder);
                    boolean any = false;
                    Class<?> textType = findTypeArgument(cls, Decoder.Text.class);
                    if (textType != null) {
                        decoders.add(new DecoderBinding(decoder, textType, true, false));
                        any = true;
                    }
                    Class<?> binaryType = findTypeArgument(cls, Decoder.Binary.class);
                    if (binaryType != null) {
                        decoders.add(new DecoderBinding(decoder, binaryType, false, false));
                        any = true;
                    }
                    Class<?> textStreamType = findTypeArgument(cls, Decoder.TextStream.class);
                    if (textStreamType != null) {
                        decoders.add(new DecoderBinding(decoder, textStreamType, true, true));
                        any = true;
                    }
                    Class<?> binaryStreamType = findTypeArgument(cls, Decoder.BinaryStream.class);
                    if (binaryStreamType != null) {
                        decoders.add(new DecoderBinding(decoder, binaryStreamType, false, true));
                        any = true;
                    }
                    if (!any) {
                        LOG.warn("Decoder {} does not implement Decoder.Text/Binary/TextStream/BinaryStream; ignored",
                                cls.getName());
                    }
                } catch (Throwable t) {
                    LOG.warn("Cannot initialize WebSocket decoder {}: {}", cls.getName(), t.toString());
                }
            }
        }
        if (encoders.isEmpty() && decoders.isEmpty()) {
            return EMPTY;
        }
        return new WsCodecs(List.copyOf(encoders), List.copyOf(decoders),
                List.copyOf(encoderInstances), List.copyOf(decoderInstances));
    }

    private static Object instantiate(Class<?> cls) throws Exception {
        Constructor<?> ctor = cls.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    void destroy() {
        for (Encoder encoder : encoderInstances) {
            try {
                encoder.destroy();
            } catch (Throwable t) {
                LOG.warn("WebSocket encoder destroy failed: {}", t.toString());
            }
        }
        for (Decoder decoder : decoderInstances) {
            try {
                decoder.destroy();
            } catch (Throwable t) {
                LOG.warn("WebSocket decoder destroy failed: {}", t.toString());
            }
        }
    }

    // ------------------------------------------------------------------
    // 编码
    // ------------------------------------------------------------------

    boolean canEncode(Class<?> type) {
        for (EncoderBinding binding : encoders) {
            if (binding.targetType.isAssignableFrom(type)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 为对象选择最具体的 Encoder 并编码（整消息 Encoder 优先于 Stream 变体）。
     *
     * @throws IOException 无匹配 Encoder 或编码失败（EncodeException / IO 错误 / 返回 null）
     */
    Encoded encode(Object object) throws IOException {
        if (object == null) {
            throw new IOException("No Encoder for object type: null");
        }
        EncoderBinding selected = null;
        int selectedScore = Integer.MAX_VALUE;
        for (EncoderBinding binding : encoders) {
            if (!binding.targetType.isAssignableFrom(object.getClass())) {
                continue;
            }
            int score = distance(object.getClass(), binding.targetType) * 10 + (binding.stream ? 1 : 0);
            if (score < selectedScore) {
                selected = binding;
                selectedScore = score;
            }
        }
        if (selected == null) {
            throw new IOException("No Encoder for object type: " + object.getClass().getName());
        }
        try {
            if (selected.text && !selected.stream) {
                @SuppressWarnings("unchecked")
                Encoder.Text<Object> textEncoder = (Encoder.Text<Object>) selected.encoder;
                String encoded = textEncoder.encode(object);
                if (encoded == null) {
                    throw new IOException("Encoder " + selected.encoder.getClass().getName()
                            + " returned null for " + object.getClass().getName());
                }
                return new Encoded(true, encoded, null);
            }
            if (selected.text) {
                @SuppressWarnings("unchecked")
                Encoder.TextStream<Object> textStreamEncoder = (Encoder.TextStream<Object>) selected.encoder;
                StringWriter writer = new StringWriter();
                textStreamEncoder.encode(object, writer);
                return new Encoded(true, writer.toString(), null);
            }
            if (!selected.stream) {
                @SuppressWarnings("unchecked")
                Encoder.Binary<Object> binaryEncoder = (Encoder.Binary<Object>) selected.encoder;
                ByteBuffer encoded = binaryEncoder.encode(object);
                if (encoded == null) {
                    throw new IOException("Encoder " + selected.encoder.getClass().getName()
                            + " returned null for " + object.getClass().getName());
                }
                return new Encoded(false, null, bytes(encoded));
            }
            @SuppressWarnings("unchecked")
            Encoder.BinaryStream<Object> binaryStreamEncoder = (Encoder.BinaryStream<Object>) selected.encoder;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            binaryStreamEncoder.encode(object, out);
            return new Encoded(false, null, out.toByteArray());
        } catch (EncodeException e) {
            throw new IOException("Encoding failed for " + object.getClass().getName() + ": " + e.getMessage(), e);
        } catch (IOException e) {
            throw new IOException("Encoding failed for " + object.getClass().getName() + ": " + e.getMessage(), e);
        }
    }

    private static int distance(Class<?> actual, Class<?> target) {
        if (actual == target) {
            return 0;
        }
        int steps = 1;
        for (Class<?> c = actual.getSuperclass(); c != null; c = c.getSuperclass(), steps++) {
            if (c == target) {
                return steps;
            }
        }
        return 100 + steps; // 接口/更远匹配
    }

    // ------------------------------------------------------------------
    // 解码
    // ------------------------------------------------------------------

    boolean canDecodeText(Class<?> targetType) {
        for (DecoderBinding binding : decoders) {
            if (binding.text && targetType.isAssignableFrom(binding.targetType)) {
                return true;
            }
        }
        return false;
    }

    boolean canDecodeBinary(Class<?> targetType) {
        for (DecoderBinding binding : decoders) {
            if (!binding.text && targetType.isAssignableFrom(binding.targetType)) {
                return true;
            }
        }
        return false;
    }

    boolean canDecode(Class<?> targetType) {
        return canDecodeText(targetType) || canDecodeBinary(targetType);
    }

    /**
     * 用匹配的 {@link Decoder.Text}/{@link Decoder.TextStream} 把文本解码为 {@code targetType}
     * （整消息 Decoder 优先；Stream Decoder 从整条消息的 {@link Reader} 读取）。
     *
     * @throws WsProtocolException 1007：无匹配解码器、willDecode=false 或 DecodeException/IO 失败
     */
    Object decodeText(Class<?> targetType, String text) throws WsProtocolException {
        DecoderBinding selected = null;
        for (DecoderBinding binding : decoders) {
            if (!binding.text || binding.stream || !targetType.isAssignableFrom(binding.targetType)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Decoder.Text<Object> decoder = (Decoder.Text<Object>) binding.decoder;
            boolean willDecode;
            try {
                willDecode = decoder.willDecode(text);
            } catch (RuntimeException e) {
                throw new WsProtocolException(1007, "text decoder willDecode failed: " + e.getMessage());
            }
            if (willDecode) {
                selected = binding;
                break;
            }
        }
        if (selected == null) {
            for (DecoderBinding binding : decoders) {
                if (!binding.text || !binding.stream || !targetType.isAssignableFrom(binding.targetType)) {
                    continue;
                }
                selected = binding; // Stream Decoder 没有 willDecode（Jakarta WebSocket 2.1）
                break;
            }
        }
        if (selected == null) {
            throw new WsProtocolException(1007,
                    "cannot decode text message as " + targetType.getSimpleName() + " (no matching Decoder.Text)");
        }
        try {
            Object decoded;
            if (selected.stream) {
                @SuppressWarnings("unchecked")
                Decoder.TextStream<Object> decoder = (Decoder.TextStream<Object>) selected.decoder;
                decoded = decoder.decode(new StringReader(text));
            } else {
                @SuppressWarnings("unchecked")
                Decoder.Text<Object> decoder = (Decoder.Text<Object>) selected.decoder;
                decoded = decoder.decode(text);
            }
            if (decoded == null) {
                throw new WsProtocolException(1007,
                        "text decoder returned null for " + targetType.getSimpleName());
            }
            return decoded;
        } catch (DecodeException e) {
            throw new WsProtocolException(1007, "cannot decode text message: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new WsProtocolException(1007, "cannot decode text stream message: " + e.getMessage(), e);
        }
    }

    /**
     * 用匹配的 {@link Decoder.Binary}/{@link Decoder.BinaryStream} 把二进制消息解码为 {@code targetType}
     * （整消息 Decoder 优先；Stream Decoder 从整条消息的 {@link InputStream} 读取）。
     *
     * @throws WsProtocolException 1007：无匹配解码器、willDecode=false 或 DecodeException/IO 失败
     */
    Object decodeBinary(Class<?> targetType, byte[] data) throws WsProtocolException {
        DecoderBinding selected = null;
        for (DecoderBinding binding : decoders) {
            if (binding.text || binding.stream || !targetType.isAssignableFrom(binding.targetType)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Decoder.Binary<Object> decoder = (Decoder.Binary<Object>) binding.decoder;
            boolean willDecode;
            try {
                willDecode = decoder.willDecode(ByteBuffer.wrap(data));
            } catch (RuntimeException e) {
                throw new WsProtocolException(1007, "binary decoder willDecode failed: " + e.getMessage());
            }
            if (willDecode) {
                selected = binding;
                break;
            }
        }
        if (selected == null) {
            for (DecoderBinding binding : decoders) {
                if (binding.text || !binding.stream || !targetType.isAssignableFrom(binding.targetType)) {
                    continue;
                }
                selected = binding; // Stream Decoder 没有 willDecode（Jakarta WebSocket 2.1）
                break;
            }
        }
        if (selected == null) {
            throw new WsProtocolException(1007,
                    "cannot decode binary message as " + targetType.getSimpleName() + " (no matching Decoder.Binary)");
        }
        try {
            Object decoded;
            if (selected.stream) {
                @SuppressWarnings("unchecked")
                Decoder.BinaryStream<Object> decoder = (Decoder.BinaryStream<Object>) selected.decoder;
                decoded = decoder.decode(new ByteArrayInputStream(data));
            } else {
                @SuppressWarnings("unchecked")
                Decoder.Binary<Object> decoder = (Decoder.Binary<Object>) selected.decoder;
                decoded = decoder.decode(ByteBuffer.wrap(data));
            }
            if (decoded == null) {
                throw new WsProtocolException(1007,
                        "binary decoder returned null for " + targetType.getSimpleName());
            }
            return decoded;
        } catch (DecodeException e) {
            throw new WsProtocolException(1007, "cannot decode binary message: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new WsProtocolException(1007, "cannot decode binary stream message: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // 泛型实参解析
    // ------------------------------------------------------------------

    /**
     * 解析 {@code implClass} 实现的 {@code target}（如 Encoder.Text）接口的实际类型实参。
     * 支持直接实现、间接接口与带泛型变量的父类/父接口。
     *
     * @return 类型实参对应的 Class；无法解析返回 null
     */
    static Class<?> findTypeArgument(Class<?> implClass, Class<?> target) {
        if (implClass == null || target == null) {
            return null;
        }
        return findIn(implClass, target, Map.of(), 0);
    }

    private static Class<?> findIn(Class<?> cls, Class<?> target,
                                   Map<TypeVariable<?>, Type> inherited, int depth) {
        if (cls == null || cls == Object.class || depth > 16) {
            return null;
        }
        for (Type iface : cls.getGenericInterfaces()) {
            Class<?> raw;
            Map<TypeVariable<?>, Type> next = new HashMap<>();
            if (iface instanceof ParameterizedType pt) {
                if (!(pt.getRawType() instanceof Class<?> rawClass)) {
                    continue;
                }
                raw = rawClass;
                TypeVariable<?>[] vars = raw.getTypeParameters();
                Type[] args = pt.getActualTypeArguments();
                for (int i = 0; i < vars.length && i < args.length; i++) {
                    next.put(vars[i], substitute(args[i], inherited));
                }
            } else if (iface instanceof Class<?> rawClass) {
                raw = rawClass;
            } else {
                continue;
            }
            if (raw == target) {
                TypeVariable<?>[] vars = target.getTypeParameters();
                if (vars.length == 0) {
                    return null;
                }
                Type arg = next.get(vars[0]);
                if (arg == null) {
                    return null;
                }
                return toClass(substitute(arg, inherited));
            }
            Class<?> found = findIn(raw, target, next, depth + 1);
            if (found != null) {
                return found;
            }
        }
        Type superType = cls.getGenericSuperclass();
        if (superType instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> raw) {
            Map<TypeVariable<?>, Type> next = new HashMap<>();
            TypeVariable<?>[] vars = raw.getTypeParameters();
            Type[] args = pt.getActualTypeArguments();
            for (int i = 0; i < vars.length && i < args.length; i++) {
                next.put(vars[i], substitute(args[i], inherited));
            }
            return findIn(raw, target, next, depth + 1);
        }
        if (superType instanceof Class<?> raw && raw != Object.class) {
            return findIn(raw, target, Map.of(), depth + 1);
        }
        return null;
    }

    private static Type substitute(Type type, Map<TypeVariable<?>, Type> bindings) {
        if (type instanceof TypeVariable<?> variable) {
            Type bound = bindings.get(variable);
            return bound == null ? variable : bound;
        }
        return type;
    }

    private static Class<?> toClass(Type type) {
        if (type instanceof Class<?> cls) {
            return cls;
        }
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> raw) {
            return raw;
        }
        if (type instanceof WildcardType wt) {
            Type[] upper = wt.getUpperBounds();
            if (upper.length > 0 && upper[0] != Object.class) {
                return toClass(upper[0]);
            }
            return Object.class;
        }
        return null;
    }

    private static byte[] bytes(ByteBuffer buffer) {
        ByteBuffer dup = buffer.duplicate();
        byte[] out = new byte[dup.remaining()];
        dup.get(out);
        return out;
    }
}
