package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import javax.net.ssl.HttpsURLConnection;

/** One in-flight request per directory. A picker and a session can share
 * it without either owning the other's lifetime. Never wait on the UI. */
final class ReflectorDirectory<T> {
    interface Parser<T>{T parse(InputStream input)throws IOException;}
    interface Open {HttpURLConnection open()throws IOException;}
    private static ThreadPoolExecutor pool(int limit){
        return new ThreadPoolExecutor(0,limit,15,TimeUnit.SECONDS,new SynchronousQueue<>(),job->{
            Thread t=new Thread(job,"Relay directory");t.setDaemon(true);return t;
        });
    }
    // Allow one replacement per directory even when old TLS reads ignore
    // interrupts. Never create an unbounded backlog of obsolete work.
    private static final Executor downloads=pool(6),cleanup=pool(3);
    private final Open open;
    private final Parser<T> parser;
    private final String failure;
    private final long timeout,lifetime;
    private T entries;
    private String etag;
    private long expires;
    private Flight current;

    ReflectorDirectory(String url,String failure,Parser<T> parser){
        this(()->(HttpsURLConnection)new URL(url).openConnection(),failure,parser,12000);
    }
    ReflectorDirectory(Open open,String failure,Parser<T> parser,long timeout){
        this(open,failure,parser,timeout,3600000);
    }
    ReflectorDirectory(Open open,String failure,Parser<T> parser,long timeout,long lifetime){
        this.open=open;this.failure=failure;this.parser=parser;this.timeout=timeout;this.lifetime=lifetime;
    }
    // Accept a single bounded ASCII entity tag. Never echo arbitrary response
    // text into a request header. Unusable tags fall back to a full download.
    private static String tag(String value){
        if(value==null||value.length()>256)return null;
        int start=value.startsWith("W/")?2:0,end=value.length()-1;
        if(end<=start||value.charAt(start)!='"'||value.charAt(end)!='"')return null;
        for(int i=start+1;i<end;i++){
            char c=value.charAt(i);
            if(c<33||c>126||c=='"')return null;
        }
        return value;
    }
    private final class Flight {
        // Snapshot under the directory lock. A cancelled worker cannot update
        // the validator independently of the parsed list that it describes.
        final T previous=entries;
        final String validator=previous==null?null:etag;
        String receivedTag;
        final long deadline=Master.now()+timeout;
        final List<BooleanSupplier> users=new ArrayList<>();
        final FutureTask<T> result=new FutureTask<>(this::fetch);
        volatile HttpURLConnection connection;
        T fetch()throws IOException{
            HttpURLConnection c=open.open();
            connection=c;
            try{
                if(result.isCancelled())throw new InterruptedIOException();
                c.setInstanceFollowRedirects(false);
                c.setUseCaches(false);
                c.setConnectTimeout(5000);c.setReadTimeout(7000);
                if(validator!=null)c.setRequestProperty("If-None-Match",validator);
                int status=c.getResponseCode();
                if(result.isCancelled())throw new InterruptedIOException();
                if(status==HttpURLConnection.HTTP_NOT_MODIFIED){
                    if(validator==null)throw new IOException(failure);
                    receivedTag=validator;
                    return previous;
                }
                if(status!=HttpURLConnection.HTTP_OK)throw new IOException(failure);
                receivedTag=tag(c.getHeaderField("ETag"));
                // A trickle of bytes can keep a socket read timeout alive.
                // Stop consuming the body even if disconnect did not unblock it.
                try(InputStream in=new FilterInputStream(c.getInputStream()){
                    private void checkRead()throws IOException{
                        if(result.isCancelled()||Master.now()>=deadline)throw new InterruptedIOException();
                    }
                    public int read()throws IOException{checkRead();return super.read();}
                    public int read(byte[] b,int off,int n)throws IOException{
                        checkRead();return super.read(b,off,n);
                    }
                }){return parser.parse(in);}
            }finally{connection=null;c.disconnect();}
        }
        void stop(){
            if(!result.cancel(true))return;
            HttpURLConnection c=connection;
            if(c!=null)try{
                cleanup.execute(()->{try{c.disconnect();}catch(RuntimeException ignored){}});
            }catch(RejectedExecutionException busy){/* Worker still closes its connection. */}
        }
        boolean needed(){
            for(BooleanSupplier user:users)if(user.getAsBoolean())return true;
            return false;
        }
    }
    private static void check(BooleanSupplier running)throws InterruptedIOException{
        if(Thread.currentThread().isInterrupted()||!running.getAsBoolean())throw new InterruptedIOException();
    }
    T get(BooleanSupplier running)throws IOException{
        final Flight request;
        synchronized(this){
            check(running);
            if(entries!=null&&Master.now()<expires)return entries;
            if(current!=null&&(Master.now()>=current.deadline||!current.needed())){
                current.stop();current=null;
            }
            if(current==null){
                Flight next=new Flight();
                try{downloads.execute(next.result);}
                catch(RejectedExecutionException busy){throw new IOException(failure);}
                current=next;
            }
            request=current;
            request.users.add(running);
        }
        try{
            while(true){
                check(running);
                long left=request.deadline-Master.now();
                if(left<=0)throw new IOException(failure);
                try{
                    T value=request.result.get(Math.min(left,100),TimeUnit.MILLISECONDS);
                    synchronized(this){
                        check(running);
                        if(Master.now()>=request.deadline)throw new IOException(failure);
                        if(current==request){
                            entries=value;etag=request.receivedTag;expires=Master.now()+lifetime;current=null;
                        }else if(entries!=value)throw new IOException(failure);
                        return value;
                    }
                }catch(TimeoutException waiting){}
            }
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();throw new InterruptedIOException();
        }catch(ExecutionException|CancellationException unavailable){
            check(running);throw new IOException(failure);
        }finally{
            synchronized(this){
                request.users.remove(running);
                if(current==request&&request.users.isEmpty()){
                    current=null;request.stop();
                }
            }
        }
    }
}
