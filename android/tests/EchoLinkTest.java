package local.relay.voice;

import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import static local.relay.voice.EchoProxyFrameTest.ascii;
import static local.relay.voice.EchoProxyTest.ip;
import static local.relay.voice.EchoProxyTest.expect;
import static local.relay.voice.EchoProxyFrameTest.hex;

/** Fake proxy on loopback. Voice is a generated sine wave, never microphone input. */
public class EchoLinkTest implements Master.Listener {
    Master master;
    String error,remote;
    int blocks,ends,peak;
    final List<EchoLink.Stage> stages=new CopyOnWriteArrayList<>();
    public void echoProgress(){if(master!=null)stages.add(master.el.stage);}
    public void station(String call){remote=call;}
    public void online(){
        try{
            int target=master.tg;
            assert master.el.proxy&&master.connected&&master.target().equals("EL 123456");
            assert master.el.remoteAddress()!=null&&master.el.remoteAddress().isLoopbackAddress();
            assert master.interval()==20&&master.burst()==640;
            assert !master.unlockGroup(123456,60,true);
            assert master.unlockGroup(target,60,true)&&master.reserve();
            short[] pcm=new short[320];
            for(int i=0;i<pcm.length;i++)pcm[i]=(short)(10000*Math.sin(i*.11));
            Press gate=new Press(master,()->true,60);
            assert gate.put(EchoLink.pack(pcm));
            master.endCall();master.releaseGroup();
            // Cancellation above discarded the partial audio. Only the next press drains.
            assert master.unlockGroup(target,60,true)&&master.reserve();
            gate=new Press(master,()->true,60);
            assert gate.put(EchoLink.pack(pcm));
            master.writeTail(new byte[640]);master.endCall();master.releaseGroup();
            assert !master.enabled();
        }catch(Exception failure){throw new AssertionError(failure);}
    }
    public void audio(int from,byte[] data){
        assert master.occupied()&&from==0;
        if(data==null){ends++;return;}
        assert data.length==320;blocks++;
        for(short sample:IaxLink.unpack(data))peak=Math.max(peak,Math.abs((int)sample));
    }
    public void failed(String reason){error=reason;}
    static void packetCounts()throws Exception{
        List<Integer> delivered=new ArrayList<>();
        var listener=new EchoLinkTest(){
            public void online(){}
            public void audio(int from,byte[] data,int skipped){
                if(data!=null)delivered.add(skipped);
                super.audio(from,data);
            }
        };
        Master m=listener.master=new Master("N0ABC",Destination.echoCode("123456"),new byte[0],listener);
        EchoPeerTest.Fixture wire=new EchoPeerTest.Fixture();
        try(EchoPeer p=new EchoPeer(wire,m.el,"N0ABC","Local",EchoPeerTest.REMOTE)){
            p.start(0);
            p.receive(true,EchoPeerTest.hello,EchoPeerTest.hello.length,1);
            int time=10;
            // Across wrap, 65535 arrives behind 0. Only 1 and 2 are lost.
            for(int seq:new int[]{65534,0,0,65535,3,3}){
                byte[] packet=EchoPeerTest.voice(seq);
                p.receive(false,packet,packet.length,time++);
            }
            p.tick(95);
            byte[] late=EchoPeerTest.voice(1);
            p.receive(false,late,late.length,96);
            p.tick(400);
            assert listener.blocks==20&&listener.ends==1&&listener.peak>0;
            assert delivered.size()==20;
            for(int i=0;i<20;i++)
                assert delivered.get(i)==(i==16?2:i>=12&&i<16?Master.Listener.PCM_GAP:i<12&&i%4==0?0:Master.Listener.PCM_ONLY):delivered;
            assert wire.outbound.isEmpty();
        }
        System.out.println("PASS EchoLink GSM packet accounting after wrap, reordering, duplicate and late arrivals, one silence pad for two lost packets");
    }
    static void routing(){
        for(String text:new String[]{"1","123456","999999999"}){
            int code=Destination.echoCode(text);
            assert Destination.favorite(code)&&Destination.echoLink(code)&&!Destination.node(code);
            assert Destination.target(code).equals("EL "+text);
            assert QuickTune.parse("EL "+text)==code&&QuickTune.parse("EchoLink "+text)==code;
            assert QuickTune.retryMode(code)==QuickTune.Mode.ECHOLINK;
            assert QuickTune.parse(text,QuickTune.Mode.ECHOLINK)==code;
            assert new FavoriteDraft(code,"").initial==13;
        }
        assert QuickTune.parse("123456")==123456;
        for(String bad:new String[]{"EL","EL 0","EL -1","EL 1234567890","EL 01","EL 33C"})
            assert QuickTune.parse(bad)==0;
        assert RouteChange.retryable("EchoLink connection timed out");
        for(Throwable cause:new Throwable[]{new java.net.SocketTimeoutException("secret"),new java.io.EOFException("secret"),new java.net.SocketException("secret")}){
            String proxy=EchoLink.proxyLoginFailure(cause);
            assert !RouteChange.retryable(proxy)&&!proxy.contains("secret");
            String message=EchoLink.loginFailure(cause);
            assert !RouteChange.retryable(message)&&!message.contains("secret")&&!message.contains("unconfirmed");
        }
        assert !RouteChange.retryable("EchoLink station declined");
        assert !RouteChange.retryable("EchoLink directory rejected login");
        try(EchoAccount a=new EchoAccount(EchoRoute.Mode.DIRECT,"example.invalid",ascii("test"),ascii("private"))){
            assert a.proxy.length==0&&a.endpoint.isEmpty();
            try(EchoAccount b=EchoAccount.decode(a.encode())){
                assert b.mode==EchoRoute.Mode.DIRECT&&Arrays.equals(a.password,b.password);
            }
        }
    }
    static Master prior(boolean proxy){
        Master old=new Master("N0ABC",Destination.echoCode("123456"),new byte[0],new Master.Listener(){
            public void online(){}
            public void audio(int from,byte[] bytes){throw new AssertionError();}
            public void failed(String reason){throw new AssertionError();}
        });
        old.el.route(proxy);old.el.online("K1XYZ-R");old.el.offline();
        return old;
    }
    static void recovery()throws Exception{
        EchoRoute.Mode auto=EchoRoute.Mode.AUTO;
        Master previous=prior(true);
        previous.el.completed(EchoPeer.State.CLOSED);
        Master next=new Master("N0ABC",previous.tg,new byte[0],new EchoLinkTest());
        assert next.el.mode(auto)==auto;
        next.el.recoverFrom(previous);
        assert next.el.mode(auto)==EchoRoute.Mode.PROXY;
        assert next.el.mode(EchoRoute.Mode.DIRECT)==EchoRoute.Mode.DIRECT;
        assert !next.connected&&!next.enabled()&&!next.el.proxy;
        assert next.el.selectMode(auto)==EchoRoute.Mode.PROXY;
        Master retry=new Master("N0ABC",previous.tg,new byte[0],new EchoLinkTest());
        retry.el.recoverFrom(next);
        assert retry.el.mode(auto)==auto;
        for(Master changed:new Master[]{
            new Master("K1ABC",previous.tg,new byte[0],new EchoLinkTest()),
            new Master("N0ABC",Destination.echoCode("654321"),new byte[0],new EchoLinkTest()),
            new Master("N0ABC",previous.tg,new byte[0],new EchoLinkTest(){public boolean listenOnly(){return true;}})}){
            changed.el.recoverFrom(previous);
            assert changed.el.mode(auto)==auto;
        }
        for(EchoPeer.State reason:EchoPeer.State.values()){
            previous=prior(false);
            previous.el.completed(reason);
            next.el.recoverFrom(previous);
            assert next.el.mode(auto)==(reason==EchoPeer.State.EXPIRED||reason==EchoPeer.State.LOST?EchoRoute.Mode.PROXY:auto);
        }
        EchoDirectoryTest.Factory readLoss=new EchoDirectoryTest.Factory();
        readLoss.reader=new EchoPeerTest.Fixture();
        previous=prior(false);
        previous.el.completed(readLoss.run(auto));
        next.el.recoverFrom(previous);
        assert readLoss.events.equals("D+sc-.")&&next.el.mode(auto)==EchoRoute.Mode.PROXY;
        assert next.el.mode(EchoRoute.Mode.DIRECT)==EchoRoute.Mode.DIRECT;
        assert !next.enabled();
        System.out.println("PASS EchoLink Direct read loss selects trusted proxy only on subsequent Automatic recovery");
        assert RouteChange.retryable("EchoLink connection lost");
        for(EchoPeer.State loss:new EchoPeer.State[]{EchoPeer.State.EXPIRED,EchoPeer.State.LOST})
        for(int i=1;i<4;i++){
            EchoDirectoryTest.Factory f=new EchoDirectoryTest.Factory();
            f.result=loss;f.failLogout=(i&1)!=0;f.failClose=(i&2)!=0;
            try{f.run(auto);throw new AssertionError();}
            catch(java.io.IOException e){
                assert "EchoLink logout unconfirmed".equals(e.getMessage())&&!RouteChange.retryable(e.getMessage());
            }
            assert f.events.equals("D+sc-.");
        }
        System.out.println("PASS EchoLink recovery keeps confirmed proxy once, direct expiry requires cleanup, mode and identity isolation");
    }
    void interruptedLogin(boolean logout,boolean handoff)throws Exception{
        interruptedLogin(logout,handoff,0);
    }
    void interruptedLogin(boolean logout,boolean handoff,int cut)throws Exception{
        interruptedLogin(logout,handoff,cut,EchoRoute.Mode.AUTO);
    }
    void interruptedLogin(boolean logout,boolean handoff,int cut,EchoRoute.Mode mode)throws Exception{
        interruptedLogin(logout,handoff,cut,mode,false);
    }
    void interruptedLogin(boolean logout,boolean handoff,int cut,EchoRoute.Mode mode,boolean cellular)throws Exception{
        try(ServerSocket server=new ServerSocket(0,1,ip("127.0.0.1"));
            EchoAccount a=new EchoAccount(mode,"example.invalid",ascii("x"),ascii("example"))){
            server.setSoTimeout(3000);
            FutureTask<Void> task=new FutureTask<>(()->{
                try(Socket s=server.accept()){
                    s.setSoTimeout(3000);
                    var in=s.getInputStream();var out=s.getOutputStream();
                    if(cut==5||cut==6){
                        if(cut==6)out.write(ascii("123"));
                        s.shutdownOutput();
                        assert in.read()==-1:"proxy login before full nonce";
                        return null;
                    }
                    out.write(ascii("12345678"));
                    EchoProxyTest.expect(in,EchoProxyFrameTest.hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                    if(logout){
                        EchoSessionTest.directory(in,out,0);
                        // Lose the listing and the ability to sign out.
                        EchoProxyTest.expect(in,EchoProxyFrameTest.hex("01c000020100000000"));
                        out.write(EchoProxyFrameTest.hex("04000000000400000000000000"));
                        assert Arrays.equals(ascii("s"),EchoSessionTest.message(in,2,null));
                    }else{
                        EchoProxyTest.expect(in,EchoProxyFrameTest.hex("01c000020100000000"));
                        if(cut==1)return null; // Never opened the directory socket.
                        if(cut==4){out.write(new byte[]{4,0});return null;} // Partial status.
                        if(cut==7){out.write(hex("070000000001000000"));return null;} // Missing refusal reason.
                        out.write(EchoProxyFrameTest.hex("04000000000400000000000000"));
                        assert EchoSessionTest.message(in,2,null)[0]=='l';
                        if(cut==2||cut==3){
                            if(cut==3)out.write(EchoProxyFrame.pack(2,null,ascii("O")));
                            out.write(EchoProxyFrame.pack(3,null,new byte[0]));
                        }
                    }
                    if(handoff)master.disconnect();
                }
                return null;
            });
            new Thread(task).start();
            master=new Master("N0ABC",Destination.echoCode("123456"),a.encode(),this);
            if(cellular){
                // Android moved a working Direct session to IPv6-only data.
                // No proxy preference from that earlier session.
                Master old=prior(false);
                master.el.recoverFrom(old);
                old.el.completed(EchoPeer.State.CLOSED);
                assert master.el.mode(a.mode)==mode;
            }else if(cut==1||cut>=5){
                Master old=prior(false);
                master.el.recoverFrom(old);
                old.el.completed(EchoPeer.State.LOST);
                assert master.el.mode(a.mode)==EchoRoute.Mode.PROXY;
            }else master.el.recoverFrom(prior(true));
            try{
                InetSocketAddress endpoint=new InetSocketAddress(ip("127.0.0.1"),server.getLocalPort());
                master.el.run((account,listener)->{
                    if(!cellular)return new EchoSession(master.call,"Local",true,listener,ip("192.0.2.1"),endpoint);
                    if(cut>=5)return EchoSession.resolved(master.call,"Local",true,listener,
                        new InetAddress[]{InetAddress.getByName("64:ff9b::c000:201")},endpoint);
                    // A carrier-specific prefix requires a separate A lookup for the proxy protocol.
                    InetAddress v6=InetAddress.getByName("2001:db8::c000:201"),v4=ip("192.0.2.1");
                    SessionDns dns=new SessionDns((host,ipv4,result)->{
                        assert host.equals("servers.echolink.org");
                        result.complete(new InetAddress[]{ipv4?v4:v6});
                        return ()->{};
                    },500);
                    return EchoSession.lookup(master.call,"Local",true,listener,endpoint,dns);
                });
                if(cellular)assert stages.contains(EchoLink.Stage.PROXY)&&!stages.contains(EchoLink.Stage.DIRECT);
            }finally{task.get(5,TimeUnit.SECONDS);}
            assert !master.connected&&!master.enabled()&&remote==null;
            if((cut==1||cut==5)&&mode==EchoRoute.Mode.AUTO){
                var sink=new EchoLinkTest();
                Master next=sink.master=new Master("N0ABC",master.tg,a.encode(),sink);
                next.el.recoverFrom(master);
                assert next.el.mode(a.mode)==EchoRoute.Mode.AUTO:"proxy preference used twice";
                // Drive the replacement as NetworkWatch would. Stop at a definite
                // negative directory reply to keep the test entirely on loopback.
                Inet4Address local=ip("127.0.0.1");
                try(ServerSocket direct=new ServerSocket(0,1,local)){
                    direct.setSoTimeout(3000);
                    FutureTask<Void> reply=new FutureTask<>(()->{
                        try(Socket peer=direct.accept()){
                            peer.setSoTimeout(2000);
                            var input=peer.getInputStream();
                            expect(input,ascii("lN0ABC"));
                            for(int lines=0;lines<3;){int b=input.read();assert b>=0;if(b==13)lines++;}
                            peer.getOutputStream().write(ascii("NO"));
                        }
                        return null;
                    });
                    new Thread(reply).start();
                    next.el.run((account,listener)->new EchoSession(next.call,"Local",true,listener,
                        List.of(local),new InetSocketAddress(local,server.getLocalPort()),
                        EchoSession::now,InetAddress::getAllByName,direct.getLocalPort()));
                    reply.get(4,TimeUnit.SECONDS);
                    assert sink.stages.contains(EchoLink.Stage.DIRECT)&&!sink.stages.contains(EchoLink.Stage.PROXY);
                    assert "EchoLink directory rejected login".equals(sink.error):sink.error;
                }
            }
            if(handoff){
                assert error==null;
                // The first replacement may itself be retired before the old
                // radio thread reports its result. No replacement may sign in.
                for(int i=0;i<2;i++){
                    Master old=master;
                    master=new Master("N0ABC",old.tg,a.encode(),this);
                    master.el.recoverFrom(old);
                    master.el.run((account,listener)->{throw new AssertionError("handoff repeated login");});
                    assert (logout?"EchoLink logout unconfirmed":"EchoLink login unconfirmed").equals(error):error;
                    error=null;
                }
                return;
            }
            boolean retry=(cut==1||cut==5)&&mode==EchoRoute.Mode.AUTO;
            assert RouteChange.retryable(error)==retry:"unexpected recovery for "+mode+" cut "+cut+": "+error;
            String expected=logout?"EchoLink logout unconfirmed":retry?"EchoLink proxy disconnected before login":
                cut==1||cut>=4?"EchoLink proxy failed before station login":
                cut==0?"EchoLink proxy disconnected during login":"EchoLink proxy returned an incomplete login reply";
            assert expected.equals(error):error;
            if(cut==4||cut==6||cut==7){
                // A network change may have already queued another worker
                // before the old worker's failure reaches the screen.
                for(int i=0;i<2;i++){
                    Master old=master;
                    error=null;
                    master=new Master("N0ABC",old.tg,a.encode(),this);
                    master.el.recoverFrom(old);
                    master.el.run((account,listener)->{throw new AssertionError("repeated partial proxy login "+cut);});
                    assert expected.equals(error):error;
                }
            }
            server.setSoTimeout(100);
            try(Socket extra=server.accept()){throw new AssertionError("unexpected retry");}
            catch(java.net.SocketTimeoutException expectedTimeout){}
        }
    }
    void directReason(int scenario,String expected)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,3,local);
            EchoAccount a=new EchoAccount(EchoRoute.Mode.DIRECT,"",ascii("x"),new byte[0])){
            server.setSoTimeout(3000);
            FutureTask<Void> task=new FutureTask<>(()->{
                for(int step=0;step<(scenario>=3?3:1);step++)try(Socket s=server.accept()){
                    s.setSoTimeout(2000);
                    var in=s.getInputStream();var out=s.getOutputStream();
                    if(step==1){
                        assert in.read()=='s';
                        if(scenario==5)continue; // EOF during read-only station listing
                        String note=scenario==3?"Incorrect password":"Call being validated";
                        out.write(ascii(EchoDirectoryTest.listing.replace("Notice",note+" secret")));
                    }else{
                        EchoProxyTest.expect(in,ascii("lN0ABC"));
                        for(int returns=0;returns<3;){int b=in.read();assert b>=0;if(b==13)returns++;}
                        out.write(ascii(scenario==0?"":scenario==1?"O":scenario==2?"NO":"OK"));
                    }
                }
                return null;
            });
            new Thread(task).start();
            master=new Master("N0ABC",Destination.echoCode("123456"),a.encode(),this);
            try{
                master.el.run((account,listener)->new EchoSession(master.call,"Local",true,listener,
                    List.of(local),null,EchoSession::now,InetAddress::getAllByName,server.getLocalPort(),
                    station->{throw new AssertionError("dial after login error");}));
            }finally{task.get(4,TimeUnit.SECONDS);}
            assert expected.equals(error)&&RouteChange.retryable(error)==(scenario==5)&&!master.connected:error;
            List<EchoLink.Stage> path=new ArrayList<>(List.of(EchoLink.Stage.RESOLVE,EchoLink.Stage.DIRECT,EchoLink.Stage.LOGIN));
            if(scenario>=3)path.add(EchoLink.Stage.LIST);
            assert stages.equals(path):stages;
            server.setSoTimeout(100);
            try(Socket extra=server.accept()){throw new AssertionError("unexpected second login");}
            catch(SocketTimeoutException expectedTimeout){}
        }
    }
    void directHandoff(String reply,String expectedReason)throws Exception{
        boolean success=reply.equals("OK");
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,2,local);
            EchoAccount a=new EchoAccount(EchoRoute.Mode.DIRECT,"",ascii("x"),new byte[0])){
            server.setSoTimeout(3000);
            master=new Master("N0ABC",Destination.echoCode("123456"),a.encode(),this);
            FutureTask<Void> worker=new FutureTask<>(()->{
                master.el.run((account,listener)->new EchoSession(master.call,"Local",true,listener,
                    Collections.singletonList(local),null,EchoSession::now,InetAddress::getAllByName,server.getLocalPort()));
                return null;
            });
            new Thread(worker).start();
            EchoLinkTest replacement=new EchoLinkTest();
            Master next=new Master(master.call,master.tg,a.encode(),replacement);
            FutureTask<Void> retry=new FutureTask<>(()->{
                next.el.run((account,listener)->{throw new UnknownHostException();});
                return null;
            });
            try(Socket login=server.accept()){
                login.setSoTimeout(3000);
                var in=login.getInputStream();
                EchoProxyTest.expect(in,ascii("lN0ABC"));
                for(int n=0;n<3;){int c=in.read();assert c>=0;if(c==13)n++;}
                master.disconnect();
                next.el.recoverFrom(master);
                new Thread(retry).start();
                try{retry.get(100,TimeUnit.MILLISECONDS);throw new AssertionError("login overlap");}
                catch(TimeoutException expected){}
                login.getOutputStream().write(ascii(reply));
            }
            if(success)try(Socket logout=server.accept()){
                logout.setSoTimeout(3000);
                var in=logout.getInputStream();
                EchoProxyTest.expect(in,ascii("lN0ABC"));
                EchoProxyTest.expect(in,new byte[]{-84,-84,120,13});
                EchoProxyTest.expect(in,ascii("OFF-V3.40\rRelay\r"));
                logout.getOutputStream().write(ascii("OK"));
            }
            worker.get(3,TimeUnit.SECONDS);retry.get(3,TimeUnit.SECONDS);
            assert error==null&&!master.connected&&!next.connected;
            assert expectedReason.equals(replacement.error):replacement.error;
        }
    }
    static void listingHandoff(boolean acknowledgeClose)throws Exception{
        var local=ip("127.0.0.1");
        try(var server=new ServerSocket(0,1,local);
            var a=new EchoAccount(EchoRoute.Mode.PROXY,"example.invalid",ascii("x"),ascii("example"))){
            server.setSoTimeout(3000);
            var prior=new EchoLinkTest();
            Master old=prior.master=new Master("N0ABC",Destination.echoCode("123456"),a.encode(),prior);
            var worker=new FutureTask<Void>(()->{
                old.el.run((account,listener)->new EchoSession(old.call,"Local",true,listener,
                    ip("192.0.2.1"),new InetSocketAddress(local,server.getLocalPort())));
                return null;
            });
            Thread first=new Thread(worker);first.setDaemon(true);first.start();
            try(var s=server.accept()){
                s.setSoTimeout(3000);
                var in=s.getInputStream();var out=s.getOutputStream();
                out.write(ascii("12345678"));
                expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                EchoSessionTest.directory(in,out,0);
                expect(in,hex("01c000020100000000"));
                out.write(hex("04000000000400000000000000"));
                expect(in,EchoProxyFrame.pack(2,null,ascii("s")));
                var replacement=new EchoLinkTest();
                Master next=replacement.master=new Master(old.call,old.tg,a.encode(),replacement);
                next.el.recoverFrom(old);
                CountDownLatch opened=new CountDownLatch(1);
                FutureTask<Void> retry=new FutureTask<>(()->{
                    next.el.run((account,listener)->{
                        opened.countDown();throw new UnknownHostException();
                    });
                    return null;
                });
                old.disconnect();
                Thread second=new Thread(retry);second.setDaemon(true);second.start();
                byte[] close=hex("030000000000000000");
                expect(in,close);
                assert !opened.await(100,TimeUnit.MILLISECONDS);
                if(acknowledgeClose){
                    out.write(close);
                    EchoSessionTest.directory(in,out,2);
                }else{
                    // A trickle of data cannot renew the cancelled command.
                    for(int i=0;i<3;i++){
                        Thread.sleep(250);
                        out.write(EchoProxyFrame.pack(2,null,ascii("...")));
                    }
                }
                worker.get(1500,TimeUnit.MILLISECONDS);retry.get(1,TimeUnit.SECONDS);
                assert in.read()==-1&&prior.error==null;
                assert !next.connected&&opened.getCount()==(acknowledgeClose?0:1);
                if(!acknowledgeClose)assert "EchoLink logout unconfirmed".equals(replacement.error);
            }finally{old.disconnect();}
        }
    }
    static void proxyLogoutRace(boolean linked)throws Exception{
        var local=ip("127.0.0.1");
        try(var server=new ServerSocket(0,1,local);
            var a=new EchoAccount(EchoRoute.Mode.PROXY,"example.invalid",ascii("x"),ascii("example"))){
            server.setSoTimeout(3000);
            var listen=new EchoLinkTest(){public void online(){}};
            Master old=new Master("N0ABC",Destination.echoCode("123456"),a.encode(),listen);
            var worker=new FutureTask<Void>(()->{
                old.el.run((account,listener)->new EchoSession(old.call,"Local",true,listener,
                    ip("192.0.2.1"),new InetSocketAddress(local,server.getLocalPort())));
                return null;
            });
            new Thread(worker).start();
            try(var s=server.accept()){
                s.setSoTimeout(3000);
                var in=s.getInputStream();var out=s.getOutputStream();
                out.write(ascii("12345678"));
                expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                EchoSessionTest.directory(in,out,0);EchoSessionTest.directory(in,out,1);
                var station=ip("192.0.2.15");
                expect(in,EchoProxyFrame.pack(6,station,EchoControl.hello("N0ABC","Local")));
                if(linked)out.write(EchoProxyFrame.pack(6,station,EchoPeerTest.hello));
                out.write(EchoProxyFrame.pack(6,station,EchoPeerTest.bye));
                expect(in,EchoProxyFrame.pack(1,ip("192.0.2.1"),new byte[0]));
                out.write(hex("04000000000400000000000000"));
                assert new String(EchoSessionTest.message(in,2,null),"ISO-8859-1").contains("OFF-V");
                assert (old.el.stage==EchoLink.Stage.ENDING)==linked;
                assert !old.connected&&!old.enabled()&&!old.unlockGroup(old.tg,60,false)&&!old.reserve():
                    "PTT still available after node departure during logout";
                // Hold the logout reply until the replacement starts.
                old.disconnect();
                var replacement=new EchoLinkTest();
                var next=new Master(old.call,old.tg,a.encode(),replacement);
                next.el.recoverFrom(old);
                CountDownLatch started=new CountDownLatch(1);
                var retry=new FutureTask<Void>(()->{
                    started.countDown();
                    next.el.run((account,listener)->{throw new AssertionError("redial");});
                    return null;
                });
                new Thread(retry).start();
                assert started.await(2,TimeUnit.SECONDS);
                try{retry.get(40,TimeUnit.MILLISECONDS);throw new AssertionError("overlap");}catch(TimeoutException ok){}
                out.write(EchoProxyFrame.pack(2,null,ascii("OK")));
                expect(in,hex("030000000000000000"));
                out.write(hex("030000000000000000"));
                worker.get(3,TimeUnit.SECONDS);retry.get(3,TimeUnit.SECONDS);
                assert (linked?"EchoLink station disconnected":"EchoLink station declined").equals(replacement.error):replacement.error;
            }
        }
    }
    static void terminalRace()throws Exception{
        for(boolean proxy:new boolean[]{false,true})for(boolean linked:new boolean[]{false,true})
        for(boolean cancelDuringPoll:new boolean[]{false,true}){
            Master old=prior(proxy);
            EchoLinkTest listener=new EchoLinkTest();
            try(EchoAccount account=new EchoAccount(EchoRoute.Mode.AUTO,"example.invalid",ascii("x"),ascii("example"));
                EchoPeer peer=new EchoPeerTest.Fixture().peer){
                Master pending=new Master("N0ABC",old.tg,account.encode(),listener);
                pending.el.recoverFrom(old);
                EchoPeer.State state=EchoSession.runMedia(peer,!proxy,true,old.el::running,()->{
                    long now=EchoSession.now();
                    byte[] hello=EchoPeerTest.hello,bye=EchoPeerTest.bye;
                    if(linked)peer.receive(true,hello,hello.length,now);
                    peer.receive(true,bye,bye.length,now);
                    if(cancelDuringPoll)old.disconnect();
                });
                assert state==(linked?EchoPeer.State.LEFT:EchoPeer.State.REFUSED):state;
                if(!cancelDuringPoll)old.disconnect();
                old.el.completed(state);
                pending.el.run((a,l)->{throw new AssertionError("redial after "+state);});
                assert (linked?"EchoLink station disconnected":"EchoLink station declined").equals(listener.error);
                assert !pending.connected&&!pending.enabled()&&!RouteChange.retryable(listener.error);
            }
        }
        System.out.println("PASS EchoLink departure and refusal survive cancellation during poll or logout on both paths");
    }
    static void queuedProxy(){
        for(int skip=0;skip<=3;skip++)for(boolean late:new boolean[]{false,true}){
            Master old=prior(true),next=old;
            if(!late)old.el.completed(EchoPeer.State.CLOSED);
            for(int i=0;i<=skip;i++){
                Master incoming=new Master("N0ABC",old.tg,new byte[0],new EchoLinkTest());
                next.disconnect();
                incoming.el.recoverFrom(next);
                next=incoming;
            }
            if(late)old.el.completed(EchoPeer.State.CLOSED);
            assert next.el.mode(EchoRoute.Mode.AUTO)==EchoRoute.Mode.PROXY:"lost proxy after "+skip+" skipped workers";
            assert next.el.mode(EchoRoute.Mode.DIRECT)==EchoRoute.Mode.DIRECT;
            assert !next.enabled()&&!next.connected&&!next.el.proxy;
        }
        System.out.println("PASS EchoLink last confirmed proxy survives up to three cancelled pending workers");
    }
    static void queuedRecovery()throws Exception{
        int count=0;
        for(EchoPeer.State result:EchoPeer.State.values())for(int skip=0;skip<4;skip++){
            Master old=prior(false),next=old;
            for(int i=0;i<=skip;i++){
                Master incoming=new Master("N0ABC",old.tg,new byte[0],new EchoLinkTest());
                incoming.el.recoverFrom(next);
                next.disconnect();
                next=incoming;
            }
            // Android can queue several replacements while Direct waits
            // for its logout response. Only the last worker gets to dial.
            assert next.el.mode(EchoRoute.Mode.AUTO)==EchoRoute.Mode.AUTO;
            old.el.completed(result);
            boolean lost=result==EchoPeer.State.EXPIRED||result==EchoPeer.State.LOST;
            assert next.el.mode(EchoRoute.Mode.AUTO)==(lost?EchoRoute.Mode.PROXY:EchoRoute.Mode.AUTO):
                "late "+result+" skipped "+skip;
            assert next.el.mode(EchoRoute.Mode.DIRECT)==EchoRoute.Mode.DIRECT;
            assert next.el.mode(EchoRoute.Mode.PROXY)==EchoRoute.Mode.PROXY;
            assert !next.enabled()&&!next.connected;
            count++;
        }
        System.out.println("PASS "+count+" EchoLink late Direct outcomes across queued network changes, explicit modes and locked PTT");
    }
    void verify(int recovery)throws Exception{
        try(ServerSocket server=new ServerSocket(0,1,ip("127.0.0.1"));
            EchoAccount a=new EchoAccount(recovery==0?EchoRoute.Mode.PROXY:EchoRoute.Mode.AUTO,"example.invalid",ascii("x"),ascii("example"))){
            server.setSoTimeout(4000);
            FutureTask<Void> task=new FutureTask<>(()->{EchoSessionTest.serve(server);return null;});
            new Thread(task).start();
            byte[] profile=a.encode();
            master=new Master("N0ABC",Destination.echoCode("123456"),profile,this);
            Arrays.fill(profile,(byte)0);
            if(recovery!=0){
                Master old=prior(recovery==1||recovery==5);
                // The new proxy listing changes address and capitalization,
                // but still identifies the same repeater.
                String earlier=EchoDirectoryTest.listing.replace("192.0.2.15","192.0.2.88").replace("K1XYZ-R","k1xyz-r");
                old.el.selectedStation(EchoDirectory.lookup(ascii(earlier),"123456").call);
                if(recovery>=3){
                    Master skipped=new Master("N0ABC",old.tg,new byte[0],new EchoLinkTest());
                    skipped.el.recoverFrom(old);
                    master.el.recoverFrom(skipped);
                    skipped.disconnect();
                    old.el.completed(recovery==5?EchoPeer.State.CLOSED:recovery==3?EchoPeer.State.LOST:EchoPeer.State.EXPIRED);
                }else{
                    old.el.completed(recovery==1?EchoPeer.State.CLOSED:EchoPeer.State.EXPIRED);
                    master.el.recoverFrom(old);
                }
                assert master.el.mode(a.mode)==EchoRoute.Mode.PROXY;
            }
            try{
                master.el.run((account,listener)->new EchoSession(master.call,"Local",master.listenOnly,listener,
                    ip("192.0.2.1"),InetSocketAddress.createUnresolved("127.0.0.1",server.getLocalPort())));
            }finally{task.get(5,TimeUnit.SECONDS);}
            assert "EchoLink station disconnected".equals(error):error;
            assert !master.connected&&!master.enabled()&&"K1XYZ-R".equals(remote);
            assert blocks==4&&ends==1&&peak>500;
            assert stages.equals(List.of(EchoLink.Stage.RESOLVE,EchoLink.Stage.PROXY,
                EchoLink.Stage.LOGIN,EchoLink.Stage.LIST,EchoLink.Stage.DIAL,EchoLink.Stage.ENDING)):stages;
        }
    }
    // A server can revoke access after registration, even during speech.
    static void activeDrop(int reason,boolean transmit)throws Exception{
        CountDownLatch keyed=new CountDownLatch(1);
        EchoLinkTest listener=new EchoLinkTest(){
            public void online(){
                if(!transmit)return;
                try{
                    assert master.unlockGroup(master.tg,60,true)&&master.reserve();
                    assert new Press(master,()->true,60).put(EchoLink.pack(new short[320]));
                    keyed.countDown();
                }catch(Exception failed){throw new AssertionError(failed);}
            }
        };
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,1,local);
            EchoAccount a=new EchoAccount(EchoRoute.Mode.PROXY,"example.invalid",ascii("x"),ascii("example"))){
            server.setSoTimeout(3000);
            Master m=listener.master=new Master("N0ABC",Destination.echoCode("123456"),a.encode(),listener);
            Master queued=new Master("N0ABC",m.tg,a.encode(),listener);
            queued.el.recoverFrom(m);
            FutureTask<Void> task=new FutureTask<>(()->{
                try(Socket s=server.accept()){
                    s.setSoTimeout(3000);
                    var in=s.getInputStream();var out=s.getOutputStream();
                    out.write(ascii("12345678"));
                    expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                    EchoSessionTest.directory(in,out,0);EchoSessionTest.directory(in,out,1);
                    InetAddress station=ip("192.0.2.15");
                    expect(in,EchoProxyFrame.pack(6,station,EchoControl.hello("N0ABC","Local")));
                    out.write(EchoProxyFrame.pack(6,station,EchoPeerTest.hello));
                    if(transmit)assert keyed.await(2,TimeUnit.SECONDS);
                    else out.write(EchoProxyFrame.pack(5,station,EchoPeerTest.voice(0)));
                    if(reason!=0)out.write(EchoProxyFrame.pack(EchoProxyFrame.SYSTEM,null,new byte[]{(byte)reason}));
                    s.shutdownOutput();
                    while(in.read()!=-1){} // Drain cleanup without acknowledging logout.
                }
                return null;
            });
            new Thread(task).start();
            try{
                m.el.run((account,l)->new EchoSession(m.call,"Local",false,l,
                    ip("192.0.2.1"),new InetSocketAddress(local,server.getLocalPort())));
            }finally{task.get(5,TimeUnit.SECONDS);}
            assert !m.connected&&!m.enabled()&&!m.reserve();
            assert listener.blocks==(transmit?0:4)&&listener.ends==(transmit?0:1):listener.blocks+"/"+listener.ends;
            String expected=(reason==0?"EchoLink proxy disconnected":reason==1?
                "EchoLink proxy password rejected":"EchoLink proxy access denied")+", logout unconfirmed";
            assert expected.equals(listener.error)&&!RouteChange.retryable(listener.error):listener.error;
            listener.error=null;
            queued.el.run((account,l)->{throw new AssertionError("repeated unconfirmed login");});
            assert expected.equals(listener.error):listener.error;
        }
    }
    void deniedProxy(int reason)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,1,local);
            EchoAccount a=new EchoAccount(EchoRoute.Mode.AUTO,"example.invalid",ascii("x"),ascii("example"))){
            server.setSoTimeout(3000);
            master=new Master("N0ABC",Destination.echoCode("123456"),a.encode(),this);
            master.el.recoverFrom(prior(true));
            Master queued=new Master("N0ABC",master.tg,a.encode(),this);
            queued.el.recoverFrom(master);
            FutureTask<Void> task=new FutureTask<>(()->{
                try(Socket s=server.accept()){
                    s.setSoTimeout(3000);
                    var in=s.getInputStream();var out=s.getOutputStream();
                    if(reason==0)out.write(new byte[8]);
                    else{
                        out.write(ascii("12345678"));
                        expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                        expect(in,hex("01c000020100000000"));
                        out.write(EchoProxyFrame.pack(EchoProxyFrame.SYSTEM,null,new byte[]{(byte)reason}));
                    }
                    assert in.read()==-1:"unexpected data after proxy refusal";
                }
                return null;
            });
            new Thread(task).start();
            try{
                master.el.run((account,l)->new EchoSession(master.call,"Local",true,l,
                    ip("192.0.2.1"),new InetSocketAddress(local,server.getLocalPort())));
            }finally{task.get(5,TimeUnit.SECONDS);}
            String expected=reason==0?"Invalid EchoLink proxy challenge":reason==1?
                "EchoLink proxy password rejected":"EchoLink proxy access denied";
            assert expected.equals(error)&&!RouteChange.retryable(error):error;
            error=null;
            queued.el.run((account,l)->{throw new AssertionError("queued worker repeated denied login");});
            assert expected.equals(error)&&!queued.connected&&!queued.enabled():error;
            error=null;
            Master manual=new Master("N0ABC",master.tg,a.encode(),this);
            manual.el.run((account,l)->{throw new UnknownHostException();});
            assert "EchoLink network unavailable".equals(error)&&RouteChange.retryable(error):error;
        }
    }
    void unreachable()throws Exception{
        try(EchoAccount a=new EchoAccount(EchoRoute.Mode.DIRECT,"",ascii("x"),new byte[0])){
            master=new Master("N0ABC",Destination.echoCode("123456"),a.encode(),this);
            master.el.run((account,listener)->{
                throw new EchoDirectory.Direct.Unreachable(new java.io.IOException("private details"));
            });
            assert "EchoLink directory unreachable".equals(error)&&RouteChange.retryable(error):error;
        }
    }
    // Android can queue a new worker while an already parsed directory
    // result waits for the final logout acknowledgement.
    void decisionHandoff(String listing,String reason,boolean cancel,boolean fallback)throws Exception{
        decisionHandoff(listing,reason,cancel,fallback,false);
    }
    void decisionHandoff(String listing,String reason,boolean cancel,boolean fallback,boolean resolved)throws Exception{
        decisionHandoff(listing,reason,cancel,fallback,resolved,null);
    }
    void decisionHandoff(String listing,String reason,boolean cancel,boolean fallback,boolean resolved,
                         EchoSession.DirectMedia injected)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,3,local);
            EchoAccount account=new EchoAccount(EchoRoute.Mode.AUTO,"example.invalid",ascii("x"),ascii("example"))){
            server.setSoTimeout(3000);
            master=new Master("N0ABC",Destination.echoCode("123456"),account.encode(),this);
            if(resolved&&!fallback){
                Master previous=new Master(master.call,master.tg,account.encode(),new EchoLinkTest());
                previous.el.selectedStation("K1XYZ-R");
                master.el.recoverFrom(previous);
            }
            FutureTask<Void> worker=new FutureTask<>(()->{
                master.el.run((a,l)->new EchoSession(master.call,"Local",true,l,
                    Collections.singletonList(local),new InetSocketAddress(local,server.getLocalPort()),
                    EchoSession::now,InetAddress::getAllByName,server.getLocalPort(),
                    injected!=null?injected:station->{
                        if(resolved&&fallback)throw new BindException();
                        throw new AssertionError("unexpected media probe");
                    }));
                return null;
            });
            Thread first=new Thread(worker);first.setDaemon(true);first.start();
            EchoLinkTest replacement=new EchoLinkTest();
            Master next=new Master(master.call,master.tg,account.encode(),replacement);
            Runnable handoff=()->{
                next.el.recoverFrom(master);
                if(cancel)master.disconnect();
            };
            for(int step=0;step<3;step++)try(Socket s=server.accept()){
                s.setSoTimeout(2000);
                var in=s.getInputStream();var out=s.getOutputStream();
                if(step==1){
                    assert in.read()=='s';
                    // A truncated Direct list is safe to retry after logout.
                    if(!fallback)out.write(ascii(listing));
                    else if(resolved)out.write(ascii(EchoDirectoryTest.listing));
                }else{
                    expect(in,ascii("lN0ABC"));
                    expect(in,new byte[]{-84,-84,120,13});
                    if(step==2){
                        expect(in,ascii("OFF-V3.40\rRelay\r"));
                        if(!fallback)handoff.run();
                    }else for(int cr=0;cr<2;){int b=in.read();assert b>=0;if(b==13)cr++;}
                    out.write(ascii("OK"));
                }
            }
            if(fallback)try(Socket proxy=server.accept()){
                proxy.setSoTimeout(2500);
                var in=proxy.getInputStream();var out=proxy.getOutputStream();
                out.write(ascii("12345678"));
                expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                EchoSessionTest.directory(in,out,0,local);
                EchoSessionTest.directory(in,out,1,local,listing,()->{});
                EchoSessionTest.directory(in,out,2,local,listing,handoff);
                assert in.read()==-1;
            }
            worker.get(3,TimeUnit.SECONDS);
            assert master.el.proxy==fallback;

            assert cancel?error==null:reason.equals(error):error;
            next.el.run((a,l)->{throw new AssertionError("reopened after "+reason);});
            assert reason.equals(replacement.error)&&!next.enabled()&&!next.connected:replacement.error;
            EchoLinkTest retry=new EchoLinkTest();
            Master manual=new Master(master.call,master.tg,account.encode(),retry);
            manual.el.run((a,l)->{throw new UnknownHostException();});
            assert "EchoLink network unavailable".equals(retry.error);
        }
    }
    static void decisions()throws Exception{
        String data=EchoDirectoryTest.listing;
        for(boolean fallback:new boolean[]{false,true})for(boolean cancel:new boolean[]{true,false}){
            new EchoLinkTest().decisionHandoff(data.replace("K1XYZ-R","K1XYZ-L"),
                "EchoLink station changed. Check the destination before reconnecting.",cancel,fallback,true);
            new EchoLinkTest().decisionHandoff(data.replace("Notice","Incorrect password"),"EchoLink station password rejected",cancel,fallback);
            new EchoLinkTest().decisionHandoff(data.replace("Notice","Call being validated"),"EchoLink station awaiting validation",cancel,fallback);
            new EchoLinkTest().decisionHandoff(data.replace("[ON","[BUSY"),"EchoLink station busy",cancel,fallback);
            new EchoLinkTest().decisionHandoff(data.replace("123456","123457"),"EchoLink station offline",cancel,fallback);
        }
        System.out.println("PASS 20 EchoLink Direct and automatic proxy directory decisions survive successful logout and cancellation without blocking manual connect");
        for(boolean cancel:new boolean[]{true,false}){
            new EchoLinkTest().decisionHandoff(data,"EchoLink direct UDP connection did not close",cancel,false,false,station->{
                IOException failure=new BindException();
                failure.addSuppressed(new IOException("control channel close failed"));
                throw failure;
            });
        }
        System.out.println("PASS EchoLink failed UDP cleanup stops queued handoff through logout and cancellation, manual retry available");
    }
    void earlyClose(int cut,boolean logout)throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,1,local);
            EchoAccount account=new EchoAccount(EchoRoute.Mode.PROXY,"example.invalid",ascii("x"),ascii("example"))){
            server.setSoTimeout(3000);
            master=new Master("N0ABC",Destination.echoCode("123456"),account.encode(),this);
            FutureTask<Void> worker=new FutureTask<>(()->{
                master.el.run((a,l)->new EchoSession(master.call,"Local",true,l,local,
                    new InetSocketAddress(local,server.getLocalPort())));
                return null;
            });
            Thread first=new Thread(worker);first.setDaemon(true);first.start();
            try(Socket proxy=server.accept()){
                proxy.setSoTimeout(3000);
                var in=proxy.getInputStream();var out=proxy.getOutputStream();
                out.write(ascii("12345678"));
                expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                EchoSessionTest.directory(in,out,0,local);
                expect(in,EchoProxyFrame.pack(1,local,new byte[0]));
                out.write(hex("04000000000400000000000000"));
                assert Arrays.equals(EchoSessionTest.message(in,2,null),ascii("s"));
                if(cut>0)out.write(EchoProxyFrame.pack(2,null,ascii(EchoDirectoryTest.listing.substring(0,cut))));
                out.write(hex("030000000000000000"));
                // A list can include the target record before it is complete.
                // Only logout may follow, never a station probe.
                if(logout){
                    EchoSessionTest.directory(in,out,2,local);
                    assert in.read()==-1;
                }else expect(in,EchoProxyFrame.pack(1,local,new byte[0]));
            }
            worker.get(4,TimeUnit.SECONDS);
            assert !master.connected&&!master.enabled()&&remote==null;
            String expected=logout?"EchoLink station list interrupted":"EchoLink logout unconfirmed";
            assert expected.equals(error)&&RouteChange.retryable(error)==logout:cut+" "+error;
            EchoLinkTest replacement=new EchoLinkTest();
            Master next=new Master(master.call,master.tg,account.encode(),replacement);
            next.el.recoverFrom(master);
            if(!logout){
                next.el.run((a,l)->{throw new AssertionError("retried without logout");});
                assert expected.equals(replacement.error):replacement.error;
                return;
            }
            replacement.master=next;
            FutureTask<Void> retry=new FutureTask<>(()->{
                next.el.run((a,l)->new EchoSession(next.call,"Local",true,l,local,
                    new InetSocketAddress(local,server.getLocalPort())));
                return null;
            });
            Thread again=new Thread(retry);again.setDaemon(true);again.start();
            try(Socket proxy=server.accept()){
                proxy.setSoTimeout(3000);
                var in=proxy.getInputStream();var out=proxy.getOutputStream();
                out.write(ascii("12345678"));
                expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                EchoSessionTest.directory(in,out,0,local);
                String busy=EchoDirectoryTest.listing.replace("[ON","[BUSY");
                EchoSessionTest.directory(in,out,1,local,busy,()->{});
                EchoSessionTest.directory(in,out,2,local);
                assert in.read()==-1;
            }
            retry.get(4,TimeUnit.SECONDS);
            assert "EchoLink station busy".equals(replacement.error)&&!RouteChange.retryable(replacement.error);
        }
    }
    static void earlyCloses()throws Exception{
        int length=EchoDirectoryTest.listing.length();
        for(int cut:new int[]{0,1,6,37,length-3,length-2,length-1})
            for(boolean logout:new boolean[]{true,false})new EchoLinkTest().earlyClose(cut,logout);
        System.out.println("PASS 14 partial EchoLink proxy lists, no probe, recovery only after confirmed logout");
    }
    static void cancelAtLogin(boolean proxy)throws Exception{
        var listener=new EchoLinkTest(){
            public void echoProgress(){
                super.echoProgress();
                if(master.el.stage==EchoLink.Stage.LOGIN)master.disconnect();
            }
        };
        var local=ip("127.0.0.1");
        try(var server=new ServerSocket(0,1,local);
            var account=new EchoAccount(proxy?EchoRoute.Mode.PROXY:EchoRoute.Mode.DIRECT,
                proxy?"example.invalid":"",ascii("x"),proxy?ascii("example"):new byte[0])){
            server.setSoTimeout(3000);
            var first=listener.master=new Master("N0ABC",Destination.echoCode("123456"),account.encode(),listener);
            var worker=new FutureTask<Void>(()->{
                first.el.run((a,l)->new EchoSession(first.call,"Local",true,l,
                    List.of(proxy?ip("192.0.2.1"):local),new InetSocketAddress(local,server.getLocalPort()),
                    EchoSession::now,InetAddress::getAllByName,server.getLocalPort()));
                return null;
            });
            new Thread(worker).start();
            try(var connection=server.accept()){
                connection.setSoTimeout(2000);
                var in=connection.getInputStream();
                if(proxy){
                    var out=connection.getOutputStream();
                    out.write(ascii("12345678"));
                    expect(in,hex("4e304142430a185332cafcc0a948dbef30ead56cd25d"));
                    expect(in,hex("01c000020100000000"));
                    out.write(hex("04000000000400000000000000"));
                }
                assert in.read()==-1:"station login sent after cancellation, proxy="+proxy;
            }finally{worker.get(3,TimeUnit.SECONDS);}
            assert first.cancelled&&listener.stages.contains(EchoLink.Stage.LOGIN);
            var next=listener.master=new Master(first.call,first.tg,account.encode(),listener);
            next.el.recoverFrom(first);
            next.el.run((a,l)->{throw new UnknownHostException();});
            assert listener.stages.get(listener.stages.size()-1)==EchoLink.Stage.RESOLVE:"unsent login blocked retry";
        }
    }
    static void manualProxy()throws Exception{
        Inet4Address local=ip("127.0.0.1");
        for(boolean auto:new boolean[]{false,true})for(boolean only:new boolean[]{false,true}){
            try(ServerSocket directory=new ServerSocket(0,4,local);
                DatagramSocket control=new DatagramSocket(0,local);
                DatagramSocket audio=new DatagramSocket(0,local);
                EchoAccount a=new EchoAccount(auto?EchoRoute.Mode.AUTO:EchoRoute.Mode.DIRECT,
                        "fixture.invalid",ascii("x"),ascii("example"))){
                directory.setSoTimeout(4000);
                CountDownLatch online=new CountDownLatch(1);
                var events=new EchoLinkTest(){
                    public boolean listenOnly(){return only;}
                    volatile DatagramPacket probe;
                    public void online(){
                        // Hold the reader in its online callback. A queued control
                        // report must be visible without consuming it here.
                        assert !master.el.pendingMedia();
                        try{EchoPeerTest.reply(control,probe,EchoPeerTest.hello);}
                        catch(java.io.IOException e){throw new AssertionError(e);}
                        long limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
                        while(!master.el.pendingMedia()&&System.nanoTime()<limit)Thread.yield();
                        assert master.el.pendingMedia();
                        online.countDown();
                    }
                };
                Master first=events.master=new Master("N0ABC",Destination.echoCode("123456"),a.encode(),events);
                Master next=new Master(first.call,first.tg,a.encode(),events);
                FutureTask<Void> worker=new FutureTask<>(()->{
                    first.el.run((account,listener)->new EchoSession(first.call,"Local",only,listener,List.of(local),
                        account.trusted,EchoSession::now,host->{throw new AssertionError("unexpected DNS");},
                        directory.getLocalPort(),station->new EchoDirect(local,local,0,0,audio.getLocalPort(),control.getLocalPort())));
                    return null;
                });
                new Thread(worker).start();
                try{
                    EchoSessionTest.directCommand(directory,0);
                    EchoSessionTest.directCommand(directory,1);
                    DatagramPacket hello=events.probe=EchoPeerTest.read(control);
                    EchoPeerTest.reply(control,hello,EchoPeerTest.hello);
                    DatagramPacket media=EchoPeerTest.stationInfo(audio);
                    assert online.await(2,TimeUnit.SECONDS);
                    long limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
                    while(first.el.pendingMedia()&&System.nanoTime()<limit)Thread.sleep(1);
                    assert !first.el.pendingMedia();
                    assert first.el.offersProxy()==auto;
                    if(auto){
                        assert first.el.idleForProxy();
                        long turn=first.el.generation;
                        for(int burst=1;burst<=2;burst++){
                            EchoPeerTest.reply(audio,media,EchoPeerTest.voice(burst*10));
                            long timeout=Master.now()+2000;
                            while(!first.el.busy&&Master.now()<timeout)Thread.sleep(1);
                            assert first.el.busy&&!first.requestEchoProxy();
                            while(first.el.busy&&Master.now()<timeout)Thread.sleep(1);
                            assert !first.el.busy&&events.ends==burst&&events.blocks==4*burst;
                            assert first.el.idleForProxy()&&!first.requestEchoProxy():"cut off playback";
                            assert first.el.mode(EchoRoute.Mode.AUTO)==EchoRoute.Mode.AUTO;
                        }
                        while(Master.now()<first.occupiedUntil)Thread.sleep(1);
                        assert !first.el.commitProxy(turn):"used readiness from before both callers";
                        assert first.el.mode(EchoRoute.Mode.AUTO)==EchoRoute.Mode.AUTO;
                    }
                    assert first.requestEchoProxy()==auto;
                    first.disconnect();
                    assert !first.requestEchoProxy();
                    next.recoverFrom(first);
                    EchoSessionTest.directCommand(directory,2);
                    worker.get(4,TimeUnit.SECONDS);
                    assert next.el.mode(EchoRoute.Mode.AUTO)==(auto?EchoRoute.Mode.PROXY:EchoRoute.Mode.AUTO);
                    if(auto)try(ServerSocket proxy=new ServerSocket(0,1,local)){
                        proxy.setSoTimeout(3000);
                        FutureTask<Void> empty=new FutureTask<>(()->{
                            try(Socket peer=proxy.accept()){
                                peer.setSoTimeout(2000);
                                peer.shutdownOutput();
                                assert peer.getInputStream().read()==-1;
                            }
                            return null;
                        });
                        new Thread(empty).start();
                        events.master=next;
                        next.el.run((account,listener)->new EchoSession(next.call,"Local",only,listener,
                            ip("192.0.2.1"),new InetSocketAddress(local,proxy.getLocalPort())));
                        empty.get(4,TimeUnit.SECONDS);
                        assert "EchoLink proxy failed before station login".equals(events.error):events.error;
                        assert !RouteChange.retryable(events.error);
                    }
                    assert next.el.mode(EchoRoute.Mode.AUTO)==EchoRoute.Mode.AUTO;
                }finally{first.disconnect();}
            }
        }
        System.out.println("PASS EchoLink manual proxy only in Automatic, including listen-only, logout and single-use preference");
    }
    static void directOpening()throws Exception{
        Inet4Address local=ip("127.0.0.1");
        for(boolean reorder:new boolean[]{false,true}){
            var sink=new EchoLinkTest(){public void online(){}};
            Master m=sink.master=new Master("N0ABC",Destination.echoCode("123456"),new byte[0],sink);
            int[] moves={0};
            try(DatagramSocket audio=new DatagramSocket(0,local);DatagramSocket ctrl=new DatagramSocket(0,local);
                EchoDirect direct=new EchoDirect(local,local,0,0,audio.getLocalPort(),ctrl.getLocalPort());
                EchoPeer peer=new EchoPeer(direct,m.el,"N0ABC","Local","K1XYZ-R",false)){
                peer.start(0);
                peer.receive(true,EchoPeerTest.hello,EchoPeerTest.hello.length,1);
                byte[] first=EchoPeerTest.voice(23);
                peer.receive(false,first,first.length-1,2);
                assert !m.el.busy&&m.el.generation==0;
                peer.receive(false,first,first.length,3);
                assert sink.blocks==0;
                assert m.el.whenQuiet(()->moves[0]++):"handoff missed buffered opener";
                assert m.occupied()&&m.el.generation==1;
                peer.receive(false,first,first.length,5);
                if(reorder)peer.receive(false,EchoPeerTest.voice(22),first.length,20);
                peer.tick(43);
                assert sink.blocks==(reorder?8:4)&&moves[0]==0&&m.el.generation==1;
                peer.tick(340);
                assert moves[0]==1&&sink.ends==1&&!m.el.busy;
                peer.receive(false,first,first.length,341);
                assert !m.el.busy&&m.el.generation==1;
            }
        }
        System.out.println("PASS EchoLink defers handoff during buffered and reordered direct openers");
    }
    static void retainedControl()throws Exception{
        for(boolean proxy:new boolean[]{false,true})for(boolean leave:new boolean[]{false,true}){
            long[] elapsed={1};
            EchoLinkTest listener=new EchoLinkTest(){
                public long elapsedTimeMs(){return elapsed[0];}
                public void online(){}
            };
            Master m=new Master("N0ABC",Destination.echoCode("123456"),new byte[0],listener);
            m.el.route(proxy);
            class Wire extends EchoPeerTest.Fixture{
                boolean buffered;
                public boolean quietForPress(){return !buffered;}
            }
            Wire wire=new Wire();
            byte[] hello=EchoPeerTest.hello,bye=EchoPeerTest.bye;
            try(EchoPeer peer=new EchoPeer(wire,m.el,"N0ABC","Test","K1XYZ-R",false)){
                peer.start(0);
                peer.receive(true,hello,hello.length,elapsed[0]);
                assert m.unlockGroup(m.tg,60,false)&&m.reserve();
                m.releaseGroup();
                m.requireAckAfter(elapsed[0]);
                elapsed[0]+=75;
                m.requireAckAfter(elapsed[0]);
                wire.buffered=true;
                for(int i=0;i<12;i++){
                    peer.receive(true,hello,hello.length,++elapsed[0]);
                    assert m.connected&&!m.reserve():"short outage queued SDES restored transmit";
                }
                wire.buffered=false;
                peer.tick(++elapsed[0]);
                assert !m.reserve()&&!peer.readyForPress();
                if(leave){
                    peer.receive(true,bye,bye.length,++elapsed[0]);
                    assert !m.connected&&peer.state()==EchoPeer.State.LEFT&&!m.reserve();
                }else{
                    peer.receive(true,hello,hello.length,++elapsed[0]);
                    assert m.reserve()&&m.canStart()&&peer.readyForPress();
                    m.releaseGroup();
                }
            }
        }
        System.out.println("PASS EchoLink 75 ms gap, 12 buffered responses, fresh permission and queued hangup");
    }
    static void sleepingControl()throws Exception{
        for(boolean proxy:new boolean[]{false,true})for(boolean opening:new boolean[]{false,true})
            for(boolean leave:new boolean[]{false,true}){
                long[] elapsed={0};
                EchoLinkTest listener=new EchoLinkTest(){
                    public long elapsedTimeMs(){return elapsed[0];}
                    public void online(){}
                };
                Master m=new Master("N0ABC",Destination.echoCode("123456"),new byte[0],listener);
                m.el.route(proxy);
                class Wire extends EchoPeerTest.Fixture{
                    boolean buffered;
                    public boolean quietForPress(){return !buffered;}
                }
                Wire wire=new Wire();
                byte[] hello=EchoPeerTest.hello,bye=EchoPeerTest.bye;
                try(EchoPeer peer=new EchoPeer(wire,m.el,"N0ABC","Test","K1XYZ-R",false)){
                    peer.start(0);
                    if(!opening){
                        peer.receive(true,hello,hello.length,elapsed[0]=1);
                        assert m.unlockGroup(m.tg,60,false)&&m.reserve();
                        m.releaseGroup();
                    }

                    wire.buffered=true;
                    for(int i=0;i<12;i++){
                        peer.receive(true,hello,hello.length,elapsed[0]=12001+i);
                        if(i==0&&opening)assert m.unlockGroup(m.tg,60,false);
                        assert m.connected&&!m.reserve():"queued SDES granted PTT";
                    }
                    wire.buffered=false;
                    if(leave){
                        peer.receive(true,bye,bye.length,elapsed[0]=12014);
                        assert peer.state()==EchoPeer.State.LEFT&&!m.connected&&!m.reserve();
                    }else{
                        peer.receive(true,hello,hello.length,elapsed[0]=12014);
                        assert !m.reserve()&&!peer.readyForPress();
                        peer.receive(true,hello,hello.length,elapsed[0]=22014);
                        assert m.reserve()&&m.canStart()&&peer.readyForPress();
                        m.releaseGroup();
                        // A split report finishes nine seconds after its header.
                        // Only two seconds of its transmit window remain.
                        peer.controlMessage(hello,hello.length,elapsed[0]=32014,23014);
                        assert m.reserve();
                        m.releaseGroup();
                        elapsed[0]=34015;
                        assert !m.reserve():"completion extended PTT";
                        peer.receive(true,hello,hello.length,elapsed[0]=34016);
                        assert m.reserve();
                        m.releaseGroup();
                    }
                }
            }
        System.out.println("PASS EchoLink queued SDES during setup and online, fresh confirmation and immediate BYE");
    }
    public static void main(String[] args)throws Exception{
        if(args.length==0||args[0].equals("wake")){
            retainedControl();
            sleepingControl();
            if(args.length>0)return;
        }
        if(args.length==0||args[0].equals("activeDrop")){
            for(int reason=0;reason<3;reason++){
                activeDrop(reason,false);
                activeDrop(reason,true);
            }
            System.out.println("PASS six EchoLink proxy losses during RX and held PTT, one speech end, no redial");
            if(args.length>0)return;
        }
        if(args.length==0||args[0].equals("prelogin")){
            for(EchoRoute.Mode mode:new EchoRoute.Mode[]{EchoRoute.Mode.AUTO,EchoRoute.Mode.PROXY})
                for(int cut:new int[]{5,1,0,2,3,4,6,7})
                    new EchoLinkTest().interruptedLogin(false,false,cut,mode,true);
            System.out.println("PASS EchoLink IPv6-only handoff, clean proxy failure, ambiguous login and return to IPv4");
        }
        if(args.length>0&&args[0].equals("prelogin")){
            for(int cut=0;cut<=7;cut++)new EchoLinkTest().interruptedLogin(false,false,cut);
            for(int cut:new int[]{4,5,6,7})new EchoLinkTest().interruptedLogin(false,false,cut,EchoRoute.Mode.PROXY);
            new EchoLinkTest().interruptedLogin(false,false,1,EchoRoute.Mode.PROXY);
            new EchoLinkTest().interruptedLogin(true,false);
            System.out.println("PASS EchoLink Automatic recovery only on clean pre-login loss, fixed proxy and ambiguous failures stop");
            return;
        }
        directOpening();
        manualProxy();
        System.out.println("PASS two consecutive EchoLink callers, playback tails and stale proxy decision");
        if(args.length>0&&args[0].equals("manual"))return;
        cancelAtLogin(false);
        cancelAtLogin(true);
        System.out.println("PASS cancelled Direct and proxy login at progress callback without blocking recovery");
        EchoLinkTest sink=new EchoLinkTest();
        Master test=sink.master=new Master("N0ABC",Destination.echoCode("123456"),new byte[0],sink);
        int[] done={0};
        Runnable end=()->{assert sink.ends==1;done[0]++;};
        assert !test.el.whenQuiet(end);
        test.el.audio(new short[640]);
        assert test.el.whenQuiet(end);
        test.el.end();
        assert done[0]==1&&!test.el.whenQuiet(end);
        test.el.audio(new short[640]);
        assert test.el.whenQuiet(end);
        test.el.forgetQuiet(end);test.el.end();
        assert done[0]==1;
        System.out.println("PASS EchoLink one-shot speech completion and cancellation");
        earlyCloses();
        if(args.length>0&&args[0].equals("earlyclose"))return;
        new EchoLinkTest().directHandoff("NO","EchoLink directory rejected login");
        decisions();
        if(args.length>0&&args[0].equals("decisions"))return;
        for(int reason=0;reason<3;reason++)new EchoLinkTest().deniedProxy(reason);
        System.out.println("PASS EchoLink invalid challenge and proxy refusal block queued recovery, manual login independent");
        listingHandoff(true);listingHandoff(false);
        System.out.println("PASS EchoLink proxy list handoff waits for logout, lost close blocks replacement even with continuing data");
        packetCounts();terminalRace();queuedProxy();queuedRecovery();
        for(int i=3;i<=5;i++)new EchoLinkTest().verify(i);
        System.out.println("PASS queued proxy, delayed Direct loss and expiry recover through loopback proxy, decoded audio and logout");
        proxyLogoutRace(false);proxyLogoutRace(true);
        System.out.println("PASS node departure immediately disables PTT, proxy logout serialized with queued replacement after remote refusal and departure");
        if(args.length>0&&args[0].equals("queued")){
            new EchoLinkTest().interruptedLogin(false,false,1);
            System.out.println("PASS failed EchoLink fallback consumes the preference once");
            return;
        }
        routing();recovery();
        new EchoLinkTest().directHandoff("","EchoLink login unconfirmed");
        new EchoLinkTest().directHandoff("OK","EchoLink network unavailable");
        System.out.println("PASS EchoLink concurrent direct handoff waits for confirmed logout before reopening");
        new EchoLinkTest().unreachable();
        String[] reasons={"EchoLink directory closed before login reply","EchoLink directory returned a partial login reply",
            "EchoLink directory rejected login","EchoLink station password rejected","EchoLink station awaiting validation","EchoLink station list interrupted"};
        for(int i=0;i<reasons.length;i++)new EchoLinkTest().directReason(i,reasons[i]);
        System.out.println("PASS EchoLink Direct progress, interrupted list, empty, partial, rejected, password and validation replies without repeated login or raw server text");
        for(int cut=1;cut<=7;cut++)new EchoLinkTest().interruptedLogin(false,false,cut);
        System.out.println("PASS EchoLink pre-login recovery and no retry after empty or partial login reply");
        for(boolean logout:new boolean[]{false,true})new EchoLinkTest().interruptedLogin(logout,false);
        for(boolean logout:new boolean[]{false,true})new EchoLinkTest().interruptedLogin(logout,true);
        System.out.println("PASS EchoLink cancelled sign-in and lost logout prevent repeated automatic handoffs");
        System.out.println("PASS EchoLink interrupted login and unconfirmed logout stop automatic recovery");
        for(int i=0;i<=2;i++)new EchoLinkTest().verify(i);
        System.out.println("PASS EchoLink favorites, overlapping IDs, recovery, Master PTT gate, abort, release, decoded PCM and teardown");
    }
}
