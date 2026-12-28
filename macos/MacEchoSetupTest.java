package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.List;
import java.util.concurrent.*;
import static local.relay.voice.EchoProxyTest.*;
import static local.relay.voice.EchoProxyFrameTest.*;
import static local.relay.voice.EchoSessionTest.*;

/** A new default path during station selection retires the registered attempt. */
public final class MacEchoSetupTest {
    static Conduit app;
    static Session client(boolean tunnel,int port){
        Session s=new Session(app,false,QuickTune.Mode.ECHOLINK);
        try(var account=new EchoAccount(tunnel?EchoRoute.Mode.PROXY:EchoRoute.Mode.AUTO,
                "fixture.invalid:"+port,ascii("x"),ascii("example"))){
            s.link=new Master("N0ABC",Destination.echoCode("123456"),account.encode(),s);
        }
        return s;
    }
    static void switched(boolean tunnel, boolean early, boolean lostOff)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket directory=new ServerSocket(0,4,local);
            ServerSocket proxy=new ServerSocket(0,1,local);
            DatagramSocket station=new DatagramSocket(0,local)){
            directory.setSoTimeout(3000);proxy.setSoTimeout(3000);
            FutureTask<Void> service=new FutureTask<>(()->{
                if(tunnel){
                    try(Socket s=proxy.accept()){
                        s.setSoTimeout(3000);
                        InputStream in=s.getInputStream();OutputStream out=s.getOutputStream();
                        out.write(ascii("12345678"));
                        expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                        directory(in,out,0,local);directory(in,out,1,local);
                        if(lostOff){
                            expect(in,EchoProxyFrame.pack(1,local,new byte[0]));
                            out.write(hex("04000000000400000000000000"));
                            assert new String(message(in,2,null),java.nio.charset.StandardCharsets.ISO_8859_1)
                                .startsWith("lN0ABC\u00ac\u00acx\rOFF-V");
                        }else{
                            directory(in,out,2,local);
                            assert in.read()==-1;
                        }
                    }
                }else{
                    directCommand(directory,0);directCommand(directory,1);
                    if(lostOff){
                        try(Socket s=directory.accept()){
                            s.setSoTimeout(3000);
                            expect(s.getInputStream(),ascii("lN0ABC"));
                            expect(s.getInputStream(),new byte[]{-84,-84,120,13});
                            expect(s.getInputStream(),ascii("OFF-V"));
                        }
                    }else directCommand(directory,2);
                }
                return null;
            });
            new Thread(service).start();
            Session old=client(tunnel,proxy.getLocalPort());
            Session queued=client(tunnel,proxy.getLocalPort());
            // Queue a replacement before the original directory has answered.
            queued.prepareRetry(old,1);
            var stage=early?EchoLink.Stage.LIST:EchoLink.Stage.DIAL;
            var worker=old.link.el;
            var dial=new MacPath.Dial(()->new byte[]{(byte)(worker.stage==stage?2:1)},Master::now);
            worker.currentNetwork=dial;
            worker.run((account,listener)->new EchoSession("N0ABC","Local",false,listener,List.of(local),
                new InetSocketAddress(local,proxy.getLocalPort()),EchoSession::now,InetAddress::getAllByName,
                directory.getLocalPort(),address->{
                    assert !early&&!tunnel:"opened stale Direct media";
                    return new EchoDirect(local,local,0,0,station.getLocalPort(),station.getLocalPort());
                }));
            service.get(5,TimeUnit.SECONDS);
            assert dial.changedDefault()&&!old.wasOnline&&!old.link.enabled()&&!old.link.reserve();
            assert old.reason.equals(lostOff?"EchoLink logout unconfirmed":"EchoLink network unavailable"):old.reason;
            assert !worker.readyForPress();
            old.manual=true;
            assert old.nextRetry(Master.now())==0;
            old.manual=false;
            boolean[] reached={false};
            queued.link.el.run((account,listener)->{
                reached[0]=true;
                assert !lostOff:"replacement passed unconfirmed logout";
                throw new InterruptedIOException("offline fixture");
            });
            assert reached[0]!=lostOff&&queued.reason.equals(old.reason):queued.reason;
            if(!lostOff){
                Session retry=client(tunnel,proxy.getLocalPort());
                retry.prepareRetry(old,old.nextRetry(Master.now()));
                assert retry.retryAttempt==1&&retry.initialRouteRetry&&retry.nextRetry(Master.now())==0;
                try{
                    retry.link.el.selectedStation("N0OTHER");
                    throw new AssertionError("automatic retry accepted changed station");
                }catch(EchoDirectory.StationChanged expected){}
                finally{retry.link.discardUnstarted();}
            }
            javax.swing.SwingUtilities.invokeAndWait(()->{
                app.session=old;old.active=false;
                app.finished(old.reason);
                if(app.recovery!=null)app.recovery.stop();
                if(lostOff){
                    assert app.recovery==null&&app.session==null&&app.lastFailure.equals(old.reason);
                    assert old.reason.equals(app.state.getText())&&app.desk.badge.getText().equals("OFFLINE");
                }else{
                    assert app.recovery!=null:"missing initial EchoLink route retry";
                    assert app.recovery.getInitialDelay()==3000&&!app.ptt.isEnabled();
                    assert app.desk.badge.getText().equals("RETRY")&&app.lastFailure.equals(old.reason);
                    app.connect(); // Cancel before any real connection.
                    assert app.session==null&&app.recovery==null;
                }
            });
            station.setSoTimeout(75);
            try{
                station.receive(new DatagramPacket(new byte[512],512));
                throw new AssertionError("stale station packet");
            }catch(SocketTimeoutException expected){}
            for(ServerSocket server:List.of(directory,proxy)){
                server.setSoTimeout(75);
                try(Socket extra=server.accept()){throw new AssertionError("unexpected extra connection");}
                catch(SocketTimeoutException expected){}
            }
        }
    }
    public static void main(String[] args){
        try{run();}catch(Throwable failure){failure.printStackTrace();System.exit(1);}
        System.exit(0);
    }
    static void run()throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacEchoSetupTest.class.desiredAssertionStatus())
            throw new AssertionError("requires isolated test profile");
        System.loadLibrary("relay");
        javax.swing.SwingUtilities.invokeAndWait(()->{
            com.formdev.flatlaf.FlatDarkLaf.setup();Skin.theme();
            try{app=new Conduit();}catch(Exception e){throw new RuntimeException(e);}
        });
        try{
            Session uncertain=client(false,12345);
            try{
                var dial=new MacPath.Dial(()->null,Master::now);
                uncertain.link.el.currentNetwork=dial;
                assert dial.get()==null&&!dial.changedDefault()&&uncertain.nextRetry(Master.now())==0;
            }finally{uncertain.link.discardUnstarted();}
            for(boolean tunnel:new boolean[]{false,true})for(boolean early:new boolean[]{true,false})
                for(boolean lost:new boolean[]{false,true})switched(tunnel,early,lost);
            System.out.println("PASS Mac EchoLink Direct and proxy switches, one setup retry, station pin and queued logout block");
        }finally{
            javax.swing.SwingUtilities.invokeAndWait(()->{if(app.recovery!=null)app.recovery.stop();app.dispose();});
            Conduit.profile.removeNode();
        }
    }
}
