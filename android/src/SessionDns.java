package local.relay.voice;

import android.net.DnsResolver;
import android.os.CancellationSignal;
import java.io.*;
import java.net.*;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** DNS runs before any login. A stalled resolver must not monopolize registration. */
final class SessionDns {
    interface Query {
        Runnable start(String host,boolean ipv4,CompletableFuture<InetAddress[]> answer);
    }
    private final Query query,freshQuery;
    private final int timeout;
    private final LongSupplier clock;
    SessionDns(){this(false);}
    SessionDns(boolean refresh){
        query=(host,v4,result)->Android.start(host,v4,result,refresh?DnsResolver.FLAG_NO_CACHE_LOOKUP:DnsResolver.FLAG_EMPTY);
        freshQuery=(host,v4,result)->Android.start(host,v4,result,DnsResolver.FLAG_NO_CACHE_LOOKUP);
        timeout=3000;
        clock=android.os.SystemClock::elapsedRealtimeNanos;
    }
    SessionDns(Query query,int timeout){this(query,timeout,System::nanoTime);}
    SessionDns(Query query,int timeout,LongSupplier clock){
        this.query=freshQuery=query;this.timeout=timeout;this.clock=clock;
    }

    private static final class Android {
        static Runnable start(String host,boolean ipv4,CompletableFuture<InetAddress[]> answer,int flags){
            CancellationSignal cancel=new CancellationSignal();
            DnsResolver.Callback<List<InetAddress>> callback=new DnsResolver.Callback<List<InetAddress>>(){
                public void onAnswer(List<InetAddress> result,int code){
                    // A null completion denotes a transient resolver error. Never
                    // retry a negative answer, refusal or malformed question.
                    if(code==0&&result!=null)answer.complete(result.toArray(new InetAddress[0]));
                    else if(code==2)answer.complete(null); // SERVFAIL
                    else answer.completeExceptionally(new UnknownHostException());
                }
                public void onError(DnsResolver.DnsException error){answer.complete(null);}
            };
            try{
                DnsResolver resolver=DnsResolver.getInstance();
                if(ipv4)resolver.query(null,host,DnsResolver.TYPE_A,flags,Runnable::run,cancel,callback);
                else resolver.query(null,host,flags,Runnable::run,cancel,callback);
                return cancel::cancel;
            }catch(RuntimeException unavailable){cancel.cancel();throw unavailable;}
        }
    }
    InetAddress[] lookup(String host,boolean ipv4,BooleanSupplier running)throws IOException{
        return lookup(host,ipv4,running,false,()->false);
    }
    // One worker resolves the directory, optional IPv4 records and trusted
    // proxy in sequence. Share one repair across all three, even on handoff.
    final class EchoLookup {
        private boolean retried;
        private boolean takeRetry(){
            if(retried)return false;
            retried=true;
            return true;
        }
        InetAddress[] lookup(String host,boolean ipv4,BooleanSupplier running)throws IOException{
            return SessionDns.this.lookup(host,ipv4,running,false,this::takeRetry);
        }
    }
    InetAddress[] radio(String host,BooleanSupplier running,boolean fresh)throws IOException{
        return lookup(host,false,running,fresh,()->!fresh);
    }
    private InetAddress[] lookup(String host,boolean ipv4,BooleanSupplier running,boolean fresh,BooleanSupplier takeRetry)throws IOException{
        if(!running.getAsBoolean()||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
        // Numeric endpoints must never be sent to a name server.
        if(host.matches("[0-9.]+")){
            String[] parts=host.split("\\.",-1);
            if(parts.length!=4)throw new UnknownHostException();
            byte[] address=new byte[4];
            for(int i=0;i<4;i++){
                if(!parts[i].matches("0|[1-9][0-9]{0,2}")||Integer.parseInt(parts[i])>255)
                    throw new UnknownHostException();
                address[i]=(byte)Integer.parseInt(parts[i]);
            }
            return new InetAddress[]{InetAddress.getByAddress(address)};
        }
        long deadline=clock.getAsLong()+timeout*1000000L;
        for(int attempt=0;attempt<=1;attempt++){
            if(attempt!=0){
                // Give the default route a moment to settle. Both queries
                // and this pause share the original pre-login budget.
                if(deadline-clock.getAsLong()<300000000L||!takeRetry.getAsBoolean())break;
                try{Thread.sleep(150);}
                catch(InterruptedException e){
                    Thread.currentThread().interrupt();throw new InterruptedIOException();
                }
            }
            if(!running.getAsBoolean()||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            if(deadline-clock.getAsLong()<=0)break;
            CompletableFuture<InetAddress[]> answer=new CompletableFuture<>();
            InetAddress[] records;
            Runnable cancel=null;
            try{
                cancel=(fresh||attempt!=0?freshQuery:query).start(host,ipv4,answer);
                records=AslResolver.awaitUntil(answer,running,deadline,clock);
            }catch(IOException|RuntimeException failure){
                if(!running.getAsBoolean()||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                break;
            }finally{
                if(cancel!=null)try{cancel.run();}catch(RuntimeException ignored){}
            }
            // Cleanup can block too. Recheck ownership and elapsed time before
            // handing even a successful answer to a login worker.
            if(!running.getAsBoolean()||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            if(deadline-clock.getAsLong()<=0)break;
            // Empty success may be IPv6-only. Leave family selection to the protocol.
            if(records!=null)return records;
            if(!answer.isDone())break;
        }
        throw new UnknownHostException();
    }
}
