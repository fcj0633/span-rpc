package edu.swu.fcj.spanrpc.experiment.format;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.esotericsoftware.kryo.serializers.BeanSerializer;
import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.dataformat.cbor.CBORFactory;
import org.openjdk.jmh.annotations.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static com.fasterxml.jackson.core.JsonToken.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Fixed, known non-null roots. No general binder, network or production contract. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class FormatBench {
    public static final class User {
        private long id;
        private String name;
        public User() {}
        User(long id, String name) { this.id = id; this.name = name; }
        public long getId() { return id; }
        public void setId(long id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        @Override public int hashCode() { return Objects.hash(id, name); }
        @Override public boolean equals(Object other) {
            return other instanceof User u && id == u.id && Objects.equals(name, u.name);
        }
    }
    enum ModeId { JSON, CBOR, FIELD, BEAN }
    @Param({"JSON","CBOR","FIELD","BEAN"}) public String route;
    @Param({"1","1000"}) public int count;
    Object data;
    byte[] encoded;
    Path path;
    static final int CAP = 1 << 20;
    static class Sink extends OutputStream {
        final byte[] buf;
        int used;
        Sink(int capacity) { buf = new byte[capacity]; }
        public void write(int b) throws IOException {
            require(used < buf.length, "bytes");
            buf[used++] = (byte)b;
        }
        public void write(byte[] bytes, int start, int len) throws IOException {
            require(len <= buf.length - used, "bytes");
            System.arraycopy(bytes, start, buf, used, len);
            used += len;
        }
        byte[] snapshot() { return Arrays.copyOf(buf, used); }
    }
    static void require(boolean yes, String reason) throws IOException {
        if (!yes) throw new IOException(reason);
    }
    static void check(boolean yes, String reason) {
        if (!yes) throw new AssertionError(reason);
    }
    static Kryo instance(boolean bean) {
        Kryo k = new Kryo();
        k.setRegistrationRequired(true);
        k.setReferences(false);
        k.setMaxDepth(32);
        k.register(ArrayList.class, 51);
        k.register(byte[].class, 52);
        if (bean) k.register(User.class, new BeanSerializer<User>(k, User.class), 53);
        else k.register(User.class, 53);
        return k;
    }
    static final class Path {
        final ModeId mode;
        final JsonFactory factory;
        final Kryo k;
        final Sink sink;
        final Output output;
        Path(ModeId mode, int capacity) {
            this.mode = mode;
            boolean binary = mode == ModeId.CBOR;
            boolean stream = binary || mode == ModeId.JSON;
            k = stream ? null : instance(mode == ModeId.BEAN);
            output = stream ? null : new Output(capacity, capacity);
            sink = stream ? new Sink(capacity) : null;
            TSFBuilder<?, ?> b = binary ? CBORFactory.builder() : JsonFactory.builder();
            factory = !stream ? null : b
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                            .maxNameLength(65536).maxStringLength(65536).maxNumberLength(32).build())
                    .streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(32).build())
                    .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
                    .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
                    .disable(StreamWriteFeature.AUTO_CLOSE_CONTENT)
                    .build();
        }
        byte[] encode(Object value) throws IOException {
            if (k != null) {
                output.reset();
                k.writeObject(output, value);
                return output.toBytes();
            }
            sink.used = 0;
            try (var g = factory.createGenerator(sink)) {
                if (value instanceof List<?> users) {
                    require(users.size() <= 4096, "items");
                    g.writeStartArray(users, users.size());
                    for (Object o : users) writeUser(g, (User)o);
                    g.writeEndArray();
                } else writeUser(g, (User)value);
            }
            return sink.snapshot();
        }
        JsonParser parser(byte[] bytes) throws IOException {
            return mode == ModeId.CBOR ? factory.createParser(bytes)
                    : factory.createParser(new InputStreamReader(new ByteArrayInputStream(bytes), UTF_8.newDecoder()));
        }
        Object decode(byte[] bytes, boolean batch, int max) throws IOException {
            require(bytes.length <= CAP, "input");
            if (k != null) {
                var in = new Input(bytes);
                Object result = batch ? k.readObject(in, ArrayList.class) : k.readObject(in, User.class);
                require(in.position() == bytes.length, "trailing");
                if (batch) {
                    var list = (List<?>) result;
                    require(list.size() <= max, "post-items");
                    for (var o : list) require(o instanceof User || o == null, "post-type");
                }
                return result;
            }
            try (var p = parser(bytes)) {
                p.nextToken();
                Object result;
                if (batch) {
                    require(p.currentToken() == START_ARRAY, "array");
                    var list = new ArrayList<User>();
                    while (p.nextToken() != END_ARRAY) {
                        require(list.size() < max, "pre-items");
                        list.add(readUser(p));
                    }
                    result = list;
                } else result = readUser(p);
                require(p.nextToken() == null, "trailing");
                return result;
            }
        }
    }
    static void writeUser(JsonGenerator g, User u) throws IOException {
        if (u == null) { g.writeNull(); return; }
        g.writeStartObject(u, 2);
        g.writeNumberField("id", u.getId());
        g.writeStringField("name", u.getName());
        g.writeEndObject();
    }
    static User readUser(JsonParser p) throws IOException {
        if (p.currentToken() == VALUE_NULL) return null;
        require(p.currentToken() == START_OBJECT, "object");
        int seen = 0;
        long id = 0;
        String name = null;
        while (p.nextToken() != END_OBJECT) {
            require(p.currentToken() == FIELD_NAME, "field");
            String key = p.currentName();
            if ("id".equals(key)) {
                require((seen & 1) == 0 && p.nextToken() == VALUE_NUMBER_INT, "id");
                id = p.getLongValue();
                seen |= 1;
            } else if ("name".equals(key)) {
                require((seen & 2) == 0, "duplicate");
                var t = p.nextToken();
                require(t == VALUE_NULL || t == VALUE_STRING, "text");
                if (t == VALUE_STRING) name = p.getText();
                seen |= 2;
            } else throw new IOException("unknown");
        }
        require(seen == 3, "missing");
        var u = new User();
        u.setId(id);
        u.setName(name);
        return u;
    }
    static Object sample(int count) {
        if (count == 1) return new User(1001L, "Alice");
        var list = new ArrayList<User>();
        for (int i = 0; i < count; i++) list.add(new User(1001L + i, "user-" + i));
        return list;
    }
    @Setup public void prepare() throws IOException {
        data = sample(count);
        var mode = ModeId.valueOf(route);
        path = new Path(mode, CAP);
        encoded = path.encode(data);
        check(data.equals(new Path(mode, CAP).decode(encoded, count > 1, 4096)), route);
    }
    @Benchmark public byte[] encode() throws IOException { return path.encode(data); }
    @Benchmark public Object decode() throws IOException { return path.decode(encoded, count > 1, 4096); }

    public static void main(String[] args) throws IOException {
        for (var mode : ModeId.values()) {
            for (int n : new int[]{1, 1000}) {
                var b = new FormatBench();
                b.route = mode.name();
                b.count = n;
                b.prepare();
                System.out.println(mode + " n=" + n + " bytes=" + b.encoded.length
                        + (n == 1 ? " hex=" + HexFormat.of().formatHex(b.encoded) : ""));
            }
        }
    }
}
