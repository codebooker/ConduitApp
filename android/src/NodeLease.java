package local.relay.voice;

import java.io.IOException;
import java.net.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** One outbound session. Refresh is off the socket thread and stops with the call. */
final class NodeLease implements AutoCloseable {
    interface Registry {
        String number();
        default long elapsedMillis(){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());}
        InetSocketAddress resolve(String destination,BooleanSupplier active)throws IOException;
        default InetSocketAddress resolve(String destination,BooleanSupplier active,AslRoute.History history)throws IOException{
            return resolve(destination,active);
        }
        int register(String station,BooleanSupplier active)throws IOException;
    }
    private final Registry registry;
    private final BooleanSupplier active;
    private final String station;
    private final DatagramSocket socket;
    private final ScheduledExecutorService timer;
    private volatile boolean closed;
    private final Runnable wake;
    private final java.util.function.Consumer<String> denied;
    volatile String failure;
    NodeLease(Registry registry,String station,BooleanSupplier active,DatagramSocket socket){
        this(registry,station,active,socket,()->{});
    }
    NodeLease(Registry registry,String station,BooleanSupplier active,DatagramSocket socket,Runnable wake){
        this(registry,station,active,socket,wake,reason->{});
    }
    NodeLease(Registry registry,String station,BooleanSupplier active,DatagramSocket socket,Runnable wake,
              java.util.function.Consumer<String> denied){
        this.denied=denied;
        this.wake=wake;
        this.registry=registry;this.station=station;this.active=active;this.socket=socket;
        timer=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"Relay node refresh"));
    }
    boolean running(){return !closed&&failure==null&&active.getAsBoolean();}
    void start(String destination)throws IOException{
        start(destination,new AslRoute.History());
    }
    void start(String destination,AslRoute.History history)throws IOException{
        start(destination,history,()->{});
    }
    interface RouteCheck {void verify()throws IOException;}
    void start(String destination,AslRoute.History history,RouteCheck route)throws IOException{
        if(registry.number().equals(destination))throw new IOException("AllStarLink cannot connect to your own node");
        if(!running())return;
        InetSocketAddress address=registry.resolve(destination,this::running,history);
        if(!running())return;
        if(!AslRoute.usable(address.getAddress())||address.getPort()<1)throw new IOException("AllStarLink address unavailable");
        route.verify();
        int delay;
        try{delay=registry.register(station,this::running);}
        catch(IOException e){denied.accept(failureReason(e));throw e;}
        // A suspended worker may finish UDP setup long after registration.
        // Keep the registry's deadline and arm only after a successful connect.
        long registeredAt=registry.elapsedMillis();
        if(!running())return;
        route.verify();
        history.connect(socket,address);
        schedule(delay,registeredAt);
    }
    private ScheduledFuture<?> pending;
    private long due,generation;
    private synchronized void schedule(int seconds,long registeredAt){
        if(!running())return;
        due=registeredAt+Math.max(30,Math.min(180,seconds))*1000L;
        arm(Math.max(0,due-registry.elapsedMillis()));
    }
    private void arm(long delay){
        if(pending!=null)pending.cancel(false);
        long ticket=++generation;
        pending=timer.schedule(()->{
            synchronized(NodeLease.this){
                // Cancellation can race a task that has already started.
                if(closed||ticket!=generation)return;
                pending=null;
            }
            renew();
        },delay,TimeUnit.MILLISECONDS);
    }
    // The executor clock stops in deep sleep. Rebase the existing timer
    // on accepted IAX traffic without waking the phone or doing HTTP here.
    synchronized void heartbeat(){
        if(closed||pending==null)return;
        long left=Math.max(0,due-registry.elapsedMillis());
        long queued=pending.getDelay(TimeUnit.MILLISECONDS);
        if(queued>left&&(left==0||queued-left>=1000)&&running())arm(left);
    }
    static String failureReason(Exception e){
        if(e instanceof SocketTimeoutException||e instanceof SocketException||e instanceof UnknownHostException
            ||e instanceof java.io.EOFException)return "AllStarLink network unavailable";
        // Never surface a server body, address, or account detail.
        String reason=e.getMessage();
        if(reason!=null)switch(reason){
            case "AllStarLink network unavailable":
            case "AllStarLink registration service unavailable":
            case "AllStarLink registration rate limited":
            case "AllStarLink registration declined • check node password":
            case "AllStarLink registration unavailable":
            case "AllStarLink registration refused":
            case "AllStarLink registration reply invalid":
            case "AllStarLink registration reply too large":
            case "AllStarLink needs an IPv4 registration":
            case "AllStarLink node login changed":
            case "AllStarLink node login unreadable":return reason;
        }
        return "AllStarLink registration expired • check node settings";
    }
    void renew(){
        if(!running())return;
        try{
            int delay;
            try{delay=registry.register(station,this::running);}
            catch(IOException first){
                String reason=failureReason(first);
                if(!"AllStarLink network unavailable".equals(reason)&&
                    !"AllStarLink registration service unavailable".equals(reason))throw first;
                // Only this lease's refresh thread waits. close() interrupts it.
                // Re-enter the registry to check the path, login and shared backoff again.
                if(!running())return;
                try{Thread.sleep(2000);}
                catch(InterruptedException stopped){Thread.currentThread().interrupt();return;}
                if(!running())return;
                delay=registry.register(station,this::running);
            }
            schedule(delay,registry.elapsedMillis());
        }
        catch(IOException|RuntimeException e){
            // Publishing a refusal also ends mayDial. Capture whether this
            // worker needs waking before notifying any queued replacement.
            boolean notify=running();
            String reason=failureReason(e);
            denied.accept(reason);
            if(!notify)return;
            failure=reason;
            wake.run();
        }
    }
    // shutdownNow interrupts a refresh but cannot force a pending HTTP
    // operation to finish. Never wait for its completion on the UI thread.
    boolean terminated(){return timer.isTerminated();}
    @Override public synchronized void close(){closed=true;timer.shutdownNow();}
}
