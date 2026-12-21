package edu.swu.fcj.spanrpc.experiment.representation;

import com.fasterxml.jackson.core.*;
import java.io.*;
import java.nio.CharBuffer;
import java.util.*;
import java.util.concurrent.*;
import static com.fasterxml.jackson.core.JsonToken.*;
import static edu.swu.fcj.spanrpc.experiment.representation.Utf8Paths.*;

/** Fixed byte[] fixture. Equivalent logical depth/item/value limits for all representations. */
public final class ByteArrayPaths {
    enum Route { NUMBERS, B64_TEXT, B64_BUFFER }
    static final Base64Variant VARIANT=Base64Variants.MIME_NO_LINEFEEDS;
    static final int ITEMS=4096, VALUES=16384;
    static final class Sink extends OutputStream {
        final byte[] bytes;
        int used;
        Sink(int cap){bytes=new byte[cap];}
        public void write(int b)throws IOException{need(used<bytes.length,"bytes");bytes[used++]=(byte)b;}
        public void write(byte[] b,int off,int len)throws IOException{
            need(len<=bytes.length-used,"bytes");System.arraycopy(b,off,bytes,used,len);used+=len;
        }
        byte[] copy(){return Arrays.copyOf(bytes,used);}
    }
    record Limits(int depth,int items,int values){}
    static final Limits FULL=new Limits(32,ITEMS,VALUES);
    static final class Budget {
        final Limits limits; int left, targetArrays, decoded;
        Budget(Limits limits){this.limits=limits;left=limits.values;}
        void charge(int amount)throws IOException{need(amount>=0&&amount<=left,"values");left-=amount;}
        int available(int depth)throws IOException{need(depth<=limits.depth,"depth");return Math.min(limits.items,left);}
        void array(int length,int depth)throws IOException{
            need(depth<=limits.depth,"depth");need(length<=limits.items,"items");charge(length);
        }
    }
    static long encodedCap(int allowed){return 4L*((allowed+2L)/3L);}
    static int digit(char c){
        if(c>='A'&&c<='Z')return c-'A';if(c>='a'&&c<='z')return c-'a'+26;
        if(c>='0'&&c<='9')return c-'0'+52;if(c=='+')return 62;if(c=='/')return 63;return -1;
    }
    // Validate decoded JSON text, alphabet, padding, canonical unused bits and exact output length.
    static int length(CharSequence s,int allowed)throws IOException{
        int n=s.length();need(n<=encodedCap(allowed),"encoded-cap");
        need(n%4==0,"padding");
        if(n==0)return 0;
        int pad=s.charAt(n-1)=='='?(s.charAt(n-2)=='='?2:1):0;
        int data=n-pad;
        for(int i=0;i<data;i++)need(digit(s.charAt(i))>=0,"alphabet");
        for(int i=data;i<n;i++)need(s.charAt(i)=='=',"padding");
        int last=digit(s.charAt(data-1));
        if(pad==2)need((last&15)==0,"tail-bits");
        if(pad==1)need((last&3)==0,"tail-bits");
        int size=(n/4)*3-pad;
        need(size<=allowed,"decoded-cap");
        return size;
    }
    static byte[] readValue(Route route,JsonParser p,Budget b,int depth)throws IOException{
        b.charge(1);
        if(p.currentToken()==VALUE_NULL)return null;
        int allowed=b.available(depth);
        if(route==Route.NUMBERS){
            need(p.currentToken()==START_ARRAY,"array");
            var chunks=new ArrayList<byte[]>();int count=0;
            while(p.nextToken()!=END_ARRAY){
                need(count<b.limits.items,"items");b.charge(1);
                need(p.currentToken()==VALUE_NUMBER_INT&&p.getTextLength()<=32,"integer");
                int value=p.getIntValue();need(value>=-128&&value<=127,"range");
                if(count%128==0)chunks.add(new byte[Math.min(128,allowed-count)]);
                chunks.getLast()[count%128]=(byte)value;count++;b.decoded++;
            }
            byte[] result=new byte[count];b.targetArrays++;
            int off=0;for(byte[] chunk:chunks){int n=Math.min(chunk.length,count-off);System.arraycopy(chunk,0,result,off,n);off+=n;}
            return result;
        }
        need(p.currentToken()==VALUE_STRING,"string");
        int chars=p.getTextLength(); // materializes token; global string and body bounds apply
        need(chars<=encodedCap(allowed),"encoded-cap");
        if(route==Route.B64_TEXT){
            String text=p.getText();int n=length(text,allowed);b.array(n,depth);
            byte[] result=Base64.getDecoder().decode(text);b.targetArrays++;b.decoded=n;
            need(result.length==n,"length");return result;
        }
        char[] text=p.getTextCharacters();int start=p.getTextOffset();
        int n=length(CharBuffer.wrap(text,start,chars),allowed);
        b.array(n,depth);
        byte[] ascii=new byte[chars];
        for(int i=0;i<chars;i++)ascii[i]=(byte)text[start+i];
        byte[] result=new byte[n];b.targetArrays++;
        need(Base64.getDecoder().decode(ascii,result)==n,"length");b.decoded=n;
        return result;
    }
    static byte[] decode(Route route,byte[] wire,Budget b,boolean nested)throws IOException {
        return decode(route,wire,b,nested,Utf8Paths.Route.READER);
    }
    static byte[] decode(Route route,byte[] wire,Budget b,boolean nested,Utf8Paths.Route inputRoute)throws IOException {
        try(var p=Utf8Paths.parser(inputRoute,wire)){
            need(p.nextToken()!=null,"missing");
            if(nested){b.charge(1);need(b.available(1)>0&&p.currentToken()==START_ARRAY,"vector");p.nextToken();}
            byte[] result=readValue(route,p,b,nested?2:1);
            if(nested)need(p.nextToken()==END_ARRAY,"arity");
            need(p.nextToken()==null,"trailing");return result;
        }
    }
    static byte[] encode(Route route,byte[] input,Budget b,Sink sink,boolean nested)throws IOException{
        sink.used=0;
        if(nested){b.charge(1);need(b.available(1)>0,"vector");}
        b.charge(1);
        if(input!=null)b.array(input.length,nested?2:1);
        try(var g=PLAIN.createGenerator(sink)){
            if(nested)g.writeStartArray();
            if(input==null)g.writeNull();
            else switch(route){
                case NUMBERS -> {g.writeStartArray();for(byte v:input)g.writeNumber((int)v);g.writeEndArray();}
                case B64_TEXT -> g.writeString(Base64.getEncoder().encodeToString(input));
                case B64_BUFFER -> g.writeBinary(VARIANT,input,0,input.length);
            }
            if(nested)g.writeEndArray();
        }
        return sink.copy();
    }
    static byte[] sample(int n){byte[] v=new byte[n];new Random(21).nextBytes(v);return v;}
    static void rejected(String reason,Action a)throws Exception{
        try{a.run();}catch(IOException ex){check(reason.equals(ex.getMessage()),"expected "+reason+" got "+ex);return;}
        throw new AssertionError("accepted "+reason);
    }
    interface Action{void run()throws Exception;}
    static void tests()throws Exception{
        for(int n:new int[]{0,1,2,3,16,256,4095,4096}){
            byte[] v=sample(n);
            if(n==256)for(int i=0;i<n;i++)v[i]=(byte)i;
            byte[] expected=null;
            for(Route route:Route.values()){
                byte[] wire=encode(route,v,new Budget(FULL),new Sink(CAP),false);
                Budget b=new Budget(FULL);
                check(Arrays.equals(v,decode(route,wire,b,false))&&b.targetArrays==1&&b.left==VALUES-1-n,"roundtrip");
                check(Arrays.equals(v,decode(route,wire,new Budget(FULL),false,smallBodyRoute(wire.length))),"combined input route");
                if(route==Route.B64_TEXT)expected=wire;
                if(route==Route.B64_BUFFER)check(Arrays.equals(expected,wire),"same canonical text");
                check(Arrays.equals(wire,encode(route,v,new Budget(FULL),new Sink(wire.length),false)),"physical exact");
                rejected("bytes",()->encode(route,v,new Budget(FULL),new Sink(wire.length-1),false));
                if(n==16||n==4096)System.out.println("B "+route+" n="+n+" wire="+wire.length);
            }
        }
        for(Route route:Route.values()){
            byte[] zero=encode(route,new byte[0],new Budget(new Limits(1,0,1)),new Sink(16),false);
            check(decode(route,zero,new Budget(new Limits(1,0,1)),false).length==0,"empty");
            check(decode(route,utf("null"),new Budget(new Limits(0,0,1)),false)==null,"null");
            byte[] v=sample(3); byte[] wire=encode(route,v,new Budget(new Limits(2,3,5)),new Sink(64),true);
            check(Arrays.equals(v,decode(route,wire,new Budget(new Limits(2,3,5)),true)),"nested exact");
            Budget shortItems=new Budget(new Limits(2,2,5)),shortValues=new Budget(new Limits(2,3,4));
            String reason=route==Route.NUMBERS?"items":"decoded-cap";
            rejected(reason,()->decode(route,wire,shortItems,true));
            rejected(route==Route.NUMBERS?"values":"decoded-cap",()->decode(route,wire,shortValues,true));
            check(shortItems.targetArrays==0&&shortValues.targetArrays==0,"no target before budget");
            rejected("depth",()->decode(route,wire,new Budget(new Limits(1,3,5)),true));
            rejected("items",()->encode(route,v,new Budget(new Limits(2,2,5)),new Sink(64),true));
            rejected("values",()->encode(route,v,new Budget(new Limits(2,3,4)),new Sink(64),true));
            rejected("trailing",()->decode(route,cat(zero,utf(" []")),new Budget(FULL),false));
        }
        for(Route route:List.of(Route.B64_TEXT,Route.B64_BUFFER)){
            for(String[] bad:new String[][]{{"QQ","padding"},{"QQ=","padding"},{"QR==","tail-bits"},
                    {"QUJ=","tail-bits"},{"Q===","alphabet"},{"====","alphabet"},{"QQ=A","alphabet"},
                    {"-w==","alphabet"},{"Q Q=","alphabet"},{"QQ==AAAA","alphabet"},{"QQ==\\n   ","alphabet"}}){
                Budget b=new Budget(FULL);
                String wire="\""+bad[0]+"\"";
                rejected(bad[1],()->decode(route,utf(wire),b,false));check(b.targetArrays==0,"invalid allocated");
            }
            check(Arrays.equals(decode(route,utf("\"\\u0051Q==\""),new Budget(FULL),false),new byte[]{65}),"JSON escape");
            rejected("string",()->decode(route,utf("[65]"),new Budget(FULL),false));
            byte[] tooLarge=utf("\""+Base64.getEncoder().encodeToString(sample(4097))+"\"");
            Budget b=new Budget(FULL);
            rejected("decoded-cap",()->decode(route,tooLarge,b,false));
            check(b.targetArrays==0,"4097 no allocation");
            Budget longer=new Budget(FULL);
            byte[] capFailure=utf("\""+Base64.getEncoder().encodeToString(sample(4099))+"\"");
            rejected("encoded-cap",()->decode(route,capFailure,longer,false));
            check(longer.targetArrays==0,"encoded length rejected before target");
        }
        Budget numbersOver=new Budget(FULL);
        rejected("items",()->decode(Route.NUMBERS,utf("["+ "0,".repeat(4096)+"0]"),numbersOver,false));
        check(numbersOver.targetArrays==0&&numbersOver.decoded==4096,"numbers cap before target");
        for(Route route:Route.values())
            rejected("items",()->encode(route,sample(4097),new Budget(FULL),new Sink(CAP),false));
        rejected("array",()->decode(Route.NUMBERS,utf("\"QQ==\""),new Budget(FULL),false));
        for(String v:List.of("128","255","-129"))rejected("range",()->decode(Route.NUMBERS,utf("["+v+"]"),new Budget(FULL),false));
        rejected("integer",()->decode(Route.NUMBERS,utf("[1.0]"),new Budget(FULL),false));
        for(String v:List.of("QQ","QR==","QUJ=","QQ==\\n","Q Q=")){
            String jdk;
            try{jdk=HexFormat.of().formatHex(Base64.getDecoder().decode(v));}catch(IllegalArgumentException ex){jdk="reject";}
            String jackson;
            try(var p=Utf8Paths.parser(Utf8Paths.Route.READER,utf("\""+v+"\""))){
                p.nextToken();jackson=HexFormat.of().formatHex(p.getBinaryValue(VARIANT));
            }catch(IOException|IllegalArgumentException ex){jackson="reject";}
            String stream;
            try(var p=Utf8Paths.parser(Utf8Paths.Route.READER,utf("\""+v+"\""))){
                p.nextToken();var sink=new Sink(32);p.readBinaryValue(VARIANT,sink);stream=HexFormat.of().formatHex(sink.copy());
            }catch(IOException|IllegalArgumentException ex){stream="reject";}
            System.out.println("B defaults "+v+" JDK="+jdk+" Jackson="+jackson+" stream="+stream);
        }
        System.out.println("B exact padding/tail, signed values, null/empty, nested D/E/N, physical cap and pre-allocation checks passed");
    }
    static void concurrent()throws Exception{
        try(var pool=Executors.newFixedThreadPool(4)){
            var barrier=new CyclicBarrier(4);var futures=new ArrayList<Future<Void>>();
            for(int i=0;i<4;i++){
                int base=i*100;futures.add(pool.submit(()->{
                    barrier.await(10,TimeUnit.SECONDS);
                    for(int j=0;j<100;j++){
                        Route route=j%2==0?Route.B64_TEXT:Route.B64_BUFFER;
                        rejected("tail-bits",()->decode(route,utf("\"QR==\""),new Budget(FULL),false));
                        byte[] v=sample(base+j);
                        check(Arrays.equals(v,decode(route,encode(route,v,new Budget(FULL),new Sink(4096),false),new Budget(FULL),false)),"parallel");
                        check(!Utf8Paths.observe(Utf8Paths.Route.CHARS,hex("22eda08022")).accepted(),"UTF8 invalid");
                        check(Utf8Paths.observe(Utf8Paths.Route.CHARS,utf("\"😀\"")).accepted(),"UTF8 valid");
                    }
                    return null;
                }));
            }
            for(var f:futures)f.get(30,TimeUnit.SECONDS);
        }
        System.out.println("B/U parallel=4x100 invalid/valid pairs");
    }
    public static void main(String[] args)throws Exception{tests();concurrent();}
}
