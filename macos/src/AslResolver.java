package local.relay.voice;

import java.io.IOException;
import java.net.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** The entire route decision precedes authentication. Only discovery may be retried. */
final class AslResolver {
    static final class AddressMismatch extends IOException {
        AddressMismatch(){super("AllStarLink directory could not verify node");}
    }
    interface Records {
        default InetSocketAddress cachedEndpoint(String node){return null;}
        default InetSocketAddress activeEndpoint(String node,BooleanSupplier running)throws IOException{return null;}
        default byte[] service(String node,boolean fresh,BooleanSupplier running)throws IOException{
            throw new IOException("No raw DNS provider");
        }
        // Windows JNDI already returns decoded SRV fields.
        default Map<Integer,Integer> priorities(String node,boolean fresh,BooleanSupplier running)throws IOException{
            byte[] answer=service(node,fresh,running);
            return answer==null?null:AslRoute.servicePriorities(node,answer);
        }
        List<InetAddress> addresses(String host,boolean fresh,BooleanSupplier running)throws IOException;
        InetSocketAddress directory(String node,InetAddress[] records,boolean fresh,BooleanSupplier running)throws IOException;
    }
    static void check(BooleanSupplier running)throws IOException{
        if(Thread.currentThread().isInterrupted()||!running.getAsBoolean())throw new IOException("AllStarLink cancelled");
    }
    // A null result means a missing or temporarily unavailable record.
    // A parsing error terminates the attempt and cannot trigger fallback.
    static <T> T await(CompletableFuture<T> answer,BooleanSupplier running,int timeout)throws IOException{
        return awaitUntil(answer,running,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeout),System::nanoTime);
    }
    // Pass the original deadline through registration and retries. Future.get
    // can return a queued answer after suspend even if its timed wait succeeded.
    static <T> T awaitUntil(CompletableFuture<T> answer,BooleanSupplier running,long end,LongSupplier clock)throws IOException{
        try{
            while(true){
                check(running);
                long left=end-clock.getAsLong();
                if(left<=0)return null;
                try{
                    T value=answer.get(Math.min(left,100000000L),TimeUnit.NANOSECONDS);
                    check(running);
                    return end-clock.getAsLong()>0?value:null;
                }catch(TimeoutException waiting){}
            }
        }catch(InterruptedException e){
            Thread.currentThread().interrupt();
            throw new IOException("AllStarLink cancelled");
        }catch(ExecutionException failure){throw new IOException("AllStarLink lookup unavailable");}
    }
    private static Map<Integer,Integer> lookupPorts(String node,boolean fresh,Records records,BooleanSupplier running)throws IOException{
        check(running);
        Map<Integer,Integer> answer=records.priorities(node,fresh,running);
        check(running);
        // Distinguish a failed query from a validated answer with no SRV records.
        return answer;
    }
    private static Map<Integer,Integer> refreshPorts(String node,Records records,BooleanSupplier running)throws IOException{
        Map<Integer,Integer> ports=lookupPorts(node,true,records,running);
        return ports==null?java.util.Collections.emptyMap():ports;
    }
    static InetSocketAddress resolve(String node,BooleanSupplier running,Records records)throws IOException{
        return resolve(node,running,records,new AslRoute.History());
    }
    static InetSocketAddress resolve(String node,BooleanSupplier running,Records records,AslRoute.History history)throws IOException{
        if(node==null||!node.matches("[1-9][0-9]{3,6}"))throw new IOException("Invalid node");
        boolean freshService=history.freshLookup();
        Map<Integer,Integer> ports=lookupPorts(node,freshService,records,running);
        // Retry a timeout or a cached negative. An uncached negative
        // already tells us to verify the port through the directory.
        if(ports==null||(!freshService&&ports.isEmpty())){
            ports=refreshPorts(node,records,running);
            // A refreshed SRV record must not be paired with a cached IP.
            // With no SRV record the directory and IP are checked together.
            if(!ports.isEmpty())freshService=true;
        }
        for(int pass=0;pass<2;pass++){
            check(running);
            boolean fresh=freshService||pass!=0;
            List<InetAddress> ips=records.addresses(AslRoute.name(node),fresh,running);
            check(running);
            if(ips==null||ips.isEmpty())continue;
            if(ips.stream().noneMatch(AslRoute::usable))throw new IOException("AllStarLink address unavailable");
            // After an address outage or directory mismatch, both a port
            // and its absence can be stale. Recheck once on the new path
            // before requesting credentials or falling back to the directory.
            if(pass!=0)ports=refreshPorts(node,records,running);
            if(!ports.isEmpty()){
                InetSocketAddress chosen=history.chooseService(ips,ports);
                if(!fresh){
                    chosen=history.preferActive(chosen,records.cachedEndpoint(node),ips,ports);
                    check(running);
                }else if(history.needsTieBreak()){
                    check(running);
                    InetSocketAddress active=null;
                    try{active=records.activeEndpoint(node,running);}
                    catch(IOException unavailable){/* Optional ranking only. DNS is authoritative. */}
                    check(running);
                    chosen=history.preferActive(chosen,active,ips,ports);
                }
                return history.resolved(chosen,fresh);
            }
            InetSocketAddress candidate;
            try{
                candidate=records.directory(node,ips.toArray(new InetAddress[0]),fresh,running);
            }catch(AddressMismatch mismatch){
                // A node may have moved while either answer was cached. Refresh both together.
                check(running);
                if(fresh)throw mismatch;
                continue;
            }
            check(running);
            return history.resolved(candidate,fresh);
        }
        throw new IOException("AllStarLink lookup unavailable");
    }
}
