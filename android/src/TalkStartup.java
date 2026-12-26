package local.relay.voice;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;

/** The phone speaker can open alongside recorder construction. No capture here. */
final class TalkStartup {
    interface Route {void open()throws Exception;}
    static <T> T prepare(boolean phone,Route route,Callable<T> recorder,Consumer<T> release)throws Exception{
        if(!phone){
            route.open();
            return recorder.call();
        }
        FutureTask<Void> speaker=new FutureTask<>(()->{route.open();return null;});
        Thread worker=new Thread(speaker,"Conduit speaker setup");
        worker.start();
        T mic=null;
        boolean ready=false;
        try{
            try{
                mic=recorder.call();
            }finally{
                // A stopped press or a failed recorder must not close Audio
                // while the speaker task is still assigning its track.
                boolean interrupted=false;
                while(worker.isAlive()){
                    try{worker.join();}
                    catch(InterruptedException stop){interrupted=true;}
                }
                if(interrupted)Thread.currentThread().interrupt();
            }
            if(Thread.currentThread().isInterrupted())throw new InterruptedException();
            try{speaker.get();}
            catch(ExecutionException failed){
                Throwable error=failed.getCause();
                if(error instanceof Exception)throw (Exception)error;
                throw new java.io.IOException("Speaker setup failed",error);
            }
            ready=true;
            return mic;
        }finally{
            if(!ready&&mic!=null)release.accept(mic);
        }
    }
}
