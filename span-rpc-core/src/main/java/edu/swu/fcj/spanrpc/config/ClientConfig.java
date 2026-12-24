package edu.swu.fcj.spanrpc.config;

import edu.swu.fcj.spanrpc.model.MethodCatalog;
import java.util.Objects;

/** 单个客户端实例的有效配置。所有实例级设置在创建时固定。 */
public final class ClientConfig {
    public static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = 3000;

    private final RegistryMode mode;
    private final RegistrySettings registry;
    private final int connectTimeoutMillis;
    private final CallPolicy defaultPolicy;
    private final SerializationConfig serialization;
    private final LifecycleConfig lifecycle;
    private final TransportConfig transport;

    private ClientConfig(RegistryMode mode, RegistrySettings registry, int connectTimeoutMillis,
                         CallPolicy defaultPolicy, SerializationConfig serialization, LifecycleConfig lifecycle,
                         TransportConfig transport) {
        this.mode = mode;
        this.registry = registry;
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.defaultPolicy = defaultPolicy;
        this.serialization = serialization;
        this.lifecycle = lifecycle;
        this.transport = transport;
    }

    public static ClientConfig create(RegistryMode mode, RegistrySettings registry, Integer connectTimeoutMillis,
                                      CallOverrides overrides, SerializationConfig serialization) {
        return create(mode, registry, connectTimeoutMillis, overrides, serialization, null);
    }

    public static ClientConfig create(RegistryMode mode, RegistrySettings registry, Integer connectTimeoutMillis,
                                      CallOverrides overrides, SerializationConfig serialization, LifecycleConfig lifecycle) {
        return create(mode, registry, connectTimeoutMillis, overrides, serialization, lifecycle, null);
    }

    public static ClientConfig create(RegistryMode mode, RegistrySettings registry, Integer connectTimeoutMillis,
                                      CallOverrides overrides, SerializationConfig serialization, LifecycleConfig lifecycle,
                                      TransportConfig transport) {
        Objects.requireNonNull(mode, "client.mode");
        mode.validateRegistry(registry);
        mode.validateOverrides(overrides);
        int connect = connectTimeoutMillis == null ? DEFAULT_CONNECT_TIMEOUT_MILLIS : connectTimeoutMillis;
        if (connect <= 0) {
            throw new IllegalArgumentException("client.connectTimeoutMillis must be positive");
        }
        return new ClientConfig(mode, registry, connect, CallPolicy.defaults().override(overrides),
                serialization == null ? SerializationConfig.defaults() : serialization,
                lifecycle == null ? LifecycleConfig.defaults() : lifecycle,
                transport == null ? TransportConfig.defaults() : transport);
    }

    /** 只准备可信声明和有效策略。实际角色接纳、代理创建及网络操作由调用层负责。 */
    public PreparedReference prepareReference(ReferenceConfig reference) {
        Objects.requireNonNull(reference, "reference");
        if (mode == RegistryMode.DIRECT && reference.directTarget() == null) {
            throw new IllegalArgumentException("reference.directTarget is required in DIRECT mode");
        }
        if (mode == RegistryMode.NACOS && reference.directTarget() != null) {
            throw new IllegalArgumentException("reference.directTarget is not applicable in NACOS mode");
        }
        mode.validateOverrides(reference.overrides());
        CallPolicy policy = defaultPolicy.override(reference.overrides());
        MethodCatalog catalog;
        try {
            catalog = MethodCatalog.inspect(reference.serviceInterface());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("reference.serviceInterface has invalid method declarations");
        }
        return new PreparedReference(catalog, reference.directTarget(), policy);
    }

    public RegistryMode mode() { return mode; }
    public RegistrySettings registry() { return registry; }
    public int connectTimeoutMillis() { return connectTimeoutMillis; }
    public CallPolicy defaultPolicy() { return defaultPolicy; }
    public SerializationConfig serialization() { return serialization; }
    public LifecycleConfig lifecycle() { return lifecycle; }
    public TransportConfig transport() { return transport; }
}
