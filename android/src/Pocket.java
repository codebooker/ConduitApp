package local.relay.voice;
import android.app.*;
import android.content.*;
import android.os.*;
import android.media.AudioManager;
import java.util.concurrent.ExecutorService;

public final class Pocket extends Service {
    /** The network worker retains this relay, never a destroyed Activity. */
    static final class Events implements Master.Listener {
        private final SessionDns dns=new SessionDns();
        // Session events survive UI/service transfer. Count time asleep even
        // if the first event after waking is a hardware PTT press.
        public long buttonUptimeMs(){return SystemClock.uptimeMillis();}
        public long elapsedTimeMs(){return SystemClock.elapsedRealtime();}
        public SessionDns sessionDns(){return dns;}
        private final Handler dispatch=new Handler(Looper.getMainLooper());
        private volatile Main.Session target;
        private volatile Held away;
        // Preserve only the outgoing audio generation while neither owner
        // can check the phone mode. Never retain the departing Activity.
        private volatile CallPause.PressGuard inTransit;
        private Runnable lost,linked;
        private boolean only;
        private final Incoming.MuteGate muteGate;
        Events(boolean only){this(only,new Incoming.MuteGate());}
        Events(boolean only,Incoming.MuteGate gate){this.only=only;muteGate=gate;}
        synchronized void background(Runnable ready,Runnable failed){
            linked=ready;lost=failed;
        }
        private boolean receiving,failed;
        // The worker also feeds admitted audio directly while the UI sleeps.
        // Track real voice before that fast path. Erasure markers never extend a move.
        final Handoff.Speech speech=new Handoff.Speech();
        private String failure;
        // Delivery may wait behind Activity recreation or a sleeping main thread.
        private volatile long failedUptime=-1;
        long failedUptime(){return failedUptime;}
        synchronized String failure(){return failure;}
        synchronized String savedRecord(){return target==null?null:target.record;}
        Events(Main.Session first){target=first;muteGate=first.muteGate();}
        synchronized boolean detach(Runnable ready,Runnable closed,boolean waiting){
            // A cancelled retry placeholder can pass through several screens.
            if(!waiting&&(failed||target==null))return false;
            if(target!=null)inTransit=target.audioGuard();
            lost=closed;linked=ready;target=null;return true;
        }
        synchronized boolean attach(Main.Session next,Incoming rx,boolean waiting){
            if(failed||target!=null)return false;
            linked=null;lost=null;
            if(waiting){away=null;inTransit=null;return true;}
            // pause(false) still suppresses an already started tail. Keep
            // the same admitted call across recreation, even when playback
            // is queued behind another caller. Never reset an explicit skip.
            if(rx.receiving==null||rx.receiving.ignored||rx.receiving.done)
                rx.tail.pause(receiving);
            target=next;away=null;inTransit=null;return true;
        }
        public synchronized boolean listenOnly(){return target==null?only:target.listenOnly();}
        public synchronized boolean usePositions(){return target!=null&&target.usePositions();}
        // Resolve the owner when the result arrives, as the request can
        // span Activity destruction and a later service-to-screen handoff.
        public void echoProgress(){
            dispatch.post(()->{
                if(target!=null)target.echoProgress();
                // accepts() already rejects a retired media socket. Match the
                // owner instead so the final progress event can replace RX.
                else if(away!=null&&away.events==this&&away.signingOut())away.listening();
            });
        }
        public void channelChanged(){
            dispatch.post(()->{
                if(target!=null)target.channelChanged();
                else if(away!=null&&away.accepts(this))away.talk.yieldOpening(away.client);
            });
        }
        public void routeConfirmed(){
            dispatch.post(()->{
                if(target!=null)target.routeConfirmed();
                else if(away!=null&&away.accepts(this)&&!away.client.checkingRoute())away.listening();
            });
        }
        public void nodeIdentified(){
            dispatch.post(()->{if(target!=null)target.nodeIdentified();});
        }
        public void online(){
            // Like audio, resolve the current owner on delivery. A worker may
            // finish as the Activity is destroyed or recreated. Commit before
            // the first queued voice frame, without a second Handler hop.
            if(Looper.myLooper()!=Looper.getMainLooper()){dispatch.post(this::online);return;}
            if(target!=null)target.online();
            else if(linked!=null)linked.run();
        }
        // Resolve ownership at delivery. Frames posted just before recreation
        // still reach the same decoder after the main thread changes owners.
        public void station(String name){
            // Several protocols use zero as the source for every station.
            // Invalidate before posting the name so voice cannot overtake it.
            feed.revoke();
            if(Looper.myLooper()!=Looper.getMainLooper()){dispatch.post(()->deliverStation(name));return;}
            deliverStation(name);
        }
        private void deliverStation(String name){
            if(target!=null)target.station(name);
            else if(away!=null&&away.accepts(this))away.rx.station=name;
        }
        public synchronized void grid(String call,String locator){if(target!=null)target.grid(call,locator);}
        private final Incoming.VoiceFeed feed=new Incoming.VoiceFeed();
        public java.util.function.BooleanSupplier radioPlaybackGuard(){return muteGate.window().bind(queuedGuard());}
        public boolean dmrMarkers(){return true;}
        public void repairVoice(byte[] marker,byte[] voice){
            var window=muteGate.window();
            CallPause.PressGuard queued=queuedGuard();
            if(queued==null||!queued.clear()||feed.repair(marker,voice))return;
            dispatch.post(()->{
                if(!window.valid()||!queued.clear())return;
                Incoming rx=target!=null?target.liveOutput():
                    away!=null&&away.accepts(this)?away.rx:null;
                if(rx!=null&&rx.receiving!=null)rx.receiving.repairVoice(marker,voice);
            });
        }
        public void mixedAudio(byte[] pcm,byte[] repairs){
            partialAudio(pcm,repairs,160);
        }
        public void partialAudio(byte[] pcm,byte[] repairs,int valid){
            audio(0,Incoming.Call.mixedPcm(pcm,repairs,valid),PCM_MIXED);
        }
        // Receiver thread only. Tag every resumed P25 word so dropping the
        // first one during a route change cannot lose the decoder boundary.
        private int p25Epoch;
        public boolean pauseP25Decoder(){
            p25Epoch=p25Epoch==0||p25Epoch==Integer.MIN_VALUE?Incoming.Call.P25_EPOCH:p25Epoch-1;
            return true;
        }
        public void audio(int from,byte[] data){
            if(data==null)p25Epoch=0;
            audio(from,data,p25Epoch);
        }
        private CallPause.PressGuard queuedGuard(){
            Main.Session screen=target;
            if(screen!=null)return screen.audioGuard();
            CallPause.PressGuard previous=inTransit;
            Held background=away;
            if(background!=null)return background.calls.transfer(previous);
            // Recheck if attach published the screen between our reads.
            screen=target;
            return previous!=null||screen==null?previous:screen.audioGuard();
        }
        public void audio(int from,byte[] data,int skipped){
            // Start aging before UI dispatch. End markers always close the call.
            audioAt(from,data,skipped,data==null?Long.MIN_VALUE:elapsedTimeMs());
        }
        @Override public void p25Audio(int from,byte[] data,long arrived,long ready){
            // Preserve both the original socket age and the decoder restart after a dropout.
            if(!EchoPeer.stale(elapsedTimeMs(),arrived))audioAt(from,data,p25Epoch,arrived,ready);
        }
        @Override public void reflectorAudio(byte[] data,int skipped,long arrived){
            reflectorAudio(0,data,skipped,arrived);
        }
        @Override public void reflectorAudio(int from,byte[] data,int skipped,long arrived){
            if(!EchoPeer.stale(elapsedTimeMs(),arrived))audioAt(from,data,skipped,arrived);
        }
        @Override public void dmrAudio(int from,byte[] data,int skipped,long arrived){
            if(data==null||!EchoPeer.stale(elapsedTimeMs(),arrived))audioAt(from,data,skipped,arrived);
        }
        @Override public void iaxAudio(byte[] pcm,byte[] repairs,int valid,boolean gap,long arrived){
            if(EchoPeer.stale(elapsedTimeMs(),arrived))return;
            if(repairs!=null)audioAt(0,Incoming.Call.mixedPcm(pcm,repairs,valid),PCM_MIXED,arrived);
            else audioAt(0,pcm,gap?PCM_GAP:0,arrived);
        }
        public void echoAudio(byte[] data,int skipped,long arrived){
            if(data==null)audioAt(0,null,skipped,Long.MIN_VALUE);
            else if(!EchoPeer.stale(elapsedTimeMs(),arrived))audioAt(0,data,skipped,arrived);
        }
        private void audioAt(int from,byte[] data,int skipped,long arrived){
            audioAt(from,data,skipped,arrived,arrived);
        }
        private void audioAt(int from,byte[] data,int skipped,long arrived,long ready){
            var window=muteGate.window();
            if(data==null)speech.end(SystemClock.elapsedRealtime());
            else if(data.length>0&&(skipped>=0||skipped==PCM_MIXED||skipped<=Incoming.Call.P25_EPOCH))
                speech.voice(SystemClock.elapsedRealtime(),arrived);
            CallPause.PressGuard queued=queuedGuard();
            long ticket=feed.submit(from,data,skipped,queued,arrived);
            if(ticket==0)return;
            if(Looper.myLooper()!=Looper.getMainLooper()){
                dispatch.post(()->{
                    // End markers must still release the current caller and Skip.
                    if(data==null||window.valid())deliver(ticket,from,data,skipped,queued,arrived,ready);
                });
                return;
            }
            deliver(ticket,from,data,skipped,queued,arrived,ready);
        }
        private void deliver(long ticket,int from,byte[] data,int skipped,CallPause.PressGuard queued,long arrived,long ready){
            if(arrived!=Long.MIN_VALUE&&EchoPeer.stale(elapsedTimeMs(),arrived))return;
            receiving=data!=null;
            if(target!=null){
                target.audio(from,data,skipped,queued,arrived,ready);
                if(data!=null&&target!=null)
                    feed.admit(ticket,target.client,target.liveOutput(),from);
            }else if(away!=null&&away.events==this&&away.candidate!=null){
                // Follow old call boundaries without admitting speech from a
                // channel that may be discarded. A refusal can restore it.
                away.rx.tail.accept(true,data==null);
            }else if(away!=null&&away.accepts(this)){
                away.packet(from,data,skipped,queued,arrived,ready);
                if(data!=null&&away!=null&&!away.client.parrot&&away.accepts(this)&&!away.rx.tail.skipping()&&!away.calls.blocked())
                    feed.admit(ticket,away.client,away.rx,from);
            }
        }
        public synchronized void failed(String reason){
            if(!failed)failedUptime=SystemClock.uptimeMillis();
            feed.revoke();failed=true;failure=reason;
            if(target!=null)target.failed(reason);
            else if(lost!=null)lost.run();
        }
    }
    static final class Held implements NetworkWatch.Background,Incoming.Background,BleButton.Background {
        final Parrot talk;
        final BleButton ble;
        String owner;
        boolean sideHeld,motorolaHeld,orangeHeld;
        public boolean transmitting(){return talk.active;}
        public long epoch(){return calls.epoch;}
        public boolean blocked(){return calls.blocked()||!accepts(events);}
        public boolean blockedForPress(){
            if(service.heldSession==this)watch.hardwareWake();
            return blocked();
        }
        public boolean permitted(){return service.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")==android.content.pm.PackageManager.PERMISSION_GRANTED;}
        public String saved(){return service.getSharedPreferences("buttons",0).getString("aina","");}
        public android.bluetooth.BluetoothAdapter adapter(){return service.getSystemService(android.bluetooth.BluetoothManager.class).getAdapter();}
        public android.content.Context app(){return service.getApplicationContext();}
        public boolean ownsBle(){return "ble".equals(owner);}
        public void releasedDuringPause(){calls.released();}
        public void lostBle(){if("ble".equals(owner)){if(talk.active)stopTalk();hold("ble",false);}}
        boolean canTalk(){
            return watch.transmitHold()==null&&!client.checkingRoute()&&!blocked()&&!rx.muted&&!client.listenOnly&&!talk.waiting&&(client.star==null||client.star.writable)
                &&rx.playing==null&&rx.receiving==null&&RadioNoticePage.confirmed(service)
                &&!writer.prefs.getBoolean("listenOnly",false)
                &&LoginInput.sameStation(client.call,service.getSharedPreferences("identity",0).getString("call",""))
                &&service.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)==android.content.pm.PackageManager.PERMISSION_GRANTED
                &&(phone||radio!=null&&(Build.VERSION.SDK_INT<31||permitted()));
        }
        void abort(){if(talk.active||talk.waiting)talk.reset();else talk.interruptInput();}
        public void hold(String id,boolean down){
            if(down){
                if(!owner.isEmpty()||service.heldSession!=this)return;
                owner=id;talk.edge(true);
            }else if(owner.equals(id)){owner="";talk.edge(false);}
        }
        // Only genuine hardware edges can recheck a missed hangup.
        // Synthetic releases during handoff must leave the pause alone.
        void hardwareEdge(String id,boolean down){
            if(down)watch.hardwareWake();else checkUnownedRelease(id);
            hold(id,down);
        }
        private void checkUnownedRelease(String id){
            if(!id.equals(owner))calls.released();
        }
        void stopTalk(){abort();if(service.heldSession==this){listening();rx.resume();}}
        void radioEvent(String code){
            if(service.heldSession!=this)return;
            if(Handset.STOP_ONLY.equals(code)){
                if(talk.active)stopTalk();
                return;
            }
            if("100".equals(code)){
                Audio.handsetVolume.connected();
                // Match Controls.handsetRestart. A repeated Kodiak greeting
                // resets its own hold. Only orange cancels across inputs.
                if("motorola".equals(owner)){
                    if(talk.active)stopTalk();
                    hold("motorola",false);
                }
                return;
            }
            if("102".equals(code)||"103".equals(code)){
                boolean down="102".equals(code);
                if(motorolaHeld==down){
                    // The reader can age out a down but still deliver its up.
                    if(!down)checkUnownedRelease("motorola");
                    return;
                }
                motorolaHeld=down;hardwareEdge("motorola",down);
            }else if("116".equals(code)||"117".equals(code)){
                boolean down="116".equals(code);
                if(down&&!orangeHeld){
                    if(talk.active)stopTalk();
                    else if(!blocked())rx.skipCurrent();
                }
                orangeHeld=down;
            }
        }
        final Incoming rx;
        final Audio.Route output;
        final Journal.ClipWriter writer;
        final java.util.Map<Integer,String> names;
        final java.util.Map<String,CallerName> identities;
        String recent,number,target;
        int recentNx;
        long heard;
        // Snapshot only immutable rows. Never retain the Activity or voice
        // buffers just to redraw the heard list after Android recreates it.
        final Heard history=new Heard();
        int lastSource;
        String lastStation;
        long lastBegan;
        public java.util.function.Consumer<VoiceClip> recording(Incoming.Call call){
            if(companion)return null;
            String id=String.valueOf(call.source);
            String peer=call.iax?client.target():call.station!=null?call.station.trim().toUpperCase(java.util.Locale.US):
                call.nxdn&&writer.prefs.getBoolean("nxdnNames",true)?NxdnDirectory.current.display(id):
                DmrIdentity.display(id,client.target(),names,writer.prefs.getString("dmr."+id,""));
            if(!client.parrot&&!call.iax&&(call.station!=null||call.source!=client.id)&&!peer.isEmpty()&&!peer.equals(client.call)){
                lastSource=call.source;lastStation=call.station;lastBegan=call.began;
                history.add(call.nxdn?id:peer,client.target(),call.began,
                    call.station==null&&LoginInput.id(id)?id:"");
            }
            if(!writer.prefs.getBoolean("record",false))return null;
            if(writer.folder.getUsableSpace()<RecordingIndex.RESERVE){
                writer.prefs.edit().putBoolean("record",false).apply();
                status("Recording stopped · Low storage");return null;
            }
            call.recording=new VoiceClip(writer.folder,peer,client.target(),"RX",8000,client.call);
            if(call.station==null&&LoginInput.id(id))call.recording.dmrId=id;
            return writer;
        }
        final ExecutorService worker;
        final boolean level;
        final AudioAction volume=new AudioAction();
        final CallPause calls;
        public Master client(){return client;}
        public boolean level(){return level;}
        public java.util.function.BooleanSupplier playbackGuard(){return calls.playbackGuard();}
        public void workerInterrupted(){calls.workerInterrupted();}
        public Audio.Route route(){return output;}
        public ExecutorService executor(){return worker;}
        boolean accepts(Events source){
            return candidate==null&&service.heldSession==this&&source==events&&!companion&&!client.cancelled&&
                client.connected&&!watch.waiting()&&!watch.connecting()&&(radio==null||!radio.stopped);
        }
        void packet(int from,byte[] data,int skipped,CallPause.PressGuard queued,long arrived,long ready){
            boolean pause=calls.blockedForAudio(rx.tail,data==null,queued,arrived);
            if(!rx.tail.accept(pause,data==null)||pause)return;
            if(client.parrot&&data!=null)talk.received();
            rx.packet(from,data,skipped,arrived,ready);
        }
        public void playback(boolean playing,boolean failed){
            if(!accepts(events))return;
            status(talk.active?talk.pressStatus():calls.active?calls.reason():rx.muted?"Muted":rx.outputStatus(failed?"Check audio":
                NotificationText.playback(playing,rx.replaying,client.parrot,talk.waiting)));
        }
        boolean signingOut(){
            return client.el!=null&&client.el.signingOut(candidate!=null,watch.waiting());
        }
        void listening(){
            if(signingOut())status(EchoLink.Stage.ENDING.label);
            else if(candidate!=null)status("Joining");
            else if(companion)status("Companion · Open Conduit");
            else playback(rx.playing!=null,false);
        }
        final Pocket service;
        Master client;
        final Handset radio;
        Events events;
        final NetworkWatch watch;
        int destination;
        final boolean phone,companion;
        final String address;
        Held(Pocket service,Main ui){
            this.service=service;talk=ui.echo;ble=ui.ble;owner=ui.controls.owner;
            Journal journal=ui.journal;
            history.rows.addAll(ui.history.rows);
            identities=new java.util.LinkedHashMap<>(journal.identities);
            recentNx=journal.recentNx;recent=journal.recent;number=journal.recentId;target=journal.target;heard=journal.heard;
            writer=ui.journal.writer;names=new java.util.HashMap<>(ui.groups.names);
            rx=ui.rx;output=new Audio.Route(ui);level=ui.levelReceived;worker=ui.worker;
            calls=new CallPause(new CallPause.Observer(){
                public AudioManager manager(){return service.getSystemService(AudioManager.class);}
                public java.util.concurrent.Executor executor(){return service.getMainExecutor();}
                public void changed(boolean active){
                    if(active){abort();rx.pauseForSwitch();}
                    else{
                        talk.interruptInput();
                        if(service.heldSession==Held.this)watch.audioRestored();
                    }
                    listening();
                }
            });
            watch=ui.watch;client=ui.master;events=(Events)client.listener;radio=ui.link;
            destination=ui.groups.selected;phone=ui.phone;sideHeld=ui.controls.sideHeld;
            companion=ui.journal.companion();address=ui.address;
        }
        public void refreshPathStatus(){
            if(service.heldSession==this)listening();
        }
        public void transmitPathChanged(){
            if(service.heldSession!=this)return;
            if(talk.pathChanged())rx.resume();
            listening();
        }
        public void status(String message){
            if(service.heldSession!=this)return;
            if(watch.waiting()){abort();rx.clear();lastBegan=0;lastStation=null;recent="";}
            boolean closing=signingOut();
            if(closing)message=EchoLink.Stage.ENDING.label;
            boolean live=!closing&&accepts(events)&&!calls.active&&!talk.active;
            boolean receiveOnly=client.listenOnly||client.star!=null&&client.star.serverReadOnly;
            String reason=live?watch.transmitHold():null;
            if(reason==null&&live&&!receiveOnly&&client.checkingRoute())reason="Waiting for station";
            Intent info=new Intent().putExtra("status",NotificationText.routeStatus(message,reason,receiveOnly))
                .putExtra("routeReason",reason).putExtra("test",client.parrot);
            // Keep destination text separate so a queued update can be redacted at publish time.
            if(service.getSharedPreferences("journal",0).getBoolean(NotificationText.SHOW,true))
                info.putExtra("group",candidate==null?watch.notificationGroup(client):candidate.target());
            if(!closing&&talk.active&&accepts(events)&&!calls.active){
                volume.clear();info.putExtra("endPtt",talk.offerStop(client));
            }else if(!closing&&!client.parrot&&accepts(events)&&!calls.active)
                info.putExtra("audioAction",volume.offer(client,client.tg,rx.muted)).putExtra("mute",!rx.muted);
            else volume.clear();
            service.refresh(info);
        }
        // The current client remains the fallback until the new peer answers.
        // Keep only clients and sealed records here, never an Activity or Session.
        private Master candidate;
        public Master pendingSwitch(){return candidate;}
        private String candidateRecord;
        private long until;
        private boolean previousLost;
        private final Runnable timeout=()->reject(false);
        void takeSwitch(Main ui){
            candidate=ui.joining;until=ui.joinUntil;
            Events next=(Events)candidate.listener;
            candidateRecord=next.savedRecord();
            previousLost=!ui.online||client.cancelled||events.failure()!=null;
            ui.releasePending();
            watch.holdSwitch();
            bindCandidate(next);
            watch.scheduleSwitch(until,timeout);
        }
        void bindCandidate(Events next){
            synchronized(next){
                next.detach(()->answered(next),()->service.handler.post(()->refused(next)),true);
                if(next.failure()!=null)service.handler.post(()->refused(next));
            }
        }
        void clearCandidate(){
            watch.cancelSwitchTimeout();
            candidate=null;candidateRecord=null;until=0;
            watch.releaseSwitch();
        }
        void answered(Events next){
            if(service.heldSession!=this||candidate==null||candidate.listener!=next)return;
            if(SystemClock.elapsedRealtime()>=until||watch.staleSwitch(candidate)){reject(false);return;}
            synchronized(next){
                if(next.failure()!=null||!watch.acceptsLogin(candidate))return;
                next.background(()->linked(next),()->service.handler.post(()->service.networkLost(this,next)));
            }
            Master old=client;
            client=candidate;events.away=null;events=next;next.away=this;
            next.inTransit=null;
            destination=client.star==null?client.tg:Destination.reflector(client.target());
            watch.confirmed(client,candidateRecord,destination);
            clearCandidate();previousLost=false;
            old.disconnect();abort();rx.clear();rx.tail.pause(next.receiving);
            calls.resume();
            lastBegan=0;lastStation=null;recent="";
            if(client.iax!=null)AslDirectory.identify(client);
            listening();
        }
        void refused(Events next){
            if(service.heldSession!=this||candidate==null||candidate.listener!=next)return;
            reject(true);
        }
        void reject(boolean tryAlternate){
            if(service.heldSession!=this||candidate==null)return;
            Master old=candidate;
            if(tryAlternate&&old.iax!=null&&old.iax.canAdvance()&&candidateRecord!=null&&
                    watch.mayRetrySwitch(until)){
                try{
                    Events next=new Events(old.listenOnly,rx.muteGate);
                    Master other=ServiceRoute.open(service.getApplicationContext(),old,old.tg,
                        candidateRecord,next,phone,output.headset,companion);
                    other.iax.advanceFrom(old.iax);
                    candidate=other;bindCandidate(next);old.disconnect();watch.startSwitch(other);return;
                }catch(Exception unavailable){if(candidate!=old)candidate.disconnect();}
            }
            old.disconnect();clearCandidate();abort();
            // An old socket can die without a default-network callback.
            // Retry only its own transient error, never the rejected target.
            String failure=events.failure();
            if(failure!=null){
                if(!watch.detachedFailure(client,failure))service.lost(this);
                return;
            }
            if(watch.resumePrevious(calls))return;
            if(previousLost||client.cancelled||!client.connected){
                service.lost(this);return;
            }
            status(calls.active?calls.reason():"Switch failed");
        }
        void restoreSwitch(Main ui){
            Main.Session pending=ui.new Session();
            pending.client=candidate;pending.record=candidateRecord;
            Events next=(Events)candidate.listener;
            if(!next.attach(pending,rx,false))return;
            ui.joining=candidate;ui.switching=true;
            ui.dial.preview=candidate.star==null?candidate.tg:Destination.reflector(candidate.target());
            ui.joinUntil=until;clearCandidate();
        }
        void linked(Events source){
            if(candidate!=null)return;
            if(service.heldSession==this&&events==source&&watch.linked(client)){
                if(watch.confirmedDestination()!=destination){
                    destination=watch.confirmedDestination();
                    lastBegan=0;lastStation=null;recent="";
                }
                // The screen can remain locked across both the network
                // outage and hangup. Do not wait for a new speaker or PTT.
                talk.interruptInput();
                calls.resume();
                listening();
                if(client.iax!=null)AslDirectory.identify(client);
            }
        }
        boolean alternateAvailable(){
            return client.iax!=null&&client.iax.canAdvance()&&watch.initialRoute(client);
        }
        boolean advanceRoute(){
            if(!alternateAvailable())return false;
            Master previous=client;
            try{
                Master next=reopen(previous,destination,watch.savedLogin(previous));
                if(next==null)return false;
                next.iax.advanceFrom(previous.iax);
                watch.advanced(previous,next);
                previous.disconnect();
                watch.startPrepared(next);
                return true;
            }catch(Exception unavailable){return false;}
        }
        public Master reopen(Master previous,int n,String saved)throws Exception{
            if(service.heldSession!=this||previous!=client||n!=destination||
                service.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)!=android.content.pm.PackageManager.PERMISSION_GRANTED||
                radio!=null&&(radio.stopped||Build.VERSION.SDK_INT>=31&&
                    service.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)!=android.content.pm.PackageManager.PERMISSION_GRANTED))return null;
            abort();Events next=new Events(previous.listenOnly,rx.muteGate);
            Master replacement=ServiceRoute.open(service.getApplicationContext(),previous,n,saved,next,phone,output.headset,companion);
            next.away=this;
            next.background(()->linked(next),
                ()->service.handler.post(()->service.networkLost(this,next)));
            events.away=null;client=replacement;events=next;
            status("Reconnecting");
            return replacement;
        }
        boolean valid(Main ui){
            // Private 9990 runs over BrandMeister even if the selection
            // to restore on Home belongs to a different network.
            int network=client.parrot?client.tg:destination;
            return ui.allowed()&&!ui.audioStopped&&!ui.serviceBlocked&&(ui.joining!=null||watch.retain(client))
                &&LoginInput.sameStation(client.call,ui.station())&&ServiceRoute.sameRadio(ui,client,network)&&ui.phone==phone&&ui.headset==output.headset
                &&ui.journal.companion()==companion
                &&client.listenOnly==(ui.listenOnly()||companion||Destination.xrf(network)||Destination.nxdn(network)&&client.id==0)
                &&(radio==null||!radio.stopped&&(Build.VERSION.SDK_INT<31||
                    ui.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)==android.content.pm.PackageManager.PERMISSION_GRANTED));
        }
        void close(){
            if(candidate!=null){candidate.disconnect();clearCandidate();}
            abort();ble.close();events.away=null;volume.clear();calls.close();watch.clear();client.disconnect();
            rx.clear();worker.shutdown();
            if(radio!=null)radio.stopLink();
        }
    }
    // The replacement screen cannot accept a new press yet. Remember
    // the physical state on the retained session without starting PTT
    // or running a shortcut. Only a real release clears this latch.
    static boolean latchRestoringSide(){
        Held h=running()?active.heldSession:null;
        if(h==null||!h.phone)return false;
        h.sideHeld=true;
        return true;
    }
    static void sidePress(long downTime,int repeats){
        Held h=running()?active.heldSession:null;
        if(h!=null&&h.phone&&h.talk.sideDown(downTime,repeats))side(true);
    }
    static void side(boolean down){side(down,null);}
    static void side(boolean down,android.view.KeyEvent release){
        Held h=running()?active.heldSession:null;
        if(h==null||!h.phone||down&&!h.talk.allowSideCopy())return;
        if(!down){
            boolean rejected=!h.talk.allowSideCopy();
            if(!h.talk.releaseSide(release,h.sideHeld))return;
            if(!h.sideHeld&&rejected&&h.talk.allowSideCopy())h.checkUnownedRelease("side");
            if(release!=null&&release.isCanceled())h.talk.cancelKey("side");
        }
        if(h.sideHeld==down)return;
        h.sideHeld=down;
        int action=Controls.sideAction(h.service.getSharedPreferences("buttons",0));
        if(!down||action==0)h.hardwareEdge("side",down);
        else if(action==5&&h.talk.active)h.stopTalk();
        else if(!h.client.parrot&&!h.blocked()&&!h.talk.active){
            if(action==4)h.rx.toggle();
            if(action==1)h.rx.skipCurrent();
        }
    }
    static void endDetached(String token){
        Held h=running()?active.heldSession:null;
        if(h!=null&&h.talk.consumeStop(token,h.client))h.stopTalk();
    }
    static void changeVolume(String token,boolean mute){
        Held h=running()?active.heldSession:null;
        if(h==null||h.client.parrot||h.talk.active||!h.accepts(h.events)||(mute&&h.calls.blocked())||
            !h.volume.permits(token,h.client,h.client.tg,h.rx.muted,mute,
                ()->NotificationMute.unlocked(h.service),h.calls::pressBlocked))return;
        h.rx.toggle();
    }
    private Held heldSession;
    private static boolean stoppedWhileAway;
    // Main thread only. Keep just the user-facing reason in memory until
    // the next radio screen, never a session, Activity or saved login.
    private static String failureWhileAway;
    private static void reportFailure(Main ui,String reason){
        if(reason!=null&&!reason.isEmpty())ui.journal.toast("Disconnected • "+AslPortal.waitNotice(reason,SystemClock.elapsedRealtime()));
    }
    private void discard(){
        Held held=heldSession;heldSession=null;
        if(held!=null)held.close();
    }
    // Read before retire closes the socket itself. A Bluetooth disconnect
    // can reach the reader before either its callback or Home restoration.
    private static String handsetFailure(Handset radio){
        if(radio.issue!=null)return radio.issue.title;
        Main.handsetRetry.afterLoss(radio.closedAt);
        return "Motorola link lost";
    }
    private void lost(Held held){
        if(heldSession!=held)return;
        failureWhileAway=held.radio!=null&&held.radio.stopped?handsetFailure(held.radio):
            held.watch.waiting()?"Connection lost":held.events.failure();
        retire();if(lifecycle.stop())stopSelf();
    }
    private void networkLost(Held held,Events source){
        if(heldSession==held&&held.events==source&&held.candidate!=null){held.previousLost=true;return;}
        if(heldSession==held&&held.events==source&&!held.watch.waiting()&&
           !held.advanceRoute()&&!held.watch.detachedFailure(held.client,source.failure()))lost(held);
    }
    private void paused(){
        refresh(new Intent().putExtra("status","Network interrupted · Open Conduit"));
    }
    static boolean keep(Main ui){
        Pocket service=active;
        if(!running()||Side.current.get()!=ui||!ui.ready||ui.master==null
                // Retain only a confirmed private session. Never sign in again
                // or switch destinations on behalf of an unattended test.
                ||ui.master.parrot&&(!ui.online||ui.switching||ui.joining!=null||ui.journal.companion())
                ||service.heldSession!=null||!(ui.master.listener instanceof Events)
                ||!ui.phone&&!ui.journal.companion()&&ui.link==null)return false;
        if(ui.link!=null&&ui.link.stopped){
            failureWhileAway=handsetFailure(ui.link);
            return false;
        }
        boolean replacing=ui.joining!=null;
        if(replacing&&(!ui.switching||!(ui.joining.listener instanceof Events)||ui.joining.parrot||
                ui.joining.tg==Destination.M17_ECHO))return false;
        if(!replacing&&ui.switching&&!ui.watch.keepTune(ui.master,ui.dial.preview))return false;
        if(!replacing&&!ui.online&&!ui.watch.waiting()&&!ui.watch.connecting()&&
            !ui.watch.keepInitial(ui.master,((Events)ui.master.listener).savedRecord()))return false;
        Held held=new Held(service,ui);
        Events source=held.events;
        Runnable closed=()->service.handler.post(()->service.lost(held));
        // A worker can finish and queue failed() on the old Activity just
        // before destruction. Claim its result atomically with listener transfer.
        String pendingFailure;
        synchronized(source){
            pendingFailure=replacing||held.watch.waiting()?null:source.failure();
            if(pendingFailure!=null){
                if(!held.watch.recoverable(held.client,pendingFailure)&&!held.alternateAvailable()){
                    failureWhileAway=pendingFailure;
                    return false;
                }
            }else if(!replacing&&!held.watch.retain(held.client))return false;
            if(!source.detach(()->held.linked(source),
                    ()->service.handler.post(()->service.networkLost(held,source)),
                    replacing||held.watch.waiting()||pendingFailure!=null))return false;
        }
        service.heldSession=held;
        source.away=held;
        if(replacing)held.takeSwitch(ui);
        held.rx.detach(held);ui.rx=new Incoming(ui,SystemClock::elapsedRealtime);
        ui.rx.targetPeak=held.rx.targetPeak;
        held.watch.detach(service::paused,()->service.lost(held));
        ui.watch=new NetworkWatch(ui,Pocket::pathPower);
        held.talk.detach(held);ui.echo=new Parrot(ui);ui.held=ui.busy=false;
        held.ble.detach(held);ui.ble=new BleButton(ui);
        if(held.talk.active&&(!held.accepts(source)||ui.calls.active||
                held.talk.pressed&&!ControlAccess.dedicatedPtt(held.owner)))held.abort();
        if(!held.talk.active)held.client.lockGroup();
        if(held.radio!=null){
            int raw=held.radio.detach(closed,service.handler::post,held::radioEvent);
            if(Handset.cancelsHold(raw,held.owner))held.abort();
            held.motorolaHeld=(raw&1)!=0;held.orangeHeld=(raw&2)!=0;
            if(!held.motorolaHeld)held.hold("motorola",false);
        }
        ui.master=null;ui.link=null;ui.online=false;
        if(pendingFailure!=null){
            if(held.alternateAvailable())service.handler.post(()->service.networkLost(held,source));
            else held.watch.detachedFailure(held.client,pendingFailure);
        }
        held.watch.background(held);
        held.calls.start();
        source.inTransit=null;
        if(!held.watch.waiting()){
            if(held.watch.connecting())held.status(held.watch.notificationStatus());
            else{
                if(!replacing&&!held.companion&&!held.calls.blocked())held.rx.resume();
                held.listening();
            }
        }
        return true;
    }
    static void restore(Main ui){
        String previousFailure=failureWhileAway;
        failureWhileAway=null;
        if(stoppedWhileAway){stoppedWhileAway=false;ui.audioStopped=true;return;}
        Pocket service=active;
        if(!running()||service.heldSession==null){
            reportFailure(ui,previousFailure);
            return;
        }
        Held held=service.heldSession;
        while(held.candidate!=null){
            if(SystemClock.elapsedRealtime()<held.until)held.restoreSwitch(ui);
            // A silent IAX peer can fail just before its queued refusal runs.
            // Claim any alternate here under the same deadline and route limit.
            if(held.candidate!=null)held.reject(((Events)held.candidate.listener).failure()!=null);
            if(service.heldSession!=held){
                reportFailure(ui,failureWhileAway);
                failureWhileAway=null;
                return;
            }
        }
        Main.Session next=ui.new Session();
        next.client=held.client;next.record=held.watch.savedLogin(held.client);
        // A worker can report failure before the posted service callback runs.
        boolean claimed=held.events.attach(next,held.rx,held.watch.waiting());
        if(ui.joining!=null&&!claimed){held.previousLost=true;claimed=true;}
        if(!claimed&&held.events.failure()!=null&&held.advanceRoute()){
            next.client=held.client;next.record=held.watch.savedLogin(held.client);
            claimed=held.events.attach(next,held.rx,false);
        }
        boolean ended=!claimed&&!held.watch.detachedFailure(held.client,held.events.failure());
        if(ended||!held.valid(ui)){
            if(held.radio!=null&&held.radio.stopped)reportFailure(ui,handsetFailure(held.radio));
            else if(ended)reportFailure(ui,held.events.failure());
            if(ui.joining!=null){ui.joining.disconnect();ui.releasePending();ui.switching=false;}
            service.retire();if(lifecycle.stop())service.stopSelf();return;
        }
        int mask=held.radio==null?0:held.radio.attach(ui);
        if(mask<0){
            reportFailure(ui,handsetFailure(held.radio));
            if(ui.joining!=null){ui.joining.disconnect();ui.releasePending();ui.switching=false;}
            service.retire();if(lifecycle.stop())service.stopSelf();return;
        }
        if((mask&1)==0)held.hold("motorola",false);
        if(Handset.cancelsHold(mask,held.owner)||ui.calls.blocked()||!held.accepts(held.events))held.abort();
        service.heldSession=null;
        held.calls.close();held.volume.clear();held.events.away=null;
        ui.worker.shutdown();ui.worker=held.worker;
        ui.rx=held.rx;ui.rx.attach(ui);
        if(ui.calls.blocked())ui.rx.pauseForSwitch();
        ui.master=held.client;ui.link=held.radio;ui.address=held.address;
        if(ui.link!=null){
            ui.controls.handset.change((mask&1)!=0,"motorola".equals(held.owner));
            ui.controls.orange.change((mask&2)!=0,false);
        }
        ui.controls.sideHeld=held.sideHeld;ui.controls.owner=held.owner;
        ui.echo=held.talk;ui.echo.attach(ui);
        ui.ble=held.ble;ui.ble.attach(ui);
        ui.groups.select(held.destination);
        ui.ready=true;ui.online=(ui.joining==null||!held.previousLost&&!held.client.cancelled)&&!held.watch.waiting()&&!held.watch.connecting();
        ui.watch=held.watch;
        if(ui.joining!=null)ui.scheduleJoin(ui.joinUntil);
        ui.watch.attach(ui);
        ui.ble.resume();
        ui.history.rows.clear();ui.history.rows.addAll(held.history.rows);
        ui.drawHistory();
        if(ui.joining!=null){ui.message("Joining "+ui.joining.target());return;}
        if(!ui.online){ui.message(ui.watch.summary());return;}
        Journal journal=ui.journal;
        if(journal.directory())journal.identities.putAll(held.identities);
        Incoming.Call current=ui.rx.replaying?null:ui.rx.playing;
        if(current!=null&&!current.iax&&!ui.calls.active)
            journal.received(current.source,current.station,current.began);
        else if(current==null&&held.lastBegan!=0&&!ui.calls.active)
            journal.received(held.lastSource,held.lastStation,held.lastBegan);
        else if(!held.recent.isEmpty()&&held.client.target().equals(held.target)){
            journal.recentNx=held.recentNx;journal.recent=held.recent;journal.recentId=held.number;
            journal.target=held.target;journal.heard=held.heard;journal.refreshName();
        }
        if(!ui.calls.active)ui.rx.resume();
        ui.message(ui.echo.active?ui.echo.pressStatus():ui.calls.active?ui.calls.reason():ui.rx.muted?"Voice muted":
            ui.rx.playing!=null?"Receiving":ui.listeningStatus());
    }
    private static final ServiceStart<Intent> lifecycle=new ServiceStart<>();
    private static final int ID=45;
    // Main-thread only. Do not launch another foreground service just to change
    // a title while the app is in the background.
    private static Pocket active;
    private boolean phone;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private Intent latest;
    private final NotificationText.Retry noticeRetry=new NotificationText.Retry();
    private NotificationText.State published;
    private final Runnable flush=this::publish;
    // The service also owns local Bluetooth controls. Only a network session
    // needs the CPU awake while the screen is locked.
    private static final long LEASE_MS=300000L,RENEW_MS=240000L;
    private final Runnable renew=()->syncPower(true);
    // A failed binder call must not bring down the foreground session.
    // A burst of status updates cannot bypass the retry schedule.
    // A delayed renewal can have less than the usual 60 seconds left.
    // Reserve two bounded attempts near expiry, only after failures.
    // Healthy sessions keep their normal four-minute renewal timer.
    private static final long[] POWER_DELAYS={1000,4000,16000,30000};
    // Binder may remain unavailable past the first five seconds. Back off
    // through the original lease without acquiring a new lock for cleanup.
    // These Handler delays only run while Android is awake.
    private static final long[] RELEASE_DELAYS={250,1000,4000,15000,30000,60000,120000};
    private int powerFailures,releaseFailures;
    private long powerDue,powerUptime;
    private final LeaseRetry leaseRetry=new LeaseRetry();
    private static long powerClock(){return SystemClock.elapsedRealtime();}
    private final Runnable retryRelease=this::tryRelease;
    private NetworkWatch retryWatch;
    private void observePowerRetry(NetworkWatch watch){
        if(retryWatch!=null&&retryWatch!=watch)retryWatch.powerRetry(false);
        retryWatch=watch;
        if(watch!=null)watch.powerRetry(true);
    }
    private void releasePower(){
        observePowerRetry(null);
        handler.removeCallbacks(renew);
        powerFailures=0;
        if(releaseFailures==0)tryRelease();
    }
    private void tryRelease(){
        try{
            if(lock!=null&&lock.isHeld())lock.release();
            // A path can return while release is pending. Keep the old
            // renewal deadline until Android actually lets the lock go.
            leaseRetry.released();
            releaseFailures=0;
        }catch(RuntimeException unavailable){
            // A failed release may also cancel Android's timeout. While
            // this service owns the session, keep checking at the slowest
            // interval. Retired instances must eventually leave the queue.
            if(releaseFailures<RELEASE_DELAYS.length)releaseFailures++;
            else if(active!=this)return;
            handler.postDelayed(retryRelease,RELEASE_DELAYS[releaseFailures-1]);
        }
    }
    static void pathPower(){if(active!=null)active.syncPower(false);}
    private void syncPower(boolean renewal){
        Main owner=Side.current.get();
        if(this!=active||!lifecycle.canRefresh()||heldSession==null&&(owner==null||!owner.ready||
            owner.isFinishing()||owner.isDestroyed()||owner.master==null)||
            (heldSession==null?owner.watch:heldSession.watch).canSleep()){
            releasePower();return;
        }
        NetworkWatch watch=heldSession==null?owner.watch:heldSession.watch;
        if(releaseFailures!=0){
            // A new session supersedes cleanup. Renew the same token even
            // if Android still reports it held, restoring the full timeout.
            handler.removeCallbacks(retryRelease);
            releaseFailures=0;
            renewal=true;
        }
        if(leaseRetry.permissionHold()||!renewal&&powerFailures!=0){
            // Handler uptime pauses during sleep. A service refresh can
            // notice elapsed backoff without waking the phone or polling.
            observePowerRetry(watch);
            long remaining=powerDue-powerClock();
            if(remaining>0){
                long due=SystemClock.uptimeMillis()+remaining;
                // A parked route removes the timer. Restore its remaining
                // delay on return without retrying a denied acquire early.
                if(due<powerUptime-1||!handler.hasCallbacks(renew)){
                    handler.removeCallbacks(renew);
                    handler.postAtTime(renew,powerUptime=due);
                }
                return;
            }
            renewal=true;
        }
        try{
            if(lock==null){
                PowerManager.WakeLock next=getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Relay:Session");
                next.setReferenceCounted(false);
                lock=next;
            }
            // A path or notification update can beat the queued renewal
            // after a stall. A held token can be near its timeout. Use the
            // same elapsed deadline for every refresh and replace the timer.
            if(!renewal&&lock.isHeld()&&powerClock()<powerDue)return;
            handler.removeCallbacks(renew);
            long started=powerClock();
            lock.acquire(LEASE_MS);
            leaseRetry.acquired(started+LEASE_MS);
            observePowerRetry(null);
            powerFailures=0;
            powerDue=started+RENEW_MS;
            handler.postDelayed(renew,Math.max(1000L,powerDue-powerClock()));
        }catch(RuntimeException unavailable){
            // On a failed renewal the original lease may still be valid.
            // These uptime timers never wake a sleeping phone for a retry.
            handler.removeCallbacks(renew);
            long delay=powerFailures<POWER_DELAYS.length?POWER_DELAYS[powerFailures++]:RENEW_MS;
            observePowerRetry(watch);
            long now=powerClock();
            delay=leaseRetry.afterFailure(now,delay,unavailable instanceof SecurityException);
            powerDue=now+delay;
            powerUptime=SystemClock.uptimeMillis()+delay;
            handler.postAtTime(renew,powerUptime);
        }
    }
    private void refresh(Intent request){
        syncPower(false);
        long due=noticeRetry.schedule(request.hasExtra("group"),request.getStringExtra("endPtt"));
        if(due>=0){
            if(latest!=null)handler.removeCallbacks(flush);
            handler.postAtTime(flush,Math.max(due,SystemClock.uptimeMillis()));
        }
        latest=request;
    }
    private void publish(){
        Intent update=latest;latest=null;
        if(update==null||this!=active||!lifecycle.canRefresh())return;
        boolean group=update.hasExtra("group");
        noticeRetry.begin(SystemClock.uptimeMillis(),group,update.getStringExtra("endPtt"));
        try{
            if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    !=android.content.pm.PackageManager.PERMISSION_GRANTED){published=null;noticeRetry.success();return;}
            NotificationText.State view=presentation(update);
            if(view.repeats(published))return;
            NotificationManager manager=getSystemService(NotificationManager.class);
            manager.notify(ID,notification(update,view));
            published=view;
            noticeRetry.success();
        }catch(SecurityException denied){
            published=null;
            // Permission changes require user action. Do not retry a denied update.
            noticeRetry.success();
        }catch(RuntimeException unavailable){
            published=null;
            // A failed status refresh must not stop radio audio. Use the same
            // pending slot so newer controls supersede this update during backoff.
            long due=noticeRetry.failed(SystemClock.uptimeMillis(),group,update.getStringExtra("endPtt"));
            if(due<0)return;
            latest=update;
            handler.postAtTime(flush,due);
        }
    }
    private void retire(){
        discard();
        if(active==this)active=null;
        handler.removeCallbacks(flush);latest=null;published=null;noticeRetry.reset(0);releasePower();
    }
    static boolean running(){return active!=null&&lifecycle.canRefresh();}
    static void refreshPlayback(Main owner){
        if(running()&&active.heldSession==null&&active.phone==(owner.phone||owner.journal.companion()))
            active.refresh(owner.noticeRequest());
    }
    static boolean start(Context context,Intent request){
        if(running()&&active.phone==request.getBooleanExtra("phone",false)){
            active.refresh(request);return true;
        }
        return lifecycle.submit(request.getBooleanExtra("phone",false),request,token->{
            try{
                // Android can kill the process if we stop before promotion.
                // Have a valid channel and minimal notice before committing.
                request.putExtra("startupNotice",prepareStart(context));
                if(context.startForegroundService(request.putExtra("request",token))==null)return false;
            }catch(RuntimeException denied){return false;}
            if(active!=null)active.retire();
            return true;
        });
    }
    static void stop(Context context){
        Pocket current=active;
        if(current!=null)current.retire();
        if(!lifecycle.stopFromActivity(()->context.stopService(new Intent(context,Pocket.class)),
            current==null?null:current::stopSelf))
            android.util.Log.w("RelayVoice","Android could not confirm foreground service shutdown");
    }
    private PowerManager.WakeLock lock;
    public IBinder onBind(Intent i){return null;}
    private static Notification prepareStart(Context context){
        context.getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel(RadioNotifications.CHANNEL,"Handset connection",NotificationManager.IMPORTANCE_LOW));
        PendingIntent close=PendingIntent.getService(context,1,new Intent(context,Pocket.class).setAction("stop"),PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(context,RadioNotifications.CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle("Conduit")
            .setOnlyAlertOnce(true).setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel,"Stop Conduit",close).build();
    }
    public int onStartCommand(Intent i,int flags,int start){
        if(i==null)return START_NOT_STICKY;
        if("stop".equals(i.getAction())){
            Main owner=Side.current.get();
            if(owner!=null&&!owner.licenseSetup&&!owner.isDestroyed()&&!owner.isFinishing())
                owner.stopFromNotification();
            else if(heldSession!=null)stoppedWhileAway=true;
            // A notification can itself start a new service instance. Stop
            // this start ID even when the process has no radio launch token.
            retire();
            if(lifecycle.stop())stopSelf(start);
            return START_NOT_STICKY;
        }
        long token=i.getLongExtra("request",0);
        int type=i.getBooleanExtra("phone",false)?0:android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
        if(Build.VERSION.SDK_INT>=30)type|=android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        Intent chosen=lifecycle.latest(token,i);
        boolean refreshNeeded=false;
        Notification notification;
        try{
            notification=notification(chosen);
        }catch(RuntimeException unavailable){
            notification=i.getParcelableExtra("startupNotice");
            refreshNeeded=true;
        }
        try{
            if(type==0)startForeground(ID,notification);else startForeground(ID,notification,type);
        }catch(RuntimeException denied){
            boolean report=lifecycle.rejected(token);
            stopSelf(start);
            Main owner=Side.current.get();
            if(report&&owner!=null)owner.serviceUnavailable();
            return START_NOT_STICKY;
        }
        if(lifecycle.promoted(token))stopSelf(start);
        else if(lifecycle.canRefresh()){
            published=null;
            phone=i.getBooleanExtra("phone",false);active=this;syncPower(false);
            noticeRetry.reset(SystemClock.uptimeMillis());
            if(refreshNeeded)refresh(chosen);
        }
        return START_NOT_STICKY;
    }
    private int statusIcon(){
        // A renamed manifest can still have the original resource namespace.
        String namespace=getResources().getResourcePackageName(getApplicationInfo().icon);
        int icon=getResources().getIdentifier("conduit_status","drawable",namespace);
        return icon==0?android.R.drawable.ic_media_play:icon;
    }
    private NotificationText.State presentation(Intent i){
        boolean show=getSharedPreferences("journal",0).getBoolean(NotificationText.SHOW,true);
        String title=NotificationText.title(i.getStringExtra("status"),i.getStringExtra("group"),show);
        return new NotificationText.State(title,i.getBooleanExtra("test",false),i.getStringExtra("endPtt"),
            i.getStringExtra("audioAction"),i.getBooleanExtra("mute",true),SystemClock.elapsedRealtime(),
            i.getStringExtra("routeReason"));
    }
    private Notification notification(Intent i){return notification(i,presentation(i));}
    private Notification notification(Intent i,NotificationText.State view){
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,Main.class),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent close=PendingIntent.getService(this,1,new Intent(this,Pocket.class).setAction("stop"),PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder=new Notification.Builder(this,RadioNotifications.CHANNEL)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true)
            .setSmallIcon(statusIcon()).setContentTitle(view.title)
            .setContentText(view.detail).setOngoing(true)
            .setContentIntent(open);
        NotificationMute.add(this,builder,i);
        return builder.addAction(android.R.drawable.ic_menu_close_clear_cancel,"Stop Conduit",close).build();
    }
    public void onDestroy(){
        retire();
        // Once the service is gone a cached process may be frozen before
        // the scheduled release runs. Give this instance's token one last
        // synchronous attempt. A further failure keeps the bounded backoff.
        if(releaseFailures!=0){
            handler.removeCallbacks(retryRelease);
            tryRelease();
        }
        super.onDestroy();
    }
}
