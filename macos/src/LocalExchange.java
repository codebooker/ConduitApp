package local.relay.voice;

import java.io.*;
import java.net.*;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.*;

/** One foreground exchange. The QR secret never crosses the socket. */
final class LocalExchange implements Closeable {
    static final int LIMIT=4*1024*1024;
    private static final SecureRandom random=new SecureRandom();
    static byte[] nonce(int n){byte[] b=new byte[n];random.nextBytes(b);return b;}
    static final class Ticket {
        final InetAddress address;
        final int port;
        final byte[] secret;
        Ticket(InetAddress a,int p,byte[] key){
            if(!(a instanceof Inet4Address)||!a.isSiteLocalAddress()||p<1024||p>65535||key.length!=32)
                throw new IllegalArgumentException();
            address=a;port=p;secret=key;
        }
        String code(){
            return "CONDUIT1:"+address.getHostAddress()+":"+port+":"+Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        }
        static Ticket parse(String code)throws IOException{
            if(!code.matches("CONDUIT1:([0-9]{1,3}\\.){3}[0-9]{1,3}:[0-9]{4,5}:[A-Za-z0-9_-]{43}"))throw new IOException();
            String[] fields=code.split(":");
            byte[] ip=new byte[4];int i=0;
            for(String octet:fields[1].split("\\."))ip[i++]=(byte)Integer.parseInt(octet);
            Ticket t=new Ticket(InetAddress.getByAddress(ip),Integer.parseInt(fields[2]),Base64.getUrlDecoder().decode(fields[3]));
            if(!t.code().equals(code))throw new IOException();
            return t;
        }
    }
    private ServerSocket listener;
    private Socket peer;
    private boolean closed;
    synchronized Ticket listen(InetAddress ip)throws IOException{
        if(closed)throw new IOException();
        listener=new ServerSocket(0,1,ip);
        listener.setSoTimeout(120000);
        return new Ticket(ip,listener.getLocalPort(),nonce(32));
    }
    synchronized void track(Socket s)throws IOException{
        if(closed){s.close();throw new IOException();}
        peer=s;
    }
    public synchronized void close(){
        closed=true;
        try{if(listener!=null)listener.close();}catch(IOException ignored){}
        try{if(peer!=null)peer.close();}catch(IOException ignored){}
    }
    Socket acceptPeer()throws IOException{
        Socket s=listener.accept();
        track(s);listener.close();return s;
    }
    byte[] accept(Ticket ticket,byte[] data,String call)throws Exception{
        try(Socket s=listener.accept()){
            track(s);listener.close();
            return exchange(s,true,ticket.secret,data,call);
        }
    }
    byte[] join(Socket s,Ticket ticket,byte[] data,String call)throws Exception{
        track(s);
        s.connect(new InetSocketAddress(ticket.address,ticket.port),5000);
        return exchange(s,false,ticket.secret,data,call);
    }
    // Bind each message to both fresh challenges, direction and operator.
    // The client proves possession before the host sends its logbook.
    static byte[] exchange(Socket s,boolean host,byte[] key,byte[] data,String call)throws Exception{
        return exchange(s,host,key,data,call,false);
    }
    static byte[] exchange(Socket s,boolean host,byte[] key,byte[] data,String call,boolean oneWay)throws Exception{
        if(data.length>LIMIT||!Contact.valid(call))throw new IOException();
        s.setSoTimeout(oneWay?90000:10000);
        DataInputStream in=new DataInputStream(new BufferedInputStream(s.getInputStream()));
        DataOutputStream out=new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
        byte[] ours=nonce(32),theirs=new byte[32];
        out.write(ours);out.flush();in.readFully(theirs);
        byte[] received=null;
        for(int step=0;step<3;step++){
            boolean send=host==(step==1);
            int max=step==0||oneWay&&step==2?0:LIMIT;
            byte[] iv=nonce(12);
            if(!send)in.readFully(iv);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(send?Cipher.ENCRYPT_MODE:Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));
            cipher.updateAAD(("Conduit1/"+step+"/"+call).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            cipher.updateAAD(host?ours:theirs);cipher.updateAAD(host?theirs:ours);
            if(send){
                byte[] encrypted=cipher.doFinal(step==0?new byte[0]:data);
                out.write(iv);out.writeInt(encrypted.length);out.write(encrypted);out.flush();
            }else{
                int n=in.readInt();
                if(n<16||n>max+16)throw new IOException();
                byte[] encrypted=new byte[n];in.readFully(encrypted);
                received=cipher.doFinal(encrypted);
            }
        }
        return received;
    }
}
