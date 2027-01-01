package local.relay.voice;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.widget.*;
import java.util.Locale;
import java.util.function.BooleanSupplier;

final class MicSetup {
    static final int NONE=99;
    private static final String EQ="speechEQ", AUTO="calibratedGain";
    private static SharedPreferences prefs(Context c){return c.getSharedPreferences("audio",0);}
    static int profile(Context c){return prefs(c).getInt(EQ,0)&SpeechEQ.SETTINGS;}
    static PcmFilter.Trim live(Context c,TxGain mode){
        int db=mode.read(c);
        return trim(c,db,profile(c),false);
    }
    static PcmFilter.Trim trim(Context c,int db,int eq,boolean trial){
        return new PcmFilter.Trim(db,eq|((trial||prefs(c).getInt(AUTO,NONE)==db)?4096:0));
    }
    final int db;
    final String result;
    private MicSetup(String reason){db=NONE;result=reason;}
    private MicSetup(int gain,double peak){
        db=gain;
        result=String.format(Locale.ROOT,"%d dB gain · %.1f dBFS peak",db,20*Math.log10(29000*Math.tanh(peak/29000)/32768));
    }
    static MicSetup measure(short[] raw,int eq,BooleanSupplier current){
        if(raw.length<32000)return new MicSetup("Speak for at least two seconds and try again.");
        int active=0;
        double energy=0;
        for(int i=0;i<raw.length;i++){
            if(Math.abs((int)raw[i])>=32764)return new MicSetup("Mic clipped. Move back a little and try again.");
            energy+=(double)raw[i]*raw[i];
            if(i%320==319){if(energy>320*130*130)active++;energy=0;}
        }
        if(active<40)return new MicSetup("Too little speech. Check your mic and try again.");
        // Measure before the soft clipper across every live packet size and ramp.
        double[] peak={0};
        try(PcmFilter.Trim trim=new PcmFilter.Trim(0,eq)){
            for(int mode:new int[]{2,3,4,5})
                if(PcmFilter.preview(raw,mode,current,peak)==null)return new MicSetup("Test canceled");
        }
        if(peak[0]<4600)return new MicSetup("Too quiet. Move closer and try again.");
        for(int db=0;db>=-24;db-=3){
            double value=peak[0]*Math.pow(10,db/20.);
            if(value<=5827)return new MicSetup(db,value);
        }
        return new MicSetup("Too loud. Reduce EQ boosts or move farther away.");
    }
    void save(Context c,int eq){
        if(db==NONE)return;
        SharedPreferences.Editor e=prefs(c).edit().putInt(EQ,eq).putInt(AUTO,db);
        for(TxGain mode:TxGain.values())e.putInt(mode.key(),db);
        e.apply();
    }
    static void edit(Main m){
        if(!m.canCompare())return;
        LinearLayout box=m.box(false);
        int pad=m.dp(20);box.setPadding(pad,pad,pad,0);
        int[] draft={m.testEQ};
        String[] names={"Low","Mid","High"};
        SeekBar[] centers=new SeekBar[3];
        SeekBar[] bars=new SeekBar[3];
        for(int i=0;i<3;i++){
            final int band=i,shift=i*4;
            String name=names[i];
            TextView hz=new TextView(m);
            box.addView(hz);
            SeekBar center=centers[i]=new SeekBar(m);
            center.setMax(SpeechEQ.LAST[i]);
            center.setContentDescription(name+" frequency");
            center.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
                public void onStartTrackingTouch(SeekBar s){}
                public void onStopTrackingTouch(SeekBar s){}
                public void onProgressChanged(SeekBar s,int n,boolean user){
                    draft[0]=SpeechEQ.withIndex(draft[0],band,n);
                    hz.setText(name+" frequency   "+SpeechEQ.label(band,n));
                    if(android.os.Build.VERSION.SDK_INT>=30)s.setStateDescription(SpeechEQ.label(band,n));
                }
            });
            center.setProgress(SpeechEQ.index(draft[0],i));
            hz.setText(name+" frequency   "+SpeechEQ.label(i,center.getProgress()));
            box.addView(center,-1,m.dp(48));
            TextView label=new TextView(m);
            box.addView(label);
            SeekBar bar=bars[i]=new SeekBar(m);
            bar.setMax(12);box.addView(bar,-1,m.dp(48));
            bar.setContentDescription(name+" gain");
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
                public void onStartTrackingTouch(SeekBar s){}
                public void onStopTrackingTouch(SeekBar s){}
                public void onProgressChanged(SeekBar s,int n,boolean user){
                    draft[0]=(draft[0]&~(15<<shift))|(((n-6)&15)<<shift);
                    label.setText(name+" gain   "+TxGain.label(n-6));
                    if(android.os.Build.VERSION.SDK_INT>=30)s.setStateDescription(TxGain.label(n-6));
                }
            });
            int v=(draft[0]>>shift)&15;
            bar.setProgress(6);bar.setProgress(6+Math.max(-6,Math.min(6,v>7?v-16:v)));
        }
        Button reset=new Button(m);reset.setText("Reset to flat");
        reset.setOnClickListener(v->{for(int i=0;i<3;i++){bars[i].setProgress(6);centers[i].setProgress(SpeechEQ.DEFAULT[i]);}});box.addView(reset);
        TextView tip=new TextView(m);tip.setText("Preview, then tap a mode to hear the same phrase. Save EQ keeps your current gains.");box.addView(tip);
        ScrollView scroll=new ScrollView(m);scroll.addView(box);
        new AlertDialog.Builder(m).setTitle("Transmit EQ").setView(scroll)
            .setPositiveButton("Preview",(d,w)->m.changeEQ(draft[0]))
            .setNeutralButton("Save EQ",(d,w)->{
                if(!m.canCompare())return;
                prefs(m).edit().putInt(EQ,draft[0]).apply();m.changeEQ(draft[0]);
                m.journal.toast("Transmit EQ saved");
            }).setNegativeButton("Cancel",null).show();
    }
}
