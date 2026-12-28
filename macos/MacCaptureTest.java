package local.relay.voice;

import java.net.*;
import javax.swing.SwingUtilities;
import com.formdev.flatlaf.FlatDarkLaf;

// Adapted from Windows a0733269. No physical microphone or remote network.
final class MacCaptureTest {
    static void shortTurns()throws Exception{
        var create=new java.util.concurrent.FutureTask<Conduit>(Conduit::new);
        SwingUtilities.invokeAndWait(create);
        var app=create.get();
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[]{1},s,false);
        var opened=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var task=new java.util.concurrent.FutureTask<Void>(()->{
            s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->{
                opened.countDown();
                if(!resume.await(3,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("stalled mic");
                throw new java.io.IOException("late driver return");
            });
            return null;
        });
        try{
            m.connected=s.online=true;m.acknowledge(Master.now());
            assert m.unlockGroup(91,30,true)&&m.reserve();
            SwingUtilities.invokeAndWait(()->app.session=s);
            s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            s.transmitting=true;
            Thread.ofPlatform().daemon().start(task);
            assert opened.await(1,java.util.concurrent.TimeUnit.SECONDS);
            synchronized(m){
                m.traffic(false);
                for(int caller:new int[]{2345678,3456789}){
                    s.audio(caller,new byte[27],0);
                    SwingUtilities.invokeAndWait(()->{
                        assert app.state.getText().startsWith("Receiving"):app.state.getText();
                    });
                    s.audio(0,null,0);
                    SwingUtilities.invokeAndWait(()->{
                        assert app.state.getText().equals("Listening"):app.state.getText();
                    });
                }
                assert !task.isDone();
            }
        }finally{
            resume.countDown();
            m.disconnect();
            SwingUtilities.invokeAndWait(()->{app.session=null;app.dispose();});
        }
        System.out.println("PASS Mac status returns to Listening between two short callers during mic cleanup");
    }
    static void headerOnly(Conduit app,QuickTune.Mode mode,boolean early)throws Exception{
        var s=new Session(app,false,mode);
        var m=s.link=switch(mode){
            case BRANDMEISTER->new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[]{1},s,false);
            case ECHOLINK->new Master("N0ABC",Destination.echoCode("123456"),new byte[]{1},s);
            case P25->new Master("N0ABC",1234567,Destination.p25Code("10200"),s);
            case NXDN->new Master("N0ABC",12345,Destination.nxdnCode("31313"),s);
            case YSF->new Master("N0ABC",Destination.ysfCode("00023"),s);
            case M17->new Master("N0ABC",new M17Hosts.Entry(new String[]{"M17-002","A","127.0.0.1","17000","GB","Fixture"}),'A',s);
            default->throw new AssertionError(mode);
        };
        var opened=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var task=new java.util.concurrent.FutureTask<Void>(()->{
            s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->{
                opened.countDown();
                if(!resume.await(3,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("stalled mic");
                throw new java.io.IOException("late driver return");
            });
            return null;
        });
        try{
            m.connected=s.online=true;m.acknowledge(Master.now());
            assert m.unlockGroup(m.tg,30,true)&&m.reserve();
            s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            if(!early){
                s.transmitting=true;
                Thread.ofPlatform().daemon().start(task);
                assert opened.await(1,java.util.concurrent.TimeUnit.SECONDS);
            }
            if(m.nxdn!=null){
                var peer=new Nxdn("K1ABC",54321,31313);
                m.nxdn.accept(peer.packet(false,0,null),43,20);
                long until=m.occupiedUntil;
                m.nxdn.accept(new Nxdn("W1XYZ",123,31313).packet(true,0,null),43,30);
                assert m.occupiedUntil==until;
                m.nxdn.accept(peer.packet(true,0,null),43,40);
                assert m.occupiedUntil-Master.now()<=Master.TURNAROUND_MS;
            }else if(m.el!=null){
                m.el.speechStarted();m.el.end();
            }else{
                if(m.p25!=null)m.p25.activity();
                else if(m.m17!=null)m.m17.activity();
                else if(m.ysf!=null)m.ysf.activity();
                else m.traffic(false);
                m.traffic(true);
            }
            // Simulate turnaround expiring before the next watchdog tick.
            m.occupiedUntil=0;
            if(early){s.transmitting=true;Thread.ofPlatform().daemon().start(task);}
            long limit=System.nanoTime()+200_000_000L;
            while(s.transmitting&&System.nanoTime()<limit)Thread.sleep(1);
            assert !s.transmitting&&!s.hold.canDrain():"header-only turn left PTT pending";
            assert early?opened.getCount()==1:!task.isDone();
            resume.countDown();
            task.get(1,java.util.concurrent.TimeUnit.SECONDS);
        }finally{resume.countDown();m.disconnect();}
        System.out.println("PASS Mac "+mode+" carrier without voice "+(early?"before capture":"during stalled mic startup"));
    }
    static void callerWins(Conduit app,boolean early)throws Exception{
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[]{1},s,false);
        var opened=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var task=new java.util.concurrent.FutureTask<Void>(()->{
            s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->{
                opened.countDown();
                if(!resume.await(3,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("stalled mic");
                throw new java.io.IOException("late driver return");
            });
            return null;
        });
        try{
            m.connected=s.online=true;m.acknowledge(Master.now());
            assert m.unlockGroup(91,30,true)&&m.reserve();
            s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            if(!early){
                s.transmitting=true;
                Thread.ofPlatform().daemon().start(task);
                assert opened.await(1,java.util.concurrent.TimeUnit.SECONDS);
            }
            synchronized(m){
                // Check an empty payload before announcing a competing carrier.
                // After traffic(), the watchdog may cancel the hold immediately.
                if(!early){
                    s.audio(2345678,new byte[0],0);
                    assert s.queue.isEmpty()&&s.hold.live(System.nanoTime());
                }
                m.traffic(false);
                s.audio(2345678,new byte[27],0);
                assert s.sampleCount==480&&s.queue.size()==1:"lost first burst";
                var block=s.queue.peek();
                assert s.waitNanos(block,block.queuedAt())>0:"playback blocked";
            }
            if(early)Thread.ofPlatform().daemon().start(task);
            long until=System.nanoTime()+500_000_000L;
            while((early?!task.isDone():s.transmitting)&&System.nanoTime()<until)Thread.sleep(1);
            assert !s.transmitting&&!m.transmitting()&&!s.hold.canDrain():"capture not released";
            assert early?opened.getCount()==1:!task.isDone();
            s.audio(2345678,new byte[27],0);
            // Skip while the old driver is still blocked must also work.
            assert s.queue.size()==2;
            s.skipCurrent();
            assert s.queue.isEmpty();
            resume.countDown();
            task.get(1,java.util.concurrent.TimeUnit.SECONDS);
            assert s.queue.isEmpty()&&s.sampleCount==960&&s.clip.size()==1920;
            assert s.speaker.equals("2345678");
            s.audio(0,null,0);
            assert s.decoder==0;
        }finally{resume.countDown();m.discardUnstarted();}
        System.out.println("PASS Mac DMR caller preserved "+(early?"before capture":"during stalled mic startup"));
    }
    static void wake(Conduit app,String point)throws Exception{
        var loop=new Loop();
        var local=InetAddress.getByName("127.0.0.1");
        var suspended=new java.util.concurrent.atomic.AtomicLong(point.equals("startup")?1250:1000);
        int target=point.startsWith("locked")?Integer.parseInt(point.substring(6)):0;
        int[] checks={0};
        Master[] owner={null};
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER,suspended::get,()->{
            if(Thread.holdsLock(owner[0])&&++checks[0]==target)suspended.set(1250);
            return Master.now()+suspended.get();
        });
        try(var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
            loop.s=sink;sink.setSoTimeout(1000);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},loop,false);
            m.socket=peer;s.online=m.connected=true;m.acknowledge(Master.now());
            assert m.unlockGroup(91,30,true)&&m.reserve();
            s.transmitting=true;s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            var type=javax.sound.sampled.TargetDataLine.class;
            int[] reads={0};
            boolean[] fresh={false};
            owner[0]=m;
            var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class[]{type},(proxy,method,args)->switch(method.getName()){
                    case "start","close"->null;
                    case "open"->{if(!fresh[0]&&point.equals("open"))suspended.set(1250);yield null;}
                    case "stop"->{if(point.equals("tail"))suspended.set(1250);yield null;}
                    case "isOpen"->{
                        if(!fresh[0]&&point.equals("header")&&m.transmitting())suspended.set(1250);
                        yield true;
                    }
                    case "available"->{
                        if(reads[0]>=2||reads[0]==1&&point.equals("tail"))s.hold.release(TalkHold.Input.TID);
                        yield 1920;
                    }
                    case "read"->{
                        if(++reads[0]==2&&!fresh[0]&&target==0)suspended.set(point.equals("below")?1249:1250);
                        yield args[2];
                    }
                    default->throw new AssertionError(method);
                });
            s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic,1000,suspended::get);
            assert !s.transmitting&&!s.hold.canDrain();
            if(point.equals("startup")||point.equals("open"))assert reads[0]==0:"Mic read after waking before startup";
            else if(target>0){
                assert suspended.get()==1250;
                if(target>=2){
                    loop.recv(0x911);
                    if(target>=3)loop.recv(0x920);
                    if(target>=4)loop.recv(0x920);
                    loop.recv(0x912);
                }
            }else{
                loop.recv(0x911);
                if(!point.equals("header"))loop.recv(0x920);
                if(point.equals("below")){loop.recv(0x920);loop.recv(0x920);}
                loop.recv(0x912);
            }
            sink.setSoTimeout(40);
            try{sink.receive(new DatagramPacket(new byte[512],512));throw new AssertionError(point);}
            catch(SocketTimeoutException expected){}
            fresh[0]=true;reads[0]=0;sink.setSoTimeout(1000);
            m.acknowledge(Master.now());
            assert m.unlockGroup(91,30,true)&&m.reserve();
            s.transmitting=true;s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic,1250,()->1250);
            loop.recv(0x911);loop.recv(0x920);
            if(!point.equals("tail"))loop.recv(0x920);
            loop.recv(0x920);loop.recv(0x912);
            m.disconnect();
        }
        System.out.println("PASS Mac capture wake boundary "+point);
    }
    static void p25Release(Conduit app,boolean cancel,boolean wake)throws Exception{
        var suspended=new java.util.concurrent.atomic.AtomicLong(1000);
        Master[] owner={null};
        var packets=new java.util.ArrayList<byte[]>();
        var s=new Session(app,false,QuickTune.Mode.P25,suspended::get,()->{
            if(wake&&packets.size()==15&&Thread.holdsLock(owner[0]))suspended.set(1250);
            return Master.now()+suspended.get();
        });
        var m=s.link=new Master("N0ABC",1234567,Destination.p25Code("10200"),new Loop());
        owner[0]=m;
        // Fifteen voice blocks require the longest paced finish, 21 blocks.
        m.p25.attach(packet->{
            packets.add(packet);
            if(cancel&&packets.size()==21)s.hold.stop();
        });
        m.p25.linked();s.online=true;
        assert m.unlockGroup(m.tg,30,false)&&m.reserve();
        int[] reads={0};
        var type=javax.sound.sampled.TargetDataLine.class;
        var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
            new Class[]{type},(proxy,method,args)->switch(method.getName()){
                case "open","start","stop","close"->null;
                case "isOpen"->true;
                case "available"->{
                    if(reads[0]==15){s.hold.release(TalkHold.Input.TID);yield 0;}
                    yield 640;
                }
                case "read"->{reads[0]++;yield args[2];}
                default->throw new AssertionError(method);
            });
        s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
        s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic);
        assert reads[0]==15&&!m.transmitting()&&!s.transmitting;
        if(wake){
            assert suspended.get()==1250&&packets.size()==15&&!java.util.Arrays.equals(packets.getLast(),P25.end()):packets.size();
            System.out.println("PASS Mac P25 wake at first locked padding check");
            return;
        }
        assert packets.size()==(cancel?21:37):packets.size();
        assert java.util.Arrays.equals(packets.getLast(),P25.end())!=cancel;
        System.out.println("PASS P25 microphone release, "+(cancel?"cancel during paced ending":"21 paced blocks and END"));
    }
    static void checkReleaseStatus()throws Exception{
        var create=new java.util.concurrent.FutureTask<Conduit>(Conduit::new);
        SwingUtilities.invokeAndWait(create);
        var app=create.get();
        try{
            for(String stall:new String[]{"wakeRead","wakeOpen","readCancel","readRelease","readSlow"})stalledMicrophone(app,stall);
        }finally{SwingUtilities.invokeAndWait(()->{app.session=null;app.dispose();});}
        System.out.println("PASS Mac DMR stalled release, cancellation and 35 ms codec tail return Home to Listening");
    }
    static void stalledMicrophone(Conduit app,String stall)throws Exception{
        boolean wake=stall.startsWith("wake");
        var sleep=new java.util.concurrent.atomic.AtomicLong(1000);
        boolean cancel=stall.equals("readCancel"),slow=stall.equals("readSlow");
        boolean release=stall.equals("readRelease")||cancel||slow;
        boolean outputFailure=stall.startsWith("speaker");
        String methodName=switch(stall){
            case "wakeOpen"->"open";
            case "wakeRead"->"read";
            default->release||outputFailure?"read":stall;
        };
        boolean startup=methodName.equals("open")||stall.equals("start");
        var loop=new Loop();
        var local=InetAddress.getByName("127.0.0.1");
        var blocked=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var closed=new java.util.concurrent.atomic.AtomicInteger();
        var original=app.radioOutput;
        if(outputFailure){
            var first=new MacOutputTest.Endpoint();
            first.broken=!stall.equals("speakerPartial");
            first.firstWrite=2;
            var devices=new java.util.ArrayDeque<>(java.util.List.of(first,new MacOutputTest.Endpoint()));
            app.radioOutput=()->devices.remove().line();
        }
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        app.radioOutput=original;
        try(var output=s.playback;var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
            if(outputFailure)output.openForSession(false,System.nanoTime());
            loop.s=sink;sink.setSoTimeout(2000);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},loop,false);
            m.socket=peer;s.online=m.connected=true;m.acknowledge(Master.now());
            assert m.unlockGroup(91,30,true)&&m.reserve();
            s.transmitting=true;s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            var type=javax.sound.sampled.TargetDataLine.class;
            if(release||wake)SwingUtilities.invokeAndWait(()->{app.session=s;app.status("Preparing");});
            int[] reads={0},checks={0},afterStop={-1};
            var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class[]{type},(proxy,method,args)->{
                    String name=method.getName();
                    if(name.equals("close"))closed.incrementAndGet();
                    if(name.equals("stop"))afterStop[0]=0;
                    // After read, before header, after header. After stop,
                    // check once before encoding and again inside the tail gate.
                    boolean header=name.equals("isOpen")&&reads[0]==1&&++checks[0]==3;
                    boolean tail=name.equals("isOpen")&&afterStop[0]>=0&&++afterStop[0]==2;
                    if((header&&stall.equals("header"))||(tail&&stall.equals("tail"))||
                       name.equals(methodName)&&(startup||reads[0]>=1)){
                        blocked.countDown();
                        if(!resume.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("stalled "+stall);
                    }
                    return switch(name){
                        case "open","start","stop","close"->null;
                        case "isOpen"->closed.get()==0;
                        case "available"->{
                            if(reads[0]>0&&!methodName.equals("read")&&!stall.equals("available"))s.hold.release(TalkHold.Input.TID);
                            yield 1920;
                        }
                        case "read"->{reads[0]++;yield args[2];}
                        default->throw new AssertionError(method);
                    };
                });
            var task=new java.util.concurrent.FutureTask<Void>(()->{
                s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic,1000,sleep::get);
                return null;
            });
            Thread.ofPlatform().daemon().start(task);
            try{
                if(!startup){loop.recv(0x911);if(!stall.equals("header"))loop.recv(0x920);}
                assert blocked.await(1,java.util.concurrent.TimeUnit.SECONDS):stall;
                if(!stall.equals("close")){
                    String expected=startup||stall.equals("header")?"MIC":"TX";
                    assert s.meterSource().equals(expected):stall+" "+s.meterSource();
                }
                if(stall.equals("close"))loop.recv(0x920); // Normal release drained the codec.
                if(wake){
                    sleep.set(1249);
                    Thread.sleep(60);
                    assert s.transmitting&&s.meterSource().equals(startup?"MIC":"TX"):stall+" below threshold";
                }
                long at=System.nanoTime();
                if(wake)sleep.set(1250);
                if(outputFailure){
                    if(stall.equals("speakerFlush"))output.flush();
                    else output.cue(new byte[320],()->true);
                }
                if(release){
                    if(cancel)s.hold.cancel(TalkHold.Input.TID);
                    else s.hold.release(TalkHold.Input.TID);
                    if(slow){
                        Thread.sleep(35);
                        resume.countDown();
                        loop.recv(0x920); // exactly one codec tail
                    }
                }
                if(!startup)loop.recv(0x912);
                if(outputFailure){
                    long elapsed=(System.nanoTime()-at)/1_000_000;
                    assert elapsed<150&&output.missing:stall+" "+elapsed;
                    assert !output.ready(System.nanoTime());
                    assert output.ready(System.nanoTime()+2_000_000_000L);
                    System.out.println("PASS Mac DMR "+stall+" to END "+elapsed+" ms before mic returned");
                }
                if(release){
                    long elapsed=(System.nanoTime()-at)/1_000_000;
                    System.out.println("Mac DMR "+stall+" to END "+elapsed+" ms");
                    assert elapsed<150:stall+" "+elapsed;
                    if(slow)task.get(2,java.util.concurrent.TimeUnit.SECONDS);
                }
                long until=System.nanoTime()+1_500_000_000L;
                while(s.transmitting&&System.nanoTime()<until)Thread.sleep(2);
                assert s.meterSource().equals("RX")&&s.micLevel(System.nanoTime())==0:stall;
                assert task.isDone()==slow&&!m.transmitting()&&!s.transmitting&&!s.hold.canDrain():stall;
                if(wake){
                    long elapsed=(System.nanoTime()-at)/1_000_000;
                    assert elapsed<150:stall+" "+elapsed+" ms";
                    System.out.println("PASS Mac "+stall+" canceled in "+elapsed+" ms before driver returned");
                }
                if(release||wake){
                    var listening=new java.util.concurrent.atomic.AtomicBoolean();
                    while(!listening.get()&&System.nanoTime()<until){
                        SwingUtilities.invokeAndWait(()->listening.set(app.state.getText().equals("Listening")));
                        if(!listening.get())Thread.sleep(5);
                    }
                    assert listening.get():stall;
                    SwingUtilities.invokeAndWait(()->app.session=null);
                }
                // A late return must not send a tail or end somebody else's press.
                m.acknowledge(Master.now());
                assert m.unlockGroup(91,30,true)&&m.reserve();
                s.transmitting=true;s.hold.start(TalkHold.Input.SPACE,System.nanoTime(),30);
                m.startGroup();loop.recv(0x911);
                assert s.meterSource().equals("MIC"):stall;
                resume.countDown();task.get(2,java.util.concurrent.TimeUnit.SECONDS);
                assert closed.get()==1&&s.transmitting&&m.transmitting()&&s.hold.live(System.nanoTime()):stall;
                m.endCall();loop.recv(0x912);m.releaseGroup();s.hold.stop();s.transmitting=false;
                sink.setSoTimeout(80);
                try{sink.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("extra packet");}
                catch(SocketTimeoutException expected){}
            }finally{resume.countDown();m.disconnect();}
        }
    }
    static void blockedPipe(Conduit app,boolean stalledRead)throws Exception{
        var button=app.accessory;
        var closing=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var waiting=new java.util.concurrent.CountDownLatch(1);
        var stream=new java.io.InputStream(){
            final java.io.ByteArrayInputStream data=new java.io.ByteArrayInputStream(
                (stalledRead?"READY FF01\nKEY 0 ":"ERROR Button disconnected\n").getBytes());
            public int available(){return Math.max(1,data.available());}
            public int read(byte[] bytes,int off,int len){
                if(data.available()>0)return data.read(bytes,off,len);
                return read();
            }
            public int read(){
                if(data.available()>0)return data.read();
                if(!stalledRead)return -1;
                waiting.countDown();
                long end=System.nanoTime()+5_000_000_000L;
                while(resume.getCount()!=0&&System.nanoTime()<end){
                    try{resume.await(100,java.util.concurrent.TimeUnit.MILLISECONDS);}
                    catch(InterruptedException ignored){} // Native read ignores interrupt.
                }
                return -1;
            }
            public void close(){
                closing.countDown();
                try{if(!resume.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError();}
                catch(InterruptedException error){throw new AssertionError(error);}
            }
        };
        Process proc=new Process(){
            public java.io.InputStream getInputStream(){return stream;}
            public java.io.InputStream getErrorStream(){throw new AssertionError();}
            public java.io.OutputStream getOutputStream(){throw new AssertionError();}
            public int waitFor(){throw new AssertionError();}
            public int exitValue(){throw new IllegalThreadStateException();}
            public void destroy(){}
        };
        var loop=new Loop();
        var local=InetAddress.getByName("127.0.0.1");
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        try(var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
            loop.s=sink;sink.setSoTimeout(1500);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},loop,false);
            m.socket=peer;s.online=m.connected=true;m.acknowledge(Master.now());
            assert m.unlockGroup(91,30,true)&&m.reserve();
            s.transmitting=true;s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            button.owner=s;button.physical=true;
            var type=javax.sound.sampled.TargetDataLine.class;
            int[] reads={0};
            var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class[]{type},(proxy,method,args)->switch(method.getName()){
                    case "open","start","stop","close"->null;
                    case "isOpen"->true;
                    case "available"->reads[0]==0||stalledRead?1920:0;
                    case "read"->{
                        if(stalledRead)Thread.sleep(60);
                        reads[0]++;yield args[2];
                    }
                    default->throw new AssertionError(method);
                });
            var task=Thread.ofPlatform().daemon().start(()->s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic));
            try{
                loop.recv(0x911);loop.recv(0x920);
                int ticket=button.generation;
                var helper=Thread.ofPlatform().daemon().start(()->button.listen(proc,ticket));
                if(stalledRead)assert waiting.await(1,java.util.concurrent.TimeUnit.SECONDS);
                long start=System.nanoTime();
                assert closing.await(stalledRead?1800:750,java.util.concurrent.TimeUnit.MILLISECONDS):
                    "Button watchdog blocked, still held="+s.hold.live(System.nanoTime());
                if(stalledRead){
                    long ms=(System.nanoTime()-start)/1_000_000;
                    assert ms>=900&&ms<1800;
                    System.out.println("PASS Mac blocked native button read, "+ms+" ms");
                }
                assert !button.physical&&button.owner==null&&!s.hold.canDrain()&&!s.hold.live(System.nanoTime());
                if(stalledRead){
                    int packets=1;
                    while(true){
                        var packet=new DatagramPacket(new byte[512],512);
                        sink.receive(packet);
                        int kind=java.nio.ByteBuffer.wrap(packet.getData()).order(java.nio.ByteOrder.LITTLE_ENDIAN).getShort(8);
                        if(kind==0x912)break;
                        packets++;
                        assert kind==0x920&&packets<=32;
                    }
                    assert packets>10;
                }else loop.recv(0x912);
                task.join(1500);assert !task.isAlive()&&helper.isAlive();
                button.close();
                s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
                button.owner=s;button.physical=true;
                resume.countDown();helper.join(1500);
                button.event(ticket,false,false);
                assert !helper.isAlive()&&button.owner==s&&button.physical&&s.hold.live(System.nanoTime());
                button.close();
            }finally{resume.countDown();m.disconnect();}
        }
    }
    static void accessoryTail(Conduit app,String change)throws Exception{
        var loop=new Loop();
        var local=InetAddress.getByName("127.0.0.1");
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        try(var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
            loop.s=sink;sink.setSoTimeout(1200);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},loop,false);
            m.socket=peer;s.online=m.connected=true;m.acknowledge(Master.now());
            assert m.unlockGroup(91,30,true)&&m.reserve();
            var button=app.accessory;
            int ticket=button.generation;
            app.session=s;button.physical=true;
            boolean keyboard=change.equals("keyboard");
            var input=keyboard?TalkHold.Input.SPACE:TalkHold.Input.TID;
            if(!keyboard)button.owner=s;
            s.hold.start(input,System.nanoTime(),30);
            s.transmitting=true;
            int[] reads={0},checks={0};
            boolean[] stopped={false};
            var type=javax.sound.sampled.TargetDataLine.class;
            var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class[]{type},(proxy,method,args)->switch(method.getName()){
                    case "open","start","close"->null;
                    case "stop"->{stopped[0]=true;yield null;}
                    case "isOpen"->{
                        if(stopped[0]&&++checks[0]==2){
                            switch(change){
                                case "repeat"->button.event(ticket,true,true);
                                case "loss","keyboard"->button.disconnected(ticket,"test");
                                case "stale"->button.disconnected(ticket-1,"old");
                            }
                        }
                        yield true;
                    }
                    case "available"->{
                        if(reads[0]>0){
                            if(keyboard)s.hold.release(input);
                            else button.event(ticket,false,true);
                        }
                        yield 1920;
                    }
                    case "read"->{if(++reads[0]>2)throw new AssertionError("stuck button");yield args[2];}
                    default->throw new AssertionError(method);
                });
            s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic);
            assert checks[0]>=2:checks[0];
            loop.recv(0x911);loop.recv(0x920);
            if(!change.equals("repeat")&&!change.equals("loss"))loop.recv(0x920);
            loop.recv(0x912);
        }finally{
            app.session=null;app.accessory.close();
        }
        System.out.println("PASS Mac final TID packet check "+change);
    }
    static void shortcut(Conduit app,boolean replaced)throws Exception{
        var loop=new Loop();
        var local=InetAddress.getByName("127.0.0.1");
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        try(var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
            loop.s=sink;sink.setSoTimeout(1200);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},loop,false);
            m.socket=peer;s.online=m.connected=true;m.acknowledge(Master.now());
            assert m.unlockGroup(91,30,true)&&m.reserve();
            var token=new java.util.concurrent.atomic.AtomicLong(11);
            var global=TalkHold.Input.GLOBAL;
            assert !s.hold.startIfCurrent(global,System.nanoTime(),30,()->true,token::get,10);
            assert s.hold.startIfCurrent(global,System.nanoTime(),30,()->true,token::get,11);
            app.hotkey.owner=s;s.transmitting=true;
            int[] reads={0};
            var type=javax.sound.sampled.TargetDataLine.class;
            var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class[]{type},(proxy,method,args)->switch(method.getName()){
                    case "open","start","stop","close"->null;
                    case "isOpen"->true;
                    case "available"->{
                        // No worker or Swing release. Change during the second frame.
                        if(reads[0]>0)token.set(replaced?12:-1);
                        yield 1920;
                    }
                    case "read"->{if(++reads[0]>2)throw new AssertionError("stuck shortcut");yield args[2];}
                    default->throw new AssertionError(method);
                });
            s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic);
            assert !s.transmitting&&!s.hold.live(System.nanoTime());
            loop.recv(0x911);loop.recv(0x920);
            if(!replaced)loop.recv(0x920); // normal release permits the codec tail
            loop.recv(0x912);
            s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            app.hotkey.release();
            assert s.hold.live(System.nanoTime());
            s.hold.stop();m.disconnect();
        }
        System.out.println("PASS Mac capture without shortcut worker, "+(replaced?"new press cancels tail":"release drains tail")+", delayed release preserves TID");
    }
    static void stalledRoute(Conduit app)throws Exception{
        var loop=new Loop();
        var local=InetAddress.getByName("127.0.0.1");
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var completed=new java.util.concurrent.CountDownLatch(1);
        try(var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
            loop.s=sink;sink.setSoTimeout(1200);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},loop,false);
            m.socket=peer;s.online=m.connected=true;m.acknowledge(Master.now());
            assert !s.path.check(m,s.hold);
            assert m.unlockGroup(91,30,true)&&m.reserve();
            long previous=s.pressGeneration();
            s.transmitting=true;s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            var type=javax.sound.sampled.TargetDataLine.class;
            var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class[]{type},(proxy,method,args)->switch(method.getName()){
                    case "open","start","stop","close"->null;
                    case "isOpen"->true;
                    case "available"->1920;
                    case "read"->{Thread.sleep(60);yield args[2];}
                    default->throw new AssertionError(method);
                });
            var capture=Thread.ofPlatform().daemon().start(()->s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic));
            try{
                loop.recv(0x911);loop.recv(0x920);
                long start=System.nanoTime();
                assert s.path.check(m,s.hold,()->{
                    try{resume.await(4,java.util.concurrent.TimeUnit.SECONDS);}
                    catch(InterruptedException e){throw new AssertionError(e);}
                    finally{completed.countDown();}
                    return null;
                });
                assert !s.hold.canDrain()&&s.path.paused()&&!m.freshAck();
                int packets=0;
                while(true){
                    var packet=new DatagramPacket(new byte[512],512);
                    sink.receive(packet);
                    int kind=java.nio.ByteBuffer.wrap(packet.getData()).order(java.nio.ByteOrder.LITTLE_ENDIAN).getShort(8);
                    if(kind==0x912)break;
                    packets++;
                    assert kind==0x920&&packets<6;
                }
                long ms=(System.nanoTime()-start)/1_000_000;
                capture.join(1000);
                assert ms<500&&!capture.isAlive()&&!s.transmitting&&completed.getCount()==1;
                assert !s.acceptsPress(s.pressGeneration());
                assert s.path.check(m,s.hold)&&s.path.paused();
                assert !s.acceptsPress(s.pressGeneration());
                Thread.sleep(5);
                m.acknowledge(Master.now());
                assert s.path.check(m,s.hold)&&!s.path.paused();
                assert !s.acceptsPress(previous)&&s.acceptsPress(s.pressGeneration());
                assert m.unlockGroup(91,30,true)&&m.reserve();
                s.hold.start(TalkHold.Input.GLOBAL,System.nanoTime(),30);
                m.startGroup();loop.recv(0x911);
                resume.countDown();
                assert completed.await(1,java.util.concurrent.TimeUnit.SECONDS);
                assert !s.path.check(m,s.hold)&&s.hold.live(System.nanoTime())&&m.transmitting();
                m.endCall();loop.recv(0x912);m.releaseGroup();
                System.out.println("PASS Mac route timeout ended local DMR in "+ms+" ms and protected fresh global PTT");
            }finally{resume.countDown();s.hold.stop();m.disconnect();}
        }
    }
    static void micAttempt(Conduit app,String name,java.util.concurrent.Callable<javax.sound.sampled.TargetDataLine> source)throws Exception{
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        s.link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[]{1},s,false);
        try{
            s.link.connected=s.online=s.transmitting=true;
            s.link.acknowledge(Master.now());
            assert s.link.unlockGroup(91,30,true)&&s.link.reserve();
            s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),source,0,()->0,name);
            assert !s.transmitting&&!s.hold.canDrain()&&!s.link.transmitting();
            assert !s.link.canStart()&&s.link.unlockGroup(91,30,true)&&s.link.reserve();
            s.link.releaseGroup();
        }finally{s.link.discardUnstarted();}
    }
    static void boundedMicrophones(Conduit app)throws Exception{
        var limits=new MacMic.Workers();
        for(String name:new String[]{"a","b","c","d"})assert limits.acquire(name);
        assert !limits.acquire("e");
        limits.release("b");
        assert limits.acquire("e");
        var release=new java.util.concurrent.CountDownLatch(1);
        var closing=new java.util.concurrent.CountDownLatch(1);
        var opening=new java.util.concurrent.CountDownLatch(1);
        var closer=new java.util.concurrent.atomic.AtomicReference<Thread>();
        var tasks=new java.util.ArrayList<java.util.concurrent.FutureTask<Void>>();
        var type=javax.sound.sampled.TargetDataLine.class;
        for(boolean blockOpen:new boolean[]{true,false}){
            var task=new java.util.concurrent.FutureTask<Void>(()->{
                micAttempt(app,null,()->(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(
                    type.getClassLoader(),new Class[]{type},(proxy,method,args)->{
                        String op=method.getName();
                        if(blockOpen&&op.equals("open"))opening.countDown();
                        else if(!blockOpen&&op.equals("close")){
                            closer.set(Thread.currentThread());closing.countDown();
                        }else{
                            if(op.equals("start"))assert closing.await(3,java.util.concurrent.TimeUnit.SECONDS);
                            return null;
                        }
                        assert release.await(8,java.util.concurrent.TimeUnit.SECONDS);
                        return null;
                    }));
                return null;
            });
            tasks.add(task);
            Thread.ofPlatform().daemon().start(task);
        }
        int[] opens={0};
        java.util.concurrent.Callable<javax.sound.sampled.TargetDataLine> probe=()->{
            opens[0]++;throw new javax.sound.sampled.LineUnavailableException("test");
        };
        try{
            assert opening.await(2,java.util.concurrent.TimeUnit.SECONDS);
            tasks.get(1).get(4,java.util.concurrent.TimeUnit.SECONDS);
            assert !tasks.get(0).isDone()&&closing.getCount()==0;
            for(int i=0;i<50;i++)micAttempt(app,null,probe);
            assert opens[0]==0:"Extra attempts on blocked route: "+opens[0];
            micAttempt(app,"USB",probe);
            assert opens[0]==1;
        }finally{release.countDown();}
        tasks.get(0).get(2,java.util.concurrent.TimeUnit.SECONDS);
        closer.get().join(2000);
        assert !closer.get().isAlive();
        micAttempt(app,null,probe);
        assert opens[0]==2;
        System.out.println("PASS Mac bounded stalled mic open/close across reconnects, 50 rejected retries, channel release, alternate input and recovery");
    }
    static void meterSizes(Conduit app){
        app.pack();
        var source=app.desk.source;
        var box=source.getParent();
        var bars=((java.awt.BorderLayout)box.getLayout()).getLayoutComponent(java.awt.BorderLayout.CENTER);
        int original=app.desk.settings.scale;
        for(int width:new int[]{980,1180})for(int scale:new int[]{0,1,2,1,0}){
            app.setSize(width,680);
            app.desk.settings.scale=scale;
            app.desk.settings.resizeFonts(app.desk);
            app.validate();
            java.awt.Rectangle prior=null;
            for(String text:new String[]{"RX","MIC","RX","MIC","TX","RX"}){
                source.setText(text);box.doLayout();
                var view=new java.awt.Rectangle(source.getSize());
                var fm=source.getFontMetrics(source.getFont());
                String visible=SwingUtilities.layoutCompoundLabel(source,fm,text,null,0,0,0,0,view,
                    new java.awt.Rectangle(),new java.awt.Rectangle(),0);
                assert visible.equals(text)&&view.height>=fm.getHeight():scale+" "+visible+" "+view;
                assert bars.getWidth()>0&&(prior==null||prior.equals(bars.getBounds()));
                prior=bars.getBounds();
            }
        }
        app.desk.settings.scale=original;app.desk.settings.resizeFonts(app.desk);
        System.out.println("PASS Mac RX/MIC/TX label and stable meter across 60 transitions");
    }
    static void echoPress(Conduit app,int blocks)throws Exception{
        var s=new Session(app,false,QuickTune.Mode.ECHOLINK);
        var listener=new MacEchoPathTest();
        var m=s.link=new Master("N0ABC",Destination.echoCode("123456"),new byte[0],listener);
        int[] sent={0},read={0};
        var wire=new EchoPeer.Transport(){
            public void send(boolean control,byte[] data){if(!control&&data.length==144)sent[0]++;}
            public void close(){}
        };
        try(var peer=new EchoPeer(wire,m.el,"N0ABC","Test","K1XYZ-R",false)){
            var session=new EchoSession("N0ABC","Test",false,m.el,(Inet4Address)InetAddress.getByName("127.0.0.1"),null);
            var link=EchoLink.class.getDeclaredField("session");link.setAccessible(true);link.set(m.el,session);
            var active=EchoSession.class.getDeclaredField("active");active.setAccessible(true);active.set(session,peer);
            peer.start(0);
            byte[] hello=EchoControl.hello("K1XYZ-R","Test");
            peer.receive(true,hello,hello.length,1);
            s.online=true;
            assert m.unlockGroup(m.tg,30,true)&&m.reserve();
            s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            var type=javax.sound.sampled.TargetDataLine.class;
            var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class[]{type},(proxy,method,args)->switch(method.getName()){
                    case "open","start","stop","close"->null;
                    case "isOpen"->true;
                    case "available"->{
                        if(read[0]==blocks){
                            assert s.meterSource().equals(blocks<4?"MIC":"TX"):s.meterSource();
                            assert m.transmitting()==(blocks>=4);
                            assert sent[0]==blocks/4;
                            if(blocks<4)s.hold.release(TalkHold.Input.TID);else s.hold.stop();
                            yield 0;
                        }
                        assert s.meterSource().equals(read[0]<4?"MIC":"TX");
                        yield 640;
                    }
                    case "read"->{read[0]++;yield (int)args[2];}
                    default->throw new AssertionError(method);
                });
            s.capture(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic);
            // The watchdog may own endCall when capture returns.
            long stopBy=System.nanoTime()+250_000_000L;
            while(s.transmitting&&System.nanoTime()<stopBy)Thread.sleep(1);
            assert read[0]==blocks&&sent[0]==blocks/4&&!s.transmitting:blocks+" "+read[0]+" "+sent[0];
        }
        System.out.println("PASS Mac EchoLink TID "+(blocks*20)+" ms "+sent[0]+" full packets");
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacCaptureTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        try{
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                Conduit app;try{app=new Conduit();}catch(Exception e){throw new RuntimeException(e);}
                try{
                    meterSizes(app);
                    p25Release(app,false,false);p25Release(app,true,false);p25Release(app,false,true);
                    for(int blocks:new int[]{1,2,3,4,8})echoPress(app,blocks);
                    assert Hotkey.stamp(32)<0;
                    for(var mode:new QuickTune.Mode[]{QuickTune.Mode.BRANDMEISTER,QuickTune.Mode.ECHOLINK,
                            QuickTune.Mode.P25,QuickTune.Mode.NXDN,QuickTune.Mode.M17,QuickTune.Mode.YSF}){
                        headerOnly(app,mode,false);
                        headerOnly(app,mode,true);
                    }
                    callerWins(app,false);
                    callerWins(app,true);
                    for(String change:new String[]{"normal","stale","keyboard","loss","repeat"})accessoryTail(app,change);
                    shortcut(app,false);
                    shortcut(app,true);
                    boundedMicrophones(app);
                    for(String point:new String[]{"startup","open","header","read","tail","below","locked1","locked2","locked3","locked4","locked5"})wake(app,point);
                    blockedPipe(app,false);
                    blockedPipe(app,true);
                    stalledRoute(app);
                    for(String stall:new String[]{"header","tail","open","start","read","available","stop","close","speakerFlush","speakerCue","speakerPartial"})stalledMicrophone(app,stall);
                }catch(Exception e){throw new RuntimeException(e);}
                finally{app.dispose();}
                try{app.hotkey.worker.join(1000);}catch(InterruptedException e){throw new AssertionError(e);}
                assert !app.hotkey.worker.isAlive()&&app.hotkey.closed;
                System.out.println("PASS Mac disabled shortcut worker exits on disposal");
            });
            checkReleaseStatus();
            shortTurns();
            SwingUtilities.invokeAndWait(()->{
                try{Conduit.profile.removeNode();}
                catch(Exception e){throw new RuntimeException(e);}
                System.out.println("PASS blocked TID pipe, eight Mac capture stalls, DMR release before driver return, new press protected");
                System.exit(0);
            });
        }catch(Throwable error){error.printStackTrace();System.exit(1);}
    }
}
