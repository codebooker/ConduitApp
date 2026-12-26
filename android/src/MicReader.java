package local.relay.voice;

import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Assemble complete 16 kHz mono frames without waiting indefinitely on a lost mic. */
final class MicReader {
    interface Source {int read(short[] data,int offset,int count)throws IOException;}
    interface Check {void verify()throws IOException;}
    interface Wait {void pause(long millis)throws InterruptedException;}
    private final Source source;
    private final BooleanSupplier held;
    private final LongSupplier clock;
    private final Wait wait;
    static final long GAP_MS=500;
    private long due=Long.MIN_VALUE;
    // Partial reads belong to one payload. Completing it resets the stall
    // watchdog for the next read, but must not rejuvenate its first samples.
    private long oldestDue=Long.MIN_VALUE;
    // After draining the permit tone, the recorder can keep accumulating
    // speech across several slow sends. Track the oldest unread sample in
    // 16 kHz ticks so split reads never round away part of a millisecond.
    private static final int SAMPLES_PER_MS=16;
    private long nextSample=Long.MIN_VALUE;
    // A complete frame can lose the press before the radio accepts it.
    // Only committed voice can establish a new encoder drain deadline.
    private long sentDue=Long.MIN_VALUE;
    void markSent(){sentDue=oldestDue;}
    boolean tailFresh(){return clock.getAsLong()<sentDue;}

    // A blocked encoder, socket lock or route check consumes the same
    // budget as a blocked read. Never catch up by sending old speech.
    boolean fresh(){return clock.getAsLong()<Math.min(due,oldestDue);}
    void requireFresh()throws IOException{
        if(!fresh())throw new IOException("Microphone timed out");
    }
    Check checkPartial;

    MicReader(Source source,BooleanSupplier held,LongSupplier clock,Wait wait){
        this.source=source;this.held=held;this.clock=clock;this.wait=wait;
    }

    // Route and recording-policy queries can block long enough for a key-up.
    boolean afterCue(short[] scratch,Check readiness)throws IOException{
        if(!discardQueued(scratch))return false;
        readiness.verify();
        if(!held.getAsBoolean())return false;
        requireFresh();
        return true;
    }

    // Drain all currently queued audio after local playback. Android can
    // return less than requested even when more data is waiting. Never
    // count reads as codec frames or wait for new microphone input here.
    boolean discardQueued(short[] scratch)throws IOException{
        long until=clock.getAsLong()+120;
        int left=16000;
        while(held.getAsBoolean()){
            int n=source.read(scratch,0,scratch.length);
            if(!held.getAsBoolean())return false;
            if(n<0||n>scratch.length)throw new IOException("Mic read failed");
            left-=n;
            long now=clock.getAsLong();
            if(left<0||now>=until)throw new IOException("Microphone did not settle");
            // Only a complete drain resets continuity after a long cue.
            if(n==0){
                nextSample=now*SAMPLES_PER_MS;
                oldestDue=due=now+GAP_MS;
                return true;
            }
        }
        return false;
    }

    // A slow first capture gets extra startup time. A trickle of samples
    // cannot renew the deadline or publish a partial frame.
    boolean fill(short[] data,int count)throws IOException,InterruptedException{
        if(count<=0||count>data.length)throw new IllegalArgumentException();
        long start=clock.getAsLong(),end=due==Long.MIN_VALUE?start+1500:due;
        long nextCheck=start+120,first=0;
        int filled=0;
        while(held.getAsBoolean()){
            if(clock.getAsLong()>=end)throw new IOException("Microphone timed out");
            int n=source.read(data,filled,count-filled);
            if(!held.getAsBoolean())return false;
            if(n<0||n>count-filled)throw new IOException("Mic read failed");
            long now=clock.getAsLong(),remaining=end-now;
            if(remaining<=0)throw new IOException("Microphone timed out");
            if(nextSample!=Long.MIN_VALUE){
                // A zero-length nonblocking read catches us up. It cannot
                // change the age of samples already in this payload.
                if(n==0)nextSample=now*SAMPLES_PER_MS;
                else{
                    if(filled==0)first=Math.min(now,nextSample/SAMPLES_PER_MS);
                    nextSample+=n;
                }
            }else if(filled==0&&n>0)first=now;
            filled+=n;
            if(filled==count){
                // An abandoned partial read cannot extend the previous codec tail.
                oldestDue=first+GAP_MS;
                due=now+GAP_MS;
                return true;
            }
            // A stalled recorder can return zero through a phone call or
            // lost SCO route. Keep the existing capture deadline and avoid
            // extra service queries during normal 20–100 ms frame assembly.
            if(checkPartial!=null&&(n>0||now>=nextCheck)){
                checkPartial.verify();
                // A recorder or route query can span key-up or the rest
                // of this frame's deadline. Never sleep on a stale budget.
                if(!held.getAsBoolean())return false;
                now=clock.getAsLong();
                remaining=end-now;
                if(remaining<=0)throw new IOException("Microphone timed out");
                nextCheck=now+120;
            }
            if(n>0){
                // Drain any queued remainder before estimating a wait.
                continue;
            }
            // Sleep for the expected sample time, capped for prompt key-up.
            long delay=Math.min(40,Math.max(4,(count-filled+15)/16));
            wait.pause(Math.min(delay,remaining));
        }
        return false;
    }
}
