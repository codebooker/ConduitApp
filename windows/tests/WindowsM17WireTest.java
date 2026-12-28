package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.nio.file.*;
import static local.relay.voice.WindowsAndroidLevelTest.*;
import java.util.*;
import java.util.zip.CRC32;
import javax.swing.SwingUtilities;

/** Replay the mobile team's step packets through Session, including the live and replay paths. */
public final class WindowsM17WireTest {
    static void check(Conduit app,String source,long highCrc,long lowCrc,int lost)throws Exception{
        var packets=Files.readAllLines(Path.of("tests/m17-"+source+".hex"));
        assert packets.size()==120;
        for(boolean light:new boolean[]{false,true})for(boolean high:new boolean[]{true,false}){
            app.prefs.putBoolean("lighterRx",light);
            var s=new Session(app,true,QuickTune.Mode.M17);
            s.link=WindowsCallerLevelTest.radio(s);
            var crc=new CRC32();
            double[] power=new double[2];
            int peak=0;
            var live=new java.io.ByteArrayOutputStream();
            try{
                s.station("N0ABC");
                for(int i=0;i<60;i++){
                    byte[] bits=HexFormat.of().parseHex(packets.get((high?0:60)+i));
                    crc.update(bits);
                    // Omit either side of the loud-to-quiet transition. Keep
                    // the real Codec2 predictor, voicing flags and repair fade.
                    s.audio(1234567,i==lost?new byte[0]:bits);
                    short[] pcm=s.queue.remove().samples();
                    assert pcm.length==320&&s.queue.isEmpty()&&s.high==high&&s.lighterCodec2==light;
                    live.writeBytes(app.voiceOutput(pcm));
                    for(short sample:pcm){
                        peak=Math.max(peak,Math.abs((int)sample));
                        if(i%30>=10)power[i/30]+=sample*sample;
                    }
                }
                assert crc.getValue()==(high?highCrc:lowCrc);
                assert s.signal.filledMs()==(lost<0?0:40);
                assert s.clip.size()==60*640;
                assert s.drops==0&&Arrays.equals(live.toByteArray(),app.voiceOutput(s.clip.toByteArray()));
                double residual=10*Math.log10(power[0]/power[1]);
                System.out.printf(Locale.ROOT,"Session %s %d %s loss %d residual %.3f dB peak %d%n",
                    source,high?3200:1600,light?"lighter":"normal",lost,residual,peak);
                assert peak<=7095&&Math.abs(residual)<2;
            }finally{s.audio(0,null);s.link.discardUnstarted();}
        }
    }
    // Mobile 125dde66 mixed voicing exercise, through the Windows fade,
    // peak softening and actual voice mask from a native Codec2 packet.
    static void mixedAttacks(){
        short[] loud=new short[320];
        for(int i=0;i<320;i++)loud[i]=(short)Math.round(22000*Math.sin(i*Math.PI/10));
        for(boolean high:new boolean[]{false,true})for(boolean light:new boolean[]{false,true}){
            int mixed=0,weak=0;
            for(boolean low:new boolean[]{false,true}){
                short[] raw=androidPhrase(low);
                try(var tx=new Codec2(high,true);var rx=new Codec2(high,false,light)){
                    for(int at=0;at+640<=raw.length;at+=640){
                        byte[] bits=tx.microphone(Arrays.copyOfRange(raw,at,at+640));
                        int mask=Codec2.voiceMask(bits);
                        short[] decoded=rx.decodeRaw(bits);
                        double input=rms(decoded,320);
                        if((mask&12)!=12||mask==15||input<500)continue;
                        for(int i=0;i<320;i++)decoded[i]=(short)Math.round(decoded[i]*700/input);
                        var tail=new Session.VoiceTail();
                        var meter=new RadioSignal();
                        var level=ReceiveLevel.forCodec2(light,high);
                        for(int i=0;i<5;i++)tail.process(meter,level,loud,true,false,null);
                        tail.process(meter,level,new short[320],true,true,null);
                        var reply=tail.process(meter,level,decoded,true,false,bits);
                        for(short v:level.apply(loud))assert Math.abs((int)v)<=7095;
                        if(!high)Codec2.softenPeaks(decoded);
                        for(int i=0;i<24;i++)decoded[i]=(short)(decoded[i]*i/24);
                        double first=rms(decoded,160);
                        double fresh=rms(ReceiveLevel.forCodec2(light,high).apply(decoded,mask),320);
                        if(first<350||first>=1200||fresh<1000)continue;
                        mixed++;
                        if(rms(reply,160)<first*.4){
                            weak++;
                            double last=rms(Arrays.copyOfRange(decoded,160,320),160);
                            assert last>=290&&rms(Arrays.copyOfRange(reply,160,320),160)>=.75*last;
                        }
                    }
                }
            }
            System.out.printf("M17 %d light=%b mixed attacks weak first half %d/%d%n",high?3200:1600,light,weak,mixed);
            assert mixed>=4&&weak==0;
        }
    }
    // Windows 1600 lighter decoder, androidPhrase(true) starting one sample
    // later, packet at 41601 scaled to 400 RMS. Freeze the decoded samples
    // because Codec2 state varies with the order of earlier decoder tests.
    static void lowPitchReturn(){
        short[] soft={
            -468, -404, -354, -308, -257, -193, -112, -24, 57, 124, 175, 209, 234, 259, 283, 296, 285, 254,
            210, 164, 126, 95, 65, 34, 5, -16, -31, -40, -47, -44, -35, -19, 3, 24, 39, 47, 51, 57, 69, 85, 95,
            93, 84, 73, 65, 63, 60, 47, 23, -8, -41, -68, -84, -96, -104, -112, -126, -139, -149, -151, -149,
            -151, -161, -175, -185, -186, -179, -168, -159, -157, -168, -187, -202, -210, -217, -240, -282,
            -304, -244, -42, 314, 775, 1233, 1582, 1737, 1670, 1412, 1034, 621, 234, -96, -374, -616, -828,
            -996, -1092, -1091, -1005, -863, -709, -577, -479, -408, -343, -264, -161, -45, 61, 145, 204, 240,
            264, 282, 298, 312, 307, 276, 231, 180, 132, 96, 74, 57, 36, 10, -13, -20, -14, -7, 5, 19, 40, 69,
            94, 112, 120, 123, 124, 130, 138, 143, 134, 113, 93, 81, 75, 61, 33, -3, -42, -80, -116, -147,
            -166, -174, -179, -188, -200, -207, -208, -206, -201, -205, -216, -227, -227, -222, -218, -217,
            -229, -255, -288, -315, -331, -350, -383, -418, -417, -315, -63, 349, 871, 1391, 1773, 1917, 1800,
            1470, 1026, 577, 192, -116, -366, -576, -753, -876, -920, -882, -782, -654, -533, -437, -369, -318,
            -268, -206, -132, -58, 2, 52, 90, 117, 142, 160, 170, 173, 168, 153, 132, 108, 85, 68, 55, 43, 28,
            11, -3, -9, -10, -4, 7, 20, 30, 36, 42, 52, 64, 75, 76, 67, 50, 43, 41, 42, 43, 38, 26, 8, -7, -15,
            -22, -29, -41, -56, -67, -72, -70, -65, -61, -59, -57, -56, -55, -55, -55, -60, -62, -63, -65, -69,
            -76, -86, -97, -110, -124, -137, -148, -151, -138, -94, -7, 123, 282, 436, 548, 591, 556, 456, 317,
            169, 33, -76, -154, -205, -234, -248, -247, -235, -213, -183, -151, -119, -90, -62, -36, -12, 6,
            16, 18, 17, 19, 25, 35, 42, 40, 31, 16, 1, -10, -14, -12
        };
        var tail=new Session.VoiceTail();
        var level=ReceiveLevel.forCodec2(true,false);
        var control=ReceiveLevel.forCodec2(true,false);
        for(int i=0;i<5;i++){
            tail.apply(soft,false);
            level.apply(soft,15);
            control.apply(soft,15);
        }
        short[] gap=new short[320];
        tail.apply(gap,true);
        level.concealed(gap);
        for(int i=0;i<soft.length;i++)soft[i]=(short)Math.round(soft[i]*.90);
        tail.apply(soft,false);
        double error=Math.abs(20*Math.log10(rms(level.apply(soft,15),320)/rms(control.apply(soft,15),320)));
        assert error<1:"Low M17 1600 vowel after one lost packet: "+error+" dB";
        System.out.printf(Locale.ROOT,"PASS low M17 1600 vowel after loss %.3f dB%n",error);
    }
    // Compare the same faded vowel with and without the preceding loss.
    // Use the actual Windows decoder preset, including the lighter filter.
    static void repeatedVowels(){
        for(boolean high:new boolean[]{false,true})for(boolean light:new boolean[]{false,true}){
            int cases=0;
            double worst=0;
            for(boolean low:new boolean[]{false,true}){
                short[] raw=androidPhrase(low);
                try(var tx=new Codec2(high,true);var rx=new Codec2(high,false,light)){
                    for(int at=0;at+640<=raw.length;at+=640){
                        byte[] bits=tx.microphone(Arrays.copyOfRange(raw,at,at+640));
                        short[] decoded=rx.decode(bits);
                        double input=rms(decoded,320);
                        int mask=Codec2.voiceMask(bits);
                        if(mask!=15||input<500)continue;
                        for(int target:new int[]{400,675,1000})for(double scale:new double[]{.9,1,1.1}){
                            short[] soft=new short[320];
                            for(int i=0;i<320;i++)soft[i]=(short)Math.round(decoded[i]*target/input);
                            var tail=new Session.VoiceTail();
                            var level=ReceiveLevel.forCodec2(light,high);
                            var reference=ReceiveLevel.forCodec2(light,high);
                            for(int i=0;i<5;i++){
                                tail.apply(soft,false);
                                level.apply(soft,mask);
                                reference.apply(soft,mask);
                            }
                            short[] fill=new short[320];
                            tail.apply(fill,true);
                            level.concealed(fill);
                            for(int i=0;i<soft.length;i++)soft[i]=(short)Math.round(soft[i]*scale);
                            tail.apply(soft,false);
                            var heard=level.apply(soft,mask);
                            for(short v:heard)assert Math.abs((int)v)<=7095;
                            double ratio=rms(heard,320)/rms(reference.apply(soft,mask),320);
                            worst=Math.max(worst,Math.abs(20*Math.log10(ratio)));
                            cases++;
                        }
                    }
                }
            }
            System.out.printf("M17 %d light=%b repeated vowels %d worst %.3f dB%n",high?3200:1600,light,cases,worst);
            assert cases>750&&worst<1:worst;
        }
    }
    private static void filteredNoise(){
        for(boolean high:new boolean[]{false,true})filteredNoise(high);
    }
    private static void filteredNoise(boolean high){
        var random=new Random(45);
        short[] loud=new short[1600],gap=new short[320];
        for(int i=0;i<loud.length;i++)loud[i]=(short)Math.round(22000*Math.sin(i*Math.PI/10));
        for(double k:new double[]{.50,.65,.75,.80,.85,.90,.95})for(int n=0;n<2000;n++){
            short[] noise=new short[160];
            double y=0;
            for(int j=0;j<noise.length;j++){
                y=k*y+700*Math.sqrt(1-k*k)*random.nextGaussian();
                noise[j]=(short)(y*Math.min(j,24)/24);
            }
            var plain=ReceiveLevel.forCodec2(true,high);
            var mixed=ReceiveLevel.forCodec2(true,high);
            plain.apply(loud);mixed.apply(loud);
            plain.concealed(gap);mixed.concealed(gap);
            // The second half is voiced in both. One additional bit must
            // not release the old attenuation for a random noise onset.
            assert Arrays.equals(plain.apply(noise,12),mixed.apply(noise,13)):k+" trial "+n;
        }
        System.out.println("PASS 14000 filtered noise onsets with mixed M17 flags at "+(high?3200:1600));
    }
    static void hintedNoise(){
        var random=new Random(3200);
        short[] loud=new short[1600];
        for(int i=0;i<loud.length;i++)loud[i]=(short)Math.round(22000*Math.sin(i*Math.PI/10));
        for(boolean light:new boolean[]{false,true})for(int mask=12;mask<=14;mask++){
            for(int trial=0;trial<100;trial++){
                short[] packet=new short[320];
                for(int i=0;i<160;i++){
                    packet[i]=(short)Math.round(trial<2?900*Math.sin(2*Math.PI*i*(50+10*trial)/8000):700*random.nextGaussian());
                    packet[160+i]=(short)Math.round(900*Math.sin(i*Math.PI/10));
                }
                var out=afterLoss(light,true,loud).apply(packet,mask);
                assert rms(out,160)<.3*rms(packet,160):"Following vowel released noise "+mask;
            }
        }
        System.out.println("PASS 600 M17 hum and hiss openings followed by a voiced vowel");
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsM17WireTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                try{
                    var app=new Conduit();
                    try{
                        hintedNoise();filteredNoise();mixedAttacks();lowPitchReturn();repeatedVowels();
                        app.leveling=true;app.volume=100;app.playbackGain=0;
                        for(int lost:new int[]{-1,29,30}){
                            check(app,"step",0x515f66ceL,0x35684aa0L,lost);
                            check(app,"mac",0x5dd520c3L,0x30999f97L,lost);
                            check(app,"rs60",0x651b7320L,0xfb8cd236L,lost);
                        }
                    }finally{app.dispose();}
                }catch(Exception e){throw new RuntimeException(e);}
            });
            System.out.println("PASS 36 Windows live and replay M17 steps with and without loss from Windows, Mac and RS60");
            System.exit(0);
        }catch(Throwable t){t.printStackTrace();System.exit(1);}
    }
}
