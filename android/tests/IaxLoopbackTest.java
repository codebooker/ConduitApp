package local.relay.voice;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import static local.relay.voice.IaxFrame.*;
import static local.relay.voice.IaxJitterTest.packet;

/** Only the loopback interface, synthetic inbound audio and TX disabled. */
final class IaxLoopbackTest implements IaxPeer.Listener {
    volatile boolean active=true,online,busy,offline;
    final BlockingQueue<short[]> audio=new LinkedBlockingQueue<>();
    public boolean running(){return active;}
    public void online(IaxCodec codec){assert codec==IaxCodec.ULAW;online=true;}
    public void heartbeat(){}
    public void busy(boolean b){busy=b;}
    public void audio(short[] pcm){
        if(pcm!=null)assert busy;
        audio.add(pcm==null?new short[0]:pcm);
    }
    public void offline(){offline=true;}
    static void send(DatagramSocket server,byte[] b)throws Exception{
        server.send(new DatagramPacket(b,b.length));
    }
    static IaxFrame read(DatagramSocket server)throws Exception{
        DatagramPacket p=new DatagramPacket(new byte[MAX],MAX);
        server.receive(p);
        IaxFrame f=parse(p.getData(),p.getLength());
        assert f!=null&&f.type==IAX;
        return f;
    }
    void expect(int n)throws Exception{
        assert Arrays.equals(audio.poll(2,TimeUnit.SECONDS),G711.ULAW.decode(packet(n)));
    }
    void publicOpening()throws Exception{
        InetAddress local=InetAddress.getLoopbackAddress();
        try(DatagramSocket server=new DatagramSocket(0,local);DatagramSocket client=new DatagramSocket(0,local)){
            client.connect(local,server.getLocalPort());server.connect(local,client.getLocalPort());
            server.setSoTimeout(3000);
            IaxPeer peer=new IaxPeer(321,"N0ABC","allstar-public","s","allstar-public",new byte[]{1},true,this);
            byte[] token=new byte[64];Arrays.fill(token,(byte)'a');peer.appAuth("12345",token);
            FutureTask<Void> task=new FutureTask<>(()->{peer.run(new TestPeer(client));return null;});
            Thread worker=new Thread(task);worker.setDaemon(true);worker.start();
            try{
                assert read(server).command(NEW);
                send(server,full(567,321,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()));
                assert read(server).command(ACK);
                send(server,full(567,321,2,1,1,CONTROL,ANSWER,EMPTY));
                assert read(server).command(ACK);
                send(server,full(567,321,65525,2,1,VOICE,4,packet(0)));
                assert read(server).command(ACK);
                send(server,mini(567,65565,packet(2)));
                send(server,mini(567,65545,packet(1)));
                assert audio.poll(600,TimeUnit.MILLISECONDS)==null&&!online&&!peer.ready();
                expect(0);expect(1);expect(2);
                assert audio.poll(1,TimeUnit.SECONDS).length==0&&online&&!peer.ready();
            }finally{
                active=false;send(server,new byte[1]);task.get(2,TimeUnit.SECONDS);
            }
            assert offline&&audio.isEmpty();
            System.out.println("PASS AppAuth UDP short opening before confirmation, inverted minis across wrap and locked PTT");
        }
    }
    void run()throws Exception{
        InetAddress local=InetAddress.getLoopbackAddress();
        try(DatagramSocket server=new DatagramSocket(0,local);DatagramSocket client=new DatagramSocket(0,local)){
            client.connect(local,server.getLocalPort());server.connect(local,client.getLocalPort());
            server.setSoTimeout(3000);
            IaxPeer peer=new IaxPeer(321,"N0ABC","fixture","12345","iaxrpt",new byte[]{1},true,this);
            FutureTask<Void> task=new FutureTask<>(()->{peer.run(new TestPeer(client));return null;});
            Thread worker=new Thread(task);worker.setDaemon(true);worker.start();
            try{
                assert read(server).command(NEW);
                send(server,full(567,321,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()));
                assert read(server).command(ACK);
                send(server,full(567,321,2,1,1,CONTROL,ANSWER,EMPTY));
                assert read(server).command(ACK);
                send(server,full(567,321,65525,2,1,VOICE,4,packet(0)));
                assert read(server).command(ACK);expect(0);
                assert online&&busy&&!peer.ready();
                send(server,mini(567,65565,packet(2)));
                send(server,mini(567,65545,packet(1)));
                expect(1);expect(2);
                long start=System.nanoTime();
                send(server,mini(567,65605,packet(4)));
                short[] gap=audio.poll(2,TimeUnit.SECONDS);
                long waited=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
                assert gap!=null&&gap.length==160&&gap[80]==0&&waited>=40;
                expect(4);
                send(server,mini(567,65585,packet(3)));
                send(server,full(567,321,65625,3,1,CONTROL,UNKEY,EMPTY));
                assert read(server).command(ACK);
                assert audio.poll(2,TimeUnit.SECONDS).length==0;
                send(server,full(567,321,65700,4,1,CONTROL,KEY,EMPTY));
                assert read(server).command(ACK);
                send(server,mini(567,65700,packet(5)));expect(5);
                send(server,mini(567,65740,packet(7)));
                send(server,full(567,321,65760,5,1,CONTROL,UNKEY,EMPTY));
                send(server,mini(567,65720,packet(6)));
                assert read(server).command(ACK);
                expect(6);expect(7);
                assert audio.poll(2,TimeUnit.SECONDS).length==0;
                send(server,mini(567,65740,packet(9)));
                send(server,mini(567,65820,packet(7)));
                send(server,mini(567,65800,packet(6)));
                send(server,full(567,321,65800,6,1,CONTROL,KEY,EMPTY));
                assert read(server).command(ACK);
                expect(6);expect(7);
                assert busy&&!peer.ready();
                send(server,full(567,321,65840,7,1,CONTROL,UNKEY,EMPTY));
                assert read(server).command(ACK);
                assert audio.poll(2,TimeUnit.SECONDS).length==0;
                System.out.println("PASS loopback IAX resumed speech and distinct end markers after delayed second KEY");
                send(server,full(567,321,65841,8,1,IAX,PING,EMPTY));
                assert read(server).command(ACK);
                IaxFrame pong=read(server);
                assert pong.command(PONG)&&!pong.retry;
                for(int n=0;n<12;n++)
                    send(server,full(567,321,65842,9,pong.out,IAX,VNAK,EMPTY));
                IaxFrame repeat=read(server);
                assert repeat.command(PONG)&&repeat.retry&&repeat.out==pong.out;
                send(server,full(567,321,65843,9,pong.out+1,IAX,LAGRQ,EMPTY));
                assert read(server).command(ACK);
                IaxFrame lag=read(server);
                assert lag.command(LAGRP)&&lag.time==65843;
                send(server,full(567,321,65900,10,lag.out+1,CONTROL,KEY,EMPTY));
                assert read(server).command(ACK);
                send(server,mini(567,65900,packet(8)));expect(8);
                send(server,full(567,321,65920,11,lag.out+1,CONTROL,UNKEY,EMPTY));
                assert read(server).command(ACK);
                assert audio.poll(2,TimeUnit.SECONDS).length==0;
                System.out.println("PASS UDP duplicate loss burst, one resend and continued speech");
                active=false;
                send(server,mini(567,65860,packet(8)));
                task.get(3,TimeUnit.SECONDS);
                assert read(server).command(HANGUP);
                assert offline&&!busy&&audio.isEmpty();
                System.out.println("PASS loopback IAX reorder, late discard, timed gap "+waited+" ms, receive-only shutdown");
            }finally{active=false;}
        }
    }
    static final class Route implements Master.Listener {
        final Master master;
        final FutureTask<Void> task;
        final CountDownLatch online=new CountDownLatch(1);
        final BlockingQueue<short[]> received=new LinkedBlockingQueue<>();
        String error;
        Route(int port,InetAddress[] addresses,Route previous){
            IaxNode node=new IaxNode(Destination.iaxCode("12345"),(addresses==null?"[::1]:":"fixture.invalid:")+port,"fixture","12345","iaxrpt");
            master=new Master("N0ABC",node,new byte[]{1},this);
            IaxLink link=master.iax;
            if(previous!=null&&previous.online.getCount()==0){
                master.recoverFrom(previous.master);
                assert master.refreshDns();
            }else if(previous!=null){
                assert previous.master.iax.canAdvance();
                link.recoverFrom(previous.master);link.advanceFrom(previous.master.iax);
            }
            task=new FutureTask<>(()->{
                link.run(()->java.nio.channels.DatagramChannel.open().socket(),link::exchange,host->{
                    assert addresses!=null&&host.equals("fixture.invalid");
                    for(InetAddress ip:addresses)assert ip.isLoopbackAddress();
                    return addresses;
                });
                return null;
            });
            Thread worker=new Thread(task);worker.setDaemon(true);worker.start();
        }
        public boolean listenOnly(){return true;}
        public void failed(String reason){error=reason;}
        public void online(){online.countDown();}
        public void audio(int id,byte[] data){if(data!=null)received.add(IaxLink.unpack(data));}
        void stop()throws Exception{
            master.disconnect();task.get(2,TimeUnit.SECONDS);
            assert error==null&&!master.connected&&!master.iax.canAdvance();
        }
    }
    static int incoming(DatagramSocket server)throws Exception{
        DatagramPacket p=new DatagramPacket(new byte[MAX],MAX);
        server.receive(p);
        assert p.getAddress().isLoopbackAddress();
        server.connect(p.getSocketAddress());
        IaxFrame f=parse(p.getData(),p.getLength());
        assert f!=null&&f.command(NEW)&&f.field(7)==null;
        return f.source;
    }
    static void carrierOutage(boolean crossing)throws Exception{
        InetAddress host=InetAddress.getByName("127.0.0.1");
        try(DatagramSocket server=new DatagramSocket(0,host)){
            server.setSoTimeout(5000);
            Route route=new Route(server.getLocalPort(),new InetAddress[]{host},null);
            try{
                int local=incoming(server);
                send(server,full(567,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()));
                assert read(server).command(ACK);
                send(server,full(567,local,2,1,1,CONTROL,ANSWER,EMPTY));
                assert read(server).command(ACK)&&route.online.await(2,TimeUnit.SECONDS);
                if(crossing){
                    server.setSoTimeout(12500);
                    IaxFrame ping=read(server);
                    assert ping.command(PING)&&!ping.retry&&ping.out==1;
                    server.setSoTimeout(5000);
                }
                send(server,full(567,local,3,2,1,CONTROL,KEY,EMPTY));
                assert read(server).command(ACK);
                long start=Master.now();
                send(server,full(567,local,4,3,1,VOICE,4,packet(0)));
                assert read(server).command(ACK);
                assert Arrays.equals(route.received.poll(2,TimeUnit.SECONDS),G711.ULAW.decode(packet(0)));
                for(int i=crossing?1:0;i<5;i++){
                    IaxFrame probe=read(server);
                    assert probe.command(PING)&&probe.out==1&&probe.retry==(i!=0);
                    assert !route.master.enabled();
                }
                assert read(server).command(HANGUP);
                route.task.get(2,TimeUnit.SECONDS);
                long elapsed=Master.now()-start;
                assert elapsed>=9900&&elapsed<12000:elapsed;
                assert "IAX connection timed out".equals(route.error)&&RouteChange.retryable(route.error):route.error;
                assert !route.master.connected&&!route.master.iax.canAdvance();
                System.out.println("PASS IAX lost carrier on loopback, crossing="+crossing+" after "+elapsed+" ms, retry eligible and PTT locked");
            }finally{route.master.disconnect();}
        }
    }
    static void literal()throws Exception{
        int n=Destination.iaxCode("12345");
        for(String bad:new String[]{"[::]","[::ffff:7f00:1]","[ff02::1]","[fe80::1]","[::1%2]",
                "[:::1]","[::1::2]","[12345::]","[1:2:3:4:5:6:7:8::]","[1:2:3:4:5:6:7]",
                "[host]","[::1]x","[::1]:","[::1]:0","[::1]:65536","[::1]:45:67","[::1","::1"}){
            try{new IaxNode(n,bad,"user","12345","");throw new AssertionError(bad);}
            catch(IllegalArgumentException expected){}
        }
        for(String ip:new String[]{"2001:db8::a","::1","FD00::","2001:db8:0:0:0:0:1:2"}){
            IaxNode node=new IaxNode(n,"["+ip+"]","user","12345","");
            assert node.port==4569&&node.host.equals(ip);
        }
        try(DatagramSocket server=new DatagramSocket(0,InetAddress.getByName("::1"))){
            server.setSoTimeout(3000);
            Route r=new Route(server.getLocalPort(),null,null);
            try{
                int local=incoming(server);
                send(server,full(567,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()));
                assert read(server).command(ACK);
                send(server,full(567,local,2,1,1,CONTROL,ANSWER,EMPTY));
                assert read(server).command(ACK);
                assert r.online.await(2,TimeUnit.SECONDS)&&!r.master.enabled();
                send(server,full(567,local,3,2,1,VOICE,4,packet(0)));
                assert read(server).command(ACK);
                assert Arrays.equals(r.received.poll(2,TimeUnit.SECONDS),G711.ULAW.decode(packet(0)));
            }finally{r.stop();}
            assert read(server).command(HANGUP);
        }
        System.out.println("PASS IAX Direct bracketed IPv6, local voice, no resolver, invalid endpoints and PTT locked");
    }
    static void cascade(boolean moved)throws Exception{
        InetAddress[] endpoints={InetAddress.getByName("::1"),InetAddress.getByName("127.0.0.1")};
        try(DatagramSocket sink=new DatagramSocket(0,endpoints[0])){
            sink.setSoTimeout(3000);
            Route cancelled=new Route(sink.getLocalPort(),endpoints,null);
            incoming(sink);
            long stop=Master.now();cancelled.stop();
            assert Master.now()-stop<1000;
        }
        try(Loop.Pair pair=new Loop.Pair()){
            DatagramSocket silent=pair.v6,answer=pair.v4;
            silent.setSoTimeout(3000);answer.setSoTimeout(3000);
            int port=silent.getLocalPort();
            long start=Master.now();
            Route first=new Route(port,moved?new InetAddress[]{endpoints[0]}:endpoints,null);
            incoming(silent);
            first.task.get(25,TimeUnit.SECONDS);
            long elapsed=Master.now()-start;
            assert first.master.iax.canAdvance():first.error;
            if(moved){
                assert "IAX acknowledgment timed out".equals(first.error)&&elapsed>=11000:elapsed+" "+first.error;
                assert !first.master.iax.history.hasAlternative();
                Route unchanged=new Route(port,new InetAddress[]{endpoints[0]},first);
                unchanged.task.get(2,TimeUnit.SECONDS);
                assert "IAX node unavailable".equals(unchanged.error)&&!unchanged.master.iax.canAdvance();
            }else assert "IAX node did not answer".equals(first.error)&&elapsed>=4900&&elapsed<9000:elapsed;
            Route next=new Route(port,endpoints,first);
            assert next.master.refreshDns();
            try{
                int local=incoming(answer);
                send(answer,full(567,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()));
                assert read(answer).command(ACK);
                send(answer,full(567,local,2,1,1,CONTROL,ANSWER,EMPTY));
                assert read(answer).command(ACK);
                assert next.online.await(2,TimeUnit.SECONDS)&&!next.master.enabled();
                send(answer,full(567,local,3,2,1,VOICE,4,packet(0)));
                assert read(answer).command(ACK);
                assert Arrays.equals(next.received.poll(2,TimeUnit.SECONDS),G711.ULAW.decode(packet(0)));
            }finally{next.stop();}
            assert read(answer).command(HANGUP);
            answer.disconnect();
            long restart=Master.now();
            Route restored=new Route(port,endpoints,next);
            try{
                int local=incoming(answer);
                send(answer,full(568,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()));
                assert read(answer).command(ACK);
                send(answer,full(568,local,2,1,1,CONTROL,ANSWER,EMPTY));
                assert read(answer).command(ACK);
                assert restored.online.await(2,TimeUnit.SECONDS)&&!restored.master.enabled();
                long delay=Master.now()-restart;
                assert delay<2000:delay;
                send(answer,full(568,local,3,2,1,VOICE,4,packet(1)));
                assert read(answer).command(ACK);
                assert Arrays.equals(restored.received.poll(2,TimeUnit.SECONDS),G711.ULAW.decode(packet(1)));
                System.out.println("PASS IAX recovery on confirmed IPv4 in "+delay+" ms, fresh lookup and decoded voice");
            }finally{restored.stop();}
            assert read(answer).command(HANGUP);
            System.out.println("PASS IAX "+(moved?"moved single hostname":"silent IPv6 to IPv4")+" loopback in "+elapsed+" ms, decoded speech, cancellation and locked PTT");
        }
    }
    // Pause between sending NEW and checking the first retry timer. The
    // real socket already has the node's reply when the reader runs again.
    void queuedReply(int elapsed,boolean alternate)throws Exception{
        InetAddress local=InetAddress.getByName("127.0.0.1");
        try(DatagramSocket node=new DatagramSocket(0,local);
            java.nio.channels.DatagramChannel channel=java.nio.channels.DatagramChannel.open()){
            node.setSoTimeout(1500);
            channel.connect(node.getLocalSocketAddress());
            try(SessionSocket socket=new SessionSocket(channel)){
                java.util.function.LongSupplier clock=new java.util.function.LongSupplier(){
                    int calls;
                    public long getAsLong(){
                        if(++calls==1)return 0;
                        if(calls==2)try{
                            DatagramPacket request=new DatagramPacket(new byte[MAX],MAX);
                            node.receive(request);
                            assert parse(request.getData(),request.getLength()).command(NEW);
                            node.connect(request.getSocketAddress());
                            send(node,full(51,99,20,0,1,IAX,REJECT,EMPTY));
                            // send() can return before loopback delivery. Resume
                            // the simulated clock only after the refusal is queued.
                            try(java.nio.channels.Selector ready=java.nio.channels.Selector.open()){
                                channel.register(ready,java.nio.channels.SelectionKey.OP_READ);
                                assert ready.select(1500)>0:"loopback refusal never arrived";
                            }
                        }catch(Exception failure){throw new AssertionError(failure);}
                        assert calls<30;
                        return elapsed;
                    }
                };
                IaxPeer peer=new IaxPeer(99,"N0ABC","fixture","12345","iaxrpt",new byte[]{1},true,this,clock);
                // Prefix the real queued datagram with two unrelated packets.
                // They must not satisfy the readiness check above.
                ReflectorPeer wire=new ReflectorPeer(){
                    int prefix;
                    public void send(byte[] packet)throws java.io.IOException{socket.send(packet);}
                    public int readFor(byte[] data,long wait)throws java.io.IOException{return socket.readFor(data,wait);}
                    public int readNow(byte[] data)throws java.io.IOException{
                        if(prefix>=2)return socket.readNow(data);
                        byte[] packet=prefix++==0?new byte[]{1}:full(51,101,20,0,1,IAX,REJECT,EMPTY);
                        System.arraycopy(packet,0,data,0,packet.length);
                        return packet.length;
                    }
                };
                try{peer.run(wire,alternate);throw new AssertionError("refusal ignored");}
                catch(java.io.IOException expected){
                    assert "IAX node declined the call".equals(expected.getMessage()):expected;
                }
                assert peer.responded()&&!online&&offline&&audio.isEmpty();
                assert read(node).command(ACK):"repeated NEW before reading refusal";
            }
        }
    }
    void timedToken(boolean queued,int elapsed)throws Exception{
        class Wire implements ReflectorPeer {
            long now;
            int sends;
            boolean delivered;
            public void send(byte[] data){
                assert parse(data,data.length).command(NEW);
                if(++sends==1&&queued)now=elapsed;
            }
            int token(byte[] buffer){
                delivered=true;now=elapsed;
                byte[] bytes=full(51,99,2,0,1,IAX,CALLTOKEN,new Elements().text(54,"fixture").bytes());
                System.arraycopy(bytes,0,buffer,0,bytes.length);return bytes.length;
            }
            public int readNow(byte[] buffer){return delivered?-1:token(buffer);}
            public int readFor(byte[] buffer,long wait){
                if(!delivered)return token(buffer);
                now+=wait;return 0;
            }
        }
        Wire wire=new Wire();
        IaxPeer peer=new IaxPeer(99,"N0ABC","fixture","12345","iaxrpt",new byte[]{1},true,this,()->wire.now);
        try{peer.run(wire,true);throw new AssertionError();}
        catch(java.io.IOException e){assert e.getMessage().equals("IAX node did not answer"):e;}
        assert wire.sends==(elapsed<20000?2:1):"token at "+elapsed+" queued="+queued+" sends="+wire.sends;
        assert peer.responded()&&offline&&!online;
    }
    void noise(boolean cancel)throws Exception{
        class Wire implements ReflectorPeer {
            long now;
            int reads,sends;
            public void send(byte[] data){sends++;now=5000;}
            public int readNow(byte[] buffer){
                assert ++reads<=8;
                if(cancel)active=false;
                return 0;
            }
            public int readFor(byte[] buffer,long wait){throw new AssertionError();}
        }
        Wire wire=new Wire();
        IaxPeer peer=new IaxPeer(99,"N0ABC","fixture","12345","iaxrpt",new byte[]{1},true,this,()->wire.now);
        try{peer.run(wire,true);assert cancel;}
        catch(java.io.IOException e){assert !cancel&&e.getMessage().equals("IAX node did not answer"):e;}
        assert wire.reads==(cancel?1:8)&&wire.sends==1&&!peer.responded()&&offline&&!online;
    }
    // A selector wake can beat the queued datagrams when Android resumes
    // the reader. No clock advances while the bounded nonblocking read runs.
    void queuedEnd(int mode,int delay,boolean noise)throws Exception{
        class Wire implements ReflectorPeer {
            long now;
            int step,checks,acks;
            public void send(byte[] bytes){
                if(parse(bytes,bytes.length).command(ACK))acks++;
            }
            int put(byte[] dst,byte[] src){
                System.arraycopy(src,0,dst,0,src.length);
                return src.length;
            }
            public int readFor(byte[] dst,long wait){
                switch(step++){
                    case 0:return put(dst,full(51,99,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()));
                    case 1:return put(dst,full(51,99,2,1,1,CONTROL,ANSWER,EMPTY));
                    case 2:
                        if(mode==1)return put(dst,full(51,99,3,2,1,VOICE,4,packet(0)));
                        if(delay==10000)return put(dst,full(51,99,3,2,1,CONTROL,KEY,EMPTY));
                        break;
                }
                if(now!=0)throw new AssertionError("timer ran before queued hangup");
                now=delay;return 0;
            }
            public int readNow(byte[] dst){
                checks++;assert now==delay&&checks<=8;
                if(noise||checks==1)return 0;
                if(checks==2)return put(dst,full(52,98,4,2,1,IAX,HANGUP,EMPTY));
                int seq=mode==1||delay==10000?3:2;
                return put(dst,full(51,99,4,seq,1,IAX,HANGUP,EMPTY));
            }
        }
        Wire wire=new Wire();
        String user=mode==1?"allstar-public":mode==2?"radio":"fixture";
        IaxPeer peer=new IaxPeer(99,"N0ABC",user,"12345","iaxrpt",new byte[]{1},true,this,()->wire.now);
        if(mode==1){
            byte[] token=new byte[64];Arrays.fill(token,(byte)'a');peer.appAuth("12345",token);
        }else if(mode==2)peer.registered("54321");
        try{peer.run(wire);throw new AssertionError();}
        catch(java.io.IOException e){
            if(noise){
                assert wire.checks==8&&peer.endReason()==null&&e.getMessage().equals("IAX connection timed out"):e;
            }else{
                assert "IAX call ended".equals(e.getMessage())&&e.getMessage().equals(peer.endReason()):e;
                assert wire.checks==3&&wire.acks==(mode==1||delay==10000?4:3);
            }
        }
        assert offline&&online==(mode!=1)&&audio.isEmpty()&&!peer.ready();
    }
    enum Stall { TIMER, ONLINE, BUSY, FIRST_BLOCK }
    void delayedOpening(int delay,Stall stall)throws Exception{
        class Wire implements ReflectorPeer {
            long now;
            int step;
            IaxPeer peer;
            public void send(byte[] bytes){}
            public int readNow(byte[] dst){return -1;}
            public int readFor(byte[] dst,long wait){
                byte[] frame;
                switch(step++){
                    case 0:frame=full(51,99,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());break;
                    case 1:frame=full(51,99,2,1,1,CONTROL,ANSWER,EMPTY);break;
                    case 2:frame=full(51,99,3,2,1,VOICE,4,packet(0));break;
                    case 3:
                        peer.conceal(new short[]{42});
                        peer.carrier(false);
                        assert !online&&audio.isEmpty();
                        now=1600;
                        if(stall==Stall.TIMER){
                            now+=delay;
                            // A packet queued immediately before the delayed timer
                            // runs must survive even when the greeting has expired.
                            peer.receive(new short[]{99});
                            peer.carrier(false);
                        }
                        return 0;
                    case 4:
                        assert online&&!busy;
                        peer.receive(new short[]{123});
                        peer.carrier(false);
                        active=false;
                        return 0;
                    default:throw new AssertionError();
                }
                System.arraycopy(frame,0,dst,0,frame.length);
                return frame.length;
            }
        }
        var wire=new Wire();
        var sink=new IaxPeer.Listener(){
            public boolean running(){return active;}
            public void online(IaxCodec codec){
                IaxLoopbackTest.this.online(codec);
                if(stall==Stall.ONLINE)wire.now+=delay;
            }
            public void busy(boolean b){
                busy=b;
                if(b&&audio.isEmpty()&&stall==Stall.BUSY)wire.now+=delay;
            }
            public void heartbeat(){}
            public void audio(short[] pcm){
                IaxLoopbackTest.this.audio(pcm);
                if(audio.size()==1&&stall==Stall.FIRST_BLOCK)wire.now+=delay;
            }
            public void offline(){offline=true;}
        };
        var peer=wire.peer=new IaxPeer(99,"N0ABC","allstar-public","s","allstar-public",new byte[]{1},true,sink,()->wire.now);
        byte[] token=new byte[64];Arrays.fill(token,(byte)'a');peer.appAuth("12345",token);
        peer.run(wire);
        assert offline&&!busy;
        if(delay<1200||stall==Stall.FIRST_BLOCK)
            assert Arrays.equals(audio.remove(),G711.ULAW.decode(packet(0)));
        if(delay<1200)
            assert Arrays.equals(audio.remove(),new short[]{42});
        assert audio.remove().length==0:"stale WT opening at "+delay+" stall="+stall;
        if(stall==Stall.TIMER){
            assert Arrays.equals(audio.remove(),new short[]{99});
            assert audio.remove().length==0;
        }
        assert Arrays.equals(audio.remove(),new short[]{123});
        assert audio.remove().length==0&&audio.isEmpty();
    }
    static void deadlineChecks()throws Exception{
        for(int delay:new int[]{0,1199,1200,1201,5000})for(var stall:Stall.values())
            new IaxLoopbackTest().delayedOpening(delay,stall);
        System.out.println("PASS 20 WT openings across timer, online, busy and audio stalls, repair expiry and fresh speech");
        for(int mode:new int[]{0,2})for(int delay:new int[]{10000,30000,30001})
            new IaxLoopbackTest().queuedEnd(mode,delay,false);
        for(int delay:new int[]{1600,1601,30000})new IaxLoopbackTest().queuedEnd(1,delay,false);
        new IaxLoopbackTest().queuedEnd(0,30000,true);
        System.out.println("PASS queued IAX hangup before carrier expiry, reconnect and AppAuth opening, bounded noise");
        for(boolean flag:new boolean[]{false,true}){
            new IaxLoopbackTest().noise(flag);
            for(int elapsed:new int[]{19999,20000,20001})new IaxLoopbackTest().timedToken(flag,elapsed);
        }
        System.out.println("PASS IAX setup token deadline on both receive paths, bounded empty datagrams and cancellation");
        for(boolean alternate:new boolean[]{true,false})for(int elapsed:new int[]{5000,20001})
            new IaxLoopbackTest().queuedReply(elapsed,alternate);
        System.out.println("PASS IAX queued refusal before NEW resend or alternate after stalled reader, wrong call and short datagram skipped");
    }
    public static void main(String[] args)throws Exception{
        if(args.length>0&&args[0].equals("moved")){cascade(true);return;}
        deadlineChecks();
        if(args.length>0&&args[0].equals("deadline"))return;
        new IaxLoopbackTest().publicOpening();new IaxLoopbackTest().run();literal();cascade(false);cascade(true);carrierOutage(false);carrierOutage(true);}
}
