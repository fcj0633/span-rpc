package edu.swu.fcj.spanrpc.config;

import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;

/** 已完成本地校验的引用快照，可信目录和有效策略保持固定。 */
public final class PreparedReference {
    private final MethodCatalog catalog;
    private final IpEndpoint directTarget;
    private final CallPolicy policy;

    PreparedReference(MethodCatalog catalog, IpEndpoint directTarget, CallPolicy policy) {
        this.catalog = catalog;
        this.directTarget = directTarget;
        this.policy = policy;
    }

    public MethodCatalog catalog() { return catalog; }
    public ServiceIdentity identity() { return catalog.identity(); }
    public Class<?> serviceInterface() { return catalog.serviceInterface(); }
    public IpEndpoint directTarget() { return directTarget; }
    public CallPolicy policy() { return policy; }
}
