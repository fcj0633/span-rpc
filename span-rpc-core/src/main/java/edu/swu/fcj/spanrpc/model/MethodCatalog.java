package edu.swu.fcj.spanrpc.model;

import java.lang.reflect.MalformedParameterizedTypeException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** 按本地可信接口建立并冻结的目录。只有真实业务声明可以提供远程查找键。 */
public final class MethodCatalog {
    private final ServiceIdentity identity;
    private final Class<?> serviceInterface;
    private final Map<MethodSignature, ServiceMethod> wireIndex;
    private final Map<Method, ServiceMethod> localIndex;

    private MethodCatalog(ServiceIdentity identity, Class<?> serviceInterface, Builder builder) {
        this.identity = identity;
        this.serviceInterface = serviceInterface;
        builder.budget.charge((long) builder.wire.size() + builder.local.size());
        wireIndex = Map.copyOf(builder.wire);
        localIndex = Map.copyOf(builder.local);
    }

    /** 仅检查本地声明。没有有效业务方法、声明冲突或反射失败时整体拒绝。 */
    public static MethodCatalog inspect(Class<?> serviceInterface) {
        return inspect(serviceInterface, new DirectoryBudget());
    }

    static MethodCatalog inspect(Class<?> serviceInterface, DirectoryBudget budget) {
        ServiceIdentity identity = ServiceIdentity.of(serviceInterface);
        try {
            Builder builder = new Builder(serviceInterface, budget);
            builder.indexBusinessMethods();
            builder.indexLocalAliases();
            return new MethodCatalog(identity, serviceInterface, builder);
        } catch (TypeNotPresentException | MalformedParameterizedTypeException | LinkageError | SecurityException e) {
            throw new IllegalArgumentException("Cannot inspect service interface " + serviceInterface.getName(), e);
        }
    }

    public ServiceIdentity identity() {
        return identity;
    }

    public Class<?> serviceInterface() {
        return serviceInterface;
    }

    public Map<MethodSignature, ServiceMethod> entries() {
        return wireIndex;
    }

    /** 提供者只接受目录中真实存在的擦除签名。 */
    public Optional<ServiceMethod> find(MethodSignature signature) {
        if (signature == null) {
            throw new IllegalArgumentException("signature must not be null");
        }
        return Optional.ofNullable(wireIndex.get(signature));
    }

    /** 消费者按完整 Method 身份查找，包含已验证的本地覆盖及桥接入口。 */
    public Optional<ServiceMethod> resolveLocal(Method method) {
        if (method == null) {
            throw new IllegalArgumentException("method must not be null");
        }
        return Optional.ofNullable(localIndex.get(method));
    }

    private static boolean publicInstance(Method method) {
        int modifiers = method.getModifiers();
        return Modifier.isPublic(modifiers) && !Modifier.isStatic(modifiers);
    }

    private static boolean realDeclaration(Method method) {
        if (!publicInstance(method) || method.isBridge() || method.isSynthetic()) {
            return false;
        }
        return switch (method.getName()) {
            case "equals" -> method.getParameterCount() != 1 || method.getParameterTypes()[0] != Object.class;
            case "hashCode", "toString" -> method.getParameterCount() != 0;
            default -> true;
        };
    }

    private static boolean strictAncestor(Class<?> parent, Class<?> child) {
        return parent != child && parent.isAssignableFrom(child);
    }

    /** 所有中间状态仅在一次 inspect 中存在，不跨接口或类加载器缓存。 */
    private static final class Builder {
        private static final Comparator<Method> DECLARATION_ORDER = Comparator
                .comparing((Method m) -> m.getDeclaringClass().getName())
                .thenComparing(m -> m.getReturnType().getName());

        private final DirectoryBudget budget;
        private final InterfaceTypeResolver resolver;
        private final Map<Class<?>, InterfaceTypeResolver> bridgeContexts = new HashMap<>();
        private final Set<Method> effective;
        private final List<Method> realMembers;
        private final Map<MethodSignature, ServiceMethod> wire = new HashMap<>();
        private final Map<Method, ServiceMethod> local = new HashMap<>();

        private Builder(Class<?> root, DirectoryBudget budget) {
            this.budget = budget;
            resolver = InterfaceTypeResolver.inspect(root, budget);
            bridgeContexts.put(root, resolver);
            Method[] methods = root.getMethods();
            budget.charge(methods.length);
            effective = new HashSet<>(List.of(methods));
            realMembers = effective.stream().filter(MethodCatalog::realDeclaration).toList();
        }

        private void indexBusinessMethods() {
            var groups = realMembers.stream().collect(Collectors.groupingBy(method -> {
                budget.charge(1L + method.getParameterCount());
                return MethodSignature.from(method);
            }));
            groups.forEach((signature, members) -> {
                budget.charge(members.size());
                if (members.stream().anyMatch(Method::isDefault)) {
                    if (members.stream().anyMatch(m -> Modifier.isAbstract(m.getModifiers()))) {
                        throw new IllegalArgumentException("Conflicting default and abstract methods for " + signature);
                    }
                    return;
                }
                members.sort((left, right) -> {
                    budget.charge(1);
                    int order = DECLARATION_ORDER.compare(left, right);
                    return order != 0 ? order : budget.genericString(left).compareTo(budget.genericString(right));
                });
                ServiceMethod entry = new ServiceMethod(members.stream().map(resolver::resolve).toList(), budget);
                wire.put(signature, entry);
                members.forEach(method -> local.put(method, entry));
            });
            if (wire.isEmpty()) {
                throw new IllegalArgumentException("Service interface has no eligible business method");
            }
        }

        private void indexLocalAliases() {
            // 祖先声明仅用来证明覆盖关系。即使目标是 default，也要记住该来源，避免后续重新放行。
            List<Method> declarations = resolver.interfaces().stream()
                    .flatMap(type -> {
                        Method[] methods = type.getDeclaredMethods();
                        budget.charge(methods.length);
                        return Arrays.stream(methods);
                    })
                    .filter(MethodCatalog::realDeclaration)
                    .toList();
            Map<Method, Optional<ServiceMethod>> bridgeOrigins = new HashMap<>();
            for (Method bridge : effective) {
                budget.charge(1);
                if (bridge.isBridge() && publicInstance(bridge)) {
                    indexBridge(bridge, declarations, bridgeOrigins);
                }
            }
            for (Method ancestor : declarations) {
                budget.charge(1);
                if (effective.contains(ancestor) || !Modifier.isAbstract(ancestor.getModifiers())) {
                    continue;
                }
                Optional<ServiceMethod> target = bridgeOrigins.get(ancestor);
                if (target == null) {
                    target = findOverride(ancestor, true);
                }
                target.ifPresent(entry -> local.put(ancestor, entry));
            }
        }

        private void indexBridge(Method bridge, List<Method> declarations,
                                 Map<Method, Optional<ServiceMethod>> bridgeOrigins) {
            Class<?> owner = bridge.getDeclaringClass();
            // 桥接的目标由声明它的接口确定。后代绑定可能让无关重载看起来具有相同参数。
            var ownerResolver = bridgeContexts.computeIfAbsent(owner, type -> InterfaceTypeResolver.inspect(type, budget));
            budget.charge(declarations.size());
            List<Method> candidates = declarations.stream()
                    .filter(m -> m.getDeclaringClass() == owner && m.getName().equals(bridge.getName()))
                    .filter(m -> bridge.getReturnType().isAssignableFrom(m.getReturnType()))
                    .toList();
            Set<Method> origins = new HashSet<>();
            Set<Method> targets = new HashSet<>();
            for (Method origin : declarations) {
                budget.charge(1L + origin.getParameterCount() + bridge.getParameterCount());
                if (!strictAncestor(origin.getDeclaringClass(), owner)
                        || !origin.getName().equals(bridge.getName())
                        || origin.getReturnType() != bridge.getReturnType()
                        || !Arrays.equals(origin.getParameterTypes(), bridge.getParameterTypes())) {
                    continue;
                }
                for (Method candidate : candidates) {
                    budget.charge(1);
                    if (ownerResolver.isSubsignature(candidate, origin)) {
                        origins.add(origin);
                        targets.add(candidate);
                    }
                }
            }
            if (targets.size() != 1) {
                throw new IllegalArgumentException("Cannot resolve bridge " + bridge.getName() + " to one target");
            }
            Method source = targets.iterator().next();
            Optional<ServiceMethod> entry = bridgeTarget(source);
            entry.ifPresent(value -> local.put(bridge, value));
            for (Method origin : origins) {
                budget.charge(1);
                Optional<ServiceMethod> previous = bridgeOrigins.putIfAbsent(origin, entry);
                if (previous != null && !previous.equals(entry)) {
                    throw new IllegalArgumentException("Conflicting bridge targets for " + origin);
                }
            }
        }

        private Optional<ServiceMethod> bridgeTarget(Method source) {
            if (source.isDefault()) {
                return Optional.empty();
            }
            if (effective.contains(source)) {
                return Optional.of(local.get(source));
            }
            return findOverride(source, false);
        }

        // 普通祖先必须同擦除键。只有已证明的桥接目标才允许沿覆盖关系跨键定位。
        private Optional<ServiceMethod> findOverride(Method origin, boolean requireSameKey) {
            Set<ServiceMethod> matches = new HashSet<>();
            boolean blocked = false;
            for (Method method : realMembers) {
                budget.charge(1L + origin.getParameterCount() + method.getParameterCount());
                if (!strictAncestor(origin.getDeclaringClass(), method.getDeclaringClass())
                        || !method.getName().equals(origin.getName())
                        || (requireSameKey && !Arrays.equals(origin.getParameterTypes(), method.getParameterTypes()))
                        || !origin.getReturnType().isAssignableFrom(method.getReturnType())
                        || !resolver.isSubsignature(method, origin)) {
                    continue;
                }
                if (method.isDefault()) {
                    blocked = true;
                } else {
                    matches.add(local.get(method));
                }
            }
            if (blocked) {
                return Optional.empty();
            }
            if (matches.size() > 1 || (!requireSameKey && matches.isEmpty())) {
                throw new IllegalArgumentException("Cannot determine unique override of " + origin);
            }
            return matches.stream().findFirst();
        }
    }
}
