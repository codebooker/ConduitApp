package local.relay.voice;

import android.net.InetAddresses;
import android.os.SystemClock;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;

/** Only the requested public node number goes to stats. Keep no directory of operators. */
final class AslDirectory {
    static final class Info {
        final boolean hamvoip;
        final InetAddress ip;
        final int port;
        Info(boolean hamvoip,InetAddress ip,int port){this.hamvoip=hamvoip;this.ip=ip;this.port=port;}
    }
    static final Info UNKNOWN=new Info(false,null,0);
    // Keep transport failure separate from a completed, unverifiable record.
    // Neither can supply an address or a HamVOIP badge.
    private static final Info TEMPORARY=new Info(false,null,0);
    private static final Info LIMITED=new Info(false,null,0);
    static Info parse(String number,JSONObject response){
        JSONObject stats=response.optJSONObject("stats"),node=response.optJSONObject("node");
        if(stats==null||!number.equals(stats.optString("node")))return UNKNOWN;
        JSONObject data=stats.optJSONObject("data");
        String version=data==null?"":data.optString("apprptvers","").trim();
        boolean ham=version.matches("(?i)hamvoip(?:[-_ ][0-9][0-9A-Za-z./_+-]{0,55})?");
        Info label=ham?new Info(true,null,0):UNKNOWN;
        if(node==null||!"Active".equals(node.optString("Status"))||!Boolean.FALSE.equals(node.opt("node_remotebase")))return label;
        String port=node.optString("port","");
        if(!port.matches("[1-9][0-9]{0,4}")||Integer.parseInt(port)>65535)return label;
        try{
            InetAddress ip=InetAddresses.parseNumericAddress(node.optString("ipaddr",""));
            if(AslRoute.usable(ip))return new Info(ham,ip,Integer.parseInt(port));
        }catch(IllegalArgumentException ignored){}
        return label;
    }
    private static final class Entry {
        final long loaded;final Info info;
        Entry(long time,Info info){loaded=time;this.info=info;}
    }
    private static final Map<String,Entry> cache=new LinkedHashMap<String,Entry>(){
        protected boolean removeEldestEntry(Map.Entry<String,AslDirectory.Entry> entry){return size()>64;}
    };
    private static final ArrayDeque<Long> budget=new ArrayDeque<>();
    private static final ThreadPoolExecutor labels=new ThreadPoolExecutor(0,1,30,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(2),new ThreadPoolExecutor.DiscardOldestPolicy());
    static synchronized boolean permit(long now){
        while(!budget.isEmpty()&&now-budget.peekFirst()>=61000)budget.removeFirst();
        if(budget.size()>=24)return false;
        budget.addLast(now);return true;
    }
    // A HamVOIP badge lookup can overlap a second connection to the same
    // node. Share the pending result instead of caching a temporary miss.
    private static final int LOOKUP_MS=6200;
    private static final int MAX_REPORT_BYTES=131072;
    private static final class Pending extends CompletableFuture<Info> {
        final long started;
        final boolean fresh;
        Pending(long now,boolean fresh){started=now;this.fresh=fresh;}
    }
    private static final Map<String,Pending> pending=new HashMap<>();
    private static final ExecutorService queries=new ThreadPoolExecutor(0,2,30,TimeUnit.SECONDS,
        new SynchronousQueue<>(),new ThreadPoolExecutor.AbortPolicy());
    static CompletableFuture<Info> request(String number,long now,Executor executor,
                                                       java.util.function.Supplier<Info> fetch){
        return request(number,now,executor,fetch,false);
    }
    static synchronized CompletableFuture<Info> request(String number,long now,Executor executor,
                                                       java.util.function.Supplier<Info> fetch,boolean fresh){
        // A node can change port without changing its address. A fresh
        // route cannot reuse a badge lookup started on the old network.
        if(fresh)cache.remove(number);
        Entry old=cache.get(number);
        if(old!=null&&now-old.loaded<(old.info.ip==null?5000:60000))
            return CompletableFuture.completedFuture(old.info);
        Pending existing=pending.get(number);
        if(existing!=null){
            if(now-existing.started<LOOKUP_MS&&(!fresh||existing.fresh))return existing;
            // Let original waiters finish. Retire cache ownership even when
            // the replacement cannot be scheduled or exceeds the rate limit.
            pending.remove(number);
        }
        if(!permit(now))return CompletableFuture.completedFuture(LIMITED);
        Pending next=new Pending(now,fresh);
        pending.put(number,next);
        try{
            executor.execute(()->{
                Info info=UNKNOWN;
                try{info=fetch.get();}catch(RuntimeException ignored){}
                synchronized(AslDirectory.class){
                    if(pending.remove(number,next)&&info!=LIMITED)cache.put(number,new Entry(now,info));
                }
                next.complete(info);
            });
        }catch(RejectedExecutionException e){
            // Both lookup workers are occupied. No HTTP request was sent.
            // This synchronized method still owns the newest reservation.
            budget.removeLast();
            pending.remove(number,next);
            next.complete(TEMPORARY);
        }
        return next;
    }
    // A first dial can use a recent badge result without starting or waiting
    // for another stats request. Only the current DNS answers authorize a dial.
    static synchronized InetSocketAddress cachedEndpoint(String number,long now){
        Entry entry=cache.get(number);
        if(entry==null||now<entry.loaded||now-entry.loaded>=60000)return null;
        return endpoint(entry.info);
    }
    // DNS already supplied a usable route. Give stats only a short window
    // to rank it. A slower reply can still supply the HamVOIP badge later.
    static InetSocketAddress activeEndpoint(String number,BooleanSupplier running)throws IOException{
        if(!number.matches("[1-9][0-9]{3,6}"))return null;
        AslResolver.check(running);
        return endpoint(query(number,true,running,750));
    }
    private static Info query(String number,boolean fresh,BooleanSupplier running,int waitMs)throws IOException{
        long now=SystemClock.elapsedRealtime();
        CompletableFuture<Info> answer=request(number,now,queries,()->fetch(number,pause,
            ()->(HttpsURLConnection)new URL("https://stats.allstarlink.org/api/stats/"+number).openConnection(),
            now+LOOKUP_MS,SystemClock::elapsedRealtime),fresh);
        return AslResolver.awaitUntil(answer,running,TimeUnit.MILLISECONDS.toNanos(deadline(answer,now+waitMs)),
            SystemClock::elapsedRealtimeNanos);
    }
    // A second waiter can shorten its own wait but cannot extend a shared lookup.
    static long deadline(CompletableFuture<Info> answer,long end){
        return answer instanceof Pending?Math.min(end,((Pending)answer).started+LOOKUP_MS):end;
    }
    static InetSocketAddress activeEndpoint(CompletableFuture<Info> result,BooleanSupplier running)throws IOException{
        return endpoint(AslResolver.await(result,running,750));
    }
    private static InetSocketAddress endpoint(Info info){
        return info==null||info.ip==null?null:new InetSocketAddress(info.ip,info.port);
    }
    static Info lookup(String number,boolean fresh,BooleanSupplier running)throws IOException{
        if(!number.matches("[1-9][0-9]{3,6}"))return UNKNOWN;
        AslResolver.check(running);
        Info info=query(number,fresh,running,LOOKUP_MS);
        return info==null?TEMPORARY:info;
    }
    static final AslBackoff pause=new AslBackoff("AllStarLink directory rate limited");
    interface Connection {HttpsURLConnection open()throws IOException;}
    static Info fetch(String number,AslBackoff gate,Connection source){
        return fetch(number,gate,source,SystemClock.elapsedRealtime()+LOOKUP_MS,SystemClock::elapsedRealtime);
    }
    static Info fetch(String number,AslBackoff gate,Connection source,long end,LongSupplier clock){
        Info info=readReport(number,gate,source,end,clock);
        // Include JSON parsing and stream cleanup. Preserve a server-requested pause.
        return info!=LIMITED&&clock.getAsLong()>=end?TEMPORARY:info;
    }
    private static Info readReport(String number,AslBackoff gate,Connection source,long end,LongSupplier clock){
        if(clock.getAsLong()>=end)return TEMPORARY;
        HttpsURLConnection c=null;
        try{
            try{gate.check(clock.getAsLong());}
            catch(IOException paused){return LIMITED;}
            c=source.open();
            long left=end-clock.getAsLong();
            if(left<=0)return TEMPORARY;
            int timeout=(int)Math.min(3000,left);
            c.setInstanceFollowRedirects(false);c.setConnectTimeout(timeout);c.setReadTimeout(timeout);
            c.setRequestProperty("Accept","application/json");c.setUseCaches(false);
            int status=c.getResponseCode();
            if(status!=200){
                try{gate.response(status,c.getHeaderField("Retry-After"),clock.getAsLong(),System.currentTimeMillis());}
                catch(IOException paused){return LIMITED;}
                return AslBackoff.temporary(status)?TEMPORARY:UNKNOWN;
            }
            if(clock.getAsLong()>=end)return TEMPORARY;
            // A decoded stream may differ in size from its wire representation.
            String encoding=c.getContentEncoding();
            long expected=encoding==null||"identity".equalsIgnoreCase(encoding)?c.getContentLengthLong():-1;
            if(expected>MAX_REPORT_BYTES)return UNKNOWN;
            try(InputStream input=c.getInputStream();ByteArrayOutputStream raw=new ByteArrayOutputStream()){
                byte[] chunk=new byte[2048];
                while(true){
                    if(clock.getAsLong()>=end)return TEMPORARY;
                    int size=input.read(chunk);
                    if(size<0)break;
                    if(raw.size()+size>MAX_REPORT_BYTES)return UNKNOWN;
                    raw.write(chunk,0,size);
                }
                // A network switch can end the stream without throwing.
                // Never rank an endpoint from an incomplete directory reply.
                if(expected>=0&&raw.size()!=expected)return raw.size()<expected?TEMPORARY:UNKNOWN;
                return parse(number,new JSONObject(raw.toString("UTF-8")));
            }catch(javax.net.ssl.SSLException failure){
                return UNKNOWN;
            }catch(IOException interruptedBody){
                return TEMPORARY;
            }
        }catch(SocketTimeoutException|UnknownHostException|SocketException|EOFException failure){
            return TEMPORARY;
        }catch(Exception ignored){return UNKNOWN;}
        finally{if(c!=null)AslPortal.disconnect(c);}
    }
    static void identify(Master link){
        if(!Destination.asl(link.tg)&&!Destination.node(link.tg))return;
        String node=link.target().split(" ")[1];
        labels.execute(()->{
            if(link.cancelled||!link.connected)return;
            Info info;
            try{info=lookup(node,false,()->link.connected&&!link.cancelled);}
            catch(IOException stopped){return;}
            if(info.hamvoip&&link.connected&&!link.cancelled){
                link.iax.hamvoip=true;
                link.listener.nodeIdentified();
            }
        });
    }
    static InetSocketAddress match(Info info,InetAddress[] addresses)throws IOException{
        if(info==TEMPORARY)throw new IOException("AllStarLink lookup unavailable");
        if(info==LIMITED)throw new IOException("AllStarLink directory rate limited");
        if(info.ip!=null&&info.port>0&&info.port<=65535&&AslRoute.usable(info.ip)){
            for(InetAddress candidate:addresses)if(candidate.equals(info.ip))return new InetSocketAddress(candidate,info.port);
            throw new AslResolver.AddressMismatch();
        }
        throw new IOException("AllStarLink directory could not verify node");
    }
}
