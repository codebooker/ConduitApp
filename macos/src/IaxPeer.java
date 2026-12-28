package local.relay.voice;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Connected UDP only. No registration, discovery service, proxy or fallback. */
final class IaxPeer implements IaxCall.Sink {
    interface Listener extends ReflectorOrder.Playback {
        boolean running();
        default void dialing(){}
        void online(IaxCodec codec);
        void heartbeat();
        void busy(boolean active);
        void audio(short[] data);
        default void conceal(short[] data){audio(data);}
        default void audioAt(short[] pcm,boolean gap,long arrived){
            if(gap)conceal(pcm);else audio(pcm);
        }
        void offline();
    }
    public java.util.function.BooleanSupplier radioPlaybackGuard(){
        return listener.radioPlaybackGuard();
    }
    final Listener listener;
    private final Object guard;
    private final LongSupplier clock;
    private final IaxCall call;
    private ReflectorPeer socket;
    private Thread reader;
    private boolean answered;
    // The PTT writer and reader share guard. Once a send fails, never
    // retransmit queued KEY or voice frames on this session.
    static final class TransportFailure extends IOException {
        TransportFailure(IOException cause){super("IAX connection lost",cause);}
    }
    // Only a failed datagram before a response can justify trying a new
    // route. Closing or interrupting a channel never authorizes a redial.
    static final class SetupFailure extends IOException {
        final boolean inspectQueue,alternate;
        SetupFailure(IOException cause,boolean responded){
            super("IAX setup interrupted",cause);
            inspectQueue=!Thread.currentThread().isInterrupted()&&
                !(cause instanceof java.io.InterruptedIOException)&&
                !(cause instanceof java.nio.channels.ClosedChannelException);
            alternate=!responded&&inspectQueue;
        }
    }
    private TransportFailure lost;
    private boolean remoteKey,playing,checkedCarrier;
    private volatile boolean responded;
    boolean responded(){return responded;}
    private static final int KEYED_IDLE_MS=1500;
    static final int UNKEYED_IDLE_MS=400;
    private long lastAudio;
    // Return a duration so callers never mix absolute clock origins.
    // Only a new KEY or actual voice extends this window.
    private volatile long keyedUntil;
    long keyedRemaining(){
        long until=keyedUntil;
        return until==0?0:Math.max(0L,until-clock.getAsLong());
    }
    IaxPeer(int id,String call,String user,String extension,String context,byte[] secret,boolean locked,Listener listener){
        this(id,call,user,extension,context,secret,locked,listener,()->TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
    }
    IaxPeer(int id,String station,String user,String extension,String context,byte[] secret,boolean locked,Listener listener,LongSupplier clock){
        this(id,station,user,extension,context,secret,locked,listener,clock,listener);
    }
    IaxPeer(int id,String station,String user,String extension,String context,byte[] secret,boolean locked,Listener listener,LongSupplier clock,Object guard){
        this.guard=guard;this.listener=listener;this.clock=clock;
        call=new IaxCall(id,station,user,extension,context,secret,locked,this);
    }
    void inheritEnd(IaxPeer previous){call.inheritEnd(previous.call);}
    String endReason(){return call.endReason();}
    void accessDenied(String reason){call.accessDenied(reason);}
    void registered(String number){call.registered(number);}
    void appAuth(String node,byte[] token)throws IOException{
        try{call.appAuth(node,token);}finally{java.util.Arrays.fill(token,(byte)0);}
    }
    @Override public void send(byte[] packet)throws IOException{
        try{socket.send(packet);}
        catch(IOException failure){
            if(!answered)throw new SetupFailure(failure,responded);
            if(lost==null)lost=new TransportFailure(failure);
            if(Thread.currentThread()!=reader)socket.wake();
            throw lost;
        }
        // Only full frames sent from the PTT thread add retry deadlines.
        if(Thread.currentThread()!=reader&&(packet[0]&128)!=0)socket.wake();
    }
    // AppAuth may briefly answer before rejecting a call. Keep speech
    // private until the acceptance delay completes, including burst ends
    // that fall inside it. Allow one 120 ms packet straddling the
    // 1.6 s deadline and another that can wake the reader before tick().
    private static final int MAX_OPENING_SAMPLES=(1600+2*120)*8;
    private static final short[] END=new short[0];
    private static final class Opening {
        final short[] data;
        final boolean gap;
        final java.util.function.BooleanSupplier playbackGuard;
        final long eligibleAt;
        Opening(short[] data,boolean gap,java.util.function.BooleanSupplier guard,long eligibleAt){
            this.data=data;this.gap=gap;playbackGuard=guard;
            this.eligibleAt=eligibleAt;
        }
    }
    private final java.util.ArrayDeque<Opening> opening=new java.util.ArrayDeque<>();
    private int samples;
    private void publish(short[] pcm,boolean gap,long arrived){
        // A reordered mini can leave the jitter queue after WT admission.
        if(answered){listener.audioAt(pcm,gap,call.openingEligibleAt(arrived));return;}
        short[] block=pcm==null?END:pcm;
        if(block.length>MAX_OPENING_SAMPLES)return;
        while(opening.size()>=160||samples+block.length>MAX_OPENING_SAMPLES)
            samples-=opening.removeFirst().data.length;
        opening.addLast(new Opening(block,gap,radioPlaybackGuard(),call.openingEligibleAt(arrived)));
        samples+=block.length;
    }
    private void clearOpening(){opening.clear();samples=0;}
    @Override public void answered(IaxCodec codec){
        answered=true;
        listener.online(codec);
        if(opening.isEmpty()){if(remoteKey&&listener.running())listener.busy(true);return;}
        boolean speech=false;
        for(Opening entry:opening){
            short[] block=entry.data;
            if(!listener.running())break;
            if(block==END){
                if(speech){listener.audio(null);listener.busy(false);speech=false;}
            }else{
                if(!speech){listener.busy(true);speech=true;}
                // The online, busy and playback callbacks can each stall.
                // Recheck each block, but always deliver burst boundaries.
                if(!retiredAudio(entry.playbackGuard)&&!EchoPeer.stale(clock.getAsLong(),entry.eligibleAt))
                    listener.audioAt(block,entry.gap,entry.eligibleAt);
            }
        }
        clearOpening();
        if(remoteKey&&!speech&&listener.running())listener.busy(true);
    }
    @Override public void carrier(boolean active){
        // A fresh sequence number can carry the same KEY status. It
        // proves signaling is alive, but does not restart the audio timer.
        if(active&&remoteKey)return;
        remoteKey=active;
        if(active){
            checkedCarrier=false;lastAudio=clock.getAsLong();
            keyedUntil=lastAudio+KEYED_IDLE_MS;
            if(answered)listener.busy(true);
        }
        else end();
    }
    private void end(){
        if(playing){playing=false;publish(null,false,lastAudio);}
        keyedUntil=0;
        if(answered)listener.busy(false);
    }
    @Override public void receive(short[] pcm){receiveAt(pcm,false,clock.getAsLong());}
    @Override public void conceal(short[] pcm){receiveAt(pcm,true,clock.getAsLong());}
    @Override public void receiveAt(short[] pcm,boolean gap,long arrived){
        if(!listener.running())return;
        if(!playing){playing=true;if(answered)listener.busy(true);}
        checkedCarrier=false;lastAudio=clock.getAsLong();
        if(remoteKey&&!gap)keyedUntil=lastAudio+KEYED_IDLE_MS;
        publish(pcm,gap,arrived);
    }
    void close(){synchronized(guard){call.close();}}
    long acknowledgedSend(){synchronized(guard){return call.acknowledgedSend();}}
    boolean ready(){synchronized(guard){return socket!=null&&lost==null&&!playing&&listener.running()&&call.canKey(clock.getAsLong());}}
    void write(short[] pcm)throws IOException{
        synchronized(guard){
            if(!ready())throw new IOException("IAX node busy or offline");
            call.transmit(pcm,clock.getAsLong());
        }
    }
    void release()throws IOException{
        synchronized(guard){if(socket!=null)call.release(clock.getAsLong());}
    }
    // An interrupt can arrive after the selector returns, while the reader
    // waits for PTT to release guard. Keep the same failure classification
    // as an interrupted socket read and leave cleanup sends available.
    private boolean readerActive()throws IOException{
        if(!listener.running())return false;
        if(!Thread.currentThread().isInterrupted())return true;
        IOException stopped=new java.io.InterruptedIOException("IAX reader interrupted");
        if(answered)throw new TransportFailure(stopped);
        throw new SetupFailure(stopped,responded);
    }
    // A selector timeout or explicit wake can race packets already in the
    // socket. Process them in order before resending, announcing AppAuth
    // audio or retiring the call. Never wait or starve a due timer.
    private void queuedBeforeTimer(ReflectorPeer peer,byte[] bytes)throws IOException{
        boolean openingBatch=!responded;
        for(int i=0;i<8&&listener.running();i++){
            int length;
            try{length=peer.readNow(bytes);}
            catch(IOException failure){
                if(answered)throw new TransportFailure(failure);
                throw new SetupFailure(failure,responded);
            }
            if(length<0||!readerActive())return;
            IaxFrame frame=IaxFrame.parse(bytes,length);
            if(frame==null)continue;
            if(openingBatch&&frame.destination!=call.local)continue;
            responded=true;
            if(call.acceptQueued(frame,clock.getAsLong()))listener.heartbeat();
            // An addressed ACK can pin the route without advancing NEW.
            // If the timer is still due, check the rest of this bounded
            // batch for a challenge or refusal before resending or expiring.
            if(openingBatch&&clock.getAsLong()<call.nextEvent())return;
        }
    }
    // A failed UDP read or PTT send can race a final datagram that
    // has already arrived. Only an end for this call can supersede the
    // transport error. Never run timers or accept voice on the broken path.
    private void queuedEnd(ReflectorPeer peer,byte[] bytes)throws IOException{
        for(int i=0;i<8&&listener.running();i++){
            int n;
            try{n=peer.readNow(bytes);}
            catch(IOException unavailable){
                if(!answered)throw new SetupFailure(unavailable,responded);
                return;
            }
            if(n<0||!listener.running())return;
            IaxFrame frame=IaxFrame.parse(bytes,n);
            if(frame==null||frame.destination!=call.local)continue;
            // Before the first response there is no remote call number.
            // Pin the route even on a challenge, but never authenticate,
            // resend NEW or open media on a transport that just failed.
            if(!answered)responded=true;
            if(call.confirmsEnd(frame)||!answered&&call.openingRefusal(frame)){
                call.accept(frame,clock.getAsLong());
                return;
            }
        }
    }
    // Use the same deadline to wait and to check the socket. A selector
    // timeout can race the next syllable even when no retry is due.
    private long audioDeadline(){
        if(remoteKey)return playing||!checkedCarrier?lastAudio+KEYED_IDLE_MS:call.carrierDeadline(lastAudio+10000);
        return playing?lastAudio+UNKEYED_IDLE_MS:Long.MAX_VALUE;
    }
    void run(ReflectorPeer peer)throws IOException{run(peer,false);}
    void run(ReflectorPeer peer,boolean alternate)throws IOException{
        // Give a silent route four NEW sends (0, 500, 1500 and 3500 ms).
        // A reply addressed to this call restores the normal protocol timers.
        long silentUntil=Long.MAX_VALUE;
        byte[] bytes=new byte[IaxFrame.MAX+1];
        try{
            synchronized(guard){
                if(!readerActive())return;
                socket=peer;reader=Thread.currentThread();
                listener.dialing();
                long started=clock.getAsLong();
                call.start(started);
                if(alternate)silentUntil=started+5000;
            }
            while(listener.running()){
                long next;
                synchronized(guard){
                    if(!readerActive())break;
                    if(lost!=null)throw lost;
                    // A full retry window can end the call on the PTT thread.
                    // Never wait on a closed call's expired setup timer.
                    if(call.state()==IaxCall.State.CLOSED)throw new IOException("IAX peer not acknowledging frames");
                    long now=clock.getAsLong();
                    if(now>=call.nextEvent()||!responded&&now>=silentUntil||now>=audioDeadline()){
                        queuedBeforeTimer(peer,bytes);
                        if(!readerActive())break;
                        now=clock.getAsLong();
                    }
                    if(!responded&&now>=silentUntil)throw new IOException("IAX node did not answer");
                    call.tick(now);
                    if(playing&&now-lastAudio>=(remoteKey?KEYED_IDLE_MS:UNKEYED_IDLE_MS)){
                        call.finishBurst();
                        if(remoteKey){playing=false;publish(null,false,lastAudio);}else end();
                    }
                    if(remoteKey&&!checkedCarrier&&now-lastAudio>=KEYED_IDLE_MS){
                        checkedCarrier=true;call.checkCarrier(now);
                    }
                    // Sleep can delay the first probe past the usual 10 s.
                    // Keep PTT locked while that specific check is pending.
                    if(remoteKey&&checkedCarrier&&now>=audioDeadline())
                        throw new IOException(call.carrierUnreachable(now)?"IAX connection timed out":"IAX carrier stalled");
                    next=call.nextEvent();
                    if(!responded)next=Math.min(next,silentUntil);
                    next=Math.min(next,audioDeadline());
                }
                long wait=next-clock.getAsLong();
                if(wait<=0)continue;
                int length;
                try{length=peer.readFor(bytes,wait);}
                catch(IOException failure){
                    if(answered)throw new TransportFailure(failure);
                    throw new SetupFailure(failure,responded);
                }
                if(!listener.running())break;
                if(length<=0)continue;
                IaxFrame frame=IaxFrame.parse(bytes,length);
                if(frame==null)continue;
                synchronized(guard){
                    // PTT may have held the guard since readFor returned.
                    // Disconnect or a failed node lease retires this packet
                    // before it can answer a challenge or announce the call.
                    if(!readerActive())break;
                    if(lost!=null&&!call.confirmsEnd(frame))throw lost;
                    if(frame.destination==call.local)responded=true;
                    if(call.acceptQueued(frame,clock.getAsLong()))listener.heartbeat();
                }
            }
        }catch(SetupFailure failure){
            // A token, challenge or ACCEPT pins the route but the node
            // may already have ended setup. Preserve that decision for a
            // waiting handoff without replaying setup or starting audio.
            if(failure.inspectQueue){
                synchronized(guard){
                    if(call.state()!=IaxCall.State.CLOSED)queuedEnd(peer,bytes);
                }
            }
            throw failure;
        }catch(TransportFailure failure){
            synchronized(guard){
                // Revoke PTT before inspecting the socket. A transient read
                // failure may leave an already queued hangup behind it.
                if(lost==null)lost=failure;
                Throwable cause=failure.getCause();
                if(!Thread.currentThread().isInterrupted()&&
                        !(cause instanceof java.nio.channels.ClosedChannelException)&&
                        (!(cause instanceof java.io.InterruptedIOException)||cause instanceof java.net.SocketTimeoutException))
                    queuedEnd(peer,bytes);
            }
            throw failure;
        }finally{
            synchronized(guard){
                try{if(socket!=null)call.disconnect(clock.getAsLong());}
                catch(IOException ignored){}
                finally{call.close();socket=null;reader=null;}
            }
            synchronized(guard){
                if(playing||remoteKey){
                    if(!listener.running())playing=false;
                    end();
                }
                clearOpening();listener.offline();
            }
        }
    }
}
