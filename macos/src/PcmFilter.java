package local.relay.voice;

import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** One continuous 16 kHz microphone stream into 8 kHz narrowband media. */
final class PcmFilter implements AutoCloseable {
    static{System.loadLibrary("relay");}
    private static native double swapTrim(double value);
    private static native int swapProfile(int profile);
    private static native double peak(long handle);
    // Use only on the synchronous encoding worker. Restore on cancel and exceptions.
    static final class Trim implements AutoCloseable {
        private final double previous;
        private final int oldProfile;
        Trim(int db){this(db,0);}
        Trim(int db,int profile){
            if(db< -24||db>6||db%3!=0)throw new IllegalArgumentException();
            oldProfile=swapProfile(profile);
            previous=swapTrim(Math.pow(10,db/20.0));
        }
        public void close(){swapProfile(oldProfile);swapTrim(previous);}
    }
    private static native long create();
    private static native void destroy(long handle);
    private static native short[] filter(long handle,short[] input);
    private static native short[] previewBlock(long handle,short[] samples,boolean smooth);
    // Run under the same Trim as the selected encoder. Include the FIR tail
    // without playing an entire extra packet of silence.
    static short[] preview(short[] raw,int choice,BooleanSupplier current){
        return preview(raw,choice,current,null);
    }
    static short[] preview(short[] raw,int choice,BooleanSupplier current,double[] peakOut){
        if(raw==null||raw.length==0||raw.length>320000||choice<1||choice>11)
            throw new IllegalArgumentException();
        int block=choice==3?960:choice==4||choice==5?640:320;
        short[] output=new short[(raw.length+1)/2+16];
        try(PcmFilter filter=new PcmFilter()){
            for(int pos=0;pos<output.length;pos+=block/2){
                if(!current.getAsBoolean())return null;
                short[] input=2*pos>=raw.length?new short[block]:Arrays.copyOfRange(raw,2*pos,2*pos+block);
                short[] pcm=block==320?filter.microphone(input):previewBlock(filter.handle,input,choice!=5);
                if(pcm==null||pcm.length!=block/2)throw new IllegalStateException("Microphone filter failed");
                System.arraycopy(pcm,0,output,pos,Math.min(pcm.length,output.length-pos));
            }
            if(peakOut!=null)peakOut[0]=Math.max(peakOut[0],peak(filter.handle));
        }
        return output;
    }
    private long handle=create();
    synchronized short[] microphone(short[] input){
        if(handle==0)throw new IllegalStateException("Microphone filter unavailable");
        if(input==null||input.length!=320)throw new IllegalArgumentException();
        short[] pcm=filter(handle,input);
        if(pcm==null||pcm.length!=160)throw new IllegalStateException("Microphone filter failed");
        return pcm;
    }
    public synchronized void close(){
        if(handle!=0){destroy(handle);handle=0;}
    }
    static short[] compare(short[] raw,G711 codec,BooleanSupplier current){
        if(raw==null||raw.length==0)throw new IllegalArgumentException();
        short[] output=new short[(raw.length+1)/2+16];
        try(PcmFilter filter=new PcmFilter()){
            for(int pos=0;pos<output.length;pos+=160){
                if(!current.getAsBoolean())return null;
                short[] input=2*pos>=raw.length?new short[320]:Arrays.copyOfRange(raw,2*pos,2*pos+320);
                byte[] data=codec.encode(filter.microphone(input));
                byte[] wire=pos==0?IaxFrame.full(1,2,0,0,0,IaxFrame.VOICE,codec.mask,data)
                    :IaxFrame.mini(1,pos/8,data);
                IaxFrame frame=IaxFrame.parse(wire,wire.length);
                short[] decoded=codec.decode(frame.data);
                System.arraycopy(decoded,0,output,pos,Math.min(160,output.length-pos));
            }
        }
        return output;
    }
}
