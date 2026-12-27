package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.codec.StructureLimits;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.config.TransportConfig;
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
        private String name;
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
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
        try (var clientCodec = CodecAssembly.openDefault(config);
             var providerCodec = CodecAssembly.openDefault(config)) {
            var client = new ProtocolAssembly(transport, clientCodec);
            var provider = new ProtocolAssembly(transport, providerCodec);
            var clientOld = client.prepare(MethodCatalog.inspect(ExchangeApi.class));
            var target = new ExchangeService();
            var providerDefinitionOld = ServiceDefinition.prepare(ExchangeApi.class, target);
            var providerOld = provider.prepare(providerDefinitionOld.catalog());
            long start = allocation.getCurrentThreadAllocatedBytes();
            var clientCatalog = MethodCatalog.inspect(ExchangeApi.class);
            var clientNext = client.prepare(clientCatalog);
            long clientAllocated = allocation.getCurrentThreadAllocatedBytes() - start;
            start = allocation.getCurrentThreadAllocatedBytes();
            var providerDefinitionNext = ServiceDefinition.prepare(ExchangeApi.class, target);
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
            System.out.printf("G3 role pair request=%d response=%d clientShallow=%d providerShallow=%d clientPrep=%d providerPrep=%d generations=2 each%n",
                    request.length, reply.length, sizes.getObjectSize(result), sizes.getObjectSize(argument),
                    clientAllocated, providerAllocated);
            java.lang.ref.Reference.reachabilityFence(clientOld);
            java.lang.ref.Reference.reachabilityFence(providerOld);
            java.lang.ref.Reference.reachabilityFence(providerDefinitionOld);
            java.lang.ref.Reference.reachabilityFence(providerDefinitionNext);
        }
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
    }

    // 实验角色将准备中和实际保有的代次计入同一组固定槽。
    private static final class GenerationSlots {
        private final java.util.concurrent.Semaphore available = new java.util.concurrent.Semaphore(2);
        private final java.util.function.Supplier<Object> prepare;

        GenerationSlots(java.util.function.Supplier<Object> prepare) { this.prepare = prepare; }

        Generation prepare() {
            if (!available.tryAcquire()) return null;
            try {
                return new Generation(prepare.get());
            } catch (RuntimeException | Error failure) {
                available.release();
                throw failure;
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
