package edu.swu.fcj.spanrpc.config;

import java.util.Objects;

/** 本地引用声明。模式适用性由固定的客户端配置确认。 */
public record ReferenceConfig(Class<?> serviceInterface, IpEndpoint directTarget, CallOverrides overrides) {
    public ReferenceConfig {
        Objects.requireNonNull(serviceInterface, "reference.serviceInterface");
        if (!serviceInterface.isInterface()) {
            throw new IllegalArgumentException("reference.serviceInterface must be an interface");
        }
        if (directTarget != null) {
            directTarget.validateTarget("reference.directTarget");
        }
    }
}
