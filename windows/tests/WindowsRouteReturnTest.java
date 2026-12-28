package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import static local.relay.voice.WindowsReconnectTest.fire;

/** Local BrandMeister login, fake microphone and injected route availability. */
public final class WindowsRouteReturnTest {
    static final WindowsReconnectTest fixture=new WindowsReconnectTest();
    static final AtomicInteger starts=new AtomicInteger();
    static Conduit app;
    static Session parked()throws Exception{
        var saved=new AtomicReference<Session>();
        SwingUtilities.invokeAndWait(()->{
            try{
                var st=app.station;
                var old=app.session=new Session(app,false);
                old.link=st.create(old);old.stationBinding=st.binding();old.destination=st.destination();
                old.link.discardUnstarted();old.active=false;old.wasOnline=true;
                app.recoveryRoute=ignored->false;
                app.finished("Master stopped responding");
                saved.set(old);
                focus();
                assert app.recovery.getInitialDelay()==3000:"focus bypassed login backoff";
                fire(app.recovery);
            }catch(Exception failure){throw new AssertionError(failure);}
        });
        fixture.await(()->app.waitingForRoute&&app.recovery.isRunning());
        return saved.get();
    }
    static void blocked()throws Exception{
        var old=parked();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var worker=new AtomicReference<Thread>();
        try{
            SwingUtilities.invokeAndWait(()->{
                app.recoveryRoute=s->{
                    worker.set(Thread.currentThread());entered.countDown();
                    try{assert release.await(4,TimeUnit.SECONDS);}
                    catch(InterruptedException failure){throw new AssertionError(failure);}
                    return true;
                };
                fire(app.recovery);
            });
            assert entered.await(1,TimeUnit.SECONDS);
            SwingUtilities.invokeAndWait(()->{
                var timer=app.recovery;
                app.checkRecoveryRoute(timer,old,1);
                assert starts.get()==0&&app.session==old&&app.waitingForRoute:"duplicate check bypassed pending route";
                app.connect();
            });
        }finally{release.countDown();}
        worker.get().join(2000);
        SwingUtilities.invokeAndWait(()->{assert app.session==null&&app.recovery==null&&starts.get()==0;});
        System.out.println("PASS duplicate route check stays parked and cancellation discards a late positive reply");
    }
    static void focus(){
        var event=new java.awt.event.WindowEvent(app,java.awt.event.WindowEvent.WINDOW_GAINED_FOCUS);
        for(var handler:app.getWindowFocusListeners())handler.windowGainedFocus(event);
    }
    static void signal(TalkHold.Input input){
        if(input==null)focus();
        else app.accessory.event(app.accessory.generation,true,true);
    }
    static void returnFromOutage(TalkHold.Input input)throws Exception{
        var old=parked();
        var calls=new AtomicInteger();
        var count=starts.get();
        var opens=new AtomicInteger();
        var mic=new Session.Microphone(){
            public MicGuard guard(String name)throws java.io.IOException{return new MicGuard(()->1,Master::now);}
            public javax.sound.sampled.TargetDataLine line(String name)throws java.io.IOException{
                opens.incrementAndGet();throw new java.io.IOException("Fixture stops before recording");
            }
        };
        var button=app.accessory;
        SwingUtilities.invokeAndWait(()->{
            app.startRecovered=next->{
                try{
                    var field=Session.class.getDeclaredField("microphone");
                    field.setAccessible(true);field.set(next,mic);
                    assert field.get(next)==mic&&next.link.host.equals("127.0.0.1");
                    starts.incrementAndGet();next.start();
                }catch(ReflectiveOperationException failure){throw new AssertionError(failure);}
            };
            // Keep the passive poll out of this test. Only the focus or
            // button event should wake it. No adapter notification or sleep.
            app.recovery.setInitialDelay(20_000);app.recovery.restart();
            app.recoveryRoute=owner->{assert owner==old;calls.incrementAndGet();return true;};
            if(input!=null){button.source=input;button.testing=false;button.ready=true;}
            for(int n=0;n<16;n++)signal(input);
        });
        fixture.login();
        Thread.sleep(8);
        SwingUtilities.invokeAndWait(()->{
            var fresh=app.session;
            assert calls.get()==1&&starts.get()==count+1&&fresh.recoveryAttempt==1;
            assert !fresh.listen&&fresh.acceptsPress()&&app.recovery==null;
            for(int n=0;n<16;n++)signal(input);
            WindowsPttTest.dispatchPending();
            assert !fresh.transmitting&&!fresh.hold.live(System.nanoTime())&&button.owner==null&&opens.get()==0;
            if(input!=null){
                assert button.physical;
                button.event(button.generation,false,true);
                button.event(button.generation,true,true);
                WindowsPttTest.dispatchPending();
                assert button.owner==fresh;
            }
        });
        if(input!=null){
            fixture.await(()->opens.get()==1&&!app.session.transmitting);
            SwingUtilities.invokeAndWait(()->{
                button.event(button.generation,false,true);
                button.close();
            });
        }
        SwingUtilities.invokeAndWait(app::connect);
        fixture.recv(1);
        fixture.await(()->app.session==null&&app.recovery==null);
        assert opens.get()==(input==null?0:1);
        System.out.println("PASS "+(input==null?"foreground":input)+" without sleep, one recovery, no automatic TX");
    }
    static void stillOffline()throws Exception{
        var old=parked();
        var checks=new AtomicInteger();
        SwingUtilities.invokeAndWait(()->{
            app.recoveryRoute=s->{checks.incrementAndGet();return false;};
            focus();
        });
        fixture.await(()->checks.get()==1&&app.recovery.isRunning());
        SwingUtilities.invokeAndWait(()->{
            for(int i=0;i<16;i++)focus();
            assert app.recovery.getInitialDelay()==1000&&checks.get()==1;
            assert app.session==old&&!app.ptt.isEnabled();
            app.connect();
        });
        assert starts.get()==0;
        System.out.println("PASS repeat activation while offline preserves passive poll and cancellation");
    }
    static void cancelQueued()throws Exception{
        var old=parked();
        var checks=new AtomicInteger();
        SwingUtilities.invokeAndWait(()->{
            var timer=app.recovery;
            app.recoveryRoute=s->{checks.incrementAndGet();return true;};
            focus();
            assert timer.getInitialDelay()==0;
            app.connect();
            // Deliver an already queued callback from the cancelled timer.
            fire(timer);
            app.requestRouteCheck(old);
        });
        SwingUtilities.invokeAndWait(()->{
            assert app.session==null&&app.recovery==null&&checks.get()==0&&starts.get()==0;
        });
        System.out.println("PASS cancellation before queued foreground read, original delay preserved");
    }
    static void queuedAnswer()throws Exception{
        var old=parked();
        var worker=new AtomicReference<Thread>();
        var calls=new AtomicInteger();
        var entered=new CountDownLatch(1);
        SwingUtilities.invokeAndWait(()->{
            app.recoveryRoute=s->{
                calls.incrementAndGet();worker.set(Thread.currentThread());entered.countDown();return false;
            };
            var timer=app.recovery;
            fire(timer);
            // Finish the worker while Swing cannot yet apply its answer.
            try{
                assert entered.await(1,TimeUnit.SECONDS);
                worker.get().join(1000);assert !worker.get().isAlive();
            }catch(InterruptedException failure){throw new AssertionError(failure);}
            app.checkRecoveryRoute(timer,old,1);
            assert app.waitingForRoute&&app.session==old;
        });
        fixture.await(()->app.recovery.isRunning());
        SwingUtilities.invokeAndWait(()->{
            assert calls.get()==1&&starts.get()==0;
            app.connect();
        });
        System.out.println("PASS one query between native route completion and delayed UI delivery");
    }
    static void audioReturn()throws Exception{
        for(boolean cancel:new boolean[]{false,true,false}){
            var old=parked();
            var checks=new AtomicInteger();
            int before=starts.get();
            var missing=new AudioRoute.Devices(java.util.List.of(),java.util.List.of());
            var present=new AudioRoute.Devices(java.util.List.of("Fixture mic"),java.util.List.of("Fixture speaker"));
            SwingUtilities.invokeAndWait(()->app.scanAudio(()->missing));
            fixture.await(()->app.detectedAudio==missing);
            Thread.sleep(100);
            SwingUtilities.invokeAndWait(()->{
                assert !old.online&&app.waitingForRoute;
                app.recoveryRoute=s->{checks.incrementAndGet();return true;};
                app.scanAudio(()->present);
                if(cancel)app.connect();
            });
            fixture.await(()->app.detectedAudio==present);
            if(cancel){
                Thread.sleep(1100);
                SwingUtilities.invokeAndWait(()->{
                    assert app.session==null&&app.recovery==null&&checks.get()==0&&starts.get()==before;
                });
            }else{
                fixture.await(()->starts.get()>before);
                SwingUtilities.invokeAndWait(()->{
                    assert starts.get()==before+1&&checks.get()==1&&app.session!=old&&!app.session.transmitting;
                    app.session=null;app.finished("Disconnected");
                });
            }
        }
        System.out.println("PASS passive Windows poll after audio-only return, cancellation and second outage");
    }
    static void delayedData()throws Exception{
        for(boolean cancel:new boolean[]{true,false}){
            var old=parked();
            var usable=new java.util.concurrent.atomic.AtomicBoolean();
            var successes=new AtomicInteger();
            var checks=new AtomicInteger();
            int before=starts.get();
            var missing=new AudioRoute.Devices(java.util.List.of(),java.util.List.of());
            var present=new AudioRoute.Devices(java.util.List.of("New mic"),java.util.List.of("New speaker"));
            SwingUtilities.invokeAndWait(()->app.scanAudio(()->missing));
            fixture.await(()->app.detectedAudio==missing);
            SwingUtilities.invokeAndWait(()->{
                app.recoveryRoute=s->{
                    assert s==old;
                    checks.incrementAndGet();
                    if(!usable.get())return false;
                    successes.incrementAndGet();
                    return true;
                };
                app.scanAudio(()->present);
            });
            fixture.await(()->app.detectedAudio==present);
            Thread.sleep(400);
            SwingUtilities.invokeAndWait(WindowsRouteReturnTest::focus);
            fixture.await(()->checks.get()>=1&&app.recovery.isRunning());
            SwingUtilities.invokeAndWait(()->{
                assert app.session==old&&app.waitingForRoute&&starts.get()==before;
                if(cancel)app.connect();
            });
            Thread.sleep(800);
            int failed=checks.get();
            usable.set(true); // No further focus, PTT or device notifications.
            if(cancel){
                Thread.sleep(1100);
                SwingUtilities.invokeAndWait(()->{
                    assert app.session==null&&app.recovery==null&&checks.get()==failed&&starts.get()==before;
                });
            }else{
                fixture.await(()->starts.get()>before);
                SwingUtilities.invokeAndWait(()->{
                    assert successes.get()==1&&starts.get()==before+1&&app.session!=old&&!app.session.transmitting;
                    app.session=null;app.finished("Disconnected");
                });
            }
        }
        System.out.println("PASS unusable route after device return, silent recovery after first poll and cancellation");
    }
    static void timeout()throws Exception{
        var old=parked();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var worker=new AtomicReference<Thread>();
        int before=starts.get();
        try{
            SwingUtilities.invokeAndWait(()->{
                app.recoveryRoute=s->{
                    worker.set(Thread.currentThread());entered.countDown();
                    try{assert release.await(6,TimeUnit.SECONDS);}
                    catch(InterruptedException failure){throw new AssertionError(failure);}
                    return false;
                };
                focus();
            });
            assert entered.await(1,TimeUnit.SECONDS);
            SwingUtilities.invokeAndWait(()->{
                for(int i=0;i<16;i++)focus();
                assert app.session==old&&starts.get()==before;
            });
            fixture.await(()->starts.get()==before+1);
        }finally{release.countDown();}
        worker.get().join(2000);
        SwingUtilities.invokeAndWait(()->{
            assert starts.get()==before+1&&app.session!=old&&app.session.online&&app.recovery==null;
            app.session=null;app.finished("Disconnected");
        });
        System.out.println("PASS stalled foreground read uses bounded timeout, late negative answer ignored");
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsRouteReturnTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            SwingUtilities.invokeAndWait(()->{
                try{
                    FlatDarkLaf.setup();Skin.theme();app=fixture.app=new Conduit();
                    var st=app.station;
                    st.mode.setSelectedIndex(QuickTune.Mode.BRANDMEISTER.ordinal());
                    st.call.setText("N0ABC");st.id.setText("1234567");st.host.setText("127.0.0.1");
                    st.secret.setText("fixture");st.target.setText("91");st.listen.setSelected(false);
                    app.startRecovered=next->{
                        starts.incrementAndGet();next.link.discardUnstarted();
                        next.wasOnline=next.online=true;next.invalidatePresses();app.desk.refresh();
                    };
                }catch(Exception failure){throw new AssertionError(failure);}
            });
            blocked();
            stillOffline();
            cancelQueued();
            queuedAnswer();
            timeout();
            audioReturn();
            delayedData();
            try(var socket=new java.net.DatagramSocket(54006,java.net.InetAddress.getByName("127.0.0.1"))){
                fixture.s=socket;socket.setSoTimeout(5000);
                returnFromOutage(null);
                for(var input:new TalkHold.Input[]{TalkHold.Input.TID,TalkHold.Input.AINA,TalkHold.Input.CONTROLLER})
                    returnFromOutage(input);
            }
            SwingUtilities.invokeAndWait(app::dispose);
            Conduit.profile.removeNode();
            System.exit(0);
        }catch(Throwable failure){failure.printStackTrace();System.exit(1);}
    }
}
