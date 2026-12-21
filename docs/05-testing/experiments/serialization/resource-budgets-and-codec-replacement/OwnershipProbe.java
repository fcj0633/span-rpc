package edu.swu.fcj.spanrpc.experiment.resources;

import java.io.*;
import java.util.concurrent.*;

/** Local ownership/queue candidate. No Netty or RPC lifecycle implementation. */
final class OwnershipProbe {
    enum State { QUEUED, RUNNING, TRANSFERRED, RELEASED }
    static final class Limit extends IOException {
        Limit(String reason) { super(reason); }
    }
    static void need(boolean ok,String reason) throws Limit { if (!ok) throw new Limit(reason); }
    static void check(boolean ok,String reason) { if (!ok) throw new AssertionError(reason); }
    static final class Ledger {
        final long maxBytes;
        final int maxWork, maxTransport;
        long bytes, peak;
        int work, transport, delivery, released;
        boolean closed;
        Ledger(long bytes,int work,int transport) {
            maxBytes=bytes; maxWork=work; maxTransport=transport;
        }
        synchronized Ticket admit(int payload,int scratch) throws Limit {
            long capacity=(long)payload+scratch;
            need(!closed && payload>=0 && scratch>=0 && work<maxWork && capacity<=maxBytes-bytes,"admission");
            var ticket=new Ticket(this,payload,scratch);
            work++; bytes+=capacity; peak=Math.max(peak,bytes);
            return ticket;
        }
        synchronized boolean claim(Ticket t) {
            if (t.state!=State.QUEUED) return false;
            t.state=State.RUNNING;
            return true;
        }
        synchronized void cancel(Ticket t) {
            t.stopped=true;
            if (t.state==State.QUEUED) release(t,State.QUEUED);
        }
        synchronized boolean handoff(Ticket t) {
            check(t.state==State.RUNNING,"handoff owner");
            if (!t.sealed || t.stopped || closed || transport==maxTransport) return false;
            // Acquire successor slot before relinquishing predecessor. Same payload, no extra charge.
            transport++;
            t.scratch=null;
            bytes-=t.scratchCap;
            work--;
            t.state=State.TRANSFERRED;
            return true;
        }
        synchronized void release(Ticket t,State expected) {
            check(t.state==expected && expected!=State.RELEASED,"wrong owner or duplicate release");
            t.payload=null;
            t.scratch=null;
            bytes-=t.payloadCap;
            if (expected==State.TRANSFERRED) transport--;
            else { bytes-=t.scratchCap; work--; }
            t.state=State.RELEASED;
            released++;
            check(bytes>=0 && work>=0 && transport>=0,"ledger underflow");
        }
        synchronized void workerDone(Ticket t) {
            if (t.state==State.RUNNING) release(t,State.RUNNING);
        }
        synchronized Delivery deliver(Ticket t,Object value) throws Limit {
            check(t.state==State.RUNNING,"decode owner");
            need(!t.stopped && !closed && delivery<maxTransport,"delivery");
            var slot=new Delivery(this,value);
            delivery++;
            release(t,State.RUNNING);
            return slot;
        }
        synchronized void consume(Delivery slot) {
            check(slot.owner==this && !slot.closed,"duplicate delivery");
            slot.value=null;slot.closed=true;delivery--;
        }
        synchronized void closeAdmission() { closed=true; }
        synchronized void empty() { check(bytes==0 && work==0 && transport==0 && delivery==0,"resource leak"); }
    }
    static final class Delivery implements AutoCloseable {
        final Ledger owner;
        Object value;
        boolean closed;
        Delivery(Ledger owner,Object value){this.owner=owner;this.value=value;}
        @Override public void close(){owner.consume(this);}
    }
    static final class Ticket {
        final Ledger ledger;
        final int payloadCap,scratchCap;
        State state=State.QUEUED; // ledger monitor
        volatile boolean stopped;
        byte[] payload,scratch; // worker or transport owner only
        int used;
        boolean sealed;
        Ticket(Ledger owner,int payload,int scratch) {
            ledger=owner; payloadCap=payload; scratchCap=scratch;
        }
        void allocate() {
            check(state==State.RUNNING,"allocation owner");
            payload=new byte[payloadCap];
            scratch=new byte[scratchCap];
        }
        void checkpoint() throws Limit { need(!stopped,"stopped"); }
    }
    static final class Sink extends OutputStream {
        final Ticket ticket;
        final boolean failClose;
        boolean closed;
        Sink(Ticket ticket,boolean failClose) { this.ticket=ticket; this.failClose=failClose; }
        @Override public void write(int value) throws IOException {
            ticket.checkpoint();
            need(!closed && ticket.used<ticket.payloadCap,"bytes");
            ticket.payload[ticket.used++]=(byte)value;
        }
        @Override public void write(byte[] value,int offset,int count) throws IOException {
            java.util.Objects.checkFromIndexSize(offset,count,value.length);
            ticket.checkpoint();
            need(!closed && count<=ticket.payloadCap-ticket.used,"bytes");
            System.arraycopy(value,offset,ticket.payload,ticket.used,count);
            ticket.used+=count;
        }
        @Override public void close() throws IOException {
            closed=true;
            if (failClose) throw new IOException("sink-close");
        }
    }
    static Ticket running(Ledger ledger,int bytes,int scratch) throws IOException {
        return running(ledger,bytes,scratch,false);
    }
    static Ticket running(Ledger ledger,int bytes,int scratch,boolean failAllocation) throws IOException {
        Ticket t=ledger.admit(bytes,scratch);
        check(ledger.claim(t),"claim");
        try {
            if(failAllocation) {
                t.payload=new byte[bytes];
                throw new IllegalStateException("allocation injection");
            }
            t.allocate();
            return t;
        } catch(RuntimeException | Error failure) {
            ledger.workerDone(t);
            throw failure;
        }
    }
    static void tests() throws Exception {
        var ledger=new Ledger(96,2,1);
        try{running(ledger,64,32,true);throw new AssertionError("allocation failure");}
        catch(IllegalStateException expected){check(expected.getMessage().equals("allocation injection"),"allocation injected");}
        ledger.empty();
        Ticket a=running(ledger,64,32);
        var sink=new Sink(a,false);
        sink.write(new byte[17]);
        try { ledger.admit(1,0); throw new AssertionError("admission"); }
        catch (Limit expected) {}
        check(ledger.bytes==96 && a.used==17,"capacity rather than length");
        // A trimmed copy would coexist with the source; fail before allocating it.
        try { ledger.admit(a.used,0); throw new AssertionError("copy"); }
        catch (Limit expected) {}
        sink.close(); a.sealed=true;
        check(ledger.handoff(a) && ledger.bytes==64 && ledger.transport==1 && ledger.work==0,"transfer");
        ledger.cancel(a);
        check(ledger.bytes==64 && a.payload!=null,"late stop retains physical payload");
        Ticket b=running(ledger,16,16);
        b.sealed=true;
        check(!ledger.handoff(b) && ledger.bytes==96,"full successor retains predecessor");
        ledger.workerDone(b);
        ledger.release(a,State.TRANSFERRED); ledger.empty();
        try{ledger.release(a,State.TRANSFERRED);throw new IllegalStateException("duplicate accepted");}
        catch(AssertionError expected){ledger.empty();}
        // Both original and extra copy can be admitted explicitly.
        Ticket source=running(ledger,64,0);
        source.used=17;
        Ticket copy=running(ledger,17,0);
        System.arraycopy(source.payload,0,copy.payload,0,17);
        check(ledger.bytes==81,"simultaneous copy");
        ledger.workerDone(copy); ledger.workerDone(source); ledger.empty();
        // Submission rejection: the queued owner cancels without allocating the array.
        Ticket rejected=ledger.admit(64,32);
        ledger.cancel(rejected);
        check(!ledger.claim(rejected) && rejected.payload==null,"rejected queue");
        ledger.empty();
        Ticket decoded=running(ledger,64,32);
        var result=ledger.deliver(decoded,java.util.List.of(1L));
        check(ledger.bytes==0 && ledger.work==0 && ledger.delivery==1,"decoded ownership");
        Ticket next=running(ledger,64,32);
        try { ledger.deliver(next,java.util.List.of(2L)); throw new AssertionError("full delivery"); }
        catch(Limit expected){check(ledger.bytes==96 && ledger.work==1,"delivery full keeps worker");}
        ledger.workerDone(next);
        result.close();ledger.empty();
        System.out.println("ownership capacity 96, used 17, transferred 64, copy overlap 81, successor full/rejection/allocation failure passed");

        var pool=Executors.newFixedThreadPool(2);
        int claimed=0,cancelled=0,transferred=0,stopped=0;
        try {
            for (int i=0;i<400;i++) {
                Ticket t=ledger.admit(64,32);
                var start=new CountDownLatch(1);
                // Exercise both interleavings; a claimed worker alone is responsible for release.
                var f=pool.submit(() -> { start.await(); return ledger.claim(t); });
                var c=pool.submit(() -> { start.await(); ledger.cancel(t); return null; });
                start.countDown();
                boolean won=f.get(5,TimeUnit.SECONDS); c.get(5,TimeUnit.SECONDS);
                if (won) { claimed++; t.allocate(); check(ledger.bytes==96,"running stop retains"); ledger.workerDone(t); }
                else { cancelled++; check(t.state==State.RELEASED,"cancelled"); }
                ledger.empty();
                Ticket writer=running(ledger,64,32);
                writer.sealed=true;
                var gate=new CountDownLatch(1);
                var h=pool.submit(() -> { gate.await(); return ledger.handoff(writer); });
                var s=pool.submit(() -> { gate.await(); ledger.cancel(writer); return null; });
                gate.countDown(); boolean handed=h.get(5,TimeUnit.SECONDS); s.get(5,TimeUnit.SECONDS);
                if (handed) { transferred++; check(ledger.bytes==64,"transport retained"); ledger.release(writer,State.TRANSFERRED); }
                else { stopped++; check(ledger.bytes==96,"worker retained"); ledger.workerDone(writer); }
                ledger.empty();
            }
            // Actual same-ledger concurrency: two tasks hold their reservation, third cannot enter.
            var shared=new Ledger(192,2,1);
            var ready=new CountDownLatch(2);var finish=new CountDownLatch(1);
            Callable<Void> hold=() -> {
                Ticket t=running(shared,64,32);ready.countDown();
                try{check(finish.await(5,TimeUnit.SECONDS),"release gate");}
                finally{shared.workerDone(t);}
                return null;
            };
            var one=pool.submit(hold);var two=pool.submit(hold);
            check(ready.await(5,TimeUnit.SECONDS),"two active");
            try { shared.admit(1,0);throw new AssertionError("third admitted"); }
            catch(Limit expected){check(shared.bytes==192 && shared.work==2,"shared cap");}
            finally{finish.countDown();}
            one.get(5,TimeUnit.SECONDS);two.get(5,TimeUnit.SECONDS);shared.empty();
            shared.workerDone(running(shared,64,32));shared.empty();
            // Deterministic blocked worker: logical cancellation does not release capacity.
            Ticket blocked=ledger.admit(64,32);
            var entered=new CountDownLatch(1); var resume=new CountDownLatch(1);
            var task=pool.submit(() -> {
                check(ledger.claim(blocked),"blocked claim"); blocked.allocate(); entered.countDown();
                try { resume.await(5,TimeUnit.SECONDS); blocked.checkpoint(); throw new AssertionError("stop"); }
                catch (Limit expected) { return null; }
                finally { ledger.workerDone(blocked); }
            });
            check(entered.await(5,TimeUnit.SECONDS),"entered");
            ledger.cancel(blocked); ledger.closeAdmission();
            check(ledger.bytes==96 && ledger.work==1,"closing blocked");
            try { ledger.admit(1,0); throw new AssertionError("closed admission"); }
            catch (Limit expected) {}
            resume.countDown(); task.get(5,TimeUnit.SECONDS); ledger.empty();
        } finally { pool.shutdownNow(); }
        System.out.printf("400 claim/cancel (%d/%d), 400 handoff/cancel (%d/%d), blocked stop/close/release passed%n",
                claimed,cancelled,transferred,stopped);
    }
    public static void main(String[] args) throws Exception { tests(); }
}
