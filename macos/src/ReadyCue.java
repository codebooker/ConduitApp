package local.relay.voice;

/** Local ready sound and suppression of its delayed acoustic return at 16 kHz. */
final class ReadyCue {
    private static final double STEP=2*Math.PI*880/16000;
    static short[] tone(int length){
        short[] out=new short[length];
        for(int i=0;i<length;i++)out[i]=(short)(3600*Math.sin(STEP*i)*Math.sin(Math.PI*i/length));
        return out;
    }
    static short[] liveTone(boolean phone){
        short[] out=tone(960);
        if(!phone){
            // Keep the same attack and playback duration. Fade over 20 ms
            // then leave 15 ms of silence for the hands-free audio path.
            for(int i=400;i<720;i++)
                out[i]=(short)Math.round(out[i]*(.5+.5*Math.cos(Math.PI*(i-400)/320)));
            java.util.Arrays.fill(out,720,out.length,(short)0);
        }
        return out;
    }
    // Four synthesized notes with 20 ms ramps and the usual silent Bluetooth tail.
    private static final int NOTE=640;
    private static final int[] NOTES={1568,1047,1568,1319};
    enum Style {
        MOTOROLA("Motorola style","Four quick notes"),
        REGULAR("Regular","One short beep"),
        NONE("None","No sound. Watch for Speak now.");
        final String label,detail;
        Style(String label,String detail){this.label=label;this.detail=detail;}
        static Style of(boolean permit,boolean silent){return silent?NONE:permit?MOTOROLA:REGULAR;}
        static String permitKey(boolean phone){return phone?"phonePermit":"motorolaPermit";}
        static String silentKey(boolean phone){return phone?"phoneSilent":"motorolaSilent";}
    }
    final Style style;
    ReadyCue(){this(Style.REGULAR);}
    ReadyCue(boolean permit){this(Style.of(permit,false));}
    ReadyCue(Style style){this.style=style;}
    short[] sound(boolean phone,boolean offline){
        if(style==Style.NONE)return new short[0];
        if(style==Style.REGULAR)return offline?tone(1440):liveTone(phone);
        short[] samples=new short[NOTE*NOTES.length+240];
        for(int n=0;n<NOTES.length;n++){
            double step=2*Math.PI*NOTES[n]/16000;
            for(int i=0;i<NOTE;i++){
                int edge=Math.min(i,NOTE-1-i);
                double envelope=.5-.5*Math.cos(Math.PI*edge/320);
                samples[n*NOTE+i]=(short)Math.round(2600*envelope*Math.sin(step*i));
            }
        }
        return samples;
    }
    private static final int HALF=40,N=2*HALF;
    private static final double[] weight=new double[N];
    static{
        for(int i=0;i<N;i++)weight[i]=.5-.5*Math.cos(2*Math.PI*(i+.5)/N);
    }
    // Fit the strongest matching note in each 5 ms window just once.
    private static final class Pitch {
        final double[] sin=new double[N],cos=new double[N];
        final double ss,cc,sc,det,center;
        Pitch(int hz){
            double step=2*Math.PI*hz/16000;
            center=2*Math.cos(step);
            double s=0,c=0,x=0;
            for(int i=0;i<N;i++){
                sin[i]=Math.sin(step*i);cos[i]=Math.cos(step*i);
                s+=sin[i]*sin[i];c+=cos[i]*cos[i];x+=sin[i]*cos[i];
            }
            ss=s;cc=c;sc=x;det=s*c-x*x;
        }
        boolean fading(short[] pcm,int offset,double power){
            // The sinusoidal recurrence still fits a slowly fading pure note.
            double limit=power*.00055;
            for(int i=offset+1;i<offset+N-1;i++){
                double error=pcm[i-1]+pcm[i+1]-center*pcm[i];
                limit-=error*error;
                if(limit<=0)return false;
            }
            return true;
        }
    }
    private static final Pitch[] SINGLE={new Pitch(880)};
    private static final Pitch[] CHIRP={new Pitch(NOTES[0]),new Pitch(NOTES[1]),new Pitch(NOTES[3])};
    private int remaining=12*320; // First 240 ms only.
    private final boolean[] toneOnly=new boolean[320];
    private final double[] remove=new double[320];
    void clean(short[] pcm){
        if(style==Style.NONE)return;
        // All live codecs and the offline recorder deliver whole 20 ms
        // blocks. Never hold a frame for lookahead or change its length.
        for(int base=0;remaining>0&&base+320<=pcm.length;base+=320,remaining-=320){
            java.util.Arrays.fill(remove,0);
            java.util.Arrays.fill(toneOnly,false);
            for(int at=0;at<=320-N;at+=HALF){
                double power=0;
                for(int i=0;i<N;i++){
                    double v=pcm[base+at+i];
                    power+=v*v;
                }
                if(power<N*16*16)continue;
                double a=0,b=0,fraction=.55;
                Pitch pitch=null;
                for(Pitch p:style==Style.MOTOROLA?CHIRP:SINGLE){
                    double s=0,c=0;
                    for(int i=0;i<N;i++){
                        double v=pcm[base+at+i];
                        s+=p.sin[i]*v;c+=p.cos[i]*v;
                    }
                    double x=(s*p.cc-c*p.sc)/p.det,y=(c*p.ss-s*p.sc)/p.det;
                    double fit=(s*x+c*y)/power;
                    if(fit>fraction){pitch=p;fraction=fit;a=x;b=y;}
                }
                if(pitch==null)continue;
                if(pitch.fading(pcm,base+at,power)){
                    // Do not blend the same tone back in from a weaker overlapping fit.
                    java.util.Arrays.fill(toneOnly,at,at+N,true);
                    continue;
                }
                double mix=Math.min(1,(fraction-.55)/.25);
                for(int i=0;i<N;i++){
                    double w=at+i<HALF||at+i>=320-HALF?1:weight[i];
                    remove[at+i]+=mix*w*(fraction>.96?pcm[base+at+i]:a*pitch.sin[i]+b*pitch.cos[i]);
                }
            }
            for(int i=0;i<320;i++){
                long v=toneOnly[i]?0:Math.round(pcm[base+i]-remove[i]);
                pcm[base+i]=(short)Math.max(-32768,Math.min(32767,v));
            }
        }
    }
}
