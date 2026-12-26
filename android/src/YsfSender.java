package local.relay.voice;

import java.io.IOException;

/** One serialized DN burst. Never resume after a failed write. */
final class YsfSender {
    interface Output {void send(byte[] packet)throws IOException;}
    private final Ysf radio;
    private final Output output;
    private int next;
    YsfSender(Ysf radio,Output output){this.radio=radio;this.output=output;}
    void begin()throws IOException{
        if(next!=0)throw new IOException("YSF stream already active");
        output.send(radio.packet(Ysf.HEADER,0,null));
        next=1;
    }
    void voice(byte[] speech)throws IOException{
        if(next==0)throw new IOException("YSF stream closed");
        int sequence=next;
        next=0;
        if(speech==null||speech.length!=245)throw new IOException("Invalid YSF voice block");
        output.send(radio.packet(Ysf.VOICE,sequence,speech));
        next=sequence+1;
    }
    void finish()throws IOException{
        if(next==0)return;
        int sequence=next;
        next=0;
        output.send(radio.packet(Ysf.END,sequence,null));
    }
    void cancel(){next=0;}
}
