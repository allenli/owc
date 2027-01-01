package com.openweb.owc.waf;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/** IP / CIDR 匹配（ipMatch 算子、allowlist、exclusions 用；只解析字面量地址，不做 DNS 查询）。 */
public final class IpCidr {

    private final byte[] network;
    private final int prefix;

    private IpCidr(byte[] network, int prefix) {
        this.network = network;
        this.prefix = prefix;
    }

    /** 解析单个 IP 或 CIDR（IPv4 / IPv6）；非法返回 null。 */
    public static IpCidr parse(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
        if (t.isEmpty()) {
            return null;
        }
        int slash = t.indexOf('/');
        String addrPart = slash < 0 ? t : t.substring(0, slash);
        Integer prefix = null;
        if (slash >= 0) {
            try {
                prefix = Integer.parseInt(t.substring(slash + 1).trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (!looksLikeIp(addrPart)) {
            return null;
        }
        try {
            InetAddress a = InetAddress.getByName(addrPart);
            byte[] b = a.getAddress();
            int max = b.length * 8;
            int p = prefix == null ? max : prefix;
            if (p < 0 || p > max) {
                return null;
            }
            return new IpCidr(b, p);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean looksLikeIp(String s) {
        if (s.isEmpty() || s.length() > 64) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(Character.isDigit(c) || c == '.' || c == ':' || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    /** 逗号/空格分隔的 ipMatch 参数 → 列表。 */
    public static List<IpCidr> parseList(String text) {
        List<IpCidr> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        for (String part : text.split("[,\\s]+")) {
            IpCidr c = parse(part);
            if (c != null) {
                out.add(c);
            }
        }
        return out;
    }

    /** 匹配一个地址字面量。 */
    public boolean matches(String ip) {
        IpCidr other = parse(ip);
        if (other == null) {
            return false;
        }
        return matches(other);
    }

    private boolean matches(IpCidr other) {
        if (other.network.length != network.length) {
            return false;
        }
        int full = prefix / 8;
        int rem = prefix % 8;
        for (int i = 0; i < full; i++) {
            if (network[i] != other.network[i]) {
                return false;
            }
        }
        if (rem > 0) {
            int mask = 0xff << (8 - rem);
            return (network[full] & mask) == (other.network[full] & mask);
        }
        return true;
    }

    @Override
    public String toString() {
        return "IpCidr[prefix=" + prefix + "]";
    }
}
