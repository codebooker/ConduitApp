package local.relay.voice;

import java.io.IOException;
import java.util.function.*;
import javax.sound.sampled.TargetDataLine;

/** One input route and one freshness budget per press. Never reopen during a hold. */
final class MicGuard implements AutoCloseable {
    static final long TIMEOUT_MS=500;
    // A native driver may never return, even after disconnect. Allow one
    // replacement on the same route and reserve capacity for another mic.
    static final class Workers {
        private final java.util.List<String> busy=new java.util.ArrayList<>();
        synchronized boolean acquire(String mic){
            if(busy.size()>=4||java.util.Collections.frequency(busy,mic)>=2)return false;
            busy.add(mic);
            return true;
        }
        synchronized void release(String mic){busy.remove(mic);}
    }
    private static native long begin();
    private static native long route(long handle,boolean useDefault);
    private static native void end(long handle);
    private long handle;
    private final LongSupplier identity,clock;
    private final long initial;
    private long last,oldest,sent;
    private long unread=Long.MAX_VALUE;
    private TargetDataLine input;
    MicGuard(boolean useDefault)throws IOException{
        handle=begin();
        clock=Master::now;
        identity=()->route(handle,useDefault);
        initial=identity.getAsLong();
        if(initial==0){close();throw new IOException("Microphone unavailable");}
        oldest=last=clock.getAsLong();
    }
    public void close(){if(handle!=0){end(handle);handle=0;}}
    MicGuard(LongSupplier identity,LongSupplier clock)throws IOException{
        this.identity=identity;this.clock=clock;
        initial=identity.getAsLong();
        if(initial==0)throw new IOException("Microphone unavailable");
        oldest=last=clock.getAsLong();
    }
    void verify()throws IOException{
        if(initial!=identity.getAsLong())throw new IOException("Microphone changed · Press again");
        fresh();
    }
    boolean canPad(){
        // The recorder and endpoint checks must never hold the radio lock.
        try{
            verify();
            return true;
        }catch(IOException unavailable){return false;}
    }
    void beforeSend()throws IOException{
        if(clock.getAsLong()-last>=10)verify();else fresh();
    }
    boolean current(){return clock.getAsLong()-oldest<TIMEOUT_MS;}
    void checkTime()throws IOException{
        if(!current())throw new IOException("Microphone timed out · Press again");
    }
    void sent(){sent=oldest;}
    void beginTail(){oldest=sent;}
    void fresh()throws IOException{
        if(input!=null&&!input.isOpen())throw new IOException("Microphone disconnected");
        checkTime();
    }
    boolean read(TargetDataLine mic,byte[] bytes,int offset,int count,BooleanSupplier held)throws Exception{
        return read(mic,bytes,offset,count,count,held);
    }
    boolean read(TargetDataLine mic,byte[] bytes,int offset,int count,int block,BooleanSupplier held)throws Exception{
        if(block<=0||count<=0||count%block!=0)throw new IllegalArgumentException("Invalid microphone block size");
        if(input!=null&&mic!=input)throw new IOException("Microphone changed · Press again");
        input=mic;
        // A blocking full-frame read can wait forever after Bluetooth loss.
        long first=Long.MAX_VALUE;
        while(held.getAsBoolean()){
            if(clock.getAsLong()-last>=TIMEOUT_MS)throw new IOException("Microphone timed out · Press again");
            if(!mic.isOpen())throw new IOException("Microphone disconnected");
            if(!held.getAsBoolean())return false;
            int available=mic.available();
            if(!held.getAsBoolean())return false;
            // Session.IN is 16 kHz mono, 16-bit. Include audio already buffered
            // by Windows even when the first poll sees the entire frame.
            // Some drivers expose only a bounded window into a longer FIFO.
            // Reading that window does not prove the microphone drained.
            // Advance by consumed audio until an empty poll or a new press.
            if(available==0)unread=Long.MAX_VALUE;
            else if(available>0){
                unread=Math.min(unread,clock.getAsLong()-available/32);
                first=Math.min(first,unread);
            }
            // A driver may expose just one 20 ms block at a time. Keep the
            // first sample's deadline through the entire EchoLink packet.
            if(available<block){Thread.sleep(4);continue;}
            int take=Math.min(count,available-available%block);
            int received=mic.read(bytes,offset,take);
            // Normal key-up can unblock a driver with a partial or empty read.
            if(!held.getAsBoolean())return false;
            if(received!=take)throw new IOException("Microphone interrupted");
            if(!mic.isOpen())throw new IOException("Microphone disconnected");
            if(!held.getAsBoolean())return false;
            if(initial!=identity.getAsLong())throw new IOException("Microphone changed · Press again");
            long now=clock.getAsLong();
            if(now-last>=TIMEOUT_MS||now-first>=TIMEOUT_MS)throw new IOException("Microphone timed out · Press again");
            // Releasing while waiting must preserve the previous tail's deadline.
            if(!held.getAsBoolean())return false;
            unread+=take/32;
            offset+=take;count-=take;
            if(count>0)continue;
            oldest=first;last=now;
            return true;
        }
        return false;
    }
}
