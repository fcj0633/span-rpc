package edu.swu.fcj.spanrpc.config;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** 实例拥有的固定注册中心地址清单。具体 SDK 适配由注册模块负责。 */
public record RegistrySettings(List<RegistryEndpoint> endpoints) {
    public static final int MAX_ENDPOINTS = 32;

    public RegistrySettings {
        Objects.requireNonNull(endpoints, "registry.endpoints");
        if (endpoints.isEmpty() || endpoints.size() > MAX_ENDPOINTS) {
            throw new IllegalArgumentException("registry.endpoints must contain 1 to 32 addresses");
        }
        // 元素为不可变、已校验的 RegistryEndpoint。
        endpoints = List.copyOf(endpoints);
        if (new HashSet<>(endpoints).size() != endpoints.size()) {
            throw new IllegalArgumentException("registry.endpoints contains duplicate addresses");
        }
    }

    @Override
    public String toString() {
        return "RegistrySettings[endpointCount=" + endpoints.size() + "]";
    }
}
