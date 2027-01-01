package com.openweb.owc.authentication;

import java.io.IOException;
import java.security.Principal;
import java.security.KeyStore;
import java.security.cert.CertStore;
import java.security.cert.Certificate;
import java.security.cert.CollectionCertStoreParameters;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.UnsupportedCallbackException;

import jakarta.security.auth.message.callback.CallerPrincipalCallback;
import jakarta.security.auth.message.callback.CertStoreCallback;
import jakarta.security.auth.message.callback.GroupPrincipalCallback;
import jakarta.security.auth.message.callback.PasswordValidationCallback;
import jakarta.security.auth.message.callback.PrivateKeyCallback;
import jakarta.security.auth.message.callback.SecretKeyCallback;
import jakarta.security.auth.message.callback.TrustStoreCallback;

import com.openweb.owc.servlet.security.RealmPrincipal;

/**
 * 容器侧 {@link CallbackHandler}：把 SAM 的回调结果转成 OWC 的请求身份。
 *
 * <p>支持 Jakarta Authentication 3.0 的全部 7 类 callback 类型：</p>
 * <ul>
 *   <li>{@link CallerPrincipalCallback}：记录 SAM 给出的 {@code Principal}（原样保留，含自定义类型）或用户名；
 *       仅给用户名时使用唯一的 canonical name-principal {@link RealmPrincipal}（与容器管理认证路径同一类型），
 *       两者都为空 → 匿名（清除身份）。</li>
 *   <li>{@link GroupPrincipalCallback}：记录角色名集合。</li>
 *   <li>{@link PasswordValidationCallback}：委托给配置的 {@link PasswordValidator}（OWC 用 Realm 校验）。</li>
 *   <li>{@link CertStoreCallback}：若请求带 TLS 对端证书链则构造 {@code Collection} CertStore 并返回；
 *       否则抛 {@link UnsupportedCallbackException}。</li>
 *   <li>{@link TrustStoreCallback}、{@link PrivateKeyCallback}、{@link SecretKeyCallback}：OWC 未配置对应
 *       密钥/信任库材料 → 明确抛 {@link UnsupportedCallbackException}（不伪造结果）。</li>
 * </ul>
 *
 * <p>每次 validateRequest 前由容器 {@link #reset()} 清空回调结果，避免跨请求/跨调用泄漏。</p>
 */
public final class AuthCallbackHandler implements CallbackHandler {

    private final PasswordValidator passwordValidator;
    private final X509Certificate[] clientCertificates;

    private Principal callerPrincipal;
    private String callerName;
    private boolean callerPrincipalCallbackSeen;
    private boolean anonymous;
    private String[] groups;
    private boolean groupsCallbackSeen;

    public AuthCallbackHandler(PasswordValidator passwordValidator, X509Certificate[] clientCertificates) {
        this.passwordValidator = passwordValidator;
        this.clientCertificates = clientCertificates == null ? null : clientCertificates.clone();
    }

    /** 清空上一次 validateRequest/authenticate 的回调结果。 */
    public void reset() {
        callerPrincipal = null;
        callerName = null;
        callerPrincipalCallbackSeen = false;
        anonymous = false;
        groups = null;
        groupsCallbackSeen = false;
    }

    @Override
    public void handle(Callback[] callbacks) throws IOException, UnsupportedCallbackException {
        if (callbacks == null) {
            return;
        }
        for (Callback callback : callbacks) {
            if (callback instanceof CallerPrincipalCallback c) {
                handleCaller(c);
            } else if (callback instanceof GroupPrincipalCallback g) {
                handleGroups(g);
            } else if (callback instanceof PasswordValidationCallback p) {
                handlePassword(p);
            } else if (callback instanceof CertStoreCallback c) {
                c.setCertStore(certStore());
            } else if (callback instanceof TrustStoreCallback) {
                throw new UnsupportedCallbackException(callback,
                        "TrustStoreCallback is not supported: OWC has no JASPIC trust store configured");
            } else if (callback instanceof PrivateKeyCallback) {
                throw new UnsupportedCallbackException(callback,
                        "PrivateKeyCallback is not supported: OWC has no JASPIC private key store configured");
            } else if (callback instanceof SecretKeyCallback) {
                throw new UnsupportedCallbackException(callback,
                        "SecretKeyCallback is not supported: OWC has no JASPIC secret key store configured");
            } else {
                throw new UnsupportedCallbackException(callback,
                        "Unsupported callback type: " + callback.getClass().getName());
            }
        }
    }

    private void handleCaller(CallerPrincipalCallback c) {
        callerPrincipalCallbackSeen = true;
        if (c.getPrincipal() != null) {
            callerPrincipal = c.getPrincipal();
            callerName = callerPrincipal.getName();
            anonymous = false;
            return;
        }
        String name = c.getName();
        if (name == null || name.isEmpty()) {
            callerPrincipal = null;
            callerName = null;
            anonymous = true;
            return;
        }
        callerPrincipal = new RealmPrincipal(name);
        callerName = name;
        anonymous = false;
    }

    private void handleGroups(GroupPrincipalCallback g) {
        groupsCallbackSeen = true;
        String[] raw = g.getGroups();
        groups = raw == null ? new String[0] : raw.clone();
    }

    private void handlePassword(PasswordValidationCallback p) {
        boolean ok = false;
        try {
            if (passwordValidator != null && p.getUsername() != null) {
                char[] password = p.getPassword();
                ok = passwordValidator.validate(p.getUsername(), password == null ? new char[0] : password);
            }
        } finally {
            p.clearPassword();
        }
        p.setResult(ok);
    }

    private CertStore certStore() throws UnsupportedCallbackException {
        if (clientCertificates == null || clientCertificates.length == 0) {
            throw new UnsupportedCallbackException(new CertStoreCallback(),
                    "CertStoreCallback is not supported: no TLS client certificate chain on this request");
        }
        try {
            List<Certificate> certs = new ArrayList<>(Arrays.asList(clientCertificates));
            return CertStore.getInstance("Collection", new CollectionCertStoreParameters(certs));
        } catch (Exception e) {
            throw new UnsupportedCallbackException(new CertStoreCallback(),
                    "Unable to build CertStore from TLS client certificate chain: " + e.getMessage());
        }
    }

    /** SAM 是否调用了 CallerPrincipalCallback。 */
    public boolean callerPrincipalCallbackSeen() {
        return callerPrincipalCallbackSeen;
    }

    /** SAM 是否用 CallerPrincipalCallback(null) 明确表示匿名/登出（不建立身份）。 */
    public boolean anonymous() {
        return anonymous;
    }

    /** 回调给出的 principal（原样对象；未给出或匿名时为 null）。 */
    public Principal callerPrincipal() {
        return callerPrincipal;
    }

    public String callerName() {
        return callerName;
    }

    public boolean groupsCallbackSeen() {
        return groupsCallbackSeen;
    }

    /** 回调给出的角色（可能为 null 表示未调用 GroupPrincipalCallback；调用且空数组 → 空数组）。 */
    public String[] groups() {
        return groups == null ? null : groups.clone();
    }

    /** Subject 形式的辅助（规范要求 CallerPrincipalCallback 的 subject 参数被尊重；OWC 不依赖 SAM 预填 Subject）。 */
    public static Subject subjectOf(CallerPrincipalCallback callback) {
        return callback.getSubject();
    }
}
