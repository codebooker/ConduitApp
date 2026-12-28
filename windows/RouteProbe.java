package local.relay.voice;

import java.io.IOException;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Bound network and audio route queries without assuming native I/O honors interruption. */
final class RouteProbe<T> {
    private final ThreadPoolExecutor workers;
    private final int timeoutMs;

    RouteProbe(String name,int timeoutMs){
        this.timeoutMs=timeoutMs;
        // Allow one replacement while an adapter call is stranded.
        workers=new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),
            Thread.ofPlatform().daemon().name(name,0).factory());
        workers.allowCoreThreadTimeOut(true);
    }

    // Preserve an ordinary missing-device or no-route result separately
    // from a lookup that could not finish.
    T read(Supplier<T> lookup)throws IOException{
        var probe=new FutureTask<T>(lookup::get);
        try{
            workers.execute(probe);
            return probe.get(timeoutMs,TimeUnit.MILLISECONDS);
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();
            throw new IOException("Route check cancelled",interrupted);
        }catch(TimeoutException|RejectedExecutionException|ExecutionException unavailable){
            throw new IOException("Route check unavailable",unavailable);
        }finally{
            if(probe.cancel(false))workers.remove(probe);
        }
    }
}
