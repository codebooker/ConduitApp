package local.relay.voice;

import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** Separate GSM histories per direction and per conversation. */
final class GsmVoice implements AutoCloseable {
    static {System.loadLibrary("relay");}
    private static native long create();
    private static native void destroy(long handle);
    private static native byte[] compress(long handle,short[] pcm);
    private static native boolean advance(long handle,byte[] data);
    private static native short[] expand(long handle,byte[] data);
    private long encoder,decoder;
    private boolean closed;

    private long open(){
        if(closed)throw new IllegalStateException("GSM stream closed");
        long h=create();
        if(h==0)throw new IllegalStateException("GSM unavailable");
        return h;
    }
    synchronized byte[] encode(short[] pcm){
        if(pcm==null||pcm.length!=640)throw new IllegalArgumentException();
        if(encoder==0)encoder=open();
        byte[] data=compress(encoder,pcm);
        if(data==null)throw new IllegalStateException("GSM encode failed");
        return data;
    }
    synchronized short[] decode(byte[] data){
        if(!EchoVoice.valid(data,0)||data.length!=132)throw new IllegalArgumentException();
        if(decoder==0)decoder=open();
        short[] pcm=expand(decoder,data);
        if(pcm==null)throw new IllegalStateException("GSM decode failed");
        return pcm;
    }
    synchronized byte[] encodeFrame(short[] pcm){
        if(pcm==null||pcm.length!=160)throw new IllegalArgumentException();
        if(encoder==0)encoder=open();
        byte[] data=compress(encoder,pcm);
        if(data==null)throw new IllegalStateException("GSM encode failed");
        return data;
    }
    synchronized void advanceFrames(byte[] data){
        if(decoder==0)decoder=open();
        if(!advance(decoder,data))throw new IllegalArgumentException("Invalid GSM frames");
    }
    synchronized short[] decodeFrames(byte[] data){
        if(data==null||data.length==0||data.length>198||data.length%33!=0)throw new IllegalArgumentException();
        if(decoder==0)decoder=open();
        short[] pcm=expand(decoder,data);
        if(pcm==null)throw new IllegalArgumentException("Invalid GSM frames");
        return pcm;
    }
    public synchronized void close(){
        closed=true;
        if(encoder!=0){destroy(encoder);encoder=0;}
        if(decoder!=0){destroy(decoder);decoder=0;}
    }
    static short[] compare(short[] raw,BooleanSupplier current){
        if(raw==null||raw.length==0)throw new IllegalArgumentException();
        short[] result=new short[(raw.length+1)/2+16];
        try(PcmFilter filter=new PcmFilter();GsmVoice codec=new GsmVoice()){
            for(int pos=0;pos<result.length;pos+=640){
                if(!current.getAsBoolean())return null;
                short[] pcm=new short[640];
                for(int i=0;i<640;i+=160){
                    int start=2*(pos+i);
                    short[] frame=start>=raw.length?new short[320]:Arrays.copyOfRange(raw,start,start+320);
                    System.arraycopy(filter.microphone(frame),0,pcm,i,160);
                }
                byte[] packet=EchoVoice.packet(pos/640,codec.encode(pcm));
                short[] audio=codec.decode(EchoVoice.parse(packet,packet.length).payload);
                System.arraycopy(audio,0,result,pos,Math.min(640,result.length-pos));
            }
        }
        return result;
    }
}
