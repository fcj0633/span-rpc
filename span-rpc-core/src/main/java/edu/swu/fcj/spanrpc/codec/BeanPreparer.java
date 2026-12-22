package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.TypeShape;
import java.lang.annotation.Annotation;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.*;
import java.util.*;

/** 公开访问器配对、真实桥接证据及固定元数句柄准备。 */
final class BeanPreparer {
    private record Candidate(String name, boolean write) {}
    private record Accessors(List<Method> reads, List<Method> writes) {
        Accessors() { this(new ArrayList<>(), new ArrayList<>()); }
        List<Method> direction(boolean write) { return write ? writes : reads; }
    }

    private final PrepareBudget budget;
    private final ShapeResolver resolver;
    private final int maxChars;

    BeanPreparer(PrepareBudget budget, ShapeResolver resolver, int maxChars) {
        this.budget = budget;
        this.resolver = resolver;
        this.maxChars = maxChars;
    }

    BeanAccess prepare(TypeShape root, Class<?> type) {
        try {
            var lookup = MethodHandles.publicLookup();
            lookup.accessClass(type);
            var constructor = lookup.unreflectConstructor(type.getConstructor()).asFixedArity();
            Field[] fields = type.getFields();
            budget.charge(fields.length);
            for (Field field : fields) {
                if (!Modifier.isStatic(field.getModifiers())) throw new UnsupportedShape(PlanReason.PROPERTY);
            }

            var context = resolver.new Context(root);
            var properties = new TreeMap<String, Accessors>();
            var bridges = new ArrayList<Method>();
            Method[] methods = type.getMethods();
            budget.charge(methods.length);
            for (Method method : methods) {
                Candidate candidate = candidate(method);
                if (candidate == null) continue;
                if (method.isBridge()) {
                    bridges.add(method);
                    continue;
                }
                require(!method.isSynthetic(), PlanReason.PROPERTY);
                checkName(candidate.name());
                var accessors = properties.get(candidate.name());
                if (accessors == null) {
                    if (properties.size() == budget.limits.maxProperties()) {
                        throw PrepareBudget.limit("Preparation property limit exceeded");
                    }
                    accessors = new Accessors();
                    properties.put(candidate.name(), accessors);
                }
                var direction = accessors.direction(candidate.write());
                budget.charge(direction.size() + 1L);
                if (!direction.contains(method)) direction.add(method);
            }
            require(!properties.isEmpty(), PlanReason.PROPERTY);
            for (var entry : properties.entrySet()) {
                budget.charge(1);
                require(entry.getValue().reads().size() == 1 && entry.getValue().writes().size() == 1,
                        PlanReason.PROPERTY);
            }
            for (Method bridge : bridges) {
                budget.charge(1);
                Method target = bridgeTarget(bridge);
                Candidate candidate = candidate(bridge);
                Accessors accessors = properties.get(candidate.name());
                require(accessors != null, PlanReason.PROPERTY);
                Method selected = accessors.direction(candidate.write()).getFirst();
                require(target.getName().equals(selected.getName())
                        && target.getDeclaringClass().isAssignableFrom(selected.getDeclaringClass())
                        && compatible(target, selected, context), PlanReason.PROPERTY);
            }
            scanAnnotations(context, properties.keySet());

            budget.charge(properties.size());
            var slots = new ArrayList<PropertySlot>(properties.size());
            var names = new HashMap<String, Integer>();
            for (var entry : properties.entrySet()) {
                String name = entry.getKey();
                try {
                    Method read = entry.getValue().reads().getFirst(), write = entry.getValue().writes().getFirst();
                    TypeShape readType = context.propertyType(read), writeType = context.propertyType(write);
                    require(resolver.complete(readType) && resolver.complete(writeType), PlanReason.UNBOUND);
                    require(budget.same(readType, writeType), PlanReason.CONFLICT);
                    Class<?> restored = ValueTypes.recoveryClass(resolver.erasure(readType));
                    if (!read.getReturnType().isAssignableFrom(restored)
                            || !write.getParameterTypes()[0].isAssignableFrom(restored)) {
                        throw new PlanFailure(PlanFailure.Reason.INTERNAL, "Prepared property erasure mismatch");
                    }
                    names.put(name, slots.size());
                    slots.add(new PropertySlot(name, readType, lookup.unreflect(read).asFixedArity(),
                            lookup.unreflect(write).asFixedArity()));
                } catch (UnsupportedShape unsupported) {
                    throw unsupported.at("property:" + name);
                }
            }
            budget.charge(2L * slots.size());
            return new BeanAccess(type, constructor, slots, names);
        } catch (IllegalAccessException | NoSuchMethodException e) {
            throw new UnsupportedShape(PlanReason.ACCESS);
        }
    }

    private void checkName(String name) {
        budget.charge(name.length());
        require(name.length() <= maxChars, PlanReason.PROPERTY);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isHighSurrogate(c)) {
                require(i + 1 < name.length() && Character.isLowSurrogate(name.charAt(++i)), PlanReason.PROPERTY);
            } else require(!Character.isLowSurrogate(c), PlanReason.PROPERTY);
        }
    }

    private static void require(boolean condition, PlanReason reason) {
        if (!condition) throw new UnsupportedShape(reason);
    }

    private static boolean publicInstance(Method method) {
        int modifiers = method.getModifiers();
        return Modifier.isPublic(modifiers) && !Modifier.isStatic(modifiers);
    }

    private static boolean real(Method method) {
        return !method.isBridge() && !method.isSynthetic();
    }

    private Candidate candidate(Method method) {
        if (!publicInstance(method) || method.getDeclaringClass() == Object.class) return null;
        String name = method.getName();
        int count = method.getParameterCount();
        budget.charge(1L + count);
        if (name.startsWith("is") && name.length() > 2 && Character.isUpperCase(name.charAt(2)) && count == 0) {
            require(method.getReturnType() == boolean.class, PlanReason.PROPERTY);
            return new Candidate(decapitalize(name.substring(2)), false);
        }
        if (name.length() <= 3) return null;
        if (name.startsWith("get") && count == 0) {
            require(method.getReturnType() != void.class, PlanReason.PROPERTY);
            return new Candidate(decapitalize(name.substring(3)), false);
        }
        if (name.startsWith("set") && count == 1) {
            require(method.getReturnType() == void.class, PlanReason.PROPERTY);
            return new Candidate(decapitalize(name.substring(3)), true);
        }
        if ((name.startsWith("get") && count == 1 || name.startsWith("set") && count == 2)
                && method.getParameterTypes()[0] == int.class) throw new UnsupportedShape(PlanReason.PROPERTY);
        return null;
    }

    private static String decapitalize(String name) {
        if (name.length() > 1 && Character.isUpperCase(name.charAt(0)) && Character.isUpperCase(name.charAt(1))) {
            return name;
        }
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private boolean sameErasure(Method a, Method b) {
        budget.charge(1L + a.getParameterCount() + b.getParameterCount());
        return a.getName().equals(b.getName()) && a.getReturnType() == b.getReturnType()
                && Arrays.equals(a.getParameterTypes(), b.getParameterTypes());
    }

    private boolean compatible(Method origin, Method target, ShapeResolver.Context context) {
        TypeShape left = context.propertyType(origin), right = context.propertyType(target);
        return budget.same(left, right) || origin.getParameterCount() == 0 && resolver.narrower(right, left, true);
    }

    private Method bridgeTarget(Method bridge) {
        Class<?> owner = bridge.getDeclaringClass();
        var context = resolver.new Context(resolver.symbolic(owner));
        var origins = new ArrayList<Method>();
        for (Class<?> parent : context.classes()) {
            budget.charge(1);
            if (parent == owner) continue;
            Method[] methods = parent.getDeclaredMethods();
            budget.charge(methods.length);
            for (Method method : methods) {
                if (publicInstance(method) && real(method) && sameErasure(method, bridge)) origins.add(method);
            }
        }
        require(!origins.isEmpty(), PlanReason.PROPERTY);
        Method target = null;
        Method[] methods = owner.getMethods();
        budget.charge(methods.length);
        for (Method method : methods) {
            if (!real(method) || !publicInstance(method) || !method.getName().equals(bridge.getName())
                    || method.getParameterCount() != bridge.getParameterCount() || sameErasure(method, bridge)
                    || !bridge.getReturnType().isAssignableFrom(method.getReturnType())) continue;
            if (method.getParameterCount() == 1
                    && !bridge.getParameterTypes()[0].isAssignableFrom(method.getParameterTypes()[0])) continue;
            boolean proven = true;
            for (Method origin : origins) {
                budget.charge(1);
                if (!compatible(origin, method, context)) {
                    proven = false;
                    break;
                }
            }
            if (proven) {
                require(target == null || target.equals(method), PlanReason.PROPERTY);
                target = method;
            }
        }
        require(target != null, PlanReason.PROPERTY);
        return target;
    }

    private void scanAnnotations(ShapeResolver.Context context, Set<String> properties) {
        for (Class<?> type : context.classes()) {
            budget.charge(1);
            checkAnnotations(type.getDeclaredAnnotations());
            Field[] fields = type.getDeclaredFields();
            budget.charge(fields.length);
            for (Field field : fields) {
                if (!Modifier.isStatic(field.getModifiers()) && properties.contains(field.getName())) {
                    checkAnnotations(field.getDeclaredAnnotations());
                }
            }
            Method[] methods = type.getDeclaredMethods();
            budget.charge(methods.length);
            for (Method method : methods) {
                if (!publicInstance(method)) continue;
                String name = method.getName();
                int prefix = name.startsWith("get") || name.startsWith("set") ? 3 : name.startsWith("is") ? 2 : 0;
                if (prefix == 0 || name.length() <= prefix || !properties.contains(decapitalize(name.substring(prefix)))) continue;
                checkAnnotations(method.getDeclaredAnnotations());
                Annotation[][] annotations = method.getParameterAnnotations();
                budget.charge(annotations.length);
                for (Annotation[] parameter : annotations) checkAnnotations(parameter);
            }
        }
    }

    private void checkAnnotations(Annotation[] annotations) {
        budget.charge(annotations.length);
        for (Annotation annotation : annotations) {
            Class<? extends Annotation> type = annotation.annotationType();
            String pkg = type.getPackageName();
            if (pkg.equals("com.fasterxml.jackson.annotation") || pkg.equals("com.fasterxml.jackson.databind.annotation")
                    || type.getName().equals("java.beans.Transient")) throw new UnsupportedShape(PlanReason.ANNOTATION);
            Annotation[] meta = type.getDeclaredAnnotations();
            budget.charge(meta.length);
            for (Annotation marker : meta) {
                if (marker.annotationType().getName().equals("com.fasterxml.jackson.annotation.JacksonAnnotationsInside")) {
                    throw new UnsupportedShape(PlanReason.ANNOTATION);
                }
            }
        }
    }
}
