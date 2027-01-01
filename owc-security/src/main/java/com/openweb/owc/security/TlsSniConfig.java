package com.openweb.owc.security;

import java.util.Locale;

/**
 * TLS SNI 单条证书配置：主机名 → 独立 keyStore（2026-12-26，多证书）。
 *
 * <p>主机名匹配规则：大小写不敏感、精确匹配；可选最左标签通配符 {@code *.example.com}，
 * 仅匹配一级子域（{@code a.example.com} 匹配；{@code example.com} / {@code a.b.example.com} 不匹配）。
 * 未匹配到任何 SNI 条目（或客户端未发送 SNI）时回退到 {@code tls.keyStore} 默认证书。</p>
 */
public final class TlsSniConfig {

    private final String host;
    private final boolean wildcard;
    private final String keyStorePath;
    private final String keyStoreType;
    private final String keyStorePassword;
    private final String keyPassword;

    private TlsSniConfig(Builder b) {
        this.host = normalizeAndValidateHost(b.host);
        this.wildcard = this.host.startsWith("*.");
        this.keyStorePath = b.keyStorePath;
        this.keyStoreType = b.keyStoreType == null || b.keyStoreType.isBlank() ? "PKCS12" : b.keyStoreType;
        this.keyStorePassword = b.keyStorePassword;
        this.keyPassword = b.keyPassword;
    }

    /** 规范化后的主机名（小写、去末尾点；通配符条目形如 {@code *.example.com}）。 */
    public String host() {
        return host;
    }

    /** 是否最左标签通配符条目。 */
    public boolean wildcard() {
        return wildcard;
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

    /** 私钥口令；未单独配置（null/空串/纯空白）时回退为该条目 keyStore 口令。 */
    public String keyPassword() {
        return keyPassword == null || keyPassword.isBlank() ? keyStorePassword : keyPassword;
    }

    /**
     * 校验并规范化 SNI 主机名：仅允许 ASCII LDH 标签（1..63 字符，不以连字符开头/结尾），
     * 总长 ≤ 253；拒绝 IP 字面量；通配符仅允许最左标签 {@code *.} 且后缀至少两级。
     * 非 ASCII 主机名需使用 punycode（A-label，{@code xn--...}）配置。
     */
    public static String normalizeAndValidateHost(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("TLS sni 条目缺少 host");
        }
        String h = raw.trim().toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        boolean wildcard = h.startsWith("*.");
        String body = wildcard ? h.substring(2) : h;
        if (body.isEmpty() || body.length() > 253) {
            throw new IllegalArgumentException("TLS sni host 非法（长度）: " + raw);
        }
        if (wildcard && body.indexOf('.') < 0) {
            throw new IllegalArgumentException("TLS sni 通配符至少需要两级后缀（如 *.example.com）: " + raw);
        }
        if (isIpLiteral(body)) {
            throw new IllegalArgumentException("TLS sni host 不能是 IP 字面量: " + raw);
        }
        for (String label : body.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63) {
                throw new IllegalArgumentException("TLS sni host 标签非法: " + raw);
            }
            if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
                throw new IllegalArgumentException("TLS sni host 标签不能以连字符开头/结尾: " + raw);
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
                if (!ok) {
                    throw new IllegalArgumentException("TLS sni host 含非法字符（仅 ASCII LDH）: " + raw);
                }
            }
        }
        return h;
    }

    /** 判断规范化后的 SNI host 是否匹配某条目（精确优先于通配符由调用方处理）。 */
    static boolean matches(String entryHost, String host) {
        if (!entryHost.startsWith("*.")) {
            return entryHost.equals(host);
        }
        String suffix = entryHost.substring(1); // ".example.com"
        if (!host.endsWith(suffix)) {
            return false;
        }
        String prefix = host.substring(0, host.length() - suffix.length());
        return !prefix.isEmpty() && prefix.indexOf('.') < 0;
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true; // IPv6
        }
        boolean digitsAndDots = host.indexOf('.') > 0;
        for (int i = 0; i < host.length() && digitsAndDots; i++) {
            char c = host.charAt(i);
            if (!((c >= '0' && c <= '9') || c == '.')) {
                digitsAndDots = false;
            }
        }
        return digitsAndDots;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String host;
        private String keyStorePath;
        private String keyStoreType = "PKCS12";
        private String keyStorePassword;
        private String keyPassword;

        public Builder host(String host) {
            this.host = host;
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

        public TlsSniConfig build() {
            return new TlsSniConfig(this);
        }
    }
}
