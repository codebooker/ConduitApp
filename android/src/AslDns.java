package local.relay.voice;

import android.net.DnsResolver;
import android.net.Network;
import java.util.function.Supplier;
import java.util.function.Function;
import local.relay.voice.NodeRegistry.RegistrationPath;
import android.os.CancellationSignal;
import android.os.SystemClock;
import java.io.IOException;
import java.net.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Use Android's current resolver, including the user's private DNS settings. */
final class AslDns implements AslResolver.Records {
    // One discovery attempt, one Android network. Never combine a port
    // from Wi-Fi with a node address obtained after switching to LTE.
    final Network network;
    private final Supplier<Network> current;
    private final RegistrationPath initial;
    private final Function<Network,RegistrationPath> links;
    static AslDns begin(android.net.ConnectivityManager cm,BooleanSupplier running)throws IOException{
        return new AslDns(cm::getActiveNetwork,running,n->RegistrationPath.read(cm,n));
    }
    // Binder queries may outlive a handoff. Workers return snapshots only.
    // No late result can update route history, post credentials or renew a lease.
    private static final ThreadPoolExecutor paths=new ThreadPoolExecutor(
        2,2,15,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),r->{
            Thread worker=new Thread(r,"Relay ASL path");
            worker.setDaemon(true);
            return worker;
        });
    static {paths.allowCoreThreadTimeOut(true);}
    static <T> T snapshot(Supplier<T> read,BooleanSupplier running)throws IOException{
        AslResolver.check(running);
        long end=SystemClock.elapsedRealtimeNanos()+250_000_000L;
        FutureTask<T> task=new FutureTask<>(()->{
            try{return read.get();}
            catch(RuntimeException unavailable){return null;}
        });
        try{
            paths.execute(task);
            T value=AslResolver.awaitUntil(task,running,end,SystemClock::elapsedRealtimeNanos);
            if(value!=null)return value;
        }catch(RejectedExecutionException busy){
            // Both workers may be stranded in a system service.
        }finally{
            if(task.cancel(false))paths.remove(task);
        }
        throw new IOException("AllStarLink network unavailable");
    }
    AslDns(Supplier<Network> current,BooleanSupplier running)throws IOException{
        this(current,running,null);
    }
    AslDns(Supplier<Network> current,BooleanSupplier running,
           Function<Network,RegistrationPath> links)throws IOException{
        this.current=current;
        this.links=links;
        network=snapshot(current,running);
        initial=links==null?null:snapshot(()->links.apply(network),running);
    }
    void checkPath(BooleanSupplier running)throws IOException{
        // DHCP and router changes can leave Android's Network unchanged.
        // Check the default last, in the same bounded read as the link details.
        snapshot(()->{
            if(initial!=null&&!initial.compatible(links.apply(network)))return null;
            return network.equals(current.get())?network:null;
        },running);
    }
    InetSocketAddress resolve(String node,BooleanSupplier running,AslRoute.History history)throws IOException{
        InetSocketAddress target=AslResolver.resolve(node,running,this,history);
        checkPath(running);
        return target;
    }
    private interface Query<T>{
        void start(DnsResolver resolver,int flags,CancellationSignal signal,DnsResolver.Callback<T> callback);
    }
    private <T> T query(boolean fresh,BooleanSupplier running,Query<T> query)throws IOException{
        CompletableFuture<T> answer=new CompletableFuture<>();
        CancellationSignal signal=new CancellationSignal();
        long end=SystemClock.elapsedRealtimeNanos()+2_500_000_000L;
        T value;
        try{
            AslResolver.check(running);
            checkPath(running);
            query.start(DnsResolver.getInstance(),fresh?DnsResolver.FLAG_NO_CACHE_LOOKUP:DnsResolver.FLAG_EMPTY,
                signal,new DnsResolver.Callback<T>(){
                    public void onAnswer(T data,int code){answer.complete(code==0?data:null);}
                    public void onError(DnsResolver.DnsException error){answer.complete(null);}
                });
            value=AslResolver.awaitUntil(answer,running,end,SystemClock::elapsedRealtimeNanos);
        }catch(RuntimeException e){throw new IOException("AllStarLink lookup unavailable");}
        finally{signal.cancel();}
        AslResolver.check(running);
        checkPath(running);
        return end-SystemClock.elapsedRealtimeNanos()>0?value:null;
    }
    public byte[] service(String node,boolean fresh,BooleanSupplier running)throws IOException{
        byte[] request=AslRoute.request(node);
        return query(fresh,running,(resolver,flags,signal,callback)->
            resolver.rawQuery(network,request,flags,Runnable::run,signal,callback));
    }
    public List<InetAddress> addresses(String host,boolean fresh,BooleanSupplier running)throws IOException{
        return query(fresh,running,(resolver,flags,signal,callback)->
            resolver.query(network,host,DnsResolver.TYPE_A,flags,Runnable::run,signal,callback));
    }
    public InetSocketAddress cachedEndpoint(String node){
        return AslDirectory.cachedEndpoint(node,SystemClock.elapsedRealtime());
    }
    public InetSocketAddress activeEndpoint(String node,BooleanSupplier running)throws IOException{
        return AslDirectory.activeEndpoint(node,running);
    }
    public InetSocketAddress directory(String node,InetAddress[] records,boolean fresh,BooleanSupplier running)throws IOException{
        checkPath(running);
        AslDirectory.Info info=AslDirectory.lookup(node,fresh,running);
        checkPath(running);
        return AslDirectory.match(info,records);
    }
}
