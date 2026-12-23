package edu.swu.fcj.spanrpc.config;

import org.junit.jupiter.api.Test;

import static edu.swu.fcj.spanrpc.config.RegistryMode.DIRECT;
import static org.junit.jupiter.api.Assertions.*;

class LifecycleConfigTest {
    @Test
    void defaultsAndValidationKeepExistingConfigFactoriesUsable() {
        var defaults = LifecycleConfig.defaults();
        assertEquals(new LifecycleConfig(10_000, 5_000, 5_000), defaults);
        var listen = IpEndpoint.ofLiteral("0.0.0.0", 8080);
        var client = ClientConfig.create(DIRECT, null, null, null, null);
        var server = ServerConfig.create(DIRECT, null, listen, null, null);
        assertEquals(defaults, client.lifecycle());
        assertEquals(defaults, server.lifecycle());
        assertEquals(defaults, ClientConfig.create(DIRECT, null, null, null, null, null).lifecycle());
        assertEquals(defaults, ServerConfig.create(DIRECT, null, listen, null, null, null).lifecycle());
        assertEquals(new LifecycleConfig(1, Integer.MAX_VALUE, 1), new LifecycleConfig(1, Integer.MAX_VALUE, 1));
        assertThrows(IllegalArgumentException.class, () -> new LifecycleConfig(0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new LifecycleConfig(1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new LifecycleConfig(1, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new LifecycleConfig(-1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new LifecycleConfig(1, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> new LifecycleConfig(1, 1, -1));
    }

    @Test
    void independentlyConfiguredRolesKeepFixedLifecycleWithoutChangingCallPolicy() {
        var clientLimits = new LifecycleConfig(1, 2, 3);
        var serverLimits = new LifecycleConfig(4, 5, Integer.MAX_VALUE);
        var client = ClientConfig.create(DIRECT, null, 20, new CallOverrides(10, null), null, clientLimits);
        var server = ServerConfig.create(DIRECT, null, IpEndpoint.ofLiteral("0.0.0.0", 8080), null, null, serverLimits);
        assertSame(clientLimits, client.lifecycle());
        assertSame(serverLimits, server.lifecycle());
        assertEquals(20, client.connectTimeoutMillis());
        assertEquals(10, client.defaultPolicy().timeoutMillis());
        assertEquals(2, CallOverrides.class.getRecordComponents().length);
        assertEquals(3, ReferenceConfig.class.getRecordComponents().length);
    }
}
