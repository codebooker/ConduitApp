package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import javax.swing.SwingUtilities;
import java.util.*;
import static local.relay.voice.WindowsCallerLevelTest.*;

/** Compare Android 545b55b4 against Windows native codecs. */
public final class WindowsAndroidLevelTest {
    // LevelSpeechTest.phrase from Android 545b55b4. The full test depends on Android Playback.
    static short[] androidPhrase(boolean low){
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
    static void compare(Conduit app,QuickTune.Mode mode,boolean alternate,boolean lighter,List<String> misses){
        app.prefs.putBoolean("lighterRx",lighter);
        var s=new Session(app,true,mode);
        s.link=radio(s);
        try{
            String path=mode.name()+(mode==QuickTune.Mode.M17?(alternate?" 1600":" 3200")+(lighter?" light":""):
                mode==QuickTune.Mode.IAX?(alternate?" A-law":" mu-law"):"");
            var brief=new DoubleSummaryStatistics();
            var changes=new DoubleSummaryStatistics();
            int frame=s.link.interval()*16;
            for(boolean low:new boolean[]{false,true}){
                var speech=Arrays.copyOf(androidPhrase(low),38400);
                var syllable=Arrays.copyOf(speech,((3200+frame-1)/frame)*frame);
                for(int db:new int[]{0,-6,-12,-18}){
                    double level=turn(s,syllable,db,alternate,false);
                    if(mode==QuickTune.Mode.M17)System.out.printf(Locale.ROOT,"%s %s %+d dB opening %.2f dBFS%n",
                        path,low?"low":"normal",db,level);
                    brief.accept(level);
                }
                System.arraycopy(speech,0,speech,19200,19200);
                for(int db:new int[]{-18,18}){
                    double residual=turn(s,speech,db,alternate,true);
                    changes.accept(residual);
                    if(!(residual<2))misses.add(String.format(Locale.ROOT,"%s %s %s residual %.3f dB",
                        path,low?"low":"normal",db<0?"rising":"falling",residual));
                }
            }
            assert brief.getCount()==8&&changes.getCount()==4;
            double spread=brief.getMax()-brief.getMin();
            System.out.printf(Locale.ROOT,"%s short spread %.3f dB, max residual %.3f dB%n",path,spread,changes.getMax());
            if(!(spread<(mode==QuickTune.Mode.M17?5.5:4)))
                misses.add(String.format(Locale.ROOT,"%s spread %.3f dB",path,spread));
        }finally{s.link.discardUnstarted();}
    }
    static void sweep(Conduit app,boolean lowRate,boolean lighter,boolean dense){
        app.prefs.putBoolean("lighterRx",lighter);
        var s=new Session(app,true,QuickTune.Mode.M17);
        s.link=radio(s);
        var steps=new DoubleSummaryStatistics();
        var brief=new DoubleSummaryStatistics();
        try{
            for(int hz=dense?70:75;hz<=(dense?251:215);hz+=dense?1:10){
                var noise=new Random(hz);
                short[] raw=new short[38400];
                double phase=0;
                for(int i=0;i<19200;i++){
                    double t=i/16000.,u=t*4.4%1;
                    phase+=2*Math.PI*hz*(1+.07*Math.sin(6*t))/16000;
                    double env=Math.sin(u*Math.PI)*(.72+.26*Math.cos(t*12));
                    double vowel=.5*Math.sin(phase)+.21*Math.sin(phase*3)+.2*Math.sin(phase*6)+.14*Math.sin(phase*10);
                    raw[i]=raw[i+19200]=(short)(15500*env*(u<.11?.13*noise.nextGaussian():vowel));
                }
                short[] opening=Arrays.copyOf(raw,3200);
                var levels=new DoubleSummaryStatistics();
                for(int db=0;db>=-18;db-=dense?3:18)levels.accept(turn(s,opening,db,lowRate,false));
                double spread=levels.getMax()-levels.getMin();
                brief.accept(spread);
                if(spread>=5.5)System.out.printf(Locale.ROOT,"%d Hz opening %.3f dB%n",hz,spread);
                for(int db:new int[]{-18,18}){
                    double residual=turn(s,raw,db,lowRate,true);
                    steps.accept(residual);
                    if(residual>=2)System.out.printf(Locale.ROOT,"%d Hz %+d dB step residual %.3f dB%n",hz,db,residual);
                }
            }
            if(dense){
                System.out.printf(Locale.ROOT,"M17 %s lighter %s, 70–251 Hz, opening %s, step %s%n",
                    lowRate?"1600":"3200",lighter,brief,steps);
                assert brief.getCount()==182&&brief.getMax()<5.5:brief;
                assert steps.getCount()==364&&steps.getMax()<2:steps;
                return;
            }
            System.out.printf(Locale.ROOT,"M17 %s lighter %s, 75–215 Hz, worst opening %.3f dB and step %.3f dB%n",
                lowRate?"1600":"3200",lighter,brief.getMax(),steps.getMax());
            assert brief.getCount()==15&&brief.getMax()<5.5:brief;
            assert steps.getCount()==30&&steps.getMax()<2:steps;
        }finally{s.link.discardUnstarted();}
    }
    // Android 40a859a7, same decoded sample and four voiced Codec2 subframes.
    static void taperedVowel(){
        short[] vowel={
            -348,-452,-532,-578,-585,-553,-492,-419,-353,-303,-265,-228,-176,-107,-31,40,
            96,135,165,192,219,241,251,245,224,192,159,128,101,77,52,24,
            0,-19,-31,-37,-40,-44,-45,-41,-30,-14,3,20,34,44,54,63,
            71,77,75,62,40,19,6,6,14,19,17,4,-16,-34,-48,-64,
            -85,-115,-151,-182,-204,-216,-221,-229,-243,-261,-278,-284,-277,-268,-267,-278,
            -294,-285,-208,-25,273,659,1063,1381,1525,1513,1355,1055,697,347,33,-240,
            -475,-675,-834,-943,-990,-968,-890,-780,-665,-568,-492,-425,-351,-256,-142,-22,
            87,175,240,293,340,381,409,414,398,364,319,264,207,152,107,70,
            36,2,-29,-54,-72,-80,-78,-67,-52,-35,-17,3,26,54,83,104,
            117,120,115,104,87,69,47,28,16,11,10,5,-11,-39,-76,-111,
            -150,-181,-212,-249,-286,-313,-326,-329,-332,-341,-354,-367,-369,-363,-355,-354,
            -370,-381,-343,-205,76,491,976,1413,1641,1695,1624,1398,1018,608,237,-78,
            -345,-574,-765,-907,-985,-990,-930,-826,-709,-601,-515,-441,-366,-278,-174,-63,
            41,128,198,257,307,344,359,347,315,271,224,178,135,97,66,41,
            21,3,-13,-25,-32,-35,-37,-38,-38,-34,-25,-13,-1,10,15,21,
            29,37,44,44,36,24,15,12,12,12,7,-2,-14,-24,-29,-34,
            -40,-51,-65,-80,-91,-94,-92,-88,-89,-96,-104,-109,-109,-103,-98,-98,
            -106,-117,-119,-95,-31,75,212,356,478,549,555,498,393,266,140,30,
            -61,-135,-195,-244,-278,-293,-288,-267,-236,-202,-169,-140,-114,-90,-65,-38,
            -10,18,44,66,82,92,95,93,88,80,70,58,45,34,25,19,
        };
        for(boolean lighter:new boolean[]{false,true})for(boolean high:new boolean[]{false,true}){
            var level=ReceiveLevel.forCodec2(lighter,high);
            for(int i=0;i<5;i++)level.apply(vowel,15);
            short[] faded=vowel.clone();
            for(int i=0;i<24;i++)faded[i]=(short)(faded[i]*i/24);
            double boost=20*Math.log10(rms(level.apply(faded,15),faded.length)/rms(faded,faded.length));
            System.out.println("M17 tapered vowel lighter="+lighter+" high="+high+" gain="+boost+" dB");
            assert Math.abs(boost)<1:"false M17 pitch at taper "+boost;
        }
    }
    static void verify()throws Exception{
        taperedVowel();
        FlatDarkLaf.setup();Skin.theme();
        var app=new Conduit();
        // Compare leveler output with dry replay. Speaker overlap is checked separately.
        app.p25Noise=false;
        var misses=new ArrayList<String>();
        try{
            app.volume=100;app.playbackGain=0;app.leveling=true;
            for(var mode:QuickTune.Mode.values())switch(mode){
                case M17,IAX->{
                    compare(app,mode,false,false,misses);compare(app,mode,true,false,misses);
                    if(mode==QuickTune.Mode.M17){
                        compare(app,mode,false,true,misses);compare(app,mode,true,true,misses);
                    }
                }
                case BRANDMEISTER,DSTAR,YSF,NXDN,P25,ECHOLINK->compare(app,mode,false,false,misses);
            }
            if(!misses.isEmpty())throw new AssertionError(misses);
            System.out.println("PASS Android fixture, 96 openings and 48 level changes across 12 decode configurations");
            for(boolean lighter:new boolean[]{false,true})for(boolean lowRate:new boolean[]{false,true})
                sweep(app,lowRate,lighter,false);
            System.out.println("PASS 15 pitches across four M17 configurations, 120 openings and 120 level changes");
            // Include the low opening near 76 Hz and the 120 Hz falling step
            // missed by the quick sweep. Validate all packaged decoder paths.
            if(Boolean.getBoolean("conduit.denseM17")){
                for(boolean lighter:new boolean[]{false,true})for(boolean lowRate:new boolean[]{false,true})
                    sweep(app,lowRate,lighter,true);
                System.out.println("PASS M17 70–251 Hz, 5096 openings and 1456 level changes");
            }
        }finally{app.dispose();}
    }
    static double rms(short[] pcm,int length){
        double sum=0;
        for(int i=0;i<length;i++)sum+=(double)pcm[i]*pcm[i];
        return Math.sqrt(sum/length);
    }
    // First 20 ms interval with audible input and at least 75% of its RMS.
    // Use the decoder's packet boundaries. Index 4 means no recovery in 80 ms.
    static int recoveryBlock(ReceiveLevel level,short[] soft,int packet){
        for(int at=0;at<640;at+=packet){
            var out=level.apply(Arrays.copyOfRange(soft,at,Math.min(soft.length,at+packet)));
            for(int i=0;i<packet&&at+i<640;i+=160){
                double input=rms(Arrays.copyOfRange(soft,at+i,at+i+160),160);
                if(input>=290&&rms(Arrays.copyOfRange(out,i,i+160),160)>=.75*input)return (at+i)/160;
            }
        }
        return 4;
    }
    static ReceiveLevel afterLoss(boolean lighter,boolean high,short[] loud){
        var level=ReceiveLevel.forCodec2(lighter,high);
        level.apply(loud);
        level.concealed(new short[320]);
        return level;
    }
    // Android 52ddb658 LevelSpeechTest.repairedChange, with the Windows
    // envelope for each codec. Omit voicing hints to isolate the first block.
    static void repairedReplies(){
        short[] loud=new short[1600];
        for(int i=0;i<loud.length;i++)loud[i]=(short)Math.round(22000*Math.sin(i*Math.PI/10));
        for(boolean high:new boolean[]{false,true})for(boolean light:new boolean[]{false,true}){
            short[] decoded=Codec2.compare(androidPhrase(true),high,()->true,light);
            int starts=0,deep=0;
            int[] recovery=new int[5];
            for(int at=0;at+800<=decoded.length;at+=80){
                short[] soft=Arrays.copyOfRange(decoded,at,at+800);
                double input=rms(soft,800);
                if(input<750)continue;
                for(int i=0;i<800;i++)soft[i]=(short)(soft[i]*700/input);
                if(rms(ReceiveLevel.forCodec2(light,high).apply(soft),800)<1000)continue;
                double first=rms(soft,160);
                if(first<350||first>=1200)continue;
                var level=afterLoss(light,high,loud);
                if(rms(level.apply(soft),160)<first*.4)deep++;
                // Check every eligible opening, including those whose first
                // block improved enough to leave the deep-cut subset.
                recovery[recoveryBlock(afterLoss(light,high,loud),soft,320)]++;
                starts++;
            }
            System.out.printf("M17 %d lighter %b after loss, %d/%d quiet starts below 40%% RMS%n",
                high?3200:1600,light,deep,starts);
            System.out.println("M17 recovery by 20/40/60/80 ms or later "+Arrays.toString(recovery));
            assert recovery[4]==0:"M17 quiet replies still suppressed at 80 ms";
            assert starts>=100&&deep*20<starts;
            short[] hiss=new short[160];
            var random=new Random(17);
            for(int i=0;i<hiss.length;i++)hiss[i]=(short)Math.round(random.nextGaussian()*700);
            for(short[] block:new short[][]{new short[160],hiss,Arrays.copyOf(loud,160)}){
                short[] out=afterLoss(light,high,loud).apply(block);
                assert rms(out,160)<=rms(block,160)*.4;
                for(short sample:out)assert Math.abs((int)sample)<=7095;
            }
        }
    }
    static void codecNoise(){
        // Adapt Android LevelSpeechTest.openingNoise to a 40 ms M17 packet.
        // Codec voice flags alone must not turn background noise into speech.
        for(double color:new double[]{.55,.70,.80,.90,.95,.98,.995}){
            double scale=Math.sqrt(1-color*color);
            for(int seed=0;seed<1000;seed++){
                var random=new Random(seed);
                short[] noise=new short[320];
                double state=0;
                for(int i=0;i<noise.length;i++){
                    state=state*color+random.nextGaussian()*scale;
                    noise[i]=(short)Math.round(state*500);
                }
                for(boolean lighter:new boolean[]{false,true})for(int mask=0;mask<16;mask++){
                    var level=ReceiveLevel.forCodec2(lighter,false);
                    assert Arrays.equals(noise,level.apply(noise,mask)):
                        "M17 1600 noise "+color+" seed "+seed+" lighter "+lighter+" mask "+mask;
                }
            }
        }
        System.out.println("PASS 7000 noise openings unchanged in both M17 1600 presets with all 16 voice masks");
    }
    static void lateCrest(){
        for(int width=1;width<=2;width++)for(int sign:new int[]{-1,1}){
            var level=ReceiveLevel.forCodec2(true,false);
            short[] vowel=new short[160];
            for(int i=0;i<vowel.length;i++)vowel[i]=(short)Math.round(1500*Math.sin(i*Math.PI/20));
            short[] crest=vowel.clone();
            java.util.Arrays.fill(crest,160-width,160,(short)(sign*5859));
            short[] head=level.apply(crest,3),next=level.apply(vowel,0);
            for(short sample:head)assert Math.abs(sample)<=6800;
            assert Math.abs(head[159])>=5859&&next[1]>=vowel[1]&&next[10]>=vowel[10]:
                "M17 1600 late crest attenuated the following vowel";
        }
        System.out.println("PASS lighter M17 1600 positive and negative late crests and following vowel");
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsAndroidLevelTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            lateCrest();
            codecNoise();
            System.loadLibrary("relay");
            repairedReplies();
            SwingUtilities.invokeAndWait(()->{try{verify();}catch(Exception e){throw new RuntimeException(e);}});
        }catch(Throwable error){error.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
