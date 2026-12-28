package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.net.*;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;

// Exercise the real reconnect timer and UDP subscription against localhost only.
public final class MacReconnectTest extends Loop {
    Conduit app;
    volatile boolean present,stall,stuckOpen;
    volatile int scans;
    final java.util.concurrent.CountDownLatch entered=new java.util.concurrent.CountDownLatch(1);
    final java.util.concurrent.CountDownLatch resume=new java.util.concurrent.CountDownLatch(1);
    volatile int attempts,written,closed,flushes,nonzero;
    javax.sound.sampled.SourceDataLine output()throws javax.sound.sampled.LineUnavailableException{
        attempts++;
        if(!present)throw new javax.sound.sampled.LineUnavailableException();
        var type=javax.sound.sampled.SourceDataLine.class;
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},
            (proxy,method,args)->switch(method.getName()){
                case "isOpen"->stuckOpen||present;
                case "open","start"->null;
                case "flush"->{flushes++;yield null;}
                case "close"->{closed++;yield null;}
                case "getBufferSize"->4800;
                case "available"->{
                    if(stall){
                        stall=false;
                        entered.countDown();
                        if(!resume.await(6,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError();
                    }
                    yield 4800;
                }
                case "write"->{
                    int accepted=Math.min(80,(int)args[2]);
                    int offset=(int)args[1];
                    for(int i=0;i<accepted;i++)if(((byte[])args[0])[offset+i]!=0)nonzero++;
                    written+=accepted;yield accepted;
                }
                default->throw new AssertionError(method.getName());
            }));
    }
    void setupPaths()throws Exception{
        for(String target:new String[]{"REF001 C","XRF001 C","YSF 23","P25 10200","NXDN 31313","M17-M17 C"}){
            int destination=QuickTune.parse(target);
            var mode=QuickTune.retryMode(destination);
            var station=new Station(mode);
            station.call.setText("N0ABC");station.id.setText(mode==QuickTune.Mode.NXDN?"1234":"1234567");
            Object previous=null;
            for(int attempt=0;attempt<2;attempt++){
                var session=new Session(app,true,mode);
                var client=station.create(session,destination,false);
                try{
                    assert client.setupPath instanceof MacPath.Dial&&client.setupPath!=previous:target;
                    previous=client.setupPath;
                }finally{client.discardUnstarted();}
            }
        }
        var sleep=new java.util.concurrent.atomic.AtomicLong();
        var listener=new Session(app,true,QuickTune.Mode.BRANDMEISTER,sleep::get);
        var radio=new Master("N0ABC",1234567,"127.0.0.1",54006,91,"fixture".getBytes(),listener);
        try{
            var dial=radio.new DmrDial();
            long start=dial.beginLoginPhase();
            dial.beginSwitchStep();
            assert !dial.switchExpired()&&!dial.loginExpired(start);
            sleep.set(5000);assert dial.switchExpired()&&!dial.loginExpired(start);
            sleep.set(16000);assert dial.loginExpired(start);
            assert listener.elapsedTimeMs()-start<5000;
        }finally{radio.discardUnstarted();}
        System.out.println("PASS Mac reflector retry isolation and sleep-aware DMR login and retune clocks");
        for(var mode:new QuickTune.Mode[]{QuickTune.Mode.IAX,QuickTune.Mode.NODE,QuickTune.Mode.ASL,QuickTune.Mode.ECHOLINK}){
            var st=new Station(mode);
            st.call.setText("N0ABC");st.id.setText("54321");st.secret.setText("fixture");
            st.host.setText("127.0.0.1");st.user.setText("fixture");st.extension.setText("12345");
            st.context.setText("iaxrpt");st.route.setSelectedItem(EchoRoute.Mode.DIRECT);
            int destination=switch(mode){
                case IAX->Destination.iaxCode("12345");
                case NODE->Destination.nodeCode("12345");
                case ASL->Destination.aslCode("12345");
                default->Destination.echoCode("123456");
            };
            Object previous=null;
            for(int attempt=0;attempt<2;attempt++){
                var client=st.create(new Session(app,true,mode),destination,false);
                try{
                    var guard=client.iax==null?client.el.currentNetwork:client.iax.currentNetwork;
                    assert guard instanceof MacPath.Dial&&guard!=previous:mode;
                    previous=guard;
                }finally{client.discardUnstarted();}
            }
        }
        System.out.println("PASS Mac Station creates independent network guards for IAX, Node, WT and EchoLink retries");
    }
    void retryPolicy()throws Exception{
        long now=0;
        try(var audio=new LiveOutput(this::output)){
            try{audio.openForSession(false,now);throw new AssertionError("Manual TX without playback");}
            catch(javax.sound.sampled.LineUnavailableException expected){}
            audio.openForSession(true,now);
            int calls=attempts;
            for(int delay:new int[]{1,2,4,8,8}){
                now+=delay*1_000_000_000L;
                assert !audio.ready(now-1)&&attempts==calls;
                assert !audio.ready(now)&&attempts==++calls;
            }
            attempts=0;
        }
    }
    void await(BooleanSupplier condition)throws Exception{
        long until=System.nanoTime()+4_000_000_000L;
        boolean[] ok={false};
        while(System.nanoTime()<until){
            SwingUtilities.invokeAndWait(()->ok[0]=condition.getAsBoolean());
            if(ok[0])return;
            Thread.sleep(20);
        }
        throw new AssertionError(app.state.getText());
    }
    void timers()throws Exception{
        for(boolean repeated:new boolean[]{false,true}){
            var old=app.session=new Session(app,false);
            old.link=app.station.create(old);
            assert old.link.setupPath instanceof MacPath.Dial;
            old.link.discardUnstarted();old.active=false;old.link.displacedLogin=true;
            assert !old.retryDisplacedLogin();
            var dial=new MacPath.Dial(new java.util.function.Supplier<byte[]>(){
                byte gateway;
                public byte[] get(){return new byte[]{1,gateway++};}
            },Master::now);
            old.link.setupPath=dial;
            assert dial.get()!=null&&dial.get()==null;
            old.initialRouteRetry=repeated;old.retryAttempt=repeated?1:0;
            app.finished("Network unavailable");
            if(repeated){assert app.recovery==null&&app.session==null;continue;}
            assert app.recovery!=null&&app.recovery.getInitialDelay()==3000&&!app.ptt.isEnabled();
            app.connect();
            assert app.session==null&&app.recovery==null;
        }
        javax.swing.Timer stale=null;
        for(int attempt=0;attempt<=3;attempt++){
            var old=app.session=new Session(app,false);
            old.link=app.station.create(old);old.link.discardUnstarted();
            old.active=false;old.retryAttempt=attempt;old.wasOnline=attempt==0;
            app.desk.muted=attempt==1;
            app.finished("Master stopped responding");
            var timer=app.recovery;
            if(attempt<3){
                assert app.desk.badge.getText().equals("RETRY")&&!app.ptt.isEnabled();
                assert app.ptt.getText().equals("Waiting to reconnect");
            }
            app.desk.muted=false;
            if(attempt==3){
                assert timer==null&&app.session==null;
                old.wasOnline=true;old.onlineAt=100;
                assert old.nextRetry(30099)==0&&old.nextRetry(30100)==1;
                old.onlineAt=Master.now();
                old.failed("Master stopped responding");
                assert old.nextRetry(old.onlineAt+60000)==0:"UI delay restored exhausted retry budget";
                break;
            }
            assert timer.getInitialDelay()==3000*(attempt+1);
            if(stale!=null){
                stale.getActionListeners()[0].actionPerformed(new java.awt.event.ActionEvent(stale,0,"stale"));
                assert app.recovery==timer&&app.session==old;
            }
            app.connect();
            assert app.session==null&&app.recovery==null;
            stale=timer;
        }
        for(int confirmed:new int[]{91,3100}){
            int requested=confirmed==91?3100:91;
            app.station.target.setText(""+confirmed);
            for(int retries:new int[]{0,3}){
                var old=app.session=new Session(app,false);
                old.link=app.station.create(old);old.link.discardUnstarted();
                old.active=false;old.wasOnline=true;old.onlineAt=Master.now();old.retryAttempt=retries;
                old.switchFrom=confirmed;old.switching=requested;
                app.finished("Switch unconfirmed");
                if(retries==0){
                    var pending=app.recovery;
                    assert pending!=null;
                    app.connect();
                    pending.getActionListeners()[0].actionPerformed(new java.awt.event.ActionEvent(pending,0,"cancelled"));
                    assert app.failedLogin==null;
                }else{
                    var issue=app.failedLogin;
                    assert issue!=null&&issue.destination()==requested&&issue.action().equals("Direct Tune");
                    assert issue.advice().contains("TG "+confirmed);
                }
                assert app.session==null&&app.recovery==null&&app.station.destination()==confirmed;
            }
        }
        app.station.target.setText("91");
        System.out.println("PASS Mac bidirectional switch cancellation, stale retry and exhausted Direct Tune target");
        var changed=app.session=new Session(app,false);
        changed.link=app.station.create(changed);changed.link.discardUnstarted();
        changed.active=false;changed.wasOnline=true;
        app.finished("Master stopped responding");
        app.station.target.setText("3100");
        var timer=app.recovery;timer.stop();
        timer.getActionListeners()[0].actionPerformed(new java.awt.event.ActionEvent(timer,0,"changed"));
        assert app.session==null&&app.recovery==null;
        app.station.target.setText("91");
        System.out.println("PASS Mac cancelled retry, stale timer, destination guard, 3/6/9 s limit and 30 s stable reset");
    }
    void setup(){
        try{
            FlatDarkLaf.setup();Skin.theme();app=new Conduit();
            setupPaths();
            var st=app.station;
            app.tune(91);
            assert st.current==QuickTune.Mode.BRANDMEISTER;
            st.call.setText("N0ABC");st.id.setText("1234567");st.host.setText("127.0.0.1");
            st.listen.setSelected(false);st.target.setText("91");st.secret.setText("fixture");
            app.outputs.addItem("Conduit fixture missing speaker");
            app.outputs.setSelectedItem("Conduit fixture missing speaker");
            app.radioOutput=this::output;
            app.speakerPresent=name->{
                int n=++scans;
                if(n==1)return false;
                if(n==2)try{Thread.sleep(1000);}catch(InterruptedException ignored){}
                return n!=2&&present;
            };
            timers();
            var old=app.session=new Session(app,false);
            old.link=st.create(old);
            old.link.discardUnstarted();old.active=false;old.wasOnline=true;
            st.lock(true);app.finished("Master stopped responding");
            assert app.recovery!=null;
            app.recovery.stop();
            app.recovery.getActionListeners()[0].actionPerformed(new java.awt.event.ActionEvent(app.recovery,0,"retry"));
        }catch(Exception ex){throw new RuntimeException(ex);}
    }
    byte[] subscription(int expected)throws Exception{
        for(int i=0;i<10;i++){
            var packet=new DatagramPacket(new byte[512],512);
            s.receive(packet);peer=packet.getSocketAddress();
            var data=java.nio.ByteBuffer.wrap(packet.getData()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int type=data.getShort(8)&65535;
            if(type==0)continue;
            assert type==expected:type;
            return java.util.Arrays.copyOfRange(packet.getData(),18,packet.getLength());
        }
        throw new AssertionError("No subscription");
    }
    void lostSwitch(byte[] confirmed)throws Exception{
        SwingUtilities.invokeAndWait(()->app.tune(3100));
        byte[] requested=subscription(0x901);
        assert java.nio.ByteBuffer.wrap(requested).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(4)==3100;
        send(0x901,requested);
        assert java.util.Arrays.equals(subscription(0x902),confirmed);
        // Withhold the leave acknowledgment. The old socket is ambiguous.
        s.setSoTimeout(7000);
        subscription(1);
        await(()->app.recovery!=null);
        SwingUtilities.invokeAndWait(()->{
            assert !app.ptt.isEnabled()&&app.station.destination()==91;
            String notice=app.desk.face.getAccessibleContext().getAccessibleName();
            assert notice.contains("3100")&&notice.contains("91"):notice;
            assert app.lastFailure.contains("3100")&&app.lastFailure.contains("Switch unconfirmed"):app.lastFailure;
        });
        recv(0);send(2,new byte[4]);recv(3);send(0,new byte[0]);
        byte[] retry=recv(0x901);
        assert java.util.Arrays.equals(retry,confirmed);
        SwingUtilities.invokeAndWait(()->{assert !app.ptt.isEnabled()&&!app.session.online;});
        send(0x901,retry);
        await(()->app.session.online&&app.ptt.isEnabled());
        assert app.session.returning==null&&app.session.link.tg==91;
        System.out.println("PASS Mac lost TG 3100 switch ACK, both targets visible, only 91 rejoined before PTT");
    }
    void runTest()throws Exception{
        try(var socket=new DatagramSocket(54006,InetAddress.getByName("127.0.0.1"))){
            s=socket;s.setSoTimeout(3000);
            SwingUtilities.invokeAndWait(this::setup);
            try{recv(0);}catch(SocketTimeoutException timeout){throw new AssertionError("No login with missing speaker: "+app.state.getText());}
            send(2,new byte[4]);recv(3);send(0,new byte[0]);
            byte[] group=recv(0x901);send(0x901,group);
            await(()->app.session!=null&&app.session.online&&app.desk.badge.getText().equals("AUDIO PAUSED"));
            var live=app.session;
            SwingUtilities.invokeAndWait(()->{
                assert live.retryAttempt==1&&!live.listen&&!app.ptt.isEnabled()&&!live.link.listenOnly;
                for(var source:TalkHold.Input.values()){
                    live.talk(source,()->{throw new AssertionError("Reserved while output missing");});
                    assert !live.transmitting&&!live.hold.live(System.nanoTime());
                }
            });
            assert attempts==1;
            present=true;
            await(()->app.session==live&&live.online&&app.ptt.isEnabled()&&app.desk.badge.getText().equals("READY"));
            assert attempts==2&&written==0;
            await(()->app.scan==null);
            long prior=live.pressGeneration();
            SwingUtilities.invokeAndWait(()->app.refreshDevices(()->new Conduit.Devices(java.util.Set.of(),java.util.Set.of()),1500));
            await(()->app.scan==null);
            SwingUtilities.invokeAndWait(()->{
                MacDispatchTest.checkLabel(app.outputs,"Not detected · ","another speaker");
                assert app.speaker.equals("Conduit fixture missing speaker")&&app.session==live;
                assert live.online&&live.acceptsPress(prior)&&!live.transmitting&&attempts==2&&closed==0;
            });
            if(Boolean.getBoolean("conduit.muteRace")){
                live.stream=1;
                stall=true;
                int initialFlushes=flushes;
                short[] fresh=new short[160];
                java.util.Arrays.fill(fresh,(short)1200);
                live.queue.add(new Session.Block(1,new short[160],System.nanoTime(),0,live.radioPlaybackGuard()));
                try{
                    assert entered.await(2,java.util.concurrent.TimeUnit.SECONDS);
                    SwingUtilities.invokeAndWait(()->{
                        app.desk.mute();
                        live.queue.add(new Session.Block(1,new short[160],System.nanoTime(),0,live.radioPlaybackGuard()));
                        app.desk.mute();
                    });
                }finally{resume.countDown();}
                live.queue.add(new Session.Block(1,fresh,System.nanoTime(),0,live.radioPlaybackGuard()));
                await(()->written>=320&&live.queue.isEmpty());
                assert written==320&&nonzero>0:"Wrong speech played across Mute: "+written;
                assert flushes>initialFlushes;
                assert live.online&&app.session==live&&!live.playback.missing;
                assert !live.acceptsPress(prior)&&live.acceptsPress(live.pressGeneration());
                SwingUtilities.invokeAndWait(app::connect);
                await(()->app.session==null);
                System.out.println("PASS Mac stalled speaker across Mute, fresh speech and fresh press on same login");
                return;
            }
            if(Boolean.getBoolean("conduit.silentRemoval")){
                await(()->scans>=3);
                assert live.acceptsPress(prior)&&closed==0&&written==0;
                stuckOpen=true;
                for(boolean held:new boolean[]{false,true}){
                    long old=live.pressGeneration();
                    if(held)live.hold.start(TalkHold.Input.TID,System.nanoTime(),180);
                    present=false;
                    await(()->live.playback.missing&&!app.ptt.isEnabled()&&app.desk.badge.getText().equals("AUDIO PAUSED"));
                    assert !live.hold.canDrain()&&!live.acceptsPress(old)&&!live.hold.live(System.nanoTime());
                    live.queue.add(new Session.Block(1,new short[160],System.nanoTime(),0,live.radioPlaybackGuard()));
                    present=true;
                    await(()->app.ptt.isEnabled()&&!live.playback.missing);
                    assert app.session==live&&live.online&&!live.acceptsPress(old);
                    assert live.acceptsPress(live.pressGeneration())&&written==0;
                }
                SwingUtilities.invokeAndWait(app::connect);
                await(()->app.session==null);
                System.out.println("PASS Mac silent selected speaker removal, scan timeout, idle and held TID, fresh press only");
                return;
            }
            live.stream=1;
            live.queue.add(new Session.Block(1,new short[160],System.nanoTime(),0,live.radioPlaybackGuard()));
            await(()->written==320);
            System.out.println("PASS Mac missed device scan preserved local DMR connection, press generation and playback");
            long before=live.pressGeneration();
            live.hold.start(TalkHold.Input.TID,System.nanoTime(),180);
            present=false;
            await(()->live.playback.missing&&!app.ptt.isEnabled()&&!live.hold.canDrain());
            assert !live.hold.live(System.nanoTime())&&!live.acceptsPress(before);
            live.queue.add(new Session.Block(1,new short[320],System.nanoTime(),0,live.radioPlaybackGuard()));
            present=true;
            await(()->app.ptt.isEnabled()&&!live.playback.missing);
            assert app.session==live&&live.online&&!live.transmitting&&closed==1;
            assert !live.acceptsPress(before)&&live.acceptsPress(live.pressGeneration());
            live.queue.add(new Session.Block(1,new short[160],System.nanoTime(),0,live.radioPlaybackGuard()));
            await(()->written>=640);
            assert written==640:"Replayed stale audio";
            long oldPress=live.pressGeneration();
            live.hold.start(TalkHold.Input.TID,System.nanoTime(),180);
            stall=true;
            live.queue.add(new Session.Block(1,new short[160],System.nanoTime(),0,live.radioPlaybackGuard()));
            try{
                assert entered.await(2,java.util.concurrent.TimeUnit.SECONDS);
                await(()->app.desk.badge.getText().equals("AUDIO PAUSED")&&!app.ptt.isEnabled());
                assert !live.hold.canDrain()&&live.playback.missing;
                live.queue.add(new Session.Block(1,new short[160],System.nanoTime(),0,live.radioPlaybackGuard()));
                await(()->app.ptt.isEnabled()&&!live.playback.missing);
                assert app.session==live&&live.online&&!live.acceptsPress(oldPress)&&written==640;
                live.queue.add(new Session.Block(1,new short[160],System.nanoTime(),0,live.radioPlaybackGuard()));
                await(()->written==960);
            }finally{resume.countDown();}
            await(()->closed==2);
            assert written==960&&live.acceptsPress(live.pressGeneration());
            lostSwitch(group);
            SwingUtilities.invokeAndWait(app::connect);
            await(()->app.session==null&&closed==4);
            System.out.println("PASS stalled Mac speaker, held TID cancellation, same DMR session, stale press and speech discarded");
            System.out.println("PASS Mac DMR reconnect before speaker, PTT lock, output loss cancels hold, short writes, fresh audio only and retry backoff");
        }
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacReconnectTest.class.desiredAssertionStatus())throw new AssertionError();
        var test=new MacReconnectTest();
        try{
            System.loadLibrary("relay");test.retryPolicy();test.runTest();
            SwingUtilities.invokeAndWait(test.app::dispose);Conduit.profile.removeNode();
        }catch(Throwable t){t.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
