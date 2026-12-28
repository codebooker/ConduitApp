package local.relay.voice;

import static local.relay.voice.TalkHold.Input.*;
public class RadioParityTest {
    public static void main(String[] args){
        var calls=new RadioSignal();
        short[] loud=new short[160],soft=new short[160];
        java.util.Arrays.fill(loud,(short)12000);java.util.Arrays.fill(soft,(short)600);
        calls.beginCall();calls.receivedAudio(loud,soft,0,160);
        long previous=calls.averages();
        assert calls.callAverages()==previous;
        calls.beginCall();assert calls.callAverages()==0&&calls.averages()==previous;
        calls.receivedAudio(new short[160],loud,0,160);calls.filled(320);
        assert calls.callAverages()==0;
        calls.receivedAudio(soft,loud,0,79);calls.finishAudio();
        assert RadioSignal.original(calls.callAverages())==600&&RadioSignal.leveled(calls.callAverages())==12000;
        assert RadioSignal.original(calls.averages())>600&&RadioSignal.leveled(calls.averages())<12000;
        calls.receivedAudio(loud,soft,0,67);
        calls.sample(loud,0,160);calls.accept(false,false,1);calls.underruns=2;
        long counts=calls.snapshot();
        calls.resetComparison();
        assert calls.averages()==0&&calls.callAverages()==0;
        assert calls.snapshot()==counts&&calls.highest==12000&&calls.filledMs()==40&&calls.underruns==2;
        calls.receivedAudio(soft,soft,0,159);assert calls.averages()==0;
        calls.receivedAudio(soft,soft,159,1);
        assert RadioSignal.original(calls.callAverages())==600&&RadioSignal.leveled(calls.averages())==600;
        System.out.println("PASS per-call speech before and after leveling, gated silence, repairs and partial ending");
        var hold=new TalkHold();
        hold.start(TID,0,180);hold.release(MOUSE);hold.release(SPACE);hold.release(GLOBAL);
        assert hold.live(61_000_000_000L);hold.release(TID);assert !hold.live(62_000_000_000L);
        for(int seconds:new int[]{10,60,90,120,180}){
            hold.start(GLOBAL,0,seconds);assert hold.live(seconds*1_000_000_000L-1);
            assert !hold.live(seconds*1_000_000_000L);
            hold.start(SPACE,0,seconds);hold.stop();assert !hold.live(1);
        }
        var raw=new RadioSignal();var processed=new RadioSignal();var level=new ReceiveLevel();
        for(int amplitude:new int[]{16000,0,500,1500})for(int hz:new int[]{130,225}){
            var samples=new short[800];
            for(int i=0;i<samples.length;i++)samples[i]=(short)(amplitude*Math.sin(2*Math.PI*i*hz/8000));
            Session.pcm(Session.measure(raw,level,samples,false,false),0);
            Session.pcm(Session.measure(processed,level,samples,true,false),100);
            assert raw.highest==processed.highest&&RadioSignal.original(raw.averages())==RadioSignal.original(processed.averages());
        }
        var before=processed.averages();Session.measure(processed,level,new short[480],true,true);
        assert processed.averages()==before&&processed.filledMs()==60;
        short[] mixed=new short[160];java.util.Arrays.fill(mixed,(short)500);java.util.Arrays.fill(mixed,40,120,(short)30000);
        var mask=new byte[20];java.util.Arrays.fill(mask,5,15,(byte)-1);
        var stats=new RadioSignal();Session.mixed(stats,new ReceiveLevel(),mixed,mask,true);
        assert stats.highest==500&&stats.filledMs()==10;
        for(var style:ReadyCue.Style.values()){
            var cue=new ReadyCue(style);short[] tone=cue.sound(false,false);
            assert style==ReadyCue.Style.NONE? tone.length==0:tone.length>0;
            var padded=java.util.Arrays.copyOf(tone,3200);cue.clean(padded);
            long start=0,after=0;for(short x:tone)start+=x*x;for(short x:padded)after+=x*x;
            assert after<=start/10;
        }
        System.out.println("PASS mixed IAX repair mask and permit tone suppression");
        System.out.println("PASS independent PTT releases, short and normal limits, pre-level RX, silence and fill");
    }
}
