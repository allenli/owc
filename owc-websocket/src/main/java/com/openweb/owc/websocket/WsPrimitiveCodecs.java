package com.openweb.owc.websocket;

/**
 * Built-in Encoder/Decoder for the Java primitive types and their wrapper types (WSC-4.7-2 / -3).
 *
 * <p>Jakarta WebSocket requires the container to support primitive types (and their boxed
 * counterparts) as {@code @OnMessage} parameter/return types and as {@code sendObject} arguments
 * even without an application-provided Encoder/Decoder. They are encoded as their
 * {@link String#valueOf(Object)} text form and decoded with the matching {@code parseXxx} /
 * {@code valueOf} method.</p>
 */
public final class WsPrimitiveCodecs {

    private WsPrimitiveCodecs() {
    }

    /** Wrapper class for a primitive/wrapper type, or null for any other type. */
    public static Class<?> wrapperOf(Class<?> type) {
        if (type == boolean.class || type == Boolean.class) return Boolean.class;
        if (type == byte.class || type == Byte.class) return Byte.class;
        if (type == short.class || type == Short.class) return Short.class;
        if (type == int.class || type == Integer.class) return Integer.class;
        if (type == long.class || type == Long.class) return Long.class;
        if (type == float.class || type == Float.class) return Float.class;
        if (type == double.class || type == Double.class) return Double.class;
        if (type == char.class || type == Character.class) return Character.class;
        return null;
    }

    /** True if {@code value} can be passed to a parameter declared as {@code declared} (primitive auto-unboxing). */
    public static boolean isCompatible(Class<?> declared, Object value) {
        if (value == null || declared == null) {
            return false;
        }
        if (declared.isInstance(value)) {
            return true;
        }
        Class<?> wrapper = wrapperOf(declared);
        return wrapper != null && wrapper.isInstance(value);
    }

    /** True for the 8 primitive types and their wrapper classes. */
    public static boolean isSupported(Class<?> type) {
        return type == boolean.class || type == Boolean.class
                || type == byte.class || type == Byte.class
                || type == short.class || type == Short.class
                || type == int.class || type == Integer.class
                || type == long.class || type == Long.class
                || type == float.class || type == Float.class
                || type == double.class || type == Double.class
                || type == char.class || type == Character.class;
    }

    /** Default text encoding for a primitive/wrapper value; returns null for other types. */
    public static String encode(Object value) {
        if (value == null || !isSupported(value.getClass())) {
            return null;
        }
        return String.valueOf(value);
    }

    /**
     * Default text decoding for a primitive/wrapper target type.
     *
     * @throws IllegalArgumentException if the text is not a valid value for the target type
     */
    public static Object decode(Class<?> type, String text) {
        String value = text == null ? "" : text;
        if (type == boolean.class || type == Boolean.class) {
            return Boolean.parseBoolean(value);
        }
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
        if (type == char.class || type == Character.class) {
            if (value.isEmpty()) {
                throw new IllegalArgumentException("Cannot decode empty text as char");
            }
            return value.charAt(0);
        }
        throw new IllegalArgumentException("Unsupported primitive type: " + type.getName());
    }
}
