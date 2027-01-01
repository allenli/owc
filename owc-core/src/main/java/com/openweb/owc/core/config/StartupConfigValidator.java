package com.openweb.owc.core.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 启动期配置约束校验（OWC-CONFIG2 P0）：{@code OwcServer} 与 {@code owc check} 共用的唯一实现。
 *
 * <p>只校验「启动读取时会 fail-fast」的约束；不读取/不创建任何运行期资源（JDBC 连接、keystore 文件等
 * 仍由启动/安全检查各自处理）。逐项调用与启动路径相同的 {@link ConfigNode} 访问器，错误文案保持
 * 既有启动消息（测试依赖），类型不匹配/约束越界都收集为 {@link Violation}，由调用方决定抛错或映射为
 * {@code owc check} 的 ERROR 项。</p>
 *
 * <p>默认值使用与 {@code ConnectorConfig} / {@code DeployerConfig} / {@code OwcServer} 一致的常量；
 * {@code owc-core} 不依赖其它 OWC 模块（依赖白名单），故此处的数值为跨模块契约，变更时需同步。
 * 各字段语义见 {@code docs/deployment/configuration.md} 与 {@code docs/security/security-checklist.md}。</p>
 */
public final class StartupConfigValidator {

    /** 与 ConnectorConfig.DEFAULT_MAX_THREADS 对齐。 */
    private static final int DEFAULT_MAX_THREADS = 128;
    private static final int DEFAULT_MAX_CONNECTIONS = 8192;
    private static final long DEFAULT_MAX_REQUEST_BODY_SIZE = 10L * 1024 * 1024;
    private static final int DEFAULT_MAX_HEADER_SIZE = 16384;
    private static final int DEFAULT_MAX_REQUEST_LINE_SIZE = 8192;
    private static final int DEFAULT_DEPLOY_CHECK_INTERVAL_SEC = 10;
    private static final int DEFAULT_MAX_ENTRIES = 200_000;
    private static final long DEFAULT_MAX_EXTRACTED_BYTES = 1024L * 1024 * 1024;
    private static final String DEFAULT_SERVER_NAME = "OpenWeb Container";
    private static final String DEFAULT_HOST_NAME = "localhost";
    private static final String DEFAULT_COOKIE_NAME = "JSESSIONID";

    private StartupConfigValidator() {
    }

    /** 单条启动期约束违规：{@code field} 用于映射到 {@code owc check} 检查项，{@code message} 为可读错误。 */
    public record Violation(String field, String message) {
    }

    private interface Check {
        void run() throws ConfigException;
    }

    /**
     * 校验启动期约束；返回全部违规（按启动读取顺序）。空列表表示全部通过。
     *
     * @param root 配置根（缺失键使用默认值；不得为 null）
     */
    public static List<Violation> validate(ConfigNode root) {
        List<Violation> out = new ArrayList<>();

        // ---- limits.* / server.shutdownGracePeriodSec（H-09） ----
        check(out, "limits.maxThreads", () -> {
            int v = root.number("limits.maxThreads", DEFAULT_MAX_THREADS);
            if (v < 1) {
                throw new ConfigException("limits.maxThreads must be >= 1, got " + v);
            }
        });
        check(out, "limits.maxConnections", () -> {
            int v = root.number("limits.maxConnections", DEFAULT_MAX_CONNECTIONS);
            if (v < 1) {
                throw new ConfigException("limits.maxConnections must be >= 1, got " + v);
            }
        });
        check(out, "limits.maxRequestBodySize", () -> {
            long v = root.longNumber("limits.maxRequestBodySize", DEFAULT_MAX_REQUEST_BODY_SIZE);
            if (v < 0) {
                throw new ConfigException("limits.maxRequestBodySize must be >= 0, got " + v);
            }
        });
        check(out, "server.shutdownGracePeriodSec", () -> {
            int v = root.number("server.shutdownGracePeriodSec", 30);
            if (v < 0) {
                throw new ConfigException("server.shutdownGracePeriodSec must be >= 0, got " + v);
            }
        });
        check(out, "limits.maxHeaderSize", () -> {
            int v = root.number("limits.maxHeaderSize", DEFAULT_MAX_HEADER_SIZE);
            if (v < 64) {
                throw new ConfigException("limits.maxHeaderSize must be >= 64, got " + v);
            }
        });
        check(out, "limits.maxRequestLineSize", () -> {
            int v = root.number("limits.maxRequestLineSize", DEFAULT_MAX_REQUEST_LINE_SIZE);
            if (v < 64) {
                throw new ConfigException("limits.maxRequestLineSize must be >= 64, got " + v);
            }
        });

        // ---- host.{unpackWars,maxEntries,maxExtractedBytes,deployCheckIntervalSec}（D-06） ----
        ConfigNode hostCfg = root.child("host");
        check(out, "host.unpackWars", () -> {
            if (hostCfg.exists("unpackWars")) {
                hostCfg.flag("unpackWars", true);
            }
        });
        check(out, "host.maxEntries", () -> {
            if (hostCfg.exists("maxEntries")) {
                int v = hostCfg.number("maxEntries", DEFAULT_MAX_ENTRIES);
                if (v < 1) {
                    throw new ConfigException("host.maxEntries must be >= 1, got " + v);
                }
            }
        });
        check(out, "host.maxExtractedBytes", () -> {
            if (hostCfg.exists("maxExtractedBytes")) {
                long v = hostCfg.longNumber("maxExtractedBytes", DEFAULT_MAX_EXTRACTED_BYTES);
                if (v < 1) {
                    throw new ConfigException("host.maxExtractedBytes must be >= 1, got " + v);
                }
            }
        });
        check(out, "host.deployCheckIntervalSec", () -> {
            if (hostCfg.exists("deployCheckIntervalSec")) {
                int v = hostCfg.number("deployCheckIntervalSec", DEFAULT_DEPLOY_CHECK_INTERVAL_SEC);
                if (v < 1 || v > 3600) {
                    throw new ConfigException("host.deployCheckIntervalSec must be 1..3600, got " + v);
                }
            }
        });

        // ---- session.persistence / session.jdbc.url（S-05） ----
        String[] persistenceHolder = new String[1];
        check(out, "session.persistence", () -> {
            String v = root.text("session.persistence", "memory").trim();
            if (!"memory".equalsIgnoreCase(v) && !"file".equalsIgnoreCase(v) && !"jdbc".equalsIgnoreCase(v)) {
                throw new ConfigException("session.persistence must be one of memory|file|jdbc, got \"" + v + "\"");
            }
            persistenceHolder[0] = v;
        });
        if (persistenceHolder[0] != null && "jdbc".equalsIgnoreCase(persistenceHolder[0])) {
            check(out, "session.jdbc.url", () -> {
                String jdbcUrl = root.text("session.jdbc.url", "").trim();
                if (jdbcUrl.isEmpty()) {
                    throw new ConfigException("session.jdbc.url is required when session.persistence=jdbc "
                            + "(e.g. jdbc:h2:file:./work/sessions, jdbc:postgresql://host:5432/owc, "
                            + "jdbc:mysql://host:3306/owc)");
                }
            });
        }

        // ---- session.* 默认值（S-06） ----
        check(out, "session.timeoutMin", () -> {
            int v = root.number("session.timeoutMin", 30);
            if (v < 1 || v > 1440) {
                throw new ConfigException("session.timeoutMin must be 1..1440, got " + v);
            }
        });
        check(out, "session.cookieName", () -> {
            String v = root.text("session.cookieName", DEFAULT_COOKIE_NAME).trim();
            if (v.isEmpty() || v.length() > 128) {
                throw new ConfigException("session.cookieName must be 1..128 characters");
            }
            for (int i = 0; i < v.length(); i++) {
                char c = v.charAt(i);
                if (c <= 0x20 || c >= 0x7f || "()<>@,;:\\\"/[]?={}".indexOf(c) >= 0) {
                    throw new ConfigException("session.cookieName contains illegal cookie-name character: " + c);
                }
            }
        });
        check(out, "session.sameSite", () -> {
            String raw = root.text("session.sameSite", "Lax").trim();
            switch (raw.toLowerCase(Locale.ROOT)) {
                case "lax", "strict", "none" -> { }
                default -> throw new ConfigException("session.sameSite must be one of Lax|Strict|None, got \""
                        + raw + "\"");
            }
        });
        check(out, "session.maxSessionsPerContext", () -> {
            int v = root.number("session.maxSessionsPerContext", 10000);
            if (v < 1) {
                throw new ConfigException("session.maxSessionsPerContext must be >= 1, got " + v);
            }
        });

        // ---- server.name / host.name / engine.defaultHost（H-10） ----
        check(out, "server.name", () -> {
            String v = root.text("server.name", DEFAULT_SERVER_NAME).trim();
            if (v.isEmpty() || v.length() > 128) {
                throw new ConfigException("server.name must be 1..128 characters");
            }
            for (int i = 0; i < v.length(); i++) {
                char c = v.charAt(i);
                if (c < 0x20 || c == 0x7f) {
                    throw new ConfigException("server.name contains control character");
                }
            }
        });
        check(out, "host.name", () -> {
            ConfigNode host = root.child("host");
            ConfigNode engine = root.child("engine");
            String configuredHost = host.text("name", null);
            String configuredDefaultHost = engine.text("defaultHost", null);
            if (configuredHost == null) {
                configuredHost = configuredDefaultHost != null ? configuredDefaultHost : DEFAULT_HOST_NAME;
            }
            if (configuredDefaultHost == null) {
                configuredDefaultHost = configuredHost;
            }
            configuredHost = configuredHost.trim();
            configuredDefaultHost = configuredDefaultHost.trim();
            if (configuredHost.isEmpty() || configuredHost.length() > 253
                    || !configuredHost.equals(configuredDefaultHost)) {
                throw new ConfigException("host.name / engine.defaultHost must be equal non-empty host names"
                        + " (single-host engine): host.name=\"" + configuredHost + "\", engine.defaultHost=\""
                        + configuredDefaultHost + "\"");
            }
        });

        // ---- management.auth：仅 Bearer token（D1；M-02 单独报告，但启动必须同样 fail-fast） ----
        check(out, "management.auth", () -> {
            String raw = root.text("management.auth", "token").trim();
            if (!"token".equalsIgnoreCase(raw)) {
                throw new ConfigException("management.auth must be \"token\" (only Bearer token authentication"
                        + " is supported), got \"" + raw + "\"");
            }
        });

        return out;
    }

    private static void check(List<Violation> out, String field, Check check) {
        try {
            check.run();
        } catch (ConfigException e) {
            out.add(new Violation(field, e.getMessage()));
        }
    }
}
