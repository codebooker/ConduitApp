package local.relay.voice;

import java.util.*;
import java.util.concurrent.*;
import javax.sound.sampled.*;
import java.lang.reflect.Proxy;

// From Windows f4a49eef, exercising automatic Mac output retries.
public class MacOutputTest {
    static final class Endpoint {
        boolean open,broken,shortWrite,failStart;
        int accepted,firstWrite=4800;
        Runnable query=()->{},afterWrite=()->{},flush=()->{},closing=()->{};
        int closes;
        SourceDataLine line(){
            return (SourceDataLine)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{SourceDataLine.class},
                (proxy,method,args)->switch(method.getName()){
                    case "open" -> {open=true;yield null;}
                    case "start" -> {if(failStart)throw new IllegalStateException();yield null;}
                    case "isOpen" -> open;
                    case "close" -> {closing.run();open=false;closes++;yield null;}
                    case "available" -> {query.run();yield 4800;}
                    case "getBufferSize" -> 4800;
                    case "write","flush" -> {
                        if(broken)throw new IllegalStateException("Unplugged");
                        if(args==null){flush.run();yield null;}
                        int n=shortWrite?0:Math.min((int)args[2],accepted==0?firstWrite:4800);
                        accepted+=n;afterWrite.run();yield n;
                    }
                    default -> throw new AssertionError(method);
                });
        }
    }
    static void asyncFailure()throws Exception{
        for(String action:List.of("flush","cue","partial")){
            var first=new Endpoint();
            var next=new Endpoint();
            var devices=new ArrayDeque<>(List.of(first,next));
            var stopped=new CountDownLatch(1);
            var hold=new TalkHold();
            try(var out=new SessionOutput(()->devices.remove().line(),()->{hold.stop();stopped.countDown();})){
                out.openForSession(false,System.nanoTime());
                long before=out.generation;
                hold.start(TalkHold.Input.TID,System.nanoTime(),30);
                if(action.equals("partial"))first.firstWrite=2;
                else first.broken=true;
                if(action.equals("flush"))out.flush();
                else out.cue(new byte[320],()->true);
                // No ready() poll may be needed to end the hold.
                assert stopped.await(1,TimeUnit.SECONDS):action+" left PTT active";
                assert out.missing&&!hold.live(System.nanoTime())&&!hold.canDrain();
                assert out.generation==before+1;
                assert !out.ready(System.nanoTime())&&first.closes==1;
                assert out.ready(System.nanoTime()+2_000_000_000L)&&!out.missing;
                assert out.generation==before+2&&!hold.canDrain();
                hold.start(TalkHold.Input.SPACE,System.nanoTime(),30);
                out.cue(new byte[320],()->true);
                assert out.ready(System.nanoTime())&&next.accepted==320&&hold.live(System.nanoTime());
            }
        }
        System.out.println("PASS async speaker flush, cue failure and short cue cancel PTT before another poll, fresh press after retry");
    }
    static void cueLifetime()throws Exception{
        int cases=0;
        for(var style:List.of(ReadyCue.Style.REGULAR,ReadyCue.Style.MOTOROLA)){
            short[] sound=new ReadyCue(style).sound(false,false);
            short[] mono=new short[sound.length/2];
            for(int i=0;i<mono.length;i++)mono[i]=sound[i*2];
            byte[] tone=Session.pcm(mono,100);
            for(int length=tone.length;length>=0;length-=2){
                var endpoint=new Endpoint();
                int[] flushes={0};
                boolean[] down={true};
                endpoint.firstWrite=length;
                endpoint.afterWrite=()->down[0]=false;
                endpoint.flush=()->flushes[0]++;
                try(var output=new LiveOutput(endpoint::line)){
                    output.open();
                    output.cue(tone,()->down[0]);
                    assert endpoint.accepted==length&&flushes[0]==1:style+" stale bytes "+length;
                    assert output.missing==(length!=tone.length);
                    if(!output.missing){
                        endpoint.afterWrite=()->{};
                        output.cue(tone);
                        assert endpoint.accepted==tone.length*2&&flushes[0]==1;
                    }
                }
                cases++;
            }
        }
        System.out.println("PASS Mac "+cases+" permit tone write lengths across both styles, release and fresh press");
    }
    static void delayedCue()throws Exception{
        // Keep PTT down and the endpoint installed. The write can still outlive
        // the 100 ms permit window, before the 500 ms driver timeout.
        for(boolean beforeWrite:new boolean[]{false,true}){
            var endpoint=new Endpoint();
            int[] flushes={0};
            endpoint.flush=()->flushes[0]++;
            try(var output=new SessionOutput(endpoint::line,()->{throw new AssertionError("healthy speaker retired");})){
                output.openForSession(false,System.nanoTime());
                Runnable delay=()->{
                    try{Thread.sleep(120);}catch(InterruptedException e){throw new AssertionError(e);}
                };
                if(!beforeWrite)endpoint.afterWrite=delay;
                output.cue(new byte[320],()->{if(beforeWrite)delay.run();return true;});
                assert output.ready(System.nanoTime());
                assert endpoint.accepted==(beforeWrite?0:320)&&flushes[0]==(beforeWrite?0:1);
                endpoint.afterWrite=()->{};
                assert output.write(new byte[320],false,new RadioSignal(),()->true);
                assert endpoint.accepted==(beforeWrite?320:640)&&!output.missing;
            }
        }
        System.out.println("PASS Mac late permit checks and writes, healthy speaker retained for speech");
    }
    static void stalledOutput()throws Exception{
        for(String action:List.of("available","write","flush","lateFailure","cue","fullCue","shortCue","lateCueError","close")){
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
                byte[] frame=new byte[320];
                var signal=new RadioSignal();
                var flushed=new CountDownLatch(1);
                var freshFlushes=new java.util.concurrent.atomic.AtomicInteger();
                replacement.flush=freshFlushes::incrementAndGet;
                boolean cueWrite=action.endsWith("Cue")||action.equals("lateCueError");
                switch(action){
                    case "lateFailure"->{
                        first.flush=()->{stall.run();throw new IllegalStateException("Retired");};
                        output.flush();
                    }
                    case "flush"->{first.flush=stall;output.flush();}
                    case "cue"->{first.query=stall;output.cue(frame,()->true);}
                    case "fullCue","shortCue","lateCueError"->{
                        if(action.equals("shortCue"))first.firstWrite=2;
                        first.afterWrite=()->{
                            stall.run();
                            if(action.equals("lateCueError"))throw new IllegalStateException("late write");
                        };
                        first.flush=flushed::countDown;
                        output.cue(frame,()->true);
                    }
                    case "close"->first.open=false;
                    case "available"->first.query=stall;
                    case "write"->{first.firstWrite=2;first.afterWrite=stall;}
                }
                if(action.equals("available")||action.equals("write"))
                    assert !output.write(frame,false,signal,()->true);
                else assert !output.ready(System.nanoTime());
                assert entered.getCount()==0&&output.missing&&!hold.canDrain()&&release.getCount()==1:action;
                assert !output.ready(System.nanoTime());
                assert output.ready(System.nanoTime()+2_000_000_000L)&&!output.missing:action;
                assert output.write(frame,false,signal,()->true)&&replacement.accepted==320;
                hold.start(TalkHold.Input.SPACE,System.nanoTime(),30);
                release.countDown();
                assert retired.await(2,TimeUnit.SECONDS);
                int accepted=action.equals("write")||action.equals("shortCue")?2:cueWrite?frame.length:0;
                assert first.accepted==accepted:action;
                if(cueWrite)assert flushed.getCount()==0&&freshFlushes.get()==0:action;
                assert output.ready(System.nanoTime())&&!output.missing&&hold.live(System.nanoTime());
            }finally{release.countDown();}
        }
        System.out.println("PASS stalled speaker query, partial write, Skip, cue and device close, PTT cancellation and replacement");
    }
    static void expiredWrite()throws Exception{
        for(int slice:new int[]{2,160,320}){
            var endpoint=new Endpoint();
            endpoint.firstWrite=slice;
            int[] flushed={0};
            endpoint.flush=()->flushed[0]++;
            boolean[] live={true};
            endpoint.afterWrite=()->live[0]=false;
            try(var out=new SessionOutput(endpoint::line,()->{})){
                out.openForSession(false,System.nanoTime());
                var signal=new RadioSignal();
                assert !out.write(new byte[320],false,signal,()->live[0]);
                assert endpoint.accepted==slice&&flushed[0]==1&&!out.missing;
                endpoint.afterWrite=()->{};
                assert out.write(new byte[320],false,signal,()->true);
                assert endpoint.accepted==slice+320&&flushed[0]==1;
            }
        }
        System.out.println("PASS expired partial and full writes flushed, fresh speech on same endpoint");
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
                if(n==1){assert out.ready(System.nanoTime()+2_000_000_000L);}
                assert !out.write(new byte[320],false,signal,()->true)&&out.missing;
            }
            for(int i=0;i<50;i++){assert !out.ready(System.nanoTime()+2_000_000_000L)&&out.missing;}
            assert attempts.get()==2;
            resume.countDown();
            long deadline=System.nanoTime()+2_000_000_000L;
            while(!out.ready(System.nanoTime()+2_000_000_000L)&&System.nanoTime()<deadline)Thread.sleep(5);
            assert attempts.get()==3&&!out.missing&&out.write(new byte[320],false,signal,()->true);
        }finally{resume.countDown();}
        System.out.println("PASS two blocked speaker workers, 50 bounded retries and automatic recovery after driver return");
    }
    public static void main(String[] args)throws Exception{
        if(!MacOutputTest.class.desiredAssertionStatus())throw new AssertionError();
        cueLifetime();
        delayedCue();
        asyncFailure();
        reconnects();
        expiredWrite();
        stalledOutput();
        boundedWorkers();
    }
}
