package com.meetingnotes.config;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P5-C1：CIDR 网段解析与匹配的边界矩阵（K-76：数字/解析类必须覆盖边界）。
 * 覆盖默认三段 10/8、172.16/12、127.0.0.1，非法输入，IPv6，以及"地址族不同不匹配"。
 */
class CidrRangeTest {

    private static boolean match(String cidr, String address) throws Exception {
        CidrRange range = CidrRange.parse(cidr);
        assertNotNull(range, "应能解析 CIDR: " + cidr);
        return range.matches(InetAddress.getByName(address));
    }

    @Test
    void tenSlashEightBoundaries() throws Exception {
        assertTrue(match("10.0.0.0/8", "10.0.0.0"));
        assertTrue(match("10.0.0.0/8", "10.1.2.3"));
        assertTrue(match("10.0.0.0/8", "10.255.255.255"));
        assertFalse(match("10.0.0.0/8", "9.255.255.255"));
        assertFalse(match("10.0.0.0/8", "11.0.0.0"));
        assertFalse(match("10.0.0.0/8", "172.16.0.1"));
    }

    @Test
    void oneSevenTwoSixteenSlashTwelveBoundaries() throws Exception {
        assertTrue(match("172.16.0.0/12", "172.16.0.0"));
        assertTrue(match("172.16.0.0/12", "172.20.5.6"));
        assertTrue(match("172.16.0.0/12", "172.31.255.255"));
        assertFalse(match("172.16.0.0/12", "172.15.255.255"));
        assertFalse(match("172.16.0.0/12", "172.32.0.0"));
        assertFalse(match("172.16.0.0/12", "10.0.0.1"));
    }

    @Test
    void bareLoopbackIsSlashThirtyTwo() throws Exception {
        CidrRange range = CidrRange.parse("127.0.0.1");
        assertNotNull(range);
        assertEquals(32, range.prefixBits(), "裸 IPv4 视为 /32");
        assertTrue(range.matches(InetAddress.getByName("127.0.0.1")));
        assertFalse(range.matches(InetAddress.getByName("127.0.0.2")), "裸 IP 不是 /8");
    }

    @Test
    void ipv6LiteralAndCidr() throws Exception {
        assertTrue(match("::1", "::1"));
        assertFalse(match("::1", "::2"));
        assertTrue(match("fd00::/8", "fd00::1"));
        assertFalse(match("fd00::/8", "fe80::1"));
        assertFalse(match("127.0.0.1", "::1"), "地址族不同必须不匹配");
    }

    @Test
    void invalidInputsAreRejectedInsteadOfOpeningUp() {
        for (String raw : new String[]{null, "", "   ", "abc", "localhost", "example.com",
                "10.0.0.0/33", "10.0.0.0/-1", "10.0.0.0/8/9", "300.1.1.1", "10.0.0", "::1/129"}) {
            assertNull(CidrRange.parse(raw), "非法输入必须返回 null（fail-closed）：" + raw);
        }
    }

    @Test
    void hostnameIsNotResolvedByDns() {
        assertNull(CidrRange.parseAddress("localhost"));
        assertNull(CidrRange.parseAddress("example.com"));
        assertNotNull(CidrRange.parseAddress("10.1.2.3"));
    }

    @Test
    void zeroPrefixMatchesEverythingOfSameFamily() throws Exception {
        assertTrue(match("0.0.0.0/0", "8.8.8.8"));
        assertTrue(match("0.0.0.0/0", "172.20.0.1"));
    }
}