package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.net.*;
import java.awt.event.KeyEvent;
import java.util.Arrays;
import java.util.concurrent.*;
import static local.relay.voice.WindowsEchoTest.ui;
import static local.relay.voice.EchoProxyFrameTest.*;
import static local.relay.voice.EchoProxyTest.expect;

/** Dedicated JVM with test DNS and a loopback-only proxy account. */
public final class WindowsEchoRetryTest {
    enum Outcome { EARLY_LOSS, STABLE_LOSS, AUDIO, REASSIGNED, UNAVAILABLE }
    static void waitFor(Callable<Boolean> ready,int seconds)throws Exception{
        long deadline=Master.now()+seconds*1000L;
        while(!ui(ready)){
            if(Master.now()>deadline)throw new AssertionError("EchoLink retry deadline");
            Thread.sleep(20);
        }
    }
    static void heldInputs(Conduit app,Session next,boolean down){
        var button=app.accessory;
        button.testing=false;
        button.source=TalkHold.Input.TID;
        button.event(button.generation,down,true,Master.now());
        var event=new KeyEvent(app,down?KeyEvent.KEY_PRESSED:KeyEvent.KEY_RELEASED,
            System.currentTimeMillis(),0,KeyEvent.VK_SPACE,' ');
        assert app.radioKey(event,true,app.desk.radio);
        assert app.keyHeld==down&&button.physical==down;
        assert button.owner==null&&!next.transmitting&&!next.hold.live(System.nanoTime());
    }
    static void checkTray(Conduit app,Session session,String state,boolean destination){
        String text="Conduit · "+state;
        String detailed=text+" · "+session.mode.label+" · "+session.link.target();
        assert app.trayText(false).equals(text):app.trayText(false);
        assert app.trayText(true).equals(detailed):app.trayText(true);
        // Read the actual minimized icon before any test-triggered refresh.
        assert app.tray!=null&&app.tray.getToolTip().equals(destination?detailed:text):
            app.tray==null?"missing tray":app.tray.getToolTip();
    }
    static void startLocal(Session next,WindowsRecoveryTest.Endpoint endpoint,boolean listen)throws Exception{
        // Native Windows fresh DNS bypasses the JVM hosts file.
        // Use the JVM resolver and a fake speaker for this worker only.
        var fresh=Master.class.getDeclaredField("recovering");
        fresh.setAccessible(true);fresh.setBoolean(next.link,false);
        var factory=SessionOutput.class.getDeclaredField("factory");
        factory.setAccessible(true);factory.set(next.playback,(LiveOutput.Factory)endpoint::line);
        assert next.link.listenOnly==listen&&!next.link.refreshDns();
        next.start();
    }
    static void verifyReplacement(Conduit app,ServerSocket proxy,Session retired,boolean listen)throws Exception{
        proxy.setSoTimeout(7500);
        try(var socket=proxy.accept()){
            socket.setSoTimeout(5000);
            var in=socket.getInputStream();var out=socket.getOutputStream();
            out.write(ascii("12345678"));
            expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
            EchoSessionTest.directory(in,out,0);
            EchoSessionTest.directory(in,out,1,InetAddress.getByName("192.0.2.1"),EchoDirectoryTest.listing,()->{});
            var peer=InetAddress.getByName("192.0.2.15");
            expect(in,EchoProxyFrame.pack(6,peer,EchoControl.hello("N0ABC","Relay")));
            var fresh=ui(()->{
                var current=app.session;
                assert current!=retired&&!current.online&&app.recovery==null;
                checkTray(app,current,"Connecting",listen);
                heldInputs(app,current,true);
                // Suppress Windows notification balloons from the fixture.
                app.prefs.putBoolean("notify",false);app.syncTray();
                return current;
            });
            out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.hello));
            waitFor(()->fresh.online,4);
            ui(()->{
                assert app.session==fresh&&app.ptt.isEnabled()!=listen;
                String name=app.desk.radio.getAccessibleContext().getAccessibleName();
                assert name.contains(listen?"Listen only":"Hold Space to talk"):name;
                heldInputs(app,fresh,true);
                heldInputs(app,fresh,false);
                assert app.accessory.downs==1&&app.accessory.ups==1;
                return null;
            });
            out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.bye));
            EchoSessionTest.directory(in,out,2,InetAddress.getByName("192.0.2.1"),EchoDirectoryTest.listing,()->{});
            assert in.read()==-1;
        }
        waitFor(()->app.session==null&&app.recovery==null,5);
        System.out.println("PASS held Space and TID through replacement proxy login listenOnly="+listen);
    }
    static void run(Outcome outcome,boolean listen)throws Exception{
        boolean loss=outcome==Outcome.EARLY_LOSS||outcome==Outcome.STABLE_LOSS;
        int step=outcome==Outcome.STABLE_LOSS?1:2;
        var local=InetAddress.getByName("127.0.0.1");
        var endpoint=new WindowsRecoveryTest.Endpoint();
        endpoint.capture=new java.io.ByteArrayOutputStream();
        var started=new CompletableFuture<Session>();
        try(var proxy=new ServerSocket();var closed=new Socket()){
            if(outcome==Outcome.UNAVAILABLE)closed.bind(new InetSocketAddress(local,0));
            else proxy.bind(new InetSocketAddress(local,0));
            int port=proxy.isBound()?proxy.getLocalPort():closed.getLocalPort();
            var app=ui(()->{
                var a=new Conduit();
                var st=a.station;
                st.mode.setSelectedIndex(QuickTune.Mode.ECHOLINK.ordinal());
                st.route.setSelectedItem(EchoRoute.Mode.PROXY);
                st.call.setText("N0ABC");st.listen.setSelected(listen);st.target.setText("123456");
                st.host.setText("127.0.0.1:"+port);st.secret.setText("x");st.proxySecret.setText("example");
                var old=a.session=new Session(a,listen);
                old.stationBinding=st.binding();old.destination=st.destination();old.link=st.create(old);
                long[] gateway={1,2,3};
                var path=new SetupPath(()->new long[][]{gateway.clone(),new long[0]});
                old.link.el.currentNetwork=path;
                assert path.get()!=null;
                old.link.el.selectedStation("K1XYZ-R");
                old.link.el.acknowledged(EchoDirectory.Status.OFFLINE);
                gateway[1]++;
                assert path.get()==null&&path.displaced();
                old.link.discardUnstarted();old.stop();st.lock(true);
                a.recoveryRoute=ignored->true;
                a.startRecovered=next->{
                    try{
                        assert next.retryingSetup&&next.recoveryAttempt==1&&next.link.refreshDns();
                        startLocal(next,endpoint,listen);
                        assert started.complete(next);
                    }catch(Throwable t){started.completeExceptionally(t);}
                };
                a.finished("EchoLink network unavailable");
                assert a.recovery!=null&&!a.ptt.isEnabled();
                return a;
            });
            try{
                var next=started.get(7,TimeUnit.SECONDS);
                if(proxy.isBound()){
                    proxy.setSoTimeout(7000);
                    try(var socket=proxy.accept()){
                        socket.setSoTimeout(5000);
                        var in=socket.getInputStream();var out=socket.getOutputStream();
                        out.write(ascii("12345678"));
                        expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                        EchoSessionTest.directory(in,out,0);
                        String listing=EchoDirectoryTest.listing;
                        if(outcome==Outcome.REASSIGNED)listing=listing.replace("K1XYZ-R","K2NEW-R");
                        EchoSessionTest.directory(in,out,1,InetAddress.getByName("192.0.2.1"),listing,()->{});
                        if(outcome==Outcome.AUDIO||loss){
                            var peer=InetAddress.getByName("192.0.2.15");
                            expect(in,EchoProxyFrame.pack(6,peer,EchoControl.hello("N0ABC","Relay")));
                            out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.hello));
                            waitFor(()->next.online,4);
                            assert ui(()->app.session==next&&next.link.el.proxy&&next.link.listenOnly==listen&&(!listen||!app.ptt.isEnabled()&&!next.link.reserve()));
                            ui(()->{
                                var panel=app.desk.radio.getAccessibleContext();
                                String idle=listen?"Listen only":"Hold Space to talk";
                                assert panel.getAccessibleName().contains(idle):panel.getAccessibleName();
                                app.desk.mute();
                                assert !app.ptt.isEnabled()&&app.trayState(next,false).equals("Muted");
                                String muted=panel.getAccessibleName();
                                assert app.ptt.getText().equals(listen?"Listen only":"Unmute to talk"):app.ptt.getText();
                                assert muted.equals("Radio · "+app.ptt.getText()):muted;
                                app.desk.mute();
                                assert app.ptt.isEnabled()!=listen&&panel.getAccessibleName().contains(idle);
                                return null;
                            });
                            endpoint.capture.reset();
                            for(int n=0;n<8;n++){
                                out.write(EchoProxyFrame.pack(5,peer,EchoPeerTest.voice(n)));
                                Thread.sleep(80);
                            }
                            waitFor(()->{
                                for(byte sample:endpoint.capture.toByteArray())if(sample!=0)return true;
                                return false;
                            },3);
                            assert next.nextRecovery("EchoLink connection lost",next.confirmedAt+29999)==2;
                            assert next.nextRecovery("EchoLink connection lost",next.confirmedAt+30000)==1;
                            if(loss){
                                ui(()->{
                                    app.prefs.putBoolean("notify",true);
                                    app.prefs.putBoolean("notifyDestination",listen);
                                    BackgroundReply.show(app);
                                    app.setState(java.awt.Frame.ICONIFIED);
                                    return null;
                                });
                                waitFor(()->app.tray!=null,2);
                                var session=EchoLink.class.getDeclaredField("session");
                                var active=EchoSession.class.getDeclaredField("active");
                                session.setAccessible(true);active.setAccessible(true);
                                ((EchoPeer)active.get(session.get(next.link.el))).mediaFailed();
                            }else out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.bye));
                        }
                        EchoSessionTest.directory(in,out,2,InetAddress.getByName("192.0.2.1"),listing,()->{
                            if(loss){
                                assert !next.online&&next.pressTicket()==null;
                                try{
                                    // Anchor the simulated login to the actual media cutoff.
                                    // A wall-clock sleep cannot reliably hit a 1 ms boundary.
                                    var end=Session.class.getDeclaredField("endedAt");
                                    end.setAccessible(true);
                                    long cutoff=((java.util.concurrent.atomic.AtomicLong)end.get(next)).get();
                                    assert cutoff>=next.confirmedAt&&cutoff<=Session.awakeMillis();
                                    next.confirmedAt=cutoff-(step==1?30_000:29_999);
                                    assert next.nextRecovery("EchoLink connection lost",cutoff+1200)==step:
                                        "waiting for OFF counted as stable";
                                    // Deliver a late online callback, then hold OFF beyond
                                    // the receive timeout and the button input deadline.
                                    next.online();
                                    for(int sample=0;sample<4;sample++){
                                        if(sample>0)Thread.sleep(420);
                                        ui(()->{
                                            var desk=app.desk;
                                            checkTray(app,next,EchoLink.Stage.ENDING.label,listen);
                                            assert app.session==next&&!next.online&&!app.ptt.isEnabled();
                                            assert desk.badge.getText().equals("SIGNING OUT"):desk.badge.getText();
                                            assert app.ptt.getText().equals("Signing out…"):app.ptt.getText();
                                            String label=desk.radio.getAccessibleContext().getAccessibleName();
                                            assert label.contains("Signing out")&&!label.contains("Hold Space"):label;
                                            assert desk.face.getAccessibleContext().getAccessibleName().contains("Signing out");
                                            assert desk.hint.getText().contains("Signing out"):desk.hint.getText();
                                            assert app.state.getText().equals(EchoLink.Stage.ENDING.label):app.state.getText();
                                            assert !next.link.enabled()&&!next.link.reserve();
                                            assert next.localPressTicket(System.currentTimeMillis())==null;
                                            assert next.elapsedPressTicket(Master.now())==null;
                                            assert next.globalPressTicket(Hotkey.tickMillis(),Master.now())==null;
                                            heldInputs(app,next,true);
                                            return null;
                                        });
                                    }
                                }catch(Exception failed){throw new AssertionError(failed);}
                            }
                        });
                        assert in.read()==-1;
                    }
                    proxy.setSoTimeout(100);
                    try(var extra=proxy.accept()){throw new AssertionError("another registration");}
                    catch(SocketTimeoutException expected){}
                }
                if(loss){
                    waitFor(()->app.recovery!=null,5);
                    ui(()->{
                        assert app.session==next&&!app.ptt.isEnabled()&&app.recovery.getInitialDelay()==step*3000;
                        assert app.desk.radio.getAccessibleContext().getAccessibleName().contains("Reconnecting");
                        checkTray(app,next,"Reconnecting",listen);
                        assert next.nextRecovery(next.reason,next.confirmedAt+60000)==step:"UI delay reset retry";
                        if(outcome==Outcome.STABLE_LOSS){
                            app.startRecovered=fresh->{
                                assert fresh.recoveryAttempt==step&&!fresh.retryingSetup;
                                try{startLocal(fresh,endpoint,listen);}
                                catch(Exception failure){throw new AssertionError(failure);}
                            };
                            return null;
                        }
                        app.prefs.putBoolean("notify",false);
                        app.syncTray();
                        heldInputs(app,next,true);
                        heldInputs(app,next,false);
                        assert app.accessory.downs==1&&app.accessory.ups==1;
                        app.connect();assert app.session==null&&app.recovery==null;
                        System.out.println("PASS EchoLink "+outcome+" listenOnly="+listen+" after audio, delayed OFF and UI, retry "+step*3+" s");
                        return null;
                    });
                    if(outcome==Outcome.STABLE_LOSS)verifyReplacement(app,proxy,next,listen);
                    return;
                }
                waitFor(()->app.session==null&&app.recovery==null,12);
                ui(()->{
                    assert app.desk.badge.getText().equals("OFFLINE");
                    String reason=switch(outcome){
                        case REASSIGNED->new EchoDirectory.StationChanged().getMessage();
                        case UNAVAILABLE->"EchoLink network unavailable";
                        case AUDIO->"EchoLink station disconnected";
                        default->throw new AssertionError(outcome);
                    };
                    assert app.lastFailure.equals(reason):app.lastFailure;
                    assert next.wasOnline==(outcome==Outcome.AUDIO);
                    System.out.println("PASS full EchoLink retry "+outcome+" · "+app.lastFailure);
                    return null;
                });
            }finally{ui(()->{
                if(app.recovery!=null)app.recovery.stop();
                if(app.session!=null)app.session.stop();
                app.session=null;app.dispose();return null;
            });}
        }
    }
    public static void main(String[] args){
        try{
            if(!WindowsEchoRetryTest.class.desiredAssertionStatus()||!Boolean.getBoolean("conduit.layoutTest")||
                System.getProperty("jdk.net.hosts.file")==null||
                !Arrays.equals(InetAddress.getAllByName("servers.echolink.org"),new InetAddress[]{InetAddress.getByName("192.0.2.1")}))
                throw new AssertionError("Run with isolated EchoLink test hosts");
            System.loadLibrary("relay");FlatDarkLaf.setup();Skin.theme();
            run(Outcome.EARLY_LOSS,false);
            run(Outcome.STABLE_LOSS,false);
            for(var outcome:Outcome.values())run(outcome,true);
            Conduit.profile.removeNode();System.exit(0);
        }catch(Throwable failure){failure.printStackTrace();System.exit(1);}
    }
}
