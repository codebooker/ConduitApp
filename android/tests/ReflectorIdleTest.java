package local.relay.voice;

import java.net.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.nio.file.*;

class ReflectorIdleTest implements Master.Listener {
    private static Path directory=Paths.get("assets/m17.tsv");
    public boolean listenOnly(){return true;}
    private long elapsed=-1;
    public long elapsedTimeMs(){return elapsed<0?Master.now():elapsed;}
    private boolean slowCallback;
    public void online(){
        if(slowCallback)try{Thread.sleep(12);}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
        online.countDown();
    }
    public void audio(int id,byte[] data){throw new AssertionError();}
    public void failed(String reason){throw new AssertionError(reason);}
    static final class Timed implements ReflectorPeer {
        final SessionSocket socket;
        volatile long lastSend;
        final BlockingQueue<Long> waits=new LinkedBlockingQueue<>();
        Timed(SessionSocket socket){this.socket=socket;}
        public void send(byte[] data)throws IOException{lastSend=Master.now();socket.send(data);}
        public int readFor(byte[] data,long ms)throws IOException{
            waits.add(ms);return socket.readFor(data,ms);
        }
    }
    // The next socket wait is measured from packet receipt. Processing the
    // ACK, including the online callback, consumes part of that interval.
    static void deadline(Timed peer,long sent,long period)throws Exception{
        deadline(peer,sent,period,period);
    }
    static void deadline(Timed peer,long sent,long period,long maximum)throws Exception{
        Long wait=peer.waits.poll(1,TimeUnit.SECONDS);
        long elapsed=Master.now()-sent;
        assert wait!=null&&wait>0&&wait<=maximum&&wait>=period-elapsed:
            "wait="+wait+" period="+period+" elapsed="+elapsed;
    }
    void check(int mode,boolean link)throws Exception{
        slowCallback=true;
        Master m;
        byte[] hello,ack,bye;
        if(mode==0){
            var entry=new M17Hosts(Files.newInputStream(directory)).lookup("M17-M17",'C');
            m=new Master("N0ABC",entry,'C',this);
            hello=m.m17.radio.connect();ack=M17Test.ascii("ACKN");bye=m.m17.radio.disconnect();
        }else if(mode==1){
            m=new Master("N0ABC",QuickTune.parse("ysf 23"),this);
            hello=ack=m.ysf.radio.poll();bye=m.ysf.radio.unlink();
        }else if(mode==2){
            m=new Master("N0ABC",1234567,QuickTune.parse("P25 12345"),this);
            hello=ack=m.p25.radio.poll();bye=m.p25.radio.unlink();
        }else{
            m=new Master("N0ABC",0,Destination.nxdnCode("65000"),this);
            hello=ack=m.nxdn.radio.poll();bye=m.nxdn.radio.unlink();
        }
        InetAddress host=InetAddress.getLoopbackAddress();
        try(DatagramSocket local=new DatagramSocket(0,host);
            SessionSocket socket=new SessionSocket(host,local.getLocalPort())){
            m.socket=socket;
            Timed peer=new Timed(socket);
            FutureTask<Void> job=new FutureTask<>(()->{
                if(mode==0)m.m17.receive(peer);
                else if(mode==1)m.ysf.receive(peer);
                else if(mode==2)m.p25.receive(peer);
                else m.nxdn.receive(peer);
                return null;
            });
            long dialStart=Master.now();
            Thread thread=new Thread(job);thread.setDaemon(true);thread.start();
            local.setSoTimeout(1500);
            DatagramPacket packet=new DatagramPacket(new byte[80],80);
            local.receive(packet);
            assert Arrays.equals(hello,Arrays.copyOf(packet.getData(),packet.getLength()));
            deadline(peer,dialStart,3000L);
            if(link){
                local.connect(packet.getSocketAddress());
                long sent=Master.now();
                M17Test.send(local,ack);
                deadline(peer,sent,mode==0?30000L:5000L);
                assert m.connected&&!m.enabled();
                if(mode==0){
                    // M17 waits for the reflector to initiate keepalive.
                    assert peer.waits.poll(5000,TimeUnit.MILLISECONDS)==null;
                    sent=Master.now();
                    M17Test.send(local,M17Test.ascii("PING123456"));
                    assert Arrays.equals(M17Test.read(local),m.m17.radio.pong());
                    deadline(peer,sent,30000L);
                }else{
                    // No periodic socket checks before the five-second poll.
                    local.setSoTimeout(6500);
                    assert Arrays.equals(M17Test.read(local),hello);
                    long poll=peer.lastSend;
                    assert poll-sent>=5000:poll-sent;
                    // The receiver reads its clock before handing the
                    // packet to send(), so bracket that instant.
                    deadline(peer,sent+5000,5000);
                    // A delayed reply consumes part of the next interval.
                    // It must neither restart the timer nor cause extra polls.
                    Thread.sleep(180);
                    long reply=Master.now();
                    M17Test.send(local,ack);
                    deadline(peer,sent+5000,5000,poll+5000-reply);
                    local.setSoTimeout(1500);
                }
                assert peer.waits.poll(1150,TimeUnit.MILLISECONDS)==null;
                assert m.connected&&!m.enabled();
            }
            long start=Master.now();
            m.disconnect();
            job.get(750,TimeUnit.MILLISECONDS);
            assert !m.connected;
            if(link)assert Arrays.equals(M17Test.read(local),bye);
            System.out.println("PASS "+m.target()+" "+(link?"idle unlink":"cancel before link")+" in "+(Master.now()-start)+" ms");
        }
    }
    static void filtering()throws Exception{
        for(String host:new String[]{"::","::1","10.1.2.3","127.0.0.1","fe80::3","fc00::1","ff02::1",
            "2001:db8::1","3fff:fff::1","2002:7f00:1::1","2001::1","2001:1ff::1",
            "64:ff9b::7f00:1","64:ff9b::c0a8:101","64:ff9b:1::8","100::8"}){
            try{ReflectorRoute.paths(new InetAddress[]{InetAddress.getByName(host)});throw new AssertionError(host);}
            catch(UnknownHostException expected){}
        }
        InetAddress a=InetAddress.getByName("2606:4700:4700::1111"),b=InetAddress.getByName("1.1.1.1"),
            c=InetAddress.getByName("64:ff9b::808:808"),d=InetAddress.getByName("2001:4860:4860::8888");
        assert ReflectorRoute.paths(new InetAddress[]{InetAddress.getLoopbackAddress(),a,a,c,d,b}).equals(List.of(a,b,c));
        System.out.println("PASS reflector address filtering, NAT64 embedded IPv4, alternate family and three-address limit");
    }
    final CountDownLatch online=new CountDownLatch(1);
    static SocketAddress expectPacket(DatagramSocket socket,byte[] expected)throws IOException{
        DatagramPacket p=new DatagramPacket(new byte[100],100);
        socket.receive(p);
        assert p.getAddress().isLoopbackAddress();
        assert Arrays.equals(expected,Arrays.copyOf(p.getData(),p.getLength()));
        return p.getSocketAddress();
    }
    void route(int mode,String action)throws Exception{
        Master m;
        byte[] hello,ack,bye;
        if(mode==0){
            try(InputStream in=Files.newInputStream(directory)){
                m=new Master("N0ABC",new M17Hosts(in).lookup("M17-M17",'C'),'C',this);
            }
            hello=m.m17.radio.connect();ack=M17Test.ascii("ACKN");bye=m.m17.radio.disconnect();
        }else if(mode==1){
            m=new Master("N0ABC",QuickTune.parse("ysf 23"),this);
            hello=ack=m.ysf.radio.poll();bye=m.ysf.radio.unlink();
        }else{
            m=new Master("N0ABC",1234567,QuickTune.parse("P25 12345"),this);
            hello=ack=m.p25.radio.poll();bye=m.p25.radio.unlink();
        }
        InetAddress a=InetAddress.getByName("::1"),b=InetAddress.getByName("127.0.0.1");
        try(Loop.Pair pair=new Loop.Pair()){
            DatagramSocket first=pair.v6,next=pair.v4;
            first.setSoTimeout(1800);next.setSoTimeout(4500);
            FutureTask<String> task=new FutureTask<>(()->{
                try(ReflectorRoute r=new ReflectorRoute(m,List.of(a,b),first.getLocalPort())){
                    if(mode==0)m.m17.receive(r);
                    else if(mode==1)m.ysf.receive(r);
                    else m.p25.receive(r);
                    return "closed";
                }catch(IOException error){return error.getMessage();}
            });
            Thread worker=new Thread(task);worker.setDaemon(true);
            long start=Master.now();worker.start();
            try{
                SocketAddress old=expectPacket(first,hello);
                boolean silent=action.equals("timeout")||action.equals("fallback");
                if(!silent)first.connect(old);
                if(silent){
                    next.connect(expectPacket(next,hello));
                    long took=Master.now()-start;
                    assert took>=2950&&took<4500:took;
                    if(action.equals("fallback")){
                        // An acknowledgment from the retired endpoint must not
                        // put the application online or release its TX lock.
                        first.send(new DatagramPacket(ack,ack.length,old));
                        assert !online.await(150,TimeUnit.MILLISECONDS)&&!m.connected&&!m.reserve();
                    }
                }
                if(action.equals("timeout")){
                    expectPacket(next,hello);
                    assert task.get(5,TimeUnit.SECONDS).endsWith("reflector did not respond");
                    long took=Master.now()-start;
                    assert took>=8950&&took<10500:took;
                }else if(action.equals("reject")){
                    M17Test.send(first,M17Test.ascii("NACK"));
                    assert task.get(1,TimeUnit.SECONDS).equals("M17 reflector declined connection");
                }else{
                    DatagramSocket selected=silent?next:first;
                    if(!action.equals("cancel")){
                        M17Test.send(selected,ack);
                        assert online.await(1,TimeUnit.SECONDS)&&m.connected&&!m.enabled()&&!m.reserve();
                        if(mode==0){
                            M17Test.send(selected,M17Test.ascii("PING123456"));
                            expectPacket(selected,m.m17.radio.pong());
                        }
                    }
                    m.disconnect();
                    assert task.get(1,TimeUnit.SECONDS).equals("closed");
                    if(!action.equals("cancel"))expectPacket(selected,bye);
                }
                assert !m.connected&&m.socket==null;
                DatagramSocket unused=silent?first:next;
                unused.setSoTimeout(120);
                try{unused.receive(new DatagramPacket(new byte[80],80));throw new AssertionError("Wrong route");}
                catch(SocketTimeoutException expected){}
            }finally{m.disconnect();}
        }
    }
    static void routes()throws Exception{
        List<FutureTask<Void>> jobs=new ArrayList<>();
        for(int i=0;i<3;i++){
            int mode=i;
            for(String action:new String[]{"first","cancel","fallback","timeout","reject"}){
                if(mode!=0&&action.equals("reject"))continue;
                FutureTask<Void> job=new FutureTask<>(()->{new ReflectorIdleTest().route(mode,action);return null;});
                jobs.add(job);new Thread(job).start();
            }
        }
        for(FutureTask<Void> job:jobs)job.get(13,TimeUnit.SECONDS);
        System.out.println("PASS M17, YSF and P25 dual-stack loopback, 3-second rotation, 9-second total, late ACK isolation, pinning, refusal, cancel and unlink");
    }
    // Wake from a stalled read exactly when the link would expire. The
    // initial ACK and later heartbeat travel through the real pinned route.
    void stalled(int mode,boolean noise,boolean lateLogin)throws Exception{
        stalled(mode,noise,lateLogin,false);
    }
    void stalled(int mode,boolean noise,boolean lateLogin,boolean queuedNxdn)throws Exception{
        Master m;
        byte[] hello,ack,keep;
        if(mode==0){
            var entry=new M17Hosts(Files.newInputStream(directory)).lookup("M17-M17",'C');
            m=new Master("N0ABC",entry,'C',this);
            hello=m.m17.radio.connect();ack=M17Test.ascii("ACKN");keep=M17Test.ascii("PING123456");
        }else if(mode==1){
            m=new Master("N0ABC",QuickTune.parse("ysf 23"),this);
            hello=ack=keep=m.ysf.radio.poll();
        }else if(mode==2){
            m=new Master("N0ABC",1234567,QuickTune.parse("P25 12345"),this);
            hello=ack=keep=m.p25.radio.poll();
        }else{
            m=new Master("N0ABC",0,Destination.nxdnCode("65000"),this);
            hello=ack=keep=m.nxdn.radio.poll();
        }
        InetAddress host=InetAddress.getLoopbackAddress();
        try(DatagramSocket local=new DatagramSocket(0,host);
            ReflectorRoute route=new ReflectorRoute(m,List.of(host),local.getLocalPort())){
            local.setSoTimeout(1500);
            // Exercise the actual session wiring. Only elapsed realtime moves
            // while the phone sleeps. Uptime stays near the initial value.
            elapsed=Master.now()+600000;
            class Wake implements ReflectorPeer {
                int waits,reads;
                public void send(byte[] data)throws IOException{route.send(data);}
                public int readFor(byte[] data,long ms)throws IOException{
                    assert ms>0;
                    if(++waits==1){
                        local.connect(expectPacket(local,hello));
                        M17Test.send(local,ack);
                        if(lateLogin)elapsed+=9000;
                        if(!noise&&!lateLogin)for(int pass=0;pass<2;pass++){
                            if(queuedNxdn){
                                Nxdn caller=new Nxdn("K1ABC",54321,65000);
                                for(int i=0;i<4;i++)M17Test.send(local,caller.packet(false,i,new byte[196]));
                            }
                            M17Test.send(local,new byte[]{1});
                            M17Test.send(local,keep);
                        }
                        return route.readFor(data,1500);
                    }
                    assert m.connected&&!m.enabled()&&online.getCount()==0;
                    if(waits==2){
                        if(mode==3){
                            Nxdn caller=new Nxdn("K1ABC",54321,65000);
                            m.nxdn.accept(caller.packet(false,0,null),43,elapsed);
                        }else m.reflectorOpening(55);
                        assert m.bufferedOpeningMillis()>0&&m.bufferedOpeningMillis()<=1000;
                        elapsed+=30001;
                        assert m.bufferedOpeningMillis()==0:"stale handoff hold after sleep";
                        return 0;
                    }
                    if(waits==5){
                        assert m.freshAck():"fresh heartbeat did not restore PTT in mode "+mode;
                        m.cancelled=true;
                        return 0;
                    }
                    assert !noise&&waits<=4&&reads==(queuedNxdn?12:8);
                    assert !m.freshAck():"queued heartbeat granted PTT after sleep in mode "+mode;
                    assert ms==(queuedNxdn?1000:mode==0?30000:5000):ms;
                    if(mode==0)expectPacket(local,m.m17.radio.pong());
                    if(waits==3){reads=0;elapsed+=30000;}
                    else{
                        assert route.readFor(data,1)==0;
                        assert !m.freshAck();
                        M17Test.send(local,keep);
                        return route.readFor(data,1500);
                    }
                    return 0;
                }
                public int readNow(byte[] data)throws IOException{
                    reads++;
                    if(reads>(queuedNxdn?12:8))throw new AssertionError("unbounded drain");
                    if(noise||reads<=6)return 0;
                    // The simulated sleep advances instantly. Verify the
                    // expected UDP datagram arrived before testing readNow.
                    awaitPacket(m);
                    return route.readNow(data);
                }
            }
            Wake wake=new Wake();
            try{
                if(mode==0)m.m17.receive(wake);
                if(mode==1)m.ysf.receive(wake);
                if(mode==2)m.p25.receive(wake);
                if(mode==3)m.nxdn.receive(wake);
                assert !noise&&!lateLogin&&wake.waits==5;
            }catch(IOException e){
                if(lateLogin){
                    if(!e.getMessage().endsWith("reflector did not respond"))throw e;
                    assert wake.waits==1&&online.getCount()==1;
                }else{
                    if(!noise||!e.getMessage().endsWith("connection timed out"))throw e;
                    assert wake.reads==8;
                }
            }
            assert !m.connected;
        }
    }
    // Hold the receiver inside the online callback while loopback UDP queues
    // packets. Move only the last acknowledgement back, never the device clock.
    static void starWake(boolean xrf,int noise,boolean heartbeat)throws Exception{
        InetAddress local=InetAddress.getByName("127.0.0.1");
        try(DatagramSocket server=new DatagramSocket(0,local)){
            // Allow the real first link retry (2.5 s for REF, 4 s for XRF).
            server.setSoTimeout(5500);
            CountDownLatch online=new CountDownLatch(1),resume=new CountDownLatch(1);
            BlockingQueue<String> result=new LinkedBlockingQueue<>();
            Master m=new Master("N0ABC",xrf?"XRF001":"REF001",'C',"127.0.0.1",server.getLocalPort(),new Master.Listener(){
                public boolean listenOnly(){return true;}
                public void online(){
                    online.countDown();
                    try{if(!resume.await(3,TimeUnit.SECONDS))throw new AssertionError();}
                    catch(InterruptedException e){throw new AssertionError(e);}
                }
                public void audio(int id,byte[] data){throw new AssertionError();}
                public void failed(String reason){result.add(reason);}
            });
            m.setupPath=()->{
                assert online.getCount()!=0:"D-STAR setup query after link";
                return "wifi";
            };
            m.start();
            try{
                DatagramPacket packet=new DatagramPacket(new byte[128],128);
                server.receive(packet);
                SocketAddress address=packet.getSocketAddress();
                byte[] link=xrf?"N0ABC   CCACK\0".getBytes("US-ASCII"):new byte[]{5,0,24,0,1};
                server.send(new DatagramPacket(link,link.length,address));
                if(!xrf){
                    packet.setLength(128);
                    server.receive(packet);
                    assert packet.getLength()==28;
                    server.send(new DatagramPacket(new byte[]{8,-64,4,0,79,75,82,79},8,address));
                }
                assert online.await(2,TimeUnit.SECONDS)&&m.connected;
                long stale=m.lastAck-31000;
                m.lastAck=stale;
                for(int i=0;i<noise;i++)server.send(new DatagramPacket(new byte[1],1,address));
                if(heartbeat){
                    byte[] ping=xrf?"XRF001  \0".getBytes("US-ASCII"):new byte[]{3,96,0};
                    server.send(new DatagramPacket(ping,ping.length,address));
                }
                byte[] end=xrf?"N0ABC   CCNAK\0".getBytes("US-ASCII"):new byte[]{5,0,24,0,0};
                server.send(new DatagramPacket(end,end.length,address));
                // Sending UDP on the test thread does not imply that the
                // receiver queue is readable yet, even on loopback. Model a
                // wake with pending data without consuming the first packet.
                awaitPacket(m);
                resume.countDown();
                String reason=result.poll(2,TimeUnit.SECONDS);
                String expected=noise>=8?(xrf?"XRF connection lost":"Reflector timed out"):
                    (xrf?"XRF declined link • check module and access":"Reflector disconnected");
                assert expected.equals(reason):"noise="+noise+" heartbeat="+heartbeat+" expected "+expected+" got "+reason;
                assert (m.lastAck>stale)==(heartbeat&&noise<8);
            }finally{resume.countDown();m.disconnect();m.join(2500);}
            assert !m.isAlive()&&!m.connected&&m.socket==null;
        }
    }
    static void queuedPress()throws Exception{
        class Clock implements Master.Listener {
            long sleep;
            boolean suspend;
            public long elapsedTimeMs(){
                long time=Master.now()+sleep;
                // Suspend between the pre-select sample and delivery.
                if(suspend){sleep+=12000;suspend=false;}
                return time;
            }
            public boolean listenOnly(){return false;}
            public void online(){}
            public void audio(int id,byte[] data){throw new AssertionError();}
            public void failed(String reason){throw new AssertionError(reason);}
        }
        Clock clock=new Clock();
        Master m=new Master("N0ABC",1234567,QuickTune.parse("P25 12345"),clock);
        InetAddress host=InetAddress.getLoopbackAddress();
        try(DatagramSocket peer=new DatagramSocket(0,host);
            ReflectorRoute route=new ReflectorRoute(m,List.of(host),peer.getLocalPort())){
            peer.setSoTimeout(1500);
            byte[] poll=m.p25.radio.poll(),buffer=new byte[23];
            route.send(poll);
            peer.connect(expectPacket(peer,poll));
            M17Test.send(peer,poll);
            assert route.readFor(buffer,1500)==poll.length;
            m.p25.linked();
            assert m.unlockGroup(m.tg,180,false)&&m.reserve();
            m.releaseGroup();
            for(int i=0;i<12;i++)M17Test.send(peer,poll);
            clock.suspend=true;
            for(int i=0;i<12;i++){
                assert route.readFor(buffer,1500)==poll.length;
                m.p25.heartbeat();
                assert !m.reserve():"queued reply granted a press at "+i;
            }
            assert route.readFor(buffer,2)==0;
            assert !m.reserve():"empty socket granted a press";
            M17Test.send(peer,poll);
            assert route.readFor(buffer,1500)==poll.length;
            m.p25.heartbeat();
            assert m.reserve()&&m.canStart();
            m.releaseGroup();
            for(boolean immediate:new boolean[]{true,false}){
                M17Test.send(peer,poll);
                awaitPacket(m);
                if(immediate)clock.suspend=true;
                assert route.readNow(buffer)==poll.length;
                if(!immediate)clock.sleep+=12000;
                m.p25.heartbeat();
                assert !m.reserve():"old poll authorized PTT, stalled in read="+immediate;
                assert route.readNow(buffer)<0;
                M17Test.send(peer,poll);
                assert route.readFor(buffer,1500)==poll.length;
                m.p25.heartbeat();
                assert m.reserve()&&m.canStart();
                m.releaseGroup();
            }
        }
    }
    static void awaitPacket(Master m)throws IOException{
        java.nio.channels.DatagramChannel receiver;
        try{
            var field=SessionSocket.class.getDeclaredField("channel");
            field.setAccessible(true);
            receiver=(java.nio.channels.DatagramChannel)field.get(m.socket);
        }catch(ReflectiveOperationException e){throw new AssertionError(e);}
        try(var selector=java.nio.channels.Selector.open()){
            receiver.register(selector,java.nio.channels.SelectionKey.OP_READ);
            assert selector.select(1000)>0:"No packets delivered before simulated wake";
        }
    }
    enum Arrival { BACKLOG, SHORT_GAP, SLEEP_BEFORE_PARSE, SLEEP_DURING_REORDER, FRESH, NEWER_PING }
    // The socket can drain before the opening reorder window expires.
    // Keep the original confirmation time through both transitions.
    static void bufferedPress(boolean fusion,Arrival scenario)throws Exception{
        class Clock implements Master.Listener {
            long now=1000;
            int words;
            public long elapsedTimeMs(){return now;}
            public boolean listenOnly(){return false;}
            public void online(){}
            public void audio(int id,byte[] data){if(data!=null)words++;}
            public void failed(String reason){throw new AssertionError(reason);}
        }
        Clock clock=new Clock();
        Master m=fusion?new Master("N0ABC",Destination.ysfCode("00023"),clock):
            new Master("N0ABC",new M17Hosts.Entry(new String[]{"M17-M17","C","127.0.0.1","17000","GB","Fixture"}),'C',clock);
        InetAddress host=InetAddress.getLoopbackAddress();
        try(DatagramSocket peer=new DatagramSocket(0,host);
            ReflectorRoute route=new ReflectorRoute(m,List.of(host),peer.getLocalPort())){
            peer.setSoTimeout(1500);
            byte[] hello=fusion?m.ysf.radio.poll():m.m17.radio.connect(),buf=new byte[160];
            route.send(hello);
            peer.connect(expectPacket(peer,hello));
            M17Test.send(peer,fusion?hello:M17Test.ascii("ACKN"));
            assert route.readFor(buf,1500)>0;
            if(fusion)m.ysf.linked();else m.m17.linked();
            assert m.unlockGroup(m.tg,180,false);
            boolean queued=scenario==Arrival.BACKLOG||scenario==Arrival.NEWER_PING;
            if(queued)clock.now+=12000;
            M17Test.send(peer,new ReflectorOrderTest().packet(fusion,fusion?2:1,false));
            // Ensure UDP delivery has completed before the nonblocking backlog check.
            awaitPacket(m);
            if(scenario==Arrival.SHORT_GAP){
                m.requireAckAfter(Long.MAX_VALUE);
                clock.now+=75;m.requireAckAfter(clock.now);
                clock.now+=12;queued=true;
            }
            int n=route.readFor(buf,1500);
            assert n>0&&m.queuedReflectorReply==queued:n+" "+m.queuedReflectorReply+" "+scenario;
            if(scenario==Arrival.SLEEP_BEFORE_PARSE)clock.now+=12000;
            long arrival=clock.now;
            ReflectorOrder<?> order;
            if(fusion){
                var s=new YsfReceiver.Stream(m.ysf);
                s.accept(m.ysf.radio.parse(buf,n),arrival);order=s;
            }else{
                var s=new M17Receiver.Stream(m.m17);
                s.accept(m.m17.radio.parse(buf,n),arrival);order=s;
            }
            assert clock.words==0;
            assert route.readNow(buf)<0&&!m.queuedReflectorReply;
            if(scenario==Arrival.NEWER_PING){
                clock.now+=30;
                if(fusion)m.ysf.heartbeat();else m.m17.heartbeat();
            }
            clock.now=arrival+(scenario==Arrival.SLEEP_DURING_REORDER?12000:100);
            order.expire(clock.now);
            assert clock.words==(scenario==Arrival.SLEEP_DURING_REORDER?0:1):scenario;
            boolean fresh=scenario==Arrival.FRESH||scenario==Arrival.NEWER_PING;
            assert m.freshAck()==fresh:"buffered PTT fusion="+fusion+" scenario="+scenario;
            m.occupiedUntil=0; // Isolate the permit from the independent turnaround timer.
            assert m.reserve()==fresh;
            if(fresh){
                m.releaseGroup();
                clock.now=arrival+Master.CONFIRMATION_MS+1;
                assert m.freshAck()==(scenario==Arrival.NEWER_PING):"playout changed confirmation time";
            }
            clock.now+=1600;
            assert !m.reserve();
            if(fusion&&scenario==Arrival.SHORT_GAP){
                m.ysf.heartbeat();
                assert !m.freshAck():"delayed YSF reply restored transmit before a new poll";
                route.sendPoll(hello);
                assert Arrays.equals(M17Test.read(peer),hello);
            }
            if(fusion)m.ysf.heartbeat();else m.m17.heartbeat();
            assert m.reserve()&&m.canStart();
            m.releaseGroup();
        }
    }
    void stalledSend(int mode,long stall)throws Exception{
        Master m;
        if(mode==0){
            var entry=new M17Hosts(Files.newInputStream(directory)).lookup("M17-M17",'C');
            m=new Master("N0ABC",entry,'C',this);
        }else if(mode==1)m=new Master("N0ABC",QuickTune.parse("ysf 23"),this);
        else if(mode==2)m=new Master("N0ABC",1234567,QuickTune.parse("P25 12345"),this);
        else m=new Master("N0ABC",0,Destination.nxdnCode("65000"),this);
        elapsed=10000;
        class Delayed implements ReflectorPeer {
            int writes,reads;
            public void send(byte[] packet){
                if(++writes==1)elapsed+=stall;
                assert writes<=2;
            }
            public int readFor(byte[] data,long ms){
                reads++;
                assert stall<9000&&reads==1;
                assert writes==(stall<3000?1:2);
                long expected=stall<3000?3000-stall:Math.min(3000,9000-stall);
                assert ms==expected:"mode="+mode+" stall="+stall+" expected="+expected+" actual="+ms;
                m.cancelled=true;
                return 0;
            }
        }
        Delayed peer=new Delayed();
        try{
            if(mode==0)m.m17.receive(peer);
            else if(mode==1)m.ysf.receive(peer);
            else if(mode==2)m.p25.receive(peer);
            else m.nxdn.receive(peer);
            assert stall<9000&&peer.reads==1;
        }catch(IOException failure){
            assert stall>=9000&&failure.getMessage().contains("did not respond"):failure;
            assert peer.writes==1&&peer.reads==0;
        }
    }
    static void shortGap(boolean immediate,boolean inRead)throws Exception{
        class Clock implements Master.Listener {
            Master owner;
            long now=1000;
            int cross;
            void restore(){
                owner.requireAckAfter(Long.MAX_VALUE);
                now+=75;owner.requireAckAfter(now);now+=12;
            }
            public long elapsedTimeMs(){
                if(cross>0&&--cross==0)restore();
                return now;
            }
            public boolean listenOnly(){return false;}
            public void online(){}
            public void audio(int id,byte[] data){throw new AssertionError();}
            public void failed(String reason){throw new AssertionError(reason);}
        }
        var clock=new Clock();
        var m=clock.owner=new Master("N0ABC",1234567,QuickTune.parse("P25 12345"),clock);
        var host=InetAddress.getLoopbackAddress();
        try(var peer=new DatagramSocket(0,host);var route=new ReflectorRoute(m,List.of(host),peer.getLocalPort())){
            peer.setSoTimeout(1500);
            byte[] poll=m.p25.radio.poll(),buffer=new byte[23];
            route.send(poll);peer.connect(expectPacket(peer,poll));
            M17Test.send(peer,poll);
            assert route.readFor(buffer,1500)==poll.length;
            m.p25.linked();
            assert m.unlockGroup(m.tg,180,false)&&m.reserve();
            m.releaseGroup();
            for(int i=0;i<12;i++)M17Test.send(peer,poll);
            awaitPacket(m);
            if(inRead)clock.cross=2;else clock.restore();
            for(int i=0;i<12;i++){
                int n=immediate?route.readNow(buffer):route.readFor(buffer,1500);
                assert n==poll.length:n;
                m.p25.heartbeat();
                assert !m.freshAck()&&!m.reserve():"pre-return P25 reply authorized PTT at "+i;
            }
            assert route.readNow(buffer)<0&&!m.freshAck();
            clock.now+=10;
            M17Test.send(peer,poll);awaitPacket(m);
            assert route.readNow(buffer)==poll.length;
            m.p25.heartbeat();
            assert !m.freshAck()&&!m.reserve():"late P25 reply restored PTT before the next poll";
            route.sendPoll(poll);
            assert Arrays.equals(M17Test.read(peer),poll);
            M17Test.send(peer,poll);awaitPacket(m);
            assert route.readNow(buffer)==poll.length;
            m.p25.heartbeat();
            assert m.reserve()&&m.canStart();
            m.releaseGroup();
        }
    }
    void pollAfterGap(int mode)throws Exception{
        Master m=mode==1?new Master("N0ABC",QuickTune.parse("ysf 23"),this):
            mode==2?new Master("N0ABC",1234567,QuickTune.parse("P25 12345"),this):
            new Master("N0ABC",1234,Destination.nxdnCode("65000"),this);
        byte[] poll=mode==1?m.ysf.radio.poll():mode==2?m.p25.radio.poll():m.nxdn.radio.poll();
        var host=InetAddress.getLoopbackAddress();
        try(var peer=new DatagramSocket(0,host);var route=new ReflectorRoute(m,List.of(host),peer.getLocalPort())){
            var worker=new FutureTask<Void>(()->{
                if(mode==1)m.ysf.receive(route);
                else if(mode==2)m.p25.receive(route);
                else m.nxdn.receive(route);
                return null;
            });
            var thread=new Thread(worker);thread.setDaemon(true);thread.start();
            try{
                peer.setSoTimeout(1500);
                peer.connect(expectPacket(peer,poll));
                long start=Master.now();
                M17Test.send(peer,poll);
                assert online.await(1500,TimeUnit.MILLISECONDS)&&m.freshAck();
                long previous=m.lastAck;
                m.requireAckAfter(Long.MAX_VALUE);
                Thread.sleep(75);
                m.requireAckAfter(elapsedTimeMs());
                Thread.sleep(40);
                M17Test.send(peer,poll);
                for(int i=0;i<100&&previous==m.lastAck;i++)Thread.sleep(10);
                assert m.lastAck>previous&&m.connected&&!m.freshAck():"late reply "+mode;
                peer.setSoTimeout(6500);
                assert Arrays.equals(M17Test.read(peer),poll)&&Master.now()-start>=4900;
                assert !m.freshAck();
                M17Test.send(peer,poll);
                for(int i=0;i<100&&!m.freshAck();i++)Thread.sleep(10);
                assert m.connected&&m.freshAck():"missing new poll "+mode;
            }finally{m.disconnect();worker.get(1500,TimeUnit.MILLISECONDS);}
        }
    }
    private static final class Phone extends ReflectorIdleTest {
        volatile long sleep;
        public boolean listenOnly(){return false;}
        public long elapsedTimeMs(){return Master.now()+sleep;}
    }
    static void starSetupMove(boolean xrf,boolean beforeLogin,boolean decline,boolean sleep)throws Exception{
        var results=new LinkedBlockingQueue<String>();
        var path=new java.util.concurrent.atomic.AtomicReference<>("wifi");
        try(var peer=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            peer.setSoTimeout(1000);
            Master m=new Master("N0ABC",xrf?"XRF001":"REF001",'C',"127.0.0.1",peer.getLocalPort(),
                new ReflectorIdleTest(){
                    public void online(){results.add("online");}
                    public void failed(String reason){results.add(reason);}
                });
            m.setupPath=()->{
                if(sleep&&"lte".equals(path.get())){
                    ((ReflectorIdleTest)m.listener).elapsed=Master.now()+12000;
                    return "wifi";
                }
                return path.get();
            };
            m.start();
            try{
                DatagramPacket first=new DatagramPacket(new byte[128],128);
                peer.receive(first);
                peer.connect(first.getSocketAddress());
                byte[] link={5,0,24,0,1};
                if(!xrf&&!beforeLogin){
                    M17Test.send(peer,link);
                    assert M17Test.read(peer).length==28;
                }
                path.set("lte");
                if(xrf)M17Test.send(peer,M17Test.ascii(decline?"N0ABC   CCNAK\0":"N0ABC   CCACK\0"));
                else if(beforeLogin)M17Test.send(peer,link);
                else M17Test.send(peer,new byte[]{8,-64,4,0,79,75,82,87});
                String why=results.poll(1500,TimeUnit.MILLISECONDS);
                assert why!=null&&!"online".equals(why)&&!m.connected&&!m.reserve():why;
                assert decline?why.contains("declined"):RouteChange.retryable(why):why;
                peer.setSoTimeout(40);
                try{peer.receive(first);throw new AssertionError("stale D-STAR login");}
                catch(SocketTimeoutException expected){}
            }finally{m.disconnect();m.join(1000);}
            assert !m.isAlive()&&m.socket==null;
        }
    }
    static void starSetupWake(boolean duringRead)throws Exception{
        var host=InetAddress.getByName("127.0.0.1");
        Phone phone=new Phone();
        try(var peer=new DatagramSocket(0,host)){
            peer.setSoTimeout(1500);
            Master m=new Master("N0ABC","REF001",'C',"127.0.0.1",peer.getLocalPort(),phone);
            var pending=new java.util.concurrent.atomic.AtomicBoolean();
            m.setupPath=()->{
                assert !m.connected:"DPlus setup query after link";
                if(pending.getAndSet(false))phone.sleep=1000;
                return "wifi";
            };
            m.start();
            try{
                byte[] link={5,0,24,0,1};
                peer.connect(expectPacket(peer,link));
                M17Test.send(peer,link);
                assert M17Test.read(peer).length==28;
                if(duringRead)pending.set(true);else phone.sleep=1000;
                M17Test.send(peer,new byte[]{8,-64,4,0,79,75,82,87}); // OKRW
                assert phone.online.await(1500,TimeUnit.MILLISECONDS)&&m.connected;
                assert m.unlockGroup(m.tg,180,false)&&!m.reserve():"queued DPlus login enabled PTT";
                for(int i=0;i<10&&!m.freshAck();i++){
                    M17Test.send(peer,new byte[]{3,96,0});
                    Thread.sleep(20);
                }
                assert m.reserve()&&m.canStart():"DPlus did not recover";
                m.releaseGroup();
            }finally{m.disconnect();m.join(2000);}
            assert !m.isAlive();
        }
    }
    // A 1 s suspend is well within both login and liveness deadlines.
    // Deliver the first answer after that jump, then a fresh keepalive.
    static void setupWake(int mode,boolean moved,int duringReadMs)throws Exception{
        Phone phone=new Phone();
        Master m;
        byte[] request,answer;
        if(mode==0){
            var entry=new M17Hosts(Files.newInputStream(directory)).lookup("M17-M17",'C');
            m=new Master("N0ABC",entry,'C',phone);
            request=m.m17.radio.connect();answer=M17Test.ascii("ACKN");
        }else{
            m=mode==1?new Master("N0ABC",QuickTune.parse("ysf 23"),phone):
                mode==2?new Master("N0ABC",1234567,QuickTune.parse("P25 12345"),phone):
                new Master("N0ABC",1234,Destination.nxdnCode("65000"),phone);
            request=answer=mode==1?m.ysf.radio.poll():mode==2?m.p25.radio.poll():m.nxdn.radio.poll();
        }
        var path=new java.util.concurrent.atomic.AtomicReference<>("wifi");
        var pending=new java.util.concurrent.atomic.AtomicBoolean();
        m.setupPath=()->{
            if(pending.getAndSet(false))phone.sleep=duringReadMs;
            assert !m.connected:"route read during media";
            return path.get();
        };
        var host=InetAddress.getLoopbackAddress();
        try(var peer=new DatagramSocket(0,host);var route=new ReflectorRoute(m,List.of(host),peer.getLocalPort())){
            var worker=new FutureTask<Void>(()->{
                if(mode==0)m.m17.receive(route);
                else if(mode==1)m.ysf.receive(route);
                else if(mode==2)m.p25.receive(route);
                else m.nxdn.receive(route);
                return null;
            });
            var thread=new Thread(worker);thread.setDaemon(true);thread.start();
            boolean checkedFailure=false;
            try{
                peer.setSoTimeout(1500);
                peer.connect(expectPacket(peer,request));
                if(moved||duringReadMs==9000){
                    if(moved)path.set("lte");else pending.set(true);
                    M17Test.send(peer,answer);
                    try{
                        worker.get(1,TimeUnit.SECONDS);
                        throw new AssertionError("no setup failure "+mode);
                    }catch(ExecutionException e){
                        checkedFailure=true;
                        assert moved?e.getCause() instanceof Master.SetupPathLost:e.getCause() instanceof SocketTimeoutException:e;
                    }
                    assert !m.connected&&phone.online.getCount()==1&&!m.reserve();
                    return;
                }
                if(duringReadMs>0)pending.set(true);else phone.sleep=1000;
                M17Test.send(peer,answer);
                assert phone.online.await(1500,TimeUnit.MILLISECONDS)&&m.connected;
                assert m.unlockGroup(m.tg,180,false);
                assert !m.reserve():"stale setup answer enabled PTT in mode "+mode;
                if(mode==0){
                    for(int i=0;i<3&&!m.freshAck();i++){
                        M17Test.send(peer,M17Test.ascii("PING123456"));
                        expectPacket(peer,m.m17.radio.pong());
                    }
                }else{
                    // Even after the socket drains, an old poll can answer late.
                    Thread.sleep(40);
                    M17Test.send(peer,answer);
                    peer.setSoTimeout(6500);
                    expectPacket(peer,request);
                    assert !m.freshAck():"late pre-sleep poll enabled PTT in mode "+mode;
                    M17Test.send(peer,answer);
                }
                for(int i=0;i<100&&!m.freshAck();i++)Thread.sleep(10);
                assert m.reserve()&&m.canStart():"fresh reply missing in mode "+mode;
                m.releaseGroup();
            }finally{m.disconnect();if(!checkedFailure)worker.get(1500,TimeUnit.MILLISECONDS);}
        }
    }
    static void setupExpiry(boolean star,int step)throws Exception{
        Phone phone=new Phone();
        var host=InetAddress.getByName("127.0.0.1");
        try(var peer=new DatagramSocket(0,host)){
            Master m=star?new Master("N0ABC","REF001",'C',"127.0.0.1",peer.getLocalPort(),phone):
                new Master("N0ABC",1234567,QuickTune.parse("P25 12345"),phone);
            byte[] request=star?new byte[]{5,0,24,0,1}:m.p25.radio.poll();
            var pending=new java.util.concurrent.atomic.AtomicBoolean();
            m.setupPath=()->{
                if(pending.getAndSet(false))phone.sleep=star?10000:9000;
                return "wifi";
            };
            try(var route=new ReflectorRoute(m,List.of(host,host),peer.getLocalPort())){
                peer.setSoTimeout(1200);
                if(step>0){
                    route.send(request);
                    var address=expectPacket(peer,request);
                    if(step>=2){
                        peer.send(new DatagramPacket(request,request.length,address));
                        assert route.readFor(new byte[64],1000)==request.length;
                    }
                }
                pending.set(true);
                try{
                    if(step==3)route.checkSetupPath();else route.send(request);
                    throw new AssertionError("expired setup "+star+" "+step);
                }catch(SocketTimeoutException expected){assert !pending.get();}
                peer.setSoTimeout(30);
                try{peer.receive(new DatagramPacket(new byte[64],64));throw new AssertionError("expired datagram");}
                catch(SocketTimeoutException expected){}
            }
            assert !m.connected&&m.socket==null;
        }
    }
    static void routeDeadline()throws Exception{
        class Phone extends ReflectorIdleTest {
            long time=1000;
            boolean delayed;
            public long elapsedTimeMs(){
                if(delayed){time+=100;delayed=false;}
                return time;
            }
        }
        Phone phone=new Phone();
        Master m=new Master("N0ABC",Destination.ysfCode("00023"),phone);
        var host=InetAddress.getLoopbackAddress();
        try(var peer=new DatagramSocket(0,host);var route=new ReflectorRoute(m,List.of(host),peer.getLocalPort())){
            peer.setSoTimeout(1500);
            byte[] poll=m.ysf.radio.poll(),buf=new byte[160];
            route.send(poll);
            peer.connect(expectPacket(peer,poll));
            M17Test.send(peer,poll);
            assert route.readFor(buf,1500)==poll.length;
            m.ysf.linked();
            M17Test.send(peer,poll);
            awaitPacket(m);
            // A scheduling stall inside beforeRead consumes the remaining poll interval.
            phone.delayed=true;
            assert route.readUntil(buf,1100,()->phone.time)==0:"missed deadline during route check";
            assert route.readNow(buf)==poll.length:"lost queued reply at expiry";
        }
        System.out.println("PASS reflector route preserves the deadline and queued reply across a stall");
    }
    public static void main(String[] args)throws Exception{
        if(args.length>1)directory=Paths.get(args[1]);
        routeDeadline();
        for(boolean star:new boolean[]{true,false})for(int step=0;step<4;step++)setupExpiry(star,step);
        System.out.println("PASS 8 elapsed deadlines during initial, rotated and pinned setup and final route reads");
        starSetupWake(true);starSetupWake(false);
        starSetupMove(false,true,false,false);
        starSetupMove(false,false,false,false);
        starSetupMove(true,false,false,false);
        starSetupMove(true,false,true,false);
        starSetupMove(true,false,false,true);
        System.out.println("PASS REF and XRF route changes before login and acceptance, explicit refusal preserved");
        var setup=new ArrayList<FutureTask<Void>>();
        for(int i=0;i<4;i++){
            int mode=i;
            var test=new FutureTask<Void>(()->{
                setupWake(mode,true,0);
                setupWake(mode,false,9000);
                setupWake(mode,false,1000);
                setupWake(mode,false,0);
                return null;
            });
            setup.add(test);new Thread(test).start();
        }
        for(var test:setup)test.get(16,TimeUnit.SECONDS);
        System.out.println("PASS DPlus, M17, YSF, P25 and NXDN setup expiry, wake and fresh PTT confirmation");
        if(args.length>0&&args[0].equals("setup"))return;
        for(boolean immediate:new boolean[]{false,true})for(boolean inRead:new boolean[]{false,true})
            shortGap(immediate,inRead);
        System.out.println("PASS P25 short handoff before and across reads, 12 queued polls and fresh release");
        for(int mode=0;mode<4;mode++)for(long delay:new long[]{0,1200,2999,3000,8999,9000})
            new ReflectorIdleTest().stalledSend(mode,delay);
        System.out.println("PASS 24 reflector poll stalls preserve retry and login deadlines");
        for(boolean fusion:new boolean[]{false,true})
            for(Arrival scenario:Arrival.values())bufferedPress(fusion,scenario);
        System.out.println("PASS M17 and Fusion buffered voice cannot renew PTT after suspend or replace fresh control");
        queuedPress();
        System.out.println("PASS suspend during read, 12 queued replies, no PTT until a new heartbeat");
        for(boolean xrf:new boolean[]{false,true})for(int noise:new int[]{0,7,8})
            for(boolean ping:new boolean[]{true,false})starWake(xrf,noise,ping);
        System.out.println("PASS REF and XRF queued heartbeats, disconnects and eight-packet wake limit");
        for(int i=0;i<4;i++){
            for(boolean noise:new boolean[]{false,true})new ReflectorIdleTest().stalled(i,noise,false);
            new ReflectorIdleTest().stalled(i,false,true);
        }
        System.out.println("PASS four reflector links reject queued PTT confirmation after sleep and restore on fresh heartbeat");
        System.out.println("PASS queued heartbeat across M17, YSF, P25 and NXDN timeout with bounded empty traffic");
        var burst=new ReflectorIdleTest(){
            int packets,ends;
            public void audio(int id,byte[] data){
                assert id==54321;
                if(data==null)ends++;
                else packets++;
            }
        };
        burst.stalled(3,false,false,true);
        assert burst.packets==8&&burst.ends==2;
        System.out.println("PASS two NXDN wake cycles with queued UDP voice, poll reply and fresh PTT confirmation");
        if(args.length>0&&args[0].equals("wake"))return;
        var handoffs=new ArrayList<FutureTask<Void>>();
        for(int i=1;i<=3;i++){
            int mode=i;
            var test=new FutureTask<Void>(()->{new ReflectorIdleTest().pollAfterGap(mode);return null;});
            handoffs.add(test);new Thread(test).start();
        }
        for(var test:handoffs)test.get(10,TimeUnit.SECONDS);
        System.out.println("PASS YSF, P25 and NXDN retained UDP sockets wait for normal poll and fresh reply");
        filtering();routes();
        List<FutureTask<Void>> quiet=new ArrayList<>();
        for(int i=0;i<4;i++){
            int mode=i;
            FutureTask<Void> job=new FutureTask<>(()->{
                new ReflectorIdleTest().check(mode,false);
                new ReflectorIdleTest().check(mode,true);
                return null;
            });
            quiet.add(job);new Thread(job).start();
        }
        for(FutureTask<Void> job:quiet)job.get(12,TimeUnit.SECONDS);
        System.out.println("PASS quiet M17, YSF, P25 and NXDN wait through heartbeat and remain interruptible");
    }
}
