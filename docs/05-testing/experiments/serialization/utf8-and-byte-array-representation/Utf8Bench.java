package edu.swu.fcj.spanrpc.experiment.representation;

import org.openjdk.jmh.annotations.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class Utf8Bench {
    @Param({"READER","CHARS","VALIDATED_BYTES","RAW_BYTES"}) public String route;
    @Param({"ONE","ASCII_BATCH","MIXED_BATCH"}) public String data;
    Utf8Paths.Route mode;
    byte[] wire;
    boolean batch;

    @Setup public void setup() throws IOException {
        mode=Utf8Paths.Route.valueOf(route);
        batch=!data.equals("ONE");
        int count=switch(data){
            case "ONE" -> 1;
            case "SMALL_BATCH" -> 32;
            case "MEDIUM_ASCII","MEDIUM_MIXED" -> 128;
            default -> 1000;
        };
        var expected=new ArrayList<Utf8Paths.User>();
        var text=new StringBuilder();
        if(batch)text.append('[');
        for(int i=0;i<count;i++){
            if(i>0)text.append(',');
            String name=data.contains("MIXED")?"用户-é-😀-"+i:batch?"user-"+i:"Alice";
            long id=1001L+i;
            expected.add(new Utf8Paths.User(id,name));
            text.append("{\"id\":").append(id).append(",\"name\":\"").append(name).append("\"}");
        }
        if(batch)text.append(']');
        wire=Utf8Paths.utf(text.toString());
        Utf8Paths.check(read().equals(batch?expected:expected.getFirst()),"setup correctness");
    }
    @Benchmark public Object read() throws IOException {return Utf8Paths.read(mode,wire,batch);}
}
