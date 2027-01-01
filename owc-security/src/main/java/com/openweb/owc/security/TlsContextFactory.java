package com.openweb.owc.security;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509KeyManager;

/**
 * TLS 上下文工厂：JDK JCA/JSSE 构建 SSLContext（PKCS12/PKCS11 等 KeyStore），并强制协议/套件安全基线。
 */
public final class TlsContextFactory {

    /** 允许的 TLS 协议版本（T-01）。 */
    public static final List<String> ALLOWED_PROTOCOLS = List.of("TLSv1.3", "TLSv1.2");

    private static final List<String> WEAK_TOKENS = List.of(
            "NULL", "EXPORT", "ANON", "3DES", "RC4", "DES_CBC", "MD5");

    /**
     * 构建 SSLContext（服务端）。
     */
    public SSLContext create(TlsConfig config, Path baseDir) throws IOException, GeneralSecurityException {
        validate(config);
        Path keyStoreFile = resolve(config.keyStorePath(), baseDir);
        KeyStore keyStore = KeyStore.getInstance(config.keyStoreType() == null ? "PKCS12" : config.keyStoreType());
        try (InputStream in = Files.newInputStream(keyStoreFile)) {
            keyStore.load(in, config.keyStorePassword().toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, config.keyPassword().toCharArray());
        // SNI 多证书（2026-12-26）：按 ClientHello 的 SNI host 选择独立 keyStore 的 key manager
        KeyManager[] keyManagers = kmf.getKeyManagers();
        if (!config.sni().isEmpty()) {
            X509ExtendedKeyManager defaultKm = firstX509KeyManager(keyManagers);
            Map<String, X509ExtendedKeyManager> exact = new LinkedHashMap<>();
            List<Map.Entry<String, X509ExtendedKeyManager>> wildcards = new ArrayList<>();
            for (TlsSniConfig sni : config.sni()) {
                X509ExtendedKeyManager km = loadKeyManager(sni.keyStorePath(), sni.keyStoreType(),
                        sni.keyStorePassword(), sni.keyPassword(), baseDir);
                if (sni.wildcard()) {
                    wildcards.add(Map.entry(sni.host(), km));
                } else {
                    exact.put(sni.host(), km);
                }
            }
            // 最具体（后缀最长）的通配符优先
            wildcards.sort((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length()));
            keyManagers = new KeyManager[] {SniKeyManager.create(defaultKm, exact, wildcards)};
        }
        // mTLS（2026-12-25）：配置了 trustStore → 用其校验客户端证书（clientAuth=want|need 时生效）
        javax.net.ssl.TrustManager[] trustManagers = null;
        String trustStorePath = config.trustStorePath();
        if (trustStorePath != null && !trustStorePath.isBlank()) {
            Path trustStoreFile = resolve(trustStorePath, baseDir);
            KeyStore trustStore = KeyStore.getInstance(
                    config.trustStoreType() == null ? "PKCS12" : config.trustStoreType());
            char[] trustPass = config.trustStorePassword() == null
                    ? new char[0] : config.trustStorePassword().toCharArray();
            try (InputStream in = Files.newInputStream(trustStoreFile)) {
                trustStore.load(in, trustPass);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trustStore);
            trustManagers = tmf.getTrustManagers();
        }
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers, trustManagers, new SecureRandom());
        return context;
    }

    /** 从独立 keyStore 构建 X509 key manager（SNI 条目）。 */
    private static X509ExtendedKeyManager loadKeyManager(String path, String type, String storePassword,
                                                         String keyPassword, Path baseDir)
            throws IOException, GeneralSecurityException {
        KeyStore ks = KeyStore.getInstance(type == null || type.isBlank() ? "PKCS12" : type);
        try (InputStream in = Files.newInputStream(resolve(path, baseDir))) {
            ks.load(in, storePassword.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        // 私钥口令 null/空串/纯空白回退 keyStore 口令（显式非空错误口令仍按原样失败）
        String effectiveKeyPassword = keyPassword == null || keyPassword.isBlank() ? storePassword : keyPassword;
        kmf.init(ks, effectiveKeyPassword.toCharArray());
        return firstX509KeyManager(kmf.getKeyManagers());
    }

    private static X509ExtendedKeyManager firstX509KeyManager(KeyManager[] managers) {
        for (KeyManager km : managers) {
            if (km instanceof X509KeyManager x509) {
                return SniKeyManager.asExtended(x509);
            }
        }
        throw new IllegalStateException("JDK KeyManagerFactory 未提供 X509KeyManager");
    }

    /**
     * 静态安全校验（启动前/安全检查清单共用）：协议白名单、弱套件拒绝、keystore 口令不得为默认值。
     */
    public static void validate(TlsConfig config) {
        if (config.keyStorePath() == null || config.keyStorePath().isBlank()) {
            throw new IllegalArgumentException("TLS keyStore 未配置");
        }
        if (config.keyStorePassword() == null || config.keyStorePassword().isEmpty()) {
            throw new IllegalArgumentException("TLS keyStorePassword 未配置");
        }
        for (String protocol : config.protocols()) {
            if (!ALLOWED_PROTOCOLS.contains(protocol)) {
                throw new IllegalArgumentException("TLS 协议不在白名单（仅 " + ALLOWED_PROTOCOLS + "）: " + protocol);
            }
        }
        for (String suite : config.cipherSuites()) {
            String upper = suite.toUpperCase(Locale.ROOT);
            for (String weak : WEAK_TOKENS) {
                if (upper.contains(weak)) {
                    throw new IllegalArgumentException("TLS 密码套件包含弱算法（" + weak + "）: " + suite);
                }
            }
        }
        if (isDefaultPassword(config.keyStorePassword())) {
            throw new IllegalArgumentException("TLS keyStorePassword 为示例/默认口令，拒绝使用");
        }
        // mTLS（2026-12-25）：clientAuth 仅 none/want/need；want/need 必须有 trustStore
        String clientAuth = config.clientAuth();
        if (!"none".equals(clientAuth) && !"want".equals(clientAuth) && !"need".equals(clientAuth)) {
            throw new IllegalArgumentException("TLS clientAuth 必须是 none|want|need: " + clientAuth);
        }
        if (!"none".equals(clientAuth)
                && (config.trustStorePath() == null || config.trustStorePath().isBlank())) {
            throw new IllegalArgumentException("TLS clientAuth=" + clientAuth + " 需要配置 trustStore（校验客户端证书）");
        }
        // SNI 多证书（2026-12-26）：每条目 host 合法且唯一、keyStore/口令必填且非默认口令
        Set<String> seenHosts = new HashSet<>();
        for (TlsSniConfig sni : config.sni()) {
            // host 已在 TlsSniConfig 构造时规范化校验；此处统一再验（防止绕过 Builder）
            String host = TlsSniConfig.normalizeAndValidateHost(sni.host());
            if (!seenHosts.add(host)) {
                throw new IllegalArgumentException("TLS sni host 重复: " + host);
            }
            if (sni.keyStorePath() == null || sni.keyStorePath().isBlank()) {
                throw new IllegalArgumentException("TLS sni[" + host + "] keyStore 未配置");
            }
            if (sni.keyStorePassword() == null || sni.keyStorePassword().isEmpty()) {
                throw new IllegalArgumentException("TLS sni[" + host + "] keyStorePassword 未配置");
            }
            if (isDefaultPassword(sni.keyStorePassword())) {
                throw new IllegalArgumentException("TLS sni[" + host + "] keyStorePassword 为示例/默认口令，拒绝使用");
            }
        }
    }

    public static boolean isDefaultPassword(String password) {
        if (password == null) {
            return true;
        }
        String lower = password.toLowerCase(Locale.ROOT);
        return lower.equals("changeit") || lower.equals("password") || lower.equals("secret")
                || lower.equals("owc") || lower.equals("123456") || lower.isEmpty();
    }

    /** 为连接器创建 SSLEngine（服务端模式，应用配置的协议与套件白名单）。 */
    public static SSLEngine createServerEngine(SSLContext context, TlsConfig config) {
        SSLEngine engine = context.createSSLEngine();
        engine.setUseClientMode(false);
        engine.setEnabledProtocols(config.protocols().toArray(new String[0]));
        if (!config.cipherSuites().isEmpty()) {
            engine.setEnabledCipherSuites(config.cipherSuites().toArray(new String[0]));
        }
        applyClientAuth(engine, config);
        return engine;
    }

    /** 应用客户端证书要求（mTLS）：need → 强制；want → 请求但可选；none（默认）→ 不请求。 */
    public static void applyClientAuth(SSLEngine engine, TlsConfig config) {
        if (engine == null || config == null) {
            return;
        }
        String mode = config.clientAuth();
        if ("need".equals(mode)) {
            engine.setNeedClientAuth(true);
        } else if ("want".equals(mode)) {
            engine.setWantClientAuth(true);
        }
    }

    public static Path resolve(String path, Path baseDir) {
        Path p = Path.of(path);
        if (p.isAbsolute() || baseDir == null) {
            return p;
        }
        return baseDir.resolve(p);
    }
}
