package local.relay.voice;

import java.io.IOException;
import java.net.*;
import java.nio.channels.DatagramChannel;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.function.LongSupplier;

/** Serialize route snapshots from the session monitor and every PTT source. */
final class MacPath {
    record Route(InetAddress source,int index){}
    static Route route(InetAddress peer){
        // Ask the kernel to select a source. No datagram is sent.
        try(var probe=DatagramChannel.open(peer instanceof Inet6Address
                ? StandardProtocolFamily.INET6 : StandardProtocolFamily.INET)){
            probe.connect(new InetSocketAddress(peer,5199));
            var local=((InetSocketAddress)probe.getLocalAddress()).getAddress();
            var nic=NetworkInterface.getByInetAddress(local);
            return nic==null||!nic.isUp()?null:new Route(local,nic.getIndex());
        }catch(IOException|SecurityException failure){return null;}
    }
    enum State { READY, MISSING, WAITING }
    volatile State state=State.READY;
    // A complete loss and recovery can occur within one queued UI action.
    volatile long generation;
    private Route previous;
    private long sleep=Long.MIN_VALUE;
    static boolean woke(long before,long after){
        return before!=Long.MIN_VALUE&&after-before>=250;
    }
    synchronized boolean observe(Master link,TalkHold hold,Route path,long suspended){
        var before=state;
        boolean woke=woke(sleep,suspended);
        boolean moved=previous!=null&&!previous.equals(path);
        previous=path;sleep=suspended;
        if(path==null){
            if(state!=State.MISSING){
                state=State.MISSING;generation++;
                link.requireAckAfter(Long.MAX_VALUE);
                hold.stop();
            }
        }else if(state==State.MISSING||moved||woke){
            state=State.WAITING;generation++;
            link.requireAckAfter(link.listener.elapsedTimeMs());
            hold.stop();
        }else if(state==State.WAITING&&link.freshAck())state=State.READY;
        return before!=state;
    }
    synchronized boolean check(Master link,TalkHold hold){
        var socket=link.socket;
        var peer=socket!=null?socket.remoteAddress:link.el!=null?link.el.remoteAddress():null;
        return peer!=null&&check(link,hold,()->route(peer));
    }
    // A native interface lookup can remain stuck after a network change.
    // Permit one replacement without spawning more workers on every retry.
    private static ThreadPoolExecutor workers(String name){
        var pool=new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),
            Thread.ofPlatform().daemon().name(name,0).factory());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    // A node registration refresh must never queue ahead of a live PTT check.
    private static final ThreadPoolExecutor routes=workers("Conduit route ");
    private static final ThreadPoolExecutor logins=workers("Conduit login route ");
    synchronized boolean check(Master link,TalkHold hold,Supplier<Route> lookup){
        Route path=bounded(routes,lookup,link.listener::elapsedTimeMs,100);
        return observe(link,hold,path,link.listener.suspendedMs());
    }
    private static <T>T bounded(ThreadPoolExecutor pool,Supplier<T> lookup,LongSupplier clock,int limit){
        FutureTask<T> probe=new FutureTask<>(lookup::get);
        long start=clock.getAsLong();
        try{
            pool.execute(probe);
            T candidate=probe.get(limit,TimeUnit.MILLISECONDS);
            long age=clock.getAsLong()-start;
            if(age>=0&&age<limit)return candidate;
        }catch(InterruptedException stopped){
            Thread.currentThread().interrupt();
        }catch(ExecutionException|RejectedExecutionException|TimeoutException unavailable){
            // A missing snapshot cannot grant PTT or authorize login.
        }finally{
            if(probe.cancel(false))pool.remove(probe);
        }
        return null;
    }
    private static native byte[] defaults();
    static long elapsed(){return Master.now()+Session.sleepMillis();}
    private static byte[] snapshot(InetAddress peer){
        if(peer==null)return defaults();
        Route path=route(peer);
        if(path==null)return new byte[0];
        byte[] source=path.source().getAddress();
        return java.nio.ByteBuffer.allocate(4+source.length).putInt(path.index()).put(source).array();
    }
    // One identity per login attempt. A late answer cannot revive a stale attempt.
    static final class Dial implements Supplier<Object>{
        private final java.util.function.Function<InetAddress,byte[]> read;
        private final LongSupplier clock;
        private byte[] initial,selected;
        private InetAddress node;
        private boolean retired;
        private volatile boolean moved;
        boolean changedDefault(){return moved;}
        Dial(){this(MacPath::snapshot,MacPath::elapsed);}
        Dial(Supplier<byte[]> read,LongSupplier clock){this(ignored->read.get(),clock);}
        Dial(java.util.function.Function<InetAddress,byte[]> read,LongSupplier clock){
            this.read=read;this.clock=clock;
        }
        private byte[] sample(InetAddress address){
            var lookup=read;
            return bounded(logins,()->lookup.apply(address),clock,250);
        }
        public synchronized Object get(){
            if(retired)return null;
            byte[] current=sample(null);
            if(current!=null){
                if(initial==null)initial=current.clone();
                moved=!java.util.Arrays.equals(initial,current);
                if(!moved&&
                   (node==null||java.util.Arrays.equals(selected,sample(node))))return this;
            }
            retired=true;
            return null;
        }
        void check()throws IOException{
            if(get()==null)throw new IOException(Thread.currentThread().isInterrupted()?
                "AllStarLink cancelled":"AllStarLink network unavailable");
        }
        synchronized InetSocketAddress select(InetSocketAddress target,AslRoute.History history)throws IOException{
            check();
            var path=sample(target.getAddress());
            if(path==null){
                // A stalled query is inconclusive. Retry from a fresh lookup.
                retired=true;
                throw new IOException(Thread.currentThread().isInterrupted()?
                    "AllStarLink cancelled":"AllStarLink network unavailable");
            }
            if(path.length==0){
                // A completed lookup found no route. Only skip this node if the defaults held.
                check();
                history.tried(target);
                throw new NoRouteToHostException();
            }
            node=target.getAddress();
            selected=path.clone();
            check();
            return target;
        }
    }
    boolean paused(){return state!=State.READY;}
}
