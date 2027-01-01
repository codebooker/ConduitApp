package local.relay.voice;

import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** One direction of one P25 call. A new talker gets a fresh codec. */
final class Imbe implements AutoCloseable {
    static{System.loadLibrary("relay");}
    private static native long create(boolean tx);
    private static native void destroy(long handle);
    private static native byte[] compress(long handle,short[] pcm);
    private static native short[] expand(long handle,byte[] bits);
    private static native short[] listen(long handle,short[] pcm,boolean enabled);
    synchronized short[] speaker(short[] pcm,boolean enabled){
        if(handle==0||encoder||pcm==null||pcm.length!=160)throw new IllegalStateException();
        short[] result=listen(handle,pcm,enabled);
        return result==null?pcm:result;
    }
    synchronized short[] finishSpeaker(){
        return handle==0||encoder?null:listen(handle,null,false);
    }
    private final boolean encoder;
    private long handle;
    Imbe(boolean tx){
        encoder=tx;handle=create(tx);
        if(handle==0)throw new IllegalStateException("IMBE codec unavailable");
    }
    synchronized byte[] microphone(short[] pcm){
        if(handle==0||!encoder)throw new IllegalStateException();
        if(pcm==null||pcm.length!=320)throw new IllegalArgumentException();
        byte[] result=compress(handle,pcm);
        if(result==null||result.length!=11)throw new IllegalStateException("IMBE encoding failed");
        return result;
    }
    synchronized short[] decode(byte[] bits){
        if(handle==0||encoder)throw new IllegalStateException();
        if(bits==null||bits.length!=11)throw new IllegalArgumentException();
        short[] result=expand(handle,bits);
        if(result==null||result.length!=160)throw new IllegalStateException("IMBE decoding failed");
        return result;
    }
    @Override public synchronized void close(){
        if(handle!=0){destroy(handle);handle=0;}
    }
    // Keep the existing end-of-call padding for preview and wire timing.
    static final int TAIL=4;
    static short[] compare(short[] input,BooleanSupplier current){
        if(input==null||input.length==0)throw new IllegalArgumentException();
        P25 source=new P25("N0ABC",1234567,12345);
        short[] output=new short[((input.length+319)/320+TAIL)*160];
        try(Imbe tx=new Imbe(true);Imbe rx=new Imbe(false)){
            for(int pos=0;pos<output.length;pos+=160){
                if(!current.getAsBoolean())return null;
                short[] raw=pos*2>=input.length?new short[320]:Arrays.copyOfRange(input,2*pos,2*pos+320);
                byte[] wire=source.packet(pos/160,tx.microphone(raw));
                P25.Frame frame=P25.parse(wire,wire.length);
                if(frame==null)throw new IllegalStateException("Invalid IMBE frame");
                short[] pcm=rx.decode(frame.voice);
                System.arraycopy(pcm,0,output,pos,Math.min(160,output.length-pos));
            }
        }
        return output;
    }
}
