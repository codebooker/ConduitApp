package local.relay.voice;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/** Classic reflector UDP framing for System Fusion V/D mode 2 (DN).
 * Five 20 ms, 49-bit AMBE+2 blocks per 100 ms network packet.
 * All bit offsets use MSB first order. FCS is a different envelope.
 */
final class Ysf {
    static final int HEADER=0,VOICE=1,END=2;
    private static final byte[] SYNC={(byte)0xd4,0x71,(byte)0xc9,0x63,0x4d};
    private static final int[] MASK={0x93,0xd7,0x51,0x21,0x9c,0x2f,0x6c,0xd0,0xef,0x0f,
                                    0xf8,0x3d,0xf1,0x73,0x20,0x94,0xed,0x1e,0x7c,0xd8};
    private final String station;
    private final boolean echo;
    Ysf(String call){this(call,false);}
    Ysf(String call,boolean echo){
        this.echo=echo;
        if(call==null||!call.matches("(?=.*[A-Z])(?=.*[0-9])[A-Z0-9/]{3,10}"))
            throw new IllegalArgumentException("Check YSF call sign");
        station=String.format(Locale.ROOT,"%-10s",call);
    }
    private static byte[] ascii(String text){return text.getBytes(StandardCharsets.US_ASCII);}
    byte[] poll(){return ascii("YSFP"+station);}
    byte[] unlink(){return ascii("YSFU"+station);}
    private static int bit(byte[] bytes,int i){return bytes[i>>>3]>>>(7-(i&7))&1;}
    private static void set(byte[] bytes,int i,int value){
        if(value!=0)bytes[i>>>3]|=0x80>>>(i&7);
    }
    private static int crc(byte[] b,int size){
        int reg=0;
        for(int i=0;i<size;i++){
            reg^=(b[i]&255)<<8;
            for(int j=0;j<8;j++)reg=(reg<<1)^((reg&0x8000)!=0?0x1021:0);
        }
        return ~reg&65535;
    }
    private static void checksum(byte[] b){
        int n=b.length-2,c=crc(b,n);
        b[n]=(byte)(c>>8);b[n+1]=(byte)c;
    }
    private static int golay(int message){
        int remainder=message<<11;
        for(int pos=22;pos>=11;pos--)
            if((remainder&(1<<pos))!=0)remainder^=0xc75<<(pos-11);
        int word=message<<11|remainder;
        return (word<<1)|(Integer.bitCount(word)&1);
    }
    private static final int[] WORDS=new int[4096];
    static{for(int i=0;i<WORDS.length;i++)WORDS[i]=golay(i);}
    private static int correct(int word){
        int guess=word>>>12;
        if(Integer.bitCount(WORDS[guess]^word)<=3)return guess;
        for(int i=0;i<WORDS.length;i++)if(Integer.bitCount(WORDS[i]^word)<=3)return i;
        return -1;
    }
    private static int parityPair(int reg){
        return ((Integer.bitCount(reg&25)&1)<<1)|(Integer.bitCount(reg&23)&1);
    }
    // Interleave pairs down 20 rows. Four trailing zeroes terminate the trellis.
    private static byte[] protect(byte[] bytes){
        int steps=bytes.length*8+4,columns=steps/20,reg=0;
        byte[] out=new byte[steps/4];
        for(int i=0;i<steps;i++){
            reg=(reg<<1)|(i<steps-4?bit(bytes,i):0);
            int pair=parityPair(reg),pos=40*(i%columns)+2*(i/columns);
            set(out,pos,pair>>>1);set(out,pos+1,pair&1);
        }
        return out;
    }
    private static byte[] fich(int type,int index){
        byte[] b={(byte)(type<<6|32),(byte)(index<<3|6),2,0,0,0};
        checksum(b);
        byte[] encoded=new byte[12];
        for(int i=0;i<4;i++){
            int value=0;
            for(int j=0;j<12;j++)value=value<<1|bit(b,12*i+j);
            int word=WORDS[value];
            for(int j=0;j<3;j++)encoded[3*i+j]=(byte)(word>>>(16-8*j));
        }
        return protect(encoded);
    }
    // Hard-decision Viterbi, 16 states. Trace back from the known all-zero tail.
    static byte[] decodeFich(byte[] packet){
        if(packet==null||packet.length!=155)return null;
        int[] cost=new int[16],next=new int[16],paths=new int[100];
        Arrays.fill(cost,999);cost[0]=0;
        for(int i=0;i<100;i++){
            int offset=320+40*(i%5)+2*(i/5);
            int pair=bit(packet,offset)*2+bit(packet,offset+1);
            for(int state=0;state<16;state++){
                int a=cost[state>>>1]+Integer.bitCount(pair^parityPair(state));
                int b=cost[(state>>>1)+8]+Integer.bitCount(pair^parityPair(state+16));
                if(b<a)paths[i]|=1<<state;
                next[state]=Math.min(a,b);
            }
            int[] swap=cost;cost=next;next=swap;
        }
        byte[] coded=new byte[12],raw=new byte[6];
        int state=0;
        for(int i=99;i>=0;i--){
            if(i<96)set(coded,i,state&1);
            state=(state>>>1)|(((paths[i]>>>state)&1)<<3);
        }
        for(int i=0;i<4;i++){
            int word=0;
            for(int j=0;j<3;j++)word=word<<8|(coded[3*i+j]&255);
            int value=correct(word);
            if(value<0)return null;
            for(int j=0;j<12;j++)set(raw,12*i+j,value>>>(11-j)&1);
        }
        return crc(raw,4)==((raw[4]&255)<<8|(raw[5]&255))?raw:null;
    }
    private static void data(byte[] packet,int offset,String text){
        byte[] bytes=Arrays.copyOf(ascii(text),text.length()+2);
        for(int i=0;i<text.length();i++)bytes[i]^=MASK[i];
        checksum(bytes);
        byte[] coded=protect(bytes);
        int width=coded.length/5;
        for(int i=0;i<5;i++)System.arraycopy(coded,i*width,packet,65+18*i+offset,width);
    }
    private static int mask(int i){return MASK[i/8]>>>(7-i%8)&1;}
    private static int position(int block,int i){return (70+18*block)*8+4*(i%26)+i/26;}
    private static void pack(byte[] packet,byte[] voice){
        for(int block=0;block<5;block++)for(int i=0;i<104;i++){
            int value=i==103?0:voice[49*block+(i<81?i/3:i-54)];
            if((value&~1)!=0)throw new IllegalArgumentException("Invalid YSF speech bit");
            set(packet,position(block,i),value^mask(i));
        }
    }
    private static byte[] unpack(byte[] packet){
        byte[] voice=new byte[245];
        for(int block=0;block<5;block++)for(int j=0;j<49;j++){
            int p=j<27?3*j:54+j;
            int votes=0;
            for(int k=p;k<p+(j<27?3:1);k++)votes+=bit(packet,position(block,k))^mask(k);
            voice[49*block+j]=(byte)(votes>=(j<27?2:1)?1:0);
        }
        return voice;
    }
    byte[] packet(int type,int sequence,byte[] voice){
        if(type<HEADER||type>END||sequence<0||type==HEADER&&sequence!=0||
            type!=HEADER&&sequence==0||(type==VOICE?voice==null||voice.length!=245:voice!=null))
            throw new IllegalArgumentException("Invalid YSF frame");
        byte[] out=Arrays.copyOf(ascii("YSFD"+station+station+"ALL       "),155);
        out[34]=(byte)(sequence<<1|(type==END?1:0));
        System.arraycopy(SYNC,0,out,35,5);
        int index=type==VOICE?(sequence-1)%7:0;
        System.arraycopy(fich(type,index),0,out,40,25);
        if(type==VOICE){
            data(out,0,index==0?"**********":index<=3?station:"          ");
            pack(out,voice);
        }else{
            data(out,0,"**********"+station);
            data(out,9,station+station);
        }
        return out;
    }
    static final class Frame {
        java.util.function.BooleanSupplier playbackGuard;
        // Audio age and route confirmation have different clocks after wake.
        long receivedAt=Long.MIN_VALUE,confirmationTime=Long.MIN_VALUE;
        final int type,sequence;
        final String caller;
        final byte[] voice;
        Frame(int type,int seq,String source,byte[] speech){
            this.type=type;sequence=seq;caller=source;voice=speech;
        }
    }
    Frame parse(byte[] b,int length){
        if(length!=155||b==null||b.length<length||b[0]!='Y'||b[1]!='S'||b[2]!='F'||b[3]!='D')return null;
        for(int i=0;i<5;i++)if(b[35+i]!=SYNC[i])return null;
        for(int i=14;i<24;i++)if(b[i]<32||b[i]>126)return null;
        String caller=new String(b,14,10,StandardCharsets.US_ASCII).trim();
        if(!echo&&caller.equals(station.trim())||!caller.matches("[A-Z0-9][A-Z0-9/ -]{1,9}"))return null;
        byte[] control=decodeFich(b.length==155?b:Arrays.copyOf(b,155));
        if(control==null||(control[2]&3)!=2)return null;
        int type=(control[0]&255)>>>6;
        if(type==3||((b[34]&1)!=0)!=(type==END))return null;
        return new Frame(type,(b[34]&255)>>>1,caller,type==VOICE?unpack(b):null);
    }
}
