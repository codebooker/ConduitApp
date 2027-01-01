package local.relay.voice;

import java.io.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sound.sampled.*;
import javax.swing.SwingUtilities;

final class Session implements Master.Listener {
    static final AudioFormat OUT=new AudioFormat(8000,16,1,true,false),IN=new AudioFormat(16000,16,1,true,false);
    final Conduit ui;
    final boolean listen;
    final SessionDns dns=new SessionDns();
    // The protocol queues keep only this small marker, never the session or UI.
    static final class PlaybackEpoch implements java.util.function.BooleanSupplier {
        final java.util.function.LongSupplier clock;
        final long sleep;
        PlaybackEpoch(java.util.function.LongSupplier clock,long sleep){this.clock=clock;this.sleep=sleep;}
        volatile boolean valid=true;
        public boolean getAsBoolean(){
            // A reorder timer can release a packet before the next packet,
            // route poll or playback callback observes the resume.
            if(valid&&LiveWindow.woke(sleep,clock.getAsLong()))valid=false;
            return valid;
        }
    }
    private volatile PlaybackEpoch playbackEpoch;
    private final Object epochLock=new Object();
    private PlaybackEpoch epoch(long sleep){
        var current=playbackEpoch;
        if(current!=null&&current.valid&&!LiveWindow.woke(current.sleep,sleep))return current;
        synchronized(epochLock){
            current=playbackEpoch;
            if(current==null||!current.valid||LiveWindow.woke(current.sleep,sleep)){
                if(current!=null)current.valid=false;
                playbackEpoch=new PlaybackEpoch(suspendClock,sleep);
            }
            return playbackEpoch;
        }
    }
    @Override public java.util.function.BooleanSupplier radioPlaybackGuard(){return epoch(suspendedMs());}
    // Preserve monotonic queue time through deferred decoding and repair.
    // Use the original receipt when the receiver buffers or reorders voice.
    record Arrival(long millis,long suspended,PlaybackEpoch epoch,long queuedAt){
        Arrival(long millis,long suspended,PlaybackEpoch epoch){
            this(millis,suspended,epoch,System.nanoTime());
        }
    }
    record Block(long id,short[] samples,long queuedAt,int targetMs,Arrival arrival){}
    // Playback-thread state. Age live PCM across device stalls, even if
    // the call ended with too few packets to fill the bounded queue.
    static final class LiveWindow {
        private long suspended;
        private boolean catchingUp;
        LiveWindow(long initial){suspended=initial;}
        static boolean woke(long before,long after){
            // Windows' two native clocks can differ by one scheduler tick.
            return after-before>=250;
        }
        boolean resume(long now){
            if(!woke(suspended,now))return false;
            suspended=now;
            catchingUp=true;
            return true;
        }
        boolean current(Block block,long now,long sleep){
            if(woke(block.arrival.suspended,sleep)||EchoPeer.stale(now,block.arrival.millis)){
                catchingUp=true;
                return false;
            }
            return true;
        }
        boolean take(Block block,long now,long sleep){
            if(!current(block,now,sleep))return false;
            // Once stale, catch up to the current startup cushion instead
            // of remaining a full live-audio window behind the speaker. Do
            // this before the intentional startup wait, not after it.
            if(catchingUp&&now-TimeUnit.NANOSECONDS.toMillis(block.queuedAt)>block.targetMs)return false;
            catchingUp=false;
            return true;
        }
    }
    private Arrival arrival(){
        long sleep=suspendedMs();
        return new Arrival(elapsedTimeMs(),sleep,epoch(sleep));
    }
    private Arrival wireArrival(long millis){
        if(millis==Long.MIN_VALUE)millis=elapsedTimeMs();
        long sleep=suspendedMs();
        return new Arrival(millis,sleep,epoch(sleep),TimeUnit.MILLISECONDS.toNanos(millis));
    }
    volatile int startupMs;
    long firstQueued;
    int lateMs;
    int baseMs(){return link.star!=null||link.iax!=null?60:link.ysf!=null?120:100;}
    // Mirror Android Incoming.Call. Count decoded samples, including gap repairs,
    // so the timing also works for partial PCM blocks and burst delivery.
    static int nextTarget(int base,int current,int late,boolean starved){
        int arrival=late>base?((Math.min(240,late)+19)/20)*20+80:base;
        return Math.min(240,Math.max(arrival,current+(starved?40:-20)));
    }
    private record Startup(long stream,int targetMs,int waitMs){}
    private volatile Startup lastStartup;
    String startupReport(){
        var last=lastStartup;
        if(last==null)return "Startup buffer target    "+(startupMs==0?baseMs():startupMs)+" ms";
        return "Startup buffer target    "+last.targetMs+" ms    ·    Initial wait    "+last.waitMs+" ms";
    }
    long initialWaitNanos(Block block,long now){
        long wait=waitNanos(block,now);
        // Report the requested padding once per turn. A device retry or a
        // later unmute must not replace it with another block's shorter wait.
        if(lastStartup==null||lastStartup.stream!=block.id)
            lastStartup=new Startup(block.id,block.targetMs,(int)((wait+999_999L)/1_000_000L));
        return wait;
    }
    long waitNanos(Block b,long now){
        if(!active||blocksPlayback()||b.id<=skippedThrough||b.id!=stream||speaker.isEmpty())return 0;
        return Math.max(0,b.targetMs*1_000_000L-(now-b.queuedAt));
    }
    volatile long stream,skippedThrough;
    void muteChanged(boolean muted){
        invalidatePresses();
        // Retire speech still waiting for a predecessor as well as decoded
        // blocks waiting inside the driver. Both edges matter on a quick tap.
        retireAudio();
        if(muted)playback.flush();
    }
    private void retireAudio(){
        synchronized(epochLock){
            if(playbackEpoch!=null)playbackEpoch.valid=false;
            playbackEpoch=new PlaybackEpoch(suspendClock,suspendedMs());
        }
        queue.clear();
    }
    private boolean audible(Block block){
        return !silent&&!ui.desk.muted&&block.arrival.epoch==playbackEpoch;
    }
    volatile int drops;
    final SessionOutput playback;
    final ArrayBlockingQueue<Block> queue=new ArrayBlockingQueue<>(30);
    final ByteArrayOutputStream clip=new ByteArrayOutputStream();
    final RadioSignal signal=new RadioSignal();
    final TalkHold hold=new TalkHold();
    Master link;
    volatile long began;
    volatile int stopAt;
    volatile boolean active=true,online,transmitting,wasOnline,manual;
    int recoveryAttempt;
    boolean retryingSetup;
    // Both endpoints use awake time. Keep network, PTT and playback
    // deadlines on elapsed time so sleep still expires stale work.
    static native long awakeMillis();
    volatile long confirmedAt=Long.MIN_VALUE;
    // A slow logout, audio cleanup or Swing dispatch is not time online.
    private final java.util.concurrent.atomic.AtomicLong endedAt=new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
    private void endStability(){endedAt.compareAndSet(Long.MAX_VALUE,awakeClock.getAsLong());}
    String stationBinding;
    int destination;
    boolean sameStation(){
        return mode==ui.station.current&&ui.station.binding().equals(stationBinding)
            &&ui.station.destination()==destination&&ui.station.parrot()==link.parrot;
    }
    int nextRecovery(String failure){return nextRecovery(failure,awakeClock.getAsLong());}
    int nextRecovery(String failure,long now){
        if(manual||failure==null||!RouteChange.retryable(failure))return 0;
        if(!wasOnline){
            // One fresh attempt on a proven gateway change during initial
            // radio setup. A failed query or refusal cannot authorize a retry.
            if(retryingSetup)return 0;
            if(recoveryAttempt==0){
                if(link==null)return 0;
                if(link.el!=null){
                    if(!"EchoLink network unavailable".equals(failure)||!link.el.setupSignedOut()||
                            !(link.el.currentNetwork instanceof SetupPath path)||!path.displaced())return 0;
                    try{return sameStation()?1:0;}
                    catch(IllegalArgumentException incomplete){return 0;}
                }
                return "Network unavailable".equals(failure)&&link.setupPath instanceof SetupPath path&&path.displaced()?1:0;
            }
        }
        // A lost DMR switch ACK can leave both subscriptions ambiguous. Only
        // reopen the confirmed destination, never the unconfirmed request.
        if(switching!=0&&(replacement!=null||!wasOnline||destination!=link.tg||
                Destination.reconnect(destination,switching)))return 0;
        if(confirmedAt!=Long.MIN_VALUE&&Math.min(now,endedAt.get())-confirmedAt>=30_000)return 1;
        return recoveryAttempt<3?recoveryAttempt+1:0;
    }
    boolean alternate;
    int routeAttempt=1;
    volatile String reason="Disconnected";
    String station="";volatile String speaker="";
    volatile long receivedAt;
    final QuickTune.Mode mode;
    Journal.Entry latest,live;
    final boolean silent;
    long decoder;
    Imbe imbe;
    YsfVoice dn;
    Codec2 m17;
    volatile int switching;
    // UI-only context for a failed switch. Never use this for a new login.
    String failedSwitch="";
    Session replacement;
    Session(Conduit ui,boolean listen){this(ui,listen,ui.station.current);}
    Session(Conduit ui,boolean listen,java.util.function.LongSupplier suspendClock){
        this(ui,listen,ui.station.current,suspendClock);
    }
    Session(Conduit ui,boolean listen,QuickTune.Mode mode,java.util.function.LongSupplier suspendClock){
        this(ui,listen,mode,suspendClock,Master::now);
    }
    Session(Conduit ui,boolean listen,QuickTune.Mode mode,java.util.function.LongSupplier suspendClock,
            java.util.function.LongSupplier elapsedClock){
        this(ui,listen,mode,ui::output,AudioRoute::defaultSpeaker,AudioRoute::hasSpeaker,new Microphone(){},suspendClock,elapsedClock,
            ()->elapsedClock.getAsLong()-suspendClock.getAsLong());
    }
    Session(Conduit ui,boolean listen,QuickTune.Mode mode){this(ui,listen,mode,ui::output);}
    Session(Conduit ui,boolean listen,QuickTune.Mode mode,LiveOutput.Factory output){
        this(ui,listen,mode,output,AudioRoute::defaultSpeaker);
    }
    private final java.util.function.LongSupplier defaultSpeaker;
    private final java.util.function.Predicate<String> speakerPresent;
    Session(Conduit ui,boolean listen,QuickTune.Mode mode,LiveOutput.Factory output,java.util.function.LongSupplier defaultSpeaker){
        this(ui,listen,mode,output,defaultSpeaker,AudioRoute::hasSpeaker);
    }
    Session(Conduit ui,boolean listen,QuickTune.Mode mode,LiveOutput.Factory output,java.util.function.LongSupplier defaultSpeaker,
            java.util.function.Predicate<String> speakerPresent){
        this(ui,listen,mode,output,defaultSpeaker,speakerPresent,new Microphone(){});
    }
    interface Microphone {
        default TargetDataLine line(String name)throws Exception{return AudioRoute.line(name,TargetDataLine.class);}
        default MicGuard guard(String name)throws IOException{return new MicGuard(name==null);}
    }
    private final Microphone microphone;
    private final java.util.function.LongSupplier suspendClock,elapsedClock,awakeClock;
    Session(Conduit ui,boolean listen,QuickTune.Mode mode,LiveOutput.Factory output,java.util.function.LongSupplier defaultSpeaker,
            java.util.function.Predicate<String> speakerPresent,Microphone microphone){
        this(ui,listen,mode,output,defaultSpeaker,speakerPresent,microphone,Session::sleepMillis,Master::now,Session::awakeMillis);
    }
    private Session(Conduit ui,boolean listen,QuickTune.Mode mode,LiveOutput.Factory output,java.util.function.LongSupplier defaultSpeaker,
            java.util.function.Predicate<String> speakerPresent,Microphone microphone,java.util.function.LongSupplier suspendClock,
            java.util.function.LongSupplier elapsedClock,java.util.function.LongSupplier awakeClock){
        this.awakeClock=awakeClock;
        this.elapsedClock=elapsedClock;
        this.suspendClock=suspendClock;
        this.microphone=microphone;
        this.speakerPresent=speakerPresent;
        this.defaultSpeaker=defaultSpeaker;
        this.ui=ui;this.mode=mode;this.listen=listen;silent=ui.radio.companion.isSelected();
        invalidatePresses();
        playback=new SessionOutput(output,this::outputChanged,ui.speakerWorkers);
    }
    private void outputChanged(){
        invalidatePresses();
        // A working default-device switch is common when a headset mic
        // opens. Cancel the hold only if playback actually becomes unavailable.
        if(playback.missing)hold.stop();
        if(active&&online)post(()->ui.desk.refresh());
    }
    static native long sleepMillis();
    public long elapsedTimeMs(){return elapsedClock.getAsLong();}
    public long suspendedMs(){return suspendClock.getAsLong();}
    public boolean listenOnly(){return listen;}
    public SessionDns sessionDns(){return dns;}
    void post(Runnable r){SwingUtilities.invokeLater(()->{if(ui.session==this)r.run();});}
    public void nodeIdentified(){
        post(()->{
            if(active&&online&&link.iax!=null&&link.iax.hamvoip){
                ui.event("HamVOIP identified",false);ui.desk.refresh();
            }
        });
    }
    boolean canAdvance(){
        return active&&!manual&&!wasOnline&&recoveryAttempt==0&&switching==0&&link.iax!=null&&link.iax.canAdvance();
    }
    private boolean registrationStopped(){
        long until=System.nanoTime()+1_000_000_000L;
        while(link.nodeRefreshPending()){
            if(manual||!active||System.nanoTime()>=until)return false;
            try{Thread.sleep(10);}
            catch(InterruptedException e){Thread.currentThread().interrupt();return false;}
        }
        return true;
    }
    void advanceRoute(Session previous){
        link.recoverFrom(previous.link);
        link.iax.advanceFrom(previous.link.iax);
        routeAttempt=previous.routeAttempt+1;
    }
    // Each candidate has its own route. Sample it before the first login
    // packet, retaining any outstanding hold across address retries.
    public void udpSocketReady(){
        if(!active)return;
        synchronized(routeLock){
            peerPath=null;
            routeSleep=Long.MIN_VALUE;
            checkPeerRoute();
        }
    }
    public void echoMediaEnded(){
        // Called under the peer monitor. Never wait for audio or Swing here.
        endStability();
        online=false;
    }
    boolean signingOut(){return link!=null&&link.el!=null&&link.el.stage==EchoLink.Stage.ENDING;}
    public void echoProgress(){
        if(!active)return;
        if(signingOut()){
            echoMediaEnded();
            hold.stop();
            post(()->{if(active&&ui.recovery==null)ui.status(EchoLink.Stage.ENDING.label);});
            return;
        }
        if(link.el.stage!=EchoLink.Stage.DIAL)return;
        // EchoLink can also reach the station through a TCP proxy.
        udpSocketReady();
    }
    public void online(){
        if(!active||endedAt.get()!=Long.MAX_VALUE)return;
        int requested=switching;
        if(requested!=0&&!link.receivingOn(requested))return;
        var peer=connectedPeer();
        if(peer!=null)recoveryPeer=peer;
        if(!wasOnline){
            confirmedAt=awakeClock.getAsLong();
            // A setup answer may have been queued before the break. Require
            // later confirmation from the station before accepting PTT.
            synchronized(routeLock){
                if(waitingForPeer)link.requireAckAfter(elapsedTimeMs());
            }
            checkPeerRoute();
        }
        wasOnline=true;
        post(()->{
            if(!active||requested!=switching||link.cancelled||endedAt.get()!=Long.MAX_VALUE)return;
            if(requested!=0){
                if(!link.receivingOn(requested))return;
                ui.selectDestination(requested,mode);ui.station.save();
                destination=requested;switching=0;ui.detail.setText(link.call+" · "+link.target());
            }
            invalidatePresses();
            online=true;
            ui.event(requested!=0?"Switched":recoveryAttempt>0?"Reconnected":"Connected",true);ui.status("Listening");
            if(link.iax!=null)AslStats.identify(link);
        });
    }
    void clearForSwitch(){
        online=false;invalidatePresses();hold.stop();
        synchronized(this){end();skippedThrough=stream;queue.clear();}
        latest=null;ui.lastAudio=null;ui.replayAudio.stop();
        playback.flush();
    }
    void cancelSwitch(){
        if(replacement!=null){replacement.link.discardUnstarted();replacement=null;}
        switching=0;
    }
    public void failed(String s){
        endStability();
        reason=AslPortal.waitNotice(s,Master.now());
        online=false;hold.stop();
    }
    public void stats(String s){post(()->{ui.detail.setToolTipText(s);ui.detail.setText(s.length()>78?s.substring(0,75)+"…":s);});}
    public synchronized void station(String s){station=s==null?"":s;}
    void stop(){endStability();hold.stop();active=false;online=false;link.disconnect();}
    static String message(Throwable e){return e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();}
    static native boolean hasRoute(byte[] address,int scope);
    static native long[] routePath(byte[] address,int scope);
    static native boolean hasDefaultRoute();
    volatile java.net.InetAddress recoveryPeer;
    static boolean reachableRoute(java.net.InetAddress peer){
        return hasRoute(peer.getAddress(),peer instanceof java.net.Inet6Address v6?v6.getScopeId():0);
    }
    boolean recoveryRouteAvailable(){
        // Keep LAN/VPN destinations usable without an Internet default.
        var peer=recoveryPeer;
        return (peer!=null&&reachableRoute(peer))||hasDefaultRoute();
    }
    volatile boolean routeMissing,waitingForPeer;
    private volatile boolean probeFailed;
    boolean unverifiedRoute(){return routeMissing&&probeFailed;}
    String routeWarning(){
        return !routeMissing?"Checking connection":probeFailed?"Network check failed":"Network unavailable";
    }
    private final Object routeLock=new Object();
    private long[] peerPath;
    private long routeSleep=Long.MIN_VALUE;
    java.net.InetAddress connectedPeer(){
        var socket=link.socket;
        if(socket!=null)return socket.remoteAddress;
        return link.el!=null?link.el.remoteAddress():null;
    }
    boolean routeAvailable(){
        var peer=connectedPeer();
        return peer==null||reachableRoute(peer);
    }
    boolean routePaused(){return routeMissing||waitingForPeer;}
    void routeChanged(boolean available){
        routeChanged(available,false);
    }
    private void routeChanged(boolean available,boolean failed){
        synchronized(routeLock){
            boolean reasonChanged=probeFailed!=failed;
            probeFailed=failed;
            if(!available){
                if(routeMissing){
                    if(reasonChanged)post(()->ui.desk.refresh());
                    return;
                }
                routeMissing=true;waitingForPeer=false;
                invalidatePresses();
                link.requireAckAfter(Long.MAX_VALUE);
                hold.stop();
            }else if(routeMissing){
                awaitPeer();
                routeMissing=false;
            }else if(waitingForPeer&&wasOnline&&link.freshAck()){
                invalidatePresses();
                waitingForPeer=false;
            }
            else return;
            post(()->ui.desk.refresh());
        }
    }
    private void awaitPeer(){
        waitingForPeer=true;
        invalidatePresses();
        link.requireAckAfter(elapsedTimeMs());
        hold.stop();
    }
    void observeRoute(long[] path,long sleep){
        synchronized(routeLock){
            boolean moved=path!=null&&peerPath!=null&&!Arrays.equals(path,peerPath);
            boolean woke=routeSleep!=Long.MIN_VALUE&&LiveWindow.woke(routeSleep,sleep);
            routeSleep=sleep;peerPath=path;
            if(path!=null&&!routeMissing&&(moved||woke)){
                awaitPeer();
                post(()->ui.desk.refresh());
            }else routeChanged(path!=null);
        }
    }
    private static final RouteProbe<long[]> peerRoutes=new RouteProbe<>("Conduit peer route ",100);
    void checkPeerRoute(){
        synchronized(routeLock){
            var peer=connectedPeer();
            if(peer!=null)checkPeerRoute(()->routePath(peer.getAddress(),
                peer instanceof java.net.Inet6Address v6?v6.getScopeId():0));
        }
    }
    void checkPeerRoute(java.util.function.Supplier<long[]> lookup){
        // Serialize monitor and key-down snapshots. An older result must
        // never overwrite a newer path while a button is being reserved.
        synchronized(routeLock){
            long[] path;
            try{path=peerRoutes.read(lookup);}
            catch(IOException unavailable){
                // A blocked adapter query does not prove the route disappeared.
                // Keep receiving, but demand a new peer reply after verification.
                peerPath=null;
                routeChanged(false,true);
                return;
            }
            observeRoute(path,suspendedMs());
        }
    }
    void watchOutput(){
        var watch=new AudioRoute.DefaultWatch(ui.speaker==null?AudioRoute.snapshot(defaultSpeaker):null);
        Thread.ofPlatform().daemon().name("Conduit session monitor").start(()->{
            while(active){
                try{Thread.sleep(750);}catch(InterruptedException stop){return;}
                if(!active)return;
                if(wasOnline||link.socket!=null||
                    link.el!=null&&link.el.stage==EchoLink.Stage.DIAL)checkPeerRoute();
            }
        });
        Thread.ofPlatform().daemon().name("Conduit speaker monitor").start(()->{
            while(active){
                try{Thread.sleep(750);}catch(InterruptedException stop){return;}
                if(!active)return;
                String selected=ui.speaker;
                if(selected==null){
                    Long current=AudioRoute.snapshot(defaultSpeaker);
                    if(active&&watch.update(current,ui.speaker==null))playback.reopen();
                }else if(online&&!playbackPaused()){
                    // A removed USB or Bluetooth output may still report isOpen
                    // until the next write. Check during silence and while keyed.
                    long route=playback.route();
                    if(!AudioRoute.removed(selected,speakerPresent))continue;
                    // A Bluetooth profile change can briefly omit a working
                    // mixer. Confirm a second absence on the same selection.
                    try{Thread.sleep(100);}catch(InterruptedException stop){return;}
                    if(!stillSelected(selected,route))continue;
                    if(AudioRoute.removed(selected,speakerPresent)&&stillSelected(selected,route)){
                        hold.stop();
                        playback.reopen();
                    }
                }
            }
        });
    }
    private boolean stillSelected(String name,long route){
        return active&&online&&name.equals(ui.speaker)&&route==playback.route()&&!playbackPaused();
    }
    void start(){
        stationBinding=ui.station.binding();
        destination=ui.station.destination();
        Thread.ofPlatform().daemon().start(()->{
            try(playback){
                watchOutput();
                // On resume the network can recover before a Bluetooth speaker.
                // Keep the radio session while the output retries independently.
                playback.openForSession(listen||silent||recoveryAttempt>0,System.nanoTime());
                if(!active){link.discardUnstarted();return;}
                beginPlayout();
                link.setDaemon(true);
                link.setUncaughtExceptionHandler((t,e)->failed(message(e)));
                link.start();
                long lastWritten=-1;
                PlaybackEpoch lastOutput=null;
                var window=new LiveWindow(suspendedMs());
                boolean warned=false;
                while(active&&link.isAlive()){
                    Block block=nextBlock();
                    if(!active||!link.isAlive())break;
                    long route=playback.route();
                    boolean ready=readyOutput(System.nanoTime());
                    boolean changed=route!=playback.route();
                    if(changed){
                        // Never replay samples queued for the retired endpoint.
                        lastWritten=-1;
                        if(ready&&!warned&&!playback.changing())post(()->{
                            ui.event("Playback device refreshed",false);
                            ui.desk.refresh();
                        });
                    }
                    if(warned!=playback.missing){
                        warned=!ready;
                        post(()->{
                            if(ui.speaker!=null)ui.inspectAudio();
                            ui.event(ready?"Playback restored":"Speaker unavailable · Retrying",true);
                            ui.desk.refresh();
                        });
                        if(ready){lastWritten=-1;continue;}
                    }
                    if(!ready){if(block!=null)drops++;continue;}
                    if(window.resume(suspendedMs())){playback.flush();lastWritten=-1;}
                    if(changed||block==null||blocksPlayback()||block.id<=skippedThrough)continue;
                    if(!audible(block)){lastWritten=-1;continue;}
                    if(!window.take(block,elapsedTimeMs(),suspendedMs())){
                        if(lastWritten!=-1)playback.flush();
                        drops++;lastWritten=-1;continue;
                    }
                    short[] samples=block.samples;
                    if(lastWritten!=block.id){
                        long wait=initialWaitNanos(block,System.nanoTime());
                        while(wait>0){
                            TimeUnit.NANOSECONDS.sleep(Math.min(wait,5_000_000L));
                            wait=waitNanos(block,System.nanoTime());
                        }
                        if(!active||blocksPlayback()||block.id<=skippedThrough||!link.isAlive())continue;
                    }
                    boolean continuing=lastWritten==block.id&&lastOutput==block.arrival.epoch;
                    lastOutput=block.arrival.epoch;
                    lastWritten=block.id;
                    byte[] data=ui.voiceOutput(samples);
                    if(!playback.write(data,continuing,signal,()->active&&!blocksPlayback()&&audible(block)&&block.id>skippedThrough
                            &&link.isAlive()&&window.current(block,elapsedTimeMs(),suspendedMs()))){
                        if(window.catchingUp)playback.flush();
                        if(audible(block))drops++;
                        lastWritten=-1;
                    }
                }
            }catch(Exception|LinkageError e){
                reason=message(e);
                if(link.getState()==Thread.State.NEW)link.discardUnstarted();
            }finally{
                // disconnect() cancels the old worker, so snapshot its route
                // decision first. Never repeat a challenged or refused login.
                alternate=canAdvance()&&registrationStopped();
                stop();
                synchronized(this){end();}
                post(()->ui.finished(reason));
            }
        });
    }
    static byte[] pcm(short[] samples,int gain){
        var out=ByteBuffer.allocate(samples.length*2).order(ByteOrder.LITTLE_ENDIAN);
        for(short x:samples)out.putShort((short)(x*gain/100));
        return out.array();
    }
    public boolean usePositions(){return mode==QuickTune.Mode.DSTAR&&ui.prefs.getBoolean("starGrid",false);}
    public void grid(String who,String locator){
        if(usePositions()&&Contact.valid(who)&&Bearing.valid(locator))
            post(()->{
                if(!ui.prefs.getBoolean("starGrid",false))return;
                var previous=ui.prefs.node("starPositions").get(who,"");
                if(previous.length()<=locator.length())ui.prefs.node("starPositions").put(who,locator);
                if(who.equals(ui.desk.face.call))ui.desk.face.caller(who);
            });
    }
    public void audio(int id,byte[] data){audio(id,data,0);}
    // Hold encoded successors behind a missing packet only until playout
    // reaches it. Never feed a stateful decoder out of order or delay playback.
    private record Pending(byte[] data,int skipped,Arrival receipt){}
    private ArrayDeque<Pending> pending;
    private Block boundary;
    volatile int recovered;
    void beginPlayout(){if(!silent)pending=new ArrayDeque<>(4);}
    @Override public boolean dmrMarkers(){return pending!=null;}
    Block nextBlock()throws InterruptedException{
        for(;;){
            Block block=queue.poll(100,TimeUnit.MILLISECONDS);
            if(block==null||block.samples.length!=0)return block;
            synchronized(this){if(block==boundary)decodePending(false);}
        }
    }
    private boolean speakerUnavailable; // owned by the playout loop
    boolean readyOutput(long now)throws InterruptedException,LineUnavailableException{
        long route=playback.route();
        boolean missing=playback.missing;
        boolean ready=playback.ready(now);
        // A driver change must retire protocol reorder buffers and partial
        // PCM as well as decoded audio. Repeated healthy probes must leave
        // speech that arrived after the first restoration untouched.
        boolean unavailable=playback.missing;
        if(route!=playback.route()||speakerUnavailable!=unavailable||missing&&ready){
            speakerUnavailable=unavailable;
            synchronized(this){
                retireAudio();
                finishPending();
            }
        }
        return ready;
    }
    private boolean queueBoundary(Arrival receipt){
        if(stream<=skippedThrough||ui.desk.muted||receipt.epoch!=playbackEpoch)return false;
        var slot=new Block(stream,new short[0],receipt.queuedAt,startupMs,receipt);
        if(!queue.offer(slot))return false;
        boundary=slot;
        return true;
    }
    private void finishPending(){decodePending(true);}
    private void decodePending(boolean all){
        if(boundary==null)return;
        queue.remove(boundary);
        boundary=null;
        while(!pending.isEmpty()){
            Pending p=pending.removeFirst();
            // A repaired marker and its successors can age out independently.
            if(EchoPeer.stale(elapsedTimeMs(),p.receipt.millis))drops++;
            else decode(p.data,p.skipped,null,0,p.receipt);
            // The next missing burst still has its own playout deadline.
            Pending next=pending.peekFirst();
            if(!all&&next!=null&&next.data.length==0&&queueBoundary(next.receipt))break;
        }
    }
    @Override public synchronized void repairVoice(byte[] marker,byte[] voice){
        if(boundary==null||!active||stream<=skippedThrough||marker==null||marker.length!=0||
                voice==null||voice.length!=(link.m17!=null?(high?16:8):link.ysf!=null?245:27)||
                boundary.arrival.epoch!=radioPlaybackGuard())return;
        // The receiver issues each marker once and expires it after 300 ms.
        int n=pending.size();
        for(int i=0;i<n;i++){
            Pending p=pending.removeFirst();
            if(p.data==marker&&!EchoPeer.stale(elapsedTimeMs(),p.receipt.millis)){
                p=new Pending(voice.clone(),0,p.receipt);
                recovered++;
            }
            pending.addLast(p);
        }
    }
    @Override public void p25Audio(int id,byte[] bits,long arrived,long ready){
        // Mandatory group and source verification precedes the jitter margin.
        // Still expire each word (or missing-word anchor) from socket receipt.
        long sleep=suspendedMs();
        receive(id,bits,0,null,0,new Arrival(arrived,sleep,epoch(sleep),TimeUnit.MILLISECONDS.toNanos(ready)));
    }
    @Override public void reflectorAudio(int id,byte[] frames,int skipped,long arrived){
        receive(id,frames,skipped,null,0,wireArrival(arrived));
    }
    @Override public void dmrAudio(int id,byte[] frames,int skipped,long arrived){
        // Reordering and waiting for the prior caller consume the same
        // live-audio budget as decoding, startup buffering and playback.
        receive(id,frames,skipped,null,0,wireArrival(arrived));
    }
    public synchronized void echoAudio(byte[] pcm,int skipped,long arrived){
        // EchoLink's own playout buffer has already consumed part of the budget.
        receive(0,pcm,skipped,null,0,wireArrival(arrived));
    }
    @Override public synchronized void expiredIaxAudio(){drops++;}
    @Override public synchronized void iaxAudio(byte[] pcm,byte[] repairs,int valid,boolean gap,long arrived){
        if(valid<=0||valid>160)return;
        receive(0,pcm,gap?PCM_GAP:repairs==null?0:PCM_MIXED,repairs,valid,wireArrival(arrived));
    }
    public void mixedAudio(byte[] data,byte[] repairs){receive(0,data,PCM_MIXED,repairs,160);}
    public void partialAudio(byte[] data,byte[] repairs,int valid){
        if(valid>0&&valid<=160)receive(0,data,PCM_MIXED,repairs,valid);
    }
    public void audio(int id,byte[] data,int skipped){receive(id,data,skipped,null,0);}
    long beforeCounts,beforeFill,beforeUnderruns;
    int beforeDrops;
    void startStats(){
        signal.beginCall();
        beforeCounts=signal.snapshot();beforeFill=signal.filledMs();beforeUnderruns=signal.underruns;beforeDrops=drops;
    }
    boolean packetCounts(){return link.iax==null&&link.nxdn==null;}
    String lastStats(int duration){
        long delta=signal.snapshot()-beforeCounts;
        String loss=packetCounts()&&delta!=0?RadioSignal.loss(delta)+" loss":"Loss unavailable";
        return mode.label+"   ·   "+duration+" s   ·   "+loss+"   ·   "+(signal.filledMs()-beforeFill)+" ms filled   ·   "+
            "Underruns "+(signal.underruns-beforeUnderruns)+"   ·   Drops "+(drops-beforeDrops);
    }
    void receive(int id,byte[] data,int skipped,byte[] repairs,int valid){
        receive(id,data,skipped,repairs,valid,arrival());
    }
    private synchronized void receive(int id,byte[] data,int skipped,byte[] repairs,int valid,Arrival receipt){
        if(data==null){end();return;}
        if(!active||switching!=0&&!link.receivingOn(switching))return;
        // Recheck after acquiring the session lock, before history or replay.
        if(EchoPeer.stale(elapsedTimeMs(),receipt.millis)){drops++;return;}
        if(transmitting){
            var run=capture;
            if(run==null||link.transmitting()||!channelBusy()||data.length==0||skipped==PCM_GAP)return;
            // The caller won the channel before our header. Keep the first
            // samples and let the watchdog release the reservation outside
            // this callback, which may be running under the radio lock.
            run.yieldToCaller();
        }
        boolean pcm=link.iax!=null||link.el!=null;
        if(speaker.isEmpty())startStats();
        if(!pcm||skipped>=0)signal.accept(link.p25!=null||skipped==DMR_GAP,data.length==0,skipped);
        if(boundary!=null&&(pending.size()>=4||boundary.arrival.epoch!=receipt.epoch||
                skipped>0&&link.m17==null&&link.ysf==null))finishPending();
        if(pending!=null&&sampleCount>0&&data.length==0&&boundary==null&&
                (link.m17!=null||link.ysf!=null||skipped==DMR_GAP))queueBoundary(receipt);
        if(boundary!=null){
            pending.addLast(new Pending(data.length==0?data:data.clone(),skipped,receipt));
            return;
        }
        if(data.length==0&&sampleCount==0)return;
        if(speaker.isEmpty()&&skipped==PCM_GAP)return;
        if(speaker.isEmpty()){
            stream++;
            speaker=!station.isBlank()?station:id>0?Integer.toString(id):link.target();
            String caller=speaker;
            long heard=System.currentTimeMillis();receivedAt=heard;
            live=new Journal.Entry(heard+"-"+UUID.randomUUID(),java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),caller,link.target(),0,"",mode.name());
            var entry=live;
            post(()->{
                if(switching!=0||!active)return;
                latest=entry;ui.replayAudio.stop();
                ui.radio.heard(entry);ui.desk.face.begin(ui.radio.resolve(entry));
                if(!signingOut())ui.status("Receiving  ·  "+ui.radio.display(entry));
                ui.desk.updateLog();
            });
        }
        decode(data,skipped,repairs,valid,receipt);
    }
    private void decode(byte[] data,int skipped,byte[] repairs,int valid,Arrival receipt){
        if(data.length==0){
            int size=link.p25!=null?160:link.ysf!=null?800:link.m17!=null?320:skipped==DMR_GAP?480:0;
            if(size>0)offer(new short[size],true,null,receipt);
            return;
        }
        short[] samples;
        if(link.iax!=null||link.el!=null)samples=IaxLink.unpack(data);
        else if(link.p25!=null){
            if(imbe==null)imbe=new Imbe(false);
            samples=imbe.decode(data);
        }else if(link.ysf!=null||link.nxdn!=null){
            if(dn==null)dn=new YsfVoice(false,link.nxdn!=null);
            samples=dn.decode(data);
        }else if(link.m17!=null){
            if(data.length!=8&&data.length!=16)return;
            if(m17==null||high!=(data.length==16)){
                if(m17!=null)m17.close();
                high=data.length==16;lighterCodec2=ui.prefs.getBoolean("lighterRx",false);
                m17=new Codec2(high,false,lighterCodec2);
                if(leveling!=null)leveling=ReceiveLevel.forCodec2(lighterCodec2,high);
            }
            samples=m17.decodeRaw(data);
        }else{
            boolean star=link.star!=null;
            if(data.length!=(star?9:27))return;
            if(decoder==0)decoder=star?Main.starDecoder():Main.newDecoder();
            samples=star?Main.starFrame(decoder,data):Main.chunk(decoder,data);
        }
        if(samples==null)return;
        if(repairs!=null){
            boolean enabled=levelEnabled();
            enqueue(mixed(signal,leveling,samples,repairs,enabled,valid),receipt);return;
        }
        if(sampleCount>0&&link.iax==null&&link.el==null&&link.ysf==null&&link.m17==null&&link.p25==null&&samples.length>0)
            for(int i=0;i<Math.min(960/samples.length,skipped);i++)offer(new short[samples.length],true,null,receipt);
        offer(samples,skipped==PCM_GAP,link.m17==null?null:data,receipt);
    }
    boolean high,lighterCodec2;
    int sampleCount;
    ReceiveLevel leveling=new ReceiveLevel();
    private boolean levelEnabled(){
        boolean enabled=ui.leveling;
        // A bypassed interval may contain a different speaker. Drop the old
        // gain history once and start clean on the next enabled frame.
        if(enabled!=(leveling!=null)){
            signal.resetComparison();
            leveling=!enabled?null:m17==null?new ReceiveLevel():ReceiveLevel.forCodec2(lighterCodec2,high);
        }
        return enabled;
    }
    static short[] measure(RadioSignal meter,ReceiveLevel leveling,short[] raw,boolean enabled,boolean fill){
        return measure(meter,leveling,raw,raw,enabled,fill,0);
    }
    static short[] measure(RadioSignal meter,ReceiveLevel leveling,short[] raw,short[] pcm,boolean enabled,boolean fill,int mask){
        if(fill){
            meter.filled(raw.length);
            if(enabled){var out=new short[raw.length];leveling.concealInto(raw,out,0,raw.length);return out;}
            return raw;
        }
        short[] output=enabled?leveling.apply(pcm,mask):pcm;
        meter.receivedAudio(raw,output,0,raw.length);
        return output;
    }
    static short[] mixed(RadioSignal meter,ReceiveLevel level,short[] raw,byte[] mask,boolean enabled){
        return mixed(meter,level,raw,mask,enabled,160);
    }
    static short[] mixed(RadioSignal meter,ReceiveLevel level,short[] raw,byte[] mask,boolean enabled,int valid){
        if(raw.length!=160||mask.length!=20||valid<1||valid>160)throw new IllegalArgumentException();
        if(valid<160)raw=Arrays.copyOf(raw,valid);
        var out=enabled?new short[raw.length]:raw;
        for(int i=0,end;i<raw.length;i=end){
            boolean fill=(mask[i>>>3]&(1<<(i&7)))!=0;
            end=i+1;
            while(end<raw.length&&((mask[end>>>3]&(1<<(end&7)))!=0)==fill)end++;
            if(fill){
                if(enabled)level.concealInto(raw,out,i,end);
                meter.filled(end-i);
            }else{
                if(enabled)level.applyInto(raw,out,i,end,0);
                meter.receivedAudio(raw,out,i,end-i);
            }
        }
        return out;
    }
    // Retain just the last 20 ms of real speech. Never repeat a previous repair,
    // or extend an IAX block already concealed by the timestamp playout buffer.
    static final class VoiceTail {
        final short[] tail=new short[160];
        boolean ready,fading;
        short[] process(RadioSignal meter,ReceiveLevel level,short[] raw,boolean enabled,boolean fill,byte[] m17){
            // Keep the original decoder samples for pre-gain diagnostics.
            boolean soften=m17!=null&&m17.length==8;
            short[] pcm=!fill&&(fading||soften)?raw.clone():raw;
            if(soften)Codec2.softenPeaks(pcm);
            int mask=m17==null?0:Codec2.voiceMask(m17);
            apply(pcm,fill);
            return measure(meter,level,raw,pcm,enabled,fill,mask);
        }
        void apply(short[] pcm,boolean fill){
            if(fill){
                if(ready&&pcm.length>=160&&!Incoming.Playback.extendPitch(tail,pcm))
                    for(int i=0;i<24;i++)pcm[i]=(short)(tail[159]*(23-i)/23);
                fading=true;
                ready=false;
            }else{
                if(fading)for(int i=0;i<Math.min(24,pcm.length);i++)pcm[i]=(short)(pcm[i]*i/24);
                fading=false;
                ready=pcm.length>=160;
                if(ready)System.arraycopy(pcm,pcm.length-160,tail,0,160);
            }
        }
        void clear(){ready=fading=false;Arrays.fill(tail,(short)0);}
    }
    final VoiceTail tail=new VoiceTail();
    private PlaybackEpoch tailEpoch;
    void offer(short[] raw,boolean fill){
        offer(raw,fill,null,arrival());
    }
    private void offer(short[] raw,boolean fill,byte[] m17,Arrival receipt){
        // Only the decoder owns the pitch history. A late decode from a
        // retired interval must not seed the next audible gap repair.
        if(tailEpoch!=receipt.epoch){
            tail.clear();
            if(imbe!=null)imbe.finishSpeaker(); // Discard the old output interval.
            lastP25=null;
            tailEpoch=receipt.epoch;
        }
        boolean enabled=levelEnabled();
        enqueue(link.iax==null?tail.process(signal,leveling,raw,enabled,fill,m17)
            :measure(signal,leveling,raw,enabled,fill),receipt);
    }
    private Block lastP25;
    private void finishSpeaker(){
        Block last=lastP25;
        lastP25=null;
        if(imbe==null||last==null||last.id!=stream||stream<=skippedThrough||silent||last.arrival.epoch!=playbackEpoch)return;
        short[] rest=imbe.finishSpeaker();
        if(rest!=null)queue.offer(new Block(stream,rest,last.queuedAt,startupMs,last.arrival));
    }
    // Ease loud DMR openings until the receive leveler has settled. Use the
    // current 60 ms packet, without extra buffering or boosting background noise.
    private double openingGain=1;
    private void easeDmrOpening(short[] pcm){
        if(sampleCount==0)openingGain=1;
        if(sampleCount>=3200&&openingGain==1)return;
        double energy=0;
        for(short x:pcm)energy+=(double)x*x;
        double rms=Math.sqrt(energy/pcm.length);
        double strength=Math.clamp((3200-sampleCount)/1280.,0,1);
        double goal=1-.18*strength*Math.clamp((rms-1650)/550,0,1);
        int ramp=Math.min(80,pcm.length);
        for(int i=0;i<pcm.length;i++){
            double gain=i<ramp?openingGain+(goal-openingGain)*(i+1)/ramp:goal;
            pcm[i]=(short)Math.round(pcm[i]*gain);
        }
        openingGain=goal;
    }
    void enqueue(short[] samples,Arrival receipt){
        // Match leveled receive paths before splitting replay and speaker audio.
        // Meter input, unlevelled samples and microphone gain stay independent.
        if(leveling!=null){
            double trim=switch(mode){
                case BRANDMEISTER,TGIF,FREE,SYSTEM_X,ADN,NXDN,YSF,DSTAR->0.97723722; // -0.2 dB
                case P25->0.95499259; // -0.4 dB
                default->1;
            };
            if(trim!=1){
                samples=samples.clone();
                if(mode==QuickTune.Mode.BRANDMEISTER||mode.network!=null)easeDmrOpening(samples);
                for(int i=0;i<samples.length;i++)samples[i]=(short)Math.round(samples[i]*trim);
            }
        }
        if(clip.size()<8000*2*180){var bytes=pcm(samples,100);clip.write(bytes,0,Math.min(bytes.length,8000*2*180-clip.size()));}
        int prior=sampleCount;
        sampleCount+=samples.length;
        if(stream<=skippedThrough||silent||receipt.epoch!=playbackEpoch)return;
        long now=receipt.queuedAt;
        if(prior==0){
            firstQueued=now;lateMs=0;
            if(startupMs==0)startupMs=baseMs();
        }
        long deficit=(now-firstQueued)/1_000_000L-prior/8;
        lateMs=Math.max(lateMs,(int)Math.min(240,deficit));
        if(imbe!=null&&samples.length==160)samples=imbe.speaker(samples,ui.p25Noise);
        Block block=new Block(stream,samples,now,startupMs,receipt);
        if(imbe!=null)lastP25=block;
        if(!queue.offer(block)){if(queue.poll()!=null)drops++;queue.offer(block);}
    }
    synchronized void skipCurrent(){
        // The EDT may still be displaying the previous caller.
        skip(live);
    }
    synchronized void skip(Journal.Entry expected){
        if(expected==null||expected!=live||speaker.isEmpty()||signingOut())return;
        skippedThrough=stream;queue.clear();
        playback.flush();
        ui.desk.refresh();
    }
    @Override public synchronized boolean pauseP25Decoder(){
        if(speaker.isEmpty())return false;
        tail.clear();
        if(imbe!=null){imbe.close();imbe=null;}
        return true;
    }
    void end(){
        finishPending();
        tail.clear();
        finishSpeaker();
        signal.finishAudio();
        if(leveling!=null)leveling=new ReceiveLevel();
        if(decoder!=0){if(link.star!=null)Main.freeStar(decoder);else Main.freeDecoder(decoder);decoder=0;}
        if(imbe!=null){imbe.close();imbe=null;}
        if(dn!=null){dn.close();dn=null;}
        if(m17!=null){m17.close();m17=null;}
        boolean heard=!speaker.isEmpty();
        speaker=station="";
        if(heard){
            var entry=live;
            byte[] bytes=clip.toByteArray();clip.reset();
            if(sampleCount>=5760&&!silent&&stream>skippedThrough&&drops==beforeDrops)
                startupMs=nextTarget(baseMs(),startupMs,lateMs,signal.underruns>beforeUnderruns);
            int duration=(sampleCount+7999)/8000;sampleCount=0;
            String report=lastStats(duration);
            post(()->{
                ui.desk.lastReceive.put(mode,report);
                ui.journal.addCall(entry,bytes,duration);
                if(switching==0&&active&&latest==entry){
                    ui.lastAudio=bytes;
                    // A short incoming turn can end while the microphone
                    // watchdog is still waiting for the receiver's lock.
                    if(online&&!blocksPlayback()&&speaker.isEmpty())ui.status("Listening");
                }
            });
        }
    }
    boolean playbackPaused(){return playback.missing||playback.changing();}
    String speakerWarning(){
        return playback.missing?"Speaker unavailable":playback.changing()?"Changing speaker":"";
    }
    // Check at the physical edge too. A delayed UI callback must not turn a
    // press during recovery into a new transmission after recovery finishes.
    boolean channelBusy(){return link!=null&&link.channelBusy(0);}
    boolean acceptsPress(){return active&&online&&!listen&&!silent&&!transmitting&&switching==0&&!routePaused()&&!playbackPaused()&&!channelBusy();}
    // A complete loss and recovery can occur while Swing is still processing
    // an earlier event. Ready at both ends does not imply the same route.
    // Swing supplies wall-clock timestamps. Native and helper reports use
    // elapsed milliseconds. Reject ambiguous edges in the transition tick.
    private record PressEpoch(long wall,long elapsed,long tick){}
    private record PressTicket(PressEpoch epoch,long at){}
    private volatile PressEpoch pressEpoch;
    void invalidatePresses(){
        pressEpoch=new PressEpoch(System.currentTimeMillis(),Master.now(),Hotkey.tickMillis());
    }
    Object globalPressTicket(long stamp,long at){
        var epoch=pressEpoch;
        return stamp>epoch.tick()&&at>epoch.elapsed()?ticket(epoch,at):null;
    }
    Object pressTicket(){
        return ticket(pressEpoch,Master.now());
    }
    private Object ticket(PressEpoch epoch,long at){
        var value=new PressTicket(epoch,at);
        return acceptsPress(value)?value:null;
    }
    Object elapsedPressTicket(long at){
        var epoch=pressEpoch;
        return at>epoch.elapsed()?ticket(epoch,at):null;
    }
    Object localPressTicket(long when){
        var epoch=pressEpoch;
        long now=System.currentTimeMillis();
        // A Windows clock correction must not disable local PTT indefinitely.
        boolean current=when>epoch.wall()||Master.now()-epoch.elapsed()>300;
        return current&&when<=now&&when>=now-300?ticket(epoch,Master.now()-(now-when)):null;
    }
    boolean acceptsPress(Object ticket){
        // A short burst can start and finish while Swing is busy. Never
        // promote an old button edge to a new turn after the channel clears.
        if(!(ticket instanceof PressTicket press)||press.epoch!=pressEpoch||!acceptsPress())return false;
        long age=Master.now()-press.at;
        // Windows uses Master.now for both elapsed time and channel deadlines.
        // Compare the original edge directly, without resampling after a stall.
        return age>=0&&age<=300&&(link==null||link.parrot||press.at>=link.occupiedUntil);
    }
    int transmitLimit(){return link.parrot||link.tg==Destination.M17_ECHO?10:ui.limit();}
    void talk(TalkHold.Input input){
        talk(input,()->true);
    }
    void talk(TalkHold.Input input,java.util.function.BooleanSupplier stillHeld){
        talk(input,pressTicket(),stillHeld);
    }
    void talk(TalkHold.Input input,Object ticket,java.util.function.BooleanSupplier stillHeld){
        if(!active||!online||switching!=0||transmitting||listen||silent||link.listenOnly||ui.session!=this||ui.desk.muted||ui.audioTests.visibleTest()||ui.accessory.onPage()||ui.setupOpen)return;
        var local=TalkHold.Local.capture(input);
        if(local!=null&&(!local.focused()||!local.down().getAsBoolean()))return;
        long pressSleep=suspendedMs();
        checkPeerRoute();
        if(routePaused()||playbackPaused())return;
        int limit=transmitLimit();
        boolean reserved;
        synchronized(link){
            // A route probe or the protocol lock can outlast a complete turn.
            // Check the original press before granting even a one-shot permit.
            if(!acceptsPress(ticket))return;
            reserved=link.parrot?link.canBeginEcho():link.unlockGroup(link.tg,limit,true)&&link.reserve();
            if(!reserved)link.lockGroup();
        }
        if(!reserved){ui.status("Busy or locked • wait for a clear channel");return;}
        stopAt=limit;began=System.nanoTime();
        if(input==TalkHold.Input.GLOBAL)hold.startGlobal(began,limit,ui.hotkey.captureChord());
        else hold.start(input,began,limit,local);
        // A worker can release the button while route lookup or reservation
        // is pending. Recheck ownership after the hold can receive releases.
        if(!stillHeld.getAsBoolean()||!hold.live(System.nanoTime())||!acceptsPress(ticket)){
            hold.stop();link.releaseGroup();return;
        }
        int db=ui.transmitGain.gain();
        var cue=new ReadyCue(input==TalkHold.Input.TID?ReadyCue.Style.NONE:ui.cueStyle());
        String selected=ui.mic;
        if(!reserveMicrophone(selected))return;
        try{
            var run=beginCapture(pressSleep,this::suspendedMs,selected);
            if(run==null)return;
            ui.status(OPENING_MIC);
            Thread.ofPlatform().daemon().start(()->captureReserved(limit,db,cue,()->microphone.line(selected),
                ()->microphone.guard(selected),run));
        }catch(RuntimeException|Error failure){
            ui.micWorkers.release(selected);
            link.releaseGroup();finishTransmission();
            throw failure;
        }
    }
    private static final String OPENING_MIC="Opening microphone";
    private volatile Capture capture;
    RadioSignal micMeter(){
        var run=capture;
        return run==null?null:run.meter;
    }
    long voiceStart(){
        var run=capture;
        return run!=null&&run.voiceStarted?run.firstPacket:began;
    }
    boolean openingMic(){
        var run=capture;
        return run!=null&&!run.voiceStarted;
    }
    private Capture beginCapture(long pressSleep,java.util.function.LongSupplier sleep,String microphone){
        // Serialize queue clearing with the first received block. A caller
        // can take the channel after reservation but before this handoff.
        synchronized(this){
            if(!channelBusy()&&!link.reservationLost()){
                finishPending();
                capture=new Capture(pressSleep,sleep,microphone);
                transmitting=true;
                queue.clear();
                return capture;
            }
        }
        ui.micWorkers.release(microphone);
        link.releaseGroup();finishTransmission();
        return null;
    }
    private boolean blocksPlayback(){
        var run=capture;
        return transmitting&&(run==null||!run.yielded);
    }
    boolean reserveMicrophone(String selected){
        if(ui.micWorkers.acquire(selected))return true;
        link.releaseGroup();finishTransmission();
        if(ui.session==this){
            String message="Microphone busy · Choose another input in Sound";
            ui.event(message,false);
            ui.status(message);
        }
        return false;
    }
    boolean canFinishVoice(){return active&&online&&!playback.missing&&!routePaused()&&hold.canDrain();}
    synchronized void finishTransmission(){
        hold.stop();
        // Publish the new input boundary before another source sees idle.
        // An event queued before or during this hold cannot start a second call.
        invalidatePresses();
        capture=null;
        transmitting=false;
    }
    // A driver can stop returning from read or stop even after available()
    // reported a whole frame. Keep the network release independent of that driver.
    private final class Capture {
        final long pressSleep;
        final java.util.function.LongSupplier sleep;
        final String microphone;
        final java.util.concurrent.atomic.AtomicInteger remaining=new java.util.concurrent.atomic.AtomicInteger(2);
        Capture(long pressSleep,java.util.function.LongSupplier sleep,String microphone){
            this.pressSleep=pressSleep;this.sleep=sleep;this.microphone=microphone;
        }
        // Either the watchdog or capture thread can be stuck in line.close().
        void returned(){
            if(remaining.decrementAndGet()==0)ui.micWorkers.release(microphone);
        }
        // The capture thread can wake before the route monitor. Check the
        // original physical press even when the mic and interface stayed open.
        private volatile boolean woke;
        boolean awake(){
            // Native clock rounding can shift the next sample back one tick.
            if(!woke&&LiveWindow.woke(pressSleep,sleep.getAsLong()))woke=true;
            return !woke;
        }
        final AtomicBoolean retired=new AtomicBoolean();
        final RadioSignal meter=new RadioSignal();
        long firstPacket;
        volatile boolean yielded,voiceStarted,drainingP25;
        void yieldToCaller(){
            if(yielded)return;
            yielded=true;
            if(Thread.currentThread()!=timer)timer.interrupt();
        }
        volatile long deadline=nextDeadline();
        final AtomicReference<TargetDataLine> input=new AtomicReference<>();
        long nextDeadline(){return System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(MicGuard.TIMEOUT_MS);}
        final Thread timer=Thread.ofVirtual().unstarted(this::watch);
        boolean startupInterrupted(){
            if(!retired.get()&&!link.transmitting()&&link.reservationLost())yieldToCaller();
            return yielded;
        }
        void watch(){
            long releaseDeadline=0;
            try{
                while(!retired.get()&&!startupInterrupted()){
                    // A driver can still be inside open/read/stop when Windows
                    // wakes. Do not wait for that driver or the route monitor
                    // to cancel a pre-sleep hold and its buffered tail.
                    if(!awake()){
                        if(finish("Listening"))closeInput();
                        return;
                    }
                    // A blocked driver cannot observe a lost accessory, a
                    // replaced shortcut or End PTT. Stop cancelled calls even
                    // after first voice. Normal key-up still drains the codec.
                    long now=System.nanoTime();
                    boolean held=hold.live(now);
                    // Allow slow reads and stop() to return on key-up. Once
                    // P25 drain starts, preserve its multi-frame pacing.
                    boolean stuck=false;
                    if(!held&&voiceStarted&&!drainingP25){
                        if(releaseDeadline==0)releaseDeadline=now+TimeUnit.MILLISECONDS.toNanos(75);
                        stuck=now-releaseDeadline>=0&&!drainingP25;
                    }
                    if(!held&&(!voiceStarted||!hold.canDrain()||stuck)){
                        if(finish("Listening"))closeInput();
                        return;
                    }
                    long left=deadline-System.nanoTime();
                    if(left>0){
                        left=Math.min(left,TimeUnit.MILLISECONDS.toNanos(15));
                        TimeUnit.NANOSECONDS.sleep(left);continue;
                    }
                    if(finish("TX • Microphone timed out · Press again"))closeInput();
                    return;
                }
            }catch(InterruptedException stopped){/* Worker completed or the caller took the channel. */}
            finally{
                try{if(yielded&&finish("Listening"))closeInput();}
                finally{returned();}
            }
        }
        void closeInput(){
            var line=input.getAndSet(null);
            if(line!=null)try{line.close();}catch(RuntimeException ignored){}
        }
        boolean live(){
            return !retired.get()&&!startupInterrupted()&&active&&online&&!routePaused()&&!playback.missing&&awake()&&hold.live(System.nanoTime());
        }
        boolean drain(){return !yielded&&!retired.get()&&canFinishVoice()&&awake();}
        boolean finish(String result){
            if(!retired.compareAndSet(false,true))return false;
            if(Thread.currentThread()!=timer)timer.interrupt();
            hold.stop();
            try{link.endCall();}catch(IOException|RuntimeException e){result="TX • "+message(e);}
            finally{link.releaseGroup();finishTransmission();}
            String text=result;
            post(()->{
                if(!yielded&&text.startsWith("TX • "))ui.event(text,false);
                if(yielded||!speaker.isEmpty()){
                    if(yielded&&online&&!transmitting&&speaker.isEmpty()&&!routePaused()&&!playbackPaused()
                            &&OPENING_MIC.equals(ui.state.getText()))ui.status("Listening");
                    ui.desk.refresh();return;
                }
                if(online&&!transmitting)ui.status(text);
            });
            return true;
        }
    }
    void captureReserved(int limit,int db,ReadyCue cue,Callable<TargetDataLine> source,Callable<MicGuard> guardFactory,
                 long pressSleep,java.util.function.LongSupplier sleep,String microphone){
        var run=beginCapture(pressSleep,sleep,microphone);
        if(run!=null)captureReserved(limit,db,cue,source,guardFactory,run);
    }
    private void captureReserved(int limit,int db,ReadyCue cue,Callable<TargetDataLine> source,Callable<MicGuard> guardFactory,
                 Capture run){
        String result="Listening";
        Press gate=new Press(link,run::live,limit);
        try{run.timer.start();}
        catch(RuntimeException|Error failure){
            ui.micWorkers.release(run.microphone);
            run.finish("TX • Microphone timer unavailable");
            throw failure;
        }
        // SpeechFilter snapshots the current worker’s gain when the encoder is created.
        try(var guard=guardFactory.call();var trim=new PcmFilter.Trim(db,MicCalibration.profile(ui.prefs,db));var encoder=new Encoder(link)){
            if(!run.live())return;
            var mic=source.call();
            // EchoLink groups four 20 ms inputs into one GSM datagram. Keep
            // receiving until the entire first packet is ready to submit.
            int frameBytes=link.interval()*32;
            int firstBytes=link.el==null?frameBytes:4*frameBytes;
            try{if(run.live())mic.open(IN,Math.max(frameBytes*3,firstBytes*2));}
            finally{run.input.set(mic);}
            if(!run.live())return;
            mic.start();
            byte[] bytes=new byte[firstBytes];
            short[] samples=new short[frameBytes/2];
            var pcm=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            // Press runs this under the radio lock, where the watchdog cannot
            // end a stale hold. Check sleep last, after sampling microphone age.
            Press.Check beforeWrite=()->{
                guard.checkTime();
                if(!run.awake())throw new IOException("PC resumed · Press again");
            };
            captureLoop:while(run.live()&&gate.count<gate.limit){
                int length=run.voiceStarted?frameBytes:firstBytes;
                if(!guard.read(mic,bytes,0,length,frameBytes,gate.live))break;
                run.deadline=run.nextDeadline();
                pcm.rewind();
                for(int offset=0;offset<length;offset+=frameBytes){
                    pcm.get(samples);
                    run.meter.sample(samples,0,samples.length);
                    if(run.voiceStarted)cue.clean(samples);
                    if(!gate.put(encoder.encode(samples),gate.count==0?guard::verify:guard::beforeSend,beforeWrite))break captureLoop;
                }
                guard.sent();
                if(!run.voiceStarted){
                    long firstPacket=System.nanoTime();
                    run.firstPacket=firstPacket;
                    run.voiceStarted=true;
                    ui.lastTiming="Last PTT to first packet    "+(firstPacket-began)/1_000_000+" ms";
                    post(()->{
                        if(capture!=run||run.retired.get())return;
                        ui.status("Transmitting");
                        if(!link.parrot&&link.tg!=Destination.M17_ECHO)ui.contacts.suggest(latest,receivedAt);
                    });
                    if(cue.style!=ReadyCue.Style.NONE&&run.live()){
                        short[] tone=cue.sound(false,false),out=new short[tone.length/2];
                        for(int i=0;i<out.length;i++)out[i]=tone[i*2];
                        playback.cue(pcm(out,ui.volume),run::live);
                    }
                }
            }
            if(run.voiceStarted&&run.drain()){guard.beginTail();guard.verify();}
            if(!run.retired.get())mic.stop();
            if(run.voiceStarted&&run.drain()&&link.transmitting()){
                guard.verify();
                run.drainingP25=link.p25!=null;
                java.util.function.BooleanSupplier fresh=()->guard.current()&&run.drain();
                if(link.p25!=null)link.p25.drain(encoder.imbe,gate.count,()->run.drain()&&guard.canPad(),fresh);
                else gate.tail(encoder.encode(new short[samples.length]),guard::verify,fresh);
            }
        }catch(Exception|LinkageError e){result="TX • "+message(e);}
        finally{
            try{run.finish(result);run.closeInput();}
            finally{run.returned();}
        }
    }
    static final class Encoder implements AutoCloseable {
        long ptr;
        Imbe imbe;
        YsfVoice dn;
        Codec2 m17;
        PcmFilter iax;
        Encoder(Master m){
            if(m.iax!=null)iax=new PcmFilter();
            else if(m.p25!=null)imbe=new Imbe(true);
            else if(m.ysf!=null||m.nxdn!=null)dn=new YsfVoice(true,m.nxdn!=null);
            else if(m.m17!=null)m17=new Codec2(true,true);
            else if(m.el==null){ptr=Parrot.create(m.star!=null);if(ptr==0)throw new IllegalStateException("Encoder unavailable");}
        }
        byte[] encode(short[] s){
            if(iax!=null)return IaxLink.pack(iax.microphone(s));
            if(imbe!=null)return imbe.microphone(s);
            if(dn!=null)return dn.microphone(s);
            if(m17!=null)return m17.microphone(s);
            return ptr!=0?Parrot.encode(ptr,s):EchoLink.pack(s);
        }
        public void close(){
            if(ptr!=0)Parrot.free(ptr);
            if(imbe!=null)imbe.close();
            if(m17!=null)m17.close();
            if(dn!=null)dn.close();
            if(iax!=null)iax.close();
        }
    }
}
