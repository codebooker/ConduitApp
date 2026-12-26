package local.relay.voice;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/** EchoLink compound control messages. Never interpret a prefix of a broken datagram. */
final class EchoControl {
    private static final int RR=201, SDES=202, BYE=203;
    final boolean bye;
    final String call;
    private EchoControl(String call,boolean bye){this.call=call;this.bye=bye;}

    static String station(String raw){
        if(raw==null||raw.length()>15)return "";
        String value=raw.trim().toUpperCase(Locale.US);
        return value.matches("[A-Z0-9][A-Z0-9/]{1,11}(-[LR])?|\\*[A-Z0-9_-]{1,13}\\*")?value:"";
    }
    private static ByteBuffer header(int type){
        return ByteBuffer.allocate(512).put((byte)192).put((byte)RR).putShort((short)1).putInt(0)
            .put((byte)193).put((byte)type).putShort((short)0).putInt(0);
    }
    private static void text(ByteBuffer b,String s){
        byte[] bytes=s.getBytes(StandardCharsets.US_ASCII);
        b.put((byte)bytes.length).put(bytes);
    }
    private static byte[] finish(ByteBuffer b){
        while((b.position()&3)!=0)b.put((byte)0);
        b.putShort(10,(short)((b.position()-12)/4));
        return Arrays.copyOf(b.array(),b.position());
    }
    static byte[] hello(String call,String name){
        String id=station(call);
        if(id.isEmpty()||name==null||!name.matches("[ -~]{0,80}"))throw new IllegalArgumentException();
        ByteBuffer b=header(SDES);
        text(b.put((byte)1),"CALLSIGN");
        text(b.put((byte)2),String.format(Locale.US,"%-15s%s",id,name));
        text(b.put((byte)3),"CALLSIGN");
        text(b.put((byte)4),"08:30");
        b.putShort((short)0);
        return finish(b);
    }
    static byte[] goodbye(){
        ByteBuffer b=header(BYE);
        text(b,"jan2002");
        return finish(b);
    }
    private static int word(byte[] d,int p){return (d[p]&255)*256+(d[p+1]&255);}
    static EchoControl parse(byte[] d,int length){
        if(d==null||length<16||length>d.length||length>4096||(length&3)!=0)return null;
        String call=null;
        boolean bye=false;
        for(int p=0;p<length;){
            int flags=d[p]&255,type=d[p+1]&255,count=flags&31,version=flags>>>6;
            int next=p+4*(1+word(d,p+2)),end=next;
            if(next>length||(version!=3&&version!=1))return null;
            if((flags&32)!=0){
                int pad=d[next-1]&255;
                if(p==0||next!=length||pad==0||pad>next-p-4)return null;
                end-=pad;
            }
            if(p==0){
                if(type!=RR&&type!=200)return null;
                if(end<(type==RR?8:28)+24*count)return null;
            }else if(type==SDES){
                if(count!=1||end<p+9||call!=null)return null;
                int i=p+8;
                while(i<end&&d[i]!=0){
                    if(i+2>end)return null;
                    int item=d[i++]&255,n=d[i++]&255;
                    if(i+n>end)return null;
                    if(item==2){
                        if(call!=null)return null;
                        int stop=i;
                        while(stop<i+n&&(d[stop]&255)>32)stop++;
                        call=station(new String(d,i,stop-i,StandardCharsets.US_ASCII));
                        if(call.isEmpty())return null;
                    }
                    i+=n;
                }
                if(call==null||i==end)return null;
                while(i<end)if(d[i++]!=0)return null;
            }else if(type==BYE){
                int reason=p+4+4*count;
                if(bye||count==0||reason>end)return null;
                if(reason<end){
                    int after=reason+1+(d[reason]&255);
                    if(after>end||end-after>3)return null;
                    while(after<end)if(d[after++]!=0)return null;
                }
                bye=true;
            }else if(type!=204||end<p+12)return null;
            p=next;
        }
        return call==null&&!bye?null:new EchoControl(call,bye);
    }
}
