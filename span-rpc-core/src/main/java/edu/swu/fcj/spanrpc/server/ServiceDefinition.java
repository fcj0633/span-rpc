package edu.swu.fcj.spanrpc.server;

import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.model.MethodSignature;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** 已完成访问准备的本地服务定义。绑定关系不可变，目标对象的线程安全由提供者负责。 */
public final class ServiceDefinition {
    private final MethodCatalog catalog;
    private final Object target;
    private final Map<MethodSignature, BoundMethod> bindings;

    private ServiceDefinition(MethodCatalog catalog, Object target) {
        this.catalog = catalog;
        this.target = target;
        Map<MethodSignature, BoundMethod> prepared = new HashMap<>();
        catalog.entries().forEach((key, method) -> prepared.put(key, new BoundMethod(method, this.target)));
        bindings = Map.copyOf(prepared);
    }

    /** 仅当全部可信声明均可访问时返回定义，不登记服务或调用目标。 */
    public static ServiceDefinition prepare(Class<?> serviceInterface, Object target) {
        if (serviceInterface == null || !serviceInterface.isInterface()) {
            throw new IllegalArgumentException("serviceInterface must be a non-null interface");
        }
        if (target == null || !serviceInterface.isInstance(target)) {
            throw new IllegalArgumentException("target must implement " + serviceInterface.getName());
        }
        return new ServiceDefinition(MethodCatalog.inspect(serviceInterface), target);
    }

    public ServiceIdentity identity() {
        return catalog.identity();
    }

    public Class<?> serviceInterface() {
        return catalog.serviceInterface();
    }

    public MethodCatalog catalog() {
        return catalog;
    }

    Optional<BoundMethod> findBound(MethodSignature signature) {
        if (signature == null) {
            throw new IllegalArgumentException("signature must not be null");
        }
        return Optional.ofNullable(bindings.get(signature));
    }
}
