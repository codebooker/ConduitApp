package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.net.*;
import java.util.List;
import java.util.concurrent.*;
import javax.swing.SwingUtilities;

/** Drive the Windows route action with local directory, media and proxy peers. */
public final class WindowsEchoTest {
    static boolean background;
    interface Sender {void send(byte[] bytes)throws Exception;}
    static void reply(Session s,byte[] packet,Sender send)throws Exception{
        var first=EchoVoice.parse(packet,packet.length);
        assert first.sequence==0;
        if(!background){send.send(packet);return;}
        var window=new BackgroundReply(s);
        send.send(packet);
        window.change(4,true);
        send.send(EchoVoice.packet(1,first.payload));
        window.change(8,false);
        send.send(EchoVoice.packet(2,first.payload));
        window.decoded(12);
        assert s.stream==1&&s.drops==0;
    }
    static <T> T ui(Callable<T> action)throws Exception{
        var task=new FutureTask<>(action);
        SwingUtilities.invokeAndWait(task);return task.get();
    }
    static Session station(boolean only)throws Exception{
        return station(only,null);
    }
    static Session station(boolean only,java.util.concurrent.atomic.AtomicLong suspended)throws Exception{
        return station(only,suspended,EchoRoute.Mode.AUTO);
    }
    static Session station(boolean only,java.util.concurrent.atomic.AtomicLong suspended,EchoRoute.Mode route)throws Exception{
        return ui(()->{
            var app=new Conduit();
            var st=app.station;
            st.mode.setSelectedIndex(QuickTune.Mode.ECHOLINK.ordinal());
            st.call.setText("N0ABC");st.target.setText("123456");
            st.route.setSelectedItem(route);st.host.setText("fixture.invalid");
            st.secret.setText("x");st.proxySecret.setText("example");
            var radio=suspended==null?new Session(app,only):new Session(app,only,suspended::get);
            radio.destination=st.destination();radio.stationBinding=st.binding();
            radio.link=st.create(radio);app.session=radio;
            assert radio.link.el.currentNetwork instanceof SetupPath;
            return radio;
        });
    }
    // A single EchoLink packet takes four 20 ms blocks. Release the test key
    // as soon as the supplied duration runs out, without touching a real mic.
    static RadioSignal capture(Session s,int blocks,TalkHold.Input input)throws Exception{
        RadioSignal[] meter={null};
        var m=s.link;
        assert m.unlockGroup(m.tg,30,true)&&m.reserve();
        assert s.reserveMicrophone("echo-fixture");
        s.began=System.nanoTime()-1_200_000_000L;
        s.stopAt=30;
        s.hold.start(input,s.began,30);
        int[] read={0};
        boolean[] checked={false};
        var type=javax.sound.sampled.TargetDataLine.class;
        var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
            new Class[]{type},(proxy,method,args)->switch(method.getName()){
                case "open","start","stop","close"->null;
                case "isOpen"->true;
                case "available"->{
                    int left=blocks*640-read[0];
                    if(read[0]>=2560)assert m.transmitting()&&!s.openingMic();
                    if(left==0){
                        checked[0]=true;
                        if(blocks<4){
                            assert !m.transmitting()&&s.openingMic():"short EchoLink press began TX at "+blocks;
                            s.hold.release(input);
                        }else{
                            assert m.transmitting()&&!s.openingMic();
                            assert s.voiceStart()-s.began>=1_200_000_000L;
                            assert ui(()->s.ui.desk.txHistory.getText().equals("TX")&&
                                s.ui.desk.hint.getText().contains("TX   0 s   ·   Stop at 29 s"));
                            s.hold.release(input);
                        }
                    }
                    yield Math.min(left,640);
                }
                case "read"->{
                    int n=(int)args[2];
                    int offset=(int)args[1];
                    assert n==640&&offset==(read[0]<2560?read[0]:0);
                    var pcm=java.nio.ByteBuffer.wrap((byte[])args[0],offset,n).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    for(int i=0;i<n/2;i++)pcm.putShort((short)(8000*Math.sin((i+read[0]/2)*.1)));
                    read[0]+=n;
                    yield n;
                }
                default->throw new AssertionError(method);
            });
        s.captureReserved(30,0,new ReadyCue(ReadyCue.Style.NONE),()->{
            meter[0]=s.micMeter();
            assert meter[0]!=null;
            ui(()->{s.ui.status("Opening microphone");return null;});
            return mic;
        },()->new MicGuard(()->1,Master::now),0,()->0,"echo-fixture");
        assert checked[0]&&!m.transmitting()&&!s.transmitting&&s.micMeter()==null;
        assert read[0]==blocks*640:read[0];
        return meter[0];
    }
    static void voice(boolean fallback,boolean interrupted)throws Exception{
        var local=(Inet4Address)InetAddress.getByName("127.0.0.1");
        try(var directory=new ServerSocket(0,4,local);var audio=new DatagramSocket(0,local);
            var control=new DatagramSocket(0,local);var proxy=new ServerSocket(0,1,local)){
            boolean unavailable=fallback&&(interrupted||!Boolean.getBoolean("conduit.echoSilentPeer"));
            var release=new CountDownLatch(1);
            var voiceEnded=new CountDownLatch(1);
            directory.setSoTimeout(35000);proxy.setSoTimeout(4000);
            var suspended=new java.util.concurrent.atomic.AtomicLong();
            var s=station(false,interrupted?suspended:null);
            if(background)ui(()->{BackgroundReply.show(s.ui);return null;});
            var m=s.link;
            var worker=new FutureTask<Void>(()->{
                m.el.run((account,listener)->new EchoSession(m.call,"Local",false,listener,List.of(local),
                    new InetSocketAddress(local,proxy.getLocalPort()),EchoSession::now,
                    host->{throw new AssertionError("Unexpected DNS");},directory.getLocalPort(),
                    station->{
                        if(unavailable)throw new SocketTimeoutException("UDP setup timed out");
                        return new EchoDirect(local,local,0,0,audio.getLocalPort(),control.getLocalPort());
                    }));
                return null;
            });
            Thread.ofPlatform().daemon().start(worker);
            try{
                EchoSessionTest.directCommand(directory,0);EchoSessionTest.directCommand(directory,1);
                var hello=unavailable?null:EchoPeerTest.read(control);
                assert !s.online&&!m.reserve();
                FutureTask<Void> tunnel=new FutureTask<>(()->{
                    try(var conn=proxy.accept()){
                        conn.setSoTimeout(4000);
                        var in=conn.getInputStream();var out=conn.getOutputStream();
                        out.write(EchoProxyFrameTest.ascii("12345678"));
                        EchoProxyTest.expect(in,EchoProxyFrameTest.hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                        EchoSessionTest.directory(in,out,0,local);EchoSessionTest.directory(in,out,1,local);
                        var peer=InetAddress.getByName("192.0.2.15");
                        EchoProxyTest.expect(in,EchoProxyFrame.pack(6,peer,EchoControl.hello("N0ABC","Local")));
                        if(interrupted)suspended.set(250);
                        out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.hello));
                        if(interrupted){
                            assert release.await(4,TimeUnit.SECONDS);
                            out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.hello));
                        }
                        var packet=EchoSessionTest.message(in,5,peer);
                        // Normal release also flushes 16 FIR samples in a padded packet.
                        if(interrupted)for(int seq=1;seq<=3;seq++){
                            var next=EchoSessionTest.message(in,5,peer);
                            assert EchoVoice.parse(next,next.length).sequence==seq;
                        }
                        assert voiceEnded.await(3,TimeUnit.SECONDS);
                        reply(s,packet,b->out.write(EchoProxyFrame.pack(5,peer,b)));
                        out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.bye));
                        EchoSessionTest.directory(in,out,2,local);
                        assert in.read()==-1;
                    }
                    return null;
                });
                if(fallback){
                    // Ignore every direct probe. Require logout before answering the proxy.
                    EchoSessionTest.directCommand(directory,2);
                    Thread.ofPlatform().daemon().start(tunnel);
                }else{
                    if(interrupted)suspended.set(250);
                    EchoPeerTest.reply(control,hello,EchoPeerTest.hello);
                    EchoPeerTest.stationInfo(audio);
                }
                long deadline=Master.now()+3000;
                while(!s.online&&Master.now()<deadline&&!tunnel.isDone())Thread.sleep(10);
                if(tunnel.isDone())tunnel.get();
                assert s.online&&local.equals(s.recoveryPeer)&&s.routeAvailable():s.reason;
                assert ui(()->s.ui.offersEchoProxy(s))!=fallback;
                assert m.unlockGroup(m.tg,30,true);
                if(interrupted){
                    assert s.pressTicket()==null;
                    assert !m.reserve()&&s.waitingForPeer:"setup SDES unlocked PTT across sleep";
                    Thread.sleep(100);
                    if(fallback)release.countDown();
                    else EchoPeerTest.reply(control,hello,EchoPeerTest.hello);
                    for(int i=0;i<150&&s.routePaused();i++){Thread.sleep(10);s.checkPeerRoute();}
                    assert !s.routePaused():"fresh SDES did not restore PTT";
                }
                if(interrupted){
                    var input=fallback?TalkHold.Input.TID:TalkHold.Input.SPACE;
                    var meters=new java.util.HashSet<RadioSignal>();
                    for(int blocks:new int[]{1,2,3,12}){
                        var meter=capture(s,blocks,input);
                        assert meters.add(meter):"meter reused across presses";
                    }
                    System.out.println("PASS EchoLink "+input+" 20/40/60 ms release, TX on 80 ms packet");
                }else{
                    assert m.reserve();
                    var press=new Press(m,()->true,30);
                    try(var encoder=new Session.Encoder(m)){
                        var pcm=new short[320];
                        for(int i=0;i<pcm.length;i++)pcm[i]=(short)(8000*Math.sin(i*.1));
                        assert press.put(encoder.encode(pcm));
                        assert press.tail(encoder.encode(new short[320]),()->{},()->true);
                    }finally{m.endCall();m.releaseGroup();}
                }
                voiceEnded.countDown();
                if(fallback)tunnel.get(6,TimeUnit.SECONDS);
                else{
                    var packet=EchoPeerTest.read(audio);
                    if(interrupted)for(int seq=1;seq<=3;seq++){
                        var next=EchoPeerTest.read(audio);
                        assert EchoVoice.parse(next.getData(),next.getLength()).sequence==seq;
                    }
                    reply(s,java.util.Arrays.copyOf(packet.getData(),packet.getLength()),b->EchoPeerTest.reply(audio,packet,b));
                    for(int i=0;i<200&&s.queue.isEmpty();i++)Thread.sleep(10);
                    EchoPeerTest.reply(control,hello,EchoPeerTest.bye);
                    EchoSessionTest.directCommand(directory,2);
                }
                worker.get(5,TimeUnit.SECONDS);
                if(interrupted)System.out.println("PASS three ordered GSM packets and normal filter tail via "+(fallback?"proxy":"UDP"));
                assert s.queue.size()==(background?12:4):s.queue.size();
                long energy=0;
                var expected=new java.io.ByteArrayOutputStream();
                for(var frame:s.queue){
                    assert frame.id()==1&&frame.samples().length==160;
                    expected.writeBytes(Session.pcm(frame.samples(),100));
                    for(short sample:frame.samples())energy+=Math.abs((int)sample);
                }
                assert ui(()->java.util.Arrays.equals(s.ui.lastAudio,expected.toByteArray())):"EchoLink replay differs from playback";
                assert energy>0&&s.latest!=null&&s.latest.caller().equals("K1XYZ-R"):s.latest;
                assert !m.connected&&s.reason.equals("EchoLink station disconnected"):s.reason;
                System.out.println("PASS Windows EchoLink GSM press, release, receive and logout via "+(fallback?"automatic proxy":"direct UDP")+(interrupted?" after setup wake":""));
            }finally{ui(()->{s.stop();s.ui.session=null;s.ui.dispose();return null;});}
        }
    }
    static void await(java.util.function.BooleanSupplier ready,String operation)throws Exception{
        long deadline=Master.now()+3000;
        while(!ready.getAsBoolean()){
            if(Master.now()>=deadline)throw new AssertionError(operation);
            Thread.sleep(10);
        }
    }
    // Advance only the fixture's media clock. Keep registration, socket I/O
    // and the Windows retry policy on their ordinary paths.
    static void establishedFallback(boolean only)throws Exception{
        var local=(Inet4Address)InetAddress.getByName("127.0.0.1");
        try(var directory=new ServerSocket(0,4,local);var audio=new DatagramSocket(0,local);
            var control=new DatagramSocket(0,local);var proxy=new ServerSocket(0,1,local)){
            directory.setSoTimeout(4000);control.setSoTimeout(4000);audio.setSoTimeout(4000);proxy.setSoTimeout(4000);
            var s=station(only);
            var app=s.ui;
            var offset=new java.util.concurrent.atomic.AtomicLong();
            var worker=new FutureTask<Void>(()->{
                s.link.el.run((account,listener)->{
                    var timed=(EchoSession.Listener)java.lang.reflect.Proxy.newProxyInstance(
                        EchoSession.Listener.class.getClassLoader(),new Class[]{EchoSession.Listener.class},
                        (p,method,args)->{
                            if(method.getName().equals("elapsedTimeMs"))return listener.elapsedTimeMs()+offset.get();
                            try{return method.invoke(listener,args);}
                            catch(java.lang.reflect.InvocationTargetException error){throw error.getCause();}
                        });
                    return new EchoSession(s.link.call,"Local",only,timed,List.of(local),account.trusted,
                        EchoSession::now,host->{throw new AssertionError("Unexpected DNS");},directory.getLocalPort(),
                        station->new EchoDirect(local,local,0,0,audio.getLocalPort(),control.getLocalPort()));
                });
                return null;
            });
            Thread.ofPlatform().daemon().start(worker);
            try{
                EchoSessionTest.directCommand(directory,0);EchoSessionTest.directCommand(directory,1);
                var hello=EchoPeerTest.read(control);
                EchoPeerTest.reply(control,hello,EchoPeerTest.hello);EchoPeerTest.stationInfo(audio);
                await(()->s.online,"Direct online");
                assert !s.link.el.proxy&&s.wasOnline;
                Object old=s.pressTicket();
                assert (old==null)==only;
                offset.set(51000);s.link.el.pathChanged();
                EchoSessionTest.directCommand(directory,2);worker.get(5,TimeUnit.SECONDS);
                assert s.reason.equals("EchoLink connection timed out")&&!s.online:s.reason;
                int attempt=s.nextRecovery(s.reason);
                assert attempt==1;
                var next=ui(()->{
                    var radio=new Session(app,s.listen,s.mode);
                    radio.link=app.station.create(radio);radio.link.recoverFrom(s.link);
                    radio.recoveryAttempt=attempt;app.session=radio;
                    return radio;
                });
                assert next.link.el.mode(EchoRoute.Mode.AUTO)==EchoRoute.Mode.PROXY;
                var tunnel=new FutureTask<Void>(()->{
                    try(var conn=proxy.accept()){
                        conn.setSoTimeout(4000);
                        var in=conn.getInputStream();var out=conn.getOutputStream();
                        out.write(EchoProxyFrameTest.ascii("12345678"));
                        EchoProxyTest.expect(in,EchoProxyFrameTest.hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                        EchoSessionTest.directory(in,out,0,local);EchoSessionTest.directory(in,out,1,local);
                        var peer=InetAddress.getByName("192.0.2.15");
                        EchoProxyTest.expect(in,EchoProxyFrame.pack(6,peer,EchoControl.hello("N0ABC","Local")));
                        out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.hello));
                        await(()->next.online,"Proxy online");
                        assert next.link.el.proxy&&next.link.listenOnly==only&&!next.acceptsPress(old);
                        assert !next.transmitting&&!next.link.enabled();
                        out.write(EchoProxyFrame.pack(5,peer,EchoPeerTest.voice(0)));
                        await(()->next.queue.size()==4,"Proxy speech");
                        out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.bye));
                        EchoSessionTest.directory(in,out,2,local);assert in.read()==-1;
                    }
                    return null;
                });
                Thread.ofPlatform().daemon().start(tunnel);
                next.link.el.run((account,listener)->new EchoSession(next.link.call,"Local",only,listener,
                    local,new InetSocketAddress(local,proxy.getLocalPort())));
                tunnel.get(5,TimeUnit.SECONDS);
                assert next.reason.equals("EchoLink station disconnected")&&next.nextRecovery(next.reason)==0:next.reason;
                System.out.println("PASS online EchoLink Direct expiry, logout, proxy recovery, 4 voice blocks, BYE stops retries, listenOnly="+only);
            }finally{ui(()->{app.session.stop();app.session=null;app.dispose();return null;});}
        }
    }
    static void verify(boolean only)throws Exception{
        var local=(Inet4Address)InetAddress.getByName("127.0.0.1");
        try(var directory=new ServerSocket(0,4,local);var audio=new DatagramSocket(0,local);
            var control=new DatagramSocket(0,local);var proxy=new ServerSocket(0,1,local)){
            directory.setSoTimeout(4000);control.setSoTimeout(4000);audio.setSoTimeout(4000);proxy.setSoTimeout(4000);
            var s=station(only);
            var app=s.ui;
            var worker=new FutureTask<Void>(()->{
                s.link.el.run((account,listener)->new EchoSession(s.link.call,"Local",only,listener,List.of(local),
                    account.trusted,EchoSession::now,host->{throw new AssertionError("Unexpected DNS");},
                    directory.getLocalPort(),station->new EchoDirect(local,local,0,0,audio.getLocalPort(),control.getLocalPort())));
                return null;
            });
            Thread.ofPlatform().daemon().start(worker);
            try{
                EchoSessionTest.directCommand(directory,0);EchoSessionTest.directCommand(directory,1);
                var hello=EchoPeerTest.read(control);
                EchoPeerTest.reply(control,hello,EchoPeerTest.hello);
                EchoPeerTest.stationInfo(audio);
                long deadline=Master.now()+2500;
                while(!s.online&&Master.now()<deadline)Thread.sleep(10);
                assert ui(()->app.offersEchoProxy(s));
                assert local.equals(s.recoveryPeer)&&s.routeAvailable()&&s.recoveryRouteAvailable();
                ui(()->{
                    var staged=new Session(app,true,s.mode);
                    staged.link=s.link;
                    long arrived=staged.elapsedTimeMs()-700;
                    var pcm=new short[160];java.util.Arrays.fill(pcm,(short)1700);
                    staged.echoAudio(IaxLink.pack(pcm),0,arrived);
                    var frame=staged.queue.remove();
                    assert frame.arrival().millis()==arrived;
                    var window=new Session.LiveWindow(frame.arrival().suspended());
                    assert !window.take(frame,arrived+1200,frame.arrival().suspended());
                    assert java.util.Arrays.equals(staged.clip.toByteArray(),Session.pcm(frame.samples(),100));
                    assert staged.clip.size()==320;
                    System.out.println("PASS EchoLink original receipt deadline and intact replay PCM after live expiry");
                    s.transmitting=true;assert !app.tryEchoProxy(s);s.transmitting=false;
                    s.speaker="N1ABC";assert !app.tryEchoProxy(s);s.speaker="";
                    s.link.occupiedUntil=Master.now()+5000;
                    assert !app.tryEchoProxy(s)&&s.online&&s.replacement==null;
                    s.link.occupiedUntil=0;
                    assert app.tryEchoProxy(s)&&!s.online&&!app.tryEchoProxy(s);
                    return null;
                });
                EchoSessionTest.directCommand(directory,2);worker.get(5,TimeUnit.SECONDS);
                var next=s.replacement;
                assert next.listen==only&&next.link.listenOnly==only&&next.link.tg==s.link.tg;
                assert next.link.el.mode(EchoRoute.Mode.AUTO)==EchoRoute.Mode.PROXY;
                var server=new FutureTask<Void>(()->{
                    try(var socket=proxy.accept()){socket.setSoTimeout(2500);socket.shutdownOutput();assert socket.getInputStream().read()==-1;}
                    return null;
                });
                Thread.ofPlatform().daemon().start(server);
                next.link.el.run((account,listener)->new EchoSession(next.link.call,"Local",only,listener,
                    (Inet4Address)InetAddress.getByName("192.0.2.1"),new InetSocketAddress(local,proxy.getLocalPort())));
                server.get(5,TimeUnit.SECONDS);
                assert next.reason.equals("EchoLink proxy failed before station login"):next.reason;
                assert next.link.el.mode(EchoRoute.Mode.AUTO)==EchoRoute.Mode.AUTO;
                assert next.nextRecovery(next.reason)==0;
                System.out.println("PASS Windows EchoLink idle-only proxy change, logout, one attempt, listenOnly="+only);
            }finally{ui(()->{s.cancelSwitch();s.stop();app.session=null;app.dispose();return null;});}
        }
    }
    enum RetryOutcome { SECOND_CHANGE, RESTORED, CANCEL, RETUNED, LOST_OFF }
    // A station from the old listing must never hear a greeting on a new path.
    static void movedBeforeGreeting(boolean proxyMode,boolean afterListing,RetryOutcome outcome,Session s)throws Exception{
        boolean ack=outcome!=RetryOutcome.LOST_OFF;
        boolean first=s.recoveryAttempt==0;
        boolean restored=!first&&outcome==RetryOutcome.RESTORED;
        var local=(Inet4Address)InetAddress.getByName("127.0.0.1");
        try(var directory=new ServerSocket(0,4,local);var proxy=new ServerSocket(0,1,local);
            var station=new DatagramSocket(0,local);var audio=new DatagramSocket(0,local)){
            directory.setSoTimeout(3000);proxy.setSoTimeout(3000);
            var replacement=new CompletableFuture<Session>();
            var app=s.ui;
            long[][] routes={{1,2,3},{4,5,6}};
            var path=new SetupPath(()->new long[][]{routes[0].clone(),routes[1].clone()});
            s.link.el.currentNetwork=path;
            var service=new FutureTask<Void>(()->{
                if(proxyMode){
                    try(var conn=proxy.accept()){
                        conn.setSoTimeout(3000);
                        var in=conn.getInputStream();var out=conn.getOutputStream();
                        out.write(EchoProxyFrameTest.ascii("12345678"));
                        EchoProxyTest.expect(in,EchoProxyFrameTest.hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                        EchoSessionTest.directory(in,out,0,local);EchoSessionTest.directory(in,out,1,local);
                        if(restored){
                            var peer=InetAddress.getByName("192.0.2.15");
                            EchoProxyTest.expect(in,EchoProxyFrame.pack(6,peer,EchoControl.hello("N0ABC","Local")));
                            out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.hello));
                            await(()->s.online,"replacement proxy");
                            assert s.nextRecovery("EchoLink connection lost",s.confirmedAt+29999)==2;
                            assert s.nextRecovery("EchoLink connection lost",s.confirmedAt+30000)==1;
                            out.write(EchoProxyFrame.pack(5,peer,EchoPeerTest.voice(0)));
                            await(()->s.queue.size()==4,"replacement proxy speech");
                            out.write(EchoProxyFrame.pack(6,peer,EchoPeerTest.bye));
                        }
                        // On a retired path no UDP frame may precede OFF.
                        EchoSessionTest.directory(in,out,2,local,EchoDirectoryTest.listing,()->{},ack);
                        if(ack)assert in.read()==-1;
                    }
                }else{
                    EchoSessionTest.directCommand(directory,0);EchoSessionTest.directCommand(directory,1);
                    if(restored){
                        var hello=EchoPeerTest.read(station);
                        EchoPeerTest.reply(station,hello,EchoPeerTest.hello);
                        var info=EchoPeerTest.stationInfo(audio);
                        await(()->s.online,"replacement Direct");
                        assert s.nextRecovery("EchoLink connection lost",s.confirmedAt+29999)==2;
                        assert s.nextRecovery("EchoLink connection lost",s.confirmedAt+30000)==1;
                        EchoPeerTest.reply(audio,info,EchoPeerTest.voice(0));
                        await(()->s.queue.size()==4,"replacement Direct speech");
                        EchoPeerTest.reply(station,hello,EchoPeerTest.bye);
                    }
                    EchoSessionTest.directCommand(directory,2,ack);
                }
                return null;
            });
            Thread.ofPlatform().daemon().start(service);
            try{
                s.link.el.run((account,listener)->{
                    var moved=(EchoSession.Listener)java.lang.reflect.Proxy.newProxyInstance(
                        EchoSession.Listener.class.getClassLoader(),new Class[]{EchoSession.Listener.class},
                        (p,method,args)->{
                            if(!restored&&method.getName().equals("online"))throw new AssertionError("Unexpected online");
                            Object result;
                            try{result=method.invoke(listener,args);}
                            catch(java.lang.reflect.InvocationTargetException ex){throw ex.getCause();}
                            if(!restored&&method.getName().equals(afterListing?"selectedStation":"calling"))
                                routes[proxyMode?1:0][1]++;
                            return result;
                        });
                    return new EchoSession(s.link.call,"Local",false,moved,List.of(local),
                        new InetSocketAddress(local,proxy.getLocalPort()),EchoSession::now,
                        host->{throw new AssertionError("Unexpected DNS");},directory.getLocalPort(),address->{
                            assert restored||!afterListing:"opened media after listing changed";
                            return new EchoDirect(local,local,0,0,audio.getLocalPort(),station.getLocalPort());
                        });
                });
                service.get(4,TimeUnit.SECONDS);
                s.stop();
                if(restored){
                    assert !path.displaced()&&s.wasOnline&&s.reason.equals("EchoLink station disconnected"):s.reason;
                    assert s.nextRecovery("EchoLink connection lost",s.confirmedAt+60000)==2;
                    ui(()->{app.finished(s.reason);assert app.recovery==null&&app.session==null;return null;});
                    System.out.println("PASS EchoLink fresh registration, four GSM blocks and clean BYE, proxy="+proxyMode);
                    return;
                }
                assert path.displaced()&&!s.online&&!s.link.connected&&!s.link.enabled()&&s.pressTicket()==null;
                assert s.reason.equals(ack?"EchoLink network unavailable":"EchoLink logout unconfirmed"):s.reason;
                if(!ack){
                    assert s.nextRecovery(s.reason)==0;
                    // A replacement already queued behind registration must
                    // inherit the logout block, even if its route is healthy.
                    var pending=ui(()->{
                        var next=new Session(app,false,s.mode);
                        next.link=app.station.create(next);next.link.recoverFrom(s.link);
                        return next;
                    });
                    try{
                        pending.link.el.run((account,listener)->{throw new AssertionError("relogin after lost OFF");});
                        assert pending.reason.equals(s.reason)&&pending.pressTicket()==null:pending.reason;
                    }finally{pending.stop();}
                }
                ui(()->{
                    assert app.session==s;
                    app.startRecovered=next->{assert replacement.complete(next);};
                    app.recoveryRoute=old->true;
                    if(ack&&first){
                        s.manual=true;assert s.nextRecovery(s.reason)==0;s.manual=false;
                        var unknown=new SetupPath(()->null);assert unknown.get()==null;
                        s.link.el.currentNetwork=unknown;assert s.nextRecovery(s.reason)==0;
                        s.link.el.currentNetwork=path;
                        app.station.target.setText("654321");
                        assert s.nextRecovery(s.reason)==0;
                        app.station.target.setText("123456");
                        assert s.nextRecovery("EchoLink station password rejected")==0;
                    }
                    app.finished(s.reason);
                    assert app.lastFailure.equals(s.reason);
                    if(ack&&first){
                        assert app.session==s&&app.recovery!=null&&app.recovery.getInitialDelay()==3000;
                        assert app.desk.badge.getText().startsWith("RETRY")&&!app.ptt.isEnabled();
                        var timer=app.recovery;
                        if(outcome==RetryOutcome.CANCEL){
                            app.connect();
                            app.checkRecoveryRoute(timer,s,1);
                            assert app.session==null&&app.recovery==null;
                        }else if(outcome==RetryOutcome.RETUNED){
                            app.station.target.setText("654321");
                            timer.stop();app.resumeRecovery(timer,s,1,true);
                            assert app.session==null&&app.recovery==null;
                            assert app.state.getText().startsWith("Station changed");
                        }
                    }else{
                        assert app.session==null&&app.recovery==null;
                        assert app.state.getText().equals(s.reason):app.state.getText();
                        assert app.desk.badge.getText().equals("OFFLINE"):app.desk.badge.getText();
                    }
                    return null;
                });
                for(var socket:List.of(station,audio)){
                    socket.setSoTimeout(60);
                    try{socket.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("stale greeting");}
                    catch(SocketTimeoutException expected){}
                }
                for(var server:List.of(directory,proxy)){
                    server.setSoTimeout(60);
                    try(var extra=server.accept()){throw new AssertionError("extra login, OFF or fallback");}
                    catch(SocketTimeoutException expected){}
                }
                if(ack&&first&&outcome!=RetryOutcome.CANCEL&&outcome!=RetryOutcome.RETUNED){
                    // Let the actual Swing timer and route worker construct a
                    // replacement. Only its transport is redirected to loopback.
                    var next=replacement.get(6,TimeUnit.SECONDS);
                    assert next!=s&&next.retryingSetup&&next.recoveryAttempt==1;
                    assert next.link.el.currentNetwork instanceof SetupPath&&next.link.el.currentNetwork!=path;
                    assert next.pressTicket()==null&&!next.link.enabled();
                    try{next.link.el.selectedStation("K2ABC-R");throw new AssertionError("lost station pin");}
                    catch(EchoDirectory.StationChanged expected){}
                    ui(()->{
                        assert app.session==next&&app.recovery==null&&!app.ptt.isEnabled();
                        next.stationBinding=app.station.binding();next.destination=app.station.destination();
                        return null;
                    });
                    movedBeforeGreeting(proxyMode,afterListing,outcome,next);
                }else assert !replacement.isDone();
            }finally{s.stop();}
        }
        System.out.println("PASS EchoLink gateway before greeting, proxy="+proxyMode+", after listing="+afterListing+", outcome="+outcome+", initial="+first);
    }
    static void greetingChecks()throws Exception{
        for(boolean proxy:new boolean[]{false,true})for(boolean listing:new boolean[]{true,false})
            for(var outcome:RetryOutcome.values()){
                var s=station(false,null,proxy?EchoRoute.Mode.PROXY:EchoRoute.Mode.AUTO);
                try{movedBeforeGreeting(proxy,listing,outcome,s);}
                finally{ui(()->{
                    if(s.ui.recovery!=null)s.ui.recovery.stop();
                    s.ui.session=null;s.ui.dispose();return null;
                });}
            }
    }
    static void changedDuringLogin()throws Exception{
        var local=(Inet4Address)InetAddress.getByName("127.0.0.1");
        for(int family=0;family<2;family++){
            long[][] defaults={{1,2,0},{3,4,5}};
            var path=new SetupPath(()->new long[][]{defaults[0].clone(),defaults[1].clone()});
            long[] changing=defaults[family];
            try(var directory=new ServerSocket(0,1,local);var proxy=new ServerSocket(0,1,local)){
                var listener=new EchoSessionTest.Listener(){
                    public Object network(){return path.get();}
                    public void route(boolean proxy){assert !proxy;events+="D";}
                    public void preparingLogin(){changing[1]++;}
                    public void signingIn(){throw new AssertionError("Submitted stale login");}
                };
                var attempt=new EchoSession("N0ABC","Local",true,listener,List.of(local),
                    new InetSocketAddress(local,proxy.getLocalPort()),EchoSession::now,
                    InetAddress::getAllByName,directory.getLocalPort());
                try{
                    attempt.connect(EchoRoute.Mode.AUTO,"123456",new byte[]{'x'},new byte[]{'y'});
                    throw new AssertionError("Expected route change");
                }catch(java.io.InterruptedIOException expected){
                    assert RouteChange.retryable(expected.getMessage()):expected;
                }finally{attempt.cancel();}
                directory.setSoTimeout(1000);
                try(var socket=directory.accept()){
                    socket.setSoTimeout(1000);
                    assert socket.getInputStream().read()==-1:"Wrote credentials on a retired route";
                }
                proxy.setSoTimeout(100);
                try(var socket=proxy.accept()){throw new AssertionError("Dialed stale fallback");}
                catch(SocketTimeoutException expected){}
                assert listener.events.equals("D-");
            }
        }
        System.out.println("PASS Windows IPv4 and IPv6 switch at Direct login sends no credentials or stale fallback");
    }
    static void defaultChanges()throws Exception{
        var nativePath=new SetupPath();
        assert nativePath.get()==nativePath&&nativePath.get()==nativePath;
        var empty=new SetupPath(()->new long[][]{new long[0],new long[0]});
        assert empty.get()==empty;
        for(int family=0;family<2;family++){
            long[][] paths={{1,2,0},{3,4,5}};
            var path=new SetupPath(()->new long[][]{paths[0].clone(),paths[1].clone()});
            assert path.get()==path&&path.get()==path;
            paths[family][1]++;
            assert path.get()==null;
            paths[family][1]--;
            assert path.get()==null:"Old sign-in revived after a second switch";
        }
        var release=new CountDownLatch(1);
        try{
            var blocked=new SetupPath(()->{
                try{release.await(3,TimeUnit.SECONDS);}
                catch(InterruptedException error){throw new AssertionError(error);}
                return new long[][]{new long[0],new long[0]};
            });
            assert blocked.get()==null;
            assert new SetupPath().get()!=null:"Hung probe prevented fresh setup";
            release.countDown();
            assert blocked.get()==null;
        }finally{release.countDown();}
        System.out.println("PASS Windows EchoLink dual-stack defaults, early switch, repeated changes and stalled lookup");
    }
    public static void main(String[] args){
        try{
            if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsEchoTest.class.desiredAssertionStatus())throw new AssertionError();
            background=java.util.Arrays.asList(args).contains("--background");
            System.loadLibrary("relay");FlatDarkLaf.setup();Skin.theme();
            greetingChecks();
            if(java.util.Arrays.asList(args).contains("--greeting")){Conduit.profile.removeNode();System.exit(0);}
            defaultChanges();changedDuringLogin();
            EchoSessionTest.main(new String[]{"sleep"});
            establishedFallback(true);establishedFallback(false);
            verify(true);verify(false);voice(false,true);voice(true,true);
            voice(false,false);voice(true,false);
            if(background)System.out.println("PASS EchoLink direct and proxy minimized and restored during continuous GSM reception");
            Conduit.profile.removeNode();System.exit(0);
        }catch(Throwable failure){failure.printStackTrace();System.exit(1);}
    }
}
