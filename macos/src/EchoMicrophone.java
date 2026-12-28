package local.relay.voice;

import java.io.IOException;
import java.util.Arrays;

/** Accumulate continuous 20 ms reads. Only normal release drains the FIR tail. */
final class EchoMicrophone implements AutoCloseable {
    private final PcmFilter filter=new PcmFilter();
    private final GsmVoice codec=new GsmVoice();
    private final short[] pcm=new short[640];
    private int used;
    private boolean closed,heard;
    interface Output {void payload(byte[] data)throws IOException;}
    private final Output out;
    EchoMicrophone(Output out){this.out=out;}
    void append(short[] frame)throws IOException{
        if(closed)throw new IllegalStateException();
        System.arraycopy(filter.microphone(frame),0,pcm,used,160);
        heard=true;
        used+=160;
        if(used==640)emit();
    }
    private void emit()throws IOException{
        used=0;
        out.payload(codec.encode(pcm));
    }
    void finish()throws IOException{
        if(closed||!heard)return;
        try{
            System.arraycopy(filter.microphone(new short[320]),0,pcm,used,16);
            Arrays.fill(pcm,used+16,640,(short)0);
            emit();
        }finally{close();}
    }
    public void close(){
        closed=true;filter.close();codec.close();Arrays.fill(pcm,(short)0);
    }
}
