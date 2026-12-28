package local.relay.voice;

import java.net.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import static local.relay.voice.EchoProxyFrameTest.*;

public class EchoProxyTest {
    static Inet4Address ip(String s)throws IOException{return (Inet4Address)InetAddress.getByName(s);}
    static void expect(InputStream in,byte[] expected)throws IOException{
        byte[] b=new byte[expected.length];
        new DataInputStream(in).readFully(b);assert Arrays.equals(expected,b);
    }
    static long now(){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());}
    static void run(int status)throws Exception{
        boolean denied=status==1;
        boolean offline=status==2;
        Inet4Address local=ip("127.0.0.1"),server=ip("192.0.2.1"),peer=ip("192.0.2.2");
        try(ServerSocket listen=new ServerSocket(0,1,local)){
            listen.setSoTimeout(3000);
            FutureTask<Void> service=new FutureTask<>(()->{
                try(Socket socket=listen.accept()){
                    socket.setSoTimeout(3000);
                    InputStream in=socket.getInputStream();
                    OutputStream out=socket.getOutputStream();
                    out.write(ascii("12345678"));
                    expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                    expect(in,hex("01c000020100000000"));
                    if(offline){
                        out.write(hex("04000000000400000001000000"));
                        assert in.read()==-1;
                        return null;
                    }
                    if(denied){
                        out.write(hex("07000000000100000002"));
                        assert in.read()==-1;
                        return null;
                    }
                    out.write(hex("04000000000400000000000000"));
                    if(status==3){
                        byte[] login=EchoSessionTest.message(in,2,null);
                        assert login[0]=='l';
                        out.write(EchoProxyFrame.pack(2,null,ascii("O")));
                        EchoDirectoryTest.expectOpen(socket);
                        out.write(EchoProxyFrame.pack(2,null,ascii("K")));
                        expect(in,hex("030000000000000000"));
                        out.write(hex("030000000000000000"));
                        expect(in,hex("01c000020100000000"));
                        out.write(hex("04000000000400000000000000"));
                    }
                    expect(in,hex("02000000000100000073"));
                    if(status==3){
                        String text=EchoDirectoryTest.listing.replace("Hilltop","+++ Hilltop");
                        int split=text.indexOf("+++")+3;
                        out.write(EchoProxyFrame.pack(2,null,ascii(text.substring(0,split))));
                        EchoDirectoryTest.expectOpen(socket);
                        for(byte b:ascii(text.substring(split)))out.write(EchoProxyFrame.pack(2,null,new byte[]{b}));
                        // A final CR can be in flight when the client sends CLOSE.
                        out.write(EchoProxyFrame.pack(2,null,ascii("\r")));
                    }else out.write(hex("0200000000070000004040400a300a2b0200000000020000002b2b"));
                    expect(in,hex("030000000000000000"));
                    out.write(hex("030000000000000000"));
                    expect(in,EchoProxyFrame.pack(6,peer,EchoControl.hello("N0ABC","Local")));
                    out.write(EchoProxyFrame.pack(6,server,EchoControl.goodbye()));
                    out.write(EchoProxyFrame.pack(6,peer,EchoControl.hello("K1XYZ-R","Remote")));
                    out.write(EchoProxyFrame.pack(6,peer,EchoControl.goodbye()));
                    assert in.read()==-1;
                }
                return null;
            });
            new Thread(service).start();
            try(EchoProxy proxy=new EchoProxy(new Socket(local,listen.getLocalPort()),"N0ABC",ascii("example"))){
                try{
                    if(status==3)new EchoDirectory(proxy,server,"N0ABC").update(EchoDirectory.Status.ONLINE,ascii("x"));
                    byte[] reply=proxy.directory(server,ascii("s"),256);
                    if(status==3)assert EchoDirectory.lookup(reply,"123456").description.equals("+++ Hilltop");
                    else assert Arrays.equals(reply,ascii("@@@\n0\n+++"))&&status==0;
                }catch(IOException e){
                    if(offline){
                        assert e.getMessage().equals("EchoLink proxy directory unavailable");
                        assert RouteChange.retryable(e.getMessage());
                    }else{
                        if(!denied||!"EchoLink proxy access denied".equals(e.getMessage()))throw e;
                        assert !RouteChange.retryable(e.getMessage());
                    }
                }
                if(status==0||status==3){
                    proxy.select(peer);
                    EchoPeerTest.Fixture f=new EchoPeerTest.Fixture();
                    try(EchoPeer p=new EchoPeer(proxy,f,"N0ABC","Local","K1XYZ-R")){
                        p.start(now());proxy.poll(p);assert p.state()==EchoPeer.State.CALLING;
                        proxy.poll(p);assert f.online==1;
                        proxy.poll(p);assert p.state()==EchoPeer.State.LEFT;
                    }
                }
            }
            service.get(5,TimeUnit.SECONDS);
        }
    }
    // An app resume can put complete TCP frames on either side of the
    // buffered stream. No extra time is granted to finish a partial frame.
    static void queued(boolean channel,int action)throws Exception{
        Inet4Address local=ip("127.0.0.1"),station=ip("192.0.2.2");
        try(ServerSocket server=new ServerSocket(0,1,local);
            Socket client=channel?java.nio.channels.SocketChannel.open(server.getLocalSocketAddress()).socket():
                new Socket(local,server.getLocalPort());
            Socket other=server.accept()){
            other.setSoTimeout(1500);
            OutputStream out=other.getOutputStream();
            byte[] bye=EchoProxyFrame.pack(EchoProxyFrame.CONTROL,station,EchoPeerTest.bye);
            byte[] hello=EchoProxyFrame.pack(EchoProxyFrame.CONTROL,station,EchoPeerTest.hello);
            ByteArrayOutputStream pending=new ByteArrayOutputStream();
            if(action==2||action==6)pending.write(hello);
            if(action==7)pending.write(EchoProxyFrame.pack(EchoProxyFrame.AUDIO,station,EchoPeerTest.voice(1)));
            if(action==3)pending.write(EchoProxyFrame.pack(EchoProxyFrame.CONTROL,local,EchoPeerTest.bye));
            int split=action==8?5:bye.length-1;
            boolean partial=action==4||action==8;
            if(partial)pending.write(bye,0,split);
            else if(action!=2)pending.write(bye);
            out.write(ascii("12345678"));
            if(!channel)out.write(pending.toByteArray());
            try(EchoProxy proxy=new EchoProxy(client,"N0ABC",ascii("example"))){
                expect(other.getInputStream(),hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                if(channel){
                    out.write(pending.toByteArray());
                    try(java.nio.channels.Selector ready=java.nio.channels.Selector.open()){
                        client.getChannel().register(ready,java.nio.channels.SelectionKey.OP_READ);
                        assert ready.select(1500)>0;
                    }
                }
                proxy.select(station);
                EchoPeerTest.Fixture f=new EchoPeerTest.Fixture();
                try(EchoPeer p=f.peer){
                    long start=now()-(partial?11000:51000);
                    p.start(start);
                    boolean connected=action==1||action==3||action==5||action==7;
                    if(connected)p.controlMessage(EchoPeerTest.hello,EchoPeerTest.hello.length,start);
                    if(action==5){
                        EchoRefresh refresh=new EchoRefresh(0);
                        assert refresh.due(300000);
                        proxy.refresh(p,new EchoDirectory((address,request,limit)->{
                            throw new AssertionError("renewal after queued departure");
                        },local,"N0ABC"),ascii("x"),refresh,EchoProxyTest::now);
                    }else proxy.poll(p);
                    if(partial){
                        assert p.state()==EchoPeer.State.CALLING&&f.sent==2;
                        out.write(bye,split,bye.length-split);
                        proxy.poll(p);
                    }
                    EchoPeer.State expected=action==2?EchoPeer.State.UNANSWERED:
                        connected?EchoPeer.State.LEFT:EchoPeer.State.REFUSED;
                    assert p.state()==expected:action+" expected "+expected+" got "+p.state();
                    assert f.online==(expected==EchoPeer.State.LEFT?1:0);
                }
            }
        }
    }
    // The proxy read starts before expiry, but its body returns after the
    // deadline. Subsequent records are already in the buffered TCP stream.
    static void stalled(boolean online,boolean renewal,int ahead,int delay,boolean truncated)throws Exception{
        Inet4Address server=ip("192.0.2.1"),station=ip("192.0.2.2");
        long[] clock={49999};
        ByteArrayOutputStream stream=new ByteArrayOutputStream();
        stream.write(ascii("12345678"));
        for(int n=0;n<ahead;n++){
            if(n%3==0)stream.write(EchoProxyFrame.pack(5,station,EchoPeerTest.voice(n)));
            if(n%3==1)stream.write(EchoProxyFrame.pack(6,server,EchoPeerTest.bye));
            if(n%3==2)stream.write(EchoProxyFrame.pack(6,station,EchoPeerTest.hello));
        }
        if(ahead!=0)stream.write(EchoProxyFrame.pack(6,station,EchoPeerTest.bye));
        else stream.write(EchoProxyFrame.pack(6,station,EchoPeerTest.hello));
        if(renewal){
            stream.write(EchoProxyFrame.pack(4,null,new byte[4]));
            if(!truncated){
                stream.write(EchoProxyFrame.pack(3,null,new byte[0]));
                stream.write(EchoProxyFrame.pack(4,null,new byte[4]));
                stream.write(EchoProxyFrame.pack(2,null,ascii("OK")));
                stream.write(EchoProxyFrame.pack(3,null,new byte[0]));
            }
        }
        ByteArrayOutputStream sent=new ByteArrayOutputStream();
        Socket wire=new Socket(){
            public InputStream getInputStream(){
                return new ByteArrayInputStream(stream.toByteArray()){
                    public synchronized int read(byte[] b,int posInBuffer,int length){
                        // Handshake and first frame header, then the delayed body.
                        if(pos>=17)clock[0]=50000+delay;
                        else length=Math.min(length,17-pos);
                        return super.read(b,posInBuffer,length);
                    }
                };
            }
            public OutputStream getOutputStream(){return sent;}
        };
        EchoPeerTest.Fixture f=new EchoPeerTest.Fixture();
        try(EchoProxy proxy=new EchoProxy(wire,"N0ABC",ascii("example"),ignored->{},()->clock[0]);
            EchoPeer p=f.peer){
            proxy.select(station);p.start(0);
            if(online)p.controlMessage(EchoPeerTest.hello,EchoPeerTest.hello.length,0);
            p.tick(40000);
            if(renewal){
                EchoRefresh refresh=new EchoRefresh(0);
                assert refresh.due(300000);
                EchoDirectory directory=new EchoDirectory(proxy,server,"N0ABC");
                try{
                    proxy.refresh(p,directory,ascii("x"),refresh,()->300000);
                    if(truncated)throw new AssertionError("ignored incomplete renewal");
                }catch(EOFException failure){if(!truncated)throw failure;}
                // STATUS and CLOSE belong to the renewal, never media.
                assert sent.size()==22+9+9:sent.size();
                if(truncated){
                    try{
                        directory.update(EchoDirectory.Status.OFFLINE,ascii("x"));
                        throw new AssertionError("reused interrupted tunnel");
                    }catch(IOException failure){
                        assert "EchoLink directory stream interrupted".equals(failure.getMessage());
                    }
                    assert sent.size()==40;
                }else directory.update(EchoDirectory.Status.OFFLINE,ascii("x"));
            }else proxy.poll(p);
            boolean ended=ahead>0&&ahead<8;
            EchoPeer.State expected=online?(ended?EchoPeer.State.LEFT:EchoPeer.State.EXPIRED):
                (ended?EchoPeer.State.REFUSED:EchoPeer.State.UNANSWERED);
            assert p.state()==expected:"at "+clock[0]+" expected "+expected+" got "+p.state();
            assert f.speech.isEmpty()&&f.hearts==(online?1:0)&&f.sent==2;
        }
    }
    // The proxy buffers the next packet beside the login challenge. Fail
    // the first online heartbeat before the media loop reads that packet.
    static void failedHeartbeat(int ahead,boolean sameHost,int length)throws Exception{
        Inet4Address station=ip("192.0.2.2");
        ByteArrayOutputStream stream=new ByteArrayOutputStream();
        stream.write(ascii("12345678"));
        for(int i=0;i<ahead;i++)stream.write(EchoProxyFrame.pack(6,station,EchoPeerTest.hello));
        byte[] frame=EchoProxyFrame.pack(6,sameHost?station:ip("192.0.2.3"),EchoPeerTest.bye);
        stream.write(frame,0,length<0?frame.length:length);
        Socket wire=new Socket(){
            public InputStream getInputStream(){return new ByteArrayInputStream(stream.toByteArray());}
            public OutputStream getOutputStream(){return new OutputStream(){
                int writes;
                public void write(int b){throw new AssertionError();}
                public void write(byte[] b)throws IOException{
                    if(++writes==3)throw new IOException("failed heartbeat");
                    if(writes>3)throw new AssertionError("extra write");
                }
            };}
        };
        EchoPeerTest.Fixture listener=new EchoPeerTest.Fixture();
        try(EchoProxy proxy=new EchoProxy(wire,"N0ABC",ascii("example"))){
            proxy.select(station);
            try(EchoPeer peer=new EchoPeer(proxy.borrowMedia(),listener,"N0ABC","Local",EchoPeerTest.REMOTE)){
                EchoPeer.State result=EchoSession.runMedia(peer,false,true,()->true,()->{
                    long start=EchoSession.now();
                    peer.controlMessage(EchoPeerTest.hello,EchoPeerTest.hello.length,start);
                    peer.tick(start+10001);
                    throw new AssertionError("heartbeat succeeded");
                });
                boolean left=sameHost&&ahead<8&&length<0;
                assert result==(left?EchoPeer.State.LEFT:EchoPeer.State.LOST):ahead+" "+length;
                assert !peer.running()&&!peer.begin(10002)&&listener.hearts==1&&listener.online==1;
            }
        }
    }
    // Simulate a microphone write failure after the TCP reader took the
    // last bytes of a compound packet, just before dispatch to the peer.
    static void inFlight(boolean match,boolean bye)throws Exception{
        Inet4Address station=ip("192.0.2.2");
        ByteArrayOutputStream control=new ByteArrayOutputStream();
        control.write(EchoControl.hello(match?EchoPeerTest.REMOTE:"K9ZZZ","Remote"));
        if(bye)control.write(EchoPeerTest.bye,8,EchoPeerTest.bye.length-8);
        ByteArrayOutputStream stream=new ByteArrayOutputStream();
        stream.write(ascii("12345678"));
        stream.write(EchoProxyFrame.pack(6,station,control.toByteArray()));
        EchoPeer[] active=new EchoPeer[1];
        Socket wire=new Socket(){
            public InputStream getInputStream(){
                return new ByteArrayInputStream(stream.toByteArray()){
                    public synchronized int read(byte[] bytes,int offset,int count){
                        if(pos==0)return super.read(bytes,offset,Math.min(count,8));
                        int n=super.read(bytes,offset,count);
                        if(available()==0)active[0].mediaFailed();
                        return n;
                    }
                };
            }
            public OutputStream getOutputStream(){return new ByteArrayOutputStream();}
        };
        EchoPeerTest.Fixture listener=new EchoPeerTest.Fixture();
        try(EchoProxy proxy=new EchoProxy(wire,"N0ABC",ascii("example"));
            EchoPeer peer=new EchoPeer(proxy.borrowMedia(),listener,"N0ABC","Local",EchoPeerTest.REMOTE)){
            proxy.select(station);active[0]=peer;
            EchoPeer.State result=EchoSession.runMedia(peer,false,true,()->true,()->{
                peer.controlMessage(EchoPeerTest.hello,EchoPeerTest.hello.length,EchoSession.now());
                proxy.poll(peer);
            });
            assert result==(match&&bye?EchoPeer.State.LEFT:EchoPeer.State.LOST);
            assert listener.hearts==1&&listener.online==1&&!peer.running();
        }
    }
    static void queuedMedia()throws Exception{
        InetAddress local=InetAddress.getLoopbackAddress();
        Inet4Address station=ip("192.0.2.2");
        try(ServerSocket server=new ServerSocket(0,1,local);
            java.nio.channels.SocketChannel channel=java.nio.channels.SocketChannel.open(
                new InetSocketAddress(local,server.getLocalPort()));
            Socket remote=server.accept()){
            OutputStream out=remote.getOutputStream();
            out.write(ascii("12345678"));
            EchoPeerTest.Fixture f=new EchoPeerTest.Fixture();
            try(EchoProxy proxy=new EchoProxy(channel.socket(),"N0ABC",ascii("example"));
                EchoPeer peer=new EchoPeer(proxy.borrowMedia(),f,"N0ABC","Local",EchoPeerTest.REMOTE,false)){
                proxy.select(station);
                peer.start(now());
                byte[] hello=EchoProxyFrame.pack(6,station,EchoPeerTest.hello);
                out.write(hello);
                proxy.poll(peer);
                assert peer.readyForPress();
                f.suspended=12000;
                ByteArrayOutputStream backlog=new ByteArrayOutputStream();
                for(int i=0;i<12;i++)backlog.write(hello);
                out.write(backlog.toByteArray());
                for(int i=0;i<12;i++){
                    proxy.poll(peer);
                    assert f.hearts==1&&!peer.readyForPress();
                }
                out.write(hello);
                proxy.poll(peer);
                assert f.hearts==2&&peer.readyForPress();
                System.out.println("PASS proxy buffered SDES after sleep waits for fresh confirmation");
                for(int split:new int[]{0,4,hello.length-1}){
                    int before=f.hearts;
                    if(split>0)out.write(hello,0,split);
                    FutureTask<Void> idle=new FutureTask<>(()->{proxy.poll(peer);return null;});
                    Thread reader=new Thread(idle);
                    reader.setDaemon(true);reader.start();
                    Thread.sleep(40);
                    assert !idle.isDone();
                    f.boundary=new Object();
                    proxy.recheckPath();
                    idle.get(2,TimeUnit.SECONDS);
                    assert !peer.readyForPress()&&peer.running()&&f.hearts==before;
                    if(split>0){
                        out.write(hello,split,hello.length-split);
                        proxy.poll(peer);
                        assert !peer.readyForPress()&&f.hearts==before;
                    }
                    out.write(hello);
                    proxy.poll(peer);
                    assert peer.readyForPress()&&f.hearts==before+1;
                }
                System.out.println("PASS proxy route return during idle, partial header and partial payload without reconnect");
                byte[] voice=EchoProxyFrame.pack(5,station,EchoPeerTest.voice(1));
                out.write(voice,0,4);
                long limit=now()+1500;
                while(peer.readyForPress()&&now()<limit)Thread.yield();
                assert !peer.idleForChange()&&!peer.begin(now());
                FutureTask<Void> worker=new FutureTask<>(()->{proxy.poll(peer);return null;});
                new Thread(worker).start();
                try{
                    Thread.sleep(40);
                    assert !worker.isDone()&&!peer.readyForPress()&&!peer.begin(now());
                    assert f.speech.isEmpty();
                }finally{
                    out.write(voice,4,voice.length-4);
                }
                worker.get(2,TimeUnit.SECONDS);
                peer.tick(now()+400);
                assert f.speech.size()==1&&peer.readyForPress();
                ByteArrayOutputStream batch=new ByteArrayOutputStream();
                batch.write(hello);
                batch.write(EchoProxyFrame.pack(6,station,EchoPeerTest.bye));
                out.write(batch.toByteArray());
                proxy.poll(peer);
                assert peer.running()&&!peer.idleForChange()&&!peer.begin(now());
                proxy.poll(peer);
                assert peer.state()==EchoPeer.State.LEFT;
            }
        }
    }
    static void lateCopies()throws Exception{
        for(int seq:new int[]{0,42,65535})for(int kind=0;kind<5;kind++){
            EchoPeerTest.Fixture f=new EchoPeerTest.Fixture();
            try(EchoPeer peer=new EchoPeer(f,f,EchoPeerTest.ME,"Local",EchoPeerTest.REMOTE,false)){
                peer.start(0);
                peer.receive(true,EchoPeerTest.hello,EchoPeerTest.hello.length,1);
                byte[] last=EchoPeerTest.voice(seq);
                peer.receive(false,last,last.length,10);
                assert f.speech.size()==1;
                for(int at:new int[]{330,370,489}){
                    peer.receive(false,last,last.length,at);
                    assert f.ends==1&&f.speech.size()==1:"proxy replayed tail at "+at;
                    assert peer.readyForPress()&&peer.deadline()==10000:"proxy duplicate blocked PTT";
                }
                byte[] fresh=last.clone();
                if(kind==0)fresh=EchoPeerTest.voice((seq+1)&65535);
                if(kind==1)fresh[143]^=1;
                if(kind==2)fresh[7]^=1;
                if(kind==3)fresh[11]^=1;
                peer.receive(false,fresh,fresh.length,kind==4?490:489);
                assert f.speech.size()==2&&!peer.readyForPress():"lost new proxy opener";
            }
        }
    }
    static void idleReader()throws Exception{
        for(long ms:new long[]{1,2,8,2000,6000,30000,Integer.MAX_VALUE}){
            long limit=TimeUnit.MILLISECONDS.toNanos(ms);
            for(long fraction:new long[]{0,1,500000,999999})
                assert EchoTunnel.selectorMillis(limit-fraction)==ms;
        }
        // Count empty-selector retries separately from the expiry check.
        // A spurious platform wake is valid, so only assert the rounding.
        InetAddress local=InetAddress.getLoopbackAddress();
        for(boolean frozen:new boolean[]{false,true}){
            try(ServerSocket service=new ServerSocket(0,1,local);
                var channel=java.nio.channels.SocketChannel.open(new InetSocketAddress(local,service.getLocalPort()));
                Socket remote=service.accept()){
                int[] reads={0};
                try(EchoTunnel tunnel=new EchoTunnel(channel,()->{reads[0]++;return frozen?0:now();})){
                    int waits=0;
                    for(int i=0;i<50;i++){
                        reads[0]=0;
                        tunnel.boundRead(frozen?8:now()+8,8);
                        try{tunnel.input.read();throw new AssertionError("idle proxy produced input");}
                        catch(SocketTimeoutException expected){waits+=reads[0]-1;}
                    }
                    System.out.println("EchoLink idle proxy, frozen="+frozen+", "+waits+" selector waits per 50 deadlines");
                }
            }
        }
    }
    static void sleepingReader()throws Exception{
        InetAddress local=InetAddress.getLoopbackAddress();
        try(ServerSocket service=new ServerSocket(0,1,local);
            var channel=java.nio.channels.SocketChannel.open(new InetSocketAddress(local,service.getLocalPort()));
            Socket remote=service.accept()){
            // The phone sleeps after the proxy computes its remaining
            // greeting time but before the empty channel begins selecting.
            var elapsed=new java.util.concurrent.atomic.AtomicLong();
            long start=now();
            try(EchoProxy proxy=new EchoProxy(channel.socket(),"N0ABC",ascii("example"),
                    ignored->{},()->elapsed.getAndAdd(3000))){
                throw new AssertionError("silent proxy accepted");
            }catch(EchoProxy.SilentGreeting expected){
                assert now()-start<1000:"spent expired greeting budget after wake";
                assert !channel.isOpen();
                remote.setSoTimeout(1000);
                assert remote.getInputStream().read()==-1:"response to silent proxy";
            }
        }
        try(ServerSocket service=new ServerSocket(0,1,local);
            var channel=java.nio.channels.SocketChannel.open(new InetSocketAddress(local,service.getLocalPort()));
            Socket remote=service.accept()){
            var elapsed=new java.util.concurrent.atomic.AtomicLong();
            try(EchoTunnel tunnel=new EchoTunnel(channel,elapsed::get)){
                tunnel.boundRead(5000,5000);
                elapsed.set(4990);
                long start=now();
                try{tunnel.input.read();throw new AssertionError("unexpected proxy input");}
                catch(SocketTimeoutException expected){assert now()-start<1000:"lost partial sleep credit";}
                // Already queued bytes can carry a terminal decision. Drain
                // them at expiry, then allow a new budget on the same tunnel.
                remote.getOutputStream().write(42);
                long limit=now()+1000;
                while(tunnel.quietForPress()&&now()<limit)Thread.sleep(1);
                assert !tunnel.quietForPress();
                elapsed.set(5000);
                assert tunnel.input.read()==42;
                tunnel.drained();
                try{tunnel.input.read();throw new AssertionError("waited beyond expiry");}
                catch(SocketTimeoutException expected){}
                tunnel.boundRead(6000,1000);
                remote.getOutputStream().write(43);
                assert tunnel.input.read()==43;
            }
        }
        System.out.println("PASS EchoLink empty proxy read expires after sleep without sending login");
    }
    static void partialSleepWriter()throws Exception{
        InetAddress local=InetAddress.getLoopbackAddress();
        try(ServerSocket service=new ServerSocket(0,1,local);
            var channel=java.nio.channels.SocketChannel.open(new InetSocketAddress(local,service.getLocalPort()));
            Socket remote=service.accept()){
            channel.socket().setSendBufferSize(4096);
            // Leave 20 ms after sleep, then freeze the injected clock. Repeated
            // OP_WRITE waits must share the remaining local budget.
            var elapsed=new java.util.concurrent.atomic.AtomicLong();
            byte[] frame=new byte[4*1024*1024];
            try(EchoTunnel tunnel=new EchoTunnel(channel,()->elapsed.getAndSet(1980))){
                long start=now();
                try{tunnel.write(frame,Long.MAX_VALUE);throw new AssertionError("stalled write succeeded");}
                catch(SocketTimeoutException expected){
                    assert !channel.isOpen();
                    assert now()-start<1000:"proxy write reused sleep time";
                }
            }
        }
        System.out.println("PASS stalled EchoLink write preserves partial sleep credit");
    }
    static void blockedWriter()throws Exception{
        InetAddress local=InetAddress.getLoopbackAddress();
        for(int budget:new int[]{350,2000}){
            try(ServerSocket service=new ServerSocket(0,1,local);
                var channel=java.nio.channels.SocketChannel.open(new InetSocketAddress(local,service.getLocalPort()));
                Socket remote=service.accept()){
                remote.setSoTimeout(3000);
                channel.socket().setSendBufferSize(4096);
                var slept=new java.util.concurrent.atomic.AtomicLong();
                byte[] frame=new byte[4*1024*1024];
                try(EchoTunnel tunnel=new EchoTunnel(channel,slept::get)){
                    FutureTask<Void> task=new FutureTask<>(()->{
                        try{
                            tunnel.write(frame,budget==2000?Long.MAX_VALUE:budget);
                            throw new AssertionError("resumed expired write");
                        }catch(SocketTimeoutException expired){assert !channel.isOpen();}
                        return null;
                    });
                    new Thread(task).start();
                    InputStream input=remote.getInputStream();
                    assert input.read()==0;
                    // Withhold reads until the sender has filled the TCP window.
                    Thread.sleep(50);
                    assert !task.isDone();
                    slept.set(budget);
                    int count=1;
                    byte[] data=new byte[16384];
                    for(int n;(n=input.read(data))>=0;)count+=n;
                    task.get(3,TimeUnit.SECONDS);
                    assert count<frame.length:"expired frame completed";
                }
            }
        }
        System.out.println("PASS stalled EchoLink writes stop at transaction and media deadlines across sleep");
    }
    static void cancelledSelector()throws Exception{
        InetAddress local=InetAddress.getLoopbackAddress();
        try(ServerSocket service=new ServerSocket(0,1,local);
            var channel=java.nio.channels.SocketChannel.open(new InetSocketAddress(local,service.getLocalPort()));
            Socket remote=service.accept()){
            // Disconnect exactly between the empty channel read and select.
            class CancelClock implements EchoDirect.Clock{
                EchoTunnel active;
                public long now(){
                    try{active.close();}catch(IOException failure){throw new AssertionError(failure);}
                    return 0;
                }
            }
            CancelClock clock=new CancelClock();
            try(EchoTunnel tunnel=new EchoTunnel(channel,clock)){
                clock.active=tunnel;
                tunnel.boundRead(5000,5000);
                try{tunnel.input.read();throw new AssertionError("read after disconnect");}
                catch(java.nio.channels.ClosedChannelException expected){assert !channel.isOpen();}
            }
        }
        System.out.println("PASS EchoLink disconnect before proxy select reports closed channel");
    }
    // Split inside the header or body, or leave the entire SDES in the
    // read-ahead buffer. The second record arrives in a later fill.
    static void delayedControl(int split,int delay,boolean bye)throws Exception{
        Inet4Address station=ip("192.0.2.2");
        long[] clock={100},stamp={-1};
        byte[] first=EchoProxyFrame.pack(6,station,bye?EchoPeerTest.bye:EchoPeerTest.hello);
        int boundary=8+(split==0?first.length:split);
        boolean[] releaseNext={false};
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        bytes.write(ascii("12345678"));
        bytes.write(first);
        bytes.write(EchoProxyFrame.pack(6,station,EchoPeerTest.hello));
        Socket wire=new Socket(){
            public InputStream getInputStream(){
                return new ByteArrayInputStream(bytes.toByteArray()){
                    public synchronized int available(){
                        return releaseNext[0]?super.available():8+first.length-pos;
                    }
                    public synchronized int read(byte[] b,int offset,int len){
                        if(!releaseNext[0])len=Math.min(len,available());
                        if(pos<boundary)len=Math.min(len,boundary-pos);
                        else clock[0]=100+delay;
                        return super.read(b,offset,len);
                    }
                };
            }
            public OutputStream getOutputStream(){return new ByteArrayOutputStream();}
        };
        EchoPeerTest.Fixture f=new EchoPeerTest.Fixture(){
            public void heartbeat(long at){stamp[0]=at;super.heartbeat(at);}
        };
        try(EchoProxy proxy=new EchoProxy(wire,"N0ABC",ascii("example"),ignored->{},()->clock[0]);
            EchoPeer p=f.peer){
            proxy.select(station);
            p.start(0);
            p.controlMessage(EchoPeerTest.hello,EchoPeerTest.hello.length,0);
            if(split==0){clock[0]+=delay;p.tick(clock[0]);}
            proxy.poll(p);
            if(bye){assert p.state()==EchoPeer.State.LEFT;return;}
            assert p.state()==EchoPeer.State.ONLINE;
            assert stamp[0]==(delay>Master.CONFIRMATION_MS?0:100):stamp[0];
            assert !p.expiryDue(50099)&&p.expiryDue(50100);
            releaseNext[0]=true;
            p.tick(clock[0]);
            proxy.poll(p);
            assert stamp[0]==100+delay:stamp[0];
            assert !p.expiryDue(50100);
        }
    }
    public static void main(String[] args)throws Exception{
        for(int split:new int[]{0,3,11})for(int delay:new int[]{9000,11000,11001})
            for(boolean bye:new boolean[]{false,true})delayedControl(split,delay,bye);
        System.out.println("PASS EchoLink proxy first-byte heartbeat age, expiry, fresh recovery and delayed BYE");
        cancelledSelector();
        idleReader();
        sleepingReader();
        partialSleepWriter();
        blockedWriter();
        if(args.length==1&&args[0].equals("write"))return;
        lateCopies();
        System.out.println("PASS 15 delayed proxy copies, PTT, changed source, timestamp, payload, wrap and reuse");
        queuedMedia();
        System.out.println("PASS EchoLink proxy queued voice, split header and buffered BYE guard PTT and handoff");
        for(boolean match:new boolean[]{true,false})for(boolean bye:new boolean[]{true,false})inFlight(match,bye);
        System.out.println("PASS proxy in-flight departure races, matching call required, no heartbeat revival");
        for(int ahead:new int[]{0,1,7,8})for(boolean same:new boolean[]{true,false})
            for(int size:new int[]{-1,0,5,11})failedHeartbeat(ahead,same,size);
        System.out.println("PASS 32 proxy heartbeat failures with complete, split, unrelated and over-budget departures");
        for(int n:new int[]{1,2,3,7,8,0})for(int delay:new int[]{0,1,250})
            for(int mode=0;mode<3;mode++)stalled(mode!=0,mode==2,n,delay,false);
        stalled(true,true,1,0,true);
        System.out.println("PASS 54 proxy reads crossing expiry, queued BYE, bounded noise and renewal framing");
        for(boolean channel:new boolean[]{false,true})for(int action=0;action<9;action++)queued(channel,action);
        System.out.println("PASS EchoLink proxy queued BYE outranks expiry, late SDES ignored, partial frames preserved");
        run(1);run(2);run(0);run(3);
        System.out.println("PASS EchoLink proxy loopback, split login and listing, refusal before directory data, tunnel and station isolation");
    }
}
