package edu.swu.fcj.spanrpc.model;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ServiceIdentityTest {
    private interface Catalog {
    }

    @Test
    void usesBinaryNameAndDefaultsEvenForAnEmptyInterface() {
        String name = ServiceIdentityTest.class.getName() + "$Catalog";
        ServiceIdentity identity = ServiceIdentity.of(Catalog.class);
        ServiceIdentity expected = new ServiceIdentity(name, "default", "1.0.0");

        assertEquals(expected, identity);
        assertEquals(expected.hashCode(), identity.hashCode());
        assertNotEquals(identity, new ServiceIdentity("other.Catalog", "default", "1.0.0"));
        assertNotEquals(identity, new ServiceIdentity(name, "Default", "1.0.0"));
        assertNotEquals(identity, new ServiceIdentity(name, "default", "1.0.1"));
    }

    @Test
    void rejectsNonInterfacesAndInvalidFieldsWithoutNormalization() {
        assertThrows(IllegalArgumentException.class, () -> ServiceIdentity.of(null));
        assertThrows(IllegalArgumentException.class, () -> ServiceIdentity.of(String.class));
        for (String invalid : Arrays.asList(null, "", " \t", " leading", "trailing\u3000")) {
            assertThrows(IllegalArgumentException.class, () -> new ServiceIdentity(invalid, "g", "v"));
            assertThrows(IllegalArgumentException.class, () -> new ServiceIdentity("I", invalid, "v"));
            assertThrows(IllegalArgumentException.class, () -> new ServiceIdentity("I", "g", invalid));
        }
    }
}
