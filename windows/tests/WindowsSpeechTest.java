package local.relay.voice;

import java.util.Arrays;
import static local.relay.voice.LevelSpeechTest.*;
import static local.relay.voice.ReceiveLevelTest.wave;

// Use the mobile speech fixtures with the Windows receive path, including real Codec2 packets.
final class WindowsSpeechTest {
    static short[] digital(boolean star,short[] speech){
        int frame=star?320:960;
        short[] decoded=new short[speech.length/2];
        long tx=Parrot.create(star),rx=star?Main.starDecoder():Main.newDecoder();
        try{
            assert tx!=0&&rx!=0;
            for(int at=0;at<speech.length;at+=frame){
                byte[] bits=Parrot.encode(tx,Arrays.copyOfRange(speech,at,at+frame));
                short[] audio=star?Main.starFrame(rx,bits):Main.chunk(rx,bits);
                assert audio.length==frame/2;
                System.arraycopy(audio,0,decoded,at/2,Math.min(audio.length,decoded.length-at/2));
            }
            // Check the same speech in actual Windows packet boundaries.
            var tail=new Session.VoiceTail();var meter=new RadioSignal();var level=new ReceiveLevel();
            short[] expected=new ReceiveLevel().apply(decoded);
            for(int at=0;at<decoded.length;at+=frame/2){
                int end=Math.min(decoded.length,at+frame/2);
                short[] block=Arrays.copyOfRange(decoded,at,end);
                short[] heard=tail.process(meter,level,block,true,false,null);
                assert Arrays.equals(expected,at,end,heard,0,heard.length):"packet boundary "+at;
            }
            return decoded;
        }finally{Parrot.free(tx);if(star)Main.freeStar(rx);else Main.freeDecoder(rx);}
    }
    static void m17(boolean high,boolean lighter){
        int replies=0,deep=0;
        double error=0;
        for(boolean low:new boolean[]{false,true}){
            short[] speech=phrase(low);
            try(var tx=new Codec2(high,true);var rx=new Codec2(high,false,lighter)){
                for(int at=0;at+640<=speech.length;at+=640){
                    byte[] bits=tx.microphone(Arrays.copyOfRange(speech,at,at+640));
                    short[] raw=rx.decodeRaw(bits);
                    double input=rms(raw);
                    if(input<500||Codec2.voiceMask(bits)!=15)continue;
                    for(int i=0;i<raw.length;i++)raw[i]=(short)Math.round(raw[i]*950/input);
                    var tail=new Session.VoiceTail();var meter=new RadioSignal();var level=ReceiveLevel.forCodec2(lighter,high);
                    for(int i=0;i<5;i++)tail.process(meter,level,wave(9000,2),true,false,null);
                    tail.process(meter,level,new short[320],true,true,null);
                    short[] copy=raw.clone();
                    short[] heard=tail.process(meter,level,raw,true,false,bits);
                    assert Arrays.equals(raw,copy)&&peak(heard)<=7095;
                    short[] loud=tail.process(meter,level,wave(26000,2),true,false,bits);
                    assert rms(loud)<3300&&peak(loud)<10000;
                    if(!high)Codec2.softenPeaks(copy);
                    for(int i=0;i<24;i++)copy[i]=(short)(copy[i]*i/24);
                    double fresh=rms(ReceiveLevel.forCodec2(lighter,high).apply(copy,15));
                    if(fresh<1300)continue;
                    double db=20*Math.log10(rms(heard)/fresh);
                    if(db< -6)deep++;
                    error+=Math.abs(db);replies++;
                }
            }
        }
        System.out.printf("Windows M17 %d lighter %b, %d replies, %.2f dB mean error, %d deep cuts%n",
            high?3200:1600,lighter,replies,error/replies,deep);
        assert replies>=70&&error/replies<1&&deep==0;
    }
    static void lighterSpeech(){
        for(boolean high:new boolean[]{false,true})for(boolean low:new boolean[]{false,true}){
            short[] speech=phrase(low);
            double[] before=new double[4],after=new double[4];
            for(int i=0;i<4;i++){
                int db=new int[]{0,-12,-18,-24}[i];
                var oldLevel=new ReceiveLevel();var newLevel=ReceiveLevel.forCodec2(true,high);
                var oldTail=new Session.VoiceTail();var newTail=new Session.VoiceTail();
                var meter=new RadioSignal();var oldMeter=new RadioSignal();
                try(var trim=new TransmitGain.Trim(db);var tx=new Codec2(high,true);var rx=new Codec2(high,false,true)){
                    for(int at=0;at<speech.length;at+=640){
                        byte[] bits=tx.microphone(Arrays.copyOfRange(speech,at,at+640));
                        short[] raw=rx.decodeRaw(bits),original=raw.clone();
                        var old=oldTail.process(oldMeter,oldLevel,raw,true,false,bits);
                        var heard=newTail.process(meter,newLevel,raw,true,false,bits);
                        assert Arrays.equals(raw,original)&&peak(heard)<=7095;
                        for(int n=0;n<heard.length;n++){
                            before[i]+=(double)old[n]*old[n];after[i]+=(double)heard[n]*heard[n];
                        }
                    }
                }
                assert RadioSignal.original(meter.averages())==RadioSignal.original(oldMeter.averages());
                assert after[i]>=before[i]*.95;
            }
            double oldSpread=10*Math.log10(before[0]/before[2]),spread=10*Math.log10(after[0]/after[2]);
            System.out.printf(java.util.Locale.ROOT,"Lighter M17 %d low=%b, 0 to -18 dB trim, %.2f to %.2f dB output spread%n",
                high?3200:1600,low,oldSpread,spread);
            assert Math.abs(spread)<5.5;
            if(!high&&!low)assert oldSpread-spread>2;
        }
        var rng=new java.util.Random(37);
        for(int hz:new int[]{0,50,60,100,120})for(int amplitude:new int[]{0,130,180,230,350,600}){
            var level=ReceiveLevel.forCodec2(true,true);
            for(int k=0;k<50;k++){
                short[] frame=new short[320];
                for(int i=0;i<frame.length;i++)frame[i]=(short)Math.round(amplitude*(hz==0?rng.nextGaussian():
                    Math.sin(2*Math.PI*hz*(320*k+i)/8000)));
                short[] out=level.apply(frame,15);
                assert rms(out)<=rms(frame)+1:"noise gain "+hz+" Hz "+amplitude+" block "+k;
            }
        }
        System.out.println("PASS lighter speech, raw diagnostics and 1500 silence, noise and hum packets with voice flags");
    }
    public static void main(String[] args){
        System.loadLibrary("relay");
        lighterSpeech();
        for(boolean low:new boolean[]{false,true})for(boolean star:new boolean[]{false,true})
            measure((low?"Low ":"")+(star?"D-STAR":"DMR"),digital(star,phrase(low)));
        for(int size:new int[]{160,480})for(int hz=67;hz<=84;hz++)for(int phase=0;phase<16;phase++){
            var tail=new Session.VoiceTail();var meter=new RadioSignal();var level=new ReceiveLevel();
            for(int i=0;i<10;i++)tail.process(meter,level,wave(24000,size/160),true,false,null);
            tail.process(meter,level,new short[size],true,true,null);
            short[] raw=new short[size];
            for(int i=0;i<size;i++){
                double a=2*Math.PI*(i*hz/8000.0+phase/16.0);
                raw[i]=(short)Math.round(430*Math.sin(a)+161*Math.sin(3*a)+90*Math.sin(5*a)+54*Math.cos(11*a));
            }
            short[] heard=tail.process(meter,level,raw,true,false,null);
            for(int i=0;i<24;i++)raw[i]=(short)(raw[i]*i/24);
            double ratio=rms(Arrays.copyOf(heard,160))/rms(Arrays.copyOf(raw,160));
            assert ratio>.65&&ratio<=1:ratio;
        }
        System.out.println("PASS 576 Windows DMR and P25 low replies after a gap");
        for(boolean high:new boolean[]{false,true})for(boolean lighter:new boolean[]{false,true})m17(high,lighter);
    }
}
