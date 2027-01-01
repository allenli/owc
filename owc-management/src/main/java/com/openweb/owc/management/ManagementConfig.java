package com.openweb.owc.management;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.openweb.owc.core.config.ConfigException;
import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.security.TlsConfig;

/**
 * 管理面配置（来自 server.json 的 management.*）。
 *
 * <p>默认：bind=127.0.0.1、port=9080、auth=token、rateLimitPerSec=10、audit=true、usersFile=conf/mgmt-users。
 * 仅当显式配置了 {@code management.port} 或 {@code management.enabled=true}（或 builder 覆盖）时启用。</p>
 */
public final class ManagementConfig {

    private final boolean enabled;
    private final String bind;
    private final int port;
    private final String authMode;
    private final int rateLimitPerSec;
    private final boolean auditEnabled;
    private final String usersFile;
    /** 显式允许管理连接器非回环绑定（必须同时配置 management.tls；默认 false）。 */
    private final boolean allowRemote;
    /** 管理连接器 TLS（仅 management.tls.keyStore 存在时启用）。 */
    private final TlsConfig tls;

    private ManagementConfig(Builder b) {
        this.enabled = b.enabled;
        this.bind = b.bind;
        this.port = b.port;
        this.authMode = b.authMode;
        this.rateLimitPerSec = b.rateLimitPerSec;
        this.auditEnabled = b.auditEnabled;
        this.usersFile = b.usersFile;
        this.allowRemote = b.allowRemote;
        this.tls = b.tls;
    }

    public static ManagementConfig from(ConfigNode root, Path baseDir) throws ConfigException {
        ConfigNode m = root.child("management");
        Builder b = builder();
        b.bind(m.text("bind", "127.0.0.1"));
        b.port(m.number("port", 9080));
        b.enabled(m.flag("enabled", root.exists("management.port")));
        b.authMode(m.text("auth", "token"));
        b.rateLimitPerSec(m.number("rateLimitPerSec", 10));
        b.auditEnabled(m.flag("audit", true));
        b.usersFile(m.text("usersFile", "conf/mgmt-users"));
        b.allowRemote(m.flag("allowRemote", false));
        ConfigNode tlsNode = m.child("tls");
        String keyStore = tlsNode.text("keyStore", null);
        String trustStore = tlsNode.text("trustStore", null);
        String clientAuth = tlsNode.text("clientAuth", "none");
        boolean wantsTls = (keyStore != null && !keyStore.isBlank())
                || (trustStore != null && !trustStore.isBlank())
                || (clientAuth != null && !"none".equalsIgnoreCase(clientAuth.trim()));
        if (wantsTls) {
            Path path = keyStore == null || keyStore.isBlank() ? null : Path.of(keyStore);
            if (path != null && !path.isAbsolute() && baseDir != null) {
                path = baseDir.resolve(path);
            }
            Path trustPath = trustStore == null || trustStore.isBlank() ? null : Path.of(trustStore);
            if (trustPath != null && !trustPath.isAbsolute() && baseDir != null) {
                trustPath = baseDir.resolve(trustPath);
            }
            TlsConfig.Builder tb = TlsConfig.builder()
                    .keyStorePath(path == null ? null : path.toString())
                    .keyStoreType(tlsNode.text("keyStoreType", "PKCS12"))
                    .keyStorePassword(tlsNode.text("keyStorePassword", null))
                    .keyPassword(blankToNull(tlsNode.text("keyPassword", null)))
                    .hsts(tlsNode.flag("hsts", false))
                    .trustStorePath(trustPath == null ? null : trustPath.toString())
                    .trustStoreType(tlsNode.text("trustStoreType", "PKCS12"))
                    .trustStorePassword(tlsNode.text("trustStorePassword", null))
                    .clientAuth(clientAuth);
            List<String> protocols = new ArrayList<>();
            for (ConfigNode p : tlsNode.children("protocols")) {
                String t = p.text("", null);
                if (t != null && !t.isBlank()) {
                    protocols.add(t);
                }
            }
            List<String> ciphers = new ArrayList<>();
            for (ConfigNode c : tlsNode.children("cipherSuites")) {
                String t = c.text("", null);
                if (t != null && !t.isBlank()) {
                    ciphers.add(t);
                }
            }
            if (!protocols.isEmpty()) {
                tb.protocols(protocols);
            }
            if (!ciphers.isEmpty()) {
                tb.cipherSuites(ciphers);
            }
            b.tls(tb.build());
        }
        return b.build();
    }

    /** keyPassword 为 null/空串/纯空白时归一为 null（回退 keyStorePassword）；非空口令不 trim。 */
    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public boolean enabled() {
        return enabled;
    }

    public String bind() {
        return bind;
    }

    public int port() {
        return port;
    }

    public String authMode() {
        return authMode;
    }

    public int rateLimitPerSec() {
        return rateLimitPerSec;
    }

    public boolean auditEnabled() {
        return auditEnabled;
    }

    public String usersFile() {
        return usersFile;
    }

    public Path resolveUsersFile(Path baseDir) {
        Path p = Path.of(usersFile);
        if (p.isAbsolute() || baseDir == null) {
            return p;
        }
        return baseDir.resolve(p);
    }

    /** 是否显式允许管理连接器非回环绑定（默认 false；必须同时有 TLS）。 */
    public boolean allowRemote() {
        return allowRemote;
    }

    /** 管理连接器 TLS 配置（未配置返回 null）。 */
    public TlsConfig tls() {
        return tls;
    }

    public boolean tlsEnabled() {
        return tls != null && tls.enabled();
    }

    public ManagementConfig withEnabled(boolean enabled) {
        Builder b = builder();
        b.enabled = enabled;
        b.bind = bind;
        b.port = port;
        b.authMode = authMode;
        b.rateLimitPerSec = rateLimitPerSec;
        b.auditEnabled = auditEnabled;
        b.usersFile = usersFile;
        b.allowRemote = allowRemote;
        b.tls = tls;
        return b.build();
    }

    public ManagementConfig withPort(int port) {
        Builder b = builder();
        b.enabled = enabled;
        b.bind = bind;
        b.port = port;
        b.authMode = authMode;
        b.rateLimitPerSec = rateLimitPerSec;
        b.auditEnabled = auditEnabled;
        b.usersFile = usersFile;
        b.allowRemote = allowRemote;
        b.tls = tls;
        return b.build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private boolean enabled = true;
        private String bind = "127.0.0.1";
        private int port = 9080;
        private String authMode = "token";
        private int rateLimitPerSec = 10;
        private boolean auditEnabled = true;
        private String usersFile = "conf/mgmt-users";
        private boolean allowRemote;
        private TlsConfig tls;

        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder bind(String bind) {
            this.bind = bind;
            return this;
        }

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder authMode(String authMode) {
            this.authMode = authMode;
            return this;
        }

        public Builder rateLimitPerSec(int rateLimitPerSec) {
            this.rateLimitPerSec = rateLimitPerSec;
            return this;
        }

        public Builder auditEnabled(boolean auditEnabled) {
            this.auditEnabled = auditEnabled;
            return this;
        }

        public Builder usersFile(String usersFile) {
            this.usersFile = usersFile;
            return this;
        }

        public Builder allowRemote(boolean allowRemote) {
            this.allowRemote = allowRemote;
            return this;
        }

        public Builder tls(TlsConfig tls) {
            this.tls = tls;
            return this;
        }

        public ManagementConfig build() {
            return new ManagementConfig(this);
        }
    }
}
