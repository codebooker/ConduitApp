package local.relay.voice;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;

/** One serialized sender per module. Discard a stream on failure or cancellation. */
final class M17Sender {
    interface Output {void send(byte[] packet)throws IOException;}
    private final M17 radio;
    private final Output out;
    private int stream,previous,sequence;

    M17Sender(M17 radio,Output out){
        if(radio==null||out==null)throw new IllegalArgumentException();
        this.radio=radio;this.out=out;
    }
    void begin()throws IOException{
        if(stream!=0)throw new IOException("M17 stream already active");
        do{stream=ThreadLocalRandom.current().nextInt(1,65536);}while(stream==previous);
        previous=stream;sequence=0;
    }
    void voice(byte[] speech,boolean last)throws IOException{
        if(stream==0)throw new IOException("M17 stream closed");
        int id=stream;
        stream=0;
        if(speech==null||speech.length!=16)throw new IOException("Invalid M17 voice block");
        out.send(radio.voice(id,sequence,last,true,speech));
        sequence=(sequence+1)&32767;
        if(!last)stream=id;
    }
    boolean active(){return stream!=0;}
    void cancel(){stream=0;}
}
