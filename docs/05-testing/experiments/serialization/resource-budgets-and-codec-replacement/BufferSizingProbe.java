package edu.swu.fcj.spanrpc.experiment.resources;

import java.io.*;
import java.util.*;
import static edu.swu.fcj.spanrpc.experiment.resources.OwnershipProbe.*;

/** Actual allocated array capacities and copy counts; no timing or JVM retained-heap claim. */
public final class BufferSizingProbe {
    static final int BODY=1<<20, FIRST=4096, CHUNK=8192;
    static final class Quota {
        final long max;
        long live,peak,copied,allocated;
        Quota(long max){this.max=max;}
        byte[] allocate(int size)throws Limit {
            need(size<=max-live,"capacity");
            live+=size; peak=Math.max(peak,live);
            try { byte[] result=new byte[size]; allocated+=size; return result; }
            catch(Error failure){live-=size;throw failure;}
        }
        void release(int size){live-=size;check(live>=0,"quota");}
    }
    abstract static class Buffer extends OutputStream {
        final Quota quota;
        int used;
        Buffer(Quota quota){this.quota=quota;}
        @Override public void write(int b)throws IOException{write(new byte[]{(byte)b});}
        @Override public final void write(byte[] input,int off,int len)throws IOException{
            Objects.checkFromIndexSize(off,len,input.length);need(len<=BODY-used,"body");
            append(input,off,len);used+=len;
        }
        abstract void append(byte[] input,int off,int len)throws IOException;
        abstract byte at(int index);
    }
    static final class Contiguous extends Buffer {
        byte[] bytes;
        Contiguous(Quota q,boolean fixed)throws Limit{super(q);bytes=q.allocate(fixed?BODY:FIRST);}
        @Override void append(byte[] input,int off,int len)throws IOException{
            int required=used+len;
            if(required>bytes.length){
                int cap=Math.min(BODY,Math.max(required,bytes.length*2));
                byte[] replacement=quota.allocate(cap); // old capacity is still charged
                System.arraycopy(bytes,0,replacement,0,used);quota.copied+=used;
                int old=bytes.length;bytes=replacement;quota.release(old);
            }
            System.arraycopy(input,off,bytes,used,len);
        }
        @Override byte at(int i){return bytes[i];}
        @Override public void close(){int cap=bytes.length;bytes=null;quota.release(cap);}
    }
    static final class Segments extends Buffer {
        final List<byte[]> parts=new ArrayList<>();
        Segments(Quota q){super(q);}
        @Override void append(byte[] input,int off,int len)throws IOException{
            int end=used+len;
            while(parts.size()*CHUNK<end) parts.add(quota.allocate(CHUNK));
            int pos=used;
            while(len>0){int count=Math.min(len,CHUNK-pos%CHUNK);System.arraycopy(input,off,parts.get(pos/CHUNK),pos%CHUNK,count);
                pos+=count;off+=count;len-=count;}
        }
        @Override byte at(int i){return parts.get(i/CHUNK)[i%CHUNK];}
        void flatten()throws Limit{
            byte[] full=quota.allocate(used);
            for(int pos=0;pos<used;pos+=CHUNK){int n=Math.min(CHUNK,used-pos);
                System.arraycopy(parts.get(pos/CHUNK),0,full,pos,n);quota.copied+=n;}
            for(int i=0;i<used;i++)check(full[i]==at(i),"flatten");
            quota.release(full.length);
        }
        @Override public void close(){int cap=parts.size()*CHUNK;parts.clear();quota.release(cap);}
    }
    static void measure(int size,String mode)throws Exception{
        var data=new byte[size];new Random(21).nextBytes(data);
        var q=new Quota(2L*BODY);
        try(Buffer b=mode.startsWith("seg")?new Segments(q):new Contiguous(q,mode.equals("fixed"))){
            for(int pos=0;pos<size;pos+=1024)b.write(data,pos,Math.min(1024,size-pos));
            for(int i=0;i<size;i++)check(b.at(i)==data[i],"payload");
            long held=q.live;
            if(mode.equals("seg-flat"))((Segments)b).flatten();
            System.out.printf("buffer %s bytes=%d held=%d peak=%d allocated=%d copied=%d%n",
                    mode,size,held,q.peak,q.allocated,q.copied);
        }
        check(q.live==0,"released");
    }
    static void growthFailure()throws Exception{
        var q=new Quota(12287);
        try(var b=new Contiguous(q,false)){
            b.write(new byte[FIRST]);
            try{b.write(1);throw new AssertionError("new array admitted early");}
            catch(Limit expected){check(q.live==FIRST && b.used==FIRST,"failed growth retained prior array");}
        }
        check(q.live==0,"growth cleanup");
        var exact=new Quota(12288);
        try(var b=new Contiguous(exact,false)){b.write(new byte[FIRST]);b.write(1);
            check(exact.peak==12288 && exact.live==8192,"exact overlap");}
        check(exact.live==0,"growth release");
    }
    public static void main(String[] args)throws Exception{
        for(int size:new int[]{75,4096,65536,BODY})for(String mode:List.of("fixed","grow","seg","seg-flat"))measure(size,mode);
        growthFailure();
        System.out.println("growth overlap exact 12288 / one less rejected before allocation");
    }
}
