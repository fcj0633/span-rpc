package edu.swu.fcj.spanrpc.experiment.configuration;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.codec.json.JsonValueCodec;
import edu.swu.fcj.spanrpc.error.*;
import edu.swu.fcj.spanrpc.model.*;
import edu.swu.fcj.spanrpc.server.ServiceDefinition;

public final class ConfigProbe {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("probe assertion failed");
    }

    @FunctionalInterface interface Checked { void run() throws Exception; }
    private static <T extends Throwable> T reject(Class<T> expected, Checked action) throws Exception {
        try {
            action.run();
        } catch (Throwable exception) {
            if (expected.isInstance(exception)) return expected.cast(exception);
            throw exception;
        }
        throw new AssertionError("invalid configuration accepted");
    }

    private enum Mode { DIRECT, NACOS }
    private enum Balance { ROUND_ROBIN, RANDOM }

    // Candidate records; not production configuration APIs.
    private record Overrides(Integer timeoutMs, Balance balance) {
        Overrides {
            if (timeoutMs != null && timeoutMs <= 0) throw new IllegalArgumentException("timeoutMs");
        }
    }

    private record Policy(int timeoutMs, Balance balance) {
        Policy {
            if (timeoutMs <= 0) throw new IllegalArgumentException("timeoutMs");
            Objects.requireNonNull(balance);
        }
        Policy override(Overrides value) {
            return new Policy(value.timeoutMs() == null ? timeoutMs : value.timeoutMs(),
                    value.balance() == null ? balance : value.balance());
        }
    }

    private record Client(Mode mode, int connectMs, Policy policy, List<InetSocketAddress> registry) {
        Client {
            Objects.requireNonNull(mode);
            Objects.requireNonNull(policy);
            if (connectMs <= 0) throw new IllegalArgumentException("connectMs");
            registry = mode == Mode.NACOS ? checkedRegistry(registry) : requireNoRegistry(registry);
        }

        static Client create(Mode mode, int connectMs, Overrides overrides, List<InetSocketAddress> registry) {
            if (mode == Mode.DIRECT && overrides.balance() != null) {
                throw new IllegalArgumentException("balance in direct mode");
            }
            return new Client(mode, connectMs, new Policy(3000, Balance.ROUND_ROBIN).override(overrides), registry);
        }

        Policy reference(Endpoint direct, Overrides override) {
            if (mode == Mode.DIRECT && override.balance() != null) {
                throw new IllegalArgumentException("balance in direct mode");
            }
            if ((mode == Mode.DIRECT) != (direct != null)) throw new IllegalArgumentException("reference target");
            if (direct != null && !usableTarget(direct.ip())) throw new IllegalArgumentException("unusable target");
            return policy.override(override);
        }
    }

    private static List<InetSocketAddress> requireNoRegistry(List<InetSocketAddress> value) {
        if (value != null) throw new IllegalArgumentException("registry in direct mode");
        return null;
    }

    private static List<InetSocketAddress> checkedRegistry(List<InetSocketAddress> value) {
        if (value == null || value.isEmpty() || value.size() > 32) throw new IllegalArgumentException("registry");
        List<InetSocketAddress> frozen = List.copyOf(value);
        if (new HashSet<>(frozen).size() != frozen.size()) throw new IllegalArgumentException("duplicate registry");
        for (InetSocketAddress address : frozen) {
            if (address.getPort() == 0) throw new IllegalArgumentException("port");
        }
        return frozen;
    }

    private record Endpoint(InetAddress ip, int port) {
        Endpoint {
            Objects.requireNonNull(ip);
            if (port < 1 || port > 65535) throw new IllegalArgumentException("port");
        }
        static Endpoint of(String ip, int port) throws UnknownHostException {
            return new Endpoint(literal(ip), port);
        }
    }

    private static InetAddress literal(String ip) throws UnknownHostException {
        if (ip == null || ip.isEmpty() || ip.length() > 45) throw new IllegalArgumentException("ip");
        if (ip.indexOf(':') >= 0) {
            for (int i = 0; i < ip.length(); i++) {
                char c = ip.charAt(i);
                if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F'
                        || c == ':' || c == '.')) throw new IllegalArgumentException("ipv6");
            }
            if (ip.contains(".")) {
                literal(ip.substring(ip.lastIndexOf(':') + 1));
            }
            try {
                return InetAddress.getByName(ip);
            } catch (UnknownHostException invalid) {
                throw new IllegalArgumentException("ipv6");
            }
        }
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) throw new IllegalArgumentException("ipv4");
        byte[] data = new byte[4];
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3 || part.length() > 1 && part.charAt(0) == '0') {
                throw new IllegalArgumentException("ipv4");
            }
            for (int j = 0; j < part.length(); j++) {
                if (part.charAt(j) < '0' || part.charAt(j) > '9') throw new IllegalArgumentException("ipv4");
            }
            int octet = Integer.parseInt(part);
            if (octet > 255) throw new IllegalArgumentException("ipv4");
            data[i] = (byte) octet;
        }
        return InetAddress.getByAddress(data);
    }

    private record Server(Mode mode, Endpoint listen, Endpoint advertised, List<InetSocketAddress> registry) {
        Server {
            Objects.requireNonNull(mode);
            Objects.requireNonNull(listen);
            if (!listen.ip().isAnyLocalAddress() && !usableTarget(listen.ip())) throw new IllegalArgumentException("listen");
            if (mode == Mode.DIRECT) {
                requireNoRegistry(registry);
                if (advertised != null) throw new IllegalArgumentException("advertised in direct mode");
            } else {
                registry = checkedRegistry(registry);
                if (advertised == null || !usableTarget(advertised.ip())) {
                    throw new IllegalArgumentException("advertised address");
                }
            }
        }
    }

    private static boolean usableTarget(InetAddress ip) {
        return !ip.isAnyLocalAddress() && !ip.isMulticastAddress()
                && !ip.getHostAddress().equals("255.255.255.255");
    }

    private static InetSocketAddress registryEndpoint(String host, int port) throws UnknownHostException {
        if (host == null || host.isEmpty() || host.length() > 253 || port < 1 || port > 65535) {
            throw new IllegalArgumentException("registry endpoint");
        }
        if (host.indexOf(':') >= 0 || host.chars().allMatch(c -> c == '.' || c >= '0' && c <= '9')) {
            InetAddress ip = literal(host);
            if (!usableTarget(ip)) throw new IllegalArgumentException("registry ip");
            return InetSocketAddress.createUnresolved(ip.getHostAddress(), port);
        }
        var labels = (host.endsWith(".") ? host.substring(0, host.length() - 1) : host).split("\\.", -1);
        for (String label : labels) {
            if (!label.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")) {
                throw new IllegalArgumentException("registry host");
            }
        }
        return InetSocketAddress.createUnresolved(host.toLowerCase(Locale.ROOT), port);
    }

    private static void scopes() throws Exception {
        var defaults = new Policy(3000, Balance.ROUND_ROBIN);
        var instance = defaults.override(new Overrides(2000, Balance.RANDOM));
        var direct = Client.create(Mode.DIRECT, 3000, new Overrides(2000, null), null);
        var addr = Endpoint.of("127.0.0.1", 8080);
        check(direct.reference(addr, new Overrides(null, null)).equals(new Policy(2000, Balance.ROUND_ROBIN)));
        check(direct.reference(addr, new Overrides(5000, null)).equals(new Policy(5000, Balance.ROUND_ROBIN)));
        reject(IllegalArgumentException.class, () -> direct.reference(addr, new Overrides(null, Balance.ROUND_ROBIN)));
        reject(IllegalArgumentException.class, () -> Client.create(Mode.DIRECT, 3000, new Overrides(null, Balance.RANDOM), null));
        check(direct.connectMs() == 3000);
        reject(IllegalArgumentException.class, () -> new Overrides(0, Balance.RANDOM));
        reject(IllegalArgumentException.class, () -> new Overrides(-1, null));
        reject(IllegalArgumentException.class, () -> new Client(Mode.DIRECT, 0, instance, null));
        reject(IllegalArgumentException.class, () -> direct.reference(null, new Overrides(null, null)));
        reject(IllegalArgumentException.class, () -> direct.reference(Endpoint.of("0.0.0.0", 8080), new Overrides(null, null)));
        var registry = List.of(InetSocketAddress.createUnresolved("registry.invalid", 8848));
        var nacos = Client.create(Mode.NACOS, 1000, new Overrides(2000, Balance.RANDOM), registry);
        check(nacos.reference(null, new Overrides(null, null)).equals(instance));
        check(nacos.reference(null, new Overrides(5000, null)).equals(new Policy(5000, Balance.RANDOM)));
        check(nacos.reference(null, new Overrides(null, Balance.ROUND_ROBIN)).equals(new Policy(2000, Balance.ROUND_ROBIN)));
        reject(IllegalArgumentException.class, () -> nacos.reference(addr, new Overrides(null, null)));
        reject(IllegalArgumentException.class, () -> new Client(Mode.NACOS, 1000, defaults, null));
        reject(IllegalArgumentException.class, () -> new Client(Mode.DIRECT, 1000, defaults, registry));
        var listen = Endpoint.of("0.0.0.0", 8080);
        check(new Server(Mode.DIRECT, listen, null, null).mode() == Mode.DIRECT);
        check(new Server(Mode.NACOS, listen, addr, registry).advertised().equals(addr));
        reject(IllegalArgumentException.class, () -> new Server(Mode.NACOS, listen, listen, registry));
        reject(IllegalArgumentException.class, () -> new Server(Mode.NACOS, listen, null, registry));
        reject(IllegalArgumentException.class, () -> new Server(Mode.DIRECT, Endpoint.of("224.0.0.1", 8080), null, null));
        reject(IllegalArgumentException.class, () -> new Server(Mode.DIRECT, listen, addr, null));
        // Invalid lower layers reject before selecting the legitimate higher layer.
        reject(IllegalArgumentException.class, () -> defaults.override(new Overrides(-1, null))
                .override(new Overrides(5000, null)));
        // P1 presence only: verify false/zero semantics, not a P1 production model.
        Boolean explicitFalse = false;
        Integer explicitZero = 0;
        check(!(explicitFalse == null ? true : explicitFalse));
        check((explicitZero == null ? 3 : explicitZero) == 0);
        var safeFailure = new RpcException(Failure.local(RpcErrorCode.CONFIGURATION, FailureStage.CONFIGURATION));
        check(safeFailure.code() == RpcErrorCode.CONFIGURATION && safeFailure.executionSummary().isEmpty());
        System.out.println("C1 scope: independent roles, per-field overrides, illegal lower/mixed modes rejected; false/0 preserved");
    }

    private static void snapshots() throws Exception {
        var source = new ArrayList<InetSocketAddress>();
        var first = InetSocketAddress.createUnresolved("one.invalid", 8848);
        source.add(first);
        var liveView = Collections.unmodifiableList(source);
        var fixed = new Client(Mode.NACOS, 3000, new Policy(3000, Balance.ROUND_ROBIN), source);
        var policy = fixed.reference(null, new Overrides(5000, null));
        source.set(0, InetSocketAddress.createUnresolved("two.invalid", 8848));
        check(!liveView.getFirst().equals(first));
        check(fixed.registry().getFirst().equals(first));
        reject(UnsupportedOperationException.class, () -> fixed.registry().clear());
        reject(IllegalArgumentException.class, () -> new Client(Mode.NACOS, 3000, policy, List.of(first, first)));
        reject(NullPointerException.class, () -> new Client(Mode.NACOS, 3000, policy, Arrays.asList(first, null)));
        reject(IllegalArgumentException.class, () -> new Client(Mode.NACOS, 3000, policy,
                Collections.nCopies(33, first)));
        // Container-copy counterexample: mutable elements still alias.
        var mutableItem = new StringBuilder("before");
        var shallow = List.copyOf(List.of(mutableItem));
        mutableItem.append("-after");
        check(shallow.getFirst().toString().equals("before-after"));
        try (var executor = Executors.newFixedThreadPool(4)) {
            Callable<Void> work = () -> {
                for (int i = 0; i < 1000; i++) {
                    check(fixed.registry().getFirst().equals(first));
                    check(policy.timeoutMs() == 5000 && fixed.policy().timeoutMs() == 3000);
                }
                return null;
            };
            for (var result : executor.invokeAll(List.of(work,work,work,work), 15, TimeUnit.SECONDS)) result.get();
        }
        var exposed = ServiceDefinition.prepare(Api.class, new Target());
        var exposures = new ArrayList<>(List.of(exposed));
        var exposedFixed = exposureSnapshot(exposures);
        exposures.clear();
        check(exposedFixed.get(exposed.identity()) == exposed);
        reject(IllegalArgumentException.class, () -> exposureSnapshot(List.of(exposed, exposed)));
        reject(IllegalArgumentException.class, () -> ServiceDefinition.prepare(Api.class, new Object()));
        System.out.println("C2 snapshot: view aliases source, shallow copy aliases elements; immutable elements + copy stable in 4000 reads; exposure snapshot/duplicates verified");
    }

    private static void addresses() throws Exception {
        check(InetAddress.getByName("127.1").getHostAddress().equals("127.0.0.1"));
        check(Endpoint.of("127.0.0.1", 1).ip().isLoopbackAddress());
        for (String invalid : List.of("", "127.1", "127.00.0.1", "256.0.0.1", "host.invalid",
                " 127.0.0.1", "127.0.0.1 ", "::1%eth0", "[::1]", ":::1", "::ffff:127.00.0.1")) {
            reject(IllegalArgumentException.class, () -> Endpoint.of(invalid, 8080));
        }
        check(Endpoint.of("::1", 65535).equals(Endpoint.of("0:0:0:0:0:0:0:1", 65535)));
        check(Endpoint.of("::ffff:127.0.0.1", 8080).equals(Endpoint.of("127.0.0.1", 8080)));
        check(Endpoint.of("::", 8080).ip().isAnyLocalAddress());
        reject(IllegalArgumentException.class, () -> Endpoint.of("127.0.0.1", 0));
        reject(IllegalArgumentException.class, () -> Endpoint.of("127.0.0.1", 65536));
        check(registryEndpoint("REGISTRY.invalid", 8848).getHostString().equals("registry.invalid"));
        check(registryEndpoint("registry.invalid.", 8848).isUnresolved());
        check(registryEndpoint("::ffff:127.0.0.1", 8848).equals(registryEndpoint("127.0.0.1", 8848)));
        for (String invalid : List.of("http://registry.invalid", "bad_host", "-bad.invalid", "bad..invalid",
                "0.0.0.0", "127.1", "255.255.255.255", "224.0.0.1")) {
            reject(IllegalArgumentException.class, () -> registryEndpoint(invalid, 8848));
        }
        System.out.println("C3 addresses: JDK accepts abbreviated IPv4; strict literal + canonical byte identity; registry unresolved");
    }

    public interface Api { String echo(String value); String echo(int value); }
    public static final class Target implements Api {
        @Override public String echo(String value) { return value; }
        @Override public String echo(int value) { return Integer.toString(value); }
    }

    private static Map<ServiceIdentity, ServiceDefinition> exposureSnapshot(List<ServiceDefinition> definitions) {
        var fixed = new HashMap<ServiceIdentity, ServiceDefinition>();
        for (var definition : List.copyOf(definitions)) {
            if (fixed.putIfAbsent(definition.identity(), definition) != null) {
                throw new IllegalArgumentException("duplicate service identity");
            }
        }
        return Map.copyOf(fixed);
    }

    private static MethodPlan plan(StructureLimits limits) {
        var catalog = MethodCatalog.inspect(Api.class);
        check(catalog.entries().size() == 2);
        var entries = new PlanPreparer().prepare(catalog, PrepareLimits.defaults(), limits);
        var key = catalog.entries().keySet().stream()
                .filter(k -> k.parameterTypeNames().equals(List.of("java.lang.String"))).findFirst().orElseThrow();
        return ((PlanEntry.Ready) entries.get(catalog.entries().get(key))).plan();
    }

    private static StructureLimits structure(int d, int e, int n, int c, int l) {
        if (d < 1 || d > 64 || e < 2 || e > 4096 || n < 3 || n > 16_384
                || c < 64 || c > 65_536 || l != 32) throw new IllegalArgumentException("structure");
        return new StructureLimits(d, e, n, c, l);
    }

    private static long checkedSlots(long count, long unit) {
        if (count <= 0 || unit <= 0) throw new IllegalArgumentException("slots");
        return Math.multiplyExact(count, unit);
    }

    private static void resources() throws Exception {
        var tiny = structure(1, 2, 3, 64, 32);
        check(structure(32, 4096, 16384, 65536, 32).equals(StructureLimits.defaults()));
        check(structure(64, 4096, 16384, 65536, 32).maxDepth() == 64);
        for (int[] invalid : List.of(new int[]{0,2,3,64,32}, new int[]{65,2,3,64,32},
                new int[]{1,1,3,64,32}, new int[]{1,4097,3,64,32}, new int[]{1,2,2,64,32},
                new int[]{1,2,16385,64,32}, new int[]{1,2,3,63,32}, new int[]{1,2,3,65537,32},
                new int[]{1,2,3,64,31})) {
            reject(IllegalArgumentException.class, () -> structure(invalid[0],invalid[1],invalid[2],invalid[3],invalid[4]));
        }
        var codec = new JsonValueCodec(tiny);
        MethodPlan method = plan(tiny);
        var text = "中".repeat(64);
        var op = new Operation(tiny, 4096, Operation.Direction.WRITE_ARGUMENTS, () -> {});
        var held = new AtomicInteger();
        ByteCapacity capacity = size -> { held.addAndGet(size); return () -> held.addAndGet(-size); };
        byte[] wire;
        try (var sealed = BoundedSink.encode(op, capacity, out -> codec.writeArguments(method, new Object[]{text}, out, op))) {
            wire = new byte[sealed.length()];
            sealed.readOnlyBytes().get(wire);
        }
        check(held.get() == 0 && wire.length == 196);
        var read = new Operation(tiny, wire.length, Operation.Direction.READ_ARGUMENTS, () -> {});
        try (var input = new BoundedInput(read, wire, 0, wire.length)) {
            check(codec.readArguments(method, input.stream(), read)[0].equals(text));
        }
        var tooLong = new Operation(tiny, 4096, Operation.Direction.WRITE_ARGUMENTS, () -> {});
        check(reject(CodecFailure.class, () -> BoundedSink.encode(tooLong, capacity,
                out -> codec.writeArguments(method, new Object[]{"中".repeat(65)}, out, tooLong))).reason() == CodecFailure.Reason.LIMIT);
        check(held.get() == 0);
        var inconsistent = new Operation(StructureLimits.defaults(), 4096, Operation.Direction.WRITE_ARGUMENTS, () -> {});
        check(reject(CodecFailure.class, () -> BoundedSink.encode(inconsistent, capacity,
                out -> codec.writeArguments(method, new Object[]{text}, out, inconsistent))).reason() == CodecFailure.Reason.INTERNAL);
        check(held.get() == 0);
        int longestCode = 0;
        int longestDescription = 0;
        for (var code : RemoteErrorCode.values()) {
            var body = code.createBody(code.evidence());
            longestCode = Math.max(longestCode, body.categoryId().length());
            longestDescription = Math.max(longestDescription, body.description().length());
        }
        check(longestCode <= tiny.maxChars() && longestDescription <= tiny.maxChars());
        long millis = Integer.MAX_VALUE;
        long nanos = Math.multiplyExact(millis, 1_000_000L);
        check(nanos == 2_147_483_647_000_000L);
        long twoB = 2L * (16L << 20);
        long products = checkedSlots(128, twoB);
        check(products == 4_294_967_296L && (int) products == 0);
        reject(ArithmeticException.class, () -> checkedSlots(Long.MAX_VALUE, 2));
        reject(ArithmeticException.class, () -> Math.addExact(Long.MAX_VALUE, 1));
        System.out.printf("C4 limits: real 64-char body=%d bytes, 65 rejected, mismatch rejected, held=%d; error code/description max=%d/%d; 128*2B=%d, max int ms=%d ns%n",
                wire.length, held.get(), longestCode, longestDescription, products, nanos);
    }

    public static void main(String[] args) throws Exception {
        scopes();
        snapshots();
        addresses();
        resources();
        System.out.println("D1-04 C1-C4 PASS (isolated candidate)");
    }
}
