package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import static local.relay.voice.EchoProxyFrameTest.ascii;
import static local.relay.voice.EchoProxyTest.*;
import static local.relay.voice.EchoPeerTest.*;

public class EchoRenewalTest {
    static void direct(boolean reject)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,1,local);
            DatagramSocket ctrl=new DatagramSocket(0,local);
            DatagramSocket audio=new DatagramSocket(0,local)){
            server.setSoTimeout(3000);
            EchoDirect direct=new EchoDirect(local,local,0,0,audio.getLocalPort(),ctrl.getLocalPort());
            Fixture fixture=new Fixture();
            long start=EchoSession.now();
            try(EchoPeer peer=new EchoPeer(direct,fixture,ME,"Local",REMOTE);
                EchoRegistration refresh=new EchoRegistration(start-300000,
                    new InetSocketAddress(local,server.getLocalPort()),local,ME,ascii("x"),()->true)){
                peer.start(start);DatagramPacket helloOut=read(ctrl);
                reply(ctrl,helloOut,hello);direct.poll(peer,EchoSession::now);
                assert peer.state()==EchoPeer.State.ONLINE;
                DatagramPacket here=stationInfo(audio);
                // First writable event may coincide with connect completion.
                direct.poll(peer,EchoSession::now,refresh);
                try(Socket client=server.accept()){
                    client.setSoTimeout(2500);
                    reply(audio,here,voice(0));
                    for(int n=0;n<4&&fixture.speech.isEmpty();n++)direct.poll(peer,EchoSession::now,refresh);
                    assert fixture.speech.size()==1;
                    if(client.getInputStream().available()==0){
                        reply(ctrl,helloOut,hello);direct.poll(peer,EchoSession::now,refresh);
                    }
                    expect(client.getInputStream(),new byte[]{108,78,48,65,66,67,-84,-84,120,13,66,85,83,89});
                    client.getOutputStream().write(reject?'N':'O');
                    direct.poll(peer,EchoSession::now,refresh);
                    reply(audio,here,voice(1));
                    while(fixture.speech.size()<2&&EchoSession.now()-start<2500)direct.poll(peer,EchoSession::now,refresh);
                    assert fixture.speech.size()==2;
                    client.getOutputStream().write(reject?'O':'K');
                    boolean rejected=false;
                    try{
                        while(refresh.deadline()<start+20000&&EchoSession.now()-start<2500)
                            direct.poll(peer,EchoSession::now,refresh);
                    }catch(EchoDirectory.Rejected expected){rejected=true;}
                    assert rejected==reject;
                    if(!reject)assert refresh.deadline()>=start+300000;
                }
            }
        }
    }
    static final class Listener implements EchoSession.Listener {
        final AtomicLong time=new AtomicLong();
        final CountDownLatch audio=new CountDownLatch(1),tail=new CountDownLatch(1);
        int beats,blocks,offline;
        public void route(boolean proxy){assert proxy;}
        public void heartbeat(long receivedElapsed){beats++;}
        public void online(String station){time.set(300000);}
        public void audio(short[] samples){assert samples.length==640;blocks++;audio.countDown();}
        public void end(){tail.countDown();}
        public boolean running(){return true;}
        public void offline(){offline++;}
    }
    enum Action {SUCCESS,CANCEL,REJECT,RETRY,STALLED_CLOSE}
    static void proxy(Action action)throws Exception{
        Inet4Address local=ip("127.0.0.1"),station=ip("192.0.2.15");
        try(ServerSocket server=new ServerSocket(0,1,local)){
            server.setSoTimeout(3000);
            Listener listener=new Listener();
            EchoSession session=new EchoSession("N0ABC","Local",true,listener,ip("192.0.2.1"),
                new InetSocketAddress(local,server.getLocalPort()),listener.time::get);
            FutureTask<EchoPeer.State> client=new FutureTask<>(()->session.connect(
                EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example")));
            Thread worker=new Thread(client);worker.setDaemon(true);worker.start();
            try(Socket socket=server.accept()){
                socket.setSoTimeout(3000);
                InputStream in=socket.getInputStream();OutputStream out=socket.getOutputStream();
                out.write(ascii("12345678"));expect(in,EchoProxyFrameTest.hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                EchoSessionTest.directory(in,out,0);EchoSessionTest.directory(in,out,1);
                expect(in,EchoProxyFrame.pack(6,station,EchoControl.hello("N0ABC","Local")));
                byte[] control=EchoProxyFrame.pack(6,station,hello);
                out.write(control);
                byte[] open=hex("01c000020100000000"),close=hex("030000000000000000");
                expect(in,open);
                if(action==Action.RETRY){
                    out.write(hex("04000000000400000001000000"));
                    out.write(EchoProxyFrame.pack(5,station,voice(0)));
                    assert listener.audio.await(2,TimeUnit.SECONDS);
                    listener.time.set(315000);out.write(control);
                    expect(in,open);
                }
                if(action==Action.CANCEL)session.cancel();
                out.write(hex("04000000000400000000000000"));
                if(action!=Action.CANCEL){
                    String sent=new String(EchoSessionTest.message(in,2,null),java.nio.charset.StandardCharsets.ISO_8859_1);
                    assert sent.startsWith("lN0ABC\u00ac\u00acx\rBUSY");
                    out.write(EchoProxyFrame.pack(2,null,ascii(action==Action.REJECT?"N":"O")));
                    out.write(EchoProxyFrame.pack(5,ip("192.0.2.55"),voice(1)));
                    out.write(control);
                    out.write(EchoProxyFrame.pack(5,station,voice(1)));
                    assert listener.audio.await(2,TimeUnit.SECONDS);
                    if(action==Action.SUCCESS)assert listener.tail.await(2,TimeUnit.SECONDS);
                    out.write(EchoProxyFrame.pack(2,null,ascii(action==Action.REJECT?"O":"K")));
                }
                expect(in,close);
                if(action==Action.STALLED_CLOSE){
                    // Cancellation after BUSY was sent still waits for the command
                    // boundary. Extra fragments cannot restart that window.
                    session.cancel();
                    for(int n=0;n<3;n++){
                        Thread.sleep(300);
                        out.write(EchoProxyFrame.pack(2,null,ascii("...")));
                    }
                    assert client.get(1300,TimeUnit.MILLISECONDS)==EchoPeer.State.CLOSED;
                    expect(in,EchoProxyFrame.pack(6,station,bye));
                    assert listener.offline==1&&in.read()==-1;
                    System.out.println("PASS cancelled EchoLink renewal holds one cleanup deadline across extra fragments");
                    return;
                }
                out.write(close);
                if(action==Action.CANCEL||action==Action.REJECT)
                    expect(in,EchoProxyFrame.pack(6,station,bye));
                else out.write(EchoProxyFrame.pack(6,station,bye));
                EchoSessionTest.directory(in,out,2);
                try{
                    EchoPeer.State result=client.get(3,TimeUnit.SECONDS);
                    assert action!=Action.REJECT;
                    assert result==(action==Action.CANCEL?EchoPeer.State.CLOSED:EchoPeer.State.LEFT);
                }catch(ExecutionException error){
                    if(action!=Action.REJECT||!(error.getCause() instanceof EchoDirectory.Rejected))throw error;
                }
                assert listener.offline==1;
                if(action!=Action.CANCEL)assert listener.beats>=2&&listener.blocks==(action==Action.RETRY?2:1);
            }finally{session.cancel();}
        }
    }
    // Keep the TCP listener local and vary only the recorded UDP source.
    // A connect or write notification can wait in the selector across sleep.
    static void directBoundary(boolean moved,int delay)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        long now=300000;
        try(ServerSocket server=new ServerSocket(0,2,local);
            java.nio.channels.Selector selector=java.nio.channels.Selector.open();
            EchoRegistration refresh=new EchoRegistration(0,new InetSocketAddress(local,server.getLocalPort()),
                moved?ip("127.0.0.2"):local,ME,ascii("x"),()->true)){
            server.setSoTimeout(2000);
            refresh.tick(selector,now);
            try(Socket client=server.accept()){
                client.setSoTimeout(2000);
                for(int pass=0;pass<5;pass++){
                    selector.select(1000);
                    boolean wrote=false;
                    for(var key:selector.selectedKeys()){
                        wrote=key.isWritable();
                        refresh.ready(key,now+delay);
                    }
                    selector.selectedKeys().clear();
                    if(wrote||refresh.deadline()!=now+15000)break;
                }
                if(moved||delay>=15000){
                    assert client.getInputStream().read()==-1:"sent stale registration moved="+moved+" delay="+delay;
                    assert refresh.deadline()==now+delay+15000;
                    refresh.tick(selector,refresh.deadline()-1);
                    assert selector.keys().stream().noneMatch(java.nio.channels.SelectionKey::isValid);
                }else{
                    expect(client.getInputStream(),EchoDirectory.command(ME,EchoDirectory.Status.BUSY,ascii("x")));
                }
            }
        }
    }
    static void cancelRenewal(boolean beforeConnect)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        boolean[] running={!beforeConnect};
        try(ServerSocket server=new ServerSocket(0,1,local);
            java.nio.channels.Selector selector=java.nio.channels.Selector.open();
            EchoRegistration refresh=new EchoRegistration(0,new InetSocketAddress(local,server.getLocalPort()),
                local,ME,ascii("x"),()->running[0])){
            server.setSoTimeout(2000);
            refresh.tick(selector,300000);
            if(beforeConnect){
                assert selector.keys().isEmpty():"cancelled renewal opened a socket";
                return;
            }
            try(Socket client=server.accept()){
                client.setSoTimeout(2000);
                running[0]=false;
                for(int i=0;i<4&&selector.keys().stream().anyMatch(java.nio.channels.SelectionKey::isValid);i++){
                    selector.select(250);
                    for(var key:selector.selectedKeys())refresh.ready(key,300001);
                    selector.selectedKeys().clear();
                    if(client.getInputStream().available()>0)break;
                }
                assert client.getInputStream().read()==-1:"cancelled renewal sent BUSY";
            }
        }
    }
    static void expiredDirect(boolean queuedBye,boolean connected)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,1,local);
            DatagramSocket control=new DatagramSocket(0,local);
            DatagramSocket audio=new DatagramSocket(0,local)){
            server.setSoTimeout(1500);
            EchoDirect direct=new EchoDirect(local,local,0,0,audio.getLocalPort(),control.getLocalPort());
            Fixture fixture=new Fixture();
            try(EchoPeer peer=new EchoPeer(direct,fixture,ME,"Local",REMOTE);
                EchoRegistration refresh=new EchoRegistration(45000-300000,
                    new InetSocketAddress(local,server.getLocalPort()),local,ME,ascii("x"),()->true)){
                peer.start(0);
                DatagramPacket probe=read(control);
                peer.receive(true,hello,hello.length,0);
                assert peer.state()==EchoPeer.State.ONLINE;
                if(connected){
                    // Finish TCP setup before sleep. The next selector pass
                    // can write, but the station lease has since expired.
                    direct.poll(peer,()->45000,refresh);
                }
                if(queuedBye){
                    reply(control,probe,bye);
                    long until=EchoSession.now()+1000;
                    while(direct.quietForPress()&&EchoSession.now()<until)Thread.sleep(1);
                    assert !direct.quietForPress();
                }
                direct.poll(peer,()->50000,refresh);
                assert peer.state()==(queuedBye?EchoPeer.State.LEFT:EchoPeer.State.EXPIRED):peer.state();
                if(connected){
                    try(Socket client=server.accept()){
                        client.setSoTimeout(1000);
                        refresh.close();direct.close();
                        assert client.getInputStream().read()==-1:"sent BUSY after peer expiry";
                    }
                }else assert refresh.deadline()==45000:"opened directory after peer expiry";
            }
        }
    }
    // Establish the receive-side precondition before jumping the test clock.
    // Sending over loopback does not guarantee that the bytes are readable yet.
    static void queuedBytes(EchoRegistration refresh,int count)throws Exception{
        if(count==0)return;
        var field=EchoRegistration.class.getDeclaredField("socket");
        field.setAccessible(true);
        var channel=(java.nio.channels.SocketChannel)field.get(refresh);
        var in=channel.socket().getInputStream();
        long deadline=System.nanoTime()+2_000_000_000L;
        while(in.available()<count){
            if(System.nanoTime()>=deadline)throw new AssertionError("directory bytes did not arrive");
            Thread.sleep(1);
        }
    }
    // A queued directory reply can outlive the selector's wait while
    // the media thread is stalled. Do not issue a second BUSY for it.
    static void queuedRenewal(String response,boolean split,boolean hangup)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,1,local);
            DatagramSocket control=new DatagramSocket(0,local);
            DatagramSocket audio=new DatagramSocket(0,local)){
            server.setSoTimeout(2000);
            EchoDirect direct=new EchoDirect(local,local,0,0,audio.getLocalPort(),control.getLocalPort());
            try(EchoPeer peer=new EchoPeer(direct,new Fixture(),ME,"Local",REMOTE);
                EchoRegistration refresh=new EchoRegistration(-300000,
                    new InetSocketAddress(local,server.getLocalPort()),local,ME,ascii("x"),()->true)){
                peer.start(0);
                DatagramPacket probe=read(control);
                peer.receive(true,hello,hello.length,0);
                direct.poll(peer,()->0,refresh);
                try(Socket client=server.accept()){
                    client.setSoTimeout(2000);
                    if(client.getInputStream().available()==0){
                        // No extra SDES here. The only control wakeup should be BYE.
                        direct.poll(peer,()->1,refresh);
                    }
                    expect(client.getInputStream(),EchoDirectory.command(ME,EchoDirectory.Status.BUSY,ascii("x")));
                    client.setTcpNoDelay(true);
                    if(split){
                        client.getOutputStream().write(response.charAt(0));
                        queuedBytes(refresh,1);
                        direct.poll(peer,()->2,refresh);
                    }
                    client.getOutputStream().write(ascii(split?response.substring(1):response));
                    queuedBytes(refresh,response.length()-(split?1:0));
                    if(hangup){
                        reply(control,probe,bye);
                        long deadline=System.nanoTime()+2_000_000_000L;
                        while(direct.quietForPress()){
                            if(System.nanoTime()>=deadline)throw new AssertionError("BYE did not arrive");
                            Thread.sleep(1);
                        }
                    }
                    boolean refused=false;
                    try{direct.poll(peer,()->15001,refresh);}
                    catch(EchoDirectory.Rejected rejected){refused=true;}
                    if(hangup){
                        assert !refused&&peer.state()==EchoPeer.State.LEFT:peer.state();
                    }else{
                        assert refused==response.equals("NO"):"lost directory refusal";
                        if(!refused)assert refresh.deadline()==15001+(response.equals("OK")?300000:15000):
                            "queued reply "+response+" deadline "+refresh.deadline();
                    }
                }
            }
        }
    }
    static void renewalCases()throws Exception{
        for(boolean split:new boolean[]{false,true}){
            queuedRenewal("OK",split,false);
            queuedRenewal("NO",split,false);
            queuedRenewal("NO",split,true);
        }
        queuedRenewal("",false,false);
        queuedRenewal("O",false,false);
    }
    public static void main(String[] args)throws Exception{
        if(args.length>0&&args[0].equals("stress")){
            for(int i=0;i<75;i++)renewalCases();
            System.out.println("PASS 600 queued EchoLink renewals");
            return;
        }
        renewalCases();
        System.out.println("PASS EchoLink Direct queued directory decisions, partial timeout and hangup after stall");
        for(boolean connected:new boolean[]{false,true})for(boolean bye:new boolean[]{false,true})
            expiredDirect(bye,connected);
        System.out.println("PASS EchoLink Direct expiry and queued departure suppress directory setup and BUSY");
        cancelRenewal(false);cancelRenewal(true);
        System.out.println("PASS EchoLink cancellation before renewal connect and before BUSY write");
        for(boolean moved:new boolean[]{true,false})for(int delay:new int[]{0,14999,15000,60000})
            directBoundary(moved,delay);
        System.out.println("PASS EchoLink Direct renewal checks UDP address and elapsed timeout before sending");
        if(args.length>0&&args[0].equals("boundary"))return;
        direct(false);direct(true);
        for(Action action:Action.values())proxy(action);
        System.out.println("PASS EchoLink registration during direct and proxy voice, split replies, media deadlines, retry, rejection, cancellation and logout");
    }
}
