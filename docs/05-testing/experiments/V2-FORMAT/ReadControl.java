package edu.swu.fcj.spanrpc.experiment.format;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.dataformat.cbor.CBORFactory;
import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

import static edu.swu.fcj.spanrpc.experiment.format.FormatBench.*;
import static com.fasterxml.jackson.core.JsonToken.*;

/** Decode controls only. Databind and byte auto-detection are diagnostic, not contract equivalents. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class ReadControl {
    @Param({"STRICT_JSON","BYTES_JSON","BYTES_CBOR","BIND_JSON","BIND_CBOR"}) public String route;
    @Param({"1","1000"}) public int count;
    Path path;
    byte[] wire;
    ObjectReader reader;
    boolean strict;

    @Setup public void setup() throws IOException {
        boolean cbor = route.endsWith("CBOR");
        path = new Path(cbor ? ModeId.CBOR : ModeId.JSON, CAP);
        strict = route.equals("STRICT_JSON");
        wire = path.encode(sample(count));
        if (route.startsWith("BIND")) {
            var m = new ObjectMapper(cbor ? new CBORFactory() : new JsonFactory());
            reader = (count == 1 ? m.readerFor(User.class) : m.readerForListOf(User.class))
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        }
        check(sample(count).equals(read()), route);
    }
    @Benchmark public Object read() throws IOException {
        if (reader != null) return reader.readValue(wire);
        try (JsonParser p = strict ? path.parser(wire) : path.factory.createParser(wire)) {
            p.nextToken();
            Object result;
            if (count == 1) result = readUser(p);
            else {
                require(p.currentToken() == START_ARRAY, "root");
                var list = new ArrayList<User>();
                while (p.nextToken() != END_ARRAY) {
                    require(list.size() < 4096, "items");
                    list.add(readUser(p));
                }
                result = list;
            }
            require(p.nextToken() == null, "trailing");
            return result;
        }
    }
}
