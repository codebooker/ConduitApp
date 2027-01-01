package local.relay.voice;
import java.util.Arrays;

class ReceiveLevelTest {
    static short[] wave(int amplitude,int frames){
        short[] out=new short[160*frames];
        for(int i=0;i<out.length;i++)out[i]=(short)Math.round(amplitude*Math.sin(i*Math.PI/10));
        return out;
    }
    static double rms(short[] values){
        double power=0;
        for(int i=values.length-160;i<values.length;i++)power+=(double)values[i]*values[i];
        return Math.sqrt(power/160);
    }
    static void pulsingTail(){
        for(int mask:new int[]{0,3})for(int peak:new int[]{310,420,640}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(660,10));
            java.util.Random random=new java.util.Random(87);
            for(int block=0;block<6;block++){
                short[] tail=new short[160];
                for(int i=0;i<160;i++)tail[i]=(short)((block%2==0?80:peak)*random.nextGaussian());
                short[] copy=tail.clone();
                double ratio=rms(level.apply(tail,mask))/rms(tail);
                assert Arrays.equals(copy,tail);
                if(block%2==1&&block>=3)assert ratio<=1.01:"pulsing tail "+block+" "+ratio;
            }
            assert rms(level.apply(wave(660,3)))>1900:"lost returning vowel";
        }
        System.out.println("PASS pulsing hiss after soft speech, decoded voice hints and returning vowel");
    }
    static void weakOnset(){
        for(int hz:new int[]{150,200,250,300}){
            short[] weak=new short[160];
            for(int i=0;i<160;i++){
                double a=2*Math.PI*hz*i/8000;
                weak[i]=(short)(350*Math.sin(a)+125*Math.sin(2*a));
            }
            for(boolean missing:new boolean[]{false,true}){
                ReceiveLevel level=new ReceiveLevel();
                level.apply(wave(13000,20));
                double first=rms(level.apply(weak));
                assert first<rms(weak)*.5:first;
                // A synthetic gap must not count as evidence of a new voice.
                if(missing){
                    level.concealed(weak);
                    assert rms(level.apply(weak))<rms(weak)*.5:hz;
                }
                double second=rms(level.apply(weak)),third=rms(level.apply(weak));
                assert second>first*1.6&&third>second&&third<=rms(weak)+1:hz+" "+second+" "+third;
                for(short sample:level.apply(wave(23000,1)))assert Math.abs((int)sample)<12500;
            }
        }
        System.out.println("PASS weak opening after loud speech, concealed pitch ignored and immediate loud return");
    }
    static void sustainedReply(){
        double low=Double.MAX_VALUE,high=0;
        int cases=0;
        for(int prior:new int[]{9000,13000,19000})for(int hz=65;hz<=300;hz+=5)
        for(int phase=0;phase<16;phase++)for(boolean loss:new boolean[]{false,true}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(prior,10));
            if(loss)level.concealed(new short[160]);
            short[] reply=new short[960];
            for(int i=0;i<reply.length;i++){
                double x=(i*hz/8000.0+phase/16.0)*2*Math.PI;
                reply[i]=(short)(900*(.77*Math.sin(x)+.31*Math.sin(2*x)+.25*Math.sin(4*x)+.12*Math.sin(6*x)));
            }
            short[] copy=reply.clone();
            double heard=rms(level.apply(reply));
            assert Arrays.equals(reply,copy);
            low=Math.min(low,heard);high=Math.max(high,heard);
            assert rms(level.apply(wave(26000,1)))<3300;
            cases++;
        }
        System.out.println(cases+" quiet handovers at 120 ms, RMS "+Math.round(low)+" to "+Math.round(high));
        assert low>=1600&&high<=3000;
    }
    static void deepStep(){
        for(int high:new int[]{16000,23000,31000}){
            for(int low:new int[]{520,660,890,1200}){
                ReceiveLevel level=new ReceiveLevel();
                level.apply(wave(high,16));
                short[] block=wave(low,1);
                assert rms(level.apply(block))<rms(block);
                double ratio=rms(level.apply(block))/rms(block);
                assert ratio>1&&ratio<=2:"missed quiet vowel "+ratio;
                for(short sample:level.apply(wave(high,1)))
                    assert Math.abs((int)sample)<12500:"loud return after brief voice";
            }
        }
        System.out.println("PASS two-block quiet vowels after an 18 dB drop and immediate loud return");
    }
    static void brokenSyllable(){
        // One weak vowel, a 20 ms closure and three unpitched blocks
        // within the same turn. A loud conference speaker came first.
        for(int seed=0;seed<32;seed++){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(22000,10));
            level.apply(new short[160]);
            level.apply(wave(440,1));
            level.apply(wave(120,1));
            java.util.Random noise=new java.util.Random(seed);
            double last=0;
            for(int frame=0;frame<10;frame++){
                short[] block=new short[160];
                for(int i=0;i<160;i++){
                    last=.82*last+noise.nextGaussian()*450;
                    block[i]=(short)Math.round(last);
                }
                double ratio=rms(level.apply(block))/rms(block);
                assert ratio<=1.01:"boosted noise "+seed+" "+frame+" "+ratio;
                if(frame<3)assert ratio>.45:"lost consonant "+seed+" "+frame+" "+ratio;
                if(frame>=6)assert ratio<.4:"lingering gain "+seed+" "+frame+" "+ratio;
            }
            for(short sample:level.apply(wave(30000,1)))assert Math.abs((int)sample)<12500;
        }
        System.out.println("PASS 32 short vowel closures, consonant recovery, noise decay and loud return");
    }
    static void briefReplies(){
        // The only voiced part can be a single 20 ms block before silence.
        // Retain some attenuation until sustained speech confirms the drop.
        for(int high:new int[]{11000,16000,26000})for(int low:new int[]{620,1200,2200}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(high,16));
            short[] soft=wave(low,1);
            double ratio=rms(level.apply(soft))/rms(soft);
            assert ratio>.50&&ratio<1:"brief reply ratio "+ratio;
            assert rms(level.apply(new short[320]))==0;
            for(short sample:level.apply(wave(high,1)))assert Math.abs((int)sample)<12500;
        }
        for(int seed=0;seed<16;seed++){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(24000,16));
            java.util.Random random=new java.util.Random(seed);
            for(int k=0;k<20;k++){
                short[] hiss=new short[160];
                int amplitude=k%2==0?500:800;
                for(int i=0;i<160;i++)hiss[i]=(short)(random.nextBoolean()?amplitude:-amplitude);
                double ratio=rms(level.apply(hiss))/amplitude;
                assert ratio<=1;
                if(k>=6)assert ratio<.4:"pumping noise "+ratio;
            }
        }
        System.out.println("PASS single-block quiet speech, silent gap, loud return and changing unpitched noise");
    }
    static void consonantAfterPause(){
        int cases=0;
        // A quiet consonant after a loud talker should be audible even
        // when the last block before it was just under the 180 RMS gate.
        for(int gap:new int[]{4,24,25,26})for(int lead:new int[]{0,150,179})
        for(int amplitude:new int[]{220,300,700,1100,1500})for(int seed=0;seed<8;seed++){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(26000,10));
            level.apply(new short[gap*160]);
            java.util.Random random=new java.util.Random(seed);
            short[] block=new short[160];
            for(int i=0;i<160;i++)block[i]=(short)(random.nextBoolean()?lead:-lead);
            assert rms(level.apply(block))<=lead;
            for(int i=0;i<160;i++)block[i]=(short)(random.nextBoolean()?amplitude:-amplitude);
            double ratio=rms(level.apply(block))/amplitude;
            assert ratio<=1;
            if(amplitude>=290&&amplitude<1200)assert ratio>.5:"buried consonant "+ratio;
            else assert ratio<.4:"noise release "+ratio;
            cases++;
        }
        System.out.println("PASS "+cases+" quiet consonant openings, faint hiss and loud bursts after pauses");
    }
    static void unpitchedReply(){
        for(int gap:new int[]{1,3,8,12})for(int seed=0;seed<24;seed++){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(16000,20));
            assert rms(level.apply(new short[160*gap]))==0;
            java.util.Random noise=new java.util.Random(seed);
            short[] block=new short[160];
            for(int frame=0;frame<6;frame++){
                for(int i=0;i<block.length;i++)block[i]=(short)(noise.nextBoolean()?-1500:1500);
                double ratio=rms(level.apply(block))/1500;
                assert ratio<=1:"unpitched boost "+ratio;
                if(frame==0)assert ratio<.4:"single noise frame triggered release";
                if(frame>=3)assert ratio>.9:"inherited attenuation "+ratio;
            }
        }
        System.out.println("PASS unpitched replies recover toward unity after a gap without noise boost");
    }
    static void impulses(){
        double worst=0;
        int loudest=0;
        for(int at=0;at<160;at++)for(short spike:new short[]{Short.MIN_VALUE,Short.MAX_VALUE}){
            ReceiveLevel level=new ReceiveLevel();
            double normal=rms(level.apply(wave(620,15)));
            short[] speech=wave(620,1);
            speech[at]=spike;
            short[] out=level.apply(speech);
            assert speech[at]==spike;
            for(short sample:out)loudest=Math.max(loudest,Math.abs((int)sample));
            double following=rms(level.apply(wave(620,1)));
            worst=Math.max(worst,Math.abs(20*Math.log10(normal/following)));
        }
        System.out.printf(java.util.Locale.ROOT,"Isolated impulse peak %d, following vowel change %.2f dB%n",loudest,worst);
        assert worst<1&&loudest<6000;
        short[] grouped=new short[480];
        grouped[159]=Short.MIN_VALUE;
        grouped[160]=Short.MAX_VALUE;
        grouped[479]=Short.MIN_VALUE;
        short[] original=grouped.clone();
        assert Arrays.equals(new ReceiveLevel().apply(grouped),new short[480]);
        assert Arrays.equals(grouped,original);
        // Preserve a real multi-sample onset, lower peaks and partial buffers.
        short[] onset=new short[160];
        onset[30]=onset[31]=Short.MAX_VALUE;
        short[] preserved=new ReceiveLevel().apply(onset);
        assert preserved[30]>0&&preserved[31]>0;
        onset[30]=11999;onset[31]=0;
        assert new ReceiveLevel().apply(onset)[30]>0;
        assert new ReceiveLevel().apply(new short[]{Short.MAX_VALUE})[0]>0;
        System.out.println("PASS isolated clicks at all 160 positions, grouped edges, input integrity and sustained onset");
    }
    static void boostedClicks(){
        int peak=0;
        double worst=0;
        for(int width:new int[]{1,2})for(int magnitude:new int[]{10000,11999,12000,14000})
        for(int sign:new int[]{1,-1})for(int at=0;at<=160-width;at++){
            ReceiveLevel level=new ReceiveLevel();
            double normal=rms(level.apply(wave(620,15)));
            short[] speech=wave(620,1);
            for(int i=0;i<width;i++)speech[at+i]=(short)(sign*magnitude);
            short[] raw=speech.clone();
            short[] played=Speaker.voice(level.apply(speech),true,Speaker.DEFAULT);
            assert Arrays.equals(raw,speech);
            if(magnitude<12000||width>1)assert played[at]*raw[at]>0;
            for(short x:played)peak=Math.max(peak,Math.abs((int)x));
            double following=rms(level.apply(wave(620,1)));
            worst=Math.max(worst,Math.abs(20*Math.log10(normal/following)));
        }
        System.out.printf(java.util.Locale.ROOT,"Boosted click speaker peak %d, following vowel change %.2f dB%n",peak,worst);
        assert peak<10000&&worst<.5;
    }
    static void boundaryClicks(){
        int peak=0,cases=0;
        double worst=0;
        for(int width=2;width<=8;width++)for(int left=1;left<width;left++)
        for(int amplitude:new int[]{10000,11999,12000,14000,24000,32000})
        for(int sign:new int[]{1,-1}){
            short[] pair=wave(620,2);
            for(int i=0;i<width;i++)pair[160-left+i]=(short)(amplitude*(i%2==0?1:sign));
            short[] raw=pair.clone();
            ReceiveLevel joined=new ReceiveLevel(),split=new ReceiveLevel();
            double normal=rms(joined.apply(wave(620,15)));
            split.apply(wave(620,15));
            short[] out=joined.apply(pair);
            assert Arrays.equals(pair,raw);
            for(int i=0;i<320;i+=160){
                short[] part=split.apply(Arrays.copyOfRange(pair,i,i+160));
                assert Arrays.equals(part,Arrays.copyOfRange(out,i,i+160));
            }
            for(short x:Speaker.voice(out,true,Speaker.DEFAULT))peak=Math.max(peak,Math.abs((int)x));
            short[] next=joined.apply(wave(620,1));
            assert Arrays.equals(next,split.apply(wave(620,1)));
            worst=Math.max(worst,Math.abs(20*Math.log10(normal/rms(next))));
            cases++;
        }
        System.out.printf(java.util.Locale.ROOT,"Boundary clicks %d, speaker peak %d, following vowel change %.2f dB%n",cases,peak,worst);
        assert peak<10000&&worst<.5;
    }
    static void briefClicks(){
        double worst=0;
        int loudest=0;
        for(int width=2;width<=8;width++)for(int at=0;at<=160-width;at++)
            for(int sign:new int[]{-1,1}){
                ReceiveLevel level=new ReceiveLevel();
                double normal=rms(level.apply(wave(620,15)));
                short[] speech=wave(620,1);
                for(int i=0;i<width;i++)speech[at+i]=(short)((i%2==0?1:sign)*32000);
                short[] raw=speech.clone();
                short[] played=Speaker.voice(level.apply(speech),true,Speaker.DEFAULT);
                assert java.util.Arrays.equals(raw,speech);
                for(int i=at;i<at+width;i++)assert played[i]*raw[i]>0;
                for(short sample:played)loudest=Math.max(loudest,Math.abs((int)sample));
                double following=rms(level.apply(wave(620,1)));
                worst=Math.max(worst,Math.abs(20*Math.log10(normal/following)));
            }
        System.out.printf(java.util.Locale.ROOT,"Brief click speaker peak %d, following vowel change %.2f dB%n",loudest,worst);
        assert worst<.5&&loudest<10000;
    }
    static void splitPulse(){
        int cases=0;
        for(int gap:new int[]{1,2})for(boolean reverse:new boolean[]{false,true})
        for(int width=gap+2;width<=8;width++)for(int start=0;start<=160-width;start++)
            for(int sign:new int[]{1,-1}){
                short[] block=wave(620,1);
                for(int i=0;i<width;i++)
                    block[start+(reverse?width-1-i:i)]=(short)(sign*(i==0?-24000:i<=gap?0:30000));
                short[] raw=block.clone();
                ReceiveLevel level=new ReceiveLevel();
                level.apply(wave(620,10));
                short[] played=level.apply(block);
                assert Arrays.equals(raw,block);
                double sum=0;
                for(int i=start;i<start+width;i++){
                    assert Integer.signum(played[i])==Integer.signum(raw[i]);
                    sum+=(double)played[i]*played[i];
                }
                assert Math.sqrt(sum/width)<=2751:"gap "+gap+" RMS "+Math.sqrt(sum/width);
                assert rms(level.apply(wave(620,1)))>2200;
                cases++;
            }
        System.out.println("PASS "+cases+" short bipolar pulses, shape, energy ceiling and following speech");
    }
    static void mixedOpening(){
        for(int gap:new int[]{640,800,1120}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(26000,20));
            level.apply(new short[gap]);
            short[] reply=new short[160];
            for(int i=0;i<reply.length;i++)reply[i]=(short)(850*Math.sin(i*Math.PI/3));
            double ratio=rms(level.apply(reply))/rms(reply);
            assert ratio>.95&&ratio<=1:ratio;
        }
        System.out.println("PASS correlated reply after a loud caller recovers to unity without boost");
    }
    static void longPause(){
        int cases=0;
        for(int loud:new int[]{8000,16000,31000})for(int floor:new int[]{0,15,65,125})
        for(int reply:new int[]{520,760,1100,1600,2200,3100,5000}){
            if(floor>15&&reply>3100)continue;
            short[] before=wave(loud,20),opening=wave(reply,1);
            short[] noise=new short[160];
            java.util.Random random=new java.util.Random(127);
            for(int i=0;i<noise.length;i++)noise[i]=(short)(floor<=15?floor:floor*random.nextGaussian());
            short[] reference=null;
            for(int frames:new int[]{24,25,26,50,125}){
                ReceiveLevel level=new ReceiveLevel();
                level.apply(before);
                for(int k=0;k<frames;k++){
                    short[] out=level.apply(noise);
                    for(int i=0;i<noise.length;i++)assert Math.abs((int)out[i])<=Math.abs((int)noise[i]);
                }
                short[] first=level.apply(opening);
                if(reference==null)reference=first;
                double change=20*Math.log10(rms(first)/rms(reference));
                assert Math.abs(change)<.1:"previous "+loud+" floor "+floor+" reply "+reply+
                        " pause "+frames*20+" ms changed "+change+" dB";
                cases++;
            }
        }
        System.out.println("PASS "+cases+" first vowels across 480–2500 ms of silence and low background noise");
    }
    static void quietPause(){
        int cases=0;
        for(int amplitude:new int[]{520,820,1200,1600,2100,10000,30000})
        for(int length:new int[]{640,720,800,960,1120,1600,3200,4000})
        for(int floor:new int[]{0,15})
        for(int seed=0;seed<8;seed++){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(amplitude,25));
            short[] pause=new short[length];
            Arrays.fill(pause,(short)floor);
            level.apply(pause);
            short[] noise=new short[320];
            java.util.Random random=new java.util.Random(seed);
            for(int i=0;i<noise.length;i++)noise[i]=(short)(random.nextGaussian()*490);
            short[] out=level.apply(noise);
            for(int i=0;i<noise.length;i++)assert Math.abs((int)out[i])<=Math.abs((int)noise[i]):
                "noise boosted after "+amplitude+" gap "+length+" at "+i;
            short[] reply=level.apply(wave(620,10));
            assert rms(reply)>2200&&rms(reply)<2500:"quiet reply after hiss "+rms(reply);
            cases++;
        }
        System.out.println("PASS "+cases+" quiet and loud voices, pause, no hiss boost and recovery of next quiet voice");
    }
    static void noisyPause(){
        for(int floor:new int[]{25,70,130})for(int seed=0;seed<16;seed++){
            java.util.Random random=new java.util.Random(seed);
            short[] pause=new short[960];
            for(int i=0;i<pause.length;i++)pause[i]=(short)(random.nextGaussian()*floor);
            for(int gap:new int[]{959,960})for(boolean speech:new boolean[]{true,false}){
                ReceiveLevel level=new ReceiveLevel();
                level.apply(wave(26000,20));
                for(int i=0;i<gap;i+=160){
                    short[] block=Arrays.copyOfRange(pause,i,Math.min(gap,i+160));
                    short[] out=level.apply(block);
                    for(int j=0;j<out.length;j++)assert Math.abs(out[j])<=Math.abs(block[j]);
                }
                short[] reply=wave(760,1);
                if(!speech)for(int j=0;j<160;j++)reply[j]=(short)(random.nextGaussian()*550);
                double first=rms(level.apply(reply));
                if(speech&&gap==960)assert first>1000&&first<1200:first;
                else assert first<=rms(reply):first;
                for(short x:level.apply(wave(31000,1)))assert Math.abs((int)x)<12500;
            }
        }
        System.out.println("PASS quiet replies after 120 ms of low background noise, hiss and loud return");
    }
    static void extraSilence(){
        for(int amplitude:new int[]{520,760,1600,3000,8000,20000})for(int offset=0;offset<160;offset++){
            short[] before=wave(30000,11);
            Arrays.fill(before,1600+offset,1760,(short)0);
            short[] reply=new short[480];
            System.arraycopy(wave(amplitude,2),0,reply,offset,320);
            short[] first=null;
            for(int frames:new int[]{3,4,25}){
                ReceiveLevel level=new ReceiveLevel();
                level.apply(before);
                level.apply(new short[frames*160]);
                short[] out=level.apply(reply);
                if(first==null)first=out;
                else assert Arrays.equals(first,out):"extra silence at "+offset+" level "+amplitude;
            }
        }
        System.out.println("PASS identical replies after 80, 100 and 520 ms gaps at 960 amplitude and offset combinations");
    }
    static void splitPause(){
        double min=Double.MAX_VALUE,max=0;
        for(int offset=0;offset<160;offset++){
            int end=1600+offset,start=end+640;
            short[] signal=Arrays.copyOf(wave(30000,11),2880);
            Arrays.fill(signal,end,signal.length,(short)0);
            System.arraycopy(wave(760,2),0,signal,start,320);
            short[] original=signal.clone();
            short[] out=new ReceiveLevel().apply(signal);
            assert Arrays.equals(original,signal);
            for(int i=end;i<start;i++)assert out[i]==0;
            double rms=LevelSpeechTest.rms(Arrays.copyOfRange(out,start,start+320));
            min=Math.min(min,rms);max=Math.max(max,rms);
            ReceiveLevel stream=new ReceiveLevel();
            for(int i=0;i<signal.length;i+=160)
                assert Arrays.equals(stream.apply(Arrays.copyOfRange(signal,i,i+160)),Arrays.copyOfRange(out,i,i+160));
        }
        double spread=20*Math.log10(max/min);
        System.out.printf(java.util.Locale.ROOT,"40 ms reply after split 80 ms pause, 160 offsets, %.0f to %.0f RMS, %.2f dB spread%n",min,max,spread);
        assert min>1350&&max<1900&&spread<2;
    }
    static void quietBoundary(){
        for(int samples:new int[]{639,640,641})for(int noise:new int[]{0,15,16,170}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(30000,10));
            short[] pause=new short[samples];
            Arrays.fill(pause,(short)noise);
            for(short x:level.apply(pause))assert Math.abs(x)<=noise;
            short[] reply=wave(620,1);
            double first=rms(level.apply(reply));
            boolean restarted=samples>=640&&noise<16;
            assert restarted?first>800&&first<1000:first<400:first;
            for(short x:level.apply(wave(31000,1)))assert Math.abs((int)x)<12500;
        }
        System.out.println("PASS 80 ms pause boundary, no gain on noise, limited first vowel and loud return");
    }
    static void replies(){
        for(int previous:new int[]{2000,2400,3200,6400,16000,30000}){
            for(int gap:new int[]{0,1,2,3,7,20,24,25}){
                ReceiveLevel level=new ReceiveLevel();
                level.apply(wave(previous,20));
                assert Arrays.equals(new short[160*gap],level.apply(new short[160*gap]));
                short[] reply=wave(620,10);
                short[] out=level.apply(reply);
                double settled=rms(out);
                assert settled>2200&&settled<2500:previous+" gap "+gap+" reply "+settled;
                // Lost packets between callers and inside a reply are silence.
                // A single weak voiced frame must not reset the envelope.
                level=new ReceiveLevel();
                level.apply(wave(previous,20));
                level.apply(new short[160*gap]);
                assert rms(level.apply(wave(620,1)))<1000||gap>=25;
                assert rms(level.apply(new short[480]))==0;
                assert rms(level.apply(reply))>2200;
                for(short sample:level.apply(wave(31000,1)))assert Math.abs((int)sample)<12500;
            }
        }
        System.out.println("PASS quieter replies within 200 ms across 48 prior levels and gap combinations, missing burst and loud return");
    }
    static void moderateReplies(){
        double worst=0;
        for(int db=4;db<=10;db++)for(int amplitude:new int[]{680,1300,3100,7500}){
            int prev=(int)Math.round(amplitude*Math.pow(10,db/20.));
            for(int gap:new int[]{0,2,8,20}){
                ReceiveLevel l=new ReceiveLevel();
                l.apply(wave(prev,40));
                l.apply(new short[gap*160]);
                short[] after=l.apply(wave(amplitude,12));
                double diff=Math.abs(20*Math.log10(rms(after)/2400));
                worst=Math.max(worst,diff);
                // Returning to the previous speaker must not clip.
                for(short sample:l.apply(wave(prev,1)))assert Math.abs((int)sample)<12500;
            }
        }
        System.out.printf(java.util.Locale.ROOT,"Moderate replies after 240 ms, worst error %.2f dB%n",worst);
        assert worst<1:worst;
        ReceiveLevel l=new ReceiveLevel();
        l.apply(wave(4000,20));
        assert rms(l.apply(wave(1500,4)))<1400:"brief dip was boosted";
        System.out.println("PASS 112 moderate caller changes with silence and loud return, short dip preserved");
    }
    static void lowVoice(){
        double worst=0;
        for(int hz:new int[]{63,64,65,66,68,70,72,75,78,80,82,84,86,90,100,110,120})for(int phase=0;phase<8;phase++){
            short[] speech=new short[3200],pure=new short[3200];
            for(int i=0;i<speech.length;i++){
                double a=2*Math.PI*hz*i/8000+phase*.7;
                speech[i]=(short)Math.round(660*Math.sin(a)+210*Math.sin(3*a)+120*Math.sin(5*a)+95*Math.sin(8*a));
                pure[i]=(short)Math.round(660*Math.sin(a));
            }
            ReceiveLevel l=new ReceiveLevel();
            short[] leveled=l.apply(speech);
            double error=Math.abs(20*Math.log10(LevelSpeechTest.rms(leveled)/2400));
            worst=Math.max(error,worst);
            assert error<1:hz+" Hz, error "+error;
            assert Arrays.equals(new ReceiveLevel().apply(pure),pure):"boosted tone "+hz;
            assert rms(l.apply(pure))==rms(pure):"lingering tone "+hz;
            ReceiveLevel separate=new ReceiveLevel();
            for(int at=0;at<speech.length;at+=160)
                assert Arrays.equals(Arrays.copyOfRange(leveled,at,at+160),
                    separate.apply(Arrays.copyOfRange(speech,at,at+160)));
        }
        System.out.printf(java.util.Locale.ROOT,"PASS 136 low harmonic voices and pure tones, worst target error %.2f dB%n",worst);
    }
    static void noisyHum(){
        int cases=0;
        for(int hz:new int[]{49,50,51,59,60,61,99,100,101,119,120,121,150,180}){
            for(double noise:new double[]{.025,.05,.10,.15,.18})for(int phase=0;phase<5;phase++){
                short[] tone=new short[3200];
                java.util.Random random=new java.util.Random(77+phase);
                for(int i=0;i<tone.length;i++){
                    double a=phase+2*Math.PI*hz*i/8000;
                    tone[i]=(short)(670*(Math.sin(a)+noise*random.nextGaussian()));
                }
                short[] result=new ReceiveLevel().apply(tone);
                assert Arrays.equals(tone,result):"boosted hum "+hz+" noise "+noise+" phase "+phase;
                cases++;
            }
        }
        // A weak upper harmonic may fit the first lag alone. Speech still
        // needs gain even if one pitch test confuses it with a steady tone.
        for(int hz=70;hz<=140;hz+=5)for(int harmonic=2;harmonic<=10;harmonic++){
            short[] voice=new short[3200];
            for(int i=0;i<voice.length;i++){
                double a=2*Math.PI*hz*i/8000;
                voice[i]=(short)(670*(Math.sin(a)+.1*Math.sin(harmonic*a)));
            }
            assert rms(new ReceiveLevel().apply(voice))>2000:hz+" harmonic "+harmonic;
        }
        System.out.println("PASS "+cases+" noisy low tones at unity and 135 weak harmonic voices leveled");
    }
    static void offsetHum(){
        int cases=0;
        for(int dc:new int[]{-500,-150,-80,-50,-20,20,50,80,150,500})
        for(int hz:new int[]{50,60,99,100,101,119,120,121,150,180})for(int phase=0;phase<8;phase++){
            short[] tone=new short[1600],voice=new short[1600];
            for(int i=0;i<tone.length;i++){
                double a=phase*.7+2*Math.PI*hz*i/8000;
                tone[i]=(short)Math.round(dc+660*Math.sin(a));
                voice[i]=(short)Math.round(tone[i]+210*Math.sin(3*a)+120*Math.sin(5*a));
            }
            ReceiveLevel level=new ReceiveLevel();
            assert Arrays.equals(level.apply(tone),tone):"offset hum "+dc+" "+hz+" "+phase;
            if(hz>=99)assert rms(level.apply(voice))>1900:"offset speech "+dc+" "+hz+" "+phase;
            cases++;
        }
        System.out.println("PASS "+cases+" offset tones at unity and 640 harmonic replies");
    }
    static void hum(){
        for(int hz:new int[]{99,100,101,119,120,121})for(int phase=0;phase<8;phase++){
            short[] hum=new short[3200],speech=new short[3200];
            for(int i=0;i<hum.length;i++){
                double a=(2*Math.PI*hz*i/8000)+phase*.7;
                hum[i]=(short)Math.round(660*Math.sin(a)+5*Math.cos(11*a));
                speech[i]=(short)Math.round(660*Math.sin(a)+210*Math.sin(3*a)+120*Math.sin(5*a));
            }
            ReceiveLevel l=new ReceiveLevel();
            assert Arrays.equals(l.apply(hum),hum):"boosted hum "+hz;
            l.apply(wave(800,10));
            assert rms(l.apply(hum))==rms(hum):"inherited gain";
            assert rms(l.apply(speech))>1900:"suppressed low voice "+hz;
        }
        System.out.println("PASS 48 low hum cases, no lingering boost and low-pitched harmonic speech retained");
    }
    static void transitions(){
        for(int hz:new int[]{110,180,255})for(int pause:new int[]{0,5,20}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(12728,30));
            level.apply(new short[160*pause]);
            short[] soft=new short[160*15];
            for(int i=0;i<soft.length;i++){
                double a=i*2*Math.PI*hz/8000;
                soft[i]=(short)Math.round(600*(1.28*Math.sin(a)+.52*Math.sin(3*a)+.29*Math.sin(5*a)));
            }
            short[] out=level.apply(soft);
            double settled=rms(out);
            assert settled>1800&&settled<2700:hz+" "+pause+" "+settled;
            for(short sample:level.apply(wave(31000,1)))assert Math.abs((int)sample)<12500;
        }
        System.out.println("PASS loud to soft recovery within 300 ms across three pitches and three pause lengths");
        for(double color:new double[]{0,.5,.8}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(800,12));
            java.util.Random r=new java.util.Random(87);
            double state=0;
            for(int frame=1;frame<=8;frame++){
                short[] noise=new short[160];
                for(int i=0;i<160;i++){
                    state=state*color+Math.sqrt(1-color*color)*r.nextGaussian();
                    noise[i]=(short)(440*state);
                }
                double ratio=rms(level.apply(noise))/rms(noise);
                if(frame<=2)assert ratio>3:ratio;
                if(frame>=6)assert ratio<1.35:ratio;
                if(frame==8)assert ratio==1:ratio;
            }
        }
        System.out.println("PASS brief unvoiced onset retained and steady noise gain below 2.61 dB in sixth frame");
    }
    static short sample(boolean harmonic,int t,int amplitude){
        double x=t*2*Math.PI/(harmonic?48:20);
        return (short)(amplitude*(harmonic?.55*Math.sin(x)+.18*Math.sin(3*x)+
            .23*Math.sin(5*x)+.18*Math.sin(12*x):Math.cos(x)));
    }
    static void midBlock(){
        int peak=0,cases=0;
        double second=0;
        for(boolean prior:new boolean[]{false,true})for(boolean voice:new boolean[]{false,true}){
            short[] quiet=new short[160];
            for(int i=0;i<160;i++)quiet[i]=sample(prior,i,prior?1300:700);
            for(int edge=1;edge<160;edge++)for(int phase:new int[]{0,3,9,17}){
                ReceiveLevel level=new ReceiveLevel();
                short[] before=null;
                for(int b=0;b<5;b++)before=level.apply(quiet);
                short[] block=quiet.clone();
                int amplitude=phase==0?10000:phase==3?17000:30000;
                for(int i=edge;i<160;i++)block[i]=sample(voice,i+phase,amplitude);
                short[] first=level.apply(block);
                short[] speaker=Speaker.voice(first,true,Speaker.DEFAULT);
                for(int i=edge;i<160;i++)peak=Math.max(peak,Math.abs((int)speaker[i]));
                if(edge>=64){
                    double original=0,played=0;
                    for(int i=0;i<40;i++){
                        original+=(double)before[i]*before[i];
                        played+=(double)first[i]*first[i];
                    }
                    assert played>=original*.5:"quiet prefix lost at "+edge+" phase "+phase;
                }
                for(int i=0;i<160;i++)block[i]=sample(voice,160+i+phase,amplitude);
                second=Math.max(second,rms(level.apply(block)));
                cases++;
            }
        }
        assert peak<20000&&second<3000:peak+" "+second;
        System.out.println("PASS "+cases+" mid-block transitions, default speaker peak "+peak+
            ", next block max RMS "+Math.round(second));
    }
    static void peakyPrefix(){
        // A vowel with several aligned harmonics crosses the attack
        // detector before a much louder station takes over the same frame.
        int cases=0,peak=0,dips=0;
        double worst=0;
        for(int prior:new int[]{1400,2200,3200,5000})for(int phase=0;phase<48;phase+=3){
            short[] quiet=new short[160];
            for(int i=0;i<160;i++){
                double v=0;
                for(int k=1;k<=6;k++)v+=Math.cos((i+phase)*k*Math.PI/24);
                quiet[i]=(short)(prior*v/4);
            }
            ReceiveLevel reference=new ReceiveLevel();
            for(int i=0;i<5;i++)reference.apply(quiet);
            short[] before=reference.apply(quiet);
            for(int edge=80;edge<160;edge++){
                ReceiveLevel level=new ReceiveLevel();
                for(int i=0;i<5;i++)level.apply(quiet);
                short[] block=quiet.clone();
                for(int i=edge;i<160;i++)block[i]=sample(true,i+phase,30000);
                short[] first=level.apply(block);
                for(int i=edge;i<160;i++)peak=Math.max(peak,Math.abs((int)first[i]));
                worst=Math.max(worst,rms(first));
                double original=0,played=0;
                for(int i=0;i<48;i++){
                    original+=(double)before[i]*before[i];
                    played+=(double)first[i]*first[i];
                }
                if(played<original*.5)dips++;
                cases++;
            }
        }
        assert peak<8000&&worst<3000&&dips*100<cases:peak+" / "+worst+" / "+dips;
        System.out.println("PASS "+cases+" sharp vowel transitions, prefix dips "+dips+", peak "+peak+", max RMS "+Math.round(worst));
    }
    static void fallingCrest(){
        // Same stream, quiet station followed by a change of pitch and level
        // at any sample. The first crest can be louder than the rest of the vowel.
        java.util.Random random=new java.util.Random(13);
        int peak=0;
        for(int j=0;j<30000;j++){
            int frequency=85+random.nextInt(260),phase=random.nextInt(100);
            int edge=random.nextInt(160),amplitude=7000+random.nextInt(24000);
            short[] quiet=wave(500+random.nextInt(900),6);
            short[] in=Arrays.copyOf(quiet,160);
            for(int i=edge;i<160;i++){
                double x=(i+phase)*frequency*Math.PI/4000;
                in[i]=(short)(amplitude*(.55*Math.sin(x)+.25*Math.sin(2*x)+.12*Math.sin(5*x)+.08*Math.sin(7*x)));
            }
            short[] raw=in.clone();
            ReceiveLevel level=new ReceiveLevel();
            short[] before=level.apply(quiet);
            short[] out=level.apply(in);
            assert Arrays.equals(raw,in);
            for(short sample:out)peak=Math.max(peak,Math.abs((int)sample));
            assert peak<=9000:"crest "+peak+" at case "+j;
            if(j==20540){
                // A loud final millisecond previously hid the leading peak.
                assert out[150]<-5000&&out[150]>=-6800;
                for(int i=0;i<120;i++)assert Math.abs(out[i]-before[800+i])<100;
            }
        }
        System.out.println("PASS 30000 mixed-pitch caller changes, raw input preserved, peak "+peak);
    }
    static void broadCrest(){
        // The last cycle of the quiet voice lasts longer than the 2 ms
        // attack window. A louder reply starts after it has faded out.
        for(int amp=600;amp<=2000;amp+=100){
            short[] intro=wave(amp,5),lead=wave(200,1);
            for(int i=16;i<38;i++)lead[i]=(short)(3*amp*Math.sin((i-15)*Math.PI/12));
            short[] block=lead.clone();
            for(int i=72;i<160;i++)block[i]=(short)(20000*Math.sin(i*Math.PI/10));
            ReceiveLevel reference=new ReceiveLevel(),level=new ReceiveLevel();
            reference.apply(intro);
            level.apply(intro);
            short[] baseline=reference.apply(lead),out=level.apply(block);
            double played=0,original=0;
            for(int j=0;j<40;j++){
                played+=out[j]*out[j];
                original+=baseline[j]*baseline[j];
            }
            assert played>=original*.8:"broad crest lost at "+amp;
            for(short v:out)assert Math.abs((int)v)<=7095:"peak at "+amp;
        }
        System.out.println("PASS broad vowel before a louder reply at 15 levels");
    }
    static void isolatedCrest(){
        int cases=0,peak=0;
        double worst=0;
        for(int bump=16;bump<=30;bump++){
            short[] lead=wave(1200,1);
            for(int j=0;j<5;j++)lead[bump+j]=(short)(3600*Math.sin((j+1)*Math.PI/6));
            ReceiveLevel reference=new ReceiveLevel();
            short[] intro=wave(1200,5);
            reference.apply(intro);
            short[] baseline=reference.apply(lead);
            for(int phase=0;phase<20;phase++)for(int edge=72;edge<145;edge+=4){
                ReceiveLevel level=new ReceiveLevel();
                level.apply(intro);
                short[] block=lead.clone();
                for(int j=edge;j<160;j++)block[j]=(short)(20000*Math.sin((j+phase)*Math.PI/10));
                short[] out=level.apply(block);
                double played=0,original=0;
                for(int j=0;j<40;j++){
                    played+=out[j]*out[j];
                    original+=baseline[j]*baseline[j];
                }
                assert played>=original*.5:"early cut at "+bump+" before "+edge;
                for(short v:out)peak=Math.max(peak,Math.abs((int)v));
                worst=Math.max(worst,rms(out));cases++;
            }
        }
        assert peak<=7095&&worst<3000:peak+" / "+worst;
        System.out.println("PASS "+cases+" isolated vowel crests before loud replies, peak "+peak+", max RMS "+Math.round(worst));
    }
    static void twoStageAttack(){
        java.util.Random r=new java.util.Random(5);
        short[] soft=wave(700,5);
        int peak=0;
        double max=0;
        for(int j=0;j<2000;j++){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(soft);
            short[] block=wave(700,1);
            int edge=r.nextInt(160),phase=r.nextInt(48);
            // A 3 ms consonant before the loud vowel must not inherit
            // the full boost from the previous caller.
            double scale=.1+r.nextDouble()*.3;
            for(int i=edge;i<160;i++)
                block[i]=(short)(sample(true,i+phase,30000)*(i<edge+24?scale:1));
            short[] out=level.apply(block);
            for(short x:out)peak=Math.max(peak,Math.abs((int)x));
            max=Math.max(max,rms(out));
        }
        assert peak<10000&&max<3000:peak+" / "+max;
        System.out.println("PASS 2000 two-stage attacks, peak "+peak+", max RMS "+Math.round(max));
    }
    static void speakerAttack(){
        double worst=0;
        int peak=0;
        for(int amplitude:new int[]{5000,6750,7200,16000,31000})
        for(int prior:new int[]{0,700})for(int phase=0;phase<20;phase++){
            ReceiveLevel level=new ReceiveLevel();
            if(prior!=0)level.apply(wave(prior,40));
            short[] signal=new short[160];
            for(int i=0;i<160;i++)signal[i]=(short)Math.round(amplitude*Math.cos((i+phase)*Math.PI/10));
            short[] first=Speaker.voice(level.apply(signal),true,Speaker.DEFAULT);
            for(short v:first)peak=Math.max(peak,Math.abs((int)v));
            double settled=rms(Speaker.voice(level.apply(wave(amplitude,15)),true,Speaker.DEFAULT));
            assert settled>6700&&settled<6800;
            worst=Math.max(worst,Math.abs(20*Math.log10(rms(first)/settled)));
        }
        assert worst<1.5&&peak<15000:worst+" "+peak;
        System.out.printf(java.util.Locale.ROOT,"PASS 200 speaker onsets, peak %d, worst first block %.2f dB from settled%n",peak,worst);
    }
    static void shortBuffers(){
        // Every possible trailing block, including just below and above
        // the pitch comparison threshold. A preceding loud block also
        // tests the large differences at the history boundary.
        java.util.Random r=new java.util.Random(77);
        for(int tail=0;tail<=160;tail++){
            short[] pcm=new short[480+tail];
            for(int i=0;i<pcm.length;i++){
                double phase=2*Math.PI*i*(tail+68)/8000;
                pcm[i]=(short)(i<160?(i%8<4?-32768:32767):
                    670*Math.sin(phase)+240*Math.sin(3*phase)+80*r.nextGaussian());
            }
            int mask=r.nextInt();
            short[] raw=pcm.clone();
            ReceiveLevel whole=new ReceiveLevel(),parts=new ReceiveLevel();
            short[] result=whole.apply(pcm,mask);
            assert Arrays.equals(raw,pcm);
            for(int at=0;at<pcm.length;at+=160){
                int end=Math.min(pcm.length,at+160);
                short[] slice=parts.apply(Arrays.copyOfRange(pcm,at,end),mask);
                assert Arrays.equals(slice,Arrays.copyOfRange(result,at,end)):"tail "+tail;
                mask>>>=2;
            }
            short[] next=wave(950,2);
            assert Arrays.equals(whole.apply(next),parts.apply(next)):"history "+tail;
        }
        System.out.println("PASS 161 trailing block lengths, full-scale history, voice flags and next block");
    }
    static void repairedReply(){
        int cases=0;
        for(int loud:new int[]{12000,24500,31000})for(int soft:new int[]{500,750,1000})
        for(int gap=1;gap<=5;gap++)for(boolean split:new boolean[]{true,false}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(loud,20));
            short[] fill=Arrays.copyOf(wave(loud,1),160*gap);
            if(split){
                for(int i=0;i<fill.length;i+=160)level.concealed(Arrays.copyOfRange(fill,i,i+160));
            }else level.concealed(fill);
            short[] reply=wave(soft,3);
            short[] out=level.apply(reply);
            assert gap==5||rms(Arrays.copyOf(out,160))<soft:"boosted isolated frame";
            assert rms(out)>1200:"slow reply "+loud+" "+soft+" "+gap+" "+rms(out);
            assert Arrays.equals(reply,wave(soft,3));
            short[] back=level.apply(wave(31000,1));
            assert rms(back)<3200;
            for(short x:back)assert Math.abs((int)x)<12500;
            cases++;
        }
        System.out.println("PASS "+cases+" quiet replies within 60 ms of repaired gaps and bounded loud returns");
    }
    static void mixedReplies(){
        int cases=0;
        for(int amplitude:new int[]{12000,24500,31000})for(int soft:new int[]{500,750,1000})
        for(int count=0;count<160;count++)for(boolean full:new boolean[]{false,true}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(amplitude,20));
            short[] frame=wave(amplitude,2),out=new short[320];
            short[] voice=wave(soft,4);
            int split=320-count;
            System.arraycopy(voice,0,frame,split,count);
            short[] raw=frame.clone();
            if(full)level.concealInto(frame,out,0,160);
            if(split>160)level.concealInto(frame,out,160,split);
            if(count>0)level.applyInto(frame,out,split,320,0);
            assert Arrays.equals(frame,raw);
            for(int i=split;i<320;i++)assert Math.abs((int)out[i])<=soft:"boosted partial reply";
            short[] reply=level.apply(Arrays.copyOfRange(voice,count,count+480));
            assert rms(reply)>1200:"quiet mixed reply "+amplitude+" "+soft+" "+count+" "+rms(reply);
            short[] back=level.apply(wave(31000,1));
            assert rms(back)<3200;
            cases++;
        }
        java.util.Random random=new java.util.Random(815);
        for(int count=116;count<160;count++){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(24500,20));
            level.concealed(wave(24500,1));
            level.apply(Arrays.copyOf(wave(500,1),count));
            short[] hiss=new short[160];
            for(int i=0;i<160;i++)hiss[i]=(short)(random.nextInt(1601)-800);
            assert rms(level.apply(hiss))<=rms(hiss)+1:"boosted noise after partial speech";
        }
        System.out.println("PASS "+cases+" mixed IAX repair offsets, quiet replies, noise and loud returns");
    }
    static void repairedPause(){
        for(int amplitude:new int[]{12000,25000,31000}){
            ReceiveLevel control=new ReceiveLevel();
            control.apply(wave(amplitude,30));
            control.apply(new short[640]);
            short[] reply=wave(600,3);
            short[] expected=control.apply(reply);
            for(int real=0;real<=640;real+=160){
                for(boolean split:new boolean[]{false,true}){
                    ReceiveLevel level=new ReceiveLevel();
                    level.apply(wave(amplitude,30));
                    // A pitch repair, then silence crossing back into real audio.
                    level.concealed(wave(amplitude,1));
                    int remaining=640-real;
                    while(remaining>0){
                        int size=split?Math.min(73,remaining):remaining;
                        level.concealed(new short[size]);
                        remaining-=size;
                    }
                    if(real>0)level.apply(new short[real]);
                    assert Arrays.equals(expected,level.apply(reply)):"real pause samples "+real;
                }
            }
            ReceiveLevel active=new ReceiveLevel();
            active.apply(wave(amplitude,30));
            active.concealed(wave(amplitude,4));
            assert rms(active.apply(wave(600,1)))<500:"repeated speech counted as silence";
        }
        System.out.println("PASS quiet replies after mixed repaired and decoded silence");
    }
    static void repairBounds(){
        double boost=Math.pow(10,Speaker.DB[Speaker.DEFAULT]/20.0);
        for(int peak:new int[]{8000,16000,32000,-32768})for(int size:new int[]{8,24,40,80,160,320,960}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(620,10));
            short[] gap=new short[size];
            int ramp=Math.min(24,size/2);
            for(int i=0;i<ramp;i++)gap[size-1-i]=(short)(peak*(ramp-i-1)/ramp);
            short[] original=gap.clone();
            for(short x:level.concealed(gap))
                assert Math.abs((int)x)*boost<=20000:"repair triggered speaker limiter "+x;
            assert Arrays.equals(original,gap);
        }
        for(int size:new int[]{40,80,160,320,960}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(620,10));
            short[] gap=Arrays.copyOf(wave(25000,1),size);
            short[] heard=level.concealed(gap);
            double power=0;
            for(int i=0;i<Math.min(160,size);i++)power+=(double)heard[i]*heard[i];
            assert Math.sqrt(power/Math.min(160,size))<=3001:"loud repair hidden by silent tail";
        }
        System.out.println("PASS repaired voice and IAX ramps stay below default speaker compression after quiet speech");
    }
    static void recovery(){
        for(int blocks=1;blocks<=12;blocks++)for(int level:new int[]{500,800,1200,30000}){
            for(boolean noise:new boolean[]{false,true}){
                ReceiveLevel stream=new ReceiveLevel();
                stream.apply(wave(level,30));
                short[] fill=wave(level,1);
                short[] copy=fill.clone();
                for(int i=0;i<blocks;i++){
                    short[] out=stream.concealed(i==0?fill:new short[160]);
                    if(i>0)assert rms(out)==0;
                }
                assert Arrays.equals(fill,copy);
                if(noise){
                    short[] hiss=new short[480];
                    java.util.Random random=new java.util.Random(1234);
                    for(int i=0;i<hiss.length;i++)hiss[i]=(short)(random.nextBoolean()?360:-360);
                    assert rms(stream.apply(hiss))<=360:"gain leaked into hiss";
                }else{
                    short[] loud=stream.apply(wave(31000,1));
                    assert rms(loud)<3200;
                    for(short sample:loud)assert Math.abs((int)sample)<12500;
                }
            }
        }
        System.out.println("PASS 96 concealed gaps with sudden loud speech or noise, unchanged source and silent tails");
    }
    static void splitAttack(){
        int peak=0,cases=0;
        // A short IAX repair leaves a genuine speech run inside a frame.
        // A loud onset near its end must not inherit the quiet caller's gain.
        for(int size=1;size<160;size++)for(int width=1;width<=Math.min(size,8);width++)
        for(boolean before:new boolean[]{true,false}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(620,10));
            if(before)level.concealed(new short[160-size]);
            short[] raw=Arrays.copyOf(wave(620,1),size);
            for(int i=size-width;i<size;i++)raw[i]=(short)(i%2==0?30000:-30000);
            short[] played=level.apply(raw.clone());
            if(!before)level.concealed(new short[160-size]);
            for(int i=size-width;i<size;i++){
                assert raw[i]*played[i]>0;
                peak=Math.max(peak,Math.abs((int)played[i]));
            }
            if(size>=80)assert played[5]>2000:"lost quiet prefix "+size;
            cases++;
        }
        assert peak<=6800:"mixed IAX peak "+peak;
        System.out.println("PASS "+cases+" mixed IAX attacks with peak "+peak);
    }
    private static void mixedRuns(){
        ReceiveLevel split=new ReceiveLevel(),shared=new ReceiveLevel();
        java.util.Random r=new java.util.Random(569);
        for(int frame=0;frame<300;frame++){
            short[] raw=wave(frame%2==0?30000:350,1),original=raw.clone();
            short[] expected=new short[160],actual=new short[160];
            boolean gap=frame%3==0;
            for(int i=0,end;i<160;i=end){
                end=Math.min(160,i+(frame==0?1:1+r.nextInt(160)));
                short[] part=Arrays.copyOfRange(raw,i,end);
                short[] result=gap?split.concealed(part):split.apply(part);
                System.arraycopy(result,0,expected,i,end-i);
                if(gap)shared.concealInto(raw,actual,i,end);
                else shared.applyInto(raw,actual,i,end,0);
                gap=!gap;
            }
            assert Arrays.equals(expected,actual):frame;
            assert Arrays.equals(original,raw);
            assert Arrays.equals(split.apply(raw),shared.apply(raw));
        }
    }
    static void lateOnset(){
        // A moderate crest in the last 5 ms can be loud without clipping.
        for(int prior:new int[]{0,4000}){
            ReceiveLevel level=new ReceiveLevel();
            short[] block=new short[160];
            for(int i=0;i<160;i++)block[i]=(short)(prior*Math.cos(i*Math.PI/10));
            short[] previous=null;
            for(int j=0;j<5;j++)previous=level.apply(block);
            for(int i=119;i<160;i++)block[i]=(short)((prior==0?6849:8178)*
                Math.cos((i+(prior==0?25:0))*Math.PI/10));
            short[] heard=level.apply(block);
            double tail=0,lead=0,reference=0;
            for(int i=119;i<160;i++)tail+=(double)heard[i]*heard[i];
            for(int i=0;i<40;i++){
                lead+=(double)heard[i]*heard[i];
                reference+=(double)previous[i]*previous[i];
            }
            assert Math.sqrt(tail/41)<=3400:"late onset "+prior+" RMS "+Math.sqrt(tail/41);
            assert lead>=reference*.5:"attenuated prior voice";
        }
        System.out.println("PASS late onset from silence and steady speech");
    }
    static void earlyAttack(){
        short[] soft=new short[1600];
        for(int i=0;i<soft.length;i++)soft[i]=(short)(650*Math.sin(i*Math.PI/20));
        int cases=0,worst=0;
        for(int gap:new int[]{0,1,3,6})for(int edge:new int[]{0,1,4,8,15,16,20,70})
        for(int phase=0;phase<40;phase++)for(int amp:new int[]{4000,8000,16000,30000}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(soft);
            if(gap>0)level.concealed(new short[gap*160]);
            short[] loud=new short[160];
            for(int i=edge;i<160;i++){
                double x=(i+phase)*Math.PI/20;
                loud[i]=(short)(amp*(.55*Math.sin(x)+.3*Math.sin(2*x)+.15*Math.sin(3*x)));
            }
            short[] raw=loud.clone();
            short[] heard=level.apply(loud);
            assert Arrays.equals(raw,loud);
            for(short sample:heard)worst=Math.max(worst,Math.abs((int)sample));
            cases++;
        }
        assert worst>6700&&worst<=7095:"speaker onset "+worst;
        System.out.println("PASS "+cases+" soft-to-loud transitions across repairs, peak "+worst);
    }
    static void lowAfterLoss(){
        short[] loud=wave(24000,10),back=wave(31000,1);
        int cases=0;
        for(boolean fade:new boolean[]{false,true})
        for(double scale:new double[]{.60,1})
        for(int hz=63;hz<=84;hz++)for(int phase=0;phase<32;phase++)
        for(int gap:new int[]{1,40,80,120,159,160,320,480}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(loud);
            // A mixed IAX block ends in a repair. The first full block
            // afterward belongs to a quieter station.
            if(gap<160)level.apply(Arrays.copyOf(loud,160-gap));
            level.concealed(new short[gap]);
            short[] vowel=new short[160];
            for(int i=0;i<160;i++){
                double a=2*Math.PI*(i*hz/8000.0+phase/32.0);
                vowel[i]=(short)Math.round(scale*(720*Math.sin(a)+270*Math.sin(3*a)+150*Math.sin(5*a)+90*Math.cos(11*a)));
            }
            if(fade)for(int i=0;i<24;i++)vowel[i]=(short)(vowel[i]*i/24);
            short[] original=vowel.clone();
            double ratio=rms(level.apply(vowel))/rms(vowel);
            assert Arrays.equals(original,vowel);
            assert ratio>.65&&ratio<=1:"first low reply "+hz+" Hz "+phase+" gap "+gap+" ratio "+ratio;
            assert rms(level.apply(back))<3200;
            cases++;
        }
        java.util.Random noise=new java.util.Random(776);
        for(int gap=1;gap<160;gap++){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(loud);
            level.apply(Arrays.copyOf(loud,160-gap));
            level.concealed(new short[gap]);
            for(int block=0;block<3;block++){
                short[] hiss=new short[160];
                for(int i=0;i<hiss.length;i++)hiss[i]=(short)(noise.nextInt(1601)-800);
                assert rms(level.apply(hiss))<=rms(hiss)+1:"noise boost after "+gap+" samples";
            }
        }
        System.out.println("PASS "+cases+" low-pitched openings after 1–480 lost samples and immediate loud returns");
    }
    static void silentHalfAfterLoss(){
        for(int seed=0;seed<20;seed++){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(3100,3));
            level.apply(wave(18000,27));
            level.concealed(new short[320]);
            short[] packet=new short[320];
            java.util.Random noise=new java.util.Random(seed);
            double y=0;
            for(int i=160;i<320;i++){
                y=.82*y+300*noise.nextGaussian();
                packet[i]=(short)y;
            }
            // Only the second 20 ms half has both Codec2 voice flags.
            short[] out=level.apply(packet,12);
            assert rms(out)<=rms(packet):"stale pitch boosted noise "+seed;
            assert rms(level.apply(wave(900,3),63))>1500:"quiet vowel lost "+seed;
        }
        System.out.println("PASS silent half after a lost M17 packet, noise and returning vowel");
    }
    static void bridgeHandover(){
        int cases=0;
        for(int amplitude:new int[]{5600,6000,6500})for(int hz:new int[]{75,85,125,180})
        for(int phase=0;phase<16;phase++){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(amplitude,10));
            short[] reply=new short[640];
            for(int i=0;i<reply.length;i++){
                double x=(i+phase)*hz*2*Math.PI/8000;
                reply[i]=(short)(1800*Math.sin(x)+600*Math.sin(3*x)+350*Math.sin(5*x));
            }
            short[] played=level.apply(reply);
            double ratio=rms(played)/rms(reply);
            assert ratio>.80&&ratio<=1.01:hz+" Hz inherited gain "+ratio;
            assert rms(level.apply(wave(30000,1)))<3200;
            cases++;
        }
        System.out.println("PASS "+cases+" sustained bridge handovers, unity ceiling and loud return");
    }
    static void consonantAfterLoss(){
        java.util.Random rng=new java.util.Random(620);
        short[] loud=wave(9000,10),repair=new short[320],vowel=wave(1350,1);
        short[] packet=new short[320];
        for(int seed=0;seed<128;seed++){
            for(int i=0;i<160;i++)packet[i]=(short)(950*rng.nextGaussian());
            System.arraycopy(vowel,0,packet,160,160);
            ReceiveLevel radio=new ReceiveLevel();
            radio.apply(loud);
            radio.concealed(repair);
            short[] heard=radio.apply(packet);
            assert rms(heard)>rms(vowel):"quiet vowel after unvoiced onset "+seed;
            assert rms(heard)<2*rms(vowel);
            assert rms(radio.apply(wave(26000,1)))<3300;
            for(double alpha:new double[]{.6,.82,.95}){
                double y=0;
                for(int i=0;i<packet.length;i++){
                    y=alpha*y+950*Math.sqrt(1-alpha*alpha)*rng.nextGaussian();
                    packet[i]=(short)y;
                }
                ReceiveLevel noise=new ReceiveLevel();
                noise.apply(loud);
                noise.concealed(repair);
                assert rms(noise.apply(packet))<=rms(packet)+1:"boosted filtered noise "+seed;
            }
        }
        System.out.println("PASS quiet vowel after a consonant, filtered noise and loud return after packet loss");
    }
    static short[] harmonicReply(int amp,int frames,int hz){
        short[] samples=new short[frames*160];
        for(int i=0;i<samples.length;i++){
            double a=i*hz*Math.PI/4000;
            samples[i]=(short)Math.round(amp*(.77*Math.sin(a)+.22*Math.sin(3*a)+.1*Math.cos(4*a)));
        }
        return samples;
    }
    static void midLevelAfterLoss(){
        int cases=0;
        java.util.Random rng=new java.util.Random(1134);
        for(int previous:new int[]{5500,6000})for(int gap=1;gap<=3;gap++)
        for(int hz:new int[]{110,140,180,220,260})for(int amp:new int[]{780,1000,1300}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(harmonicReply(previous,20,160));
            level.concealed(new short[gap*160]);
            short[] reply=harmonicReply(amp,3,hz),copy=reply.clone();
            short[] heard=level.apply(reply);
            double ratio=rms(heard)/rms(reply);
            assert ratio>1.3&&ratio<4.1:previous+" "+gap+" "+hz+" "+amp+" "+ratio;
            assert Arrays.equals(reply,copy);
            assert rms(Arrays.copyOf(heard,160))<=rms(Arrays.copyOf(reply,160))+1;
            assert rms(level.apply(wave(26000,1)))<3300;
            ReceiveLevel noise=new ReceiveLevel();
            noise.apply(harmonicReply(previous,20,160));
            noise.concealed(new short[gap*160]);
            for(int i=0;i<reply.length;i++)reply[i]=(short)(rng.nextGaussian()*amp*.5);
            assert rms(noise.apply(reply))<=rms(reply)+1;
            cases++;
        }
        System.out.println("PASS "+cases+" intermediate-level callers, quiet replies after loss, hiss and loud returns");
    }
    static void moderateReplyAfterLoss(){
        int cases=0;
        double worst=0;
        for(int hz:new int[]{70,80,100,125,160,200,250,300})for(int offset=0;offset<32;offset++)
        for(int size:new int[]{160,320,480})for(int mask:new int[]{0,63}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(9000,10));
            level.concealed(wave(7500,size/160));
            short[] voice=new short[480];
            for(int i=0;i<voice.length;i++){
                double t=(offset+i)*hz*2*Math.PI/8000;
                voice[i]=(short)(1500*(.77*Math.sin(t)+.31*Math.sin(2*t)+.25*Math.sin(4*t)+.12*Math.sin(6*t)));
            }
            short[] copy=voice.clone();
            short[] heard=level.apply(voice,mask);
            assert Arrays.equals(copy,voice);
            double change=20*Math.log10(rms(heard)/rms(voice));
            assert change>=0&&change<10:hz+" Hz, phase "+offset+" after "+size+" samples: "+change+" dB";
            worst=Math.max(worst,Math.abs(20*Math.log10(rms(heard)/2400)));
            short[] loud=level.apply(wave(26000,1));
            assert rms(loud)<3300:rms(loud);
            cases++;
        }
        assert worst<6:worst;
        java.util.Random rng=new java.util.Random(892);
        for(int i=0;i<100;i++){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(9000,10));
            level.concealed(new short[320]);
            short[] hiss=new short[480];
            for(int j=0;j<hiss.length;j++)hiss[j]=(short)(900*rng.nextGaussian());
            assert rms(level.apply(hiss,i%2==0?63:0))<=rms(hiss)+1;
        }
        System.out.printf(java.util.Locale.ROOT,"PASS %d moderate replies after loss, worst third block %.2f dB from target%n",cases,worst);
    }
    static void splitVoiceCrest(){
        int peak=0,cases=0;
        for(int hz:new int[]{85,280})for(int edge:new int[]{84,86,88,136,138,140})
        for(int phase=0;phase<32;phase++)for(int gap:new int[]{0,1,2}){
            ReceiveLevel level=new ReceiveLevel();
            level.apply(wave(680,8));
            if(gap!=0)level.concealed(wave(420,gap));
            short[] raw=wave(680,3);
            for(int i=edge;i<raw.length;i++){
                double a=(i+phase)*hz*Math.PI/4000;
                raw[i]=(short)(5400*(Math.sin(a)+.8*Math.sin(2*a)+.65*Math.sin(3*a)
                    +.5*Math.sin(4*a)+.34*Math.sin(5*a)));
            }
            short[] copy=raw.clone(),played=level.apply(raw);
            assert Arrays.equals(copy,raw);
            for(int i=160;i<176;i++)peak=Math.max(peak,Math.abs((int)played[i]));
            assert rms(played)>1800&&rms(played)<3100;
            cases++;
        }
        assert peak<=7095:peak;
        System.out.println("PASS "+cases+" split voice attacks, second frame opening peak "+peak);
    }
    public static void main(String[] args){
        ReceiveLevel targetLevel=new ReceiveLevel();
        for(int db:new int[]{-8,-24,-13,-6,0}){
            short[] samples=wave(7095,2);
            targetLevel.targetPlayback(samples,db);
            int ceiling=db==0?7095:(int)(32768*Math.pow(10,db/20.0));
            for(short x:samples)assert Math.abs((int)x)<=ceiling;
            samples=new short[]{7095,-7095,0};
            targetLevel.targetPlayback(samples,db);
            assert samples[0]==ceiling&&samples[1]==-ceiling&&samples[2]==0;
        }
        short[] fullScale={Short.MIN_VALUE,Short.MAX_VALUE};
        targetLevel.targetPlayback(fullScale,-8);
        assert fullScale[0]==-13045&&fullScale[1]<=13045;
        sustainedReply();splitVoiceCrest();
        silentHalfAfterLoss();
        lowAfterLoss();bridgeHandover();
        lateOnset();
        earlyAttack();
        boundaryClicks();boostedClicks();mixedRuns();
        splitAttack();
        fallingCrest();
        repairBounds();recovery();consonantAfterLoss();midLevelAfterLoss();moderateReplyAfterLoss();
        repairedReply();repairedPause();mixedReplies();
        pulsingTail();weakOnset();shortBuffers();longPause();extraSilence();noisyPause();splitPause();quietBoundary();quietPause();
        midBlock();peakyPrefix();isolatedCrest();broadCrest();twoStageAttack();speakerAttack();splitPulse();mixedOpening();
        brokenSyllable();moderateReplies();lowVoice();hum();offsetHum();noisyHum();replies();transitions();impulses();briefClicks();consonantAfterPause();unpitchedReply();briefReplies();deepStep();
        short[] soft=wave(1400,60),loud=wave(14000,60);
        double low=rms(new ReceiveLevel().apply(soft)),high=rms(new ReceiveLevel().apply(loud));
        assert Math.abs(low-2400)<10&&Math.abs(high-2400)<10:low+" vs "+high;
        assert rms(new ReceiveLevel().apply(wave(150,50)))<110;
        ReceiveLevel level=new ReceiveLevel();
        short[] copy=soft.clone(),out=level.apply(soft);
        assert Arrays.equals(soft,copy);
        assert rms(level.apply(new short[8000]))==0;
        assert rms(level.apply(loud))<2410;
        // Uneven syllable envelopes, pauses and abrupt changes of speaker level.
        double[] average=new double[2];
        for(int k=0;k<2;k++){
            ReceiveLevel speech=new ReceiveLevel();
            for(int i=0;i<400;i++){
                int amplitude=(int)((k==0?2000:11000)*(.72+.25*Math.sin(.47*i)));
                boolean pause=i%29<4;
                short[] frame=speech.apply(wave(pause?0:amplitude,1));
                if(pause)assert rms(frame)==0;
                else if(i>=40)average[k]+=rms(frame);
            }
        }
        double difference=Math.abs(20*Math.log10(average[1]/average[0]));
        assert difference<3:difference;
        System.out.printf(java.util.Locale.ROOT,"PASS varying synthetic envelope and pauses, %.2f dB residual spread%n",difference);
        short[] full=new short[481];
        for(int i=0;i<full.length;i++)full[i]=(i%2==0?Short.MIN_VALUE:Short.MAX_VALUE);
        level.apply(soft);
        for(short v:level.apply(full))assert Math.abs((int)v)<=31000;
        for(int stride:new int[]{160,480}){
            ReceiveLevel split=new ReceiveLevel();
            for(int i=0;i<soft.length;i+=stride){
                short[] part=split.apply(Arrays.copyOfRange(soft,i,i+stride));
                assert Arrays.equals(part,Arrays.copyOfRange(out,i,i+stride));
            }
        }
        System.out.printf(java.util.Locale.ROOT,"PASS automatic receive level 20 dB spread to %.2f dB, noise, silence, peaks and DMR vs D-STAR grouping%n",Math.abs(20*Math.log10(high/low)));
    }
}
