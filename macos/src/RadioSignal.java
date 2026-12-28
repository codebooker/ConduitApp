package local.relay.voice;

/** Per voice call. No PCM retained. The audio worker publishes only levels and counts. */
final class RadioSignal {
    private volatile int peak;
    private volatile long measured;
    volatile int highest,fullScale;
    volatile int underruns;
    // Only accepted live playback advances this duration. It cannot
    // distinguish a lost packet from a discontinuity in the sender clock.
    private volatile long filledSamples;
    void filled(int count){filledSamples+=count;}
    long filledMs(){return filledSamples/8;}
    private volatile long counts;
    // Single playback writer. Carry partial Android writes between callbacks,
    // gate on the unmodified decoder, and publish both RMS readings together.
    private int blockSamples;
    private long rawBlock,outBlock,rawPower,outPower,activeSamples;
    private volatile long averages;
    long averages(){return averages;}
    // A desktop session keeps its connection totals across multiple calls.
    // Mark the boundary on the audio thread, sharing the same speech gate.
    private long startRaw,startOut,startSamples;
    private volatile long callAverages;
    void beginCall(){
        finishAudio();
        startRaw=rawPower;startOut=outPower;startSamples=activeSamples;
        callAverages=0;
    }
    long callAverages(){return callAverages;}
    // Start both comparisons at the new setting, including a partial RMS
    // block. Preserve the unmodified peaks, clipping and transport totals.
    void resetComparison(){
        blockSamples=0;
        rawBlock=outBlock=rawPower=outPower=activeSamples=averages=0;
        startRaw=startOut=startSamples=callAverages=0;
    }
    static int original(long pair){return (int)(pair>>>32);}
    static int leveled(long pair){return (int)pair;}
    void receivedAudio(short[] raw,short[] output,int start,int length){
        sample(raw,start,length);
        boolean changed=false;
        for(int i=start;i<start+length;i++){
            int x=raw[i],y=output[i];
            rawBlock+=x*x;
            outBlock+=y*y;
            if(++blockSamples==160)changed|=completeBlock();
        }
        if(changed)publishAverages();
    }
    void finishAudio(){
        if(blockSamples!=0&&completeBlock())publishAverages();
    }
    private boolean completeBlock(){
        // Same -50 dBFS gate for 20 ms blocks and the final short block.
        boolean active=rawBlock>=blockSamples*104L*104;
        if(active){
            rawPower+=rawBlock;outPower+=outBlock;
            activeSamples+=blockSamples;
        }
        blockSamples=0;rawBlock=outBlock=0;
        return active;
    }
    private void publishAverages(){
        averages=pair(rawPower,outPower,activeSamples);
        callAverages=startSamples==0?averages:pair(rawPower-startRaw,outPower-startOut,activeSamples-startSamples);
    }
    private static long pair(long raw,long output,long samples){
        long before=Math.round(Math.sqrt((double)raw/samples));
        long after=Math.round(Math.sqrt((double)output/samples));
        return (before<<32)|after;
    }
    void sample(short[] pcm,int start,int length){
        int p=0,limits=0;
        for(int i=start;i<start+length;i++){
            int x=pcm[i];
            if(x==Short.MIN_VALUE||x==Short.MAX_VALUE)limits++;
            p=Math.max(p,Math.abs(x));
        }
        if(limits!=0)fullScale+=limits;
        publish(p,System.nanoTime());
    }
    void publish(int value,long now){
        // A quieter write must not renew an older peak. Audio can arrive
        // every few milliseconds, even while the station is silent.
        if(value<peak&&value<level(now))return;
        peak=value;
        highest=Math.max(highest,value);
        measured=now;
    }
    // Brief peak hold, then decay by about 50 dB per second.
    int level(long now){
        long age=Math.max(0,(now-measured)/1000000-85);
        return age>1400?0:(int)(peak*Math.exp(-age*.00576));
    }
    static int db(int p){return p<=0?-96:(int)Math.round(20*Math.log10(p/32768.0));}
    static String display(int p){
        if(p<=0)return "—";
        if(p>=32767)return "0 dBFS";
        int value=db(p);
        return value==0?"<0 dBFS":value+" dBFS";
    }
    // Pack both counters so the display never sees half an update.
    void accept(boolean countGap,boolean empty,int skipped){
        if(empty){
            if(countGap)counts++;
        }else counts+=(1L<<32)+Math.max(0,skipped);
    }
    long snapshot(){return counts;}
    static long received(long s){return s>>>32;}
    static long missing(long s){return s&0xffffffffL;}
    static String loss(long s){
        long total=received(s)+missing(s);
        if(total==0)return "—";
        if(missing(s)==0)return "0%";
        long tenths=Math.round(missing(s)*1000.0/total);
        if(tenths==0)return "<0.1%";
        return tenths/10+(tenths%10==0?"":"."+tenths%10)+"%";
    }
}
