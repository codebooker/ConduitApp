package local.relay.voice;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** RFC 5456 full and mini frames for one non-trunked audio call. */
final class IaxFrame {
    java.util.function.BooleanSupplier playbackGuard;
    static final int VOICE=2,CONTROL=4,IAX=6,TEXT=7;
    static final int NEW=1,PING=2,PONG=3,ACK=4,HANGUP=5,REJECT=6,ACCEPT=7,
        AUTHREQ=8,AUTHREP=9,INVAL=10,LAGRQ=11,LAGRP=12,VNAK=18,QUELCH=28,UNQUELCH=29,CALLTOKEN=40;
    static final int CONTROL_HANGUP=1,ANSWER=4,BUSY=5,CONGESTION=8,KEY=12,UNKEY=13;
    static final int MAX=4096;
    static final byte[] EMPTY=new byte[0];
    final int source,destination,out,in,type,code;
    final long time;
    final boolean mini,retry;
    final byte[] data;
    private IaxFrame(int src,int dst,long ts,int o,int i,int type,int code,byte[] data,boolean mini,boolean retry){
        source=src;destination=dst;time=ts;out=o;in=i;this.type=type;this.code=code;
        this.data=data;this.mini=mini;this.retry=retry;
    }
    static IaxFrame parse(byte[] b,int length){
        if(b==null||length<4||length>MAX||length>b.length)return null;
        ByteBuffer buf=ByteBuffer.wrap(b,0,length);
        int number=buf.getShort()&65535,src=number&32767;
        if(src==0)return null;
        if(number==src){
            if(length==4)return null;
            return new IaxFrame(src,0,buf.getShort()&65535,0,0,VOICE,0,Arrays.copyOfRange(b,4,length),true,false);
        }
        if(length<12)return null;
        int dst=buf.getShort()&65535;
        long ts=buf.getInt()&0xffffffffL;
        int o=buf.get()&255,i=buf.get()&255,type=buf.get()&255,code=buf.get()&255;
        if(type==0)return null;
        // Asterisk sends CONTROL -1 after ANSWER to stop a local indication.
        // It still consumes a sequence number before the first voice frame.
        if(type==CONTROL&&code==255)code=-1;
        else if(code>=128){
            if((code&127)>30)return null;
            code=1<<(code&127);
        }
        return new IaxFrame(src,dst&32767,ts,o,i,type,code,Arrays.copyOfRange(b,12,length),false,dst>=32768);
    }
    static byte[] full(int src,int dst,long time,int out,int in,int type,int code,byte[] data){
        if(src<1||src>32767||dst<0||dst>32767||code<0||code>127||data.length>MAX-12)
            throw new IllegalArgumentException("Invalid IAX frame");
        return ByteBuffer.allocate(data.length+12).putShort((short)(src|32768)).putShort((short)dst)
            .putInt((int)time).put((byte)out).put((byte)in).put((byte)type).put((byte)code).put(data).array();
    }
    static byte[] mini(int src,long time,byte[] speech){
        if(src<1||src>32767||speech.length<1||speech.length>MAX-4)throw new IllegalArgumentException();
        return ByteBuffer.allocate(4+speech.length).putShort((short)src).putShort((short)time).put(speech).array();
    }
    boolean command(int cmd){return type==IAX&&code==cmd;}
    boolean terminal(){
        return command(REJECT)||command(HANGUP)||type==CONTROL&&
            (code==CONTROL_HANGUP||code==BUSY||code==CONGESTION);
    }
    // IANA IAX CAUSECODE is a single byte. Never present free-form node
    // text. A malformed optional cause does not invalidate a hangup.
    int cause(){
        if(!command(REJECT)&&!command(HANGUP))return -1;
        try{return number(0x2a,1);}catch(IOException malformed){return -1;}
    }
    static final class Elements {
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        Elements put(int tag,byte[] value){
            if(value.length>255||tag<1||tag>255)throw new IllegalArgumentException("Invalid IAX field");
            bytes.write(tag);bytes.write(value.length);bytes.write(value,0,value.length);return this;
        }
        Elements number(int tag,int value,int size){
            byte[] b=new byte[size];
            for(int i=size-1;i>=0;i--){b[i]=(byte)value;value>>>=8;}
            return put(tag,b);
        }
        Elements text(int tag,String s){return put(tag,s.getBytes(StandardCharsets.UTF_8));}
        byte[] bytes(){return bytes.toByteArray();}
    }
    byte[] field(int tag)throws IOException{
        byte[] result=null;
        for(int pos=0;pos<data.length;){
            if(pos+2>data.length)throw new IOException("Incomplete IAX field");
            int key=data[pos++]&255,size=data[pos++]&255;
            if(pos+size>data.length)throw new IOException("Truncated IAX field");
            if(key==tag){
                if(result!=null)throw new IOException("Duplicate IAX field");
                result=Arrays.copyOfRange(data,pos,pos+size);
            }
            pos+=size;
        }
        return result;
    }
    int number(int tag,int width)throws IOException{
        byte[] value=field(tag);
        if(value==null||value.length!=width)throw new IOException("Invalid IAX number");
        int n=0;
        for(byte b:value)n=n<<8|(b&255);
        return n;
    }
    IaxCodec negotiated()throws IOException{
        byte[] extended=field(56);
        int format=field(9)==null?0:number(9,4);
        if(extended!=null){
            if(extended.length!=9||extended[0]!=0)throw new IOException("Invalid IAX format");
            long mask=ByteBuffer.wrap(extended,1,8).getLong();
            if(mask<1||mask>Integer.MAX_VALUE||format!=0&&mask!=format)
                throw new IOException("Conflicting IAX format");
            format=(int)mask;
        }
        IaxCodec codec=IaxCodec.forMask(format);
        if(codec==null)throw new IOException("Unsupported IAX voice codec");
        return codec;
    }
}
