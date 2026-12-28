package local.relay.voice;

import java.net.*;
import static local.relay.voice.EchoPeerTest.*;

// QA's short interruption with the Mac route monitor and native GSM.
final class MacEchoPathTest implements Master.Listener, EchoPeer.Transport {
    long now=1;
    int blocks,ends,answers;
    boolean buffered;
    public long elapsedTimeMs(){return now;}
    public long suspendedMs(){return 0;}
    public void online(){answers++;}
    public void failed(String reason){throw new AssertionError(reason);}
    public void audio(int from,byte[] data){
        if(data==null){ends++;return;}
        assert data.length==320&&ends==0;
        blocks++;
    }
    public boolean quietForPress(){return !buffered;}
    public void send(boolean control,byte[] data){assert control:"Unexpected outgoing voice";}
    public void close(){}
    byte[] voice(int n){
        short[] samples=new short[640];
        for(int i=0;i<samples.length;i++)samples[i]=(short)(5000*Math.sin(i*.2+n));
        try(var gsm=new GsmVoice()){return EchoVoice.packet(n,gsm.encode(samples));}
    }
    void run(boolean proxy,boolean leave)throws Exception{
        var m=new Master("N0ABC",Destination.echoCode("123456"),new byte[0],this);
        m.el.route(proxy);
        var path=new MacPath();
        var route=new MacPath.Route(InetAddress.getLoopbackAddress(),1);
        var hold=new TalkHold();
        var hello=EchoControl.hello("K1XYZ-R","Test");
        var bye=EchoControl.goodbye();
        try(var peer=new EchoPeer(this,m.el,"N0ABC","Test","K1XYZ-R",false)){
            path.observe(m,hold,route,0);
            peer.start(0);
            peer.receive(true,hello,hello.length,now);
            assert m.unlockGroup(m.tg,60,false)&&m.reserve();
            m.releaseGroup();
            peer.receive(false,voice(22),144,now=5);
            peer.tick(now=45);
            assert m.occupied()&&path.observe(m,hold,null,0);
            now+=75;
            assert path.observe(m,hold,route,0)&&path.paused();
            buffered=true;
            peer.receive(false,voice(23),144,now);
            for(int i=0;i<12;i++){
                peer.receive(true,hello,hello.length,++now);
                assert m.connected&&!m.reserve()&&!m.freshAck();
            }
            buffered=false;
            peer.tick(++now);
            peer.tick(now=450);
            peer.tick(now=951);
            assert blocks==8&&ends==1&&answers==1:blocks+" blocks "+ends+" ends";
            assert m.unlockGroup(m.tg,60,false)&&m.enabled();
            assert !m.occupied()&&!m.freshAck()&&!m.reserve()&&!peer.readyForPress();
            assert !path.observe(m,hold,route,0)&&path.paused();
            if(leave){
                peer.receive(true,bye,bye.length,++now);
                assert !m.connected&&peer.state()==EchoPeer.State.LEFT&&!m.reserve();
            }else{
                peer.receive(true,hello,hello.length,++now);
                assert path.observe(m,hold,route,0)&&!path.paused();
                assert m.reserve()&&m.canStart()&&peer.readyForPress();
                m.releaseGroup();
            }
        }
    }
    // The synthetic deadline advances instantly. Wait for the exact TCP
    // bytes on the receiving end without consuming the selector event.
    static void queuedBytes(EchoRegistration refresh,int bytes)throws Exception{
        var field=EchoRegistration.class.getDeclaredField("socket");
        field.setAccessible(true);
        var channel=(java.nio.channels.SocketChannel)field.get(refresh);
        var in=channel.socket().getInputStream();
        long limit=System.nanoTime()+2_000_000_000L;
        while(in.available()<bytes){
            if(System.nanoTime()>=limit)throw new AssertionError("directory bytes did not arrive");
            Thread.sleep(1);
        }
    }
    // A queued directory reply can outlive the selector's wait while
    // the media thread is stalled. Do not issue a second BUSY for it.
    static void queuedRenewal(String response,boolean split,boolean hangup)throws Exception{
        Inet4Address local=(Inet4Address)InetAddress.getByName("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,1,local);
            DatagramSocket control=new DatagramSocket(0,local);
            DatagramSocket audio=new DatagramSocket(0,local)){
            server.setSoTimeout(2000);
            EchoDirect direct=new EchoDirect(local,local,0,0,audio.getLocalPort(),control.getLocalPort());
            try(EchoPeer peer=new EchoPeer(direct,new Fixture(),ME,"Local",REMOTE);
                EchoRegistration refresh=new EchoRegistration(-300000,
                    new InetSocketAddress(local,server.getLocalPort()),local,ME,new byte[]{'x'},()->true)){
                peer.start(0);
                DatagramPacket probe=read(control);
                peer.receive(true,hello,hello.length,0);
                direct.poll(peer,()->0,refresh);
                try(Socket client=server.accept()){
                    client.setSoTimeout(2000);
                    // Finish the nonblocking connect/write without injecting
                    // another SDES that could be mistaken for the queued BYE.
                    if(client.getInputStream().available()==0)direct.poll(peer,()->1,refresh);
                    byte[] busy=EchoDirectory.command(ME,EchoDirectory.Status.BUSY,new byte[]{'x'});
                    assert java.util.Arrays.equals(client.getInputStream().readNBytes(busy.length),busy);
                    client.setTcpNoDelay(true);
                    if(split){
                        client.getOutputStream().write(response.charAt(0));
                        queuedBytes(refresh,1);
                        direct.poll(peer,()->2,refresh);
                    }
                    client.getOutputStream().write((split?response.substring(1):response).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    queuedBytes(refresh,response.length()-(split?1:0));
                    if(hangup){
                        // Sending on loopback does not guarantee that the receiver
                        // has the datagram yet. Establish the queued-BYE precondition
                        // before advancing the simulated clock past the deadline.
                        reply(control,probe,bye);
                        long limit=System.nanoTime()+2_000_000_000L;
                        while(direct.quietForPress()){
                            if(System.nanoTime()>=limit)throw new AssertionError("BYE did not arrive");
                            Thread.sleep(1);
                        }
                    }
                    boolean refused=false;
                    try{direct.poll(peer,()->15001,refresh);}
                    catch(EchoDirectory.Rejected rejected){refused=true;}
                    if(hangup){
                        assert !refused&&peer.state()==EchoPeer.State.LEFT:peer.state()+" refused="+refused+" split="+split;
                    }else{
                        assert refused==response.equals("NO"):"lost directory refusal";
                        if(!refused)assert refresh.deadline()==15001+(response.equals("OK")?300000:15000):
                            "queued reply "+response+" deadline "+refresh.deadline();
                    }
                }
            }
        }
    }
    void dialGuard()throws Exception{
        var actual=new MacPath.Dial();
        assert actual.get()==actual&&actual.get()==actual;
        byte[] id=new byte[6];
        for(int i=0;i<id.length;i++){
            var attempt=new MacPath.Dial(()->id,()->now);
            assert attempt.get()==attempt;
            id[i]++;
            assert attempt.get()==null;
            id[i]--;
            assert attempt.get()==null;
        }
        assert new MacPath.Dial(()->{now+=250;return id;},()->now).get()==null;
        var release=new java.util.concurrent.CountDownLatch(1);
        try{
            var stalled=new MacPath.Dial(()->{
                try{release.await(2,java.util.concurrent.TimeUnit.SECONDS);}
                catch(InterruptedException stopped){Thread.currentThread().interrupt();}
                return id;
            },()->now);
            assert stalled.get()==null;
            assert new MacPath.Dial(()->id,()->now).get()!=null;
        }finally{release.countDown();}

        var local=(Inet4Address)InetAddress.getByName("127.0.0.1");
        var m=new Master("N0ABC",Destination.echoCode("123456"),new byte[0],this);
        m.el.currentNetwork=new MacPath.Dial(()->new byte[]{
            (byte)(m.el.stage==EchoLink.Stage.LOGIN?1:0)},()->now);
        try(var direct=new ServerSocket(0,1,local);var proxy=new ServerSocket(0,1,local)){
            direct.setSoTimeout(500);proxy.setSoTimeout(100);
            var session=new EchoSession("N0ABC","Local",true,m.el,java.util.List.of(local),
                new InetSocketAddress(local,proxy.getLocalPort()),EchoSession::now,
                InetAddress::getAllByName,direct.getLocalPort());
            try{
                session.connect(EchoRoute.Mode.AUTO,"123456",new byte[]{'x'},new byte[]{'x'});
                throw new AssertionError("stale login");
            }catch(java.io.InterruptedIOException expected){
                assert m.el.stage==EchoLink.Stage.LOGIN;
            }finally{session.cancel();}
            try(var peer=direct.accept()){
                peer.setSoTimeout(500);
                assert peer.getInputStream().read()==-1;
            }
            try(var peer=proxy.accept()){throw new AssertionError("stale proxy fallback");}
            catch(SocketTimeoutException expected){}
        }
    }
    public static void main(String[] args)throws Exception{
        if(!MacEchoPathTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        new MacEchoPathTest().dialGuard();
        System.out.println("PASS Mac native route snapshot, sleep, stalled query, retired Direct login and no proxy fallback");
        for(boolean split:new boolean[]{false,true}){
            queuedRenewal("OK",split,false);
            queuedRenewal("NO",split,false);
            queuedRenewal("NO",split,true);
        }
        queuedRenewal("",false,false);
        queuedRenewal("O",false,false);
        System.out.println("PASS EchoLink Direct queued directory decisions, partial timeout and hangup after stall");
        for(boolean proxy:new boolean[]{true,false})for(boolean leave:new boolean[]{true,false})
            new MacEchoPathTest().run(proxy,leave);
        System.out.println("PASS Mac EchoLink Direct and proxy flags, 75 ms speech interruption, buffered control, fresh permission and BYE");
    }
}
