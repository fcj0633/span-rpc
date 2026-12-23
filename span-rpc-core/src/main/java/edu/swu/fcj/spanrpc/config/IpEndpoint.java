package edu.swu.fcj.spanrpc.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Objects;

/** 标准化数值 IP 和端口。构造只解析字面地址，不访问网络。 */
public final class IpEndpoint {
    private final InetAddress address;
    private final int port;

    private IpEndpoint(InetAddress address, int port) {
        this.address = address;
        this.port = port;
    }

    public static IpEndpoint ofLiteral(String ip, int port) {
        validatePort(port, "ip.port");
        return new IpEndpoint(parseLiteral(ip, "ip.address"), port);
    }

    public InetAddress address() {
        return address;
    }

    public int port() {
        return port;
    }

    static void validatePort(int port, String field) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(field + " must be between 1 and 65535");
        }
    }

    static InetAddress parseLiteral(String ip, String field) {
        Objects.requireNonNull(ip, field);
        if (ip.isEmpty() || ip.length() > 45) {
            throw invalidAddress(field);
        }
        if (ip.indexOf(':') < 0) {
            return parseIpv4(ip, field);
        }
        for (int i = 0; i < ip.length(); i++) {
            char ch = ip.charAt(i);
            if (!(ch >= '0' && ch <= '9' || ch >= 'a' && ch <= 'f'
                    || ch >= 'A' && ch <= 'F' || ch == ':' || ch == '.')) {
                throw invalidAddress(field);
            }
        }
        // IPv6 中的嵌入 IPv4 也必须遵守严格四段十进制规则。
        if (ip.indexOf('.') >= 0) {
            parseIpv4(ip.substring(ip.lastIndexOf(':') + 1), field);
        }
        try {
            // 已确认是仅包含数值地址字符的 IPv6 字面量，JDK 不解析域名。
            return InetAddress.getByName(ip);
        } catch (UnknownHostException invalid) {
            throw invalidAddress(field);
        }
    }

    private static InetAddress parseIpv4(String ip, String field) {
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) {
            throw invalidAddress(field);
        }
        byte[] bytes = new byte[4];
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3 || part.length() > 1 && part.charAt(0) == '0') {
                throw invalidAddress(field);
            }
            int octet = 0;
            for (int j = 0; j < part.length(); j++) {
                char ch = part.charAt(j);
                if (ch < '0' || ch > '9') {
                    throw invalidAddress(field);
                }
                octet = octet * 10 + ch - '0';
            }
            if (octet > 255) {
                throw invalidAddress(field);
            }
            bytes[i] = (byte) octet;
        }
        try {
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException impossible) {
            throw new IllegalStateException("Invalid IPv4 byte length");
        }
    }

    private static IllegalArgumentException invalidAddress(String field) {
        return new IllegalArgumentException(field + " must be a valid IP literal");
    }

    void validateListener() {
        if (address.isMulticastAddress() || isBroadcast(address)) {
            throw new IllegalArgumentException("listen must be a bindable IP address");
        }
    }

    void validateTarget(String field) {
        validateTarget(address, field);
    }

    static void validateTarget(InetAddress address, String field) {
        if (address.isAnyLocalAddress() || address.isMulticastAddress() || isBroadcast(address)) {
            throw new IllegalArgumentException(field + " must be a unicast target address");
        }
    }

    private static boolean isBroadcast(InetAddress address) {
        return address.getHostAddress().equals("255.255.255.255");
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof IpEndpoint endpoint
                && port == endpoint.port && address.equals(endpoint.address);
    }

    @Override
    public int hashCode() {
        return 31 * address.hashCode() + port;
    }

    @Override
    public String toString() {
        return "IpEndpoint[address=" + address.getHostAddress() + ", port=" + port + "]";
    }
}
