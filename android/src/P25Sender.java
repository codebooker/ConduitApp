package local.relay.voice;

import java.io.IOException;

/** The media clock lives in the microphone loop. One write per 20 ms. */
final class P25Sender {
    interface Output {void send(byte[] packet)throws IOException;}
    private final P25 radio;
    private final Output output;
    private int next=-1;
    P25Sender(P25 radio,Output output){this.radio=radio;this.output=output;}
    void begin()throws IOException{
        if(next>=0)throw new IOException("P25 stream already active");
        next=0;
    }
    void voice(byte[] speech)throws IOException{
        if(next<0)throw new IOException("P25 stream closed");
        int sequence=next;next=-1;
        if(speech==null||speech.length!=11)throw new IOException("Invalid IMBE block");
        output.send(radio.packet(sequence,speech));
        next=(sequence+1)%18;
    }
    void finish()throws IOException{
        if(next<0)return;
        next=-1;
        output.send(P25.end());
    }
    void cancel(){next=-1;}
}
