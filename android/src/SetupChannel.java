package local.relay.voice;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.*;
import java.util.*;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Separate, one-use, QR-host-pinned channel for station migration. */
final class SetupChannel {
    static final class Scan {
        final LocalExchange.Ticket ticket;
        final String call;
        final SetupChannel channel;
        Scan(String code,boolean toWindows)throws Exception{
            if(code.length()>200)throw new IOException();
            String[] fields=code.split(":",-1);
            if(fields.length!=6||!fields[0].equals(toWindows?"CONDUIT3":"CONDUIT2")||
               !fields[4].matches("[A-Za-z0-9_-]{43}")||
               !fields[5].matches("(?=.*[0-9])(?=.*[A-Z])[A-Z0-9]{3,7}"))throw new IOException();
            ticket=LocalExchange.Ticket.parse("CONDUIT1:"+fields[1]+":"+fields[2]+":"+fields[3]);
            call=fields[5];
            channel=new SetupChannel(Base64.getUrlDecoder().decode(fields[4]));
            if(!channel.fingerprint().equals(fields[4]))throw new IOException();
        }
    }
    static byte[] windowsPacket(byte[] body)throws IOException{
        if(body.length==0||body.length>LocalExchange.LIMIT-6)throw new IOException();
        // Setup-only transfers use an empty login list, including for older Windows builds.
        return ByteBuffer.allocate(body.length+6).putInt(body.length).put(body).putShort((short)0).array();
    }
    interface Approve { void compare(String digits)throws Exception; }
    interface Export { byte[] afterApproval()throws Exception; }
    private final KeyPair pair;
    private final byte[] pin;
    private boolean used;
    SetupChannel(byte[] expected)throws Exception{
        KeyPairGenerator g=KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        pair=g.generateKeyPair();
        pin=expected==null?hash(pair.getPublic().getEncoded()):expected.clone();
    }
    String fingerprint(){return Base64.getUrlEncoder().withoutPadding().encodeToString(pin);}
    private static byte[] hash(byte[] bytes)throws Exception{
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }
    private static byte[] mac(byte[] key,byte[]... fields)throws Exception{
        Mac h=Mac.getInstance("HmacSHA256");
        h.init(new SecretKeySpec(key,"HmacSHA256"));
        for(byte[] f:fields)h.update(f);
        return h.doFinal();
    }
    private static byte[] label(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    synchronized byte[] move(Socket socket,boolean host,byte[] salt,String call,Approve verify,Export export)throws Exception{
        return move(socket,host,host,salt,call,verify,export);
    }
    // CONDUIT3 pins the receiving Windows host. The phone connects and sends.
    synchronized byte[] move(Socket socket,boolean host,boolean sender,byte[] salt,String call,Approve verify,Export export)throws Exception{
        if(used||salt.length!=32||!Contact.valid(call))throw new IOException();
        used=true;
        socket.setSoTimeout(10000);
        DataOutputStream out=new DataOutputStream(socket.getOutputStream());
        DataInputStream in=new DataInputStream(socket.getInputStream());
        byte[] mine=pair.getPublic().getEncoded();
        out.writeShort(mine.length);out.write(mine);out.flush();
        int size=in.readUnsignedShort();
        if(size!=mine.length||size>128)throw new IOException();
        byte[] other=new byte[size];in.readFully(other);
        byte[] server=host?mine:other,client=host?other:mine;
        if(!MessageDigest.isEqual(hash(server),pin)||MessageDigest.isEqual(mine,other))throw new GeneralSecurityException();
        ECPublicKey remote=(ECPublicKey)KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(other));
        ECParameterSpec a=remote.getParams(),b=((ECPublicKey)pair.getPublic()).getParams();
        if(!a.getCurve().equals(b.getCurve())||!a.getOrder().equals(b.getOrder())||
           !a.getGenerator().equals(b.getGenerator())||a.getCofactor()!=b.getCofactor())throw new GeneralSecurityException();
        KeyAgreement agreement=KeyAgreement.getInstance("ECDH");
        agreement.init(pair.getPrivate());agreement.doPhase(remote,true);
        byte[] shared=agreement.generateSecret(),prk=null,key=null,data=null;
        try{
            // HKDF-SHA256, independent domains for proof, human comparison and payload.
            prk=mac(salt,shared);
            byte[] context=label((sender==host?"Conduit2/":"Conduit3/")+call+"/"),one={1};
            byte[] proof=mac(prk,context,server,client,label(sender?"sender":"receiver"),one);
            out.write(proof);out.flush();in.readFully(proof);
            if(!MessageDigest.isEqual(proof,mac(prk,context,server,client,label(sender?"receiver":"sender"),one)))
                throw new GeneralSecurityException();
            key=mac(prk,context,server,client,label("payload"),one);
            int number=ByteBuffer.wrap(mac(prk,context,server,client,label("compare"),one)).getInt()&0x7fffffff;
            verify.compare(String.format(Locale.ROOT,"%06d",number%1000000));
            if(Thread.currentThread().isInterrupted()||socket.isClosed())throw new InterruptedIOException();
            data=sender?export.afterApproval():new byte[0];
            return LocalExchange.exchange(socket,sender,key,data,call,true);
        }finally{
            Arrays.fill(shared,(byte)0);
            if(prk!=null)Arrays.fill(prk,(byte)0);
            if(key!=null)Arrays.fill(key,(byte)0);
            if(data!=null)Arrays.fill(data,(byte)0);
        }
    }
}
