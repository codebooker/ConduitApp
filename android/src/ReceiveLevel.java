package local.relay.voice;

/** Per playback, before speaker boost. Processes 20 ms of decoded 8 kHz audio at a time. */
final class ReceiveLevel {
    static final int MIN_DB=-24,MAX_DB=-6,AUTO=0;
    static int target(int db){return db>=MIN_DB&&db<=MAX_DB?db:AUTO;}
    // The existing leveler shapes speech to a 7095-count peak. Scale that
    // envelope, never normalize individual syllables or raise silent frames.
    private double previousScale;
    void targetPlayback(short[] samples,int db){
        if(samples==null||samples.length==0||target(db)==AUTO){previousScale=0;return;}
        int ceiling=(int)(32768*Math.pow(10,db/20.0));
        int peak=7095;
        for(short sample:samples)peak=Math.max(peak,Math.abs((int)sample));
        double scale=(double)ceiling/peak;
        double start=previousScale==0?scale:Math.min(previousScale,scale);
        for(int i=0;i<samples.length;i++)
            samples[i]=(short)Math.round(samples[i]*(start+(scale-start)*(i+1)/samples.length));
        previousScale=scale;
    }
    private final boolean lighterCodec2,highCodec2,lowCodec2;
    ReceiveLevel(){this(false);}
    ReceiveLevel(boolean lighterCodec2){this(lighterCodec2,false);}
    ReceiveLevel(boolean lighterCodec2,boolean highCodec2){
        this(lighterCodec2,highCodec2,!highCodec2);
    }
    ReceiveLevel(boolean lighterCodec2,boolean highCodec2,boolean lowCodec2){
        this.lowCodec2=lowCodec2;
        onset=lowCodec2||highCodec2?new short[BLOCK]:null;
        this.lighterCodec2=lighterCodec2;
        this.highCodec2=highCodec2;
    }
    private double gain=1,energy;
    // Keep sudden crests out of the +9 dB speaker compressor. Leave
    // sustained loud speech to the RMS envelope. Never fade across
    // a repair boundary or into a previously delivered block.
    private final double[] trim=new double[BLOCK];
    private void easePeaks(short[] out,int at,int count){
        boolean adjust=false;
        // Limit an early crest too. Shorten its pre-fade at the block
        // boundary without touching earlier audio or delaying playback.
        for(int i=0;i<count;i++){
            int value=Math.abs((int)out[at+i]);
            if(value<=7095)continue;
            if(!adjust){
                java.util.Arrays.fill(trim,0,count,0);
                adjust=true;
            }
            double cut=1-7095.0/value;
            for(int j=Math.max(0,i-16);j<Math.min(count,i+17);j++){
                double t=Math.abs(j-i)/17.0;
                trim[j]=Math.max(trim[j],cut*(1-t*t*(3-2*t)));
            }
        }
        if(adjust)for(int i=0;i<count;i++)
            out[at+i]=(short)Math.round(out[at+i]*(1-trim[i]));
    }
    private boolean partialOnset;
    private int silentSamples,faintSamples,leadAllowance;
    private int quiet,voicedHold,softFrames,softVoiced;
    private double softPeak,reference;
    private int lowerFrames,weakFrames,confirmReply;
    private double lowerPeak,lowerReference;
    private double tailPower;
    private int steady;
    private int onsetFrames;
    private double onsetPower;
    private boolean onsetVoiced;
    private double replyPower,previousPower,previousPeak;

    // A conference can change speakers without ending the stream. After a
    // deep dip, the previous speaker's envelope can mask the next syllable.
    // Require two adjacent blocks, either two voiced or a strong rise from
    // a consonant into a vowel. Silence alone never increases the gain.
    private void newSyllable(boolean voiced,boolean tone,double power){
        if(!voiced&&power<Math.min(700*700,energy*.04)&&(onsetFrames==0||power<290*290)){
            onsetFrames=8;
            onsetPower=0;
            return;
        }
        if(onsetFrames==0)return;
        onsetFrames--;
        if(power*2.5>=energy){onsetFrames=0;return;}
        if(voiced&&power>=290*290&&onsetPower>0&&(onsetVoiced||power>6*onsetPower)){
            energy=Math.max(onsetPower,power);
            lowerFrames=softFrames=softVoiced=0;
            lowerPeak=softPeak=0;
            onsetFrames=0;
        }
        // Two audible blocks after a dip can ease attenuation even when
        // the decoder has yet to produce a periodic vowel.
        if(onsetFrames>0&&!tone&&onsetPower>0&&onsetPower<3000*3000&&
                power>=1200*1200&&power<3000*3000&&energy>2400*2400){
            replyPower=2400*2400;
        }
        onsetPower=power>=290*290&&!tone?power:0;
        onsetVoiced=voiced;
    }
    private static final int BLOCK=160;
    private static final int MAX_LAG=128;
    private static final int LONG_MATCH=112;
    private static final int HISTORY=MAX_LAG+4; // Four samples for differencing.
    private final short[] window=new short[HISTORY+BLOCK];
    private final int[] diff=new int[HISTORY+BLOCK];
    private final long[] squares=new long[HISTORY+BLOCK+1];
    private boolean havePrevious;
    // One prefix sum serves all pitch candidates. The largest possible
    // sum (288 differences of magnitude 65535 squared) fits exactly in
    // both a long and a double. Keep the original comparison threshold.
    private boolean matches(int start,int end,int lag,double threshold){
        long energy=squares[end]-squares[start]+squares[end-lag]-squares[start-lag];
        long cross=0;
        // Most lags in noisy audio cannot match. Halfway through, bound
        // the remaining dot product with 2*x*y <= x*x+y*y. Even a perfect
        // second half cannot rescue a lag below the threshold here.
        int mid=start+(end-start)/2;
        for(int i=start;i<mid;i++)cross+=(long)diff[i]*diff[i-lag];
        long first=squares[mid]-squares[start]+squares[mid-lag]-squares[start-lag];
        double required=threshold*energy;
        if(2*cross+(energy-first)<=required)return false;
        for(int i=mid;i<end;i++)cross+=(long)diff[i]*diff[i-lag];
        return 2*cross>required;
    }
    // Incoming.Playback.smooth fades the first 24 samples after a loss. Give
    // the second pitch period the same taper for comparison only.
    private boolean fadedMatch(int lag){
        long cross=0,total=0;
        for(int i=4;i<BLOCK-lag;i++){
            int a=diff[HISTORY+i],b=diff[HISTORY+i+lag];
            if(i<28)b=window[HISTORY+i+lag]*Math.min(i,24)/24-window[HISTORY+i+lag-4]*(i-4)/24;
            cross+=(long)a*b;
            total+=(long)a*a+(long)b*b;
        }
        return 2*cross>.90*total;
    }
    // Look for a repeating pitch in a quiet frame before increasing gain.
    // Compare short differences to reject DC and slowly varying rumble.
    private boolean periodic(short[] pcm,int at,int count,boolean codecVoice,boolean resumePitch){
        // At 8 kHz, compare pitch periods of 20–64 samples. Require at
        // least 92 overlapping differences and stronger evidence at onset.
        // For a smooth Codec2 block with both halves marked voiced, use
        // the continued-speech threshold. Still require a pitch match.
        double threshold=codecVoice||voicedHold>0?.55:.69;
        if(count<116)return false;
        boolean history=(havePrevious||resumePitch)&&count==BLOCK;
        // Either reply block can run briefPitch. After a silent decoded
        // block we have history even on the first audible block. Rebuild
        // every lag it can read so no pre-loss differences survive.
        // The 112-sample comparison starts 48 samples into this block.
        int prior=(openingBlocks>0||replyBlocks>0)?HISTORY:HISTORY-(BLOCK-LONG_MATCH);
        int end=HISTORY+count,first=history?HISTORY-prior+4:HISTORY+4;
        System.arraycopy(pcm,at,window,HISTORY,count);
        squares[first]=0;
        long sum=0;
        for(int i=first;i<end;i++){
            int d=window[i]-window[i-4];
            diff[i]=d;
            sum+=(long)d*d;
            squares[i+1]=sum;
        }
        // Correlated background noise can pass the short pitch test at
        // startup. Confirm it again without the final millisecond in case
        // a late crest obscures the pitch of an otherwise stable vowel.
        boolean confirm=lowCodec2&&codecVoice&&voicedHold==0;
        for(int lag=20;lag<=Math.min(64,count-96);lag++){
            int start=HISTORY+lag+4;
            if(!matches(start,end,lag,threshold))continue;
            if(!confirm||matches(start,end,lag,.60)||matches(start,end-8,lag,.69))return true;
        }
        // Include the previous 10.5 ms only for the longer pitch periods.
        if(history)for(int lag=65;lag<=MAX_LAG;lag++){
            // Near the bottom of the pitch range, a tapered onset can
            // correlate with the preceding block by chance. Require a
            // stronger match before starting a new Codec2 gain envelope.
            double margin=codecVoice&&voicedHold==0&&energy==0&&lag>120?.10:.06;
            if(matches(end-LONG_MATCH,end,lag,threshold+margin))return true;
        }
        return false;
    }
    // Reuse periodic's differences for a short vowel spanning a block
    // boundary. This evidence only affects the current block, never the
    // speech hold or the running level of the following syllables.
    private int openingBlocks=3,initialBlocks=10,voiceBlocks=0;
    private int pulseEnd=0;
    private double pulseScale=0;
    private boolean splitOpening;
    private boolean briefPitch(){return briefPitch(80);}
    private boolean briefPitch(int span){
        int end=HISTORY+BLOCK;
        // A short vowel can straddle the boundary. Keep at least 5 ms
        // of new audio and require stronger correlation until the window
        // is 1 ms clear of the previous block. No extra playback delay.
        int first=havePrevious?4:HISTORY+4;
        // Without history a 60-sample match still covers a 96-sample
        // pitch period. Reserve four samples for the first difference.
        for(int lag=20;lag<=(havePrevious?MAX_LAG:replyBlocks==2?BLOCK-4-span:76);lag++){
            int limit=Math.max(HISTORY+40,first+lag+span);
            long cross=0;
            for(int i=end-span;i<end;i++)cross+=(long)diff[i]*diff[i-lag];
            for(int stop=end;;stop--){
                int start=stop-span;
                long sum=squares[stop]-squares[start]+squares[stop-lag]-squares[start-lag];
                if(2*cross>(stop < HISTORY+88 ? .80 : .70)*sum){
                    // A short match alone can be an accident in colored
                    // noise. For the additional windows, require a smooth
                    // waveform for marginal hits.
                    boolean anchor=span==80&&lag<=76&&(stop==end||stop==end-48);
                    if(anchor||span==80&&2*cross>.75*sum)return true;
                    long rough=0;
                    for(int i=start;i<stop;i++){
                        long d=window[i]-4*window[i-1]+6*window[i-2]-4*window[i-3]+window[i-4];
                        rough+=d*d;
                    }
                    if(rough<sum)return true;
                }
                if(stop==limit)break;
                cross+=(long)diff[start-1]*diff[start-1-lag]-(long)diff[stop-1]*diff[stop-1-lag];
            }
        }
        return false;
    }
    // For one sinusoid x[t-12]+x[t+12] = k*x[t]. Fit k to the
    // observed low tone instead of assuming a specific mains frequency.
    // Multiple voice harmonics break this relationship.
    private static boolean hum(short[] pcm,int at,int count,double power,boolean weakReply){
        // A DC offset adds a constant to the sinusoid identity. Fit an
        // intercept by centering each lag's paired observations. The two
        // ranges have different means for non-integer cycles in a frame.
        double center=0,cross=0,outer=0,sx=0,sy=0;
        for(int i=at+12;i<at+count-12;i++){
            double sum=pcm[i-12]+pcm[i+12],x=pcm[i];
            sx+=x;sy+=sum;
            center+=x*x;cross+=sum*x;outer+=sum*sum;
        }
        center-=sx*sx/(count-24);
        cross-=sx*sy/(count-24);
        outer-=sy*sy/(count-24);
        if(center<=0)return false;
        double k=cross/center;
        // Near the noise floor also reject higher single tones before
        // considering weak speech. Keep the normal low hum band otherwise.
        if(k>2.0||k < (weakReply ? -2.0 : -.50))return false;
        double residual=outer-k*cross;

        // The squared coefficients of the fourth difference sum to 70.
        // Estimate broadband noise separately from low-frequency speech.
        double noise=0;
        for(int i=at+4;i<at+count;i++){
            double d=pcm[i]-4*pcm[i-1]+6*pcm[i-2]-4*pcm[i-3]+pcm[i-4];
            noise+=d*d;
        }
        noise*=2.25/70;
        if(residual>.0036*power+(2+k*k)*noise)return false;
        // Verify with another lag so a harmonic aliased at lag 12 cannot
        // make a low voice look like a single tone.
        center=cross=outer=sx=sy=0;
        for(int i=at+4;i<at+count-4;i++){
            double sum=pcm[i-4]+pcm[i+4],x=pcm[i];
            sx+=x;sy+=sum;
            center+=x*x;cross+=sum*x;outer+=sum*sum;
        }
        center-=sx*sx/(count-8);
        cross-=sx*sy/(count-8);
        outer-=sy*sy/(count-8);
        if(center<=0)return false;
        k=cross/center;
        return outer-k*cross<=.0036*power+(2+k*k)*noise;
    }
    // A mixed M17 onset can lead into a vowel at nearly constant
    // volume. Check whether successive slopes agree after the 3 ms fade.
    // Smoothed hiss may have similar power but its slopes are unrelated.
    private static boolean coherentSlopes(short[] samples,int at){
        double cross=0,total=0;
        for(int i=at+26;i<at+BLOCK;i++){
            double a=samples[i]-samples[i-1],b=samples[i-1]-samples[i-2];
            cross+=a*b;
            total+=a*a+b*b;
        }
        return 2*cross>.40*total;
    }
    // Compare the power in four 5 ms slices. Require a swing over 10 dB.
    private static boolean changingEnvelope(short[] samples,int at,double sum){
        double min=sum,max=0;
        for(int j=0;j<BLOCK;j+=40){
            double e=0;
            for(int i=at+j;i<at+j+40;i++)e+=(double)samples[i]*samples[i];
            min=Math.min(min,e);
            max=Math.max(max,e);
        }
        return max>min*10;
    }
    private void clearEnvelope(){
        energy=replyPower=lowerPeak=softPeak=0;
        confirmReply=weakFrames=lowerFrames=softFrames=softVoiced=onsetFrames=voicedHold=0;
    }
    // Compare only real samples after the 24-sample join. Four-sample
    // differences reject DC. Require a strong waveform and level match.
    private final short[] onset;
    private boolean priorVowel;
    private boolean sameVowel(short[] samples,int at,double threshold){
        long total=0,cross=0;
        for(int i=28;i<BLOCK;i++){
            long x=samples[at+i]-samples[at+i-4],y=onset[i]-onset[i-4];
            total+=x*x+y*y;
            cross+=x*y;
        }
        return 2*cross>threshold*total;
    }
    // Loss concealment deliberately fades. Its pitch and volume are not
    // observations of the caller. Keep the previous gain for a brief loss,
    // but never carry pitch history across a discontinuity.
    private double repairGain,repairPower,repairPeak;
    private int lostSamples,remainingVoice;
    private int replyBlocks;
    private boolean partialReply=false,latePitch,openingPitch;
    short[] concealed(short[] fill){
        short[] out=new short[fill.length];
        concealInto(fill,out,0,fill.length);
        return out;
    }
    // Mixed IAX frames share one output. Measure each run independently
    // and leave the decoder buffer intact for recording and metering.
    void concealInto(short[] fill,short[] out,int from,int end){
        pulseEnd=0;
        splitOpening=false;
        if(lostSamples==0){
            remainingVoice=voicedHold;
            repairGain=gain;
            repairPower=havePrevious?previousPower:0;
            repairPeak=previousPeak;
        }
        remainingVoice=Math.max(0,remainingVoice-(end-from)/BLOCK);
        havePrevious=false;
        weakFrames=voicedHold=steady=onsetFrames=lowerFrames=softVoiced=softFrames=0;
        previousPeak=previousPower=softPeak=lowerPeak=replyPower=0;
        partialOnset=false;
        leadAllowance=0;
        lostSamples=Math.min(6*BLOCK,lostSamples+(end-from));
        // A repeated transient or an IAX ramp toward a loud next sample
        // can exceed the last gain's safe range. Bound the entire waveform.
        // Scan in 20 ms blocks so a silent tail cannot hide a loud
        // opening. Keep one scale across the repair to preserve its fade.
        int peak=0;
        double maximumPower=0;
        for(int start=from;start<end;start+=BLOCK){
            int stop=Math.min(end,start+BLOCK);
            long sum=0;
            for(int i=start;i<stop;i++){
                int x=fill[i];
                peak=Math.max(peak,Math.abs(x));
                sum+=(long)x*x;
            }
            // Use at least 5 ms for power. A few samples at an IAX
            // boundary should primarily be limited by peak amplitude.
            maximumPower=Math.max(maximumPower,(double)sum/Math.max(40,stop-start));
        }
        repairGain=Math.min(repairGain,gain);
        if(peak*repairGain>6800)repairGain=6800.0/peak;
        if(maximumPower*repairGain*repairGain>3000.0*3000)
            repairGain=3000/Math.sqrt(maximumPower);
        for(int i=from;i<end;i++)out[i]=(short)Math.round(fill[i]*repairGain);
        // A pitch repair can fade to silence before real audio returns.
        // Count only the quiet suffix, including across partial IAX runs.
        int tail=end;
        while(tail>from&&Math.abs((int)fill[tail-1])<16)tail--;
        silentSamples=Math.min(4*BLOCK,(tail==from?silentSamples:0)+end-tail);
        if(lostSamples>=6*BLOCK){
            clearEnvelope();
            gain=Math.min(1,gain);
            quiet=25;
            silentSamples=4*BLOCK;
        }
    }
    // Reserve up to 3 dB on loud D-STAR calls after leveling. Never boost
    // quiet callers. Ease the cut in over a block and release over ~400 ms.
    private double starTrim=1;
    void starPlayback(short[] in,short[] out){
        int peak=0;
        for(short sample:in)peak=Math.max(peak,Math.abs((int)sample));
        double target=1-.29*Math.max(0,Math.min(1,(peak-8200)/4500.0));
        double next=target<starTrim?target:starTrim+.05*(target-starTrim);
        for(int i=0;i<out.length;i++)
            out[i]=(short)Math.round(out[i]*(starTrim+(next-starTrim)*(i+1)/out.length));
        starTrim=next;
    }
    short[] apply(short[] input){return apply(input,0);}
    short[] apply(short[] input,int voiceMask){
        short[] out=new short[input.length];
        applyInto(input,out,0,input.length,voiceMask);
        return out;
    }
    void applyInto(short[] input,short[] out,int from,int endExclusive,int voiceMask){
        boolean afterRepair=lostSamples>0;
        int carry=lostSamples<6*BLOCK?remainingVoice:0;
        boolean fullVoice=onset!=null&&endExclusive-from==2*BLOCK&&voiceMask==15;
        // Low notes can need the preceding real block to establish pitch even
        // before gain rises. Require an almost identical onset in that case.
        // This only authorizes a pitch search, never a boost or peak carry.
        boolean held=(carry>0||gain>1)&&energy<1200*1200;
        boolean continued=fullVoice&&priorVowel&&lostSamples==2*BLOCK&&
            energy<2400*2400&&sameVowel(input,from,held?.90:.98);
        priorVowel=fullVoice;
        if(fullVoice)System.arraycopy(input,from,onset,0,BLOCK);
        // A missing packet can hide a change of speaker. Look for a
        // pitched onset in the first two decoded speech blocks.
        // Even a partial IAX repair clears pitch history. When the next
        // block is complete, give it the same pitch search as a full loss.
        if(afterRepair){confirmReply=0;replyBlocks=2;latePitch=openingPitch=false;}
        lostSamples=remainingVoice=0;
        for(int at=from;at<endExclusive;at+=BLOCK){
            int count=Math.min(BLOCK,endExclusive-at);
            // A repair can end inside an IAX block. A pitched suffix
            // can start a pair, but only a full voiced block may finish it.
            boolean followsPartial=partialReply&&count==BLOCK&&!afterRepair;
            boolean partialAfterLoss=count!=BLOCK&&afterRepair;
            if(count!=BLOCK)replyBlocks=0;
            boolean codecVoice=(voiceMask&3)==3;
            if(codecVoice&&voiceBlocks<20)voiceBlocks++;
            boolean initial=initialBlocks>0;
            if(initial)initialBlocks--;
            boolean mixedVoice=(highCodec2||lowCodec2)&&(voiceMask&3)!=0&&(voiceMask&3)!=3&&(voiceMask&12)==12;
            voiceMask>>>=2;
            short[] samples=input;
            double power,delta,peak;
            int transientStart=0,transientEnd=0;
            double transientScale=1;
            while(true){
                power=delta=peak=0;
                int loudest=at;
                for(int i=at;i<at+count;i++){
                    double value=samples[i];
                    power+=value*value;
                    if(Math.abs(value)>peak){peak=Math.abs(value);loudest=i;}
                    if(i>at){
                        double change=value-samples[i-1];
                        delta+=change*change;
                    }
                }
                // A decoder click can dominate the level detector long after
                // it ends. A boosted quiet voice also makes smaller clicks
                // audible. Keep these smaller peaks audible even when
                // they carry most of the energy in the block.
                boolean boosted=gain>1&&peak*gain>12000;
                if(samples==out||count!=BLOCK||(!boosted&&peak<12000)||8*peak*peak<=.90*power)break;
                int first=loudest,end=loudest+1;
                while(first>at&&Math.abs((int)input[first-1])>=peak*.2)first--;
                while(end<at+count&&Math.abs((int)input[end])>=peak*.2)end++;
                // At 8 kHz the zero crossing of a bipolar click can span
                // two samples. Join only the nearest opposite lobe, still
                // limiting the entire event to 1 ms within this block.
                int leftPeak=first-2;
                if(leftPeak>=at&&Math.abs((int)input[leftPeak])<peak*.2)leftPeak--;
                if(leftPeak>=at&&end-leftPeak<=8&&Math.abs((int)input[leftPeak])>=peak*.2&&
                        input[leftPeak]*input[first]<0){
                    int left=leftPeak;
                    while(left>at&&Math.abs((int)input[left-1])>=peak*.2)left--;
                    if(end-left<=8)first=left;
                }
                int rightPeak=end+1;
                if(rightPeak<at+count&&Math.abs((int)input[rightPeak])<peak*.2)rightPeak++;
                if(rightPeak<at+count&&rightPeak-first<8&&Math.abs((int)input[rightPeak])>=peak*.2&&
                        input[rightPeak]*input[end-1]<0){
                    int right=rightPeak+1;
                    while(right<at+count&&Math.abs((int)input[right])>=peak*.2)right++;
                    if(right-first<=8)end=right;
                }
                int width=end-first;
                if(width>8)break;
                double burst=0;
                for(int i=first;i<end;i++)burst+=(double)input[i]*input[i];
                // Be stricter near 1 ms to avoid suppressing speech onsets.
                boolean dominant=peak>=12000&&burst>(width>4?.97:.90)*power;
                // A click can straddle two packets. Judge each portion
                // independently without waiting for the next packet. For
                // wider pulses require mean square at least 400 times the
                // surrounding speech to protect ordinary syllable attacks.
                if(!dominant){
                    if(!boosted)break;
                    if(width<=2){
                        if(burst<=.75*power)break;
                    }else if(burst<=.90*power||burst*(count-width)<400*width*(power-burst))break;
                }
                // Measure an interpolated copy, preserving the raw meter and
                // recording. Keep multi-sample attacks audible and in phase
                // with a single bounded scale independent of the speech ramp.
                int left=first>at?input[first-1]:input[end];
                int right=end<at+count?input[end]:left;
                System.arraycopy(input,at,out,at,count);
                samples=out;
                for(int i=first;i<end;i++)
                    samples[i]=(short)((left*(end-i)+right*(i-first+1))/(width+1));
                if(width>1||!dominant){
                    transientStart=first;transientEnd=end;
                    // A flat pulse can meet the peak limit yet be much
                    // louder than a vowel. Use the same RMS ceiling as the
                    // speech attack without changing the following gain.
                    transientScale=Math.min(gain,Math.min(6800/peak,2750/Math.sqrt(burst/width)));
                }
            }
            // A bridge can change callers without ending the stream. Require
            // 80 ms near digital silence (about -66 dBFS). Hold that decision
            // through a faint lead-in until the first audible block.
            boolean lightHint=lighterCodec2&&codecVoice;
            boolean audible=power>=count*(lightHint?128.0*128:180.0*180);
            // A quiet voice can leave a consonant hold that boosts hiss.
            // After that hold expires, keep the weak speech estimate so
            // soft syllables do not repeatedly restart at reduced gain.
            // A pause often straddles two codec frames. Include the quiet
            // suffix and prefix, ignoring an isolated zero crossing. Keep
            // the RMS rule for full blocks with low background noise.
            int lead=0;
            // Even after a full pause, measure a late onset over its
            // sounding samples. Extra silent frames must not change the ramp.
            if(silentSamples>=3*BLOCK&&(audible||silentSamples<4*BLOCK)){
                while(lead<count&&Math.abs((int)samples[at+lead])<16)lead++;
                // A single quiet sample can complete an 80 ms pause.
                // A smooth vowel crossing starts with a steady or slowing
                // slope. Linear and quadratic extrapolations back to the
                // crossing should both stay within a quarter of sample a.
                // Count the sample only for a distinct new attack.
                boolean attack=false;
                if(lead==1&&silentSamples==4*BLOCK-1&&count>=4){
                    int a=samples[at+1],b=samples[at+2],c=samples[at+3];
                    int tolerance=Math.abs(a)/4;
                    attack=Math.abs(b)>2*Math.abs(a)||Math.abs(2*a-b)>tolerance||Math.abs(3*(a-b)+c)>tolerance;
                }
                if((lead>=2||attack)&&silentSamples+lead>=4*BLOCK)silentSamples=4*BLOCK;
            }
            // After 500 ms the envelope expires, but the old attenuation
            // remains to avoid raising the noise floor. Apply the same
            // speech onset rules on either side of that timeout.
            if(silentSamples>=4*BLOCK){
                openingBlocks=3;
                splitOpening=lead>=2&&lead<count;
            }
            boolean residualCut=energy==0&&gain<1&&quiet>=25;
            boolean restart=audible&&silentSamples>=4*BLOCK&&
                (residualCut||energy>1200*1200||voicedHold>0||energy>0&&delta>power*.8);
            if(power<count*16.0*16)silentSamples=Math.min(4*BLOCK,silentSamples+count);
            else if(audible||silentSamples<4*BLOCK){
                int tail=0;
                while(tail<count&&Math.abs((int)samples[at+count-1-tail])<16)tail++;
                silentSamples=tail;
            }
            if(restart){
                // Start speech at unity. Keep attenuation on broadband
                // noise until we hear more than an isolated burst.
                if(delta<power*.8)gain=1;
                // Mixed consonant and vowel onsets can miss the pitch
                // test. Ease the previous caller's cut toward unity as
                // adjacent samples become more correlated. Never boost.
                else if(gain<1&&delta<power*1.55)
                    gain+=(1-gain)*Math.min(1,(1.55-delta/power)*2);
                clearEnvelope();
            }
            // High-frequency noise alone should not trigger a boost. Keep
            // short unvoiced sounds following a vowel at the speech level.
            boolean tone=count==BLOCK&&audible&&delta<power*.25&&hum(samples,at,count,power,false);
            // A bridge can leave a low noise floor between speakers. After
            // 80 ms below the audible threshold, broadband noise should no
            // longer inherit the last vowel's gain. Retain the speech envelope.
            if(tone||(audible&&faintSamples>=4*BLOCK&&delta>=power*.80))voicedHold=0;
            boolean candidate=!tone&&audible&&delta<power*.80&&delta>power*.0035;
            // A different speaker can arrive during a lost Codec2 packet.
            // After a 12 dB drop from a loud caller, start a new envelope
            // before measuring pitch. Do not inherit the previous vowel's
            // relaxed pitch threshold. Unpitched speech stays at unity.
            if(replyBlocks==2&&count==BLOCK&&codecVoice&&candidate&&energy>4800*4800&&
                    power>=count*180.0*180&&power*16<energy*count&&gain<1){
                clearEnvelope();
                gain=1;
                carry=0;
                openingBlocks=3;
                replyBlocks=0;
            }
            // A Codec2 vowel can need more than one block for pitch
            // detection. Retain only the unexpired portion of the previous
            // speech hold when the returning block is also marked voiced.
            if(at==from&&codecVoice&&candidate)voicedHold=Math.max(voicedHold,carry);
            boolean voiced=candidate&&
                (power>=count*2400.0*2400||periodic(samples,at,count,codecVoice&&delta<power*.25,continued&&at==from));
            // A new speaker has no usable pitch history. A low vowel can
            // repeat in 65–128 samples. Below 60 overlapping differences,
            // require tighter agreement to ease this block’s cut. A short
            // pitch match can also ease attenuation toward unity, but
            // cannot authorize amplification above unity on its own.
            // Never extend voicedHold or learn a pitch from the repair.
            boolean lowReply=false;
            // After 120 ms of faint bridge noise the prior block cannot
            // confirm a low pitch either. Only use the current vowel's
            // own cycles to ease the cut, without resetting the envelope.
            if((replyBlocks==2||faintSamples>=6*BLOCK)&&count==BLOCK&&candidate&&!voiced&&energy>4800*4800
                    &&power>=count*290.0*290&&power<count*1200.0*1200&&power*16<energy*count){
                for(int lag=65;lag<=MAX_LAG;lag++){
                    // The longest lags leave fewer than 36 differences.
                    double threshold=lag<=96?.69:lag<=120?.75:.85;
                    if(matches(HISTORY+lag+4,HISTORY+BLOCK,lag,threshold)||
                            afterRepair&&at==from&&lag>96&&samples[at]==0&&fadedMatch(lag)){
                        lowReply=true;
                        break;
                    }
                }
                // A short smooth onset can repeat for less than 10 ms.
                // This match only eases the cut, never adds gain above unity.
                if(!lowReply&&replyBlocks==2)
                    lowReply=briefPitch()||(delta<power*.18&&briefPitch(60));
            }
            partialReply=partialAfterLoss&&voiced&&
                power>=count*290.0*290&&power<count*2400.0*2400;
            // Match the 290 RMS speech floor even without codec hints.
            // Ease a deep cut only for the first complete pitched reply.
            // Retain the old envelope in case the loud caller returns.
            boolean pitchedReturn=(replyBlocks==2||lowReply)&&count==BLOCK&&(voiced||lowReply)&&power<count*1200.0*1200;
            // A new M17 caller can start inside a lost packet. Use the
            // same 290 RMS vowel floor as the speech hold. A short vowel
            // may match only the 10 ms search used for a fresh opening.
            // Both codec flags plus independent pitch evidence allow
            // recovery at a 12 dB drop, before the next 20 ms block.
            boolean softReturn=replyBlocks==2&&count==BLOCK&&codecVoice&&candidate&&energy>4800*4800&&
                    power>=count*290.0*290&&power<count*1200.0*1200&&power*16<energy*count&&
                    (voiced||briefPitch());
            if(softReturn){
                clearEnvelope();
                openingBlocks=3;
                restart=true;
            }
            // A failed full-block pitch check leaves the search window ready.
            int sounding=restart&&lead>=2?count-lead:count;
            boolean brief=candidate&&!voiced&&openingBlocks>0&&count==BLOCK&&
                voicedHold==0&&energy==0&&power>=sounding*350.0*350&&
                power<sounding*1200.0*1200&&(softReturn||briefPitch()||
                // A partial vowel may only repeat for 7.5 ms. Keep this
                // shorter check to smooth openings outside loss recovery.
                (splitOpening&&delta<power*.10&&replyBlocks==0&&havePrevious&&briefPitch(60)));
            if(audible&&openingBlocks>0)openingBlocks--;
            // Linked audio can leave a low noise floor instead of digital
            // silence. Require a longer pause and a pitched reply well
            // above that floor before releasing the old attenuation.
            // Allow up to 80 ms of faint consonants between the noise
            // floor and the first pitched vowel. Do not boost the lead-in.
            if(!restart&&(faintSamples>=6*BLOCK||leadAllowance>0)&&(residualCut||energy>2400*2400)&&voiced
                    &&count==BLOCK&&power>=count*290.0*290&&power<count*2400.0*2400){
                restart=true;
                gain=1;
                clearEnvelope();
            }
            if(faintSamples>=6*BLOCK)leadAllowance=4*BLOCK;
            else leadAllowance=Math.max(0,leadAllowance-count);
            if(power>=count*290.0*290)leadAllowance=0;
            faintSamples=audible?0:Math.min(6*BLOCK,faintSamples+count);
            // Measure the onset over its sounding portion, but keep the
            // original sum for the noise and transient tests below.
            double sumSquares=power;
            power/=restart&&lead>=2?count-lead:count;
            // Loss can hide a speaker change. Two audible, complete blocks
            // over 18 dB below a loud caller can start with a consonant.
            // On correlated speech, discard the old vowel hold and cap the
            // initial estimate at 4x. Unpitched audio still cannot get boost.
            boolean quietPair=replyBlocks==1&&candidate&&previousPower>=180*180&&
                    energy>4800*4800&&energy>Math.max(previousPower,power)*64;
            // A fading M17 vowel can fall below 290 RMS in the second
            // block. Use the weak-speech floor only after a clear onset
            // and with both Codec2 flags plus an independent pitch match.
            boolean fadingVowel=quietPair&&codecVoice&&voiced&&previousPower>=350*350&&
                    power>=220*220&&power<290*290;
            if(fadingVowel||(quietPair&&power>=290*290)){
                clearEnvelope();
                energy=Math.max(power,600*600);
                // Check for a vowel spanning the first two returned blocks.
                // Only ease this block, without extending the speech hold.
                if(!voiced&&power>=350*350&&power<1200*1200)brief=briefPitch();
            }
            // After a 12–18 dB drop, a consonant can precede the first
            // pitched vowel. A full pitch match can reset the envelope.
            // A short match only eases this block, without extending the
            // speech hold. Limit either correction to about 2x.
            boolean moderate=replyBlocks==1&&!quietPair&&candidate&&previousPower>=290*290&&power>=350*350&&
                    energy>4800*4800&&energy>Math.max(previousPower,power)*16&&
                    (voiced||briefPitch());
            if(moderate&&voiced){
                clearEnvelope();
                energy=Math.max(Math.max(previousPower,power),1200*1200);
            }
            havePrevious=count==BLOCK;
            if(havePrevious)System.arraycopy(samples,at+count-HISTORY,window,0,HISTORY);
            newSyllable(voiced,tone,power);
            // A conference can switch to a voice below the 290 RMS onset
            // threshold without a gap. Require 80 ms of continuous pitch
            // before replacing the previous speaker's envelope. Keep
            // the normal near-noise-floor gain limit and amplitude ramp.
            if(count==BLOCK&&voiced&&power>=220*220&&power<400*400&&energy>power*4
                    &&!hum(samples,at,count,sumSquares,true)){
                if(++weakFrames==4){
                    energy=power;
                    weakFrames=lowerFrames=softFrames=softVoiced=0;
                    lowerPeak=softPeak=replyPower=0;
                }
            }else weakFrames=0;
            if(voiced&&power>=(lightHint?205*205:290*290))voicedHold=7;
            else if(voicedHold>0)voicedHold--;
            // Compare with the level before the drop. Normal release
            // would otherwise move the threshold while we gather evidence.
            // Track moderate dips independently so a transition through
            // an intermediate level cannot delay the strong-drop path.
            if(lowerFrames==0)lowerReference=energy;
            if(voiced&&power>=290*290&&lowerReference>power*2.15){
                lowerPeak=Math.max(lowerPeak,power);
                lowerFrames++;
            }else{
                lowerFrames=0;lowerPeak=0;
            }
            if(softFrames==0||voicedHold==0)reference=energy;
            if(reference>power*10){
                if(softFrames<5)softFrames++;
                if(voicedHold==0){
                    softVoiced=0;softPeak=0;
                }else if(voiced&&power>=290*290){
                    softVoiced++;
                    softPeak=Math.max(softPeak,power);
                    if(softFrames>=5&&softVoiced>=3){
                        energy=softPeak;lowerFrames=0;lowerPeak=0;
                        softFrames=softVoiced=0;softPeak=0;
                    }
                }
            }else{
                softFrames=softVoiced=0;softPeak=0;
            }
            // Without a gap, require two consecutive pitched blocks.
            // For a drop over 18 dB, bring the envelope down early with
            // a floor at half the target. A smaller drop of at least 6 dB
            // only eases attenuation without replacing the envelope.
            // A fading syllable can precede another distinct drop, so
            // compare the latest pair again after a further 6 dB fall.
            double pair=Math.max(previousPower,power);
            boolean falling=lowerFrames==2||lowerFrames>2&&lowerPeak>pair*4;
            // After packet loss, two full pitched blocks over 12 dB
            // below the old voice can release its cut. Limit that first
            // correction to 2x. Keep 4x for the deeper 18 dB drop only.
            boolean deepDrop=energy>pair*64;
            // Lower voices need one block of pitch history. If the first
            // reliable match came in block two, let block three confirm it.
            boolean returnedPair=count==BLOCK&&(replyBlocks==1||latePitch)&&energy>pair*16;
            latePitch=replyBlocks==1&&lowerFrames==1;
            // A short pitch match on the first decoded block can count
            // toward the pair only if the next block confirms normal
            // voicing. A second loss or partial block breaks the pair.
            boolean lowPair=replyBlocks==1&&openingPitch&&voiced&&power>=290*290&&returnedPair;
            openingPitch=replyBlocks==2&&lowReply;
            // The initial gain ceiling protects brief dips. Three more full
            // pitched blocks confirm sustained quiet speech. Release that
            // ceiling using the loudest of those blocks, never a noise tail.
            if(confirmReply>0){
                if(count!=BLOCK||lowerFrames==0)confirmReply=0;
                else if(--confirmReply==0){
                    energy=Math.min(energy,lowerPeak);
                    lowerFrames=0;lowerPeak=0;
                }
            }
            // After loss, two pitched blocks at least 12 dB down can
            // release even a modest cut left by the previous speaker.
            // Keep the stricter threshold and 4x ceiling for deeper cuts.
            boolean loudPrior=energy>3600*3600;
            if((lowerFrames>=2||lowPair)&&((deepDrop&&loudPrior)||(returnedPair&&energy>2400*2400))){
                int floorRms=loudPrior&&deepDrop&&(replyBlocks==1||followsPartial)?600:1200;
                energy=Math.max(pair,floorRms*floorRms);
                confirmReply=count==BLOCK&&energy>pair?3:0;
                lowerFrames=softFrames=softVoiced=0;
                lowerPeak=softPeak=0;
            }else if(falling&&lowerReference>3600*3600&&lowerReference>pair*4&&replyPower==0){
                replyPower=Math.max(pair,3000*3000);
            }else if(lowerFrames==3&&lowerReference>pair*4&&replyPower==3000*3000){
                // A third consecutive voiced block can release the
                // remaining cut to unity. Keep the old loud envelope.
                replyPower=Math.max(pair,2400*2400);
            }
            boolean changing=previousPower>=290*290&&previousPower<2400*2400&&
                (power>previousPower*1.25||power<previousPower*.8);
            // A decoder may return silence before the next caller. Keep
            // both observation slots until sound starts or the ordinary
            // 80 ms pause takes over. Never bridge a gap between the pair.
            if(replyBlocks==2&&silentSamples>=4*BLOCK)replyBlocks=0;
            else if(replyBlocks==1||(replyBlocks==2&&power>=16*16))replyBlocks--;
            // A short suffix may not contain a full low-pitch period.
            // In that case start the pair on the next complete block.
            if(partialAfterLoss&&!voiced)replyBlocks=2;
            // A new speaker can arrive even at normal listening levels.
            // Require a jump in both crest and relative level so repeated
            // peaks of a sustained vowel keep their original shape.
            // Only reuse the old level to locate a late crest. The prefix
            // still has to match before the gain cut can be delayed.
            boolean resumePeak=held&&continued&&at==from;
            double priorPower=resumePeak?repairPower:previousPower,priorPeak=resumePeak?repairPeak:previousPeak;
            boolean suddenPeak=priorPower>0&&peak>priorPeak*1.25&&peak*peak>priorPower*6;
            previousPeak=peak;
            previousPower=power;
            if(lowerFrames>=7){
                energy=Math.min(energy,lowerPeak);
                lowerFrames=0;lowerPeak=0;
            }
            // Unvoiced consonants change level rapidly. Short, steady noise
            // after a vowel should return to unity before the next syllable.
            if(!voiced&&voicedHold>0&&power>=180*180&&power<1200*1200){
                if(steady<4)steady=power>tailPower*.55&&power<tailPower*1.8?steady+1:1;
                tailPower=power;
            }else steady=0;
            // Codec2 3200 can take 60–100 ms to establish pitch. If a
            // rising vowel is the first confirmed speech after that delay,
            // use the short reply ramp. Leave the unpitched lead untouched.
            boolean delayedVowel=highCodec2&&openingBlocks==0&&!afterRepair&&energy==0&&
                voiced&&count==BLOCK&&gain==1&&
                power>=350*350&&power<2400*2400&&priorPower>=180*180&&power>priorPower;
            double goal;
            // Preserve consonants attached to a vowel. Once a dip has
            // removed the boost, subsequent broadband hiss must not
            // rebuild it or change the level of the returning vowel.
            boolean pulsingTail=count==BLOCK&&!voiced&&voicedHold>0
                &&quiet>0&&gain==1&&power<1200*1200&&delta>=sumSquares*.80;
            // A few samples above the threshold at the end of a pause
            // should still trigger peak protection. Wait for 5 ms
            // of sound before seeding the next block’s speech level.
            boolean fragment=restart&&lead>=2&&!voiced&&sounding<40&&power<2400*2400;
            // The lighter Codec2 filter omits a 3 dB bass boost. Compensate
            // only for voiced speech with independent pitch evidence.
            boolean lightVowel=lightHint&&voiced;
            int floor=lightVowel?128:180,full=lightVowel?248:350;
            if(fragment||(pulsingTail&&voicedHold<=4)||power<floor*floor||voicedHold==0&&!voiced&&power<1200*1200){
                // Don't chase background noise or raise the gain during a pause.
                // With no speech envelope, ease back to unity for audible
                // consonants. Never apply positive gain to them on their own.
                goal=energy==0&&audible?1:Math.min(1,gain);
                if(++quiet>=25){energy=0;softFrames=softVoiced=0;softPeak=0;}
            }else{
                quiet=0;
                // Keep the short consonant boost for the first 40 ms
                // without teaching the envelope a new noise level.
                double priorEnergy=energy;
                if(energy==0)energy=power;
                else{
                    // A short Codec2 1600 crest can mask the vowel that follows.
                    // Require both decoder and pitch evidence before releasing
                    // quickly below target. Keep the ordinary filter's slower
                    // response after 200 ms to preserve vowels across loss.
                    boolean fallingVowel=lowCodec2&&codecVoice&&voiced&&
                        power>=full*full&&power<2400*2400&&power*2<energy;
                    double rate=.065;
                    if(power>energy)rate=.55;
                    else if(fallingVowel&&(initial||lightVowel))rate=.70;
                    else if(fallingVowel||(lightVowel&&energy<2400*2400))rate=.30;
                    energy+=(power-energy)*rate;
                }
                // After 200 ms of decoder-confirmed speech, increase the M17 1600
                // trim over the next ten voiced blocks. Gaps do not advance it.
                // Retain the same gain cap and fade the trim out at target.
                double target=2400;
                if(lowCodec2&&codecVoice&&!lightHint&&energy<2400*2400)
                    target+=(400+20*Math.max(0,voiceBlocks-10))*(1-energy/(2400.0*2400));
                goal=Math.max(.10,Math.min(lightVowel?7.9:5.6,target/Math.sqrt(energy)));
                if(pulsingTail)energy=priorEnergy;
                // Gradual transition through the noise floor.
                if(goal>1&&power<full*full)goal=1+(goal-1)*(Math.sqrt(power)-floor)/(full-floor);
                if(!voiced&&voicedHold==0)goal=Math.min(1,goal);
                if(steady>=4)goal=Math.min(goal,1+Math.max(0,gain-1)*.24);
            }
            // Limit the old envelope's effect without resetting its history.
            // This path can restore unity but cannot boost above it.
            if(replyPower>0){
                if(energy<=replyPower||power>=replyPower*2)replyPower=0;
                else if(power>=180*180)goal=Math.max(goal,2400/Math.sqrt(Math.max(replyPower,power)));
            }
            // A brief syllable can end before a second voiced block arrives.
            // For a drop over 10 dB, ease severe attenuation for this block
            // without resetting the envelope. Allow a changing unpitched
            // sound only within 60 ms of a vowel.
            // A brief closure can break the power comparison during a
            // quiet reply. Preserve the partial release for smooth consonants
            // within the vowel hold, without extending it or boosting hiss.
            boolean consonant=voicedHold>=3&&onsetFrames>=5&&candidate&&gain>=.4&&power<1200*1200;
            boolean shortReply=replyPower==0&&!tone&&(voiced||lowReply||consonant||changing&&voicedHold>=4)
                &&power>=290*290&&power<2400*2400&&energy>4800*4800&&power*10<energy;
            // After loss, accept smooth speech or a changing onset. A
            // 3200 packet can confirm a rougher consonant with a voiced
            // second half (mask already shifted). Keep the envelope check
            // even with a hint so steady filtered noise stays attenuated.
            boolean attack=afterRepair&&at==from&&count==BLOCK&&candidate
                    &&(delta<sumSquares*.45||(highCodec2&&(voiceMask&3)==3))
                    &&power>=350*350&&power<1200*1200&&gain<.4&&energy>4800*4800;
            boolean shapedReply=attack&&changingEnvelope(samples,at,sumSquares);
            if(attack&&(delta<sumSquares*.18||shapedReply||
                    (mixedVoice&&delta<sumSquares*.30&&coherentSlopes(samples,at))))shortReply=true;
            if(shortReply)goal=Math.max(goal,pitchedReturn||shapedReply?1:.75);
            // Two consecutive pitched frames can ease the previous cut
            // toward unity. Never amplify on this evidence alone.
            boolean weakReply=weakFrames>=2&&gain<1&&power<290*290;
            if(weakReply)goal=Math.max(goal,1);
            // One weak frame can be a decoder artifact. Bound the initial
            // vowel boost and keep attenuation on an isolated hiss burst.
            boolean quietConsonant=false;
            if(restart&&power<2400*2400){
                if(voiced)goal=Math.min(goal,3);
                else if(delta>sumSquares*.8){
                    // A quiet consonant can occupy most of a split reply.
                    // A full-block ramp can bury its entire attack when the
                    // preceding packet ends just below the audible threshold.
                    // Use the same 5 ms release as a short reply, keeping
                    // faint hiss and loud unpitched bursts at their old gain.
                    quietConsonant=power>=290*290&&power<1200*1200;
                    double limit=quietConsonant?Math.max(.75,gain):gain;
                    goal=Math.min(goal,limit);
                }
            }
            if(moderate&&!voiced)goal=Math.max(goal,Math.min(2,2400/Math.sqrt(power)));
            if(brief)goal=Math.max(goal,Math.min(2.4,2400/Math.sqrt(power)));
            // One pitch estimate at the edge of a pause can be a transient.
            // Ease the gain limit for the first complete frame of speech.
            // After a strong unboosted fragment, use the existing brief
            // vowel ceiling until a second complete block arrives.
            // A fragment below the speech floor also needs a complete
            // confirming frame before the stronger vowel boost.
            if(partialOnset)goal=Math.min(goal,
                (priorPower>=1200*1200&&gain<=1)||(splitOpening&&priorPower<290*290)?2.4:splitOpening&&peak*peak>4*power?3.2:3.6);
            partialOnset=restart&&lead>=2;
            // A gap or a very loud onset should not inherit the previous
            // syllable's boost for an entire block.
            boolean drop=goal<gain&&(quiet>0||gain>goal*2);
            double next=drop?goal:gain+(goal-gain)*(goal<gain?.84:.72);
            int ramp=drop?Math.min(16,count):count;
            // Ramp over 12 ms for a confirmed vowel and 5 ms for a
            // short reply or a confirmed quiet M17 return.
            // A short loss discards pitch history. A held Codec2 flag alone
            // is weaker evidence than a new pitch match. Blend the 12 ms
            // vowel and 20 ms ordinary attacks without extending the hold.
            boolean heldReturn=at==from&&carry>0&&codecVoice&&candidate&&voicedHold>0&&
                goal>1&&goal>gain&&power>=350*350&&count==BLOCK;
            if((voiced||brief||moderate)&&goal>1&&goal>gain&&power>=350*350)ramp=Math.min(ramp,96);
            // A quiet, noisy consonant after a pause can keep a loud
            // caller's cut. Let a rising, correlated vowel reach unity
            // in 5 ms even before a full pitch period is available.
            if(openingBlocks==1&&candidate&&gain<1&&goal==1&&priorPower>=180*180&&
                    priorPower<350*350&&power>priorPower*4&&power<1200*1200){
                next=1;
                ramp=Math.min(ramp,40);
            }
            if(delayedVowel&&goal>gain){
                // Reach the target in 5 ms up to the brief vowel ceiling.
                // Never reduce the ordinary ramp for a very soft caller.
                next=Math.min(goal,Math.max(next,2.4));
                ramp=Math.min(ramp,40);
            }
            if(softReturn||fadingVowel||shortReply||weakReply||quietConsonant)ramp=Math.min(ramp,40);
            double start=drop&&peak*gain>12000?Math.max(next,12000/peak):gain;
            // A fresh caller can be almost twice the target level without
            // triggering the fast drop. Bound both ends of the gain ramp
            // using this block, before device boost reaches its limiter.
            double higherGain=Math.max(gain,next);
            if(power*higherGain*higherGain>3000.0*3000){
                double rms=Math.sqrt(power);
                next=Math.min(next,2750/rms);
                start=Math.min(start,3600/rms);
                ramp=Math.min(16,count);
            }
            // A loud voice can start partway through a block. Including the
            // quiet prefix in its RMS overestimates the gain it can tolerate.
            // Use the already decoded samples to fade before the first peak.
            int fadeAt=restart&&next>gain?lead:0;
            // A repair can split an IAX packet mid-word. Apply the same
            // 16-sample fade inside the real run, never across the repair.
            if(count>16&&peak*gain>5000&&peak*peak>power*2.5){
                int edge=0;
                double prefix=0,openingPower=0;
                // Only broaden onset detection for a fast cut that would
                // otherwise turn the preceding vowel down by over 2.5 dB.
                boolean fastCut=ramp==16&&next<gain*.75&&suddenPeak;
                // Work in leveled sample units so quiet speech can keep
                // its existing gain through all but the last 2 ms.
                // A moderate onset may never reach 5600. Keep the
                // threshold within 80% of the peak for those frames.
                // Cap the threshold so a two-stage attack still fades before
                // the first loud step, even with a high inherited gain.
                double boundary=Math.min(9000,Math.max(Math.min(5600,peak*gain*.8),peak*gain*.42)),prefixPeak=0;
                while(edge<count){
                    if(edge==56)openingPower=prefix/56;
                    double x=samples[at+edge];
                    if(Math.abs(x)*gain>=boundary){
                        double tail=(sumSquares-prefix)/(count-edge);
                        // A vowel can start on a crest and dip immediately.
                        // Its remaining RMS may look quiet even when the old
                        // gain would drive the first sample into speaker compression.
                        boolean crest=Math.abs(x)*gain>9000&&x*x*edge>prefix*12;
                        // A 4 dB rise is enough when the first 7 ms
                        // still match the prior voice. Avoid mistaking a
                        // vowel rising from a repaired gap for a new caller.
                        boolean sameLead=suddenPeak&&peak>priorPeak*(fastCut?1.6:1.8)&&edge>=56&&
                            prefix>=priorPower*edge*.75&&prefix<=priorPower*edge*1.25;
                        // A slow attack can raise the average before it
                        // reaches the threshold. Check the first 7 ms
                        // independently when a stronger voice follows.
                        if(!sameLead&&fastCut&&peak>priorPeak*1.8&&edge>=72&&
                                prefix>priorPower*edge*1.25&&tail>priorPower*4)
                            sameLead=openingPower>=priorPower*.75&&openingPower<=priorPower*1.25;
                        // A brief crest can belong to the preceding vowel.
                        // Check the next 2 ms inside this decoded block before
                        // applying the louder caller's gain to the entire tail.
                        boolean isolated=false;
                        if(edge>=16&&edge+20<count&&Math.abs(x)<peak*.32){
                            double following=0;
                            for(int k=5;k<=20;k++){
                                double sample=samples[at+edge+k];
                                following+=sample*sample;
                            }
                            isolated=following<16*tail*.15&&following*gain*gain<16.0*3900*3900;
                            // A broader crest may fill those 2 ms at high gain.
                            // If it decays in the next 2 ms, keep looking for
                            // the loud onset. Both windows are already buffered.
                            if(!isolated&&suddenPeak&&edge+36<count&&following<16*tail*.15){
                                double later=0;
                                for(int k=21;k<=36;k++){
                                    double sample=samples[at+edge+k];
                                    later+=sample*sample;
                                }
                                isolated=later*gain*gain<16.0*3900*3900&&later<following*.5;
                            }
                        }
                        if(!isolated&&edge>=16&&(tail*edge>prefix*(sameLead?2.5:6)||crest)){
                            // A sub-millisecond crest can straddle a quiet
                            // opening vowel. Cap the peak without treating
                            // those few samples as a sustained loud caller.
                            if(count-edge<8&&next>=gain&&((lightVowel&&!highCodec2&&peak*gain<=6800)||
                                    (brief&&splitOpening&&peak*gain<=8000))){
                                next=Math.min(next,6800/peak);
                                break;
                            }
                            double ceiling=Math.min(2750/Math.sqrt(tail),6800/peak);
                            // Even if the target is already below the ceiling,
                            // keep the preceding syllable at its original gain.
                            if(ceiling<next||(sameLead&&next<gain)){
                                next=Math.min(next,ceiling);
                                start=prefixPeak*gain>9000?9000/prefixPeak:gain;
                                ramp=16;
                                fadeAt=edge-ramp;
                            }
                            break;
                        }
                        // A quiet, peaky vowel can cross the first threshold
                        // before the loud caller starts. Keep looking only
                        // when the previous gain would leave an excessive peak.
                        if(peak*gain<=7100)break;
                        prefixPeak=Math.max(prefixPeak,Math.abs(x));
                        boundary=Math.max(boundary,7100);
                    }
                    prefix+=x*x;
                    edge++;
                }
            }
            // When the onset is too early for a fade, bound the whole
            // short run. A single sample may be all that survived.
            if(count<BLOCK&&peak>0){
                double limit=6800/peak;
                if(fadeAt==0)start=Math.min(start,limit);
                next=Math.min(next,limit);
            }
            // An attack can break pitch detection before it needs limiting.
            // A short pulse may even be absent from the interpolated signal.
            // Locate the change in the original samples and retain the quiet
            // vowel until 2 ms before it, only with matching RMS and headroom.
            if(drop&&gain>2&&next<=1&&fadeAt==0&&priorPeak>0&&priorPeak*gain<3900&&
                    (suddenPeak||transientEnd>at)&&peak*next<=7095){
                int edge=0;
                double prefix=0;
                while(edge<count&&Math.abs((int)input[at+edge])<priorPeak*1.25){
                    double x=input[at+edge++];
                    prefix+=x*x;
                }
                double expected=priorPower*edge;
                if(edge>=56&&edge<count&&prefix>=expected*.75&&prefix<=expected*1.25){
                    start=gain;
                    fadeAt=edge-16;
                }
            }
            double step=(next-start)/ramp;
            double extra=heldReturn&&ramp==BLOCK&&fadeAt==0?(next-start)*.5:0;
            for(int i=0;i<count;i++){
                double v=samples[at+i]*(start+step*Math.min(ramp,Math.max(0,i+1-fadeAt)));
                if(extra!=0)v+=samples[at+i]*extra*(Math.min(i+1,96)/96.0-(i+1)/160.0);
                double abs=Math.abs(v);
                if(abs>20000)v=Math.copySign(20000+11000*Math.tanh((abs-20000)/11000),v);
                out[at+i]=(short)Math.round(v);
            }
            for(int i=transientStart;i<transientEnd;i++)
                out[i]=(short)Math.round(input[i]*transientScale);
            // A bounded click can end mid-decay at a packet edge. Keep its
            // scale for at most 1 ms of falling samples. Stop at a turn,
            // zero crossing or repair, without changing the speech gain.
            if(pulseEnd!=0){
                for(int i=at;i<at+count&&i<at+8;i++){
                    int x=input[i];
                    if(x*pulseEnd<=0||Math.abs(x)>=Math.abs(pulseEnd))break;
                    int limited=(int)Math.round(x*pulseScale);
                    if(Math.abs(limited)<Math.abs((int)out[i]))out[i]=(short)limited;
                    pulseEnd=x;
                }
            }
            pulseEnd=transientEnd==at+count?input[transientEnd-1]:0;
            pulseScale=transientScale;
            // The ramp and transient correction can overshoot even when the
            // estimated steady gain is safe. Inspect the actual output.
            if(count>16)easePeaks(out,at,count);
            // A late onset can leave the ramp unfinished at the frame edge.
            gain=fadeAt+ramp>count?start+step*(count-fadeAt):next;
        }
    }
}
