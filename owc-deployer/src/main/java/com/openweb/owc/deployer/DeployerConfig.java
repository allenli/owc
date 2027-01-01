package com.openweb.owc.deployer;

import com.openweb.owc.jsp.JspOptions;

/**
 * 部署器配置（安全默认：自动部署开、解压 WAR、限制解压总量）。
 */
public final class DeployerConfig {

    /**
     * 默认 WAR/扫描条目上限：200,000（与 {@code JarScanner.DEFAULT_MAX_ENTRIES} 对齐）。
     * 2026-12-28：LegacyApp 8.5.7.2 等大型遗留 WAR 外层 + 嵌套 jar 条目约 9.3 万、注解/WebSocket 扫描类约 6 万；
     * 旧的 20,000（WarExtractor 解压默认）会直接拒绝此类应用。zip bomb 防护仍由条目数 + 总字节双上限约束。
     */
    public static final int DEFAULT_MAX_ENTRIES = 200_000;

    /**
     * 默认解压/扫描总字节上限：1 GiB（旧值 512 MiB）。LegacyApp 8.5.7.2：外层 312 MB + 嵌套 jar 条目 293 MB ≈ 605 MB。
     */
    public static final long DEFAULT_MAX_EXTRACTED_BYTES = 1024L * 1024 * 1024;

    private final boolean autoDeploy;
    /** 显式 reloadable 覆盖；null = 未配置，effective 值跟随 autoDeploy（见 {@link #reloadable()}）。 */
    private final Boolean reloadableOverride;
    private final boolean unpackWars;
    private final long scanIntervalMs;
    private final long maxExtractedBytes;
    private final int maxEntries;
    private final boolean jspAutoRegister;
    private final boolean jspDevelopment;
    private final JspOptions jspOptions;

    private DeployerConfig(Builder b) {
        this.autoDeploy = b.autoDeploy;
        this.reloadableOverride = b.reloadable;
        this.unpackWars = b.unpackWars;
        this.scanIntervalMs = b.scanIntervalMs;
        this.maxExtractedBytes = b.maxExtractedBytes;
        this.maxEntries = b.maxEntries;
        this.jspAutoRegister = b.jspAutoRegister;
        this.jspOptions = b.jspOptions != null ? b.jspOptions
                : JspOptions.builder().development(b.jspDevelopment).build();
        this.jspDevelopment = this.jspOptions.development();
    }

    public boolean autoDeploy() {
        return autoDeploy;
    }

    /**
     * 目录（exploded）应用文件变更热更新开关（Tomcat Context {@code reloadable} 对应语义）。
     * 未显式配置时跟随 {@link #autoDeploy()}（兼容 0.9.0 既有行为：autoDeploy=true 时目录变更自动 reload）；
     * 显式 {@code host.reloadable=true/false} 后与 autoDeploy 独立生效。仅对目录的 reload-sensitive 文件
     * （WEB-INF/classes、WEB-INF/lib、web.xml/web-fragment.xml；以及非 JSP 开发模式时的 JSP/TLD）触发 reload。
     */
    public boolean reloadable() {
        return reloadableOverride != null ? reloadableOverride : autoDeploy;
    }

    /** reloadable 是否为显式配置（false = 未配置，当前 effective 值跟随 autoDeploy）。 */
    public boolean reloadableExplicit() {
        return reloadableOverride != null;
    }

    public boolean unpackWars() {
        return unpackWars;
    }

    public long scanIntervalMs() {
        return scanIntervalMs;
    }

    public long maxExtractedBytes() {
        return maxExtractedBytes;
    }

    public int maxEntries() {
        return maxEntries;
    }

    /** 部署时自动注册 JSP Servlet（*.jsp 映射；web.xml 已声明 *.jsp 映射时让位）。默认 true。 */
    public boolean jspAutoRegister() {
        return jspAutoRegister;
    }

    /** JSP 开发模式（源文件变化自动重编译）。默认 false。 */
    public boolean jspDevelopment() {
        return jspDevelopment;
    }

    /** JSP 引擎完整配置（taglib/EL/限额；由 {@code jsp.*} 读取）。 */
    public JspOptions jspOptions() {
        return jspOptions;
    }

    /** 返回覆盖了 JSP 相关开关的副本（其余字段保持不变）。 */
    public DeployerConfig withJsp(boolean autoRegister, boolean development) {
        return copyBuilder().jspAutoRegister(autoRegister).jspDevelopment(development).jspOptions(null).build();
    }

    /** 返回覆盖 JSP 开关 + JSP 引擎配置（taglib/EL/限额）的副本（其余字段保持不变）。 */
    public DeployerConfig withJsp(boolean autoRegister, JspOptions options) {
        return copyBuilder().jspAutoRegister(autoRegister).jspOptions(options).build();
    }

    /**
     * 返回覆盖自动部署开关与轮询间隔的副本（读取 {@code server.json} 的 {@code host.autoDeploy} /
     * {@code host.deployCheckIntervalSec}）；其余字段（JSP / WAR 限制）保持不变。
     */
    public DeployerConfig withHost(boolean autoDeploy, long scanIntervalMs) {
        return copyBuilder().autoDeploy(autoDeploy).scanIntervalMs(scanIntervalMs).build();
    }

    /** 返回显式覆盖 reloadable 开关的副本（其余字段保持不变）。 */
    public DeployerConfig withReloadable(boolean reloadable) {
        return copyBuilder().reloadable(reloadable).build();
    }

    /** 复制全部字段（保留显式 reloadable 覆盖，未显式时不写入覆盖）。 */
    private Builder copyBuilder() {
        Builder b = builder()
                .autoDeploy(autoDeploy).unpackWars(unpackWars).scanIntervalMs(scanIntervalMs)
                .maxExtractedBytes(maxExtractedBytes).maxEntries(maxEntries)
                .jspAutoRegister(jspAutoRegister).jspDevelopment(jspDevelopment).jspOptions(jspOptions);
        if (reloadableOverride != null) {
            b.reloadable(reloadableOverride);
        }
        return b;
    }

    public static DeployerConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private boolean autoDeploy = true;
        private Boolean reloadable;
        private boolean unpackWars = true;
        private long scanIntervalMs = 10_000L;
        private long maxExtractedBytes = DEFAULT_MAX_EXTRACTED_BYTES;
        private int maxEntries = DEFAULT_MAX_ENTRIES;
        private boolean jspAutoRegister = true;
        private boolean jspDevelopment = false;
        private JspOptions jspOptions;

        public Builder autoDeploy(boolean autoDeploy) {
            this.autoDeploy = autoDeploy;
            return this;
        }

        /** 显式配置目录热更新开关；不调用则缺省跟随 autoDeploy。 */
        public Builder reloadable(boolean reloadable) {
            this.reloadable = reloadable;
            return this;
        }

        public Builder unpackWars(boolean unpackWars) {
            this.unpackWars = unpackWars;
            return this;
        }

        public Builder scanIntervalMs(long scanIntervalMs) {
            this.scanIntervalMs = scanIntervalMs;
            return this;
        }

        public Builder maxExtractedBytes(long maxExtractedBytes) {
            this.maxExtractedBytes = maxExtractedBytes;
            return this;
        }

        public Builder maxEntries(int maxEntries) {
            this.maxEntries = maxEntries;
            return this;
        }

        public Builder jspAutoRegister(boolean jspAutoRegister) {
            this.jspAutoRegister = jspAutoRegister;
            return this;
        }

        public Builder jspDevelopment(boolean jspDevelopment) {
            this.jspDevelopment = jspDevelopment;
            return this;
        }

        public Builder jspOptions(JspOptions jspOptions) {
            this.jspOptions = jspOptions;
            return this;
        }

        public DeployerConfig build() {
            return new DeployerConfig(this);
        }
    }
}
