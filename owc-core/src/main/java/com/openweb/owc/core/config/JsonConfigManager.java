package com.openweb.owc.core.config;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BigIntegerNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.TextNode;

/**
 * {@link ConfigManager} 的 JSON 实现（Jackson）。
 *
 * <p>行为：</p>
 * <ul>
 *   <li>配置文件不存在 → 使用空配置（全部默认值）；</li>
 *   <li>{@code OWC_} 前缀环境变量可覆盖配置树中<b>已存在</b>的标量键（见 {@link #applyEnvOverrides}）：
 *       映射规则 = 去掉 {@code OWC_} 前缀后按 {@code _} 分段；对象键按「忽略大小写 + 去下划线/连字符」匹配，
 *       数组元素用数字下标（{@code OWC_CONNECTORS_0_PORT} → {@code connectors[0].port}）；
 *       目标类型由 JSON 原值类型决定（boolean/integer/number/string），未知键/非法值/对象数组目标一律
 *       fail-fast（{@link ConfigException}）；</li>
 *   <li>应用顺序：JSON 解析 → {@code OWC_} 覆盖 → 文本节点 {@code ${ENV:NAME}} 插值；
 *       {@code OWC_} 覆盖先于插值，因此被覆盖掉的 {@code ${ENV:...}} 占位符不再求值，
 *       而覆盖后的字符串值仍可包含 {@code ${ENV:NAME}}（由最终插值阶段解析）；</li>
 *   <li>文本节点执行 {@code ${ENV:NAME}} 环境变量插值，环境变量缺失即失败（fail-fast）；</li>
 *   <li>未知顶层键仅告警（前向兼容，不阻断启动）；</li>
 *   <li>reload() 重读文件并原子替换根节点。</li>
 * </ul>
 */
public final class JsonConfigManager implements ConfigManager {

    private static final Logger LOG = LoggerFactory.getLogger(JsonConfigManager.class);

    /**
     * 配置骨架已知顶层键（docs/deployment/configuration.md 第 2 节）。
     *
     * <p>{@code monitor.*} 已明确不支持（指标/JMX 请使用 {@code /api/v1/metrics}、Prometheus、
     * {@code management.jmx.*}），因此不在清单内：旧配置若仍保留 {@code monitor} 段，加载时只打
     * {@code Unknown top-level config key [monitor]} WARN 并忽略，不阻断启动。</p>
     */
    private static final Set<String> KNOWN_TOP_KEYS = Set.of(
            "server", "connectors", "limits", "engine", "host", "session",
            "management", "accessLog", "jsp", "websocket", "waf");

    private static final Pattern ENV_PATTERN = Pattern.compile("\\$\\{ENV:([A-Za-z_][A-Za-z0-9_]*)}");

    /** OWC_ 配置覆盖前缀。 */
    public static final String ENV_OVERRIDE_PREFIX = "OWC_";

    /**
     * 已用于 OWC 运行时/CLI（而非配置）的 OWC_ 环境变量：不参与配置覆盖，避免误报未知键。
     * 例如发行包 wrapper 导出的 OWC_HOME、CLI 的 OWC_TOKEN/OWC_MGMT_URL、构建脚本的 OWC_JAVA_HOME。
     */
    public static final Set<String> RESERVED_OWC_ENV = Set.of(
            "OWC_HOME", "OWC_JAVA_HOME", "OWC_MAVEN_HOME", "OWC_TOKEN", "OWC_MGMT_URL",
            "OWC_SKIP_ADMIN_HINT", "OWC_CODESIGN_IDENTITY");

    private final ObjectMapper mapper = new ObjectMapper();

    /** 环境变量来源（默认 System.getenv()；测试/嵌入可注入）。OWC_ 覆盖与 ${ENV:NAME} 都从此表取值。 */
    private final Map<String, String> env;

    private volatile Path file;

    private volatile JsonNode root = mapper.createObjectNode();

    private JsonConfigManager(Path file, Map<String, String> env) {
        this.file = file;
        this.env = env;
    }

    /** 创建并加载配置（文件不存在时使用空配置）。 */
    public static JsonConfigManager create(Path file) throws ConfigException {
        return create(file, System.getenv());
    }

    /**
     * 测试/嵌入入口：用给定的环境变量表代替 {@code System.getenv()}（OWC_ 覆盖与 {@code ${ENV:NAME}} 均取该表）。
     */
    public static JsonConfigManager create(Path file, Map<String, String> env) throws ConfigException {
        JsonConfigManager manager = new JsonConfigManager(file, env == null ? Map.of() : env);
        manager.reload();
        return manager;
    }

    @Override
    public ConfigNode load(Path newFile) throws ConfigException {
        this.file = newFile;
        reload();
        return root();
    }

    @Override
    public ConfigNode root() {
        return new JsonConfigNode(root, "");
    }

    @Override
    public void reload() throws ConfigException {
        JsonNode loaded;
        if (file == null || !Files.exists(file)) {
            if (file != null) {
                LOG.info("Config file [{}] not found, using built-in defaults", file);
            }
            loaded = mapper.createObjectNode();
        } else {
            try {
                loaded = mapper.readTree(file.toFile());
            } catch (IOException e) {
                throw new ConfigException("Failed to parse config file [" + file + "]: " + e.getMessage(), e);
            }
            if (loaded == null || !loaded.isObject()) {
                throw new ConfigException("Config file [" + file + "] must contain a JSON object");
            }
            warnUnknownTopKeys((ObjectNode) loaded);
        }
        // 顺序：JSON 解析 → OWC_ 环境变量覆盖 → ${ENV:NAME} 插值。
        // 覆盖先于插值：被 OWC_ 覆盖的文本不再要求原 ${ENV:...} 变量存在；覆盖后的文本仍会走插值。
        applyEnvOverrides((ObjectNode) loaded);
        interpolate(loaded);
        this.root = loaded;
    }

    // ------------------------------------------------------------------
    // OWC_ 环境变量覆盖
    // ------------------------------------------------------------------

    /**
     * 应用 OWC_ 前缀环境变量覆盖（仅覆盖配置树中已存在的标量叶子键；未知路径 fail-fast）。
     *
     * <p>映射规则：</p>
     * <ul>
     *   <li>变量名去掉 {@code OWC_} 前缀，剩余部分按 {@code _} 分段；</li>
     *   <li>对象层：把若干连续分段拼接后与现有键做「忽略大小写 + 去下划线/连字符」匹配
     *       （{@code AUTO_DEPLOY} ↔ {@code autoDeploy}、{@code MAX_TLD_BYTES} ↔ {@code max-tld-bytes}）；</li>
     *   <li>数组层：分段必须为十进制数字下标（{@code CONNECTORS_0_PORT} → {@code connectors[0].port}）；</li>
     *   <li>目标类型由 JSON 原值类型决定：boolean/integer/long/number/string，按类型严格解析；</li>
     *   <li>对象/数组/null 目标不支持（报错）；未知键、越界下标、非法类型值均报错（{@link ConfigException}）；</li>
     *   <li>{@link #RESERVED_OWC_ENV} 中的运行时/CLI 变量与非 {@code OWC_} 前缀变量一律忽略。</li>
     * </ul>
     */
    private void applyEnvOverrides(ObjectNode root) throws ConfigException {
        List<String> names = new ArrayList<>();
        for (String name : env.keySet()) {
            if (name != null && name.startsWith(ENV_OVERRIDE_PREFIX) && !RESERVED_OWC_ENV.contains(name)) {
                names.add(name);
            }
        }
        Collections.sort(names);
        for (String name : names) {
            String raw = env.get(name);
            String remainder = name.substring(ENV_OVERRIDE_PREFIX.length());
            List<String> tokens = tokenize(remainder);
            if (tokens.isEmpty()) {
                throw new ConfigException("Environment variable [" + name + "] has no config key after prefix ["
                        + ENV_OVERRIDE_PREFIX + "]");
            }
            OverrideTarget target = resolveOverride(root, tokens, 0, name, "");
            if (target == null) {
                throw new ConfigException("Unrecognized " + ENV_OVERRIDE_PREFIX + " environment variable [" + name
                        + "]: no existing config key matches [" + String.join(".", tokens)
                        + "] (only existing scalar keys in server.json can be overridden; OWC_ 映射仅覆盖已有键，"
                        + "请检查拼写或先在 server.json 中声明该键)");
            }
            JsonNode replacement = convertEnvValue(name, raw, target.value, target.path);
            target.set(replacement);
        }
    }

    private static List<String> tokenize(String remainder) {
        List<String> tokens = new ArrayList<>();
        for (String part : remainder.split("_")) {
            if (!part.isEmpty()) {
                tokens.add(part);
            }
        }
        return tokens;
    }

    private static String normalizeKey(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '_' || c == '-') {
                continue;
            }
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private static boolean allDigits(String token) {
        if (token.isEmpty()) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            if (!Character.isDigit(token.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static String childPath(String parent, String field) {
        return parent == null || parent.isEmpty() ? field : parent + "." + field;
    }

    private static OverrideTarget resolveOverride(JsonNode node, List<String> tokens, int from, String envName,
                                                  String path) throws ConfigException {
        if (node == null) {
            return null;
        }
        if (node.isArray()) {
            if (from >= tokens.size()) {
                return null;
            }
            String token = tokens.get(from);
            if (!allDigits(token)) {
                return null;
            }
            int index;
            try {
                index = Integer.parseInt(token);
            } catch (NumberFormatException e) {
                throw new ConfigException("Environment variable [" + envName + "] has invalid array index ["
                        + token + "] for [" + (path.isEmpty() ? "config root" : path) + "]");
            }
            ArrayNode array = (ArrayNode) node;
            if (index < 0 || index >= array.size()) {
                throw new ConfigException("Environment variable [" + envName + "] targets array index [" + index
                        + "] of [" + (path.isEmpty() ? "config root" : path) + "] but array size is " + array.size()
                        + " (array elements must already exist)");
            }
            String elementPath = path + "[" + index + "]";
            if (from == tokens.size() - 1) {
                return new OverrideTarget(array, index, array.get(index), elementPath);
            }
            return resolveOverride(array.get(index), tokens, from + 1, envName, elementPath);
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<String> fields = new ArrayList<>();
            object.fieldNames().forEachRemaining(fields::add);
            // 最长匹配优先：先尝试用剩余全部分段匹配一个键，再逐步缩短前缀进入子对象/数组（回溯）。
            for (int end = tokens.size(); end > from; end--) {
                StringBuilder rawCandidate = new StringBuilder();
                for (int i = from; i < end; i++) {
                    rawCandidate.append(tokens.get(i));
                }
                String wanted = normalizeKey(rawCandidate.toString());
                for (String field : fields) {
                    if (!normalizeKey(field).equals(wanted)) {
                        continue;
                    }
                    JsonNode child = object.get(field);
                    String targetPath = childPath(path, field);
                    if (end == tokens.size()) {
                        return new OverrideTarget(object, field, child, targetPath);
                    }
                    if (child != null && (child.isObject() || child.isArray())) {
                        OverrideTarget resolved = resolveOverride(child, tokens, end, envName, targetPath);
                        if (resolved != null) {
                            return resolved;
                        }
                    }
                }
            }
            return null;
        }
        return null;
    }

    /** 按目标节点的 JSON 原值类型解析环境变量值；对象/数组/null 目标不支持。 */
    private static JsonNode convertEnvValue(String envName, String raw, JsonNode original, String path)
            throws ConfigException {
        String where = "Environment variable [" + envName + "] for config [" + path + "]";
        if (original == null || original.isNull()) {
            throw new ConfigException(where + " targets a null value; cannot infer type (only boolean/integer/number/"
                    + "string scalars can be overridden)");
        }
        if (original.isObject() || original.isArray()) {
            throw new ConfigException(where + " targets a " + original.getNodeType().name().toLowerCase(Locale.ROOT)
                    + "; cannot override an object/array (only scalar leaf keys can be overridden)");
        }
        if (original.isBoolean()) {
            String text = raw == null ? "" : raw.trim();
            if ("true".equalsIgnoreCase(text)) {
                return BooleanNode.TRUE;
            }
            if ("false".equalsIgnoreCase(text)) {
                return BooleanNode.FALSE;
            }
            throw new ConfigException(where + " expected boolean (true|false) but was \"" + raw + "\"");
        }
        if (original.isIntegralNumber()) {
            String text = raw == null ? "" : raw.trim();
            try {
                if (original.isInt()) {
                    return IntNode.valueOf(Integer.parseInt(text));
                }
                if (original.isLong()) {
                    return LongNode.valueOf(Long.parseLong(text));
                }
                return BigIntegerNode.valueOf(new BigInteger(text));
            } catch (NumberFormatException e) {
                throw new ConfigException(where + " expected integer but was \"" + raw + "\"");
            }
        }
        if (original.isFloatingPointNumber()) {
            String text = raw == null ? "" : raw.trim();
            try {
                double value = Double.parseDouble(text);
                if (!Double.isFinite(value)) {
                    throw new NumberFormatException("non-finite");
                }
                return DoubleNode.valueOf(value);
            } catch (NumberFormatException e) {
                throw new ConfigException(where + " expected number but was \"" + raw + "\"");
            }
        }
        if (original.isTextual()) {
            return TextNode.valueOf(raw == null ? "" : raw);
        }
        throw new ConfigException(where + " has unsupported target type " + original.getNodeType());
    }

    /** 一次覆盖的落点：对象字段或数组元素。 */
    private static final class OverrideTarget {
        final ObjectNode objectParent;
        final String field;
        final ArrayNode arrayParent;
        final int index;
        final JsonNode value;
        final String path;

        OverrideTarget(ObjectNode objectParent, String field, JsonNode value, String path) {
            this.objectParent = objectParent;
            this.field = field;
            this.arrayParent = null;
            this.index = -1;
            this.value = value;
            this.path = path;
        }

        OverrideTarget(ArrayNode arrayParent, int index, JsonNode value, String path) {
            this.objectParent = null;
            this.field = null;
            this.arrayParent = arrayParent;
            this.index = index;
            this.value = value;
            this.path = path;
        }

        void set(JsonNode replacement) {
            if (objectParent != null) {
                objectParent.set(field, replacement);
            } else {
                arrayParent.set(index, replacement);
            }
        }
    }

    /** 递归执行 ${ENV:NAME} 插值（文本节点）。 */
    private void interpolate(JsonNode node) throws ConfigException {
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            Map<String, String> replacements = new HashMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                JsonNode value = entry.getValue();
                if (value.isTextual()) {
                    String interpolated = interpolateText(value.asText());
                    if (interpolated != null) {
                        replacements.put(entry.getKey(), interpolated);
                    }
                } else {
                    interpolate(value);
                }
            }
            for (Map.Entry<String, String> replacement : replacements.entrySet()) {
                object.put(replacement.getKey(), replacement.getValue());
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                interpolate(element);
            }
        }
    }

    /** 对文本执行环境变量插值；无插值占位符时返回 null。 */
    private String interpolateText(String text) throws ConfigException {
        Matcher matcher = ENV_PATTERN.matcher(text);
        StringBuilder replaced = null;
        int last = 0;
        boolean found = false;
        while (matcher.find()) {
            found = true;
            String envName = matcher.group(1);
            String envValue = env.get(envName);
            if (envValue == null) {
                throw new ConfigException(
                        "Config references environment variable [" + envName + "] which is not set"
                                + (file != null ? " (config file [" + file + "])" : ""));
            }
            if (replaced == null) {
                replaced = new StringBuilder();
            }
            replaced.append(text, last, matcher.start()).append(envValue);
            last = matcher.end();
        }
        if (!found) {
            return null;
        }
        replaced.append(text, last, text.length());
        return replaced.toString();
    }

    private void warnUnknownTopKeys(ObjectNode object) {
        object.fieldNames().forEachRemaining(name -> {
            if (!KNOWN_TOP_KEYS.contains(name)) {
                LOG.warn("Unknown top-level config key [{}] in [{}]; check docs/deployment/configuration.md",
                        name, file);
            }
        });
    }

    /** ConfigNode 的 JsonNode 适配实现。 */
    private static final class JsonConfigNode implements ConfigNode {

        private final JsonNode node;
        private final String path;

        private JsonConfigNode(JsonNode node, String path) {
            this.node = node;
            this.path = path;
        }

        @Override
        public String path() {
            return path;
        }

        @Override
        public boolean exists(String path) {
            return resolve(path) != null;
        }

        @Override
        public String text(String path, String def) throws ConfigException {
            JsonNode n = resolve(path);
            if (n == null || n.isNull()) {
                return def;
            }
            if (n.isTextual()) {
                return n.asText();
            }
            throw new ConfigException("Config [" + fullPath(path) + "] expected text but was " + n.getNodeType());
        }

        @Override
        public int number(String path, int def) throws ConfigException {
            JsonNode n = resolve(path);
            if (n == null || n.isNull()) {
                return def;
            }
            if (n.isIntegralNumber()) {
                return n.asInt();
            }
            if (n.isTextual()) {
                try {
                    return Integer.parseInt(n.asText().trim());
                } catch (NumberFormatException e) {
                    throw new ConfigException(
                            "Config [" + fullPath(path) + "] expected integer but was \"" + n.asText() + "\"", e);
                }
            }
            throw new ConfigException("Config [" + fullPath(path) + "] expected integer but was " + n.getNodeType());
        }

        @Override
        public long longNumber(String path, long def) throws ConfigException {
            JsonNode n = resolve(path);
            if (n == null || n.isNull()) {
                return def;
            }
            if (n.isIntegralNumber()) {
                return n.asLong();
            }
            if (n.isTextual()) {
                try {
                    return Long.parseLong(n.asText().trim());
                } catch (NumberFormatException e) {
                    throw new ConfigException(
                            "Config [" + fullPath(path) + "] expected long but was \"" + n.asText() + "\"", e);
                }
            }
            throw new ConfigException("Config [" + fullPath(path) + "] expected long but was " + n.getNodeType());
        }

        @Override
        public boolean flag(String path, boolean def) throws ConfigException {
            JsonNode n = resolve(path);
            if (n == null || n.isNull()) {
                return def;
            }
            if (n.isBoolean()) {
                return n.asBoolean();
            }
            if (n.isTextual()) {
                String text = n.asText().trim();
                if ("true".equalsIgnoreCase(text)) {
                    return true;
                }
                if ("false".equalsIgnoreCase(text)) {
                    return false;
                }
                throw new ConfigException(
                        "Config [" + fullPath(path) + "] expected boolean but was \"" + n.asText() + "\"");
            }
            throw new ConfigException("Config [" + fullPath(path) + "] expected boolean but was " + n.getNodeType());
        }

        @Override
        public double doubleNumber(String path, double def) throws ConfigException {
            JsonNode n = resolve(path);
            if (n == null || n.isNull()) {
                return def;
            }
            if (n.isNumber()) {
                return n.asDouble();
            }
            if (n.isTextual()) {
                try {
                    return Double.parseDouble(n.asText().trim());
                } catch (NumberFormatException e) {
                    throw new ConfigException(
                            "Config [" + fullPath(path) + "] expected number but was \"" + n.asText() + "\"", e);
                }
            }
            throw new ConfigException("Config [" + fullPath(path) + "] expected number but was " + n.getNodeType());
        }

        @Override
        public ConfigNode child(String path) {
            JsonNode n = resolve(path);
            if (n != null && n.isObject()) {
                return new JsonConfigNode(n, fullPath(path));
            }
            return new JsonConfigNode(JsonNodeFactory.instance.objectNode(), fullPath(path));
        }

        @Override
        public List<ConfigNode> children(String path) {
            List<ConfigNode> result = new ArrayList<>();
            JsonNode n = resolve(path);
            if (n != null && n.isArray()) {
                int index = 0;
                for (JsonNode element : n) {
                    result.add(new JsonConfigNode(element, fullPath(path) + "[" + index++ + "]"));
                }
            }
            return result;
        }

        private JsonNode resolve(String path) {
            if (path == null || path.isEmpty()) {
                return node;
            }
            JsonNode current = node;
            for (String segment : path.split("\\.")) {
                if (segment.isEmpty() || current == null || !current.isObject()) {
                    return null;
                }
                current = current.get(segment);
            }
            return current;
        }

        private String fullPath(String child) {
            if (path == null || path.isEmpty()) {
                return child;
            }
            return child == null || child.isEmpty() ? path : path + "." + child;
        }
    }
}
