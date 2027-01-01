package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.openweb.owc.servlet.security.MemoryRealm;
import com.openweb.owc.servlet.security.SecurityContext;

/**
 * 2026-12-26 第三轮 C（审查 m-2）：DIGEST {@code nc} 使用表硬上限 / 淘汰 / 并发安全。
 *
 * <p>直接驱动 {@link SecurityContext}（DIGEST + SHA-256 + qop=auth，独立计算 response），无需 HTTP 服务器。
 * 验证：大量未过期 nonce（远超 {@link SecurityContext#NONCE_CACHE_MAX}）不会让表无限增长；表满后新 nonce
 * 认证仍正常、最新条目的重放防护仍生效；并发记录同一 nonce/nc 恰好一个成功、并发不同 nonce 全部成功且无异常、
 * 表大小仍 ≤ 上限。</p>
 */
class DigestNonceCacheLimitTest {

    private static final String REALM = "OWC-Cache";
    private static final String URI = "/cache/probe";

    private static MemoryRealm realm() {
        return MemoryRealm.builder().user("alice", "secret", "admin").build();
    }

    @Test
    void nonceUseTableIsHardCappedAndStillAuthenticatesAfterFlood() {
        MemoryRealm realm = realm();
        SecurityContext sec = new SecurityContext(realm, SecurityContext.DIGEST, REALM);
        String uri = "/cache/flood";

        int fill = SecurityContext.NONCE_CACHE_MAX + 600;
        String lastNonce = null;
        String lastAuth = null;
        for (int i = 0; i < fill; i++) {
            String nonce = nonceOf(sec.challenge());
            String auth = digestAuth("alice", "secret", REALM, nonce, uri, "00000001", "cn-" + i);
            assertThat(sec.tryHeaderAuth(auth, "GET", uri, null)).as("auth #" + i).isTrue();
            if (i == fill - 1) {
                lastNonce = nonce;
                lastAuth = auth;
            }
        }

        // 硬上限：灌入 MAX+600 个未过期 nonce 后表大小仍 ≤ MAX（不随灌入无限增长）
        assertThat(SecurityContext.nonceUseTableSize())
                .isLessThanOrEqualTo(SecurityContext.NONCE_CACHE_MAX)
                .isGreaterThan(0);

        // 最新条目仍在表内：重放 nc=1 → 拒绝；nc=2 → 接受（重放防护未被淘汰破坏）
        assertThat(sec.tryHeaderAuth(lastAuth, "GET", uri, null)).as("replay nc=1 must be rejected").isFalse();
        String nc2 = digestAuth("alice", "secret", REALM, lastNonce, uri, "00000002", "cn-replay-2");
        assertThat(sec.tryHeaderAuth(nc2, "GET", uri, null)).as("nc=2 after replay must be accepted").isTrue();

        // 表满后新 nonce 认证仍正常（不会因表满拒绝所有新认证）
        String freshNonce = nonceOf(sec.challenge());
        assertThat(sec.tryHeaderAuth(digestAuth("alice", "secret", REALM, freshNonce, uri,
                "00000001", "cn-fresh"), "GET", uri, null)).isTrue();
        assertThat(SecurityContext.nonceUseTableSize())
                .isLessThanOrEqualTo(SecurityContext.NONCE_CACHE_MAX);
    }

    @Test
    void concurrentNonceRecordingIsBoundedAtomicAndThreadSafe() throws Exception {
        MemoryRealm realm = realm();
        String uri = "/cache/concurrent";
        String realmName = "OWC-CacheConcurrent";
        int threads = 8;
        int perThread = 300;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
        try {
            // (a) 同一 nonce + 同一 nc 并发：原子「检查 + 记录」→ 恰好一个成功
            String sharedNonce = nonceOf(new SecurityContext(realm, SecurityContext.DIGEST, realmName).challenge());
            String sameAuth = digestAuth("alice", "secret", realmName, sharedNonce, uri, "00000001", "cn-same");
            AtomicInteger sameAccepted = new AtomicInteger();
            List<Future<?>> sameFutures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                sameFutures.add(pool.submit(() -> {
                    try {
                        SecurityContext s = new SecurityContext(realm, SecurityContext.DIGEST, realmName);
                        if (s.tryHeaderAuth(sameAuth, "GET", uri, null)) {
                            sameAccepted.incrementAndGet();
                        }
                    } catch (Throwable e) {
                        errors.add(e);
                    }
                }));
            }
            for (Future<?> f : sameFutures) {
                f.get(60, TimeUnit.SECONDS);
            }
            assertThat(errors).as("no exception during concurrent nonce recording").isEmpty();
            assertThat(sameAccepted.get()).as("exactly one concurrent replay of same nonce/nc accepted").isEqualTo(1);

            // (b) 并发不同 nonce：全部成功、无异常
            AtomicInteger accepted = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    try {
                        SecurityContext s = new SecurityContext(realm, SecurityContext.DIGEST, realmName);
                        for (int i = 0; i < perThread; i++) {
                            String nonce = nonceOf(s.challenge());
                            String auth = digestAuth("alice", "secret", realmName, nonce, uri,
                                    "00000001", "cn-" + tid + "-" + i);
                            if (s.tryHeaderAuth(auth, "GET", uri, null)) {
                                accepted.incrementAndGet();
                            }
                        }
                    } catch (Throwable e) {
                        errors.add(e);
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(120, TimeUnit.SECONDS);
            }
            assertThat(errors).as("no exception during concurrent distinct-nonce auth").isEmpty();
            assertThat(accepted.get()).isEqualTo(threads * perThread);
            assertThat(SecurityContext.nonceUseTableSize())
                    .isLessThanOrEqualTo(SecurityContext.NONCE_CACHE_MAX)
                    .isGreaterThan(0);

            // 并发之后：新 nonce 认证仍正常
            SecurityContext after = new SecurityContext(realm, SecurityContext.DIGEST, realmName);
            String fresh = nonceOf(after.challenge());
            assertThat(after.tryHeaderAuth(digestAuth("alice", "secret", realmName, fresh, uri,
                    "00000001", "cn-after"), "GET", uri, null)).isTrue();
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    // ------------------------------------------------------------------
    // 独立 DIGEST 客户端辅助（SHA-256 + qop=auth）
    // ------------------------------------------------------------------

    private static String nonceOf(String challenge) {
        int i = challenge.indexOf("nonce=\"");
        assertThat(i).as("challenge contains nonce: " + challenge).isGreaterThanOrEqualTo(0);
        int j = challenge.indexOf('"', i + 7);
        return challenge.substring(i + 7, j);
    }

    private static String digestAuth(String user, String pass, String realm, String nonce, String uri,
                                     String nc, String cnonce) {
        String ha1 = sha256(user + ":" + realm + ":" + pass);
        String ha2 = sha256("GET:" + uri);
        String response = sha256(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2);
        return "Digest username=\"" + user + "\", realm=\"" + realm + "\", nonce=\"" + nonce
                + "\", uri=\"" + uri + "\", qop=auth, nc=" + nc + ", cnonce=\"" + cnonce
                + "\", response=\"" + response + "\", algorithm=SHA-256";
    }

    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
