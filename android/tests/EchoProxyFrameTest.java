package local.relay.voice;

import java.net.*;
import java.io.*;
import java.util.Arrays;
import java.nio.charset.StandardCharsets;

public class EchoProxyFrameTest {
    static byte[] ascii(String text){return text.getBytes(StandardCharsets.US_ASCII);}
    static byte[] hex(String s){
        byte[] d=new byte[s.length()/2];
        for(int i=0;i<d.length;i++)d[i]=(byte)Integer.parseInt(s.substring(2*i,2*i+2),16);
        return d;
    }
    static class Interrupted extends InputStream{
        final byte[] bytes;
        int pos;
        boolean pause;
        Interrupted(byte[] bytes){this.bytes=bytes;}
        public int read()throws IOException{
            if(pause){pause=false;throw new SocketTimeoutException();}
            pause=true;
            return pos<bytes.length?bytes[pos++]&255:-1;
        }
        public int read(byte[] dst,int off,int len)throws IOException{
            int n=read();if(n<0)return -1;
            dst[off]=(byte)n;return 1;
        }
    }
    static void invalid(byte[] bytes){
        try{
            new EchoProxyFrame.Reader().read(new ByteArrayInputStream(bytes));
            throw new AssertionError();
        }catch(IOException expected){}
    }
    public static void main(String[] args)throws Exception{
        byte[] password=ascii("eXaMpLe");
        byte[] login=EchoProxyFrame.login("n0abc",password,ascii("12345678"));
        assert Arrays.equals(login,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
        assert Arrays.equals(password,ascii("eXaMpLe"));
        InetAddress peer=InetAddress.getByName("192.0.2.1");
        assert Arrays.equals(EchoProxyFrame.pack(1,peer,new byte[0]),hex("01c000020100000000"));
        byte[] body=new byte[257];Arrays.fill(body,(byte)60);
        byte[] frame=EchoProxyFrame.pack(6,peer,body);
        assert Arrays.equals(Arrays.copyOf(frame,9),hex("06c000020101010000"));
        for(int i=0;i<frame.length;i++)invalid(Arrays.copyOf(frame,i));
        for(String s:new String[]{"010000000000000000","040000000003000000010203","0500000000ffffffff","060000000000000000","0700000000020000000101","ff0000000000000000"})
            invalid(hex(s));
        ByteArrayOutputStream stream=new ByteArrayOutputStream();
        stream.write(frame);
        stream.write(EchoProxyFrame.pack(3,null,new byte[0]));
        stream.write(EchoProxyFrame.pack(7,null,new byte[]{2}));
        Interrupted input=new Interrupted(stream.toByteArray());
        EchoProxyFrame.Reader reader=new EchoProxyFrame.Reader();
        int count=0;
        for(int step=0;step<500&&count<3;step++){
            try{
                EchoProxyFrame f=reader.read(input);
                if(count==0)assert f.type==6&&f.address.equals(peer)&&Arrays.equals(f.payload,body);
                if(count==1)assert f.type==3&&f.payload.length==0;
                if(count==2)assert f.type==7&&f.payload[0]==2;
                count++;
            }catch(SocketTimeoutException retry){}
        }
        assert count==3;
        System.out.println("PASS EchoLink proxy challenge, byte order, coalesced records and timeout at every byte");
    }
}
