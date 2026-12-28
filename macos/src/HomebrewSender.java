package local.relay.voice;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;

/** Serialized by Master. One Homebrew DMR group call, no implicit key-up. */
final class HomebrewSender {
    static {System.loadLibrary("relay");}
    interface Output {void send(byte[] packet)throws IOException;}
    private final int source,endpoint,slot;
    private final Output output;
    private int group,sequence,stream,previous;
    private static native byte[] packet(int source,int endpoint,int group,int slot,int stream,int sequence,boolean end,byte[] speech);
    HomebrewSender(int source,int endpoint,int slot,Output output){
        if(source<1000000||source>9999999||endpoint/100!=source||(slot!=1&&slot!=2)||output==null)
            throw new IllegalArgumentException("Check DMR identity and slot");
        this.source=source;this.endpoint=endpoint;this.slot=slot;this.output=output;
    }
    void begin(int number)throws IOException{
        if(number<=0||number>0xffffff||stream!=0)throw new IOException("Check talkgroup and active call");
        group=number;sequence=0;
        do{stream=ThreadLocalRandom.current().nextInt();}while(stream==0||stream==previous);
        previous=stream;
    }
    private void write(boolean end,byte[] voice)throws IOException{
        int id=stream;
        if(id==0)throw new IOException("DMR stream closed");
        stream=0;
        byte[] frame=packet(source,endpoint,group,slot,id,sequence,end,voice);
        if(frame==null||frame.length!=55)throw new IOException("Invalid DMR voice packet");
        output.send(frame);
        sequence++;
        if(!end)stream=id;
    }
    void voice(byte[] bytes,boolean last)throws IOException{
        if(bytes==null||bytes.length!=27){cancel();throw new IOException("Bad DMR voice block");}
        if(sequence==0)write(false,null);
        write(false,bytes);
        if(last)write(true,null);
    }
    void cancel(){stream=0;}
}
