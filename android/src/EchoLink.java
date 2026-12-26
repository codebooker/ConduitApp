package local.relay.voice;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** One directory login at a time, including a network handoff. Peer callbacks
 * never acquire the Master monitor while holding the media lock. */
final class EchoLink implements EchoSession.Listener {
    private static final ReentrantLock registration=new ReentrantLock(true);
    final Master owner;
    java.util.function.Supplier<?> currentNetwork=()->this;
    public Object network(){
        try{return currentNetwork.get();}
        catch(RuntimeException unavailable){return null;}
    }
    private final byte[] profile;
    private volatile EchoSession session;
    Object loginTransport(){
        EchoSession current=session;
        return current==null?null:current.loginTransport();
    }
    InetAddress localAddress(){
        EchoSession current=session;
        return current==null?null:current.localAddress();
    }
    volatile boolean busy,proxy;
    // A network callback can replace this worker before directory cleanup.
    // Carry only the outcome across automatic retries. The registration lock
    // serializes writes and the next read, including across skipped workers.
    private static final class Recovery {
        String hold;
        String station;
        // A replacement can already exist when the old worker finishes
        // logout. Publish the result to the chain, not a single worker.
        volatile boolean preferProxy,manualProxy;
        EchoSession.ProxyHint proxyHint;
    }
    private Recovery recovery=new Recovery();
    static String loginFailure(Throwable cause){
        if(cause instanceof SocketTimeoutException)return "EchoLink directory reply timed out";
        if(cause instanceof EchoDirectory.IncompleteReply)return "EchoLink directory returned a partial login reply";
        if(cause instanceof EOFException)return "EchoLink directory closed before login reply";
        if(cause instanceof SocketException)return "EchoLink login connection interrupted";
        return "EchoLink login unconfirmed";
    }
    static String proxyLoginFailure(Throwable cause){
        if(cause instanceof EchoDirectory.IncompleteReply)return "EchoLink proxy returned an incomplete login reply";
        if(cause instanceof SocketTimeoutException)return "EchoLink proxy login reply timed out";
        if(cause instanceof EOFException||cause instanceof SocketException)return "EchoLink proxy disconnected during login";
        return "EchoLink proxy login unconfirmed";
    }
    enum Stage {
        WAIT("Preparing EchoLink"), RESOLVE("Finding directory"), DIRECT("Opening directory"),
        PROXY("Opening proxy"), LOGIN("Signing in"), LIST("Finding node"), DIAL("Waiting for node"), ENDING("Signing out of EchoLink");
        final String label;
        Stage(String label){this.label=label;}
    }
    volatile Stage stage=Stage.WAIT;
    // An outgoing worker can still be signing out while its replacement
    // is joining or waiting for the network. That newer status takes priority.
    boolean signingOut(boolean replacing,boolean waiting){
        return stage==Stage.ENDING&&!replacing&&!waiting;
    }
    private void progress(Stage next){
        stage=next;
        if(running())owner.listener.echoProgress();
    }
    // Under the registration lock, keep the first resolved call (including
    // -L/-R) across automatic retries. IP addresses can legitimately change.
    public void selectedStation(String call)throws EchoDirectory.StationChanged{
        if(recovery.station!=null&&!recovery.station.equals(call))throw new EchoDirectory.StationChanged();
        recovery.station=call;
    }
    public void calling(){progress(Stage.DIAL);}
    // This callback runs on the session worker outside the peer monitor.
    // A failed Direct probe can still fall back to proxy before going online.
    public void mediaClosed(){
        if(!remote.isEmpty()&&running())progress(Stage.ENDING);
    }
    public void preparingLogin(){progress(Stage.LOGIN);}
    public void incompleteProxyOpen(){
        // A truncated frame could be a refusal. Retire only this recovery
        // chain, preserving any stronger reason from a previous registration.
        if(recovery.hold==null)recovery.hold="EchoLink proxy failed before station login";
    }
    public void signingIn(){recovery.hold="EchoLink login unconfirmed";}
    public void acknowledged(EchoDirectory.Status status){
        if(status==EchoDirectory.Status.ONLINE){
            recovery.hold="EchoLink logout unconfirmed";
            progress(Stage.LIST);
        }
        if(status==EchoDirectory.Status.OFFLINE)recovery.hold=null;
    }
    // Called before start, only after NetworkWatch or ServiceRoute verifies the
    // saved account. Copy no credentials and never carry an active PTT permit.
    void recoverFrom(Master old){
        boolean same=old!=null&&old.el!=null&&old.tg==owner.tg&&old.call.equals(owner.call)
            &&old.listenOnly==owner.listenOnly;
        if(same)recovery=old.el.recovery;
    }
    EchoRoute.Mode mode(EchoRoute.Mode configured){
        return recovery.preferProxy&&configured==EchoRoute.Mode.AUTO?EchoRoute.Mode.PROXY:configured;
    }
    // Production callers hold the registration lock. Constructing a
    // replacement, or cancelling it before dialing, spends no preference.
    EchoRoute.Mode selectMode(EchoRoute.Mode configured){
        EchoRoute.Mode selected=mode(configured);
        recovery.preferProxy=false;
        recovery.manualProxy=false;
        return selected;
    }
    private static String terminalReason(EchoPeer.State result){
        switch(result){
            case LEFT:return "EchoLink station disconnected";
            case REFUSED:return "EchoLink station declined";
            case UNANSWERED:return "EchoLink station did not answer";
            default:return null;
        }
    }
    void completed(EchoPeer.State result){
        // A network replacement may already be queued behind logout.
        // A final peer response must stop that chain even if this worker
        // has lost its screen listener. Manual connects own a new chain.
        if(recovery.hold==null)recovery.hold=terminalReason(result);
        // EXPIRED and LOST can reach here only after successful logout and transport close.
        // CLOSED preserves the route of a confirmed call interrupted by
        // Android. Unconfirmed attempts already cleared it in selectMode.
        if(result!=EchoPeer.State.CLOSED)
            recovery.preferProxy=!proxy&&(result==EchoPeer.State.EXPIRED||result==EchoPeer.State.LOST);
    }
    volatile long generation;
    volatile String remote="";
    private boolean drain;
    EchoLink(Master owner,byte[] profile){this.owner=owner;this.profile=profile.clone();}
    boolean pendingMedia(){
        EchoSession current=session;
        return current!=null&&current.pendingMedia();
    }
    boolean offersProxy(){
        EchoSession current=session;
        return owner.connected&&!proxy&&current!=null&&current.offersProxy();
    }
    boolean idleForProxy(){
        EchoSession current=session;
        try{
            return current!=null&&offersProxy()&&current.idleForProxy()&&session==current;
        }catch(IOException|RuntimeException unavailable){return false;}
    }
    // Serialize the final decision with speechStarted and end, without
    // holding this monitor during socket checks or listener callbacks.
    synchronized boolean commitProxy(long turn){
        if(!offersProxy()||busy||generation!=turn||elapsedTimeMs()<owner.occupiedUntil)return false;
        // CLOSED retains this hint until the next dial under the registration lock.
        recovery.manualProxy=true;
        recovery.preferProxy=true;
        return true;
    }
    public java.util.function.BooleanSupplier radioPlaybackGuard(){
        return owner.listener.radioPlaybackGuard();
    }
    public boolean running(){return !owner.cancelled;}
    public void route(boolean proxy){
        this.proxy=proxy;
        progress(proxy?Stage.PROXY:Stage.DIRECT);
    }
    public long elapsedTimeMs(){return owner.listener.elapsedTimeMs();}
    public long suspendedMs(){return owner.listener.suspendedMs();}
    private volatile Object pathBoundary;
    public Object pathBoundary(){return pathBoundary;}
    void pathChanged(){
        // Never wait for a peer lock or directory response on the UI thread.
        pathBoundary=new Object();
        EchoSession current=session;
        if(current!=null)current.recheckPath();
    }
    public void heartbeat(long receivedElapsed){owner.acknowledgeVoice(receivedElapsed);}
    public void online(String call){
        if(!running())return;
        recovery.proxyHint=proxy&&session!=null?session.confirmedProxy():null;
        recovery.preferProxy=proxy;remote=call;owner.connected=true;owner.listener.online();
    }
    // Same awake clock as NetworkWatch retry stability. A session owns one peer that
    // reached ONLINE. Directory logout may finish much later.
    volatile long mediaEndedUptime=-1;
    public void mediaEnded(){
        owner.connected=false;
        mediaEndedUptime=owner.listener.buttonUptimeMs();
    }
    public void offline(){owner.connected=false;}
    public void audio(short[] pcm){packet(pcm,0);}
    public void packet(short[] pcm,int missing){
        packetAt(pcm,missing,elapsedTimeMs());
    }
    public void packetAt(short[] pcm,int missing,long arrived){
        // One 80 ms silence pad per gap, independent of loss magnitude.
        if(missing>0)deliver(new short[640],Master.Listener.PCM_GAP,arrived);
        deliver(pcm,missing,arrived);
    }
    public void speechStarted(){
        synchronized(this){
            if(busy||!running())return;
            generation++;busy=true;
        }
        owner.listener.channelChanged();
        owner.listener.station(remote);
    }
    private void deliver(short[] pcm,int missing,long arrived){
        if(!busy)speechStarted();
        if(!running())return;
        for(int pos=0;pos<pcm.length;pos+=160)
            owner.listener.echoAudio(IaxLink.pack(Arrays.copyOfRange(pcm,pos,pos+160)),
                pos==0||missing==Master.Listener.PCM_GAP?missing:Master.Listener.PCM_ONLY,arrived);
    }
    // Hand the callback to the media worker only if this turn is still
    // active. Never invoke a network owner under the media state lock.
    private Runnable afterSpeech;
    synchronized boolean whenQuiet(Runnable next){
        if(!busy||!running())return false;
        afterSpeech=next;
        return true;
    }
    synchronized void forgetQuiet(Runnable next){
        if(afterSpeech==next)afterSpeech=null;
    }
    public void end(){
        owner.occupiedUntil=elapsedTimeMs()+500;
        // Publish the service playback deadline before exposing idle.
        // A handoff during delivery can still subscribe via whenQuiet().
        // Keep listener and network callbacks outside the media lock.
        try{
            if(running())owner.listener.audio(0,null);
        }finally{
            Runnable notify;
            synchronized(this){
                busy=false;
                notify=afterSpeech;
                afterSpeech=null;
            }
            owner.listener.channelChanged();
            if(notify!=null)notify.run();
        }
    }
    static byte[] pack(short[] input){
        if(input.length!=320)throw new IllegalArgumentException();
        byte[] bytes=new byte[640];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(input);
        return bytes;
    }
    boolean readyForPress()throws IOException{
        EchoSession current=session;
        return current!=null&&current.readyForPress();
    }
    void begin()throws IOException{
        drain=false;
        if(session==null||!session.begin())throw new IOException("EchoLink station busy");
    }
    void write(byte[] data,boolean last)throws IOException{
        if(last){drain=true;return;}
        short[] samples=new short[320];
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples);
        session.microphone(samples);
    }
    void release()throws IOException{
        if(drain&&running()&&owner.connected)session.release();
        else session.abortVoice();
        drain=false;
    }
    void clearProfile(){Arrays.fill(profile,(byte)0);}
    void stop(){EchoSession current=session;if(current!=null)current.cancel();}
    interface Provider {EchoSession create(EchoAccount account,EchoLink listener)throws IOException;}
    void run(){
        run((account,listener)->{
            return EchoSession.lookup(owner.call,"Relay",owner.listenOnly,listener,account.trusted,new SessionDns(owner.refreshDns()));
        });
    }
    void run(Provider provider){
        String error="EchoLink network unavailable";
        boolean acquired=false,automaticProxy=false;
        try(EchoAccount account=EchoAccount.decode(profile)){
            clearProfile();
            while(running()&&!(acquired=registration.tryLock(250,TimeUnit.MILLISECONDS))){}
            if(!running())return;
            if(recovery.hold!=null){error=recovery.hold;return;}
            progress(Stage.RESOLVE);
            session=provider.create(account,this);
            if(!running())return;
            // Only the worker that reaches connect under the registration
            // lock consumes this preference. A failed proxy gets no extra try.
            boolean manual=recovery.manualProxy;
            EchoRoute.Mode selected=selectMode(account.mode);
            automaticProxy=!manual&&account.mode==EchoRoute.Mode.AUTO&&
                session.firstRoute(selected)==EchoRoute.Mode.PROXY;
            session.preferProxy(recovery.proxyHint);
            recovery.proxyHint=null;
            EchoPeer.State result=session.connect(selected,owner.target().substring(3),account.password,account.proxy);
            completed(result);
            switch(result){
                case LEFT:case REFUSED:case UNANSWERED:error=terminalReason(result);break;
                case LOST:error="EchoLink connection lost";break;
                case EXPIRED:error="EchoLink connection timed out";break;
                default:break;
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();}
        catch(EchoProxyFrame.Refusal|EchoDirectory.Decision refusal){
            // Registration lock is still held. Stop only this recovery chain.
            error=refusal.getMessage();
            // A complete rejection replaces the pending login warning.
            // Never erase an outstanding logout from an accepted login.
            if(recovery.hold==null||stage==Stage.LOGIN&&refusal instanceof EchoDirectory.Decision)
                recovery.hold=error;
        }
        catch(EchoRoute.UnconfirmedLogout logout){
            error=logout.getMessage();
            // The tunnel carries both voice and sign-out. Preserve its reason
            // for a queued handoff while we still hold the registration lock.
            Throwable cause=logout.getCause();
            if(proxy&&!remote.isEmpty()){
                if(cause instanceof EchoProxyFrame.Refusal)
                    error=cause.getMessage()+", logout unconfirmed";
                else if(cause instanceof EchoProxyFrame.Disconnected||cause instanceof SocketException)
                    error="EchoLink proxy disconnected, logout unconfirmed";
            }
            if(recovery.hold!=null)recovery.hold=error;
        }
        catch(EchoSession.ProxyDisconnected|EchoProxy.EmptyGreeting|EchoProxy.SilentGreeting closed){
            // Only an Automatic proxy-first dial can retry. Fresh DNS may
            // still require the proxy. NetworkWatch owns the retry budget.
            error=automaticProxy&&recovery.hold==null?
                "EchoLink proxy disconnected before login":"EchoLink proxy failed before station login";
        }
        catch(IOException e){
            // A partial challenge or failed challenge response pins this
            // attempt. Do not treat either as a general network outage.
            if(session!=null&&session.greetingFailed()){
                error="EchoLink proxy failed before station login";
                recovery.hold=error;
                return;
            }
            if(stage==Stage.LIST&&(e instanceof SocketTimeoutException||e instanceof EOFException||e instanceof SocketException))
                error="EchoLink station list interrupted";
            String why=e.getMessage();
            if(why!=null)switch(why){
                case "EchoLink login unconfirmed":error=proxy?proxyLoginFailure(e.getCause()):loginFailure(e.getCause());break;
                case "EchoLink directory unreachable":
                case "EchoLink direct UDP ports unavailable":case "EchoLink direct UDP setup failed":
                case "EchoLink proxy failed before station login":
                case "EchoLink station awaiting validation":case "EchoLink station password rejected":
                case "EchoLink logout unconfirmed":case "EchoLink directory rejected login":case "EchoLink proxy password rejected":
                case "EchoLink proxy access denied":case "EchoLink station offline":case "EchoLink station busy":
                case "Invalid EchoLink directory":case "EchoLink proxy directory unavailable":error=why;break;
            }
        }catch(RuntimeException e){error="Check EchoLink settings";}
        finally{
            clearProfile();owner.connected=false;owner.lockGroup();
            if(acquired)registration.unlock();
            if(running())owner.listener.failed(error);
        }
    }
}
