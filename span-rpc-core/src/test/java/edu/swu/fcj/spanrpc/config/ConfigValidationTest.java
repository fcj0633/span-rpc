package edu.swu.fcj.spanrpc.config;

import edu.swu.fcj.spanrpc.error.Failure;
import edu.swu.fcj.spanrpc.error.FailureStage;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;
import edu.swu.fcj.spanrpc.error.RpcException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static edu.swu.fcj.spanrpc.config.LoadBalanceMode.*;
import static edu.swu.fcj.spanrpc.config.RegistryMode.*;
import static org.junit.jupiter.api.Assertions.*;

class ConfigValidationTest {
    public interface Api { String echo(String value); }

    static IpEndpoint endpoint(String ip, int port) {
        return IpEndpoint.ofLiteral(ip, port);
    }

    static RegistrySettings registry() {
        return new RegistrySettings(List.of(RegistryEndpoint.of("registry.invalid", 8848)));
    }

    @Test
    void strictIpLiteralAndPortBoundariesHaveCanonicalIdentity() {
        assertEquals("127.0.0.1", endpoint("127.0.0.1", 1).address().getHostAddress());
        assertEquals(65535, endpoint("127.0.0.1", 65535).port());
        assertEquals(endpoint("::1", 8080), endpoint("0:0:0:0:0:0:0:1", 8080));
        assertEquals(endpoint("::ffff:127.0.0.1", 8080), endpoint("127.0.0.1", 8080));
        assertEquals(endpoint("::ffff:127.0.0.1", 8080).hashCode(), endpoint("127.0.0.1", 8080).hashCode());
        assertNotEquals(endpoint("127.0.0.1", 8080), endpoint("127.0.0.1", 8081));
        assertTrue(endpoint("::", 8080).address().isAnyLocalAddress());
        for (String invalid : List.of("", "127.1", "127.00.0.1", "256.0.0.1", "127.0.0.1.",
                "127.0.0.1\n", " 127.0.0.1", "registry.invalid", "::1%25eth0", "[::1]",
                ":::1", "::ffff:127.00.0.1", "１２７.0.0.1", "a".repeat(46))) {
            assertThrows(IllegalArgumentException.class, () -> endpoint(invalid, 8080));
        }
        assertThrows(NullPointerException.class, () -> endpoint(null, 8080));
        for (int invalid : new int[]{Integer.MIN_VALUE, -1, 0, 65_536, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> endpoint("127.0.0.1", invalid));
        }
    }

    @Test
    void registryHostSyntaxIsIndependentOfReachability() {
        assertEquals("registry.invalid", RegistryEndpoint.of("REGISTRY.Invalid", 8848).host());
        assertEquals("registry.invalid.", RegistryEndpoint.of("registry.invalid.", 8848).host());
        assertNotEquals(RegistryEndpoint.of("registry.invalid.", 8848), RegistryEndpoint.of("registry.invalid", 8848));
        assertEquals(RegistryEndpoint.of("::ffff:127.0.0.1", 8848), RegistryEndpoint.of("127.0.0.1", 8848));
        assertEquals(RegistryEndpoint.of("::1", 8848), RegistryEndpoint.of("0:0:0:0:0:0:0:1", 8848));
        assertEquals("a".repeat(63) + ".invalid", RegistryEndpoint.of("a".repeat(63) + ".invalid", 1).host());
        String max = "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(61);
        assertEquals(253, RegistryEndpoint.of(max, 65535).host().length());
        for (String invalid : List.of("", "0.0.0.0", "::", "::ffff:0.0.0.0", "255.255.255.255",
                "224.0.0.1", "ff02::1", "127.1", "http://registry.invalid",
                "a@registry.invalid", "bad_host", "registry.invalid/path", "-bad.invalid",
                "bad-.invalid", "bad..invalid", "bad.invalid..", "host invalid", "a".repeat(64) + ".invalid",
                max + ".", "注册.invalid")) {
            assertThrows(IllegalArgumentException.class, () -> RegistryEndpoint.of(invalid, 8848));
        }
        assertThrows(NullPointerException.class, () -> RegistryEndpoint.of(null, 8848));
        assertThrows(IllegalArgumentException.class, () -> RegistryEndpoint.of("registry.invalid", 0));
        assertThrows(IllegalArgumentException.class, () -> RegistryEndpoint.of("registry.invalid", 65536));
    }

    @Test
    void registryListRejectsEmptyOversizedNullAndCanonicalDuplicates() {
        var first = RegistryEndpoint.of("registry.invalid", 8848);
        assertEquals(1, new RegistrySettings(List.of(first)).endpoints().size());
        var addresses = new ArrayList<RegistryEndpoint>();
        for (int i = 0; i < 32; i++) addresses.add(RegistryEndpoint.of("registry" + i + ".invalid", 8848));
        assertEquals(32, new RegistrySettings(addresses).endpoints().size());
        addresses.add(first);
        assertThrows(IllegalArgumentException.class, () -> new RegistrySettings(addresses));
        assertThrows(IllegalArgumentException.class, () -> new RegistrySettings(List.of()));
        assertThrows(NullPointerException.class, () -> new RegistrySettings(null));
        assertThrows(NullPointerException.class, () -> new RegistrySettings(Arrays.asList(first, null)));
        assertThrows(IllegalArgumentException.class, () -> new RegistrySettings(List.of(first, RegistryEndpoint.of("REGISTRY.INVALID", 8848))));
        assertThrows(IllegalArgumentException.class, () -> new RegistrySettings(List.of(
                RegistryEndpoint.of("::ffff:127.0.0.1", 8848), RegistryEndpoint.of("127.0.0.1", 8848))));
        assertEquals(2, new RegistrySettings(List.of(first, RegistryEndpoint.of("registry.invalid", 8849))).endpoints().size());
    }

    @Test
    void actualInstanceModesAndReferenceScopesRejectMixedSettings() {
        var registry = registry();
        var endpoint = endpoint("127.0.0.1", 8080);
        var client = ClientConfig.create(DIRECT, null, null, null, null);
        var server = ServerConfig.create(NACOS, registry, endpoint("0.0.0.0", 8080), endpoint, null);
        assertEquals(DIRECT, client.mode());
        assertEquals(NACOS, server.mode());
        assertEquals(endpoint, server.advertised());
        assertTrue(server.listen().address().isAnyLocalAddress());
        assertEquals(endpoint, client.prepareReference(new ReferenceConfig(Api.class, endpoint, null)).directTarget());
        var discovery = ClientConfig.create(NACOS, registry, null, null, null);
        assertNull(discovery.prepareReference(new ReferenceConfig(Api.class, null, null)).directTarget());
        assertThrows(NullPointerException.class, () -> ClientConfig.create(null, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> ClientConfig.create(DIRECT, registry, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> ClientConfig.create(NACOS, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> client.prepareReference(new ReferenceConfig(Api.class, null, null)));
        assertThrows(IllegalArgumentException.class, () -> discovery.prepareReference(new ReferenceConfig(Api.class, endpoint, null)));
        assertThrows(IllegalArgumentException.class, () -> ClientConfig.create(DIRECT, null, null, new CallOverrides(null, ROUND_ROBIN), null));
        assertThrows(IllegalArgumentException.class, () -> client.prepareReference(new ReferenceConfig(Api.class, endpoint, new CallOverrides(null, RANDOM))));
    }

    @Test
    void listenerAndTargetAddressRolesAreValidatedSeparately() {
        var registry = registry();
        var loopback = endpoint("127.0.0.1", 9090);
        var wildcard = endpoint("::", 8080);
        assertEquals(wildcard, ServerConfig.create(DIRECT, null, wildcard, null, null).listen());
        assertEquals(loopback, ServerConfig.create(NACOS, registry, wildcard, loopback, null).advertised());
        assertThrows(NullPointerException.class, () -> ServerConfig.create(null, null, wildcard, null, null));
        assertThrows(NullPointerException.class, () -> ServerConfig.create(DIRECT, null, null, null, null));
        assertThrows(NullPointerException.class, () -> ServerConfig.create(NACOS, registry, wildcard, null, null));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.create(DIRECT, registry, wildcard, null, null));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.create(NACOS, null, wildcard, loopback, null));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.create(DIRECT, null, wildcard, loopback, null));
        for (String ip : List.of("0.0.0.0", "::", "224.0.0.1", "ff02::1", "255.255.255.255")) {
            var invalid = endpoint(ip, 8080);
            assertThrows(IllegalArgumentException.class, () -> new ReferenceConfig(Api.class, invalid, null));
            assertThrows(IllegalArgumentException.class, () -> ServerConfig.create(NACOS, registry, wildcard, invalid, null));
        }
        for (String ip : List.of("224.0.0.1", "ff02::1", "255.255.255.255")) {
            assertThrows(IllegalArgumentException.class, () -> ServerConfig.create(DIRECT, null, endpoint(ip, 8080), null, null));
        }
    }

    @Test
    void defaultsAndOverridesAreIndependentPerFieldAndValidateEveryLayer() {
        var client = ClientConfig.create(NACOS, registry(), 1500, new CallOverrides(2000, RANDOM), null);
        assertEquals(new CallPolicy(2000, RANDOM), client.defaultPolicy());
        assertEquals(new CallPolicy(5000, RANDOM),
                client.prepareReference(new ReferenceConfig(Api.class, null, new CallOverrides(5000, null))).policy());
        assertEquals(new CallPolicy(2000, ROUND_ROBIN),
                client.prepareReference(new ReferenceConfig(Api.class, null, new CallOverrides(null, ROUND_ROBIN))).policy());
        assertEquals(client.defaultPolicy(), client.prepareReference(new ReferenceConfig(Api.class, null, null)).policy());
        assertEquals(1500, client.connectTimeoutMillis());
        var defaults = ClientConfig.create(NACOS, registry(), null, null, null);
        assertEquals(new CallPolicy(3000, ROUND_ROBIN), defaults.defaultPolicy());
        assertEquals(3000, defaults.connectTimeoutMillis());
        for (int invalid : new int[]{0, -1, Integer.MIN_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> new CallOverrides(invalid, null));
            assertThrows(IllegalArgumentException.class, () -> new CallPolicy(invalid, ROUND_ROBIN));
            assertThrows(IllegalArgumentException.class, () -> ClientConfig.create(DIRECT, null, invalid, null, null));
            assertThrows(IllegalArgumentException.class, () -> {
                var lower = ClientConfig.create(NACOS, registry(), null, new CallOverrides(invalid, RANDOM), null);
                lower.prepareReference(new ReferenceConfig(Api.class, null, new CallOverrides(5000, null)));
            });
        }
        assertThrows(NullPointerException.class, () -> new CallPolicy(3000, null));
        var maximum = ClientConfig.create(DIRECT, null, Integer.MAX_VALUE, new CallOverrides(1, null), null);
        assertEquals(Integer.MAX_VALUE, maximum.connectTimeoutMillis());
        assertEquals(1, maximum.defaultPolicy().timeoutMillis());
        assertEquals(Integer.MAX_VALUE, maximum.prepareReference(new ReferenceConfig(Api.class, endpoint("127.0.0.1", 1),
                new CallOverrides(Integer.MAX_VALUE, null))).policy().timeoutMillis());
        assertEquals(List.of("timeoutMillis", "balance"),
                Arrays.stream(CallOverrides.class.getRecordComponents()).map(component -> component.getName()).toList());
        assertEquals(List.of("serviceInterface", "directTarget", "overrides"),
                Arrays.stream(ReferenceConfig.class.getRecordComponents()).map(component -> component.getName()).toList());
    }

    @Test
    void configurationDiagnosticsUseFixedFieldsWithoutUntrustedText() {
        String secret = "SIMULATED_SECRET\n";
        var invalidIp = assertThrows(IllegalArgumentException.class, () -> endpoint(secret, 8080));
        var invalidHost = assertThrows(IllegalArgumentException.class, () -> RegistryEndpoint.of(secret, 8848));
        assertTrue(invalidIp.getMessage().contains("ip.address"));
        assertTrue(invalidHost.getMessage().contains("registry.host"));
        assertFalse(invalidIp.toString().contains(secret));
        assertFalse(invalidHost.toString().contains(secret));
        assertNull(invalidIp.getCause());
        assertNull(invalidHost.getCause());
        var endpoint = RegistryEndpoint.of("sensitive-host.invalid", 8848);
        assertFalse(endpoint.toString().contains(endpoint.host()));
        assertFalse(new RegistrySettings(List.of(endpoint)).toString().contains(endpoint.host()));

        // 角色公共入口未来使用既有错误模型；当前只验证安全归一的值合同。
        var publicError = new RpcException(Failure.local(RpcErrorCode.CONFIGURATION, FailureStage.CONFIGURATION));
        assertEquals(RpcErrorCode.CONFIGURATION, publicError.code());
        assertTrue(publicError.executionSummary().isEmpty());
        assertNull(publicError.getCause());
        assertFalse(publicError.getMessage().contains(secret));
    }

    @Test
    void existingTimeAndResourceArithmeticBoundariesFitCheckedLong() {
        long timeoutNanos = Math.multiplyExact((long) Integer.MAX_VALUE, 1_000_000L);
        assertEquals(2_147_483_647_000_000L, timeoutNanos);
        long overlap = Math.multiplyExact(2L, 16L << 20);
        long total = Math.multiplyExact(128L, overlap);
        assertEquals(4_294_967_296L, total);
        assertEquals(0, (int) total);
        assertThrows(ArithmeticException.class, () -> Math.multiplyExact(Long.MAX_VALUE, 2L));
        assertThrows(ArithmeticException.class, () -> Math.addExact(Long.MAX_VALUE, 1L));
    }
}
