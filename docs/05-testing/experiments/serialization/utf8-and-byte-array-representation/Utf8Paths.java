package edu.swu.fcj.spanrpc.experiment.representation;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.util.JsonRecyclerPools;
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import static com.fasterxml.jackson.core.JsonToken.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Fixed input-path comparison on admitted, immutable body slices. */
public final class Utf8Paths {
    static final int CAP = 1 << 20;
    enum Route { READER, CHARS, VALIDATED_BYTES, RAW_BYTES, FORCED_BYTES, NONCANON_BYTES, VALIDATED_DATA }
    static JsonFactory factory(boolean canon, boolean detect) {
        var b = JsonFactory.builder().disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
                .recyclerPool(JsonRecyclerPools.nonRecyclingPool())
                .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                        .maxNameLength(65536).maxStringLength(65536).maxNumberLength(32).build())
                .streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(32).build())
                .disable(StreamWriteFeature.AUTO_CLOSE_CONTENT);
        if (!canon) b.disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES);
        if (!detect) b.disable(JsonFactory.Feature.CHARSET_DETECTION);
        return b.build();
    }
    static final JsonFactory PLAIN = factory(false,false);
    static final JsonFactory FORCED = factory(true,false);
    static final JsonFactory AUTO = factory(true,true);
    static void need(boolean ok,String reason)throws IOException { if(!ok)throw new IOException(reason); }
    static void check(boolean ok,String reason){if(!ok)throw new AssertionError(reason);}
    static void slice(byte[] bytes,int off,int len)throws IOException {
        need(off>=0 && len>=0 && off<=bytes.length && len<=bytes.length-off && len<=CAP,"body");
    }
    static void noBom(byte[] bytes,int off,int len)throws IOException {
        need(len<3 || (bytes[off]&255)!=0xef || (bytes[off+1]&255)!=0xbb || (bytes[off+2]&255)!=0xbf,"BOM");
    }
    static CharsetDecoder decoder() {
        return UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
    }
    static void validate(byte[] bytes,int off,int len)throws IOException {
        var dec=decoder(); var in=ByteBuffer.wrap(bytes,off,len); var scratch=CharBuffer.allocate(256);
        for(;;){
            CoderResult result=dec.decode(in,scratch,true);
            if(result.isError())result.throwException();
            if(result.isUnderflow())break;
            scratch.clear();
        }
        scratch.clear();
        CoderResult end=dec.flush(scratch);
        if(end.isError())end.throwException();
        need(end.isUnderflow() && !in.hasRemaining(),"decode");
    }
    static JsonParser chars(byte[] bytes,int off,int len)throws IOException {
        var dec=decoder(); var in=ByteBuffer.wrap(bytes,off,len);
        char[] contents=new char[len]; // valid UTF-8 yields at most len UTF-16 units
        var out=CharBuffer.wrap(contents);
        var r=dec.decode(in,out,true);
        if(r.isError())r.throwException();
        need(r.isUnderflow() && !in.hasRemaining(),"decode");
        r=dec.flush(out);
        if(r.isError())r.throwException();
        need(r.isUnderflow(),"flush");
        return PLAIN.createParser(contents,0,out.position());
    }
    static JsonParser parser(Route route,byte[] bytes,int off,int len,int chunk)throws IOException {
        slice(bytes,off,len);
        if(route==Route.READER||route==Route.CHARS||route==Route.VALIDATED_BYTES||route==Route.VALIDATED_DATA)
            noBom(bytes,off,len);
        return switch(route){
            case READER -> PLAIN.createParser(new InputStreamReader(chunk==Integer.MAX_VALUE
                    ? new ByteArrayInputStream(bytes,off,len) : new ByteArrayInputStream(bytes,off,len){
                @Override public synchronized int read(byte[] b,int start,int n){return super.read(b,start,Math.min(n,chunk));}
            },decoder()));
            case CHARS -> chars(bytes,off,len);
            case VALIDATED_BYTES -> {validate(bytes,off,len);yield FORCED.createParser(bytes,off,len);}
            case RAW_BYTES -> AUTO.createParser(bytes,off,len);
            case FORCED_BYTES -> FORCED.createParser(bytes,off,len);
            case NONCANON_BYTES -> PLAIN.createParser(bytes,off,len);
            case VALIDATED_DATA -> {validate(bytes,off,len);
                yield PLAIN.createParser((DataInput)new DataInputStream(new ByteArrayInputStream(bytes,off,len)));}
        };
    }
    static JsonParser parser(Route route,byte[] bytes)throws IOException{return parser(route,bytes,0,bytes.length,Integer.MAX_VALUE);}
    // Candidate selection for an already admitted, contiguous body; threshold is an experiment value.
    static Route smallBodyRoute(int byteCount){return byteCount<=4096?Route.CHARS:Route.READER;}
    static byte[] utf(String s){return s.getBytes(UTF_8);}
    static byte[] cat(byte[]... parts){
        int len=Arrays.stream(parts).mapToInt(a->a.length).sum();byte[] result=new byte[len];int pos=0;
        for(var p:parts){System.arraycopy(p,0,result,pos,p.length);pos+=p.length;}return result;
    }
    static byte[] hex(String s){return HexFormat.of().parseHex(s);}
    record Observation(boolean accepted,List<String> tokens,String parser,String failure){}
    static void trace(JsonParser p,List<String> out)throws IOException {
        JsonToken t=p.currentToken();need(t!=null,"missing");out.add(t.name());
        if(t==START_OBJECT){
            while(p.nextToken()!=END_OBJECT){
                need(p.currentToken()==FIELD_NAME,"field");out.add(p.currentName());p.nextToken();trace(p,out);
            }
        }else if(t==START_ARRAY){
            while(p.nextToken()!=END_ARRAY)trace(p,out);
        }else{
            need(t.isScalarValue(),"token");
            if(t==VALUE_STRING||t.isNumeric())out.add(p.getText());
        }
    }
    static Observation observe(Route route,byte[] bytes,int off,int len,int chunk){
        String parser="";
        try(var p=parser(route,bytes,off,len,chunk)){
            parser=p.getClass().getSimpleName();
            var tokens=new ArrayList<String>();p.nextToken();trace(p,tokens);
            need(p.nextToken()==null,"trailing");
            return new Observation(true,List.copyOf(tokens),parser,"");
        }catch(IOException ex){return new Observation(false,List.of(),parser,ex.getClass().getSimpleName());}
    }
    static Observation observe(Route r,byte[] b){return observe(r,b,0,b.length,Integer.MAX_VALUE);}
    static boolean equal(Observation a,Observation b){return a.accepted==b.accepted&&a.tokens.equals(b.tokens);}
    static void inputTests()throws Exception {
        var valid=new LinkedHashMap<String,byte[]>();
        valid.put("ascii",utf("{\"id\":1,\"name\":\"Alice\"}"));
        valid.put("mixed",utf("{\"名\":\"中文 é 😀\"}"));
        valid.put("escaped-values",utf("[\"\\uD800\",\"\\uDC00\",\"\\uD83D\\uDE00\",\"\\u0000\"]"));
        valid.put("supplementary-key-raw",utf("{\"𐐀\":1}"));
        valid.put("supplementary-key-escaped",utf("{\"\\uD801\\uDC00\":1}"));
        valid.put("number-root",utf("42")); valid.put("string-root",utf("\"😀\""));
        valid.put("null-root",utf("null")); valid.put("space-root",utf("  [] \r\n"));
        valid.put("unicode-boundaries",utf("\""+new String(new int[]{0x7f,0x80,0x7ff,0x800,0xd7ff,0xe000,0xffff,0x10000,0x10ffff},0,9)+"\""));
        valid.put("scratch-boundary",utf("\""+"x".repeat(254)+"😀é"+"y".repeat(510)+"\""));
        var bad=new LinkedHashMap<String,byte[]>();
        bad.put("isolated-key-escaped",utf("{\"\\uD800\":1}"));
        for(String v:List.of("c0af","e080af","f08080af","eda080","edb080","f4908080","f5808080","80","c241","e228a1","e282")){
            bad.put("raw-"+v,cat(utf("\""),hex(v),utf("\"")));
            bad.put("name-"+v,cat(utf("{\""),hex(v),utf("\":1}")));
        }
        bad.put("overlong-nul",cat(utf("\""),hex("c080"),utf("\"")));
        bad.put("bad-tail",cat(utf("[] "),hex("e282")));
        bad.put("utf8-bom",cat(hex("efbbbf"),utf("[]")));
        for(String charset:List.of("UTF-16LE","UTF-16BE","UTF-32LE","UTF-32BE")){
            byte[] plain="[]".getBytes(Charset.forName(charset));
            bad.put(charset,plain);
            byte[] bom=hex(switch(charset){case "UTF-16LE"->"fffe";case "UTF-16BE"->"feff";case "UTF-32LE"->"fffe0000";default->"0000feff";});
            bad.put(charset+"-bom",cat(bom,plain));
        }
        bad.put("extra-root",utf("[] []"));bad.put("empty",utf(""));bad.put("truncated",utf("{\"x\":"));
        bad.put("raw-control",hex("220022"));bad.put("bad-escape",utf("\"\\x\""));
        int[] different=new int[Route.values().length];
        for(var sample:valid.entrySet()){
            var ref=observe(Route.READER,sample.getValue());check(ref.accepted,"reader valid "+sample.getKey());
            for(int chunk:new int[]{1,2,3,7})
                check(equal(ref,observe(Route.READER,sample.getValue(),0,sample.getValue().length,chunk)),"reader chunk");
            compare(sample.getKey(),sample.getValue(),ref,different);
        }
        for(var sample:bad.entrySet()){
            var ref=observe(Route.READER,sample.getValue());check(!ref.accepted,"reader invalid "+sample.getKey());
            for(int chunk:new int[]{1,2,3,7})
                check(!observe(Route.READER,sample.getValue(),0,sample.getValue().length,chunk).accepted,"bad chunk");
            compare(sample.getKey(),sample.getValue(),ref,different);
        }
        byte[] payload=valid.get("mixed");byte[] padded=cat(hex("ffff"),payload,hex("ff"));
        for(Route route:List.of(Route.READER,Route.CHARS,Route.VALIDATED_BYTES,Route.VALIDATED_DATA))
            check(equal(observe(route,payload),observe(route,padded,2,payload.length,1)),"bounded slice "+route);
        for(Route route:Route.values()){
            var sample=observe(route,valid.get("ascii"));
            System.out.println("U "+route+" parser="+sample.parser+" differences="+different[route.ordinal()]);
        }
        check(different[Route.CHARS.ordinal()]==0,"strict char equivalent on corpus");
        var random=new Random(21);
        int fuzzDifferent=0;
        for(int i=0;i<2000;i++){
            byte[] part=new byte[1+random.nextInt(8)];random.nextBytes(part);
            byte[] data=cat(utf("\""),part,utf("\""));
            var ref=observe(Route.READER,data);
            check(equal(ref,observe(Route.CHARS,data)),"char differential");
            if(!equal(ref,observe(Route.VALIDATED_BYTES,data)))fuzzDifferent++;
        }
        System.out.println("U seed21 random raw strings=2000 chars differences=0 validated-byte differences="+fuzzDifferent);
        for(int n:new int[]{4095,4096,4097}){
            byte[] data=utf("\""+"a".repeat(n-2)+"\"");
            Route route=smallBodyRoute(data.length);
            check(data.length==n&&equal(observe(Route.READER,data),observe(route,data)),"candidate threshold");
            data[n-2]=(byte)0x80;
            check(!observe(route,data).accepted,"invalid threshold");
            System.out.println("U threshold "+n+"="+route+" exact value and malformed reject");
        }
        String unfamiliar="untrusted_"+"x".repeat(180);
        String n1=readName(Route.VALIDATED_BYTES,unfamiliar),n2=readName(Route.VALIDATED_BYTES,unfamiliar);
        String n3=readName(Route.READER,unfamiliar),n4=readName(Route.READER,unfamiliar);
        System.out.println("U name identity across parser close: bytes="+(n1==n2)+" reader="+(n3==n4));
        check(n1==n2 && n3!=n4,"symbol retention observation");
        System.out.println("U corpus valid="+valid.size()+" invalid="+bad.size()+" chunk sizes=1/2/3/7 slice excludes bad prefix/suffix");
    }
    static void compare(String name,byte[] b,Observation ref,int[] different){
        for(Route route:Route.values()){
            Observation got=observe(route,b);
            if(!equal(ref,got)){
                different[route.ordinal()]++;
                System.out.println("U difference "+route+" "+name+" reader="+ref.accepted+" got="+got.accepted
                        +(got.accepted && ref.accepted?" value/name mismatch":""));
            }
        }
    }
    static String readName(Route route,String name)throws IOException {
        try(var p=parser(route,utf("{\""+name+"\":0}"))){p.nextToken();p.nextToken();return p.currentName();}
    }
    record User(long id,String name){}
    static User readUser(JsonParser p)throws IOException {
        need(p.currentToken()==START_OBJECT,"object");
        long id=0;String name=null;int seen=0;
        while(p.nextToken()!=END_OBJECT){
            need(p.currentToken()==FIELD_NAME,"field");
            switch(p.currentName()){
                case "id" -> {need((seen&1)==0&&p.nextToken()==VALUE_NUMBER_INT,"id");
                    need(p.getTextLength()<=32,"number");id=p.getLongValue();seen|=1;}
                case "name" -> {need((seen&2)==0,"duplicate");JsonToken t=p.nextToken();
                    need(t==VALUE_STRING||t==VALUE_NULL,"name");
                    name=t==VALUE_NULL?null:p.getText();need(name==null||name.length()<=65536,"chars");seen|=2;}
                default -> throw new IOException("unknown");
            }
        }
        need(seen==3,"missing");return new User(id,name);
    }
    static Object read(Route route,byte[] body,boolean batch)throws IOException {
        try(var p=parser(route,body)){
            p.nextToken();Object value;
            if(batch){
                need(p.currentToken()==START_ARRAY,"array");var list=new ArrayList<User>();
                while(p.nextToken()!=END_ARRAY){
                    need(list.size()<4096 && 1+3L*(list.size()+1)<=16384,"items/values");list.add(readUser(p));
                }
                value=list;
            }else value=readUser(p);
            need(p.nextToken()==null,"trailing");return value;
        }
    }
    static void schemaTests()throws Exception {
        byte[] valid=utf("{\"name\":\"中文😀\\uD800\",\"\\u0069d\":9007199254740993}");
        User expect=new User(9007199254740993L,"中文😀"+(char)0xd800);
        for(Route route:List.of(Route.READER,Route.CHARS,Route.VALIDATED_BYTES)){
            check(read(route,valid,false).equals(expect),"schema "+route);
            for(String bad:List.of("{\"id\":1}","{\"id\":1,\"name\":null,\"\\u0069d\":2}",
                    "{\"id\":1,\"name\":null,\"@type\":\"x\"}","{\"id\":1.0,\"name\":null}",
                    "{\"id\":1,\"name\":null} []")){
                try{read(route,utf(bad),false);throw new AssertionError("accepted "+bad);}
                catch(IOException expected){}
            }
        }
        System.out.println("U fixed DTO schema and escaped value/duplicate key checks OK");
    }
    public static void main(String[] args)throws Exception {inputTests();schemaTests();}
}
