package local.relay.voice;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/** MMDVM P25 reflector records. One IMBE codeword every 20 ms. */
final class P25 {
    static final int END=0x80;
    final int source,group;
    private final String station;
    P25(String call,int source,int group){
        if(call==null||!call.matches("(?=.*[A-Z])(?=.*[0-9])[A-Z0-9/]{3,10}")||
            source<1||source>0xffffff||group<1||group>0xffff)
            throw new IllegalArgumentException("Check P25 station and talkgroup");
        this.source=source;this.group=group;
        station=String.format(Locale.ROOT,"%-10s",call);
    }
    static int parseId(String value){
        if(value==null||!value.matches("[1-9][0-9]{0,7}"))return 0;
        int n=Integer.parseInt(value);
        return n<0xffffff?n:0;
    }
    private byte[] command(int type){
        byte[] result=(" "+station).getBytes(StandardCharsets.US_ASCII);
        result[0]=(byte)type;return result;
    }
    byte[] poll(){return command(0xf0);}
    byte[] unlink(){return command(0xf1);}
    static byte[] end(){byte[] b=new byte[17];b[0]=(byte)END;return b;}
    private static final int[] LENGTH={22,14,17,17,17,17,17,17,16};
    private static final int[] OFFSET={10,1,5,5,5,5,5,5,4};
    private static final byte[] START={2,2,12,11,18,100,0,0,(byte)128};
    private static final int[] CONTROL={0,0,0,0,0,0xf09d6a,0x19d426,0xe0eb7b,0,
        0,0,0,0,0,0x800000,0xacb8a4,0x9bdc75,0};
    byte[] packet(int sequence,byte[] speech){
        if(sequence<0||speech==null||speech.length!=11)throw new IllegalArgumentException("Invalid IMBE block");
        int index=sequence%18,slot=index%9;
        byte[] b=new byte[LENGTH[slot]];
        b[0]=(byte)(0x62+index);
        if(slot==0)System.arraycopy(START,0,b,1,START.length);
        else if(slot==8)b[3]=2;
        else{
            if(slot!=1){
                int value=index==3?group:index==4?source:CONTROL[index];
                b[1]=(byte)(value>>>16);b[2]=(byte)(value>>>8);b[3]=(byte)value;
            }
            b[b.length-1]=2;
        }
        System.arraycopy(speech,0,b,OFFSET[slot],11);
        return b;
    }
    static final class Frame {
        java.util.function.BooleanSupplier playbackGuard;
        long receivedAt;
        final int type,field;
        final byte[] voice;
        Frame(int type,int field,byte[] voice){this.type=type;this.field=field;this.voice=voice;}
    }
    static Frame parse(byte[] b,int length){
        if(b==null||length<=0||length>b.length)return null;
        int type=b[0]&255;
        if(type==END)return length==17?new Frame(type,0,null):null;
        if(type<0x62||type>0x73)return null;
        int slot=(type-0x62)%9;
        if(length!=LENGTH[slot])return null;
        int field=slot>=2&&slot<=7?(b[1]&255)<<16|(b[2]&255)<<8|(b[3]&255):0;
        return new Frame(type,field,Arrays.copyOfRange(b,OFFSET[slot],OFFSET[slot]+11));
    }
}
