package local.relay.voice;

/** Per press. Read both setup timestamps only after joining the speaker worker. Publish only completed durations to the UI. */
final class TalkTiming {
    final long pressed;
    final String mode;
    final boolean phone,headset;
    ReadyCue.Style tone=ReadyCue.Style.REGULAR;
    long worker,routeStart,routeReady,cueStart,cueEnd,drained;
    long resetStart,scoStart,scoReady;
    long recorderBuilt,recorderStarted,cuePrepared,firstSamples,verified;
    private long packet;
    private volatile String result;
    TalkTiming(long pressed,String mode,boolean phone){
        this(pressed,mode,phone,false);
    }
    TalkTiming(long pressed,String mode,boolean phone,boolean headset){
        this.pressed=pressed;this.mode=mode;this.phone=phone;this.headset=headset;
    }

    void skipCue(long at){tone=ReadyCue.Style.NONE;cueStart=cueEnd=at;}
    void sent(long firstWrite){
        long ready=Math.max(routeReady,recorderBuilt);
        if(result!=null||worker<pressed||routeStart<worker||routeReady<routeStart||
                recorderBuilt<(phone?routeStart:routeReady)||recorderStarted<ready||firstSamples<recorderStarted||
                verified<firstSamples||cueStart<verified||cueEnd<cueStart||drained<cueEnd||firstWrite<drained)return;
        packet=firstWrite;
        boolean silent=tone==ReadyCue.Style.NONE;
        String bluetooth="";
        if(headset&&routeStart<=scoStart&&scoStart<=scoReady&&scoReady<=routeReady&&resetStart==0){
            bluetooth="\n  Device checks   "+(scoStart-routeStart)+" ms"+
                "\n  Bluetooth connection   "+(scoReady-scoStart)+" ms"+
                "\n  Headset warm-up   "+(routeReady-scoReady)+" ms";
        }else if(!phone&&routeStart<=resetStart&&resetStart<=scoStart&&scoStart<=scoReady&&scoReady<=routeReady){
            bluetooth="\n  Device checks   "+(resetStart-routeStart)+" ms"+
                "\n  Earpiece reset   "+(scoStart-resetStart)+" ms"+
                "\n  Bluetooth connection   "+(scoReady-scoStart)+" ms"+
                "\n  Handset warm-up   "+(routeReady-scoReady)+" ms";
        }
        result=mode+" · "+(headset?"Bluetooth headset":phone?"This device":"Motorola")+" · "+tone.label+
            (silent?"":"\nBeep requested   "+(cueStart-pressed)+" ms"+
                "\nTone finished   "+(cueEnd-pressed)+" ms")+
            "\nPTT to mic ready   "+(drained-pressed)+" ms"+
            "\nFirst voice packet   "+(firstWrite-pressed)+" ms"+
            "\n\nButton checks and queue   "+(worker-pressed)+" ms"+
            "\nEncoder and setup   "+(routeStart-worker)+" ms"+
            (phone?"\nSpeaker and recorder together   "+(ready-routeStart)+" ms"+
                "\n  Speaker ready at   "+(routeReady-routeStart)+" ms"+
                "\n  Recorder built at   "+(recorderBuilt-routeStart)+" ms":
                "\nAudio route   "+(routeReady-routeStart)+" ms"+bluetooth+
                "\nBuild recorder   "+(recorderBuilt-routeReady)+" ms")+
            "\nSelect and start mic   "+(recorderStarted-ready)+" ms"+
            (phone&&cuePrepared>=recorderStarted&&cuePrepared<=firstSamples?
                "\nSpeaker setup during capture   "+(cuePrepared-recorderStarted)+" ms"+
                "\nWait for first 20 ms of audio   "+(firstSamples-cuePrepared)+" ms":
                "\nFirst 20 ms of audio   "+(firstSamples-recorderStarted)+" ms")+
            "\nVerify mic route   "+(verified-firstSamples)+" ms"+
            (silent?"\nChannel check and clear mic   "+(drained-verified)+" ms":
            "\nChannel check and beep setup   "+(cueStart-verified)+" ms"+
            "\nBeep playback head   "+(cueEnd-cueStart)+" ms"+
            "\nSettle and clear mic   "+(drained-cueEnd)+" ms")+
            "\nFirst voice block and write   "+(firstWrite-drained)+" ms";
    }
    String report(){return result;}

    // Main thread only. Compare consecutive completed presses for the same
    // codec, output type and tone. Never persist a station or an audio sample.
    static final class Recent {
        private final java.util.ArrayDeque<TalkTiming> presses=new java.util.ArrayDeque<>();
        void add(TalkTiming t){
            TalkTiming prior=presses.peekLast();
            if(t.report()==null||prior==t)return;
            if(prior!=null&&(!prior.mode.equals(t.mode)||prior.phone!=t.phone||
                    prior.headset!=t.headset||prior.tone!=t.tone))presses.clear();
            if(presses.size()==5)presses.removeFirst();
            presses.addLast(t);
        }
        private long median(java.util.function.ToLongFunction<TalkTiming> stamp){
            long[] values=new long[presses.size()];
            int i=0;
            for(TalkTiming t:presses)values[i++]=stamp.applyAsLong(t)-t.pressed;
            java.util.Arrays.sort(values);
            return (values[(i-1)/2]+values[i/2]+1)/2;
        }
        String report(){
            TalkTiming last=presses.peekLast();
            if(last==null||presses.size()<3)return null;
            return "Median of last "+presses.size()+" presses · ms"+
                (last.tone==ReadyCue.Style.NONE?"":"\nBeep "+median(t->t.cueStart)+"  ·  ")+
                (last.tone==ReadyCue.Style.NONE?"\n":"")+"Mic ready "+median(t->t.drained)+
                "  ·  First packet "+median(t->t.packet);
        }
    }
}
