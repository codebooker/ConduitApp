package local.relay.voice;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import org.json.JSONObject;
import static local.relay.voice.WindowsRelease.*;

public final class WindowsReleaseTest {
    interface Check {void run()throws Exception;}
    static void reject(Check action)throws Exception{
        try{action.run();}catch(IOException|GeneralSecurityException rejected){return;}
        throw new AssertionError("Accepted invalid update");
    }
    static byte[] sign(byte[] bytes,PrivateKey key)throws Exception{
        Signature signer=Signature.getInstance("SHA256withRSA");
        signer.initSign(key);signer.update(bytes);return signer.sign();
    }
    public static void main(String[] args)throws Exception{
        if(!WindowsReleaseTest.class.desiredAssertionStatus())throw new AssertionError();
        Path temp=Path.of(args[0]),dist=Path.of(args[1]);
        byte[] bytes=Files.readAllBytes(temp.resolve("release.json")),sig=Files.readAllBytes(temp.resolve("release.sig"));
        var key=(RSAPublicKey)KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Files.readAllBytes(temp.resolve("test.der"))));
        var release=verify(bytes,sig,key);
        assert release.version.toString().equals(args[2])&&release.notes.equals("Test only · 受信");
        for(var kind:Kind.values()){
            var file=release.updateFor("0.1.24",kind);
            file.verify(dist.resolve(file.name()));
            assert release.updateFor(args[2],kind)==null&&release.updateFor("255.255.65535",kind)==null;
            reject(()->file.verify(dist.resolve(kind==Kind.ZIP?"Conduit-Windows-x64.msi":"Conduit-Windows-x64.zip")));
            Path changed=Files.copy(dist.resolve(file.name()),temp.resolve(file.name()));
            try(var io=new RandomAccessFile(changed.toFile(),"rw")){
                int b=io.read();io.seek(0);io.write(b^1);
                reject(()->file.verify(changed));
                io.setLength(file.bytes()-1);
                reject(()->file.verify(changed));
            }finally{Files.delete(changed);}
        }
        assert Version.parse("1.10.0").compareTo(Version.parse("1.9.100"))>0;
        for(String bad:new String[]{"1","1.0","01.0.0","1.0.0.0","256.0.1","0.256.0","1.0.65536","1.2.-1"})
            reject(()->Version.parse(bad));
        var generator=KeyPairGenerator.getInstance("RSA");generator.initialize(2048);
        var other=generator.generateKeyPair();
        reject(()->verify(bytes,sig,(RSAPublicKey)other.getPublic()));
        byte[] altered=bytes.clone();altered[1]^=1;
        reject(()->verify(altered,sig,key));
        for(String field:new String[]{"platform","product","schema","name","bytes","sha256","msi"}){
            var json=new JSONObject(new String(bytes,java.nio.charset.StandardCharsets.UTF_8));
            var packages=json.getJSONObject("packages");
            if(field.equals("msi"))packages.remove(field);
            else if(json.has(field))json.put(field,"invalid");
            else packages.getJSONObject("zip").put(field,"invalid");
            byte[] bad=json.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var signature=sign(bad,other.getPrivate());
            reject(()->verify(bad,signature,(RSAPublicKey)other.getPublic()));
        }
        System.out.println("PASS signed Windows "+args[2]+" ZIP and MSI, Unicode notes, version ordering, downgrade, wrong key, metadata, swapped, modified and incomplete files");
    }
}
