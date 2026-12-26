package local.relay.voice;
import java.io.*;
import java.nio.*;
import java.util.UUID;

final class VoiceClip {
    final File file;
    final int rate;
    final long time=System.currentTimeMillis();
    final String station,target,side,operator;
    private OutputStream out;
    String dmrId="";
    int bytes;
    boolean failed,closed;
    VoiceClip(File folder,String name,String destination,String direction,int hz,String operator){
        this.operator=operator;
        file=new File(folder,UUID.randomUUID()+".pcm");rate=hz;station=name;target=destination;side=direction;
    }
    void add(short[] samples){
        if(closed||failed||bytes>=rate*360)return;
        try{
            if(out==null)out=new BufferedOutputStream(new FileOutputStream(file),32768);
            ByteBuffer b=ByteBuffer.allocate(samples.length*2).order(ByteOrder.LITTLE_ENDIAN);
            b.asShortBuffer().put(samples);out.write(b.array());bytes+=samples.length*2;
        }catch(IOException e){failed=true;}
    }
    boolean finish(){
        if(closed)return false;closed=true;
        try{if(out!=null)out.close();}catch(IOException e){failed=true;}
        if(failed||bytes<rate/5){file.delete();return false;}
        return true;
    }
}
