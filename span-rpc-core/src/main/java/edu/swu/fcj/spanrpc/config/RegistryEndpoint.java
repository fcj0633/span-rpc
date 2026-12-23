package edu.swu.fcj.spanrpc.config;

import java.net.InetAddress;
import java.util.Locale;
import java.util.Objects;

/** 注册中心的语法已校验地址，域名保留未解析状态。 */
public record RegistryEndpoint(String host, int port) {
    public RegistryEndpoint {
        IpEndpoint.validatePort(port, "registry.port");
        host = normalizeHost(host);
    }

    public static RegistryEndpoint of(String host, int port) {
        return new RegistryEndpoint(host, port);
    }

    private static String normalizeHost(String host) {
        Objects.requireNonNull(host, "registry.host");
        if (host.isEmpty() || host.length() > 253) {
            throw invalidHost();
        }
        if (host.indexOf(':') >= 0 || host.chars().allMatch(ch -> ch == '.' || ch >= '0' && ch <= '9')) {
            InetAddress address = IpEndpoint.parseLiteral(host, "registry.host");
            IpEndpoint.validateTarget(address, "registry.host");
            return address.getHostAddress();
        }
        String name = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        for (String label : name.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63
                    || !asciiAlnum(label.charAt(0)) || !asciiAlnum(label.charAt(label.length() - 1))) {
                throw invalidHost();
            }
            for (int i = 0; i < label.length(); i++) {
                char ch = label.charAt(i);
                if (!asciiAlnum(ch) && ch != '-') {
                    throw invalidHost();
                }
            }
        }
        return host.toLowerCase(Locale.ROOT);
    }

    private static boolean asciiAlnum(char ch) {
        return ch >= 'A' && ch <= 'Z' || ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9';
    }

    private static IllegalArgumentException invalidHost() {
        return new IllegalArgumentException("registry.host must be a valid IP literal or DNS name");
    }

    @Override
    public String toString() {
        return "RegistryEndpoint[port=" + port + "]";
    }
}
