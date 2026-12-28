package local.relay.voice;

import java.io.IOException;

/** A single outbound session. The transport filters the remote endpoint.
 * All timestamps are monotonic milliseconds. Only valid SDES renews a session. */
final class EchoPeer implements AutoCloseable {
    enum State {NEW,CALLING,ONLINE,REFUSED,LEFT,UNANSWERED,EXPIRED,LOST,CLOSED}
    interface Transport extends AutoCloseable {
        void send(boolean control,byte[] data)throws IOException;
        default void wake(){}
        default boolean quietForPress()throws IOException{return true;}
        default boolean queuedGoodbye(String station){return false;}
        void close()throws IOException;
    }
    interface Listener extends ReflectorOrder.Playback {
        void online(String station);
        default void mediaEnded(){}
        default void heartbeat(long receivedElapsed){}
        default Object pathBoundary(){return null;}
        default long suspendedMs(){return 0;}
        default void speechStarted(){}
        void audio(short[] samples);
        default void packetAt(short[] samples,int missing,long arrived){packet(samples,missing);}
        // Count the original packet once, even when concealment is emitted.
        default void packet(short[] samples,int missing){
            if(missing>0)audio(new short[640]);
            audio(samples);
        }
        void end();
    }
    private final Transport wire;
    private final Listener listener;
    private final String target;
    private final byte[] hello;
    private byte[] stationInfo;
    private static final long KEEP=10000,EXPIRE=50000,TAIL=320;
    private long expires,keep,tail;
    private long suspended;
    private boolean draining,awaitingConfirmation;
    private volatile Object observedPath;
    boolean pathPending(){return !listenOnly&&observedPath!=listener.pathBoundary();}
    private void observePath(){
        if(listenOnly)return;
        Object current=listener.pathBoundary();
        if(current!=observedPath){
            observedPath=current;
            draining=awaitingConfirmation=true;
        }
    }
    private State state=State.NEW;
    private boolean timeoutPending;
    private GsmVoice decoder;
    private boolean continuing;
    // The proxy TCP stream can relay duplicate UDP from the remote peer.
    // Two packet times after the 320 ms burst timeout. A duplicate must
    // neither reopen the decoder nor shift this window forward.
    private static final long DUPLICATE_WINDOW=160;
    private EchoVoice tailPacket;
    private long playoutTime;
    static final int MAX_AUDIO_AGE_MS=1200;
    static boolean stale(long now,long arrived){
        return arrived!=Long.MIN_VALUE&&(now<arrived||now-arrived>=MAX_AUDIO_AGE_MS);
    }
    private EchoMicrophone microphone;
    private final boolean listenOnly;
    private int sequence;
    private final EchoPlayout queue=new EchoPlayout(new EchoPlayout.Sink(){
        public void voice(EchoVoice frame,int missing){
            tailPacket=frame; // playout order, even after reordering
            // Advance GSM history in order even when a call retired this packet.
            if(stale(playoutTime,frame.arrived)||listener.retiredAudio(frame.playbackGuard))decoder.advanceFrames(frame.payload);
            else listener.packetAt(decoder.decode(frame.payload),missing,frame.arrived);
        }
    });
    EchoPeer(Transport wire,Listener listener,String local,String name,String remote){
        this(wire,listener,local,name,remote,true);
    }
    EchoPeer(Transport wire,Listener listener,String local,String name,String remote,boolean listenOnly){
        this.listenOnly=listenOnly;
        target=EchoControl.station(remote);
        if(target.isEmpty())throw new IllegalArgumentException();
        hello=EchoControl.hello(local,name);
        // SDES uses a separate UDP port. Let the confirmed Direct station
        // return audio through a NAT before the first PTT. EchoLink station
        // info starts with CR after oNDATA and ends in NUL. No chat or GSM.
        if(wire instanceof EchoDirect)
            stationInfo=("oNDATA\r"+EchoControl.station(local)+"\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        this.wire=wire;this.listener=listener;
    }
    synchronized State state(){return state;}
    synchronized boolean running(){return state==State.CALLING||state==State.ONLINE;}
    synchronized void start(long now)throws IOException{start(now,false);}
    synchronized void start(long now,boolean hasFallback)throws IOException{
        if(state!=State.NEW)throw new IllegalStateException();
        suspended=listener.suspendedMs();
        wire.send(true,hello);
        // On a silent initial Direct path with a configured alternative,
        // allow three probes (0, 10 and 20 seconds) before the handoff.
        // Any valid reply restores the full online expiry interval.
        state=State.CALLING;keep=now+KEEP;expires=now+(hasFallback?25000:EXPIRE);
    }
    // A failed probe never established a call. Closing its transport must
    // not send another datagram over the path that just failed.
    synchronized boolean failedProbe(){
        if(state!=State.NEW&&state!=State.CALLING)return false;
        state=state==State.CALLING&&queuedGoodbye()?State.REFUSED:State.UNANSWERED;
        return true;
    }
    private boolean queuedGoodbye(){
        return wire.queuedGoodbye(target);
    }
    // Only the media reader may inspect the socket after the poll loop.
    // A route change can end the loop with a refusal or hangup already
    // queued. Honor it before releasing the registration lock to a redial.
    synchronized State mediaOutcome(){
        // A BYE can arrive while expiry drains the last audio or hands
        // control back to the reader. Inspect ready traffic once before
        // permitting a redial. Failed probes already did their final read.
        if(timeoutPending){
            timeoutPending=false;
            if((state==State.UNANSWERED||state==State.EXPIRED)&&queuedGoodbye())
                state=state==State.UNANSWERED?State.REFUSED:State.LEFT;
        }else if(state==State.LOST&&queuedGoodbye())state=State.LEFT;
        else if(running()&&queuedGoodbye()){
            retire(state==State.CALLING?State.REFUSED:State.LEFT);
            endBurst(false);
        }
        return state;
    }
    // The control path can go silent while the media path still works.
    // Finish only the current burst. Never renew the control lease from audio.
    private long receiveExpiry(){
        return decoder==null?expires:Math.max(expires,tail);
    }
    synchronized boolean expiryDue(long now){return now>=receiveExpiry();}
    synchronized boolean gapDue(long now){return decoder!=null&&now<tail&&queue.gapDue(now);}
    synchronized long deadline(){
        long next=Math.min(receiveExpiry(),keep);
        return decoder==null?next:Math.min(next,Math.min(tail,queue.deadline()));
    }
    private void endBurst(boolean drain){
        if(decoder==null)return;
        try{
            if(drain)queue.end();else queue.reset();
        }finally{
            decoder.close();decoder=null;continuing=false;
            listener.end();
        }
    }
    // End PTT eligibility before any queued audio, BYE write or directory
    // logout can block. Only revoke PTT and timestamp loss here.
    private void retire(State next){
        boolean online=state==State.ONLINE;
        state=next;
        if(online)listener.mediaEnded();
        cancel();
    }
    // Caller holds the peer monitor. A writer can fail while the reader
    // is asleep until the next heartbeat. Revoke PTT before waking it.
    synchronized void mediaFailed(){
        if(state!=State.ONLINE)return;
        retire(State.LOST);
        wire.wake();
        endBurst(false);
    }
    private void send(boolean control,byte[] data)throws IOException{
        try{wire.send(control,data);}
        catch(IOException error){
            mediaFailed();
            throw error;
        }
    }
    synchronized boolean readyForPress()throws IOException{
        return !listenOnly&&!pathPending()&&!awaitingConfirmation&&idleForChange();
    }
    synchronized boolean idleForChange()throws IOException{
        if(state!=State.ONLINE||decoder!=null||microphone!=null)return false;
        return wire.quietForPress();
    }
    synchronized boolean begin(long now)throws IOException{
        tick(now);
        if(!readyForPress())return false;
        microphone=new EchoMicrophone(bytes->send(false,EchoVoice.packet(sequence++ & 65535,bytes)));
        return true;
    }
    synchronized void microphone(short[] pcm,long now)throws IOException{
        tick(now);
        if(microphone==null)throw new IOException("EchoLink microphone inactive");
        try{microphone.append(pcm);}
        catch(IOException|RuntimeException e){cancel();throw e;}
    }
    synchronized void release(long now)throws IOException{
        try{
            tick(now);
            if(microphone!=null)microphone.finish();
        }finally{cancel();}
    }
    synchronized void cancel(){
        if(microphone!=null){microphone.close();microphone=null;}
    }
    synchronized void tick(long now)throws IOException{
        playoutTime=now;
        if(!running())return;
        if(now>=receiveExpiry()){
            // Direct control and audio have separate sockets. A BYE can
            // arrive while consuming audio after the selector's control pass.
            // Check once at expiry before permitting a proxy redial. Proxy
            // frames share an ordered stream with directory transactions.
            if(wire instanceof EchoDirect&&queuedGoodbye())
                retire(state==State.CALLING?State.REFUSED:State.LEFT);
            else{
                timeoutPending=true;
                retire(state==State.CALLING?State.UNANSWERED:State.EXPIRED);
            }
            endBurst(true);return;
        }
        // Tick after processing the control batch, so a queued goodbye
        // wins. No repeats on subsequent keepalives or speech bursts.
        if(state==State.ONLINE&&stationInfo!=null){
            send(false,stationInfo);
            stationInfo=null;
        }
        if(decoder!=null){
            if(now>=tail)endBurst(true);
            else queue.drain(now);
        }
        if(decoder==null&&now>=tail+DUPLICATE_WINDOW)tailPacket=null;
        // Keep processing speech and BYE in order. Only a later SDES
        // after the transport has drained can renew transmit permission.
        observePath();
        if(draining&&wire.quietForPress())draining=false;
        if(now>=keep){send(true,hello);keep=now+KEEP;}
    }
    // Direct UDP can have multiple control datagrams pending at a single
    // selector wake. Apply the decisions in wire order before advancing timers.
    void controlMessage(byte[] data,int length,long now){
        controlMessage(data,length,now,now);
    }
    synchronized void controlMessage(byte[] data,int length,long now,long arrived){
        playoutTime=now;
        if(!running())return;
        EchoControl msg=EchoControl.parse(data,length);
        if(msg!=null&&(msg.call==null||target.equals(msg.call))){
            // A queued BYE is definitive even at the timeout boundary.
            // Never send another probe or retry that refusal via proxy.
            if(msg.bye){
                retire(state==State.CALLING?State.REFUSED:State.LEFT);
                endBurst(true);return;
            }
            // Commit a timely answer before a due keepalive can fail.
            // A lone opener gets time to play, not a new control lease.
            // Only continuing speech can bridge a delayed heartbeat.
            if(now<expires||(continuing&&now<receiveExpiry())){
                if(arrived>now||now-arrived>=EXPIRE)return;
                // Keep queued SDES for liveness, but never as evidence
                // that a new press can reach the station after a gap.
                observePath();
                long sleep=listener.suspendedMs();
                // During setup there is no confirmed path to fall back on.
                // A queued answer may establish reception, but require a
                // fresh report after wake before permitting transmission.
                // Allow for skew between the elapsed and uptime samples.
                long allowedSleep=state==State.CALLING?Master.SETUP_SLEEP_MS:Master.CONFIRMATION_MS;
                if(!listenOnly&&sleep-suspended>allowedSleep)
                    draining=awaitingConfirmation=true;
                suspended=sleep;
                expires=arrived+EXPIRE;
                if(!draining&&now-arrived<=Master.CONFIRMATION_MS){
                    awaitingConfirmation=false;
                    listener.heartbeat(arrived);
                }
                if(state==State.CALLING){state=State.ONLINE;listener.online(target);}
            }
        }
    }
    synchronized void receive(boolean control,byte[] data,int length,long now)throws IOException{
        receive(control,data,length,now,now);
    }
    synchronized void receive(boolean control,byte[] data,int length,long now,long arrived)throws IOException{
        if(!running())return;
        playoutTime=now;
        if(control)controlMessage(data,length,now,arrived);
        else if(stale(now,arrived)){tick(now);return;}
        EchoVoice packet=!control&&state==State.ONLINE&&microphone==null?EchoVoice.parse(data,length):null;
        if(packet!=null){packet.playbackGuard=listener.radioPlaybackGuard();packet.arrived=arrived;}
        // Proxy frames arrive individually. Even if an earlier packet is
        // still absent, retain this one before the timer commits the gap.
        if(packet!=null&&gapDue(now)){
            receiveDue(new EchoVoice[]{packet},now);
            return;
        }
        // Within the current burst, use real audio before tick commits a
        // timed-out hole. The normal timer still owns expiry and keepalives.
        if(decoder!=null&&now<tail&&queue.repairGap(packet,now)){
            continuing=true;
            tail=now+TAIL;
            packet=null;
        }
        tick(now);
        acceptVoice(packet,now);
    }
    synchronized void receiveDue(EchoVoice[] batch,long now)throws IOException{
        if(!running())return;
        playoutTime=now;
        for(int i=0;i<batch.length;i++){
            EchoVoice packet=batch[i];
            if(packet==null)continue;
            if(stale(now,packet.arrived)){batch[i]=null;continue;}
            if(packet.arrived==Long.MIN_VALUE)packet.arrived=now;
            if(packet.playbackGuard==null)packet.playbackGuard=listener.radioPlaybackGuard();
        }
        if(gapDue(now)&&queue.repairDue(batch,now)){
            continuing=true;
            tail=now+TAIL;
        }
        tick(now);
        for(EchoVoice packet:batch){
            acceptVoice(packet,now);
        }
    }
    private void acceptVoice(EchoVoice packet,long now){
        if(packet!=null&&state==State.ONLINE&&microphone==null){
            if(decoder==null){
                if(packet.samePacket(tailPacket))return;
                // Direct may hold this opener for 40 ms to restore packet order.
                // Protect the turn from handoff before any PCM is delivered.
                decoder=new GsmVoice();
                listener.speechStarted();
            }
            if(queue.accept(packet,now,wire instanceof EchoDirect)){
                continuing=now<tail;
                tail=now+TAIL;
            }
        }
    }
    public synchronized void close()throws IOException{
        if(state==State.CLOSED)return;
        boolean goodbye=running();
        retire(State.CLOSED);
        try(Transport owned=wire){
            try{if(goodbye)owned.send(true,EchoControl.goodbye());}
            finally{endBurst(false);}
        }
    }
}
