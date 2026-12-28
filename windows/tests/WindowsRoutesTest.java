package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.io.IOException;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import static local.relay.voice.QuickTune.Mode.*;

public final class WindowsRoutesTest {
    static final String NUMBER="12345";
    static void resolver()throws Exception{
        var loop=new InetSocketAddress(InetAddress.getByName("127.0.0.1"),4569);
        var local=new AslPath();
        assert local.get()!=null;
        local.select(loop,new AslRoute.History());local.check();
        long[] route=AslPath.route(loop.getAddress().getAddress());
        assert route.length==3&&route[0]!=0&&route[2]!=0;
        assert AslPath.route(new byte[16])==null;
        var v6=InetAddress.getByName("::1");
        if(Session.reachableRoute(v6)){
            long[] path=Session.routePath(v6.getAddress(),0);
            assert path!=null&&path.length==5&&path[0]!=0&&(path[3]!=0||path[4]!=0);
            assert Arrays.equals(path,Session.routePath(v6.getAddress(),0));
            System.out.println("PASS IPv6 loopback route and source address");
        }
        assert Session.reachableRoute(InetAddress.getByName("127.0.0.1"));
        System.out.println("PASS native loopback route, Windows default route present = "+Session.hasDefaultRoute());
        for(boolean v4:new boolean[]{true,false}){
            var addresses=SessionDns.windowsLookup("localhost",v4);
            assert addresses.length>0;
            for(var ip:addresses)assert ip.isLoopbackAddress()&&(!v4||ip instanceof Inet4Address):ip;
        }
        var dns=new SessionDns();
        for(var ip:dns.radio("localhost",()->true,true))assert ip.isLoopbackAddress();
        try{dns.radio("localhost",()->false,true);throw new AssertionError();}
        catch(java.io.InterruptedIOException expected){}
        assert dns.radio("127.0.0.1",()->true,true)[0].isLoopbackAddress();
        System.out.println("PASS Windows resolver refresh, IPv4 filtering, local numeric endpoint and cancellation");
    }
    static void handoff()throws Exception{
        var target=new InetSocketAddress(InetAddress.getByName("192.0.2.53"),4569);
        var history=new AslRoute.History();
        var ips=List.of(target.getAddress(),InetAddress.getByName("192.0.2.54"));
        var unavailable=new AslPath(address->address==null?new long[0]:null);
        try{
            unavailable.select(history.choose(ips,List.of(4569),true),history);
            throw new AssertionError();
        }catch(NoRouteToHostException expected){
            assert history.hasAlternative();
            history.requireNew();
            assert history.choose(ips,List.of(4569),true).getAddress().equals(ips.getLast());
        }
        for(String stage:List.of("lookup","interface","gateway","source","missing","stable")){
            long[] network={1,2,1},peer={1,2,3};
            var path=new AslPath(address->address==null?network.clone():peer[0]==0?null:peer.clone());
            Object initial=path.get();
            assert initial!=null;
            if(stage.equals("lookup")){
                network[0]++;
                try{path.select(target,new AslRoute.History());throw new AssertionError();}
                catch(IOException expected){assert RouteChange.retryable(expected.getMessage());}
                continue;
            }
            path.select(target,new AslRoute.History());
            var sent=new java.io.ByteArrayOutputStream();
            var http=new javax.net.ssl.HttpsURLConnection(URI.create("https://example.invalid").toURL()){
                public void connect(){throw new AssertionError();}
                public void disconnect(){}
                public boolean usingProxy(){return false;}
                public String getCipherSuite(){return null;}
                public java.security.cert.Certificate[] getLocalCertificates(){return null;}
                public java.security.cert.Certificate[] getServerCertificates(){return null;}
                public java.io.OutputStream getOutputStream(){
                    switch(stage){
                        case "interface"->peer[0]++;
                        case "gateway"->peer[1]++;
                        case "source"->peer[2]++;
                        case "missing"->peer[0]=0;
                    }
                    return sent;
                }
            };
            var post=new AslPortal.Post(Master::now);
            try{
                post.write(http,new byte[]{42},()->true,path);
                assert stage.equals("stable")&&sent.size()==1&&initial.equals(path.get());
                peer[2]++;
                assert path.get()==null;
            }catch(IOException expected){
                assert !stage.equals("stable")&&sent.size()==0&&RouteChange.retryable(expected.getMessage());
            }finally{post.disconnect(http);}
            peer[0]=1;peer[1]=2;peer[2]=3;
            assert path.get()==null:"stale lookup became valid again";
        }
        System.out.println("PASS native loopback path and simulated AllStarLink changes before HTTP body and UDP login");
    }
    static AslStats.Info directory()throws Exception{
        var report=new JSONObject("""
            {"stats":{"node":12345,"data":{"apprptvers":"HamVOIP-1.7.1-01/22/2022"}},
             "node":{"Status":"Active","node_remotebase":false,"port":"4568","ipaddr":"192.0.2.53"}}
            """);
        var info=AslStats.parse(NUMBER,report);
        assert info.hamvoip&&info.ip.getHostAddress().equals("192.0.2.53")&&info.port==4568;
        assert !AslStats.parse("12346",report).hamvoip;
        report.getJSONObject("stats").getJSONObject("data").put("apprptvers","Not HamVOIP");
        assert !AslStats.parse(NUMBER,report).hamvoip;
        for(String invalid:List.of("localhost","10.0.0.1","192.0.2.256","127.1","192.0.2.01")){
            report.getJSONObject("node").put("ipaddr",invalid);
            assert AslStats.parse(NUMBER,report).ip==null;
        }
        AslStats.request(NUMBER,Master.now(),Runnable::run,()->info).get();
        var dns=new AslDirectory((host,type,running)->type.equals("SRV")?
            List.of("5 0 4569 "+AslRoute.name(NUMBER)+".","5 0 4568 "+AslRoute.name(NUMBER)+"."):
            List.of("192.0.2.52","192.0.2.53"));
        var ranked=AslResolver.resolve(NUMBER,()->true,dns);
        assert ranked.getAddress().equals(info.ip)&&ranked.getPort()==4568;
        try{AslStats.match(info,new InetAddress[]{AslDirectory.numeric("192.0.2.52")});throw new AssertionError();}
        catch(AslResolver.AddressMismatch expected){}
        return info;
    }
    static Session make(Conduit ui,QuickTune.Mode mode)throws Exception{
        var st=ui.station;
        st.mode.setSelectedIndex(mode.ordinal());
        st.target.setText(mode==ASL?"WT "+NUMBER:NUMBER);
        st.id.setText("54321");st.secret.setText("fixture");
        if(mode==IAX){
            st.host.setText("node.example.org:4570");st.user.setText("fixture");
            st.extension.setText(NUMBER);st.context.setText("iaxrpt");
        }
        var s=new Session(ui,true,mode);s.link=st.create(s);ui.session=s;
        return s;
    }
    static void registryReplies()throws Exception{
        NodeRegistry.checkStatus(200);
        for(int status:new int[]{401,403,408,502,503,504,400}){
            try{NodeRegistry.checkStatus(status);throw new AssertionError();}
            catch(IOException e){
                String reason=NodeLease.failureReason(e);
                assert RouteChange.retryable(reason)==AslBackoff.temporary(status);
                assert reason.equals("AllStarLink registration refused")== (status==401||status==403);
            }
        }
        String ok="{\"data\":{\"54321\":\"Successfully registered\"},\"ipaddr\":\"8.8.8.8\",\"refresh\":45}";
        assert NodeRegistry.parse(ok,"54321")==45;
        for(String bad:List.of(ok.replace("54321","12345"),ok.replace("\"Successfully registered\"","[\"Successfully registered\"]"),
                ok.replace("8.8.8.8","10.1.2.3"),ok.replace("Successfully","Denied\\nSuccessfully"))){
            try{NodeRegistry.parse(bad,"54321");throw new AssertionError();}
            catch(IOException e){
                assert !RouteChange.retryable(e.getMessage());
                assert e.getMessage().contains("declined")==bad.contains("Denied");
            }
        }
    }
    static void closingRegistration(Conduit ui,String outcome)throws Exception{
        var old=make(ui,NODE);
        old.stationBinding=ui.station.binding();old.destination=ui.station.destination();
        old.wasOnline=true;old.active=false;old.link.discardUnstarted();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var registry=new NodeLease.Registry(){
            public String number(){return "54321";}
            public InetSocketAddress resolve(String n,java.util.function.BooleanSupplier active){throw new AssertionError();}
            public int register(String station,java.util.function.BooleanSupplier active)throws IOException{
                entered.countDown();
                while(true)try{release.await();break;}catch(InterruptedException ignored){}
                if(outcome.equals("refuse"))NodeRegistry.checkStatus(403);
                return 60;
            }
        };
        var lease=new NodeLease(registry,"N0ABC",()->true,null,()->{},old.link.iax.peer::accessDenied);
        var field=IaxLink.class.getDeclaredField("lease");field.setAccessible(true);field.set(old.link.iax,lease);
        var timer=NodeLease.class.getDeclaredField("timer");timer.setAccessible(true);
        var pool=(ScheduledExecutorService)timer.get(lease);
        try{
            pool.execute(lease::renew);assert entered.await(2,TimeUnit.SECONDS);lease.close();
            ui.finished("IAX connection lost");
            var retry=ui.recovery;assert retry!=null;retry.stop();
            ui.resumeRecovery(retry,old,1,true);
            assert ui.recovery==retry&&retry.isRunning()&&ui.session==old&&ui.waitingForNode();
            assert ui.desk.badge.getText().equals("WAITING")&&!ui.ptt.isEnabled();
            if(outcome.equals("cancel"))ui.connect();
            if(outcome.equals("timeout")){
                ui.nodeDeadline=System.nanoTime()-1;ui.resumeRecovery(retry,old,1,true);
                assert ui.state.getText().contains("still closing");
            }
            release.countDown();assert pool.awaitTermination(2,TimeUnit.SECONDS);
            retry.stop();ui.resumeRecovery(retry,old,1,false);
            if(outcome.equals("refuse"))assert ui.state.getText().contains("registration refused");
            if(outcome.equals("clear")){
                assert ui.recovery==retry&&ui.waitingForRoute&&!ui.waitingForNode();
                ui.connect();
            }
            assert ui.recovery==null&&ui.session==null&&!ui.waitingForNode();
        }finally{release.countDown();lease.close();}
    }
    static void echoPath(Conduit ui)throws Exception{
        for(boolean proxy:new boolean[]{false,true}){
            var s=new Session(ui,false,ECHOLINK);
            var m=s.link=new Master("N0ABC",Destination.echoCode("123456"),new byte[0],s);
            try{
                m.el.route(proxy);s.wasOnline=s.online=m.connected=true;
                long[] route={1,2,3};s.observeRoute(route,0);
                Object original=m.el.pathBoundary();
                s.hold.start(TalkHold.Input.SPACE,System.nanoTime(),10);
                s.observeRoute(null,0);
                Object lost=m.el.pathBoundary();
                assert lost!=original&&s.routeMissing&&!s.hold.live(System.nanoTime());
                s.observeRoute(null,0);assert lost==m.el.pathBoundary();
                s.observeRoute(route,0);
                Object back=m.el.pathBoundary();
                assert back!=lost&&s.waitingForPeer&&!s.routeMissing;
                s.observeRoute(route,0);assert back==m.el.pathBoundary();
                s.observeRoute(new long[]{2,2,3},0);
                assert back!=m.el.pathBoundary()&&s.waitingForPeer;
            }finally{m.discardUnstarted();}
        }
        System.out.println("PASS Windows EchoLink Direct and proxy loss, return, stable route and interface switch");
    }
    static void activePath(Conduit ui)throws Exception{
        var s=new Session(ui,false);
        var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",4569,91,new byte[]{1},s);
        s.wasOnline=s.online=m.connected=true;
        long[] route={1,2,3};
        s.observeRoute(route.clone(),0);
        long sleep=0;
        for(var input:TalkHold.Input.values()){
            m.acknowledge(Master.now());
            assert m.freshAck()&&!s.routePaused();
            s.hold.start(input,System.nanoTime(),10);
            s.observeRoute(route.clone(),sleep);
            assert s.hold.live(System.nanoTime());
            long previous=Master.now();
            if(input.ordinal()<3)route[input.ordinal()]++;
            else sleep+=250;
            s.observeRoute(route.clone(),sleep);
            assert !s.hold.live(System.nanoTime())&&!s.hold.canDrain()&&s.waitingForPeer&&!s.routeMissing;
            m.acknowledge(Master.now(),previous);
            s.observeRoute(route.clone(),sleep);
            assert !m.freshAck()&&s.routePaused();
            Thread.sleep(3);
            m.acknowledge(Master.now());
            s.observeRoute(route.clone(),sleep);
            assert m.freshAck()&&!s.routePaused()&&!s.hold.live(System.nanoTime());
        }
        m.discardUnstarted();
        System.out.println("PASS interface, gateway, source and wake changes cancel every hold until a new confirmation");
    }
    static void stalledAdapters(Conduit ui)throws Exception{
        var s=new Session(ui,false,BRANDMEISTER);
        var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",4569,91,new byte[]{1},s);
        s.wasOnline=s.online=m.connected=true;
        var release=new CountDownLatch(1);
        var returned=new CountDownLatch(2);
        var started=new java.util.concurrent.atomic.AtomicInteger();
        try{
            s.hold.start(TalkHold.Input.GLOBAL,System.nanoTime(),30);
            long start=Master.now();
            for(int n=0;n<4;n++){
                s.checkPeerRoute(()->{
                    started.incrementAndGet();
                    try{release.await(3,TimeUnit.SECONDS);}
                    catch(InterruptedException e){throw new AssertionError(e);}
                    finally{returned.countDown();}
                    return new long[]{9,9,9};
                });
                assert s.routeMissing&&!s.hold.live(System.nanoTime())&&!s.hold.canDrain();
                assert s.unverifiedRoute()&&s.routeWarning().equals("Network check failed");
            }
            assert Master.now()-start<1200&&started.get()==2;
            // A new connection must not inherit a stuck adapter or reserve
            // the radio on an unverified path while both workers are busy.
            var fresh=ui.session=new Session(ui,false,BRANDMEISTER);
            var link=fresh.link=new Master("N0ABC",1234567,"127.0.0.1",4569,91,new byte[]{1},fresh,false);
            try(var peer=new SessionSocket(InetAddress.getByName("127.0.0.1"),4569)){
                link.socket=peer;fresh.wasOnline=fresh.online=link.connected=true;link.acknowledge(Master.now());
                Object ticket=fresh.pressTicket();assert ticket!=null;
                long pressed=Master.now();
                fresh.talk(TalkHold.Input.GLOBAL,()->{throw new AssertionError("Reserved unverified path");});
                assert Master.now()-pressed<350&&fresh.routeMissing&&!fresh.acceptsPress(ticket);
                assert !fresh.transmitting&&!link.transmitting()&&!fresh.hold.canDrain();
            }finally{link.discardUnstarted();ui.session=null;}
            release.countDown();
            assert returned.await(1,TimeUnit.SECONDS);
            long[] current={1,2,3};
            s.checkPeerRoute(()->current);
            assert started.get()==2&&!s.routeMissing&&s.waitingForPeer;
            Thread.sleep(4);m.acknowledge(Master.now());s.checkPeerRoute(()->current);
            assert !s.routePaused()&&!s.hold.live(System.nanoTime());
        }finally{release.countDown();m.discardUnstarted();}
        System.out.println("PASS two stalled native route workers, fresh global PTT rejected, expired queued probes discarded and clean recovery");
    }
    static void routeIndicators(Conduit ui)throws Exception{
        var desk=ui.desk;
        var s=ui.session=new Session(ui,false,BRANDMEISTER);
        var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",4569,91,new byte[]{1},s,false);
        s.wasOnline=s.online=m.connected=true;
        int original=ui.prefs.getInt("screenPTT",0);
        try{
            ui.prefs.putInt("screenPTT",0);
            for(boolean hardware:new boolean[]{false,true}){
                ui.accessory.testing=!hardware;ui.accessory.ready=hardware;
                for(int page=0;page<4;page++){
                    desk.showPage(page);desk.refresh();
                    assert desk.badge.getText().equals("READY")&&ui.ptt.isEnabled()&&ui.ptt.isVisible()!=hardware;
                    s.routeChanged(false);desk.refresh();
                    assert desk.badge.getText().equals("NO ROUTE")&&!ui.ptt.isEnabled();
                    assert ui.ptt.getText().equals("Waiting for network")&&desk.hint.getText().contains("Network unavailable");
                    s.checkPeerRoute(()->{throw new IllegalStateException("adapter busy");});desk.refresh();
                    assert desk.badge.getText().equals("CHECKING")&&!ui.ptt.isEnabled();
                    assert ui.ptt.getText().equals("Checking network")&&desk.hint.getText().contains("Network check failed");
                    assert desk.badge.getToolTipText().contains("Network check failed");
                    s.checkPeerRoute(()->null);desk.refresh();
                    assert desk.badge.getText().equals("NO ROUTE")&&!ui.ptt.isEnabled();
                    s.transmitting=true;desk.refresh();
                    assert desk.badge.getText().equals("End PTT")&&desk.txHistory.isVisible();
                    s.transmitting=false;s.routeChanged(true);desk.refresh();
                    assert desk.badge.getText().equals("CHECKING")&&!ui.ptt.isEnabled();
                    assert ui.ptt.getText().equals("Waiting for station")&&desk.hint.getText().contains("fresh radio reply");
                    Thread.sleep(4);m.acknowledge(Master.now());s.routeChanged(true);desk.refresh();
                    assert desk.badge.getText().equals("READY")&&ui.ptt.isEnabled();
                }
            }
        }finally{
            ui.prefs.putInt("screenPTT",original);ui.accessory.testing=true;ui.accessory.ready=false;
            m.discardUnstarted();ui.session=null;desk.showPage(0);
        }
        System.out.println("PASS network loss, waiting for peer, End PTT and recovery across four tabs with visible and hidden PTT");
    }
    static void successiveCallers(Conduit ui)throws Exception{
        var s=make(ui,IAX);
        assert ui.leveling;
        double[] power=new double[2];
        try{
            for(int turn=0;turn<8;turn++){
                int gain=(turn%2==0)?16000:2000;
                s.station(turn%2==0?"K1ABC":"N0XYZ");
                var fresh=new ReceiveLevel();
                for(int block=0;block<25;block++){
                    var samples=new short[160];
                    for(int i=0;i<160;i++){
                        double t=(block*160+i)/8000.0;
                        double phase=2*Math.PI*(138*t+12*t*t);
                        samples[i]=(short)Math.round(gain*(.6*Math.sin(phase)+.2*Math.sin(3*phase)+.12*Math.sin(7*phase)));
                    }
                    s.audio(0,IaxLink.pack(samples));
                    var heard=s.queue.remove();
                    assert heard.id()==turn+1&&Arrays.equals(heard.samples(),fresh.apply(samples)):
                        "Gain carried across callers at "+turn+"/"+block;
                    for(double x:heard.samples())power[turn%2]+=x*x;
                }
                s.audio(0,null);
            }
            double spread=Math.abs(10*Math.log10(power[0]/power[1]));
            System.out.printf(Locale.ROOT,"Windows IAX 8 alternating 500 ms callers, 18.06 dB input spread, %.2f dB output%n",spread);
            assert spread<3:spread;
        }finally{s.link.discardUnstarted();ui.session=null;}
    }
    static void liveHistory(Conduit ui)throws Exception{
        var s=make(ui,IAX);
        var dialog=new ConnectionHistory(ui);
        try{
            dialog.addNotify();dialog.setSize(340,250);dialog.validate();
            assert !dialog.isModal()&&dialog.timer.isRunning();
            s.online=true;
            dialog.refresh();
            assert dialog.state.getText().contains("Listen only")&&dialog.details.getText().contains(s.link.target());
            s.transmitting=true;
            s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            assert s.hold.live(System.nanoTime());
            dialog.escape();
            assert !s.hold.live(System.nanoTime())&&dialog.isDisplayable();
            s.transmitting=false;
            s.playback.missing=true;dialog.refresh();
            assert dialog.state.getText().contains("Retrying audio");
            s.waitingForPeer=true;dialog.refresh();
            assert dialog.state.getText().equals("Checking route")&&dialog.details.getText().contains("Speaker unavailable");
            s.routeMissing=true;dialog.refresh();
            assert dialog.state.getText().equals("Network unavailable")&&dialog.details.getText().contains("Speaker unavailable");
            s.playback.missing=false;dialog.refresh();
            assert dialog.state.getText().equals("Network unavailable")&&!dialog.details.getText().contains("Speaker unavailable");
            s.routeMissing=s.waitingForPeer=false;
            s.playback.missing=false;
            ui.event("Test route "+"X".repeat(200),false);
            dialog.refresh();dialog.validate();
            assert dialog.details.getWidth()<=dialog.details.getParent().getWidth();
            dialog.details.select(0,5);
            ui.event("Second event",false);
            ui.recovery=new javax.swing.Timer(3000,e->{throw new AssertionError();});
            ui.waitingForRoute=true;dialog.refresh();
            assert dialog.state.getText().equals("Waiting for network");
            assert dialog.details.getSelectedText().equals("Route")&&!dialog.details.getText().contains("Second event");
            dialog.details.setCaretPosition(0);
            ui.waitingForRoute=false;ui.retryAt=System.nanoTime()+3_000_000_000L;
            dialog.refresh();
            assert dialog.state.getText().startsWith("Retry in ")&&dialog.details.getText().contains("Second event");
            s.link.discardUnstarted();ui.connect();dialog.refresh();
            assert ui.session==null&&ui.recovery==null&&dialog.state.getText().equals("Offline");
        }finally{dialog.dispose();}
        assert !dialog.timer.isRunning();
        System.out.println("PASS live history, narrow wrapping, copy selection, output loss, retry cancellation and timer cleanup");
    }
    static void verify()throws Exception{
        FlatDarkLaf.setup();Skin.theme();
        var ui=new Conduit();
        try{
            ui.station.call.setText("N0ABC");
            activePath(ui);
            stalledAdapters(ui);
            routeIndicators(ui);
            echoPath(ui);
            successiveCallers(ui);
            liveHistory(ui);
            registryReplies();
            for(var mode:List.of(NODE,ASL)){
                var route=make(ui,mode);
                try{
                    String reason=mode==NODE?"AllStarLink registration service unavailable":"AllStarLink portal busy • reconnect manually";
                    assert route.nextRecovery(reason,0)==0;
                    route.wasOnline=true;
                    assert route.nextRecovery(reason,0)==(mode==NODE?1:0);
                    route.wasOnline=false;
                    route.recoveryAttempt=1;
                    assert route.nextRecovery(reason,0)==(mode==NODE?2:0);
                    route.failed(mode==NODE?"AllStarLink registration rate limited":"AllStarLink rate limit • wait before retrying");
                    assert route.nextRecovery(route.reason,0)==0;
                }finally{route.link.discardUnstarted();ui.session=null;}
            }
            System.out.println("PASS bare 503 only recovers established Node routes, explicit waits stop retries");
            for(String outcome:List.of("clear","cancel","timeout","refuse"))closingRegistration(ui,outcome);
            System.out.println("PASS delayed node refresh, route wait, cancellation, bounded timeout and late refusal");
            for(var mode:List.of(ASL,NODE,IAX)){
                var s=make(ui,mode);
                assert mode==IAX?s.link.iax.currentNetwork instanceof SetupPath:s.link.iax.currentNetwork instanceof AslPath;
                s.online=s.link.connected=true;
                AslStats.identify(s.link);
                if(mode!=IAX){
                    long until=System.nanoTime()+1_000_000_000L;
                    while(!s.link.iax.hamvoip&&System.nanoTime()<until)Thread.sleep(2);
                    assert s.link.iax.hamvoip;
                }else assert !s.link.iax.hamvoip;
                ui.desk.refresh();
                assert ui.desk.mode.getText().equals(mode==IAX?IAX.label:
                    mode==NODE?"HamVOIP  ·  Node Mode":"HamVOIP  ·  AppAuth"):ui.desk.mode.getText();
                assert s.listen&&s.link.listenOnly;
                s.link.discardUnstarted();ui.session=null;
            }
            var ips=new InetAddress[]{InetAddress.getByName("127.0.0.1"),InetAddress.getByName("127.0.0.2"),
                InetAddress.getByName("127.0.0.3"),InetAddress.getByName("127.0.0.4")};
            var seen=new HashSet<InetAddress>();
            Session previous=null;
            for(int attempt=1;attempt<=3;attempt++){
                var s=make(ui,IAX);
                if(previous!=null)s.advanceRoute(previous);
                assert s.routeAttempt==attempt&&!s.transmitting&&s.link.listenOnly;
                s.link.iax.run(()->new DatagramSocket((SocketAddress)null),socket->{
                    assert seen.add(socket.getInetAddress());
                    throw new PortUnreachableException();
                },host->{assert host.equals("node.example.org");return ips;});
                assert s.canAdvance()==(attempt<3);
                s.manual=true;assert !s.canAdvance();
                s.stop();previous=s;
            }
            assert seen.size()==3;
            System.out.println("PASS Windows HamVOIP Node and WT labels, verified directory tie, IAX Direct isolation and three distinct routes");
        }finally{ui.session=null;ui.dispose();}
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsRoutesTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");resolver();handoff();directory();
            SwingUtilities.invokeAndWait(()->{try{verify();}catch(Exception e){throw new RuntimeException(e);}});
        }catch(Throwable e){e.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
