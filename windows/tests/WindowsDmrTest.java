package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;

/** Windows station editor through the native voice codec and a loopback DMR master. */
public final class WindowsDmrTest extends TgifTest {
    Conduit app;
    Session session;
    boolean interruptLogin;
    final java.util.concurrent.atomic.AtomicLong suspended=new java.util.concurrent.atomic.AtomicLong();
    boolean background;
    BackgroundReply replyWindow;
    void windowDuringReply(int sent)throws Exception{
        if(!background)return;
        if(sent==1)replyWindow=new BackgroundReply(session);
        if(sent==3||sent==6)replyWindow.change(sent-1,sent==3);
    }
    void wake(){
        if(interruptLogin)suspended.addAndGet(250);
    }
    void recover(Loop rewind)throws Exception{
        if(!interruptLogin)return;
        for(int i=0;i<200&&!session.online;i++)Thread.sleep(10);
        assert session.waitingForPeer&&session.pressTicket()==null:session.mode+" missed sleep before the first online callback";
        assert session.online&&session.link.unlockGroup(session.link.tg,30,true);
        assert !session.link.reserve()&&session.waitingForPeer:session.mode+" setup reply unlocked PTT after sleep";
        socket.setSoTimeout(7500);
        if(rewind!=null){rewind.recv(0);rewind.send(0,new byte[0]);}
        else confirmLogin();
        socket.setSoTimeout(3000);
        for(int i=0;i<200&&session.routePaused();i++){Thread.sleep(10);session.checkPeerRoute();}
        assert !session.routePaused():session.mode+" fresh heartbeat did not restore PTT";
    }
    void ready(int target)throws Exception{
        for(int i=0;i<300;i++){
            if(session.online&&session.switching==0&&session.link.receivingOn(target)){
                SwingUtilities.invokeAndWait(()->{
                    assert app.session==session&&app.station.destination()==target;
                    assert app.station.current==session.mode&&app.ptt.isEnabled();
                });
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("No confirmation for "+target+" "+session.reason);
    }
    byte[] burst(int index,int group)throws Exception{
        var packet=new DatagramPacket(new byte[64],64);
        socket.receive(packet);
        assert packet.getLength()==55&&peer.equals(packet.getSocketAddress());
        byte[] b=packet.getData();
        var buf=ByteBuffer.wrap(b);
        assert buf.getInt()==0x444d5244&&(b[4]&255)==index;
        assert (buf.getInt(4)&0xffffff)==id/100&&(buf.getInt(7)&0xffffff)==group;
        assert buf.getInt(11)==id&&buf.getInt(16)!=0;
        return b;
    }
    byte[][] transmit(int target)throws Exception{
        Master m=session.link;
        assert m.unlockGroup(target,30,true)&&m.reserve();
        var press=new Press(m,()->true,30);
        byte[][] audio=new byte[9][];
        try(var encoder=new Session.Encoder(m)){
            for(int n=0;n<audio.length;n++){
                short[] samples=new short[960];
                if(n<audio.length-1)for(int i=0;i<samples.length;i++){
                    double a=(n*960+i)*2*Math.PI*147/16000;
                    samples[i]=(short)(5500*Math.sin(a)+2100*Math.sin(3*a)+1200*Math.sin(5*a));
                }
                audio[n]=encoder.encode(samples);
                if(n==audio.length-1)assert press.tail(audio[n],()->{},()->true);
                else assert press.put(audio[n]);
            }
        }finally{m.endCall();m.releaseGroup();}
        return audio;
    }
    void exchange(int group)throws Exception{
        byte[][] audio=transmit(session.mode.network.group(group));
        int stream=0;
        for(int i=0;i<audio.length+2;i++){
            byte[] b=burst(i,group);
            int sid=ByteBuffer.wrap(b).getInt(16);
            if(i==0)stream=sid;
            assert sid==stream;
            int phase=(i-1)%6;
            int type=i==0?33:i==audio.length+1?34:phase==0?16:phase;
            assert (b[15]&255)==(128|type);
            if(i==0||i>audio.length)continue;
            for(int j=0;j<27;j++){
                int bits=j<13?b[20+j]:j==13?(b[33]&240)|(b[39]&15):b[j+26];
                assert (byte)bits==audio[i-1][j];
            }
        }
        // Send a different station's valid reply, first on the wrong group.
        var reply=new HomebrewSender(2345678,234567801,2,b->socket.send(new DatagramPacket(b,b.length,peer)));
        for(int destination:new int[]{group+1,group}){
            reply.begin(destination);
            for(int i=0;i<audio.length;i++){
                reply.voice(audio[i],i==audio.length-1);
                if(destination==group)windowDuringReply(i+1);
            }
            if(destination!=group)assert session.queue.poll(150,TimeUnit.MILLISECONDS)==null;
        }
        decoded(audio.length);
        headerless(group,audio);
    }
    void headerless(int group,byte[][] audio)throws Exception{
        var m=session.link;
        var original=m.socket;
        var frames=new java.util.ArrayList<byte[]>();
        var caller=new HomebrewSender(3456789,345678901,2,frames::add);
        caller.begin(group);
        caller.voice(audio[0],false);
        caller.voice(audio[1],true);
        assert frames.size()==4;
        byte[] b=frames.get(2);
        assert b[4]==2&&(b[15]&127)==1;
        socket.send(new DatagramPacket(b,b.length,peer));
        long until=System.nanoTime()+1_000_000_000L;
        while(m.bufferedOpeningMillis()==0&&session.queue.isEmpty()&&System.nanoTime()<until)Thread.sleep(1);
        assert m.bufferedOpeningMillis()>0&&session.queue.isEmpty():"missing reorder window "+session.mode;
        session.observeRoute(null,session.suspendedMs());
        assert session.routeMissing&&m.socket==original&&!m.reserve();
        socket.send(new DatagramPacket(b,b.length,peer));
        var heard=session.queue.poll(2,TimeUnit.SECONDS);
        assert heard!=null&&heard.samples().length==480&&heard.id()==2:session.mode+" missing B";
        assert !Arrays.equals(heard.samples(),new short[480]);
        session.checkPeerRoute();
        assert m.socket==original&&session.waitingForPeer&&!m.reserve();
        for(int n:new int[]{1,3})socket.send(new DatagramPacket(frames.get(n),55,peer));
        assert session.queue.poll(150,TimeUnit.MILLISECONDS)==null&&session.drops==0;
        System.out.println("PASS "+session.mode+" route loss with only burst B, one decoded block, late A discarded and PTT locked");
    }
    void decoded(int blocks)throws Exception{
        long energy=0;
        for(int i=0;i<blocks;i++){
            var block=session.queue.poll(2,TimeUnit.SECONDS);
            assert block!=null&&block.samples().length==480:session.mode+" missing audio "+i;
            for(short sample:block.samples())energy+=(long)sample*sample;
        }
        assert energy>0&&session.drops==0&&session.queue.poll(120,TimeUnit.MILLISECONDS)==null;
        assert session.stream==1;
        if(background)replyWindow.connected();
    }
    void brandMeister()throws Exception{
        var rewind=new Loop();rewind.s=socket;
        rewind.recv(0);rewind.send(2,new byte[4]);rewind.recv(3);rewind.send(0,new byte[0]);
        byte[] initial=rewind.recv(0x901);wake();rewind.send(0x901,initial);recover(rewind);ready(91);
        SwingUtilities.invokeAndWait(()->app.tune(3100));
        byte[] next=rewind.recv(0x901);rewind.send(0x901,next);
        assert Arrays.equals(initial,rewind.recv(0x902));rewind.send(0x902,initial);ready(3100);
        byte[][] audio=transmit(3100);
        byte[] header=rewind.recv(0x911);
        assert Arrays.equals(header,new byte[]{0,0,4,0,12,28,18,(byte)214,(byte)135,0,0,0});
        for(byte[] bits:audio)assert Arrays.equals(bits,rewind.recv(0x920));
        assert Arrays.equals(header,rewind.recv(0x912));
        header[8]=6;
        for(int number:new int[]{3101,3100}){
            header[5]=(byte)number;rewind.send(0x911,header);
            for(int i=0;i<audio.length;i++){
                rewind.send(0x920,audio[i]);
                if(number==3100)windowDuringReply(i+1);
            }
            rewind.send(0x912,header);
            if(number!=3100)assert session.queue.poll(150,TimeUnit.MILLISECONDS)==null;
        }
        decoded(audio.length);
    }
    void check(QuickTune.Mode mode)throws Exception{
        try(var server=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            socket=server;socket.setSoTimeout(3000);
            SwingUtilities.invokeAndWait(()->{
                var st=app.station;
                st.mode.setSelectedIndex(mode.ordinal());st.call.setText("N0ABC");
                st.id.setText("1234567");st.suffix.setText("01");st.target.setText("91");
                st.host.setText("127.0.0.1");st.secret.setText("fixture");st.listen.setSelected(false);
                session=interruptLogin?new Session(app,false,suspended::get):new Session(app,false);
                try{
                    var defaults=st.create(session);
                    assert defaults.port==(mode.network==null?54006:62031);
                    defaults.discardUnstarted();
                    st.host.setText("127.0.0.1:65536");
                    if(mode==QuickTune.Mode.BRANDMEISTER)assert st.secret.getDocument().getLength()==0;
                    st.secret.setText("fixture");
                    try{st.create(session).discardUnstarted();throw new AssertionError("Invalid port accepted for "+mode);}
                    catch(IllegalArgumentException expected){}
                }catch(Exception e){throw new RuntimeException(e);}
                st.host.setText("127.0.0.1:"+socket.getLocalPort());
                if(mode==QuickTune.Mode.BRANDMEISTER)assert st.secret.getDocument().getLength()==0;
                st.secret.setText("fixture");
                try{session.link=st.create(session);}catch(Exception e){throw new RuntimeException(e);}
                assert session.link.host.equals("127.0.0.1")&&session.link.port==socket.getLocalPort();
                session.destination=st.destination();app.session=session;st.lock(true);
            });
            Master m=session.link;
            m.start();
            try{
                if(mode==QuickTune.Mode.BRANDMEISTER)brandMeister();
                else{
                    read("RPTL",8);ack(0x01020304);read("RPTK",40);ack(id);
                    assert new String(read("RPTC",302),java.nio.charset.StandardCharsets.US_ASCII).startsWith("N0ABC   ");
                    ack(id);read("RPTPING",11);wake();
                    send(ByteBuffer.allocate(11).put("MSTPONG".getBytes()).putInt(id).array());
                    recover(null);ready(mode.network.group(91));
                    SwingUtilities.invokeAndWait(()->app.tune(mode.network.group(3100)));
                    ready(mode.network.group(3100));
                    exchange(3100);
                    m.disconnect();read("RPTCL",9);
                }
            }finally{
                m.disconnect();m.join(2000);
                SwingUtilities.invokeAndWait(()->{app.session=null;app.station.lock(false);});
            }
            assert !m.isAlive()&&Arrays.equals(m.key,new byte[m.key.length]);
            System.out.println("PASS "+mode.label+" Windows ports, login, 91 to 3100, native TX and RX, filter and disconnect");
        }
    }
    static void replacementPort()throws Exception{
        var ip=InetAddress.getByName("127.0.0.1");
        for(var network:Destination.Network.values())if(network!=Destination.Network.BM)
        for(String change:new String[]{"gateway","sleep","stable"}){
            try(var server=new DatagramSocket(0,ip)){
                long[] route={1,2,3};
                var listener=new Loop(){
                    int opens;
                    long elapsed;
                    public long elapsedTimeMs(){return elapsed;}
                    public void udpSocketReady(){
                        if(++opens==2){
                            if(change.equals("gateway"))route[1]++;
                            if(change.equals("sleep"))elapsed+=16001;
                        }
                    }
                };
                var m=new Master("N0ABC",123456701,"127.0.0.1",server.getLocalPort(),
                    network.group(91),"fixture".getBytes(),listener);
                m.setupPath=new SetupPath(()->new long[][]{route.clone(),new long[0]});
                var dial=m.new DmrDial();
                var data=new byte[1024];
                var packet=new DatagramPacket(data,data.length);
                server.setSoTimeout(1000);
                try{
                    dial.open(data);
                    server.receive(packet);
                    assert packet.getLength()==8;
                    int original=packet.getPort();
                    try{
                        dial.retryIdentification(data);
                        assert change.equals("stable"):network+" "+change;
                    }catch(Master.SetupPathLost moved){assert change.equals("gateway");}
                    catch(SocketTimeoutException expired){assert change.equals("sleep");}
                    assert listener.opens==2&&!m.connected&&!m.reserve();
                    if(change.equals("stable")){
                        server.receive(packet);
                        assert packet.getLength()==8&&packet.getPort()!=original;
                    }else{
                        server.setSoTimeout(60);
                        try{server.receive(packet);throw new AssertionError("Stale replacement identification");}
                        catch(SocketTimeoutException expected){}
                    }
                }finally{if(m.socket!=null)m.socket.close();m.disconnect();}
            }
        }
        System.out.println("PASS 12 Windows Homebrew replacement port checks across gateway changes, wake and stable setup");
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsDmrTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            replacementPort();
            System.loadLibrary("relay");
            assert RouteChange.retryable("No terminal response on UDP 54006");
            assert RouteChange.retryable("No terminal response on UDP 62030");
            assert !RouteChange.retryable("No terminal response on UDP 65536");
            var test=new WindowsDmrTest();
            test.interruptLogin=Arrays.asList(args).contains("--wake");
            test.background=Arrays.asList(args).contains("--background");
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                try{test.app=new Conduit();}catch(Exception e){throw new RuntimeException(e);}
                if(test.background)BackgroundReply.show(test.app);
            });
            test.check(QuickTune.Mode.BRANDMEISTER);
            for(var mode:QuickTune.Mode.values())if(mode.network!=null)test.check(mode);
            if(test.background)System.out.println("PASS five DMR networks minimized and restored mid-reply, one stream and no audio drops");
            SwingUtilities.invokeAndWait(test.app::dispose);
            Conduit.profile.removeNode();System.exit(0);
        }catch(Throwable e){e.printStackTrace();System.exit(1);}
    }
}
