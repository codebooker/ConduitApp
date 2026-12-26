package local.relay.voice;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/** No header until a full mic burst is ready and the physical key is still held. */
final class Press implements AutoCloseable {
    final Master link;
    private final Master.RoutePermit route;
    final BooleanSupplier live;
    int count;
    final int limit;
    Press(Master m,BooleanSupplier live){this(m,live,10);}
    static int limit(Master m,int seconds){
        int frames=seconds*1000/m.interval();
        return m.p25==null?frames-1:frames/18*18-Imbe.TAIL;
    }
    Press(Master m,BooleanSupplier live,int seconds){link=m;route=m.pressRoute();this.live=live;limit=limit(m,seconds);}
    interface Check {void verify()throws IOException;}
    boolean put(byte[] data)throws IOException{return put(data,()->{});}
    // Only Android capture opts in. The deadline belongs to this gesture,
    // never a replacement press on the same connected Master.
    private Runnable onStall,onRelease;
    private BooleanSupplier canFinish;
    private boolean pacingP25;
    void monitorRelease(BooleanSupplier allowed,Runnable released){
        canFinish=allowed;onRelease=released;
    }
    // Only after recorder stop and route verification. A P25 ending can
    // take 420 ms, but still obeys cancellation and the driver deadline.
    boolean beginP25Tail(){
        synchronized(link){
            if(closed||link.p25==null||count==0||!awake())return false;
            pacingP25=true;
            return true;
        }
    }
    private long timeout,deadline;
    private Thread timer;
    private boolean closed;
    private volatile boolean expired;
    private static final long SUSPEND_MS=250;
    private long pressSleep;
    private volatile boolean woke;
    // A screen lock alone does not advance the suspend clock. Latch a
    // real suspend for this gesture across both the recorder and timer.
    boolean awake(){
        if(!woke&&onStall!=null&&link.listener.suspendedMs()-pressSleep>=SUSPEND_MS)woke=true;
        return !woke;
    }
    void requireAwake()throws IOException{
        if(!awake())throw new IOException("Device woke • release PTT");
        if(link.parrot&&route!=link.pressRoute())throw new IOException("Network changed • release PTT");
    }
    void monitor(long millis,Runnable stopped){
        monitor(millis,link.listener.suspendedMs(),stopped);
    }
    void monitor(long millis,long suspended,Runnable stopped){
        pressSleep=suspended;
        timeout=millis;
        onStall=stopped;
    }
    boolean expired(){return expired;}
    private long now(){return link.listener.elapsedTimeMs();}
    private void arm(){
        if(onStall==null)return;
        deadline=now()+timeout;
        timer=new Thread(this::watch,"PTT deadline");
        timer.setDaemon(true);
        timer.start();
    }
    private void watch(){
        long releaseBy=0;
        Runnable completed=onStall;
        try{
            for(;;){
                long left;
                synchronized(link){
                    if(closed)return;
                    long at=now();
                    left=deadline-at;
                    if(!awake())left=0;
                    else if(onRelease!=null){
                        // A wedged audio driver cannot observe key-up. Only
                        // poll the captured gesture while this press owns TX.
                        boolean cancelled=!canFinish.getAsBoolean();
                        if(cancelled||!live.getAsBoolean()){
                            if(releaseBy==0)releaseBy=at+75;
                            if(cancelled||count==0||!pacingP25&&at>=releaseBy||left<=0){
                                completed=onRelease;
                                left=0;
                            }
                        }
                        left=Math.min(15,left);
                    }
                    if(left<=0){
                        expired=closed=true;
                        try{link.endCall();}
                        catch(IOException|RuntimeException ignored){/* Still revoke the reservation. */}
                        finally{link.releaseGroup();}
                        break;
                    }
                }
                Thread.sleep(left);
            }
            completed.run();
        }catch(InterruptedException finished){/* Normal end. */}
    }
    public void close()throws IOException{
        synchronized(link){
            if(closed)return;
            closed=true;
            if(timer!=null)timer.interrupt();
            link.endCall();
        }
    }
    private boolean current()throws IOException{
        if(closed)return false;
        requireAwake();
        if(timer!=null&&now()>=deadline)throw new IOException("Microphone timed out");
        return true;
    }
    boolean put(byte[] data,Check audio)throws IOException{return put(data,audio,()->{});}
    boolean put(byte[] data,Check audio,Check fast)throws IOException{
        // Wait for radio access before sampling the route. Never retain the
        // radio monitor across recorder or Bluetooth service calls.
        synchronized(link){
            if(!current()||!live.getAsBoolean()||count>=limit)return false;
            if(data==null||data.length!=link.burst())throw new IOException("Bad voice burst");
        }
        audio.verify();
        synchronized(link){
            if(!current()||!live.getAsBoolean())return false;
            fast.verify();
            // A physical release revokes the press independently of the
            // radio lock. Recheck before opening or extending the call.
            if(!current()||!live.getAsBoolean())return false;
            if(count>0)return send(data);
            arm();
            if(timer!=null){
                if(!current()||!live.getAsBoolean())return false;
                // Starting the watchdog can consume the remaining capture
                // budget. Reject stale input or route loss before the header.
                fast.verify();
                if(!current()||!live.getAsBoolean())return false;
            }
            if(link.parrot)link.beginEcho(route);else link.startGroup();
            if(!current()||!live.getAsBoolean())return false;
        }
        audio.verify();
        synchronized(link){
            if(!current()||!live.getAsBoolean())return false;
            fast.verify();
            return current()&&live.getAsBoolean()&&send(data);
        }
    }
    private boolean send(byte[] data)throws IOException{
        link.writeVoice(data);count++;
        if(timer!=null)deadline=now()+timeout;
        return true;
    }
    boolean tail(byte[] data,Check audio,BooleanSupplier canFinish)throws IOException{
        synchronized(link){
            if(!current()||!canFinish.getAsBoolean())return false;
        }
        audio.verify();
        synchronized(link){
            if(!current()||!canFinish.getAsBoolean())return false;
            link.writeTail(data);
            return true;
        }
    }
}
