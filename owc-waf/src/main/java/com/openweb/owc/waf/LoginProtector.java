package com.openweb.owc.waf;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 登录撞库/暴力破解/密码喷洒防护（OWC-DESIGN-009 §6.E，P2 实现）。
 *
 * <p>行为/频率维度（有界内存、滑动窗口；重启清空）：</p>
 * <ul>
 *   <li>每 IP 登录尝试速率 → 超限临时封禁（默认 20 次/60s，封 300s）；</li>
 *   <li>每账号（跨 IP）尝试速率 → 超限封禁（默认 30 次/300s，封 900s）；</li>
 *   <li>单 IP 不同账号数（密码喷洒/撞库信号；默认 20 个/60s）；</li>
 *   <li>单账号不同 IP 数（分布式撞库信号；默认 10 个/300s）；</li>
 *   <li>可选 {@code login.outcome} 成功/失败判定：P2 仅做纯频率/速度，不依赖结果判定。</li>
 * </ul>
 * <p>动作：block429（默认，带 Retry-After）/ block403 / log；仅 block 模式下真正拦截。
 * 客户端 IP：默认用 socket 对端；仅当来源属于 {@code login.trustedProxies} 时才解析 X-Forwarded-For。</p>
 */
public final class LoginProtector {

    /** 检查结果：matched=false 表示非登录路径或未触发；block=true 表示应拦截。 */
    public record Decision(boolean matched, boolean block, int status, int retryAfterSeconds, int ruleId,
                           String code, String message, String matchedVar, String clientIp) {
        public static Decision none() {
            return new Decision(false, false, 0, 0, 0, "", "", "", "");
        }
    }

    private final WafFeatureConfig.Login cfg;
    private final List<Pattern> paths = new ArrayList<>();
    private final List<IpCidr> trustedProxies = new ArrayList<>();
    private final LinkedHashMap<String, Entry> state;

    private static final class Entry {
        final ArrayDeque<Long> attempts = new ArrayDeque<>();
        final LinkedHashMap<String, Long> distinct = new LinkedHashMap<>();
        long blockedUntil;
    }

    public LoginProtector(WafFeatureConfig.Login cfg) {
        this.cfg = cfg;
        for (String p : cfg.paths) {
            try {
                paths.add(Pattern.compile(p));
            } catch (PatternSyntaxException e) {
                // 非法路径 regex 忽略（配置校验另见 status/warnings）
            }
        }
        for (String c : cfg.trustedProxies) {
            IpCidr cidr = IpCidr.parse(c);
            if (cidr != null) {
                trustedProxies.add(cidr);
            }
        }
        this.state = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
                return size() > cfg.stateMaxKeys;
            }
        };
    }

    public boolean pathMatches(String path) {
        for (Pattern p : paths) {
            if (p.matcher(path).find()) {
                return true;
            }
        }
        return false;
    }

    /** 登录防护检查（线程安全）。 */
    public synchronized Decision check(WafRequestContext ctx) {
        String path = ctx.path();
        if (paths.isEmpty() || !pathMatches(path)) {
            return Decision.none();
        }
        long now = System.currentTimeMillis();
        String ip = clientIp(ctx);
        List<String> accounts = extractAccounts(ctx);
        String account = accounts.isEmpty() ? null : accounts.get(0);

        // 已在封禁期？
        Entry ipBan = state.get("ip:" + ip);
        if (ipBan != null && ipBan.blockedUntil > now) {
            return blocked(ip, "LOGIN-BLOCKED", 990105, "Login temporarily blocked (IP)",
                    "REMOTE_ADDR", ipBan.blockedUntil - now);
        }
        if (account != null) {
            Entry acctBan = state.get("acct:" + account);
            if (acctBan != null && acctBan.blockedUntil > now) {
                return blocked(ip, "LOGIN-ACCOUNT-BLOCKED", 990105, "Login temporarily blocked (account)",
                        "ARGS:account", acctBan.blockedUntil - now);
            }
        }

        // 1) 每 IP 尝试速率
        Entry ipE = entry("ip:" + ip);
        addAttempt(ipE, now, cfg.ipWindowSeconds);
        if (ipE.attempts.size() >= cfg.ipMaxAttempts) {
            ipE.blockedUntil = now + cfg.ipBlockSeconds * 1000L;
            return blocked(ip, "LOGIN-IP-RATE", 990101,
                    "Login rate limit exceeded for IP (" + ipE.attempts.size() + " attempts/" + cfg.ipWindowSeconds + "s)",
                    "REMOTE_ADDR", cfg.ipBlockSeconds * 1000L);
        }

        // 2) 每账号（跨 IP）尝试速率
        if (account != null) {
            Entry acctE = entry("acct:" + account);
            addAttempt(acctE, now, cfg.accountWindowSeconds);
            if (acctE.attempts.size() >= cfg.accountMaxAttempts) {
                acctE.blockedUntil = now + cfg.accountBlockSeconds * 1000L;
                return blocked(ip, "LOGIN-ACCOUNT-RATE", 990102,
                        "Login rate limit exceeded for account (" + acctE.attempts.size() + " attempts/"
                                + cfg.accountWindowSeconds + "s)", "ARGS:account", cfg.accountBlockSeconds * 1000L);
            }
        }

        // 3) 单 IP 不同账号数（喷洒/撞库）
        Entry ipD = entry("ipdistinct:" + ip);
        pruneDistinct(ipD, now, cfg.ipDistinctWindowSeconds);
        for (String a : accounts) {
            ipD.distinct.put(a, now);
        }
        if (ipD.distinct.size() >= cfg.ipMaxDistinctAccounts) {
            Entry ipE2 = entry("ip:" + ip);
            ipE2.blockedUntil = now + cfg.ipBlockSeconds * 1000L;
            return blocked(ip, "LOGIN-IP-DISTINCT-ACCOUNTS", 990103,
                    "Too many distinct login accounts from one IP (" + ipD.distinct.size() + " in "
                            + cfg.ipDistinctWindowSeconds + "s)", "ARGS:account", cfg.ipBlockSeconds * 1000L);
        }

        // 4) 单账号不同 IP 数（分布式撞库）
        if (account != null) {
            Entry acctD = entry("acctdistinct:" + account);
            pruneDistinct(acctD, now, cfg.accountDistinctWindowSeconds);
            acctD.distinct.put(ip, now);
            if (acctD.distinct.size() >= cfg.accountMaxDistinctIps) {
                Entry acctE2 = entry("acct:" + account);
                acctE2.blockedUntil = now + cfg.accountBlockSeconds * 1000L;
                return blocked(ip, "LOGIN-ACCOUNT-DISTINCT-IPS", 990104,
                        "Too many distinct IPs for one account (" + acctD.distinct.size() + " in "
                                + cfg.accountDistinctWindowSeconds + "s)", "ARGS:account", cfg.accountBlockSeconds * 1000L);
            }
        }
        return Decision.none();
    }

    private Decision blocked(String ip, String code, int ruleId, String message, String matchedVar, long remainingMs) {
        int retry = (int) Math.max(1, (remainingMs + 999) / 1000);
        if ("log".equals(cfg.action)) {
            return new Decision(true, false, 0, retry, ruleId, code, message, matchedVar, ip);
        }
        int status = "block403".equals(cfg.action) ? 403 : 429;
        return new Decision(true, true, status, retry, ruleId, code, message, matchedVar, ip);
    }

    private Entry entry(String key) {
        return state.computeIfAbsent(key, k -> new Entry());
    }

    private static void addAttempt(Entry e, long now, int windowSeconds) {
        long cutoff = now - windowSeconds * 1000L;
        while (!e.attempts.isEmpty() && e.attempts.peekFirst() < cutoff) {
            e.attempts.pollFirst();
        }
        e.attempts.addLast(now);
    }

    private static void pruneDistinct(Entry e, long now, int windowSeconds) {
        long cutoff = now - windowSeconds * 1000L;
        Iterator<Map.Entry<String, Long>> it = e.distinct.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue() < cutoff) {
                it.remove();
            }
        }
    }

    private List<String> extractAccounts(WafRequestContext ctx) {
        List<String> out = new ArrayList<>();
        for (WafRequestContext.Value v : ctx.argsPost()) {
            if (matchesAccountParam(v.name()) && v.value() != null && !v.value().isBlank()) {
                out.add(v.value().trim().toLowerCase(Locale.ROOT));
            }
        }
        for (WafRequestContext.Value v : ctx.argsGet()) {
            if (matchesAccountParam(v.name()) && v.value() != null && !v.value().isBlank()) {
                String a = v.value().trim().toLowerCase(Locale.ROOT);
                if (!out.contains(a)) {
                    out.add(a);
                }
            }
        }
        return out;
    }

    private boolean matchesAccountParam(String name) {
        if (name == null) {
            return false;
        }
        for (String p : cfg.accountParams) {
            if (p.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /** 客户端 IP：对端默认可信；仅受信代理链才取 X-Forwarded-For 右侧首个非代理地址。 */
    public String clientIp(WafRequestContext ctx) {
        return resolveClientIp(cfg.trustedProxies, ctx);
    }

    /**
     * 解析客户端 IP（登录防护 / 自动封禁 / blocklist 共用）：
     * 默认 socket 对端；仅当对端属于 {@code trustedProxies} 时按 X-Forwarded-For 从右向左取首个非受信地址。
     */
    public static String resolveClientIp(List<String> trustedProxyTexts, WafRequestContext ctx) {
        String remote = ctx.remoteAddr();
        if (trustedProxyTexts == null || trustedProxyTexts.isEmpty()) {
            return remote;
        }
        List<IpCidr> proxies = new ArrayList<>();
        for (String c : trustedProxyTexts) {
            IpCidr cidr = IpCidr.parse(c);
            if (cidr != null) {
                proxies.add(cidr);
            }
        }
        if (proxies.isEmpty() || !isTrusted(proxies, remote)) {
            return remote;
        }
        String xff = ctx.firstHeader("x-forwarded-for");
        if (xff == null || xff.isBlank()) {
            return remote;
        }
        String[] parts = xff.split(",");
        for (int i = parts.length - 1; i >= 0; i--) {
            String c = parts[i].trim();
            if (c.isEmpty()) {
                continue;
            }
            if (!isTrusted(proxies, c)) {
                return c;
            }
        }
        return remote;
    }

    private static boolean isTrusted(List<IpCidr> proxies, String ip) {
        for (IpCidr c : proxies) {
            if (c.matches(ip)) {
                return true;
            }
        }
        return false;
    }

    /** 状态摘要（status API 用）。 */
    public synchronized Map<String, Object> snapshot() {
        long now = System.currentTimeMillis();
        int banned = 0;
        long blockedIpUntil = 0;
        for (Map.Entry<String, Entry> e : state.entrySet()) {
            if (e.getValue().blockedUntil > now) {
                banned++;
                blockedIpUntil = Math.max(blockedIpUntil, e.getValue().blockedUntil);
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", cfg.enabled);
        m.put("paths", cfg.paths);
        m.put("trackedKeys", state.size());
        m.put("bannedKeys", banned);
        m.put("maxBlockedUntilMs", blockedIpUntil);
        m.put("action", cfg.action);
        return m;
    }

    public synchronized void clear() {
        state.clear();
    }
}
