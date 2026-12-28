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
        }
    }
}
