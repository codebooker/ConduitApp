package local.relay.voice;
import java.util.Arrays;
import java.io.IOException;

/** Offline JNI check. Input is a sequence of 11-byte IMBE words. */
public final class P25SpeakerTest {
    public static void main(String[] args)throws IOException{
        java.io.ByteArrayOutputStream input=new java.io.ByteArrayOutputStream();
        byte[] buf=new byte[4096];
        for(int n;(n=System.in.read(buf))>0;)input.write(buf,0,n);
        byte[] data=input.toByteArray();
        if(data.length==0||data.length%11!=0)throw new AssertionError("Missing IMBE input");
        int frames=3000;
        for(int pass=0;pass<3;pass++){
            long[] times=new long[frames];
            int changed=0;
            try(Imbe rx=new Imbe(false)){
                for(int i=0;i<frames;i++){
                    int pos=(i*11)%data.length;
                    byte[] bits=Arrays.copyOfRange(data,pos,pos+11);
                    long start=System.nanoTime();
                    short[] pcm=rx.decode(bits),dry=pcm.clone();
                    boolean enabled=pass==1||pass==2&&(i/100)%2==0;
                    short[] out=rx.speaker(pcm,enabled);
                    times[i]=(System.nanoTime()-start)/1000;
                    if(!Arrays.equals(dry,pcm)||out.length!=160)throw new AssertionError("Dry buffer changed");
                    if(!Arrays.equals(out,dry))changed++;
                    if(pass==2&&!enabled&&i%100>0&&!Arrays.equals(Arrays.copyOfRange(out,80,160),Arrays.copyOf(dry,80)))
                        throw new AssertionError("Bypass misaligned");
                }
                short[] tail=rx.finishSpeaker();
                if(pass==0?(changed!=0||tail!=null):(changed==0||tail==null||tail.length!=80))
                    throw new AssertionError("Wrong tail or output");
                if(rx.finishSpeaker()!=null)throw new AssertionError("Repeated tail");
            }
            Arrays.sort(times);
            System.out.println(new String[]{"dry","wet","toggle"}[pass]+" us/frame mean="+Arrays.stream(times).sum()/frames+
                " p99="+times[2970]+" max="+times[2999]+" over20ms="+Arrays.stream(times).filter(x->x>=20000).count());
        }
    }
}
