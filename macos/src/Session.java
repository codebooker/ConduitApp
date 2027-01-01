package local.relay.voice;

import java.io.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.sound.sampled.*;
import javax.swing.SwingUtilities;

final class Session implements Master.Listener {
    static final AudioFormat OUT=new AudioFormat(8000,16,1,true,false),IN=new AudioFormat(16000,16,1,true,false);
    final Conduit ui;
    final boolean listen;
    final SessionDns dns=new SessionDns();
    // The packet queues retain this token, never the session or the UI.
    static final class PlaybackEpoch implements java.util.function.BooleanSupplier {
        private final java.util.function.LongSupplier clock;
        private final long suspended;
        private volatile boolean valid=true;
        PlaybackEpoch(java.util.function.LongSupplier clock){
            this.clock=clock;
            suspended=clock.getAsLong();
        }
        public boolean getAsBoolean(){
            // Expiry may run before any new datagram or route update.
            if(valid&&MacPath.woke(suspended,clock.getAsLong()))valid=false;
            return valid;
        }
    }
    private volatile PlaybackEpoch playbackEpoch;
    private final Object epochLock=new Object();
    @Override public PlaybackEpoch radioPlaybackGuard(){
        var epoch=playbackEpoch;
        if(epoch!=null&&epoch.getAsBoolean())return epoch;
        synchronized(epochLock){
            if(playbackEpoch==null||!playbackEpoch.getAsBoolean())playbackEpoch=new PlaybackEpoch(suspendClock);
            return playbackEpoch;
        }
    }
    record Arrival(long millis,long suspended,long ready){
        Arrival(long millis,long suspended){this(millis,suspended,millis);}
        // Master.now uses the same monotonic clock as startup buffering.
        // Decoder contention and time awaiting repairs are already spent.
        long nanos(){return TimeUnit.MILLISECONDS.toNanos(millis);}
        boolean current(long now,long sleep){
            long asleep=sleep-suspended;
            return asleep>=-1 && !EchoPeer.stale(now+Math.max(0,asleep),millis);
        }
    }
    record Block(long id,short[] samples,long queuedAt,int targetMs,PlaybackEpoch epoch,Arrival arrival){
        Block(long id,short[] samples,long queuedAt,int targetMs,PlaybackEpoch epoch){
            this(id,samples,queuedAt,targetMs,epoch,new Arrival(queuedAt/1_000_000L,sleepMillis()));
        }
    }
    private volatile long muteChanges;
    void muteChanged(boolean muted){
        muteChanges++;
        synchronized(epochLock){
            if(playbackEpoch!=null)playbackEpoch.valid=false;
            playbackEpoch=null;
        }
        queue.clear();
        if(muted)playback.flush();
    }
    // Recheck after a driver stall even if the user already unmuted.
    private boolean audible(Block b){
        return !silent&&!ui.desk.muted&&b.epoch==playbackEpoch&&b.epoch.getAsBoolean()&&current(b.arrival);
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
    long waitNanos(Block b,long now){
        if(!active||blocksPlayback()||b.id<=skippedThrough||b.id!=stream||speaker.isEmpty())return 0;
        // P25 control verification holds a burst. Age the speech from the
        // socket read, but the startup cushion from release to the decoder.
        long ready=b.queuedAt+TimeUnit.MILLISECONDS.toNanos(b.arrival.ready-b.arrival.millis);
        return Math.max(0,b.targetMs*1_000_000L-(now-ready));
    }
    volatile long stream,skippedThrough;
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
    int retryAttempt;
    boolean initialRouteRetry;
    boolean retryDisplacedLogin(){
        if(manual||wasOnline||retryAttempt!=0||link==null)return false;
        // EchoLink checks its own directory path, not the reflector/DMR
        // setup path. Only a confirmed change qualifies for a fresh lookup.
        if(link.el!=null)return link.el.currentNetwork instanceof MacPath.Dial dial&&dial.changedDefault();
        return link.displacedLogin&&link.setupPath instanceof MacPath.Dial dial&&dial.changedDefault();
    }
    void prepareRetry(Session old,int attempt){
        retryAttempt=attempt;
        initialRouteRetry=old.retryDisplacedLogin();
        returning=old.returning;
        // Preserve station identity, proxy preference and unresolved logout
        // only for an automatic retry of the same validated station.
        if(link.el!=null)link.recoverFrom(old.link);
    }
    volatile long onlineAt;
    // Directory logout, speaker teardown and Swing dispatch can outlast the
    // stability threshold. Only count time up to the first end-of-media signal.
    private final AtomicLong endedAt=new AtomicLong(Long.MAX_VALUE);
    public void echoMediaEnded(){
        // The peer lock is held. Leave all audio and UI work to echoProgress.
        endedAt.compareAndSet(Long.MAX_VALUE,Master.now());
        online=false;
    }
    boolean signingOut(){
        return link!=null&&link.el!=null&&link.el.stage==EchoLink.Stage.ENDING;
    }
    public void echoProgress(){
        if(!active||!signingOut())return;
        echoMediaEnded();
        hold.stop();
        post(()->{
            if(active&&ui.recovery==null&&signingOut())ui.status(EchoLink.Stage.ENDING.label);
        });
    }
    int nextRetry(long now){
        if(!wasOnline){
            if(initialRouteRetry)return 0;
            if(retryAttempt==0)return retryDisplacedLogin()?1:0;
        }
        if(wasOnline&&Math.min(now,endedAt.get())-onlineAt>=30_000)return 1;
        return retryAttempt<3?retryAttempt+1:0;
    }
    volatile String reason="Disconnected";
    String station="";volatile String speaker="";
    volatile long receivedAt;
    final QuickTune.Mode mode;
    Journal.Entry latest;
    volatile Journal.Entry live;
    final boolean silent;
    long decoder;
    Imbe imbe;
    YsfVoice dn;
    Codec2 m17;
    volatile int switching;
    int switchFrom;
    RadioFace.Notice returning;
    Session replacement;
    Session(Conduit ui,boolean listen){this(ui,listen,ui.station.current);}
    Session(Conduit ui,boolean listen,QuickTune.Mode mode){this(ui,listen,mode,Session::sleepMillis);}
    private final java.util.function.LongSupplier suspendClock;
    Session(Conduit ui,boolean listen,QuickTune.Mode mode,java.util.function.LongSupplier clock){
        this(ui,listen,mode,clock,()->Master.now()+sleepMillis());
    }
    private final java.util.function.LongSupplier micClock;
    Session(Conduit ui,boolean listen,QuickTune.Mode mode,java.util.function.LongSupplier clock,java.util.function.LongSupplier micClock){
        this(ui,listen,mode,clock,micClock,Master::now);
    }
    private final java.util.function.LongSupplier playoutClock;
    Session(Conduit ui,boolean listen,QuickTune.Mode mode,java.util.function.LongSupplier clock,
            java.util.function.LongSupplier micClock,java.util.function.LongSupplier playoutClock){
        this.playoutClock=playoutClock;
        this.micClock=micClock;
        suspendClock=clock;
        this.ui=ui;playback=new SessionOutput(ui.radioOutput,this::outputChanged,ui.speakerSlots);this.mode=mode;this.listen=listen;silent=ui.radio.companion.isSelected();}
    static native long sleepMillis();
    public long setupTimeMs(){return Master.now()+suspendedMs();}
    public long suspendedMs(){return suspendClock.getAsLong();}
    public boolean listenOnly(){return listen;}
    public SessionDns sessionDns(){return dns;}
    void post(Runnable r){SwingUtilities.invokeLater(()->{if(ui.session==this)r.run();});}
    public void online(){
        if(!active)return;
        int requested=switching;
        if(requested!=0&&!link.receivingOn(requested))return;
        if(!link.listenOnly&&!silent)checkPath();
        if(!wasOnline)onlineAt=Master.now();
        wasOnline=true;
        post(()->{
            if(!active||requested!=switching||link.cancelled||endedAt.get()!=Long.MAX_VALUE)return;
            if(requested!=0){
                if(!link.receivingOn(requested))return;
                ui.selectDestination(requested,mode);ui.station.save();
                switching=0;ui.detail.setText(link.call+" · "+link.target());
            }
            returning=null;online=true;
            ui.event(requested!=0?"Switched":retryAttempt>0?"Reconnected":"Connected",true);ui.status("Listening");
        });
    }
    void clearForSwitch(){
        online=false;retunes++;hold.stop();
        synchronized(this){end();skippedThrough=stream;queue.clear();}
        latest=null;ui.lastAudio=null;ui.replayAudio.stop();
        playback.flush();
    }
    void cancelSwitch(){
        if(replacement!=null){replacement.link.discardUnstarted();replacement=null;}
        switching=0;
    }
    public void failed(String s){
        long now=Master.now();
        endedAt.compareAndSet(Long.MAX_VALUE,now);
        reason=AslPortal.waitNotice(s,now);
        online=false;hold.stop();
    }
    public void stats(String s){post(()->{ui.detail.setToolTipText(s);ui.detail.setText(s.length()>78?s.substring(0,75)+"…":s);});}
    public synchronized void station(String s){station=s==null?"":s;}
    void stop(){hold.stop();active=false;online=false;link.disconnect();}
    static String message(Throwable e){return e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();}
    final MacPath path=new MacPath();
    private void checkPath(){
        if(path.check(link,hold))post(()->ui.desk.refresh());
    }
    // A stalled interface check must not delay playout or depend on it.
    private void monitorPath(){
        try{
            while(active&&link.isAlive()){
                // Listeners only need a status update. Keep their probes off
                // the network reader and sample less often than a PTT session.
                Thread.sleep(link.listenOnly||silent?3000:750);
                if(active&&wasOnline&&link.isAlive())checkPath();
            }
        }catch(InterruptedException stopped){Thread.currentThread().interrupt();}
    }
    // A disconnected line can still claim isOpen until the next write.
    // Check only pinned outputs. Never block a playout or path check on Core Audio.
    private final class SpeakerWatch {
        Future<Boolean> pending;
        String name;
        long generation,started;
        boolean missed;
        void check(long now) throws InterruptedException {
            String selected=ui.speaker;
            if(!active||!online||selected==null||playback.missing||
                !selected.equals(name)||generation!=playback.generation){
                if(pending!=null)pending.cancel(true);
                pending=null;
                missed=false;
                name=selected;
                generation=playback.generation;
                started=now;
                return;
            }
            long age=now-started;
            if(pending!=null){
                if(age>=600_000_000L){
                    pending.cancel(true);
                    missed=false;
                }else if(!pending.isDone())return;
                else try{
                    boolean absent=!pending.get();
                    if(absent&&missed&&active&&online&&selected.equals(ui.speaker)
                        &&generation==playback.generation)playback.removed();
                    missed=absent;
                }catch(ExecutionException|CancellationException failure){missed=false;}
                pending=null;
            }
            if(age<750_000_000L)return;
            started=now;
            try{pending=Conduit.discovery.submit(()->ui.speakerPresent.test(selected));}
            catch(RejectedExecutionException busy){missed=false;}
        }
    }
    private void outputChanged(){
        boolean missing=playback.missing;
        if(missing)hold.stop();
        post(()->{
            if(!active)return;
            ui.event(missing?"Speaker unavailable · retrying":"Speaker restored",false);
            ui.desk.refresh();
        });
    }
    void start(){
        Thread.ofPlatform().daemon().start(()->{
            Thread monitor=null;
            try(playback){
                if(!silent)playback.openForSession(listen||retryAttempt>0,System.nanoTime());
                if(!active){link.discardUnstarted();return;}
                beginPlayout();
                link.setDaemon(true);
                link.setUncaughtExceptionHandler((t,e)->failed(message(e)));
                link.start();
                monitor=Thread.ofPlatform().daemon().name("Conduit path monitor").start(this::monitorPath);
                var speakers=new SpeakerWatch();
                long lastWritten=-1;
                PlaybackEpoch lastOutput=null;
                while(active&&link.isAlive()){
                    if(!silent){
                        boolean missing=playback.missing;
                        speakers.check(System.nanoTime());
                        boolean ready=playback.ready(System.nanoTime());
                        if(!ready||missing){
                            // Discard accumulated speech instead of replaying it late.
                            clearOutput();lastWritten=-1;
                            if(ready)outputChanged();
                            if(!ready){Thread.sleep(100);continue;}
                        }
                    }
                    Block block=nextBlock();
                    if(block==null||blocksPlayback()||block.id<=skippedThrough)continue;
                    if(!audible(block)){lastWritten=-1;continue;}
                    boolean continuing=lastWritten==block.id&&lastOutput==block.epoch;
                    lastOutput=block.epoch;
                    if(!continuing){
                        long wait;
                        while(audible(block)&&(wait=waitNanos(block,System.nanoTime()))>0)
                            TimeUnit.NANOSECONDS.sleep(Math.min(wait,5_000_000L));
                        if(!active||blocksPlayback()||block.id<=skippedThrough||!link.isAlive())continue;
                    }
                    if(!audible(block)){lastWritten=-1;continue;}
                    byte[] data=ui.voiceOutput(block.samples);
                    boolean played=playback.write(data,continuing,signal,
                        ()->active&&link.isAlive()&&!blocksPlayback()&&block.id>skippedThrough&&audible(block));
                    lastWritten=played?block.id:-1;
                }
            }catch(Exception|LinkageError e){
                reason=message(e);
                if(link.getState()==Thread.State.NEW)link.discardUnstarted();
            }finally{
                if(monitor!=null)monitor.interrupt();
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
    @Override public void iaxAudio(byte[] data,byte[] repairs,int valid,boolean gap,long arrived){
        if(valid<=0||valid>160)return;
        receive(0,data,gap?PCM_GAP:repairs==null?0:PCM_MIXED,repairs,valid,
                new Arrival(arrived==Long.MIN_VALUE?playoutClock.getAsLong():arrived,suspendedMs()));
    }
    public void mixedAudio(byte[] data,byte[] repairs){receive(0,data,PCM_MIXED,repairs,160);}
    public void partialAudio(byte[] data,byte[] repairs,int valid){
        if(valid>0&&valid<=160)receive(0,data,PCM_MIXED,repairs,valid);
    }
    public void audio(int id,byte[] data,int skipped){receive(id,data,skipped,null,0);}
    long beforeCounts,beforeFill,beforeUnderruns;
    int beforeDrops,beforeRecovered;
    void startStats(){
        beforeCounts=signal.snapshot();beforeFill=signal.filledMs();beforeUnderruns=signal.underruns;beforeDrops=drops;beforeRecovered=recovered;
    }
    boolean packetCounts(){return link.iax==null&&link.nxdn==null;}
    String lastStats(int duration){
        long delta=signal.snapshot()-beforeCounts;
        String loss=packetCounts()&&delta!=0?RadioSignal.loss(delta)+" loss":"Loss unavailable";
        return mode.label+"   ·   "+duration+" s   ·   "+loss+"   ·   "+
            (recovered>beforeRecovered?(recovered-beforeRecovered)+" recovered   ·   ":"")+(signal.filledMs()-beforeFill)+" ms filled   ·   "+
            "Underruns "+(signal.underruns-beforeUnderruns)+"   ·   Drops "+(drops-beforeDrops);
    }
    // Hold encoded successors behind a missing packet only until playout
    // reaches it. Never feed a stateful decoder out of order or delay playback.
    private record Pending(byte[] data,int skipped,PlaybackEpoch epoch,Arrival receipt){}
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
    private synchronized void clearOutput(){finishPending();queue.clear();}
    private boolean queueBoundary(PlaybackEpoch epoch,Arrival receipt){
        if(stream<=skippedThrough||ui.desk.muted||epoch!=playbackEpoch)return false;
        var slot=new Block(stream,new short[0],receipt.nanos(),startupMs,epoch,receipt);
        if(!queue.offer(slot))return false;
        boundary=slot;
        return true;
    }
    private void finishPending(){decodePending(true);}
    private boolean current(Arrival receipt){
        return receipt.current(playoutClock.getAsLong(),suspendedMs());
    }
    private void decodePending(boolean all){
        if(boundary==null)return;
        queue.remove(boundary);
        boundary=null;
        while(!pending.isEmpty()){
            Pending p=pending.removeFirst();
            // A worker stall can expire the repair and only some successors.
            if(current(p.receipt))decode(p.data,p.skipped,null,0,p.epoch,p.receipt);
            else drops++;
            // The next missing burst still has its own playout deadline.
            Pending next=pending.peekFirst();
            if(!all&&next!=null&&next.data.length==0&&queueBoundary(next.epoch,next.receipt))break;
        }
    }
    @Override public synchronized void repairVoice(byte[] marker,byte[] voice){
        if(boundary==null||!active||stream<=skippedThrough||marker==null||marker.length!=0||
                voice==null||voice.length!=(link.m17!=null?(high?16:8):link.ysf!=null?245:27)||
                boundary.epoch!=radioPlaybackGuard())return;
        // The receiver issues each marker once and expires it after 300 ms.
        int n=pending.size();
        for(int i=0;i<n;i++){
            Pending p=pending.removeFirst();
            if(p.data==marker&&current(p.receipt)){
                p=new Pending(voice.clone(),0,p.epoch,p.receipt);
                recovered++;
            }
            pending.addLast(p);
        }
    }
    @Override public void p25Audio(int id,byte[] data,long arrived){
        p25Audio(id,data,arrived,arrived);
    }
    @Override public void p25Audio(int id,byte[] data,long arrived,long ready){
        receive(id,data,0,null,0,new Arrival(arrived,suspendedMs(),ready));
    }
    @Override public void dmrAudio(int id,byte[] data,int skipped,long arrived){
        receive(id,data,skipped,null,0,new Arrival(arrived==Long.MIN_VALUE?playoutClock.getAsLong():arrived,suspendedMs()));
    }
    @Override public void reflectorAudio(byte[] data,int skipped,long arrived){
        reflectorAudio(0,data,skipped,arrived);
    }
    @Override public void reflectorAudio(int source,byte[] data,int skipped,long arrived){
        receive(source,data,skipped,null,0,new Arrival(arrived==Long.MIN_VALUE?playoutClock.getAsLong():arrived,suspendedMs()));
    }
    @Override public void echoAudio(byte[] data,int skipped,long arrived){
        receive(0,data,skipped,null,0,new Arrival(arrived==Long.MIN_VALUE?playoutClock.getAsLong():arrived,suspendedMs()));
    }
    void receive(int id,byte[] data,int skipped,byte[] repairs,int valid){
        receive(id,data,skipped,repairs,valid,new Arrival(playoutClock.getAsLong(),suspendedMs()));
    }
    private synchronized void receive(int id,byte[] data,int skipped,byte[] repairs,int valid,Arrival arrival){
        if(data==null){end();return;}
        if(!active||switching!=0&&!link.receivingOn(switching))return;
        // Recheck after acquiring the monitor, before opening a caller,
        // stopping replay or adding expired audio to the journal.
        if(!current(arrival)){drops++;return;}
        if(transmitting){
            var run=capture;
            if(run==null||link.transmitting()||!link.channelBusy(0)||data.length==0||skipped==PCM_GAP)return;
            // May be called under the network lock. Wake the watchdog to
            // release our reservation without waiting on the audio driver.
            run.yieldToCaller();
        }
        var epoch=radioPlaybackGuard();
        boolean pcm=link.iax!=null||link.el!=null;
        if(speaker.isEmpty())startStats();
        if(!pcm||skipped>=0)signal.accept(link.p25!=null||skipped==DMR_GAP,data.length==0,skipped);
        if(boundary!=null&&(pending.size()>=4||boundary.epoch!=epoch||
                skipped>0&&link.m17==null&&link.ysf==null))finishPending();
        if(pending!=null&&sampleCount>0&&data.length==0&&boundary==null&&
                (link.m17!=null||link.ysf!=null||skipped==DMR_GAP))queueBoundary(epoch,arrival);
        if(boundary!=null){
            pending.addLast(new Pending(data.length==0?data:data.clone(),skipped,epoch,arrival));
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
                ui.radio.heard(entry);ui.desk.face.begin(ui.radio.resolve(entry));ui.status("Receiving  ·  "+ui.radio.display(entry));
                ui.desk.updateLog();
            });
        }
        decode(data,skipped,repairs,valid,epoch,arrival);
    }
    private void decode(byte[] data,int skipped,byte[] repairs,int valid,PlaybackEpoch epoch,Arrival arrival){
        if(data.length==0){
            int size=link.p25!=null?160:link.ysf!=null?800:link.m17!=null?320:skipped==DMR_GAP?480:0;
            if(size>0)offer(new short[size],true,0,epoch,arrival);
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
                high=data.length==16;
                boolean lighter=ui.prefs.getBoolean("lighterRx",false);
                m17=new Codec2(high,false,lighter);
                leveling=new ReceiveLevel(lighter,high);
            }
            samples=m17.decodeRaw(data);
        }else{
            boolean star=link.star!=null;
            if(data.length!=(star?9:27))return;
            if(decoder==0)decoder=star?Main.starDecoder():Main.newDecoder();
            samples=star?Main.starFrame(decoder,data):Main.chunk(decoder,data);
        }
        if(samples==null)return;
        if(repairs!=null){enqueue(mixed(signal,leveling,samples,repairs,ui.leveling,valid),epoch,arrival);return;}
        if(sampleCount>0&&link.iax==null&&link.el==null&&link.ysf==null&&link.m17==null&&link.p25==null&&samples.length>0)
            for(int i=0;i<Math.min(960/samples.length,skipped);i++)offer(new short[samples.length],true,0,epoch,arrival);
        offer(samples,skipped==PCM_GAP,link.m17==null?0:Codec2.voiceMask(data),epoch,arrival);
    }
    boolean high;
    int sampleCount;
    ReceiveLevel leveling=new ReceiveLevel();
    static short[] measure(RadioSignal meter,ReceiveLevel leveling,short[] raw,boolean enabled,boolean fill){
        return measure(meter,leveling,raw,enabled,fill,0);
    }
    static short[] measure(RadioSignal meter,ReceiveLevel leveling,short[] raw,boolean enabled,boolean fill,int voiceMask){
        return measure(meter,leveling,raw,raw,enabled,fill,voiceMask);
    }
    private static short[] measure(RadioSignal meter,ReceiveLevel leveling,short[] raw,short[] pcm,
                                   boolean enabled,boolean fill,int voiceMask){
        if(fill){
            meter.filled(raw.length);
            if(enabled){var out=new short[raw.length];leveling.concealInto(raw,out,0,raw.length);return out;}
            return raw;
        }
        short[] output=enabled?leveling.apply(pcm,voiceMask):pcm;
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
        // Keep the unmodified decoder samples for the RX meter. Only
        // playback and replay should see peak softening and the gap join.
        short[] m17(short[] raw,boolean fill,boolean high){
            if(fill){
                if(ready&&!Incoming.Playback.extendPitch(tail,raw)){
                    int last=tail[159];
                    for(int i=0;i<24;i++)raw[i]=(short)(last*(23-i)/23);
                }
                ready=false;
                fading=true;
                return raw;
            }
            short[] pcm=high&&!fading?raw:raw.clone();
            if(!high)Codec2.softenPeaks(pcm);
            if(fading)for(int i=0;i<24;i++)pcm[i]=(short)(pcm[i]*i/24);
            fading=false;
            apply(pcm,false);
            return pcm;
        }
        void apply(short[] pcm,boolean fill){
            if(fill){
                if(ready&&pcm.length>=160)Incoming.Playback.extendPitch(tail,pcm);
                ready=false;
            }else{
                ready=pcm.length>=160;
                if(ready)System.arraycopy(pcm,pcm.length-160,tail,0,160);
            }
        }
        void clear(){ready=fading=false;Arrays.fill(tail,(short)0);}
    }
    final VoiceTail tail=new VoiceTail();
    private PlaybackEpoch tailEpoch;
    void offer(short[] raw,boolean fill){offer(raw,fill,0,radioPlaybackGuard());}
    void offer(short[] raw,boolean fill,int voiceMask,PlaybackEpoch epoch){
        offer(raw,fill,voiceMask,epoch,new Arrival(playoutClock.getAsLong(),suspendedMs()));
    }
    private void offer(short[] raw,boolean fill,int voiceMask,PlaybackEpoch epoch,Arrival arrival){
        // A missing first frame after Unmute must not repeat muted speech.
        if(tailEpoch!=epoch){
            tail.clear();
            if(imbe!=null)imbe.finishSpeaker(); // Discard the old output interval.
            lastP25=null;
            tailEpoch=epoch;
        }
        short[] pcm=raw;
        if(link.m17!=null)pcm=tail.m17(raw,fill,high);
        else if(link.iax==null)tail.apply(raw,fill);
        boolean enabled=ui.leveling;
        short[] output=measure(signal,leveling,raw,pcm,enabled,fill,voiceMask);
        // Match leveled playback across modes (half-rate and D-STAR -0.2 dB, P25 -0.5 dB).
        // Only trim the playback/recording copy, including concealed frames.
        if(enabled)switch(mode){
            case P25 -> {
                for(int i=0;i<output.length;i++)output[i]=(short)Math.round(output[i]*0.94406088);
            }
            case BRANDMEISTER,TGIF,FREE,SYSTEM_X,ADN,NXDN,YSF,DSTAR -> {
                for(int i=0;i<output.length;i++)output[i]=(short)Math.round(output[i]*0.97723722);
            }
            default -> {}
        }
        enqueue(output,epoch,arrival);
    }
    private Block lastP25;
    private void finishSpeaker(){
        Block last=lastP25;
        lastP25=null;
        if(imbe==null||last==null||last.id!=stream||stream<=skippedThrough||silent||last.epoch!=playbackEpoch)return;
        short[] rest=imbe.finishSpeaker();
        if(rest!=null)queue.offer(new Block(stream,rest,last.queuedAt,startupMs,last.epoch,last.arrival));
    }
    void enqueue(short[] samples,PlaybackEpoch epoch,Arrival arrival){
        if(clip.size()<8000*2*180){var bytes=pcm(samples,100);clip.write(bytes,0,Math.min(bytes.length,8000*2*180-clip.size()));}
        int prior=sampleCount;
        sampleCount+=samples.length;
        // Keep the call clock even when its first packet arrives while muted.
        long now=arrival.nanos();
        if(prior==0){
            firstQueued=now;lateMs=0;
            if(startupMs==0)startupMs=baseMs();
        }
        long deficit=(now-firstQueued)/1_000_000L-prior/8;
        lateMs=Math.max(lateMs,(int)Math.min(240,deficit));
        if(stream<=skippedThrough||silent||epoch!=playbackEpoch||!epoch.getAsBoolean()||ui.desk.muted)return;
        if(imbe!=null&&samples.length==160)samples=imbe.speaker(samples,ui.p25Noise);
        Block block=new Block(stream,samples,now,startupMs,epoch,arrival);
        if(imbe!=null)lastP25=block;
        if(!queue.offer(block)){if(queue.poll()!=null)drops++;queue.offer(block);}
    }
    @Override public synchronized boolean pauseP25Decoder(){
        if(speaker.isEmpty())return false;
        tail.clear();
        if(imbe!=null){imbe.close();imbe=null;}
        return true;
    }
    // A button or shortcut targets the audio playing now. The directory
    // and the EDT may both still be displaying the previous caller.
    synchronized void skipCurrent(){skip(live);}
    synchronized void skip(Journal.Entry expected){
        if(expected==null||expected!=live||speaker.isEmpty())return;
        skippedThrough=stream;queue.clear();
        playback.flush();
        ui.desk.refresh();
    }
    void end(){
        finishPending();
        tail.clear();
        finishSpeaker();
        signal.finishAudio();
        leveling=new ReceiveLevel();
        if(decoder!=0){if(link.star!=null)Main.freeStar(decoder);else Main.freeDecoder(decoder);decoder=0;}
        if(imbe!=null){imbe.close();imbe=null;}
        if(dn!=null){dn.close();dn=null;}
        if(m17!=null){m17.close();m17=null;}
        if(!speaker.isEmpty()){
            var entry=live;
            byte[] bytes=clip.toByteArray();clip.reset();
            if(sampleCount>=5760&&!silent&&stream>skippedThrough&&drops==beforeDrops)
                startupMs=nextTarget(baseMs(),startupMs,lateMs,signal.underruns>beforeUnderruns);
            int duration=(sampleCount+7999)/8000;sampleCount=0;
            String report=lastStats(duration);
            speaker=station="";
            post(()->{
                ui.desk.lastReceive.put(mode,report);
                ui.journal.addCall(entry,bytes,duration);
                if(switching==0&&active&&latest==entry){ui.lastAudio=bytes;if(online&&!blocksPlayback()&&speaker.isEmpty())ui.status("Listening");}
            });
        }else station="";
    }
    private volatile long retunes;
    long pressGeneration(){return ui.testTransitions+retunes+muteChanges+path.generation+playback.generation;}
    boolean acceptsPress(long generation){
        return active&&online&&!signingOut()&&!listen&&!silent&&!ui.desk.muted&&!transmitting&&switching==0&&!playback.missing&&!path.paused()&&pressGeneration()==generation;
    }
    // Carry the physical edge through Swing dispatch and reservation. A
    // turn can end during either wait, even with an unchanged route.
    boolean acceptsEdge(long generation,long at){
        long age=ui.buttonAge(at);
        return age>=0&&acceptsPress(generation)&&link!=null&&!link.channelBusy(age);
    }
    int transmitLimit(){return link.parrot||link.tg==Destination.M17_ECHO?10:ui.limit();}
    void talk(TalkHold.Input input){talk(input,()->true);}
    void talk(TalkHold.Input input,java.util.function.BooleanSupplier current){
        talk(input,current,input==TalkHold.Input.MOUSE?MacLifecycle::mouseStamp:null);
    }
    void talk(TalkHold.Input input,java.util.function.BooleanSupplier current,java.util.function.LongSupplier physical){
        if(!active||!online||switching!=0||transmitting||listen||silent||link.listenOnly||ui.session!=this||ui.desk.muted||ui.audioTests.visibleTest()||ui.accessory.onPage()||ui.setupOpen)return;
        long pressSleep=suspendedMs();
        long stamp=physical==null?-1:physical.getAsLong();
        if(physical!=null&&stamp<0)return;
        long generation=pressGeneration();
        if(!acceptsPress(generation))return;
        checkPath();
        if(!acceptsPress(generation))return;
        int limit=transmitLimit();
        if(link.parrot?!link.canBeginEcho():!link.unlockGroup(link.tg,limit,true)||!link.reserve()){
            link.lockGroup();ui.status("Busy or locked • wait for a clear channel");return;
        }
        long now=System.nanoTime();
        if(!hold.startIfCurrent(input,now,limit,()->acceptsPress(generation)&&current.getAsBoolean(),physical,stamp)){
            if(!link.parrot)link.releaseGroup();
            return;
        }
        stopAt=limit;began=now;
        String selected=ui.mic;
        var run=beginCapture(pressSleep,this::suspendedMs,selected);
        if(run==null)return;
        try{
            ui.status("Opening microphone");
            int db=ui.transmitGain.gain();
            var cue=new ReadyCue(input==TalkHold.Input.TID?ReadyCue.Style.NONE:ui.cueStyle());
            Thread.ofPlatform().daemon().start(()->capture(limit,db,cue,
                ()->AudioRoute.line(selected,TargetDataLine.class),run));
        }catch(RuntimeException|Error failure){
            run.finish("Microphone unavailable",false);
            throw failure;
        }
    }
    private volatile Capture capture;
    // The session owns PTT while opening the mic. A header alone is not voice.
    String meterSource(){
        var run=capture;
        if(!transmitting)return "RX";
        return run!=null&&run.voiceStarted&&!run.retired?"TX":"MIC";
    }
    int micLevel(long now){
        var run=capture;
        return run==null||run.retired?0:run.meter.level(now);
    }
    private Capture beginCapture(long pressSleep,java.util.function.LongSupplier sleep,String microphone){
        var run=new Capture(pressSleep,sleep,microphone);
        // Serialize clearing old playback with acceptance of the first burst.
        // Never take the radio lock while holding the session lock.
        synchronized(this){
            if(!link.channelBusy(0)&&!link.reservationLost()){
                finishPending();
                capture=run;
                transmitting=true;
                queue.clear();
                return run;
            }
        }
        run.finish("Listening",false);
        return null;
    }
    private boolean blocksPlayback(){
        var run=capture;
        return transmitting&&(run==null||!run.yielded);
    }
    boolean canFinishVoice(){return active&&online&&!playback.missing&&!path.paused()&&hold.canDrain();}
    // One watchdog per press. A Bluetooth driver can hang even after
    // available() reported a full frame. End the call before closing the line.
    private final class Capture {
        final AtomicReference<TargetDataLine> input=new AtomicReference<>();
        final Thread timer=Thread.ofVirtual().unstarted(this::watch);
        private volatile long deadline=now()+MacMic.LIMIT_MS;
        final RadioSignal meter=new RadioSignal();
        private volatile boolean retired,yielded,voiceStarted,drainingP25;
        void yieldToCaller(){
            if(yielded)return;
            yielded=true;
            if(Thread.currentThread()!=timer)timer.interrupt();
        }
        final long pressSleep;
        final java.util.function.LongSupplier sleep;
        private volatile boolean woke;
        final String microphone;
        private int remaining=2;
        Capture(long pressSleep,java.util.function.LongSupplier sleep,String microphone){
            this.pressSleep=pressSleep;
            this.sleep=sleep;
            this.microphone=microphone;
        }
        // Either thread can own close(). A timed-out press may have
        // released the channel while the device driver is still blocked.
        synchronized void returned(){
            if(--remaining==0)ui.micWorkers.release(microphone);
        }
        // Capture may resume before Swing and the route monitor. Once
        // suspended, this hold cannot send again, even to pad a codec tail.
        boolean awake(){
            if(!woke&&MacPath.woke(pressSleep,sleep.getAsLong()))woke=true;
            return !woke;
        }
        long now(){return Master.now()+sleepMillis();}
        synchronized boolean progress(){
            long at=now();
            if(retired||at>=deadline)return false;
            deadline=at+MacMic.LIMIT_MS;
            return true;
        }
        boolean startupInterrupted(){
            if(!retired&&!link.transmitting()&&link.reservationLost())yieldToCaller();
            return yielded;
        }
        boolean live(){
            return !retired&&!startupInterrupted()&&hold.live(System.nanoTime())&&active&&online&&!playback.missing&&!path.paused()&&awake();
        }
        boolean drain(){return !yielded&&!retired&&canFinishVoice()&&awake();}
        void watch(){
            long releaseDeadline=0;
            try{
                while(!retired&&!startupInterrupted()){
                    // The worker can be inside the audio driver across sleep.
                    // End before closing the device, without a release tail.
                    if(!awake()){
                        if(finish("Listening",false))closeInput();
                        return;
                    }
                    // A blocked native read cannot observe release or a lost
                    // button. Keep checking ownership after the first packet.
                    boolean held=hold.live(System.nanoTime());
                    long at=now(),left=deadline-at;
                    if(!held){
                        // Allow a slow read or stop to finish the last packet.
                        // P25 alone can need another 420 ms of paced silence.
                        if(releaseDeadline==0)releaseDeadline=at+75;
                        if(!hold.canDrain()||!voiceStarted||at>=releaseDeadline&&!drainingP25){
                            if(finish("Listening",false))closeInput();
                            return;
                        }
                    }
                    if(left>0){
                        Thread.sleep(Math.min(15,left));
                        continue;
                    }
                    if(finish(held?"TX • Microphone timed out · Press again":"Listening",true)){
                        closeInput();
                        return;
                    }
                }
            }catch(InterruptedException done){/* Worker finished. */}
            finally{
                try{if(yielded&&finish("Listening",false))closeInput();}
                finally{returned();}
            }
        }
        void closeInput(){
            var mic=input.getAndSet(null);
            if(mic!=null)try{mic.close();}catch(RuntimeException ignored){}
        }
        boolean finish(String result,boolean timeout){
            synchronized(this){
                // A new frame may have arrived while the timer was waking.
                if(retired||timeout&&now()<deadline)return false;
                retired=true;
            }
            if(Thread.currentThread()!=timer)timer.interrupt();
            hold.stop();
            try{link.endCall();}catch(IOException|RuntimeException e){result=message(e);}
            finally{
                link.releaseGroup();
                synchronized(Session.this){transmitting=false;capture=null;}
            }
            String text=result;
            post(()->{
                if(!speaker.isEmpty()){ui.desk.refresh();return;}
                if(online&&!transmitting)ui.status(yielded?"Listening":text);
            });
            return true;
        }
    }
    void capture(int limit,int db,ReadyCue cue,Callable<TargetDataLine> source){
        capture(limit,db,cue,source,suspendedMs(),this::suspendedMs);
    }
    void capture(int limit,int db,ReadyCue cue,Callable<TargetDataLine> source,
                 long pressSleep,java.util.function.LongSupplier sleep){
        capture(limit,db,cue,source,pressSleep,sleep,ui.mic);
    }
    void capture(int limit,int db,ReadyCue cue,Callable<TargetDataLine> source,
                 long pressSleep,java.util.function.LongSupplier sleep,String microphone){
        var run=beginCapture(pressSleep,sleep,microphone);
        if(run!=null)capture(limit,db,cue,source,run);
    }
    private void capture(int limit,int db,ReadyCue cue,Callable<TargetDataLine> source,Capture run){
        String result="Listening";
        String microphone=run.microphone;
        Press gate=new Press(link,run::live,limit);
        if(!ui.micWorkers.acquire(microphone)){
            run.finish("Microphone still busy · Choose another input in Sound",false);
            return;
        }
        try{run.timer.start();}
        catch(RuntimeException|Error failure){
            ui.micWorkers.release(microphone);
            run.finish("Microphone timer unavailable",false);
            throw failure;
        }
        // SpeechFilter snapshots the current worker’s gain when the encoder is created.
        try(var trim=new PcmFilter.Trim(db,MicCalibration.profile(ui.prefs,db));var encoder=new Encoder(link)){
            if(!run.live())return;
            var mic=source.call();
            // If open returns after timeout the worker still owns cleanup.
            int frameBytes=link.interval()*32;
            // Stay in RX arbitration until the first complete GSM packet is ready.
            int firstBytes=link.el==null?frameBytes:4*frameBytes;
            try{if(run.live())mic.open(IN,Math.max(frameBytes*3,firstBytes*2));}
            finally{run.input.set(mic);}
            if(!run.live())return;
            var input=new MacMic(mic,micClock);
            mic.start();
            byte[] frame=new byte[frameBytes];
            byte[] first=firstBytes==frameBytes?frame:new byte[firstBytes];
            short[] samples=new short[frameBytes/2];
            captureLoop:while(run.live()&&gate.count<gate.limit){
                byte[] bytes=run.voiceStarted?frame:first;
                if(!input.read(bytes,gate.live)||!run.progress())break;
                var pcm=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                while(pcm.hasRemaining()){
                    pcm.get(samples);
                    run.meter.sample(samples,0,samples.length);
                    if(run.voiceStarted)cue.clean(samples);
                    if(!input.put(gate,encoder.encode(samples)))break captureLoop;
                }
                if(!run.voiceStarted){
                    run.voiceStarted=true;
                    long firstPacket=System.nanoTime();
                    if(cue.style!=ReadyCue.Style.NONE&&run.live()){
                        short[] tone=cue.sound(false,false),out=new short[tone.length/2];
                        for(int i=0;i<out.length;i++)out[i]=tone[i*2];
                        playback.cue(pcm(out,ui.volume),run::live);
                    }
                    ui.lastTiming="Last PTT to first packet    "+(firstPacket-began)/1_000_000+" ms";
                    post(()->{if(!run.retired&&transmitting)ui.status("Transmitting");if(!link.parrot&&link.tg!=Destination.M17_ECHO)ui.contacts.suggest(latest,receivedAt);});
                }
            }
            if(!run.retired)mic.stop();
            if(run.voiceStarted&&run.drain()&&link.transmitting()&&input.canDrain()){
                if(link.p25!=null){
                    run.drainingP25=true;
                    link.p25.drain(encoder.imbe,gate.count,()->run.drain()&&input.canDrain(),()->input.freshTail()&&run.drain());
                }else gate.tail(encoder.encode(new short[samples.length]),input::verifyTail,()->input.freshTail()&&run.drain());
            }
        }catch(Exception|LinkageError e){result="TX • "+message(e);}
        finally{
            try{run.finish(result,false);run.closeInput();}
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
