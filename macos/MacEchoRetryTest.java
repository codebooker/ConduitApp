package local.relay.voice;

import java.net.*;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import static local.relay.voice.EchoProxyTest.*;
import static local.relay.voice.EchoProxyFrameTest.*;
import static local.relay.voice.EchoSessionTest.directory;

/** Let the production reconnect timer fire. The only socket peer is a loopback proxy. */
final class MacEchoRetryTest {
    final MacReconnectTest audio=new MacReconnectTest();
    Conduit app;
    void setup() {
        try{
            com.formdev.flatlaf.FlatDarkLaf.setup();Skin.theme();
            app=audio.app=new Conduit();
            audio.present=true;
            app.radioOutput=audio::output;
            app.speakerPresent=name->true;
        }catch(Exception failure){throw new RuntimeException(failure);}
    }
    void checkOfflineMute(){
        assert app.desk.badge.getText().equals("OFFLINE");
        app.desk.mute();
        assert app.ptt.getText().equals("Unmute to test mic")&&!app.ptt.isEnabled();
        assert app.desk.hint.getText().equals("Unmute to test mic");
        assert app.desk.radio.getAccessibleContext().getAccessibleName().equals("Radio panel. Unmute to test mic");
        app.desk.mute();
        assert app.ptt.isEnabled()&&app.ptt.getText().equals("Hold Space to test");
    }
    void schedule(int port,boolean listen){
        var mode=QuickTune.Mode.ECHOLINK;
        app.selectDestination(Destination.echoCode("123456"),mode);
        var st=app.station;
        st.call.setText("N0ABC");st.listen.setSelected(listen);
        st.route.setSelectedItem(EchoRoute.Mode.PROXY);
        st.host.setText("127.0.0.1:"+port);
        st.secret.setText("x");st.proxySecret.setText("example");
        try{
            var old=app.session=new Session(app,listen,mode);
            old.link=st.create(old);
            assert old.link.tg==Destination.echoCode("123456")&&old.link.listenOnly==listen;
            old.link.el.selectedStation("K1XYZ-R");
            byte[] gateway={1};
            var dial=new MacPath.Dial(()->gateway.clone(),Master::now);
            old.link.el.currentNetwork=dial;
            assert dial.get()!=null;
            gateway[0]++;
            assert dial.get()==null&&dial.changedDefault();
            old.link.discardUnstarted();old.active=false;st.lock(true);
            app.finished("EchoLink network unavailable");
            assert app.recovery!=null&&app.recovery.isRunning()&&!app.ptt.isEnabled();
        }catch(Exception failure){throw new RuntimeException(failure);}
    }
    enum Outcome { BYE, REASSIGNED, EARLY_LOSS, STABLE_LOSS }
    void retry(Outcome outcome)throws Exception{
        boolean changed=outcome==Outcome.REASSIGNED;
        boolean listen=outcome!=Outcome.EARLY_LOSS;
        try(ServerSocket proxy=new ServerSocket(0,1,ip("127.0.0.1"))){
            proxy.setSoTimeout(7000);
            long start=System.nanoTime();
            SwingUtilities.invokeAndWait(()->schedule(proxy.getLocalPort(),listen));
            try(Socket s=proxy.accept()){
                assert TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)>=2900;
                s.setSoTimeout(4000);
                var in=s.getInputStream();var out=s.getOutputStream();
                out.write(ascii("12345678"));
                expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                directory(in,out,0);
                String listing=EchoDirectoryTest.listing;
                if(changed)listing=listing.replace("K1XYZ-R","K2NEW-R");
                directory(in,out,1,ip("192.0.2.1"),listing,()->{});
                if(!changed){
                    var peer=ip("192.0.2.15");
                    expect(in,EchoProxyFrame.pack(6,peer,EchoControl.hello("N0ABC","Relay")));
                    out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.hello));
                    audio.await(()->app.session!=null&&app.session.online&&app.recovery==null);
                    SwingUtilities.invokeAndWait(()->{
                        var active=app.session;
                        assert active.wasOnline&&active.nextRetry(active.onlineAt+29999)==2;
                        assert active.nextRetry(active.onlineAt+30000)==1;
                        assert active.retryAttempt==1&&active.initialRouteRetry&&active.link.listenOnly==listen;
                        assert active.link.el.proxy;
                        String panel=app.desk.radio.getAccessibleContext().getAccessibleName();
                        if(listen){
                            assert !active.link.reserve()&&!app.ptt.isEnabled();
                            assert panel.equals("Radio panel. Listen only"):panel;
                            app.desk.mute();
                            assert !app.ptt.isEnabled()&&app.ptt.getText().equals("Listen only"):app.ptt.getText();
                            assert panel.equals(app.desk.radio.getAccessibleContext().getAccessibleName());
                            assert app.desk.hint.getText().equals("Disconnect to change transmit access");
                            app.desk.mute();
                            assert !app.ptt.isEnabled()&&panel.equals(app.desk.radio.getAccessibleContext().getAccessibleName());
                        }else{
                            assert app.ptt.isEnabled()&&panel.equals("Radio panel. Hold Space to talk"):panel;
                            app.desk.mute();
                            assert !app.ptt.isEnabled();
                            assert app.desk.radio.getAccessibleContext().getAccessibleName().equals("Radio panel. Unmute to talk");
                            app.desk.mute();
                            assert app.ptt.isEnabled()&&panel.equals(app.desk.radio.getAccessibleContext().getAccessibleName());
                        }
                    });
                    int before=audio.nonzero;
                    for(int n=0;n<5;n++){
                        out.write(EchoProxyFrame.pack(5,peer,EchoPeerTest.voice(n)));
                        Thread.sleep(80);
                    }
                    audio.await(()->audio.nonzero>before);
                    if(outcome==Outcome.EARLY_LOSS||outcome==Outcome.STABLE_LOSS){
                        boolean stable=outcome==Outcome.STABLE_LOSS;
                        // Advance the established interval without keeping a test socket open for 30 s.
                        if(stable)SwingUtilities.invokeAndWait(()->app.session.onlineAt-=30000);
                        // Retire just the media writer. Keep the directory tunnel alive for OFF.
                        var tunnel=EchoLink.class.getDeclaredField("session");
                        var current=EchoSession.class.getDeclaredField("active");
                        tunnel.setAccessible(true);current.setAccessible(true);
                        ((EchoPeer)current.get(tunnel.get(app.session.link.el))).mediaFailed();
                        directory(in,out,2,ip("192.0.2.1"),listing,()->{
                            var closing=app.session;
                            try{
                                for(int ms:new int[]{0,420,420}){
                                    Thread.sleep(ms);
                                    SwingUtilities.invokeAndWait(()->{
                                        app.desk.refresh();
                                        assert app.desk.badge.getText().equals("SIGNING OUT"):app.desk.badge.getText();
                                        assert app.desk.badge.getAccessibleContext().getAccessibleDescription()!=null;
                                        assert !app.ptt.isEnabled()&&app.ptt.getText().equals("Signing out…");
                                        assert app.state.getText().equals(EchoLink.Stage.ENDING.label):app.state.getText();
                                        String panel=app.desk.radio.getAccessibleContext().getAccessibleName();
                                        assert panel.equals("Radio panel. "+EchoLink.Stage.ENDING.label):panel;
                                        String tray="Conduit · "+EchoLink.Stage.ENDING.label;
                                        assert app.trayText(false).equals(tray):app.trayText(false);
                                        assert app.trayText(true).startsWith(tray+" · "):app.trayText(true);
                                        assert !closing.online&&!closing.acceptsPress(closing.pressGeneration());
                                        assert !closing.link.reserve();
                                        app.press(TalkHold.Input.SPACE);
                                        assert !closing.hold.live(System.nanoTime())&&!closing.transmitting;
                                        app.release(TalkHold.Input.SPACE);
                                        if(ms==0){
                                            var button=app.accessory;
                                            button.testing=false;
                                            button.event(button.generation,true,true,Accessory.elapsed());
                                            closing.online(); // stale delivery while OFF is pending
                                            app.status("Listening");
                                        }else{
                                            assert app.accessory.physical&&app.accessory.owner==null;
                                            assert !closing.hold.live(System.nanoTime())&&!closing.transmitting;
                                        }
                                    });
                                }
                            }catch(Exception e){throw new AssertionError(e);}
                            assert closing.nextRetry(closing.onlineAt+60000)==(stable?1:2):"logout time counted as stable";
                        });
                        assert in.read()==-1;
                        audio.await(()->app.recovery!=null);
                        SwingUtilities.invokeAndWait(()->{
                            var ended=app.session;
                            assert app.recovery.getInitialDelay()==(stable?3000:6000);
                            assert !app.ptt.isEnabled()&&app.desk.badge.getText().equals("RETRY");
                            assert app.desk.radio.getAccessibleContext().getAccessibleName().equals("Radio panel. Waiting to reconnect");
                            assert app.trayText(false).equals("Conduit · Reconnecting"):app.trayText(false);
                            assert app.trayText(true).startsWith("Conduit · Reconnecting · "):app.trayText(true);
                            var button=app.accessory;
                            assert button.physical&&button.owner==null&&!ended.transmitting;
                            button.event(button.generation,false,true,Accessory.elapsed());
                            button.testing=true;
                            // Delayed UI dispatch cannot turn a short session into a stable one.
                            assert ended.nextRetry(ended.onlineAt+60000)==(stable?1:2):"offline time counted as stable";
                            app.connect();
                            assert app.session==null&&app.recovery==null;
                        });
                        System.out.println("PASS Mac replacement proxy loss "+outcome+" and retry cancellation");
                        return;
                    }
                    out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.bye));
                }
                directory(in,out,2);
                assert in.read()==-1;
            }
            audio.await(()->app.session==null&&app.recovery==null);
            SwingUtilities.invokeAndWait(()->{
                if(changed)assert app.lastFailure.equals(new EchoDirectory.StationChanged().getMessage()):app.lastFailure;
                checkOfflineMute();
            });
            proxy.setSoTimeout(150);
            try(Socket extra=proxy.accept()){throw new AssertionError("extra retry");}
            catch(SocketTimeoutException expected){}
        }
        System.out.println(changed?"PASS Mac timer rejected reassigned EchoLink station before greeting":
            "PASS Mac timer reconnected through loopback EchoLink proxy, received decoded speech and signed out");
    }
    void unavailable()throws Exception{
        // Reserve a loopback port without a listening socket. Keep the
        // failed connection local and exercise the end of the retry budget.
        try(Socket bound=new Socket()){
            bound.bind(new InetSocketAddress(ip("127.0.0.1"),0));
            SwingUtilities.invokeAndWait(()->schedule(bound.getLocalPort(),true));
            audio.await(()->app.recovery==null);
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
            while(System.nanoTime()<end){
                boolean[] idle={false};
                SwingUtilities.invokeAndWait(()->{
                    assert app.recovery==null:"rearmed initial retry";
                    idle[0]=app.session==null;
                });
                if(idle[0])break;
                Thread.sleep(25);
            }
            SwingUtilities.invokeAndWait(()->{
                assert app.session==null:app.state.getText();
                assert app.lastFailure.equals("EchoLink network unavailable"):app.lastFailure;
                checkOfflineMute();
            });
        }
        System.out.println("PASS Mac unavailable replacement proxy ends the initial retry without another timer");
    }
    void run()throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacEchoRetryTest.class.desiredAssertionStatus()
                ||System.getProperty("jdk.net.hosts.file")==null
                ||!java.util.Arrays.equals(InetAddress.getAllByName("servers.echolink.org"),new InetAddress[]{ip("192.0.2.1")}))
            throw new AssertionError("requires isolated profile and fixture DNS");
        System.loadLibrary("relay");
        SwingUtilities.invokeAndWait(this::setup);
        try{for(var outcome:Outcome.values())retry(outcome);unavailable();}
        finally{
            SwingUtilities.invokeAndWait(()->{
                if(app.recovery!=null)app.recovery.stop();
                if(app.session!=null)app.session.stop();
                app.dispose();
            });
            Conduit.profile.removeNode();
        }
    }
    public static void main(String[] args){
        try{new MacEchoRetryTest().run();}
        catch(Throwable failure){failure.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
