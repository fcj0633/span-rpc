package edu.swu.fcj.spanrpc.experiment.representation;

import org.openjdk.jmh.annotations.*;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class ByteArrayBench {
    @Param({"NUMBERS","B64_TEXT","B64_BUFFER"}) public String route;
    @Param({"16","4096"}) public int count;
    ByteArrayPaths.Route mode;
    byte[] value,wire;
    ByteArrayPaths.Sink sink;

    @Setup public void setup() throws IOException {
        mode=ByteArrayPaths.Route.valueOf(route);
        value=ByteArrayPaths.sample(count);
        sink=new ByteArrayPaths.Sink(Utf8Paths.CAP);
        wire=encode();
        Utf8Paths.check(Arrays.equals(value,decode()),"setup correctness");
    }
    @Benchmark public byte[] encode() throws IOException {
        return ByteArrayPaths.encode(mode,value,new ByteArrayPaths.Budget(ByteArrayPaths.FULL),sink,false);
    }
    @Benchmark public byte[] decode() throws IOException {
        return ByteArrayPaths.decode(mode,wire,new ByteArrayPaths.Budget(ByteArrayPaths.FULL),false);
    }
}
