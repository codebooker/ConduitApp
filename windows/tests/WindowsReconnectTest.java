package local.relay.voice;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JList;

import com.formdev.flatlaf.FlatDarkLaf;
import java.net.*;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;

/** Private BrandMeister fixture. No public servers, real keys or voice transmission. */
public class WindowsReconnectTest extends Loop {
    Conduit app;
    static void fire(javax.swing.Timer timer){
        timer.stop();
        timer.getActionListeners()[0].actionPerformed(new java.awt.event.ActionEvent(timer,0,"retry"));
    }
    void cancellation()throws Exception{
        var st=app.station;
        // After the final retry, keep the confirmed favorite selected. The
        // optional correction must target the failed request, not that favorite.
        var exhausted=app.session=new Session(app,true);
        exhausted.link=st.create(exhausted);exhausted.destination=st.destination();
        exhausted.link.discardUnstarted();exhausted.active=false;exhausted.wasOnline=true;
        exhausted.recoveryAttempt=3;exhausted.switching=3100;
        app.finished("Switch unconfirmed");
        assert app.recovery==null&&app.session==null&&st.destination()==91;
        assert app.failedLogin!=null&&app.failedLogin.tune()&&app.failedLogin.destination()==3100;
        assert app.desk.face.getToolTipText(null).contains("BrandMeister · TG 3100");
        app.status("Ready to connect");
        assert app.failedLogin==null;
        javax.swing.Timer stale=null;
        for(int n=1;n<=3;n++){
            var old=app.session=new Session(app,true);
            old.link=st.create(old);old.stationBinding=st.binding();old.destination=st.destination();
            old.link.discardUnstarted();old.active=false;old.recoveryAttempt=n;
            app.finished("Network unavailable");
            if(n==3){assert app.recovery==null&&app.session==null;break;}
            var timer=app.recovery;
            assert timer.getInitialDelay()==3000*(n+1)&&!app.ptt.isEnabled();
            if(stale!=null){
                fire(stale);
                assert app.recovery==timer&&app.session==old;
            }
            app.connect();assert app.session==null&&app.recovery==null;
            stale=timer;
        }
        var old=app.session=new Session(app,true);
        old.link=st.create(old);old.stationBinding=st.binding();old.destination=st.destination();
        old.link.discardUnstarted();old.active=false;old.wasOnline=true;
        app.finished("Master stopped responding");
        fire(app.recovery);st.target.setText("3100");
    }
    void cancelledWhileChecking()throws Exception{
        var entered=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var worker=new java.util.concurrent.atomic.AtomicReference<Thread>();
        SwingUtilities.invokeAndWait(()->{
            var st=app.station;
            var old=app.session=new Session(app,true);
            try{old.link=st.create(old);}catch(Exception ex){throw new RuntimeException(ex);}
            old.stationBinding=st.binding();old.destination=st.destination();
            old.link.discardUnstarted();old.active=false;old.wasOnline=true;
            app.recoveryRoute=ignored->{
                worker.set(Thread.currentThread());entered.countDown();
                try{return resume.await(5,java.util.concurrent.TimeUnit.SECONDS);}
                catch(InterruptedException ex){throw new AssertionError(ex);}
            };
            app.finished("Master stopped responding");fire(app.recovery);
        });
        assert entered.await(2,java.util.concurrent.TimeUnit.SECONDS);
        SwingUtilities.invokeAndWait(()->app.desk.network.doClick(0));
        resume.countDown();worker.get().join(2000);
        SwingUtilities.invokeAndWait(()->{
            assert !worker.get().isAlive()&&app.session==null&&app.recovery==null&&!app.waitingForRoute;
            app.recoveryRoute=Session::recoveryRouteAvailable;
        });
        System.out.println("PASS cancel during a blocked route lookup suppresses late login");
    }
    static void awakeStability(Conduit ui){
        int cases=0;
        for(var mode:QuickTune.Mode.values())for(int slept:new int[]{0,60_000,3_600_000})
        for(int awake:new int[]{2_000,29_999,30_000})for(int attempt:new int[]{1,3}){
            long[] clock={100_000,10_000};
            var session=new Session(ui,true,mode,()->clock[1],()->clock[0]);
            session.recoveryAttempt=attempt;
            session.link=WindowsCallerLevelTest.radio(session);
            try{
                session.online();
                clock[0]+=awake+slept;clock[1]+=slept;
                if(mode==QuickTune.Mode.ECHOLINK)session.echoMediaEnded();
                else session.failed("Network unavailable");
                clock[0]+=1200;
                session.failed("Network unavailable");
                int expected=awake>=30_000?1:attempt==3?0:attempt+1;
                int actual=session.nextRecovery(session.reason);
                assert actual==expected:mode+" awake="+awake+" sleep="+slept+" retry="+attempt+
                    " expected="+expected+" actual="+actual;
                cases++;
            }finally{session.link.discardUnstarted();}
        }
        System.out.println("PASS "+cases+" awake-time retry boundaries across all radio modes");
    }
    void shortSessions()throws Exception{
        SwingUtilities.invokeAndWait(()->{
            var st=app.station;
            st.target.setText("91");st.listen.setSelected(true);st.secret.setText("fixture");
            assert st.host.getText().equals("127.0.0.1")&&st.current==QuickTune.Mode.BRANDMEISTER;
            app.connect();
        });
        byte[] original=null;
        for(int attempt=0;attempt<=3;attempt++){
            var group=login();
            if(original==null)original=group;
            assert Arrays.equals(original,group);
            var session=app.session;
            assert session.recoveryAttempt==attempt&&session.wasOnline&&session.listen;
            SwingUtilities.invokeAndWait(()->{assert session.pressTicket()==null&&session.sameStation();});
            // Inject loss after a real subscription, retaining the session's
            // normal termination, UI dispatch and replacement machinery.
            session.failed("Master stopped responding");
            session.stop();
            recv(1);
            if(attempt<3){
                int step=attempt+1;
                await(()->app.recovery!=null);
                SwingUtilities.invokeAndWait(()->{
                    assert app.session==session&&!app.ptt.isEnabled();
                    assert app.recovery.getInitialDelay()==3000*step;
                    assert session.nextRecovery(session.reason,session.confirmedAt+60000)==step;
                    fire(app.recovery);
                });
            }
        }
        await(()->app.session==null&&app.recovery==null);
        s.setSoTimeout(200);
        try{s.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("fourth repair");}
        catch(SocketTimeoutException expected){}
        System.out.println("PASS four short DMR sessions, 3/6/9 s timers, no fourth repair after delayed dispatch");
    }
    void displacedLogin()throws Exception{
        var address=InetAddress.getByName("127.0.0.1");
        long[] gateway={1,2,0};
        var path=new SetupPath(()->new long[][]{new long[0],gateway.clone()});
        SwingUtilities.invokeAndWait(()->{
            var st=app.station;
            st.target.setText("91");st.listen.setSelected(true);st.secret.setText("fixture");
            assert st.host.getText().equals("127.0.0.1");
            var old=app.session=new Session(app,true);
            try{old.link=st.create(old);}catch(Exception ex){throw new RuntimeException(ex);}
            assert old.link.setupPath instanceof SetupPath;
            old.link.setupPath=path;
            old.link.resolver=host->{gateway[2]++;return new InetAddress[]{address};};
            st.lock(true);old.start();
        });
        await(()->app.recovery!=null);
        s.setSoTimeout(150);
        try{s.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("Displaced DMR login sent identification");}
        catch(SocketTimeoutException expected){}
        s.setSoTimeout(4000);
        SwingUtilities.invokeAndWait(()->{
            var old=app.session;
            assert path.displaced()&&!old.wasOnline&&!old.link.isAlive()&&!old.link.reserve();
            assert old.pressTicket()==null&&!app.ptt.isEnabled();
            assert old.nextRecovery("Login declined",0)==0;
            fire(app.recovery);
        });
        recv(0);
        var retry=app.session;
        assert retry.link.setupPath instanceof SetupPath&&retry.link.setupPath!=path;
        assert retry.retryingSetup&&retry.nextRecovery("Network unavailable",0)==0;
        send(2,new byte[4]);recv(3);send(0,new byte[0]);
        var group=recv(0x901);send(0x901,group);
        await(()->retry.online);
        SwingUtilities.invokeAndWait(()->{
            assert app.recovery==null&&app.session==retry;
            assert retry.nextRecovery("Network unavailable",retry.confirmedAt+30000)==1;
            app.connect();
        });
        await(()->app.session==null);
        System.out.println("PASS IPv6 gateway changed during DMR DNS, no stale ID or PTT and one fresh login");
    }
    void displacedAgain()throws Exception{
        var router=new java.util.concurrent.atomic.AtomicLong(42);
        var path=new SetupPath(()->new long[][]{new long[]{1,router.get(),0},new long[0]});
        SwingUtilities.invokeAndWait(()->{
            var st=app.station;
            st.target.setText("91");st.listen.setSelected(false);st.secret.setText("fixture");
            assert st.host.getText().equals("127.0.0.1");
            var retry=app.session=new Session(app,false);
            try{retry.link=st.create(retry);}catch(Exception ex){throw new RuntimeException(ex);}
            retry.link.setupPath=path;
            retry.recoveryAttempt=1;retry.retryingSetup=true;
            st.lock(true);retry.start();
        });
        recv(0);send(2,new byte[4]);recv(3);send(0,new byte[0]);
        var group=recv(0x901);
        var retry=app.session;
        router.incrementAndGet();
        send(0x901,group);
        await(()->app.session==null||app.recovery!=null);
        SwingUtilities.invokeAndWait(()->{
            assert path.displaced()&&!retry.wasOnline&&retry.link.socket==null;
            assert !retry.link.enabled()&&!retry.link.reserve()&&retry.pressTicket()==null;
            // Offline Home may already offer a local microphone test.
            assert !app.ptt.isEnabled()||app.ptt.getText().equals("Hold Space to test"):app.ptt.getText();
            assert app.session==null&&app.recovery==null;
            app.station.listen.setSelected(true);
        });
        s.setSoTimeout(150);
        try{s.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("Extra login after second change");}
        catch(SocketTimeoutException expected){}
        System.out.println("PASS second gateway change at subscription ACK exhausts initial DMR retry, closed socket and no PTT");
    }
    void stalledRoute()throws Exception{
        var entered=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var worker=new java.util.concurrent.atomic.AtomicReference<Thread>();
        SwingUtilities.invokeAndWait(()->{
            var st=app.station;
            st.target.setText("91");st.listen.setSelected(true);st.secret.setText("fixture");
            assert st.host.getText().equals("127.0.0.1");
            var old=app.session=new Session(app,true);
            try{old.link=st.create(old);}catch(Exception ex){throw new RuntimeException(ex);}
            old.stationBinding=st.binding();old.destination=st.destination();
            old.link.discardUnstarted();old.active=false;old.wasOnline=true;
            app.recoveryRoute=ignored->{
                assert worker.compareAndSet(null,Thread.currentThread());
                entered.countDown();
                try{assert release.await(10,java.util.concurrent.TimeUnit.SECONDS);}
                catch(InterruptedException ex){throw new AssertionError(ex);}
                return false;
            };
            app.finished("Master stopped responding");fire(app.recovery);
        });
        try{
            assert entered.await(1,java.util.concurrent.TimeUnit.SECONDS);
            SwingUtilities.invokeAndWait(()->{
                app.desk.retryBadge(app.retryAt);
                assert app.desk.badge.getText().equals("CHECKING")&&!app.ptt.isEnabled();
            });
            s.setSoTimeout(4000);
            login();
            var recovered=app.session;
            assert worker.get().isAlive()&&recovered.listen&&recovered.recoveryAttempt==1;
            release.countDown();worker.get().join(1000);
            SwingUtilities.invokeAndWait(()->{
                assert !worker.get().isAlive()&&app.session==recovered&&app.recovery==null;
                assert app.history.stream().filter(line->line.endsWith("Route check unavailable · Trying connection")).count()==1;
                assert !app.waitingForRoute&&recovered.online&&!recovered.transmitting&&!app.ptt.isEnabled();
                app.connect();
            });
            await(()->app.session==null);
        }finally{
            release.countDown();
            SwingUtilities.invokeAndWait(()->app.recoveryRoute=Session::recoveryRouteAvailable);
        }
        System.out.println("PASS stalled Windows route query permits bounded local login and late no-route cannot pause it");
    }
    void await(BooleanSupplier condition)throws Exception{
        long until=System.nanoTime()+3_000_000_000L;
        boolean[] done={false};
        while(System.nanoTime()<until){
            SwingUtilities.invokeAndWait(()->done[0]=condition.getAsBoolean());
            if(done[0])return;
            Thread.sleep(20);
        }
        throw new AssertionError("Timeout: "+app.state.getText());
    }
    byte[] login()throws Exception{
        recv(0);send(2,new byte[4]);recv(3);send(0,new byte[0]);
        byte[] group=recv(0x901);send(0x901,group);
        await(()->app.session!=null&&app.session.online);
        return group;
    }
    void selectMissingSpeaker(){
        // Discovery removes disconnected endpoints once no longer selected.
        String missing="Conduit fixture missing speaker";
        var model=(javax.swing.DefaultComboBoxModel<String>)app.outputs.getModel();
        if(model.getIndexOf(missing)<0)app.outputs.addItem(missing);
        app.outputs.setSelectedItem(missing);
        assert missing.equals(app.speaker);
    }
    void speakerAfterNetwork()throws Exception{
        SwingUtilities.invokeAndWait(()->{
            var st=app.station;
            st.listen.setSelected(false);st.target.setText("91");st.secret.setText("fixture");
            assert st.host.getText().equals("127.0.0.1");
            selectMissingSpeaker();
            var old=app.session=new Session(app,false);
            try{old.link=st.create(old);}catch(Exception e){throw new RuntimeException(e);}
            old.stationBinding=st.binding();old.destination=st.destination();
            old.link.discardUnstarted();old.active=false;old.wasOnline=true;
            st.lock(true);app.finished("Master stopped responding");fire(app.recovery);
        });
        login();
        Session live=app.session;
        await(()->live.playback.missing&&app.desk.badge.getText().equals("AUDIO PAUSED"));
        SwingUtilities.invokeAndWait(()->{
            assert live.recoveryAttempt==1&&!live.listen&&!live.link.listenOnly&&!app.ptt.isEnabled();
            for(var input:TalkHold.Input.values()){
                live.talk(input,()->{throw new AssertionError("Reserved PTT with missing output");});
                assert !live.transmitting&&!live.hold.live(System.nanoTime());
            }
        });
        Thread.sleep(1200);
        assert live.online&&live.playback.missing&&live.link.isAlive();
        SwingUtilities.invokeAndWait(()->app.outputs.setSelectedIndex(0));
        if(AudioRoute.defaultSpeaker()!=0){
            await(()->!live.playbackPaused()&&app.ptt.isEnabled()&&app.desk.badge.getText().equals("READY"));
            assert app.session==live&&live.online&&!live.transmitting&&!live.hold.live(System.nanoTime());
            Object beforeRefresh=live.pressTicket();
            assert beforeRefresh!=null;
            // No capture worker or microphone. A successful device refresh
            // must preserve a hold, while a failed one must cancel it.
            live.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            SwingUtilities.invokeAndWait(app::refreshOutput);
            await(()->!live.playbackPaused());
            assert !live.acceptsPress(beforeRefresh)&&live.acceptsPress(live.pressTicket());
            assert live.hold.live(System.nanoTime())&&live.canFinishVoice();
            SwingUtilities.invokeAndWait(this::selectMissingSpeaker);
            await(()->live.playback.missing&&!app.ptt.isEnabled());
            assert !live.hold.live(System.nanoTime())&&!live.hold.canDrain()&&!live.canFinishVoice():"Speaker loss left TID keyed";
            long wall=System.currentTimeMillis(),elapsed=Master.now();
            SwingUtilities.invokeAndWait(()->app.outputs.setSelectedIndex(0));
            await(()->!live.playbackPaused()&&app.ptt.isEnabled());
            assert live.localPressTicket(wall)==null&&live.elapsedPressTicket(elapsed)==null;
            assert live==app.session&&live.online&&!live.hold.live(System.nanoTime())&&!live.hold.canDrain();
            System.out.println("PASS second speaker loss cancels simulated TID hold and tail, stale presses rejected after restore");
            System.out.println("PASS network before speaker, all PTT inputs locked, original DMR session ready without keying");
        }
        SwingUtilities.invokeAndWait(app::connect);
        await(()->app.session==null);
    }
    static final class TestMic {
        final java.util.concurrent.CountDownLatch stuck=new java.util.concurrent.CountDownLatch(1),
            resume=new java.util.concurrent.CountDownLatch(1),returned=new java.util.concurrent.CountDownLatch(1);
        volatile int starts,reads,closes;
        int frames=5;
        javax.sound.sampled.TargetDataLine line(String stall){
            var type=javax.sound.sampled.TargetDataLine.class;
            return (javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(
                type.getClassLoader(),new Class[]{type},(proxy,method,args)->{
                    assert !SwingUtilities.isEventDispatchThread();
                    if(method.getName().equals(stall)){
                        stuck.countDown();
                        try{resume.await(7,java.util.concurrent.TimeUnit.SECONDS);}
                        finally{returned.countDown();}
                    }
                    return switch(method.getName()){
                        case "open","stop"->null;
                        case "start"->{starts++;yield null;}
                        case "close"->{closes++;yield null;}
                        case "isOpen"->closes==0;
                        case "available"->reads<frames?640:0;
                        case "read"->{
                            java.nio.ByteBuffer.wrap((byte[])args[0]).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                                .putShort((int)args[1],(short)++reads);
                            yield args[2];
                        }
                        default->throw new AssertionError(method);
                    };
                });
        }
    }
    void micRecovery()throws Exception{
        var home=app.desk.check;var tests=app.audioTests;
        for(String phase:new String[]{"open","available","read","stop","close"}){
            boolean offline=phase.equals("read")||phase.equals("close");
            var capture=offline?tests.capture:home.capture;
            var input=capture.input;var guard=capture.guard;
            var old=new TestMic();var next=new TestMic();
            try{
                SwingUtilities.invokeAndWait(()->{
                    capture.guard=()->new MicGuard(()->1,Master::now);
                    capture.input=()->old.line(phase);
                    if(offline){
                        app.desk.showPage(3);app.desk.settings.setSelectedComponent(tests);tests.start();
                    }else home.start();
                });
                if(phase.equals("stop")||phase.equals("close")){
                    await(()->old.reads==5);
                    SwingUtilities.invokeAndWait(app::release);
                }
                assert old.stuck.await(1,java.util.concurrent.TimeUnit.SECONDS):phase;
                await(()->!home.busy&&!tests.capturing);
                SwingUtilities.invokeAndWait(()->{
                    String status=offline?tests.state.getText():app.state.getText();
                    assert status.contains("timed out")&&app.canTune():status;
                    assert old.returned.getCount()==1;
                    app.desk.showPage(0);
                    home.capture.guard=()->new MicGuard(()->1,Master::now);
                    home.capture.input=()->next.line("");
                    home.start();
                });
                await(()->next.reads==5);
                SwingUtilities.invokeAndWait(app::release);
                await(()->!home.busy);
                var result=home.audio;
                assert result!=null&&result.length>0&&next.closes==1:phase;
                old.resume.countDown();
                assert old.returned.await(1,java.util.concurrent.TimeUnit.SECONDS);
                await(()->old.closes==1);
                SwingUtilities.invokeAndWait(()->{
                    assert home.audio==result&&!home.busy&&!tests.capturing&&tests.sample==null;
                    if(phase.equals("open"))assert old.starts==0;
                    if(phase.equals("available"))assert old.reads==0;
                    home.audio=null;
                });
            }finally{
                old.resume.countDown();capture.input=input;capture.guard=guard;
                home.capture.input=app::input;home.capture.guard=()->new MicGuard(app.mic==null);
            }
        }
        System.out.println("PASS Home and offline mic stalls during open, available, read, stop and close, retry before stale return");
        var fixture=new TestMic();fixture.frames=800;
        var source=tests.capture.input;var route=tests.capture.guard;
        try{
            SwingUtilities.invokeAndWait(()->{
                app.desk.showPage(3);app.desk.settings.setSelectedComponent(tests);
                tests.capture.guard=()->new MicGuard(()->1,Master::now);
                tests.capture.input=()->fixture.line("");
                tests.start();assert tests.capturing;
                app.desk.muted=true; // Inspect the original without starting playback.
            });
            await(()->!tests.capturing);
            SwingUtilities.invokeAndWait(()->{
                assert !tests.processing&&fixture.closes==1&&fixture.reads==750;
                assert tests.sample.length==240000;
                for(int i=0;i<750;i++)assert tests.sample[i*320]==i+1;
            });
        }finally{
            SwingUtilities.invokeAndWait(()->{
                app.desk.muted=false;tests.capture.input=source;tests.capture.guard=route;
                app.desk.showPage(0);
            });
        }
        System.out.println("PASS offline retry retains all 750 ordered frames and stops at 15 seconds");
    }
    void codecRecovery()throws Exception{
        var page=app.audioTests;var output=page.output;
        short[] sample=new short[16000];
        for(int i=0;i<sample.length;i++)sample[i]=(short)(3000*Math.sin(i*.1));
        // Native DMR pads the last speech frame, so compare with its full render.
        var dmr=AudioTests.Version.BM;
        int expected=2*AudioTests.render(sample,dmr,dmr,dmr.mode.read(app.prefs),false,()->true).length;
        SwingUtilities.invokeAndWait(()->{
            app.desk.showPage(3);app.desk.settings.setSelectedComponent(page);
            page.sample=sample;
        });
        try{
            for(String phase:new String[]{"open","available","stop","position","drain","close"}){
                var old=new WindowsRecoveryTest.Endpoint();
                var next=new WindowsRecoveryTest.Endpoint();next.firstWrite=80;
                var waiting=new java.util.concurrent.CountDownLatch(1);
                var resume=new java.util.concurrent.CountDownLatch(1);
                Runnable stall=()->{
                    assert !SwingUtilities.isEventDispatchThread();
                    waiting.countDown();
                    try{resume.await(6,java.util.concurrent.TimeUnit.SECONDS);}
                    catch(InterruptedException e){throw new AssertionError(e);}
                };
                switch(phase){
                    case "open"->old.opening=stall;
                    case "available","stop"->old.query=stall;
                    case "position"->old.position=stall;
                    case "drain"->old.draining=stall;
                    case "close"->old.closing=stall;
                }
                try{
                    SwingUtilities.invokeAndWait(()->{
                        page.output=old::line;page.choose(AudioTests.Version.ORIGINAL);
                    });
                    assert waiting.await(2,java.util.concurrent.TimeUnit.SECONDS):phase;
                    if(phase.equals("position")){
                        await(()->!page.processing);
                        assert page.state.getText().contains("timed out"):page.state.getText();
                    }
                    SwingUtilities.invokeAndWait(()->{
                        if(phase.equals("stop")){
                            page.stop.doClick(0);
                            assert !page.processing&&!page.stop.isEnabled()&&page.sample==sample;
                        }
                        page.output=next::line;page.choose(AudioTests.Version.BM);
                        assert page.processing&&page.position==0&&page.stop.isEnabled();
                    });
                    await(()->!page.processing);
                    assert next.closes==1&&old.closes==0:phase;
                    assert old.format.matches(Session.IN)&&next.format.matches(Session.OUT);
                    assert expected>0&&next.accepted==expected:phase+" "+next.accepted;
                }finally{resume.countDown();}
                await(()->old.closes==1);
                if(phase.equals("open")||phase.equals("available")||phase.equals("stop"))assert old.accepted==0:phase;
                if(phase.equals("position"))assert old.accepted==640;
                SwingUtilities.invokeAndWait(()->{
                    assert page.sample==sample&&page.selected==AudioTests.Version.BM;
                    assert page.state.getText().equals("Ready to compare")&&!page.stop.isEnabled();
                });
            }
            System.out.println("PASS offline codec restart and Stop across delayed open, available, position, drain and close");
        }finally{
            SwingUtilities.invokeAndWait(()->{app.desk.showPage(0);page.output=output;});
        }
    }
    void speakerTest()throws Exception{
        var audio=app.replayAudio;
        var endpoint=new WindowsRecoveryTest.Endpoint();
        endpoint.capture=new java.io.ByteArrayOutputStream();
        var ready=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var flushed=new java.util.concurrent.atomic.AtomicBoolean();
        endpoint.flush=()->flushed.set(true);
        endpoint.afterWrite=()->{
            ready.countDown();
            try{release.await(4,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException e){throw new AssertionError(e);}
        };
        int gain=app.playbackGain,volume=app.volume;
        try{
            SwingUtilities.invokeAndWait(()->{
                assert app.session==null;
                app.playbackGain=Speaker.DB.length-1;app.volume=50;
                audio.testSpeakers(endpoint::line);
                assert app.testSpeakers.getText().equals("Stop test");
            });
            assert ready.await(1,java.util.concurrent.TimeUnit.SECONDS);
            SwingUtilities.invokeAndWait(()->{
                app.testSpeakers.doClick(0);
                assert !audio.active()&&app.testSpeakers.getText().equals("Test speakers");
                var session=app.session=new Session(app,true);
                session.transmitting=true;
                audio.testSpeakers(endpoint::line);assert !audio.active();
                session.transmitting=false;session.speaker="K1ABC";
                audio.testSpeakers(endpoint::line);assert !audio.active();
                app.session=null;
                app.desk.check.busy=true;
                audio.testSpeakers(endpoint::line);assert !audio.active();
                app.desk.check.busy=false;
            });
            release.countDown();await(()->endpoint.closes==1);
            assert endpoint.accepted==320&&flushed.get();
            endpoint.capture.reset();endpoint.accepted=0;endpoint.firstWrite=80;
            SwingUtilities.invokeAndWait(()->audio.testSpeakers(endpoint::line));
            await(()->!audio.active());
            assert endpoint.accepted==6400;
            var samples=java.nio.ByteBuffer.wrap(endpoint.capture.toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for(int i=0;i<3200;i++){
                short expected=(short)(4000*Math.sin(i*.4)*Math.sin(Math.PI*i/3200));
                assert samples.getShort()==expected/2;
            }
            System.out.println("PASS speaker test stop, flush, RX/TX and mic lockout, partial writes, volume without voice boost");
        }finally{release.countDown();app.playbackGain=gain;app.volume=volume;}
    }
    void replayRecovery()throws Exception{
        for(boolean source:new boolean[]{true,false}){
            var late=new WindowsRecoveryTest.Endpoint();
            var fresh=new WindowsRecoveryTest.Endpoint();
            var waiting=new java.util.concurrent.CountDownLatch(1);
            var resume=new java.util.concurrent.CountDownLatch(1);
            var returned=new java.util.concurrent.CountDownLatch(1);
            Runnable stall=()->{
                waiting.countDown();
                try{resume.await(3,java.util.concurrent.TimeUnit.SECONDS);}
                catch(InterruptedException e){throw new AssertionError(e);}
                finally{returned.countDown();}
            };
            if(!source)late.opening=stall;
            SwingUtilities.invokeAndWait(()->{
                var session=app.session=new Session(app,true);
                app.replayAudio.play(()->{if(source)stall.run();return new byte[640];},late::line);
                try{
                    assert waiting.await(1,java.util.concurrent.TimeUnit.SECONDS);
                    session.stream++;
                    SwingUtilities.invokeLater(app.replayAudio::stop);
                    resume.countDown();
                    assert returned.await(1,java.util.concurrent.TimeUnit.SECONDS);
                    Thread.sleep(150); // Keep the RX callback queued while the playback worker resumes.
                }catch(InterruptedException e){throw new AssertionError(e);}
                finally{resume.countDown();}
            });
            SwingUtilities.invokeAndWait(()->app.replayAudio.play(()->new byte[640],fresh::line));
            await(()->!app.replayAudio.active());
            assert late.accepted==0&&late.closes==(source?0:1);
            assert fresh.accepted==640&&fresh.closes==1;
            SwingUtilities.invokeAndWait(()->app.session=null);
        }
        System.out.println("PASS caller during delayed source and speaker open while Swing is stalled, zero stale bytes and fresh replay");
        var closing=new java.util.concurrent.CountDownLatch(1);
        var retire=new java.util.concurrent.CountDownLatch(1);
        var started=new java.util.concurrent.CountDownLatch(1);
        var proceed=new java.util.concurrent.CountDownLatch(1);
        var first=new WindowsRecoveryTest.Endpoint();
        var next=new WindowsRecoveryTest.Endpoint();
        first.closing=()->{
            assert !SwingUtilities.isEventDispatchThread();
            closing.countDown();
            try{retire.await(5,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException e){throw new AssertionError(e);}
        };
        next.query=()->{
            started.countDown();
            try{proceed.await(5,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException e){throw new AssertionError(e);}
        };
        try{
            SwingUtilities.invokeAndWait(()->app.replayAudio.play(()->new byte[320],first::line));
            assert closing.await(1,java.util.concurrent.TimeUnit.SECONDS);
            SwingUtilities.invokeAndWait(()->{
                assert app.desk.replaying()&&app.desk.replay.getText().equals("Stop replay");
                app.desk.replay();
                assert !app.desk.replaying();
                app.replayAudio.play(()->new byte[960],next::line);
            });
            assert started.await(1,java.util.concurrent.TimeUnit.SECONDS);
            retire.countDown();
            await(()->first.closes==1);
            SwingUtilities.invokeAndWait(()->{
                assert app.replayAudio.active();
                app.desk.mute();assert !app.replayAudio.active();app.desk.mute();
            });
            proceed.countDown();await(()->next.closes==1);
            assert next.accepted==0&&first.accepted==320;
            var partial=new WindowsRecoveryTest.Endpoint();partial.firstWrite=80;
            SwingUtilities.invokeAndWait(()->app.replayAudio.play(()->new byte[1920],partial::line));
            await(()->!app.replayAudio.active());
            assert partial.accepted==1920&&partial.closes==1;
            System.out.println("PASS blocked replay close, replacement, mute before first write and complete partial writes");
            if(Boolean.getBoolean("conduit.silentOutputCheck")){
                SwingUtilities.invokeAndWait(()->{
                    app.lastAudio=new byte[16000];app.desk.replay();assert app.desk.replaying();
                });
                await(()->!app.desk.replaying());
                SwingUtilities.invokeAndWait(()->{
                    assert !app.state.getText().startsWith("Playback "):app.state.getText();
                    app.lastAudio=null;
                });
                System.out.println("PASS one second of silent Home replay on Windows default audio");
            }
        }finally{retire.countDown();proceed.countDown();}
    }
    static void checkLabel(JComboBox<String> box,String expected){
        var rendered=(JLabel)box.getRenderer().getListCellRendererComponent(new JList<String>(),
            (String)box.getSelectedItem(),-1,false,false);
        assert expected.equals(rendered.getText()):rendered.getText();
        assert box.getAccessibleContext().getAccessibleName().endsWith(" · "+expected);
    }
    void mixerDiscovery()throws Exception{
        var entered=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var returned=new java.util.concurrent.CountDownLatch(1);
        String saved="TID-MIC saved but unplugged";
        var actual=new AudioRoute.Devices(java.util.List.of("USB mic"),java.util.List.of("TID-MIC speaker"));
        var timedOut=new java.util.concurrent.CountDownLatch(1);
        var late=new java.util.concurrent.CountDownLatch(1);
        var events=new java.util.concurrent.atomic.AtomicInteger();
        java.awt.event.ActionListener selection=e->events.incrementAndGet();
        try{
            SwingUtilities.invokeAndWait(()->{
                app.accessory.devices.addItem("T TID-MIC123456 P"+"A".repeat(64));
                app.scanAudio(()->{
                    entered.countDown();
                    try{release.await(7,java.util.concurrent.TimeUnit.SECONDS);}
                    catch(InterruptedException e){throw new AssertionError(e);}
                    finally{returned.countDown();}
                    return new AudioRoute.Devices(java.util.List.of("Stale"),java.util.List.of("Stale"));
                });
            });
            assert entered.await(1,java.util.concurrent.TimeUnit.SECONDS);
            SwingUtilities.invokeAndWait(()->{
                assert returned.getCount()==1:"Mixer enumeration blocked Swing";
                app.inputs.addItem(saved);app.inputs.setSelectedItem(saved);
                app.inputs.addActionListener(selection);app.outputs.addActionListener(selection);
                app.scanAudio(()->actual);
            });
            await(()->app.detectedAudio==actual);
            release.countDown();assert returned.await(1,java.util.concurrent.TimeUnit.SECONDS);
            SwingUtilities.invokeAndWait(()->{
                assert app.detectedAudio==actual&&app.inputs.getItemCount()==3;
                assert saved.equals(app.mic)&&saved.equals(app.inputs.getSelectedItem())&&saved.equals(app.prefs.get("input",""));
                assert app.accessory.audioStatus.getText().contains("Mic not found")&&app.accessory.audioStatus.getText().contains("Speaker found");
                checkLabel(app.inputs,"Not detected · "+saved);
                assert app.inputs.getToolTipText().contains("choose another microphone");
                checkLabel(app.outputs,"Windows default");
                app.scanAudio(()->{
                    try{timedOut.await(8,java.util.concurrent.TimeUnit.SECONDS);}
                    catch(InterruptedException e){throw new AssertionError(e);}
                    finally{late.countDown();}
                    return actual;
                });
            });
            Thread.sleep(1000);
            await(()->app.refreshDevices.getText().equals("Retry device scan"));
            SwingUtilities.invokeAndWait(()->{
                assert late.getCount()==1&&events.get()==0;
                app.inputs.removeActionListener(selection);app.outputs.removeActionListener(selection);
                assert app.detectedAudio==null&&saved.equals(app.mic)&&app.outputs.getItemCount()==2;
                checkLabel(app.inputs,"Couldn’t check devices · "+saved);
                checkLabel(app.outputs,"Windows default");
                app.scanAudio(()->new AudioRoute.Devices(java.util.List.of(saved),actual.outputs()));
            });
            await(()->app.detectedAudio!=null);
            SwingUtilities.invokeAndWait(()->{
                checkLabel(app.inputs,saved);
                assert saved.equals(app.mic)&&saved.equals(app.prefs.get("input",""));
                app.inputs.setSelectedIndex(0);
                String mic="Microphone (TID-MIC123456)",other="Speaker (TID-MIC654321)";
                app.detectedAudio=new AudioRoute.Devices(java.util.List.of(mic),java.util.List.of(other));
                app.inputs.addItem(mic);app.inputs.setSelectedItem(mic);
                assert app.accessory.audioStatus.getText().contains("Mic selected");
                assert app.accessory.audioStatus.getText().contains("Speaker not found");
                app.inputs.setSelectedIndex(0);
                assert app.accessory.audioStatus.getText().contains("Mic found");
                app.accessory.devices.removeAllItems();
                assert !app.accessory.audioStatus.getText().contains("Mic found");
                app.detectedAudio=null;
                app.refreshAudioDevices();
            });
            await(()->app.detectedAudio!=null);
            timedOut.countDown();assert late.await(1,java.util.concurrent.TimeUnit.SECONDS);
            SwingUtilities.invokeAndWait(()->{assert app.detectedAudio!=actual&&app.mic==null;});
            System.out.println("PASS stalled mixer discovery, latest scan wins, saved unplugged TID input, actual output and retry");
        }finally{release.countDown();timedOut.countDown();}
    }
    void delayedRefresh()throws Exception{
        var opens=new java.util.concurrent.atomic.AtomicInteger();
        var opening=new java.util.concurrent.CountDownLatch(1);
        var ready=new java.util.concurrent.CountDownLatch(1);
        try{
            SwingUtilities.invokeAndWait(()->{
                var st=app.station;
                st.listen.setSelected(false);st.host.setText("127.0.0.1:"+s.getLocalPort());
                st.secret.setText("fixture");st.target.setText("91");
                var live=app.session=new Session(app,false,st.current,()->{
                    if(opens.incrementAndGet()==2){
                        opening.countDown();
                        try{ready.await(2,java.util.concurrent.TimeUnit.SECONDS);}
                        catch(InterruptedException e){throw new AssertionError(e);}
                    }
                    return new WindowsRecoveryTest.Endpoint().line();
                },()->42,name->true);
                try{live.link=st.create(live);}catch(Exception e){throw new RuntimeException(e);}
                st.lock(true);app.inputs.setEnabled(false);live.start();
            });
            login();
            var live=app.session;
            Object ticket=live.pressTicket();assert ticket!=null;
            for(String action:new String[]{"speaker","missing","transmit","disconnect"}){
                var release=new java.util.concurrent.CountDownLatch(1);
                var devices=new AudioRoute.Devices(java.util.List.of("USB mic"),action.equals("missing")?java.util.List.of():java.util.List.of("Desk speaker"));
                try{
                    SwingUtilities.invokeAndWait(()->{
                        assert !app.inputs.isEnabled()&&app.outputs.isEnabled();
                        app.refreshAudioDevices(()->{
                            try{release.await(4,java.util.concurrent.TimeUnit.SECONDS);}
                            catch(InterruptedException e){throw new AssertionError(e);}
                            return devices;
                        });
                        assert !live.playback.changing():"Reopened before scan completed";
                        switch(action){
                            case "speaker"->{app.outputs.addItem("Desk speaker");app.outputs.setSelectedItem("Desk speaker");}
                            case "transmit"->{live.transmitting=true;app.desk.refresh();}
                            case "disconnect"->app.connect();
                        }
                    });
                    if(action.equals("speaker")){
                        assert opening.await(1,java.util.concurrent.TimeUnit.SECONDS);
                        SwingUtilities.invokeAndWait(()->{
                            assert app.desk.badge.getText().equals("AUDIO SETUP")&&!app.ptt.isEnabled();
                            assert app.ptt.getText().equals("Changing speaker…")&&!live.acceptsPress(ticket);
                        });
                        ready.countDown();
                        await(()->app.desk.badge.getText().equals("READY")&&app.ptt.isEnabled());
                        assert !live.acceptsPress(ticket)&&live.acceptsPress();
                    }
                    if(action.equals("disconnect"))await(()->app.session==null);
                }finally{release.countDown();}
                await(()->app.detectedAudio==devices);
                SwingUtilities.invokeAndWait(()->{
                    assert opens.get()==2&&!live.playback.changing()&&live.playback.route()==1:action;
                    assert "Desk speaker".equals(app.speaker);
                    checkLabel(app.outputs,action.equals("missing")?"Not detected · Desk speaker":"Desk speaker");
                    if(action.equals("transmit")){
                        assert live.transmitting&&app.desk.badge.getText().equals("End PTT");
                        live.transmitting=false;app.desk.refresh();
                    }
                });
            }
            System.out.println("PASS playback setup locks PTT, late mixer results preserve speaker change, TX and disconnect");
        }finally{
            ready.countDown();
            SwingUtilities.invokeAndWait(()->{if(app.session!=null)app.connect();});
            await(()->app.session==null);
            SwingUtilities.invokeAndWait(()->app.outputs.setSelectedIndex(0));
        }
    }
    void muteDuringWrite()throws Exception{
        var speaker=new WindowsRecoveryTest.Endpoint();
        var blocked=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var flushed=new java.util.concurrent.CountDownLatch(1);
        var heard=new java.util.concurrent.CountDownLatch(1);
        speaker.query=()->{
            blocked.countDown();
            try{assert resume.await(2,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException e){throw new AssertionError(e);}
        };
        speaker.flush=flushed::countDown;
        speaker.afterWrite=heard::countDown;
        try{
            SwingUtilities.invokeAndWait(()->{
                var st=app.station;
                st.listen.setSelected(false);st.host.setText("127.0.0.1:"+s.getLocalPort());
                st.secret.setText("fixture");st.target.setText("91");
                var live=app.session=new Session(app,false,st.current,speaker::line,()->42);
                try{live.link=st.create(live);}catch(Exception e){throw new RuntimeException(e);}
                st.lock(true);live.start();
            });
            login();
            var live=app.session;
            byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
            byte[] voice=new byte[27];voice[3]=8;
            send(0x911,header);send(0x920,voice);send(0x912,header);
            assert blocked.await(2,java.util.concurrent.TimeUnit.SECONDS);
            SwingUtilities.invokeAndWait(()->{app.desk.mute();app.lastAudio=null;});
            long before=live.stream;
            header[8]=6;
            send(0x911,header);send(0x920,voice);send(0x912,header);
            await(()->live.stream>before&&live.speaker.isEmpty()&&app.lastAudio!=null&&app.lastAudio.length>0);
            SwingUtilities.invokeAndWait(app.desk::mute);
            resume.countDown();
            assert !heard.await(150,java.util.concurrent.TimeUnit.MILLISECONDS):"Old speech escaped Mute";
            assert flushed.await(1,java.util.concurrent.TimeUnit.SECONDS)&&speaker.accepted==0;
            assert live==app.session&&live.online&&!live.playbackPaused();
            header[8]=7;
            send(0x911,header);send(0x920,voice);send(0x912,header);
            assert heard.await(2,java.util.concurrent.TimeUnit.SECONDS);
            System.out.println("PASS Mute flushes pending output, discards delayed and muted speech, resumes fresh DMR");
        }finally{
            resume.countDown();
            SwingUtilities.invokeAndWait(()->{if(app.desk.muted)app.desk.mute();if(app.session!=null)app.connect();});
            await(()->app.session==null);
        }
    }
    void pinnedLoss()throws Exception{
        var present=new java.util.concurrent.atomic.AtomicBoolean(true);
        var scans=new java.util.concurrent.atomic.AtomicInteger();
        var first=new WindowsRecoveryTest.Endpoint();
        var second=new WindowsRecoveryTest.Endpoint();
        var heard=new java.util.concurrent.CountDownLatch(1);
        second.afterWrite=heard::countDown;
        String name="Speaker (TID-MIC123456)";
        var presentDevices=new AudioRoute.Devices(java.util.List.of("Mic (TID-MIC123456)"),java.util.List.of(name));
        var emptyDevices=new AudioRoute.Devices(java.util.List.of(),java.util.List.of());
        var original=app.audioDiscovery;
        try{
            SwingUtilities.invokeAndWait(()->{
                app.audioDiscovery=()->present.get()?presentDevices:emptyDevices;
                app.accessory.devices.addItem("T TID-MIC123456 P"+"A".repeat(64));
                var st=app.station;
                st.listen.setSelected(false);st.host.setText("127.0.0.1:"+s.getLocalPort());
                st.secret.setText("fixture");st.target.setText("91");
                app.outputs.addItem(name);app.outputs.setSelectedItem(name);
                var live=app.session=new Session(app,false,st.current,()->{
                    if(!present.get())throw new javax.sound.sampled.LineUnavailableException();
                    return (first.closes==0?first:second).line();
                },()->42,selected->{
                    int scan=scans.incrementAndGet();
                    if(scan==1||scan==3)return false;
                    if(scan==4){
                        // The late negative must not count as a completed second miss.
                        try{Thread.sleep(600);}catch(InterruptedException e){Thread.currentThread().interrupt();}
                        return false;
                    }
                    return name.equals(selected)&&present.get();
                });
                try{live.link=st.create(live);}catch(Exception e){throw new RuntimeException(e);}
                st.lock(true);live.start();
            });
            login();
            var live=app.session;
            var ticket=live.pressTicket();assert ticket!=null&&first.open;
            long originalRoute=live.playback.route();
            live.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            await(()->scans.get()>=2);
            // A queued down expires in 300 ms, well before the next 750 ms
            // mixer poll. Check the actual line, route and held input instead.
            assert !live.acceptsPress(ticket)&&live.hold.live(System.nanoTime())&&live.acceptsPress()&&
                live.playback.route()==originalRoute&&first.open&&first.closes==0:
                "One transient miss retired a working speaker";
            await(()->scans.get()>=5);
            assert live.hold.live(System.nanoTime())&&live.acceptsPress()&&
                live.playback.route()==originalRoute&&first.open&&first.closes==0:
                "A timed-out second scan retired a working speaker";
            present.set(false); // isOpen stays true until the app retires this line.
            await(()->live.playback.missing&&!app.ptt.isEnabled()&&app.desk.badge.getText().equals("AUDIO PAUSED"));
            await(()->app.detectedAudio==emptyDevices);
            SwingUtilities.invokeAndWait(()->{
                checkLabel(app.outputs,"Not detected · "+name);
                assert app.accessory.audioStatus.getText().contains("Speaker not found");
                assert name.equals(app.prefs.get("output",""));
            });
            assert first.closes==1&&live.playback.route()!=originalRoute&&!live.hold.live(System.nanoTime())&&!live.canFinishVoice();
            assert live.link.isAlive()&&live.online&&live.pressTicket()==null;
            byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
            long before=live.stream;
            send(0x911,header);send(0x920,new byte[27]);send(0x912,header);
            await(()->live.stream>before&&live.speaker.isEmpty());
            present.set(true);
            await(()->!live.playbackPaused()&&app.ptt.isEnabled());
            await(()->app.detectedAudio==presentDevices);
            SwingUtilities.invokeAndWait(()->{
                checkLabel(app.outputs,name);
                assert app.accessory.audioStatus.getText().contains("Speaker selected");
                assert app.accessory.audioStatus.getText().contains("Mic found");
            });
            assert live==app.session&&live.link.isAlive()&&!live.acceptsPress(ticket)&&live.acceptsPress();
            assert name.equals(app.speaker)&&!live.hold.live(System.nanoTime());
            assert second.accepted==0&&live.queue.isEmpty();
            var idleTicket=live.pressTicket();
            present.set(false);
            await(()->live.playback.missing&&!app.ptt.isEnabled()&&app.desk.badge.getText().equals("AUDIO PAUSED"));
            assert second.closes==1&&live.pressTicket()==null;
            present.set(true);
            await(()->!live.playbackPaused()&&app.ptt.isEnabled());
            assert live==app.session&&live.online&&!live.acceptsPress(idleTicket)&&live.acceptsPress();
            assert second.accepted==0;
            header[8]=6;
            send(0x911,header);send(0x920,new byte[27]);send(0x912,header);
            assert heard.await(2,java.util.concurrent.TimeUnit.SECONDS)&&first.accepted==0;
            System.out.println("PASS pinned speaker loss updates Sound and TID labels, cancels TID, blocks stale presses and restores DMR on one login");
        }finally{
            SwingUtilities.invokeAndWait(()->{if(app.session!=null)app.connect();});
            await(()->app.session==null);
            SwingUtilities.invokeAndWait(()->{
                app.audioDiscovery=original;app.accessory.devices.removeAllItems();
                app.outputs.setSelectedIndex(0);
            });
        }
    }
    void stalledDefault(int stall)throws Exception{
        var blocked=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var returned=new java.util.concurrent.CountDownLatch(1);
        var heard=new java.util.concurrent.CountDownLatch(1);
        var probes=new java.util.concurrent.atomic.AtomicInteger();
        var opens=new java.util.concurrent.atomic.AtomicInteger();
        var endpoint=new java.util.concurrent.atomic.AtomicLong(42);
        try{
            SwingUtilities.invokeAndWait(()->{
                var st=app.station;
                st.listen.setSelected(false);st.host.setText("127.0.0.1:"+s.getLocalPort());
                st.secret.setText("fixture");st.target.setText("91");
                assert app.speaker==null;
                var live=app.session=new Session(app,false,st.current,()->{
                    opens.incrementAndGet();
                    var speaker=new WindowsRecoveryTest.Endpoint();
                    speaker.afterWrite=heard::countDown;
                    return speaker.line();
                },()->{
                    if(probes.incrementAndGet()!=stall)return endpoint.get();
                    blocked.countDown();
                    try{release.await(9,java.util.concurrent.TimeUnit.SECONDS);}
                    catch(InterruptedException e){throw new AssertionError(e);}
                    finally{returned.countDown();}
                    return 99;
                });
                try{live.link=st.create(live);}catch(Exception e){throw new RuntimeException(e);}
                st.lock(true);live.start();
            });
            login();
            var live=app.session;
            assert blocked.await(2,java.util.concurrent.TimeUnit.SECONDS);
            live.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            live.routeChanged(false);
            assert !live.hold.live(System.nanoTime())&&!live.hold.canDrain();
            await(()->!live.routeMissing&&probes.get()>stall&&!live.playbackPaused());
            assert returned.getCount()==1&&live.online&&live.link.isAlive();
            byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
            byte[] voice=new byte[27];voice[3]=8;
            send(0x911,header);send(0x920,voice);send(0x912,header);
            assert heard.await(2,java.util.concurrent.TimeUnit.SECONDS);
            int before=opens.get(),count=probes.get();
            release.countDown();assert returned.await(1,java.util.concurrent.TimeUnit.SECONDS);
            await(()->probes.get()>=count+2);
            assert opens.get()==before&&before==(stall==1?2:1):opens;
            endpoint.incrementAndGet();
            await(()->opens.get()==before+1&&!live.playbackPaused());
            assert app.session==live&&live.online&&!live.transmitting;
            System.out.println("PASS stalled default speaker query "+stall+", live DMR audio, route recovery and fresh endpoint change");
        }finally{
            release.countDown();
            SwingUtilities.invokeAndWait(()->{if(app.session!=null)app.connect();});
            await(()->app.session==null);
        }
    }
    void stalledSpeaker()throws Exception{
        var checking=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var tone=new WindowsRecoveryTest.Endpoint();
        tone.query=()->{
            checking.countDown();
            try{resume.await(5,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException e){throw new AssertionError(e);}
        };
        var blocked=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var heard=new java.util.concurrent.CountDownLatch(1);
        var retired=new java.util.concurrent.CountDownLatch(1);
        var first=new WindowsRecoveryTest.Endpoint();
        var second=new WindowsRecoveryTest.Endpoint();
        var devices=new java.util.ArrayDeque<>(java.util.List.of(first,second));
        first.query=()->{
            blocked.countDown();
            try{if(!release.await(8,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("no replacement");}
            catch(InterruptedException e){throw new AssertionError(e);}
        };
        first.closing=retired::countDown;
        second.afterWrite=heard::countDown;
        try{
            SwingUtilities.invokeAndWait(()->{
                var st=app.station;
                st.listen.setSelected(false);st.host.setText("127.0.0.1:"+s.getLocalPort());
                st.secret.setText("fixture");st.target.setText("91");
                var live=app.session=new Session(app,false,st.current,()->devices.remove().line());
                try{live.link=st.create(live);}catch(Exception e){throw new RuntimeException(e);}
                assert live.link.host.equals("127.0.0.1")&&live.link.port==s.getLocalPort();
                st.lock(true);live.start();
            });
            login();
            var live=app.session;
            var ticket=live.pressTicket();assert ticket!=null;
            byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
            byte[] voice=new byte[27];voice[3]=8;
            send(0x911,header);send(0x920,voice);send(0x912,header);
            assert blocked.await(2,java.util.concurrent.TimeUnit.SECONDS);
            await(()->live.playback.missing&&app.desk.badge.getText().equals("AUDIO PAUSED"));
            assert live.online&&live.link.isAlive()&&!live.acceptsPress()&&!app.ptt.isEnabled();
            await(()->!live.playbackPaused()&&app.ptt.isEnabled());
            assert app.session==live&&live.link.isAlive()&&live.online&&!live.acceptsPress(ticket);
            assert second.accepted==0;
            SwingUtilities.invokeAndWait(()->app.replayAudio.testSpeakers(tone::line));
            assert checking.await(1,java.util.concurrent.TimeUnit.SECONDS);
            var parked=new java.util.concurrent.CountDownLatch(1);
            var unpark=new java.util.concurrent.CountDownLatch(1);
            var toneClosed=new java.util.concurrent.CountDownLatch(1);
            tone.closing=toneClosed::countDown;
            SwingUtilities.invokeLater(()->{
                parked.countDown();
                try{unpark.await(4,java.util.concurrent.TimeUnit.SECONDS);}
                catch(InterruptedException e){throw new AssertionError(e);}
            });
            try{
                assert parked.await(1,java.util.concurrent.TimeUnit.SECONDS);
                long before=live.stream;
                header[8]=6;
                send(0x911,header);send(0x920,voice);send(0x912,header);
                assert heard.await(2,java.util.concurrent.TimeUnit.SECONDS);
                long until=System.nanoTime()+500_000_000L;
                while(!live.speaker.isEmpty()&&System.nanoTime()<until)Thread.sleep(4);
                assert live.stream>before&&live.speaker.isEmpty();
                resume.countDown();
                assert toneClosed.await(1,java.util.concurrent.TimeUnit.SECONDS);
                assert app.replayAudio.active()&&tone.accepted==0:"stale test played before Swing processed call";
            }finally{unpark.countDown();}
            await(()->!app.replayAudio.active());
            await(()->tone.closes==1);
            assert tone.accepted==0;
            System.out.println("PASS incoming DMR cancels a delayed speaker test and plays fresh voice on the recovered route");
            release.countDown();
            assert retired.await(1,java.util.concurrent.TimeUnit.SECONDS);
            assert first.accepted==0&&second.accepted==960;
            assert app.session==live&&live.online&&!live.playbackPaused();
            System.out.println("PASS DMR speaker stall, PTT lock and automatic fresh audio on the original login");
        }finally{
            resume.countDown();
            release.countDown();
            SwingUtilities.invokeAndWait(()->{if(app.session!=null)app.connect();});
            await(()->app.session==null);
        }
    }
    void runTest()throws Exception{
        try(var socket=new DatagramSocket(54006,InetAddress.getByName("127.0.0.1"))){
            s=socket;s.setSoTimeout(9000);
            SwingUtilities.invokeAndWait(()->{
                try{
                    FlatDarkLaf.setup();Skin.theme();app=new Conduit();
                    awakeStability(app);
                    var st=app.station;
                    st.mode.setSelectedIndex(QuickTune.Mode.BRANDMEISTER.ordinal());
                    st.call.setText("N0ABC");st.id.setText("1234567");st.host.setText("127.0.0.1");
                    st.secret.setText("fixture");st.target.setText("91");st.listen.setSelected(true);
                    var first=app.session=new Session(app,true);first.link=st.create(first);
                    assert first.link.host.equals("127.0.0.1")&&first.link.listenOnly;
                    assert first.nextRecovery("Network unavailable",0)==0;
                    for(int i=1;i<=3;i++){
                        first.recoveryAttempt=i;
                        assert first.nextRecovery("Network unavailable",0)==(i==3?0:i+1);
                        assert first.nextRecovery("Login declined",0)==0;
                        assert first.nextRecovery("EchoLink logout unconfirmed",0)==0;
                    }
                    for(boolean stable:new boolean[]{false,true}){
                        var ended=new Session(app,true);
                        ended.wasOnline=true;ended.recoveryAttempt=3;
                        ended.confirmedAt=Session.awakeMillis()-(stable?30000:0);
                        ended.failed("Master stopped responding");
                        ended.failed("Network unavailable");
                        assert ended.nextRecovery(ended.reason,ended.confirmedAt+60000)==(stable?1:0):
                            "delayed dispatch changed exhausted DMR budget";
                    }
                    first.wasOnline=true;first.confirmedAt=100;
                    assert first.nextRecovery("IAX connection lost",30099)==0;
                    assert first.nextRecovery("IAX connection lost",30100)==1;
                    first.manual=true;assert first.nextRecovery("IAX connection lost",30100)==0;
                    first.manual=first.wasOnline=false;first.confirmedAt=Long.MIN_VALUE;first.recoveryAttempt=0;
                    st.lock(true);app.inputs.setEnabled(false);first.start();
                }catch(Exception e){throw new RuntimeException(e);}
            });
            byte[] confirmed=login();
            Session original=app.session;
            SwingUtilities.invokeAndWait(()->{
                assert app.outputs.isEnabled()&&!app.inputs.isEnabled();
                app.refreshAudioDevices();
                app.inspectAudio();app.inspectAudio();
            });
            await(()->original.playback.route()>0);
                assert app.session==original&&original.online&&original.link.isAlive();
            System.out.println("PASS refresh playback without replacing the connected DMR session");
            SwingUtilities.invokeAndWait(()->{
                original.transmitting=true;app.desk.refresh();assert !app.outputs.isEnabled();
                original.transmitting=false;app.desk.refresh();
                selectMissingSpeaker();
            });
            await(()->original.playback.missing&&app.desk.badge.getText().equals("AUDIO PAUSED"));
            assert app.session==original&&original.online&&!original.transmitting;
            SwingUtilities.invokeAndWait(()->app.outputs.setSelectedIndex(0));
            if(AudioRoute.defaultSpeaker()!=0){
                await(()->!original.playback.missing&&!original.playback.changing()&&app.desk.badge.getText().equals("LISTEN ONLY"));
                assert app.session==original&&original.online&&original.link.isAlive()&&app.speaker==null;
                System.out.println("PASS missing named output stays silent, return to default without a new login");
            }else System.out.println("No default endpoint available for restoration check");
            SwingUtilities.invokeAndWait(()->{
                app.tune(3100);assert app.session.switching==3100&&!app.ptt.isEnabled();
            });
            byte[] pending=recv(0x901);assert !Arrays.equals(confirmed,pending);
            send(0x901,pending);assert Arrays.equals(confirmed,recv(0x902));
            // Drop the unsubscribe ACK. Only the last confirmed group may be restored.
            for(;;){
                var packet=new DatagramPacket(new byte[512],512);s.receive(packet);
                int type=java.nio.ByteBuffer.wrap(packet.getData()).order(java.nio.ByteOrder.LITTLE_ENDIAN).getShort(8);
                if(type==1)break;
                assert type==0:"Unexpected packet during switch "+type;
            }
            await(()->app.recovery!=null);
            var checks=new java.util.concurrent.atomic.AtomicInteger();
            SwingUtilities.invokeAndWait(()->{
                assert app.station.destination()==91&&!app.ptt.isEnabled();
                assert app.state.getText().contains("Returning");
                String message=app.desk.face.getAccessibleContext().getAccessibleName();
                assert message.contains("BrandMeister · TG 3100")&&message.contains("Returning to TG 91"):message;
                assert app.lastFailure.equals("BrandMeister · TG 3100 · Switch unconfirmed"):app.lastFailure;
                var history=new ConnectionHistory(app);
                history.refresh();
                assert history.details.getText().contains(app.lastFailure)&&!history.review.isVisible();
                history.dispose();
                assert original.recoveryPeer!=null&&original.recoveryPeer.isLoopbackAddress();
                assert original.recoveryRouteAvailable();
                app.recoveryRoute=old->{checks.incrementAndGet();return false;};
                fire(app.recovery);
            });
            await(()->app.waitingForRoute&&app.desk.badge.getText().equals("NO ROUTE"));
            int gap=Boolean.getBoolean("conduit.longOutage")?21000:2200;
            s.setSoTimeout(gap);
            try{s.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("Dialed without a route");}
            catch(SocketTimeoutException expected){}finally{s.setSoTimeout(9000);}
            SwingUtilities.invokeAndWait(()->{
                assert checks.get()>=2&&app.session==original&&original.recoveryAttempt==0;
                assert app.waitingForRoute&&!app.ptt.isEnabled()&&app.desk.network.getText().equals("Cancel retry");
                String message=app.desk.face.getToolTipText(null);
                assert message.contains("TG 3100")&&message.contains("Waiting for network")&&message.contains("TG 91"):message;
                assert app.history.stream().filter(line->line.endsWith("Waiting for network")).count()==1;
                app.recoveryRoute=Session::recoveryRouteAvailable;
            });
            assert Arrays.equals(confirmed,login());
            System.out.println("PASS "+gap+" ms simulated outage, "+checks+" route checks, no extra login or lost retry");
            SwingUtilities.invokeAndWait(()->{
                var live=app.session;
                assert !app.waitingForRoute;
                assert live.recoveryAttempt==1&&live.listen&&!live.transmitting&&!app.ptt.isEnabled();
                assert live.sameStation()&&live.link.refreshDns();
                assert !app.desk.face.getToolTipText(null).contains("3100")&&app.failedLogin==null;
                assert app.lastFailure.contains("TG 3100")&&live.link.tg==91;
                app.connect();
            });
            await(()->app.session==null);
            SwingUtilities.invokeAndWait(()->{
                assert app.recovery==null;
                try{cancellation();}catch(Exception e){throw new RuntimeException(e);}
            });
            await(()->app.session==null&&app.recovery==null&&app.state.getText().contains("Station changed"));
            cancelledWhileChecking();
        }
        try(var socket=new DatagramSocket(54006,InetAddress.getByName("127.0.0.1"))){
            s=socket;seq=0;
            s.setSoTimeout(5000);shortSessions();
        }
        try(var socket=new DatagramSocket(54006,InetAddress.getByName("127.0.0.1"))){
            s=socket;seq=0;
            displacedLogin();
        }
        try(var socket=new DatagramSocket(54006,InetAddress.getByName("127.0.0.1"))){
            s=socket;s.setSoTimeout(4000);seq=0;
            displacedAgain();
        }
        try(var socket=new DatagramSocket(54006,InetAddress.getByName("127.0.0.1"))){
            s=socket;seq=0;
            stalledRoute();
        }
        try(var socket=new DatagramSocket(54006,InetAddress.getByName("127.0.0.1"))){
            s=socket;s.setSoTimeout(9000);
            speakerAfterNetwork();
        }
        mixerDiscovery();
        micRecovery();
        codecRecovery();
        speakerTest();
        replayRecovery();
        try(var socket=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=socket;s.setSoTimeout(4000);seq=0;delayedRefresh();
        }
        try(var socket=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=socket;s.setSoTimeout(4000);seq=0;muteDuringWrite();
        }
        try(var socket=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=socket;s.setSoTimeout(4000);seq=0;pinnedLoss();
        }
        for(int stall:new int[]{1,2})try(var socket=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=socket;s.setSoTimeout(2500);seq=0;
            stalledDefault(stall);
        }
        try(var socket=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=socket;s.setSoTimeout(4000);seq=0;
            stalledSpeaker();
            SwingUtilities.invokeAndWait(app::dispose);
        }
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsReconnectTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");new WindowsReconnectTest().runTest();
            System.out.println("PASS lost DMR switch ACK, confirmed group recovery, listen lock, bounded retries and rearm");
        }catch(Throwable t){t.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
