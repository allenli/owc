package com.openweb.owc.security;

import java.net.Socket;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509KeyManager;

/**
 * 按 SNI 主机名选择 keyStore 的 {@link X509ExtendedKeyManager}（2026-12-26，多证书）。
 *
 * <p>JSSE 对服务端 {@code SSLEngine} 调用 {@link #chooseEngineServerAlias} 时，
 * 从握手会话的 {@code getRequestedServerNames()} 读取客户端 SNI，精确匹配优先、其次最左通配符；
 * 未匹配/无 SNI 回退默认 keyStore 的 key manager。返回的 alias 带来源前缀，避免不同 keyStore
 * 的 alias 重名导致后续 {@code getCertificateChain}/{@code getPrivateKey} 选错私钥。</p>
 */
final class SniKeyManager extends X509ExtendedKeyManager {

    private final X509ExtendedKeyManager defaultManager;
    private final Map<String, X509ExtendedKeyManager> exact;
    /** 通配符条目（规范化 host 形如 *.example.com），按后缀长度降序（最具体优先）。 */
    private final List<Map.Entry<String, X509ExtendedKeyManager>> wildcards;
    private final Map<String, X509ExtendedKeyManager> byPrefix = new LinkedHashMap<>();

    private SniKeyManager(X509ExtendedKeyManager defaultManager,
                          Map<String, X509ExtendedKeyManager> exact,
                          List<Map.Entry<String, X509ExtendedKeyManager>> wildcards) {
        this.defaultManager = defaultManager;
        this.exact = exact;
        this.wildcards = wildcards;
        // 前缀按确定顺序分配：d 为默认，s0.. 为 SNI 条目（精确在前，通配符按具体度）
        registerPrefix("d", defaultManager);
        int i = 0;
        for (Map.Entry<String, X509ExtendedKeyManager> e : exact.entrySet()) {
            registerPrefix("s" + (i++), e.getValue());
        }
        for (Map.Entry<String, X509ExtendedKeyManager> e : wildcards) {
            registerPrefix("s" + (i++), e.getValue());
        }
    }

    static SniKeyManager create(X509ExtendedKeyManager defaultManager,
                                Map<String, X509ExtendedKeyManager> exact,
                                List<Map.Entry<String, X509ExtendedKeyManager>> wildcards) {
        return new SniKeyManager(defaultManager, exact, wildcards);
    }

    static X509ExtendedKeyManager asExtended(X509KeyManager km) {
        if (km instanceof X509ExtendedKeyManager ext) {
            return ext;
        }
        return new X509ExtendedKeyManager() {
            @Override
            public String[] getClientAliases(String keyType, Principal[] issuers) {
                return km.getClientAliases(keyType, issuers);
            }

            @Override
            public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                return km.chooseClientAlias(keyType, issuers, socket);
            }

            @Override
            public String[] getServerAliases(String keyType, Principal[] issuers) {
                return km.getServerAliases(keyType, issuers);
            }

            @Override
            public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                return km.chooseServerAlias(keyType, issuers, socket);
            }

            @Override
            public X509Certificate[] getCertificateChain(String alias) {
                return km.getCertificateChain(alias);
            }

            @Override
            public PrivateKey getPrivateKey(String alias) {
                return km.getPrivateKey(alias);
            }
        };
    }

    private void registerPrefix(String prefix, X509ExtendedKeyManager manager) {
        byPrefix.put(prefix, manager);
    }

    // ------------------------------------------------------------------
    // 选 key manager
    // ------------------------------------------------------------------

    private X509ExtendedKeyManager select(SSLSession handshakeSession) {
        String raw = requestedHost(handshakeSession);
        if (raw == null) {
            return defaultManager;
        }
        // SNI 主机名非法（IP 字面量/非 LDH/非法通配符等）→ 握手失败（RFC 6066 §3）；
        // 合法但未匹配任何条目 → 回退默认证书。
        String host;
        try {
            host = TlsSniConfig.normalizeAndValidateHost(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("TLS SNI 主机名非法，拒绝握手: " + raw, e);
        }
        X509ExtendedKeyManager exactManager = exact.get(host);
        if (exactManager != null) {
            return exactManager;
        }
        for (Map.Entry<String, X509ExtendedKeyManager> e : wildcards) {
            if (TlsSniConfig.matches(e.getKey(), host)) {
                return e.getValue();
            }
        }
        return defaultManager;
    }

    private static String requestedHost(SSLSession session) {
        if (session == null) {
            return null;
        }
        try {
            if (!(session instanceof ExtendedSSLSession extended)) {
                return null;
            }
            List<SNIServerName> names = extended.getRequestedServerNames();
            if (names == null) {
                return null;
            }
            for (SNIServerName name : names) {
                if (name instanceof SNIHostName hostName) {
                    String ascii = hostName.getAsciiName();
                    if (ascii != null && !ascii.isBlank()) {
                        return ascii.toLowerCase(Locale.ROOT);
                    }
                }
            }
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    private X509ExtendedKeyManager selectedFor(SSLEngine engine) {
        SSLSession session = null;
        if (engine != null) {
            try {
                session = engine.getHandshakeSession();
            } catch (RuntimeException ignored) {
                // 握手未开始/已结束 → 无 SNI
            }
        }
        return select(session);
    }

    private X509ExtendedKeyManager selectedFor(Socket socket) {
        if (socket instanceof SSLSocket sslSocket) {
            try {
                return select(sslSocket.getHandshakeSession());
            } catch (RuntimeException ignored) {
                // 回退默认
            }
        }
        return defaultManager;
    }

    private String prefixedFor(X509ExtendedKeyManager target, String alias) {
        if (alias == null) {
            return null;
        }
        for (Map.Entry<String, X509ExtendedKeyManager> e : byPrefix.entrySet()) {
            if (e.getValue() == target) {
                return e.getKey() + ":" + alias;
            }
        }
        return alias;
    }

    private Map.Entry<X509ExtendedKeyManager, String> resolve(String alias) {
        if (alias == null) {
            return null;
        }
        int idx = alias.indexOf(':');
        if (idx <= 0) {
            return Map.entry(defaultManager, alias);
        }
        X509ExtendedKeyManager manager = byPrefix.get(alias.substring(0, idx));
        if (manager == null) {
            return Map.entry(defaultManager, alias);
        }
        return Map.entry(manager, alias.substring(idx + 1));
    }

    // ------------------------------------------------------------------
    // X509ExtendedKeyManager：服务端
    // ------------------------------------------------------------------

    @Override
    public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
        X509ExtendedKeyManager manager = selectedFor(engine);
        String alias = manager.chooseEngineServerAlias(keyType, issuers, engine);
        return prefixedFor(manager, alias);
    }

    @Override
    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
        X509ExtendedKeyManager manager = selectedFor(socket);
        String alias = manager.chooseServerAlias(keyType, issuers, socket);
        return prefixedFor(manager, alias);
    }

    @Override
    public String[] getServerAliases(String keyType, Principal[] issuers) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, X509ExtendedKeyManager> e : byPrefix.entrySet()) {
            String[] aliases = e.getValue().getServerAliases(keyType, issuers);
            if (aliases != null) {
                for (String alias : aliases) {
                    out.add(e.getKey() + ":" + alias);
                }
            }
        }
        return out.toArray(new String[0]);
    }

    // ------------------------------------------------------------------
    // 证书/私钥查询（按前缀路由到来源 key manager）
    // ------------------------------------------------------------------

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
        Map.Entry<X509ExtendedKeyManager, String> r = resolve(alias);
        return r == null ? null : r.getKey().getCertificateChain(r.getValue());
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
        Map.Entry<X509ExtendedKeyManager, String> r = resolve(alias);
        return r == null ? null : r.getKey().getPrivateKey(r.getValue());
    }

    // ------------------------------------------------------------------
    // 客户端侧（服务端不使用）：委托默认 key manager
    // ------------------------------------------------------------------

    @Override
    public String[] getClientAliases(String keyType, Principal[] issuers) {
        return defaultManager.getClientAliases(keyType, issuers);
    }

    @Override
    public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
        return defaultManager.chooseClientAlias(keyType, issuers, socket);
    }

    @Override
    public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
        return defaultManager.chooseEngineClientAlias(keyType, issuers, engine);
    }
}
