package local.relay.voice;
import java.util.concurrent.*;

/** Separate automatic directory traffic from manual logging and exports. */
final class LookupQueue implements AutoCloseable {
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(0,1,15,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(8),r->new Thread(r,"Relay-Caller"));
    // Live requests share a single worker per provider. Check before enqueue
    // and again at dispatch so one timeout also silences the queued backlog.
    private volatile long resumeAt;
    boolean paused(long elapsed){return elapsed<resumeAt;}
    void unavailable(long elapsed){resumeAt=elapsed+30000L;}
    boolean offer(Runnable query){
        try{worker.execute(query);return true;}
        catch(RejectedExecutionException fullOrClosed){return false;}
    }
    public void close(){worker.shutdownNow();}
}
