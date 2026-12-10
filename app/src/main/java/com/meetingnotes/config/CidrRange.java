package com.meetingnotes.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.regex.Pattern;

/**
 * P5-C1：单个 IP 网段（IPv4/IPv6 统一按字节比较）。
 *
 * <p>口径（写死）：
 * <ul>
 *   <li>支持两种写法：{@code 10.0.0.0/8} 与裸 IP（本机回环地址 → /32；{@code ::1} → /128）；</li>
 *   <li>只接受 **IP 字面量**：含冒号按 IPv6 字面量解析，IPv4 用点分四段形态；主机名/DNS 一律判非法
 *       （{@link InetAddress#getByName(String)} 对主机名会做 DNS，这里先挡掉）；</li>
 *   <li>网段前缀超出地址位宽（IPv4 33、IPv6 129）→ 非法；解析失败返回 {@code null}，由调用方忽略并告警。</li>
 * </ul>
 *
 * <p>为什么不用 {@code InetAddress} 自带的 {@code isReachable}/网段工具：JDK 没有 CIDR 匹配 API，
 * 这里按位掩码比较（网络字节序），IPv4-mapped IPv6（::ffff:10.0.0.1）由 JDK 归一化成 4 字节，与 IPv4 网段可匹配。
 */
public final class CidrRange {

    private static final Pattern IPV4_LITERAL = Pattern.compile("^(\\d{1,3}\\.){3}\\d{1,3}$");

    private final byte[] network;
    private final int prefixBits;

    private CidrRange(byte[] network, int prefixBits) {
        this.network = network;
        this.prefixBits = prefixBits;
    }

    /** 解析 CIDR；非法（空、主机名、前缀越界）返回 null。 */
    public static CidrRange parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        int slash = text.indexOf('/');
        String addressPart = slash < 0 ? text : text.substring(0, slash);
        InetAddress address = parseAddress(addressPart);
        if (address == null) {
            return null;
        }
        byte[] bytes = address.getAddress();
        int maxBits = bytes.length * 8;
        int bits = maxBits;
        if (slash >= 0) {
            String prefixPart = text.substring(slash + 1);
            if (!prefixPart.matches("\\d{1,3}")) {
                return null;
            }
            bits = Integer.parseInt(prefixPart);
            if (bits > maxBits) {
                return null;
            }
        }
        return new CidrRange(mask(bytes, bits), bits);
    }

    /** 解析 IP 字面量；主机名/非法值返回 null。 */
    public static InetAddress parseAddress(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        boolean ipv4 = IPV4_LITERAL.matcher(text).matches();
        if (!ipv4 && !text.contains(":")) {
            return null; // 只有点分四段或含冒号的才可能是 IP 字面量；其余（主机名）一律拒绝，避免 DNS
        }
        if (ipv4 && !validIpv4Octets(text)) {
            return null;
        }
        try {
            return InetAddress.getByName(text);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** 地址是否落在本网段内（地址族不同直接 false）。 */
    public boolean matches(InetAddress address) {
        if (address == null) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length != network.length) {
            return false;
        }
        return Arrays.equals(network, mask(bytes, prefixBits));
    }

    public int prefixBits() {
        return prefixBits;
    }

    private static boolean validIpv4Octets(String text) {
        for (String part : text.split("\\.", -1)) {
            if (part.isEmpty() || part.length() > 3 || Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    private static byte[] mask(byte[] bytes, int bits) {
        byte[] out = bytes.clone();
        int fullBytes = bits / 8;
        int remainder = bits % 8;
        for (int i = 0; i < out.length; i++) {
            if (i < fullBytes) {
                continue;
            }
            if (i == fullBytes && remainder > 0) {
                out[i] = (byte) (out[i] & (0xFF << (8 - remainder)));
            } else {
                out[i] = 0;
            }
        }
        return out;
    }
}
