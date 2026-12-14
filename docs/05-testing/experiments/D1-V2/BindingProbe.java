package edu.swu.fcj.spanrpc.experiment;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Set;

/** Counterexamples to relying on ordinary bean binding with common strict flags. */
public final class BindingProbe {
    public static class Bean {
        static int created;
        private int number;
        public Bean() { created++; }
        public int getNumber() { return number; }
        public void setNumber(int value) { number = value; }
    }

    public static class Changing {
        private int calls;
        public String getName() { return ++calls == 1 ? "ok" : "longer"; }
    }

    public static void main(String[] args) throws Exception {
        var mapper = JsonMapper.builder()
                .disable(MapperFeature.USE_ANNOTATIONS, MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                .build();
        Probe.check(mapper.version().toString().equals("2.21.10"));
        Bean empty = mapper.readValue("{}", Bean.class);
        JavaType setType = mapper.getTypeFactory().constructCollectionType(Set.class, Integer.class);
        Set<Integer> set = mapper.readerFor(setType).readValue("[1,1]");
        Bean.created = 0;
        List<Bean> all = mapper.readerForListOf(Bean.class)
                .readValue("[{\"number\":1},{\"number\":2},{\"number\":3}]");
        var changing = new Changing();
        String first = changing.getName();
        String json = mapper.writerFor(Changing.class).writeValueAsString(changing);
        Probe.check(empty.getNumber() == 0 && set.equals(Set.of(1)));
        Probe.check(all.size() == 3 && Bean.created == 3);
        Probe.check(first.equals("ok") && json.equals("{\"name\":\"longer\"}"));
        System.out.println("B1 missing=" + empty.getNumber() + " set=" + set
                + " created before size check=" + Bean.created + " checked=" + first + " written=" + json);
    }
}
