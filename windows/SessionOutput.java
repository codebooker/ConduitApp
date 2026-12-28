package local.relay.voice;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import javax.sound.sampled.LineUnavailableException;

/** Keep native speaker calls off Swing, the network lifecycle and the microphone worker. */
final class SessionOutput implements AutoCloseable {
    private final LiveOutput.Factory factory;
    private final Runnable invalidate;
    private volatile Driver current;
    private volatile long route;
    volatile boolean missing;
    private long retryAt;
    private boolean closed;
    // Allow a replacement while a retired driver unwinds, but never accumulate
    // a new native thread on every retry if the audio subsystem is wedged.
    private final Semaphore slots=new Semaphore(2);
    private final Semaphore appSlots;

    private final class Driver {
        final ExecutorService worker=Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("Conduit speaker").factory());
        final LiveOutput output=new LiveOutput(factory,()->changed(this));
        final AtomicBoolean flushing=new AtomicBoolean();
        void retire(){
            worker.execute(()->{try{output.close();}finally{slots.release();appSlots.release();}});
            worker.shutdown();
        }
    }
    SessionOutput(LiveOutput.Factory factory,Runnable invalidate){
        this(factory,invalidate,new Semaphore(4));
    }
    SessionOutput(LiveOutput.Factory factory,Runnable invalidate,Semaphore appSlots){
        this.appSlots=appSlots;
        this.factory=factory;this.invalidate=invalidate;
    }
    private synchronized void changed(Driver driver){
        if(current!=driver)return;
        // A route request is not proof that the replacement has opened.
        if(driver.output.missing)missing=true;
        invalidate.run();
    }
    private synchronized Driver acquire(long now){
        if(current==null&&!closed&&(!missing||now-retryAt>=0)&&slots.tryAcquire()){
            if(!appSlots.tryAcquire()){
                slots.release();
                missing=true;
                retryAt=now+1_000_000_000L;
                invalidate.run();
                return null;
            }
            try{current=new Driver();}
            catch(RuntimeException|Error failure){slots.release();appSlots.release();throw failure;}
        }
        return current;
    }
    private synchronized void stalled(Driver driver){
        if(current!=driver)return;
        missing=true;
        invalidate.run();
        current=null;
        route++;
        retryAt=System.nanoTime()+1_000_000_000L;
        driver.retire();
    }
    private boolean run(Driver driver,int timeoutMs,Callable<Boolean> task)throws InterruptedException,LineUnavailableException{
        Future<Boolean> result;
        synchronized(this){
            if(current!=driver)return false;
            result=driver.worker.submit(task);
        }
        try{return result.get(timeoutMs,TimeUnit.MILLISECONDS);}
        catch(TimeoutException timeout){
            stalled(driver);
            return false;
        }catch(ExecutionException failure){
            if(failure.getCause() instanceof LineUnavailableException unavailable)throw unavailable;
            if(failure.getCause() instanceof Error error)throw error;
            throw new IllegalStateException(failure.getCause());
        }
    }
    void openForSession(boolean retry,long now)throws InterruptedException,LineUnavailableException{
        var driver=acquire(now);
        if(driver==null){
            if(!retry)throw new LineUnavailableException("Speaker still busy · Check Sound");
            return;
        }
        // Bluetooth startup can take longer than a live audio write.
        if(!run(driver,3000,()->{driver.output.openForSession(retry,now);return true;})&&!retry)
            throw new LineUnavailableException("Speaker timed out · Check Sound");
    }
    boolean ready(long now)throws InterruptedException,LineUnavailableException{
        var driver=acquire(now);
        if(driver==null)return false;
        long before=driver.output.route();
        boolean ready=run(driver,missing?3000:500,()->current==driver&&driver.output.ready(now));
        synchronized(this){
            if(current!=driver)return false;
            if(before!=driver.output.route())route++;
            // A queued cue or flush may have failed after ready() returned.
            // Never clear a newer failure with the previous probe's result.
            if(driver.output.missing)return false;
            if(ready&&missing){
                invalidate.run();
                missing=false;
            }
            return ready;
        }
    }
    boolean write(byte[] data,boolean continuing,RadioSignal signal,BooleanSupplier valid)
            throws InterruptedException,LineUnavailableException{
        var driver=current;
        return driver!=null&&run(driver,500,()->current==driver&&driver.output.write(data,continuing,signal,
            ()->current==driver&&valid.getAsBoolean()));
    }
    long route(){return route;}
    boolean changing(){var driver=current;return driver!=null&&driver.output.changing();}
    synchronized void reopen(){
        retryAt=0;
        if(current!=null)current.output.reopen();
        else invalidate.run();
    }
    synchronized void flush(){
        var driver=current;
        if(driver==null||!driver.flushing.compareAndSet(false,true))return;
        driver.worker.execute(()->{
            driver.flushing.set(false);
            if(current==driver)driver.output.flush();
        });
    }
    synchronized void cue(byte[] data,BooleanSupplier live){
        var driver=current;
        if(driver==null||missing||changing())return;
        long then=System.nanoTime(),endpoint=driver.output.route();
        driver.worker.execute(()->{
            if(current==driver)driver.output.cue(data,()->live.getAsBoolean()&&current==driver&&
                endpoint==driver.output.route()&&System.nanoTime()-then<100_000_000L);
        });
    }
    public synchronized void close(){
        closed=true;
        var driver=current;
        current=null;
        if(driver!=null)driver.retire();
    }
}
