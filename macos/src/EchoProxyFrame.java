package local.relay.voice;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Arrays;

/** EchoLink proxy client wire format. TCP framing survives partial reads across timeouts. */
final class EchoProxyFrame {
    static final int OPEN=1, DATA=2, CLOSE=3, STATUS=4, AUDIO=5, CONTROL=6, SYSTEM=7;
    /** A complete but invalid greeting or an explicit proxy refusal. */
    static final class Refusal extends IOException {
        Refusal(String reason){super(reason);}
    }
    static final class Disconnected extends EOFException {
        Disconnected(){super("EchoLink proxy disconnected");}
    }
    final int type;
    final InetAddress address;
    final byte[] payload;
    private EchoProxyFrame(int type,InetAddress address,byte[] payload){
        this.type=type;this.address=address;this.payload=payload;
    }
    static byte[] login(String call,byte[] password,byte[] nonce)throws IOException{
        String id=EchoControl.station(call);
        if(id.isEmpty()||nonce.length!=8||password.length==0||password.length>255)
            throw new IOException("Invalid EchoLink proxy login");
        for(byte c:nonce)if(c<32||c>126)throw new Refusal("Invalid EchoLink proxy challenge");
        try{
            MessageDigest hash=MessageDigest.getInstance("MD5");
            for(byte c:password){
                if(c<32||c>126)throw new IOException("Unsupported EchoLink proxy password");
                hash.update((byte)(c>='a'&&c<='z'?c-32:c));
            }
            byte[] digest=hash.digest(nonce);
            try{return ByteBuffer.allocate(id.length()+17).put(id.getBytes(StandardCharsets.US_ASCII))
                .put((byte)10).put(digest).array();}
            finally{Arrays.fill(digest,(byte)0);}
        }catch(NoSuchAlgorithmException e){throw new IOException("EchoLink proxy unavailable",e);}
    }
    private static void check(int type,int count)throws IOException{
        boolean valid;
        switch(type){
            case OPEN:case CLOSE:valid=count==0;break;
            case STATUS:valid=count==4;break;
            case DATA:valid=count>0&&count<=65536;break;
            case AUDIO:case CONTROL:valid=count>0&&count<=65507;break;
            case SYSTEM:valid=count==1;break;
            default:valid=false;
        }
        if(!valid)throw new IOException("Invalid EchoLink proxy message");
    }
    static byte[] pack(int type,InetAddress peer,byte[] data)throws IOException{
        check(type,data.length);
        boolean remote=type==OPEN||type==AUDIO||type==CONTROL;
        if(remote?!(peer instanceof Inet4Address):peer!=null)throw new IOException("Invalid EchoLink proxy address");
        return ByteBuffer.allocate(9+data.length).order(ByteOrder.LITTLE_ENDIAN)
            .put((byte)type).put(remote?peer.getAddress():new byte[4]).putInt(data.length).put(data).array();
    }
    static final class Reader {
        private final byte[] header=new byte[9];
        private byte[] body;
        private int used;
        boolean partial(){return used!=0||body!=null;}
        private int type;
        private InetAddress address;
        private void fill(InputStream input,byte[] destination)throws IOException{
            while(used<destination.length){
                int n=input.read(destination,used,destination.length-used);
                if(n<=0)throw new Disconnected();
                used+=n;
            }
        }
        EchoProxyFrame read(InputStream input)throws IOException{
            if(body==null){
                fill(input,header);
                type=header[0]&255;
                int n=ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(5);
                check(type,n);
                if(type==OPEN)throw new IOException("Unexpected EchoLink proxy request");
                address=InetAddress.getByAddress(Arrays.copyOfRange(header,1,5));
                body=new byte[n];used=0;
            }
            fill(input,body);
            EchoProxyFrame result=new EchoProxyFrame(type,address,body);
            body=null;used=0;return result;
        }
    }
}
