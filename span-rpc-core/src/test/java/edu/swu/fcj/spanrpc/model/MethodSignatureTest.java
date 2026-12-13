package edu.swu.fcj.spanrpc.model;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MethodSignatureTest {
    private interface Parent {
        Number find(Long id);
    }

    private interface Catalog extends Parent {
        Number find(long id);
        Number find(String id);
        void search(String name, int limit);
        void search(int limit, String name);
        int count();
        int sum(int[] values);
        void batch(String... values);
    }

    private interface Other {
        String find(Long id);
    }

    @Test
    void distinguishesDeclaredOverloadsButIgnoresOwnerAndReturnType() throws NoSuchMethodException {
        MethodSignature inherited = MethodSignature.from(Catalog.class.getMethod("find", Long.class));
        assertEquals(new MethodSignature("find", List.of("java.lang.Long")), inherited);
        assertEquals(inherited, MethodSignature.from(Other.class.getMethod("find", Long.class)));
        assertEquals(new MethodSignature("find", List.of("long")),
                MethodSignature.from(Catalog.class.getMethod("find", long.class)));
        assertEquals(new MethodSignature("find", List.of("java.lang.String")),
                MethodSignature.from(Catalog.class.getMethod("find", String.class)));

        MethodSignature ordered = MethodSignature.from(Catalog.class.getMethod("search", String.class, int.class));
        assertEquals(List.of("java.lang.String", "int"), ordered.parameterTypeNames());
        assertNotEquals(ordered, MethodSignature.from(Catalog.class.getMethod("search", int.class, String.class)));
    }

    @Test
    void preservesArityAndArrayBinaryNames() throws NoSuchMethodException {
        assertEquals(new MethodSignature("count", List.of()),
                MethodSignature.from(Catalog.class.getMethod("count")));
        assertEquals(new MethodSignature("sum", List.of("[I")),
                MethodSignature.from(Catalog.class.getMethod("sum", int[].class)));
        assertEquals(new MethodSignature("batch", List.of("[Ljava.lang.String;")),
                MethodSignature.from(Catalog.class.getMethod("batch", String[].class)));
    }

    @Test
    void copiesTypeNamesAndKeepsTheKeyStable() {
        List<String> input = new ArrayList<>(List.of("example.Unknown"));
        MethodSignature signature = new MethodSignature("lookup", input);
        input.clear();

        MethodSignature expected = new MethodSignature("lookup", List.of("example.Unknown"));
        assertEquals(expected, signature);
        assertEquals(expected.hashCode(), signature.hashCode());
        assertThrows(UnsupportedOperationException.class, () -> signature.parameterTypeNames().clear());
    }

    @Test
    void rejectsInvalidNamesAndNullInputs() {
        assertThrows(IllegalArgumentException.class, () -> MethodSignature.from(null));
        assertThrows(IllegalArgumentException.class, () -> new MethodSignature("find", null));
        for (String invalid : Arrays.asList(null, "", " \t", " leading", "trailing\u3000")) {
            assertThrows(IllegalArgumentException.class, () -> new MethodSignature(invalid, List.of()));
            assertThrows(IllegalArgumentException.class,
                    () -> new MethodSignature("find", Arrays.asList("int", invalid)));
        }
    }
}
