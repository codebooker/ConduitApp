package local.relay.voice;

import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

/** Offline 16 kHz artificial syllables. Scale the decoded stream to isolate receive leveling. */
final class LevelSpeechTest {
    static short[] phrase(){return phrase(false);}
    static short[] phrase(boolean low){
        short[] pcm=new short[16000*4];
        double phase=0;
        Random noise=new Random(165);
        for(int i=0;i<pcm.length;i++){
            double t=i/16000.,syllable=t*4%1;
            phase+=2*Math.PI*(low?77+7*Math.sin(5*t):136+28*Math.sin(5*t))/16000;
            if(syllable>.88||i/4000%7==5)continue;
            double envelope=Math.sin(syllable*Math.PI/.88)*(.65+.35*Math.cos(13*t));
            double vowel=.55*Math.sin(phase)+.18*Math.sin(3*phase)+.23*Math.sin(5*phase)+.18*Math.sin(12*phase);
            pcm[i]=(short)(16000*envelope*(syllable<.12?.15*noise.nextGaussian():vowel));
        }
        return pcm;
    }
    static double rms(short[] pcm){
        double sum=0;
        for(double sample:pcm)sum+=sample*sample;
        return Math.sqrt(sum/pcm.length);
    }
    static int peak(short[] pcm){
        int max=0;
        for(short sample:pcm)max=Math.max(max,Math.abs((int)sample));
        return max;
    }
    static void transitions(String label,short[] loud){
        // Vary the cutoff through vowels, consonants and pauses. The same
        // decoder output is the reference so codec gain cannot bias the result.
        double[] errors=new double[52];
        int n=0;
        for(int db:new int[]{6,9,12,15}){
            short[] opening=Arrays.copyOf(loud,1920);
            double scale=Math.pow(10,-db/20.);
            for(int i=0;i<opening.length;i++)opening[i]=(short)Math.round(opening[i]*scale);
            double reference=rms(new ReceiveLevel().apply(opening));
            for(int cut=4000;cut<=loud.length&&cut<=30880;cut+=2240){
                ReceiveLevel level=new ReceiveLevel();
                level.apply(Arrays.copyOfRange(loud,cut-4000,cut));
                errors[n++]=Math.abs(20*Math.log10(rms(level.apply(opening))/reference));
            }
        }
        assert n==errors.length;
        Arrays.sort(errors);
        double median=(errors[25]+errors[26])/2;
        System.out.printf(Locale.ROOT,"%s 52 opening transitions, median %.2f dB, worst %.2f dB%n",label,median,errors[51]);
        assert errors[51]<5.5:label+" worst opening "+errors[51];
        assert median<3.5:label+" median "+median;
    }
    static void midPhrase(String label,short[] loud){
        // A bridge may switch callers partway into a word. Vary both
        // sides independently, preserving the exact same decoder samples.
        double[] errors=new double[144];
        int n=0;
        for(int db:new int[]{7,11,14})for(int start:new int[]{160,1920,4000,8000,14400,21120}){
            short[] reply=Arrays.copyOfRange(loud,start,start+1920);
            double scale=Math.pow(10,-db/20.);
            for(int i=0;i<reply.length;i++)reply[i]=(short)Math.round(reply[i]*scale);
            double reference=rms(new ReceiveLevel().apply(reply));
            for(int cut=5120;cut<=30880;cut+=3680){
                ReceiveLevel level=new ReceiveLevel();
                level.apply(Arrays.copyOfRange(loud,cut-4000,cut));
                errors[n++]=Math.abs(20*Math.log10(rms(level.apply(reply))/reference));
            }
        }
        assert n==errors.length;
        Arrays.sort(errors);
        double median=(errors[71]+errors[72])/2;
        System.out.printf(Locale.ROOT,"%s 144 mid-phrase transitions, median %.2f dB, worst %.2f dB%n",label,median,errors[143]);
        if(label.equals("Low P25"))assert errors[143]<6.5:"low P25 mid-phrase "+errors[143];
        assert median<2.5&&errors[143]<8:label+" mid-phrase "+median+" / "+errors[143];
    }
    static void shortReplies(String label,short[] loud){
        // Compare the first 80 ms after an 80 ms pause with the exact same
        // decoded reply on a fresh stream. Skip predominantly silent samples.
        double[] errors=new double[288];
        int n=0;
        for(int db:new int[]{7,11,14,17})for(int start:new int[]{160,480,800,1120,1920,4000,8000,14400,21120}){
            short[] reply=Arrays.copyOfRange(loud,start,start+640);
            double scale=Math.pow(10,-db/20.);
            for(int i=0;i<reply.length;i++)reply[i]=(short)Math.round(reply[i]*scale);
            double reference=rms(new ReceiveLevel().apply(reply));
            if(reference<700)continue;
            for(int cut=5120;cut<=30880;cut+=3680){
                ReceiveLevel level=new ReceiveLevel();
                level.apply(Arrays.copyOfRange(loud,cut-4000,cut));
                short[] pause=level.apply(new short[640]);assert peak(pause)==0;
                errors[n++]=Math.abs(20*Math.log10(rms(level.apply(reply))/reference));
            }
        }
        assert n>=100:label;
        Arrays.sort(errors,0,n);
        System.out.printf(Locale.ROOT,"%s %d short replies, median %.2f dB, worst %.2f dB%n",label,n,errors[n/2],errors[n-1]);
        assert errors[n/2]<2.5&&errors[n-1]<6.5:label+" short replies "+errors[n/2]+" / "+errors[n-1];
    }
    // Slide the same short decoded reply across a 20 ms packet boundary.
    // Keep both speakers and the 80 ms gap identical at each offset.
    static void splitReplies(String label,short[] loud){
        double[] spreads=new double[12];
        int n=0;
        for(int start:new int[]{480,800,1120,2360,2880,4000,6480,8000,10480,14400,16800,21120}){
            short[] reply=Arrays.copyOfRange(loud,start,start+320);
            double level=rms(reply);
            if(level<1000)continue;
            for(int i=0;i<reply.length;i++)reply[i]=(short)Math.round(reply[i]*700/level);
            double low=Double.MAX_VALUE,high=0;
            // A one-sample lead can complete the pause. A coarser
            // stride misses the largest gain error on decoded speech.
            for(int offset=0;offset<160;offset++){
                short[] signal=new short[2880];
                int end=1600+offset;
                System.arraycopy(loud,0,signal,offset,1600);
                System.arraycopy(reply,0,signal,end+640,320);
                short[] out=new ReceiveLevel().apply(signal);
                double value=rms(Arrays.copyOfRange(out,end+640,end+960));
                low=Math.min(low,value);high=Math.max(high,value);
                assert peak(out)<=31000;
            }
            spreads[n++]=20*Math.log10(high/low);
            // The first low P25 consonant previously lost over 6 dB
            // when shifted by one sample across the leading silence.
            if(label.equals("Low P25")&&start==480)assert spreads[n-1]<4:"split consonant "+spreads[n-1];
        }
        Arrays.sort(spreads,0,n);
        assert n>=5:label;
        System.out.printf(Locale.ROOT,"%s split replies %d, median %.2f dB, worst %.2f dB%n",label,n,spreads[n/2],spreads[n-1]);
        if(label.equals("M17 3200")||label.equals("M17 lighter 3200")||label.equals("M17 1600"))
            assert spreads[n/2]<6.0:label+" short vowel alignment";
        if(label.equals("Low P25")||label.startsWith("Low G.711"))
            assert spreads[n-1]<6.5:label+" inconsistent quiet reply across frame offsets";
        // The attack after an 80 ms pause can land in the last few
        // samples of a block. Compare all 160 alignments for both pitches.
        if(label.equals("Low M17 lighter 1600"))
            assert spreads[n-1]<6.2:label+" fragment overshoot "+spreads[n-1];
        if(label.contains("G.711")||label.endsWith("GSM"))
            assert spreads[n-1]<3.5:label+" split opening "+spreads[n-1];
        assert spreads[n-1]<8:label+" split replies "+spreads[n-1];
    }
    static void pauseBoundary(String label,short[] soft){
        // Anchor both runs to identical loud speech. Compare a decoded
        // reply 20 ms either side of the envelope expiration boundary.
        short[] before=ReceiveLevelTest.wave(30000,12);
        int cases=0;
        for(int start=0;start+640<=soft.length;start+=480){
            short[] reply=Arrays.copyOfRange(soft,start,start+640);
            if(rms(reply)<350)continue;
            short[] previous=null;
            for(int frames:new int[]{24,25,26}){
                ReceiveLevel stream=new ReceiveLevel();
                stream.apply(before);
                stream.apply(new short[frames*160]);
                short[] output=stream.apply(reply);
                if(previous!=null)assert Arrays.equals(previous,output):label+" pause at "+start;
                previous=output;
            }
            cases++;
        }
        assert cases>0:label;
        System.out.println("PASS "+label+" matched "+cases+" decoded replies at 480, 500 and 520 ms");
    }
    // Model a bridge switching speakers during a lost 40 ms packet. Compare
    // the first 100 ms of each reply to the same decoded audio on a fresh call.
    static void repairedChange(String label,short[] decoded){
        short[] loud=ReceiveLevelTest.wave(22000,10);
        double error=0,afterSilence=0;
        int quietStarts=0,deepCuts=0;
        int n=0;
        for(int i=0;i+800<=decoded.length;i+=80){
            short[] soft=Arrays.copyOfRange(decoded,i,i+800);
            double input=rms(soft);
            if(input<750)continue;
            for(int j=0;j<soft.length;j++)soft[j]=(short)(soft[j]*700/input);
            double reference=rms(new ReceiveLevel().apply(soft));
            if(reference<1000)continue;
            ReceiveLevel level=new ReceiveLevel();
            level.apply(loud);
            level.concealed(new short[320]);
            short[] leveled=level.apply(soft);
            // A 100 ms average can hide a buried first 20 ms. Measure
            // speech above the noise floor before the speaker boost.
            double first=rms(Arrays.copyOf(soft,160));
            if(first>=350&&first<1200){
                quietStarts++;
                if(rms(Arrays.copyOf(leveled,160))<first*.4)deepCuts++;
            }
            double db=20*Math.log10(rms(leveled)/reference);
            assert Double.isFinite(db):label;
            error+=Math.abs(db);
            ReceiveLevel delayed=new ReceiveLevel();
            delayed.apply(loud);
            delayed.concealed(new short[320]);
            delayed.apply(new short[160]);
            afterSilence+=Math.abs(20*Math.log10(rms(delayed.apply(soft))/reference));
            n++;
        }
        assert n>=200:label;
        if(label.startsWith("Low ")){
            System.out.println(label+" first block after repair, deep cuts "+deepCuts+"/"+quietStarts);
            assert quietStarts>=100&&deepCuts*3<quietStarts:label+" quiet reply onset";
        }
        double limit=label.startsWith("M17 ")?4.0:3.45;
        System.out.printf(Locale.ROOT,"%s after silent frame %.2f dB%n",label,afterSilence/n);
        assert afterSilence/n<limit:label+" quiet reply after silent frame "+afterSilence/n;
        assert error/n<limit:label+" quiet reply after repair "+error/n;
        System.out.printf(Locale.ROOT,"%s repaired change %d replies, mean absolute difference %.2f dB%n",label,n,error/n);
    }
    // A ~16 dB handover occupies the range between ordinary level
    // tracking and the strong-drop rule. Compare the first 60 ms with
    // the same decoded reply on a fresh stream.
    static void moderateChange(String label,short[] decoded){
        short[] loud=ReceiveLevelTest.wave(9000,10),gap=new short[320];
        double total=0;
        int n=0;
        for(int i=0;i+480<=decoded.length;i+=160){
            short[] voice=Arrays.copyOfRange(decoded,i,i+480);
            double input=rms(voice);
            if(input<750)continue;
            for(int j=0;j<voice.length;j++)voice[j]=(short)Math.round(voice[j]*950.0/input);
            double reference=rms(new ReceiveLevel().apply(voice));
            if(reference<1200)continue;
            ReceiveLevel level=new ReceiveLevel();
            level.apply(loud);
            level.concealed(gap);
            total+=Math.abs(20*Math.log10(rms(level.apply(voice))/reference));
            n++;
        }
        System.out.printf(Locale.ROOT,"%s moderate handover %d replies, mean error %.2f dB%n",label,n,total/n);
        if(label.equals("Low P25"))assert total/n<4:"low P25 after loss "+total/n;
        assert n>=60&&total/n<(label.contains("M17")?5.1:7.0):label+" moderate reply "+total/n;
    }
    static void measure(String label,short[] decoded){
        moderateChange(label,decoded);
        repairedChange(label,decoded);
        int max=peak(decoded);assert max>500;
        double[] min={Double.MAX_VALUE,Double.MAX_VALUE},high={0,0};
        for(int db=-18;db<=0;db+=2){
            double scale=32000*Math.pow(10,db/20.)/max;
            short[] audio=decoded.clone();
            for(int i=0;i<audio.length;i++)audio[i]=(short)Math.round(audio[i]*scale);
            short[] leveled=new ReceiveLevel().apply(audio);
            for(int path=0;path<2;path++){
                short[] result=Speaker.voice(leveled,path==1,Speaker.DEFAULT);
                assert peak(result)<=31000;
                double rms=rms(result);
                min[path]=Math.min(min[path],rms);
                high[path]=Math.max(high[path],rms);
            }
        }
        // A conference can keep several talkers in one stream. Exercise
        // the same gain state through a sudden change in both directions.
        short[] loud=new short[decoded.length],soft=new short[decoded.length];
        for(int i=0;i<decoded.length;i++){
            loud[i]=(short)Math.round(decoded[i]*30000.0/max);
            soft[i]=(short)Math.round(decoded[i]*10644.0/max);
        }
        pauseBoundary(label,soft);
        transitions(label,loud);
        midPhrase(label,loud);
        shortReplies(label,loud);
        splitReplies(label,loud);
        // Cut the first phrase during its last vowel so the new caller
        // inherits a loud envelope. Compare the opening 240 ms against
        // the same quiet caller starting with an independent decoder gain.
        ReceiveLevel conference=new ReceiveLevel();
        int cut=Math.min(31200,loud.length);
        conference.apply(Arrays.copyOf(loud,cut));
        short[] opening=Arrays.copyOf(soft,1920);
        short[] alone=new ReceiveLevel().apply(opening);
        short[] after=conference.apply(opening);
        double deficit=20*Math.log10(rms(after)/rms(alone));
        System.out.printf(Locale.ROOT,"%s opening after louder caller %+.2f dB%n",label,deficit);
        assert Math.abs(deficit)<3.5:label+" opening "+deficit;
        ReceiveLevel shared=new ReceiveLevel();
        shared.apply(loud);
        short[] reply=shared.apply(soft);
        short[] returned=shared.apply(loud);
        int window=Math.min(8000,decoded.length);
        double change=Math.abs(20*Math.log10(rms(Arrays.copyOf(reply,window))/rms(Arrays.copyOf(returned,window))));
        System.out.printf(Locale.ROOT,"%s 9 dB change, first second difference %.2f dB%n",label,change);
        assert change<3:label+" change "+change;
        double worst=0;
        for(int path=0;path<2;path++)worst=Math.max(worst,20*Math.log10(high[path]/min[path]));
        System.out.printf(Locale.ROOT,"%s 18 dB input, %.2f dB output spread%n",label,worst);
        assert worst<3:label+" "+worst;
    }
    static void openingNoise(){
        for(double color:new double[]{.55,.70,.80,.90,.95,.98,.995}){
            for(int seed=0;seed<1000;seed++){
                Random random=new Random(seed);
                double state=0;
                short[] noise=new short[480];
                for(int i=0;i<noise.length;i++){
                    state=state*color+random.nextGaussian()*Math.sqrt(1-color*color);
                    noise[i]=(short)Math.round(state*500);
                }
                assert Arrays.equals(new ReceiveLevel().apply(noise),noise):"opening "+color+" "+seed;
            }
        }
        System.out.println("PASS 7000 colored-noise openings without gain");
    }
    static void background(){
        // Correlated noise can pass a high-frequency hiss filter even though
        // there is no repeating voice pitch. Check both startup and release.
        for(double color:new double[]{.55,.70,.80,.90,.95,.98,.995}){
            for(int seed:new int[]{0,1,2,3,4,5,6,7,80,81,84,138}){
                Random random=new Random(seed);
                double state=0;
                short[] noise=new short[16000];
                for(int i=0;i<noise.length;i++){
                    state=state*color+random.nextGaussian()*Math.sqrt(1-color*color);
                    noise[i]=(short)Math.round(state*500);
                }
                assert Arrays.equals(new ReceiveLevel().apply(noise),noise):color+" "+seed;
                ReceiveLevel level=new ReceiveLevel();
                level.apply(ReceiveLevelTest.wave(800,10));
                short[] after=level.apply(noise);
                for(int i=1600;i<noise.length;i++)assert after[i]==noise[i]:color+" "+seed+" "+i;
            }
        }
        for(int hz:new int[]{0,50,60}){
            short[] hum=new short[8000];
            for(int i=0;i<hum.length;i++)hum[i]=(short)(hz==0?650:800*Math.sin(i*2*Math.PI*hz/8000));
            assert Arrays.equals(hum,new ReceiveLevel().apply(hum));
        }
        short[] weak=ReceiveLevelTest.wave(620,5);
        assert ReceiveLevelTest.rms(new ReceiveLevel().apply(weak))>2250;
        System.out.println("PASS 84 filtered noise cases before and after speech, DC, 50/60 Hz hum and soft onset");
    }
    static void edges(){
        for(double color:new double[]{0,.15,.45}){
            Random random=new Random(19);
            short[] hiss=new short[16000];
            double state=0;
            for(int i=0;i<hiss.length;i++){
                state=state*color+random.nextGaussian()*Math.sqrt(1-color*color);
                hiss[i]=(short)Math.round(state*450);
            }
            ReceiveLevel level=new ReceiveLevel();
            assert rms(level.apply(hiss))<=1.03*rms(hiss);
            level.apply(ReceiveLevelTest.wave(800,60));
            short[] after=level.apply(hiss);
            assert rms(Arrays.copyOfRange(after,1600,after.length))<=1.03*rms(hiss);
        }
        ReceiveLevel level=new ReceiveLevel();
        level.apply(ReceiveLevelTest.wave(800,60));
        short[] loud=level.apply(ReceiveLevelTest.wave(31000,1));
        assert peak(loud)<12500&&rms(loud)<5000;
        assert peak(level.apply(new short[16000]))==0;
        System.out.println("PASS white and filtered noise, quiet to loud attack and silence");
    }
    static void m17Voicing(){
        for(boolean high:new boolean[]{false,true}){
            byte[] bits=new byte[high?16:8];
            for(int bit=0;bit<bits.length*8;bit++){
                bits[bit/8]=(byte)(128>>(bit%8));
                int second=high?64:14;
                int expected=bit==0?2:bit==1?1:bit==second?8:bit==second+1?4:0;
                assert Codec2.voiceMask(bits)==expected;
                bits[bit/8]=0;
            }
            assert Codec2.voiceMask(new byte[0])==0;
            int packets=0,improved=0,missed=0;
            double oldError=0,newError=0;
            for(boolean low:new boolean[]{false,true})for(boolean lighter:new boolean[]{false,true}){
                short[] raw=phrase(low);
                // Move the encoder boundary by one 10 ms subframe per run.
                for(int offset=0;offset<640;offset+=160){
                    try(Codec2 tx=new Codec2(high,true);Codec2 rx=new Codec2(high,false,lighter)){
                        for(int i=offset;i+640<=raw.length;i+=640){
                            byte[] data=tx.microphone(Arrays.copyOfRange(raw,i,i+640));
                            int mask=Codec2.voiceMask(data);
                            short[] packet=rx.decode(data);
                            double input=rms(packet);
                            if(input<300||mask!=15)continue;
                            // Same quiet 40 ms reply on a fresh receive stream.
                            for(int j=0;j<packet.length;j++)packet[j]=(short)Math.round(packet[j]*700/input);
                            double before=rms(new ReceiveLevel().apply(packet));
                            double after=rms(new ReceiveLevel().apply(packet,mask));
                            assert after>0&&after<3100;
                            oldError+=Math.abs(20*Math.log10(before/2400));
                            newError+=Math.abs(20*Math.log10(after/2400));
                            if(after>before*1.1)improved++;
                            if(after<before*.9)missed++;
                            packets++;
                        }
                    }
                }
            }
            System.out.printf(Locale.ROOT,"M17 %d, %d voiced packets, %d louder, %d quieter, mean target error %.3f to %.3f dB%n",
                high?3200:1600,packets,improved,missed,oldError/packets,newError/packets);
            assert packets>400&&improved>missed&&newError<oldError;
        }
        // A flag alone cannot open the leveler on hum, hiss or silence.
        Random noise=new Random(456);
        for(int hz:new int[]{0,50,60,100,-1}){
            ReceiveLevel level=new ReceiveLevel();
            for(int i=0;i<100;i++){
                short[] pcm=new short[320];
                for(int j=0;j<pcm.length;j++)pcm[j]=(short)(hz<0?noise.nextGaussian()*520:
                    700*Math.sin((i*320+j)*hz*Math.PI/4000));
                assert Arrays.equals(level.apply(pcm,15),pcm);
            }
        }
        System.out.println("PASS M17 voicing flags, shifted encoder blocks, both decoder settings, hum and hiss");
    }
    static void m17Headroom(){
        for(boolean high:new boolean[]{true,false})for(boolean low:new boolean[]{false,true}){
            short[] raw=phrase(low);
            long power=0;
            int peak=0;
            try(Codec2 tx=new Codec2(high,true);Codec2 rx=new Codec2(high,false)){
                for(int i=0;i<raw.length;i+=640){
                    short[] pcm=rx.decode(tx.microphone(Arrays.copyOfRange(raw,i,i+640)));
                    for(short v:pcm){
                        power+=(long)v*v;
                        peak=Math.max(peak,Math.abs((int)v));
                    }
                }
            }
            // Check the live decoder, before gain matching in compare().
            double level=Math.sqrt(2.0*power/raw.length);
            assert peak<=30000&&level>1100&&level<3800:peak+" "+level;
            System.out.println("PASS M17 "+(high?3200:1600)+(low?" low":" normal")+
                " pitch, raw peak "+peak+" RMS "+Math.round(level));
        }
    }
    // Repeat one decoded vowel to hold the source level constant, then
    // remove one packet. Both paths get the same 3 ms fade on return.
    static void m17Loss(){
        for(boolean high:new boolean[]{false,true}){
            int trials=0,replies=0,deep=0;
            double worst=0,oldError=0,error=0,replyError=0;
            short[] loud=ReceiveLevelTest.wave(22000,10);
            for(boolean low:new boolean[]{false,true})for(boolean lighter:new boolean[]{false,true}){
                short[] raw=phrase(low);
                try(Codec2 tx=new Codec2(high,true);Codec2 rx=new Codec2(high,false,lighter)){
                    for(int offset=0;offset+640<=raw.length;offset+=640){
                        byte[] bits=tx.microphone(Arrays.copyOfRange(raw,offset,offset+640));
                        short[] packet=rx.decode(bits);
                        // decode() already softens 1600 peaks once, like live playback.
                        double input=rms(packet);
                        int mask=Codec2.voiceMask(bits);
                        if(input<500||mask!=15)continue;
                        for(int target:new int[]{400,675,1000}){
                            short[] soft=new short[320];
                            for(int i=0;i<320;i++)soft[i]=(short)Math.round(packet[i]*target/input);
                            // A bridge may switch speakers inside a lost 40 ms packet.
                            // Compare against a fresh decoder-level playback envelope
                            // only when the fresh stream recognized the quiet vowel.
                            double fresh=rms(new ReceiveLevel().apply(soft,mask));
                            if(fresh>=target*1.4){
                                ReceiveLevel switched=new ReceiveLevel();
                                switched.apply(loud);
                                switched.concealed(new short[320]);
                                short[] returned=switched.apply(soft,mask);
                                double difference=20*Math.log10(rms(returned)/fresh);
                                assert peak(returned)<=7095&&difference<4;
                                replyError+=Math.abs(difference);
                                if(difference< -6)deep++;
                                replies++;
                            }
                            ReceiveLevel old=new ReceiveLevel(),level=new ReceiveLevel(),reference=new ReceiveLevel();
                            Incoming.Call call=new Incoming.Call(1);
                            call.m17=true;call.high=high;
                            Incoming.Playback audio=new Incoming.Playback(call,false);
                            audio.smooth(soft.clone());
                            for(int i=0;i<5;i++){
                                old.apply(soft,mask);level.apply(soft,mask);reference.apply(soft,mask);
                            }
                            short[] gap=audio.smooth(null);
                            old.apply(gap);level.concealed(gap);
                            short[] returned=audio.smooth(soft.clone());
                            double expected=rms(reference.apply(returned,mask));
                            oldError+=Math.abs(20*Math.log10(rms(old.apply(returned,mask))/expected));
                            double db=Math.abs(20*Math.log10(rms(level.apply(returned,mask))/expected));
                            worst=Math.max(worst,db);error+=db;trials++;
                        }
                    }
                }
            }
            System.out.printf(Locale.ROOT,"M17 %d after loss, %d quiet replies, mean error %.2f dB, %d below reference by over 6 dB%n",
                high?3200:1600,replies,replyError/replies,deep);
            assert replies>400&&replyError/replies<2.1&&deep==0:deep+" of "+replies;
            assert trials>400&&worst<1&&error<oldError*.25:trials+" "+worst;
            System.out.printf(Locale.ROOT,"PASS M17 %d, %d repeated vowels after one loss, mean error %.3f to %.3f dB, worst %.3f dB%n",
                high?3200:1600,trials,oldError/trials,error/trials,worst);
        }
    }
    // Preserve the actual packet voicing bits, 1600 peak treatment and
    // 3 ms join. Compare the same faded samples with a fresh envelope.
    static void m17PacketReturn(){
        for(boolean high:new boolean[]{false,true})for(boolean lighter:new boolean[]{false,true}){
            int n=0,deep=0;
            double total=0;
            for(boolean low:new boolean[]{false,true}){
                short[] raw=phrase(low);
                Incoming.Call call=new Incoming.Call(1);
                call.m17=true;call.high=high;
                Incoming.Playback audio=new Incoming.Playback(call,false);
                audio.lighter=lighter;
                try(Codec2 tx=new Codec2(high,true)){
                    for(int offset=0;offset+640<=raw.length;offset+=640){
                        byte[] bits=tx.microphone(Arrays.copyOfRange(raw,offset,offset+640));
                        audio.level=new ReceiveLevel();
                        for(int i=0;i<5;i++){
                            audio.stage(ReceiveLevelTest.wave(9000,2));audio.pending=null;
                        }
                        audio.stage(audio.m17Frame(new byte[0]));audio.pending=null;
                        short[] decoded=audio.m17Frame(bits);
                        double input=rms(decoded);
                        int mask=Codec2.voiceMask(bits);
                        if(input<500||mask!=15){audio.stage(decoded);audio.pending=null;continue;}
                        for(int i=0;i<decoded.length;i++)decoded[i]=(short)Math.round(decoded[i]*950/input);
                        short[] copy=decoded.clone();
                        short[] faded=audio.stage(decoded);
                        assert Arrays.equals(decoded,copy);
                        double fresh=rms(new ReceiveLevel().apply(faded,mask));
                        double heard=rms(audio.pending);
                        assert peak(audio.pending)<=7095;
                        audio.pending=null;
                        audio.stage(ReceiveLevelTest.wave(26000,2));
                        assert rms(audio.pending)<3300&&peak(audio.pending)<10000;
                        audio.pending=null;
                        if(fresh<1300)continue;
                        double db=20*Math.log10(heard/fresh);
                        if(db< -6)deep++;
                        total+=Math.abs(db);n++;
                    }
                }finally{audio.closeCodec();}
            }
            System.out.printf(Locale.ROOT,"M17 packet %d lighter %b, %d replies, %.2f dB mean error, %d deep cuts%n",
                high?3200:1600,lighter,n,total/n,deep);
            assert n>=70&&total/n<.85&&deep*30<n:"quiet M17 packet after loss";
        }
    }
    // Read each seven-bit Gray-coded pitch directly from the wire.
    // This tests what the other station receives, independent of playback.
    static double pitchHz(byte[] bits,int offset){
        int index=0;
        for(int i=offset+2;i<offset+9;i++)index=(index<<1)|((bits[i/8]>>(7-i%8))&1);
        index^=index>>>1;index^=index>>>2;index^=index>>>4;
        return 50+index*350.0/128;
    }
    static void m17Pitch(){
        int n=0,wrong=0;
        for(boolean high:new boolean[]{false,true})for(int shape=0;shape<3;shape++)
        for(int hz=70;hz<=(shape==0?200:300);hz+=5){
            try(Codec2 tx=new Codec2(high,true)){
                short[] mic=new short[640];
                for(int packet=0;packet<14;packet++){
                    for(int i=0;i<mic.length;i++){
                        double t=(packet*640+i)*hz*2*Math.PI/16000;
                        // Odd harmonics reverse sign every half-cycle.
                        // Controls include an ordinary vowel and a weak fundamental.
                        double x=shape==0?.4*Math.sin(t)+.6*Math.sin(3*t)+.22*Math.sin(5*t):
                            shape==1?.6*Math.sin(t)+.25*Math.sin(2*t)+.12*Math.sin(3*t):
                            .1*Math.sin(t)+.6*Math.sin(2*t)+.4*Math.sin(3*t)+.22*Math.sin(4*t);
                        mic[i]=(short)(11000*x);
                    }
                    byte[] bits=tx.microphone(mic);
                    if(packet<2)continue;
                    for(int half=0;half<2;half++){
                        double actual=pitchHz(bits,half*(high?64:14));
                        if(Math.abs(actual/hz-1)>.15||((Codec2.voiceMask(bits)>>(half*2))&3)!=3)wrong++;
                        n++;
                    }
                }
            }
        }
        System.out.println("M17 microphone pitch or voicing misses "+wrong+" of "+n);
        assert wrong==0;
    }
    // Let a vowel change its harmonic balance without changing its
    // fundamental, then make a genuine octave jump and back.
    static void m17PitchChanges(){
        int n=0,misses=0,jumps=0;
        for(boolean high:new boolean[]{false,true})for(int hz:new int[]{75,82,90,100,110,120,135,145,154,165,180})
        for(double even:new double[]{0,.025,.05,.075,.10}){
            try(Codec2 tx=new Codec2(high,true)){
                short[] mic=new short[640];
                double phase=0;
                for(int packet=0;packet<34;packet++){
                    int target=packet>=22&&packet<28?2*hz:hz;
                    for(int i=0;i<mic.length;i++){
                        double s=packet+i/640.;
                        double a=Math.max(0,Math.min(1,Math.min(s-4,17-s)));
                        double x=.55*Math.sin(phase)+(.35*(1-a)+a*even)*Math.sin(2*phase)
                            +(.1+.43*a)*Math.sin(3*phase)+.2*Math.sin(5*phase);
                        mic[i]=(short)(11000*x);
                        phase+=target*2*Math.PI/16000;
                    }
                    byte[] bits=tx.microphone(mic);
                    // Allow the analysis window to clear at an actual jump.
                    if(packet<2||packet==22||packet==28)continue;
                    for(int half=0;half<2;half++){
                        double actual=pitchHz(bits,half*(high?64:14));
                        if(Math.abs(actual/target-1)>.15){
                            if(packet>=22)jumps++;
                            else misses++;
                        }
                        n++;
                    }
                }
            }
        }
        System.out.println("M17 "+n+" pitch checks, "+misses+" false changes, "+jumps+" missed transitions");
        assert misses==0&&jumps==0;
    }
    static void fadedReplies(){
        int cases=0;
        for(boolean p25:new boolean[]{false,true})for(int hz=63;hz<=84;hz++)for(int phase=0;phase<16;phase++){
            Incoming.Call call=new Incoming.Call(1);
            call.p25=p25;
            Incoming.Playback audio=new Incoming.Playback(call,false);
            audio.level=new ReceiveLevel();
            int size=call.timing().ms*8;
            short[] loud=ReceiveLevelTest.wave(24000,size/160);
            for(int i=0;i<10;i++){
                audio.stage(loud);
                audio.accepted(size);
            }
            audio.stage(null);
            audio.accepted(size);
            short[] vowel=new short[size];
            for(int i=0;i<size;i++){
                double a=2*Math.PI*(i*hz/8000.0+phase/16.0);
                vowel[i]=(short)Math.round(430*Math.sin(a)+161*Math.sin(3*a)+90*Math.sin(5*a)+54*Math.cos(11*a));
            }
            short[] raw=vowel.clone();
            short[] faded=audio.stage(vowel);
            assert faded[0]==0&&Arrays.equals(raw,vowel);
            double ratio=rms(Arrays.copyOf(audio.pending,160))/rms(Arrays.copyOf(faded,160));
            assert ratio>.65&&ratio<=1:call.timing()+" "+hz+" Hz phase "+phase+" ratio "+ratio;
            audio.accepted(size);
            cases++;
        }
        System.out.println("PASS "+cases+" DMR and P25 low replies through playback gap fill and fade");
    }
    public static void main(String[] args){
        fadedReplies();
        m17PitchChanges();
        m17Pitch();
        m17PacketReturn();
        m17Headroom();m17Voicing();m17Loss();
        openingNoise();background();edges();
        codecs("",phrase());
        codecs("Low ",phrase(true));
        System.out.println("PASS decoded voice leveling on both playback paths, including 70–84 Hz speech");
    }
    static void codecs(String prefix,short[] raw){
        measure(prefix+"G.711 mu",PcmFilter.compare(raw,G711.ULAW,()->true));
        measure(prefix+"G.711 A",PcmFilter.compare(raw,G711.ALAW,()->true));
        measure(prefix+"GSM",GsmVoice.compare(raw,()->true));
        measure(prefix+"NXDN",YsfVoice.compareNxdn(raw,()->true));
        measure(prefix+"YSF",YsfVoice.compare(raw,()->true));
        measure(prefix+"M17 1600",Codec2.compare(raw,false,()->true));
        measure(prefix+"M17 3200",Codec2.compare(raw,true,()->true));
        measure(prefix+"M17 lighter 1600",Codec2.compare(raw,false,()->true,true));
        measure(prefix+"M17 lighter 3200",Codec2.compare(raw,true,()->true,true));
        measure(prefix+"P25",Imbe.compare(raw,()->true));
    }
}
