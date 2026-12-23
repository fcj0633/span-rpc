package edu.swu.fcj.spanrpc.config;

import edu.swu.fcj.spanrpc.model.MethodSignature;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;
import edu.swu.fcj.spanrpc.server.ServiceDefinition;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static edu.swu.fcj.spanrpc.config.ConfigValidationTest.endpoint;
import static edu.swu.fcj.spanrpc.config.ConfigValidationTest.registry;
import static edu.swu.fcj.spanrpc.config.RegistryMode.*;
import static org.junit.jupiter.api.Assertions.*;

public class ConfigSnapshotTest {
    public interface Api {
        String echo(String value);
        String echo(int value);
    }
    public interface Other { int other(); }
    public interface NoBusiness { default int local() { return 1; } }

    public static final class Target implements Api, Other {
        final AtomicInteger calls = new AtomicInteger();
        public String echo(String value) { calls.incrementAndGet(); return value; }
        public String echo(int value) { calls.incrementAndGet(); return Integer.toString(value); }
        public int other() { calls.incrementAndGet(); return 5; }
    }

    @Test
    void immutableRegistryAndIndependentReferenceSnapshotsSurviveSourceChangesAndConcurrentReads() throws Exception {
        var first = RegistryEndpoint.of("registry.invalid", 8848);
        var source = new ArrayList<>(List.of(first));
        var settings = new RegistrySettings(source);
        var client = ClientConfig.create(NACOS, settings, 3000, new CallOverrides(2000, LoadBalanceMode.RANDOM), null);
        var other = ClientConfig.create(NACOS, registry(), 4000, new CallOverrides(1000, null), null);
        var a = client.prepareReference(new ReferenceConfig(Api.class, null, new CallOverrides(5000, null)));
        var b = client.prepareReference(new ReferenceConfig(Api.class, null, new CallOverrides(null, LoadBalanceMode.ROUND_ROBIN)));
        var c = other.prepareReference(new ReferenceConfig(Api.class, null, null));
        source.set(0, RegistryEndpoint.of("changed.invalid", 8848));
        assertEquals(List.of(first), client.registry().endpoints());
        assertThrows(UnsupportedOperationException.class, () -> settings.endpoints().clear());
        assertEquals(3000, client.connectTimeoutMillis());
        assertEquals(4000, other.connectTimeoutMillis());
        assertEquals(new CallPolicy(5000, LoadBalanceMode.RANDOM), a.policy());
        assertEquals(new CallPolicy(2000, LoadBalanceMode.ROUND_ROBIN), b.policy());
        assertEquals(new CallPolicy(1000, LoadBalanceMode.ROUND_ROBIN), c.policy());

        try (var executor = Executors.newFixedThreadPool(4)) {
            Callable<Void> work = () -> {
                for (int i = 0; i < 1000; i++) {
                    assertEquals(first, client.registry().endpoints().getFirst());
                    assertEquals(5000, a.policy().timeoutMillis());
                    assertEquals(2000, b.policy().timeoutMillis());
                    assertEquals(1000, c.policy().timeoutMillis());
                }
                return null;
            };
            for (var future : executor.invokeAll(List.of(work, work, work, work), 30, TimeUnit.SECONDS)) {
                future.get();
            }
        }
    }

    @Test
    void realPreparedCatalogPreservesOverloadAndDefaultIdentity() {
        var client = ClientConfig.create(DIRECT, null, null, null, null);
        var reference = client.prepareReference(new ReferenceConfig(Api.class, endpoint("127.0.0.1", 8080), null));
        assertSame(Api.class, reference.serviceInterface());
        assertEquals(ServiceIdentity.of(Api.class), reference.identity());
        assertEquals(ServiceIdentity.DEFAULT_GROUP, reference.identity().group());
        assertEquals(ServiceIdentity.DEFAULT_VERSION, reference.identity().version());
        assertEquals(2, reference.catalog().entries().size());
        assertTrue(reference.catalog().find(new MethodSignature("echo", List.of("java.lang.String"))).isPresent());
        assertTrue(reference.catalog().find(new MethodSignature("echo", List.of("int"))).isPresent());
        assertThrows(UnsupportedOperationException.class, () -> reference.catalog().entries().clear());
        assertThrows(IllegalArgumentException.class, () -> new ReferenceConfig(String.class, null, null));
        assertThrows(NullPointerException.class, () -> new ReferenceConfig(null, null, null));
        assertThrows(NullPointerException.class, () -> client.prepareReference(null));
        var invalid = assertThrows(IllegalArgumentException.class, () -> client.prepareReference(
                new ReferenceConfig(NoBusiness.class, endpoint("127.0.0.1", 8080), null)));
        assertTrue(invalid.getMessage().contains("reference.serviceInterface"));
        assertNull(invalid.getCause());
    }

    @Test
    void actualExposureDefinitionsFreezeByCompleteIdentityAndPreserveIntentionalTargetBinding() {
        var config = ServerConfig.create(DIRECT, null, endpoint("0.0.0.0", 8080), null, null);
        var target = new Target();
        ServiceDefinition api = config.prepareExposure(Api.class, target);
        ServiceDefinition other = config.prepareExposure(Other.class, target);
        var source = new ArrayList<>(List.of(api, other));
        var snapshot = config.freezeExposures(source);
        source.clear();
        assertEquals(2, snapshot.size());
        assertSame(api, snapshot.get(ServiceIdentity.of(Api.class)));
        assertSame(other, snapshot.get(ServiceIdentity.of(Other.class)));
        assertThrows(UnsupportedOperationException.class, snapshot::clear);
        assertEquals(0, target.calls.get());
        assertThrows(IllegalArgumentException.class, () -> config.freezeExposures(List.of(api, api)));
        var duplicate = config.prepareExposure(Api.class, new Target());
        assertThrows(IllegalArgumentException.class, () -> config.freezeExposures(List.of(api, other, duplicate)));
        assertThrows(NullPointerException.class, () -> config.freezeExposures(Arrays.asList(api, null)));
        assertThrows(NullPointerException.class, () -> config.freezeExposures(null));
        assertThrows(IllegalArgumentException.class, () -> config.prepareExposure(Api.class, new Object()));
        assertThrows(IllegalArgumentException.class, () -> config.prepareExposure(String.class, target));
        assertThrows(NullPointerException.class, () -> config.prepareExposure(null, target));
        assertThrows(NullPointerException.class, () -> config.prepareExposure(Api.class, null));
        var separate = ServerConfig.create(DIRECT, null, endpoint("0.0.0.0", 8081), null, null);
        assertSame(duplicate, separate.freezeExposures(List.of(duplicate)).get(duplicate.identity()));
        assertSame(api, snapshot.get(api.identity()));
    }
}
