package com.openweb.owc.core.config;

import java.util.List;

/**
 * 配置树节点：路径以 "." 分隔（如 "server.shutdownGracePeriodSec"）。
 *
 * <p>语义约定：值不存在 → 返回默认值；存在但类型不匹配 → 抛 {@link ConfigException}
 * （fail-fast，拒绝静默降级）。</p>
 */
public interface ConfigNode {

    /** 节点路径（根节点为空串）。 */
    String path();

    /** 指定路径下是否存在值。 */
    boolean exists(String path);

    /** 文本值（不存在返回默认值）。 */
    String text(String path, String def) throws ConfigException;

    /** 整数值（不存在返回默认值；字符串数字可接受）。 */
    int number(String path, int def) throws ConfigException;

    /** 长整数值。 */
    long longNumber(String path, long def) throws ConfigException;

    /** 浮点值（不存在返回默认值；数字或数字字符串可接受）。 */
    double doubleNumber(String path, double def) throws ConfigException;

    /** 布尔值（不存在返回默认值；"true"/"false" 字符串可接受，忽略大小写）。 */
    boolean flag(String path, boolean def) throws ConfigException;

    /** 子对象节点（不存在时返回空节点，访问其字段返回默认值）。 */
    ConfigNode child(String path);

    /** 数组子节点列表（不存在或非数组返回空列表）。 */
    List<ConfigNode> children(String path);
}
