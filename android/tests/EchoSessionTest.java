package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import static local.relay.voice.EchoProxyTest.*;
import static local.relay.voice.EchoProxyFrameTest.*;

public class EchoSessionTest {
    static byte[] message(InputStream input,int type,InetAddress address)throws IOException{
        DataInputStream in=new DataInputStream(input);
        assert in.readUnsignedByte()==type;
        expect(in,address==null?new byte[4]:address.getAddress());
        int size=Integer.reverseBytes(in.readInt());
        assert size>0&&size<4096;
        byte[] data=new byte[size];in.readFully(data);return data;
    }
    static void directory(InputStream in,OutputStream out,int step)throws IOException{
        directory(in,out,step,ip("192.0.2.1"));
    }
    static void directory(InputStream in,OutputStream out,int step,InetAddress host)throws IOException{
        directory(in,out,step,host,EchoDirectoryTest.listing,()->{});
    }
    static void directory(InputStream in,OutputStream out,int step,InetAddress host,String listing,Runnable beforeReply)throws IOException{
        directory(in,out,step,host,listing,beforeReply,true);
    }
    static void directory(InputStream in,OutputStream out,int step,InetAddress host,String listing,Runnable beforeReply,boolean reply)throws IOException{
        expect(in,EchoProxyFrame.pack(1,host,new byte[0]));
        out.write(hex("04000000000400000000000000"));
        byte[] data=message(in,2,null);
        String text=new String(data,java.nio.charset.StandardCharsets.ISO_8859_1);
        if(step==1)assert text.equals("s");
        else assert text.startsWith("lN0ABC\u00ac\u00acx\r"+(step==0?"ONLINE":"OFF-V"));
        beforeReply.run();
        if(!reply)return;
        out.write(EchoProxyFrame.pack(2,null,ascii(step==1?listing:"OK")));
        expect(in,hex("030000000000000000"));
        out.write(hex("030000000000000000"));
    }
    static void serve(ServerSocket service)throws Exception{serve(service,null);}
    static void serve(ServerSocket service,byte[][] sent)throws Exception{
        try(Socket socket=service.accept()){
            socket.setSoTimeout(4000);
            InputStream in=socket.getInputStream();
            OutputStream out=socket.getOutputStream();
            out.write(ascii("12345678"));
            expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
            directory(in,out,0);directory(in,out,1);
            InetAddress station=ip("192.0.2.15");
            expect(in,EchoProxyFrame.pack(6,station,EchoControl.hello("N0ABC","Local")));
            out.write(EchoProxyFrame.pack(6,station,EchoPeerTest.hello));
            byte[] voice=message(in,5,station);
            assert EchoVoice.parse(voice,voice.length).sequence==0;
            if(sent==null)out.write(EchoProxyFrame.pack(5,station,voice));
            else{
                sent[0]=voice;
                for(int n=1;n<sent.length;n++)sent[n]=EchoPeerTest.voice(n);
                ByteArrayOutputStream burst=new ByteArrayOutputStream();
                for(int n:new int[]{0,3,1,3,2})burst.write(EchoProxyFrame.pack(5,station,sent[n]));
                out.write(burst.toByteArray());
            }
            out.write(EchoProxyFrame.pack(6,station,EchoPeerTest.bye));
            directory(in,out,2);
            assert in.read()==-1;
        }
    }
    static class Listener implements EchoSession.Listener{
        String events="";
        final List<short[]> received=new ArrayList<>();
        EchoSession session;
        EchoSession.ProxyHint hint;
        public boolean running(){return true;}
        public void route(boolean proxy){assert proxy;events+="P";}
        public void online(String call){
            assert call.equals("K1XYZ-R");events+="+";
            try{
                hint=session.confirmedProxy();
                assert session.localAddress().isLoopbackAddress();
                assert session.begin();
                short[] frame=new short[320];
                for(int i=0;i<frame.length;i++)frame[i]=(short)(9000*Math.sin(i*.1));
                session.microphone(frame);session.release();
            }catch(IOException e){throw new AssertionError(e);}
        }
        public void audio(short[] samples){
            int peak=0;for(short x:samples)peak=Math.max(peak,Math.abs((int)x));
            assert samples.length==640&&peak>500;events+="A";received.add(samples);
        }
        public void end(){events+="E";}
        public void offline(){events+="-";}
    }
    static void numericProxy()throws Exception{
        for(EchoRoute.Mode mode:new EchoRoute.Mode[]{EchoRoute.Mode.AUTO,EchoRoute.Mode.PROXY}){
            for(String bad:new String[]{"::1","[::1","[::1]x","[::1]:","[::1]:0","[::1]:65536",
                    "[::1]:1:2","[::1%1]","[host.invalid]","[127.0.0.1]","[::]","[ff02::1]",
                    "[fe80::1234]","[2001:::7]","[::ffff:c000:0201]"}){
                try(EchoAccount ignored=new EchoAccount(mode,bad,ascii("x"),ascii("example"))){
                    throw new AssertionError(bad);
                }catch(IllegalArgumentException expected){}
            }
            try(EchoAccount original=new EchoAccount(mode,"[2001:db8::1]",ascii("x"),ascii("example"));
                EchoAccount saved=EchoAccount.decode(original.encode());
                EchoAccount host=new EchoAccount(mode,"proxy.invalid:8300",ascii("x"),ascii("example"))){
                assert saved.mode==mode&&saved.trusted.getAddress() instanceof Inet6Address;
                assert saved.trusted.getPort()==8100&&saved.endpoint.equals(original.endpoint);
                assert host.trusted.isUnresolved()&&host.trusted.getPort()==8300;
            }
        }
        directFallback(3);
        fullCall(false,true);
        System.out.println("PASS EchoLink IPv6 proxy profiles, invalid endpoints and local IPv6 TCP login, GSM and logout");
    }
    static void fullCall(boolean fallback,boolean ipv6)throws Exception{
        try(ServerSocket server=new ServerSocket(0,1,InetAddress.getByName(ipv6?"::1":"127.0.0.1"))){
            server.setSoTimeout(4000);
            byte[][] sent=new byte[4][];
            FutureTask<Void> task=new FutureTask<>(()->{serve(server,sent);return null;});
            new Thread(task).start();
            var listener=new Listener(){
                Throwable failure;
                @Override public void online(String call){
                    // The media worker owns the peer monitor here, just as
                    // during a stalled heartbeat write. Handoff must not wait.
                    FutureTask<Boolean> check=new FutureTask<>(session::pendingMedia);
                    Thread ui=new Thread(check);
                    ui.start();
                    try{
                        if(!check.get(500,TimeUnit.MILLISECONDS))failure=new AssertionError("missed in-flight proxy frame");
                    }catch(Exception blocked){failure=blocked;}
                    super.online(call);
                }
            };
            if(ipv6){
                try(EchoAccount account=new EchoAccount(EchoRoute.Mode.PROXY,"[::1]:"+server.getLocalPort(),ascii("x"),ascii("example"));
                    EchoAccount saved=EchoAccount.decode(account.encode())){
                    listener.session=new EchoSession("N0ABC","Local",false,listener,ip("192.0.2.1"),
                        saved.trusted,EchoSession::now,host->{throw new AssertionError("unexpected DNS");});
                }
            }else if(fallback)listener.session=new EchoSession("N0ABC","Local",false,listener,ip("192.0.2.1"),
                InetSocketAddress.createUnresolved("fixture.invalid",server.getLocalPort()),EchoSession::now,host->{
                    assert host.equals("fixture.invalid");
                    InetAddress first=InetAddress.getByName("::1");
                    return new InetAddress[]{first,first,InetAddress.getByName("127.0.0.1")};
                });
            else listener.session=new EchoSession("N0ABC","Local",false,listener,ip("192.0.2.1"),
                new InetSocketAddress(ip("127.0.0.1"),server.getLocalPort()));
            try{
                assert listener.session.connect(EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example"))==EchoPeer.State.LEFT;
            }finally{task.get(5,TimeUnit.SECONDS);}
            if(listener.failure!=null)throw new AssertionError("proxy handoff",listener.failure);
            assert listener.events.equals("P+AAAAE-"):listener.events;
            if(fallback){
                InetAddress[] fresh={InetAddress.getByName("::1"),ip("127.0.0.1")};
                assert listener.hint.order(InetSocketAddress.createUnresolved("fixture.invalid",server.getLocalPort()),fresh)[0]==fresh[1];
            }else assert listener.hint==null;
            try(GsmVoice reference=new GsmVoice()){
                for(int i=0;i<sent.length;i++)
                    assert Arrays.equals(reference.decode(EchoVoice.parse(sent[i],144).payload),listener.received.get(i));
            }
            assert !listener.session.begin();
        }
    }
    static void directCommand(ServerSocket directoryServer,int step)throws IOException{
        directCommand(directoryServer,step,true);
    }
    static void directCommand(ServerSocket directoryServer,int step,boolean reply)throws IOException{
        try(Socket conn=directoryServer.accept()){
            conn.setSoTimeout(3000);
            InputStream in=conn.getInputStream();
            if(step==1)assert in.read()=='s';
            else{
                expect(in,ascii("lN0ABC"));expect(in,new byte[]{-84,-84,120,13});
                expect(in,ascii(step==0?"ONLINE":"OFF-V"));
                int returns=0;
                while(returns<2){int c=in.read();assert c>=0;if(c==13)returns++;}
            }
            if(!reply)return;
            conn.getOutputStream().write(ascii(step==1?EchoDirectoryTest.listing:"OK"));
            assert in.read()==-1;
        }
    }
    // The station has no access to the client's ephemeral audio address
    // until it receives the info packet. Keep all three sockets on loopback.
    static void directReceive()throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket directory=new ServerSocket(0,4,local);
            DatagramSocket control=new DatagramSocket(0,local);
            DatagramSocket audio=new DatagramSocket(0,local)){
            directory.setSoTimeout(4000);
            CountDownLatch decoded=new CountDownLatch(1);
            Listener listener=new Listener(){
                public void route(boolean proxy){assert !proxy;events+="D";}
                public void online(String call){assert call.equals("K1XYZ-R");events+="+";}
                public void audio(short[] samples){super.audio(samples);decoded.countDown();}
            };
            EchoSession session=new EchoSession("N0ABC","Local",true,listener,List.of(local),
                InetSocketAddress.createUnresolved("fixture.invalid",8100),EchoSession::now,
                host->{throw new AssertionError("unexpected proxy");},directory.getLocalPort(),
                station->new EchoDirect(local,local,0,0,audio.getLocalPort(),control.getLocalPort()));
            byte[] speech=EchoPeerTest.voice(14);
            FutureTask<Void> server=new FutureTask<>(()->{
                try{
                    directCommand(directory,0);directCommand(directory,1);
                    DatagramPacket hello=EchoPeerTest.read(control);
                    EchoPeerTest.reply(control,hello,EchoPeerTest.hello);
                    DatagramPacket info=EchoPeerTest.stationInfo(audio);
                    assert info.getPort()!=hello.getPort();
                    EchoPeerTest.reply(audio,info,speech);
                    assert decoded.await(2,TimeUnit.SECONDS);
                    EchoPeerTest.reply(control,hello,EchoPeerTest.bye);
                    directCommand(directory,2);
                    return null;
                }catch(Throwable failure){session.cancel();throw failure;}
            });
            new Thread(server).start();
            try{
                assert session.connect(EchoRoute.Mode.AUTO,"123456",ascii("x"),ascii("example"))==EchoPeer.State.LEFT;
            }finally{server.get(5,TimeUnit.SECONDS);}
            assert listener.events.equals("D+AE-"):listener.events;
            try(GsmVoice ref=new GsmVoice()){
                assert Arrays.equals(listener.received.get(0),ref.decode(EchoVoice.parse(speech,144).payload));
            }
        }
        System.out.println("PASS EchoLink Automatic Direct login, first inbound GSM without PTT, exact decode, BYE and logout");
    }
    // Real clocks and loopback sockets. Simulate a cellular network that
    // passes directory TCP but silently discards all direct UDP replies.
    static void directFallback(int fault)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        byte[] incoming=EchoPeerTest.voice(57);
        try(ServerSocket directoryServer=new ServerSocket(0,4,local);
            ServerSocket proxyServer=new ServerSocket(0,1,fault>=3?InetAddress.getByName("::1"):local);
            DatagramSocket silent=new DatagramSocket(0,fault==8?InetAddress.getByName("::1"):local)){
            directoryServer.setSoTimeout(7000);proxyServer.setSoTimeout(7000);silent.setSoTimeout(12500);
            FutureTask<Void> server=new FutureTask<>(()->{
                for(int step=0;step<3;step++){
                    if(step==2&&fault==0){
                        long start=EchoSession.now();
                        for(int probe=0;probe<3;probe++){
                            DatagramPacket datagram=new DatagramPacket(new byte[512],512);
                            silent.receive(datagram);
                            assert Arrays.equals(Arrays.copyOf(datagram.getData(),datagram.getLength()),EchoControl.hello("N0ABC","Local"));
                            assert EchoSession.now()-start>=probe*10000L-300;
                        }
                    }
                    if(step==1&&fault==11){
                        try(Socket conn=directoryServer.accept()){
                            conn.setSoTimeout(3000);
                            assert conn.getInputStream().read()==-1:"expired Direct listing request";
                        }
                    }else if(step==1&&fault==5){
                        try(Socket conn=directoryServer.accept()){
                            conn.setSoTimeout(3000);
                            assert conn.getInputStream().read()=='s';
                            conn.getOutputStream().write(ascii("@@@\n1\nK1XYZ-R\nTest [ON]\n123456\n192."));
                        }
                    }else directCommand(directoryServer,step);
                }
                if(fault==12||fault==13){
                    proxyServer.setSoTimeout(200);
                    try(Socket extra=proxyServer.accept()){throw new AssertionError("proxy opened after UDP cleanup failed");}
                    catch(SocketTimeoutException expected){return null;}
                }
                try(Socket conn=proxyServer.accept()){
                    conn.setSoTimeout(3000);
                    InputStream in=conn.getInputStream();OutputStream out=conn.getOutputStream();
                    out.write(ascii("12345678"));
                    expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                    directory(in,out,0,local);directory(in,out,1,local);
                    InetAddress station=ip("192.0.2.15");
                    expect(in,EchoProxyFrame.pack(6,station,EchoControl.hello("N0ABC","Local")));
                    out.write(EchoProxyFrame.pack(6,station,EchoPeerTest.hello));
                    out.write(EchoProxyFrame.pack(5,station,incoming));
                    out.write(EchoProxyFrame.pack(6,station,EchoPeerTest.bye));
                    directory(in,out,2,local);
                    assert in.read()==-1;
                }
                return null;
            });
            new Thread(server).start();
            Listener listener=new Listener(){
                long slept;
                int listingChecks;
                public long elapsedTimeMs(){
                    if(fault==11&&events.equals("Di")&&++listingChecks==2)slept=15000;
                    return EchoSession.now()+slept;
                }
                public void selectedStation(String call){if(fault==9&&slept==0)slept=15000;}
                public void calling(){if(fault==10&&slept==0)slept=15000;}
                public void route(boolean proxy){events+=proxy?"P":"D";}
                public void online(String call){assert call.equals("K1XYZ-R");events+="+";}
                public void acknowledged(EchoDirectory.Status status){
                    events+=status==EchoDirectory.Status.ONLINE?"i":"o";
                }
            };
            InetSocketAddress proxy=new InetSocketAddress(local,proxyServer.getLocalPort());
            if(fault>=3){
                try(EchoAccount auto=new EchoAccount(EchoRoute.Mode.AUTO,"[::1]:"+proxyServer.getLocalPort(),ascii("x"),ascii("example"))){
                    proxy=auto.trusted;
                }
            }
            EchoSession session=new EchoSession("N0ABC","Local",true,listener,List.of(local),
                proxy,EchoSession::now,InetAddress::getAllByName,
                directoryServer.getLocalPort(),station->{
                    if(fault==12||fault==13){
                        Exception failure=fault==12?new SocketException("route moved"):
                            new java.nio.channels.UnsupportedAddressTypeException();
                        failure.addSuppressed(new IOException("UDP close failed"));
                        if(failure instanceof IOException)throw (IOException)failure;
                        throw (RuntimeException)failure;
                    }
                    if(fault==9||fault==11)throw new AssertionError("Opened UDP after station lookup expired");
                    if(fault==5)throw new AssertionError("Unexpected direct UDP after truncated list");
                    if(fault==8){
                        // Both UDP sockets agree, but directory login used IPv4.
                        InetAddress other=silent.getLocalAddress();
                        return new EchoDirect(other,other,0,0,silent.getLocalPort(),silent.getLocalPort());
                    }
                    if(fault==7){
                        // Force two source addresses without changing real network settings.
                        // Constructor failure must free both UDP ports before fallback.
                        try(DatagramSocket a=new DatagramSocket(0);DatagramSocket c=new DatagramSocket(0)){
                            int voicePort=a.getLocalPort(),controlPort=c.getLocalPort();
                            a.close();c.close();
                            try(EchoDirect split=new EchoDirect(null,
                                    new InetSocketAddress(local,silent.getLocalPort()),
                                    new InetSocketAddress(InetAddress.getByName("::1"),silent.getLocalPort()),
                                    voicePort,controlPort)){
                                throw new AssertionError("accepted split Direct audio and control");
                            }catch(SocketException failure){
                                assert "EchoLink UDP route changed".equals(failure.getMessage()):failure;
                                try(DatagramSocket voice=new DatagramSocket(voicePort);
                                    DatagramSocket control=new DatagramSocket(controlPort)){}
                                throw failure;
                            }
                        }
                    }
                    if(fault==6)throw new SocketTimeoutException("UDP setup timed out");
                    if(fault==4)throw new java.nio.channels.UnsupportedAddressTypeException();
                    if(fault==1||fault==3)throw new IOException("local selector failure");
                    return new EchoDirect(local,local,0,fault==2?silent.getLocalPort():0,
                        silent.getLocalPort(),silent.getLocalPort());
                });
            if(fault==12||fault==13){
                try{
                    session.connect(EchoRoute.Mode.AUTO,"123456",ascii("x"),ascii("example"));
                    throw new AssertionError("accepted failed UDP cleanup");
                }catch(IOException stopped){
                    server.get(3,TimeUnit.SECONDS);
                    assert stopped instanceof EchoDirectory.Decision:stopped;
                    assert !RouteChange.retryable(stopped.getMessage());
                    assert listener.events.equals("Dio-"):listener.events;
                }
                return;
            }
            long start=EchoSession.now();
            assert session.connect(EchoRoute.Mode.AUTO,"123456",ascii("x"),ascii("example"))==EchoPeer.State.LEFT;
            server.get(9,TimeUnit.SECONDS);
            assert listener.events.equals("DioPi+AEo-"):listener.events;
            try(GsmVoice ref=new GsmVoice()){
                assert listener.received.size()==1;
                assert Arrays.equals(listener.received.get(0),ref.decode(EchoVoice.parse(incoming,144).payload));
            }
            long elapsed=EchoSession.now()-start;
            if(fault>=8){
                silent.setSoTimeout(150);
                try{
                    silent.receive(new DatagramPacket(new byte[512],512));
                    throw new AssertionError("Direct probe sent on a different route from login");
                }catch(SocketTimeoutException expected){}
            }
            if(fault!=0){
                System.out.println("PASS EchoLink "+(fault==11?"sleep during listing connect":fault==10?"sleep before first probe":fault==9?"sleep after station lookup":fault==8?"directory and UDP route change":fault==7?"split UDP routes":fault==6?"UDP setup timeout":fault==5?"truncated station list":fault==4?"unsupported UDP address to IPv6 proxy":fault==3?"automatic IPv6 proxy":fault==1?"selector failure":"busy UDP control port")+", logout before proxy login and exact incoming GSM");
                return;
            }
            assert elapsed>=25000&&elapsed<34000:elapsed;
            System.out.println("PASS EchoLink silent direct UDP, three real probes, logout, trusted proxy answer and clean departure in "+elapsed+" ms");
        }
    }
    static void noReplay()throws Exception{
        InetAddress v6=InetAddress.getByName("::1"),v4=ip("127.0.0.1");
        InetAddress b=ip("127.0.0.2"),c=ip("127.0.0.3");
        assert SessionSocket.candidates(new InetAddress[]{v4,v4,b,c,v6}).equals(java.util.List.of(v4,v6,b));
        assert SessionSocket.candidates(new InetAddress[]{v6,v4,b,c}).equals(java.util.List.of(v6,v4,b));
        assert SessionSocket.candidates(new InetAddress[]{v4,v4}).equals(java.util.List.of(v4));
        try(ServerSocket first=new ServerSocket(0,1,v4);
            ServerSocket other=new ServerSocket(first.getLocalPort(),1,v6)){
            first.setSoTimeout(2000);other.setSoTimeout(300);
            Listener listener=new Listener();
            listener.session=new EchoSession("N0ABC","Local",true,listener,ip("192.0.2.1"),
                InetSocketAddress.createUnresolved("fixture.invalid",first.getLocalPort()),EchoSession::now,
                host->new InetAddress[]{v4,v6});
            FutureTask<Void> job=new FutureTask<>(()->{
                try(Socket peer=first.accept()){
                    peer.setSoTimeout(2000);
                    peer.getOutputStream().write(ascii("12345678"));
                    expect(peer.getInputStream(),hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                    // Drop the connection after login, before a clear result.
                }
                return null;
            });
            new Thread(job).start();
            try{
                listener.session.connect(EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example"));
                throw new AssertionError();
            }catch(IOException expected){}
            finally{job.get(3,TimeUnit.SECONDS);}
            assert listener.events.equals("P-");
            Listener stopped=new Listener();
            stopped.session=new EchoSession("N0ABC","Local",true,stopped,ip("192.0.2.1"),
                InetSocketAddress.createUnresolved("fixture.invalid",other.getLocalPort()),EchoSession::now,
                host->{stopped.session.cancel();return new InetAddress[]{v6};});
            assert stopped.session.connect(EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example"))==EchoPeer.State.CLOSED;
            try(Socket unexpected=other.accept()){throw new AssertionError("Unexpected proxy retry");}
            catch(SocketTimeoutException expected){}
        }
    }
    static void sleepingProxyStation()throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket proxy=new ServerSocket(0,1,local)){
            proxy.setSoTimeout(3000);
            FutureTask<Void> service=new FutureTask<>(()->{
                try(Socket socket=proxy.accept()){
                    socket.setSoTimeout(3000);
                    InputStream in=socket.getInputStream();OutputStream out=socket.getOutputStream();
                    out.write(ascii("12345678"));
                    expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                    // Logout must follow the listing without a hello or BYE.
                    for(int step=0;step<3;step++)directory(in,out,step,local);
                    assert in.read()==-1;
                }
                return null;
            });
            new Thread(service).start();
            Listener listener=new Listener(){
                long elapsed;
                public long elapsedTimeMs(){return elapsed;}
                public void calling(){elapsed=15000;}
            };
            EchoSession session=new EchoSession("N0ABC","Local",true,listener,local,
                new InetSocketAddress(local,proxy.getLocalPort()));
            try{
                session.connect(EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example"));
                throw new AssertionError("dialed expired proxy address");
            }catch(SocketTimeoutException expected){
                assert expected.getMessage().equals("EchoLink station lookup timed out");
            }finally{session.cancel();service.get(5,TimeUnit.SECONDS);}
        }
        System.out.println("PASS EchoLink stale proxy station signs out without dialing");
    }
    static void changedDuringLookup()throws Exception{
        InetAddress v4=ip("192.0.2.1"),v6=InetAddress.getByName("2001:db8::1");
        InetSocketAddress proxy=InetSocketAddress.createUnresolved("proxy.invalid",28100);
        for(Object replacement:new Object[]{"lte",null})for(int phase=1;phase<=3;phase++){
            Object[] path={"wifi"};
            Listener listener=new Listener(){
                public Object network(){return path[0];}
                public void signingIn(){throw new AssertionError("stale login");}
            };
            int stop=phase;
            int[] queries={0};
            SessionDns dns=new SessionDns((host,type,answer)->{
                int step=++queries[0];
                assert step<=stop;
                assert type==(step==2);
                assert host.equals(step==3?"proxy.invalid":"servers.echolink.org");
                answer.complete(new InetAddress[]{step==1?v6:step==2?v4:InetAddress.getLoopbackAddress()});
                return ()->{if(step==stop)path[0]=replacement;};
            },500);
            try{
                listener.session=EchoSession.lookup("N0ABC","Local",true,listener,proxy,dns);
                assert stop==3;
                listener.session.connect(EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example"));
                throw new AssertionError("accepted changed network");
            }catch(InterruptedIOException expected){
                assert RouteChange.retryable(expected.getMessage())&&queries[0]==stop;
            }finally{if(listener.session!=null)listener.session.cancel();}
        }
    }
    static void stoppedLogin(boolean proxyOnly,boolean interrupt,boolean move)throws Exception{
        stoppedLogin(proxyOnly,interrupt,move,false);
    }
    static void stoppedLogin(boolean proxyOnly,boolean interrupt,boolean move,boolean stopInQuery)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket direct=new ServerSocket(0,1,local);
            ServerSocket proxy=new ServerSocket(0,1,local)){
            direct.setSoTimeout(3000);proxy.setSoTimeout(3000);
            FutureTask<Void> service=new FutureTask<>(()->{
                if(!proxyOnly)try(Socket socket=direct.accept()){
                    socket.setSoTimeout(2000);
                    assert socket.getInputStream().read()==-1:"stopped Direct login was sent";
                    if(interrupt||move||stopInQuery)return null;
                }
                try(Socket socket=proxy.accept()){
                    socket.setSoTimeout(2000);
                    InputStream in=socket.getInputStream();OutputStream out=socket.getOutputStream();
                    out.write(ascii("12345678"));
                    expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                    if(proxyOnly){
                        expect(in,EchoProxyFrame.pack(1,local,new byte[0]));
                        out.write(hex("04000000000400000000000000"));
                        assert in.read()==-1:"stopped proxy login was sent";
                    }else{
                        directory(in,out,0,local);
                        directory(in,out,1,local,EchoDirectoryTest.listing.replace("[ON","[BUSY"),()->{});
                        directory(in,out,2,local);
                        assert in.read()==-1;
                    }
                }
                return null;
            });
            new Thread(service).start();
            int[] submitted={0};
            Listener listener=new Listener(){
                long elapsed;
                String network="wifi";
                boolean preparing,stopped;
                public boolean running(){return !stopped;}
                public Object network(){
                    if(preparing&&stopInQuery)stopped=true;
                    return new String(network);
                }
                public long elapsedTimeMs(){return elapsed;}
                public void route(boolean proxy){events+=proxy?"P":"D";}
                public void preparingLogin(){
                    preparing=true;
                    if(stopInQuery)return;
                    if(move)network="cell";
                    else if(interrupt)Thread.currentThread().interrupt();
                    else if(elapsed==0)elapsed=proxyOnly?15000:6000;
                }
                public void signingIn(){submitted[0]++;}
            };
            EchoSession session=new EchoSession("N0ABC","Local",true,listener,List.of(local),
                new InetSocketAddress(local,proxy.getLocalPort()),EchoSession::now,
                InetAddress::getAllByName,direct.getLocalPort());
            try{
                session.connect(proxyOnly?EchoRoute.Mode.PROXY:EchoRoute.Mode.AUTO,"123456",ascii("x"),ascii("example"));
                throw new AssertionError();
            }catch(IOException expected){
                if(move){
                    assert expected instanceof InterruptedIOException:expected;
                    assert RouteChange.retryable(expected.getMessage()):expected;
                }else if(interrupt||stopInQuery){assert expected instanceof InterruptedIOException:expected;}
                else assert expected.getMessage().equals(proxyOnly?"EchoLink proxy failed before station login":"EchoLink station busy"):expected;
            }finally{
                boolean interrupted=Thread.interrupted();
                session.cancel();service.get(5,TimeUnit.SECONDS);
                assert interrupted==interrupt;
            }
            assert submitted[0]==(proxyOnly||interrupt||move||stopInQuery?0:1);
            assert listener.events.equals(proxyOnly?"P-":interrupt||move||stopInQuery?"D-":"DP-"):listener.events;
        }
    }
    static void directDirectories(boolean ambiguous)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,4,local)){
            server.setSoTimeout(5000);
            FutureTask<Void> service=new FutureTask<>(()->{
                for(int step=0;step<3;step++){
                    try(Socket socket=server.accept()){
                        socket.setSoTimeout(3000);
                        InputStream in=socket.getInputStream();
                        if(step==1)assert in.read()=='s';
                        else{
                            expect(in,ascii("lN0ABC"));
                            expect(in,new byte[]{-84,-84,120,13});
                            int returns=0;
                            while(returns<2){int c=in.read();assert c>=0;if(c==13)returns++;}
                        }
                        if(ambiguous)break;
                        socket.getOutputStream().write(ascii(step==1?EchoDirectoryTest.listing:"OK"));
                        assert in.read()==-1;
                    }
                }
                server.setSoTimeout(150);
                try(Socket extra=server.accept()){throw new AssertionError("Repeated login");}
                catch(SocketTimeoutException expected){}
                return null;
            });
            new Thread(service).start();
            String[] network={"wifi"};
            Listener listener=new Listener(){
                public Object network(){return network[0];}
                public void route(boolean proxy){assert !proxy;}
            };
            EchoSession session=new EchoSession("N0ABC","Local",true,listener,
                List.of(ip("127.0.0.2"),local,local),null,EchoSession::now,InetAddress::getAllByName,server.getLocalPort());
            try(EchoRoute.Attempt path=session.open(false)){
                EchoDirectory d=path.directory();
                try{
                    d.update(EchoDirectory.Status.ONLINE,ascii("x"));
                    assert !ambiguous;
                    assert d.find("123456").call.equals("K1XYZ-R");
                    // An acknowledged registration still needs one OFF on
                    // its original server even after the default path moves.
                    network[0]="lte";
                    path.directory().update(EchoDirectory.Status.OFFLINE,ascii("x"));
                }catch(IOException error){
                    assert ambiguous&&"EchoLink login unconfirmed".equals(error.getMessage()):error;
                }
            }finally{session.cancel();service.get(6,TimeUnit.SECONDS);}
        }
    }
    static void proxyDirectories(boolean translated,boolean carrier)throws Exception{
        proxyDirectories(translated,carrier,0);
    }
    static void proxyDirectories(boolean translated,boolean carrier,int failAt)throws Exception{
        Inet4Address a=ip("192.0.2.1"),b=ip("192.0.2.2"),c=ip("192.0.2.3");
        var addresses=EchoSession.servers(new InetAddress[]{ip("127.0.0.1"),b,b,ip("10.1.1.1"),c,a,ip("192.0.2.4")});
        assert addresses.equals(List.of(b,c,a));
        try{EchoSession.servers(new InetAddress[]{InetAddress.getByName("::1"),ip("10.1.1.1")});throw new AssertionError();}
        catch(UnknownHostException expected){}
        try(ServerSocket server=new ServerSocket(0,1,ip("127.0.0.1"))){
            server.setSoTimeout(3000);
            FutureTask<Void> service=new FutureTask<>(()->{
                try(Socket socket=server.accept()){
                    socket.setSoTimeout(3000);
                    InputStream in=socket.getInputStream();OutputStream out=socket.getOutputStream();
                    out.write(ascii("12345678"));
                    expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                    for(InetAddress unavailable:List.of(b,c)){
                        expect(in,EchoProxyFrame.pack(1,unavailable,new byte[0]));
                        out.write(hex("04000000000400000001000000"));
                    }
                    // Exactly one station login, lookup and logout on the third address.
                    directory(in,out,0);directory(in,out,1);
                    InetAddress station=ip("192.0.2.15");
                    expect(in,EchoProxyFrame.pack(6,station,EchoControl.hello("N0ABC","Local")));
                    out.write(EchoProxyFrame.pack(6,station,EchoPeerTest.bye));
                    directory(in,out,2);assert in.read()==-1;
                }
                return null;
            });
            new Thread(service).start();
            Listener listener=new Listener();
            InetSocketAddress endpoint=new InetSocketAddress(ip("127.0.0.1"),server.getLocalPort());
            InetAddress[] dns64={InetAddress.getByName("2001:db8::c000:201"),InetAddress.getByName("64:ff9b::a00:1"),
                InetAddress.getByName("64:ff9b::c000:202"),InetAddress.getByName("64:ff9b::c000:203"),InetAddress.getByName("64:ff9b::c000:201")};
            try{EchoSession.resolved("N0ABC","Local",true,listener,dns64,null);throw new AssertionError();}
            catch(UnknownHostException expected){}
            try{EchoSession.resolved("N0ABC","Local",true,listener,Arrays.copyOf(dns64,2),endpoint);throw new AssertionError();}
            catch(UnknownHostException expected){}
            int[] queries={0},finished={0};
            if(carrier){
                SessionDns dns=new SessionDns((host,ipv4,result)->{
                    int request=++queries[0];
                    int n=failAt>0&&request>failAt?request-1:request;
                    assert n<=3&&ipv4==(n==2);
                    assert host.equals(n==3?"proxy.invalid":"servers.echolink.org");
                    if(request==failAt)result.complete(null);
                    else result.complete(n==1?new InetAddress[]{dns64[0]}:
                        n==2?addresses.toArray(new InetAddress[0]):new InetAddress[]{endpoint.getAddress()});
                    return ()->finished[0]++;
                },500);
                listener.session=EchoSession.lookup("N0ABC","Local",true,listener,
                    InetSocketAddress.createUnresolved("proxy.invalid",server.getLocalPort()),dns);
            }else listener.session=EchoSession.resolved("N0ABC","Local",true,listener,
                translated?dns64:addresses.toArray(new InetAddress[0]),endpoint);
            try{
                assert listener.session.connect(translated?EchoRoute.Mode.AUTO:EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example"))==EchoPeer.State.REFUSED;
                assert listener.events.equals("P-");
                if(carrier)assert queries[0]==(failAt==0?3:4)&&finished[0]==queries[0];
            }finally{listener.session.cancel();service.get(4,TimeUnit.SECONDS);}
        }
    }
    static void registrationHandoff()throws Exception{
        CountDownLatch started=new CountDownLatch(1),retired=new CountDownLatch(1);
        List<String> failures=new ArrayList<>();
        Master.Listener observer=new Master.Listener(){
            public boolean listenOnly(){return true;}
            public void online(){throw new AssertionError("unexpected login");}
            public void audio(int id,byte[] data){throw new AssertionError();}
            public void failed(String why){failures.add(why);}
        };
        try(EchoAccount profile=new EchoAccount(EchoRoute.Mode.DIRECT,"",ascii("x"),new byte[0])){
            Master old=new Master("N0ABC",Destination.echoCode("123456"),profile.encode(),observer);
            Master replacement=new Master(old.call,old.tg,profile.encode(),observer);
            SessionDns stalled=new SessionDns((host,type,answer)->{
                started.countDown();
                return retired::countDown;
            },5000);
            FutureTask<Void> worker=new FutureTask<>(()->{
                old.el.run((a,l)->EchoSession.lookup(old.call,"Local",true,l,null,stalled));
                return null;
            });
            new Thread(worker).start();
            assert started.await(1,TimeUnit.SECONDS);
            replacement.el.recoverFrom(old);
            FutureTask<Void> next=new FutureTask<>(()->{
                replacement.el.run((a,l)->{
                    assert retired.getCount()==0;
                    throw new UnknownHostException();
                });
                return null;
            });
            new Thread(next).start();
            old.disconnect();
            worker.get(1,TimeUnit.SECONDS);next.get(1,TimeUnit.SECONDS);
            assert failures.equals(List.of("EchoLink network unavailable"));
            assert !old.enabled()&&!replacement.enabled();
        }
        System.out.println("PASS cancelled EchoLink name lookup releases registration for replacement worker before login");
    }
    static void proxyOrder()throws Exception{
        InetSocketAddress target=InetSocketAddress.createUnresolved("proxy.invalid",8100);
        EchoSession.ProxyHint hint=new EchoSession.ProxyHint(target,ip("192.0.2.4"));
        InetAddress other=InetAddress.getByName("2001:db8::1");
        InetAddress[] fresh={ip("192.0.2.1"),other,ip("192.0.2.3"),ip("192.0.2.4"),other};
        InetAddress[] before=fresh.clone();
        List<InetAddress> paths=SessionSocket.candidates(hint.order(target,fresh));
        assert paths.size()==3&&paths.get(0)==fresh[3]&&paths.get(1)==other&&paths.get(2)==fresh[0];
        assert Arrays.equals(before,fresh);
        assert hint.order(InetSocketAddress.createUnresolved("other.invalid",8100),fresh)==fresh;
        assert hint.order(InetSocketAddress.createUnresolved("proxy.invalid",8101),fresh)==fresh;
        InetAddress[] stale=Arrays.copyOf(fresh,3);
        assert hint.order(target,stale)==stale;
        InetAddress scoped=Inet6Address.getByAddress(null,other.getAddress(),2);
        assert new EchoSession.ProxyHint(target,scoped).order(target,fresh)==fresh;
        System.out.println("PASS EchoLink proxy recovery uses only current DNS for the same endpoint");
    }
    static void lookupChecks()throws Exception{
        proxyOrder();
        registrationHandoff();
        InetAddress v6=InetAddress.getByName("2001:db8::1"),v4=ip("192.0.2.1");
        InetSocketAddress proxy=InetSocketAddress.createUnresolved("proxy.invalid",8100);
        int[] requests={0};
        SessionDns timeout=new SessionDns((name,type,answer)->()->requests[0]++,40);
        assert timeout.lookup("127.0.0.1",false,()->true)[0].isLoopbackAddress();
        for(String host:new String[]{"256.1.2.3","010.1.2.3","1.2","directory.invalid"}){
            try{timeout.lookup(host,false,()->true);throw new AssertionError();}
            catch(UnknownHostException expected){}
        }
        assert requests[0]==1;
        for(boolean direct:new boolean[]{true,false}){
            InetAddress[] denied=direct?new InetAddress[]{v6}:new InetAddress[]{ip("10.0.0.1")};
            SessionDns restricted=new SessionDns((name,type,answer)->{
                assert !type;answer.complete(denied);return ()->{};
            },300);
            try{EchoSession.lookup("N0ABC","Local",true,new Listener(),direct?null:proxy,restricted);throw new AssertionError();}
            catch(UnknownHostException expected){}
        }
        SessionDns empty=new SessionDns((host,type,result)->{
            result.complete(type?new InetAddress[]{v4}:new InetAddress[0]);
            return ()->{};
        },500);
        EchoSession restricted=EchoSession.lookup("N0ABC","Local",true,new Listener(),proxy,empty);
        try{restricted.connect(EchoRoute.Mode.DIRECT,"123456",ascii("x"),null);throw new AssertionError();}
        catch(UnknownHostException expected){}finally{restricted.cancel();}
        for(int phase=0;phase<3;phase++){
            final int stop=phase;
            CountDownLatch started=new CountDownLatch(1),cancelled=new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean active=new java.util.concurrent.atomic.AtomicBoolean(true);
            Listener listener=new Listener(){public boolean running(){return active.get();}};
            SessionDns dns=new SessionDns((host,type,result)->{
                if(stop==0||stop==1&&type||stop==2&&host.equals("proxy.invalid")){
                    started.countDown();
                    return ()->{cancelled.countDown();result.complete(new InetAddress[]{v4});};
                }
                result.complete(new InetAddress[]{stop==1?v6:v4});
                return ()->{};
            },5000);
            FutureTask<Void> task=new FutureTask<>(()->{
                try{
                    listener.session=EchoSession.lookup("N0ABC","Local",true,listener,proxy,dns);
                    assert stop==2;
                    assert listener.session.connect(EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example"))==EchoPeer.State.CLOSED;
                }catch(InterruptedIOException expected){assert stop<2;}
                return null;
            });
            new Thread(task).start();
            assert started.await(1,TimeUnit.SECONDS);
            if(stop==2)listener.session.cancel();else active.set(false);
            task.get(1,TimeUnit.SECONDS);
            assert cancelled.getCount()==0&&listener.events.equals(stop==2?"P-":"");
        }
        proxyDirectories(true,true);
        for(int failAt=1;failAt<=3;failAt++)proxyDirectories(true,true,failAt);
        System.out.println("PASS temporary DNS failure at each EchoLink stage, one proxy login and one logout per call");
        System.out.println("PASS EchoLink IPv6-only carrier directory over trusted proxy, numeric endpoint, timeout, cancel in all DNS phases and late answers");
    }
    static void sleepingNetworkCheck()throws Exception{
        // The active network query crosses a process boundary. It can
        // return the same network after the entire dial budget elapsed.
        for(boolean ipv6:new boolean[]{false,true})for(int delay:new int[]{6000,6001,60000,-1}){
            InetAddress endpoint=InetAddress.getByName(ipv6?"::1":"127.0.0.1");
            try(ServerSocket proxy=new ServerSocket(0,1,endpoint)){
                proxy.setSoTimeout(100);
                Listener listener=new Listener(){
                    boolean started,stopped;
                    long now;
                    public long elapsedTimeMs(){started=true;return now;}
                    public boolean running(){return !stopped;}
                    public Object network(){
                        if(started){
                            if(delay<0)stopped=true;
                            else now=delay;
                        }
                        return this;
                    }
                };
                EchoSession session=new EchoSession("N0ABC","Local",true,listener,ip("127.0.0.1"),
                    new InetSocketAddress(endpoint,proxy.getLocalPort()));
                try{
                    session.connect(EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example"));
                    throw new AssertionError("stale proxy setup");
                }catch(InterruptedIOException expected){
                    assert (expected instanceof SocketTimeoutException)==(delay>=0);
                    assert !session.greetingFailed()&&listener.events.equals("P-");
                }finally{session.cancel();}
                try(Socket ignored=proxy.accept()){
                    throw new AssertionError("opened proxy after network query, delay="+delay);
                }catch(SocketTimeoutException noDial){}
            }
        }
        System.out.println("PASS EchoLink IPv4 and IPv6 proxy expiry and stop during network check before TCP connect");
    }
    static void sleepingConnect()throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket proxy=new ServerSocket(0,1,local)){
            proxy.setSoTimeout(2000);
            Listener listener=new Listener(){
                int samples;
                // Budget creation and pre-connect check precede suspension.
                public long elapsedTimeMs(){return ++samples<=2?0:6000;}
            };
            EchoSession session=new EchoSession("N0ABC","Local",true,listener,local,
                new InetSocketAddress(local,proxy.getLocalPort()));
            try{
                session.connect(EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example"));
                throw new AssertionError("reused expired TCP connection");
            }catch(SocketTimeoutException expected){
                assert !session.greetingFailed()&&!(expected instanceof EchoProxy.SilentGreeting);
            }
            try(Socket accepted=proxy.accept()){
                accepted.setSoTimeout(1000);
                assert accepted.getInputStream().read()==-1:"stale connection still open";
            }
        }
        System.out.println("PASS EchoLink expired TCP connect closed before proxy greeting");
    }
    static void sleepingGreetingSetup()throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket proxy=new ServerSocket(0,1,local)){
            proxy.setSoTimeout(3000);
            FutureTask<Integer> received=new FutureTask<>(()->{
                try(Socket peer=proxy.accept()){
                    peer.setSoTimeout(2000);
                    return peer.getInputStream().read();
                }
            });
            new Thread(received).start();
            Listener listener=new Listener(){
                int samples;
                // TCP completes just in time. Sleep consumes the final
                // millisecond while opening the tunnel's selectors.
                public long elapsedTimeMs(){return ++samples<=2?0:samples==3?5999:6000;}
            };
            EchoSession session=new EchoSession("N0ABC","Local",true,listener,local,
                new InetSocketAddress(local,proxy.getLocalPort()));
            try{
                session.connect(EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example"));
                throw new AssertionError("renewed expired proxy budget");
            }catch(EchoProxy.SilentGreeting expected){
                assert !session.greetingFailed();
            }finally{session.cancel();}
            assert received.get(3,TimeUnit.SECONDS)==-1:"expired tunnel still open";
        }
        System.out.println("PASS EchoLink proxy setup preserves the connect deadline across sleep");
    }
    static void sleepingChallenge()throws Exception{
        for(int split=1;split<8;split++)for(long delay:new long[]{5999,6000,60000}){
            long[] clock={0};
            int first=split;
            ByteArrayOutputStream sent=new ByteArrayOutputStream();
            Socket wire=new Socket(){
                public void setTcpNoDelay(boolean on){}
                public void setSoTimeout(int ms){}
                public OutputStream getOutputStream(){return sent;}
                public InputStream getInputStream(){
                    return new ByteArrayInputStream(ascii("12345678")){
                        public int read(byte[] data,int offset,int size){
                            if(pos==first)clock[0]=delay;
                            return super.read(data,offset,pos<first?Math.min(size,first-pos):size);
                        }
                    };
                }
            };
            try(EchoProxy ignored=new EchoProxy(wire,"N0ABC",ascii("example"),t->{},()->clock[0])){
                assert delay<6000:"answered expired proxy challenge";
                assert Arrays.equals(sent.toByteArray(),EchoProxyFrame.login("N0ABC",ascii("example"),ascii("12345678")));
            }catch(SocketTimeoutException timeout){
                assert delay>=6000&&sent.size()==0&&!(timeout instanceof EchoProxy.SilentGreeting);
            }
            assert wire.isClosed();
        }
        System.out.println("PASS EchoLink 21 challenge splits and sleep deadlines, no expired authentication reply");
    }
    static void resetBoundary()throws Exception{
        for(boolean generic:new boolean[]{false,true})for(int length=0;length<=8;length++){
            final int delivered=length;
            Socket wire=new Socket(){
                public void setTcpNoDelay(boolean on){}
                public void setSoTimeout(int ms){}
                public InputStream getInputStream(){
                    return new InputStream(){
                        int position;
                        public int read()throws IOException{
                            if(position==delivered)throw generic?new IOException("reset"):new SocketException("reset");
                            return '1'+position++;
                        }
                    };
                }
                public OutputStream getOutputStream(){
                    return new OutputStream(){
                        public void write(int b)throws IOException{
                            assert delivered==8;
                            throw new SocketException("reset during reply");
                        }
                    };
                }
            };
            try(EchoProxy ignored=new EchoProxy(wire,"N0ABC",ascii("example"))){
                throw new AssertionError("reset was ignored");
            }catch(EchoProxy.EmptyGreeting empty){
                assert length==0&&empty.getCause() instanceof IOException;
            }catch(IOException pinned){assert length>0;}
            assert wire.isClosed();
        }
        System.out.println("PASS EchoLink reset at all nine challenge boundaries, including response write");
    }
    static void greetingFallback()throws Exception{
        resetBoundary();
        for(int length:new int[]{-3,-1,-2,0,1,7,8})for(boolean ipv6:new boolean[]{false,true}){
            // -1 stalls before any greeting, -2 stalls after byte one.
            // A reset before the first byte is also an empty greeting.
            boolean reset=length==-3,stall=length<0&&!reset,rotate=length==0||length==-1||reset;
            InetAddress a=InetAddress.getByName(ipv6?"::1":"127.0.0.1");
            InetAddress b=InetAddress.getByName(ipv6?"127.0.0.1":"::1");
            try(ServerSocket first=new ServerSocket(0,1,a);
                ServerSocket second=new ServerSocket(first.getLocalPort(),1,b)){
                first.setSoTimeout(2500);second.setSoTimeout(rotate?2500:200);
                Listener listener=new Listener();
                InetSocketAddress endpoint=InetSocketAddress.createUnresolved("fixture.invalid",first.getLocalPort());
                listener.session=new EchoSession("N0ABC","Local",false,listener,ip("192.0.2.1"),
                    endpoint,EchoSession::now,host->new InetAddress[]{a,a,b});
                FutureTask<Void> job=new FutureTask<>(()->{
                    try(Socket peer=first.accept()){
                        if(reset){
                            peer.setSoLinger(true,0);
                        }else{
                            peer.setSoTimeout(stall?7500:2000);
                            peer.getOutputStream().write(length==8?new byte[8]:ascii("12345678"),0,stall?-1-length:length);
                            if(!stall)peer.shutdownOutput();
                            assert peer.getInputStream().read()==-1:"sent data on incomplete greeting";
                        }
                    }
                    if(rotate)serve(second,new byte[4][]);
                    else try(Socket extra=second.accept()){throw new AssertionError("retried partial challenge");}
                    catch(SocketTimeoutException expected){}
                    return null;
                });
                new Thread(job).start();
                try{
                    EchoPeer.State result=listener.session.connect(EchoRoute.Mode.PROXY,"123456",ascii("x"),ascii("example"));
                    assert rotate&&result==EchoPeer.State.LEFT&&listener.events.equals("P+AAAAE-");
                    InetAddress[] fresh={a,b};
                    assert listener.hint.order(endpoint,fresh)[0]==b;
                }catch(EchoProxyFrame.Refusal invalid){
                    assert length==8&&listener.events.equals("P-");
                }catch(SocketTimeoutException timeout){
                    if(length!=-2)throw timeout;
                    assert listener.events.equals("P-");
                }catch(EOFException closed){
                    if(rotate||length==8)throw closed;
                    assert listener.events.equals("P-");
                }
                job.get(4,TimeUnit.SECONDS);
            }
        }
        System.out.println("PASS EchoLink reset, silent and empty proxy greetings rotate address, partial and invalid challenges stop, IPv4 and IPv6");
    }
    public static void main(String[] args)throws Exception{
        if(args.length==0||args[0].equals("sleep")){
            sleepingNetworkCheck();sleepingConnect();sleepingGreetingSetup();sleepingChallenge();
            stoppedLogin(false,true,false);stoppedLogin(true,true,false);
            stoppedLogin(false,false,true);stoppedLogin(true,false,true);
            stoppedLogin(false,false,false,true);stoppedLogin(true,false,false,true);
            System.out.println("PASS EchoLink stop during final network query, no Direct or proxy station login");
            changedDuringLookup();
            directDirectories(false);
            System.out.println("PASS EchoLink confirmed Direct login signs out once after network switch");
            System.out.println("PASS EchoLink handoff before Direct and proxy ONLINE, directory, IPv4 and proxy DNS");
            System.out.println("PASS EchoLink interrupted Direct and proxy logins send no station credentials");
            stoppedLogin(false,false,false);stoppedLogin(true,false,false);directFallback(9);directFallback(10);directFallback(11);sleepingProxyStation();
            System.out.println("PASS EchoLink expired pre-login sockets, one trusted fallback and no stale credential writes");
            if(args.length==1)return;
        }
        if(args.length==1&&args[0].equals("handoff")){fullCall(false,false);fullCall(true,false);fullCall(false,true);return;}
        if(args.length==0||args[0].equals("greeting"))greetingFallback();
        if(args.length==1&&args[0].equals("greeting")){noReplay();return;}
        if(args.length==0||args[0].equals("dns"))directReceive();
        if(args.length==1&&args[0].equals("dns")){lookupChecks();numericProxy();return;}
        if(args.length==0||args[0].equals("split")){
            directFallback(12);directFallback(13);
            System.out.println("PASS EchoLink failed UDP cleanup signs out once without proxy or automatic retry");
        }
        if(args.length==1&&args[0].equals("split")){directFallback(7);directFallback(8);return;}
        if(args.length==1&&args[0].equals("silent")){directFallback(0);directFallback(4);directFallback(6);return;}
        directFallback(1);directFallback(2);directFallback(4);directFallback(5);directFallback(6);directFallback(7);directFallback(8);
        directDirectories(false);directDirectories(true);proxyDirectories(false,false);proxyDirectories(true,false);lookupChecks();
        System.out.println("PASS EchoLink directory address rotation, pre-login only, single direct and proxy registration, pinned listing and logout");
        fullCall(false,false);
        fullCall(true,false);
        numericProxy();
        noReplay();
        System.out.println("PASS EchoLink dual-stack trusted proxy fallback, cancellation during lookup and no retry after login");
        System.out.println("PASS EchoLink proxy two delayed packets, duplicate, exact GSM playback and BYE");
        System.out.println("PASS EchoLink local proxy session, directory sign-in, number lookup, GSM microphone, return audio and logout");
    }
}
