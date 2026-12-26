package local.relay.voice;

import android.os.*;
import android.media.*;
import android.util.Log;
import java.io.*;
import java.util.Arrays;

/** Private echo and destination-bound PTT. */
final class Parrot {
    static native long create(boolean star);
    static native void free(long p);
    static native byte[] encode(long p,short[] samples);
    Main ui;
    Pocket.Held away;
    volatile int attempt;
    // The same press can outlive the Activity. Bind End PTT to its capture,
    // not to the screen or service that happened to publish the notification.
    private final AudioAction.Stop stopAction=new AudioAction.Stop();
    String offerStop(Master client){
        return active?stopAction.offer(client,client.tg,attempt):null;
    }
    boolean consumeStop(String token,Master client){
        return active&&stopAction.consume(token,client,client.tg,attempt);
    }
    volatile RadioSignal micLevel=new RadioSignal();
    private long began;
    private TalkTiming latestTiming;
    final TalkTiming.Recent recentTimings=new TalkTiming.Recent();
    String timingReport(){return latestTiming==null?null:latestTiming.report();}
    private final Runnable timerTask=this::refreshTimer;
    void pauseTimer(){main.removeCallbacks(timerTask);}
    void detach(Pocket.Held service){
        pauseTimer();
        if(active)callGuard=service.calls.transfer(callGuard);
        away=service;ui=null;
    }
    void attach(Main owner){
        if(active)callGuard=owner.calls.transfer(callGuard);
        ui=owner;away=null;
        if(active){
            ui.generation++;ui.held=ui.busy=true;
        }
    }
    private void post(int token,Runnable job){
        main.post(()->{if(active&&token==attempt)job.run();});
    }
    final Handler main=new Handler(Looper.getMainLooper());
    boolean down,waiting,active;
    // The button owner clears on release, before the codec finishes its tail.
    private boolean hardwareTest;
    boolean cancelOnPause(){return active&&session()&&!hardwareTest;}
    void cancelTest(){
        reset();
        ui.notice();
        ui.message("Test canceled");
    }
    volatile boolean pressed;
    private static final PttInput OFF=()->false;
    private volatile CallPause.PressGuard callGuard;
    private volatile PttInput input=OFF;
    private PttInput captureInput(){
        String id=ui==null?away.owner:ui.controls.owner;
        Handset radio=ui==null?away.radio:ui.link;
        if("motorola".equals(id))return radio==null?OFF:radio.press();
        PttInput press=()->true;
        if("ble".equals(id)){
            press=(ui==null?away.ble:ui.ble).press();
            if(press==null)return OFF;
        }
        return radio==null?press:radio.guardOtherInput(press);
    }
    // Press monitors the radio from its first header. Also bound the
    // preceding queue, Bluetooth route, recorder and initial capture waits.
    // The owner can move between Home and Pocket during any of them.
    static final long OPEN_MS=8000;
    final class Opening implements Runnable {
        final int token=attempt;
        final long deadline;
        final Master client=ui==null?away.client:ui.master;
        final long turn=client.reservedTurn();
        volatile boolean sent;
        Opening(long edge){deadline=edge+OPEN_MS;}
        boolean callerWon(){
            return !client.parrot&&client.channelTurn()!=turn&&!client.transmitting()&&!sent;
        }
        boolean valid(){return sent||SystemClock.elapsedRealtime()<deadline&&!callerWon();}
        void started(){
            sent=true;
            main.removeCallbacks(this);
        }
        @Override public void run(){
            if(active&&opening==this&&attempt==token&&!sent&&!yieldOpening(client))
                stop(pressed?"Microphone setup timed out • release PTT":"Released before speech • nothing sent");
        }
    }
    private volatile Opening opening;
    // The hold owns End PTT from the initial press. Only a successful
    // voice write can promote it to TX, even across a service handoff.
    boolean sentVoice(){
        Opening current=opening;
        return active&&current!=null&&current.token==attempt&&current.sent;
    }
    String pressBadge(){return sentVoice()?"TX":"MIC";}
    String pressStatus(){
        if(sentVoice())return "Transmitting";
        if(!pressed)return "Finishing";
        return began==0?"Opening mic":"Mic ready";
    }
    private void voiceStarted(){
        if(!sentVoice())return;
        if(ui==null)away.status(pressStatus());
        else{ui.notice();ui.update();}
    }
    // Main thread, resolving the current owner after any Home/service transfer.
    // Keep down latched until release. Worker checks also cover a delayed UI.
    boolean yieldOpening(Master client){
        Opening current=opening;
        if(!active||current==null||current.token!=attempt||current.client!=client||!current.callerWon())return false;
        stop(down?"Channel busy • release PTT":"Channel busy • nothing sent");
        return true;
    }
    Opening watchOpening(long edge){
        Opening current=new Opening(edge);
        opening=current;
        main.postDelayed(current,Math.max(0,current.deadline-SystemClock.elapsedRealtime()));
        return current;
    }
    private boolean holding(int token){
        Opening current=opening;
        return pressed&&input.getAsBoolean()&&callGuard.clear()&&attempt==token
            &&current!=null&&current.token==token&&current.valid();
    }

    // This object follows the session into the service and back to the screen.
    private final ControlAccess.KeyHistory keys=new ControlAccess.KeyHistory();
    boolean releaseSide(android.view.KeyEvent event,boolean latched){
        boolean timed=event!=null&&!event.isCanceled();
        return keys.releaseSide(timed?event.getDownTime():0,timed?event.getEventTime():0,SystemClock.uptimeMillis(),latched);
    }
    boolean allowSideCopy(){return keys.allowSideCopy();}
    boolean sideDown(long down,int repeats){
        return keys.sideDown(down,repeats,SystemClock.uptimeMillis());
    }
    void retireMenuKeys(){keys.interrupt(SystemClock.uptimeMillis());}
    void keyReleased(int slot){keys.released(slot,SystemClock.uptimeMillis());}
    boolean freshKey(int slot,long down){
        return keys.fresh(slot,down,SystemClock.uptimeMillis());
    }
    Parrot(Main m){ui=m;keys.interrupt(SystemClock.uptimeMillis());}
    boolean session(){return ui.master!=null && ui.master.parrot;}
    int seconds=180;
    boolean flashWarning=true;
    // Main thread only. The worker and safety timeout own the transmission deadline.
    void refreshTimer(){
        pauseTimer();
        if(ui==null||!ui.visible||!active||!pressed||began==0||session())return;
        long ms=Math.max(0,SystemClock.elapsedRealtime()-began);
        android.widget.TextView timer=ui.talk.getVisibility()==android.view.View.VISIBLE?ui.talk:ui.hint;
        timer.setText(TimerFace.text((int)(ms/1000),seconds));
        timer.setTextColor(ms>=TimerFace.WARNING*1000L?ui.white:ui.base);
        timer.setBackground(ui.shape(TimerFace.color(ms,flashWarning),18));
        long delay=TimerFace.nextDelay(ms,seconds,flashWarning);
        if(delay>0)main.postDelayed(timerTask,delay);
    }
    void interruptInput(){
        keys.interrupt(SystemClock.uptimeMillis());
        Handset radio=ui!=null?ui.link:away.radio;
        if(radio!=null)radio.interruptInput();
        (ui!=null?ui.ble:away.ble).interruptInput();
    }
    // A path warning revokes capture, but a surviving socket can still
    // deliver a reply. Only ending the session should cancel that wait.
    boolean pathChanged(){
        boolean talking=active;
        if(talking)reset();else interruptInput();
        return talking;
    }
    String testStatus(){
        return waiting?"Sent to 9990 • waiting for echo":"Parrot ready • hold PTT to test";
    }
    void reset(){
        interruptInput();
        stopAction.clear();attempt++;input=OFF;opening=null;
        Master m=ui!=null?ui.master:away.client;
        if(m!=null){
            m.lockGroup();
            if(waiting)m.stopWaitingForEcho();
        }
        main.removeCallbacksAndMessages(null);waiting=pressed=false;
        if(active){active=false;if(ui!=null){ui.held=false;ui.busy=false;ui.generation++;}}
    }
    void click(){
        if(!ui.visible||!ui.ready||ui.form!=null||ui.dial.active)return;
        if(ui.listenOnly()){ui.message("Listen only • change in Settings → Push to talk");return;}
        if(ui.master==null&&!ui.busy){
            try{ui.login.connect(ui,true);}
            catch(Login.StationMismatch e){ui.message(e.getMessage());}
            catch(Exception e){ui.message("Save a working login before Parrot");}
        }else if(session()&&(waiting||active))cancelTest();
    }
    boolean available(){
        Master m=ui.master;
        return ui.watch.transmitHold()==null&&!ui.calls.active&&!ui.journal.companion()&&m!=null&&!m.checkingRoute()&&ui.online&&ui.ready&&!ui.switching&&!waiting&&!ui.rx.muted
            &&!m.listenOnly&&(m.star==null||m.star.writable)&&ui.allowed();
    }
    // Android canceled the gesture. Revoke the worker token before UP
    // so a codec tail cannot outlive an interrupted hardware press.
    void cancelKey(String key){
        if(active&&pressed&&key.equals(ui==null?away.owner:ui.controls.owner))
            stop("PTT canceled");
    }
    void edge(boolean value){edge(value,0);}
    void edge(boolean value,long downTime){
        if(down==value)return;
        down=value;
        CallPause calls=ui==null?away.calls:ui.calls;
        if(!value){
            pressed=false;
            pauseTimer();
            Opening current=opening;
            if(active&&current!=null&&!current.sent){
                // Let normal cleanup finish first. A blocked worker must
                // not keep the channel reserved for the whole TX limit.
                main.removeCallbacks(current);
                main.postDelayed(current,Math.min(MicReader.GAP_MS,
                    Math.max(0,current.deadline-SystemClock.elapsedRealtime())));
            }
            calls.released();
            return;
        }
        // The same KeyHistory follows the RS60 side button into Pocket.
        // Untimed accessory events retain their own admission checks.
        if("side".equals(ui==null?away.owner:ui.controls.owner))downTime=keys.sideDownTime();
        long up=Master.now();
        long edgeTime=SystemClock.elapsedRealtime();
        long pressSleep=edgeTime-up;
        if(calls.pressBlocked())return;
        PttInput press=captureInput();
        if(ui==null){
            if(active||waiting||!away.canTalk())return;
            if(away.client.parrot){
                if(!ControlAccess.dedicatedPtt(away.owner))return;
                Master.Reservation result=away.client.echoAdmission(downTime,press.receivedAt());
                if(result==Master.Reservation.READY)begin(away.client,10,edgeTime,pressSleep,press);
                else away.status(result.message);
                return;
            }
            seconds=away.service.getSharedPreferences("tx",0).getInt("maximum",180);
            flashWarning=away.service.getSharedPreferences("tx",0).getBoolean("flashWarning",true);
            Master.Reservation result=reserve(away.client,away.destination,downTime,press);
            if(result==Master.Reservation.READY)begin(away.client,seconds,edgeTime,pressSleep,press);
            else away.status(result.message);
            return;
        }
        Master m=ui.master;
        if(m==null||active||!ui.online||!ui.ready||ui.dial.active||ui.dial.pressed||ui.form!=null||ui.switching||!ui.allowed())return;
        if(!available()||ui.visible&&!ui.hasWindowFocus())return;
        if(m.parrot){
            if(ui.busy||!ui.visible&&!ControlAccess.dedicatedPtt(ui.controls.owner))return;
            Master.Reservation result=m.echoAdmission(downTime,press.receivedAt());
            if(result!=Master.Reservation.READY){ui.message(result.message);return;}
        }else{
            flashWarning=ui.getSharedPreferences("tx",0).getBoolean("flashWarning",true);
            seconds=ui.getSharedPreferences("tx",0).getInt("maximum",180);
            Master.Reservation result=ui.busy||ui.rx.receiving!=null?Master.Reservation.BUSY:
                reserve(m,ui.groups.selected,downTime,press);
            if(result!=Master.Reservation.READY){ui.message(result.message);return;}
        }
        begin(m,m.parrot?10:seconds,edgeTime,pressSleep,press);
    }
    Master.Reservation reserve(Master m,int destination,long downTime,PttInput press){
        if(destination==Destination.M17_ECHO)seconds=10;
        int group=m.star!=null?Destination.module(destination):destination;
        if(!m.unlockGroup(group,seconds,true))return Master.Reservation.UNAVAILABLE;
        // Accessory callbacks can wait behind a busy UI or a call-state
        // query. Check the original report against the caller's turnaround
        // inside the reservation lock, including time spent asleep.
        long received=press.receivedAt();
        Master.Reservation result=received!=0?m.reserveAccessory(received,SystemClock::elapsedRealtime):
                m.reserve(downTime,SystemClock::uptimeMillis);
        if(result!=Master.Reservation.READY)m.lockGroup();
        return result;
    }
    private void begin(Master connection,int max,long edgeTime,long pressSleep,PttInput press){
        micLevel=new RadioSignal();
        main.removeCallbacksAndMessages(null);active=pressed=true;began=0;
        int g=++attempt;
        watchOpening(edgeTime);
        callGuard=(ui==null?away.calls:ui.calls).pressGuard();
        hardwareTest=connection.parrot&&ControlAccess.dedicatedPtt(ui==null?away.owner:ui.controls.owner);
        input=press;
        Audio.Route route=ui==null?away.output:new Audio.Route(ui);
        TalkTiming timing=new TalkTiming(edgeTime,TxGain.live(connection).title,route.phone,route.headset);
        // Capture the route before dispatch. The worker can start after recovery.
        Press gate=new Press(connection,()->holding(g)&&SystemClock.elapsedRealtime()-timing.drained<max*1000L,max);
        Journal.ClipWriter writer=ui==null?away.writer:ui.journal.writer;
        java.util.concurrent.Executor worker=ui==null?away.worker:ui.worker;
        if(ui==null)away.status(pressStatus());
        else{
            ui.held=ui.busy=true;ui.generation++;
            ui.notice();ui.message(route.headset?"Opening Bluetooth mic…":ui.phone?"Opening device mic…":"Opening Motorola mic…");
        }
        main.postDelayed(()->{if(active&&attempt==g)stop("Timed out");},(max+5)*1000L);
        worker.execute(()->{
            timing.worker=SystemClock.elapsedRealtime();
            long started=System.currentTimeMillis();
            gate.monitor(MicReader.GAP_MS,pressSleep,()->{
                String reason=gate.awake()?"Microphone timed out • release PTT":"Device woke • release PTT";
                post(g,()->stop(reason));
            });
            gate.monitorRelease(()->canFinish(g),()->post(g,()->{
                if(!canFinish(g))stop("PTT canceled");
                else if(!yieldOpening(connection))finish(connection,started,
                    holding(g)&&gate.count>0&&!connection.parrot?gate.limit:gate.count,max);
            }));
            try{
                int sent;
                try(PcmFilter.Trim trim=new PcmFilter.Trim(TxGain.live(connection).read(route.app))){
                    sent=transmit(connection,g,max,route,writer,timing,gate);
                }
                if(!gate.expired())post(g,()->{if(!yieldOpening(connection))finish(connection,started,sent,max);});
            }catch(Exception e){
                if(gate.expired())return; // The timer already owns cleanup.
                Log.w("RelayVoice","Voice input stopped");
                post(g,()->{if(!yieldOpening(connection))stop("Stopped • "+e.getMessage());});
            }
        });
    }
    private void stop(String message){
        reset();
        if(ui==null){
            // Never publish a driver exception on the lock screen.
            away.status(message.startsWith("Stopped • ")?(down?"Stopped · Release PTT":"Stopped"):message);
            away.rx.resume();
        }
        else{ui.notice();ui.message(message);ui.rx.resume();}
    }
    private void finish(Master connection,long started,int sent,int max){
        stopAction.clear();main.removeCallbacksAndMessages(null);active=pressed=false;input=OFF;opening=null;
        if(ui!=null)ui.held=ui.busy=false;
        if(!connection.parrot){
            boolean timeout=sent>=Press.limit(connection,max);
            if(timeout)connection.lockGroup();
            connection.releaseGroup();
            if(ui==null){away.listening();away.rx.resume();return;}
            if(sent>0)ui.journal.sent(connection,started);
            ui.notice();ui.message(timeout?"Maximum reached • release PTT":sent==0?"Released early • nothing sent":"Sent • "+connection.target());
            ui.rx.resume();return;
        }
        // The screen can disappear during capture and return before the
        // echo. Resolve the current owner again on every delayed callback.
        Incoming rx=ui==null?away.rx:ui.rx;
        if(ui!=null)ui.notice();
        rx.resume();
        if(rx.playing!=null){
            if(ui==null)away.listening();
            return;
        }
        if(sent==0){
            if(ui==null)away.listening();else ui.message("Released before speech • nothing sent");
            return;
        }
        waiting=true;
        if(ui==null)away.listening();else ui.message("Sent to 9990 • waiting for echo");
        main.postDelayed(()->{
            if(waiting){
                waiting=false;
                boolean missed=connection.stopWaitingForEcho();
                if(ui==null){
                    if(missed)away.status("No echo received");else away.listening();
                }else if(missed)ui.message("No echo received");
                else ui.update();
            }
        },19000);
    }
    void received(){
        if(waiting){waiting=false;main.removeCallbacksAndMessages(null);}
    }
    private boolean canFinish(int token){
        PttInput captured=input;
        return captured!=OFF&&captured.canFinish()&&callGuard.clear()&&attempt==token;
    }
    boolean audioActive(int token,Press gate){
        // Release during setup cancels even a pending SCO request. After the
        // first packet a normal release still needs the codec tail and end tone.
        return !gate.expired()&&gate.awake()&&(gate.count>0?canFinish(token):holding(token));
    }
    int transmit(Master link,int g,int max,Audio.Route route,Journal.ClipWriter writer,TalkTiming timing,Press gate)throws Exception{
        Opening current=opening;
        RadioSignal meter=micLevel;
        if(!holding(g))return 0;
        gate.requireAwake();
        Codec2 m17=link.m17!=null?new Codec2(true,true):null;
        YsfVoice dn=link.ysf!=null||link.nxdn!=null?new YsfVoice(true,link.nxdn!=null):null;
        Imbe imbe=link.p25!=null?new Imbe(true):null;
        PcmFilter iax=link.iax!=null?new PcmFilter():null;
        long codec=link.el==null&&iax==null&&imbe==null&&dn==null&&m17==null?create(link.star!=null):0;
        if(link.el==null&&iax==null&&imbe==null&&dn==null&&m17==null&&codec==0)throw new IOException("Encoder unavailable");
        int sent=0;
        VoiceClip recording=null;
        try(Audio a=route.output(()->audioActive(g,gate))){
            a.onCall=()->post(g,()->(ui==null?away.calls:ui.calls).workerInterrupted());
            if(!holding(g))return 0;
            recording=writer.transmission(link);
            timing.routeStart=SystemClock.elapsedRealtime();
            a.talkTiming=timing;
            if(route.app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)!=android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw new IOException("Allow microphone access in Android settings");
            a.check();
            AudioRecord r=TalkStartup.prepare(route.phone,()->{
                a.openForTalk();
                timing.routeReady=SystemClock.elapsedRealtime();
            },()->{
                if(!holding(g))throw new IOException("Stopped");
                AudioRecord built=new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(Math.max(16000,2*AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT))).build();
                timing.recorderBuilt=SystemClock.elapsedRealtime();
                return built;
            },built->AudioCleanup.safe(built::release));
            try(MicPolicy policy=a.micPolicy(r);Press turn=gate){
                a.check();
                checkDestination(link);
                a.require(r.setPreferredDevice(a.mic),route.phone?"No device mic":"No headset mic");
                a.check();r.startRecording();
                timing.recorderStarted=SystemClock.elapsedRealtime();
                ReadyCue cue=a.readyCue(input);
                timing.tone=cue.style;
                a.prepareTalkCue(cue);
                timing.cuePrepared=SystemClock.elapsedRealtime();
                MicReader input=Audio.reader(r,()->holding(g));
                MicReader.Check routeCheck=a::check;
                MicReader.Check micCheck=()->verify(a,r);
                input.checkPartial=()->policy.verifyRoute(false,routeCheck);
                int samples=link.interval()*16;
                short[] chunk=new short[samples];
                // Probe in 20 ms slices independent of network burst size.
                // Give slower Android routes the old 120 ms settling budget.
                for(int i=0;i<6;i++){
                    if(!holding(g))return 0;
                    if(!input.fill(chunk,320))return 0;
                    if(i==0)timing.firstSamples=SystemClock.elapsedRealtime();
                    if(micReady(a,r))break;
                }
                verify(a,r);
                policy.confirmInput(a.mic);
                timing.verified=SystemClock.elapsedRealtime();
                if(!holding(g))return 0;
                checkDestination(link);
                gate.requireAwake();
                a.playReady(cue,timing);
                if(!input.afterCue(chunk,()->{
                    policy.verifyRoute(true,micCheck);
                    checkDestination(link);
                }))return 0;
                long start=SystemClock.elapsedRealtime();
                timing.drained=start;
                post(g,()->{
                    if(!holding(g)||!gate.awake())return;
                    began=start;
                    if(ui==null)away.status(pressStatus());
                    else{
                        ui.message("Speak now • "+(link.parrot?"private 9990":link.target())+" • "+max+" s max");
                    }
                });
                Press.Check checkInput=()->policy.verifyRoute(false,micCheck);
                input.checkPartial=checkInput::verify;
                Press.Check beforeSend=()->{
                    policy.verifyBurst(gate.count,micCheck);
                    if(holding(g))input.requireFresh();
                };
                Press.Check beforeWrite=()->{
                    if(policy.interrupted()||a.outputInterrupted())throw new IOException("Audio route changed");
                    input.requireFresh();
                };
                // EchoLink emits one packet per four 20 ms GSM inputs. Keep
                // listening until the first complete packet can be submitted.
                short[] opening=openingBuffer(chunk,link.el!=null);
                capture:while(holding(g) && sent<gate.limit && SystemClock.elapsedRealtime()-start<max*1000L){
                    short[] burst=sent==0?opening:chunk;
                    if(!input.fill(burst,burst.length)||!holding(g))break;
                    if(SystemClock.elapsedRealtime()-start>=max*1000L)break;
                    cue.clean(burst);
                    meter.sample(burst,0,burst.length);
                    for(int offset=0;offset<burst.length;offset+=samples){
                        if(burst!=chunk)System.arraycopy(burst,offset,chunk,0,samples);
                        byte[] data=link.el!=null?EchoLink.pack(chunk):iax!=null?IaxLink.pack(iax.microphone(chunk)):imbe!=null?imbe.microphone(chunk):dn!=null?dn.microphone(chunk):m17==null?encode(codec,chunk):m17.microphone(chunk);
                        if(!holding(g)||!turn.put(data,beforeSend,beforeWrite))break capture;
                    }
                    input.markSent();
                    boolean first=sent==0;
                    sent=gate.count;
                    if(first){
                        current.started();
                        timing.sent(SystemClock.elapsedRealtime());
                        post(g,this::voiceStarted);
                        // A canceled or interrupted startup must not erase the last complete press.
                        if(timing.report()!=null)post(g,()->{latestTiming=timing;recentTimings.add(timing);});
                    }
                    if(recording!=null)recording.add(burst);
                }
                boolean limited=holding(g);
                if(limited&&sent>0&&!link.parrot)sent=gate.limit;
                // Flush only encoder lookahead with silence. Do not collect audio after release.
                if(sent>0 && !gate.expired() && gate.awake() && canFinish(g) && input.tailFresh()){
                    Arrays.fill(chunk,(short)0);
                    if(imbe!=null){
                        // P25 stops capture before sending its paced silence.
                        // Verify the actual recorder while its port is still visible.
                        policy.verifyRoute(true,micCheck);
                        r.stop();
                        if(gate.beginP25Tail())link.p25.drain(imbe,gate.count,()->!gate.expired()&&gate.awake()&&canFinish(g)&&a.normalMode(),
                            ()->!gate.expired()&&gate.awake()&&!a.outputInterrupted()&&!policy.interrupted()&&canFinish(g)&&input.tailFresh());
                    }else{
                        byte[] tail=link.el!=null?new byte[640]:iax!=null?IaxLink.pack(iax.microphone(chunk)):
                            dn!=null?dn.microphone(chunk):m17==null?encode(codec,chunk):m17.microphone(chunk);
                        gate.tail(tail,()->policy.verifyRoute(true,micCheck),()->canFinish(g)&&!a.outputInterrupted()&&!policy.interrupted()&&input.tailFresh());
                    }
                }
            }finally{
                AudioCleanup.safe(r::release);
            }
            gate.requireAwake();
            if(gate.expired())throw new IOException("Microphone timed out");
            if(sent>0 && canFinish(g)){
                short[] end=new short[1120];
                for(int i=0;i<end.length;i++)end[i]=(short)(2500*Math.sin(2*Math.PI*520*i/16000)*Math.sin(Math.PI*i/end.length));
                a.play(end,16000,a.speaker);
            }

        }catch(IOException e){
            if(!holding(g)&&sent==0)return 0;
            throw e;
        }finally{if(iax!=null)iax.close();else if(imbe!=null)imbe.close();else if(dn!=null)dn.close();else if(m17!=null)m17.close();else if(codec!=0)free(codec);if(recording!=null)writer.accept(recording);}
        return sent;
    }
    static short[] openingBuffer(short[] frame,boolean echoLink){
        return echoLink?new short[4*frame.length]:frame;
    }
    private static void checkDestination(Master link)throws IOException{
        if(link.parrot){
            if(!link.canBeginEcho())throw new IOException("Parrot offline");
        }else if((link.el!=null&&!link.el.readyForPress())||!link.canStart()){
            throw new IOException("Group busy");
        }
    }
    private static boolean micReady(Audio a,AudioRecord r)throws IOException{
        AudioDeviceInfo d=r.getRoutedDevice();
        boolean ready=r.getRecordingState()==AudioRecord.RECORDSTATE_RECORDING&&a.routedMic(d);
        // Audio.check already checks the legacy SCO link or modern route lease.
        // Keep it after the recorder reads so a delayed reply cannot authorize TX.
        a.check();
        return ready;
    }
    private static void verify(Audio a,AudioRecord r)throws IOException{
        a.require(micReady(a,r),"Mic route lost");
    }
    static void checkCodec(){
        long tx=create(true),rx=Main.starDecoder();
        try{
            short[] input=new short[320];int top=0;
            for(int i=0;i<input.length;i++)input[i]=(short)(5000*Math.sin(i*.11));
            for(int i=0;i<30;i++){
                byte[] b=encode(tx,input);
                if(b==null||b.length!=9)throw new IllegalStateException();
                for(short v:Main.starFrame(rx,b))top=Math.max(top,Math.abs((int)v));
            }
            if(top==0)Log.w("RelayVoice","D-STAR codec check silent");
        }finally{free(tx);Main.freeStar(rx);}
        long encoder=create(false),decoder=Main.newDecoder();int peak=0;
        try{
            short[] sine=new short[960];
            for(int i=0;i<sine.length;i++)sine[i]=(short)(5000*Math.sin(i*.11));
            for(int i=0;i<12;i++){
                byte[] b=encode(encoder,sine);
                if(b==null||b.length!=27)throw new IllegalStateException();
                for(short s:Main.chunk(decoder,b))peak=Math.max(peak,Math.abs((int)s));
            }
            if(peak==0)Log.w("RelayVoice","DMR codec check silent");
        }finally{free(encoder);Main.freeDecoder(decoder);}
    }
}
