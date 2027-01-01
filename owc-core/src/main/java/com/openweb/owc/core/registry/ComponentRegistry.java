package com.openweb.owc.core.registry;

/**
 * 组件注册表：类型到实例的显式登记。
 *
 * <p>装配关系在 OwcServerBuilder 中以代码显式建立（ADR-008，无运行时 DI）；
 * 重复注册视为装配缺陷，抛 IllegalStateException。</p>
 */
public interface ComponentRegistry {

    <T> void register(Class<T> type, T instance);

    <T> T resolve(Class<T> type);

    boolean contains(Class<?> type);
}
