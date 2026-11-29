package com.meetingnotes.web;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * T4.109/C7：限流身份解析纯函数（不启 Spring）——默认关闭零行为变化；开启后只在可信代理内读头、
 * 只信合法 IP 字面量（垃圾头回退 peer）、CIDR 网段匹配、解析失败条目忽略。
 */
class RateLimitIdentityTest {

    /** 与 application.yml / .env.example 默认一致的可信代理集合。 */
    private static final List<String> DEFAULT_PROXIES =
            List.of("127.0.0.1", "::1", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16");

    /** ① 默认关闭：一律 peer，行为与 getRemoteAddr() 完全一致（带不带伪造头都一样）。 */
    @Test
    void trustOffAlwaysReturnsPeer() {
        assertEquals("10.9.9.9", RateLimitIdentity.resolve("10.9.9.9", "1.2.3.4", false, DEFAULT_PROXIES));
        assertEquals("10.9.9.9", RateLimitIdentity.resolve("10.9.9.9", null, false, DEFAULT_PROXIES));
        assertEquals("10.9.9.9", RateLimitIdentity.resolve("10.9.9.9", "1.2.3.4", false, null));
    }

    /** ② 开启 + peer 不可信：返回 peer（防伪造——只有来自可信代理的请求才读头）。 */
    @Test
    void trustOnUntrustedPeerIgnoresHeader() {
        assertEquals("8.8.8.8", RateLimitIdentity.resolve("8.8.8.8", "1.2.3.4", true, DEFAULT_PROXIES));
    }

    /** ③ 开启 + 可信 + 无头/空白头：返回 peer。 */
    @Test
    void trustOnTrustedPeerWithoutHeaderReturnsPeer() {
        assertEquals("127.0.0.1", RateLimitIdentity.resolve("127.0.0.1", null, true, DEFAULT_PROXIES));
        assertEquals("127.0.0.1", RateLimitIdentity.resolve("127.0.0.1", "   ", true, DEFAULT_PROXIES));
    }

    /** ④ 开启 + 可信 + 单段合法头：取该 IP（IPv4 与 IPv6 字面量都认）。 */
    @Test
    void trustOnTrustedPeerWithSingleValidHeader() {
        assertEquals("1.2.3.4", RateLimitIdentity.resolve("127.0.0.1", "1.2.3.4", true, DEFAULT_PROXIES));
        assertEquals("2001:db8::5", RateLimitIdentity.resolve("127.0.0.1", "2001:db8::5", true, DEFAULT_PROXIES));
    }

    /** ⑤ 多段 X-Forwarded-For：取第一段（1.2.3.4）。 */
    @Test
    void multiSegmentHeaderTakesFirstSegment() {
        assertEquals("1.2.3.4", RateLimitIdentity.resolve("127.0.0.1", "1.2.3.4, 10.0.0.5", true, DEFAULT_PROXIES));
    }

    /** ⑥ 垃圾头：不是合法 IPv4/IPv6 字面量 → 不信任，回退 peer。 */
    @Test
    void garbageHeaderFallsBackToPeer() {
        assertEquals("127.0.0.1", RateLimitIdentity.resolve("127.0.0.1", "not-an-ip", true, DEFAULT_PROXIES));
        assertEquals("127.0.0.1", RateLimitIdentity.resolve("127.0.0.1", "1:2:3:4:5:6:7:8:9", true, DEFAULT_PROXIES));
    }

    /** ⑦ CIDR 匹配：172.16.5.9 命中 172.16.0.0/12；解析失败条目忽略，不影响其余条目。 */
    @Test
    void cidrEntriesMatch() {
        assertEquals("9.9.9.9", RateLimitIdentity.resolve("172.16.5.9", "9.9.9.9", true, DEFAULT_PROXIES));
        assertEquals("8.8.4.4", RateLimitIdentity.resolve("192.168.1.7", "8.8.4.4", true, List.of("192.168.0.0/16")));
        assertEquals("5.5.5.5", RateLimitIdentity.resolve("10.1.2.3", "5.5.5.5", true, List.of("banana/24", "10.0.0.0/8")));
    }

    /** 补充：::1 与 0:0:0:0:0:0:0:1 是同一地址（Tomcat 可能返回全展开形式），精确匹配必须等价。 */
    @Test
    void ipv6CanonicalEquivalenceForExactEntry() {
        assertEquals("9.9.9.9", RateLimitIdentity.resolve("0:0:0:0:0:0:0:1", "9.9.9.9", true, DEFAULT_PROXIES));
    }
}
