package local.relay.voice;

import java.nio.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;
import javax.sound.sampled.*;
import javax.swing.*;

/** Local-only 16 kHz recording. A blocked driver must not own the next press. */
final class TestCapture {
    private static final ThreadPoolExecutor workers=new ThreadPoolExecutor(
        0,2,30,TimeUnit.SECONDS,new SynchronousQueue<>(),
        Thread.ofPlatform().daemon().name("Conduit mic check ",0).factory());
    private static final ThreadPoolExecutor cleanup=new ThreadPoolExecutor(
        0,2,30,TimeUnit.SECONDS,new SynchronousQueue<>(),
        Thread.ofPlatform().daemon().name("Conduit mic cleanup ",0).factory());
    private volatile Take current;
    Callable<TargetDataLine> input;
    Callable<MicGuard> guard;
    TestCapture(Conduit app){
        input=app::input;
        guard=()->new MicGuard(app.mic==null);
    }
    void cancel(){
        var take=current;
        if(take==null)return;
        current=null;
        take.timer.stop();
        // Some drivers only unblock read when another thread closes the line.
        if(take.opened.get()!=null)try{
            cleanup.execute(()->take.closeInput());
        }catch(RejectedExecutionException busy){/* The recording worker still owns cleanup. */}
    }
    private static void close(TargetDataLine line){
        try{line.close();}catch(RuntimeException|LinkageError ignored){}
    }
    void start(BooleanSupplier held,ObjIntConsumer<short[]> progress,UnaryOperator<short[]> process,
               Consumer<short[]> success,Consumer<String> failure){
        cancel();
        var take=current=new Take();
        take.timer.addActionListener(e->{
            if(current==take&&take.expired()){
                cancel();failure.accept("Mic timed out · Try again");
            }
        });
        take.timer.start();
        var source=input;var route=guard;
        try{
            workers.execute(()->{
                try{
                    var samples=take.record(source,route,held,progress);
                    if(!take.live())return;
                    short[] result=process.apply(samples);
                    SwingUtilities.invokeLater(()->{
                        if(!take.live())return;
                        cancel();success.accept(result);
                    });
                }catch(Exception|LinkageError error){
                    SwingUtilities.invokeLater(()->{
                        if(current!=take)return;
                        cancel();failure.accept("Mic unavailable · Check Sound");
                    });
                }
            });
        }catch(RejectedExecutionException busy){
            cancel();failure.accept("Mic busy · Try again");
        }
    }
    private final class Take {
        final Timer timer=new Timer(80,null);
        final AtomicReference<TargetDataLine> opened=new AtomicReference<>();
        volatile long deadline=Master.now()+2000;
        boolean expired(){return Master.now()>=deadline;}
        boolean live(){return current==this&&!expired();}
        void closeInput(){
            var line=opened.getAndSet(null);
            if(line!=null)close(line);
        }
        short[] record(Callable<TargetDataLine> source,Callable<MicGuard> route,
                       BooleanSupplier held,ObjIntConsumer<short[]> progress)throws Exception{
            BooleanSupplier active=()->live()&&held.getAsBoolean();
            if(!active.getAsBoolean())return new short[0];
            try(var check=route.call()){
                if(!active.getAsBoolean())return new short[0];
                var line=source.call();
                boolean published=false;
                try{
                    if(!active.getAsBoolean())return new short[0];
                    line.open(Session.IN,3200);
                    opened.set(line);published=true;
                    if(!active.getAsBoolean())return new short[0];
                    line.start();
                    if(!live())return new short[0];
                    byte[] bytes=new byte[480000];
                    var pcm=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                    short[] frame=new short[320];
                    int n=0;
                    deadline=Master.now()+1000;
                    while(n<bytes.length&&check.read(line,bytes,n,640,active)){
                        if(!live())return new short[0];
                        deadline=Master.now()+1000;
                        pcm.get(frame);n+=640;progress.accept(frame,n/32);
                    }
                    if(!live())return new short[0];
                    line.stop();
                    short[] samples=new short[n/2];
                    pcm.rewind().get(samples);
                    return samples;
                }finally{
                    if(published)closeInput();else close(line);
                }
            }
        }
    }
}
