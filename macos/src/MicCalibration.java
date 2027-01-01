package local.relay.voice;

import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.prefs.Preferences;

final class MicCalibration {
    static final int NONE=99;
    static final String EQ="speechEQ", AUTO="calibratedGain";
    static int profile(Preferences prefs,int db){
        return (prefs.getInt(EQ,0)&SpeechEQ.SETTINGS)|(prefs.getInt(AUTO,NONE)==db?4096:0);
    }
    final int db;
    final String result;
    private MicCalibration(String reason){db=NONE;result=reason;}
    private MicCalibration(int gain,double peak){
        db=gain;
        result=String.format(Locale.ROOT,"%d dB gain · %.1f dBFS peak",db,20*Math.log10(29000*Math.tanh(peak/29000)/32768));
    }
    static MicCalibration measure(short[] raw,int eq,BooleanSupplier current){
        if(raw.length<32000)return new MicCalibration("Speak for at least two seconds and try again.");
        int active=0;
        double energy=0;
        for(int i=0;i<raw.length;i++){
            if(Math.abs((int)raw[i])>=32764)return new MicCalibration("Mic clipped. Move back a little and try again.");
            energy+=(double)raw[i]*raw[i];
            if(i%320==319){if(energy>320*130*130)active++;energy=0;}
        }
        if(active<40)return new MicCalibration("Too little speech. Check your mic and try again.");
        // Measure before the soft clipper across every live packet size and ramp.
        double[] peak={0};
        try(PcmFilter.Trim trim=new PcmFilter.Trim(0,eq)){
            for(int mode:new int[]{2,3,4,5})
                if(PcmFilter.preview(raw,mode,current,peak)==null)return new MicCalibration("Test canceled");
        }
        if(peak[0]<4600)return new MicCalibration("Too quiet. Move closer and try again.");
        for(int db=0;db>=-24;db-=3){
            double value=peak[0]*Math.pow(10,db/20.);
            if(value<=5827)return new MicCalibration(db,value);
        }
        return new MicCalibration("Too loud. Reduce EQ boosts or move farther away.");
    }
}
