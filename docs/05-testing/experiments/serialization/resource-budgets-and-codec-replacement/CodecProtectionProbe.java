package edu.swu.fcj.spanrpc.experiment.resources;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.util.JsonRecyclerPools;
import com.fasterxml.jackson.dataformat.cbor.*;
import java.io.*;
import java.nio.charset.*;
import java.util.*;
import java.util.concurrent.*;
import static com.fasterxml.jackson.core.JsonToken.*;
import static edu.swu.fcj.spanrpc.experiment.resources.OwnershipProbe.*;

/** One bounded DTO/list fixture. Tests common semantic limits without full production codecs. */
public final class CodecProtectionProbe {
    record Limits(int depth,int items,int values,int text) {}
    record Row(long id,String name,List<Long> values) {}
    static final List<Row> ROWS=List.of(new Row(1,"甲",List.of(2L,3L)),
            new Row(4,"乙",List.of(5L,6L)));
    static final Limits EXACT=new Limits(3,3,13,4);
    static final int SCRATCH=32768; // synthetic reserved workspace, not a measured Jackson peak
    static final class Operation {
        final Limits limits;
        final Ticket ticket;
        int left, constructed, getters, assigned;
        boolean failGetter, failSetter;
        Operation(Limits limits,Ticket ticket) { this.limits=limits; this.ticket=ticket; left=limits.values(); }
        void value() throws IOException { ticket.checkpoint(); need(left>0,"values"); left--; }
        void container(int depth) throws IOException { need(depth<=limits.depth(),"depth"); }
        void item(int index) throws IOException { need(index<limits.items(),"items"); }
        void text(String s) throws IOException { need(s.length()<=limits.text(),"text"); }
        void access() throws IOException {
            ticket.checkpoint(); getters++; if(failGetter)throw new IOException("getter");
        }
        Row construct(long id,String name,List<Long> vals) throws IOException {
            ticket.checkpoint(); constructed++;
            if(failSetter)throw new IOException("setter");
            assigned+=3; return new Row(id,name,vals);
        }
    }
    interface Codec {
        void write(List<Row> rows,OutputStream sink,Operation op) throws IOException;
        Object read(InputStream source,Operation op) throws IOException;
        default void writeError(long code,OutputStream sink,Operation op) throws IOException {
            throw new IOException("no error writer");
        }
        default long readError(InputStream source,Operation op) throws IOException {
            throw new IOException("no error reader");
        }
    }
    static JsonFactory factory(boolean binary) {
        var read=StreamReadConstraints.builder().maxNestingDepth(32)
                .maxNameLength(65536).maxStringLength(65536).maxNumberLength(32).build();
        var write=StreamWriteConstraints.builder().maxNestingDepth(32).build();
        if(binary)return CBORFactory.builder().disable(StreamReadFeature.AUTO_CLOSE_SOURCE)
                .disable(StreamWriteFeature.AUTO_CLOSE_TARGET).disable(StreamWriteFeature.AUTO_CLOSE_CONTENT)
                .recyclerPool(JsonRecyclerPools.nonRecyclingPool())
                .streamReadConstraints(read).streamWriteConstraints(write).build();
        return JsonFactory.builder().disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
                .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
                .disable(StreamReadFeature.AUTO_CLOSE_SOURCE).disable(StreamWriteFeature.AUTO_CLOSE_TARGET)
                .disable(StreamWriteFeature.AUTO_CLOSE_CONTENT).recyclerPool(JsonRecyclerPools.nonRecyclingPool())
                .streamReadConstraints(read).streamWriteConstraints(write).build();
    }
    static final class Tokens implements Codec {
        final boolean binary;
        final JsonFactory factory;
        Tokens(boolean binary) { this.binary=binary; factory=factory(binary); }
        void root(Operation o) throws IOException { o.value(); o.container(1); }
        @Override public void write(List<Row> rows,OutputStream sink,Operation o) throws IOException {
            try(var g=factory.createGenerator(sink)) {
                root(o); g.writeStartArray();
                int index=0;
                for(Row row:rows) {
                    o.item(index++); o.value(); o.container(2);
                    need(o.limits.items()>=3 && o.left>=3,"bean-slots");
                    g.writeStartObject();
                    o.value(); o.access(); g.writeNumberField("id",row.id());
                    o.value(); o.access(); o.text(row.name()); g.writeStringField("name",row.name());
                    o.value(); o.access(); o.container(3); g.writeArrayFieldStart("values");
                    int n=0;
                    for(Long v:row.values()) { o.item(n++); o.value(); g.writeNumber(v); }
                    g.writeEndArray(); g.writeEndObject();
                }
                g.writeEndArray();
                o.ticket.checkpoint();
            }
        }
        JsonToken next(JsonParser p,Operation o) throws IOException {
            o.ticket.checkpoint(); JsonToken token=p.nextToken();
            if(p instanceof CBORParser c)need(c.getCurrentTag()==-1,"CBOR tag");
            return token;
        }
        long integer(JsonParser p) throws IOException {
            need(p.currentToken()==VALUE_NUMBER_INT,"integer");
            need(p.getTextLength()<=32,"number length"); return p.getLongValue();
        }
        // An illustrative independent error body, not the D1-03 protocol layout.
        @Override public void writeError(long code,OutputStream sink,Operation op)throws IOException{
            try(var g=factory.createGenerator(sink)){op.value();g.writeNumber(code);}
        }
        @Override public long readError(InputStream source,Operation op)throws IOException{
            var decoder=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT);
            try(var p=binary?factory.createParser(source):factory.createParser(new InputStreamReader(source,decoder))){
                need(next(p,op)!=null,"error body");op.value();long code=integer(p);
                need(next(p,op)==null,"trailing");return code;
            }
        }
        @Override public Object read(InputStream source,Operation o) throws IOException {
            var decoder=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            try(var p=binary?factory.createParser(source):factory.createParser(new InputStreamReader(source,decoder))) {
                need(next(p,o)==START_ARRAY,"root"); root(o);
                var rows=new ArrayList<Row>();
                while(next(p,o)!=END_ARRAY) {
                    o.item(rows.size()); o.value(); o.container(2);
                    need(p.currentToken()==START_OBJECT,"row");
                    need(o.limits.items()>=3 && o.left>=3,"bean-slots");
                    long id=0; String name=null; List<Long> values=null;
                    var seen=new HashSet<String>();
                    while(next(p,o)!=END_OBJECT) {
                        need(p.currentToken()==FIELD_NAME,"field");
                        String key=p.currentName();
                        need(Set.of("id","name","values").contains(key) && seen.add(key),"property");
                        need(next(p,o)!=null,"truncated"); o.value();
                        switch(key) {
                            case "id" -> id=integer(p);
                            case "name" -> {
                                need(p.currentToken()==VALUE_STRING,"string");
                                need(p.getTextLength()<=o.limits.text(),"text"); name=p.getText();
                            }
                            case "values" -> {
                                need(p.currentToken()==START_ARRAY,"array"); o.container(3);
                                values=new ArrayList<>();
                                while(next(p,o)!=END_ARRAY) {
                                    o.item(values.size()); o.value(); values.add(integer(p));
                                }
                            }
                        }
                    }
                    need(seen.size()==3,"missing");
                    rows.add(o.construct(id,name,values));
                }
                need(next(p,o)==null,"trailing");
                return rows;
            }
        }
    }
    static final Codec JSON=new Tokens(false), CBOR=new Tokens(true);
    static final class Fault implements Codec {
        final Codec delegate; final String mode;
        Fault(Codec delegate,String mode) { this.delegate=delegate; this.mode=mode; }
        @Override public void write(List<Row> rows,OutputStream sink,Operation op) throws IOException {
            switch(mode) {
                case "throw" -> { sink.write(1); throw new IOException("codec"); }
                case "oversize" -> sink.write(new byte[op.ticket.payloadCap+1]);
                case "empty" -> {}
                default -> delegate.write(rows,sink,op);
            }
        }
        @Override public Object read(InputStream source,Operation op) throws IOException {
            return switch(mode) {
                case "wrong-root" -> { source.readAllBytes(); yield "wrong"; }
                case "unread" -> ROWS;
                // Deliberately violating deep contract: proves an EOF test alone cannot attest semantics.
                case "consume-all" -> { source.readAllBytes(); yield ROWS; }
                case "throw" -> throw new IOException("codec");
                default -> delegate.read(source,op);
            };
        }
    }
    static final class Source extends ByteArrayInputStream {
        final boolean failClose;
        Source(Ticket ticket,int offset,int size,boolean failClose) {
            super(ticket.payload,offset,size); this.failClose=failClose;
        }
        @Override public void close() throws IOException {
            if(failClose)throw new IOException("source-close");
        }
    }
    record WriteResult(byte[] fixture,int getters) {}
    record ReadResult(Object value,int constructed,int assigned) {}
    // Harness simulates the core's role: bound the carrier even for replacement components.
    static WriteResult encode(Codec codec,Limits limits,int cap,Ledger ledger,boolean closeFail,
                              boolean getterFail) throws IOException {
        Ticket ticket=running(ledger,cap,SCRATCH);
        try {
            var op=new Operation(limits,ticket); op.failGetter=getterFail;
            try(var sink=new Sink(ticket,closeFail)) {
                codec.write(ROWS,sink,op);
                need(ticket.used>0,"empty body");
            }
            ticket.checkpoint(); ticket.sealed=true;
            need(ledger.handoff(ticket),"handoff");
            try {
                // External observation copy for assertions. It is not part of the modeled framework quota.
                return new WriteResult(Arrays.copyOf(ticket.payload,ticket.used),op.getters);
            } finally { ledger.release(ticket,State.TRANSFERRED); }
        } finally { ledger.workerDone(ticket); }
    }
    static ReadResult decode(Codec codec,Limits limits,int cap,byte[] body,Ledger ledger,
                             boolean closeFail,boolean setterFail,int[] observed) throws IOException {
        need(body.length<=cap,"body cap");
        // Simulate a slice of a larger already-admitted frame (two guard bytes).
        Ticket ticket=running(ledger,body.length+2,SCRATCH);
        var op=new Operation(limits,ticket); op.failSetter=setterFail;
        try {
            ticket.payload[0]=127; ticket.payload[body.length+1]=127;
            System.arraycopy(body,0,ticket.payload,1,body.length);
            Object value;
            try(var source=new Source(ticket,1,body.length,closeFail)) {
                value=codec.read(source,op);
                need(source.read()==-1,"unread bytes");
                need(value instanceof List<?> list && list.size()<=limits.items()
                        && list.stream().allMatch(Row.class::isInstance),"wrong root");
            }
            ticket.checkpoint();
            // Local delivery-slot model; no real business queue or invocation coordinator.
            try(var delivery=ledger.deliver(ticket,value)){
                return new ReadResult(delivery.value,op.constructed,op.assigned);
            }
        } finally {
            observed[0]=op.constructed; observed[1]=op.assigned;
            ledger.workerDone(ticket);
        }
    }
    interface Action { void run() throws Exception; }
    static void rejected(Action a,String reason) throws Exception {
        try { a.run(); }
        catch(IOException expected) {
            if(reason!=null)check(reason.equals(expected.getMessage()),"expected "+reason+" got "+expected);
            return;
        }
        throw new AssertionError("unexpected success "+reason);
    }
    static byte[] append(byte[] a,byte[] b) {
        byte[] v=Arrays.copyOf(a,a.length+b.length); System.arraycopy(b,0,v,a.length,b.length); return v;
    }
    static void verify(Codec codec,String label) throws Exception {
        var ledger=new Ledger(65536,2,1);
        var wire=encode(codec,EXACT,1024,ledger,false,false);
        byte[] body=wire.fixture(); int len=body.length;
        check(wire.getters()==6,"one getter per property"); ledger.empty();
        check(Arrays.equals(body,encode(codec,EXACT,len,ledger,false,false).fixture()),"byte boundary");
        ledger.empty();
        var observed=new int[2];
        var value=decode(codec,EXACT,len,body,ledger,false,false,observed);
        check(value.value().equals(ROWS) && value.constructed()==2 && value.assigned()==6,"roundtrip"); ledger.empty();
        byte[] malformed=codec==JSON?new byte[]{'[','"',(byte)0xc0,(byte)0xaf,'"',']'}:
                append(new byte[]{(byte)0xd9,(byte)0xd9,(byte)0xf7},body);
        rejected(() -> decode(codec,EXACT,malformed.length,malformed,ledger,false,false,observed),null);ledger.empty();
        for(var limit:List.of(new Limits(2,3,13,4),new Limits(3,2,13,4),new Limits(3,3,12,4),
                new Limits(3,3,13,0))) {
            rejected(() -> encode(codec,limit,len,ledger,false,false),null); ledger.empty();
            rejected(() -> decode(codec,limit,len,body,ledger,false,false,observed),null);
            check(observed[0]<2,"no complete target vector"); ledger.empty();
            System.out.println(label+" limit "+limit+" constructed="+observed[0]+" assigned="+observed[1]);
        }
        rejected(() -> encode(codec,EXACT,len-1,ledger,false,false),"bytes"); ledger.empty();
        observed[0]=0;
        rejected(() -> decode(codec,EXACT,len-1,body,ledger,false,false,observed),"body cap");
        check(observed[0]==0,"body admission"); ledger.empty();
        rejected(() -> encode(codec,EXACT,len,ledger,true,false),"sink-close"); ledger.empty();
        rejected(() -> encode(codec,EXACT,len,ledger,false,true),"getter"); ledger.empty();
        rejected(() -> decode(codec,EXACT,len,body,ledger,true,false,observed),"source-close");
        check(observed[0]==2,"objects before close but not delivered"); ledger.empty();
        rejected(() -> decode(codec,EXACT,len,body,ledger,false,true,observed),"setter");
        check(observed[0]==1 && observed[1]==0,"setter failure"); ledger.empty();
        byte[] tail=append(body,body);
        rejected(() -> decode(codec,EXACT,tail.length,tail,ledger,false,false,observed),"trailing"); ledger.empty();
        byte[] truncated=Arrays.copyOf(body,len-1);
        rejected(() -> decode(codec,EXACT,len,truncated,ledger,false,false,observed),null); ledger.empty();
        for(String mode:List.of("throw","oversize","empty")) {
            rejected(() -> encode(new Fault(codec,mode),EXACT,len,ledger,false,false),null); ledger.empty();
        }
        for(String mode:List.of("throw","wrong-root","unread")) {
            rejected(() -> decode(new Fault(codec,mode),EXACT,len,body,ledger,false,false,observed),null); ledger.empty();
        }
        byte[] nonsense={1,2,3};
        check(decode(new Fault(codec,"consume-all"),EXACT,3,nonsense,ledger,false,false,observed).value().equals(ROWS),
                "untrusted replacement counterexample"); ledger.empty();
        var pool=Executors.newFixedThreadPool(4);
        try {
            var jobs=new ArrayList<Callable<Void>>();
            for(int i=0;i<400;i++)jobs.add(() -> {
                // Private quota per pair here; concurrent shared instance saturation tested in OwnershipProbe.
                var local=new Ledger(65536,2,1); int[] seen=new int[2];
                rejected(() -> decode(codec,EXACT,tail.length,tail,local,false,false,seen),"trailing");
                check(decode(codec,EXACT,len,body,local,false,false,seen).value().equals(ROWS),"recovery");
                local.empty(); return null;
            });
            for(var f:pool.invokeAll(jobs))f.get();
        } finally { pool.shutdownNow(); }
        System.out.printf("%s bytes=%d N=13 D=3 E=3; exact bounds, faults, 400 invalid/valid pairs; peak reserved=%d%n",
                label,len,ledger.peak);
        errorBody(codec,label);
    }
    static void errorBody(Codec codec,String label)throws Exception{
        var ledger=new Ledger(96,1,1);var limits=new Limits(1,1,1,4);
        // Standalone code body. No business-plan argument or recursive error generation.
        Ticket t=running(ledger,64,32);
        try{
            try(var sink=new Sink(t,false)){codec.writeError(12345,sink,new Operation(limits,t));}
            try(var source=new Source(t,0,t.used,false)){
                check(codec.readError(source,new Operation(limits,t))==12345 && source.read()==-1,"error body");
            }
        }finally{ledger.workerDone(t);}
        ledger.empty();
        Ticket tight=running(ledger,1,32);
        try{
            rejected(() -> {try(var sink=new Sink(tight,false)){codec.writeError(12345,sink,new Operation(limits,tight));}},"bytes");
        }finally{ledger.workerDone(tight);}
        Ticket full=running(ledger,64,32);
        try{rejected(() -> ledger.admit(1,0),"admission");}finally{ledger.workerDone(full);}
        ledger.empty();
        System.out.println(label+" standalone error body, overflow and saturated admission passed");
    }
    public static void main(String[] args) throws Exception {
        verify(JSON,"JSON"); verify(CBOR,"CBOR");
        System.out.println("replacement counterexample: consume-all wrong semantics passes outer root/EOF check");
    }
}
