package com.openweb.owc.core.config;

/**
 * 配置管理：JSON 配置加载、${ENV:NAME} 环境变量插值、热加载。
 *
 * <p>实现：{@code JsonConfigManager}（Jackson）。设计见 docs/deployment/configuration.md。</p>
 */
public interface ConfigManager {

    /** 加载指定配置文件并返回根配置节点（失败抛 ConfigException）。 */
    ConfigNode load(java.nio.file.Path file) throws ConfigException;

    /** 当前配置根节点。 */
    ConfigNode root();

    /** 重新加载当前配置文件（仅热加载域生效，语义由使用方约束）。 */
    void reload() throws ConfigException;
}
