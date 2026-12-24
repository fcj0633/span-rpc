package edu.swu.fcj.spanrpc.protocol;

import edu.swu.fcj.spanrpc.model.MethodSignature;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;
import java.util.Objects;

public record RequestRoute(ServiceIdentity service, MethodSignature method) {
    public RequestRoute {
        Objects.requireNonNull(service);
        Objects.requireNonNull(method);
    }
}
