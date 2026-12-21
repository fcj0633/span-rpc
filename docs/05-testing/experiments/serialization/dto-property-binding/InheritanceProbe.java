package edu.swu.fcj.spanrpc.experiment.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.swu.fcj.spanrpc.model.*;
import edu.swu.fcj.spanrpc.model.TypeShape.*;

import java.beans.Introspector;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.*;
import java.util.*;

import static edu.swu.fcj.spanrpc.experiment.dto.PropertyProbe.check;
import static edu.swu.fcj.spanrpc.experiment.dto.BindingProbe.*;

/** H: experiment on accessor origins and bounded substitution, not a production Bean inspector. */
public final class InheritanceProbe {
    public static class ReadBase<T> {
        protected T value;
        public T getValue() { return value; }
    }
    public static class Split extends ReadBase<Long> {
        public void setValue(Long value) { this.value = value; }
    }
    public static class WrongSplit extends ReadBase<Long> {
        public void setValue(String value) {}
    }
    public static class WriteBase<T> {
        protected T value;
        public void setValue(T value) { this.value = value; }
    }
    public static class SplitRead extends WriteBase<Long> {
        public Long getValue() { return value; }
    }
    public interface Read<T> {
        default T getValue() { return read(); }
        T read();
    }
    public interface Left<T> extends Read<T> {}
    public interface Right<T> extends Read<T> {}
    public interface Write<T> {
        default void setValue(T value) { write(value); }
        void write(T value);
    }
    public static class Diamond<T> implements Left<T>, Right<T>, Write<T> {
        private T value;
        public T read() { return value; }
        public void write(T value) { this.value = value; }
    }
    public static class ArraysSplit<T> extends ReadBase<List<T[]>> {
        public void setValue(List<T[]> value) { this.value = value; }
    }
    public static class Strings extends PropertyProbe.Parent<String> {
        @Override public String getValue() { return super.getValue(); }
        @Override public void setValue(String value) { super.setValue(value); }
    }
    public static class Overloaded extends Strings {
        public void setValue(Integer value) {}
    }
    public interface NumberReader { Number getValue(); }
    public static class Covariant implements NumberReader {
        private Long value;
        public Long getValue() { return value; }
        public void setValue(Long value) { this.value = value; }
    }
    public interface PairPort<T> { T getValue(); void setValue(T value); }
    public static class StringMethods {
        private String value;
        public String getValue() { return value; }
        public void setValue(String value) { this.value = value; }
    }
    public static class InheritedTarget extends StringMethods implements PairPort<String> {}
    public interface CollectionReader { Collection<Long> getValue(); }
    public static class ListCovariant implements CollectionReader {
        private List<Long> value;
        public List<Long> getValue() { return value; }
        public void setValue(List<Long> value) { this.value = value; }
    }
    public interface ObjectReader { Object getValue(); }
    public static class ArrayCovariant implements ObjectReader {
        private String[] value;
        public String[] getValue() { return value; }
        public void setValue(String[] value) { this.value = value; }
    }
    static class HiddenWrite {
        public void setValue(Object value) {}
    }
    public static class VisibilityOverload extends HiddenWrite {
        public String getValue() { return ""; }
        public void setValue(String value) {}
    }
    static class HiddenGeneric<T> { public void setValue(T value) {} }
    public static class LateVisibility<U extends CharSequence> extends HiddenGeneric<String> {
        public U getValue() { return null; }
        public void setValue(U value) {}
    }
    public static class VarargsBean {
        private String[] values;
        public String[] getValues() { return values; }
        public void setValues(String... values) { this.values = values; }
    }
    public static class Shadow<T> {
        public <T> T getValue() { return null; }
        public void setValue(T value) {}
    }
    @SuppressWarnings("rawtypes")
    public static class RawParent extends PropertyProbe.Parent {}
    public static class NamesWithHelper {
        private boolean enabled;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public String island() { return ""; }
    }

    public interface Api {
        Split split();
        SplitRead splitRead();
        WrongSplit wrong();
        Diamond<String> text();
        Diamond<Long> number();
        ArraysSplit<Long> arrays();
        Strings strings();
        Overloaded overloaded();
        Covariant covariant();
        InheritedTarget inherited();
        ListCovariant listCovariant();
        ArrayCovariant arrayCovariant();
        VisibilityOverload visibilityOverload();
        LateVisibility<String> late();
        PropertyProbe.Visible visible();
        VarargsBean varargs();
        Shadow<Long> shadow();
        RawParent rawParent();
        NamesWithHelper helper();
    }

    static final class Reject extends RuntimeException {
        Reject(String reason) { super(reason); }
    }
    static void need(boolean condition, String reason) {
        if (!condition) throw new Reject(reason);
    }
    /** Ordered depth and work checks before any structural hash/equality of a freshly resolved shape. */
    static final class Budget {
        final int depth, work;
        final Runnable charge;
        int used;
        Budget(int depth, int work) { this(depth, work, () -> {}); }
        Budget(int depth, int work, Runnable charge) {
            this.depth = depth;
            this.work = work;
            this.charge = charge;
        }
        void tick(int level) {
            need(level <= depth, "shape-depth");
            need(used < work, "prepare-work");
            charge.run();
            used++;
        }
        void inspect(TypeShape shape) { inspect(shape, 1); }
        private void inspect(TypeShape shape, int level) {
            tick(level);
            switch (shape) {
                case TypeShape.Array a -> inspect(a.component(), level + 1);
                case Parameterized p -> {
                    if (p.owner() != null) inspect(p.owner(), level + 1);
                    // Count occurrences, even when two arguments share the same immutable object.
                    for (var arg : p.arguments()) inspect(arg, level + 1);
                }
                case Wildcard w -> throw new Reject("wildcard");
                default -> {}
            }
        }
    }
    static Class<?> raw(TypeShape shape) {
        return switch (shape) {
            case Named n -> n.type();
            case Parameterized p -> p.rawClass();
            default -> throw new Reject("raw");
        };
    }
    static TypeShape resolve(Type type, Map<TypeVariable<?>, TypeShape> env, Budget budget) {
        TypeShape shape = substitute(type, env, budget, 1);
        budget.inspect(shape);
        return shape;
    }
    private static TypeShape substitute(Type t, Map<TypeVariable<?>, TypeShape> env,
                                        Budget budget, int depth) {
        budget.tick(depth);
        return switch (t) {
            case Class<?> c -> c.isArray()
                    ? new TypeShape.Array(substitute(c.componentType(), env, budget, depth + 1)) : new Named(c);
            case GenericArrayType a -> new TypeShape.Array(substitute(a.getGenericComponentType(), env, budget, depth + 1));
            case ParameterizedType p -> {
                var args = new ArrayList<TypeShape>();
                TypeShape owner = p.getOwnerType() == null ? null
                        : substitute(p.getOwnerType(), env, budget, depth + 1);
                for (var arg : p.getActualTypeArguments()) args.add(substitute(arg, env, budget, depth + 1));
                yield new Parameterized((Class<?>) p.getRawType(), owner, args);
            }
            case TypeVariable<?> v -> env.getOrDefault(v, new Variable(v));
            default -> throw new Reject("wildcard/type");
        };
    }
    static Map<TypeVariable<?>, TypeShape> bindings(TypeShape shape) {
        if (!(shape instanceof Parameterized p)) return Map.of();
        var result = new HashMap<TypeVariable<?>, TypeShape>();
        TypeVariable<?>[] vars = p.rawClass().getTypeParameters();
        for (int i = 0; i < vars.length; i++) result.put(vars[i], p.arguments().get(i));
        return Map.copyOf(result);
    }
    static TypeShape symbolic(Class<?> c) {
        if (c.getTypeParameters().length == 0) return new Named(c);
        return new Parameterized(c, c.getDeclaringClass() == null ? null : new Named(c.getDeclaringClass()),
                Arrays.stream(c.getTypeParameters()).<TypeShape>map(Variable::new).toList());
    }
    static final class Context {
        final Map<Class<?>, Map<TypeVariable<?>, TypeShape>> byClass = new HashMap<>();
        final Budget budget;
        Context(TypeShape root, Budget budget) {
            this.budget = budget;
            var pending = new ArrayDeque<TypeShape>();
            pending.add(root);
            while (!pending.isEmpty()) {
                TypeShape shape = pending.removeFirst();
                budget.inspect(shape);
                Class<?> type = raw(shape);
                var env = bindings(shape);
                var previous = byClass.putIfAbsent(type, env);
                if (previous != null) {
                    need(previous.equals(env), "conflicting-context");
                    continue;
                }
                var parent = type.getGenericSuperclass();
                if (parent != null && parent != Object.class) pending.add(resolve(parent, env, budget));
                for (var edge : type.getGenericInterfaces()) pending.add(resolve(edge, env, budget));
            }
        }
        TypeShape type(Method m) {
            var env = byClass.get(m.getDeclaringClass());
            need(env != null, "declaring-context");
            Type t = m.getParameterCount() == 0 ? m.getGenericReturnType() : m.getGenericParameterTypes()[0];
            return resolve(t, env, budget);
        }
    }
    static boolean complete(TypeShape shape) {
        return switch (shape) {
            case Named n -> n.type().getTypeParameters().length == 0;
            case Parameterized p -> p.arguments().stream().allMatch(InheritanceProbe::complete);
            case TypeShape.Array a -> complete(a.component());
            default -> false;
        };
    }
    static boolean real(Method m) { return !m.isBridge() && !m.isSynthetic(); }
    static boolean publicInstance(Method m) {
        return Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers());
    }
    static boolean sameErasure(Method a, Method b) {
        return a.getName().equals(b.getName()) && Arrays.equals(a.getParameterTypes(), b.getParameterTypes())
                && a.getReturnType() == b.getReturnType();
    }
    // Reference return covariance uses the same superclass/interface bindings as property typing.
    static Class<?> referenceClass(TypeShape t) {
        if (t instanceof TypeShape.Array a) return referenceClass(a.component()).arrayType();
        return raw(t);
    }
    static boolean returnCompatible(TypeShape origin, TypeShape target, Budget budget) {
        if (origin.equals(target)) return true;
        if (origin instanceof Variable || target instanceof Variable) return false;
        if (origin instanceof TypeShape.Array a && target instanceof TypeShape.Array b)
            return returnCompatible(a.component(), b.component(), budget);
        Class<?> from = referenceClass(origin), to = referenceClass(target);
        if (from.isPrimitive() || to.isPrimitive() || !from.isAssignableFrom(to)) return false;
        if (origin instanceof Named) return from.getTypeParameters().length == 0;
        if (origin instanceof Parameterized p && !(target instanceof TypeShape.Array)) {
            var projected = new Context(target, budget).byClass.get(p.rawClass());
            return bindings(p).equals(projected);
        }
        return false;
    }
    static boolean compatible(Method origin, Method target, Context ctx) {
        var left = ctx.type(origin);
        var right = ctx.type(target);
        if (left.equals(right)) return true;
        return origin.getParameterCount() == 0 && returnCompatible(left, right, ctx.budget);
    }
    static Method bridgeTarget(Method bridge, Budget budget) {
        Class<?> owner = bridge.getDeclaringClass();
        var ctx = new Context(symbolic(owner), budget);
        var origins = new ArrayList<Method>();
        for (var parent : ctx.byClass.keySet()) {
            if (parent == owner) continue;
            for (var m : parent.getDeclaredMethods()) {
                budget.tick(1);
                if (publicInstance(m) && real(m) && sameErasure(m, bridge)) origins.add(m);
            }
        }
        need(!origins.isEmpty(), "bridge-origin");
        var targets = new ArrayList<Method>();
        for (var m : owner.getMethods()) {
            budget.tick(1);
            if (!real(m) || !publicInstance(m) || !m.getName().equals(bridge.getName())
                    || m.getParameterCount() != bridge.getParameterCount() || sameErasure(m, bridge)) continue;
            if (!bridge.getReturnType().isAssignableFrom(m.getReturnType())) continue;
            if (m.getParameterCount() == 1 && !bridge.getParameterTypes()[0].isAssignableFrom(m.getParameterTypes()[0])) continue;
            // Require proof against all matching inherited declarations in the bridge's own context.
            if (origins.stream().allMatch(origin -> compatible(origin, m, ctx))) targets.add(m);
        }
        need(targets.size() == 1, "bridge-target");
        return targets.getFirst();
    }
    record Candidate(String name, boolean write) {}
    static Candidate candidate(Method m) {
        if (!publicInstance(m) || m.getDeclaringClass() == Object.class) return null;
        String name = m.getName();
        int count = m.getParameterCount();
        if (name.startsWith("is") && name.length() > 2 && Character.isUpperCase(name.charAt(2)) && count == 0) {
            need(m.getReturnType() == boolean.class, "boolean");
            return new Candidate(Introspector.decapitalize(name.substring(2)), false);
        }
        if (name.length() <= 3) return null;
        if (name.startsWith("get") && count == 0) {
            need(m.getReturnType() != void.class, "getter");
            return new Candidate(Introspector.decapitalize(name.substring(3)), false);
        }
        if (name.startsWith("set") && count == 1) {
            need(m.getReturnType() == void.class, "setter");
            return new Candidate(Introspector.decapitalize(name.substring(3)), true);
        }
        if ((name.startsWith("get") && count == 1 || name.startsWith("set") && count == 2)
                && m.getParameterTypes()[0] == int.class) throw new Reject("indexed");
        return null;
    }
    static Access inspect(TypeShape root, Budget budget, boolean reverse) throws Exception {
        Class<?> type = raw(root);
        var context = new Context(root, budget);
        var methods = new ArrayList<>(List.of(type.getMethods()));
        if (reverse) Collections.reverse(methods);
        var reads = new TreeMap<String, List<Method>>();
        var writes = new TreeMap<String, List<Method>>();
        var bridges = new ArrayList<Method>();
        for (var m : methods) {
            budget.tick(1);
            var c = candidate(m);
            if (c == null) continue;
            if (m.isBridge()) { bridges.add(m); continue; }
            need(real(m), "synthetic");
            (c.write ? writes : reads).computeIfAbsent(c.name, k -> new ArrayList<>()).add(m);
        }
        for (var bridge : bridges) {
            var target = bridgeTarget(bridge, budget);
            var c = candidate(bridge);
            var effective = (c.write ? writes : reads).getOrDefault(c.name, List.of());
            // Verify the selected effective accessor in the final root as well.
            need(effective.size() == 1, "bridge-effective");
            Method selected = effective.getFirst();
            need(target.getName().equals(selected.getName())
                    && target.getDeclaringClass().isAssignableFrom(selected.getDeclaringClass())
                    && compatible(target, selected, context), "bridge-effective");
        }
        need(!reads.isEmpty() && reads.keySet().equals(writes.keySet()), "pair");
        var lookup = MethodHandles.publicLookup();
        var slots = new ArrayList<Slot>();
        var names = new HashMap<String, Integer>();
        for (var name : reads.keySet()) {
            need(reads.get(name).size() == 1 && writes.get(name).size() == 1, "ambiguous");
            Method read = reads.get(name).getFirst(), write = writes.get(name).getFirst();
            var readType = context.type(read);
            var writeType = context.type(write);
            need(complete(readType) && complete(writeType), "unbound");
            need(readType.equals(writeType), "mismatch");
            names.put(name, slots.size());
            slots.add(new Slot(name, readType, lookup.unreflect(read).asFixedArity(),
                    lookup.unreflect(write).asFixedArity()));
        }
        return new Access(lookup.unreflectConstructor(type.getConstructor()), List.copyOf(slots), Map.copyOf(names));
    }

    static void expectReject(TypeShape shape, Set<String> reasons) throws Exception {
        for (boolean reverse : List.of(false, true)) {
            try { inspect(shape, new Budget(64, 65536), reverse); }
            catch (Reject ex) { check(reasons.contains(ex.getMessage()), shape + " got " + ex.getMessage()); continue; }
            throw new AssertionError("accepted " + shape);
        }
    }
    public static void main(String[] args) throws Throwable {
        var catalog = MethodCatalog.inspect(Api.class);
        var map = new HashMap<String, TypeShape>();
        for (var m : catalog.entries().values()) map.put(m.signature().methodName(), m.canonicalView().returnType());
        var mapper = new ObjectMapper();
        for (String name : List.of("split","splitRead","wrong","text","number","arrays","strings",
                "overloaded","covariant","inherited","listCovariant","arrayCovariant","visibilityOverload","late",
                "visible","varargs","shadow","rawParent","helper")) {
            Class<?> c = raw(map.get(name));
            var props = Arrays.stream(Introspector.getBeanInfo(c, Object.class).getPropertyDescriptors())
                    .map(p -> p.getName() + ":" + (p.getReadMethod() != null) + "/" + (p.getWriteMethod() != null)).toList();
            var jackson = mapper.getSerializationConfig().introspect(mapper.constructType(c)).findProperties()
                    .stream().map(p -> p.getName() + ":" + p.couldSerialize() + "/" + p.couldDeserialize()).toList();
            var bridges = Arrays.stream(c.getMethods()).filter(Method::isBridge).map(Method::toGenericString).sorted().toList();
            System.out.println("H observed " + name + " JDK=" + props + " Jackson=" + jackson + " bridges=" + bridges);
        }
        var valid = Map.ofEntries(Map.entry("split", new Named(Long.class)), Map.entry("splitRead", new Named(Long.class)),
                Map.entry("text", new Named(String.class)), Map.entry("number", new Named(Long.class)),
                Map.entry("arrays", new Parameterized(List.class, null, List.of(new TypeShape.Array(new Named(Long.class))))),
                Map.entry("strings", new Named(String.class)), Map.entry("covariant", new Named(Long.class)),
                Map.entry("listCovariant", new Parameterized(List.class, null, List.of(new Named(Long.class)))),
                Map.entry("arrayCovariant", new TypeShape.Array(new Named(String.class))),
                Map.entry("inherited", new Named(String.class)), Map.entry("varargs", new TypeShape.Array(new Named(String.class))),
                Map.entry("helper", new Named(boolean.class)));
        for (var e : valid.entrySet()) {
            for (boolean reverse : List.of(false, true)) {
                var access = inspect(map.get(e.getKey()), new Budget(64, 65536), reverse);
                check(access.slots().size() == 1 && access.slots().getFirst().type().equals(e.getValue()), e.getKey());
                Object bean = access.create().invoke();
                Object value = switch (e.getKey()) {
                    case "arrays" -> List.<Long[]>of(new Long[]{42L});
                    case "varargs", "arrayCovariant" -> new String[]{"a", "b"};
                    case "listCovariant" -> List.of(42L);
                    case "helper" -> true;
                    default -> e.getValue().equals(new Named(Long.class)) ? 42L : "42";
                };
                access.slots().getFirst().write().invoke(bean, value);
                Object restored = access.slots().getFirst().read().invoke(bean);
                check(restored == value || (e.getKey().equals("helper") && Boolean.TRUE.equals(restored)),
                        "invoke " + e.getKey());
            }
        }
        expectReject(map.get("wrong"), Set.of("mismatch"));
        expectReject(map.get("overloaded"), Set.of("ambiguous","bridge-effective"));
        expectReject(map.get("visible"), Set.of("bridge-target"));
        expectReject(map.get("visibilityOverload"), Set.of("bridge-target","ambiguous"));
        expectReject(map.get("late"), Set.of("bridge-target","ambiguous"));
        expectReject(map.get("shadow"), Set.of("unbound"));
        expectReject(map.get("rawParent"), Set.of("unbound"));
        check(PropertyProbe.inspect(Split.class, false).equals("mismatch"), "raw equality rejects valid split");
        check(PropertyProbe.inspect(VisibilityOverload.class, false).equals("ok"), "name-only loses visibility overload");
        check(PropertyProbe.inspect(LateVisibility.class, false).equals("ok"), "name-only loses late visibility overload");
        var late = new Context(map.get("late"), new Budget(64,65536));
        var lateSetter = LateVisibility.class.getMethod("setValue", CharSequence.class);
        var hiddenSetter = HiddenGeneric.class.getMethod("setValue", Object.class);
        check(late.type(lateSetter).equals(late.type(hiddenSetter)), "final root false match");
        var symbolic = new Context(symbolic(LateVisibility.class), new Budget(64,65536));
        check(!symbolic.type(lateSetter).equals(symbolic.type(hiddenSetter)), "bridge declaration distinguishes");
        System.out.println("H raw comparison rejects split; name-only accepts visibility overload; late final String/String versus declaration U/String");
        reset();
        inspect(new Named(BindingProbe.Item.class), new Budget(64, 65536), false);
        trace("");
        var visible = new PropertyProbe.Visible();
        var secret = PropertyProbe.Visible.class.getMethod("getSecret");
        check(secret.isBridge() && MethodHandles.publicLookup().unreflect(secret).invoke(visible).equals("s"),
                "public visibility bridge is callable");
        System.out.println("H public visibility bridge callable; still excluded by conservative policy");
        System.out.println("H 12 valid, 7 rejected x 2 reflection orders; accessors and array invocation verified");
    }
}
