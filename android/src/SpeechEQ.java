package local.relay.voice;

/** Shared by Android and both desktop clients. Bits 0–11 hold signed gains,
 * bit 12 is reserved for peak protection. Each 6-bit frequency code above
 * that is a one-based step, with zero retaining the original center. */
final class SpeechEQ {
    static final int SETTINGS = 0x7fffefff;
    static final int[] FIRST = {100,500,1600};
    static final int[] STEP = {25,50,50};
    static final int[] LAST = {24,32,40};
    static final int[] DEFAULT = {8,12,20};
    static int index(int profile,int band){
        int i=((profile >>> (13+6*band))&63)-1;
        return i<0 || i>LAST[band] ? DEFAULT[band] : i;
    }
    static int withIndex(int profile,int band,int index){
        int shift=13+6*band;
        int code=index<0 || index>LAST[band] || index==DEFAULT[band] ? 0 : index+1;
        return (profile & ~(63<<shift)) | (code<<shift);
    }
    static String label(int band,int index){
        return (FIRST[band]+STEP[band]*index)+" Hz";
    }
}
