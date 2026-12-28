package local.relay.voice;

import java.util.*;
import static local.relay.voice.TransmitGain.*;

public class TransmitGainTest {
    static double rms(short[] samples){
        double power=0;
        for(short s:samples)power+=(double)s*s;
        return Math.sqrt(power/samples.length);
    }
    static double roundTrip(short[] tone,boolean star,int db){
        try(var level=new Trim(db)){
            long ptr=Parrot.create(star),rx=star?Main.starDecoder():Main.newDecoder();
            try{
                int size=star?320:960;
                double power=0;
                for(int i=0;i+size<=tone.length;i+=size){
                    byte[] packet=Parrot.encode(ptr,Arrays.copyOfRange(tone,i,i+size));
                    short[] decoded=star?Main.starFrame(rx,packet):Main.chunk(rx,packet);
                    for(short x:decoded)power+=(double)x*x;
                }
                return Math.sqrt(power);
            }finally{Parrot.free(ptr);if(star)Main.freeStar(rx);else Main.freeDecoder(rx);}
        }
    }
    public static void main(String[] args){
        System.loadLibrary("relay");
        var set=EnumSet.noneOf(Mode.class);
        for(var network:QuickTune.Mode.values())set.add(Mode.of(network));
        assert set.size()==9;
        assert Mode.of(QuickTune.Mode.TGIF)==Mode.DMR&&Mode.of(QuickTune.Mode.NODE)==Mode.ALLSTAR;
        short[] tone=new short[16000];
        for(int i=0;i<tone.length;i++)tone[i]=(short)(2000*Math.sin(i*.2)+1000*Math.sin(i*.05));
        for(var mode:Mode.values()){
            double prior=0;
            for(int db=-24;db<=6;db+=3){
                double current=rms(preview(tone,mode,db));
                assert current>prior:mode+" "+db+" dB "+current+" vs "+prior;
                if(prior>0&&db<=-12)assert Math.abs(20*Math.log10(current/prior)-3)<.1;
                prior=current;
            }
        }
        for(boolean star:new boolean[]{true,false}){
            double quiet=roundTrip(tone,star,-24),normal=roundTrip(tone,star,0);
            System.out.printf(Locale.ROOT,"%s decoded change %.1f dB%n",star?"D-STAR":"DMR",20*Math.log10(quiet/normal));
            assert quiet>0&&quiet<normal*.5:"Check native encoder level";
        }
        try(var filter=new PcmFilter()){
            short[] raw=Arrays.copyOf(tone,320);
            assert Arrays.equals(filter.microphone(raw),Arrays.copyOf(preview(raw,Mode.IAX,0),160));
        }
        System.out.println("PASS all 11 transmit levels across 9 modes, native DMR and D-STAR gain, trim reset");
    }
}
