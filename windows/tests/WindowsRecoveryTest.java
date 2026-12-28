package local.relay.voice;

import java.util.*;
import java.util.concurrent.*;
import java.io.IOException;
import java.nio.channels.spi.SelectorProvider;
import javax.sound.sampled.*;
import java.lang.reflect.Proxy;

public class WindowsRecoveryTest {
    static final class Endpoint {
        boolean open,broken,shortWrite,failStart;
        int accepted,firstWrite=4800;
        java.io.ByteArrayOutputStream capture;
        javax.sound.sampled.AudioFormat format;
        Runnable position=()->{},draining=()->{};
        Runnable opening=()->{},query=()->{},afterWrite=()->{},flush=()->{},closing=()->{};
        volatile int closes;
        SourceDataLine line(){
            return (SourceDataLine)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{SourceDataLine.class},
                (proxy,method,args)->switch(method.getName()){
                    case "open" -> {format=(javax.sound.sampled.AudioFormat)args[0];opening.run();open=true;yield null;}
                    case "start" -> {if(failStart)throw new IllegalStateException();yield null;}
                    case "isOpen" -> open;
                    case "drain" -> {draining.run();yield null;}
                    case "getMicrosecondPosition" -> {position.run();yield (long)(accepted*1000000.0/(format.getFrameRate()*format.getFrameSize()));}
                    case "close" -> {closing.run();open=false;closes++;yield null;}
                    case "available" -> {query.run();yield 4800;}
                    case "getBufferSize" -> 4800;
                    case "write","flush" -> {
                        if(broken)throw new IllegalStateException("Unplugged");
                        if(args==null){flush.run();yield null;}
                        int n=shortWrite?0:Math.min((int)args[2],accepted==0?firstWrite:4800);
                        if(capture!=null)capture.write((byte[])args[0],(int)args[1],n);
                        accepted+=n;afterWrite.run();yield n;
                    }
                    default -> throw new AssertionError(method);
                });
        }
    }
    static void initialOutput()throws Exception{
        for(boolean listen:new boolean[]{true,false}){
            int[] attempts={0};
            var endpoint=new Endpoint();
            try(var out=new LiveOutput(()->{
                if(++attempts[0]==1)throw new LineUnavailableException();
                return endpoint.line();
            })){
                try{out.openForSession(listen,100);assert listen;}
                catch(LineUnavailableException expected){assert !listen&&!out.missing;continue;}
                assert out.missing&&!out.ready(1_000_000_099L)&&attempts[0]==1;
                assert out.ready(1_000_000_100L)&&!out.missing&&endpoint.open;
            }
        }
    }
    static void expireSlices()throws Exception{
        var signal=new RadioSignal();byte[] pcm=new byte[320];
        for(int samples=0;samples<=160;samples++){
            var speaker=new Endpoint();
            long[] now={2199};
            if(samples==0)speaker.query=()->now[0]=2200;
            else{
                speaker.firstWrite=2*samples;
                speaker.afterWrite=()->now[0]=2200;
            }
            try(var output=new LiveOutput(speaker::line)){
                output.open();
                assert !output.write(pcm,true,signal,()->!EchoPeer.stale(now[0],1000));
                assert speaker.accepted==2*samples&&!output.missing;
                speaker.query=speaker.afterWrite=()->{};
                assert output.write(pcm,true,signal,()->!EchoPeer.stale(now[0],2200));
                assert speaker.accepted==2*samples+320;
                speaker.accepted=0;
                assert output.write(pcm,false,signal)&&speaker.accepted==320;
            }
        }
        System.out.println("PASS 161 EchoLink speaker offsets including final write, fresh audio and untimed playback");
    }
    static Session.Block block(int samples,long received,long queued,long slept){
        return new Session.Block(1,new short[samples],queued*1_000_000L,100,new Session.Arrival(received,slept,new Session.PlaybackEpoch(()->slept,slept)));
    }
    static void liveWindow()throws Exception{
        var window=new Session.LiveWindow(-15);
        assert !window.resume(0)&&!window.resume(15);
        var old=block(480,1000,1100,0);
        assert window.take(old,2199,0);
        assert !window.current(old,2200,0);
        assert !window.take(block(160,2000,2099,0),2200,0);
        var fresh=block(160,2010,2100,0);
        assert window.take(fresh,2200,0)&&window.current(fresh,2208,0);
        assert window.resume(900)&&!window.resume(905);
        assert !window.take(block(160,2208,2208,0),2209,905);
        assert window.take(block(160,2209,2209,905),2210,905);
        assert !window.current(fresh,2000,0);
        int cases=0;
        for(int size:new int[]{1,80,160,320,480,640,800}){
            var frame=block(size,1000,1000,0);
            var pcm=new byte[size*2];
            for(int offset=0;offset<size;offset++)for(boolean sleep:new boolean[]{false,true}){
                var end=new Endpoint();
                var timing=new Session.LiveWindow(0);
                var signal=new RadioSignal();
                long[] clock={1100,0};
                Runnable pause=()->{if(sleep)clock[1]=500;else clock[0]=2200;};
                if(offset==0)end.query=pause;
                else{end.firstWrite=offset*2;end.afterWrite=pause;}
                try(var out=new LiveOutput(end::line)){
                    out.open();
                    assert timing.take(frame,1100,0);
                    assert !out.write(pcm,false,signal,()->timing.current(frame,clock[0],clock[1]));
                    assert end.accepted==offset*2&&!out.missing;
                    end.query=end.afterWrite=()->{};
                    timing.resume(clock[1]);
                    var next=block(size,clock[0],clock[0],clock[1]);
                    assert timing.take(next,clock[0],clock[1]);
                    assert out.write(pcm,false,signal,()->timing.current(next,clock[0]+105,clock[1]));
                    assert end.accepted==(offset+size)*2;
                    cases++;
                }
            }
        }
        System.out.println("PASS "+cases+" live speaker cut points across device stalls and suspend, startup catch-up and fresh restart");
    }
    static void switchOutput()throws Exception{
        assert !AudioRoute.removed("Desk",name->true);
        assert AudioRoute.removed("Desk",name->false);
        assert !AudioRoute.removed("Desk",name->{throw new IllegalArgumentException("Device list changing");});
        var release=new CountDownLatch(1);
        try{
            assert !AudioRoute.removed("Desk",name->{
                try{release.await(3,TimeUnit.SECONDS);}catch(InterruptedException ignored){}
                return false;
            }):"Timed-out speaker query treated as removal";
            assert !AudioRoute.removed("Desk",name->true);
        }finally{release.countDown();}
        var watch=new AudioRoute.DefaultWatch(10L);
        assert !watch.update(10L,true)&&!watch.update(20L,false);
        assert !watch.update(null,true)&&!watch.update(20L,true)&&watch.update(0L,true)&&!watch.update(0L,true)&&watch.update(30L,true);
        var unknown=new AudioRoute.DefaultWatch(null);
        assert !unknown.update(null,true)&&unknown.update(999L,true)&&!unknown.update(999L,true);
        for(int cut=0;cut<160;cut++){
            var first=new Endpoint();var unavailable=new Endpoint();var replacement=new Endpoint();
            unavailable.failStart=true;
            var devices=new ArrayDeque<>(List.of(first,unavailable,replacement));
            try(var output=new LiveOutput(()->devices.remove().line())){
                output.open();
                if(cut==0)first.query=output::reopen;
                else{first.firstWrite=2*cut;first.afterWrite=output::reopen;}
                byte[] data=new byte[320];
                assert !output.write(data,false,new RadioSignal())&&output.changing();
                output.cue(data);assert first.accepted==2*cut;
                assert !output.ready(10)&&output.missing&&first.closes==1&&unavailable.closes==1;
                assert !output.ready(20);
                output.reopen();output.reopen();
                assert output.ready(30)&&!output.missing&&!output.changing();
                assert output.write(data,false,new RadioSignal())&&replacement.accepted==320;
            }
            assert replacement.closes==1;
        }
        System.out.println("PASS default and pinned speaker changes, 160 partial writes, failed switch and immediate retry");
    }
    static void playback()throws Exception{
        for(int kind=0;kind<5;kind++){
            var first=new Endpoint();var second=new Endpoint();var third=new Endpoint();
            second.failStart=true;
            var endpoints=new ArrayDeque<>(List.of(first,second,third));
            var signal=new RadioSignal();byte[] data=new byte[320];
            try(var output=new LiveOutput(()->endpoints.remove().line())){
                output.open();
                assert output.write(data,false,signal);
                first.broken=kind!=1;first.shortWrite=kind==1;
                if(kind<2){assert !output.write(data,true,signal);}
                else if(kind==2)first.open=false;
                else if(kind==3)output.flush();
                else output.cue(data);
                long now=System.nanoTime();
                assert !output.ready(now)&&output.missing&&first.closes==1;
                assert !output.ready(now+500_000_000L)&&endpoints.size()==2;
                assert !output.ready(now+1_000_000_000L)&&second.closes==1;
                assert output.ready(now+2_000_000_000L)&&!output.missing;
                assert output.write(data,false,signal);
            }
            assert third.closes==1;
        }
        System.out.println("PASS speaker recovery after write error, short write, closed line, flush and cue failure");
    }
    static void asyncOutputFailure()throws Exception{
        for(String action:List.of("flush","cue","partial cue")){
            var first=new Endpoint();var replacement=new Endpoint();
            var devices=new ArrayDeque<>(List.of(first,replacement));
            var cancelled=new CountDownLatch(1);
            var hold=new TalkHold();
            var ref=new SessionOutput[1];
            try(var output=ref[0]=new SessionOutput(()->devices.remove().line(),()->{
                if(ref[0].missing){hold.stop();cancelled.countDown();}
            })){
                output.openForSession(false,System.nanoTime());
                hold.start(TalkHold.Input.AINA,System.nanoTime(),30);
                first.broken=!action.equals("partial cue");
                first.firstWrite=2;
                if(action.equals("flush"))output.flush();
                else output.cue(new byte[320],()->true);
                // No playback poll is allowed to trigger this cancellation.
                assert cancelled.await(2,TimeUnit.SECONDS)&&output.missing&&!hold.canDrain():action;
                assert !output.ready(System.nanoTime())&&first.closes==1;
                output.reopen();
                assert output.ready(System.nanoTime())&&!output.missing&&!hold.live(System.nanoTime());
                assert output.write(new byte[320],false,new RadioSignal(),()->true)&&replacement.accepted==320;
            }
        }
        System.out.println("PASS failed flush, broken and partial cue cancel PTT before playback poll and stay released after recovery");
    }
    static void staleTones()throws Exception{
        int cuts=0;
        for(var style:List.of(ReadyCue.Style.REGULAR,ReadyCue.Style.MOTOROLA)){
            var tone=new ReadyCue(style).sound(false,false);
            short[] samples=new short[tone.length/2];
            for(int i=0;i<samples.length;i++)samples[i]=tone[2*i];
            byte[] cue=Session.pcm(samples,75);
            for(int count=0;count<=cue.length;count+=2){
                var speaker=new Endpoint();
                speaker.capture=new java.io.ByteArrayOutputStream();
                speaker.flush=speaker.capture::reset;
                speaker.firstWrite=count;
                try(var output=new LiveOutput(speaker::line)){
                    output.open();output.cue(cue);
                    assert output.missing==(count!=cue.length);
                    assert Arrays.equals(speaker.capture.toByteArray(),count==cue.length?cue:new byte[0]);
                }
                cuts++;
            }
            for(String action:List.of("release","switch","preSwitch","error","lateFlush")){
                var speaker=new Endpoint();
                speaker.capture=new java.io.ByteArrayOutputStream();
                speaker.flush=()->{
                    speaker.capture.reset();
                    if(action.equals("lateFlush"))throw new IllegalStateException("removed");
                };
                var live=new java.util.concurrent.atomic.AtomicBoolean(true);
                try(var output=new LiveOutput(speaker::line)){
                    output.open();
                    speaker.afterWrite=()->{
                        if(action.equals("error"))throw new IllegalStateException("late write");
                        if(action.equals("switch"))output.reopen();
                        else live.set(false);
                    };
                    output.cue(cue,()->{
                        if(action.equals("preSwitch"))output.reopen();
                        return live.get();
                    });
                    assert speaker.accepted==(action.equals("preSwitch")?0:cue.length):action;
                    assert speaker.capture.size()==0:action;
                    assert output.missing==(action.equals("error")||action.equals("lateFlush")):action;
                }
            }
        }
        System.out.println("PASS both permit tones, "+cuts+" write lengths, release, route change and delayed errors");
    }
    static void stalledOutput()throws Exception{
        for(String action:List.of("cueWrite","partialCueWrite","available","write","final","flush","cue","lateFlushFailure","lateCueFailure","close")){
            var first=new Endpoint();var replacement=new Endpoint();
            var devices=new ArrayDeque<>(List.of(first,replacement));
            var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
            var retired=new CountDownLatch(1);
            Runnable stall=()->{
                entered.countDown();
                try{if(!release.await(5,TimeUnit.SECONDS))throw new AssertionError("driver not released");}
                catch(InterruptedException e){throw new AssertionError(e);}
            };
            var hold=new TalkHold();
            hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            var ref=new SessionOutput[1];
            try(var output=ref[0]=new SessionOutput(()->devices.remove().line(),()->{
                if(ref[0].missing)hold.stop();
            })){
                output.openForSession(false,System.nanoTime());
                first.closing=()->{if(action.equals("close"))stall.run();retired.countDown();};
                first.capture=new java.io.ByteArrayOutputStream();
                first.flush=first.capture::reset;
                byte[] frame=new byte[320];
                var signal=new RadioSignal();
                switch(action){
                    case "flush"->{first.flush=stall;output.flush();}
                    case "cue"->{first.query=stall;output.cue(frame,()->true);}
                    case "cueWrite","partialCueWrite"->{
                        first.firstWrite=action.equals("cueWrite")?frame.length:2;
                        first.afterWrite=stall;
                        output.cue(frame,()->true);
                    }
                    case "lateFlushFailure"->{
                        first.flush=()->{stall.run();throw new IllegalStateException("Retired flush");};
                        output.flush();
                    }
                    case "lateCueFailure"->{
                        first.query=()->{stall.run();throw new IllegalStateException("Retired cue");};
                        output.cue(frame,()->true);
                    }
                    case "close"->output.reopen();
                    case "available"->first.query=stall;
                    case "write"->{first.firstWrite=2;first.afterWrite=stall;}
                    case "final"->first.afterWrite=stall;
                }
                if(action.equals("available")||action.equals("write")||action.equals("final"))
                    assert !output.write(frame,false,signal,()->true);
                else assert !output.ready(System.nanoTime());
                assert entered.getCount()==0&&output.missing&&!hold.canDrain()&&release.getCount()==1:action;
                assert !output.ready(System.nanoTime());
                output.reopen();
                assert output.ready(System.nanoTime())&&!output.missing:action;
                assert output.write(frame,false,signal,()->true)&&replacement.accepted==320;
                hold.start(TalkHold.Input.AINA,System.nanoTime(),30);
                release.countDown();
                assert retired.await(2,TimeUnit.SECONDS);
                int accepted=switch(action){
                    case "write","partialCueWrite"->2;
                    case "final","cueWrite"->frame.length;
                    default->0;
                };
                assert first.accepted==accepted:action;
                assert first.capture.size()==0:"Buffered audio survived retirement during "+action;
                assert output.ready(System.nanoTime())&&!output.missing&&hold.live(System.nanoTime());
            }finally{release.countDown();}
        }
        System.out.println("PASS stalled speaker operations, PTT cancellation and replacement, late flush and cue exceptions");
    }
    static void reconnects()throws Exception{
        var permits=new Semaphore(4);
        var release=new CountDownLatch(1);
        var entered=new CountDownLatch(4);
        try{
            for(int i=0;i<4;i++){
                var endpoint=new Endpoint();
                endpoint.closing=()->{
                    entered.countDown();
                    try{if(!release.await(8,TimeUnit.SECONDS))throw new AssertionError("close blocked");}
                    catch(InterruptedException e){throw new AssertionError(e);}
                };
                try(var out=new SessionOutput(endpoint::line,()->{},permits)){
                    out.openForSession(false,System.nanoTime());
                }
            }
            assert entered.await(3,TimeUnit.SECONDS);
            for(int i=0;i<50;i++){
                try(var out=new SessionOutput(()->{throw new AssertionError("excess driver");},()->{},permits)){
                    boolean retry=i%2==0;
                    try{out.openForSession(retry,System.nanoTime());assert retry;}
                    catch(javax.sound.sampled.LineUnavailableException busy){assert !retry;}
                    assert out.missing&&!out.ready(System.nanoTime());
                }
            }
            try(var out=new SessionOutput(new Endpoint()::line,()->{},permits)){
                long now=System.nanoTime();
                out.openForSession(true,now);
                assert out.missing;
                release.countDown();
                assert permits.tryAcquire(4,3,TimeUnit.SECONDS);
                permits.release(4);
                assert out.ready(now+1_000_000_000L)&&!out.missing;
            }
            assert permits.tryAcquire(4,3,TimeUnit.SECONDS);
            assert permits.availablePermits()==0;
        }finally{release.countDown();}
        System.out.println("PASS four blocked speaker closes, 50 bounded reconnects and recovery");
    }
    static void boundedWorkers()throws Exception{
        reconnects();
        var resume=new CountDownLatch(1);
        var attempts=new java.util.concurrent.atomic.AtomicInteger();
        var signal=new RadioSignal();
        try(var out=new SessionOutput(()->{
            var endpoint=new Endpoint();
            if(attempts.incrementAndGet()<=2)endpoint.query=()->{
                try{resume.await(5,TimeUnit.SECONDS);}catch(InterruptedException e){throw new AssertionError(e);}
            };
            return endpoint.line();
        },()->{})){
            out.openForSession(false,System.nanoTime());
            for(int n=0;n<2;n++){
                if(n==1){out.reopen();assert out.ready(System.nanoTime());}
                assert !out.write(new byte[320],false,signal,()->true)&&out.missing;
            }
            for(int i=0;i<50;i++){out.reopen();assert !out.ready(System.nanoTime())&&out.missing;}
            assert attempts.get()==2;
            resume.countDown();
            long deadline=System.nanoTime()+2_000_000_000L;
            while(!out.ready(System.nanoTime())&&System.nanoTime()<deadline)Thread.sleep(5);
            assert attempts.get()==3&&!out.missing&&out.write(new byte[320],false,signal,()->true);
        }finally{resume.countDown();}
        System.out.println("PASS two blocked speaker workers, 50 bounded retries and automatic recovery after driver return");
    }
    static void routes()throws Exception{
        String node="12345",host=AslRoute.name(node)+".";
        for(boolean absent:new boolean[]{true,false}){
            var stages=new ArrayList<String>();
            var dns=new AslDirectory((name,type,running)->{
                stages.add(type);
                if(type.equals("A")){
                    assert name.equals(AslRoute.name(node));
                    return Collections.frequency(stages,type)==1?List.of():List.of("192.0.2.4");
                }
                assert name.equals(AslRoute.query(node));
                if(!stages.contains("A"))return absent?List.of():List.of("1 1 4569 "+host);
                return List.of("5 0 4569 "+host,"1 2 4588 "+host);
            });
            var target=AslResolver.resolve(node,()->true,dns);
            assert target.getPort()==4588&&target.getAddress().getHostAddress().equals("192.0.2.4");
            assert stages.equals(absent?List.of("SRV","SRV","A","A","SRV"):List.of("SRV","A","A","SRV")):stages;
        }
        for(String bad:List.of("1 1 4569 wrong.example.","2 0 0 "+host,"1 2 70000 "+host,"malformed")){
            try{AslDirectory.ports(node,List.of(bad));throw new AssertionError();}catch(IOException expected){}
        }
    }
    static void partial(){
        for(boolean enabled:new boolean[]{false,true})for(int length=1;length<160;length++){
            var signal=new RadioSignal();var raw=new short[160];var mask=new byte[20];
            Arrays.fill(raw,Short.MAX_VALUE);Arrays.fill(raw,0,length,(short)1200);
            int repaired=length/3;
            for(int i=0;i<repaired;i++){mask[i/8]|=1<<(i%8);raw[i]=30000;}
            var out=Session.mixed(signal,new ReceiveLevel(),raw,mask,enabled,length);
            assert out.length==length&&Session.pcm(out,0).length==2*length;
            signal.finishAudio();signal.finishAudio();
            assert signal.highest==1200&&signal.filledMs()==repaired/8;
            assert RadioSignal.original(signal.averages())==1200;
        }
    }
    static void joins(){
        for(boolean enabled:new boolean[]{false,true}){
            var tail=new Session.VoiceTail();var signal=new RadioSignal();var level=new ReceiveLevel();
            short[] click=new short[160];click[159]=-2300;
            tail.process(signal,level,click,enabled,false,null);
            var gap=tail.process(signal,level,new short[160],enabled,true,null);
            assert gap[0]<0&&gap[23]==0&&gap[159]==0;
            short[] next=new short[160];Arrays.fill(next,(short)2400);next[0]=25000;
            var out=tail.process(signal,level,next,enabled,false,null);
            assert next[0]==25000&&signal.highest==25000&&out[0]==0;
            assert signal.filledMs()==20;
            if(!enabled)assert out[12]==1200&&out[24]==2400;
            tail.process(signal,level,new short[160],enabled,true,null);
            tail.clear();
            assert tail.process(signal,level,next,false,false,null)==next;
        }
        System.out.println("PASS unpitched loss taper, raw meter, 3 ms return and caller reset");
    }
    static void microphone()throws Exception{
        var hold=new TalkHold();
        hold.start(TalkHold.Input.TID,0,60);
        hold.cancel(TalkHold.Input.SPACE);assert hold.live(1);
        hold.cancel(TalkHold.Input.TID);assert !hold.live(2)&&!hold.canDrain();
        hold.start(TalkHold.Input.TID,3,60);
        hold.release(TalkHold.Input.TID);assert !hold.live(4)&&hold.canDrain();
        long[] route={1},time={0};
        var guard=new MicGuard(()->route[0],()->time[0]);
        var mic=(TargetDataLine)Proxy.newProxyInstance(WindowsRecoveryTest.class.getClassLoader(),
            new Class[]{TargetDataLine.class},(proxy,method,args)->switch(method.getName()){
                case "isOpen" -> true;
                case "available" -> {if(route[0]==3){time[0]+=500;yield 0;}yield 640;}
                case "read" -> args[2];
                default -> throw new AssertionError(method);
            });
        var data=new byte[640];
        assert guard.read(mic,data,0,640,()->true);
        route[0]=2;
        try{guard.read(mic,data,0,640,()->true);throw new AssertionError();}
        catch(IOException e){assert e.getMessage().contains("changed");}
        route[0]=3;
        try{guard.read(mic,data,0,640,()->true);throw new AssertionError();}
        catch(IOException e){assert e.getMessage().contains("timed out");}
        assert !guard.read(mic,data,0,640,()->false);
        for(boolean useDefault:new boolean[]{true,false}){
            MicGuard check;
            try{check=new MicGuard(useDefault);}
            catch(IOException absent){System.out.println("No active microphone for route check");continue;}
            try(check){
                long start=System.nanoTime();
                for(int i=0;i<50;i++)check.verify();
                System.out.printf("Windows microphone identity stable, %.2f ms per check%n",(System.nanoTime()-start)/50e6);
            }
        }
        System.out.println("PASS input change, stalled microphone, BLE interruption and fresh press");
    }
    static void buttons()throws Exception{
        assert Accessory.Reports.age(1000,1300)==300;
        for(long now:new long[]{999,1301,2500}){
            try{Accessory.Reports.age(1000,now);throw new AssertionError();}catch(IOException expected){}
        }
        var aina=new Accessory.Reports(false);
        aina.accept("BEFORE 129",0);
        aina.accept("INITIAL 0",1);
        assert aina.accept("KEY 1",2)==BleMask.Edge.NONE;
        assert aina.accept("KEY 128",3)==BleMask.Edge.NONE;
        assert aina.accept("KEY 129",4)==BleMask.Edge.PRESS;
        for(int i=1;i<=61;i++){
            assert aina.accept("KEY "+(i%2==1?1:129),4+1000L*i)==BleMask.Edge.NONE;
            assert aina.mask.held;
        }
        assert aina.accept("KEY 128",61005)==BleMask.Edge.RELEASE;
        assert aina.accept("KEY 2",61006)==BleMask.Edge.NONE;
        assert aina.accept("KEY 1",61007)==BleMask.Edge.NONE;
        aina.accept("KEY 0",61008);
        assert aina.accept("KEY 1",61009)==BleMask.Edge.PRESS;
        assert aina.accept("KEY 3",61010)==BleMask.Edge.LOST;
        aina.accept("KEY 0",62000);
        assert aina.accept("KEY 1",62001)==BleMask.Edge.PRESS;
        assert aina.accept("KEY 1",63001)==BleMask.Edge.NONE;
        assert aina.mask.expired(63501);
        aina.lastPulse=62001;
        for(long t=62151;t<63501;t+=150)aina.pulse(t,t,t);
        try{aina.check(63501);throw new AssertionError("Helper renewed AINA press");}
        catch(IOException expected){assert expected.getMessage().contains("Button timeout");}
        var tid=new Accessory.Reports(true);
        assert tid.accept("KEY 1",0)==BleMask.Edge.NONE;
        tid.accept("KEY 0",1);
        assert tid.accept("KEY 1",2)==BleMask.Edge.PRESS;
        tid.lastPulse=2;
        for(long t=152;t<61002;t+=150)tid.pulse(t,t,t);
        tid.check(61002);assert tid.mask.held;
        assert tid.accept("KEY 0",61002)==BleMask.Edge.RELEASE;
        tid.pulse(61002,61102,61102);tid.check(62001);
        try{tid.pulse(62002,62002,62002);throw new AssertionError("Expired helper resumed");}
        catch(IOException expected){assert expected.getMessage().contains("stalled");}
        for(String bad:new String[]{"KEY 129","KEY 256","INITIAL 0","BEFORE 0"}){
            try{tid.accept(bad,0);throw new AssertionError(bad);}catch(IOException expected){}
        }
        System.out.println("PASS AINA initial read race, 61 s heartbeat, PTT1 ownership, key conflict, timeout and TID edges");
    }
    public static void main(String[] args)throws Exception{
        System.loadLibrary("relay");
        assert SelectorProvider.provider().getClass().getSimpleName().equals("WindowsSelectorProvider");
        assert Math.abs(Session.sleepMillis()-Session.sleepMillis())<200;
        routes();partial();initialOutput();playback();switchOutput();asyncOutputFailure();staleTones();stalledOutput();boundedWorkers();joins();microphone();buttons();expireSlices();liveWindow();
        if(Boolean.getBoolean("conduit.silentOutputCheck")){
            long endpoint=AudioRoute.defaultSpeaker();
            assert endpoint!=0;
            try(var output=new SessionOutput(()->AudioRoute.line(null,SourceDataLine.class),()->{})){
                output.openForSession(false,System.nanoTime());
                var signal=new RadioSignal();
                for(int i=0;i<50;i++){
                    if(i==25){
                        output.reopen();assert output.ready(System.nanoTime());
                        assert endpoint==AudioRoute.defaultSpeaker();
                    }
                    assert output.write(new byte[320],i>0&&i!=25,signal,()->true);
                }
                assert !output.missing;
                System.out.println("PASS 50 silent frames through the Windows default playback route");
            }
        }
        var tail=new Session.VoiceTail();
        for(int size:new int[]{160,320,480,640,800}){
            short[] prior=new short[size],first=new short[size],second=new short[size];
            for(int i=0;i<size;i++)prior[i]=(short)(4000*Math.cos(2*Math.PI*i/40));
            tail.apply(prior,false);tail.apply(first,true);tail.apply(second,true);
            assert first[0]==prior[size-1]&&first[size-1]==0;
            for(int i=320;i<size;i++)assert first[i]==0;
            assert Arrays.equals(second,new short[size]);
            tail.apply(prior,false);tail.clear();tail.apply(second,true);
            assert Arrays.equals(second,new short[size]);
        }
        System.out.println("PASS single tapered repair across five frame lengths, no repeat or cross-caller audio");
        System.out.println("PASS Windows service refresh after address loss, native sleep clock and 318 partial IAX blocks");
    }
}
