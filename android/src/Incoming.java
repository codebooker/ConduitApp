package local.relay.voice;
import java.util.concurrent.*;
import java.util.*;
import android.media.*;
import java.util.function.LongSupplier;
import android.util.Log;

/** One playback job per transmission. Dropping a job discards its entire tail. */
final class Incoming {
    private static long uptimeMs(){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());}
    private static final int BASE_MARGIN=100,MAX_MARGIN=240;
    // Durations reflect the audio delivered to this queue, not wire datagrams.
    // EchoLink and IAX arrive as separate 20 ms PCM blocks.
    enum Timing {
        DMR(60,100),STAR(20,60),P25(20,100),M17(40,100),FUSION(100,120),
        NXDN(80,100),ECHO(20,100),IAX(20,60);
        final int ms,base;
        Timing(int ms,int base){this.ms=ms;this.base=base;}
    }
    private final int[] margins=new int[Timing.values().length];
    // Keep only anonymous timing counters across disconnect, never a Call or audio.
    String lastM17Report;
    String lastYsfReport,previousYsfReport;
    static class Call {
        final int source;
        final RadioSignal signal=new RadioSignal();
        boolean leveling;
        int destination;
        // D-STAR gateways can refresh a stream ID mid-sentence. A changed
        // ID must pass the main-thread station check before direct delivery.
        boolean sameCaller(int from,String name){
            if(station==null)return from==source;
            return station.equals(name)&&(from==source||!m17&&!ysf&&!iax);
        }
        final long began=System.currentTimeMillis();
        final long queuedAt=System.nanoTime();
        volatile String playbackReport;
        volatile int margin=BASE_MARGIN;
        private int delivered;
        private long firstArrivalMs;
        private final long openingAgeMs;
        volatile int lateMs;
        Timing timing(){
            if(iax)return echoLink?Timing.ECHO:Timing.IAX;
            if(p25)return Timing.P25;
            if(m17)return Timing.M17;
            if(ysf)return Timing.FUSION;
            if(nxdn)return Timing.NXDN;
            return station==null?Timing.DMR:Timing.STAR;
        }
        // Count the time covered by decoded audio and bounded gap fills.
        void deliveryElapsedMs(long elapsed){
            long deficit=elapsed-(long)timing().ms*delivered++;
            if(deficit>lateMs)lateMs=(int)Math.min(deficit,MAX_MARGIN);
        }
        int minimumFrames(){return (720+timing().ms-1)/timing().ms;}
        int nextMargin(){
            if(delivered<minimumFrames()||dropped!=0)return margin;
            // Leave another 80 ms for Android scheduling and decode when
            // prior delivery already exceeded the normal startup cushion.
            int base=timing().base;
            int target=lateMs>base?Math.min(MAX_MARGIN,((lateMs+19)/20)*20+80):base;
            return Math.max(target,margin-20);
        }
        boolean m17,high,ysf,p25,iax,nxdn,echoLink;
        boolean conceals(){return !iax||echoLink;}
        boolean packetCounts(){return !nxdn&&(!iax||echoLink);}
        String station;
        VoiceClip recording;
        final List<byte[]> saved=new ArrayList<>();
        // Main thread feeds a single audio worker, also while Pocket owns
        // the session. Evict and insert under the same lock as dequeue.
        private static final int LIMIT=240;
        // Use one live deadline across formats, independent of ring capacity.
        // Arrival times stay in FIFO order even when repair replaces a marker.
        static final int MAX_AGE_MS=EchoPeer.MAX_AUDIO_AGE_MS;
        private final LongSupplier clock;
        private final long[] arrivalMs=new long[LIMIT];
        private int front;
        private long polledAt;
        // Internal tags below the PCM and DMR flags. Keep encoded words
        // unchanged and allocate metadata only after a P25 discontinuity.
        static final int P25_EPOCH=-5;
        private int p25Epoch,polledEpoch;
        private int[] liveEpochs;
        private java.util.BitSet replayResets;
        // A full queue of 20 ms frames replaces its oldest frame every
        // 20 ms. Remember the first eviction until the worker catches up.
        private long evictedAt=-1;
        final ArrayDeque<byte[]> fifo=new ArrayDeque<>(LIMIT);
        volatile int dropped;
        volatile int recovered;
        // poll() and appendVoice() use this same lock. Once a frame leaves
        // the FIFO, its live sound and replay are both final.
        synchronized void repairVoice(byte[] marker,byte[] voice){
            int length=ysf?245:m17?(high?16:8):timing()==Timing.DMR?27:0;
            if(length==0||done||ignored||marker==null||marker.length!=0||
                    voice==null||voice.length!=length)return;
            // Wire order can differ from receive order. Check this marker's
            // own deadline before replacing it in live audio or saved replay.
            int offset=0;
            for(byte[] word:fifo){
                if(word==marker)break;
                offset++;
            }
            int size=fifo.size();
            if(offset==size||EchoPeer.stale(clock.getAsLong(),arrivalMs[(front+offset)%LIMIT]))return;
            for(int i=0;i<size;i++){
                byte[] word=fifo.removeFirst();
                fifo.addLast(word==marker?voice:word);
            }
            int index=saved.lastIndexOf(marker);
            if(index>=0)saved.set(index,voice);
            recovered++;
        }
        synchronized void offer(byte[] data){offer(data,Long.MIN_VALUE);}
        private void offer(byte[] data,long arrived){
            if(fifo.size()==LIMIT){
                if(evictedAt<0)evictedAt=arrivalMs[front];
                discardFront();
            }
            arrivalMs[(front+fifo.size())%LIMIT]=arrived==Long.MIN_VALUE?clock.getAsLong():arrived;
            if(liveEpochs!=null)liveEpochs[(front+fifo.size())%LIMIT]=p25Epoch;
            fifo.addLast(data);
            notifyAll();
        }
        private void discardFront(){
            fifo.removeFirst();
            front=(front+1)%LIMIT;
            dropped++;
        }
        // Once we exceed the live budget, catch up to the startup cushion
        // instead of staying a full buffer behind. Never change saved replay.
        private void catchUp(long now){
            evictedAt=-1;
            while(!fifo.isEmpty()&&now-arrivalMs[front]>margin)discardFront();
        }
        synchronized boolean expiredQueue(){
            if(fifo.isEmpty())return done;
            long now=clock.getAsLong();
            long oldest=evictedAt<0?arrivalMs[front]:evictedAt;
            // At capacity the newest frame already fills the last slot
            // even if the worker wins the race with the next arrival.
            int finalFrame=fifo.size()==LIMIT?timing().ms:0;
            if(now-oldest+finalFrame>=MAX_AGE_MS)catchUp(now);
            return done&&fifo.isEmpty();
        }
        synchronized boolean expiredFrame(){
            long now=clock.getAsLong();
            if(now-polledAt<MAX_AGE_MS)return false;
            dropped++;
            catchUp(now);
            return true;
        }
        synchronized void finish(){
            done=true;
            notifyAll();
        }
        synchronized void stopPlayback(){
            fifo.clear();
            finish();
        }
        synchronized byte[] poll()throws InterruptedException{
            // Voice, end and cancellation all notify. The timeout only
            // checks for route loss when the sender goes silent.
            if(!done&&fifo.isEmpty())wait(250);
            expiredQueue();
            if(fifo.isEmpty())return null;
            evictedAt=-1;
            polledAt=arrivalMs[front];
            if(liveEpochs!=null)polledEpoch=liveEpochs[front];
            front=(front+1)%LIMIT;
            return fifo.removeFirst();
        }
        synchronized boolean drained(){return done&&fifo.isEmpty();}
        volatile boolean ignored,live;
        // Called by the receiver only while this live call owns playback.
        // Completion and cancellation take the same lock before replay
        // can read the saved words or a worker can observe the end.
        boolean appendVoice(byte[] word){return appendVoice(word,0);}
        boolean appendVoice(byte[] word,int skipped){return appendVoice(word,skipped,Long.MIN_VALUE);}
        synchronized boolean appendVoice(byte[] word,int skipped,long arrived){
            // Voice can reach us through the UI queue or the direct
            // feed. Neither path gets a fresh lifetime on admission.
            if(arrived!=Long.MIN_VALUE&&EchoPeer.stale(clock.getAsLong(),arrived))return false;
            if(done||ignored||word==null)return false;
            // Only formats whose receivers synthesize a gap can supply
            // an empty word. A change of codec needs a fresh call.
            int size=iax?320:p25?11:nxdn?196:ysf?245:m17?(high?16:8):station==null?27:9;
            boolean dmrGap=skipped==Master.Listener.DMR_GAP;
            if(dmrGap&&(size!=27||word.length!=0||delivered==0))return false;
            if(skipped==Master.Listener.PCM_MIXED){
                if(!iax||echoLink||!validMixed(word))return false;
                enqueue(word,9000,arrived);
                return true;
            }
            if(word.length!=size&&!(word.length==0&&(p25||ysf||m17||dmrGap)))return false;
            int limit=iax||p25?9000:nxdn?2250:ysf?1800:m17?4500:station==null?3000:9000;
            if(skipped<=P25_EPOCH){
                if(!p25)return false;
                if(skipped!=p25Epoch){
                    p25Epoch=skipped;
                    if(liveEpochs==null)liveEpochs=new int[LIMIT];
                    if(saved.size()<limit){
                        if(replayResets==null)replayResets=new java.util.BitSet();
                        replayResets.set(saved.size());
                    }
                }
                skipped=0;
            }
            if(!iax||skipped>=0)signal.accept(p25||dmrGap,word.length==0,skipped);
            // Large DMR jumps, D-STAR and NXDN report gaps on the next good packet.
            // Never synthesize an opening or count a fill as another loss.
            // Fusion, P25 and M17 already supply their own gap markers.
            if(skipped>0&&delivered>0&&(timing()==Timing.DMR||timing()==Timing.STAR||nxdn))
                for(int i=0;i<Math.min(skipped,120/timing().ms);i++)enqueue(GAP,limit,arrived);
            // IAX already interpolates timestamp holes between both adjacent
            // samples. Retain that PCM for replay. A trailing byte distinguishes
            // it inside the queue only, after the exact input size check.
            if(iax&&skipped==Master.Listener.PCM_GAP)
                word=echoLink?GAP:Arrays.copyOf(word,PADDED_PCM);
            enqueue(word,limit,arrived);
            return true;
        }
        // Internal queue only. 320 PCM bytes, 20 repair mask bytes and a
        // sample count so a partial IAX ending survives route changes and replay.
        private static final int PADDED_PCM=321,VALID_AT=340,MIXED_PCM=VALID_AT+1;
        static boolean validMixed(byte[] data){
            return data.length==MIXED_PCM&&(data[VALID_AT]&255)>0&&(data[VALID_AT]&255)<=160;
        }
        static byte[] mixedPcm(byte[] pcm,byte[] repairs){return mixedPcm(pcm,repairs,160);}
        static byte[] mixedPcm(byte[] pcm,byte[] repairs,int valid){
            if(pcm.length!=320||repairs.length!=20||valid<1||valid>160)throw new IllegalArgumentException();
            byte[] tagged=Arrays.copyOf(pcm,MIXED_PCM);
            System.arraycopy(repairs,0,tagged,320,20);
            tagged[VALID_AT]=(byte)valid;
            return tagged;
        }
        private static final byte[] GAP=new byte[0];
        private void enqueue(byte[] word,int limit,long arrived){
            if(saved.size()<limit)saved.add(word);
            // Keep wire order for decoding, but measure delivery using the
            // receiver clock. Main-thread dispatch and repairs can run late.
            long at=arrived==Long.MIN_VALUE?clock.getAsLong():arrived;
            if(delivered==0)firstArrivalMs=at;
            deliveryElapsedMs(at-firstArrivalMs);
            offer(word,at);
        }
        volatile boolean done;
        Call(int source){this(source,Incoming::uptimeMs);}
        Call(int source,LongSupplier clock){this(source,clock,0);}
        Call(int source,LongSupplier clock,long openingAgeMs){
            this.source=source;this.clock=clock;this.openingAgeMs=openingAgeMs;
        }
    }
    // Shared across screen/service handoffs. A muted interval retires
    // packets still in protocol queues, even if the UI is already unmuted.
    // The retained token must never reference an Activity or Service.
    static final class MuteGate {
        private final java.util.function.LongSupplier sleep;
        MuteGate(){this(()->android.os.SystemClock.elapsedRealtime()-uptimeMs());}
        MuteGate(java.util.function.LongSupplier sleep){this.sleep=sleep;}
        static final class Window {
            private final java.util.function.LongSupplier sleep;
            private final long baseline;
            private volatile boolean current=true;
            Window(java.util.function.LongSupplier sleep){
                this.sleep=sleep;
                baseline=sleep.getAsLong();
            }
            boolean valid(){
                // The first callback after wake may be the reorder timer.
                if(current&&sleep.getAsLong()-baseline>=250)current=false;
                return current;
            }
            private Binding cached;
            synchronized java.util.function.BooleanSupplier bind(java.util.function.BooleanSupplier call){
                if(cached==null||cached.call!=call)cached=new Binding(this,call);
                return cached;
            }
        }
        private static final class Binding implements java.util.function.BooleanSupplier {
            final Window window;
            final java.util.function.BooleanSupplier call;
            Binding(Window window,java.util.function.BooleanSupplier call){
                this.window=window;this.call=call;
            }
            public boolean getAsBoolean(){
                return window.valid()&&(call==null||call.getAsBoolean());
            }
        }
        private volatile Window current;
        Window window(){
            Window w=current;
            if(w!=null&&w.valid())return w;
            synchronized(this){
                if(current==null||!current.valid())current=new Window(sleep);
                return current;
            }
        }
        synchronized void advance(){
            if(current!=null)current.current=false;
            current=null;
        }
    }
    final MuteGate muteGate=new MuteGate();
    // One lane per network listener. The main thread still admits every
    // caller. While it is rebuilding a screen, the receiver can supply
    // the same admitted stream directly to its existing audio worker.
    static final class VoiceFeed {
        private Master owner;
        private Call current;
        private long serial;
        private int streamId;
        long submit(int from,byte[] data){return submit(from,data,0);}
        long submit(int from,byte[] data,int skipped){return submit(from,data,skipped,()->true);}
        long submit(int from,byte[] data,int skipped,java.util.function.BooleanSupplier guard){
            return submit(from,data,skipped,guard,Long.MIN_VALUE);
        }
        synchronized long submit(int from,byte[] data,int skipped,java.util.function.BooleanSupplier guard,long arrived){
            if(current!=null&&current.live&&streamId==from&&owner.receivingOn(current.destination)&&
                    guard!=null&&guard.getAsBoolean()&&current.appendVoice(data,skipped,arrived))return 0;
            // A phone call can revoke playback before the main queue runs.
            // Retire this lane, but still dispatch so CallPause can detect a
            // missed hangup and follow the end of the interrupted burst.
            owner=null;current=null;
            return ++serial;
        }
        // Use the admitted worker while the screen is busy. Before
        // admission the gap itself can still be pending on the main looper.
        synchronized boolean repair(byte[] marker,byte[] voice){
            if(current==null||!current.live||!owner.receivingOn(current.destination))return false;
            current.repairVoice(marker,voice);
            return true;
        }
        synchronized void revoke(){serial++;owner=null;current=null;}
        synchronized void admit(long ticket,Master client,Incoming rx,int source){
            // A queued end, another word or a new speaker supersedes an
            // earlier callback. Never overtake anything still on the looper.
            if(ticket!=serial||client==null||
                    rx==null||rx.muted||rx.replaying)return;
            Call call=rx.receiving;
            if(call==null||call!=rx.playing||!call.live||call.ignored||call.done||
                    !client.receivingOn(call.destination)||!call.sameCaller(source,rx.station))return;
            owner=client;streamId=source;current=call;
        }
    }
    // One cursor per playback, shared only by its two route attempts.
    // Keep an unwritten frame so reopening audio never decodes or records it twice.
    static final class Playback {
        final Call call;
        final boolean replay;
        int written,offset,underruns;
        // Each replacement track counts from zero. A failed statistics read
        // must never terminate playback or erase earlier observations.
        void sampleUnderruns(int previous,java.util.function.IntSupplier counter){
            if(replay)return;
            int count;
            try{count=counter.getAsInt();}catch(RuntimeException unavailable){return;}
            if(count<0)return;
            underruns=Math.max(underruns,(int)Math.min(Integer.MAX_VALUE,(long)previous+count));
            call.signal.underruns=underruns;
        }
        boolean reopened;
        boolean interruptedByCall;
        java.util.function.IntSupplier targetSetting;
        int activeTarget;
        ReceiveLevel level;
        java.util.function.BooleanSupplier levelSetting,p25Setting;
        short[] pending;
        // Keep the original frame until Android accepts the last sample.
        // Leveling and speaker boost each return a separate output buffer.
        private short[] decoded;
        // The meter follows accepted decoder samples only. A missing radio
        // packet contributes playback time, but no measured signal.
        short[] stage(short[] raw){
            if(pending!=null)throw new IllegalStateException("Frame still pending");
            // Take the setting once per decoded block. Even a replacement
            // output track must finish the pending samples with the old gain.
            if(levelSetting!=null){
                boolean enabled=levelSetting.getAsBoolean();
                if(enabled!=(level!=null))level=enabled?new ReceiveLevel(call.m17&&lighter,call.m17&&call.high):null;
            }
            if(mixed!=null){
                int valid=mixed[Call.VALID_AT]&255;
                if(valid<raw.length)raw=Arrays.copyOf(raw,valid);
            }
            short[] pcm=raw;
            if(call.conceals()){
                // Preserve the unmodified samples only when playback needs
                // to change them. A normal frame shares its decoder buffer.
                if(raw!=null&&!replay&&(fading||call.m17&&!call.high))pcm=raw.clone();
                pcm=recover(pcm);
            }
            boolean gap=raw==null||padded;
            if(padded)repairedSamples+=160;
            if(mixed!=null){
                for(int i=320;i<Call.VALID_AT;i++)repairedSamples+=Integer.bitCount(mixed[i]&255);
            }
            if(call.iax&&!call.echoLink)missing=repairedSamples/160;
            padded=false;
            decoded=replay||gap?null:raw;
            pending=level==null?pcm:mixed!=null?levelMixed(pcm):
                gap?level.concealed(pcm):level.apply(pcm,voiceMask);
            activeTarget=level==null||targetSetting==null?0:ReceiveLevel.target(targetSetting.getAsInt());
            if(activeTarget==0&&level!=null&&call.timing()==Timing.STAR&&pcm!=null&&pending!=null)
                level.starPlayback(pcm,pending);
            if(!replay&&imbe!=null&&p25Setting!=null&&pending!=null&&pending.length==160)
                pending=imbe.speaker(pending,p25Setting.getAsBoolean());
            voiceMask=0;
            if(level!=null)level.targetPlayback(pending,activeTarget);
            return pcm;
        }
        short[] finishP25(){
            short[] tail=replay||imbe==null?null:imbe.finishSpeaker();
            if(level!=null)level.targetPlayback(tail,activeTarget);
            return tail;
        }
        short[] recover(short[] pcm){
            if(call.m17&&pcm!=null&&!call.high)Codec2.softenPeaks(pcm);
            return smooth(pcm);
        }
        // The route can disappear between dequeue and the audio check.
        // Preserve this packet across the retry, including the final one.
        private byte[] encoded;
        private boolean padded;
        private byte[] mixed;
        private int repairedSamples;
        private boolean repaired(int i){return (mixed[320+(i>>>3)]&(1<<(i&7)))!=0;}
        private int runEnd(int start,int end){
            int i=start+1;
            while(i<end&&repaired(i)==repaired(start))i++;
            return i;
        }
        private short[] levelMixed(short[] pcm){
            short[] out=new short[pcm.length];
            for(int i=0,end;i<pcm.length;i=end){
                end=runEnd(i,pcm.length);
                if(repaired(i))level.concealInto(pcm,out,i,end);
                else level.applyInto(pcm,out,i,end,0);
            }
            return out;
        }
        private long priorArrival;
        private int priorDrops,decoderEpoch;
        void prepare()throws InterruptedException{
            if(pending!=null||encoded!=null)return;
            encoded=replay?call.saved.get(written):call.poll();
            // Only the audio worker owns native decoder state. Cross this
            // boundary after draining older words in both live and replay.
            if(call.p25&&encoded!=null&&(replay?
                    call.replayResets!=null&&call.replayResets.get(written):
                    decoderEpoch!=call.polledEpoch)){
                closeCodec();
                previous=null;
                fading=true;
                if(!replay)decoderEpoch=call.polledEpoch;
            }
            if(!replay&&encoded!=null){
                // Never extend old pitch across a skipped backlog or a
                // long silence, even if the next item is itself a gap.
                if(written>0&&(call.dropped!=priorDrops||call.polledAt-priorArrival>=Call.MAX_AGE_MS)){
                    finishP25();
                    previous=null;
                    fading=true;
                }
                priorArrival=call.polledAt;
                priorDrops=call.dropped;
            }
        }
        // The live track can block in route setup after dequeue. A new
        // track may inherit part of the same frame from a failed write.
        boolean discardExpired(){
            if(replay||(pending==null&&encoded==null)||!call.expiredFrame())return false;
            encoded=mixed=null;
            finishP25();
            decoded=pending=previous=null;
            offset=voiceMask=0;
            padded=false;
            fading=true;
            return true;
        }
        byte[] takePrepared(){
            byte[] ready=encoded;
            encoded=null;
            padded=call.iax&&ready!=null&&ready.length==Call.PADDED_PCM;
            mixed=call.iax&&ready!=null&&ready.length==Call.MIXED_PCM?ready:null;
            return padded||mixed!=null?Arrays.copyOf(ready,320):ready;
        }
        private Codec2 codec;
        boolean lighter;
        private YsfVoice dn;
        private Imbe imbe;
        int missing;
        String playbackReport(int underruns){
            return call.margin+" ms startup target  ·  "+call.lateMs+
                (call.lateMs==MAX_MARGIN?"+":"")+" ms peak delivery delay  ·  "+written+" frames  ·  "+missing+" missing  ·  "+
                (call.recovered>0?call.recovered+" recovered late  ·  ":"")+call.dropped+" dropped locally  ·  "+underruns+" playback underruns";
        }
        private short[] previous;
        private boolean fading;
        // Count route setup toward the buffer. Replay and completed calls need no wait.
        long startupDelay(long now){
            if(replay||call.done||written!=0)return 0;
            return Math.max(0,call.margin-call.openingAgeMs-TimeUnit.NANOSECONDS.toMillis(now-call.queuedAt));
        }
        // Search only on loss. Compare the last 60 samples against earlier
        // periods in the same caller's last decoded 8 kHz frame.
        private static int pitch(short[] x){
            double best=.88;
            int period=0;
            for(int lag=20;lag<=100;lag++){
                double dot=0,power=0,left=0,right=0;
                for(int i=100;i<160;i++){
                    double a=x[i],b=x[i-lag];
                    left+=a;right+=b;dot+=a*b;power+=a*a+b*b;
                }
                power-=(left*left+right*right)/60;
                if(power<120*140*140)continue;
                double score=2*(dot-left*right/60)/power-.0005*lag;
                if(score>best){best=score;period=lag;}
            }
            if(period==0)return 0;
            // For low voices the period can extend beyond the comparison
            // window. Do not loop an earlier transient into the gap.
            long tail=0,cycle=0,peak=0;
            for(int i=160-Math.max(60,period);i<160;i++){
                long square=(long)x[i]*x[i];
                if(i>=100)tail+=square;
                if(i>=160-period){cycle+=square;peak=Math.max(peak,square);}
            }
            return cycle*60<=2*tail*period&&peak*60<=16*tail?period:0;
        }
        // Fit the remaining timing error to the slope of the previous cycle.
        // Correct only when a sub-sample shift explains at least half of
        // the mismatch. Keep exact periods and noisy boundaries unchanged.
        private static double refine(short[] x,int period){
            double dot=0,power=0,error=0;
            for(int i=101;i<160;i++){
                int j=i-period;
                double slope=(x[j+1]-x[j-1])*.5,difference=x[j]-x[i];
                dot+=slope*difference;
                power+=slope*slope;
                error+=difference*difference;
            }
            if(power==0||error==0||dot*dot<.5*power*error)return period;
            double offset=dot/power;
            return Math.abs(offset)>.55?period:period+offset;
        }
        // Limit any repeating pitch to 40 ms even on 100 ms Fusion frames.
        // Never repeat a second missing packet. IAX uses the same taper for
        // timestamp gaps before it splits decoded speech into 20 ms chunks.
        static boolean extendPitch(short[] previous,short[] fill){
            int period=pitch(previous);
            if(period==0)return false;
            double exact=refine(previous,period);
            int end=Math.min(320,fill.length)-1;
            int taper=Math.max(end-79,(end+1)/2);
            for(int i=0;i<end;i++){
                int phase=i%period;
                int v=previous[160-period+phase];
                if(exact!=period){
                    // Recompute phase from the start to avoid accumulating
                    // rounding error. Stay within the checked final cycle.
                    double at=Math.max(160-period,Math.min(159,160+i-Math.ceil((i+1)/exact)*exact));
                    int j=Math.min(158,(int)at);
                    v=(int)Math.round(previous[j]+(previous[j+1]-previous[j])*(at-j));
                }
                // Join the gap once. On later cycles correct only the
                // mismatch between adjacent periods, bounded by the old
                // sample range so the join cannot create a higher peak.
                if(phase<4&&(exact==period||i<4)){
                    int last=previous[159],join=last;
                    if(i>=period){
                        int aligned=v+last-previous[159-period];
                        join=Math.max(Math.min(v,last),Math.min(Math.max(v,last),aligned));
                    }
                    v=(v*phase+join*(4-phase))/4;
                }
                fill[i]=(short)(v*Math.min(taper,end-i)/taper);
            }
            return true;
        }
        MuteGate liveGate;
        private MuteGate.Window history;
        short[] smooth(short[] pcm){
            if(liveGate!=null){
                var window=liveGate.window();
                if(history!=window){previous=null;history=window;}
            }
            if(pcm==null){
                missing++;fading=true;
                short[] fill=new short[call.timing().ms*8];
                if(previous!=null){
                    // Without a stable period, fade from the boundary over
                    // 3 ms. Replaying the frame can duplicate a click or stop.
                    if(!extendPitch(previous,fill)){
                        int last=previous[159];
                        for(int i=0;i<24;i++)fill[i]=(short)(last*(23-i)/23);
                    }
                    previous=null;
                }
                return fill;
            }
            if(fading)for(int i=0;i<Math.min(24,pcm.length);i++)pcm[i]=(short)(pcm[i]*i/24);
            fading=false;
            if(pcm.length<160){previous=null;return pcm;}
            if(previous==null)previous=new short[160];
            System.arraycopy(pcm,pcm.length-160,previous,0,160);
            return pcm;
        }
        short[] p25Frame(byte[] payload){
            if(!call.p25)throw new IllegalStateException();
            if(payload.length==0)return null;
            if(imbe==null)imbe=new Imbe(false);
            return imbe.decode(payload);
        }
        short[] ysfFrame(byte[] payload){
            if(!call.ysf&&!call.nxdn)throw new IllegalStateException();
            if(payload.length==0)return null;
            if(dn==null)dn=new YsfVoice(false,call.nxdn);
            return dn.decode(payload);
        }
        private int voiceMask;
        short[] m17Frame(byte[] payload){
            if(!call.m17)throw new IllegalStateException();
            if(payload.length==0){voiceMask=0;return null;}
            voiceMask=Codec2.voiceMask(payload);
            if(codec==null)codec=new Codec2(call.high,false,lighter);
            return codec.decodeRaw(payload);
        }
        void closeCodec(){if(imbe!=null){imbe.close();imbe=null;}if(dn!=null){dn.close();dn=null;}if(codec!=null){codec.close();codec=null;}}
        Playback(Call c,boolean replay){call=c;this.replay=replay;}
        boolean finished(){
            if(pending!=null||encoded!=null)return false;
            if(replay)return written>=call.saved.size();
            if(!call.drained())return false;
            if(call.iax&&!call.echoLink)call.signal.finishAudio();
            return true;
        }
        Runnable firstWrite;
        void accepted(int count){
            if(count<=0||count>pending.length-offset)throw new IllegalArgumentException("Playback length");
            if(!replay&&decoded==null&&call.iax&&!call.echoLink)call.signal.filled(count);
            if(!replay&&decoded!=null){
                if(call.leveling!=(level!=null))synchronized(call){
                    call.signal.resetComparison();
                    call.leveling=level!=null;
                }
                if(mixed==null)call.signal.receivedAudio(decoded,pending,offset,count);
                else for(int i=offset,end;i<offset+count;i=end){
                    end=runEnd(i,offset+count);
                    if(repaired(i))call.signal.filled(end-i);
                    else call.signal.receivedAudio(decoded,pending,i,end-i);
                }
            }
            if(firstWrite!=null){
                Runnable action=firstWrite;firstWrite=null;action.run();
            }
            offset+=count;
            if(offset==pending.length){decoded=pending=null;offset=0;written++;}
        }
    }
    interface Background {
        Master client();
        Audio.Route route();
        Executor executor();
        boolean level();
        boolean transmitting();
        java.util.function.Consumer<VoiceClip> recording(Call call);
        void playback(boolean playing,boolean failed);
        java.util.function.BooleanSupplier playbackGuard();
        void workerInterrupted();
    }
    private Main ui;
    private Background away;
    volatile boolean lighterM17;
    volatile int targetPeak;
    volatile boolean levelPlayback;
    volatile boolean p25Noise=true;
    private volatile int stream;
    private volatile java.util.function.BooleanSupplier playbackGuard;
    private void transferPlayback(){
        if(playing==null)return;
        // Retain an interruption already seen by the retiring listener.
        if(playbackGuard.getAsBoolean())
            playbackGuard=ui==null?away.playbackGuard():ui.calls.playbackGuard();
    }
    void detach(Background next){
        away=next;ui=null;transferPlayback();
    }
    void attach(Main next){
        ui=next;away=null;transferPlayback();
        if(playing!=null){ui.busy=true;ui.generation++;}
    }
    // Session thread only. Keep the explanation across Activity replacement.
    // Never put a device name, address or exception text on the lock screen.
    private String headsetIssue;
    String outputStatus(String normal){return headsetIssue==null?normal:"Check headset";}
    String listeningStatus(String normal){return headsetIssue==null?normal:"Playback unavailable • "+headsetIssue;}
    private void headsetIssue(String reason){
        boolean notify=(headsetIssue==null)!=(reason==null);
        headsetIssue=reason;
        if(notify&&ui!=null)ui.notice();
    }
    private void changed(boolean failed){if(away!=null)away.playback(playing!=null,failed);}
    Call receiving,playing,last;
    final ArrayDeque<Call> pending=new ArrayDeque<>();
    String station;
    boolean muted,replaying;
    private final LongSupplier clock;
    Incoming(Main m){this(m,Incoming::uptimeMs);}
    Incoming(Main m,LongSupplier clock){ui=m;this.clock=clock;}
    void packet(int source,byte[] bytes){packet(source,bytes,0);}
    void packet(int source,byte[] bytes,int skipped){packet(source,bytes,skipped,Long.MIN_VALUE);}
    void packet(int source,byte[] bytes,int skipped,long arrived){
        packet(source,bytes,skipped,arrived,arrived);
    }
    void packet(int source,byte[] bytes,int skipped,long arrived,long ready){
        long now=arrived==Long.MIN_VALUE?0:clock.getAsLong();
        if(arrived!=Long.MIN_VALUE&&EchoPeer.stale(now,arrived))return;
        if(bytes==null){
            if(receiving!=null){
                receiving.finish();
                if(!receiving.ignored){
                    margins[receiving.timing().ordinal()]=receiving.nextMargin();
                    last=receiving;
                }
                receiving=null;
            }
            return;
        }
        if(receiving==null){
            if(skipped==Master.Listener.DMR_GAP)return;
            Master client=ui==null?away.client():ui.master;
            boolean iax=client!=null&&(client.iax!=null||client.el!=null);
            if(skipped==Master.Listener.PCM_MIXED){
                if(!iax||client.el!=null||!Call.validMixed(bytes))return;
            }else if(iax&&bytes.length!=320)return;
            boolean p25=client!=null&&client.p25!=null;
            if(p25&&(source<=0||bytes.length!=11))return;
            boolean nxdn=client!=null&&Destination.nxdn(client.tg);
            if(nxdn&&(source<=0||bytes.length!=196))return;
            boolean ysf=client!=null&&client.ysf!=null;
            if(ysf&&(station==null||bytes.length!=245))return;
            boolean m17=client!=null&&client.m17!=null;
            if(m17&&(station==null||bytes.length!=8&&bytes.length!=16))return;
            // elapsedRealtime includes sleep. Pass only the age across to
            // the nanoTime-based startup timer, never an absolute timestamp.
            // P25 waits for control words before releasing a burst. Keep the
            // socket timestamp for expiry, but count only post-verification
            // delay against the jitter buffer.
            receiving=new Call(source,clock,arrived==Long.MIN_VALUE?0:Math.max(0,now-ready));
            receiving.station=station;
            if(client!=null)receiving.destination=client.tg;
            receiving.echoLink=client!=null&&client.el!=null;
            receiving.iax=iax;if(iax&&client.el==null)receiving.station=null;receiving.p25=p25;if(p25)receiving.station=null;receiving.nxdn=nxdn;receiving.ysf=ysf;if(nxdn)receiving.station=null;receiving.m17=m17;receiving.high=m17&&bytes.length==16;
            Timing timing=receiving.timing();
            receiving.margin=Math.max(timing.base,margins[timing.ordinal()]);
            // Buffer the next caller while orange may still be a short tap.
            if(muted||ui!=null&&((ui.dial.active&&ui.dial.qualified&&!ui.dial.released)||ui.switching))receiving.ignored=true;
            else{
                if(pending.size()==4)pending.removeFirst().ignored=true;
                // Release only a replay. Live callers still play in arrival order.
                if(replaying)endPlayback();
                pending.addLast(receiving);
                resume();
            }
        }
        if(receiving.ignored||!receiving.sameCaller(source,station))return;
        receiving.appendVoice(bytes,skipped,arrived);
    }
    // Run only for the current worker on the session thread. Arrival
    // timing cannot see a decoder or output thread that ran late.
    void playbackFeedback(Playback p,boolean failed){
        Call c=p.call;
        if(c.ysf&&!p.replay&&!c.ignored){
            previousYsfReport=lastYsfReport;
            lastYsfReport=(p.written*100L)+" ms written · "+p.missing+" filled · "+
                (c.recovered>0?c.recovered+" recovered late · ":"")+
                c.dropped+" dropped locally · "+p.underruns+" underruns"+
                (failed?" · output failed":p.reopened?" · output reopened":"");
        }
        if(failed||p.replay||p.interruptedByCall||c.ignored||!c.done)return;
        if(c.m17&&c.playbackReport!=null)
            lastM17Report="Codec2 "+(c.high?"3200":"1600")+"  ·  "+c.playbackReport;
        if(p.reopened||c.dropped!=0||p.underruns<=0||p.written<c.minimumFrames())return;
        // A delayed output worker can starve even on a steady connection.
        // Do not compound this with an increase from late packet arrivals.
        int target=Math.min(MAX_MARGIN,c.margin+40);
        int index=c.timing().ordinal();
        int margin=margins[index]=Math.max(margins[index],target);
        if(receiving!=null&&receiving.timing()==c.timing()&&!receiving.ignored&&receiving!=c)
            receiving.margin=Math.max(receiving.margin,margin);
    }
    void resume(){
        if(playing!=null||muted||away!=null&&away.transmitting()||ui!=null&&(ui.busy||ui.held||ui.switching||ui.dial.active||ui.dial.deciding()))return;
        while(!pending.isEmpty()){
            Call next=pending.removeFirst();
            if(!next.ignored&&!next.expiredQueue()){start(next,false);return;}
        }
    }
    // A failed switch should leave the last completed call available for replay.
    // Never queue a partial call across destinations or discard the old D-STAR identity.
    final Handoff.Tail tail=new Handoff.Tail();
    void pauseForSwitch(){
        Arrays.fill(margins,0);
        tail.pause(receiving!=null);
        pending.clear();
        if(playing!=null)skip();
        receiving=null;
    }
    void clear(){
        headsetIssue=null;
        Arrays.fill(margins,0);
        tail.reset();
        pending.clear();
        if(playing!=null)skip();
        receiving=last=null;station=null;
    }
    private void endPlayback(){
        // Revoke the worker token before waking a blocked reader.
        stream++;
        playing.live=false;
        if(!replaying){
            playing.ignored=true;
            playing.stopPlayback();
            if(last==playing)last=null;
        }
        playing=null;replaying=false;
        if(ui!=null){ui.generation++;ui.busy=false;}
    }
    void skip(){
        boolean wasReplay=replaying;
        if(playing!=null)endPlayback();
        else if(receiving!=null)receiving.ignored=true;
        changed(false);
        if(ui!=null)ui.message(muted?"Voice muted":wasReplay?"Replay stopped":ui.compactRadio?"Call skipped":"Skipped • next call will play");
    }
    void skipCurrent(){
        if(playing==null)return;
        skip();resume();
    }
    void toggle(){
        muteGate.advance();
        muted=!muted;
        if(muted){
            pending.clear();if(receiving!=null)receiving.ignored=true;
            skip();
        }else{
            if(receiving!=null){tail.pause(true);receiving=null;}
            changed(false);
            if(ui!=null)ui.message(ui.compactRadio?"Voice on":"Voice on • waiting for a call");
        }
    }
    void replay(){
        if(ui.switching||ui.dial.active||ui.held)return;
        if(last!=null&&!muted&&!ui.busy)start(last,true);
        else if(!ui.busy)ui.message(muted?"Voice muted":"No call to replay yet");
    }
    // A dead Android track must be recreated. Other device-speaker errors
    // (especially a changed route) must still stop output immediately.
    static final class DeadTrack extends java.io.IOException {}
    void start(Call c,boolean replay){
        final int token=++stream;
        playbackGuard=ui==null?away.playbackGuard():ui.calls.playbackGuard();
        playing=c;replaying=replay;c.live=!replay;
        if(ui!=null){ui.busy=true;ui.generation++;}
        if(ui!=null)ui.message((replay?"Replay":"Receiving")+(c.station==null&&c.source==0?"":"  •  "+ui.journal.peer(c.source,c.station)));
        if(ui!=null&&!replay&&ui.master!=null){
            if(!c.iax)ui.journal.received(c.source,c.station);
            c.recording=ui.journal.create(c.iax?ui.master.target():ui.journal.peer(c.source,c.station),ui.master.target(),"RX",8000);
            if(c.recording!=null&&c.station==null&&LoginInput.id(String.valueOf(c.source)))c.recording.dmrId=String.valueOf(c.source);
        }
        changed(false);
        Audio.Route route=ui==null?away.route():new Audio.Route(ui);
        boolean lighter=c.m17&&lighterM17;
        levelPlayback=ui==null?away.level():ui.levelReceived;
        if(!replay)c.leveling=levelPlayback;
        Executor worker=ui==null?away.executor():ui.worker;
        java.util.function.Consumer<VoiceClip> finish=replay?null:
            ui==null?away.recording(c):c.recording==null?null:ui.journal.writer;
        boolean recovering=headsetIssue!=null;
        worker.execute(()->{
            Playback playback=new Playback(c,replay);
            if(!replay)playback.liveGate=muteGate;
            if(recovering)playback.firstWrite=()->route.post(()->{
                if(stream!=token||playing!=c||headsetIssue==null)return;
                headsetIssue(null);
                changed(false);
            });
            playback.lighter=lighter;
            playback.levelSetting=()->levelPlayback;
            playback.targetSetting=()->targetPeak;
            playback.p25Setting=()->p25Noise;
            String reason=null;
            boolean completed=false;
            long decoder=c.iax||c.p25||c.ysf||c.nxdn||c.m17?0:c.station==null?Main.newDecoder():Main.starDecoder();
            try{
                VoiceHeadset.Endpoint previousSpeaker=null;
                for(int attempt=0;attempt<2 && token==stream;attempt++){
                    try(Audio audio=route.output(()->{
                        if(token!=stream)return false;
                        if(playbackGuard.getAsBoolean())return true;
                        playback.interruptedByCall=true;
                        return false;
                    })){
                        audio.onCall=()->playback.interruptedByCall=true;
                        try{
                            playback.reopened=attempt!=0;
                            previousSpeaker=audio.openStream(previousSpeaker);audio.stream(playback,decoder);completed=true;break;
                        }catch(Exception failure){
                            // Android may invalidate the track during a partial
                            // write. Sample call ownership before releasing SCO.
                            if(token==stream&&!playback.interruptedByCall)audio.check();
                            throw failure;
                        }
                    }catch(Exception e){
                        if(token!=stream)return;
                        // Call audio supersedes this transmission even if
                        // Android restores normal mode before the UI runs.
                        if(playback.interruptedByCall){
                            route.post(()->{
                                if(token!=stream)return;
                                if(ui!=null)ui.calls.workerInterrupted();
                                else if(away!=null)away.workerInterrupted();
                            });
                            return;
                        }
                        if(e instanceof VoiceHeadset.RouteIssue)reason=e.getMessage();
                        Log.w("RelayVoice","Receive output failed");
                        // A full track can stop accepting samples without
                        // returning ERROR_DEAD_OBJECT. Keep the decoder and
                        // cursor, and use the same single reopen allowance.
                        boolean replace=e instanceof DeadTrack||e instanceof StreamSink.StalledWrite;
                        if(attempt!=0||playback.finished()||((route.phone||route.headset)&&!replace))break;
                        try{Thread.sleep(240);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();break;}
                    }
                }
            }finally{
                c.live=false;
                if(finish!=null)finish.accept(c.recording);
                if(c.iax||c.p25||c.ysf||c.nxdn||c.m17)playback.closeCodec();else if(c.station==null)Main.freeDecoder(decoder);else Main.freeStar(decoder);
            }
            boolean failed=!completed||playback.written==0&&(replay||c.dropped==0);
            String issue=reason;
            route.post(()->{
                if(stream!=token)return;
                playbackFeedback(playback,failed);
                if(issue!=null||!failed)headsetIssue(issue);
                playing=null;replaying=false;
                if(ui!=null)ui.busy=false;
                resume();
                if(playing==null)changed(failed);
                if(playing==null&&ui!=null)ui.message(failed?listeningStatus("Playback unavailable • check audio"):ui.listeningStatus());
            });
        });
    }
}
