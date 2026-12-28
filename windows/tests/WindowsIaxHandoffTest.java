package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.net.*;
import java.nio.channels.DatagramChannel;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import static java.nio.charset.StandardCharsets.US_ASCII;
import javax.swing.SwingUtilities;
import static local.relay.voice.IaxFrame.*;
import static local.relay.voice.IaxLoopbackTest.*;

/** Use the Windows session and real UDP reader, without a microphone or public node. */
public final class WindowsIaxHandoffTest {
    static boolean background;
    static IaxFrame ping(DatagramSocket server,int local,int seq,int in)throws Exception{
        send(server,full(567,local,seq+1,seq,in,IAX,PING,EMPTY));
        assert read(server).command(ACK);
        IaxFrame reply=read(server);
        assert reply.command(PONG);
        return reply;
    }
    // Production ASL rejects private addresses. Keep validation intact, supply
    // a documentation address and map only that route to the local UDP peer.
    static final class Access implements NodeLease.Registry,AslRoute.Access {
        final InetSocketAddress target=new InetSocketAddress("192.0.2.1",4569);
        int registrations,tokens,lookups;
        public String number(){return "54321";}
        public int register(String call,BooleanSupplier active){
            assert active.getAsBoolean()&&call.equals("N0ABC");
            registrations++;return 120;
        }
        public InetSocketAddress resolve(String n,BooleanSupplier active){
            assert active.getAsBoolean()&&n.equals("12345");
            lookups++;return target;
        }
        public AslRoute open(String call,String n,BooleanSupplier active)throws java.io.IOException{
            assert call.equals("N0ABC");tokens++;
            var peer=resolve(n,active);
            return new AslRoute(peer.getAddress(),peer.getPort(),"a".repeat(64).getBytes(US_ASCII));
        }
    }
    static IaxFrame packet(DatagramSocket server)throws Exception{
        var p=new DatagramPacket(new byte[MAX],MAX);
        server.receive(p);
        assert p.getAddress().isLoopbackAddress();
        if(!server.isConnected())server.connect(p.getSocketAddress());
        return parse(p.getData(),p.getLength());
    }
    static void voice(DatagramSocket server,int local,Session s,boolean nodeMode,IaxCodec codec)throws Exception{
        try(var tx=codec==IaxCodec.GSM?new GsmVoice():null;
            var peer=codec==IaxCodec.GSM?new GsmVoice():null){
            voice(server,local,s,nodeMode,codec,tx,peer);
        }
    }
    static void voice(DatagramSocket server,int local,Session s,boolean nodeMode,IaxCodec codec,
                      GsmVoice tx,GsmVoice peer)throws Exception{
        Master m=s.link;
        assert m.iax.format==codec;
        assert m.socket.remoteAddress.isLoopbackAddress()&&server.getInetAddress().isLoopbackAddress();
        short[] samples=new short[160];
        for(int i=0;i<samples.length;i++)samples[i]=(short)(1900*Math.sin(i*.35));
        // GSM is stateful. The second packet must advance the transmitter's
        // predictor independently of the simulated remote station.
        byte[] encoded=tx==null?codec.law.encode(samples):tx.encodeFrame(samples);
        byte[] next=tx==null?encoded:tx.encodeFrame(samples);
        assert m.reserve();
        try{
            m.startGroup();
            m.writeVoice(IaxLink.pack(samples));
            m.writeVoice(IaxLink.pack(samples));
        }finally{m.endCall();m.releaseGroup();}
        if(!nodeMode){
            var key=packet(server);
            assert key.type==CONTROL&&key.code==KEY;
        }
        var first=packet(server);
        assert first.type==VOICE&&!first.mini&&first.code==codec.mask&&Arrays.equals(first.data,encoded);
        var second=packet(server);
        assert second.mini&&Arrays.equals(second.data,next);
        var release=packet(server);
        assert release.type==CONTROL&&release.code==UNKEY;
        // Acknowledge the entire burst and send a new keyed reply on this socket.
        int ack=release.out+1;
        send(server,full(567,local,2000,5,ack,CONTROL,KEY,EMPTY));
        assert read(server).command(ACK);
        if(peer!=null)encoded=peer.encodeFrame(samples);
        send(server,full(567,local,2000,6,ack,VOICE,codec.mask,encoded));
        assert read(server).command(ACK);
        var window=background?new BackgroundReply(s):null;
        int frames=background?6:2;
        var reply=new byte[frames][];
        reply[0]=encoded;
        for(int i=1;i<frames;i++){
            // Different payloads catch repeats or swaps across a window change.
            for(int j=0;j<samples.length;j++)samples[j]=(short)(1900*Math.sin((i*160+j)*.35));
            reply[i]=peer==null?codec.law.encode(samples):peer.encodeFrame(samples);
            send(server,mini(567,2000+20*i,reply[i]));
            if(window!=null&&(i==1||i==3)){
                window.change(i+1,i==1);
                assert !m.reserve():"PTT unlocked on window transition";
            }
        }
        for(int i=0;i<frames;i++){
            var block=s.queue.poll(2,TimeUnit.SECONDS);
            var expected=peer==null?codec.law.decode(reply[i]):peer.decodeFrames(reply[i]);
            assert block!=null&&block.id()==1&&Arrays.equals(block.samples(),expected):s.mode+" "+codec+" frame "+i;
        }
        if(window!=null)window.connected();
        assert s.drops==0&&s.stream==1;
        assert !m.reserve():"PTT during received voice";
        send(server,full(567,local,2000+20*frames,7,ack,CONTROL,UNKEY,EMPTY));
        assert read(server).command(ACK);
    }
    static void shortOpening(DatagramSocket server,int local,int seq,int ack,Session s,IaxCodec codec,boolean complete,int split)throws Exception{
        Master m=s.link;
        var socket=m.socket;
        short[] source=new short[160];
        for(int i=0;i<source.length;i++)source[i]=(short)(2500*Math.sin(i*.27));
        byte[] encoded=codec.law.encode(source);
        send(server,full(567,local,2000,seq,ack,VOICE,codec.mask,Arrays.copyOf(encoded,split)));
        assert read(server).command(ACK);
        // A subsequent PONG proves that the reader processed the full frame.
        // No KEY preceded it. At this point only a partial playback block exists.
        ping(server,local,seq+1,ack);
        assert s.queue.isEmpty()&&m.iax.active;
        s.observeRoute(null,s.suspendedMs());
        assert s.routeMissing&&m.socket==socket&&!m.reserve();
        s.checkPeerRoute();
        assert s.waitingForPeer&&!m.reserve();
        if(complete)send(server,mini(567,2010,Arrays.copyOfRange(encoded,split,160)));
        var block=s.queue.poll(2,TimeUnit.SECONDS);
        short[] expected=Arrays.copyOf(codec.law.decode(encoded),complete?160:split);
        assert block!=null&&Arrays.equals(block.samples(),expected):s.mode+" "+codec+" "+complete+" "+(block==null?-1:block.samples().length);
        assert s.drops==0&&m.socket==socket&&s.routePaused()&&!m.reserve();
        System.out.println("PASS Windows "+s.mode+" "+codec+" "+split+" sample opener through route loss, "+expected.length+" exact samples and PTT locked");
    }
    enum Wake { NONE, BEFORE_ANSWER, AFTER_ANSWER }
    static void verify(Conduit ui,QuickTune.Mode mode,boolean retry,IaxCodec codec,Wake wake,int split)throws Exception{
        boolean setupSleep=wake!=Wake.NONE;
        try(var server=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"));
            var wire=DatagramChannel.open()){
            server.setSoTimeout(3000);
            var sleep=new java.util.concurrent.atomic.AtomicLong();
            var create=new java.util.concurrent.FutureTask<>(()->setupSleep?
                new Session(ui,false,mode,sleep::get):new Session(ui,false,mode));
            SwingUtilities.invokeAndWait(create);
            Session s=create.get();
            var access=new Access();
            boolean nodeMode=mode==QuickTune.Mode.NODE,wt=mode==QuickTune.Mode.ASL;
            var node=nodeMode?new IaxNode(Destination.nodeCode("12345"),(NodeLease.Registry)access):
                wt?new IaxNode(Destination.aslCode("12345"),(AslRoute.Access)access):
                new IaxNode(Destination.iaxCode("12345"),"127.0.0.1:"+server.getLocalPort(),"fixture","12345","iaxrpt");
            Master m=s.link=new Master("N0ABC",node,new byte[]{1},s);
            SwingUtilities.invokeAndWait(()->ui.session=s);
            Thread reader=mode==QuickTune.Mode.IAX?m:new Thread(()->m.iax.run(
                ()->new DatagramSocket((SocketAddress)null){
                    public void connect(SocketAddress address)throws SocketException{
                        assert access.target.equals(address);
                        wire.socket().connect(server.getLocalSocketAddress());
                    }
                    public DatagramChannel getChannel(){return wire;}
                },m.iax::exchange));
            reader.start();
            try{
                var login=packet(server);
                assert login.command(NEW)&&login.field(7)==null;
                assert new String(login.field(6),US_ASCII).equals(node.user);
                assert new String(login.field(2),US_ASCII).equals(nodeMode?"54321":wt?"12345":"0");
                if(wt)assert new String(login.field(4),US_ASCII).equals("a".repeat(64)+"/N0ABC");
                int local=login.source;
                send(server,full(567,local,1,0,1,IAX,ACCEPT,new Elements().number(9,codec.mask,4).bytes()));
                assert read(server).command(ACK);
                if(wake==Wake.BEFORE_ANSWER)sleep.set(250);
                else if(!wt&&!retry){
                    s.observeRoute(null,s.suspendedMs());
                    s.checkPeerRoute();
                    assert s.waitingForPeer&&!m.reserve();
                    Thread.sleep(15);
                }
                send(server,full(567,local,2,1,1,CONTROL,ANSWER,EMPTY));
                assert read(server).command(ACK);
                if(nodeMode){
                    var key=packet(server);
                    assert key.type==TEXT&&new String(key.data,US_ASCII).equals("!NEWKEY1!\0");
                }
                if(wt){
                    assert !s.wasOnline&&!m.reserve();
                    if(wake==Wake.AFTER_ANSWER)sleep.set(1000);
                    if(!retry&&!setupSleep){
                        var peer=s.connectedPeer();
                        assert peer!=null&&peer.isLoopbackAddress();
                        s.observeRoute(Session.routePath(peer.getAddress(),0),s.suspendedMs()+1000);
                    }
                }
                if(wt||setupSleep){
                    long until=System.nanoTime()+3_000_000_000L;
                    while(!s.wasOnline&&System.nanoTime()<until)Thread.sleep(10);
                }
                int seq=2;
                if(!retry)Thread.sleep(15);
                if(setupSleep)assert s.wasOnline&&s.waitingForPeer&&s.pressTicket()==null:
                    mode+" accepted setup answer after sleep before the route poll";
                IaxFrame old=ping(server,local,seq++,nodeMode?2:1);
                assert s.wasOnline&&m.unlockGroup(m.tg,60,false);
                if(!retry){
                    assert !m.reserve()&&s.waitingForPeer:"setup answer unlocked PTT after route change or sleep";
                    old=ping(server,local,seq++,old.out+1);
                    synchronized(m){s.checkPeerRoute();}
                }
                assert !s.routePaused()&&m.reserve():"fresh setup exchange did not restore PTT";
                m.releaseGroup();
                s.observeRoute(null,s.suspendedMs());
                assert s.routeMissing&&!m.reserve();
                var original=m.socket;
                assert original!=null&&s.connectedPeer().isLoopbackAddress();
                s.checkPeerRoute(()->{throw new IllegalStateException("adapter busy");});
                assert s.unverifiedRoute()&&!m.reserve()&&m.socket==original;
                s.checkPeerRoute(()->null);
                assert !s.unverifiedRoute()&&s.routeMissing&&!m.reserve()&&m.socket==original;
                Thread.sleep(75);
                s.checkPeerRoute();
                assert s.waitingForPeer&&!s.routeMissing;
                if(retry){
                    // Same sequence is sent again on the restored path. Its
                    // ACK cannot prove when the original reached the peer.
                    IaxFrame duplicate=read(server);
                    assert duplicate.retry&&duplicate.command(PONG);
                    assert duplicate.out==old.out&&duplicate.time==old.time;
                }
                Thread.sleep(12);
                // Peer PING cumulatively acknowledges the pre-hold PONG.
                IaxFrame fresh=ping(server,local,seq++,old.out+1);
                synchronized(m){
                    s.checkPeerRoute();
                    assert m.connected&&s.routePaused()&&!m.reserve():"old UDP acknowledgement unlocked Windows PTT";
                }
                var confirmed=ping(server,local,seq,fresh.out+1);
                synchronized(m){
                    s.checkPeerRoute();
                    assert !s.routePaused()&&m.reserve()&&m.canStart();
                    m.releaseGroup();
                }
                if(retry)voice(server,local,s,nodeMode,codec);
                else if(wake!=Wake.AFTER_ANSWER)shortOpening(server,local,seq+1,confirmed.out+1,s,codec,wake==Wake.NONE,split);
            }finally{
                m.disconnect();reader.join(3000);
                SwingUtilities.invokeAndWait(()->ui.session=null);
            }
            assert !reader.isAlive()&&read(server).command(HANGUP);
            assert access.registrations==(nodeMode?1:0)&&access.tokens==(wt?1:0);
            assert access.lookups==(wt||nodeMode?1:0)&&!m.nodeRefreshPending();
            System.out.println("PASS Windows retained "+mode+" "+codec+" UDP, "+(setupSleep?wake+", ":"")+(retry?"retried PONG rejected, fresh ACK and two-way synthetic voice":"old ACK rejected, no outbound KEY or voice")+", clean hangup");
        }
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsIaxHandoffTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        try{
            background=Arrays.asList(args).contains("--background");
            // Satisfy the online badge from a fixture without a public lookup.
            AslStats.request("12345",Master.now(),Runnable::run,()->AslStats.UNKNOWN).get();
            var create=new java.util.concurrent.FutureTask<>(()->{
                FlatDarkLaf.setup();Skin.theme();
                var app=new Conduit();app.leveling=false;
                if(background)BackgroundReply.show(app);
                return app;
            });
            SwingUtilities.invokeAndWait(create);
            var app=create.get();
            try{
                for(var mode:new QuickTune.Mode[]{QuickTune.Mode.IAX,QuickTune.Mode.NODE,QuickTune.Mode.ASL}){
                    for(var codec:new IaxCodec[]{IaxCodec.ULAW,IaxCodec.ALAW})for(int split:new int[]{79,80,81}){
                        verify(app,mode,false,codec,Wake.NONE,split);
                        verify(app,mode,false,codec,Wake.BEFORE_ANSWER,split);
                    }
                    if(mode==QuickTune.Mode.ASL)verify(app,mode,false,IaxCodec.ULAW,Wake.AFTER_ANSWER,0);
                    for(var codec:IaxCodec.values())verify(app,mode,true,codec,Wake.NONE,0);
                }
                if(background)System.out.println("PASS IAX Direct, Node and WT: exact receive samples across minimize and restore, PTT locked");
            }finally{SwingUtilities.invokeAndWait(app::dispose);}
        }catch(Throwable error){error.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
