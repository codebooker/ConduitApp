package local.relay.voice;

import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import javax.sound.sampled.TargetDataLine;

/** One capture clock per hold. Include system sleep even before Swing sees the wake event. */
final class MacMic {
    static final int LIMIT_MS=500;
    // Shared across sessions. Allow one replacement for a stuck input
    // while leaving room for a different microphone. null is system default.
    static final class Workers {
        private final java.util.List<String> busy=new java.util.ArrayList<>();
        synchronized boolean acquire(String mic){
            if(busy.size()>=4||java.util.Collections.frequency(busy,mic)>=2)return false;
            busy.add(mic);
            return true;
        }
        synchronized void release(String mic){busy.remove(mic);}
    }
    private static final int BYTES_PER_MS=32; // Session.IN, 16 kHz mono signed 16-bit
    private final TargetDataLine line;
    private final LongSupplier clock;
    private long last,oldest,sent;
    // available() can expose only the next driver buffer. Preserve the
    // unread FIFO position in byte ticks across reads and packet writes.
    private long nextByte;
    private boolean wrote;

    MacMic(TargetDataLine line){this(line,()->Master.now()+Session.sleepMillis());}
    MacMic(TargetDataLine line,LongSupplier clock){
        this.line=line;
        this.clock=clock;
        last=clock.getAsLong();
        nextByte=last*BYTES_PER_MS;
    }
    private long check(long start)throws IOException{
        if(!line.isOpen())throw new IOException("Microphone disconnected");
        long now=clock.getAsLong();
        if(now-start>=LIMIT_MS)throw new IOException("Microphone timed out · Press again");
        return now;
    }
    boolean read(byte[] buffer,BooleanSupplier held)throws IOException,InterruptedException{
        int offset=0;
        long first=Long.MAX_VALUE;
        while(held.getAsBoolean()){
            long now=check(Math.min(first,last));
            // Bluetooth driver queries may stall across key-up. Never start
            // the next potentially blocking call after the hold has ended.
            if(!held.getAsBoolean())return false;
            int available=line.available();
            if(!held.getAsBoolean())return false;
            int count=Math.min(available,buffer.length-offset)&~1;
            if(count<=0){
                // No readable PCM. Reset the estimate for future samples,
                // keeping the age of any already assembled partial frame.
                if(available==0)nextByte=now*BYTES_PER_MS;
                // Only poll during a press. Don't enter a blocking full-frame
                // read that can outlive a Bluetooth disconnect or release.
                Thread.sleep(Math.clamp((buffer.length-offset)/BYTES_PER_MS,2,10));
                continue;
            }
            nextByte=Math.min(nextByte,now*BYTES_PER_MS-available);
            first=Math.min(first,Math.ceilDiv(nextByte,BYTES_PER_MS));
            check(Math.min(first,last));
            if(!held.getAsBoolean())return false;
            int read=line.read(buffer,offset,count);
            // Release during a driver read retires this buffer, even when
            // the device returned a full frame or stopped partway through.
            if(!held.getAsBoolean())return false;
            if(read!=count)throw new IOException("Microphone interrupted");
            nextByte+=count;
            offset+=count;
            if(offset==buffer.length){
                long done=check(Math.min(first,last));
                if(!held.getAsBoolean())return false;
                oldest=first;
                last=done;
                return true;
            }
        }
        return false;
    }
    // Only check the clock while holding the radio monitor.
    private void verifyAge()throws IOException{
        if(clock.getAsLong()-oldest>=LIMIT_MS)throw new IOException("Microphone timed out · Press again");
    }
    void verify()throws IOException{check(oldest);}
    boolean put(Press gate,byte[] encoded)throws IOException{
        if(!gate.put(encoded,this::verify,this::verifyAge))return false;
        sent=oldest;
        wrote=true;
        return true;
    }
    // A replacement buffer can be captured but never sent. Only the last
    // successful voice write determines whether codec padding may drain.
    boolean freshTail(){return wrote&&clock.getAsLong()-sent<LIMIT_MS;}
    void verifyTail()throws IOException{check(sent);}
    boolean canDrain(){return wrote&&line.isOpen()&&freshTail();}
}
