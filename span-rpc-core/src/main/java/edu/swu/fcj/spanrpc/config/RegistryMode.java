package edu.swu.fcj.spanrpc.config;

/** 各运行实例独立选择的注册发现模式。 */
public enum RegistryMode {
    DIRECT, NACOS;

    void validateRegistry(RegistrySettings registry) {
        if (this == DIRECT && registry != null) {
            throw new IllegalArgumentException("registry is not applicable in DIRECT mode");
        }
        if (this == NACOS && registry == null) {
            throw new IllegalArgumentException("registry is required in NACOS mode");
        }
    }

    void validateOverrides(CallOverrides overrides) {
        if (this == DIRECT && overrides != null && overrides.balance() != null) {
            throw new IllegalArgumentException("balance is not applicable in DIRECT mode");
        }
    }
}
