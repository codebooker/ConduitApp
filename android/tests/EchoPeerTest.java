package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.nio.channels.SocketChannel;

public class EchoPeerTest {
    static final String ME="N0ABC",REMOTE="K1XYZ-R";
    static final byte[] hello=EchoControl.hello(REMOTE,"Remote");
    static final byte[] bye=EchoControl.goodbye();
    static class Fixture implements EchoPeer.Transport,EchoPeer.Listener {
        java.util.function.BooleanSupplier guard;
        public java.util.function.BooleanSupplier radioPlaybackGuard(){return guard;}
        List<EchoVoice> outbound=new ArrayList<>();
        int hearts,sent,closed,online,ends,byeCount;
        volatile Object boundary;
        public Object pathBoundary(){return boundary;}
        long suspended;
        public long suspendedMs(){return suspended;}
        List<short[]> speech=new ArrayList<>();
        EchoPeer peer=new EchoPeer(this,this,ME,"Local",REMOTE);
        public void send(boolean ctrl,byte[] data)throws IOException{
            if(!ctrl){outbound.add(EchoVoice.parse(data,data.length));return;}
            EchoControl msg=EchoControl.parse(data,data.length);
            if(msg.bye)byeCount++;
            else{assert ME.equals(msg.call);sent++;}
        }
        public void close(){closed++;}
        public void heartbeat(long receivedElapsed){hearts++;}
        public void online(String call){assert REMOTE.equals(call);online++;}
        public void audio(short[] s){assert s.length==640;speech.add(s);}
        public void end(){ends++;}
    }
    static byte[] hex(String raw){
        byte[] result=new byte[raw.length()/2];
        for(int i=0;i<result.length;i++)result[i]=(byte)Integer.parseInt(raw.substring(i*2,i*2+2),16);
        return result;
    }
    static void control(){
        assert Arrays.equals(bye,hex("c0c9000100000000c1cb000300000000076a616e32303032"));
        byte[] minimal=hex("c0c9000100000000c1ca00040000000002074b3158595a2d52000000");
        assert REMOTE.equals(EchoControl.parse(minimal,minimal.length).call);
        minimal[0]=64;
        assert REMOTE.equals(EchoControl.parse(minimal,minimal.length).call);
        for(String call:new String[]{"N0ABC","N0ABC-L","*ECHOTEST*","W3PTT/P"}){
            byte[] d=EchoControl.hello(call,"Local");
            assert EchoControl.parse(d,d.length).call.equals(call);
        }
        for(byte[] msg:new byte[][]{hello,bye,minimal}){
            for(int i=0;i<msg.length;i++)assert EchoControl.parse(msg,i)==null;
            assert EchoControl.parse(Arrays.copyOf(msg,msg.length+4),msg.length+4)==null;
            assert EchoControl.parse(msg,msg.length+1)==null;
        }
        minimal[17]=(byte)250;
        assert EchoControl.parse(minimal,minimal.length)==null;
        Random r=new Random(155);
        for(int i=0;i<10000;i++){
            byte[] d=hello.clone();
            d[r.nextInt(d.length)]=(byte)r.nextInt();
            EchoControl.parse(d,d.length);
        }
    }
    static byte[] voice(int seq){
        short[] samples=new short[640];
        for(int i=0;i<640;i++)samples[i]=(short)(5000*Math.sin(i*.2+seq));
        try(GsmVoice gsm=new GsmVoice()){return EchoVoice.packet(seq,gsm.encode(samples));}
    }
    static void openingExpiry()throws Exception{
        InetAddress local=InetAddress.getByName("127.0.0.1");
        for(boolean direct:new boolean[]{false,true})for(int scenario=0;scenario<5;scenario++){
            Fixture f=new Fixture();
            try(DatagramSocket audio=new DatagramSocket(0,local);DatagramSocket ctrl=new DatagramSocket(0,local);
                EchoPeer peer=new EchoPeer(direct?new EchoDirect(local,local,0,0,audio.getLocalPort(),
                    ctrl.getLocalPort()):f,f,ME,"Local",REMOTE,false)){
                peer.start(0,true);
                peer.receive(true,hello,hello.length,1);
                for(int t=10000;t<50000;t+=10000)peer.tick(t);
                byte[] opener=voice(65535);
                peer.receive(false,opener,opener.length,49990);
                if(scenario==1)peer.receive(false,opener,opener.length,49999);
                if(scenario==2)peer.receive(false,voice(0),144,50040);
                boolean renew=scenario==2||scenario==3;
                peer.receive(true,hello,hello.length,scenario==3?50000:scenario==2?50041:50001);
                assert f.hearts==(renew?2:1):"single packet admitted late heartbeat";
                assert !peer.begin(50050);
                if(scenario==4)peer.receive(true,bye,bye.length,50060);
                peer.tick(50360);
                assert f.speech.size()==(scenario==2?2:1)&&f.ends==1;
                assert peer.state()==(renew?EchoPeer.State.ONLINE:scenario==4?EchoPeer.State.LEFT:EchoPeer.State.EXPIRED);
                assert peer.readyForPress()==renew;
            }
        }
        System.out.println("PASS EchoLink Direct and proxy peer opening, duplicate, wrap, timely renewal and departure at expiry");
    }
    static void controlGap()throws Exception{
        for(int scenario=0;scenario<3;scenario++){
            Fixture f=new Fixture();
            try(EchoPeer p=new EchoPeer(f,f,ME,"Local",REMOTE,false)){
                p.start(0,true);
                p.receive(true,hello,hello.length,1);
                for(int t=10000;t<50000;t+=10000)p.tick(t);
                p.receive(false,voice(0),144,49960);
                p.receive(false,voice(2),144,50040);
                assert p.running()&&p.deadline()==50120:"control timeout interrupted speech";
                assert !p.begin(50050)&&f.sent==6;
                p.receive(false,voice(1),144,50060);
                assert f.speech.size()==3&&p.deadline()==50380&&f.hearts==1;
                if(scenario==0){
                    p.receive(false,voice(2),144,50200);
                    p.receive(false,voice(3),143,50300);
                    byte[] other=EchoControl.hello("N1XYZ","Other");
                    p.receive(true,other,other.length,50379);
                    assert p.deadline()==50380&&!p.begin(50380);
                    assert p.state()==EchoPeer.State.EXPIRED&&f.hearts==1;
                }else if(scenario==1){
                    p.receive(true,hello,hello.length,50300);
                    p.tick(50380);
                    assert p.running()&&p.deadline()==60040&&f.hearts==2;
                    p.tick(100300);
                    assert p.state()==EchoPeer.State.EXPIRED;
                }else{
                    p.receive(true,bye,bye.length,50300);
                    assert p.state()==EchoPeer.State.LEFT;
                }
                assert f.ends==1&&f.outbound.isEmpty();
            }
        }
        System.out.println("PASS EchoLink control gap preserves current speech without renewing PTT or delaying BYE");
    }
    static void timers()throws Exception{
        Fixture f=new Fixture();
        try(EchoPeer p=f.peer){
            p.start(0);
            p.receive(false,voice(0),144,10);
            assert f.speech.isEmpty();
            byte[] wrong=EchoControl.hello("N1XYZ","Other");
            p.receive(true,wrong,wrong.length,1000);
            assert f.online==0;
            p.tick(9999);assert f.sent==1;
            p.tick(10000);assert f.sent==2;
            p.receive(true,hello,hello.length,10001);
            assert f.online==1&&p.state()==EchoPeer.State.ONLINE;
            assert !p.begin(10001);
            p.receive(false,voice(0),144,10002);
            p.receive(false,voice(2),144,10082);
            assert p.deadline()==10162&&f.speech.size()==1;
            p.receive(false,voice(1),144,10100);
            assert f.speech.size()==3;
            try(GsmVoice g=new GsmVoice()){
                for(int i=0;i<3;i++)
                    assert Arrays.equals(g.decode(EchoVoice.parse(voice(i),144).payload),f.speech.get(i));
            }
            p.receive(false,voice(4),144,10160);
            p.tick(10240);
            assert f.speech.size()==5&&Arrays.equals(f.speech.get(3),new short[640]);
            p.receive(false,voice(4),144,10460);
            p.tick(10480);assert f.ends==1;
            p.receive(false,voice(0),144,11000);
            assert Arrays.equals(f.speech.get(0),f.speech.get(5));
            p.receive(true,hello,hello.length,15000);
            assert f.online==1&&f.ends==2;
            p.receive(true,wrong,wrong.length,64999);
            p.tick(65000);assert p.state()==EchoPeer.State.EXPIRED;
        }
        assert f.closed==1&&f.byeCount==0;
        f=new Fixture();
        try(EchoPeer p=f.peer){
            p.start(0);p.tick(50000);
            assert p.state()==EchoPeer.State.UNANSWERED;
        }
        f=new Fixture();
        try(EchoPeer p=f.peer){
            p.start(0);p.receive(true,bye,bye.length,500);
            assert p.state()==EchoPeer.State.REFUSED;
        }
        f=new Fixture();
        f.peer.start(0);f.peer.close();f.peer.close();
        assert f.closed==1&&f.byeCount==1;
    }
    static void tx()throws Exception{
        Fixture f=new Fixture();
        short[] input=new short[320];
        for(int i=0;i<input.length;i++)input[i]=(short)(9000*Math.sin(.08*i));
        try(EchoPeer p=new EchoPeer(f,f,ME,"Local",REMOTE,false)){
            p.start(0);
            assert !p.begin(1);
            p.receive(true,hello,hello.length,10);
            p.receive(false,voice(0),144,20);
            assert !p.begin(25);
            assert p.begin(350)&&!p.begin(351);
            p.receive(false,voice(1),144,360);
            assert f.speech.size()==1;
            p.release(370);
            assert f.outbound.isEmpty();
            assert p.begin(380);
            p.microphone(input,400);p.cancel();
            assert f.outbound.isEmpty();
            assert p.begin(410);
            for(int i=1;i<=4;i++)p.microphone(input,410+i*20);
            assert f.outbound.size()==1;
            p.release(491);
            assert f.outbound.size()==2;
            try(GsmVoice codec=new GsmVoice()){
                int peak=0;
                for(int i=0;i<2;i++){
                    EchoVoice v=f.outbound.get(i);assert v.sequence==i;
                    for(short x:codec.decode(v.payload))peak=Math.max(peak,Math.abs((int)x));
                }
                assert peak>500;
            }
            assert p.begin(500);p.microphone(input,520);p.release(521);
            assert f.outbound.size()==3&&f.outbound.get(2).sequence==2;
            assert p.begin(600);p.microphone(input,620);
            p.receive(true,bye,bye.length,621);
            p.release(630);assert f.outbound.size()==3&&!p.begin(640);
        }
    }
    static long now(){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());}
    static void reply(DatagramSocket socket,DatagramPacket request,byte[] message)throws IOException{
        socket.send(new DatagramPacket(message,message.length,request.getSocketAddress()));
    }
    static DatagramPacket read(DatagramSocket socket)throws IOException{
        socket.setSoTimeout(2000);
        DatagramPacket packet=new DatagramPacket(new byte[4096],4096);
        socket.receive(packet);return packet;
    }
    static DatagramPacket stationInfo(DatagramSocket audio)throws IOException{
        DatagramPacket packet=read(audio);
        byte[] expected=("oNDATA\r"+ME+"\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        assert Arrays.equals(expected,Arrays.copyOf(packet.getData(),packet.getLength()));
        assert EchoVoice.parse(packet.getData(),packet.getLength())==null;
        return packet;
    }
    static void silentAudio(DatagramSocket audio)throws IOException{
        audio.setSoTimeout(80);
        try{audio.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("unexpected media");}
        catch(SocketTimeoutException expected){}
    }
    static void directInfoFailure()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        for(boolean depart:new boolean[]{false,true}){
            try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
                EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                EchoPeer peer=new EchoPeer(direct,new Fixture(),ME,"Local",REMOTE,false)){
                peer.start(0,true);read(ctrl);
                peer.controlMessage(hello,hello.length,1);
                if(depart){
                    peer.controlMessage(bye,bye.length,2);
                    peer.tick(2);assert peer.state()==EchoPeer.State.LEFT;
                }else{
                    direct.close();
                    try{peer.tick(2);throw new AssertionError("accepted closed audio path");}
                    catch(IOException expected){assert peer.state()==EchoPeer.State.LOST;}
                }
                assert !peer.begin(3);
                silentAudio(audio);
            }
        }
        System.out.println("PASS EchoLink queued departure suppresses station info, failed audio path revokes PTT");
    }
    static void nextQueuedDirect()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        for(boolean only:new boolean[]{false,true})for(String outcome:List.of("return","bye","loss")){
            Fixture f=new Fixture();
            try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
                EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE,only)){
                peer.start(0,true);
                DatagramPacket probe=read(ctrl);
                reply(ctrl,probe,hello);
                direct.poll(peer,()->1);
                DatagramPacket endpoint=stationInfo(audio);
                for(int turn=0;turn<2;turn++){
                    final long at=40+turn*900;
                    byte[] opener=voice(turn);
                    reply(audio,endpoint,opener);
                    long limit=System.nanoTime()+2_000_000_000L;
                    while(direct.quietForPress()&&System.nanoTime()<limit)Thread.sleep(1);
                    assert !peer.idleForChange():"queued opener allowed route change";
                    if(turn==0)f.boundary=new Object();
                    assert !peer.begin(at);
                    direct.poll(peer,()->at);
                    assert !peer.idleForChange();
                    peer.tick(at+400);
                    assert f.speech.size()==turn+1&&f.ends==turn+1;
                    try(GsmVoice reference=new GsmVoice()){
                        assert Arrays.equals(reference.decode(EchoVoice.parse(opener,opener.length).payload),f.speech.get(turn));
                    }
                    assert !peer.readyForPress():"voice confirmed a route";
                }
                if(outcome.equals("loss")){
                    peer.tick(51000);
                    assert !peer.running()&&!peer.readyForPress();
                }else{
                    if(outcome.equals("return")){
                        f.boundary=new Object();
                        direct.wake();
                        direct.poll(peer,()->1400);
                        assert !peer.readyForPress();
                        reply(ctrl,probe,hello);
                        direct.poll(peer,()->1500);
                        assert peer.readyForPress()!=only;
                    }
                    reply(ctrl,probe,bye);
                    direct.poll(peer,()->1600);
                    assert peer.mediaOutcome()==EchoPeer.State.LEFT;
                }
                assert f.online==1;
            }
        }
        System.out.println("PASS two queued Direct openers across route change, return, BYE, loss and listen-only");
    }
    // Exercise both UDP sockets. Healthy control traffic can precede the
    // first incoming voice by minutes, even with automatic fallback enabled.
    static void delayedDirectVoice()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        Fixture f=new Fixture();
        try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
            EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
            EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE,true)){
            peer.start(0,true);
            DatagramPacket probe=read(ctrl);
            reply(ctrl,probe,hello);
            direct.poll(peer,()->1);
            DatagramPacket endpoint=stationInfo(audio);
            for(long t=10001;t<=120001;t+=10000){
                final long at=t;
                reply(ctrl,probe,hello);
                // Wait for delivery before the nonblocking keepalive deadline.
                direct.poll(peer,()->at-500);
                assert f.hearts==1+t/10000;
                peer.tick(at);
                DatagramPacket keep=read(ctrl);
                assert ME.equals(EchoControl.parse(keep.getData(),keep.getLength()).call);
                assert peer.idleForChange()&&!peer.readyForPress();
            }
            assert f.online==1&&f.hearts==13&&f.speech.isEmpty();
            silentAudio(audio);
            byte[] first=voice(0);
            reply(audio,endpoint,first);
            direct.poll(peer,()->120010);
            assert !peer.idleForChange():"proxy switch could cut off late opener";
            peer.tick(120400);
            assert f.speech.size()==1&&f.ends==1&&peer.idleForChange();
            try(GsmVoice reference=new GsmVoice()){
                assert Arrays.equals(reference.decode(EchoVoice.parse(first,first.length).payload),f.speech.get(0));
            }
            assert !peer.begin(120400):"listen-only lost after late speaker";
            silentAudio(audio);
            reply(ctrl,probe,bye);
            direct.poll(peer,()->120401);
            assert peer.mediaOutcome()==EchoPeer.State.LEFT;
        }
        System.out.println("PASS Direct EchoLink late voice after two quiet minutes, idle switch guard and remote goodbye");
    }
    static void loopback()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
            DatagramSocket other=new DatagramSocket(0,ip)){
            Fixture f=new Fixture();
            EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
            try(EchoPeer p=new EchoPeer(direct,f,ME,"Local",REMOTE)){
                p.start(now());
                DatagramPacket hi=read(ctrl);
                assert EchoControl.parse(hi.getData(),hi.getLength()).call.equals(ME);
                reply(other,hi,bye);
                reply(ctrl,hi,EchoControl.hello("N1XYZ","Other"));
                direct.poll(p,EchoPeerTest::now);
                assert f.online==0;
                silentAudio(audio);
                reply(ctrl,hi,hello);
                direct.poll(p,EchoPeerTest::now);assert f.online==1;
                // The remote only learns our media endpoint from the station
                // info. No local voice or test-only datagram opens the port.
                DatagramPacket first=stationInfo(audio);
                reply(ctrl,hi,hello);
                direct.poll(p,EchoPeerTest::now);
                assert f.online==1&&f.hearts==2;
                silentAudio(audio);
                System.out.println("PASS EchoLink Direct opens the receive path once after matched SDES without local speech");
                reply(other,first,voice(1));
                byte[] second=voice(1),opening=voice(0);
                reply(audio,first,second);
                long arrival=now();
                direct.poll(p,()->arrival);
                assert f.speech.isEmpty()&&p.deadline()==arrival+40;
                reply(audio,first,opening);
                direct.poll(p,()->arrival+12);
                assert f.speech.size()==2;
                try(GsmVoice g=new GsmVoice()){
                    assert Arrays.equals(g.decode(EchoVoice.parse(voice(0),144).payload),f.speech.get(0));
                }
                for(int seq:new int[]{3,1,3,2})reply(audio,first,voice(seq));
                direct.poll(p,()->arrival+15);
                assert f.speech.size()==4:f.speech.size();
                try(GsmVoice g=new GsmVoice()){
                    for(int i=0;i<4;i++)
                        assert Arrays.equals(g.decode(EchoVoice.parse(voice(i),144).payload),f.speech.get(i));
                }
                System.out.println("PASS EchoLink direct UDP reversed opening, delayed packets, duplicates and exact GSM playback");
                reply(ctrl,hi,bye);
                direct.poll(p,EchoPeerTest::now);
                assert f.ends==1&&p.state()==EchoPeer.State.LEFT;
            }
        }
    }
    static void departureAfterSelect()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        for(boolean online:new boolean[]{true,false})for(int arrival:new int[]{2,3}){
            try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip)){
                Fixture f=new Fixture();
                EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                try(EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE)){
                    peer.start(0,true);
                    DatagramPacket probe=read(ctrl);
                    if(online)peer.receive(true,hello,hello.length,1);
                    direct.send(false,new byte[]{0});
                    reply(audio,read(audio),new byte[]{0});
                    // BYE arrives after selection or during the audio read,
                    // after the first nonblocking control check has completed.
                    int[] reads={0};
                    direct.poll(peer,()->{
                        if(++reads[0]==arrival){
                            try{
                                reply(ctrl,probe,bye);
                                // UDP send completion can precede loopback delivery.
                                Thread.sleep(15);
                            }catch(IOException ex){throw new UncheckedIOException(ex);}
                            catch(InterruptedException ex){throw new AssertionError(ex);}
                        }
                        return online?50001:25000;
                    });
                    assert reads[0]>=arrival&&peer.state()==(online?EchoPeer.State.LEFT:EchoPeer.State.REFUSED):peer.state();
                    assert f.speech.isEmpty()&&f.online==(online?1:0);
                }
            }
        }
        System.out.println("PASS EchoLink refusal and hangup after selection and during audio processing at timeout");
    }
    static void queuedDeparture()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        for(boolean online:new boolean[]{true,false})for(int prefix=1;prefix<=3;prefix++){
            try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip)){
                Fixture f=new Fixture();
                EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                try(EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE)){
                    peer.start(0,true);
                    DatagramPacket probe=read(ctrl);
                    if(online)peer.receive(true,hello,hello.length,1);
                    direct.send(false,new byte[]{0});
                    DatagramPacket source=read(audio);
                    reply(audio,source,new byte[]{0});
                    reply(ctrl,probe,new byte[]{0});
                    if(prefix>=2)reply(ctrl,probe,EchoControl.hello("N1XYZ","Other"));
                    if(prefix>=3)reply(ctrl,probe,hello);
                    reply(ctrl,probe,bye);
                    Thread.sleep(15); // Queue the full burst before advancing the simulated clock.
                    direct.poll(peer,()->online?50001:25000);
                    assert peer.state()==(online?EchoPeer.State.LEFT:EchoPeer.State.REFUSED):peer.state();
                    assert f.online==(online?1:0)&&f.speech.isEmpty();
                }
            }
        }
        try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip)){
            Fixture f=new Fixture();
            EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
            try(EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE)){
                peer.start(0,true);
                DatagramPacket probe=read(ctrl);
                direct.send(false,new byte[]{0});
                DatagramPacket source=read(audio);
                reply(audio,source,voice(0));
                for(int i=0;i<10;i++)reply(ctrl,probe,hello);
                Thread.sleep(15);
                direct.poll(peer,()->10000);
                assert f.online==1&&f.hearts==8&&peer.deadline()==10040:"audio or keepalive starved "+f.hearts;
                DatagramPacket keepalive=read(ctrl);
                assert ME.equals(EchoControl.parse(keepalive.getData(),keepalive.getLength()).call);
                direct.poll(peer,()->10041);
                assert f.hearts==10&&f.speech.size()==1&&f.online==1;
            }
        }
        System.out.println("PASS EchoLink bounded control batch leaves time for incoming voice and keepalive");
        System.out.println("PASS EchoLink queued hangup behind invalid, unrelated or expired control wins over simultaneous audio and timeout");
    }
    // The separate control socket can hold a BYE when a send fails
    // or when a failed writer wakes the reader without a selected key.
    static void lossWithDeparture()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        byte[] other=EchoControl.hello("N1XYZ","Other");
        byte[] wrong=Arrays.copyOf(other,other.length+bye.length-8);
        System.arraycopy(bye,8,wrong,other.length,bye.length-8);
        assert EchoControl.parse(wrong,wrong.length).bye;
        for(int mode=0;mode<9;mode++)for(int ahead:new int[]{0,7,8,32,63,64}){
            boolean timeout=mode>=5,online=timeout?mode%2==0:mode!=0&&mode!=3;
            boolean wake=mode==2,handoff=mode==3||mode==4||mode>=7;
            boolean[] active={true};
            Fixture f=new Fixture();
            try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
                EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE)){
                EchoPeer.State result=EchoSession.runMedia(peer,true,true,()->active[0],()->{
                    DatagramPacket probe=read(ctrl);
                    if(online)peer.controlMessage(hello,hello.length,now());
                    if(timeout)peer.tick(now()+60000);
                    for(int i=0;i<ahead;i++)
                        reply(ctrl,probe,i%3==0?wrong:i%3==1?hello:new byte[]{1});
                    reply(ctrl,probe,bye);
                    // Let loopback deliver the whole batch before simulating loss.
                    try{Thread.sleep(15);}catch(InterruptedException e){throw new AssertionError(e);}
                    if(handoff){active[0]=false;direct.wake();return;}
                    if(timeout)return;
                    if(online)peer.mediaFailed();
                    if(!wake)throw new IOException("simulated UDP failure");
                });
                EchoPeer.State expected=ahead<64?(online?EchoPeer.State.LEFT:EchoPeer.State.REFUSED):
                    handoff?EchoPeer.State.CLOSED:!online?EchoPeer.State.UNANSWERED:
                    timeout?EchoPeer.State.EXPIRED:EchoPeer.State.LOST;
                assert result==expected:mode+" "+ahead+" "+result;
                assert f.online==(online?1:0)&&f.hearts==f.online&&f.speech.isEmpty();
                if(expected!=EchoPeer.State.CLOSED)assert !peer.running()&&!peer.begin(now());
            }
        }
        System.out.println("PASS EchoLink queued BYE at Direct probe and media failure, selector wake, late timeout, handoff, wrong station and bounded noise");
    }
    static void proxyHandoff()throws Exception{
        Inet4Address station=(Inet4Address)InetAddress.getByName("192.0.2.2");
        InetAddress local=InetAddress.getByName("127.0.0.1");
        for(boolean afterTimeout:new boolean[]{false,true})for(boolean online:new boolean[]{false,true})for(boolean expired:new boolean[]{false,true})for(int mode=0;mode<4;mode++){
            boolean[] active={true};
            Fixture f=new Fixture();
            try(ServerSocket server=new ServerSocket(0,1,local);
                SocketChannel client=SocketChannel.open(new InetSocketAddress(local,server.getLocalPort()));
                Socket remote=server.accept()){
                OutputStream out=remote.getOutputStream();
                out.write("12345678".getBytes("US-ASCII"));
                long[] clock={now()};
                try(EchoProxy proxy=new EchoProxy(client.socket(),ME,new byte[]{'x'},ignored->{},()->clock[0]);
                    EchoPeer peer=new EchoPeer(proxy.borrowMedia(),f,ME,"Local",REMOTE)){
                    proxy.select(station);
                    assert !proxy.pendingMedia():"consumed greeting counted as pending audio";
                    int kind=mode;
                    EchoPeer.State result=EchoSession.runMedia(peer,false,true,()->active[0],()->{
                        if(online)peer.controlMessage(hello,hello.length,now());
                        if(afterTimeout)peer.tick(now()+60000);
                        byte[] frame=EchoProxyFrame.pack(6,kind==1?(Inet4Address)InetAddress.getByName("192.0.2.3"):station,
                            kind==2?hello:bye);
                        out.write(frame,0,frame.length-(kind==3?1:0));
                        long until=now()+1500;
                        while(proxy.quietForPress()&&now()<until)Thread.yield();
                        assert !proxy.quietForPress();
                        active[0]=false;
                        proxy.wake();
                        if(expired){
                            clock[0]+=60000;
                            proxy.poll(peer);
                        }
                    });
                    assert result==(mode==0?(online?EchoPeer.State.LEFT:EchoPeer.State.REFUSED):EchoPeer.State.CLOSED):expired+" "+mode+" "+result;
                    assert f.hearts==(online?1:0)&&f.online==f.hearts&&f.speech.isEmpty();
                }
            }
        }
        System.out.println("PASS proxy handoff before and after timeout honors complete matching BYE only, ignores unrelated, hello and split frames");
    }
    static void controlBoundary()throws Exception{
        for(boolean online:new boolean[]{false,true})for(long time:new long[]{25000,50001,10000,20000}){
            Fixture f=new Fixture();
            try(EchoPeer p=f.peer){
                p.start(0,true);
                if(online)p.receive(true,hello,hello.length,1);
                p.receive(true,bye,bye.length,time);
                assert p.state()==(online?EchoPeer.State.LEFT:EchoPeer.State.REFUSED):p.state();
                assert f.sent==1:"heartbeat sent before queued BYE at "+time;
            }
        }
        Fixture wrong=new Fixture();
        try(EchoPeer p=wrong.peer){
            p.start(0,true);
            byte[] other=EchoControl.hello("N1XYZ","Other");
            p.receive(true,other,other.length,10000);
            assert wrong.sent==2&&wrong.online==0;
            p.receive(true,bye,bye.length-1,25000);
            assert p.state()==EchoPeer.State.UNANSWERED;
            p.receive(true,bye,bye.length,25001);
            assert p.state()==EchoPeer.State.UNANSWERED;
        }
        for(boolean answer:new boolean[]{false,true}){
            Fixture f=new Fixture(){
                public void send(boolean ctrl,byte[] data)throws IOException{
                    if(sent!=0)throw new IOException("failed follow-up probe");
                    super.send(ctrl,data);
                }
            };
            try(EchoPeer peer=f.peer){
                EchoPeer.State result=EchoSession.runMedia(peer,true,true,()->true,()->{
                    byte[] reply=answer?hello:bye;
                    peer.receive(true,reply,reply.length,peer.deadline());
                });
                assert result==(answer?EchoPeer.State.LOST:EchoPeer.State.REFUSED):result;
                assert f.online==(answer?1:0);
            }
        }
        Fixture late=new Fixture();
        try(EchoPeer p=late.peer){
            p.start(0,true);
            p.receive(true,hello,hello.length,25001);
            assert p.state()==EchoPeer.State.UNANSWERED&&late.online==0;
        }
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip)){
            Fixture f=new Fixture();
            EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
            try(EchoPeer p=new EchoPeer(direct,f,ME,"Local",REMOTE)){
                p.start(0,true);
                DatagramPacket probe=read(ctrl);
                direct.send(false,new byte[]{0});
                DatagramPacket source=read(audio);
                reply(audio,source,new byte[]{0});
                reply(ctrl,probe,bye);
                direct.poll(p,()->25000);
                assert p.state()==EchoPeer.State.REFUSED:p.state();
                assert f.online==0&&f.speech.isEmpty();
            }
        }
        System.out.println("PASS EchoLink refusal and acceptance outrank simultaneous probe failure, malformed control still expires");
    }
    static void initialDeadline()throws Exception{
        for(int answer:new int[]{-1,0,1}){
            Fixture f=new Fixture();
            try(EchoPeer p=f.peer){
                p.start(100,true);p.tick(10100);p.tick(20100);
                assert f.sent==3&&p.deadline()==25100;
                p.tick(25099);assert p.state()==EchoPeer.State.CALLING;
                if(answer<0){
                    p.tick(25100);assert p.state()==EchoPeer.State.UNANSWERED;
                }else if(answer==0){
                    p.receive(true,bye,bye.length,25099);assert p.state()==EchoPeer.State.REFUSED;
                }else{
                    p.receive(true,hello,hello.length,25099);p.tick(75098);
                    assert p.state()==EchoPeer.State.ONLINE&&f.online==1;
                    p.tick(75099);assert p.state()==EchoPeer.State.EXPIRED;
                }
            }
        }
        Fixture f=new Fixture();
        try(EchoPeer p=f.peer){
            p.start(0);p.tick(49999);assert p.state()==EchoPeer.State.CALLING;
        }
        System.out.println("PASS three Direct probes with proxy available, late acceptance, refusal and full online timeout");
    }
    static void idleReader(EchoPeer.Transport path)throws Exception{
        Fixture wire=new Fixture(){
            public void send(boolean ctrl,byte[] data)throws IOException{
                if(!ctrl)throw new IOException("lost voice");
                super.send(ctrl,data);
            }
            public void wake(){path.wake();}
        };
        CountDownLatch ready=new CountDownLatch(1);
        try(EchoPeer p=new EchoPeer(wire,wire,ME,"Local",REMOTE,false)){
            FutureTask<EchoPeer.State> read=new FutureTask<>(()->EchoSession.runMedia(p,
                    path instanceof EchoDirect,true,()->true,()->{
                if(p.state()==EchoPeer.State.CALLING)p.receive(true,hello,hello.length,now());
                ready.countDown();
                if(path instanceof EchoDirect)((EchoDirect)path).poll(p,EchoPeerTest::now);
                else ((EchoProxy)path).poll(p);
            }));
            Thread reader=new Thread(read);
            reader.setDaemon(true);reader.start();
            assert ready.await(2,TimeUnit.SECONDS);
            assert p.begin(now());
            p.microphone(new short[320],now());
            try{p.release(now());throw new AssertionError();}
            catch(IOException expected){assert "lost voice".equals(expected.getMessage());}
            assert read.get(1,TimeUnit.SECONDS)==EchoPeer.State.LOST;
        }
    }
    static void failedRead(EchoPeer peer,IOException failure)throws IOException{
        EchoDirect.read(buffer->{throw failure;},java.nio.ByteBuffer.allocate(64),peer);
    }
    static final class BrokenSelector extends java.nio.channels.Selector {
        final IOException fault;
        BrokenSelector(IOException fault){this.fault=fault;}
        public boolean isOpen(){return true;}
        public java.nio.channels.spi.SelectorProvider provider(){throw new AssertionError();}
        public Set<java.nio.channels.SelectionKey> keys(){throw new AssertionError();}
        public Set<java.nio.channels.SelectionKey> selectedKeys(){throw new AssertionError();}
        public int selectNow()throws IOException{throw fault;}
        public int select(long wait)throws IOException{assert wait>0;throw fault;}
        public int select(){throw new AssertionError("unbounded wait");}
        public java.nio.channels.Selector wakeup(){return this;}
        public void close(){}
    }
    static void selectorFailure()throws Exception{
        for(boolean online:new boolean[]{false,true})for(long wait:new long[]{0,10000})
            for(IOException fault:new IOException[]{new IOException("network lost"),new SocketTimeoutException(),
                    new InterruptedIOException(),new java.nio.channels.ClosedByInterruptException()}){
                boolean interrupted=fault instanceof InterruptedIOException&&!(fault instanceof SocketTimeoutException)||
                    fault instanceof java.nio.channels.ClosedByInterruptException;
                int[] ended={0};
                Fixture f=new Fixture(){public void mediaEnded(){ended[0]++;}};
                try(EchoPeer peer=f.peer;BrokenSelector selector=new BrokenSelector(fault)){
                    EchoPeer.State result=EchoSession.runMedia(peer,true,true,()->true,()->{
                        if(online)peer.receive(true,hello,hello.length,now());
                        EchoDirect.await(selector,wait,peer);
                    });
                    assert !interrupted&&result==(online?EchoPeer.State.LOST:EchoPeer.State.UNANSWERED);
                    assert ended[0]==(online?1:0)&&!peer.begin(now());
                }catch(IOException e){if(!interrupted||fault!=e)throw e;}
                assert f.closed==1&&f.byeCount==(interrupted?1:0);
            }
        Fixture f=new Fixture();
        try(EchoPeer peer=f.peer){
            Thread.currentThread().interrupt();
            try{
                EchoSession.runMedia(peer,true,true,()->true,()->{throw new AssertionError();});
                throw new AssertionError("interrupted probe started");
            }catch(InterruptedIOException expected){assert f.sent==0;}
            finally{Thread.interrupted();}
        }
        System.out.println("PASS EchoLink Direct selector failure, interruption and PTT revocation across setup and online waits");
    }
    static void interruptedPoll()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        for(boolean online:new boolean[]{false,true}){
            Fixture f=new Fixture();
            CountDownLatch waiting=new CountDownLatch(1);
            try(DatagramSocket a=new DatagramSocket(0,ip);DatagramSocket c=new DatagramSocket(0,ip);
                EchoDirect direct=new EchoDirect(ip,ip,0,0,a.getLocalPort(),c.getLocalPort())){
                FutureTask<Integer> task=new FutureTask<>(()->{
                    int[] polls={0};
                    try(EchoPeer peer=f.peer){
                        EchoSession.runMedia(peer,true,true,()->polls[0]<32,()->{
                            if(++polls[0]==1&&online)peer.receive(true,hello,hello.length,now());
                            direct.poll(peer,()->{waiting.countDown();return now();});
                        });
                        throw new AssertionError("interrupted selector polled "+polls[0]+" times");
                    }catch(InterruptedIOException expected){
                        assert Thread.currentThread().isInterrupted();
                        return polls[0];
                    }
                });
                Thread reader=new Thread(task);
                reader.start();
                try{
                    assert waiting.await(2,TimeUnit.SECONDS);
                    reader.interrupt();
                    assert task.get(2,TimeUnit.SECONDS)==1;
                    assert f.closed==1&&f.online==(online?1:0);
                }finally{reader.interrupt();direct.wake();reader.join(2000);}
            }
        }
        System.out.println("PASS EchoLink interrupted UDP wait exits on first poll during setup and online");
    }
    static void receiveLoss()throws Exception{
        for(IOException failure:new IOException[]{new PortUnreachableException(),new IOException("route lost"),new SocketTimeoutException(),
                new InterruptedIOException(),new java.nio.channels.ClosedByInterruptException()}){
            boolean interrupted=failure instanceof InterruptedIOException&&!(failure instanceof SocketTimeoutException)||
                failure instanceof java.nio.channels.ClosedByInterruptException;
            int[] lost={0};
            Fixture f=new Fixture(){public void mediaEnded(){lost[0]++;}};
            try(EchoPeer peer=f.peer){
                EchoPeer.State state=EchoSession.runMedia(peer,true,true,()->true,()->{
                    peer.receive(true,hello,hello.length,now());
                    failedRead(peer,failure);
                });
                assert !interrupted&&state==EchoPeer.State.LOST&&!peer.running();
                assert !peer.begin(now());
            }catch(IOException e){if(!interrupted||failure!=e)throw e;}
            assert f.online==1&&f.closed==1&&lost[0]==1;
            assert f.byeCount==(interrupted?1:0);
        }
        System.out.println("PASS EchoLink direct read failure retires media, blocks PTT and preserves interruption");
    }
    static void wakeReaders()throws Exception{
        Inet4Address ip=(Inet4Address)InetAddress.getByName("127.0.0.1");
        try(DatagramSocket a=new DatagramSocket(0,ip);DatagramSocket c=new DatagramSocket(0,ip);
            EchoDirect direct=new EchoDirect(ip,ip,0,0,a.getLocalPort(),c.getLocalPort())){
            idleReader(direct);
        }
        try(ServerSocket local=new ServerSocket(0,1,ip);
            SocketChannel channel=SocketChannel.open(new InetSocketAddress(ip,local.getLocalPort()));
            Socket server=local.accept()){
            server.getOutputStream().write("12345678".getBytes());
            try(EchoProxy proxy=new EchoProxy(channel.socket(),ME,"example".getBytes())){
                proxy.select(ip);
                idleReader(proxy);
            }
        }
        System.out.println("PASS EchoLink silent Direct and proxy readers exit within one second of failed release");
    }
    static void midBurstLoss()throws Exception{
        for(boolean receiving:new boolean[]{true,false}){
            Fixture f=new Fixture();
            try(EchoPeer p=new EchoPeer(f,f,ME,"Local",REMOTE,false)){
                p.start(0);p.receive(true,hello,hello.length,1);
                if(receiving){
                    byte[] data=voice(0);
                    p.receive(false,data,data.length,2);
                }else{
                    assert p.begin(2);
                    p.microphone(new short[320],3);
                }
                try{failedRead(p,new PortUnreachableException());throw new AssertionError();}
                catch(PortUnreachableException expected){}
                p.mediaFailed(); // A concurrent send may also discover the loss.
                p.release(4);p.tick(20000);
                assert p.state()==EchoPeer.State.LOST&&!p.begin(20001);
            }
            assert f.ends==(receiving?1:0)&&f.outbound.isEmpty()&&f.byeCount==0;
        }
        System.out.println("PASS EchoLink UDP read loss ends active playback once and discards buffered microphone samples");
    }
    static void brokenOutput()throws Exception{
        class Broken extends Fixture{
            int wakes,losses,attempts;
            public void wake(){wakes++;}
            public void mediaEnded(){losses++;}
            public void send(boolean ctrl,byte[] data)throws IOException{
                if(++attempts>1)throw new IOException("broken path");
                super.send(ctrl,data);
            }
        }
        for(int kind=0;kind<3;kind++){
            Broken wire=new Broken();
            try(EchoPeer p=new EchoPeer(wire,wire,ME,"Local",REMOTE,false)){
                p.start(0);p.receive(true,hello,hello.length,1);
                assert p.begin(2);
                try{
                    p.microphone(new short[320],3);
                    if(kind==0)for(int i=0;i<3;i++)p.microphone(new short[320],4+i);
                    else if(kind==1)p.release(5);
                    else p.microphone(new short[320],10000);
                    throw new AssertionError();
                }catch(IOException expected){assert "broken path".equals(expected.getMessage());}
                assert !p.running()&&!p.begin(10001):"PTT still available after output failure";
                p.release(10002);p.tick(20000);
            }
            assert wire.attempts==2&&wire.wakes==1&&wire.losses==1;
        }
        System.out.println("PASS EchoLink voice, release and keepalive failures revoke PTT and wake reader once");
    }
    static void quietNode()throws Exception{
        for(int scenario=0;scenario<3;scenario++){
            int[] ended={0};
            Fixture f=new Fixture(){
                public void mediaEnded(){ended[0]++;}
                public void send(boolean ctrl,byte[] data)throws IOException{
                    super.send(ctrl,data);
                    if(byeCount>0)assert ended[0]==1:"live while sending goodbye";
                }
            };
            try(EchoPeer peer=new EchoPeer(f,f,ME,"Local",REMOTE,false)){
                peer.start(0,true);
                for(int i=0;i<=60;i++)peer.receive(true,hello,hello.length,i*10000L+1);
                assert f.online==1&&f.hearts==61&&f.speech.isEmpty()&&ended[0]==0;
                assert peer.begin(600002);
                peer.microphone(new short[320],600003);
                if(scenario==0)peer.receive(true,bye,bye.length,600004);
                if(scenario==1)peer.tick(650001);
                if(scenario!=2){
                    assert ended[0]==1&&!peer.running();
                    peer.release(650002);
                    assert !peer.begin(650003);
                }
            }
            assert ended[0]==1&&f.outbound.isEmpty()&&f.closed==1;
        }
        System.out.println("PASS EchoLink ten quiet minutes, one PTT revocation before BYE, expiry or close cleanup, no buffered voice");
    }
    static void lateTail()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        for(int seq:new int[]{0,42,65535})for(int kind=0;kind<4;kind++){
            Fixture f=new Fixture();
            try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
                EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                EchoPeer p=new EchoPeer(direct,f,ME,"Local",REMOTE,false)){
                p.start(0,true);read(ctrl);
                p.receive(true,hello,hello.length,1);
                DatagramPacket here=stationInfo(audio);
                byte[] last=voice(seq);
                reply(audio,here,last);direct.poll(p,()->10);
                p.tick(50);
                assert f.speech.size()==1;
                // The first duplicate itself may wake the reader at expiry.
                for(int delay:new int[]{0,40,159}){
                    p.receive(false,last,last.length,330+delay);
                    assert f.ends==1&&f.speech.size()==1&&p.deadline()==10000:"tail duplicate reopened burst";
                }
                assert p.begin(489):"late duplicate blocked PTT";
                p.cancel();
                byte[] next=last.clone();
                if(kind==0)next=voice((seq+1)&65535);
                if(kind==1)next[143]^=1;
                if(kind==2)next[7]^=1;
                long at=kind==3?490:489;
                reply(audio,here,next);direct.poll(p,()->at);
                p.tick(at+40);
                assert f.speech.size()==2:"fresh opening lost "+seq+" "+kind;
                p.tick(at+320);assert f.ends==2;
            }
        }
        System.out.println("PASS EchoLink Direct delayed tail duplicates, fresh PTT, sequence wrap, changed audio, timestamp and reuse");
    }
    static void openingAtDeadline()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        for(int seq:new int[]{0,42,65535})for(int offset:new int[]{40,65})
        for(boolean committed:new boolean[]{false,true})for(boolean batch:new boolean[]{false,true}){
            Fixture f=new Fixture();
            try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
                EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE)){
                peer.start(0,true);read(ctrl);
                peer.receive(true,hello,hello.length,1);
                DatagramPacket here=stationInfo(audio);
                byte[] second=voice(seq),first=voice((seq-1)&65535);
                reply(audio,here,second);
                direct.poll(peer,()->10);
                assert f.speech.isEmpty()&&peer.deadline()==50;
                if(committed)peer.tick(50);
                if(batch){
                    // Queue the whole batch before advancing the synthetic clock.
                    // UDP send completion alone cannot guarantee that ordering.
                    ArrayDeque<byte[]> pending=new ArrayDeque<>(Arrays.asList(new byte[]{1},second,first,first));
                    direct.receiveBatch(peer,()->10+offset,buffer->{
                        if(pending.isEmpty())return null;
                        buffer.put(pending.remove());
                        return here.getSocketAddress();
                    });
                    assert pending.isEmpty();
                }else{
                    // Also exercise the selector and real UDP path. Make sure the
                    // predecessor has arrived before expiring the opening timer.
                    reply(audio,here,first);
                    long until=now()+2000;
                    while(direct.quietForPress()&&now()<until)Thread.sleep(1);
                    assert !direct.quietForPress():"opening packet never arrived";
                    direct.poll(peer,()->10+offset);
                }
                assert f.speech.size()==(committed?1:2):"opening "+seq+" +"+offset+" batch="+batch+" committed="+committed+" got "+f.speech.size();
                assert peer.deadline()==(committed?330:330+offset);
                try(GsmVoice codec=new GsmVoice()){
                    if(!committed)assert Arrays.equals(codec.decode(EchoVoice.parse(first,144).payload),f.speech.get(0));
                    assert Arrays.equals(codec.decode(EchoVoice.parse(second,144).payload),f.speech.get(f.speech.size()-1));
                }
            }
        }
        System.out.println("PASS EchoLink Direct queued opening at deadline, late reader, wrap, duplicates and no replay");
    }
    static void pressWhileListening()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        Fixture f=new Fixture();
        try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
            EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
            EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE,false)){
            peer.start(now());
            DatagramPacket probe=read(ctrl);
            peer.receive(true,hello,hello.length,now());
            stationInfo(audio);
            CountDownLatch sleeping=new CountDownLatch(1);
            FutureTask<Void> reader=new FutureTask<>(()->{
                direct.poll(peer,()->{sleeping.countDown();return now();});
                return null;
            });
            Thread thread=new Thread(reader);
            thread.setDaemon(true);
            thread.start();
            assert sleeping.await(2,TimeUnit.SECONDS);
            Thread.sleep(25);
            FutureTask<Boolean> key=new FutureTask<>(()->peer.readyForPress()&&peer.begin(now()));
            Thread pressing=new Thread(key);
            pressing.setDaemon(true);
            pressing.start();
            try{
                assert key.get(1,TimeUnit.SECONDS):"idle reader blocked PTT";
                peer.cancel();
                assert !reader.isDone():"press disturbed idle selector";
            }finally{
                reply(ctrl,probe,bye);
            }
            reader.get(2,TimeUnit.SECONDS);
            assert peer.state()==EchoPeer.State.LEFT&&!peer.readyForPress();
        }
        System.out.println("PASS EchoLink idle selector stays asleep through press and handles later BYE");
    }
    static void gapAtDeadline()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        for(int delay:new int[]{79,80,96,97})for(boolean alreadyDrained:new boolean[]{false,true}){
            if(alreadyDrained&&(delay<80||delay==97))continue;
            Fixture f=new Fixture();
            try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
                EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE,false)){
                peer.start(0,true);read(ctrl);
                peer.receive(true,hello,hello.length,1);
                DatagramPacket here=stationInfo(audio);
                reply(audio,here,voice(65534));direct.poll(peer,()->10);
                peer.tick(50);
                reply(audio,here,voice(0));direct.poll(peer,()->170);
                assert peer.deadline()==250;
                if(alreadyDrained)peer.tick(250);
                Runnable deliver=()->{
                    try{
                        reply(audio,here,voice(65535));
                        long until=now()+1000;
                        while(direct.quietForPress()&&now()<until)Thread.sleep(1);
                        assert !direct.quietForPress();
                    }catch(IOException ex){throw new UncheckedIOException(ex);}
                    catch(InterruptedException ex){throw new AssertionError(ex);}
                };
                // In the last case the missing audio arrives after selectNow.
                if(delay!=97)deliver.run();
                int[] reads={0};
                direct.poll(peer,()->{
                    if(delay==97&&++reads[0]==2)deliver.run();
                    return 170+delay;
                });
                assert f.speech.size()==3;
                try(GsmVoice reference=new GsmVoice()){
                    for(int i=0;i<3;i++){
                        short[] expected=alreadyDrained&&i==1?new short[640]:
                            reference.decode(EchoVoice.parse(voice((65534+i)&65535),144).payload);
                        assert Arrays.equals(f.speech.get(i),expected):"delay "+delay+" frame "+i+" drained "+alreadyDrained;
                    }
                }
                assert peer.deadline()==(alreadyDrained?490:490+delay);
            }
        }
        System.out.println("PASS Direct EchoLink deadline repair preserves GSM samples across wrap and never replays committed gaps");
    }
    static void partialGap()throws Exception{
        Fixture f=new Fixture();
        try(EchoPeer peer=new EchoPeer(f,f,ME,"Local",REMOTE,false)){
            peer.start(0,true);
            peer.receive(true,hello,hello.length,1);
            peer.receive(false,voice(7),144,10);
            peer.receive(false,voice(10),144,250);
            peer.receive(false,voice(9),144,330);
            assert f.speech.size()==4:"single delivery discarded usable packet";
            assert Arrays.equals(f.speech.get(1),new short[640]);
            try(GsmVoice reference=new GsmVoice()){
                reference.decode(EchoVoice.parse(voice(7),144).payload);
                for(int seq=9;seq<=10;seq++)
                    assert Arrays.equals(f.speech.get(seq-7),reference.decode(EchoVoice.parse(voice(seq),144).payload));
            }
            assert peer.deadline()==650;
        }
        System.out.println("PASS EchoLink single-packet delivery keeps later voice despite an earlier loss");
    }
    static void delayedBatch()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        for(boolean hangup:new boolean[]{false,true}){
            Fixture f=new Fixture();
            try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
                EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE,false)){
                peer.start(0,true);
                DatagramPacket hi=read(ctrl);
                peer.receive(true,hello,hello.length,1);
                DatagramPacket here=stationInfo(audio);
                peer.receive(false,voice(65533),144,10);
                peer.tick(50);
                peer.receive(false,voice(0),144,250);
                assert peer.deadline()==330;
                reply(audio,here,new byte[]{0});
                for(int seq:new int[]{65535,65534,65535})reply(audio,here,voice(seq));
                if(hangup)reply(ctrl,hi,bye);
                Thread.sleep(15);
                direct.poll(peer,()->330);
                if(hangup){
                    assert peer.state()==EchoPeer.State.LEFT&&f.ends==1&&f.speech.size()==3;
                    continue;
                }
                assert f.speech.size()==4:"expected 4 real frames, got "+f.speech.size();
                try(GsmVoice reference=new GsmVoice()){
                    for(int i=0;i<4;i++){
                        short[] expected=reference.decode(EchoVoice.parse(voice((65533+i)&65535),144).payload);
                        assert Arrays.equals(f.speech.get(i),expected):"wrong audio at "+i;
                    }
                }
                assert !peer.readyForPress()&&peer.deadline()==650;
                peer.tick(650);
                assert peer.readyForPress()&&f.ends==1;
            }
        }
        System.out.println("PASS Direct EchoLink reversed deadline batch with noise, wrap, duplicate, PTT and BYE");
    }
    static void boundedAudioBatch()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        for(int empty=0;empty<=2;empty++){
            Fixture f=new Fixture();
            try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
                EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE,false)){
                peer.start(0,true);
                DatagramPacket hi=read(ctrl);
                peer.receive(true,hello,hello.length,1);
                DatagramPacket here=stationInfo(audio);
                for(int i=0;i<empty;i++)reply(audio,here,new byte[0]);
                for(int i=0;i<6;i++)reply(audio,here,voice(i));
                direct.poll(peer,()->10);
                assert f.speech.size()==4-empty:"first pass decoded "+f.speech.size();
                assert !direct.quietForPress();
                // Cover both an already queued BYE and one arriving after
                // selection but before the first read, well before expiry.
                boolean lateBye=empty!=0;
                if(!lateBye)reply(ctrl,hi,bye);
                int[] samples={0};
                direct.poll(peer,()->{
                    if(lateBye&&++samples[0]==2){
                        try{reply(ctrl,hi,bye);Thread.sleep(15);}
                        catch(IOException ex){throw new UncheckedIOException(ex);}
                        catch(InterruptedException ex){throw new AssertionError(ex);}
                    }
                    return 11;
                });
                assert peer.state()==EchoPeer.State.LEFT&&f.speech.size()==4-empty&&f.ends==1:
                    empty+" empty, "+peer.state()+" decoded "+f.speech.size()+" ends "+f.ends;
            }
        }
        System.out.println("PASS EchoLink Direct skips empty datagrams within the four-packet budget and yields to hangup");
    }
    static void wakeBatch()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        Fixture f=new Fixture();
        try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
            EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
            EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE,false)){
            peer.start(0);
            DatagramPacket probe=read(ctrl);
            reply(ctrl,probe,hello);
            direct.poll(peer,()->1);
            assert peer.readyForPress()&&f.hearts==1;
            f.suspended=12000;
            for(int i=0;i<12;i++)reply(ctrl,probe,hello);
            direct.poll(peer,()->12001);
            direct.poll(peer,()->12002);
            assert f.hearts==1&&!peer.readyForPress()&&!peer.begin(12003);
            reply(ctrl,probe,hello);
            direct.poll(peer,()->13000);
            assert f.hearts==2&&peer.readyForPress();
            for(int i=0;i<12;i++)reply(ctrl,probe,hello);
            f.boundary=new Object();
            direct.wake();
            assert !peer.readyForPress();
            direct.poll(peer,()->13075);
            direct.poll(peer,()->13076);
            assert f.hearts==2&&!peer.readyForPress();
            reply(ctrl,probe,hello);
            direct.poll(peer,()->13077);
            assert f.hearts==3&&peer.readyForPress();
            System.out.println("PASS Direct UDP route return drains 12 control packets before new PTT");
        }
        System.out.println("PASS Direct UDP wake across two control batches, fresh SDES restores PTT");
    }
    static void queuedPress()throws Exception{
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        for(boolean hangup:new boolean[]{false,true}){
            Fixture f=new Fixture();
            try(DatagramSocket audio=new DatagramSocket(0,ip);DatagramSocket ctrl=new DatagramSocket(0,ip);
                EchoDirect direct=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                EchoPeer peer=new EchoPeer(direct,f,ME,"Local",REMOTE,false)){
                peer.start(0);
                DatagramPacket probe=read(ctrl);
                peer.receive(true,hello,hello.length,1);
                DatagramPacket here=stationInfo(audio);
                assert peer.idleForChange();
                // Leave the reader parked. A release and re-press before
                // it runs must not consume or bypass either pending packet.
                if(hangup)reply(ctrl,probe,bye);
                else reply(audio,here,voice(42));
                long end=now()+1000;
                while(peer.readyForPress()&&now()<end)Thread.sleep(1);
                assert !peer.idleForChange();
                assert !peer.readyForPress()&&!peer.begin(10);
                direct.poll(peer,()->11);
                if(hangup){
                    assert peer.state()==EchoPeer.State.LEFT&&!peer.readyForPress();
                }else{
                    // First packet is still in the reordering window.
                    assert f.speech.isEmpty()&&!peer.readyForPress()&&!peer.begin(12);
                    peer.tick(51);
                    assert f.speech.size()==1&&!peer.readyForPress();
                    peer.tick(331);
                    assert f.ends==1&&peer.readyForPress()&&peer.begin(332);
                    peer.cancel();
                    reply(ctrl,probe,hello);
                    direct.poll(peer,()->340);
                    assert f.hearts==2&&peer.readyForPress();
                }
                silentAudio(audio);
            }
        }
        System.out.println("PASS EchoLink queued speech and BYE block PTT, reader retains audio and heartbeat, next press succeeds");
    }
    static void interruptedQueue(boolean interrupted)throws Exception{
        Fixture f=new Fixture();
        try(EchoPeer p=f.peer){
            boolean[] valid={true};
            f.guard=()->valid[0];
            p.start(0,true);
            p.receive(true,hello,hello.length,1);
            p.receive(false,voice(1),144,10);
            p.receive(false,voice(3),144,90);
            valid[0]=!interrupted;
            f.guard=()->true;
            p.receive(false,voice(2),144,100);
            p.receive(false,voice(4),144,180);
            assert f.speech.size()==(interrupted?3:4):f.speech.size();
        }
    }
    public static void main(String[] args)throws Exception{
        interruptedQueue(false);interruptedQueue(true);
        if(args.length==1&&args[0].equals("handoff")){lossWithDeparture();proxyHandoff();return;}
        wakeBatch();partialGap();delayedBatch();gapAtDeadline();boundedAudioBatch();queuedPress();pressWhileListening();
        lossWithDeparture();proxyHandoff();
        lateTail();
        for(boolean direct:new boolean[]{false,true}){
            Fixture f=new Fixture();
            try(EchoPeer peer=f.peer){
                assert EchoSession.runMedia(peer,direct,true,()->false,()->{throw new AssertionError();})==EchoPeer.State.CLOSED;
            }
            assert f.sent==0&&f.byeCount==0&&f.closed==1;
        }
        departureAfterSelect();queuedDeparture();controlBoundary();interruptedPoll();selectorFailure();quietNode();
        receiveLoss();midBurstLoss();brokenOutput();wakeReaders();initialDeadline();
        openingAtDeadline();openingExpiry();controlGap();control();timers();tx();directInfoFailure();delayedDirectVoice();nextQueuedDirect();loopback();
        System.out.println("PASS EchoLink direct UDP loopback, wrong peer, control framing, keepalive, refusal, expiry and GSM burst boundaries");
    }
}
