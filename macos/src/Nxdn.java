package local.relay.voice;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** NXDN48 group voice on MMDVM reflectors. Two pairs of raw 49-bit words per 80 ms. */
final class Nxdn {
    private static final java.util.regex.Pattern ID_FORMAT=java.util.regex.Pattern.compile("[0-9]{1,5}");
    final int id,group;
    private final byte[] poll;
    static int radioId(String value){
        if(value==null||!ID_FORMAT.matcher(value).matches())return 0;
        int n=Integer.parseInt(value);
        return n<65535?n:0;
    }
    Nxdn(String call,int id,int group){
        if(!call.matches("[A-Z0-9]{3,10}")||id<0||id>=65535||group<=0||group>65535)
            throw new IllegalArgumentException("Check NXDN station and group");
        this.id=id;this.group=group;
        poll=("NXDNP"+(call+"          ").substring(0,10)+"  ").getBytes(StandardCharsets.US_ASCII);
        put(poll,15,group);
    }
    private static void put(byte[] b,int i,int n){b[i]=(byte)(n>>>8);b[i+1]=(byte)n;}
    static int number(byte[] b,int i){return (b[i]&255)*256+(b[i+1]&255);}
    byte[] poll(){return poll.clone();}
    byte[] unlink(){byte[] u=poll();u[4]='U';return u;}
    boolean accepts(byte[] b,int len,boolean ack){
        if(len!=(ack?17:43)||len>b.length||b[4]!=(ack?'P':'D'))return false;
        for(int i=0;i<4;i++)if(b[i]!=poll[i])return false;
        if(number(b,ack?15:7)!=group)return false;
        if(ack)return true;
        int from=number(b,5);
        return from>0&&from<65535&&from!=id&&(b[9]&3)==1;
    }
    private static int bit(byte[] a,int pos){return (a[pos/8]>>>(7-pos%8))&1;}
    private static void mark(byte[] a,int pos){a[pos/8]|=(byte)(128>>>(pos%8));}
    private static int offset(int index){return 120+index+(index>=98?14:0);}
    private static int controlCrc(byte[] b){
        int crc=63;
        for(int i=88;i<114;i++)crc=((crc<<1)^((bit(b,i)^(crc>>5))!=0?39:0))&63;
        return crc;
    }
    // This protects the short control cycle, not the AMBE voice data.
    static int controlPhase(byte[] b){
        return (b[14]&63)==controlCrc(b)?3-((b[11]&255)>>>6):-1;
    }
    static byte[] words(byte[] data){
        byte[] bits=new byte[196];
        for(int i=0;i<bits.length;i++)bits[i]=(byte)bit(data,offset(i));
        return bits;
    }
    // SACCH contains a two-bit countdown, six-bit RAN, 18 signalling bits and CRC-6.
    byte[] packet(boolean end,int phase,byte[] bits){
        if(id==0)throw new IllegalStateException("Set an NXDN ID first");
        if(bits!=null&&(end||bits.length!=196))throw new IllegalArgumentException();
        byte[] b=new byte[43],control=new byte[14];
        System.arraycopy(poll,0,b,0,4);b[4]='D';put(b,5,id);put(b,7,group);
        control[0]=(byte)(end?8:1);control[2]=32;put(control,3,id);put(control,5,group);
        if(bits==null){
            b[9]=(byte)(end?9:5);b[10]=(byte)0x81;b[11]=1;b[12]=16;
            for(int pos:new int[]{15,29})System.arraycopy(control,0,b,pos,14);
        }else{
            b[9]=1;b[10]=(byte)0xac;b[11]=(byte)(1|((3-(phase&3))<<6));
            for(int i=0;i<18;i++)if(bit(control,18*(phase&3)+i)!=0)mark(b,96+i);
            for(int i=0;i<196;i++){
                if(bits[i]==1)mark(b,offset(i));
                else if(bits[i]!=0)throw new IllegalArgumentException();
            }
        }
        b[14]|=(byte)controlCrc(b);
        return b;
    }
}
