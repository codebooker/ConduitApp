package local.relay.voice;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Classic M17 reflector datagrams. All multibyte fields are in network order. */
final class M17 {
    static final int PORT=17000;
    private static final String DIGITS=" ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-/.";
    static final long ALL=0xffffffffffffL;
    static final long PARROT=0xee6b28000000L+address("PARROT");
    final boolean echo;
    final long client,destination;
    final char module;

    M17(String call,char suffix,String reflector,char module){this(call,suffix,reflector,module,false);}
    M17(String call,char suffix,String reflector,char module,boolean echo){
        this.echo=echo;
        if(call==null||!call.matches("(?=.*[A-Z])(?=.*[0-9])[A-Z0-9/]{3,8}")||suffix<'A'||suffix>'Z')
            throw new IllegalArgumentException("Check the station call sign and suffix");
        if(reflector==null||!reflector.matches("M17-[A-Z0-9]{3}")||module<'A'||module>'Z')
            throw new IllegalArgumentException("Check the M17 reflector and module");
        client=address((call+"        ").substring(0,8)+suffix);
        destination=address(reflector+" "+module);
        this.module=module;
    }
    static long address(String label){
        if(label==null||label.length()>9||label.isEmpty()||label.charAt(0)==' ')throw new IllegalArgumentException();
        long value=0;
        for(int i=label.length()-1;i>=0;i--){
            int digit=DIGITS.indexOf(label.charAt(i));
            if(digit<0)throw new IllegalArgumentException();
            value=value*40+digit;
        }
        return value;
    }
    static String label(long address){
        if(address<=0||address>0xee6b27ffffffL||address%40==0)return "";
        StringBuilder text=new StringBuilder(9);
        while(address!=0){
            text.append(DIGITS.charAt((int)(address%40)));
            address/=40;
        }
        return text.toString();
    }
    private static void put(byte[] b,int off,int size,long n){
        for(int i=off+size-1;i>=off;i--){b[i]=(byte)n;n>>>=8;}
    }
    private static long get(byte[] b,int off,int size){
        long n=0;
        for(int i=off;i<off+size;i++)n=n*256+(b[i]&255);
        return n;
    }
    static int crc(byte[] b,int len){
        int sum=65535;
        for(int i=0;i<len;i++){
            sum^=(b[i]&255)<<8;
            for(int bit=0;bit<8;bit++)sum=((sum<<1)^((sum&32768)==0?0:0x5935))&65535;
        }
        return sum;
    }
    private byte[] control(String magic,int len){
        byte[] b=Arrays.copyOf(magic.getBytes(StandardCharsets.US_ASCII),len);
        put(b,4,6,client);
        if(len==11)b[10]=(byte)module;
        return b;
    }
    byte[] connect(){return control("CONN",11);}
    byte[] pong(){return control("PONG",10);}
    byte[] disconnect(){return control("DISC",10);}
    static boolean is(byte[] b,int len,String magic,int expected){
        if(b==null||len!=expected||b.length<len||len<4)return false;
        for(int i=0;i<4;i++)if(b[i]!=magic.charAt(i))return false;
        return true;
    }
    byte[] voice(int stream,int sequence,boolean last,boolean high,byte[] speech){
        if(stream<0||stream>65535||sequence<0||sequence>32767||speech==null||speech.length!=(high?16:8))
            throw new IllegalArgumentException("Invalid M17 frame");
        byte[] b=new byte[54];
        b[0]='M';b[1]='1';b[2]='7';b[3]=' ';
        put(b,4,2,stream);put(b,6,6,echo?PARROT:destination);put(b,12,6,client);
        b[19]=(byte)(high?5:7);
        put(b,34,2,sequence|(last?32768:0));
        System.arraycopy(speech,0,b,36,speech.length);
        put(b,52,2,crc(b,52));
        return b;
    }
    static final class Frame {
        java.util.function.BooleanSupplier playbackGuard;
        // Audio age and route confirmation have different clocks after wake.
        long receivedAt=Long.MIN_VALUE,confirmationTime=Long.MIN_VALUE;
        final int stream,sequence;
        final boolean last,high;
        final long source;
        final String caller;
        final byte[] speech;
        Frame(byte[] b,long from,String name,boolean high){
            stream=(int)get(b,4,2);
            int fn=(int)get(b,34,2);
            sequence=fn&32767;last=fn>=32768;
            this.high=high;source=from;
            caller=name.length()==9&&name.charAt(7)==' '?name.substring(0,8).trim():name;
            speech=Arrays.copyOfRange(b,36,high?52:44);
        }
    }
    Frame parse(byte[] b,int len){
        if(!is(b,len,"M17 ",54)||get(b,52,2)!=crc(b,52))return null;
        long dst=get(b,6,6),src=get(b,12,6);
        if(echo){
            if(dst!=ALL||src!=client)return null;
        }else if((dst!=destination&&dst!=ALL)||src==client)return null;
        int type=(int)get(b,18,2);
        // Ignore CAN and metadata subtype. Never treat encrypted/data-only traffic as speech.
        if((type&0x1d)!=5)return null;
        String name=label(src);
        if(name.isEmpty())return null;
        return new Frame(b,src,name,(type&2)==0);
    }
}
