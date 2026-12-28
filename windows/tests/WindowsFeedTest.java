package local.relay.voice;

import com.sun.net.httpserver.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.*;
import static local.relay.voice.WindowsRelease.Kind.*;
import static local.relay.voice.WindowsReleaseTest.reject;

public final class WindowsFeedTest {
    private static volatile String mode="normal";
    private record Pause(String name,CountDownLatch entered,CountDownLatch resume){}
    private static final AtomicReference<Pause> pending=new AtomicReference<>();
    private static void supersede(WindowsReleaseFeed feed,String name,WindowsReleaseTest.Check action)throws Exception{
        var pause=new Pause(name,new CountDownLatch(1),new CountDownLatch(1));
        pending.set(pause);
        var first=new FutureTask<Void>(()->{reject(action);return null;});
        new Thread(first).start();
        try{
            assert pause.entered.await(5,TimeUnit.SECONDS);
            feed.check();
        }finally{pause.resume.countDown();}
        first.get(30,TimeUnit.SECONDS);
    }
    public static void main(String[] args)throws Exception{
        Path work=Path.of(args[0]),dist=Path.of(args[1]),stage=Files.createDirectory(work.resolve("downloads"));
        var key=(RSAPublicKey)KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Files.readAllBytes(work.resolve("test.der"))));
        char[] pass="temporary".toCharArray();
        var store=KeyStore.getInstance(work.resolve("loopback.p12").toFile(),pass);
        var km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(store,pass);
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(store);
        var tls=SSLContext.getInstance("TLS");
        tls.init(km.getKeyManagers(),tm.getTrustManagers(),null);
        var server=HttpsServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var handlers=Executors.newFixedThreadPool(3);
        server.setExecutor(handlers);
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        var root=URI.create("https://127.0.0.1:"+server.getAddress().getPort()+"/");
        server.createContext("/",exchange->{
            try(exchange){
                String name=exchange.getRequestURI().getPath().substring(1);
                var pause=pending.get();
                if(pause!=null&&pause.name.equals(name)&&pending.compareAndSet(pause,null)){
                    pause.entered.countDown();
                    try{if(!pause.resume.await(8,TimeUnit.SECONDS))throw new AssertionError("Check blocked");}
                    catch(InterruptedException ex){throw new AssertionError(ex);}
                }
                Path file=switch(name){
                    case "release.json","release.sig"->work.resolve(name);
                    case "Conduit-Windows-x64.zip","Conduit-Windows-x64.msi"->dist.resolve(name);
                    default->null;
                };
                if(file==null){exchange.sendResponseHeaders(404,-1);return;}
                switch(mode){
                    case "redirect"->{
                        exchange.getResponseHeaders().add("Location",root.resolve("release.json").toString());
                        exchange.sendResponseHeaders(302,-1);
                    }
                    case "oversize","short"->{
                        exchange.sendResponseHeaders(200,0);
                        exchange.getResponseBody().write(new byte[mode.equals("short")?3:32769]);
                    }
                    default->{
                        exchange.sendResponseHeaders(200,Files.size(file));
                        Files.copy(file,exchange.getResponseBody());
                    }
                }
            }
        });
        server.start();
        try{
            try{
                new WindowsReleaseFeed(URI.create("http://127.0.0.1/"),key,tls.getSocketFactory());
                throw new AssertionError("Accepted HTTP");
            }catch(IllegalArgumentException expected){}
            var feed=new WindowsReleaseFeed(root,key,tls.getSocketFactory());
            var release=feed.check();
            var other=new WindowsReleaseFeed(root,key,tls.getSocketFactory());
            reject(()->other.stage(release,"0.1.24",ZIP,stage));
            reject(()->feed.stage(release,release.version.toString(),MSI,stage));
            for(var kind:WindowsRelease.Kind.values()){
                var path=feed.stage(release,"0.1.24",kind,stage);
                release.updateFor("0.1.24",kind).verify(path);
                Files.delete(path);Files.delete(path.getParent());
            }
            mode="short";
            reject(()->feed.stage(release,"0.1.24",MSI,stage));
            try(var files=Files.list(stage)){assert files.findAny().isEmpty();}
            mode="redirect";reject(feed::check);
            mode="oversize";reject(feed::check);
            mode="normal";reject(()->feed.stage(release,"0.1.24",ZIP,stage));
            supersede(feed,"release.sig",feed::check);
            var prior=feed.check();
            supersede(feed,"Conduit-Windows-x64.msi",()->feed.stage(prior,"0.1.24",MSI,stage));
            try(var files=Files.list(stage)){assert files.findAny().isEmpty();}
            System.out.println("PASS superseded checks and in-flight downloads cannot publish stale results");
            System.out.println("PASS local TLS ZIP and MSI staging, refused HTTP, redirects, oversized metadata, stale release and partial download cleanup");
        }finally{server.stop(0);handlers.shutdownNow();}
    }
}
