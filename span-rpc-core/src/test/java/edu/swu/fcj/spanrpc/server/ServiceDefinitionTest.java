package edu.swu.fcj.spanrpc.server;

import edu.swu.fcj.spanrpc.model.MethodSignature;
import edu.swu.fcj.spanrpc.server.fixture.PublicChild;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;

class ServiceDefinitionTest {
    static class Provider implements PublicChild {
        @Override public String ping() { throw new AssertionError("prepare called the target"); }
        public String extra() { throw new AssertionError("untrusted implementation method"); }
    }

    @Test
    void preparesOnlyTheAuthorizedCrossPackageMethodOnAnIndependentReflectionObject() throws NoSuchMethodException {
        Provider target = new Provider();
        Method original = PublicChild.class.getMethod("ping");
        assertFalse(original.canAccess(target));

        ServiceDefinition definition = ServiceDefinition.prepare(PublicChild.class, target);
        MethodSignature key = MethodSignature.from(original);
        BoundMethod bound = definition.findBound(key).orElseThrow();
        assertSame(target, bound.target());
        assertSame(definition.catalog().find(key).orElseThrow(), bound.serviceMethod());
        assertEquals(original, bound.method());
        assertTrue(bound.method().canAccess(target));
        assertFalse(original.canAccess(target));
        assertFalse(bound.serviceMethod().newInvocationMethod().canAccess(target));

        Method extra = Provider.class.getMethod("extra");
        assertTrue(definition.findBound(MethodSignature.from(extra)).isEmpty());
        assertTrue(definition.catalog().resolveLocal(extra).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> definition.findBound(null));
    }

    interface Generic<T> { T convert(T source); }
    interface Specialized extends Generic<String> { @Override String convert(String source); }

    @Test
    void bindsOnlyTheRealSignatureAndNeverInvokesTheTarget() throws NoSuchMethodException {
        Specialized target = value -> fail("unexpected invocation");
        ServiceDefinition definition = ServiceDefinition.prepare(Specialized.class, target);
        Method bridge = Specialized.class.getMethod("convert", Object.class);
        Method real = Specialized.class.getMethod("convert", String.class);
        assertTrue(bridge.isBridge());
        assertTrue(definition.findBound(MethodSignature.from(bridge)).isEmpty());
        assertEquals(real, definition.findBound(MethodSignature.from(real)).orElseThrow().method());
    }

    interface NoBusiness { default void noop() {} }

    @Test
    void rejectsInvalidTargetsAndFailedCatalogsBeforeReturningADefinition() {
        Provider target = new Provider();
        assertThrows(IllegalArgumentException.class, () -> ServiceDefinition.prepare(null, target));
        assertThrows(IllegalArgumentException.class, () -> ServiceDefinition.prepare(Provider.class, target));
        assertThrows(IllegalArgumentException.class, () -> ServiceDefinition.prepare(PublicChild.class, null));
        assertThrows(IllegalArgumentException.class, () -> ServiceDefinition.prepare(PublicChild.class, new Object()));
        assertThrows(IllegalArgumentException.class, () -> ServiceDefinition.prepare(NoBusiness.class, new NoBusiness() {}));
    }
}
