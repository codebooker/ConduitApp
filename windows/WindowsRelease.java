package local.relay.voice;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.util.HexFormat;
import java.util.Set;
import org.json.*;

/** Trust must come from the installed application, never from the download. */
final class WindowsRelease {
    enum Kind { ZIP, MSI }
    record Version(int major,int minor,int patch) implements Comparable<Version>{
        static Version parse(String value)throws IOException{
            if(!value.matches("(0|[1-9][0-9]{0,2})[.](0|[1-9][0-9]{0,2})[.](0|[1-9][0-9]{0,4})"))
                throw new IOException("Invalid Windows version");
            String[] fields=value.split("[.]");
            var v=new Version(Integer.parseInt(fields[0]),Integer.parseInt(fields[1]),Integer.parseInt(fields[2]));
            if(v.major>255||v.minor>255||v.patch>65535)throw new IOException("Version outside Windows Installer range");
            return v;
        }
        public int compareTo(Version v){
            if(major!=v.major)return Integer.compare(major,v.major);
            if(minor!=v.minor)return Integer.compare(minor,v.minor);
            return Integer.compare(patch,v.patch);
        }
        public String toString(){return major+"."+minor+"."+patch;}
    }
    record Package(String name,long bytes,String sha256){
        void verify(Path file)throws IOException,GeneralSecurityException{
            if(!file.getFileName().toString().equals(name))throw new IOException("Unexpected update filename");
            verifyContent(file);
        }
        void verifyContent(Path file)throws IOException,GeneralSecurityException{
            if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)
                ||Files.size(file)!=bytes)throw new IOException("Wrong update file or size");
            var digest=MessageDigest.getInstance("SHA-256");
            try(var in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){
                byte[] block=new byte[65536];
                long count=0;
                for(int n;(n=in.read(block))!=-1;){
                    if((count+=n)>bytes)throw new IOException("Oversized update");
                    digest.update(block,0,n);
                }
                if(count!=bytes||!sha256.equalsIgnoreCase(HexFormat.of().formatHex(digest.digest())))
                    throw new IOException("Update file did not match its signed digest");
            }
        }
    }
    final Version version;
    final String notes;
    private final Package zip,msi;
    private WindowsRelease(JSONObject record)throws IOException{
        if(!record.keySet().equals(Set.of("schema","product","platform","version","notes","packages"))||
           !Integer.valueOf(1).equals(record.get("schema"))||!"Conduit".equals(record.getString("product"))||
           !"windows-x64".equals(record.getString("platform")))throw new IOException("Incompatible Windows release");
        version=Version.parse(record.getString("version"));
        notes=record.getString("notes");
        if(notes.isBlank()||notes.length()>4096)throw new IOException("Invalid release notes");
        var packages=record.getJSONObject("packages");
        if(!packages.keySet().equals(Set.of("zip","msi")))throw new IOException("Missing Windows package");
        zip=readPackage(packages,"zip");msi=readPackage(packages,"msi");
    }
    private static Package readPackage(JSONObject packages,String type)throws IOException{
        var record=packages.getJSONObject(type);
        String name=record.getString("name"),hash=record.getString("sha256");
        if(!record.keySet().equals(Set.of("name","bytes","sha256"))||!name.equals("Conduit-Windows-x64."+type)
            ||!hash.matches("[0-9a-fA-F]{64}")||!(record.get("bytes") instanceof Integer size)||size<1)
            throw new IOException("Invalid Windows package");
        return new Package(name,size,hash);
    }
    static WindowsRelease verify(byte[] data,byte[] signature,RSAPublicKey trusted)throws IOException,GeneralSecurityException{
        if(data.length>32768||trusted.getModulus().bitLength()<2048)throw new IOException("Invalid release envelope");
        var verifier=Signature.getInstance("SHA256withRSA");
        verifier.initVerify(trusted);
        verifier.update(data);
        if(!verifier.verify(signature))throw new SignatureException("Untrusted release");
        try{return new WindowsRelease(new JSONObject(new String(data,java.nio.charset.StandardCharsets.UTF_8)));}
        catch(JSONException invalid){throw new IOException("Invalid release metadata",invalid);}
    }
    Package updateFor(String current,Kind kind)throws IOException{
        if(version.compareTo(Version.parse(current))<=0)return null;
        return switch(kind){case ZIP->zip;case MSI->msi;};
    }
}
