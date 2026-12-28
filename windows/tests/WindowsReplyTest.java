package local.relay.voice;

import java.util.Arrays;
import java.util.Random;
import static local.relay.voice.WindowsAndroidLevelTest.*;

/** Compare the first 20 ms of a quiet reply after a loud call and two missing blocks. */
final class WindowsReplyTest {
    static ReceiveLevel afterRepair(short[] loud){
        var level=new ReceiveLevel();
        level.apply(loud);
        level.concealed(new short[320]);
        return level;
    }
    static void measure(String mode,short[] decoded,short[] loud){
        int starts=0,deep=0;
        int[] recovery=new int[5];
        for(int i=0;i+800<=decoded.length;i+=80){
            short[] soft=Arrays.copyOfRange(decoded,i,i+800);
            double input=rms(soft,800);
            if(input<750)continue;
            for(int j=0;j<soft.length;j++)soft[j]=(short)(soft[j]*700/input);
            if(rms(new ReceiveLevel().apply(soft),800)<1000)continue;
            double first=rms(soft,160);
            if(first<350||first>=1200)continue;
            if(rms(afterRepair(loud).apply(soft),160)<first*.4){
                deep++;
                recovery[recoveryBlock(afterRepair(loud),soft,mode.equals("DMR")?480:160)]++;
            }
            starts++;
        }
        System.out.println(mode+" quiet starts below 40% RMS after loss "+deep+"/"+starts);
        System.out.println(mode+" recovery by 20/40/60/80 ms or later "+Arrays.toString(recovery));
        assert recovery[4]==0:mode+" quiet replies still suppressed at 80 ms";
        assert starts>=100&&deep*6<starts:mode;
    }
    static void filteredNoise(short[] loud){
        for(double feedback:new double[]{.65,.75,.80,.85,.90,.95}){
            var random=new Random(420);
            int released=0;
            double scale=700*Math.sqrt(1-feedback*feedback);
            for(int trial=0;trial<500;trial++){
                short[] noise=new short[160];
                double v=random.nextGaussian()*700;
                for(int i=0;i<noise.length;i++){
                    v=feedback*v+scale*random.nextGaussian();
                    noise[i]=(short)v;
                }
                var level=afterRepair(loud);
                double ratio=rms(level.apply(noise),160)/rms(noise,160);
                assert ratio<=1:"Noise amplified "+feedback;
                if(ratio>.4)released++;
                for(short value:level.apply(loud))assert Math.abs((int)value)<=7095;
            }
            // Very smooth noise already qualified for partial release.
            // Bound the extra releases when broadening the attack detector.
            int limit=feedback<=.80?5:feedback<=.85?25:feedback<=.90?200:450;
            assert released<=limit:feedback+" released "+released;
            System.out.println("Filtered noise "+feedback+" above 40% after loss "+released+"/500");
        }
    }
    // Exercise Windows packet delivery as well as the shared whole-buffer test.
    static void repairedPackets(int prior){
        int cases=0;
        double third=0,min=Double.MAX_VALUE,max=0;
        for(int gap=1;gap<=3;gap++)for(int hz:new int[]{110,140,180,220,260})
        for(int amp:new int[]{780,1000,1300}){
            var level=new ReceiveLevel();
            var meter=new RadioSignal();
            var raw=new RadioSignal();
            var loud=ReceiveLevelTest.harmonicReply(prior,20,160);
            var reply=ReceiveLevelTest.harmonicReply(amp,3,hz);
            var heard=new short[reply.length];
            var repair=new short[160*gap];
            for(short[] part:new short[][]{loud,repair,reply}){
                for(int at=0;at<part.length;at+=160){
                    var packet=Arrays.copyOfRange(part,at,at+160);
                    boolean fill=part==repair;
                    var out=Session.measure(meter,level,packet,true,fill);
                    assert Arrays.equals(packet,Arrays.copyOfRange(part,at,at+160));
                    assert Session.measure(raw,null,packet,false,fill)==packet;
                    if(part==reply)System.arraycopy(out,0,heard,at,160);
                }
            }
            assert raw.highest==meter.highest&&RadioSignal.original(raw.averages())==RadioSignal.original(meter.averages());
            assert Arrays.equals(heard,afterGap(loud,gap,reply));
            // Gain is held during pitch confirmation. Compare the third packet.
            double ratio=ReceiveLevelTest.rms(heard)/ReceiveLevelTest.rms(reply);
            min=Math.min(min,ratio);max=Math.max(max,ratio);
            third+=ReceiveLevelTest.rms(heard);
            cases++;
        }
        System.out.printf(java.util.Locale.ROOT,"%d Windows packet replies at %d, third block mean %.1f RMS, ratios %.2f to %.2f%n",cases,prior,third/cases,min,max);
        assert min>1.3&&max<4.1;
    }
    static short[] afterGap(short[] loud,int gap,short[] reply){
        var level=new ReceiveLevel();
        level.apply(loud);
        level.concealed(new short[gap*160]);
        return level.apply(reply);
    }
    public static void main(String[] args){
        if(!WindowsReplyTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        repairedPackets(5500);
        repairedPackets(6000);
        short[] loud=new short[1600];
        for(int i=0;i<loud.length;i++)loud[i]=(short)Math.round(22000*Math.sin(i*Math.PI/10));
        short[] raw=androidPhrase(true);
        measure("D-STAR",Main.render(raw,2),loud);
        measure("DMR",Main.render(raw,3),loud);
        filteredNoise(loud);
        var noise=new Random(17);
        for(int trial=0;trial<500;trial++){
            short[] hiss=new short[160];
            for(int i=0;i<hiss.length;i++)hiss[i]=(short)Math.round(noise.nextGaussian()*700);
            var level=afterRepair(loud);
            assert rms(level.apply(hiss),160)<=rms(hiss,160)*.4;
            for(short sample:level.apply(loud))assert Math.abs((int)sample)<=7095;
        }
        for(short[] block:new short[][]{new short[160],Arrays.copyOf(loud,160)}){
            var out=afterRepair(loud).apply(block);
            assert rms(out,160)<=rms(block,160)*.4;
            for(short sample:out)assert Math.abs((int)sample)<=7095;
        }
        System.out.println("PASS silence, 500 hiss and loud returns");
    }
}
