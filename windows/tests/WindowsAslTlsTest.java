package local.relay.voice;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.*;
import java.net.*;
import java.security.KeyStore;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.*;

/** Slow local TLS peer. Trust only the temporary test certificate on this connection. */
public class WindowsAslTlsTest {
    static void handshake(boolean node,String stop)throws Exception{
        // Accept the TLS ClientHello but never send a ServerHello.
        try(var server=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))){
            server.setSoTimeout(3000);
            var http=(HttpsURLConnection)URI.create("https://127.0.0.1:"+server.getLocalPort()+"/").toURL().openConnection(Proxy.NO_PROXY);
            var active=new AtomicBoolean(true);
            var clock=new java.util.concurrent.atomic.AtomicLong();
            byte[] body={1,2,3};
            var task=new FutureTask<Void>(()->{
                try{
                    if(node)NodeRegistry.exchange(http,body,"54321",active::get,clock::get,null);
                    else AslPortal.exchange(http,body,active::get,clock::get,null);
                    throw new AssertionError("Accepted an incomplete TLS handshake");
                }catch(IOException stopped){
                    assert !active.get()||clock.get()>=6000||Thread.currentThread().isInterrupted():stopped;
                }
                return null;
            });
            var owner=Thread.ofPlatform().daemon().start(task);
            try(var client=server.accept()){
                client.setSoTimeout(2500);
                var input=new DataInputStream(client.getInputStream());
                assert input.readUnsignedByte()==22;
                input.readUnsignedShort();
                int size=input.readUnsignedShort();
                assert size>0&&input.readUnsignedByte()==1;
                input.skipNBytes(size-1);
                assert !task.isDone();
                long start=Master.now();
                switch(stop){
                    case "cancel"->active.set(false);
                    case "interrupt"->owner.interrupt();
                    case "timeout"->clock.set(6000);
                    default->throw new AssertionError(stop);
                }
                task.get(3,TimeUnit.SECONDS);
                long delay=Master.now()-start;
                assert delay<1500&&java.util.Arrays.equals(body,new byte[3]):delay;
                System.out.println((node?"Node":"WT")+" TLS handshake "+stop+" in "+delay+" ms");
            }finally{active.set(false);}
        }
    }
    static void verify(SSLContext context,boolean node,boolean headers)throws Exception{
        var server=HttpsServer.create(new InetSocketAddress("127.0.0.1",0),1);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        var pending=new CountDownLatch(1);
        var done=new CountDownLatch(1);
        server.createContext("/",exchange->{
            try(exchange){
                if(exchange.getRequestBody().readAllBytes().length!=3)throw new AssertionError();
                if(!headers){
                    exchange.sendResponseHeaders(200,128);
                    exchange.getResponseBody().write('{');exchange.getResponseBody().flush();
                }
                pending.countDown();
                try{done.await(10,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
            }
        });
        server.start();
        try{
            var active=new AtomicBoolean(true);
            var http=(HttpsURLConnection)URI.create("https://127.0.0.1:"+server.getAddress().getPort()+"/").toURL().openConnection(Proxy.NO_PROXY);
            http.setSSLSocketFactory(context.getSocketFactory());
            var body=new byte[]{1,2,3};
            var task=new FutureTask<Void>(()->{
                try{
                    if(node)NodeRegistry.exchange(http,body,"54321",active::get,Master::now,null);
                    else AslPortal.exchange(http,body,active::get);
                    throw new AssertionError("accepted incomplete login");
                }catch(IOException expected){if(active.get())throw expected;}
                return null;
            });
            Thread.ofPlatform().daemon().start(task);
            assert pending.await(4,TimeUnit.SECONDS);
            Thread.sleep(150);
            assert !task.isDone();
            long start=System.nanoTime();
            active.set(false);
            task.get(9,TimeUnit.SECONDS);
            long delay=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
            assert java.util.Arrays.equals(body,new byte[3]);
            System.out.println((node?"Node":"WT")+" blocked "+(headers?"headers":"body")+" cancelled in "+delay+" ms");
            assert delay<1500:delay;
        }finally{done.countDown();server.stop(0);}
    }
    static void response(SSLContext context,boolean node,String scenario)throws Exception{
        var server=HttpsServer.create(new InetSocketAddress("127.0.0.1",0),1);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        var received=new AtomicBoolean();
        server.createContext("/",exchange->{
            try(exchange){
                received.set(true);
                assert exchange.getRequestBody().readAllBytes().length==3;
                String data=node?"{\"data\":{\"54321\":\"successfully registered\"},\"ipaddr\":\"8.8.8.8\",\"refresh\":45}":
                    "{\"status\":true,\"auth-token\":\""+"a".repeat(64)+"\"}";
                var bytes=data.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                exchange.sendResponseHeaders(scenario.equals("denied")?403:200,bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        byte[] body={1,2,3};
        try{
            var http=(HttpsURLConnection)URI.create("https://127.0.0.1:"+server.getAddress().getPort()+"/").toURL().openConnection(Proxy.NO_PROXY);
            if(!scenario.equals("untrusted"))http.setSSLSocketFactory(context.getSocketFactory());
            try{
                if(node)assert NodeRegistry.exchange(http,body,"54321",()->true,Master::now,null)==45;
                else assert AslPortal.exchange(http,body).length==64;
                assert scenario.equals("success")&&received.get();
            }catch(SSLHandshakeException invalid){
                assert (scenario.equals("untrusted")||scenario.equals("hostname"))&&!received.get():invalid;
            }catch(IOException rejection){
                assert scenario.equals("denied")&&received.get():rejection;
                assert rejection.getMessage().equals(node?"AllStarLink registration refused":"AllStarLink declined login • check account");
            }
            assert java.util.Arrays.equals(body,new byte[3]);
        }finally{server.stop(0);}
    }
    static SSLContext context(String file)throws Exception{
        var password="temporary".toCharArray();
        var store=KeyStore.getInstance(new File(file),password);
        var keys=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store,password);
        var trust=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        var context=SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(),trust.getTrustManagers(),null);
        return context;
    }
    public static void main(String[] args)throws Exception{
        if(!WindowsAslTlsTest.class.desiredAssertionStatus())throw new AssertionError();
        var context=context(args[0]);
        var wrong=context(args[1]);
        for(boolean node:new boolean[]{false,true}){
            for(String scenario:new String[]{"success","denied","untrusted"})response(context,node,scenario);
            response(wrong,node,"hostname");
        }
        System.out.println("PASS Node and WT TLS success, refusal, untrusted issuer and hostname mismatch");
        for(boolean node:new boolean[]{false,true})
            for(boolean headers:new boolean[]{true,false})verify(context,node,headers);
        System.out.println("PASS Node and WT loopback TLS cancellation during header and body reads");
        for(boolean node:new boolean[]{false,true})
            for(String stop:new String[]{"cancel","interrupt","timeout"})handshake(node,stop);
        System.out.println("PASS Node and WT stalled TLS handshake cancellation, interruption and setup deadline");
    }
}
