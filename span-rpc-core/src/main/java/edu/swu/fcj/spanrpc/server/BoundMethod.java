package edu.swu.fcj.spanrpc.server;

import edu.swu.fcj.spanrpc.model.ServiceMethod;

import java.lang.reflect.Method;

/** 仅供提供者内部使用的绑定。访问状态只在准备期间调整，绑定本身不执行业务。 */
final class BoundMethod {
    private final ServiceMethod serviceMethod;
    private final Method method;
    private final Object target;

    BoundMethod(ServiceMethod serviceMethod, Object target) {
        this.serviceMethod = serviceMethod;
        this.target = target;
        try {
            method = serviceMethod.newInvocationMethod();
            if (!method.canAccess(target) && !method.trySetAccessible()) {
                throw new IllegalArgumentException("Interface method is inaccessible: " + method);
            }
        } catch (SecurityException | LinkageError e) {
            throw new IllegalArgumentException("Cannot prepare access to " + serviceMethod.signature(), e);
        }
    }

    ServiceMethod serviceMethod() {
        return serviceMethod;
    }

    Method method() {
        return method;
    }

    Object target() {
        return target;
    }
}
