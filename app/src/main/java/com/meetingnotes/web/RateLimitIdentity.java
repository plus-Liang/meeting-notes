package com.meetingnotes.web;

import java.util.Arrays;
import java.util.List;

/**
 * T4.109/C7：限流身份解析（纯函数、无 Spring 依赖，逐字按卡面规则实现，不加额外启发式）：①trustForwardedFor=false（默认）
 * → 一律 peerAddr（行为与 getRemoteAddr() 完全一致）；②开启且 peer 不在可信代理集合 → peerAddr（防伪造：只有可信代理来的
 * 请求才读头）；③可信但 X-Forwarded-For 空/空白 → peerAddr；④否则取 XFF 第一段（逗号切分、trim），不是合法 IPv4/IPv6
 * 字面量 → peerAddr（不信任垃圾值）。trustedProxies 支持精确 IP 与 CIDR（如 10.0.0.0/8），解析失败条目直接忽略；IP/CIDR 全手工解析：不引依赖、绝不触发 DNS（XFF 是客户端可控输入）。
 */
final class RateLimitIdentity {
    private RateLimitIdentity() {}
    static String resolve(String peerAddr, String forwardedForHeader, boolean trustForwardedFor, List<String> trustedProxies) {
        if (!trustForwardedFor || !isTrustedProxy(peerAddr, trustedProxies)) { return peerAddr; } // 规则 1/2
        if (forwardedForHeader == null || forwardedForHeader.isBlank()) { return peerAddr; } // 规则 3
        String first = forwardedForHeader.split(",", 2)[0].trim();
        return parseIp(first) != null ? first : peerAddr; // 规则 4：垃圾值不信任
    }
    /** peer 命中可信集合（精确 IP 或 CIDR）？peer 解析失败=不可信；解析失败条目忽略；v4 网段不匹配 v6 地址。 */
    private static boolean isTrustedProxy(String peerAddr, List<String> trustedProxies) {
        byte[] ip = parseIp(peerAddr); if (ip == null || trustedProxies == null) { return false; }
        for (String entry : trustedProxies) {
            if (entry == null || entry.isBlank()) { continue; } entry = entry.trim();
            int slash = entry.indexOf('/'); byte[] base = parseIp(slash < 0 ? entry : entry.substring(0, slash));
            if (base == null || base.length != ip.length) { continue; } // 解析失败项忽略；v4 网段不匹配 v6 地址
            int prefix = slash < 0 ? base.length * 8 : prefixLen(entry, base.length * 8);
            if (prefix >= 0 && cidrMatch(ip, base, prefix)) { return true; }
        }
        return false;
    }
    /** CIDR 前缀长度；缺失/非数字/越界 → -1（该条忽略）。 */
    private static int prefixLen(String entry, int bits) {
        try { int p = Integer.parseInt(entry.substring(entry.indexOf('/') + 1)); return p >= 0 && p <= bits ? p : -1; }
        catch (RuntimeException e) { return -1; } // NumberFormatException
    }
    /** 前 prefix 位按位比较（调用方已保证等长、prefix 在范围内）。 */
    private static boolean cidrMatch(byte[] ip, byte[] base, int prefix) {
        int full = prefix / 8, rem = prefix % 8;
        for (int i = 0; i < full; i++) { if (ip[i] != base[i]) { return false; } }
        return rem == 0 || ((ip[full] ^ base[full]) & (0xFF << (8 - rem))) == 0;
    }
    /** 解析 IPv4/IPv6 字面量为字节（4/16 字节）；非法返回 null。手工解析，绝不触发 DNS。 */
    static byte[] parseIp(String s) {
        return s == null || s.isEmpty() ? null : s.indexOf(':') >= 0 ? parseIpv6(s) : parseIpv4(s);
    }
    private static byte[] parseIpv4(String s) {
        String[] parts = s.split("\\.", -1); if (parts.length != 4) { return null; }
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) { return null; }
            int v = 0;
            for (int j = 0; j < p.length(); j++) { char c = p.charAt(j); if (c < '0' || c > '9') { return null; } v = v * 10 + (c - '0'); }
            if (v > 255) { return null; } out[i] = (byte) v;
        }
        return out;
    }
    /** v6 字面量（:: 压缩 + 末段内嵌 IPv4）→ 16 字节；非法返回 null；不支持 zone id。 */
    private static byte[] parseIpv6(String s) {
        if (s.indexOf('%') >= 0) { return null; }
        int dc = s.indexOf("::"); if (dc >= 0 && s.indexOf("::", dc + 1) >= 0) { return null; } // 多个 ::
        byte[] h = groups(dc < 0 ? s : s.substring(0, dc)), t = groups(dc < 0 ? "" : s.substring(dc + 2));
        int total = h == null || t == null ? -1 : h.length + t.length;
        if (total < 0 || (dc < 0 ? total != 16 : total >= 16)) { return null; } // "::" 压缩必须真的留出空位
        byte[] out = new byte[16]; System.arraycopy(h, 0, out, 0, h.length); System.arraycopy(t, 0, out, 16 - t.length, t.length);
        return out;
    }
    /** 「:」分隔的一组 v6 段（可含一个末段 IPv4）→ 字节；空串 → 0 字节；非法 → null。 */
    private static byte[] groups(String s) {
        if (s.isEmpty()) { return new byte[0]; }
        String[] parts = s.split(":", -1); byte[] out = new byte[parts.length * 2 + 2]; int n = 0;
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.indexOf('.') >= 0) { // 内嵌 IPv4 只允许最后一段
                byte[] v4 = i == parts.length - 1 ? parseIpv4(p) : null; if (v4 == null) { return null; }
                System.arraycopy(v4, 0, out, n, 4); n += 4;
            } else {
                if (p.isEmpty() || p.length() > 4) { return null; } int v = 0;
                for (int j = 0; j < p.length(); j++) { int d = hexVal(p.charAt(j)); if (d < 0) { return null; } v = (v << 4) | d; }
                out[n++] = (byte) (v >>> 8); out[n++] = (byte) v;
            }
        }
        return Arrays.copyOf(out, n);
    }
    /** 0–15；非 ASCII 十六进制字符 → -1（不收 Unicode 数字）。 */
    private static int hexVal(char c) {
        return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
    }
}
