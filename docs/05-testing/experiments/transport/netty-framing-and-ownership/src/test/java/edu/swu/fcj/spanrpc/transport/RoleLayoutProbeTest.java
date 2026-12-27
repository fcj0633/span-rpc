package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.codec.StructureLimits;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.config.ClientConfig;
import edu.swu.fcj.spanrpc.config.ServerConfig;
import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.config.ReferenceConfig;
import edu.swu.fcj.spanrpc.config.RegistryMode;
import edu.swu.fcj.spanrpc.protocol.ProtocolAssembly;
import edu.swu.fcj.spanrpc.protocol.OutboundFrame;
import edu.swu.fcj.spanrpc.protocol.FrameHeader;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.model.MethodSignature;
import edu.swu.fcj.spanrpc.server.ServiceDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.*;

public class RoleLayoutProbeTest {
    private static Instrumentation sizes;

    public static void premain(String options, Instrumentation instrumentation) {
        sizes = instrumentation;
    }

    @Test void isolatedLayoutAndPreparation(@TempDir Path temp) throws Exception {
        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", getClass().getName());
        var agent = temp.resolve("layout.jar");
        String entry = getClass().getName().replace('.', '/') + ".class";
        try (var jar = new JarOutputStream(Files.newOutputStream(agent), manifest);
             var source = getClass().getResourceAsStream("/" + entry)) {
            jar.putNextEntry(new JarEntry(entry));
            source.transferTo(jar);
            jar.closeEntry();
        }
        var output = temp.resolve("layout.log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--add-opens=java.base/java.util=ALL-UNNAMED",
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "-javaagent:" + agent, "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                getClass().getName()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS));
            String log = Files.readString(output);
            System.out.print(log);
            assertEquals(0, process.exitValue(), log);
        } finally { process.destroyForcibly(); }
    }

    public interface SmallApi { Small get(); }
    public interface WideApi { Wide get(); }
    public interface ExchangeApi { Wide echo(Wide request); }
    public static final class ExchangeService implements ExchangeApi {
        @Override public Wide echo(Wide request) { return request; }
    }

    public static class Small {
        static final ThreadLocal<Runnable> duringRestore = new ThreadLocal<>();
        private String name;
        public String getName() { return name; }
        public void setName(String name) {
            var observer = duringRestore.get();
            if (observer != null) observer.run();
            this.name = name;
        }
    }

    public static final class Wide extends Small {
        // 同一个可读写属性，扩展对象的本地浅布局。
        private transient long a, b, c, d, e, f, g, h;
    }

    public static void main(String[] args) throws Exception {
        var config = new SerializationConfig(new StructureLimits(4, 8, 12, 64, 32));
        var allocation = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertTrue(allocation.isThreadAllocatedMemoryEnabled());
        try (var codec = CodecAssembly.openDefault(config)) {
            long largest = 0;
            long maxPreparation = 0;
            long totalSample = 0;
            var transport = new TransportConfig(1624, 5000);
            var protocol = new ProtocolAssembly(transport, codec);
            var retained = new java.util.ArrayList<ProtocolAssembly.PreparedService>();
            for (var type : List.of(SmallApi.class, WideApi.class)) {
                protocol.prepare(MethodCatalog.inspect(type));
                long start = allocation.getCurrentThreadAllocatedBytes();
                var catalog = MethodCatalog.inspect(type);
                var prepared = protocol.prepare(catalog);
                long preparation = allocation.getCurrentThreadAllocatedBytes() - start;
                retained.add(prepared);
                assertEquals(1, prepared.entries().size());
                var method = catalog.find(new MethodSignature("get", List.of())).orElseThrow();
                var bytes = ("{\"name\":\"" + "x".repeat(64) + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                var frame = java.nio.ByteBuffer.allocate(WireProtocol.HEADER_BYTES + bytes.length);
                new WireProtocol(transport).writeHeader(new FrameHeader(WireProtocol.RESPONSE,
                        WireProtocol.JSON, WireProtocol.VALUE, 1, 0, bytes.length), frame);
                frame.put(bytes);
                var value = (Small) protocol.readValue(prepared, method, frame.array(), 0, frame.capacity(), () -> false);
                assertEquals(64, value.getName().length());
                long shallow = sizes.getObjectSize(value);
                System.out.printf("G3 layout %s shallow=%d preparationAllocated=%d%n", type.getSimpleName(), shallow, preparation);
                if (type == WideApi.class) assertTrue(shallow > largest);
                largest = Math.max(largest, shallow);
                maxPreparation = Math.max(maxPreparation, preparation);
                totalSample = Math.addExact(totalSample, preparation);
            }
            long reference = sizes.getObjectSize(new Object[64]) - sizes.getObjectSize(new Object[0]);
            assertEquals(0, reference % 64);
            reference /= 64;
            for (int valueSlots : new int[]{2, 3}) {
                long perValue = 3296 + 288 * reference + 12 * largest;
                long subtotal = Math.addExact(3248 + 2L * 393234, Math.multiplyExact(valueSlots, perValue));
                long sampleBudget = Math.addExact(subtotal, Math.addExact(totalSample, maxPreparation));
                System.out.printf("G3 layout work=2 values=%d ref=%d subtotal=%d retainedCatalogs=%d prepSamples=%d largestPrep=%d combinedSample=%d%n",
                        valueSlots, reference, subtotal, retained.size(), totalSample, maxPreparation, sampleBudget);
            }
            java.lang.ref.Reference.reachabilityFence(retained);
        }
        measureRolePair(config, allocation);
    }

    private static void measureRolePair(SerializationConfig config,
                                        com.sun.management.ThreadMXBean allocation) throws Exception {
        var transport = new TransportConfig(1624, 5000);
        var endpoint = IpEndpoint.ofLiteral("127.0.0.1", 8080);
        var clientConfig = ClientConfig.create(RegistryMode.DIRECT, null, null, null, config, null, transport);
        var providerConfig = ServerConfig.create(RegistryMode.DIRECT, null, endpoint, null, config, null, transport);
        var reference = new ReferenceConfig(ExchangeApi.class, endpoint, null);
        try (var clientCodec = CodecAssembly.openDefault(clientConfig.serialization());
             var providerCodec = CodecAssembly.openDefault(providerConfig.serialization())) {
            assertProductionCachePolicy(clientCodec);
            assertProductionCachePolicy(providerCodec);
            var client = new ProtocolAssembly(clientConfig.transport(), clientCodec);
            var provider = new ProtocolAssembly(providerConfig.transport(), providerCodec);
            var clientOld = client.prepare(clientConfig.prepareReference(reference).catalog());
            var target = new ExchangeService();
            var providerDefinitionOld = providerConfig.prepareExposure(ExchangeApi.class, target);
            var providerOld = provider.prepare(providerDefinitionOld.catalog());
            long start = allocation.getCurrentThreadAllocatedBytes();
            var clientCatalog = clientConfig.prepareReference(reference).catalog();
            var clientNext = client.prepare(clientCatalog);
            long clientAllocated = allocation.getCurrentThreadAllocatedBytes() - start;
            start = allocation.getCurrentThreadAllocatedBytes();
            var providerDefinitionNext = providerConfig.prepareExposure(ExchangeApi.class, target);
            var providerNext = provider.prepare(providerDefinitionNext.catalog());
            long providerAllocated = allocation.getCurrentThreadAllocatedBytes() - start;
            var method = clientCatalog.find(new MethodSignature("echo", List.of(Wide.class.getName()))).orElseThrow();
            var dto = new Wide();
            dto.setName("x".repeat(64));
            var held = new java.util.concurrent.atomic.AtomicInteger();
            ByteCapacity capacity = size -> {
                held.addAndGet(size);
                return () -> held.addAndGet(-size);
            };
            byte[] request = frameBytes(client.writeArguments(clientNext, method, 1, new Object[]{dto}, capacity, () -> false));
            var decoded = provider.readArguments(providerNext, request, 0, request.length, () -> false);
            var argument = (Wide) decoded.arguments()[0];
            assertEquals(dto.getName(), argument.getName());
            byte[] reply = frameBytes(provider.writeValue(providerNext, decoded.method(), 1, argument, capacity, () -> false));
            var result = (Wide) client.readValue(clientNext, method, reply, 0, reply.length, () -> false);
            assertEquals(argument.getName(), result.getName());
            assertEquals(0, held.get());
            assertEquals(sizes.getObjectSize(argument), sizes.getObjectSize(result));
            verifyFrameBudget(request, "provider");
            verifyFrameBudget(reply, "client");
            verifyDirectoryBudget(client, provider, target);
            System.out.printf("G3 directory shallow roots client=%d provider=%d%n",
                    shallowRoots(clientConfig, clientCatalog, clientOld, clientNext,
                            clientOld.entries(), clientNext.entries(), clientCodec, client),
                    shallowRoots(providerConfig, providerDefinitionOld, providerDefinitionNext,
                            providerDefinitionOld.catalog(), providerDefinitionNext.catalog(), providerOld,
                            providerNext, providerOld.entries(), providerNext.entries(), providerCodec, provider));
            var clientRole = inspectGraph(clientConfig, clientCatalog, clientOld, clientNext, client, clientCodec);
            var providerRole = inspectGraph(providerConfig, providerDefinitionOld, providerDefinitionNext,
                    providerOld, providerNext, provider, providerCodec);
            var clientDirectories = inspectGraph(clientOld, clientNext);
            var providerDirectories = inspectGraph(providerDefinitionOld, providerDefinitionNext, providerOld, providerNext);
            assertTrue(clientRole.bytes() >= clientDirectories.bytes());
            assertTrue(providerRole.bytes() >= providerDirectories.bytes());
            System.out.printf("G3 graph clientDirectory=%s providerDirectory=%s clientRole=%s providerRole=%s%n",
                    clientDirectories, providerDirectories, clientRole, providerRole);
            var roleUnion = inspectGraph(clientConfig, clientCatalog, clientOld, clientNext, client, clientCodec,
                    providerConfig, providerDefinitionOld, providerDefinitionNext, providerOld, providerNext, provider, providerCodec);
            long shared = clientRole.bytes() + providerRole.bytes() - roleUnion.bytes();
            long sharedFrontier = clientRole.frontierBytes() + providerRole.frontierBytes() - roleUnion.frontierBytes();
            assertTrue(shared >= 0);
            assertTrue(sharedFrontier > 0);
            System.out.printf("G3 role sharing reachableOnce=%d sharedReachable=%d frontierOnce=%d sharedFrontierShallow=%d%n",
                    roleUnion.bytes(), shared, roleUnion.frontierBytes(), sharedFrontier);
            clientOld = null;
            providerOld = null;
            providerDefinitionOld = null;
            observeDirectoryOverlap("client", allocation, new Object[]{clientConfig, clientNext, client, clientCodec},
                    () -> clientConfig.prepareReference(reference),
                    declaration -> client.prepare(declaration.catalog()));
            observeDirectoryOverlap("provider", allocation,
                    new Object[]{providerConfig, providerDefinitionNext, providerNext, provider, providerCodec},
                    () -> providerConfig.prepareExposure(ExchangeApi.class, target),
                    declaration -> provider.prepare(declaration.catalog()));
            verifyStageBudget("client", 2, 2, 2, clientConfig.transport(), clientRole,
                    () -> (Wide) client.readValue(clientNext, method, reply, 0, reply.length, () -> false),
                    () -> client.prepare(clientConfig.prepareReference(reference).catalog()));
            verifyStageBudget("provider", 2, 3, 3, providerConfig.transport(), providerRole,
                    () -> (Wide) provider.readArguments(providerNext, request, 0, request.length, () -> false).arguments()[0],
                    () -> {
                        var binding = providerConfig.prepareExposure(ExchangeApi.class, target);
                        return List.of(binding, provider.prepare(binding.catalog()));
                    });
            System.out.printf("G3 role pair request=%d response=%d clientShallow=%d providerShallow=%d clientPrep=%d providerPrep=%d generations=2 each%n",
                    request.length, reply.length, sizes.getObjectSize(result), sizes.getObjectSize(argument),
                    clientAllocated, providerAllocated);
            java.lang.ref.Reference.reachabilityFence(providerDefinitionNext);
        }
    }

    private static void assertProductionCachePolicy(CodecAssembly assembly) throws Exception {
        var codecField = CodecAssembly.class.getDeclaredField("codec");
        assertTrue(codecField.trySetAccessible());
        var codec = codecField.get(assembly);
        var factoryField = codec.getClass().getDeclaredField("factory");
        assertTrue(factoryField.trySetAccessible());
        var factory = (com.fasterxml.jackson.core.JsonFactory) factoryField.get(codec);
        assertSame(com.fasterxml.jackson.core.util.JsonRecyclerPools.nonRecyclingPool(), factory._getRecyclerPool());
        assertFalse(factory.isEnabled(com.fasterxml.jackson.core.JsonFactory.Feature.CANONICALIZE_FIELD_NAMES));
        assertFalse(factory.isEnabled(com.fasterxml.jackson.core.JsonFactory.Feature.INTERN_FIELD_NAMES));
    }

    @FunctionalInterface
    private interface RestoreValue {
        Wide restore() throws Exception;
    }

    private static long shallowRoots(Object... roots) {
        var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>());
        long bytes = 0;
        for (var root : roots) if (seen.add(root)) bytes = Math.addExact(bytes, sizes.getObjectSize(root));
        return bytes;
    }

    private static <D> void observeDirectoryOverlap(String role, com.sun.management.ThreadMXBean allocation,
                                                    Object[] oldRoots, java.util.function.Supplier<D> declare,
                                                    java.util.function.Function<D, ?> prepare) throws Exception {
        var before = inspectGraph(oldRoots);
        long start = allocation.getCurrentThreadAllocatedBytes();
        var declaration = declare.get();
        long declarationAllocated = allocation.getCurrentThreadAllocatedBytes() - start;
        start = allocation.getCurrentThreadAllocatedBytes();
        var prepared = prepare.apply(declaration);
        long preparationAllocated = allocation.getCurrentThreadAllocatedBytes() - start;
        var newOnly = inspectGraph(declaration, prepared);
        var coexistenceRoots = java.util.Arrays.copyOf(oldRoots, oldRoots.length + 2);
        coexistenceRoots[oldRoots.length] = declaration;
        coexistenceRoots[oldRoots.length + 1] = prepared;
        var both = inspectGraph(coexistenceRoots);
        long shared = before.bytes() + newOnly.bytes() - both.bytes();
        assertTrue(shared >= 0);
        assertTrue(both.bytes() >= before.bytes());
        long scopedUpper = Math.addExact(before.bytes(), Math.addExact(declarationAllocated, preparationAllocated));
        System.out.printf("G3 preparation overlap role=%s old=%d new=%d both=%d shared=%d declaredAllocated=%d preparedAllocated=%d scopedUpper=%d%n",
                role, before.bytes(), newOnly.bytes(), both.bytes(), shared, declarationAllocated, preparationAllocated, scopedUpper);
    }

    private record GraphSample(long bytes, int objects, int frontier, long frontierBytes) {}

    // 仅遍历本地发布结构及可打开的 JDK 容器。外部对象以边界计数。
    private static GraphSample inspectGraph(Object... roots) throws IllegalAccessException {
        var todo = new java.util.ArrayDeque<Object>();
        java.util.Collections.addAll(todo, roots);
        var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>());
        long bytes = 0;
        int objects = 0;
        int frontier = 0;
        long frontierBytes = 0;
        while (!todo.isEmpty()) {
            Object value = todo.removeFirst();
            if (!seen.add(value)) continue;
            Class<?> type = value.getClass();
            if (!type.isArray() && !type.getName().startsWith("edu.swu.fcj.spanrpc.")
                    && !type.getName().startsWith("java.util.")
                    && !type.getName().startsWith("com.fasterxml.jackson.core.") && type != String.class) {
                frontier++;
                frontierBytes = Math.addExact(frontierBytes, sizes.getObjectSize(value));
                continue;
            }
            bytes = Math.addExact(bytes, sizes.getObjectSize(value));
            objects++;
            if (type.isArray()) {
                if (value instanceof Object[] array) {
                    for (Object entry : array) if (entry != null) todo.addLast(entry);
                }
                continue;
            }
            for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
                for (var field : owner.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                    if (!field.trySetAccessible()) {
                        frontier++;
                        continue;
                    }
                    Object member = field.get(value);
                    if (member != null) todo.addLast(member);
                }
            }
        }
        return new GraphSample(bytes, objects, frontier, frontierBytes);
    }

    private static void verifyStageBudget(String role, int work, int values, int delivery,
                                          TransportConfig transport, GraphSample roleGraph, RestoreValue recover,
                                          java.util.function.Supplier<Object> prepareReplacement) throws Exception {
        var slots = new InstanceCapacityProbeTest.StageSlots(work, values, delivery);
        record Ready(Wide value, InstanceCapacityProbeTest.StageSlots.Permit permit) {}
        var completed = new java.util.concurrent.ArrayBlockingQueue<Ready>(delivery);
        var enteredSetter = new java.util.concurrent.CountDownLatch(work);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var allocatedAtBarrier = new java.util.concurrent.atomic.AtomicLong();
        var allocatedTotal = new java.util.concurrent.atomic.AtomicLong();
        var allocation = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long preparedDuringRecovery;
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(work)) {
            var pending = new java.util.ArrayList<java.util.concurrent.Future<Ready>>();
            try {
                for (int j = 0; j < work; j++) {
                    var permit = slots.tryAdmit();
                    assertNotNull(permit);
                    pending.add(workers.submit(() -> {
                        long start = allocation.getCurrentThreadAllocatedBytes();
                        Small.duringRestore.set(() -> {
                            allocatedAtBarrier.addAndGet(allocation.getCurrentThreadAllocatedBytes() - start);
                            enteredSetter.countDown();
                            try {
                                assertTrue(resume.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException failure) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(failure);
                            }
                        });
                        try {
                            var value = recover.restore();
                            allocatedTotal.addAndGet(allocation.getCurrentThreadAllocatedBytes() - start);
                            return new Ready(value, permit);
                        } finally { Small.duringRestore.remove(); }
                    }));
                }
                assertTrue(enteredSetter.await(5, TimeUnit.SECONDS));
                assertEquals(new InstanceCapacityProbeTest.Stages(work, work, work), slots.snapshot());
                assertNull(slots.tryAdmit());
                long start = allocation.getCurrentThreadAllocatedBytes();
                var replacement = prepareReplacement.get();
                preparedDuringRecovery = allocation.getCurrentThreadAllocatedBytes() - start;
                java.lang.ref.Reference.reachabilityFence(replacement);
            } finally { resume.countDown(); }
            for (var future : pending) {
                var result = future.get(5, TimeUnit.SECONDS);
                result.permit().workDone();
                assertTrue(completed.offer(result));
            }
        }
        for (int count = work; count < values; ) {
            var active = new java.util.ArrayList<Ready>();
            for (int j = 0; j < work && count < values; j++, count++) {
                var permit = slots.tryAdmit();
                assertNotNull(permit);
                active.add(new Ready(recover.restore(), permit));
            }
            assertNull(slots.tryAdmit());
            for (var result : active) {
                result.permit().workDone();
                assertTrue(completed.offer(result));
            }
        }
        assertEquals(new InstanceCapacityProbeTest.Stages(0, values, delivery), slots.snapshot());
        assertNull(slots.tryAdmit());
        while (!completed.isEmpty()) {
            var result = completed.remove();
            assertEquals(64, result.value().getName().length());
            result.permit().dispose();
        }
        var recovered = slots.tryAdmit();
        assertNotNull(recovered);
        recovered.workDone();
        recovered.dispose();
        assertEquals(new InstanceCapacityProbeTest.Stages(0, 0, 0), slots.snapshot());
        assertEquals(1624, transport.maxFrameBytes());
        // 06G/实验 §9 的数组、引用及 Wide 浅布局代表性分项。
        long subtotal = 2L * transport.maxFrameBytes() + work * 393234L + values * 5408L + delivery * 4L;
        System.out.printf("G3 configured role=%s W=%d V=%d delivery=%d generations=2 preparation=1 subtotal=%d%n",
                role, work, values, delivery, subtotal);
        System.out.printf("G3 parallel role=%s concurrent=%d allocationAtBarrier=%d allocationTotal=%d preparationAllocated=%d%n",
                role, work, allocatedAtBarrier.get(), allocatedTotal.get(), preparedDuringRecovery);
        long metadata = Math.addExact(roleGraph.bytes(), roleGraph.frontierBytes());
        long sampledAllocation = Math.addExact(allocatedTotal.get(), preparedDuringRecovery);
        System.out.printf("G3 role budget role=%s stageEnvelope=%d observedMetadata=%d scopedAllocation=%d sampleTotal=%d%n",
                role, subtotal, metadata, sampledAllocation, Math.addExact(Math.addExact(subtotal, metadata), sampledAllocation));
    }

    private static void verifyFrameBudget(byte[] bytes, String role) throws Exception {
        var header = new WireProtocol(new TransportConfig(1624, 5000))
                .readHeader(java.nio.ByteBuffer.wrap(bytes));
        for (int difference : new int[]{0, 1}) {
            var ledger = new InstanceCapacityProbeTest.Ledger(2 * bytes.length - difference);
            var admission = new FrameAdmission(2, ledger);
            try (var first = admission.tryOpen(header); var second = admission.tryOpen(header)) {
                assertNotNull(first);
                System.arraycopy(bytes, 0, first.borrowBytes(), 0, bytes.length);
                if (difference == 0) {
                    assertNotNull(second);
                    System.arraycopy(bytes, 0, second.borrowBytes(), 0, bytes.length);
                    assertEquals(2 * bytes.length, ledger.held());
                } else {
                    assertNull(second);
                    assertEquals(bytes.length, ledger.held());
                }
                assertNull(admission.tryOpen(header));
            }
            try (var retry = admission.tryOpen(header)) {
                assertNotNull(retry);
            }
            assertEquals(0, ledger.held());
        }
        System.out.printf("G3 role boundary role=%s frameSlots=2 exact=%d oneLess=%d recovered=true%n",
                role, 2 * bytes.length, 2 * bytes.length - 1);
    }

    private static void verifyDirectoryBudget(ProtocolAssembly client, ProtocolAssembly provider, ExchangeService target) {
        verifyGenerations(() -> client.prepare(MethodCatalog.inspect(ExchangeApi.class)));
        verifyGenerations(() -> {
            var definition = ServiceDefinition.prepare(ExchangeApi.class, target);
            return List.of(definition, provider.prepare(definition.catalog()));
        });
    }

    private static void verifyGenerations(java.util.function.Supplier<Object> prepare) {
        var slots = new GenerationSlots(prepare);
        var old = slots.prepare();
        var next = slots.prepare();
        assertNotNull(old);
        assertNotNull(next);
        assertNull(slots.prepare());
        old.close();
        try (var replacement = slots.prepare()) {
            assertNotNull(replacement);
            assertNull(slots.prepare());
        } finally {
            next.close();
        }
        assertEquals(2, slots.available.availablePermits());
        var phase = new java.util.concurrent.atomic.AtomicReference<GenerationSlots>();
        var probe = new GenerationSlots(() -> {
            assertEquals(1, phase.get().available.availablePermits());
            assertNull(phase.get().prepare());
            return prepare.get();
        });
        phase.set(probe);
        try (var first = probe.prepare()) { assertNotNull(first); }
        assertEquals(2, probe.available.availablePermits());
        assertEquals(1, probe.preparing.availablePermits());
    }

    // 实验角色将准备中和实际保有的代次计入同一组固定槽。
    private static final class GenerationSlots {
        private final java.util.concurrent.Semaphore available = new java.util.concurrent.Semaphore(2);
        private final java.util.concurrent.Semaphore preparing = new java.util.concurrent.Semaphore(1);
        private final java.util.function.Supplier<Object> prepare;

        GenerationSlots(java.util.function.Supplier<Object> prepare) { this.prepare = prepare; }

        Generation prepare() {
            if (!preparing.tryAcquire()) return null;
            try {
                if (!available.tryAcquire()) return null;
                try {
                    return new Generation(prepare.get());
                } catch (RuntimeException | Error failure) {
                    available.release();
                    throw failure;
                }
            } finally {
                preparing.release();
            }
        }

        private final class Generation implements AutoCloseable {
            private Object directory;

            Generation(Object directory) { this.directory = directory; }

            @Override public void close() {
                if (directory == null) return;
                directory = null;
                available.release();
            }
        }
    }

    private static byte[] frameBytes(OutboundFrame frame) throws Exception {
        try (frame) {
            var buffer = java.nio.ByteBuffer.allocate(frame.header().frameLength());
            frame.writeTo(buffer);
            return buffer.array();
        }
    }
}
