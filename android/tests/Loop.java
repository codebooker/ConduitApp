package local.relay.voice;
import java.net.*;
import java.util.*;
import java.security.*;
import java.util.concurrent.*;
public class Loop implements Master.Listener {
    /** An ephemeral IPv6 port may already belong to an IPv4 socket.
     * Reserve both before starting a client, retry only bind collisions. */
    static final class Pair implements AutoCloseable {
        final DatagramSocket v6,v4;
        Pair()throws java.io.IOException{this(0);}
        Pair(int preferred)throws java.io.IOException{
            InetAddress a=InetAddress.getByName("::1");
            InetAddress b=InetAddress.getByName("127.0.0.1");
            DatagramSocket one,two;
            for(int i=0;;i++){
                try{
                    one=new DatagramSocket(i==0?preferred:0,a);
                    try{two=new DatagramSocket(one.getLocalPort(),b);}
                    catch(SocketException | RuntimeException error){one.close();throw error;}
                    break;
                }catch(BindException busy){if(i>=7)throw busy;}
            }
            v6=one;v4=two;
        }
        public void close(){v4.close();v6.close();}
    }
    volatile boolean online;
    int count;
    String failure;
    byte[] voice;
    public void online(){online=true;}
    public void failed(String reason){failure=reason;}
    public void audio(int id,byte[] b){if(b!=null){count++;voice=b;}}
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    DatagramSocket s;
    SocketAddress peer;
    byte[] recv(int type)throws Exception{
        DatagramPacket p=new DatagramPacket(new byte[512],512);s.receive(p);peer=p.getSocketAddress();
        java.nio.ByteBuffer b=java.nio.ByteBuffer.wrap(p.getData()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        check(b.getShort(10)==(type>=0x911?1:0));check(new String(p.getData(),0,8).equals("REWIND01")&&b.getShort(8)==type&&b.getShort(16)==p.getLength()-18);
        return Arrays.copyOfRange(p.getData(),18,p.getLength());
    }
    int seq;
    void send(int type,byte[] payload)throws Exception{
        byte[] b=java.nio.ByteBuffer.allocate(18+payload.length).order(java.nio.ByteOrder.LITTLE_ENDIAN)
          .put("REWIND01".getBytes()).putShort((short)type).putShort((short)0).putInt(seq++)
          .putShort((short)payload.length).put(payload).array();
        s.send(new DatagramPacket(b,b.length,peer));
    }
    void test(boolean reject,boolean echo)throws Exception{
        s=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"));s.setSoTimeout(7500);
        Master m=new Master("N0ABC",1234567,"127.0.0.1",s.getLocalPort(),91,"fixture".getBytes(),this,echo);
        m.start();byte[] login=recv(0);
        check(login[4]==33&&login[0]==(byte)135);
        send(2,"abcd".getBytes());
        check(Arrays.equals(recv(3),MessageDigest.getInstance("SHA-256").digest("abcdfixture".getBytes())));
        byte[] empty=new byte[0];
        if(reject){send(1,empty);m.join(1000);check(!online&&failure!=null);s.close();return;}
        send(2,"abcd".getBytes());send(0,empty);
        byte[] sub=recv(0x901);
        if(echo){
            check(Arrays.equals(sub,new byte[]{5,0,0,0,(byte)135,(byte)214,18,0}));send(0x901,empty);
            for(int i=0;i<100&&!online;i++)Thread.sleep(10);
            check(online&&!m.tune(91));
            byte[] data=new byte[27];data[2]=15;
            byte[] lc={3,0,4,0,39,6,18,(byte)214,(byte)135,0,0,0};
            Press early=new Press(m,()->false);check(!early.put(data));m.endCall();
            Press live=new Press(m,()->true);check(live.put(data));check(Arrays.equals(recv(0x911),lc));
            check(Arrays.equals(recv(0x920),data));
            m.endCall();check(Arrays.equals(recv(0x912),lc));
            try{m.writeVoice(data);throw new AssertionError();}catch(java.io.IOException expected){}
            send(0x911,lc);send(0x920,data);send(0x912,lc);
            send(0x911,new byte[]{3,0,4,18,(byte)214,(byte)135,0,39,6,0,0,0});
            send(0x920,data);send(0x912,lc);
            Thread.sleep(120);m.disconnect();recv(1);m.join(1000);
            check(count==1&&Arrays.equals(voice,data));s.close();return;
        }
        check(Arrays.equals(sub,new byte[]{7,0,0,0,91,0,0,0}));send(0x901,empty);
        for(int i=0;i<100&&!online;i++)Thread.sleep(10);
        check(online&&!m.enabled()&&!m.reserve());
        try{m.startGroup();throw new AssertionError();}catch(java.io.IOException expected){}
        check(!m.unlockGroup(3100,30,false)&&!m.unlockGroup(91,0,false));
        check(m.unlockGroup(91,30,false)&&m.reserve());
        byte[] header={0,0,4,0,0,92,0,0,5,0,0,0};
        byte[] audio=new byte[27];audio[3]=8;
        send(0x911,header);send(0x920,audio);
        header[5]=91;send(0x911,header);send(0x920,audio);seq--;send(0x920,audio);
        send(0x912,header);Thread.sleep(75);
        check(!m.canStart());m.releaseGroup();check(!m.reserve());
        recv(0);send(0,empty);
        check(m.reserve());Press call=new Press(m,()->true,30);
        byte[] lc={0,0,4,0,0,91,18,(byte)214,(byte)135,0,0,0};
        check(call.put(audio));check(Arrays.equals(lc,recv(0x911)));check(Arrays.equals(audio,recv(0x920)));
        check(!m.tune(3100));m.endCall();m.releaseGroup();check(Arrays.equals(lc,recv(0x912)));
        check(m.enabled()&&m.reserve());m.releaseGroup();
        check(m.unlockGroup(91,15,true)&&m.reserve());m.releaseGroup();check(!m.enabled());
        check(m.unlockGroup(91,60,true));
        java.lang.reflect.Field deadline=Master.class.getDeclaredField("armDeadline");
        deadline.setAccessible(true);deadline.setLong(m,0);
        check(!m.enabled()&&!m.reserve());
        check(m.unlockGroup(91,60,false));
        Press capped=new Press(m,()->true,15);capped.count=249;check(!capped.put(audio));
        try{m.beginEcho(m.pressRoute());throw new AssertionError();}catch(java.io.IOException expected){}
        check(m.tune(3100)&&!m.enabled()&&!m.reserve());check(!m.tune(93));byte[] next=recv(0x901);
        check(next[4]==28&&next[5]==12&&m.tg==91);
        send(0x901,empty);check(Arrays.equals(recv(0x902),sub));check(m.tg==91);
        send(0x902,empty);
        for(int i=0;i<100&&m.tg!=3100;i++)Thread.sleep(10);
        check(m.tg==3100&&!m.enabled());
        check(m.unlockGroup(3100,15,true)&&m.reserve());
        lc[4]=12;lc[5]=28;
        Press second=new Press(m,()->true,15);check(second.put(audio));
        check(Arrays.equals(lc,recv(0x911)));recv(0x920);m.lockGroup();
        try{m.writeVoice(audio);throw new AssertionError();}catch(java.io.IOException expected){}
        m.endCall();check(Arrays.equals(lc,recv(0x912)));
        int direct=Destination.PRIVATE+2345678;
        check(m.tune(direct));byte[] priv=recv(0x901);check(priv[0]==5&&priv[4]==(byte)135);
        send(0x901,priv);check(Arrays.equals(recv(0x902),next));send(0x902,empty);
        for(int i=0;i<100&&m.tg!=direct;i++)Thread.sleep(10);
        check(m.tg==direct&&!m.enabled()&&m.unlockGroup(direct,180,true)&&m.reserve());
        check(new Press(m,()->true,180).put(audio));byte[] head=recv(0x911);
        check(head[0]==3&&head[3]==(byte)(2345678>>16)&&head[4]==(byte)(2345678>>8)&&head[5]==(byte)2345678);
        recv(0x920);m.endCall();recv(0x912);m.releaseGroup();
        check(m.tune(Destination.PRIVATE+3456789));
        for(int i=0;i<100&&m.tg==direct;i++)Thread.sleep(10);
        check(!m.enabled()&&m.tg==Destination.PRIVATE+3456789);
        check(Destination.target(Destination.reflector("REF030 C")).equals("REF030 C"));
        check(TimerFace.text(65,180).contains("+5s")&&TimerFace.flash(50000)&&!TimerFace.flash(50500));
        System.out.println("PASS: direct addressing, subscription, lock, ID changes and overtime");
        m.disconnect();recv(1);m.join(1000);
        check(online&&failure==null&&count==1&&Arrays.equals(audio,voice));s.close();
    }
    // Simulate a microphone worker waiting for the radio monitor while
    // a button-up or phone interruption invalidates this press.
    static void interruptedBurst(Master master,byte[] frame,int sent)throws Exception{
        java.util.concurrent.atomic.AtomicBoolean down=new java.util.concurrent.atomic.AtomicBoolean(true);
        Press gate=new Press(master,down::get,30);
        gate.count=sent;
        FutureTask<Boolean> pending=new FutureTask<>(()->gate.put(frame));
        Thread worker=new Thread(pending);
        worker.setDaemon(true);
        synchronized(master){
            worker.start();
            long until=Master.now()+2000;
            while(worker.getState()!=Thread.State.BLOCKED&&Master.now()<until)Thread.sleep(1);
            check(worker.getState()==Thread.State.BLOCKED);
            down.set(false);
        }
        if(pending.get(2,TimeUnit.SECONDS)||gate.count!=sent)
            throw new AssertionError("Released PTT emitted a delayed burst");
    }
    static void interruption()throws Exception{
        for(boolean echo:new boolean[]{true,false}){
            InetAddress local=InetAddress.getByName("127.0.0.1");
            Loop listener=new Loop();
            try(DatagramSocket sink=new DatagramSocket(0,local);
                SessionSocket peer=new SessionSocket(local,sink.getLocalPort())){
                sink.setSoTimeout(1000);
                listener.s=sink;
                Master m=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},listener,echo);
                m.socket=peer;m.connected=true;m.acknowledge(Master.now());
                if(!echo)check(m.unlockGroup(91,30,true)&&m.reserve());
                byte[] audio=new byte[27];
                interruptedBurst(m,audio,0);
                check(new Press(m,()->true,30).put(audio));
                listener.recv(0x911);listener.recv(0x920);
                interruptedBurst(m,audio,1);
                // Only the requested release tail and terminator may follow.
                audio[0]=77;m.writeTail(audio);m.endCall();
                check(Arrays.equals(listener.recv(0x920),audio));listener.recv(0x912);
                m.disconnect();
            }
        }
        System.out.println("PASS release while waiting for radio lock, group and Parrot first and subsequent bursts, normal tail and end");
    }
    static void openingInterruption()throws Exception{
        InetAddress local=InetAddress.getByName("127.0.0.1");
        for(boolean echo:new boolean[]{false,true})for(int cause=0;cause<5;cause++){
            Loop listener=new Loop();
            try(DatagramSocket sink=new DatagramSocket(0,local);
                SessionSocket peer=new SessionSocket(local,sink.getLocalPort())){
                sink.setSoTimeout(1000);listener.s=sink;
                Master m=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},listener,echo);
                m.socket=peer;m.connected=true;m.acknowledge(Master.now());
                if(!echo)check(m.unlockGroup(91,30,false)&&m.reserve());
                // Make the press or input invalid at the exact point that
                // the header has been sent but no voice has been written.
                int event=cause;
                long[] clock={0};
                MicReader input=new MicReader((b,off,n)->{
                    if(event==4){
                        if(off==0)return 1;
                        clock[0]+=320;
                    }
                    return n;
                },()->true,()->clock[0],ms->clock[0]+=ms);
                check(input.fill(new short[960],960));
                var held=new java.util.concurrent.atomic.AtomicBoolean(true);
                Press gate=new Press(m,()->held.get()&&(event!=0||!m.transmitting()),30);
                byte[] data=new byte[27];
                try{
                    check(!gate.put(data,()->{
                        if(!m.transmitting())return;
                        if(event==1)throw new java.io.IOException("fixture mic loss");
                        if(event==2)held.set(false);
                        if(event>=3){clock[0]=500;input.requireFresh();}
                    }));
                    check(event!=1);
                }catch(java.io.IOException e){
                    check(event==1&&"fixture mic loss".equals(e.getMessage())||
                          event>=3&&"Microphone timed out".equals(e.getMessage()));
                }finally{m.endCall();}
                check(gate.count==0&&!m.transmitting()&&m.connected);
                listener.recv(0x911);listener.recv(0x912);
                // A new press must work on the same connection.
                m.releaseGroup();
                if(!echo)check(m.reserve());
                check(new Press(m,()->true,30).put(data));
                m.endCall();
                listener.recv(0x911);listener.recv(0x920);listener.recv(0x912);
                m.disconnect();
            }
        }
        System.out.println("PASS group and Parrot release, lost mic or expired complete and split frames and release during verification after header, no speech and clean re-key");
    }
    // The voice worker validated the route before encoding. A phone call can
    // begin before the radio lock becomes available, with PTT still down.
    static void audioInterruption()throws Exception{
        for(boolean echo:new boolean[]{true,false}){
            InetAddress local=InetAddress.getByName("127.0.0.1");
            Loop listener=new Loop();
            try(DatagramSocket sink=new DatagramSocket(0,local);
                SessionSocket peer=new SessionSocket(local,sink.getLocalPort())){
                sink.setSoTimeout(1000);listener.s=sink;
                Master m=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},listener,echo);
                m.socket=peer;m.connected=true;m.acknowledge(Master.now());
                if(!echo)check(m.unlockGroup(91,30,true)&&m.reserve());
                byte[] data=new byte[27];
                java.util.concurrent.atomic.AtomicBoolean key=new java.util.concurrent.atomic.AtomicBoolean(true);
                Press gate=new Press(m,key::get,30);
                check(!gate.put(data,()->key.set(false))&&gate.count==0);
                key.set(true);
                for(int phase=0;phase<3;phase++){
                    if(phase==1){
                        data[0]=42;check(gate.put(data));listener.recv(0x911);
                        check(listener.recv(0x920)[0]==42);
                    }
                    boolean tail=phase==2;
                    // A recorder service reply or sleep can consume the whole
                    // input deadline under the lock, even with PTT still held.
                    long[] now={0};
                    MicReader mic=new MicReader((pcm,off,n)->n,key::get,()->now[0],null);
                    check(mic.fill(new short[960],960));
                    if(tail){
                        check(!gate.tail(data,()->now[0]+=500,mic::fresh));
                    }else{
                        try{
                            gate.put(data,()->{now[0]+=500;mic.requireFresh();});
                            throw new AssertionError("stale mic reached radio");
                        }catch(java.io.IOException e){check(e.getMessage().contains("timed out"));}
                    }
                    check(gate.count==(phase==0?0:1));
                    java.util.concurrent.atomic.AtomicBoolean call=new java.util.concurrent.atomic.AtomicBoolean();
                    Press.Check verify=()->{
                        if(call.get())throw new java.io.IOException("fixture call");
                    };
                    FutureTask<Boolean> pending=new FutureTask<>(()->{
                        try{
                            if(tail)gate.tail(data,verify,()->true);else gate.put(data,verify);
                        }catch(java.io.IOException e){return "fixture call".equals(e.getMessage());}
                        return false;
                    });
                    Thread worker=new Thread(pending);worker.setDaemon(true);
                    synchronized(m){
                        worker.start();
                        long until=Master.now()+2000;
                        while(worker.getState()!=Thread.State.BLOCKED&&Master.now()<until)Thread.sleep(1);
                        check(worker.getState()==Thread.State.BLOCKED);
                        call.set(true);
                    }
                    check(pending.get(2,TimeUnit.SECONDS)&&gate.count==(phase==0?0:1));
                }
                // A normal key-up authorizes the tail. Loss before or during
                // a recorder check cancels it, even if the radio remains up.
                key.set(false);
                var allowed=new java.util.concurrent.atomic.AtomicBoolean(true);
                check(!gate.tail(data,()->allowed.set(false),allowed::get));
                check(!gate.tail(data,()->{throw new AssertionError("stale audio check");},allowed::get));
                byte[] good=new byte[27];good[0]=73;
                check(gate.tail(good,()->{},()->true));
                check(Arrays.equals(listener.recv(0x920),good));
                m.endCall();listener.recv(0x912);
                m.disconnect();
            }
        }
        System.out.println("PASS group and Parrot expired mic or late call during radio lock blocks first speech, later speech and buffered tail, release rechecked after recorder access, preserves end");
    }
    static void sleepHeartbeat()throws Exception{
        long[] elapsed={8000000};
        Loop listener=new Loop(){public long elapsedTimeMs(){return elapsed[0];}};
        M17Hosts.Entry entry=new M17Hosts.Entry(new String[]{"M17-M17","C","localhost","17000","US","Test"});
        for(Master m:new Master[]{
            new Master("N0ABC",1234567,Destination.p25Code("10200"),listener),
            new Master("N0ABC",Destination.ysfCode("00023"),listener),
            new Master("N0ABC",entry,'C',listener)}){
            Runnable heartbeat;
            if(m.p25!=null){m.p25.linked();heartbeat=m.p25::heartbeat;}
            else if(m.ysf!=null){m.ysf.linked();heartbeat=m.ysf::heartbeat;}
            else{m.m17.linked();heartbeat=m.m17::heartbeat;}
            check(m.unlockGroup(m.tg,60,false)&&m.reserve());
            elapsed[0]+=11000;
            check(m.canStart());
            elapsed[0]++;
            check(!m.canStart());
            m.releaseGroup();
            check(!m.reserve());
            heartbeat.run();
            check(m.reserve()&&m.canStart());
            m.disconnect();
        }
        System.out.println("PASS P25, YSF and M17 reject stale PTT after sleep and recover on heartbeat");
    }
    static void sleepLimits()throws Exception{
        InetAddress local=InetAddress.getByName("127.0.0.1");
        long[] clock={8000000};
        Loop listener=new Loop(){public long elapsedTimeMs(){return clock[0];}};
        try(DatagramSocket sink=new DatagramSocket(0,local);
            SessionSocket peer=new SessionSocket(local,sink.getLocalPort())){
            for(boolean echo:new boolean[]{false,true}){
                Master m=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},listener,echo);
                m.socket=peer;m.connected=true;m.acknowledge(Master.now());
                if(echo){
                    clock[0]+=11001;
                    check(!m.canBeginEcho());
                    m.acknowledge(Master.now());
                    m.beginEcho(m.pressRoute());
                }
                else{
                    check(m.unlockGroup(91,15,true));
                    clock[0]+=59999;
                    check(m.enabled());
                    clock[0]++;
                    check(!m.enabled()&&!m.reserve());
                    check(m.unlockGroup(91,15,false)&&!m.reserve());
                    m.acknowledge(Master.now());
                    check(m.reserve());
                    m.startGroup();
                }
                clock[0]+=10000;
                m.acknowledge(Master.now());
                clock[0]+=echo?499:4999;
                m.writeVoice(new byte[27]);
                clock[0]++;
                try{m.writeVoice(new byte[27]);throw new AssertionError("transmit after sleep limit");}
                catch(java.io.IOException expected){check("Transmit stopped".equals(expected.getMessage()));}
                m.endCall();m.disconnect();
            }
        }
        System.out.println("PASS elapsed one-shot expiry and group and private echo transmit caps across sleep");
    }
    static void parrotWindows()throws Exception{
        InetAddress local=InetAddress.getByName("127.0.0.1");
        Loop listener=new Loop();
        try(DatagramSocket sink=new DatagramSocket(0,local);
            SessionSocket peer=new SessionSocket(local,sink.getLocalPort())){
            Master m=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},listener,true);
            m.socket=peer;m.connected=true;m.acknowledge(Master.now());
            byte[] reply={3,0,4,18,(byte)214,(byte)135,0,39,6,0,0,0};
            byte[] audio=new byte[27];
            check(m.canBeginEcho());
            m.connected=false;
            check(!m.canBeginEcho());
            m.connected=true;
            m.cancelled=true;
            check(!m.canBeginEcho());
            m.cancelled=false;
            m.beginEcho(m.pressRoute());check(!m.canBeginEcho());m.writeVoice(audio);m.endCall();
            check(m.canBeginEcho());
            long now=Master.now();
            m.voice(0x911,1,reply,now);
            m.voice(0x920,2,audio,now);
            m.voice(0x912,4,reply,now);
            m.voice(0x920,3,audio,now+20);
            check(listener.count==2);
            // A complete reply must consume the window, even if the old
            // header is repeated with a fresh serial.
            m.voice(0x911,5,reply,now+40);
            m.voice(0x920,6,audio,now+40);
            if(listener.count!=2)throw new AssertionError("Replayed a completed echo");
            m.beginEcho(m.pressRoute());m.writeVoice(audio);m.endCall();
            m.voice(0x911,10,reply,now+60);
            m.voice(0x920,11,audio,now+60);
            m.voice(0x920,13,audio,now+61);
            check(listener.count==3);
            // A new press must retire queued bursts and require its own header.
            m.beginEcho(m.pressRoute());m.writeVoice(audio);m.endCall();
            m.voice(0x920,12,audio,now+62);
            m.expireReceive(now+300);
            if(listener.count!=3)throw new AssertionError("Old speech crossed into the next test");
            m.voice(0x911,20,reply,now+400);
            m.voice(0x920,21,audio,now+400);
            check(listener.count==4);
            m.voice(0x912,23,reply,now+420);
            // The arriving header itself may cause the held END to expire.
            m.voice(0x911,24,reply,now+550);
            m.voice(0x920,25,audio,now+551);
            check(listener.count==4);
            // No END. The idle cutoff must consume this one-shot window.
            m.beginEcho(m.pressRoute());m.writeVoice(audio);m.endCall();
            m.voice(0x911,30,reply,now+600);
            m.voice(0x920,31,audio,now+601);
            check(listener.count==5);
            long idle=now+601+Destination.BM_IDLE_MS;
            m.expireReceive(idle);
            m.voice(0x911,32,reply,idle+1);
            m.voice(0x920,33,audio,idle+2);
            if(listener.count!=5)throw new AssertionError("Late speech after missing Parrot END");
            // A new header overtaking a pending END also closes this reply.
            m.beginEcho(m.pressRoute());m.writeVoice(audio);m.endCall();
            m.voice(0x911,40,reply,idle+10);
            m.voice(0x920,41,audio,idle+11);
            check(listener.count==6);
            m.voice(0x912,43,reply,idle+12);
            m.voice(0x911,44,reply,idle+13);
            m.voice(0x920,45,audio,idle+14);
            if(listener.count!=6)throw new AssertionError("Second reply before reordered END");
            // Header alone does not satisfy a request. After UI timeout
            // neither its queued data nor a fresh header can resume it.
            m.beginEcho(m.pressRoute());m.writeVoice(audio);m.endCall();
            m.voice(0x911,50,reply,idle+20);
            check(m.stopWaitingForEcho());
            m.voice(0x920,51,audio,idle+21);
            m.voice(0x911,52,reply,idle+22);
            m.voice(0x920,53,audio,idle+23);
            check(listener.count==6);
            // The next request still works. A delayed UI timer cannot
            // interrupt an answer already being delivered to the listener.
            m.beginEcho(m.pressRoute());m.writeVoice(audio);m.endCall();
            m.voice(0x911,60,reply,idle+30);
            m.voice(0x920,61,audio,idle+31);
            check(!m.stopWaitingForEcho());
            m.voice(0x920,62,audio,idle+32);
            m.voice(0x912,63,reply,idle+33);
            check(listener.count==8&&!m.stopWaitingForEcho());
            m.disconnect();
        }
        System.out.println("PASS private echo holds the final burst and isolates consecutive tests");
    }
    public static void main(String[] args)throws Exception{
        sleepHeartbeat();
        sleepLimits();
        parrotWindows();
        if(args.length==1&&"parrot".equals(args[0]))return;
        openingInterruption();
        audioInterruption();
        if(args.length==1&&"audio".equals(args[0]))return;
        interruption();
        Loop locked=new Loop(){public boolean listenOnly(){return true;}};
        for(boolean echo:new boolean[]{true,false}){
            Master client=new Master("N0ABC",1234567,"127.0.0.1",65530,91,new byte[]{1},locked,echo);
            client.connected=true;client.acknowledge(Master.now());
            check(!client.unlockGroup(91,60,true)&&!client.enabled()&&!client.reserve());
            check(!client.canBeginEcho());
            try{client.beginEcho(client.pressRoute());throw new AssertionError();}catch(java.io.IOException expected){}
            try{client.startGroup();throw new AssertionError();}catch(java.io.IOException expected){}
            try{client.writeVoice(new byte[27]);throw new AssertionError();}catch(java.io.IOException expected){}
            client.disconnect();
        }
        System.out.println("PASS listen-only session rejects group, echo and voice writes offline");
        new Loop().test(true,false);new Loop().test(false,false);new Loop().test(false,true);
        System.out.println("PASS: Private 9990 TX + echo RX, TG 91/3100 TX, busy race, one-shot expiry, burst cap, release, re-lock, destination pinning, Open DMR Terminal challenge, rejection, login, TG 91 subscription, filtering, audio, ping, disconnect");
    }
}
