package edu.swu.fcj.spanrpc.config;

import edu.swu.fcj.spanrpc.model.ServiceIdentity;
import edu.swu.fcj.spanrpc.server.ServiceDefinition;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 单个服务端实例的固定配置。实际暴露集合与生命周期协调由服务端负责。 */
public final class ServerConfig {
    private final RegistryMode mode;
    private final RegistrySettings registry;
    private final IpEndpoint listen;
    private final IpEndpoint advertised;
    private final SerializationConfig serialization;
    private final LifecycleConfig lifecycle;
    private final TransportConfig transport;

    private ServerConfig(RegistryMode mode, RegistrySettings registry, IpEndpoint listen,
                         IpEndpoint advertised, SerializationConfig serialization, LifecycleConfig lifecycle,
                         TransportConfig transport) {
        this.mode = mode;
        this.registry = registry;
        this.listen = listen;
        this.advertised = advertised;
        this.serialization = serialization;
        this.lifecycle = lifecycle;
        this.transport = transport;
    }

    public static ServerConfig create(RegistryMode mode, RegistrySettings registry, IpEndpoint listen,
                                      IpEndpoint advertised, SerializationConfig serialization) {
        return create(mode, registry, listen, advertised, serialization, null);
    }

    public static ServerConfig create(RegistryMode mode, RegistrySettings registry, IpEndpoint listen,
                                      IpEndpoint advertised, SerializationConfig serialization, LifecycleConfig lifecycle) {
        return create(mode, registry, listen, advertised, serialization, lifecycle, null);
    }

    public static ServerConfig create(RegistryMode mode, RegistrySettings registry, IpEndpoint listen,
                                      IpEndpoint advertised, SerializationConfig serialization, LifecycleConfig lifecycle,
                                      TransportConfig transport) {
        Objects.requireNonNull(mode, "server.mode");
        Objects.requireNonNull(listen, "server.listen");
        mode.validateRegistry(registry);
        listen.validateListener();
        if (mode == RegistryMode.DIRECT && advertised != null) {
            throw new IllegalArgumentException("server.advertised is not applicable in DIRECT mode");
        }
        if (mode == RegistryMode.NACOS) {
            Objects.requireNonNull(advertised, "server.advertised is required in NACOS mode");
            advertised.validateTarget("server.advertised");
        }
        return new ServerConfig(mode, registry, listen, advertised,
                serialization == null ? SerializationConfig.defaults() : serialization,
                lifecycle == null ? LifecycleConfig.defaults() : lifecycle,
                transport == null ? TransportConfig.defaults() : transport);
    }

    /** 复用可信服务绑定准备，并在配置边界提供固定安全诊断。 */
    public ServiceDefinition prepareExposure(Class<?> serviceInterface, Object target) {
        Objects.requireNonNull(serviceInterface, "exposure.serviceInterface");
        Objects.requireNonNull(target, "exposure.target");
        if (!serviceInterface.isInterface()) {
            throw new IllegalArgumentException("exposure.serviceInterface must be an interface");
        }
        if (!serviceInterface.isInstance(target)) {
            throw new IllegalArgumentException("exposure.target must implement serviceInterface");
        }
        try {
            return ServiceDefinition.prepare(serviceInterface, target);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("exposure.serviceInterface has invalid method declarations or bindings");
        }
    }

    /** 角色所有者在合法生命周期边界提供当前定义集合，按完整身份冻结。 */
    public Map<ServiceIdentity, ServiceDefinition> freezeExposures(List<ServiceDefinition> definitions) {
        Objects.requireNonNull(definitions, "exposures");
        Map<ServiceIdentity, ServiceDefinition> snapshot = new HashMap<>();
        for (ServiceDefinition definition : List.copyOf(definitions)) {
            if (snapshot.putIfAbsent(definition.identity(), definition) != null) {
                throw new IllegalArgumentException("exposures contains duplicate service identity");
            }
        }
        return Map.copyOf(snapshot);
    }

    public RegistryMode mode() { return mode; }
    public RegistrySettings registry() { return registry; }
    public IpEndpoint listen() { return listen; }
    public IpEndpoint advertised() { return advertised; }
    public SerializationConfig serialization() { return serialization; }
    public LifecycleConfig lifecycle() { return lifecycle; }
    public TransportConfig transport() { return transport; }
}
