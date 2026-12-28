package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;
import static local.relay.voice.IaxFrame.*;

class IaxLinkTest implements Master.Listener {
    java.util.function.BooleanSupplier guard;
    public java.util.function.BooleanSupplier radioPlaybackGuard(){return guard;}
    final int destination=Destination.iaxCode("12345");
    final Master master;
    final boolean locked;
    boolean online,expectFailure;
    String problem;
    int ends,packets;
    IaxLinkTest(boolean locked){
        this.locked=locked;
        IaxNode node=new IaxNode(destination,"node.example.org:4570","fixture","12345","iaxrpt");
        master=new Master("N0ABC",node,new byte[]{1},this);
        assert master.port==4570&&master.target().equals("IAX 12345")&&master.interval()==20&&master.burst()==320;
        assert !master.tune(91)&&!master.reserve();
    }
    public void online(){assert Thread.holdsLock(master)&&master.connected;online=true;}
    public void failed(String s){if(!expectFailure)throw new AssertionError(s);problem=s;}
    public boolean listenOnly(){return locked;}
    public void audio(int id,byte[] data){
        assert Thread.holdsLock(master)&&id==0;
        if(data==null){ends++;return;}
        short[] pcm=IaxLink.unpack(data);
        assert pcm.length==160;
        for(int i=0;i<160;i++)assert pcm[i]==(packets==0||i<20?32124:0);
        packets++;
    }
    final class Wire extends DatagramSocket {
        int local,step,keys,voice,releases,hangups;
        int terminal;
        boolean failFinalAck;
        Wire()throws Exception{super((SocketAddress)null);}
        @Override public void connect(SocketAddress address){assert ((InetSocketAddress)address).getAddress().isLoopbackAddress();}
        public boolean isConnected(){return true;}
        public void setSoTimeout(int n){}
        public void send(DatagramPacket p)throws IOException{
            assert !isBound()&&p.getAddress()==null&&Thread.holdsLock(master);
            IaxFrame frame=IaxFrame.parse(p.getData(),p.getLength());
            if(frame.command(NEW))local=frame.source;
            if(failFinalAck&&frame.command(ACK)&&frame.in==5)throw new IOException("final ACK lost");
            if(frame.type==CONTROL&&frame.code==KEY)keys++;
            if(frame.type==CONTROL&&frame.code==UNKEY)releases++;
            if(frame.type==VOICE)voice++;
            if(frame.command(HANGUP))hangups++;
        }
        public void receive(DatagramPacket p)throws IOException{
            assert !Thread.holdsLock(master)&&!isBound();
            byte[] b;
            switch(step++){
                case 0:
                    assert local>0;
                    b=full(43,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());break;
                case 1:b=full(43,local,2,1,1,CONTROL,ANSWER,EMPTY);break;
                case 2:
                    assert online&&!master.unlockGroup(91,60,false);
                    assert master.unlockGroup(destination,60,false)!=locked;
                    assert master.reserve()!=locked;
                    b=full(43,local,3,2,1,CONTROL,KEY,EMPTY);break;
                case 3:
                    assert !master.canStart();
                    master.releaseGroup();
                    byte[] first=new byte[80];Arrays.fill(first,(byte)128);
                    b=full(43,local,4,3,1,VOICE,4,first);break;
                case 4:
                    assert packets==0;
                    byte[] next=new byte[100];Arrays.fill(next,(byte)128);b=mini(43,14,next);break;
                case 5:
                    assert packets==1&&!master.reserve();
                    if(terminal==1)b=full(43,local,28,4,1,IAX,HANGUP,EMPTY);
                    else if(terminal==2)b=full(43,local,28,4,1,TEXT,0,"!!DISCONNECT!!".getBytes("US-ASCII"));
                    else if(terminal==3)b=full(43,local,28,4,1,IAX,INVAL,EMPTY);
                    else b=full(43,local,28,4,1,CONTROL,UNKEY,EMPTY);
                    break;
                case 6:
                    assert packets==2&&ends==1&&!master.reserve();
                    master.occupiedUntil=0;
                    assert master.reserve()!=locked;
                    if(!locked){
                        Press gate=new Press(master,()->true,60);
                        assert gate.put(IaxLink.pack(new short[160]));
                        master.writeTail(new byte[320]);master.endCall();master.releaseGroup();
                        assert master.reserve();
                    }
                    master.disconnect();assert !master.canStart();return;
                default:throw new AssertionError();
            }
            System.arraycopy(b,0,p.getData(),0,b.length);p.setLength(b.length);
        }
    }
    void exercise()throws Exception{
        try(Wire wire=new Wire()){
            master.iax.peer.run(new TestPeer(wire));
            assert wire.keys==(locked?0:1)&&wire.releases==wire.keys&&wire.voice==2*wire.keys;
            assert wire.hangups==1&&!master.connected&&!master.enabled();
        }
    }
    static void fallback()throws Exception{
        InetAddress a=InetAddress.getByName("127.0.0.1"),b=InetAddress.getByName("127.0.0.2");
        for(int step=0;step<13;step++){
            final int mode=step;
            IaxLinkTest t=new IaxLinkTest(true);
            t.expectFailure=true;
            IaxLink link=t.master.iax;
            // Inject protocol outcomes at the exchange boundary. An IOException
            // from the transport itself is always a datagram failure.
            class Outcome extends RuntimeException {Outcome(String reason){super(reason);}}
            link.run(()->new DatagramSocket((SocketAddress)null),s->{
                try{link.peer.run(new ReflectorPeer(){
                    int local,reads;
                    public void send(byte[] data)throws IOException{
                        IaxFrame f=IaxFrame.parse(data,data.length);
                        if(f.command(NEW))local=f.source;
                        if(mode==10&&f.command(ACK))throw new PortUnreachableException();
                        assert f.type!=VOICE&&f.type!=CONTROL;
                    }
                    public int readFor(byte[] data,long wait)throws IOException{
                        if(mode==0||mode==12&&reads>0)throw new PortUnreachableException();
                        if(mode==6||mode==7&&reads>0)throw new Outcome("IAX node did not answer");
                        if(mode==1||mode==5||reads++>0)throw new Outcome("IAX acknowledgment timed out");
                        if(mode==2)throw new Outcome("IAX authentication failed");
                        byte[] response=mode>=11?full(43,local,1,0,1,IAX,AUTHREQ,
                            new Elements().number(14,2,2).text(15,"fixture").bytes()):mode>=8?full(43,local,1,0,1,CONTROL,mode==9?CONGESTION:BUSY,EMPTY):mode==3?full(43,local,1,0,1,IAX,REJECT,EMPTY):
                            full(43,local,1,0,1,IAX,CALLTOKEN,new Elements().text(54,"fixture").bytes());
                        System.arraycopy(response,0,data,0,response.length);
                        return response.length;
                    }
                });}catch(Outcome result){throw new IOException(result.getMessage());}
            },host->mode==5?new InetAddress[]{a,a}:new InetAddress[]{a,a,b});
            assert t.problem!=null&&!t.online&&!t.master.enabled();
            assert link.canAdvance()==(mode<2||mode==5||mode==6):mode+" "+t.problem;
            if(mode>=6)assert RouteChange.retryable(t.problem)==(mode==6):t.problem;
            if(mode==4||mode>=8)assert link.peer.responded();
            if(mode>=11||mode==4)assert t.problem.equals(mode==12?"IAX setup interrupted":"IAX setup timed out")&&!RouteChange.retryable(t.problem):t.problem;
            else if(mode>=8)assert t.problem.equals(mode==9?"IAX congestion • try later":"IAX node busy"):t.problem;
            t.master.disconnect();
            assert !link.canAdvance();
        }
        AslRoute.History h=new AslRoute.History();
        InetSocketAddress primary=h.choose(List.of(a,b),List.of(4569),false);
        assert !h.hasAlternative();
        h.tried(primary);assert h.hasAlternative();
        AslRoute.History next=new AslRoute.History();
        next.inherit(h);next.requireNew();
        try{next.choose(List.of(a),List.of(4569),false);throw new AssertionError();}
        catch(IOException expected){assert !next.hasAlternative();}
        assert next.choose(List.of(b,a),List.of(4569),false).getAddress().equals(b);
        InetAddress c=InetAddress.getByName("127.0.0.3"),d=InetAddress.getByName("127.0.0.4");
        List<InetAddress> all=List.of(a,b,c,d);
        AslRoute.History automatic=new AslRoute.History();
        automatic.inherit(h);
        automatic.tried(automatic.choose(all,List.of(4569),false));
        assert !automatic.hasAlternative();
        next.tried(next.choose(all,List.of(4569),false));
        assert next.hasAlternative();
        AslRoute.History last=new AslRoute.History();
        last.inherit(next);last.requireNew();
        last.tried(last.choose(all,List.of(4569),false));
        assert !last.hasAlternative();
        System.out.println("PASS manual cascade only for unanswered IAX, stop after challenge, refusal, cancellation or exhausted addresses");
    }
    static IaxLink allStar(IaxLinkTest t,boolean node,InetAddress a,InetAddress b){
        return allStar(t,node,a,b,step->{});
    }
    static IaxLink allStar(IaxLinkTest t,boolean node,InetAddress a,InetAddress b,java.util.function.Consumer<String> stage){
        class Access implements NodeLease.Registry,AslRoute.Access {
            public String number(){return "54321";}
            public int register(String station,java.util.function.BooleanSupplier running){stage.accept("register");return 120;}
            public InetSocketAddress resolve(String n,java.util.function.BooleanSupplier running){throw new AssertionError();}
            public AslRoute open(String station,String n,java.util.function.BooleanSupplier running){throw new AssertionError();}
            public InetSocketAddress resolve(String n,java.util.function.BooleanSupplier running,AslRoute.History history)throws IOException{
                stage.accept("lookup");
                return history.choose(Arrays.asList(a,b),Collections.singletonList(4569),true);
            }
            public AslRoute open(String station,String n,java.util.function.BooleanSupplier running,AslRoute.History history)throws IOException{
                InetSocketAddress target=resolve(n,running,history);
                byte[] token=new byte[64];Arrays.fill(token,(byte)'a');
                return new AslRoute(target.getAddress(),target.getPort(),token);
            }
        }
        Access access=new Access();
        IaxNode route=node?new IaxNode(Destination.nodeCode("12345"),(NodeLease.Registry)access):
            new IaxNode(Destination.aslCode("12345"),(AslRoute.Access)access);
        return new Master("N0ABC",route,null,t).iax;
    }
    static void answeredEnd()throws Exception{
        String[] reasons={"","IAX call ended","IAX node disconnected","IAX call no longer exists"};
        for(int trial=1;trial<=4;trial++){
            int i=trial==4?2:trial;
            IaxLinkTest t=new IaxLinkTest(true),replacement=new IaxLinkTest(true);
            t.expectFailure=replacement.expectFailure=true;
            IaxLink link=t.master.iax,next=replacement.master.iax;
            next.recoverFrom(t.master);
            try(Wire wire=t.new Wire()){
                wire.terminal=i;wire.failFinalAck=trial==4;
                link.run(()->wire,s->link.peer.run(new TestPeer(s)),host->new InetAddress[]{InetAddress.getLoopbackAddress()});
            }
            assert reasons[i].equals(t.problem):t.problem;
            assert t.online&&t.packets==2&&t.ends==1&&!t.master.connected;
            next.run(()->{throw new AssertionError("queued reconnect opened socket");},s->{throw new AssertionError();});
            assert t.problem.equals(replacement.problem);
            // Even if a caller requests inheritance, never carry an end
            // across a different station, destination, endpoint or listen lock.
            for(int changed=0;changed<5;changed++){
                IaxLinkTest other=new IaxLinkTest(changed!=0);
                IaxNode node=new IaxNode(changed==1?Destination.iaxCode("12346"):other.destination,
                    changed==2?"other.example.org:4570":changed==3?"node.example.org:4569":"node.example.org:4570",
                    "fixture","12345","iaxrpt");
                Master fresh=new Master(changed==4?"N1ABC":"N0ABC",node,new byte[]{1},other);
                fresh.iax.recoverFrom(t.master);
                assert fresh.iax.peer.endReason()==null:changed;
                fresh.disconnect();
            }
            IaxLinkTest manual=new IaxLinkTest(true);
            assert manual.master.iax.peer.endReason()==null;
            manual.exercise();
        }
        System.out.println("PASS IAX answered remote ends flush partial audio once, stop pending recovery and allow manual reconnect");
    }
    static void queuedTerminal()throws Exception{
        InetAddress a=InetAddress.getByName("192.0.2.1"),b=InetAddress.getByName("192.0.2.2");
        int count=0;
        final int textEnd=-2;
        for(int kind=0;kind<3;kind++)for(int command:new int[]{REJECT,HANGUP,BUSY,CONGESTION,CONTROL_HANGUP,textEnd})
        for(boolean early:new boolean[]{true,false})for(boolean failAck:new boolean[]{true,false}){
            IaxLinkTest t=new IaxLinkTest(true){
                public void online(){online=true;}
            },u=new IaxLinkTest(true),v=new IaxLinkTest(true);
            IaxLink link=kind==0?t.master.iax:allStar(t,kind==1,a,b);
            IaxLink skipped=kind==0?u.master.iax:allStar(u,kind==1,a,b);
            IaxLink next=kind==0?v.master.iax:allStar(v,kind==1,a,b);
            v.expectFailure=true;
            if(early)skipped.recoverFrom(link.owner);
            link.run(()->new DatagramSocket((SocketAddress)null){
                @Override public void connect(SocketAddress target){}
            },s->link.peer.run(new ReflectorPeer(){
                int local,step;
                public void send(byte[] data)throws IOException{
                    IaxFrame f=IaxFrame.parse(data,data.length);
                    if(f.command(NEW)){local=f.source;return;}
                    if(command==textEnd&&(f.type==TEXT||f.command(ACK)&&f.in<3))return;
                    assert f.command(ACK);
                    if(command==textEnd)assert "IAX node disconnected".equals(link.peer.endReason());
                    // Network change after processing the response but
                    // before the old worker can publish its failure.
                    link.owner.disconnect();
                    if(!early)skipped.recoverFrom(link.owner);
                    next.recoverFrom(skipped.owner);
                    skipped.owner.disconnect();
                    if(failAck)throw new SocketException("no path");
                }
                public int readFor(byte[] bytes,long timeout){
                    int type=command==REJECT||command==HANGUP?IAX:CONTROL;
                    byte[] response;
                    if(command!=textEnd)response=full(43,local,1,0,1,type,command,EMPTY);
                    else switch(step++){
                        case 0:response=full(43,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());break;
                        case 1:response=full(43,local,2,1,1,CONTROL,ANSWER,EMPTY);break;
                        case 2:response=full(43,local,3,2,1,TEXT,0,
                            "!!DISCONNECT!!".getBytes(java.nio.charset.StandardCharsets.US_ASCII));break;
                        default:throw new AssertionError("missed node disconnect");
                    }
                    System.arraycopy(response,0,bytes,0,response.length);
                    return response.length;
                }
            }),host->new InetAddress[]{a,b});
            assert link.owner.cancelled&&!link.canAdvance()&&t.problem==null;
            next.run(()->{throw new AssertionError("redial after "+command);},s->{throw new AssertionError();});
            assert v.problem!=null&&!RouteChange.retryable(v.problem)&&!next.canAdvance();
            if(command==textEnd)assert "IAX node disconnected".equals(v.problem);
            assert !v.online&&!next.owner.connected&&!next.owner.enabled();
            next.owner.disconnect();count++;
        }
        System.out.println("PASS "+count+" queued Direct, Node and AppAuth handoffs stop on terminal replies even if the last ACK fails");
    }
    // The receive worker can lose its path sending a reply while the
    // remote's decision is already queued behind the request.
    static void replyLoss()throws Exception{
        InetAddress a=InetAddress.getByName("192.0.2.1"),b=InetAddress.getByName("192.0.2.2");
        int cases=0;
        for(int kind=0;kind<3;kind++)for(int phase:new int[]{0,1,2})
        for(int noise:new int[]{0,7,8})for(boolean ackFails:new boolean[]{false,true}){
            IaxLinkTest t=new IaxLinkTest(false){public void online(){online=true;}};
            t.expectFailure=true;
            IaxLink link=kind==0?t.master.iax:allStar(t,kind==1,a,b);
            class Wire implements ReflectorPeer {
                int local,step,reads,hangups,ends;
                boolean lost;
                public void send(byte[] data)throws IOException{
                    IaxFrame f=IaxFrame.parse(data,data.length);
                    if(f.command(NEW)){local=f.source;return;}
                    if(lost){
                        if(f.command(HANGUP)){hangups++;return;}
                        assert f.command(ACK)&&link.peer.endReason()!=null;
                        ends++;
                        if(ackFails)throw new IOException("final ACK lost");
                        return;
                    }
                    if((phase==0&&f.command(ACK))||(phase==1&&f.command(ACK)&&f.in==3)
                        ||(phase==2&&f.command(PONG))){
                        lost=true;
                        throw new IOException("reply lost");
                    }
                    assert f.command(ACK)||f.type==TEXT;
                }
                public int readFor(byte[] data,long wait){
                    byte[] packet;
                    switch(step++){
                        case 0:packet=full(43,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());break;
                        case 1:packet=full(43,local,2,1,1,CONTROL,ANSWER,EMPTY);break;
                        case 2:packet=full(43,local,3,2,1,IAX,PING,EMPTY);break;
                        default:throw new AssertionError("continued after failed reply");
                    }
                    System.arraycopy(packet,0,data,0,packet.length);return packet.length;
                }
                public int readNow(byte[] data){
                    if(!lost)return -1;
                    reads++;assert reads<=8&&!link.peer.ready();
                    byte[] end=full(reads<=noise?42:43,local,4,phase==0?1:3,1,IAX,HANGUP,EMPTY);
                    System.arraycopy(end,0,data,0,end.length);return end.length;
                }
            }
            Wire wire=new Wire();
            link.run(()->new DatagramSocket((SocketAddress)null){
                @Override public void connect(SocketAddress address){}
            },s->link.peer.run(wire),host->new InetAddress[]{a,b});
            assert wire.lost&&!link.canAdvance()&&!link.owner.connected&&!link.peer.ready();
            if(noise<8){
                assert "IAX call ended".equals(link.peer.endReason()):kind+" "+phase+" "+t.problem;
                assert link.peer.endReason().equals(t.problem)&&!RouteChange.retryable(t.problem);
                assert wire.ends==1&&wire.hangups==0;
            }else{
                assert link.peer.endReason()==null&&wire.ends==0&&wire.hangups==1;
                assert RouteChange.retryable(t.problem)==t.online:t.problem;
            }
            link.owner.disconnect();cases++;
        }
        System.out.println("PASS "+cases+" IAX reply failures with queued hangup, failed final ACK and bounded drain");
    }
    static void queuedSetupFailure()throws Exception{
        InetAddress a=InetAddress.getByName("192.0.2.1"),b=InetAddress.getByName("192.0.2.2");
        for(int kind=0;kind<3;kind++)for(int command:new int[]{REJECT,AUTHREQ,CALLTOKEN})
        for(int noise:new int[]{0,7,8}){
            IaxLinkTest t=new IaxLinkTest(true);t.expectFailure=true;
            IaxLink link=kind==0?t.master.iax:allStar(t,kind==1,a,b);
            link.run(()->new DatagramSocket((SocketAddress)null){
                @Override public void connect(SocketAddress address){}
            },s->link.peer.run(new ReflectorPeer(){
                int local,reads;
                public void send(byte[] bytes){
                    IaxFrame f=IaxFrame.parse(bytes,bytes.length);
                    if(local==0){assert f.command(NEW);local=f.source;}
                    else assert f.command(ACK)||f.command(HANGUP):"unexpected setup response";
                }
                public int readFor(byte[] bytes,long timeout)throws IOException{
                    throw new IOException("read failed");
                }
                public int readNow(byte[] bytes){
                    reads++;assert reads<=8;
                    if(reads<=noise&&reads%2==0)return 0;
                    byte[] f=full(43,reads<=noise?local%32767+1:local,1,0,1,IAX,command,
                        new Elements().text(54,"fixture").bytes());
                    System.arraycopy(f,0,bytes,0,f.length);return f.length;
                }
            }),host->new InetAddress[]{a,b});
            assert !t.online&&!link.owner.enabled();
            assert link.canAdvance()==(noise==8)&&RouteChange.retryable(t.problem)==(noise==8):t.problem;
            assert link.peer.responded()==(noise<8);
            if(command==REJECT&&noise<8)assert t.problem.contains("declined"):t.problem;
            link.owner.disconnect();
        }
        System.out.println("PASS 27 IAX setup failures with queued replies and bounded unrelated traffic");
    }
    static void setupTransport()throws Exception{
        InetAddress a=InetAddress.getByName("192.0.2.1"),b=InetAddress.getByName("192.0.2.2");
        int wrong=0;
        for(int kind=0;kind<3;kind++)for(boolean reply:new boolean[]{false,true})for(boolean writing:new boolean[]{false,true})
        for(IOException fault:new IOException[]{new SocketException("path lost"),new IOException("Network output busy"),
                new java.nio.channels.ClosedChannelException(),new InterruptedIOException()}){

            IaxLinkTest t=new IaxLinkTest(true);t.expectFailure=true;
            IaxLink link=kind==0?t.master.iax:allStar(t,kind==1,a,b);
            link.run(()->new DatagramSocket((SocketAddress)null){
                @Override public void connect(SocketAddress address){assert ((InetSocketAddress)address).getAddress().equals(a);}
            },s->link.peer.run(new ReflectorPeer(){
                int local,reads;
                public void send(byte[] bytes)throws IOException{
                    IaxFrame frame=IaxFrame.parse(bytes,bytes.length);
                    assert frame.type==IAX;
                    if(frame.command(NEW)){
                        local=frame.source;
                        if(writing&&(!reply||reads>0))throw fault;
                    }
                }
                public int readFor(byte[] bytes,long timeout)throws IOException{
                    if(reply&&reads++==0){
                        byte[] token=full(43,local,1,0,1,IAX,CALLTOKEN,new Elements().text(54,"fixture").bytes());
                        System.arraycopy(token,0,bytes,0,token.length);
                        return token.length;
                    }
                    if(writing)throw new AssertionError("missed write");
                    throw fault;
                }
            }),host->new InetAddress[]{a,b});
            boolean advance=!reply&&(fault instanceof SocketException||fault.getClass()==IOException.class);
            assert link.peer.responded()==reply&&!t.online&&!link.owner.enabled();
            if(t.problem==null||link.canAdvance()!=advance||RouteChange.retryable(t.problem)!=advance){
                wrong++;
                System.err.println("reply="+reply+" write="+writing+" "+fault.getClass().getSimpleName()+
                    " reason="+t.problem+" advance="+link.canAdvance());
            }
            link.owner.disconnect();
        }
        assert wrong==0:wrong;
        System.out.println("PASS 48 IAX Direct, Node and AppAuth cases, first datagram failure, pre-reply read error, cancelled channels and pinned token exchange");
    }
    static void literalFailure()throws Exception{
        for(String endpoint:new String[]{"127.0.0.1:4570","[::1]:4570"}){
            IaxLinkTest listener=new IaxLinkTest(true);
            listener.expectFailure=true;
            IaxNode node=new IaxNode(listener.destination,endpoint,"fixture","12345","iaxrpt");
            Master master=new Master("N0ABC",node,new byte[]{1},listener);
            master.iax.run(()->new DatagramSocket((SocketAddress)null),socket->{
                assert socket.getInetAddress().isLoopbackAddress();
                throw new PortUnreachableException();
            });
            assert listener.problem!=null&&!master.iax.canAdvance()&&!master.enabled();
        }
        System.out.println("PASS IAX literal IPv4 and IPv6 failures do not schedule address refresh");
    }
    static void stopInsideNetworkQuery()throws Exception{
        InetAddress a=InetAddress.getByName("192.0.2.1"),b=InetAddress.getByName("192.0.2.2");
        int cases=0;
        for(int mode=0;mode<3;mode++)for(boolean interrupt:new boolean[]{false,true}){
            List<String> expected=mode==1?List.of("lookup","register","connect"):List.of("lookup","connect");
            for(int stop=0;stop<=expected.size();stop++){
                IaxLinkTest t=new IaxLinkTest(true);
                t.expectFailure=interrupt;
                List<String> stages=new ArrayList<>();
                IaxLink link=mode==0?t.master.iax:allStar(t,mode==1,a,b,stages::add);
                int at=stop;
                int[] queries={0};
                link.currentNetwork=()->{
                    if(queries[0]++==at){
                        if(interrupt)Thread.currentThread().interrupt();
                        else link.owner.disconnect();
                    }
                    return "wifi";
                };
                DatagramSocket wire=new DatagramSocket((SocketAddress)null){
                    public void connect(SocketAddress address){stages.add("connect");}
                };
                try{
                    link.run(()->wire,socket->{throw new AssertionError("login after stop");},
                        host->{stages.add("lookup");return new InetAddress[]{a,b};});
                }finally{boolean interrupted=Thread.interrupted();assert interrupted==interrupt;}
                assert stages.equals(expected.subList(0,stop)):"mode="+mode+" stop="+stop+" stages="+stages;
                assert queries[0]==stop+1&&wire.isClosed()&&!link.canAdvance()&&!t.online;
                assert interrupt?"IAX setup interrupted".equals(t.problem):t.problem==null;
                cases++;
            }
        }
        System.out.println("PASS "+cases+" IAX Direct, Node and WT stops inside network query before lookup, registration, UDP and login");
    }
    static void allStarHandoff()throws Exception{
        InetAddress a=InetAddress.getByName("192.0.2.1"),b=InetAddress.getByName("192.0.2.2");
        for(boolean node:new boolean[]{true,false})for(Object replacement:new Object[]{"lte",null})
        for(String change:new String[]{"lookup","register","connect","stable"}){
            if(!node&&change.equals("register"))continue;
            Object[] current={"wifi"};
            List<String> stages=new ArrayList<>();
            java.util.function.Consumer<String> stage=name->{
                stages.add(name);
                if(change.equals(name))current[0]=replacement;
            };
            IaxLinkTest t=new IaxLinkTest(true);
            t.expectFailure=true;
            IaxLink link=allStar(t,node,a,b,stage);
            link.currentNetwork=()->current[0]==null?null:new String(current[0].toString());
            DatagramSocket wire=new DatagramSocket((SocketAddress)null){
                public void connect(SocketAddress address){stage.accept("connect");}
            };
            link.run(()->wire,s->{
                assert change.equals("stable"):"stale AllStarLink login after "+change;
                stage.accept("login");
                link.owner.disconnect();
            });
            assert wire.isClosed():stages;
            // NodeLease.close interrupts its worker without blocking the UI.
            // Socket closure is immediate, executor termination is asynchronous.
            long start=System.nanoTime();
            while(link.nodeRefreshPending()&&System.nanoTime()-start<1_000_000_000L)Thread.sleep(1);
            assert !link.nodeRefreshPending():"lease still active after "+stages+" replacement="+replacement;
            if(change.equals("stable")){
                assert stages.contains("login")&&t.problem==null;
            }else{
                assert stages.get(stages.size()-1).equals(change):stages;
                assert "AllStarLink network unavailable".equals(t.problem)&&RouteChange.retryable(t.problem):t.problem;
                assert !link.canAdvance();
            }
        }
        System.out.println("PASS AllStarLink Node and WT route changes during lookup, registration and UDP setup");
    }
    static void directHandoff()throws Exception{
        InetAddress local=InetAddress.getByName("127.0.0.1");
        for(Object replacement:new Object[]{"lte",null})for(boolean duringDns:new boolean[]{true,false}){
            Object[] current={"wifi"};
            IaxLinkTest t=new IaxLinkTest(true);
            t.expectFailure=true;
            IaxLink link=t.master.iax;
            link.currentNetwork=()->current[0];
            DatagramSocket wire=new DatagramSocket((SocketAddress)null){
                public void connect(SocketAddress address){
                    assert !duringDns;
                    current[0]=replacement;
                }
            };
            link.run(()->wire,s->{throw new AssertionError("login on stale route");},host->{
                if(duringDns)current[0]=replacement;
                return new InetAddress[]{local};
            });
            assert wire.isClosed()&&!link.canAdvance()&&!t.online;
            assert "IAX node unavailable".equals(t.problem)&&RouteChange.retryable(t.problem);
            IaxLinkTest next=new IaxLinkTest(true);
            next.master.recoverFrom(t.master);
            next.master.iax.currentNetwork=()->new String("lte");
            next.master.iax.run(()->new DatagramSocket((SocketAddress)null),socket->{
                assert socket.getInetAddress().equals(local);
                synchronized(next.master){next.master.iax.online(IaxCodec.ULAW);}
                next.master.disconnect();
            },host->{
                assert next.master.refreshDns();
                return new InetAddress[]{local};
            });
            assert next.online&&!next.master.enabled();
        }
        System.out.println("PASS IAX Direct route switch or loss during DNS and UDP connect, fresh recovery without stale login");
    }
    static void localFailures()throws Exception{
        InetAddress v6=InetAddress.getByName("::1"),v4=InetAddress.getByName("127.0.0.1");
        for(int i=0;i<6;i++){
            final int mode=i;
            IaxLinkTest t=new IaxLinkTest(true);
            t.expectFailure=true;
            IaxLink link=t.master.iax;
            DatagramSocket wire=new DatagramSocket((SocketAddress)null){
                @Override public void connect(SocketAddress address)throws SocketException{
                    assert ((InetSocketAddress)address).getAddress().equals(v6);
                    if(mode==1)throw new java.nio.channels.UnsupportedAddressTypeException();
                    if(mode==2)close();
                    if(mode==3)throw new SecurityException();
                    if(mode==4)return;
                    throw new SocketException("fixture");
                }
            };
            link.run(()->wire,s->{
                assert mode==4;
                throw new SocketException("after connect");
            },host->mode==5?new InetAddress[]{v6}:new InetAddress[]{v6,v4});
            assert wire.isClosed()&&t.problem!=null&&!t.online;
            assert link.canAdvance()==(mode<2||mode==5):mode;
            if(!link.canAdvance())continue;
            IaxLinkTest next=new IaxLinkTest(true);
            next.master.iax.recoverFrom(t.master);
            next.master.iax.history.requireNew();
            next.master.iax.run(()->new DatagramSocket((SocketAddress)null),socket->{
                assert socket.getInetAddress().equals(v4);
                synchronized(next.master){next.master.iax.online(IaxCodec.ULAW);}
                next.master.disconnect();
            },host->new InetAddress[]{v6,v4});
            assert next.online&&!next.master.enabled();
        }
        System.out.println("PASS local IAX IPv6 connect failure to IPv4, closed socket, permission, exchange and single-host refresh");
    }
    static void dualStack()throws Exception{
        InetAddress[] v4=new InetAddress[4],v6=new InetAddress[4];
        for(int i=0;i<4;i++){
            v4[i]=InetAddress.getByName("192.0.2."+(i+1));
            v6[i]=InetAddress.getByName("2001:db8::"+(i+1));
        }
        for(boolean firstV6:new boolean[]{true,false})for(boolean manual:new boolean[]{true,false}){
            InetAddress[] first=firstV6?v6:v4,other=firstV6?v4:v6;
            Master prior=null;
            for(int step=0;step<3;step++){
                IaxLinkTest t=new IaxLinkTest(true);t.expectFailure=true;
                IaxLink link=t.master.iax;
                link.recoverFrom(prior);
                if(step!=0&&manual)link.history.requireNew();
                int n=step;
                InetAddress expected=step==0?first[0]:step==1?other[1]:first[2];
                // Every lookup retires old addresses. Never contact an
                // endpoint from the previous answer, even on a retry.
                link.run(()->new DatagramSocket((SocketAddress)null){
                    public void connect(SocketAddress address)throws SocketException{
                        InetSocketAddress dest=(InetSocketAddress)address;
                        assert dest.getPort()==4570&&expected.equals(dest.getAddress()):n+" "+dest;
                        throw new NoRouteToHostException();
                    }
                },s->{throw new AssertionError();},h->new InetAddress[]{
                    first[n],first[n],first[2],first[3],other[n],other[3]});
                assert t.problem!=null&&link.canAdvance()==(step<2&&(manual||step==0));
                prior=t.master;
            }
        }
        System.out.println("PASS IAX Direct IPv4 and IPv6 retry balance with DNS changes, duplicates and a three-route budget");
    }
    static void answeredRoute()throws Exception{
        InetAddress a=InetAddress.getByName("192.0.2.1"),b=InetAddress.getByName("192.0.2.2");
        InetAddress c=InetAddress.getByName("192.0.2.3");
        for(int mode=0;mode<3;mode++){
            Master previous=null;
            List<InetAddress> selected=new ArrayList<>();
            for(int step=0;step<5;step++){
                IaxLinkTest t=new IaxLinkTest(true){
                    public void online(){online=true;}
                };
                IaxLink link=mode==0?t.master.iax:allStar(t,mode==1,a,b);
                if(previous!=null)link.owner.recoverFrom(previous);
                if(step==1)link.advanceFrom(previous.iax);
                if(step>0)assert link.history.freshLookup();
                boolean answered=step==1||step==3;
                link.run(()->new DatagramSocket((SocketAddress)null){
                    public void connect(SocketAddress dest){selected.add(((InetSocketAddress)dest).getAddress());}
                },socket->{
                    if(answered)synchronized(link.owner){link.online(IaxCodec.ULAW);}
                    link.owner.disconnect();
                },host->new InetAddress[]{a,a,b});
                assert t.online==answered&&!link.owner.enabled();
                if(step==1){
                    for(boolean changedPort:new boolean[]{true,false}){
                        AslRoute.History moved=new AslRoute.History();
                        moved.inherit(link.history);
                        int port=mode==0?4570:4569;
                        List<Integer> ports=changedPort?Arrays.asList(4580,port):Collections.singletonList(port);
                        InetSocketAddress picked=moved.choose(Arrays.asList(c,changedPort?b:a),ports,mode!=0);
                        assert picked.getAddress().equals(c)&&picked.getPort()==ports.get(0):picked;
                    }
                }
                previous=link.owner;
            }
            assert selected.equals(Arrays.asList(a,b,b,a,a)):mode+" "+selected;
        }
        System.out.println("PASS IAX Direct, Node and AppAuth recovery prefers confirmed address once, respects removal and port priority");
    }
    static void addresses()throws Exception{
        InetAddress a=InetAddress.getByName("127.0.0.1"),b=InetAddress.getByName("127.0.0.2");
        List<InetAddress> selected=new ArrayList<>();
        Master previous=null;
        for(int i=0;i<4;i++){
            IaxLinkTest test=new IaxLinkTest(i!=3);
            Master current=test.master;
            current.iax.recoverFrom(previous);
            boolean answer=i==1;
            current.iax.run(()->new DatagramSocket((SocketAddress)null),socket->{
                assert socket.getPort()==4570;
                selected.add(socket.getInetAddress());
                if(answer)synchronized(current){current.iax.online(IaxCodec.ULAW);}
                current.disconnect();
            },host->{
                assert host.equals("node.example.org");
                return new InetAddress[]{a,a,b};
            });
            assert !current.connected&&!current.enabled()&&test.online==answer;
            previous=current;
        }
        assert selected.equals(List.of(a,b,b,a)):selected;
        IaxLinkTest cancelled=new IaxLinkTest(true);
        cancelled.master.iax.run(()->new DatagramSocket((SocketAddress)null),s->{throw new AssertionError();},
            host->{cancelled.master.disconnect();return new InetAddress[]{a};});
        System.out.println("PASS IAX Direct alternate address, successful login reset, listen mode isolation and cancellation during DNS");
    }
    static void dropped(int mode)throws Exception{dropped(mode,-1,false);}
    static void dropped(int mode,int before,boolean wakeOnly)throws Exception{
        dropped(mode,before,wakeOnly,false);
    }
    static void readFailures()throws Exception{
        for(int mode=5;mode<=12;mode++)for(int before:new int[]{0,1,7,8})
            dropped(mode,before,false,true);
        dropped(13,0,false,true);
        dropped(14,0,false,true);
        System.out.println("PASS 32 IAX read failures, matching departure, unrelated calls and bounded drain");
    }
    static void dropped(int mode,int before,boolean wakeOnly,boolean readLoss)throws Exception{
        // No UDP payload leaves the process. Hold the network thread at a
        // simulated selector while a different thread keys or releases.
        IaxLinkTest t=new IaxLinkTest(false);
        t.expectFailure=true;
        IaxLink link=t.master.iax;
        java.util.concurrent.CountDownLatch waiting=new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Semaphore wakes=new java.util.concurrent.Semaphore(0);
        ReflectorPeer wire=new ReflectorPeer(){
            int local,step,reads;
            boolean failed;
            public int readNow(byte[] bytes)throws IOException{
                if(before<0)return -1;
                reads++;assert failed&&reads<=8;
                assert mode<13:"read after interruption or socket closure";
                assert !link.peer.ready():"PTT available while checking a failed route";
                if(reads>before)return reads==before+1?terminal(bytes):-1;
                if(reads%2==0)return 0;
                byte[] unrelated=full(42,local,3,2,1,IAX,HANGUP,EMPTY);
                System.arraycopy(unrelated,0,bytes,0,unrelated.length);
                return unrelated.length;
            }
            int terminal(byte[] bytes)throws IOException{
                boolean text=mode==6||mode>=8;
                String message=mode==8?"!!DISCONNECT!!extra":"!!DISCONNECT!!\0";
                byte[] terminal=full(mode==9?42:43,mode==10?local%32767+1:local,3,
                    mode==11?1:mode==12?3:2,1,text?TEXT:IAX,text?0:mode==7?INVAL:HANGUP,
                    text?message.getBytes("US-ASCII"):EMPTY);
                System.arraycopy(terminal,0,bytes,0,terminal.length);
                return terminal.length;
            }
            public void wake(){wakes.release();}
            public void send(byte[] data)throws IOException{
                IaxFrame f=IaxFrame.parse(data,data.length);
                if(f.command(NEW))local=f.source;
                if(failed&&before>=0){
                    assert f.command(ACK)||f.command(HANGUP)||f.type==CONTROL&&f.code==UNKEY;
                    if(f.command(ACK))throw new IOException("final ACK failed");
                }
                if((mode==0||mode>=5)&&f.type==CONTROL&&f.code==KEY||mode==1&&f.type==VOICE||
                   mode==2&&f.type==CONTROL&&f.code==UNKEY||mode==3&&(data[0]&128)==0){
                    failed=true;
                    throw new IOException("Network output busy");
                }
            }
            public int readFor(byte[] bytes,long wait)throws IOException{
                if(step>=2){
                    if(mode==4||readLoss){
                        failed=true;
                        if(mode==13)throw new java.io.InterruptedIOException();
                        if(mode==14)throw new java.nio.channels.ClosedChannelException();
                        throw new IOException("transport read failed");
                    }
                    waiting.countDown();
                    try{
                        if(!wakes.tryAcquire(3,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("reader stranded");
                    }catch(InterruptedException e){throw new AssertionError(e);}
                    if(before>=0){
                        if(wakeOnly)return 0;
                        byte[] ping=full(43,local,3,2,1,IAX,PING,EMPTY);
                        System.arraycopy(ping,0,bytes,0,ping.length);
                        return ping.length;
                    }
                    if(mode>=5)return terminal(bytes);
                    return 0;
                }
                byte[] f=step++==0?full(43,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()):
                    full(43,local,2,1,1,CONTROL,ANSWER,EMPTY);
                System.arraycopy(f,0,bytes,0,f.length);return f.length;
            }
        };
        java.util.concurrent.FutureTask<Void> reader=new java.util.concurrent.FutureTask<>(()->{
            link.run(()->new DatagramSocket((SocketAddress)null),s->link.peer.run(wire),
                host->new InetAddress[]{InetAddress.getLoopbackAddress()});
            return null;
        });
        Thread thread=new Thread(reader);thread.setDaemon(true);thread.start();
        try{
            if(mode!=4&&!readLoss){
                assert waiting.await(1,java.util.concurrent.TimeUnit.SECONDS)&&link.peer.ready();
                synchronized(t.master){
                    try{
                        link.peer.write(new short[160]);
                        if(mode==2)link.peer.release();
                        if(mode==3)link.peer.write(new short[160]);
                        throw new AssertionError("fault missed "+mode);
                    }catch(IOException expected){
                        assert !link.peer.ready():"failed write left PTT available "+mode;
                    }
                }
            }
            reader.get(1,java.util.concurrent.TimeUnit.SECONDS);
            assert t.online&&!t.master.connected&&!t.master.enabled()&&!link.canAdvance();
            if(mode>=5&&mode<=7&&before<8){
                String reason=mode==5?"IAX call ended":mode==6?"IAX node disconnected":"IAX call no longer exists";
                assert reason.equals(t.problem)&&!RouteChange.retryable(t.problem):t.problem;
                assert reason.equals(link.peer.endReason());
            }
            else assert "IAX connection lost".equals(t.problem)&&RouteChange.retryable(t.problem):mode+" "+t.problem;
        }finally{t.master.disconnect();wakes.release();}
    }
    // Use the real nonblocking IAX socket. Stall the reader just after
    // the selector wakes so both datagrams precede failure handling.
    static void lostWithUdpEnd(boolean readLoss)throws Exception{
        InetAddress host=InetAddress.getLoopbackAddress();
        try(DatagramSocket node=new DatagramSocket(0,host);
            java.nio.channels.DatagramChannel channel=java.nio.channels.DatagramChannel.open()){
            channel.connect(node.getLocalSocketAddress());
            node.connect(channel.getLocalAddress());node.setSoTimeout(2000);
            try(SessionSocket socket=new SessionSocket(channel)){
                IaxLoopbackTest listener=new IaxLoopbackTest();
                IaxPeer peer=new IaxPeer(321,"N0ABC","radio","12345","iaxrpt",new byte[]{1},false,listener);
                var idle=new java.util.concurrent.CountDownLatch(1);
                var queued=new java.util.concurrent.CountDownLatch(1);
                ReflectorPeer wire=new ReflectorPeer(){
                    public void send(byte[] data)throws IOException{
                        if(IaxFrame.parse(data,data.length).type==CONTROL)throw new IOException("simulated key loss");
                        socket.send(data);
                    }
                    public void wake(){socket.wake();}
                    public int readNow(byte[] b)throws IOException{return socket.readNow(b);}
                    public int readFor(byte[] b,long wait)throws IOException{
                        if(!listener.online)return socket.readFor(b,wait);
                        idle.countDown();
                        int n=readLoss?0:socket.readFor(b,wait);
                        try{if(!queued.await(2,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError();}
                        catch(InterruptedException e){throw new AssertionError(e);}
                        if(readLoss)throw new PortUnreachableException();
                        return n;
                    }
                };
                var reader=new java.util.concurrent.FutureTask<String>(()->{
                    try{peer.run(wire);return "unexpected success";}
                    catch(IOException e){return e.getMessage();}
                });
                Thread thread=new Thread(reader);thread.setDaemon(true);thread.start();
                assert IaxLoopbackTest.read(node).command(NEW);
                IaxLoopbackTest.send(node,full(43,321,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()));
                assert IaxLoopbackTest.read(node).command(ACK);
                IaxLoopbackTest.send(node,full(43,321,2,1,1,CONTROL,ANSWER,EMPTY));
                assert IaxLoopbackTest.read(node).command(ACK);
                assert idle.await(2,java.util.concurrent.TimeUnit.SECONDS);
                if(!readLoss)try{peer.write(new short[160]);throw new AssertionError("key succeeded");}
                catch(IaxPeer.TransportFailure expected){assert !peer.ready();}
                IaxLoopbackTest.send(node,mini(43,20,new byte[160]));
                IaxLoopbackTest.send(node,full(43,321,3,2,1,IAX,HANGUP,EMPTY));
                queued.countDown();
                assert "IAX call ended".equals(reader.get(2,java.util.concurrent.TimeUnit.SECONDS));
                assert IaxLoopbackTest.read(node).command(ACK);
                assert listener.audio.isEmpty()&&listener.offline&&!peer.ready();
            }
        }
        System.out.println("PASS IAX UDP "+(readLoss?"read":"key")+" failure, queued mini discarded and remote hangup acknowledged");
    }
    private static Object field(Object value,String name)throws Exception{
        var member=value.getClass().getDeclaredField(name);
        member.setAccessible(true);
        return member.get(value);
    }
    static void retainedProbe(int mode,int gap,boolean setupSleep)throws Exception{
        long[] suspended={0};
        long[] elapsed={9000000};
        IaxLinkTest test=new IaxLinkTest(false){
            public long elapsedTimeMs(){return elapsed[0];}
            public long suspendedMs(){return suspended[0];}
            public void online(){online=true;}
        };
        InetAddress localHost=InetAddress.getLoopbackAddress();
        Master m=mode==0?test.master:allStar(test,mode==1,localHost,localHost).owner;
        if(mode==2){
            byte[] token=new byte[64];Arrays.fill(token,(byte)'a');m.iax.peer.appAuth("12345",token);
        }
        class Wire implements ReflectorPeer {
            int local,step,probes,next=1;
            public void send(byte[] data){
                IaxFrame f=parse(data,data.length);
                if(f.command(NEW))local=f.source;
                if(f.command(PING))probes++;
                if(f.command(PING)||f.type==TEXT)next=(f.out+1)&255;
                assert f.type!=VOICE&&!(f.type==CONTROL&&f.code==KEY);
            }
            public int readFor(byte[] buffer,long wait){
                byte[] frame;
                switch(step++){
                case 0:frame=full(43,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());break;
                case 1:
                    if(setupSleep&&mode!=2){suspended[0]+=1000;elapsed[0]+=1000;}
                    frame=full(43,local,2,1,1,CONTROL,ANSWER,EMPTY);break;
                case 2:
                    if(mode==1){frame=full(43,local,3,2,next,IAX,ACK,EMPTY);break;}
                    if(mode==2){
                        // WT can suspend during the rejection delay after ANSWER.
                        if(setupSleep)suspended[0]+=1000;
                        elapsed[0]+=wait;return 0;
                    }
                    // Direct has no registration negotiation or public rejection delay.
                    step++;
                case 3:
                    assert test.online&&m.unlockGroup(m.tg,60,false);
                    assert m.reserve()!=setupSleep:"setup PTT in mode "+mode+" sleep "+setupSleep;
                    m.releaseGroup();elapsed[0]+=wait;return 0;
                case 4:
                    assert probes==1:probes;
                    if(setupSleep){
                        assert !m.reserve();
                        elapsed[0]+=12;
                        step=7;
                        frame=full(43,local,4,2,next,IAX,ACK,EMPTY);break;
                    }
                    m.requireAckAfter(Long.MAX_VALUE);
                    elapsed[0]+=gap;m.requireAckAfter(elapsed[0]);
                    elapsed[0]+=12;
                    frame=full(43,local,4,2,next,IAX,ACK,EMPTY);break;
                case 5:
                    assert m.connected&&!m.freshAck()&&!m.reserve():"pre-return IAX probe granted PTT, mode "+mode+" gap "+gap;
                    elapsed[0]+=wait;return 0;
                case 6:
                    assert probes==2&&!m.reserve();
                    elapsed[0]+=12;frame=full(43,local,5,2,next,IAX,ACK,EMPTY);break;
                case 7:
                    assert m.freshAck()&&m.reserve()&&m.canStart();m.releaseGroup();m.disconnect();return 0;
                default:throw new AssertionError();
                }
                System.arraycopy(frame,0,buffer,0,frame.length);return frame.length;
            }
        }
        Wire wire=new Wire();m.iax.peer.run(wire);assert wire.step==8;
    }
    static void sleepDuringProbe(long age)throws Exception{
        long[] elapsed={9000000};
        IaxLinkTest test=new IaxLinkTest(false){
            public long elapsedTimeMs(){return elapsed[0];}
        };
        Master m=test.master;
        class Wire implements ReflectorPeer {
            int local,step,probes;
            public void send(byte[] data){
                IaxFrame f=parse(data,data.length);
                if(f.command(NEW))local=f.source;
                if(f.command(PING))probes++;
                assert f.type!=VOICE&&!(f.type==CONTROL&&f.code==KEY);
            }
            public int readFor(byte[] buffer,long wait){
                byte[] frame;
                switch(step++){
                case 0:frame=full(43,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());break;
                case 1:frame=full(43,local,2,1,1,CONTROL,ANSWER,EMPTY);break;
                case 2:
                    assert m.unlockGroup(test.destination,60,false);
                    elapsed[0]+=10000;
                    return 0;
                case 3:
                    assert probes==1;
                    elapsed[0]+=age;
                    assert !m.reserve();
                    frame=full(43,local,3,2,2,IAX,ACK,EMPTY);break;
                case 4:
                    if(age<=11000){
                        assert m.reserve()&&m.canStart();
                        elapsed[0]+=11000-age;
                        assert m.canStart();
                        elapsed[0]++;
                        assert !m.canStart():"delayed ACK extended the original permit by "+age;
                        m.releaseGroup();
                        assert !m.reserve();
                        m.disconnect();return 0;
                    }
                    assert !m.reserve():"PTT restored by "+age+" ms old probe";
                    assert probes==2;
                    elapsed[0]++;
                    frame=full(43,local,4,2,3,IAX,ACK,EMPTY);break;
                case 5:
                    assert m.reserve()&&m.canStart();
                    m.disconnect();return 0;
                default:throw new AssertionError();
                }
                System.arraycopy(frame,0,buffer,0,frame.length);
                return frame.length;
            }
        }
        Wire wire=new Wire();
        m.iax.peer.run(wire);
        assert !m.connected&&wire.step==(age<=11000?5:6);
    }
    static void sleepWhileReady(boolean expired)throws Exception{
        long[] elapsed={9000000};
        IaxLinkTest test=new IaxLinkTest(false){
            public long elapsedTimeMs(){return elapsed[0];}
        };
        Master m=test.master;
        class Link implements ReflectorPeer {
            int local,step,probes;
            public void send(byte[] data){
                IaxFrame f=parse(data,data.length);
                if(f.command(NEW))local=f.source;
                if(f.command(PING))probes++;
                assert f.type!=VOICE&&!(f.type==CONTROL&&f.code==KEY);
            }
            public int readFor(byte[] buffer,long wait){
                byte[] frame;
                switch(step++){
                case 0:frame=full(43,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());break;
                case 1:frame=full(43,local,2,1,1,CONTROL,ANSWER,EMPTY);break;
                case 2:
                    assert test.online&&m.unlockGroup(test.destination,60,false)&&m.reserve();
                    elapsed[0]+=11000;
                    assert m.canStart();
                    elapsed[0]++;
                    assert !m.canStart():"stale pre-sleep PTT reservation";
                    m.releaseGroup();
                    assert !m.reserve();
                    elapsed[0]+=expired?18999:5000;
                    assert !m.iax.peer.ready();
                    return 0;
                case 3:
                    assert !expired&&probes==1&&!m.reserve();
                    frame=full(43,local,3,2,1,IAX,ACK,EMPTY);break;
                case 4:
                    assert !m.reserve():"duplicate ACK restored PTT";
                    frame=full(43,local,4,2,2,IAX,ACK,EMPTY);break;
                case 5:
                    assert m.reserve()&&m.canStart();
                    m.disconnect();return 0;
                default:throw new AssertionError();
                }
                System.arraycopy(frame,0,buffer,0,frame.length);
                return frame.length;
            }
        }
        Link link=new Link();
        try{m.iax.peer.run(link);assert !expired&&link.step==6;}
        catch(IOException e){assert expired&&link.step==3&&"IAX connection timed out".equals(e.getMessage()):e;}
        assert !m.connected&&!m.canStart();
    }
    static void expiredSetup()throws Exception{
        IaxLinkTest t=new IaxLinkTest(true);
        Master dmr=new Master("N0ABC",1234567,"127.0.0.1",54006,91,new byte[]{1},t);
        Master echo=new Master("N0ABC",Destination.echoCode("123456"),new byte[]{1},t);
        Object call=field(t.master.iax.peer,"call");
        for(Master client:new Master[]{t.master,dmr,echo}){
            client.discardUnstarted();
            assert client.getState()==Thread.State.NEW&&client.cancelled&&client.stopRequested;
        }
        assert dmr.key[0]==0&&((byte[])field(echo.el,"profile"))[0]==0&&((byte[])field(call,"secret"))[0]==0;
        System.out.println("PASS expired DMR, EchoLink and IAX workers stay unstarted and clear temporary logins");
    }
    static void playbackHandoff(boolean interrupted)throws Exception{
        boolean[] valid={true};
        List<short[]> blocks=new ArrayList<>();
        IaxLinkTest t=new IaxLinkTest(true){
            public void audio(int id,byte[] data){
                if(data!=null)blocks.add(IaxLink.unpack(data));
            }
        };
        synchronized(t.master){
            t.guard=()->valid[0];
            short[] half=new short[80];
            Arrays.fill(half,(short)1234);
            t.master.iax.audio(half);
            valid[0]=!interrupted;
            t.guard=()->true;
            Arrays.fill(half,(short)5678);
            t.master.iax.audio(half);
            t.master.iax.audio(null);
        }
        assert blocks.size()==1;
        for(int i=0;i<160;i++)
            assert blocks.get(0)[i]==(i<80?(interrupted?5678:1234):(interrupted?0:5678));
    }
    static void partialExpiry(){
        for(int age:new int[]{1199,1200,1201,1500})for(boolean repair:new boolean[]{false,true})
        for(boolean unkey:new boolean[]{false,true}){
            long[] now={100};
            List<short[]> blocks=new ArrayList<>();
            List<byte[]> masks=new ArrayList<>();
            IaxLinkTest t=new IaxLinkTest(true){
                public long elapsedTimeMs(){return now[0];}
                public void mixedAudio(byte[] data,byte[] mask){masks.add(mask);audio(0,data);}
                public void audio(int id,byte[] data){if(data!=null)blocks.add(IaxLink.unpack(data));}
            };
            try{
                var link=t.master.iax;
                short[] half=new short[80];
                Arrays.fill(half,(short)1234);
                if(repair)link.conceal(half);else link.audio(half);
                now[0]+=age;
                if(unkey)link.audio(null);
                Arrays.fill(half,(short)5678);
                link.audio(half);
                link.audio(null);
                boolean keep=age<1200;
                assert blocks.size()==(keep&&unkey?2:1);
                assert blocks.get(0)[0]==(keep?1234:5678):"Old IAX fragment at "+age;
                assert blocks.get(0)[80]==(keep&&!unkey?5678:0);
                if(keep&&unkey)assert blocks.get(1)[0]==5678;
                assert masks.stream().anyMatch(mask->mask[0]!=0)==(keep&&repair);
            }finally{t.master.discardUnstarted();}
        }
        System.out.println("PASS IAX partial speech and repair expiry, unkey and fresh voice at 1199/1200/1201/1500 ms");
    }
    static class Timed extends IaxLinkTest {
        long now=10000;
        final List<String> blocks=new ArrayList<>();
        Timed(){super(true);}
        public void online(){online=true;}
        public long elapsedTimeMs(){return now;}
        public void audio(int id,byte[] data){assert data==null;ends++;}
        public void iaxAudio(byte[] pcm,byte[] repairs,int valid,boolean gap,long arrived){
            assert online;
            blocks.add(arrived+"/"+valid+(gap?"g":repairs!=null?"m":""));
        }
    }
    static void timing(boolean wt,boolean node)throws Exception{
        Timed t=new Timed();
        Master m=t.master;
        long voiceAt=t.now+(wt?1500:0);
        IaxPeer peer=new IaxPeer(99,"N0ABC",wt?"allstar-public":node?"radio":"fixture",
                "12345","iaxrpt",new byte[]{1},true,m.iax,()->t.now);
        if(wt)peer.appAuth("12345",IaxCallTest.ascii("a".repeat(64)));
        if(node)peer.registered("54321");
        peer.run(new ReflectorPeer(){
            int step;
            public void send(byte[] data){}
            public int readFor(byte[] dst,long wait){
                byte[] packet;
                switch(step++){
                    case 0:t.now=10010;packet=full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());break;
                    case 1:t.now=10020;packet=full(47,99,20,1,1,CONTROL,ANSWER,EMPTY);break;
                    case 2:t.now=voiceAt+40;packet=full(47,99,40,2,1,VOICE,4,new byte[160]);break;
                    case 3:t.now=voiceAt+60;packet=mini(47,80,new byte[160]);break;
                    case 4:t.now=voiceAt+75;packet=mini(47,60,new byte[160]);break;
                    case 5:if(wt){assert t.blocks.isEmpty();t.now=11620;return 0;}
                    default:
                        if(wt){
                            // Simulate a mini received just before admission but drained later.
                            peer.receiveAt(new short[160],false,11610);
                            t.now=11650;
                            peer.receiveAt(new short[160],false,11640);
                        }
                        m.cancelled=true;return 0;
                }
                System.arraycopy(packet,0,dst,0,packet.length);return packet.length;
            }
        });
        assert t.blocks.equals(wt?List.of("11620/160","11620/160","11620/160","11620/160","11640/160"):
                List.of("10040/160","10075/160","10060/160")):t.blocks;
    }
    static void partialTiming(){
        Timed t=new Timed();t.online=true;
        IaxLink link=t.master.iax;
        link.audioAt(new short[80],false,9990);
        link.audioAt(new short[80],false,8800);
        link.audioAt(new short[80],true,9980);
        link.audioAt(new short[160],true,8801);
        link.audioAt(new short[40],false,8801);
        t.now++;
        link.audioAt(new short[60],false,9999);
        link.audioAt(null,false,8800);
        assert t.ends==1&&t.blocks.equals(List.of("9980/160m","8801/160g","9999/60m")):t.blocks;
    }
    public static void main(String[] args)throws Exception{
        timing(false,false);timing(false,true);timing(true,false);partialTiming();
        System.out.println("PASS IAX Direct, Node and WT reordered timing, mixed repairs and expiry");
        partialExpiry();
        for(int mode=0;mode<3;mode++){
            for(int gap:new int[]{75,0})retainedProbe(mode,gap,false);
            retainedProbe(mode,0,true);
        }
        System.out.println("PASS IAX Direct, Node and WT setup suspend, fresh probe required");
        System.out.println("PASS IAX Direct, Node and WT retained path, delayed ACK, same tick and fresh probe");
        stopInsideNetworkQuery();allStarHandoff();directHandoff();
        if(args.length==1&&args[0].equals("retained"))return;
        playbackHandoff(false);playbackHandoff(true);
        for(long age:new long[]{8000,9999,10000,10999,11000,11001,12000,14999,15000})sleepDuringProbe(age);
        System.out.println("PASS IAX PTT reservation across delayed ACK boundary and fresh probe recovery");
        sleepWhileReady(false);sleepWhileReady(true);
        System.out.println("PASS IAX sleep during PTT reservation, duplicate ACK, fresh probe recovery and expiry");
        expiredSetup();
        List<Integer> tags=new ArrayList<>();
        List<byte[]> masks=new ArrayList<>();
        IaxLinkTest padding=new IaxLinkTest(true){
            public void mixedAudio(byte[] pcm,byte[] repairs){
                assert pcm.length==320&&repairs.length==20;
                masks.add(repairs);tags.add(Master.Listener.PCM_MIXED);
            }
            public void audio(int id,byte[] data){audio(id,data,0);}
            public void audio(int id,byte[] data,int tag){
                assert data.length==320;tags.add(tag);
            }
        };
        padding.master.iax.audio(new short[160]);
        padding.master.iax.conceal(new short[320]);
        padding.master.iax.audio(new short[80]);
        padding.master.iax.conceal(new short[320]);
        padding.master.iax.audio(new short[80]);
        int gap=Master.Listener.PCM_GAP;
        int mixed=Master.Listener.PCM_MIXED;
        assert tags.equals(Arrays.asList(0,gap,gap,mixed,gap,mixed)):tags;
        for(int i=0;i<20;i++){
            assert masks.get(0)[i]==(i<10?0:-1);
            assert masks.get(1)[i]==(i<10?-1:0);
        }
        padding.master.iax.audio(new short[13]);
        padding.master.iax.conceal(new short[40]);
        padding.master.iax.audio(new short[3]);
        padding.master.iax.conceal(new short[104]);
        for(int i=0;i<160;i++)assert ((masks.get(2)[i>>>3]&(1<<(i&7)))!=0)==(i>=13&&i<53||i>=56);
        padding.master.iax.conceal(new short[40]);
        padding.master.iax.offline();
        padding.master.iax.audio(new short[160]);
        assert tags.get(tags.size()-1)==0&&masks.size()==3;
        System.out.println("PASS IAX full and split repairs, disjoint holes and disconnect reset");
        replyLoss();answeredRoute();answeredEnd();queuedTerminal();queuedSetupFailure();setupTransport();lostWithUdpEnd(false);lostWithUdpEnd(true);readFailures();
        for(int i=0;i<=12;i++)dropped(i);
        for(boolean wake:new boolean[]{true,false}){
            for(int i=5;i<=12;i++)dropped(i,7,wake);
            dropped(5,8,wake);
        }
        System.out.println("PASS IAX queued terminal after write failure, selector wake, intervening PING, failed final ACK and bounded noise");
        System.out.println("PASS IAX key, full voice, release, mini and read failures retire the call and allow bounded recovery");
        System.out.println("PASS IAX remote disconnect and INVAL outrank concurrent write loss, wrong call, stale, future and malformed text excluded");
        if(args.length>0&&args[0].equals("setup"))return;
        dualStack();fallback();literalFailure();localFailures();addresses();
        for(String n:new String[]{"1","12345","9999999"}){
            int code=Destination.iaxCode(n);
            assert Destination.favorite(code)&&!Destination.valid(code)&&!Destination.m17(code);
            assert QuickTune.parse(Destination.target(code))==code&&QuickTune.parse(n,QuickTune.Mode.IAX)==code;
            assert QuickTune.retryMode(code)==QuickTune.Mode.IAX&&QuickTune.parse(n)!=code;
            assert new FavoriteDraft(code,"").initial==10;
            assert new IaxNode(code,"example.org","user",n,"").port==4569;
        }
        for(String s:new String[]{"0","01","-1","10000000","node.example","IAX 3:4"})assert QuickTune.parse(s,QuickTune.Mode.IAX)==0;
        for(String s:new String[]{"http://example.org","example.org:65536","x@y.z","host:0","host:4569:10"}){
            try{new IaxNode(-10000001,s,"fixture","1","");throw new AssertionError();}catch(IllegalArgumentException expected){}
        }
        new IaxLinkTest(true).exercise();new IaxLinkTest(false).exercise();
        System.out.println("PASS IAX Direct node validation, favorite identity, busy collision, partial PCM, manual press, listen lock and hangup");
    }
}
