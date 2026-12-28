package local.relay.voice;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/** No header until a full mic burst is ready and the physical key is still held. */
final class Press implements AutoCloseable {
    final Master link;
    private final Object route;
    final BooleanSupplier live;
    int count;
    final int limit;
    Press(Master m,BooleanSupplier live){this(m,live,10);}
    static int limit(Master m,int seconds){
        int frames=seconds*1000/m.interval();
        return m.p25==null?frames-1:frames/18*18-Imbe.TAIL;
    }
    Press(Master m,BooleanSupplier live,int seconds){link=m;route=m.transmitRoute();this.live=live;limit=limit(m,seconds);}
    interface Check {void verify()throws IOException;}
    boolean put(byte[] data)throws IOException{return put(data,()->{});}
    // Only Android capture opts in. The deadline belongs to this gesture,
    // never a replacement press on the same connected Master.
    private Runnable onStall;
    private long timeout,deadline;
    private Thread timer;
    private boolean closed;
    private volatile boolean expired;
    void monitor(long millis,Runnable stopped){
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
        try{
            for(;;){
                long left;
                synchronized(link){
                    if(closed)return;
                    left=deadline-now();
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
            onStall.run();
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
        if(closed||link.transmitRoute()!=route)return false;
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
            if(count>0)return send(data);
            // A release during the fast check must not key the radio.
            // Recheck the input deadline after any watchdog startup work.
            if(!current()||!live.getAsBoolean())return false;
            arm();
            fast.verify();
            if(!current()||!live.getAsBoolean())return false;
            if(link.parrot)link.beginEcho(route);else link.startGroup();
            if(!current()||!live.getAsBoolean())return false;
        }
        audio.verify();
        synchronized(link){
            if(!current()||!live.getAsBoolean())return false;
            fast.verify();
            return send(data);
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
