package edu.swu.fcj.spanrpc.experiment.resources;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.util.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import static edu.swu.fcj.spanrpc.experiment.resources.OwnershipProbe.*;

/** Observes recycler rents/returns, excluding internal untracked text segments and JDK decoder arrays. */
public final class InputWorkspaceProbe {
    static final class ObservedPool implements RecyclerPool<BufferRecycler> {
        int acquired,released,peak,active,returned;
        @Override public BufferRecycler acquirePooled(){acquired++;return new ObservedRecycler(this);}
        @Override public void releasePooled(BufferRecycler value){released++;}
        void rent(int cap){active+=cap;peak=Math.max(peak,active);}
        void giveBack(int original,int actual){active-=original;returned+=actual;}
    }
    static final class ObservedRecycler extends BufferRecycler {
        final ObservedPool pool;
        final int[] bytes=new int[4],chars=new int[4];
        ObservedRecycler(ObservedPool pool){this.pool=pool;}
        @Override public byte[] allocByteBuffer(int ix,int size){
            byte[] b=super.allocByteBuffer(ix,size);bytes[ix]=b.length;pool.rent(b.length);return b;
        }
        @Override public char[] allocCharBuffer(int ix,int size){
            char[] b=super.allocCharBuffer(ix,size);chars[ix]=2*b.length;pool.rent(2*b.length);return b;
        }
        @Override public void releaseByteBuffer(int ix,byte[] b){
            if(b!=null){pool.giveBack(bytes[ix],b.length);bytes[ix]=0;}super.releaseByteBuffer(ix,b);
        }
        @Override public void releaseCharBuffer(int ix,char[] b){
            if(b!=null){pool.giveBack(chars[ix],2*b.length);chars[ix]=0;}super.releaseCharBuffer(ix,b);
        }
    }
    static JsonFactory factory(ObservedPool pool){
        return JsonFactory.builder().disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
                .disable(JsonFactory.Feature.INTERN_FIELD_NAMES).disable(StreamReadFeature.AUTO_CLOSE_SOURCE)
                .disable(StreamWriteFeature.AUTO_CLOSE_TARGET).disable(StreamWriteFeature.AUTO_CLOSE_CONTENT)
                .recyclerPool(pool).streamReadConstraints(StreamReadConstraints.builder().maxStringLength(65536).build()).build();
    }
    static CharsetDecoder decoder(){
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
    }
    static void report(String label,ObservedPool pool){
        check(pool.acquired==pool.released && pool.active==0,"recycler release "+label);
        System.out.printf("workspace %s acquired=%d released=%d rentalPeak=%d returnedCapacity=%d activeRent=%d%n",
                label,pool.acquired,pool.released,pool.peak,pool.returned,pool.active);
    }
    static void read(String label,byte[] body,boolean chars,boolean bad)throws Exception{
        read(label,body,0,body.length,chars,bad);
    }
    static void read(String label,byte[] body,int off,int len,boolean chars,boolean bad)throws Exception{
        var pool=new ObservedPool();var factory=factory(pool);
        boolean failed=false;
        try {
            JsonParser parser;
            if(chars){
                char[] array=new char[len];
                var out=CharBuffer.wrap(array);var dec=decoder();
                var result=dec.decode(ByteBuffer.wrap(body,off,len),out,true);
                if(result.isError())result.throwException();
                check(result.isUnderflow(),"chars fit");
                result=dec.flush(out);if(result.isError())result.throwException();
                parser=factory.createParser(array,0,out.position());
            }else parser=factory.createParser(new InputStreamReader(new ByteArrayInputStream(body,off,len),decoder()));
            try(parser){
                while(parser.nextToken()!=null)if(parser.currentToken()==JsonToken.VALUE_STRING) {
                    need(parser.getTextLength()<=65536,"exact text");
                }
            }
        }catch(IOException expected){failed=true;}
        check(bad==failed,"expected input outcome "+label);
        report(label,pool);
    }
    static void writeFault()throws Exception{
        var pool=new ObservedPool();var factory=factory(pool);
        var ledger=new Ledger(16,1,1);var ticket=running(ledger,16,0);
        try {
            var sink=new Sink(ticket,false);
            try(var g=factory.createGenerator(sink)){g.writeString("x".repeat(40));}
            throw new AssertionError("overflow");
        }catch(IOException expected){check(expected.getMessage().equals("bytes"),"flush failure");}
        finally{ledger.workerDone(ticket);}
        ledger.empty();report("write flush limit",pool);
    }
    static void charAdmission()throws Exception{
        // Model one received physical slice and a distinct char[] capacity reservation.
        byte[] data="[\"中文\"]".getBytes(StandardCharsets.UTF_8);
        int frame=data.length+64,base=32768,extra=2*data.length;
        for(int max:new int[]{frame+base+extra,frame+base+extra-1,frame+base-1}){
            var ledger=new Ledger(max,1,1);Ticket t=null;boolean chars=false;
            try{
                try{t=ledger.admit(frame,base+extra);chars=true;}
                catch(Limit denied){t=ledger.admit(frame,base);}
                check(ledger.claim(t),"claim");
                t.payload=new byte[frame];t.scratch=new byte[base];
                System.arraycopy(data,0,t.payload,32,data.length);
                // Base workspace is synthetic; char[] is allocated exactly once in read().
                read("char choice "+chars,t.payload,32,data.length,chars,false);
                check(ledger.bytes==frame+base+(chars?extra:0),"slice + scratch");
            }catch(Limit denied){check(max==frame+base-1,"both routes rejected");}
            finally{if(t!=null)ledger.workerDone(t);}
            ledger.empty();
        }
        System.out.printf("char route exact extra=%d, one less Reader, base one less rejected%n",extra);
    }
    public static void main(String[] args)throws Exception{
        byte[] small="{\"name\":\"中文😀\"}".getBytes(StandardCharsets.UTF_8);
        read("reader small",small,false,false);read("chars small",small,true,false);
        read("reader malformed",new byte[]{34,(byte)0xc0,(byte)0xaf,34},false,true);
        read("chars malformed",new byte[]{34,(byte)0xc0,(byte)0xaf,34},true,true);
        read("reader long",("\""+"x".repeat(65536)+"\"").getBytes(StandardCharsets.UTF_8),false,false);
        read("reader overlong",("\""+"x".repeat(70000)+"\"").getBytes(StandardCharsets.UTF_8),false,true);
        writeFault();charAdmission();
    }
}
