package local.relay.voice;

import java.net.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;

/** Loopback sessions with real UDP keepalives and retune timing. No voice sends. */
final class DmrHeartbeatTest extends Loop {
    private final TgifTest hb=new TgifTest();
    private final BlockingQueue<String> notices=new LinkedBlockingQueue<>();
    private final Destination.Network net;
    private final boolean bm;
    DmrHeartbeatTest(Destination.Network network){net=network;bm=net==Destination.Network.BM;}
    private long simulatedTime;
    public long elapsedTimeMs(){return simulatedTime==0?Master.now():simulatedTime;}
    public boolean listenOnly(){return simulatedTime==0;}
    private boolean stallOnline;
    public void online(){
        if(stallOnline)simulatedTime+=6000;
        notices.add("online");
    }
    public void failed(String why){notices.add(why);}
    private int speech=-1;
    public void audio(int from,byte[] data){
        if(speech<0)throw new AssertionError("unexpected audio");
        if(data!=null)speech++;
    }
    private void expectOnline()throws Exception{
        assert "online".equals(notices.poll(2,TimeUnit.SECONDS)):net;
    }
    private void ping()throws Exception{
        if(bm)recv(0);else hb.read("RPTPING",11);
    }
    private void pong()throws Exception{
        if(bm)send(0,new byte[0]);
        else hb.send(ByteBuffer.allocate(11).put("MSTPONG".getBytes()).putInt(hb.id).array());
    }
    // Only a byte-identical copy of the initial challenge may be late.
    // The socket remains the same, with one proof and one subscription.
    private void duplicateChallenge(int stop)throws Exception{
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=local;s.setSoTimeout(1800);
            Master m=new Master("N0ABC",1234567,"127.0.0.1",s.getLocalPort(),91,"fixture".getBytes(),this);
            byte[] nonce={1,2,3,4},empty={};
            try{
                m.start();recv(0);
                int original=seq;
                send(2,nonce);recv(3);
                seq=original;send(2,nonce);
                send(0,empty);
                byte[] first=recv(0x901);
                seq=original;send(2,nonce);
                send(0x901,first);
                expectOnline();
                long confirmed=m.lastAck;
                assert m.tune(3100);
                byte[] next=recv(0x901);
                seq=original;send(2,nonce);
                send(0x901,next);
                assert Arrays.equals(recv(0x902),first);
                seq=original;send(2,nonce);
                send(0x902,first);expectOnline();
                assert m.connected&&m.tg==3100&&m.listenOnly&&!m.reserve();
                assert m.lastAck>=confirmed;
                long switched=m.lastAck;
                Thread.sleep(10);
                for(int i=0;i<3;i++){seq=original;send(2,nonce);}
                // A changed challenge, different sequence or explicit refusal remains terminal.
                seq=stop==1?original+40:original;
                if(stop==2)send(1,empty);
                else send(2,stop==0?new byte[]{1,2,3,5}:nonce);
                String reason=notices.poll(2,TimeUnit.SECONDS);
                assert reason!=null&&!RouteChange.retryable(reason):reason;
                assert stop==2?reason.contains("closed"):reason.contains("Unexpected authentication"):reason;
                recv(1);
                m.join(1200);
                assert m.lastAck==switched&&!m.connected&&!m.isAlive()&&notices.isEmpty();
                for(byte b:m.key)assert b==0;
            }finally{m.disconnect();m.join(1200);}
        }
    }
    private void exercise(boolean silent)throws Exception{
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=hb.socket=local;s.setSoTimeout(6500);
            Master m=new Master("N0ABC",bm?1234567:hb.id,"127.0.0.1",s.getLocalPort(),
                net.group(91),"fixture".getBytes(),this);
            try{
                m.start();
                byte[] original=null;
                if(bm){
                    recv(0);send(2,new byte[4]);recv(3);send(0,new byte[0]);
                    original=recv(0x901);send(0x901,original);
                }else{
                    hb.read("RPTL",8);hb.ack(123);hb.read("RPTK",40);
                    hb.ack(hb.id);hb.read("RPTC",302);hb.ack(hb.id);hb.confirmLogin();
                }
                expectOnline();
                long first=m.lastAck;
                Thread.sleep(30);pong();Thread.sleep(80);
                assert m.lastAck==first:net+" unsolicited keepalive renewed login";
                ping();
                assert m.tune(net.group(3100));
                if(bm){
                    byte[] next=recv(0x901);
                    send(0x901,original);send(0x901,next);
                    assert Arrays.equals(recv(0x902),original);
                    send(0x902,next);send(0x902,original);
                }
                expectOnline();
                assert m.tg==net.group(3100)&&!m.reserve();
                if(bm){
                    // Server-confirmed retune supersedes the outstanding probe.
                    long switched=m.lastAck;
                    Thread.sleep(30);pong();Thread.sleep(80);
                    assert m.lastAck==switched:"old ping renewed new subscription";
                    ping();
                }else assert m.lastAck==first:"local filter renewed the session";
                long before=m.lastAck;
                m.requireAckAfter(elapsedTimeMs());
                Thread.sleep(10);
                pong();
                for(int i=0;i<100&&m.lastAck==before;i++)Thread.sleep(10);
                long confirmed=m.lastAck;
                assert confirmed>before:net+" missed valid reply";
                assert !m.freshAck():net+" previous network probe restored PTT";
                Thread.sleep(30);pong();pong();Thread.sleep(80);
                assert m.lastAck==confirmed:net+" duplicate extended liveness";
                ping();pong();
                for(int i=0;i<100&&m.lastAck==confirmed;i++)Thread.sleep(10);
                assert m.lastAck>confirmed&&m.connected&&notices.isEmpty():net;
                assert m.freshAck():net+" new network probe did not restore PTT";
                if(silent){
                    long answered=m.lastAck;
                    Thread.sleep(3000);pong();
                    // Drop all three subsequent probes. A delayed duplicate
                    // must not reset the 16-second timeout or hide the loss.
                    for(int i=0;i<3;i++)ping();
                    String reason=notices.poll(2,TimeUnit.SECONDS);
                    long elapsed=Master.now()-answered;
                    assert ((bm?"Master":net.label)+" stopped responding").equals(reason):net+" "+reason;
                    assert RouteChange.retryable(reason)&&m.lastAck==answered;
                    assert elapsed>=16000&&elapsed<17500:net+" "+elapsed;
                }else if(bm){
                    // An identical challenge outside the duplicate window
                    // may signal a server restart. Stop without a new proof.
                    seq=0;send(2,new byte[4]);
                    assert "Unexpected authentication challenge".equals(notices.poll(2,TimeUnit.SECONDS));
                }else m.disconnect();
                if(bm)recv(1);else hb.read("RPTCL",9);
            }finally{m.disconnect();m.join(1200);}
            assert !m.isAlive()&&!m.connected&&notices.isEmpty();
        }
    }
    // Pause the reader after a real UDP reply is received. Keep the
    // socket, wire format and protocol state machine in the test.
    private void stalled(int step,boolean refusal)throws Exception{
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=hb.socket=local;s.setSoTimeout(2000);
            Master m=new Master("N0ABC",bm?1234567:hb.id,"127.0.0.1",s.getLocalPort(),
                net.group(91),"fixture".getBytes(),this);
            Master.DmrDial dial=m.new DmrDial(){
                int replies;
                boolean delayed;
                long time(){return Master.now()+(delayed?16000:0);}
                int receive(byte[] data,long until)throws java.io.IOException{
                    int n=super.receive(data,until);
                    if(n>0&&replies++==step)delayed=true;
                    return n;
                }
            };
            Thread worker=new Thread(()->m.runDmr(dial));
            try{
                worker.start();
                for(int phase=0;phase<=step;phase++){
                    if(bm){
                        byte[] payload=recv(phase==0?0:phase==1?3:0x901);
                        if(refusal&&phase==step)send(1,new byte[0]);
                        else send(phase==0?2:phase==1?0:0x901,
                            phase==0?new byte[4]:phase==1?new byte[0]:payload);
                    }else{
                        hb.read(phase==0?"RPTL":phase==1?"RPTK":"RPTC",phase==0?8:phase==1?40:302);
                        if(refusal&&phase==step)hb.send("MSTNAK".getBytes());
                        else hb.ack(phase==0?123:hb.id);
                    }
                }
                worker.join(1500);
                String reason=notices.poll();
                String label=net+" stage "+step+" "+reason;
                assert !worker.isAlive()&&reason!=null&&!"online".equals(reason)&&notices.isEmpty():label;
                if(refusal)assert reason.contains(bm?(step==2?"declined":"closed"):"declined"):label;
                else assert reason.contains("expired"):label;
                assert !RouteChange.retryable(reason)&&!m.connected&&!m.enabled():label;
                for(byte b:m.key)assert b==0;
                local.setSoTimeout(30);
                try{local.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("extra packet "+label);}
                catch(SocketTimeoutException expected){}
            }finally{m.disconnect();worker.join(2000);}
        }
    }
    private void queued(boolean alternate,boolean challenge,boolean boundary,int backlog)throws Exception{
        try(Pair pair=new Pair()){
            s=hb.socket=pair.v6;s.setSoTimeout(2000);
            Master m=new Master("N0ABC",bm?1234567:hb.id,"fixture.test",s.getLocalPort(),
                net.group(91),"fixture".getBytes(),this);
            m.resolver=host->alternate?new InetAddress[]{pair.v6.getLocalAddress(),pair.v4.getLocalAddress()}:
                new InetAddress[]{pair.v6.getLocalAddress()};
            CountDownLatch sent=new CountDownLatch(1);
            Master.DmrDial dial=m.new DmrDial(){
                long shift;
                boolean replied;
                void reply(){
                    try{
                        if(bm)send(challenge?2:1,new byte[4]);
                        else if(challenge)hb.ack(123);else hb.send("MSTNAK".getBytes());
                        replied=true;
                        sent.countDown();
                    }catch(Exception e){throw new AssertionError(e);}
                }
                @Override int readLoginBoundary(byte[] data,long wait)throws java.io.IOException{
                    assert wait>0&&wait<=25;
                    if(boundary&&!replied)reply();
                    return super.readLoginBoundary(data,wait);
                }
                long time(){
                    if(ping!=0&&shift==0)try{
                        shift=alternate||challenge||boundary||backlog>1?5000:16000;
                        if(bm){recv(0);for(int i=0;i<backlog;i++)send(0,new byte[0]);}
                        else{hb.read("RPTL",8);hb.send("MSTPONG".getBytes());}
                        if(!boundary)reply();
                    }catch(Exception e){throw new AssertionError(e);}
                    return Master.now()+shift;
                }
            };
            Thread worker=new Thread(()->m.runDmr(dial));
            try{
                worker.start();
                if(!sent.await(3,TimeUnit.SECONDS))throw new AssertionError(net);
                if(challenge){
                    if(bm){recv(3);send(1,new byte[0]);}
                    else{hb.read("RPTK",40);hb.send("MSTNAK".getBytes());}
                }
                worker.join(1500);
                String reason=notices.poll();
                assert !worker.isAlive()&&reason!=null&&reason.contains(bm?"closed":"declined"):net+" "+reason;
                assert !RouteChange.retryable(reason)&&!m.connected&&notices.isEmpty();
                for(DatagramSocket node:new DatagramSocket[]{pair.v6,pair.v4}){
                    node.setSoTimeout(30);
                    try{node.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("extra identification "+net);}
                    catch(SocketTimeoutException expected){}
                }
            }finally{m.disconnect();worker.join(2000);}
        }
    }
    // A full queue should skip one hello only. A device suspension during
    // the last empty read must still count against the original 16 seconds.
    private void repeatHello(boolean crowded,boolean sleep)throws Exception{
        simulatedTime=8000000;
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=local;s.setSoTimeout(1000);
            Master m=new Master("N0ABC",1234567,"127.0.0.1",s.getLocalPort(),91,"fixture".getBytes(),this);
            class Dial extends Master.DmrDial {
                Dial(){m.super();}
                long clock=Master.now();
                int waits;
                long time(){return clock;}
                int readLoginBoundary(byte[] data,long wait){
                    assert wait>0&&wait<=25;
                    if(sleep)simulatedTime+=16000;
                    return 0;
                }
                int receive(byte[] data,long until){
                    try{
                        assert until==started+5000L*(waits+1):until-started;
                        if(waits==0){
                            recv(0);
                            if(crowded)for(int i=0;i<8;i++)send(0,new byte[0]);
                        }else if(waits==1&&crowded){
                            s.setSoTimeout(40);
                            try{recv(0);throw new AssertionError("extra hello on full queue");}
                            catch(SocketTimeoutException expected){}
                            s.setSoTimeout(1000);
                        }else{
                            assert !sleep&&waits==(crowded?2:1);
                            recv(0);
                            clock=started+16000;
                            return 0;
                        }
                        waits++;clock=until;return 0;
                    }catch(Exception e){throw new AssertionError(e);}
                }
            }
            Dial dial=new Dial();
            m.runDmr(dial);
            assert notices.remove().contains("No terminal response")&&notices.isEmpty();
            assert !m.connected&&!m.enabled()&&m.socket==null;
            s.setSoTimeout(40);
            try{recv(0);throw new AssertionError("late hello");}
            catch(SocketTimeoutException expected){}
        }
    }
    // Inject a selector wake with real datagrams queued before the timer.
    // A response before the first probe cannot answer that future probe.
    private void queuedSession(String scenario)throws Exception{
        boolean burst=scenario.startsWith("voice");
        boolean recovered=scenario.equals("pong")||scenario.equals("voice");
        if(burst)speech=0;
        boolean backlog=scenario.equals("backlog");
        boolean loginBacklog=scenario.equals("loginBacklog");
        stallOnline=scenario.equals("onlineDelay");
        boolean stallPong=scenario.equals("pongDelay");
        boolean stallQueue=scenario.equals("queueDelay");
        boolean sleep=backlog||stallOnline||stallPong||stallQueue||scenario.equals("sleep");
        boolean sleepClose=scenario.equals("sleepClose");
        if(sleep||sleepClose||scenario.equals("voiceStale"))simulatedTime=8000000;
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=hb.socket=local;s.setSoTimeout(1200);
            Master m=new Master("N0ABC",bm?1234567:hb.id,"127.0.0.1",s.getLocalPort(),
                net.group(91),"fixture".getBytes(),this);
            class Delayed extends Master.DmrDial {
                Delayed(){m.super();}
                long clock=Master.now(),first;
                boolean confirmedProbe,drainedLogin;
                @Override boolean takePong(){
                    boolean accepted=super.takePong();
                    // Pause after validation, before the receiver publishes it.
                    if(accepted&&stallPong&&m.connected)simulatedTime+=6000;
                    return accepted;
                }
                int step;
                long time(){return clock;}
                void closePeer()throws Exception{
                    if(bm)send(1,new byte[0]);else hb.send("MSTCL".getBytes());
                }
                int receive(byte[] data,long until)throws java.io.IOException{
                    if(buffered!=0)return super.receive(data,until);
                    try{
                        switch(step++){
                            case 0:
                                if(bm){recv(0);send(2,new byte[4]);}
                                else{hb.read("RPTL",8);hb.ack(123);}
                                break;
                            case 1:
                                if(bm){recv(3);send(0,new byte[0]);}
                                else{hb.read("RPTK",40);hb.ack(hb.id);}
                                break;
                            case 2:
                                if(bm)send(0x901,recv(0x901));
                                else{
                                    hb.read("RPTC",302);hb.ack(hb.id);
                                    if(loginBacklog){
                                        for(int i=0;i<9;i++)pong();
                                        Thread.sleep(15);
                                    }
                                }
                                break;
                            case 3:
                                if(loginBacklog&&!drainedLogin){
                                    ping();drainedLogin=true;step--;break;
                                }
                                if(!bm&&!confirmedProbe){
                                    if(loginBacklog){
                                        assert !m.connected&&notices.isEmpty():net+" pre-login pong accepted";
                                        if(clock==started){clock+=5000;step--;return 0;}
                                    }
                                    confirmedProbe=true;step--;hb.confirmLogin();break;
                                }
                                expectOnline();
                                assert m.connected&&!m.reserve();
                                if(sleep){
                                    assert m.unlockGroup(m.tg,60,false)&&m.reserve();
                                    m.releaseGroup();
                                    simulatedTime+=5000;
                                    if(stallOnline){
                                        assert m.reserve():net+" early expiration";
                                        m.releaseGroup();
                                        simulatedTime++;
                                        assert !m.reserve():net+" online callback renewed PTT";
                                    }
                                }
                                first=m.lastAck;
                                clock+=5000;
                                if(scenario.equals("early")){pong();Thread.sleep(15);}
                                return 0;
                            case 4:
                                ping();
                                assert m.lastAck==first:net+" premature heartbeat";
                                if(sleep||sleepClose){
                                    // Uptime barely changes while a response waits across sleep.
                                    simulatedTime+=11001;
                                    clock++;
                                    assert !m.reserve();
                                    pong();
                                    // Fill the entire pre-probe queue budget. The last
                                    // pong was also sent before the next request.
                                    if(backlog)for(int i=0;i<8;i++){
                                        if(bm)send(0x777,new byte[0]);
                                        else hb.send(ByteBuffer.allocate(11).put("MSTPONG".getBytes()).putInt(hb.id+1).array());
                                    }
                                    if(sleepClose)closePeer();else pong();
                                    Thread.sleep(15);
                                    return super.receive(data,until);
                                }
                                clock+=11000;
                                if(burst){
                                    boolean repeated=scenario.equals("voiceRepeat");
                                    boolean wrong=scenario.equals("voiceWrong");
                                    if(scenario.equals("voiceStale"))simulatedTime+=16001;
                                    if(bm)send(0x911,new byte[]{0,0,0,0,0,(byte)(wrong?92:91),0,0,123,0,0,0});
                                    int count=repeated?9:scenario.equals("voiceLimit")?24:16;
                                    for(int i=0;i<count;i++){
                                        if(bm){
                                            if(repeated&&i>0)seq--;
                                            send(0x920,new byte[27]);
                                        }else hb.frame(wrong?92:91,(250+(repeated?0:i))&255,repeated||i%6==0?16:i%6);
                                    }
                                    if(scenario.equals("voiceClose"))closePeer();
                                    else if(!scenario.equals("voiceSilent"))pong();
                                    Thread.sleep(15);
                                    return 0;
                                }
                                if(scenario.equals("early"))return 0;
                                for(int i=0;i<(scenario.equals("noise")?8:2);i++){
                                    if(bm)send(0x777,new byte[0]);
                                    else hb.send(ByteBuffer.allocate(11).put("MSTPONG".getBytes()).putInt(hb.id+1).array());
                                }
                                if(scenario.equals("close"))closePeer();else pong();
                                Thread.sleep(15);
                                return 0;
                            case 7:
                                assert backlog;
                                ping();clock++;pong();break;
                            case 6:
                                if(backlog){
                                    assert m.lastAck==first&&!m.reserve():net+" queued pong restored PTT after full drain";
                                    simulatedTime+=5000;clock+=5000;return 0;
                                }
                                // fall through to the fresh response check
                            case 8:
                                assert sleep&&m.lastAck==clock&&m.connected&&m.reserve():net+" fresh pong";
                                m.releaseGroup();
                                if(stallPong||stallQueue){
                                    simulatedTime+=5001;
                                    assert !m.reserve():net+" delayed pong renewed PTT";
                                }
                                closePeer();break;
                            case 5:
                                if(sleep){
                                    assert m.lastAck==first&&!m.reserve():net+" pre-sleep pong reopened PTT";
                                    ping();
                                    if(!backlog){clock++;pong();}
                                    if(stallQueue){
                                        // A due media callback stalls after the nonblocking
                                        // read but before the normal receive path takes over.
                                        ReflectorIdleTest.awaitPacket(m);
                                        assert queuedSession(data);
                                        simulatedTime+=6000;
                                        return 0;
                                    }
                                    break;
                                }
                                assert (loginBacklog||recovered)&&m.lastAck==clock&&m.connected:net+" "+scenario;
                                ping();closePeer();break;
                            default:throw new AssertionError("unbounded wait "+scenario);
                        }
                    }catch(Exception e){throw new AssertionError(e);}
                    return super.receive(data,until);
                }
            }
            Delayed dial=new Delayed();
            m.runDmr(dial);
            String reason=notices.poll();
            if(burst){
                if(scenario.equals("voiceWrong"))assert speech==0;
                else assert speech>0:net+" no speech";
            }
            boolean expired=scenario.equals("noise")||scenario.equals("early")||
                scenario.equals("voiceRepeat")||scenario.equals("voiceLimit")||
                scenario.equals("voiceStale")||scenario.equals("voiceSilent")||scenario.equals("voiceWrong");
            assert reason!=null&&reason.contains(expired?"stopped responding":"closed"):net+" "+scenario+" "+reason;
            assert RouteChange.retryable(reason)==expired&&!m.connected&&m.socket==null&&notices.isEmpty();
            assert dial.step==(backlog?9:sleep?7:(loginBacklog||recovered)?6:5);
            if(!sleep&&!loginBacklog&&!recovered)assert m.lastAck==dial.first;
            if(bm)recv(1);else hb.read("RPTCL",9);
        }
    }
    // Exercise both halves of a BrandMeister switch at the exact deadline.
    // A late ACK cannot commit the new group or hide a queued terminal close.
    private void switchDeadline(boolean removing,int terminal,int ahead,boolean delivered,boolean sleep)throws Exception{
        if(sleep)simulatedTime=8000000;
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=local;s.setSoTimeout(1200);
            Master m=new Master("N0ABC",1234567,"127.0.0.1",s.getLocalPort(),91,"fixture".getBytes(),this);
            class Delayed extends Master.DmrDial {
                Delayed(){m.super();}
                long clock=Master.now(),confirmedAt;
                int step;
                boolean partialWake;
                long time(){return clock;}
                int receive(byte[] data,long until)throws java.io.IOException{
                    if(buffered!=0)return super.receive(data,until);
                    try{
                        if(sleep&&step==(removing?5:4)){
                            if(!partialWake){
                                partialWake=true;
                                simulatedTime+=3200;
                                return 0;
                            }
                            assert until-clock==1800:"remaining switch wait "+(until-clock);
                            assert !m.reserve():"PTT during retune";
                        }
                        switch(step++){
                            case 0:recv(0);send(2,new byte[4]);break;
                            case 1:recv(3);send(0,new byte[0]);break;
                            case 2:send(0x901,recv(0x901));break;
                            case 3:
                                expectOnline();confirmedAt=m.lastAck;
                                check(m.tune(3100));return super.receive(data,until);
                            case 4:
                                if(removing){
                                    if(sleep)simulatedTime+=4999;
                                    send(0x901,recv(0x901));break;
                                }
                                // Fall through for a delayed subscribe reply.
                            case 5:
                                int type=removing?0x902:0x901;
                                byte[] group=recv(type);
                                for(int i=0;i<ahead;i++)send(type,group);
                                if(terminal!=0)send(terminal,new byte[0]);
                                Thread.sleep(15);
                                int result=delivered?super.receive(data,until):0;
                                if(delivered)check(result>0);
                                if(sleep)simulatedTime+=1800;
                                else clock+=5000;
                                return result;
                            default:throw new AssertionError("switch waited past expiry");
                        }
                    }catch(Exception e){throw new AssertionError(e);}
                    return super.receive(data,until);
                }
            }
            Delayed dial=new Delayed();
            m.runDmr(dial);
            String reason=notices.poll();
            boolean closed=terminal!=0&&ahead-(delivered?1:0)<8;
            assert reason!=null&&(closed?reason.endsWith("code "+Integer.toHexString(terminal)):
                "Switch unconfirmed".equals(reason)):removing+" "+terminal+" "+ahead+" "+reason;
            assert RouteChange.retryable(reason)!=closed&&notices.isEmpty();
            assert !m.connected&&!m.enabled()&&m.tg==91&&m.lastAck==dial.confirmedAt&&m.socket==null;
            recv(1);
        }
    }
    // Force a reply between the empty queue check and the timeout decision.
    // The network deadline itself never moves. Late ACKs must not progress login.
    private void boundary(int phase,String reply)throws Exception{
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=hb.socket=local;s.setSoTimeout(1200);
            Master m=new Master("N0ABC",bm?1234567:hb.id,"127.0.0.1",s.getLocalPort(),
                net.group(91),"fixture".getBytes(),this);
            class Boundary extends Master.DmrDial {
                Boundary(){m.super();}
                long clock=Master.now();
                int step;
                boolean injected;
                byte[] group;
                long time(){return clock;}
                void acknowledge(int n)throws Exception{
                    if(bm)send(n==0?2:n==1?0:0x901,n==0?new byte[4]:n==1?new byte[0]:group);
                    else hb.ack(n==0?123:hb.id);
                }
                int receive(byte[] data,long until)throws java.io.IOException{
                    if(buffered!=0)return super.receive(data,until);
                    int n=step++;
                    if(n>phase)throw new AssertionError("login deadline extended");
                    try{
                        if(bm)group=recv(n==0?0:n==1?3:0x901);
                        else hb.read(n==0?"RPTL":n==1?"RPTK":"RPTC",n==0?8:n==1?40:302);
                        if(n==phase&&reply.equals("crossed")){
                            injected=true;
                            acknowledge(n);
                            if(bm)send(1,new byte[0]);else hb.send("MSTNAK".getBytes());
                            return super.receive(data,until);
                        }
                        if(n==phase){clock+=16000;return 0;}
                        acknowledge(n);
                        return super.receive(data,until);
                    }catch(Exception e){throw new AssertionError(e);}
                }
                boolean queuedSession(byte[] data)throws java.io.IOException{
                    if(injected&&reply.equals("closed"))throw new SocketException("path lost after late reply");
                    boolean queued=super.queuedSession(data);
                    if(!queued&&!injected){
                        injected=true;
                        try{
                            if(reply.equals("cancel"))m.disconnect();
                            else if(!reply.equals("silent")){
                                if(reply.equals("noise")){
                                    if(bm)send(0x777,new byte[0]);else hb.send("MSTPONG".getBytes());
                                }else if(!reply.equals("refusal"))acknowledge(phase);
                                if(reply.equals("both")||reply.equals("moved")||reply.equals("refusal")||reply.equals("noise")){
                                    if(bm)send(1,new byte[0]);else hb.send("MSTNAK".getBytes());
                                }
                            }
                        }catch(Exception e){throw new AssertionError(e);}
                    }
                    return queued;
                }
            }
            Boundary dial=new Boundary();
            if(reply.equals("moved"))m.setupPath=()->dial.injected?null:"wifi";
            if(reply.equals("crossed"))m.setupPath=()->{
                if(!dial.injected)return "wifi";
                dial.clock+=16000;
                return null;
            };
            m.runDmr(dial);
            String reason=notices.poll();
            String label=net+" phase "+phase+" "+reply+" "+reason;
            assert dial.injected&&dial.step==phase+1&&!m.connected&&notices.isEmpty()&&m.socket==null:label;
            if(reply.equals("cancel"))assert reason==null:label;
            else if(reply.equals("silent")){
                assert reason!=null&&RouteChange.retryable(reason)==(phase==0||bm&&phase==2):label;
            }else{
                assert reason!=null&&reason.contains(reply.equals("ack")||reply.equals("closed")?"expired":
                    bm&&phase<2?"closed":"declined"):label;
                assert !RouteChange.retryable(reason):label;
            }
            for(byte b:m.key)assert b==0;
            local.setSoTimeout(10);
            try{local.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("extra login action "+label);}
            catch(SocketTimeoutException expected){}
        }
    }
    // A reply can already be in the selector or still in the socket queue
    // when the login deadline passes. Neither ordering may hide a refusal.
    private void expiredLogin(int phase,boolean delivered,int ahead,boolean refusal)throws Exception{
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=hb.socket=local;s.setSoTimeout(1200);
            Master m=new Master("N0ABC",bm?1234567:hb.id,"127.0.0.1",s.getLocalPort(),
                net.group(91),"fixture".getBytes(),this);
            class Late extends Master.DmrDial {
                Late(){m.super();}
                long clock=Master.now();
                int step;
                boolean pending;
                int emptyReads;
                int receiveReply(byte[] data,long until)throws java.io.IOException{
                    int count=super.receive(data,until);
                    pending=count==0;
                    if(pending&&++emptyReads>4)throw new AssertionError(net+" empty reads at step "+step);
                    return count;
                }
                long time(){return clock;}
                int receive(byte[] data,long until)throws java.io.IOException{
                    if(buffered!=0)return super.receive(data,until);
                    // A wake without a datagram leaves the same peer reply
                    // outstanding. Never wait for a second request here.
                    if(pending)return receiveReply(data,until);
                    int n=step++;
                    if(n>phase)throw new AssertionError("extra login wait");
                    try{
                        byte[] payload=null;
                        if(bm)payload=recv(n==0?0:n==1?3:0x901);
                        else hb.read(n==0?"RPTL":n==1?"RPTK":"RPTC",n==0?8:n==1?40:302);
                        int wake=-1;
                        if(n!=phase&&simulatedTime!=0){
                            m.wakeReceiver();
                            wake=super.receive(data,until);
                            assert wake==0;
                        }
                        for(int i=0;i<(n==phase?ahead:1);i++){
                            if(bm)send(n==0?2:n==1?0:0x901,n==0?new byte[4]:n==1?new byte[0]:payload);
                            else hb.ack(n==0?123:hb.id);
                        }
                        if(n!=phase){
                            if(simulatedTime!=0)simulatedTime+=9000;
                            if(wake==0){pending=true;return 0;}
                            return receiveReply(data,until);
                        }
                        if(refusal){
                            if(bm)send(1,new byte[0]);else hb.send("MSTNAK".getBytes());
                        }
                        Thread.sleep(15);
                        int count=0;
                        if(delivered){
                            do{count=receiveReply(data,until);}while(pending);
                        }
                        if(simulatedTime!=0)simulatedTime+=16000;
                        else clock+=16000;
                        return count;
                    }catch(Exception e){
                        throw new AssertionError(net+" phase="+phase+" step="+n+" delivered="+delivered+
                            " ahead="+ahead+" refusal="+refusal+" empty="+emptyReads,e);
                    }
                }
            }
            m.runDmr(new Late());
            String reason=notices.poll();
            boolean denied=refusal&&ahead-(delivered?1:0)<8;
            assert reason!=null&&reason.contains(denied?(bm&&phase<2?"closed":"declined"):"expired"):
                net+" phase "+phase+" delivered="+delivered+" ahead="+ahead+" refusal="+refusal+" "+reason;
            assert !RouteChange.retryable(reason)&&notices.isEmpty()&&!m.connected&&m.socket==null;
            for(byte b:m.key)assert b==0;
            local.setSoTimeout(12);
            try{local.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("late login action");}
            catch(SocketTimeoutException expected){}
        }
    }
    // Drive only the monotonic clock. All login and subscription frames
    // still traverse the real connected UDP socket on loopback.
    private void subscribe(String scenario)throws Exception{
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=local;s.setSoTimeout(1000);
            Master m=new Master("N0ABC",1234567,"127.0.0.1",s.getLocalPort(),91,"fixture".getBytes(),this);
            class Loss extends Master.DmrDial {
                Loss(){m.super();}
                long clock=Master.now();
                int step;
                byte[] group;
                long time(){return clock;}
                int receive(byte[] data,long until)throws java.io.IOException{
                    if(buffered!=0)return super.receive(data,until);
                    if(m.connected){m.disconnect();return 0;}
                    assert !m.enabled()&&!m.reserve();
                    try{
                        switch(step++){
                            case 0:recv(0);send(2,new byte[4]);break;
                            case 1:recv(3);send(0,new byte[0]);break;
                            case 2:
                                group=recv(0x901);
                                assert until-started==3000:"first retry "+(until-started);
                                clock=started+(scenario.equals("stall")?10000:3000);
                                if(scenario.equals("queued")||scenario.equals("declined")){
                                    if(scenario.equals("queued"))send(0x901,group);else send(1,new byte[0]);
                                    Thread.sleep(15);
                                }
                                if(scenario.equals("cancel"))m.disconnect();
                                return 0;
                            case 3:
                                assert Arrays.equals(recv(0x901),group);
                                if(scenario.equals("stall")){
                                    assert until-started==16000;
                                    send(0x901,group);break;
                                }
                                assert until-started==9000;
                                clock=until;return 0;
                            case 4:
                                assert Arrays.equals(recv(0x901),group);
                                assert until-started==16000;
                                if(scenario.equals("silent")){clock=until;return 0;}
                                send(0x901,group);break;
                            default:throw new AssertionError("unexpected wait");
                        }
                        return super.receive(data,until);
                    }catch(Exception e){throw new AssertionError(e);}
                }
            }
            m.runDmr(new Loss());
            String result=notices.poll();
            switch(scenario){
                case "cancel":assert result==null;break;
                case "declined":assert result!=null&&result.contains("declined");break;
                case "silent":assert "Group subscription timed out".equals(result);break;
                default:assert "online".equals(result);recv(1);
            }
            assert notices.isEmpty()&&!m.connected&&m.socket==null;
            s.setSoTimeout(30);
            try{s.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("extra frame");}
            catch(SocketTimeoutException expected){}
        }
    }
    // Simulate timer wakes without sleeping. Exercise both actual UDP
    // sockets, including a delayed reply addressed to the retired port.
    private void silentHello(String scenario)throws Exception{
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            hb.socket=local;local.setSoTimeout(1200);
            Master m=new Master("N0ABC",hb.id,"127.0.0.1",local.getLocalPort(),
                net.group(91),"fixture".getBytes(),this);
            String label=net+" "+scenario;
            class Clock extends Master.DmrDial {
                Clock(){m.super();}
                long clock=Master.now();
                int reads;
                SocketAddress first;
                long time(){return clock;}
                int receive(byte[] data,long deadline)throws java.io.IOException{
                    if(buffered>0)return super.receive(data,deadline);
                    try{
                        if(++reads==1){
                            hb.read("RPTL",8);first=hb.peer;
                            assert deadline==started+5000:label+" first wait "+(deadline-started);
                            clock=deadline;
                            // Delayed traffic from an earlier session is not
                            // a response to this identification request.
                            if(scenario.equals("early")){
                                pong();
                                int n=super.receive(data,deadline+1000);
                                assert n==11;
                                return n;
                            }
                            if(scenario.equals("traffic")||scenario.equals("queued")||scenario.equals("reject")){
                                pong();hb.frame(91,1,16);
                            }
                            if(scenario.equals("crowded")){
                                for(int i=0;i<8;i++)pong();
                                hb.send("MSTNAK".getBytes());
                            }
                            if(scenario.equals("cancel"))m.disconnect();
                            if(scenario.equals("reject"))hb.send("MSTNAK".getBytes());
                            if(scenario.equals("queued"))hb.ack(123);
                            if(scenario.equals("late"))clock=started+16000;
                            return 0;
                        }
                        if(scenario.equals("crowded")){
                            assert reads==2&&deadline==started+16000:label;
                            return super.receive(data,deadline);
                        }
                        if(reads==2&&!scenario.equals("queued")){
                            assert deadline==started+16000:label+" deadline changed";
                            hb.read("RPTL",8);
                            assert !hb.peer.equals(first):label+" reused port";
                            if(scenario.equals("silence")){clock=deadline;return 0;}
                            byte[] stale="MSTNAK".getBytes();
                            local.send(new DatagramPacket(stale,stale.length,first));
                            hb.ack(456);
                        }else if(reads==(scenario.equals("queued")?2:3)){
                            hb.read("RPTK",40);hb.ack(hb.id);
                        }else if(reads==(scenario.equals("queued")?3:4)){
                            hb.read("RPTC",302);hb.ack(hb.id);
                        }else if(reads==(scenario.equals("queued")?4:5)){
                            hb.confirmLogin();
                        }else{
                            assert m.connected&&"online".equals(notices.poll()):label;
                            m.disconnect();return 0;
                        }
                        return super.receive(data,deadline);
                    }catch(Exception failure){throw new AssertionError(label+" read "+reads,failure);}
                }
            }
            Clock dial=new Clock();
            m.runDmr(dial);
            if(scenario.equals("reject")||scenario.equals("crowded"))assert notices.remove().contains("declined"):label;
            if(scenario.equals("silence")||scenario.equals("late"))
                assert notices.remove().contains("did not answer"):label;
            if(scenario.equals("queued")||scenario.equals("recover")||scenario.equals("early")||scenario.equals("traffic"))hb.read("RPTCL",9);
            assert notices.isEmpty()&&!m.connected&&m.socket==null:label;
            for(byte b:m.key)assert b==0;
            local.setSoTimeout(30);
            try{local.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("extra packet "+label);}
            catch(SocketTimeoutException expected){}
        }
    }
    // The proof and configuration use identical acknowledgments. A
    // delayed duplicate is insufficient evidence for enabling the mic.
    private void confirmation(String scenario)throws Exception{
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=hb.socket=local;s.setSoTimeout(1200);
            Master m=new Master("N0ABC",hb.id,"127.0.0.1",local.getLocalPort(),
                net.group(91),"fixture".getBytes(),this);
            String label=net+" "+scenario;
            class Clock extends Master.DmrDial {
                Clock(){m.super();}
                long clock=Master.now();
                int step;
                long time(){return clock;}
                int receive(byte[] data,long until)throws java.io.IOException{
                    if(buffered>0)return super.receive(data,until);
                    try{
                        if(step<6)assert !m.connected&&!m.enabled()&&notices.isEmpty():label+" premature online";
                        switch(step++){
                            case 0:hb.read("RPTL",8);hb.ack(123);break;
                            case 1:hb.read("RPTK",40);hb.ack(hb.id);break;
                            case 2:
                                hb.read("RPTC",302);
                                if(scenario.equals("lost")){
                                    assert until==clock+5000;
                                    clock=until;return 0;
                                }
                                hb.ack(hb.id);break;
                            case 3:
                                ping();
                                if(scenario.equals("refused")){hb.send("MSTNAK".getBytes());break;}
                                hb.ack(hb.id);break;
                            case 4:
                                hb.send(ByteBuffer.allocate(11).put("MSTPONG".getBytes()).putInt(hb.id+1).array());
                                break;
                            case 5:
                                if(scenario.equals("retry")){
                                    assert until==clock+5000;
                                    clock=until;return 0;
                                }
                                pong();
                                if(scenario.equals("late"))clock=started+16000;
                                break;
                            case 6:
                                if(scenario.equals("retry")){
                                    assert !m.connected&&notices.isEmpty();
                                    ping();pong();break;
                                }
                                // fall through
                            case 7:
                                assert m.connected&&"online".equals(notices.poll()):label;
                                // A retry and its predecessor have indistinguishable replies.
                                String rtt=m.dmrPingText();
                                assert scenario.equals("retry")?rtt.equals("Waiting for reply"):rtt.endsWith(" ms"):label+" "+rtt;
                                m.disconnect();return 0;
                            default:throw new AssertionError(label);
                        }
                        return super.receive(data,until);
                    }catch(Exception e){throw new AssertionError(label+" step "+step,e);}
                }
            }
            Clock dial=new Clock();
            m.runDmr(dial);
            if(scenario.equals("late"))assert notices.remove().contains("expired"):label;
            else if(scenario.equals("refused"))assert notices.remove().contains("declined"):label;
            else hb.read("RPTCL",9);
            assert notices.isEmpty()&&!m.connected&&m.socket==null:label;
            for(byte b:m.key)assert b==0;
        }
    }
    public static void main(String[] args)throws Exception{
        if(args.length==0||args[0].equals("receipt")){
            for(String scenario:new String[]{"onlineDelay","pongDelay","queueDelay"})
                for(Destination.Network network:Destination.Network.values())
                    new DmrHeartbeatTest(network).queuedSession(scenario);
            System.out.println("PASS five DMR networks preserve PTT expiry across delayed login callbacks and pong processing");
            if(args.length!=0)return;
        }
        if(args.length==0||args[0].equals("confirm")){
            for(Destination.Network network:Destination.Network.values())if(network!=Destination.Network.BM)
                for(String scenario:new String[]{"duplicate","lost","refused","retry","late"})
                    new DmrHeartbeatTest(network).confirmation(scenario);
            System.out.println("PASS 20 Homebrew readiness checks, duplicate ACK, lost config ACK, retry, refusal and late PONG");
            if(args.length!=0)return;
        }
        if(args.length==0||args[0].equals("hello")){
            for(Destination.Network network:Destination.Network.values())if(network!=Destination.Network.BM)
                for(String scenario:new String[]{"recover","early","traffic","silence","late","reject","queued","crowded","cancel"})
                    new DmrHeartbeatTest(network).silentHello(scenario);
            System.out.println("PASS 36 Homebrew hello checks, old voice and pong, stale port, fixed deadline, refusal, crowded queue, queued ACK and cancel");
            if(args.length!=0)return;
        }
        if(args.length==0||args[0].equals("boundary")){
            for(Destination.Network network:Destination.Network.values())
                for(int phase=0;phase<3;phase++)
                    for(String reply:new String[]{"refusal","ack","both","noise","closed","cancel","silent","moved"})
                        new DmrHeartbeatTest(network).boundary(phase,reply);
            // Homebrew's third ACK is only a probe hint, not a login advance.
            for(Destination.Network network:Destination.Network.values())
                for(int phase=0;phase<(network==Destination.Network.BM?3:2);phase++)
                    new DmrHeartbeatTest(network).boundary(phase,"crossed");
            System.out.println("PASS 131 DMR final login reads, displaced route, late refusal, expired ACK, cancellation and silence");
            if(args.length!=0)return;
        }
        if(args.length==0||args[0].equals("subscribe")){
            for(String scenario:new String[]{"loss","queued","declined","silent","stall","cancel"})
                new DmrHeartbeatTest(Destination.Network.BM).subscribe(scenario);
            System.out.println("PASS BrandMeister subscription loss, queued reply, refusal, silence, stall and cancellation");
            if(args.length!=0)return;
        }
        if(args.length==0||args[0].equals("expiry")){
            for(Destination.Network network:Destination.Network.values())
                for(int phase:new int[]{2,1,0})for(boolean delivered:new boolean[]{false,true}){
                    DmrHeartbeatTest fixture=new DmrHeartbeatTest(network);
                    fixture.expiredLogin(phase,delivered,1,false);
                    fixture.expiredLogin(phase,delivered,delivered?8:7,true);
                    fixture.expiredLogin(phase,delivered,delivered?9:8,true);
                    fixture.simulatedTime=8000000;
                    fixture.expiredLogin(phase,delivered,1,false);
                    fixture.expiredLogin(phase,delivered,1,true);
                }
            System.out.println("PASS 150 DMR expired login replies including sleep, refusal precedence and bounded queue across five masters");
            if(args.length!=0)return;
        }
        if(args.length==0||args[0].equals("queued")){
            for(boolean sleep:new boolean[]{false,true})for(boolean removing:new boolean[]{false,true}){
                for(int type:new int[]{1,8,0x200,0x929}){
                    new DmrHeartbeatTest(Destination.Network.BM).switchDeadline(removing,type,7,false,sleep);
                    new DmrHeartbeatTest(Destination.Network.BM).switchDeadline(removing,type,1,true,sleep);
                }
                new DmrHeartbeatTest(Destination.Network.BM).switchDeadline(removing,1,8,false,sleep);
                new DmrHeartbeatTest(Destination.Network.BM).switchDeadline(removing,0,1,false,sleep);
            }
            System.out.println("PASS 40 BrandMeister switch deadlines including sleep, queued close, redirect, refusal, late ACK and drain limit");
            for(Destination.Network network:Destination.Network.values())
                for(String scenario:new String[]{"voice","voiceClose","voiceRepeat","voiceLimit","voiceStale","voiceSilent","voiceWrong","pong","close","early","noise","sleep","sleepClose","backlog"})
                    new DmrHeartbeatTest(network).queuedSession(scenario);
            for(Destination.Network network:Destination.Network.values())if(network!=Destination.Network.BM)
                new DmrHeartbeatTest(network).queuedSession("loginBacklog");
            System.out.println("PASS 35 queued DMR voice cases including rollover, close, stale or missing pong, wrong group and drain bounds");
            System.out.println("PASS four Homebrew networks reject pre-login pongs beyond the drain limit");
            System.out.println("PASS five DMR masters, stale pongs after sleep and full queue, fresh PTT recovery, queued close and bounded noise");
            if(args.length!=0)return;
        }
        if(args.length==0||args[0].equals("stalled")){
            for(Destination.Network network:Destination.Network.values())
                for(int step=0;step<3;step++)for(boolean refusal:new boolean[]{false,true})
                    new DmrHeartbeatTest(network).stalled(step,refusal);
            System.out.println("PASS 30 DMR stalled UDP replies, all login phases, explicit refusal and no late actions");
            for(Destination.Network network:Destination.Network.values())
                for(boolean alternate:new boolean[]{true,false})for(boolean challenge:new boolean[]{true,false})
                    {
                        new DmrHeartbeatTest(network).queued(alternate,challenge,false,1);
                        if(!alternate&&network==Destination.Network.BM)
                            new DmrHeartbeatTest(network).queued(false,challenge,false,8);
                        new DmrHeartbeatTest(network).queued(alternate,challenge,true,1);
                    }
            for(boolean crowded:new boolean[]{false,true})for(boolean sleep:new boolean[]{false,true})
                new DmrHeartbeatTest(Destination.Network.BM).repeatHello(crowded,sleep);
            System.out.println("PASS BrandMeister repeated identification after silence, full queue and suspend during retry");
            System.out.println("PASS 42 DMR queued and boundary challenges and refusals before alternate, timeout or hello retry");
            if(args.length!=0)return;
        }
        boolean silent=args.length==1&&args[0].equals("silent");
        if(!silent){
            for(int i=0;i<3;i++)new DmrHeartbeatTest(Destination.Network.BM).duplicateChallenge(i);
            System.out.println("PASS BrandMeister duplicated login across group switches, single proof, refusal and changed challenge");
            if(args.length==1&&args[0].equals("duplicate"))return;
        }
        List<FutureTask<Void>> tasks=new ArrayList<>();
        for(Destination.Network network:Destination.Network.values()){
            FutureTask<Void> task=new FutureTask<>(()->{new DmrHeartbeatTest(network).exercise(silent);return null;});
            tasks.add(task);new Thread(task).start();
        }
        for(FutureTask<Void> task:tasks)task.get(silent?40:24,TimeUnit.SECONDS);
        if(silent)System.out.println("PASS five DMR networks, late duplicate, three missed probes and retryable 16-second expiry");
        else System.out.println("PASS five DMR networks, unrequested and duplicate pongs, confirmed versus local retune and next probe");
    }
}
