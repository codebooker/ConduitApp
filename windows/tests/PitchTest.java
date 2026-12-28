package local.relay.voice;

import java.util.Arrays;

// Synthetic odd-harmonic vowels. Run the live encoder without starting a network thread.
public class PitchTest implements Master.Listener {
    public void online(){throw new AssertionError();}
    public void audio(int id,byte[] b){throw new AssertionError();}
    public void failed(String s){throw new AssertionError(s);}
    static double pitch(byte[] frame,int offset){
        int value=0,bit=0;
        for(int i=offset;i<offset+7;i++){
            bit^=(frame[i/8]>>(7-i%8))&1;
            value=2*value+bit;
        }
        return 50+value*350.0/128;
    }
    // Moving vowels and real octave changes from mobile 86328790, through
    // the Windows 16 kHz microphone path including the downsampler.
    static void moving(boolean high){
        int misses=0,total=0,jumps=0,unvoiced=0;
        for(int hz=80;hz<=220;hz+=5)for(int shape=0;shape<3;shape++)for(int amplitude:new int[]{1800,12000}){
            try(var tx=new Codec2(high,true)){
                double phase=0;
                short[] pcm=new short[640];
                for(int n=0;n<20;n++){
                    for(int i=0;i<pcm.length;i++){
                        double t=(n*640+i)/16000.;
                        phase+=2*Math.PI*(hz+14*Math.sin(5*t))/16000;
                        pcm[i]=(short)(amplitude*(.55*Math.sin(phase)+.18*Math.sin(3*phase)+
                            .23*Math.sin(5*phase)+(.06+.06*shape)*Math.sin(12*phase)));
                    }
                    byte[] frame=tx.microphone(pcm);
                    if(n<2)continue;
                    for(int half=0;half<2;half++){
                        int start=half*(high?64:14);
                        double expected=hz+14*Math.sin(5*(n*.04+half*.02));
                        if(Math.abs(pitch(frame,start+2)/expected-1)>.15)misses++;
                        if(((frame[start/8]>>(6-start%8))&3)!=3)unvoiced++;
                        total++;
                    }
                }
            }
        }
        for(int hz=80;hz<=180;hz+=5)try(var tx=new Codec2(high,true)){
            double phase=0;
            short[] pcm=new short[640];
            for(int n=0;n<24;n++){
                int target=n>=8&&n<16?2*hz:hz;
                for(int i=0;i<pcm.length;i++){
                    phase+=2*Math.PI*target/16000;
                    pcm[i]=(short)(9000*(.55*Math.sin(phase)+.18*Math.sin(3*phase)+.23*Math.sin(5*phase)));
                }
                byte[] frame=tx.microphone(pcm);
                if(n%8>=2)for(int offset:new int[]{2,high?66:16})
                    if(Math.abs(pitch(frame,offset)/target-1)>.15)jumps++;
            }
        }
        System.out.printf("M17 %d moving pitch %d/%d misses, %d unvoiced, %d octave misses%n",
            high?3200:1600,misses,total,unvoiced,jumps);
        assert total==6264&&misses<total*.05&&unvoiced<total*.02&&jumps==0;
    }
    public static void main(String[] args){
        var entry=new M17Hosts.Entry(new String[]{"M17-ABC","C","127.0.0.1","17000","US","Fixture"});
        var link=new Master("N0ABC",entry,'C',new PitchTest());
        for(boolean high:new boolean[]{false,true}){
            int bad=0,total=0;
            try(var tx=new Codec2(high,true);var live=new Session.Encoder(link);var rx=new Codec2(high,false)){
                for(int hz:new int[]{90,110,125,140,160,175}){
                    for(int n=0;n<15;n++){
                        short[] pcm=new short[640];
                        for(int i=0;i<pcm.length;i++){
                            double a=(640*n+i)*2*Math.PI*hz/16000;
                            pcm[i]=(short)(5000*Math.sin(a)+3000*Math.sin(3*a)+2000*Math.sin(5*a));
                        }
                        byte[] frame=tx.microphone(pcm);
                        if(high)assert Arrays.equals(frame,live.encode(pcm));
                        assert rx.decode(frame).length==320;
                        if(n>=4)for(int offset:new int[]{2,high?66:16}){
                            if(Math.abs(pitch(frame,offset)-hz)>hz*.15)bad++;
                            total++;
                        }
                    }
                }
            }
            System.out.println("M17 "+(high?3200:1600)+" synthetic pitch errors over 15%: "+bad+"/"+total);
            assert bad<total/10;
            moving(high);
        }
    }
}
