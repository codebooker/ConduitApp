package local.relay.voice;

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
        query=systemQuery(refresh);freshQuery=systemQuery(true);
        timeout=3000;clock=System::nanoTime;
    }
    private static native byte[][] windowsAddresses(String host,boolean ipv4);
    static InetAddress[] windowsLookup(String host,boolean ipv4)throws UnknownHostException{
        if(host.isBlank()||host.indexOf(0)>=0)throw new UnknownHostException();
        byte[][] records=windowsAddresses(host,ipv4);
        if(records==null||records.length==0)throw new UnknownHostException();
        var result=new java.util.LinkedHashSet<InetAddress>();
        for(byte[] ip:records){
            if(ip.length==4)result.add(InetAddress.getByAddress(ip));
            else if(ip.length==20&&!ipv4){
                int scope=java.nio.ByteBuffer.wrap(ip,16,4).getInt();
                result.add(Inet6Address.getByAddress(null,java.util.Arrays.copyOf(ip,16),scope==0?-1:scope));
            }else throw new UnknownHostException();
        }
        return result.toArray(InetAddress[]::new);
    }
    private static Query systemQuery(boolean fresh){
        return (host,v4,result)->{
            Thread worker=Thread.ofVirtual().start(()->{
                try{
                    if(fresh)result.complete(windowsLookup(host,v4));
                    else result.complete(java.util.Arrays.stream(InetAddress.getAllByName(host))
                        .filter(a->!v4||a instanceof Inet4Address).toArray(InetAddress[]::new));
                }catch(UnknownHostException missing){result.complete(null);}
                catch(Exception|LinkageError e){result.completeExceptionally(e);}
            });
            return worker::interrupt;
        };
    }
    SessionDns(Query query,int timeout){this(query,timeout,System::nanoTime);}
    SessionDns(Query query,int timeout,LongSupplier clock){
        this.query=freshQuery=query;this.timeout=timeout;this.clock=clock;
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
