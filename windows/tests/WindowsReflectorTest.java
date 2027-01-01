package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import javax.swing.SwingUtilities;
import static local.relay.voice.QuickTune.Mode.M17;
import static local.relay.voice.QuickTune.Mode.YSF;
import static local.relay.voice.QuickTune.Mode.NXDN;

/** Native codec round trips using the Windows station editor and local UDP reflectors. */
public final class WindowsReflectorTest {
    Conduit app;
    Session session;
    boolean interruptLogin;
    final java.util.concurrent.atomic.AtomicLong suspended=new java.util.concurrent.atomic.AtomicLong();
    boolean background;
    DatagramSocket server;
    // Keep the session on the same simulated clock as the P25 wire and timers.
    static final class TimedP25 {
        final Session session;
        final P25Stream stream;
        long now;
        TimedP25(Conduit app){
            session=app.session=new Session(app,false,QuickTune.Mode.P25,()->0,()->now);
            var m=session.link=new Master("N0ABC",1234567,Destination.p25Code("10200"),session);
            stream=new P25Stream(m.p25.radio,m.p25);
        }
        void fromSocket(P25.Frame frame,long at){now=at;stream.fromSocket(frame,at);}
        void expire(long at){now=at;stream.expire(at);}
        long waitMillis(long at){return stream.waitMillis(at);}
        void end(){stream.end();}
    }
    static void cycle(TimedP25 rx,P25 sender,long at,int omitted){
        for(int slot=0;slot<18;slot++){
            if(slot==omitted)continue;
            byte[] packet=sender.packet(slot,new byte[11]);
            rx.fromSocket(P25.parse(packet,packet.length),at+20L*slot);
        }
    }
    void dropout(){
        for(int age:new int[]{1199,1200,1220}){
            var rx=new TimedP25(app);
            var s=rx.session;var m=s.link;
            var first=new P25("K1XYZ",2345678,10200);
            try{
                // Slot 15 is lost. The receiver stalls with 16 and 17 queued.
                for(int slot=0;slot<18;slot++)if(slot!=15){
                    byte[] packet=first.packet(slot,new byte[11]);
                    rx.fromSocket(P25.parse(packet,packet.length),slot*20);
                }
                assert s.clip.size()==15*320&&s.queue.size()==15;
                rx.expire(320+age);
                // At exactly 1200 ms only the newer slot 17 survives.
                int blocks=age<1200?18:age==1200?16:15;
                assert s.clip.size()==blocks*320:"P25 tail age "+age+" ms, bytes "+s.clip.size();
                assert s.queue.size()==blocks:"P25 tail age "+age+" ms, queued "+s.queue.size();
                rx.expire(1399+(blocks>15?340:280));
                assert !s.speaker.isEmpty():"Caller expired before the last fresh word deadline";
                rx.expire(1400+(blocks>15?340:280));
                assert s.speaker.isEmpty():"Expired tail renewed caller";
            }finally{app.session=null;rx.end();s.end();m.discardUnstarted();}
        }
        System.out.println("PASS P25 queued tail and missing word at 1199/1200 ms, recording and caller expiry");
        {
            var rx=new TimedP25(app);
            var s=rx.session;var m=s.link;
            var first=new P25("K1XYZ",2345678,10200);
            try{
                cycle(rx,first,0,15);
                // The next unverified opening overtakes a held tail.
                byte[] opening=first.packet(0,new byte[11]);
                rx.fromSocket(P25.parse(opening,opening.length),360);
                rx.expire(420);
                assert s.clip.size()==18*320;
                rx.expire(1050);
                rx.expire(1739);
                assert !s.speaker.isEmpty();
                rx.expire(1740);
                assert s.speaker.isEmpty():"Late opening renewed verified speech";
            }finally{app.session=null;rx.end();s.end();m.discardUnstarted();}
        }
        for(int gap:new int[]{200,950})for(boolean slow:new boolean[]{false,true}){
            var rx=new TimedP25(app);
            var s=rx.session;var m=s.link;
            var first=new P25("K1XYZ",2345678,10200);
            try{
                cycle(rx,first,0,-1);
                var entry=s.live;
                s.skip(entry);
                rx.expire(340+gap);
                cycle(rx,first,340+gap,-1);
                assert s.live==entry&&s.stream==1&&s.skippedThrough==1&&s.queue.isEmpty():gap;
                assert s.clip.size()==36*320;
                long last=680+gap;
                // Repeated partial cycles never reach the clear-voice marker.
                for(int cycle=0;cycle<(slow?1:4);cycle++)for(int slot=0;slot<14;slot++){
                    byte[] packet=first.packet(slot,new byte[11]);
                    rx.fromSocket(P25.parse(packet,packet.length),last+20+cycle*360+(slow?100:20)*slot);
                }
                rx.expire(last+1399);
                assert s.live==entry&&!s.speaker.isEmpty()&&s.clip.size()==36*320;
                assert s.imbe==null:"Incomplete cycles kept P25 decoder alive";
                assert rx.waitMillis(last+1399)==1:"Unverified cycles moved the caller deadline";
                rx.expire(last+1400);
                assert s.speaker.isEmpty():"Unverified cycles retained the previous speaker";
            }finally{app.session=null;rx.end();s.end();m.discardUnstarted();}
        }
        System.out.println("PASS P25 200/950 ms skipped calls and repeated incomplete cycles at exact expiry");
        for(String action:new String[]{"resume","change","end","timeout","idle","unskipped","invalid"}){
            var rx=new TimedP25(app);
            var s=rx.session;var m=s.link;
            var first=new P25("K1XYZ",2345678,10200);
            try{
                cycle(rx,first,0,-1);
                assert s.clip.size()==18*320&&s.speaker.equals("2345678");
                var entry=s.live;
                boolean skipped=!action.equals("unskipped");
                if(skipped)s.skip(entry);else s.queue.clear();
                assert s.queue.isEmpty();
                if(!action.equals("idle"))cycle(rx,first,360,4);
                rx.expire(1290); // 950 ms after the last verified speech.
                assert s.imbe==null:"Decoder retained across invalid control";
                assert s.live==entry&&s.speaker.equals("2345678")&&s.clip.size()==18*320:
                    "P25 lost the current call on a short gap";
                if(action.equals("timeout")||action.equals("invalid")){
                    if(action.equals("invalid")){
                        cycle(rx,first,1300,4);
                        assert s.clip.size()==18*320&&s.imbe==null;
                    }
                    rx.expire(1739);
                    assert !s.speaker.isEmpty()&&rx.waitMillis(1739)==1;
                    rx.expire(1740);
                }else{
                    if(!action.equals("end")){
                        boolean change=action.equals("change");
                        cycle(rx,change?new P25("K2XYZ",3456789,10200):first,1290,-1);
                        if(change){
                            assert s.live!=entry&&s.speaker.equals("3456789")&&s.queue.size()==18;
                            assert s.clip.size()==18*320;
                        }else{
                            assert s.live==entry&&(s.stream==s.skippedThrough)==skipped;
                            assert s.queue.size()==(skipped?0:18);
                            assert s.clip.size()==36*320;
                        }
                    }
                    byte[] end=P25.end();
                    rx.fromSocket(P25.parse(end,end.length),action.equals("end")?1300:1650);
                }
                assert s.speaker.isEmpty()&&s.clip.size()==0:action;
            }finally{app.session=null;rx.end();s.end();m.discardUnstarted();}
        }
        System.out.println("PASS P25 missing source, 950 ms idle, Skip, 36/18 recorded blocks, caller change, END and expiry");
    }
    void recordedDropout()throws Exception{
        var entries=new Journal.Entry[2];
        int before=app.journal.rows.size();
        boolean recording=app.recordings.isSelected();
        try{
            SwingUtilities.invokeAndWait(()->{
                app.recordings.setSelected(true);
                var rx=new TimedP25(app);
                var s=rx.session;var m=s.link;
                var first=new P25("K1XYZ",2345678,10200);
                try{
                    cycle(rx,first,0,-1);entries[0]=s.live;
                    s.skip(entries[0]);
                    cycle(rx,first,360,4);
                    cycle(rx,first,1290,-1);
                    cycle(rx,new P25("K2XYZ",3456789,10200),1650,-1);
                    entries[1]=s.live;
                    rx.expire(3390);
                    assert s.speaker.isEmpty();
                }finally{
                    // Let the actual journal callbacks run, without caller lookups.
                    s.active=false;rx.end();m.discardUnstarted();
                }
            });
            SwingUtilities.invokeAndWait(()->{
                assert app.journal.rows.size()==before+2;
                assert entries[0].caller().equals("2345678")&&entries[1].caller().equals("3456789");
            });
            assert java.nio.file.Files.size(app.journal.file(entries[0]))==36*320;
            assert java.nio.file.Files.size(app.journal.file(entries[1]))==18*320;
            System.out.println("PASS isolated P25 journal saved exactly two recordings, 11520 and 5760 PCM bytes");
        }finally{
            SwingUtilities.invokeAndWait(()->{app.session=null;app.recordings.setSelected(recording);});
        }
    }
    byte[] read()throws Exception{
        var packet=new DatagramPacket(new byte[512],512);
        server.receive(packet);
        if(!server.isConnected())server.connect(packet.getSocketAddress());
        return Arrays.copyOf(packet.getData(),packet.getLength());
    }
    void send(byte[] bytes)throws java.io.IOException{
        server.send(new DatagramPacket(bytes,bytes.length));
    }
    void nxdnTurn(Master m)throws Exception{
        var peer=new Nxdn("K1ABC",4321,m.nxdn.radio.group);
        var other=new Nxdn("W1XYZ",5678,m.nxdn.radio.group);
        send(peer.packet(false,0,null));
        long deadline=Master.now()+750;
        while(!session.channelBusy()&&Master.now()<deadline)Thread.sleep(2);
        assert session.channelBusy();
        long header=m.occupiedUntil;
        send(other.packet(true,0,null));
        Thread.sleep(Master.TURNAROUND_MS+20);
        assert m.occupiedUntil==header&&session.channelBusy();
        assert m.unlockGroup(m.tg,30,true)&&!m.reserve();
        long ended=Master.now();
        send(peer.packet(true,0,null));
        while(session.channelBusy()&&Master.now()-ended<750)Thread.sleep(2);
        assert !session.channelBusy()&&m.occupiedUntil>=ended+Master.TURNAROUND_MS;
        assert session.stream==0&&session.queue.isEmpty();
        System.out.println("PASS NXDN UDP foreign end held channel and matching end released header-only turn");
    }
    void voice(Master m)throws Exception{
        var speech=new ArrayList<byte[]>();
        int count=m.p25!=null?(background?30:12):8;
        assert m.unlockGroup(m.tg,30,true)&&m.reserve();
        session.hold.start(TalkHold.Input.GLOBAL,System.nanoTime(),30);
        var press=new Press(m,()->true,30);
        try(var encoder=new Session.Encoder(m)){
            for(int i=0;i<count;i++){
                short[] samples=new short[16*m.interval()];
                for(int j=0;j<samples.length;j++){
                    double a=(i*samples.length+j)*2*Math.PI*153/16000;
                    samples[j]=(short)(5500*Math.sin(a)+2000*Math.sin(3*a)+1350*Math.sin(5*a));
                }
                byte[] bits=encoder.encode(samples);
                speech.add(bits);
                assert press.put(bits);
            }
            if(m.p25!=null)m.p25.drain(encoder.imbe,count,session::canFinishVoice);
            else{
                byte[] tail=encoder.encode(new short[16*m.interval()]);
                speech.add(tail);
                assert press.tail(tail,()->{},session::canFinishVoice);
            }
        }finally{session.hold.release(TalkHold.Input.GLOBAL);m.endCall();m.releaseGroup();}
        var packets=new ArrayList<byte[]>();
        if(m.m17!=null){
            var remote=new M17("K1ABC",'D',"M17-M17",'C');
            int stream=0;
            for(int i=0;i<speech.size();i++){
                byte[] data=read();
                var frame=remote.parse(data,data.length);
                if(i==0)stream=frame.stream;
                assert frame.stream==stream&&stream!=0&&frame.caller.equals("N0ABC");
                assert frame.high&&frame.sequence==i&&frame.last==(i==speech.size()-1);
                assert Arrays.equals(frame.speech,speech.get(i));
                packets.add(remote.voice(321,i,frame.last,true,frame.speech));
            }
        }else if(m.nxdn!=null){
            var radio=m.nxdn.radio;
            var remote=new Nxdn("K1ABC",4321,radio.group);
            assert Arrays.equals(read(),radio.packet(false,0,null));
            packets.add(remote.packet(false,0,null));
            for(int i=0;i<speech.size();i++){
                byte[] frame=read();
                assert Arrays.equals(frame,radio.packet(false,i,speech.get(i)));
                assert Arrays.equals(Nxdn.words(frame),speech.get(i));
                packets.add(remote.packet(false,i,speech.get(i)));
            }
            assert Arrays.equals(read(),radio.packet(true,0,null));
            packets.add(remote.packet(true,0,null));
        }else if(m.ysf!=null){
            var remote=new Ysf("K1ABC");
            for(int i=0;i<speech.size()+2;i++){
                byte[] data=read();
                var frame=remote.parse(data,data.length);
                assert frame.caller.equals("N0ABC")&&frame.sequence==i;
                assert frame.type==(i==0?Ysf.HEADER:i>speech.size()?Ysf.END:Ysf.VOICE);
                if(frame.type==Ysf.VOICE)assert Arrays.equals(frame.voice,speech.get(i-1));
                packets.add(remote.packet(frame.type,i,frame.voice));
            }
        }else{
            var remote=new P25("K1ABC",2345678,12345);
            for(int i=0;i<count+P25Link.padding(count);i++){
                byte[] data=read();
                var frame=P25.parse(data,data.length);
                assert frame.type==0x62+i%18;
                if(i%18==3)assert frame.field==12345;
                if(i%18==4)assert frame.field==1234567;
                if(i<count)assert Arrays.equals(frame.voice,speech.get(i));
                else speech.add(frame.voice);
                packets.add(remote.packet(i,frame.voice));
            }
            assert Arrays.equals(read(),P25.end());
            packets.add(P25.end());
        }
        var window=background?new BackgroundReply(session):null;
        var played=new ArrayDeque<Session.Block>();
        // P25 needs the clear-voice marker at word 15 before playout.
        int minimize=m.p25!=null?15:3,restore=m.p25!=null?33:6;
        for(int i=0;i<packets.size();i++){
            send(packets.get(i));
            int voices=i+(m.ysf==null&&m.nxdn==null?1:0);
            if(window!=null&&(voices==minimize||voices==restore)){
                window.change(voices-1-played.size(),voices==minimize);
                // Two P25 cycles exceed the 30-block queue. Consume the
                // decoded prefix as playback would, preserving it for checks.
                session.queue.drainTo(played);
            }
        }
        decoded(m,speech.size(),1,m.nxdn!=null?"4321":m.p25==null?"K1ABC":"2345678",played);
        if(window!=null)window.connected();
        System.out.println("PASS "+session.mode.label+" "+speech.size()+" voice blocks, native TX, decoded return, caller and replay");
        if(m.m17!=null){
            var second=new M17("W1XYZ",'D',"M17-M17",'C');
            try(var low=new Codec2(false,true)){
                for(int i=0;i<8;i++){
                    short[] samples=new short[640];
                    for(int j=0;j<640;j++)samples[j]=(short)(7000*Math.sin(2*Math.PI*185*(640*i+j)/16000));
                    send(second.voice(322,i,i==7,false,low.microphone(samples)));
                    Thread.sleep(40);
                }
            }
            decoded(m,8,2,"W1XYZ",played);
            System.out.println("PASS M17 3200 to 1600 caller change and isolated replay");
        }
    }
    void decoded(Master m,int count,long stream,String caller,Deque<Session.Block> played)throws Exception{
        long energy=0;
        var expected=new java.io.ByteArrayOutputStream();
        for(int i=0;i<count;i++){
            var block=played.isEmpty()?session.queue.poll(2,TimeUnit.SECONDS):played.removeFirst();
            assert block!=null:session.mode+" missing "+i+" of "+count;
            assert block.samples().length==8*m.interval()&&block.id()==stream;
            expected.writeBytes(Session.pcm(block.samples(),100));
            for(short sample:block.samples())energy+=(long)sample*sample;
        }
        // The final half-frame drains the speaker overlap only. It must
        // never extend the dry replay or appear on another mode.
        boolean filtered=m.p25!=null&&app.p25Noise;
        if(filtered){
            var tail=played.isEmpty()?session.queue.poll(2,TimeUnit.SECONDS):played.removeFirst();
            assert tail!=null&&tail.id()==stream&&tail.samples().length==80;
        }
        assert energy>0&&session.drops==0&&played.isEmpty()&&session.queue.poll(150,TimeUnit.MILLISECONDS)==null;
        assert session.speaker.isEmpty()&&session.stream==stream;
        SwingUtilities.invokeAndWait(()->{
            assert session.latest!=null&&caller.equals(session.latest.caller()):session.latest;
            assert app.lastAudio!=null&&app.lastAudio.length==expected.size();
            assert filtered!=Arrays.equals(app.lastAudio,expected.toByteArray()):session.mode+" unexpected replay filtering";
        });
    }
    void starPathChanges()throws Exception{
        var host=InetAddress.getByName("127.0.0.1");
        for(int family=0;family<2;family++)for(String stage:List.of("dns","login","accept","xrf","decline","cancel")){
            boolean xrf=stage.equals("xrf")||stage.equals("decline");
            try(var local=new DatagramSocket(0,host)){
                local.setSoTimeout(1500);
                var s=new Session(app,xrf,QuickTune.Mode.DSTAR);
                var m=s.link=new Master("N0ABC",xrf?"XRF001":"REF001",'C',"127.0.0.1",local.getLocalPort(),s);
                long[][] defaults={{1,2,0},{3,4,5}};
                var gateway=defaults[family];
                var path=new SetupPath(()->new long[][]{defaults[0].clone(),defaults[1].clone()});
                m.setupPath=path;
                m.resolver=name->{
                    if(stage.equals("dns"))gateway[1]++;
                    if(stage.equals("cancel"))s.stop();
                    return new InetAddress[]{host};
                };
                m.start();
                try{
                    var packet=new DatagramPacket(new byte[512],512);
                    if(!stage.equals("dns")&&!stage.equals("cancel")){
                        local.receive(packet);
                        local.connect(packet.getSocketAddress());
                        byte[] link={5,0,24,0,1};
                        if(stage.equals("accept")){
                            local.send(new DatagramPacket(link,link.length));
                            packet.setLength(512);local.receive(packet);
                            assert packet.getLength()==28;
                        }
                        gateway[1]++;
                        byte[] reply=switch(stage){
                            case "login"->link;
                            case "accept"->new byte[]{8,-64,4,0,79,75,82,87};
                            case "xrf"->"N0ABC   CCACK\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                            default->"N0ABC   CCNAK\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                        };
                        local.send(new DatagramPacket(reply,reply.length));
                    }
                    m.join(1800);
                    assert !m.isAlive()&&m.socket==null&&!s.wasOnline&&!m.connected&&!m.reserve():stage;
                    if(stage.equals("decline"))assert s.reason.contains("declined")&&s.nextRecovery(s.reason,0)==0;
                    else if(stage.equals("cancel"))assert s.reason.equals("Disconnected")&&s.nextRecovery(s.reason,0)==0;
                    else{
                        assert path.displaced()&&s.nextRecovery(s.reason,0)==1:stage+" "+s.reason;
                        s.retryingSetup=true;
                        assert s.nextRecovery(s.reason,0)==0;
                    }
                    local.setSoTimeout(50);
                    try{local.receive(packet);throw new AssertionError("Stale request at "+stage);}
                    catch(SocketTimeoutException expected){}
                }finally{m.disconnect();m.join(1000);}
            }
        }
        System.out.println("PASS 12 Windows D-STAR IPv4 and IPv6 gateway changes, one retry, cancellation and authoritative XRF refusal");
    }
    void check(QuickTune.Mode mode,String target)throws Exception{
        SwingUtilities.invokeAndWait(()->{
            var st=app.station;
            st.mode.setSelectedIndex(mode.ordinal());st.target.setText(target);
            st.call.setText("N0ABC");st.id.setText(mode==NXDN?"1234":"1234567");st.listen.setSelected(false);
            session=interruptLogin?new Session(app,false,suspended::get):new Session(app,false);
            try{session.link=st.create(session);}catch(Exception e){throw new RuntimeException(e);}
            session.destination=st.destination();app.session=session;
        });
        Master m=session.link;
        assert m.setupPath instanceof SetupPath;
        var host=InetAddress.getByName("127.0.0.1");
        try(var local=new DatagramSocket(0,host);var socket=new ReflectorRoute(m,List.of(host),local.getLocalPort())){
            server=local;local.setSoTimeout(2000);
            byte[] hello=mode==M17?m.m17.radio.connect():mode==YSF?m.ysf.radio.poll():mode==NXDN?m.nxdn.radio.poll():m.p25.radio.poll();
            byte[] bye=mode==M17?m.m17.radio.disconnect():mode==YSF?m.ysf.radio.unlink():mode==NXDN?m.nxdn.radio.unlink():m.p25.radio.unlink();
            var receiver=new FutureTask<Void>(()->{
                if(mode==M17)m.m17.receive(socket);
                else if(mode==YSF)m.ysf.receive(socket);
                else if(mode==NXDN)m.nxdn.receive(socket);
                else m.p25.receive(socket);
                return null;
            });
            Thread.ofPlatform().daemon().start(receiver);
            try{
                assert Arrays.equals(read(),hello);
                if(interruptLogin)suspended.addAndGet(250);
                send(mode==M17?new byte[]{65,67,75,78}:hello);
                for(int i=0;i<200&&!session.online;i++)Thread.sleep(10);
                assert session.online&&m.connected;
                if(interruptLogin){
                    assert session.waitingForPeer&&session.pressTicket()==null:mode+" missed sleep before the first online callback";
                    assert m.unlockGroup(m.tg,30,true);
                    assert !m.reserve()&&session.waitingForPeer:mode+" setup reply unlocked PTT after sleep";
                    if(mode==M17){
                        Thread.sleep(100);
                        byte[] ping=m.m17.radio.pong();ping[1]='I';send(ping);
                        assert Arrays.equals(read(),m.m17.radio.pong());
                    }else{
                        local.setSoTimeout(7500);
                        assert Arrays.equals(read(),hello);send(hello);
                        local.setSoTimeout(2000);
                    }
                    for(int i=0;i<200&&session.routePaused();i++){Thread.sleep(10);session.checkPeerRoute();}
                    assert !session.routePaused():mode+" fresh heartbeat did not restore PTT";
                }
                if(mode==NXDN)nxdnTurn(m);
                voice(m);
            }finally{
                m.disconnect();m.wakeReceiver();receiver.get(2,TimeUnit.SECONDS);
                SwingUtilities.invokeAndWait(()->app.session=null);
            }
            assert Arrays.equals(read(),bye)&&!m.connected;
        }
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsReflectorTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            var test=new WindowsReflectorTest();
            test.interruptLogin=Arrays.asList(args).contains("--wake");
            test.background=Arrays.asList(args).contains("--background");
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                try{test.app=new Conduit();}catch(Exception e){throw new RuntimeException(e);}
                // Keep synthetic callers local and avoid late callbacks after profile cleanup.
                for(String key:new String[]{"liveDirectory","starNames","ysfNames","m17Names","nxdnNames","callerHamDB"})
                    test.app.prefs.putBoolean(key,false);
                test.dropout();
                if(test.background)BackgroundReply.show(test.app);
            });
            test.starPathChanges();
            test.recordedDropout();
            test.check(M17,"M17-M17 C");test.check(YSF,"23");test.check(QuickTune.Mode.P25,"12345");
            test.check(NXDN,"65000");
            if(test.background)System.out.println("PASS M17, YSF, P25 and NXDN minimized and restored mid-reply with caller and replay intact");
            SwingUtilities.invokeAndWait(test.app::dispose);
            SwingUtilities.invokeAndWait(()->test.app.radio.directory.reset());
            Conduit.profile.removeNode();System.exit(0);
        }catch(Throwable e){e.printStackTrace();System.exit(1);}
    }
}
