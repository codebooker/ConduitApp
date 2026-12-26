package local.relay.voice;

import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** One direction of a Fusion DN or NXDN48 call. A new talker gets a fresh codec. */
final class YsfVoice implements AutoCloseable {
    static{System.loadLibrary("relay");}
    private static native long create(boolean tx);
    private static native void destroy(long handle);
    private static native byte[] compress(long handle,short[] pcm);
    private static native short[] expand(long handle,byte[] bits);
    private final boolean encoder;
    private long handle;
    private final int words;
    YsfVoice(boolean tx){this(tx,false);}
    YsfVoice(boolean tx,boolean nxdn){
        words=nxdn?4:5;
        encoder=tx;handle=create(tx);
        if(handle==0)throw new IllegalStateException("YSF codec unavailable");
    }
    synchronized byte[] microphone(short[] pcm){
        if(handle==0||!encoder)throw new IllegalStateException();
        if(pcm==null||pcm.length!=320*words)throw new IllegalArgumentException();
        byte[] result=compress(handle,pcm);
        if(result==null||result.length!=49*words)throw new IllegalStateException("YSF encoding failed");
        return result;
    }
    synchronized short[] decode(byte[] bits){
        if(handle==0||encoder)throw new IllegalStateException();
        if(bits==null||bits.length!=49*words)throw new IllegalArgumentException();
        short[] result=expand(handle,bits);
        if(result==null||result.length!=160*words)throw new IllegalStateException("YSF decoding failed");
        return result;
    }
    @Override public synchronized void close(){
        if(handle!=0){destroy(handle);handle=0;}
    }
    static short[] compareNxdn(short[] input,BooleanSupplier current){
        if(input==null||input.length==0)throw new IllegalArgumentException();
        Nxdn source=new Nxdn("N0ABC",123,65000);
        short[] output=new short[(input.length+1)/2+640];
        try(YsfVoice tx=new YsfVoice(true,true);YsfVoice rx=new YsfVoice(false,true)){
            for(int pos=0;pos<output.length;pos+=640){
                if(!current.getAsBoolean())return null;
                short[] raw=pos*2>=input.length?new short[1280]:Arrays.copyOfRange(input,pos*2,pos*2+1280);
                byte[] data=source.packet(false,pos/640,tx.microphone(raw));
                short[] pcm=rx.decode(Nxdn.words(data));
                System.arraycopy(pcm,0,output,pos,Math.min(640,output.length-pos));
            }
        }
        return output;
    }
    static short[] compare(short[] input,BooleanSupplier current){
        if(input==null||input.length==0)throw new IllegalArgumentException();
        Ysf source=new Ysf("N0ABC"),peer=new Ysf("K1XYZ");
        short[] output=new short[(input.length+1)/2+800];
        try(YsfVoice tx=new YsfVoice(true);YsfVoice rx=new YsfVoice(false)){
            for(int pos=0;pos<output.length;pos+=800){
                if(!current.getAsBoolean())return null;
                short[] raw=pos*2>=input.length?new short[1600]:Arrays.copyOfRange(input,2*pos,2*pos+1600);
                byte[] wire=source.packet(Ysf.VOICE,pos/800+1,tx.microphone(raw));
                Ysf.Frame frame=peer.parse(wire,wire.length);
                if(frame==null)throw new IllegalStateException("Invalid YSF frame");
                short[] pcm=rx.decode(frame.voice);
                System.arraycopy(pcm,0,output,pos,Math.min(800,output.length-pos));
            }
        }
        return output;
    }
}
