package local.relay.voice;

import java.util.concurrent.*;
import javax.sound.sampled.*;
import javax.swing.*;

/** One cancellable playback shared by Home, audio tests and saved recordings. */
final class Replay {
    static final class Preview {
        final AudioFormat format;
        final Runnable started;
        final java.util.function.Consumer<String> finished;
        volatile int position;
        Preview(AudioFormat format,Runnable started,java.util.function.Consumer<String> finished){
            this.format=format;this.started=started;this.finished=finished;
        }
    }
    private final Conduit ui;
    private volatile Playback current;
    private static final ThreadPoolExecutor workers=new ThreadPoolExecutor(
        2,2,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),
        Thread.ofPlatform().daemon().name("Conduit replay ",0).factory());
    static {workers.allowCoreThreadTimeOut(true);}
    Replay(Conduit ui){this.ui=ui;}
    boolean active(){return current!=null;}
    boolean testing(){var p=current;return p!=null&&p.test;}
    boolean previewing(){var p=current;return p!=null&&p.preview!=null;}
    void testSpeakers(LiveOutput.Factory output){
        if(testing()){stop();return;}
        if(!ui.desk.canTestSpeakers())return;
        start(()->{
            short[] tone=new short[3200];
            for(int i=0;i<tone.length;i++)tone[i]=(short)(4000*Math.sin(i*.4)*Math.sin(Math.PI*i/tone.length));
            return Session.pcm(tone,ui.volume);
        },output,true,null);
    }
    void stopPreview(){
        var p=current;
        if(p!=null&&p.preview!=null)stop();
    }
    void stop(){stop(null);}
    private void stop(String error){
        var old=current;
        if(old==null)return;
        current=null;
        old.timer.stop();
        workers.remove(old);
        ui.desk.updateReplay();
        if(old.preview!=null)old.preview.finished.accept(error);
        else if(error!=null&&old.radioIdle())ui.status(error);
    }
    void play(Callable<byte[]> source){play(source,ui::output);}
    void play(Callable<byte[]> source,LiveOutput.Factory output){
        start(()->ui.voiceOutput(source.call()),output,false,null);
    }
    void preview(short[] audio,LiveOutput.Factory output,Preview preview){
        start(()->ui.voiceOutput(audio),output,false,preview);
    }
    private void start(Callable<byte[]> source,LiveOutput.Factory output,boolean test,Preview preview){
        stop();
        var next=new Playback(source,output,test,preview);
        if(ui.desk.muted||!next.radioIdle()||preview!=null&&ui.session!=null){
            if(preview!=null)preview.finished.accept(null);
            return;
        }
        current=next;
        ui.desk.updateReplay();
        next.timer.start();
        try{workers.execute(next);}
        catch(RejectedExecutionException busy){next.finish("Playback busy · Try again");}
    }
    private final class Playback implements Runnable {
        final Callable<byte[]> source;
        final LiveOutput.Factory output;
        final boolean test;
        final Preview preview;
        final Session session=ui.session;
        final long stream=session==null?0:session.stream;
        volatile long deadline=Master.now()+3000;
        final Timer timer=new Timer(100,e->{
            if(Master.now()>=deadline)finish("Playback timed out · Check Sound");
        });
        Playback(Callable<byte[]> source,LiveOutput.Factory output,boolean test,Preview preview){
            this.source=source;this.output=output;this.test=test;this.preview=preview;
        }
        // A complete call can arrive before Swing dispatches the RX callback.
        // Seeing an idle speaker again does not revive the previous playback.
        boolean radioIdle(){
            return ui.session==session&&(session==null||
                !session.transmitting&&session.speaker.isEmpty()&&session.stream==stream);
        }
        boolean live(){return current==this&&radioIdle()&&Master.now()<deadline;}
        void finish(String error){
            if(current!=this)return;
            stop(error);
        }
        public void run(){
            String failure=null;
            try{
                if(!live())return;
                byte[] pcm=source.call();
                if(!live()||pcm.length==0)return;
                try(var speaker=output.get()){
                    if(!live())return;
                    var format=preview==null?Session.OUT:preview.format;
                    int slice=(int)format.getSampleRate()*format.getFrameSize()/50;
                    speaker.open(format,3*slice);
                    if(!live())return;
                    speaker.start();
                    if(preview!=null)SwingUtilities.invokeLater(()->{if(live())preview.started.run();});
                    // Only queue short slices. A late open or available()
                    // must never start an old recording after a PTT press.
                    int offset=0;
                    while(live()&&offset<pcm.length){
                        int size=Math.min(slice,pcm.length-offset);
                        int free=speaker.available();
                        if(!live())break;
                        if(free<size){Thread.sleep(4);continue;}
                        int count=speaker.write(pcm,offset,size);
                        if(!live())break;
                        if(count<=0||count>size||(count&1)!=0)throw new LineUnavailableException();
                        offset+=count;
                        deadline=Master.now()+500;
                        if(preview!=null)preview.position=(int)(speaker.getMicrosecondPosition()/1000);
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
