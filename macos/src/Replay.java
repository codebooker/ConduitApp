package local.relay.voice;

import java.util.concurrent.*;
import javax.sound.sampled.*;
import javax.swing.*;

/** One cancellable playback shared by Home, mic checks and saved recordings. */
final class Replay {
    private final Conduit ui;
    private volatile Playback current;
    private static final ThreadPoolExecutor workers=new ThreadPoolExecutor(
        2,2,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),
        Thread.ofPlatform().daemon().name("Conduit replay ",0).factory());
    static {workers.allowCoreThreadTimeOut(true);}
    Replay(Conduit ui){this.ui=ui;}
    boolean active(){return current!=null;}
    boolean testing(){var p=current;return p!=null&&p.test;}
    void testSpeakers(LiveOutput.Factory output){
        if(testing()){stop();return;}
        if(!ui.desk.canTestSpeakers())return;
        start(()->{
            short[] tone=new short[3200];
            for(int i=0;i<tone.length;i++)tone[i]=(short)(4000*Math.sin(i*.4)*Math.sin(Math.PI*i/tone.length));
            return Session.pcm(tone,ui.volume);
        },output,true);
    }
    void stop(){
        var old=current;
        if(old==null)return;
        current=null;
        old.timer.stop();
        workers.remove(old);
        ui.desk.updateReplay();
    }
    void play(Callable<byte[]> source){play(source,ui::output);}
    void play(Callable<byte[]> source,LiveOutput.Factory output){
        start(()->ui.voiceOutput(source.call()),output,false);
    }
    private void start(Callable<byte[]> source,LiveOutput.Factory output,boolean test){
        stop();
        if(!ui.desk.canTestSpeakers())return;
        var next=current=new Playback(source,output,test);
        ui.desk.updateReplay();
        next.timer.start();
        try{workers.execute(next);}
        catch(RejectedExecutionException busy){next.finish("Playback busy · Try again");}
    }
    private final class Playback implements Runnable {
        final Session session=ui.session;
        final long stream=session==null?0:session.stream;
        final Callable<byte[]> source;
        final LiveOutput.Factory output;
        final boolean test;
        volatile long deadline=Master.now()+3000;
        final Timer timer=new Timer(100,e->{
            if(Master.now()>=deadline)finish("Playback timed out · Check Sound");
        });
        Playback(Callable<byte[]> source,LiveOutput.Factory output,boolean test){
            this.source=source;this.output=output;this.test=test;
        }
        boolean live(){
            // RX can start and finish while Swing is still dispatching a menu event.
            return current==this&&Master.now()<deadline&&ui.session==session&&!ui.desk.muted&&
                (session==null||session.stream==stream&&session.speaker.isEmpty()&&!session.transmitting);
        }
        void finish(String error){
            if(current!=this)return;
            stop();
            if(error!=null)ui.status(error);
        }
        public void run(){
            String failure=null;
            try{
                if(!live())return;
                byte[] pcm=source.call();
                if(!live()||pcm.length==0)return;
                try(var speaker=output.get()){
                    if(!live())return;
                    speaker.open(Session.OUT,960);
                    if(!live())return;
                    speaker.start();
                    // Only queue short slices. A late open or available()
                    // must never start an old recording after a PTT press.
                    int offset=0;
                    while(live()&&offset<pcm.length){
                        int size=Math.min(320,pcm.length-offset);
                        int free=speaker.available();
                        if(!live())break;
                        if(free<size){Thread.sleep(4);continue;}
                        int count=speaker.write(pcm,offset,size);
                        if(!live())break;
                        if(count<=0||count>size||(count&1)!=0)throw new LineUnavailableException();
                        offset+=count;
                        deadline=Master.now()+500;
                    }
                    if(live())speaker.drain();
                    else speaker.flush();
                }
            }catch(Exception|LinkageError unavailable){failure="Playback unavailable · Check Sound";}
            finally{
                String error=Master.now()>=deadline?"Playback timed out · Check Sound":failure;
                SwingUtilities.invokeLater(()->finish(error));
            }
        }
    }
}
