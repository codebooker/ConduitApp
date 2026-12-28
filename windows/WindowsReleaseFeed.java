package local.relay.voice;

import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.security.interfaces.RSAPublicKey;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;

/** Downloads only. No permission to launch, replace or stop an application. */
final class WindowsReleaseFeed {
    private final URI root;
    private final RSAPublicKey trusted;
    private final SSLSocketFactory tls;
    private WindowsRelease checked;
    private long generation;
    WindowsReleaseFeed(URI root,RSAPublicKey trusted,SSLSocketFactory tls){
        if(!"https".equals(root.getScheme())||root.getHost()==null||root.getRawUserInfo()!=null||
           root.getRawQuery()!=null||root.getRawFragment()!=null||!root.getPath().endsWith("/"))
            throw new IllegalArgumentException("Expected an HTTPS release directory");
        this.root=root;this.trusted=trusted;this.tls=tls;
    }
    private void fetch(String name,long limit,OutputStream out)throws IOException{
        var request=(HttpsURLConnection)root.resolve(name).toURL().openConnection();
        request.setSSLSocketFactory(tls);
        request.setInstanceFollowRedirects(false);
        request.setUseCaches(false);
        request.setConnectTimeout(8000);request.setReadTimeout(12000);
        long start=System.nanoTime(),timeout=TimeUnit.SECONDS.toNanos(limit<=32768?25:600);
        try{
            if(request.getResponseCode()!=200)throw new IOException("Release server did not return a file");
            long expected=request.getContentLengthLong();
            if(expected>limit)throw new IOException("Release file too large");
            try(var in=request.getInputStream()){
                byte[] buffer=new byte[65536];
                long bytes=0;
                for(int n;(n=in.read(buffer))!=-1;){
                    if(Thread.currentThread().isInterrupted()||System.nanoTime()-start>timeout)
                        throw new InterruptedIOException("Release download stopped");
                    if((bytes+=n)>limit)throw new IOException("Release file too large");
                    out.write(buffer,0,n);
                }
                if(bytes==0||expected>=0&&expected!=bytes)throw new EOFException("Incomplete release file");
            }
        }finally{request.disconnect();}
    }
    private byte[] metadata(String name,int limit)throws IOException{
        var out=new ByteArrayOutputStream();
        fetch(name,limit,out);
        return out.toByteArray();
    }
    WindowsRelease check()throws IOException,GeneralSecurityException{
        long request;
        synchronized(this){request=++generation;checked=null;}
        var release=WindowsRelease.verify(metadata("release.json",32768),metadata("release.sig",1024),trusted);
        synchronized(this){
            if(request!=generation)throw new IOException("Update check superseded");
            return checked=release;
        }
    }
    private synchronized void requireCurrent(WindowsRelease release)throws IOException{
        if(release==null||checked!=release)throw new IOException("Check this release first");
    }
    Path stage(WindowsRelease release,String current,WindowsRelease.Kind kind,Path parent)
            throws IOException,GeneralSecurityException{
        requireCurrent(release);
        var file=release.updateFor(current,kind);
        if(file==null)throw new IOException("No newer version available");
        if(Files.getFileStore(parent).getUsableSpace()<file.bytes())throw new IOException("Not enough space for update");
        Path folder=Files.createTempDirectory(parent,"Conduit-"+release.version+"-");
        Path target=folder.resolve(file.name());
        Path partial=folder.resolve("download.part");
        boolean verified=false;
        try{
            try(var out=Files.newOutputStream(partial,StandardOpenOption.CREATE_NEW)){
                fetch(file.name(),file.bytes(),out);
            }
            file.verifyContent(partial);
            synchronized(this){
                requireCurrent(release);
                Files.move(partial,target,StandardCopyOption.ATOMIC_MOVE);
                verified=true;
                return target;
            }
        }finally{
            if(!verified){Files.deleteIfExists(partial);Files.deleteIfExists(folder);}
        }
    }
}
