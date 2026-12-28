package local.relay.voice;

import java.util.*;

// Same synthetic phrase as Android LevelSpeechTest. No microphone or network.
final class MacSpeechTest {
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
    public static void main(String[] args){
        System.loadLibrary("relay");
        for(boolean high:new boolean[]{false,true})for(boolean low:new boolean[]{false,true}){
            short[] speech=phrase(low);
            var meter=new RadioSignal();var original=new RadioSignal();
            var level=new ReceiveLevel(true);var baseline=new ReceiveLevel();
            double before=0,after=0;
            try(var tx=new Codec2(high,true);var rx=new Codec2(high,false,true)){
                for(int at=0;at<speech.length;at+=640){
                    byte[] bits=tx.microphone(Arrays.copyOfRange(speech,at,at+640));
                    short[] raw=rx.decode(bits);
                    for(int i=0;i<raw.length;i++)raw[i]=(short)Math.round(raw[i]*.125);
                    short[] copy=raw.clone();
                    original.receivedAudio(copy,copy,0,copy.length);
                    int mask=Codec2.voiceMask(bits);
                    short[] old=baseline.apply(copy,mask);
                    short[] heard=Session.measure(meter,level,raw,true,false,mask);
                    assert Arrays.equals(raw,copy)&&peak(heard)<=7095;
                    assert meter.highest==original.highest;
                    assert RadioSignal.original(meter.averages())==RadioSignal.original(original.averages());
                    before+=Math.pow(rms(old),2);after+=Math.pow(rms(heard),2);
                }
            }
            System.out.printf(Locale.ROOT,"Mac M17 %d low=%b quiet voice change %.2f dB%n",high?3200:1600,low,10*Math.log10(after/before));
            assert after>before*1.25&&after<before*4;
        }
    }
}
