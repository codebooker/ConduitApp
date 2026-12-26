package local.relay.voice;

import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** 40 ms of mono 8 kHz audio per M17 stream packet. No secondary data here. */
final class Codec2 implements AutoCloseable {
    static {System.loadLibrary("relay");}
    private static native long create(boolean high,boolean encoder,boolean lighter);
    private static native void destroy(long handle);
    private static native byte[] compress(long handle,short[] pcm);
    private static native short[] expand(long handle,byte[] speech);
    private long handle;
    private final boolean encoder;
    private final int bytes;
    Codec2(boolean high,boolean encoder){this(high,encoder,false);}
    Codec2(boolean high,boolean encoder,boolean lighter){
        this.encoder=encoder;bytes=high?16:8;
        handle=create(high,encoder,lighter);
        if(handle==0)throw new IllegalStateException("Codec2 unavailable");
    }
    synchronized byte[] encode(short[] pcm){
        return encodeBlock(pcm,320);
    }
    synchronized byte[] microphone(short[] pcm){
        return encodeBlock(pcm,640);
    }
    private byte[] encodeBlock(short[] pcm,int length){
        if(handle==0||!encoder)throw new IllegalStateException();
        if(pcm==null||pcm.length!=length)throw new IllegalArgumentException();
        byte[] result=compress(handle,pcm);
        if(result==null||result.length!=bytes)throw new IllegalStateException("Codec2 encode failed");
        return result;
    }
    // Each 20 ms block has two 10 ms voicing bits. Return the first
    // pair in the low bits. See codec2_decode_3200 and codec2_decode_1600.
    // 3200 starts a second frame at byte 8. In 1600 the second pair
    // follows two voice bits, seven pitch bits and five energy bits.
    static int voiceMask(byte[] speech){
        if(speech.length!=8&&speech.length!=16)return 0;
        int first=(speech[0]>>>6)&3;
        int second=speech.length==16?(speech[8]>>>6)&3:speech[1]&3;
        return first|(second<<2);
    }
    synchronized short[] decodeRaw(byte[] speech){
        if(handle==0||encoder)throw new IllegalStateException();
        if(speech==null||speech.length!=bytes)throw new IllegalArgumentException();
        short[] result=expand(handle,speech);
        if(result==null||result.length!=320)throw new IllegalStateException("Codec2 decode failed");
        return result;
    }
    short[] decode(byte[] speech){
        short[] result=decodeRaw(speech);
        // A 1600 bit/s frame can contain isolated, high-amplitude excursions.
        // Bound those peaks before they pull down the entire syllable in the
        // leveler. Ordinary samples and both 3200 bit/s frames pass unchanged.
        if(bytes==8)softenPeaks(result);
        return result;
    }
    static void softenPeaks(short[] pcm){
        for(int i=0;i<pcm.length;i++){
            int value=pcm[i],peak=Math.abs(value);
            if(peak>7500){
                double limited=7500+6000*Math.tanh((peak-7500)/6000.0);
                pcm[i]=(short)Math.round(Math.copySign(limited,value));
            }
        }
    }
    @Override public synchronized void close(){
        if(handle!=0){destroy(handle);handle=0;}
    }
    static short[] compare(short[] raw,boolean high,BooleanSupplier current){
        return compare(raw,high,current,false);
    }
    static short[] compare(short[] raw,boolean high,BooleanSupplier current,boolean lighter){
        if(raw==null||raw.length==0)throw new IllegalArgumentException();
        short[] output=new short[(raw.length+1)/2+800];
        // Preserve the decoded level so offline comparison reflects transmit gain.
        try(Codec2 tx=new Codec2(high,true);Codec2 rx=new Codec2(high,false,lighter)){
            for(int i=0;i<output.length;i+=320){
                if(!current.getAsBoolean())return null;
                short[] block=rx.decode(tx.microphone(i*2>=raw.length?new short[640]:Arrays.copyOfRange(raw,i*2,i*2+640)));
                int count=Math.min(320,output.length-i);
                System.arraycopy(block,0,output,i,count);
            }
        }
        return output;
    }
}
