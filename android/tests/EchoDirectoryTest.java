package local.relay.voice;

import java.net.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import static local.relay.voice.EchoProxyFrameTest.ascii;
import static local.relay.voice.EchoProxyTest.ip;

public class EchoDirectoryTest {
    static final String record="K1XYZ-R\nHilltop   [ON 12:34]\n123456\n192.0.2.15\n";
    static final String listing="@@@\n2\n.\nNotice\n0000\n127.0.0.1\n"+record+" \nServer message\n \n127.0.0.1\n+++";
    static void invalid(byte[] data){
        try{EchoDirectory.lookup(data,"123456");throw new AssertionError();}
        catch(IOException expected){}
    }
    static void lookup()throws Exception{
        EchoDirectory.Station s=EchoDirectory.lookup(ascii(listing),"123456");
        assert s.call.equals("K1XYZ-R")&&s.description.equals("Hilltop")&&s.address.equals(ip("192.0.2.15"));
        assert EchoDirectory.lookup(ascii(listing.replace("\n","\r\n")),"k1xyz-r").node.equals("123456");
        for(int i=0;i<listing.length();i++)invalid(ascii(listing.substring(0,i)));
        for(String address:new String[]{"127.0.0.1","10.0.0.1","192.168.1.3","example.invalid","100.64.0.1","224.0.0.1","1.2.3.256","1.2.3"})
            invalid(ascii(listing.replace("192.0.2.15",address)));
        invalid(ascii(listing.replace("[ON","[BUSY")));
        invalid(ascii("@@@\n2\n"+record+record+"+++"));
        for(String row:new String[]{"Notice","Server message"}){
            for(String error:new String[]{"INCORRECT PASSWORD","Call being validated"}){
                try{EchoDirectory.lookup(ascii(listing.replace(row,error)),"123456");throw new AssertionError(row);}
                catch(EchoDirectory.Rejected expected){
                    String reason=expected.getMessage();
                    assert reason.equals(error.startsWith("Call")?"EchoLink station awaiting validation":"EchoLink station password rejected");
                    assert !RouteChange.retryable(reason);
                }
            }
            assert EchoDirectory.lookup(ascii(listing.replace(row,"Keep your password private").replace("Hilltop","Incorrect password")),"123456").node.equals("123456");
        }
    }
    static void fragmented()throws Exception{
        int cases=0;
        String text=listing.replace("Hilltop","+++ Hilltop").replace("Notice","+++").replace("Server message","+++");
        for(String ending:new String[]{"\n","\r\n"}){
            byte[] data=ascii(text.replace("\n",ending));
            for(int a=0;a<data.length;a++)for(int b=a;b<data.length;b++){
                EchoDirectory.Reply reply=new EchoDirectory.Reply(true);
                assert !reply.append(data,0,a);
                assert !reply.append(data,a,b-a);
                assert reply.append(data,b,data.length-b);
                cases++;
            }
            assert EchoDirectory.lookup(data,"123456").description.equals("+++ Hilltop");
        }
        // A read can stop on either byte of the optional final CRLF.
        for(String lines:new String[]{"\n","\r\n"}){
            byte[] full=ascii(listing.replace("\n",lines)+"\r\n");
            for(int split=0;split<=full.length;split++){
                EchoDirectory.Reply reply=new EchoDirectory.Reply(true);
                int end=split;
                if(!reply.append(full,0,split)){
                    assert reply.append(full,split,full.length-split);
                    end=full.length;
                }
                assert EchoDirectory.lookup(Arrays.copyOf(full,end),"123456").call.equals("K1XYZ-R");
            }
        }
        for(String extra:new String[]{"x","\rx","\n+","\r\nX"})invalid(ascii(listing+extra));
        EchoDirectory.Reply ack=new EchoDirectory.Reply(false);
        assert !ack.append(ascii("O"),0,1)&&ack.append(ascii("K"),0,1);
        System.out.println("PASS EchoLink split login and "+cases+" directory fragment combinations with embedded markers");
    }
    static void expectOpen(Socket client)throws IOException{
        client.setSoTimeout(150);
        try{
            int b=client.getInputStream().read();
            throw new AssertionError("directory closed before complete record: "+b);
        }catch(SocketTimeoutException expected){}
        finally{client.setSoTimeout(3000);}
    }
    static void loopback()throws Exception{
        Inet4Address local=ip("127.0.0.1");
        try(ServerSocket server=new ServerSocket(0,2,local)){
            server.setSoTimeout(3000);
            FutureTask<Void> service=new FutureTask<>(()->{
                for(int n=0;n<2;n++){
                    try(Socket client=server.accept()){
                        client.setSoTimeout(3000);
                        InputStream in=client.getInputStream();
                        OutputStream out=client.getOutputStream();
                        if(n==0){
                            EchoProxyTest.expect(in,new byte[]{108,78,48,65,66,67,-84,-84,120,13});
                            int c,returns=0;
                            while((c=in.read())>=0&&!(c==13&&++returns==2)){}
                            assert returns==2;out.write('O');expectOpen(client);out.write('K');
                        }else{
                            assert in.read()=='s';
                            String text=listing.replace("Hilltop","+++ Hilltop");
                            int split=text.indexOf("+++")+3;
                            out.write(ascii(text.substring(0,split)));
                            expectOpen(client);
                            for(byte b:ascii(text.substring(split)))out.write(b);
                        }
                        assert in.read()==-1;
                    }
                }
                return null;
            });
            new Thread(service).start();
            EchoDirectory directory=new EchoDirectory(new EchoDirectory.Direct(server.getLocalPort()),local,"N0ABC");
            directory.update(EchoDirectory.Status.ONLINE,ascii("x"));
            assert directory.find("123456").description.equals("+++ Hilltop");
            service.get(3,TimeUnit.SECONDS);
        }
    }
    static void listingRouteChange()throws Exception{
        Inet4Address local=ip("127.0.0.1"),other=ip("127.0.0.2");
        class RouteSocket extends Socket {
            final InetAddress source;
            final ByteArrayOutputStream sent=new ByteArrayOutputStream();
            RouteSocket(InetAddress source){this.source=source;}
            public void connect(SocketAddress address,int timeout){}
            public InetAddress getLocalAddress(){return source;}
            public void setSoTimeout(int timeout){}
            public OutputStream getOutputStream(){return sent;}
            public InputStream getInputStream(){return new ByteArrayInputStream(ascii(sent.toByteArray()[0]=='l'?"OK":listing));}
        }
        EchoDirectory.Direct direct=new EchoDirectory.Direct();
        direct.exchange(new RouteSocket(local),local,ascii("l"),4096,1000,()->true);
        RouteSocket moved=new RouteSocket(other);
        try{
            direct.exchange(moved,local,ascii("s"),4096,1000,null);
            throw new AssertionError("station lookup followed the new network");
        }catch(SocketException expected){
            assert moved.isClosed()&&moved.sent.size()==0;
        }
        RouteSocket same=new RouteSocket(local);
        assert Arrays.equals(direct.exchange(same,local,ascii("s"),4096,1000,null),ascii(listing));
        assert same.sent.size()==1;
        System.out.println("PASS EchoLink Direct stops station lookup before writing on a changed route");
    }
    static void listingSetupSleep()throws Exception{
        Inet4Address local=ip("127.0.0.1");
        for(int delay:new int[]{0,5999,14000,15000,60000}){
            try(ServerSocket server=new ServerSocket(0,1,local)){
                server.setSoTimeout(3000);
                FutureTask<Integer> service=new FutureTask<>(()->{
                    try(Socket socket=server.accept()){
                        socket.setSoTimeout(2000);
                        int request=socket.getInputStream().read();
                        if(request=='s')socket.getOutputStream().write(ascii(listing));
                        return request;
                    }
                });
                new Thread(service).start();
                int[] reads={0};
                EchoDirectory.Direct direct=new EchoDirectory.Direct(server.getLocalPort(),
                    ()->100+(reads[0]++==0?0:delay));
                try{
                    byte[] result=direct.directory(local,ascii("s"),4096);
                    assert delay<15000&&Arrays.equals(result,ascii(listing));
                }catch(SocketTimeoutException expected){assert delay>=15000;}
                int sent=service.get(3,TimeUnit.SECONDS);
                assert sent==(delay<15000?'s':-1):"expired station request sent at "+delay+" ms";
                assert direct.listingUntil()==15100;
            }
        }
        System.out.println("PASS EchoLink Direct listing deadline includes TCP setup, no stale write after sleep");
    }
    static void replyAcrossSleep()throws Exception{
        Inet4Address local=ip("127.0.0.1");
        for(boolean listing:new boolean[]{false,true}){
            try(ServerSocket server=new ServerSocket(0,1,local)){
                server.setSoTimeout(3000);
                FutureTask<Void> service=new FutureTask<>(()->{
                    try(Socket socket=server.accept()){
                        socket.setSoTimeout(2000);
                        assert socket.getInputStream().read()==(listing?'s':'l');
                        socket.getOutputStream().write(listing?'@':'O');
                        assert socket.getInputStream().read()==-1;
                    }
                    return null;
                });
                new Thread(service).start();
                int[] reads={0};
                EchoDirectory.Direct direct=new EchoDirectory.Direct(server.getLocalPort(),
                    ()->++reads[0]<=(listing?3:2)?100:15100);
                try{
                    direct.directory(local,ascii(listing?"s":"l"),64);
                    throw new AssertionError("accepted partial directory reply");
                }catch(SocketTimeoutException expected){assert reads[0]==(listing?4:3);}
                finally{service.get(3,TimeUnit.SECONDS);}
            }
        }
        System.out.println("PASS EchoLink Direct partial login and list stop at elapsed deadline after sleep");
    }
    static class BrokenUdp extends EchoPeerTest.Fixture {
        final IOException failure;
        final int failAfter;
        int attempts;
        BrokenUdp(IOException failure,int failAfter){this.failure=failure;this.failAfter=failAfter;}
        public void send(boolean control,byte[] data)throws IOException{
            if(attempts++>=failAfter)throw failure;
            super.send(control,data);
        }
    }
    static void udpFailure()throws Exception{
        for(int successful=0;successful<=2;successful++)for(IOException error:new IOException[]{
                new PortUnreachableException(),new SocketTimeoutException(),new IOException("datagram unavailable")}){
            for(int mode=0;mode<4;mode++){
                Factory f=new Factory();
                BrokenUdp wire=new BrokenUdp(error,successful);
                f.broken=wire;
                f.failLogout=mode==1;f.failClose=mode==2;
                boolean fallback=mode==0;
                assert f.run(mode==3?EchoRoute.Mode.DIRECT:EchoRoute.Mode.AUTO)==
                    (fallback?EchoPeer.State.LEFT:EchoPeer.State.UNANSWERED):f.events;
                assert f.events.equals(fallback?"D+sc-.P+sc-.":"D+sc-."):f.events;
                assert wire.attempts==successful+1&&wire.closed==1;
            }
        }
        for(boolean proxy:new boolean[]{false,true}){
            BrokenUdp wire=new BrokenUdp(new IOException("media lost"),1);
            try(EchoPeer peer=wire.peer){
                EchoSession.runMedia(peer,!proxy,true,()->true,()->{
                    if(!proxy)peer.receive(true,EchoPeerTest.hello,EchoPeerTest.hello.length,EchoSession.now());
                    throw new IOException("media read failed");
                });
                throw new AssertionError("unexpected redial");
            }catch(IOException failure){
                assert "media read failed".equals(failure.getMessage());
                assert wire.closed==1&&wire.online==(proxy?0:1);
            }
        }
        System.out.println("PASS EchoLink failed UDP probes close once, confirmed logout before proxy and no fallback on cleanup failure");
    }
    static class Factory implements EchoRoute.Factory{
        String events="";
        String stopAt="";
        void event(String part){
            events+=part;
            if(events.equals(stopAt))Thread.currentThread().interrupt();
        }
        IOException loginError,listingError,mediaError;
        BrokenUdp broken;
        boolean deadlineBye;
        EchoPeerTest.Fixture reader;
        boolean reject,cancel,unavailable,failLogout,failClose;
        EchoPeer.State result=EchoPeer.State.UNANSWERED;
        final List<byte[]> used=new ArrayList<>();
        public EchoRoute.Attempt open(boolean proxy)throws IOException{
            event(proxy?"P":"D");
            if(!proxy&&unavailable)throw new BindException();
            Inet4Address local=ip("192.0.2.1");
            return new EchoRoute.Attempt(){
                public EchoDirectory directory(){
                    return new EchoDirectory((server,request,limit)->{
                        if(request[0]=='s'){
                            event("s");
                            if(!proxy&&listingError!=null)throw listingError;
                            return ascii(listing);
                        }
                        used.add(request);
                        String text=new String(request,java.nio.charset.StandardCharsets.ISO_8859_1);
                        event(text.contains("OFF-V")?"-":"+");
                        if(!proxy&&loginError!=null)throw loginError;
                        if(failLogout&&text.contains("OFF-V"))throw new IOException("EchoLink proxy directory unavailable");
                        return ascii(reject?"NO":"OK");
                    },local,"N0ABC");
                }
                public EchoPeer.State dial(EchoDirectory.Station remote,byte[] password)throws IOException{
                    event("c");
                    if(!proxy&&mediaError!=null)throw mediaError;
                    if(!proxy&&deadlineBye)try(EchoPeer peer=new EchoPeerTest.Fixture().peer){
                        return EchoSession.runMedia(peer,true,true,()->true,()->{
                            peer.tick(peer.deadline());
                            peer.tick(peer.deadline());
                            byte[] bye=EchoPeerTest.bye;
                            peer.receive(true,bye,bye.length,peer.deadline());
                        });
                    }
                    if(!proxy&&reader!=null)try(EchoPeer peer=reader.peer){
                        return EchoSession.runMedia(peer,true,true,()->true,()->{
                            peer.receive(true,EchoPeerTest.hello,EchoPeerTest.hello.length,EchoSession.now());
                            EchoPeerTest.failedRead(peer,new PortUnreachableException());
                        });
                    }
                    if(!proxy&&broken!=null)try(EchoPeer peer=broken.peer){
                        return EchoSession.runMedia(peer,true,true,()->true,()->peer.tick(peer.deadline()));
                    }
                    return proxy?EchoPeer.State.LEFT:result;
                }
                public void close()throws IOException{event(".");if(failClose)throw new IOException("socket closed");}
            };
        }
        EchoPeer.State run(EchoRoute.Mode mode)throws Exception{
            return EchoRoute.connect(mode,this,"123456",ascii("x"),()->!cancel||!events.contains("."));
        }
    }
    static void deadlineRefusal()throws Exception{
        for(int failure=0;failure<3;failure++){
            Factory f=new Factory();f.deadlineBye=true;
            f.failLogout=failure==1;f.failClose=failure==2;
            assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.REFUSED;
            assert f.events.equals("D+sc-."):f.events;
        }
        System.out.println("PASS EchoLink final Direct refusal signs out once and never opens proxy even on cleanup failure");
    }
    static void interruptedRoute()throws Exception{
        for(String stop:new String[]{"","D","D+","D+s","D+sc","D+sc-","D+sc-."}){
            Factory f=new Factory();f.stopAt=stop;
            if(stop.isEmpty())Thread.currentThread().interrupt();
            try{
                EchoPeer.State state=f.run(EchoRoute.Mode.AUTO);
                assert state==EchoPeer.State.CLOSED:stop+" -> "+f.events;
                String expected=stop.isEmpty()?"":stop.equals("D")?"D.":stop.equals("D+")?"D+-.":stop.equals("D+s")?"D+s-.":"D+sc-.";
                assert f.events.equals(expected):stop+" -> "+f.events;
                assert Thread.currentThread().isInterrupted();
                for(byte[] used:f.used)assert Arrays.equals(used,new byte[used.length]);
            }finally{Thread.interrupted();}
        }
        for(IOException stop:new IOException[]{new InterruptedIOException(),new java.nio.channels.ClosedByInterruptException()}){
            Factory f=new Factory();
            f.mediaError=new EchoRoute.MediaUnavailable(stop);
            try{f.run(EchoRoute.Mode.AUTO);throw new AssertionError("interrupted media setup retried");}
            catch(EchoRoute.MediaUnavailable expected){assert f.events.equals("D+sc-.")&&expected.getCause()==stop;}
            Factory opening=new Factory(){
                public EchoRoute.Attempt open(boolean proxy)throws IOException{
                    if(proxy)throw new AssertionError("interrupted open retried");
                    throw stop;
                }
            };
            try{opening.run(EchoRoute.Mode.AUTO);throw new AssertionError();}
            catch(IOException expected){assert expected==stop;}
        }
        System.out.println("PASS interrupted EchoLink setup and cleanup at seven boundaries, no proxy redial");
    }
    static void fallback()throws Exception{
        Factory f=new Factory();
        assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.LEFT;
        assert f.events.equals("D+sc-.P+sc-."):f.events;
        for(byte[] d:f.used)assert Arrays.equals(d,new byte[d.length]);
        for(int i=0;i<6;i++){
            f=new Factory();
            f.mediaError=i==4?new InterruptedIOException():new EchoRoute.MediaUnavailable(i==0?new BindException():new IOException());
            if(i==5)f.mediaError.addSuppressed(new IOException("media close failed"));
            f.failLogout=i==2;
            f.failClose=i==3;
            try{f.run(i<2?EchoRoute.Mode.DIRECT:EchoRoute.Mode.AUTO);throw new AssertionError();}
            catch(IOException expected){
                if(i==0)assert expected.getMessage().equals("EchoLink direct UDP ports unavailable");
                if(i==1)assert expected.getMessage().equals("EchoLink direct UDP setup failed");
                if(i==2)assert expected.getMessage().equals("EchoLink logout unconfirmed");
                if(i==3)assert expected.getMessage().equals("socket closed");
                if(i==4)assert expected==f.mediaError;
                if(i==5)assert expected instanceof EchoDirectory.MediaCloseFailed&&expected.getCause()==f.mediaError;
            }
            assert f.events.equals("D+sc-."):f.events;
        }
        f=new Factory();f.reject=true;
        try{f.run(EchoRoute.Mode.AUTO);throw new AssertionError();}catch(EchoDirectory.Rejected expected){}
        assert f.events.equals("D+.");
        f=new Factory();f.cancel=true;
        assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.CLOSED&&f.events.equals("D+sc-.");
        f=new Factory();f.unavailable=true;
        assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.LEFT&&f.events.equals("DP+sc-.");
        f=new Factory();f.result=EchoPeer.State.REFUSED;
        assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.REFUSED&&f.events.equals("D+sc-.");
        f=new Factory();
        assert f.run(EchoRoute.Mode.DIRECT)==EchoPeer.State.UNANSWERED&&f.events.equals("D+sc-.");
        f=new Factory();
        assert f.run(EchoRoute.Mode.PROXY)==EchoPeer.State.LEFT&&f.events.equals("P+sc-.");
    }
    static void beforeWrite()throws Exception{
        for(boolean atConnect:new boolean[]{true,false}){
            IOException fault=new IOException("transport failure");
            try(Socket socket=new Socket(){
                public void connect(SocketAddress endpoint,int timeout)throws IOException{
                    if(atConnect)throw fault;
                }
                public OutputStream getOutputStream()throws IOException{throw fault;}
            }){
                try{
                    EchoDirectory.Direct.connect(socket,new InetSocketAddress(ip("127.0.0.1"),5200));
                    throw new AssertionError("Output stream was not prepared before login");
                }catch(EchoDirectory.Direct.Unreachable safe){
                    assert safe.getCause()==fault;
                    Factory f=new Factory();f.loginError=safe;
                    assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.LEFT&&f.events.equals("D+.P+sc-.");
                    f=new Factory();f.loginError=safe;
                    try{f.run(EchoRoute.Mode.DIRECT);throw new AssertionError();}
                    catch(EchoDirectory.Direct.Unreachable expected){assert f.events.equals("D+.");}
                }
            }
        }
        for(IOException stop:new IOException[]{new InterruptedIOException(),new java.nio.channels.ClosedByInterruptException()}){
            try(Socket socket=new Socket(){
                public void connect(SocketAddress endpoint,int timeout)throws IOException{throw stop;}
            }){
                try{EchoDirectory.Direct.connect(socket,new InetSocketAddress(ip("127.0.0.1"),5200));throw new AssertionError();}
                catch(IOException expected){assert expected==stop;}
            }
        }
        Factory ambiguous=new Factory();
        ambiguous.loginError=new IOException("write interrupted");
        try{ambiguous.run(EchoRoute.Mode.AUTO);throw new AssertionError();}
        catch(IOException expected){assert expected==ambiguous.loginError&&ambiguous.events.equals("D+.");}
        System.out.println("PASS EchoLink TCP and stream setup failures allow one automatic proxy attempt before station login");
    }
    static void socketListingFailures()throws Exception{
        for(int step=0;step<4;step++)for(int kind=0;kind<5;kind++){
            int where=step;
            IOException fault=kind==1?new InterruptedIOException():kind==2?
                new java.nio.channels.ClosedByInterruptException():new IOException("route changed");
            Socket socket=new Socket(){
                public void connect(SocketAddress target,int timeout){}
                public void setSoTimeout(int timeout){}
                public OutputStream getOutputStream(){
                    return new OutputStream(){public void write(int b)throws IOException{if(where==0)throw fault;}};
                }
                public InputStream getInputStream()throws IOException{
                    if(where==1)throw fault;
                    return new InputStream(){
                        boolean first=true;
                        public int read()throws IOException{throw fault;}
                        public int read(byte[] data,int from,int len)throws IOException{
                            if(where!=3||!first)throw fault;
                            first=false;data[from]='@';return 1;
                        }
                    };
                }
            };
            boolean list=kind<3;
            try{
                new EchoDirectory.Direct().exchange(socket,ip("127.0.0.1"),ascii(list?"s":kind==3?"login":"logout"),256,500,null);
                throw new AssertionError();
            }catch(IOException failure){
                assert socket.isClosed();
                if(kind!=0){assert failure==fault;continue;}
                Factory f=new Factory();f.listingError=failure;
                assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.LEFT&&f.events.equals("D+s-.P+sc-.");
                assert failure.getCause()==fault;
                for(int stop=0;stop<3;stop++){
                    f=new Factory();f.listingError=failure;f.failLogout=stop==1;f.failClose=stop==2;
                    try{f.run(stop==0?EchoRoute.Mode.DIRECT:EchoRoute.Mode.AUTO);throw new AssertionError();}
                    catch(IOException expected){assert f.events.equals("D+s-.");}
                }
            }
        }
        System.out.println("PASS EchoLink listing write, stream and partial read failures, logout gate and interruption isolation");
    }
    static void transportFailures()throws Exception{
        Factory f=new Factory();
        try(Socket socket=new Socket(){
            public void connect(SocketAddress endpoint,int timeout)throws IOException{
                assert timeout==6000;throw new SocketTimeoutException();
            }
        }){
            try{EchoDirectory.Direct.connect(socket,new InetSocketAddress(ip("127.0.0.1"),5200));throw new AssertionError();}
            catch(ConnectException expected){
                assert expected.getCause() instanceof SocketTimeoutException;
                f.loginError=expected;
            }
        }
        assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.LEFT&&f.events.equals("D+.P+sc-.");
        for(IOException failure:new IOException[]{new SocketTimeoutException(),new EOFException(),new SocketException(),new ConnectException(),new NoRouteToHostException()}){
            f=new Factory();f.loginError=failure;
            try{f.run(EchoRoute.Mode.AUTO);throw new AssertionError();}catch(IOException e){assert e==failure;}
            assert f.events.equals("D+.");
            f=new Factory();f.listingError=failure;
            assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.LEFT&&f.events.equals("D+s-.P+sc-.");
            for(int i=0;i<3;i++){
                f=new Factory();f.listingError=failure;f.failClose=i==1;f.failLogout=i==2;
                try{f.run(i==0?EchoRoute.Mode.DIRECT:EchoRoute.Mode.AUTO);throw new AssertionError();}
                catch(IOException expected){assert f.events.equals("D+s-."):f.events;}
            }
            f=new Factory();f.listingError=failure;f.cancel=true;
            assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.CLOSED&&f.events.equals("D+s-.");
        }
        for(IOException failure:new IOException[]{new EchoDirectory.Rejected(),new IOException("EchoLink station busy"),
                new IOException("EchoLink station offline"),new IOException("Invalid EchoLink directory")}){
            f=new Factory();f.listingError=failure;
            try{f.run(EchoRoute.Mode.AUTO);throw new AssertionError();}catch(IOException e){assert e==failure;}
            assert f.events.equals("D+s-.");
        }
        f=new Factory();f.result=EchoPeer.State.EXPIRED;
        assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.EXPIRED&&f.events.equals("D+sc-.");
        System.out.println("PASS EchoLink connect timeout, ambiguous login, listing outage and mandatory logout before proxy");
    }
    static Socket failedClose(String reply){
        return new Socket(){
            public void connect(SocketAddress target,int timeout){}
            public void setSoTimeout(int timeout){}
            public OutputStream getOutputStream(){return new ByteArrayOutputStream();}
            public InputStream getInputStream(){return new ByteArrayInputStream(ascii(reply));}
            public void close()throws IOException{super.close();throw new SocketException("route gone");}
        };
    }
    static void failedExchangeCleanup()throws Exception{
        for(boolean list:new boolean[]{true,false})for(boolean closed:new boolean[]{false,true}){
            EchoDirectory.Direct direct=new EchoDirectory.Direct();
            Socket socket=new Socket(){
                public void connect(SocketAddress target,int timeout)throws IOException{
                    if(!list)throw new ConnectException("route disappeared");
                }
                public void setSoTimeout(int timeout){}
                public OutputStream getOutputStream(){return new ByteArrayOutputStream();}
                public InputStream getInputStream(){return new ByteArrayInputStream(ascii("@@")); }
                public void close()throws IOException{
                    super.close();
                    if(!closed)throw new SocketException("cleanup failed");
                }
            };
            IOException error;
            try{
                direct.exchange(socket,ip("127.0.0.1"),ascii(list?"s":"login"),256,500,list?null:()->true);
                throw new AssertionError();
            }catch(IOException failed){error=failed;}
            Factory f=new Factory();
            if(list)f.listingError=error;else f.loginError=error;
            if(closed){
                assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.LEFT;
                assert f.events.equals((list?"D+s-.":"D+.")+"P+sc-."):f.events;
            }else{
                try{
                    f.run(EchoRoute.Mode.AUTO);
                    throw new AssertionError("proxy opened after failed directory cleanup "+f.events);
                }catch(EchoDirectory.Decision stopped){
                    assert f.events.equals(list?"D+s-.":"D+."):f.events;
                    assert stopped.getCause().getSuppressed().length==1;
                }
            }
        }
        System.out.println("PASS EchoLink interrupted lookup and failed connect require clean socket closure before proxy fallback");
    }
    static void loginCloseFailure()throws Exception{
        Inet4Address local=ip("127.0.0.1");
        for(String reply:new String[]{"OK","NO","O",""})for(boolean logoutLost:new boolean[]{false,true}){
            EchoDirectory.Direct direct=new EchoDirectory.Direct();
            StringBuilder events=new StringBuilder();
            Socket socket=failedClose(reply);
            EchoRoute.Factory factory=proxy->{
                assert !proxy;
                return new EchoRoute.Attempt(){
                    public EchoDirectory directory(){
                        return new EchoDirectory((server,request,limit)->{
                            if(request[0]=='s'){
                                events.append('s');
                                return direct.exchange(failedClose(listing),server,request,limit,500,null);
                            }
                            if(events.length()==0){
                                events.append('+');
                                return direct.exchange(socket,server,request,limit,500,()->true);
                            }
                            events.append('-');
                            if(logoutLost)throw new SocketException("logout failed");
                            return ascii("OK");
                        },local,"N0ABC");
                    }
                    public EchoPeer.State dial(EchoDirectory.Station station,byte[] password){throw new AssertionError();}
                    public void close(){events.append('.');}
                };
            };
            try{EchoRoute.connect(EchoRoute.Mode.AUTO,factory,"123456",ascii("fixture"),()->true);throw new AssertionError();}
            catch(IOException error){
                assert socket.isClosed();
                if(reply.equals("OK")){
                    assert events.toString().equals("+s-."):events;
                    assert logoutLost?error instanceof EchoRoute.UnconfirmedLogout:error instanceof EchoDirectory.Decision:error;
                }else{
                    assert events.toString().equals("+."):events;
                    assert reply.equals("NO")?error instanceof EchoDirectory.Rejected:error instanceof EOFException:error;
                }
            }
        }
        for(boolean busy:new boolean[]{false,true}){
            EchoDirectory.Direct direct=new EchoDirectory.Direct();
            Socket socket=failedClose(busy?listing.replace("[ON ","[BUSY "):listing);
            byte[] list=direct.exchange(socket,local,ascii("s"),4096,500,null);
            assert socket.isClosed();
            try{
                EchoDirectory.lookup(list,"123456");
                direct.requireClosed();
                throw new AssertionError("media after failed directory cleanup");
            }catch(EchoDirectory.Decision decision){
                assert decision.getMessage().equals(busy?"EchoLink station busy":"EchoLink directory connection did not close"):decision;
            }
        }
        System.out.println("PASS EchoLink login decisions survive socket close failure, once-only logout and no proxy redial");
    }
    public static void main(String[] args)throws Exception{
        loginCloseFailure();EchoPeerTest.receiveLoss();
        for(int mode=0;mode<3;mode++){
            Factory f=new Factory();f.reader=new EchoPeerTest.Fixture();
            f.failLogout=mode==1;f.failClose=mode==2;
            try{
                assert f.run(EchoRoute.Mode.AUTO)==EchoPeer.State.LOST&&mode==0;
            }catch(IOException cleanup){
                assert mode!=0&&"EchoLink logout unconfirmed".equals(cleanup.getMessage()):cleanup;
            }
            assert f.events.equals("D+sc-.")&&f.reader.closed==1&&f.reader.byeCount==0;
        }
        System.out.println("PASS EchoLink established UDP read loss requires successful logout and close before recovery");
        failedExchangeCleanup();listingRouteChange();listingSetupSleep();replyAcrossSleep();interruptedRoute();fragmented();beforeWrite();lookup();loopback();deadlineRefusal();fallback();socketListingFailures();transportFailures();udpFailure();
        for(EchoPeer.State terminal:new EchoPeer.State[]{EchoPeer.State.REFUSED,EchoPeer.State.LEFT,EchoPeer.State.UNANSWERED}){
            for(int failure=1;failure<=3;failure++){
                Factory f=new Factory();f.result=terminal;
                f.failLogout=(failure&1)!=0;f.failClose=(failure&2)!=0;
                assert f.run(EchoRoute.Mode.AUTO)==terminal;
                assert f.events.equals("D+sc-."):f.events;
                for(byte[] used:f.used)assert Arrays.equals(used,new byte[used.length]);
                Factory proxy=new Factory();proxy.failLogout=f.failLogout;proxy.failClose=f.failClose;
                assert proxy.run(EchoRoute.Mode.PROXY)==EchoPeer.State.LEFT;
                assert proxy.events.equals("P+sc-.");
            }
        }
        System.out.println("PASS EchoLink cleanup failures cannot redial a departed, declining or unanswered station");
        System.out.println("PASS EchoLink directory stream, exact match, logout before fallback, cancellation and no retry after rejection");
    }
}
