package local.relay.voice;
import android.media.*;
import android.content.*;
import android.os.*;
import java.io.IOException;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

final class Audio implements AutoCloseable {
    static final HandsetVolume handsetVolume=new HandsetVolume();
    // Android 16 folds Bluetooth headset volume into the voice call stream.
    static int headsetStream(){return Build.VERSION.SDK_INT>=36?AudioManager.STREAM_VOICE_CALL:6;}
    private boolean primingHeadset;
    private void prepareVolume()throws Exception{
        int stream=headsetStream();
        handsetVolume.prepare(new HandsetVolume.Port(){
            public void check()throws IOException{
                Audio.this.check();
                AudioDeviceInfo d=track.getRoutedDevice();
                require(routedSpeaker(d),"Output changed");
            }
            public int maximum(){return am.getStreamMaxVolume(stream);}
            public int level(){return am.getStreamVolume(stream);}
            public void set(int level){am.setStreamVolume(stream,level,0);}
            public void pause()throws InterruptedException{Thread.sleep(10);}
        });
    }
    final Context owner;
    final boolean phone,headset;
    final String address;
    final int boost;
    final CallPause calls;
    // A receive stream can outlive the Activity that started it.
    static final class Route {
        final Context app;
        final boolean phone,headset;
        final String address;
        final int boost;
        Route(Main ui){this(ui,ui.builtIn(),ui.address,ui.boost,ui.headset);}
        Route(Context context,boolean phone,String address,int boost){this(context,phone,address,boost,false);}
        private Route(Context context,boolean phone,String address,int boost,boolean headset){
            this.headset=headset;
            app=context.getApplicationContext();this.phone=phone;this.address=address;this.boost=boost;
        }
        void post(Runnable action){app.getMainExecutor().execute(action);}
        Audio output(BooleanSupplier active){return new Audio(this,active);}
    }
    private Audio(Route route,BooleanSupplier active){
        owner=route.app;phone=route.phone;headset=route.headset;address=route.address;boost=route.boost;calls=null;
        am=owner.getSystemService(AudioManager.class);this.active=active;
    }
    final AudioManager am;
    final BooleanSupplier active;
    AudioDeviceInfo speaker,mic,ear;
    static final boolean XP8=Xp8Audio.supported(Build.MANUFACTURER,Build.MODEL);
    boolean builtInSpeaker(){return phone&&speaker!=null&&speaker.getType()==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;}
    static AudioDeviceInfo wiredPort(AudioDeviceInfo[] devices,boolean output){
        for(AudioDeviceInfo d:devices)
            if(d.getType()==AudioDeviceInfo.TYPE_WIRED_HEADSET&&(output?d.isSink():d.isSource()))return d;
        return null;
    }
    MicPolicy micPolicy(AudioRecord recorder){
        return new MicPolicy(recorder,lease,phone?null:speaker,phone||headset?null:address);
    }
    boolean routedMic(AudioDeviceInfo actual){
        if(!phone&&!headset)return MicPolicy.handsetPort(mic,actual,speaker,address);
        return MicPolicy.samePort(mic,actual,lease,headset?speaker:null);
    }
    private boolean routedSpeaker(AudioDeviceInfo actual){
        if(!phone&&!headset)return MicPolicy.handsetPort(speaker,actual,mic,address);
        return MicPolicy.samePort(speaker,actual,lease,mic);
    }
    VoiceHeadset lease;
    boolean requested,changed;
    private static volatile long lastRelease;
    // Only a silent priming track may be retried on an unsettled system route.
    private void prime(AudioDeviceInfo device,int length)throws Exception{
        short[] silence=new short[length];
        for(int attempt=0;;attempt++){
            check();
            try{play(silence,RATE,device,null,true,headset&&device==speaker);return;}
            catch(IOException e){
                if(attempt>=2||!"Output changed".equals(e.getMessage()))throw e;
                Thread.sleep(120L*(attempt+1));
            }
        }
    }
    AudioTrack track;
    BooleanSupplier interrupt;
    static final int RATE=16000;
    Audio(Main m,BooleanSupplier a){
        headset=m.headset;phone=m.builtIn();owner=m;address=m.address;boost=m.boost;calls=m.calls;am=calls.service();active=a;
    }
    void require(boolean ok,String msg)throws IOException{
        if(!ok)throw new IOException(msg);
    }
    Runnable onCall;
    boolean outputInterrupted(){return lease!=null&&lease.interrupted();}
    boolean normalMode(){return AudioGuard.normal(am,onCall);}
    void check()throws IOException{check(false);}
    private void check(boolean beforeDecode)throws IOException{
        require(active.getAsBoolean(),"Stopped");
        AudioGuard.check(am,calls,onCall,changed);
        if(lease!=null){
            if(beforeDecode)lease.beforeDecode();
            else lease.verify();
        }
        // A release or session cancellation may have raced the audio service.
        require(active.getAsBoolean(),"Stopped");
    }
    static MicReader reader(AudioRecord record,BooleanSupplier held){
        return new MicReader((data,offset,count)->record.read(data,offset,count,AudioRecord.READ_NON_BLOCKING),
            held,SystemClock::elapsedRealtime,Thread::sleep);
    }
    boolean matches(AudioDeviceInfo d){
        String a=d.getAddress();
        return a==null || a.isEmpty() || a.equals("00:00:00:00:00:00") || a.equalsIgnoreCase(address);
    }
    void open()throws Exception{open(false);}
    void open(boolean prompt)throws Exception{open(prompt,false,false);}
    TalkTiming talkTiming;
    private static final int TALK_SILENCE=640;
    private long warmupEnd;
    // Only the built-in speaker is independent of the capture route.
    // Bluetooth must complete its route negotiation before opening the mic.
    void finishTalkWarmup()throws Exception{
        if(!phone)return;
        require(track!=null&&warmupEnd!=0,"Speaker not ready");
        try{
            check();
            AudioDeviceInfo d=track.getRoutedDevice();
            if(d!=null)require(d.getId()==speaker.getId(),"Output changed");
            awaitStatic(TALK_SILENCE,speaker,null,false,false,warmupEnd);
            check();
        }finally{warmupEnd=0;releaseTrack(false);}
    }
    void openForTalk()throws Exception{open(false,false,true);}
    void openRecordingOutput()throws Exception{open(false,true,false);}
    private void open(boolean prompt,boolean outputOnly,boolean talk)throws Exception{
        open(prompt,outputOnly,talk,false,null);
    }
    VoiceHeadset.Endpoint openStream(VoiceHeadset.Endpoint previousSpeaker)throws Exception{
        open(false,false,false,true,previousSpeaker);
        if(phone)return null;
        return lease!=null?lease.speaker:new VoiceHeadset.Endpoint(speaker.getId(),speaker.getType(),speaker.getAddress());
    }
    private void open(boolean prompt,boolean outputOnly,boolean talk,boolean streaming,VoiceHeadset.Endpoint previousSpeaker)throws Exception{
        check();
        if(headset&&Build.VERSION.SDK_INT>=31){
            require(am.getActiveRecordingConfigurations().isEmpty(),"Close other voice apps");
            if(talkTiming!=null)talkTiming.scoStart=SystemClock.elapsedRealtime();
            HeadsetPort.start(this,previousSpeaker,!(streaming||outputOnly||prompt),streaming);
            if(talkTiming!=null)talkTiming.scoReady=SystemClock.elapsedRealtime();
            if(!streaming)prime(speaker,prompt||talk?2400:4000);
            check();
            return;
        }
        AudioDeviceInfo[] devices=phone&&outputOnly?am.getDevices(AudioManager.GET_DEVICES_OUTPUTS):
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS|AudioManager.GET_DEVICES_INPUTS);
        for(AudioDeviceInfo d:devices){
            if(phone){
                if(d.isSource()&&d.getType()==AudioDeviceInfo.TYPE_BUILTIN_MIC&&mic==null)mic=d;
                if(d.isSink()&&d.getType()==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)speaker=d;
                continue;
            }
            if(d.getType()==AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)ear=d;
            if(d.getType()!=AudioDeviceInfo.TYPE_BLUETOOTH_SCO || (!headset&&!matches(d)))continue;
            if(d.isSink()){require(speaker==null,"Multiple headsets");speaker=d;}
            if(d.isSource()){require(mic==null,"Multiple headset mics");mic=d;}
        }
        if(phone){
            if(XP8){
                AudioDeviceInfo out=wiredPort(devices,true),in=wiredPort(devices,false);
                Xp8Audio.Route selection=Xp8Audio.select(out!=null,in!=null,outputOnly);
                require(selection!=Xp8Audio.Route.WAIT,"Check wired handset connection");
                if(selection==Xp8Audio.Route.WIRED){speaker=out;mic=in;}
            }
            require(speaker!=null&&(outputOnly||mic!=null),"Device audio unavailable");
            require(!am.isBluetoothScoOn(),"Bluetooth voice busy");
            if(talk){
                // AudioTrack progresses on its own while the recorder starts.
                // The enclosing Audio resource owns it even on early release.
                warmupEnd=startStatic(new short[TALK_SILENCE],RATE,speaker,null);
            }else play(new short[1600],RATE,speaker,null,true,!builtInSpeaker());
            return;
        }
        boolean speakerOnly=streaming&&!headset&&MicPolicy.identifiedHandset(speaker,address);
        require(speaker!=null && (mic!=null||speakerOnly),headset?"Connect a Bluetooth headset with call audio":"Connect the Motorola headset");
        if(headset){
            VoiceHeadset.Endpoint output=new VoiceHeadset.Endpoint(speaker.getId(),speaker.getType(),speaker.getAddress());
            output.checkReopen(previousSpeaker);
            require(output.pairsWith(new VoiceHeadset.Endpoint(mic.getId(),mic.getType(),mic.getAddress())),
                "Bluetooth mic and speaker do not match");
        }else if(previousSpeaker!=null){
            new VoiceHeadset.Endpoint(speaker.getId(),speaker.getType(),speaker.getAddress())
                .checkHandsetReopen(previousSpeaker,address);
        }
        // After cutting off a call, let the Bluetooth service finish releasing its old route.
        long wait=SystemClock.elapsedRealtime()+800;
        while((am.isBluetoothScoOn()||SystemClock.elapsedRealtime()-lastRelease<190)&&SystemClock.elapsedRealtime()<wait){
            check();Thread.sleep(15);
        }
        require(!am.isBluetoothScoOn() && am.getActiveRecordingConfigurations().isEmpty(),"Audio is busy • close other voice apps");
        require(ear!=null||headset,"No route reset available");
        // The RS60 may report SCO while the driver is still on the phone.
        // Exercise the earpiece with silence before EVERY new voice link.
        if(talkTiming!=null)talkTiming.resetStart=SystemClock.elapsedRealtime();
        if(ear!=null)prime(ear,2400);
        if(talkTiming!=null)talkTiming.scoStart=SystemClock.elapsedRealtime();
        IntentFilter sco=new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
        AudioGuard.connectSco(this::check,()->{am.startBluetoothSco();requested=true;},()->{
            Intent state=owner.registerReceiver(null,sco);
            return state!=null&&state.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE,-1)==AudioManager.SCO_AUDIO_STATE_CONNECTED;
        },()->{am.setBluetoothScoOn(true);changed=true;},SystemClock::elapsedRealtime,Thread::sleep);
        if(talkTiming!=null)talkTiming.scoReady=SystemClock.elapsedRealtime();
        // Use the short prompt warmup for PTT. Mic validation and the
        // ready cue still run before the first live burst.
        primingHeadset=!headset;
        try{if(!headset||!streaming)prime(speaker,prompt||talk?2400:4000);}
        finally{primingHeadset=false;}
        if(!headset)require(!handsetVolume.pending(),"Check Motorola volume");
        check();
    }
    void play(short[] samples,int rate,AudioDeviceInfo target)throws Exception{
        play(samples,rate,target,null);
    }
    void play(short[] samples,int rate,AudioDeviceInfo target,TalkTiming timing)throws Exception{
        play(samples,rate,target,timing,true,false);
    }
    private void play(short[] samples,int rate,AudioDeviceInfo target,TalkTiming timing,boolean settle,boolean verifyOutput)throws Exception{
        try{
            long end=startStatic(samples,rate,target,timing);
            awaitStatic(samples.length,target,timing,settle,verifyOutput,end);
        }finally{releaseTrack(false);}
    }
    private long startStatic(short[] samples,int rate,AudioDeviceInfo target,TalkTiming timing)throws Exception{
        prepareStatic(samples,rate,target);
        return playPrepared(samples.length,rate,timing);
    }
    private void prepareStatic(short[] samples,int rate,AudioDeviceInfo target)throws Exception{
        require(track==null,"Speaker already active");
        check();
        AudioFormat f=new AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
        track=new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(phone?AudioAttributes.USAGE_MEDIA:AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).setAudioFormat(f)
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.length*2).build();
        require(track.setPreferredDevice(target),"Output unavailable");
        require(trackResult(track.write(samples,0,samples.length))==samples.length,"Playback failed");
    }
    private long playPrepared(int length,int rate,TalkTiming timing)throws Exception{
        check();
        if(timing!=null)timing.cueStart=SystemClock.elapsedRealtime();
        track.play();
        return SystemClock.elapsedRealtime()+1500+length*1000L/rate;
    }
    private void awaitStatic(int length,AudioDeviceInfo target,TalkTiming timing,boolean settle,
                             boolean verifyOutput,long end)throws Exception{
        boolean confirmed=false;
        while(track.getPlaybackHeadPosition()<length){
            if(interrupt!=null && interrupt.getAsBoolean()){track.stop();return;}
            check();
            AudioDeviceInfo d=track.getRoutedDevice();
            if(d!=null){
                require(!phone&&target==speaker?routedSpeaker(d):d.getId()==target.getId(),"Output changed");
                confirmed=true;
            }
            if(primingHeadset&&d!=null&&handsetVolume.pending())prepareVolume();
            require(SystemClock.elapsedRealtime()<end,"Playback timed out");
            Thread.sleep(15);
        }
        if(verifyOutput)require(confirmed,"Output changed");
        if(timing!=null){
            timing.cueEnd=SystemClock.elapsedRealtime();
            AudioGuard.settleCue(this::check,SystemClock::elapsedRealtime,Thread::sleep);
        }else if(settle)Thread.sleep(55);
    }
    ReadyCue readyCue(PttInput press){
        SharedPreferences prefs=owner.getSharedPreferences("journal",0);
        boolean own=PttInput.useOwnTone(press,prefs.getBoolean("tidMicToneOnly",false));
        return new ReadyCue(own?ReadyCue.Style.NONE:toneStyle(prefs,phone,headset));
    }
    static ReadyCue.Style toneStyle(SharedPreferences prefs,boolean phone,boolean headset){
        if(headset)return ReadyCue.Style.of(prefs.getBoolean("headsetPermit",false),prefs.getBoolean("headsetSilent",false));
        return toneStyle(prefs,phone);
    }
    static ReadyCue.Style toneStyle(SharedPreferences prefs,boolean phone){
        return ReadyCue.Style.of(prefs.getBoolean(ReadyCue.Style.permitKey(phone),false),
            prefs.getBoolean(ReadyCue.Style.silentKey(phone),false));
    }
    private ReadyCue prepared;
    private int preparedLength;
    // Let the recorder accumulate its first probe while we prepare the local
    // tone. Only playReady may start it after mic and channel validation.
    void prepareTalkCue(ReadyCue cue)throws Exception{
        if(!phone)return;
        finishTalkWarmup();
        if(cue.style==ReadyCue.Style.NONE)return;
        short[] samples=cue.sound(true,false);
        prepareStatic(samples,RATE,speaker);
        preparedLength=samples.length;
        prepared=cue;
    }
    void playReady(ReadyCue cue,TalkTiming timing)throws Exception{
        if(prepared!=null){
            try{
                require(cue==prepared&&timing!=null&&phone,"Talk tone changed");
                long end=playPrepared(preparedLength,RATE,timing);
                awaitStatic(preparedLength,speaker,timing,true,false,end);
            }finally{prepared=null;releaseTrack(false);}
            return;
        }
        if(cue.style==ReadyCue.Style.NONE){
            check();
            if(timing!=null)timing.skipCue(SystemClock.elapsedRealtime());
            return;
        }
        play(cue.sound(phone,timing==null),RATE,speaker,timing);
    }
    short[] capture(BooleanSupplier held,Runnable ready,PttInput press)throws Exception{
        int min=AudioRecord.getMinBufferSize(RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
        if(owner.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)!=android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new IOException("Allow microphone access in Android settings");
        AudioRecord r=new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(Math.max(min*2,16000)).build();
        try(MicPolicy policy=micPolicy(r)){
            require(r.setPreferredDevice(mic),"Input unavailable");
            check();r.startRecording();
            require(r.getRecordingState()==AudioRecord.RECORDSTATE_RECORDING,"Microphone blocked");
            MicReader input=reader(r,held);
            input.checkPartial=()->{check();policy.check(false);};
            MicReader.Check inputRoute=()->require(routedMic(r.getRoutedDevice()),"Wrong mic • recording stopped");
            short[] scratch=new short[320],data=new short[RATE*15];
            ReadyCue cue=readyCue(press);
            int size=0,peak=0;
            long end=SystemClock.elapsedRealtime()+18000;
            for(int frame=0;size<data.length && held.getAsBoolean();frame++){
                check();
                int n=Math.min(scratch.length,data.length-size);
                if(!input.fill(scratch,n))break;
                require(n>0 && SystemClock.elapsedRealtime()<end,"Audio input failed");
                if(frame<5)continue;
                if(frame==5){
                    inputRoute.verify();
                    policy.confirmInput(mic);
                    playReady(cue,null);
                    if(!input.afterCue(scratch,()->{
                        policy.verifyRoute(true,()->{
                            inputRoute.verify();
                            require(r.getRecordingState()==AudioRecord.RECORDSTATE_RECORDING,"Mic route lost");
                            check();
                        });
                    }))break;
                    ready.run();
                    continue;
                }
                policy.verifyRoute(frame==6,inputRoute);
                cue.clean(scratch);
                for(int i=0;i<n;i++)peak=Math.max(peak,Math.abs((int)scratch[i]));
                System.arraycopy(scratch,0,data,size,n);size+=n;
            }
            require(size>=3200,"Hold until ready and speak");
            require(peak>16,"No mic signal • try again");
            return Arrays.copyOf(data,size);
        }finally{AudioCleanup.safe(r::release);}
    }
    private void releaseTrack(boolean streaming){
        AudioTrack current=track;track=null;
        if(current!=null)AudioCleanup.release(current,streaming);
    }
    public void close(){
        releaseTrack(false);
        if(lease!=null){lease.close();lease=null;}
        if(requested){
            requested=false;
            try{AudioCleanup.disconnect(am,changed);}
            finally{changed=false;lastRelease=SystemClock.elapsedRealtime();}
        }
    }
    // This executor also runs setup and other work. Limit audio scheduling
    // to the live stream and keep playback usable if Android declines it.
    void stream(Incoming.Playback playback,long decoder)throws Exception{
        int original=android.os.Process.THREAD_PRIORITY_AUDIO;
        if(!playback.replay){
            try{
                int value=android.os.Process.getThreadPriority(android.os.Process.myTid());
                if(value>android.os.Process.THREAD_PRIORITY_AUDIO){
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
                    original=value;
                }
            }catch(IllegalArgumentException|SecurityException ignored){}
        }
        try{writeStream(playback,decoder);}
        finally{
            if(original!=android.os.Process.THREAD_PRIORITY_AUDIO){
                try{android.os.Process.setThreadPriority(original);}
                catch(IllegalArgumentException|SecurityException ignored){}
            }
        }
    }
    static int trackResult(int result)throws Incoming.DeadTrack{
        if(result==AudioTrack.ERROR_DEAD_OBJECT)throw new Incoming.DeadTrack();
        return result;
    }
    static StreamSink sink(AudioTrack track,StreamSink.Guard guard){
        return new StreamSink((pcm,offset,count)->trackResult(track.write(pcm,offset,count,AudioTrack.WRITE_NON_BLOCKING)),
            guard,track::getPlaybackHeadPosition,track::getBufferSizeInFrames,SystemClock::elapsedRealtime,Thread::sleep);
    }
    static short[] decodeFrame(Incoming.Playback playback,long decoder,byte[] next)throws IOException{
        Incoming.Call call=playback.call;
        // Gap markers belong to the playout queue. Never send an empty
        // packet to a native decoder or advance its speech predictor.
        if(next.length==0&&call.conceals())return null;
        short[] pcm=call.iax?IaxLink.unpack(next):call.p25?playback.p25Frame(next):
            (call.ysf||call.nxdn)?playback.ysfFrame(next):call.m17?playback.m17Frame(next):
            call.station==null?Main.chunk(decoder,next):Main.starFrame(decoder,next);
        if(pcm==null)throw new IOException("Voice decoder");
        return pcm;
    }
    private void writeStream(Incoming.Playback playback,long decoder)throws Exception{
        Incoming.Call call=playback.call;
        int rate=8000;
        int bytes=Math.max(2880,AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT));
        track=new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(phone?AudioAttributes.USAGE_MEDIA:AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(bytes).build();
        final int previous=playback.underruns;
        final java.util.function.IntSupplier underruns=track::getUnderrunCount;
        boolean draining=false;
        try{
            require(track.setPreferredDevice(speaker),"Output unavailable");
            long cushion;
            while((cushion=playback.startupDelay(System.nanoTime()))>0){
                Thread.sleep(Math.min(40,cushion));check();
            }
            track.play();
            StreamSink sink=sink(track,()->{
                check();
                if(builtInSpeaker()){
                    AudioDeviceInfo d=track.getRoutedDevice();
                    require(d==null||d.getId()==speaker.getId(),"Wrong output");
                }
            });
            sink.whileActive(active);
            if(!playback.replay)sink.discardWhen(playback::discardExpired);
            // A successful Motorola warm-up used a separate AudioTrack.
            // Confirm this track before voice and throughout partial writes.
            if(!builtInSpeaker())sink.confirmRoute(speaker.getId(),()->{
                AudioDeviceInfo d=track.getRoutedDevice();
                return d==null?-1:routedSpeaker(d)?speaker.getId():-2;
            },phone?"wired handset":"Bluetooth");
            while(!playback.finished()){
                playback.prepare();
                // A route change or skip may have arrived during the wait.
                check(true);
                if(playback.discardExpired())continue;
                if(playback.pending==null){
                    byte[] next=playback.takePrepared();
                    if(next==null)continue;
                    short[] pcm=decodeFrame(playback,decoder,next);
                    short[] audible=playback.stage(pcm);
                    if(!playback.replay&&call.recording!=null)call.recording.add(audible);
                }
                short[] pcm=Speaker.voice(playback.pending,playback.activeTarget==0&&builtInSpeaker(),boost);
                do{
                    int n=sink.write(pcm,playback.offset);
                    if(n==0)break; // Expired during the final route check or write retry.
                    boolean report=!playback.replay&&(playback.written&7)==0;
                    playback.accepted(n);
                    if(report)playback.sampleUnderruns(previous,underruns);
                }while(playback.pending!=null);
            }
            if(!playback.replay){
                playback.sampleUnderruns(previous,underruns);
                call.playbackReport=playback.playbackReport(playback.underruns);
            }
            short[] tail=playback.finishP25();
            if(tail!=null){
                check(true);
                tail=Speaker.voice(tail,playback.activeTarget==0&&builtInSpeaker(),boost);
                for(int at=0;at<tail.length;){
                    int n=sink.write(tail,at);
                    if(n<=0)break;
                    at+=n;
                }
            }
            draining=true;
            sink.drain();
        }finally{
            // Sample failed writes before releasing the track. Silence used
            // to drain a completed call does not count toward speech gaps.
            if(!draining)playback.sampleUnderruns(previous,underruns);
            releaseTrack(true);
        }
    }
}
