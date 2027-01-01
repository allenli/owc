package com.openweb.owc.core.registry;

import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link ComponentRegistry} 默认实现（线程安全）。
 */
public final class DefaultComponentRegistry implements ComponentRegistry {

    private final ConcurrentHashMap<Class<?>, Object> components = new ConcurrentHashMap<>();

    @Override
    public <T> void register(Class<T> type, T instance) {
        Object existing = components.putIfAbsent(type, instance);
        if (existing != null) {
            throw new IllegalStateException(
                    "Component of type [" + type.getName() + "] is already registered: "
                            + existing.getClass().getName());
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T resolve(Class<T> type) {
        Object instance = components.get(type);
        if (instance == null) {
            throw new IllegalStateException("No component registered for type [" + type.getName() + "]");
        }
        return (T) instance;
    }

    @Override
    public boolean contains(Class<?> type) {
        return components.containsKey(type);
    }
}
