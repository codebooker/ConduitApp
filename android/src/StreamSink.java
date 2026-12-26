package local.relay.voice;

import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/** One Android streaming track, 8 kHz mono. All counts are samples. */
final class StreamSink {
    // Only a timed-out write has unwritten samples that a fresh track
    // can accept. A drain timeout must not replay accepted samples.
    static final class StalledWrite extends IOException {
        StalledWrite(){super("Playback timed out");}
    }
    interface Output {int write(short[] samples,int offset,int count)throws IOException;}
    interface Guard {void check()throws IOException;}
    interface Wait {void sleep(long ms)throws InterruptedException;}
    private final Output output;
    private final Guard guard;
    private final IntSupplier head,capacity;
    private final LongSupplier clock;
    private final Wait wait;
    private int written;
    private long deadline;

    StreamSink(Output output,Guard guard,IntSupplier head,IntSupplier capacity,LongSupplier clock,Wait wait){
        this.output=output;this.guard=guard;this.head=head;this.capacity=capacity;this.clock=clock;this.wait=wait;
    }

    // Device and buffer queries can block after the full audio check.
    // Recheck the session token and call guard without another binder read.
    private BooleanSupplier active=()->true;
    void whileActive(BooleanSupplier active){this.active=active;}
    private BooleanSupplier discard;
    void discardWhen(BooleanSupplier discard){this.discard=discard;}
    private int submit(short[] pcm,int offset,int count)throws IOException{
        if(!active.getAsBoolean())throw new IOException("Stopped");
        return output.write(pcm,offset,count);
    }
    private IntSupplier route;
    private int expected;
    private void check()throws IOException{
        guard.check();
        if(route!=null&&route.getAsInt()!=expected)throw new VoiceHeadset.RouteIssue(routeName+" output changed");
    }

    // The live AudioTrack can route differently from a separate warm-up track.
    // Only write silence until Android identifies this track. Count it toward
    // the hardware head position, never toward the caller's audio or recording.
    private String routeName="Bluetooth";
    void confirmRoute(int id,IntSupplier current)throws IOException,InterruptedException{
        confirmRoute(id,current,"Bluetooth");
    }
    void confirmRoute(int id,IntSupplier current,String name)throws IOException,InterruptedException{
        routeName=name;
        long end=clock.getAsLong()+500;
        short[] silence=null;
        int limit=Math.min(4000,Math.max(0,capacity.getAsInt()));
        while(true){
            guard.check();
            if(clock.getAsLong()>=end)throw new VoiceHeadset.RouteIssue(routeName+" output unavailable");
            int device=current.getAsInt();
            if(clock.getAsLong()>=end)throw new VoiceHeadset.RouteIssue(routeName+" output unavailable");
            if(device==id){route=current;expected=id;return;}
            if(device!=-1)throw new VoiceHeadset.RouteIssue("Wrong "+routeName+" output");
            if(written<limit){
                if(silence==null)silence=new short[160];
                int count=Math.min(limit-written,silence.length);
                int n=submit(silence,0,count);
                if(n<0||n>count)throw new IOException("Incomplete playback");
                written+=n;
            }
            long left=end-clock.getAsLong();
            if(left>0)wait.sleep(Math.min(10,left));
        }
    }

    // Return each accepted prefix immediately so a replacement route resumes
    // at exactly the first unwritten sample. Partial writes share one deadline.
    int write(short[] pcm,int offset)throws IOException,InterruptedException{
        long start=clock.getAsLong();
        if(deadline==0)deadline=start+850;
        int count=pcm.length-offset;
        while(true){
            check();
            if(clock.getAsLong()>=deadline)throw new StalledWrite();
            // Route validation or backpressure can outlast a live frame.
            // Zero means the cursor dropped it. Give fresh speech its own
            // write deadline without resetting the hardware drain count.
            if(discard!=null&&discard.getAsBoolean()){deadline=0;return 0;}
            int n=submit(pcm,offset,count);
            if(n<0||n>count)throw new IOException("Incomplete playback");
            // Even a nonblocking driver can return after a call, Skip or
            // expiry. Do not credit that prefix or drain the stale track.
            // Audio releases it with pause/flush before any single reopen.
            if(!active.getAsBoolean())throw new IOException("Stopped");
            if(n>0){
                if(discard!=null&&discard.getAsBoolean())throw new StalledWrite();
                written+=n;
                if(n==count)deadline=0;
                return n;
            }
            // Keep short waits for normal backpressure. After two voice
            // frames without progress, even a one-sample remainder can wait
            // a full frame. Partial progress resets the wait, not the deadline.
            long now=clock.getAsLong();
            if(now>=deadline)throw new StalledWrite();
            long delay=now-start>=40?20:Math.min(20,Math.max(4,(count+7)/8));
            wait.sleep(Math.min(delay,deadline-now));
        }
    }

    void drain()throws IOException,InterruptedException{
        if(written==0)return;
        long stallLimit=clock.getAsLong()+850;
        int position=head.getAsInt();
        final int initial=position;
        // A short initial call can never fill the track by itself. For a
        // possible mid-call underrun, first give the head time to advance.
        long stalledAt=clock.getAsLong()-(position==0&&written<capacity.getAsInt()?60:0);
        int padded=0;
        short[] silence=null;
        while(position<written){
            check();
            long now=clock.getAsLong();
            // Charge only time beyond the audio already played during drain.
            // At 8 kHz each eight samples buy one millisecond. Unlike a timer
            // reset on every tick, a trickling head cannot wait indefinitely.
            long playedMs=Math.max(0L,(long)position-initial)/8;
            if(now>=stallLimit+playedMs)throw new IOException("Playback timed out");
            // Android can wait for a full buffer at startup or after starvation.
            // Only pad a stopped head. Never count silence as decoded audio.
            if(now-stalledAt>=60){
                int size=capacity.getAsInt();
                int needed=size-(written-position)-padded;
                if(needed>0){
                    if(silence==null)silence=new short[1600];
                    int count=Math.min(needed,silence.length);
                    int n=submit(silence,0,count);
                    if(n<0||n>count)throw new IOException("Incomplete playback");
                    padded+=n;
                }
            }
            wait.sleep(15);
            int next=head.getAsInt();
            if(next!=position)stalledAt=clock.getAsLong();
            position=next;
        }
    }
}
