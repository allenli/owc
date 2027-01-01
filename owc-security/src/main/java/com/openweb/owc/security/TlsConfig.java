package com.openweb.owc.security;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * TLS 连接器配置（keystore、协议版本、密码套件、HSTS）。
 */
public final class TlsConfig {

    private final boolean enabled;
    private final String keyStorePath;
    private final String keyStoreType;
    private final String keyStorePassword;
    private final String keyPassword;
    private final List<String> protocols;
    private final List<String> cipherSuites;
    private final boolean hsts;
    /** mTLS（2026-12-25）：信任库（客户端证书校验）/ 客户端证书要求（none|want|need）。 */
    private final String trustStorePath;
    private final String trustStoreType;
    private final String trustStorePassword;
    private final String clientAuth;
    /** SNI 多证书（2026-12-26）：按主机名选择 keyStore；默认证书仍为 keyStore。 */
    private final List<TlsSniConfig> sni;

    private TlsConfig(Builder b) {
        this.enabled = b.enabled;
        this.keyStorePath = b.keyStorePath;
        this.keyStoreType = b.keyStoreType;
        this.keyStorePassword = b.keyStorePassword;
        this.keyPassword = b.keyPassword;
        this.protocols = List.copyOf(b.protocols);
        this.cipherSuites = List.copyOf(b.cipherSuites);
        this.hsts = b.hsts;
        this.trustStorePath = b.trustStorePath;
        this.trustStoreType = b.trustStoreType == null || b.trustStoreType.isBlank()
                ? "PKCS12" : b.trustStoreType;
        this.trustStorePassword = b.trustStorePassword;
        this.clientAuth = b.clientAuth == null || b.clientAuth.isBlank()
                ? CLIENT_AUTH_NONE : b.clientAuth.trim().toLowerCase(Locale.ROOT);
        this.sni = List.copyOf(b.sni);
    }

    /** 客户端证书要求：不请求（默认）。 */
    public static final String CLIENT_AUTH_NONE = "none";
    /** 客户端证书要求：请求但非强制（提供了则校验）。 */
    public static final String CLIENT_AUTH_WANT = "want";
    /** 客户端证书要求：强制（TLS 握手要求受信客户端证书）。 */
    public static final String CLIENT_AUTH_NEED = "need";

    public boolean enabled() {
        return enabled;
    }

    public String keyStorePath() {
        return keyStorePath;
    }

    public String keyStoreType() {
        return keyStoreType;
    }

    public String keyStorePassword() {
        return keyStorePassword;
    }

    /** 私钥口令；未单独配置（null/空串/纯空白）时回退为 keystore 口令。 */
    public String keyPassword() {
        return keyPassword == null || keyPassword.isBlank() ? keyStorePassword : keyPassword;
    }

    public List<String> protocols() {
        return protocols;
    }

    public List<String> cipherSuites() {
        return cipherSuites;
    }

    public boolean hsts() {
        return hsts;
    }

    /** mTLS 信任库路径（校验客户端证书；未配置 → null）。 */
    public String trustStorePath() {
        return trustStorePath;
    }

    public String trustStoreType() {
        return trustStoreType;
    }

    public String trustStorePassword() {
        return trustStorePassword;
    }

    /** 客户端证书要求：none（默认）/ want / need。 */
    public String clientAuth() {
        return clientAuth;
    }

    public boolean clientAuthEnabled() {
        return !CLIENT_AUTH_NONE.equals(clientAuth);
    }

    /** SNI 多证书条目（未配置 → 空列表；默认证书仍为 keyStore）。 */
    public List<TlsSniConfig> sni() {
        return sni;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private boolean enabled = true;
        private String keyStorePath;
        private String keyStoreType = "PKCS12";
        private String keyStorePassword;
        private String keyPassword;
        private List<String> protocols = new ArrayList<>(List.of("TLSv1.3", "TLSv1.2"));
        private List<String> cipherSuites = new ArrayList<>();
        private boolean hsts;
        private String trustStorePath;
        private String trustStoreType = "PKCS12";
        private String trustStorePassword;
        private String clientAuth = CLIENT_AUTH_NONE;
        private List<TlsSniConfig> sni = new ArrayList<>();

        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder keyStorePath(String keyStorePath) {
            this.keyStorePath = keyStorePath;
            return this;
        }

        public Builder keyStoreType(String keyStoreType) {
            this.keyStoreType = keyStoreType;
            return this;
        }

        public Builder keyStorePassword(String keyStorePassword) {
            this.keyStorePassword = keyStorePassword;
            return this;
        }

        public Builder keyPassword(String keyPassword) {
            this.keyPassword = keyPassword;
            return this;
        }

        public Builder protocols(List<String> protocols) {
            this.protocols = protocols == null ? new ArrayList<>() : new ArrayList<>(protocols);
            return this;
        }

        public Builder cipherSuites(List<String> cipherSuites) {
            this.cipherSuites = cipherSuites == null ? new ArrayList<>() : new ArrayList<>(cipherSuites);
            return this;
        }

        public Builder hsts(boolean hsts) {
            this.hsts = hsts;
            return this;
        }

        public Builder trustStorePath(String trustStorePath) {
            this.trustStorePath = trustStorePath;
            return this;
        }

        public Builder trustStoreType(String trustStoreType) {
            this.trustStoreType = trustStoreType;
            return this;
        }

        public Builder trustStorePassword(String trustStorePassword) {
            this.trustStorePassword = trustStorePassword;
            return this;
        }

        public Builder clientAuth(String clientAuth) {
            this.clientAuth = clientAuth;
            return this;
        }

        public Builder sni(List<TlsSniConfig> sni) {
            this.sni = sni == null ? new ArrayList<>() : new ArrayList<>(sni);
            return this;
        }

        public TlsConfig build() {
            return new TlsConfig(this);
        }
    }
}
