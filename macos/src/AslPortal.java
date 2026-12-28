package local.relay.voice;

import com.google.gson.stream.*;import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

/** ASL002. Only the fixed HTTPS portal receives the installation ID and portal password. */
final class AslPortal implements AslRoute.Access {
    private static final String URL_AUTH="https://api.allstarlink.org/v1/appauth/request";
    private final byte[] password;
    private final MacPath.Dial path;
    AslPortal(byte[] secret,MacPath.Dial path){password=secret.clone();this.path=path;}
    byte[] request(String station)throws IOException{
        var prefs=java.util.prefs.Preferences.userNodeForPackage(AslPortal.class);
        String client=prefs.get("install","");
        if(client.isEmpty()){client=UUID.randomUUID().toString();prefs.put("install",client);}
        var out=new ByteArrayOutputStream();
        try(JsonWriter json=new JsonWriter(new OutputStreamWriter(out,StandardCharsets.UTF_8))){
            json.beginObject().name("username").value(station).name("password").value(new String(password,StandardCharsets.UTF_8))
                .name("client-id").value(client).endObject();
        }finally{Arrays.fill(password,(byte)0);}
        return out.toByteArray();
    }
    private static byte[] parse(String reply)throws IOException{
        Boolean status=null;
        byte[] token=null;
        Set<String> fields=new HashSet<>();
        try(JsonReader json=new JsonReader(new StringReader(reply))){
            json.setLenient(false);json.beginObject();
            while(json.hasNext()){
                String field=json.nextName();
                if(!fields.add(field))throw new IOException();
                if(field.equals("status")&&json.peek()==JsonToken.BOOLEAN)status=json.nextBoolean();
                else if(field.equals("auth-token")&&json.peek()==JsonToken.STRING)
                    token=json.nextString().getBytes(StandardCharsets.US_ASCII);
                else json.skipValue();
            }
            json.endObject();
            if(json.peek()!=JsonToken.END_DOCUMENT)throw new IOException();
        }catch(Exception e){throw new IOException("AllStarLink reply invalid");}
        if(Boolean.FALSE.equals(status))throw new IOException("AllStarLink declined login • check account");
        if(status==null||!AslRoute.validToken(token))throw new IOException("AllStarLink reply invalid");
        return token;
    }
    // Shared by the service and UI. A network handoff may arrive 900 ms
    // after a successful login. Wait for local spacing, never for a 429.
    static final class Window {
        private long next;
        final AslBackoff pause=new AslBackoff("AllStarLink rate limit • wait before retrying");
        synchronized long reserve(long now,long deadline)throws IOException{
            pause.check(now);
            if(next>deadline)
                throw new IOException("AllStarLink rate limit • wait before retrying");
            if(now<next)return next-now;
            next=now+1100;
            return 0;
        }
        void await(BooleanSupplier running)throws IOException{
            long deadline=Master.now()+1100;
            while(true){
                AslResolver.check(running);
                long delay=reserve(Master.now(),deadline);
                if(delay==0)return;
                try{Thread.sleep(Math.min(100,delay));}
                catch(InterruptedException stop){
                    Thread.currentThread().interrupt();
                    throw new IOException("AllStarLink cancelled");
                }
            }
        }
    }
    private static final Window requests=new Window();
    static String waitNotice(String reason,long now){
        if("AllStarLink registration rate limited".equals(reason))
            return notice("Node registration",NodeRegistry.pause.remainingSeconds(now));
        if("AllStarLink rate limit • wait before retrying".equals(reason))
            return notice("WT portal",requests.pause.remainingSeconds(now));
        return reason;
    }
    private static String notice(String service,long seconds){
        return service+(seconds==0?" busy · Try again":" · Retry in "+seconds+" s");
    }
    // HttpsURLConnection.disconnect can wait on the response stream's read
    // lock. Keep a handle to this request's socket so cancellation can close
    // it first. Delegate TLS, certificate and hostname checks unchanged.
    static final class LoginSockets extends SSLSocketFactory {
        private final SSLSocketFactory delegate;
        private volatile Socket socket;
        private volatile boolean stopped;
        LoginSockets(SSLSocketFactory delegate){this.delegate=delegate;}
        private Socket track(Socket next)throws IOException{
            socket=next;
            if(stopped){next.close();throw new SocketException("Login closed");}
            return next;
        }
        void cancel(){
            stopped=true;
            var active=socket;
            if(active!=null)try{active.close();}catch(IOException ignored){}
        }
        public String[] getDefaultCipherSuites(){return delegate.getDefaultCipherSuites();}
        public String[] getSupportedCipherSuites(){return delegate.getSupportedCipherSuites();}
        public Socket createSocket()throws IOException{return track(delegate.createSocket());}
        public Socket createSocket(Socket s,String h,int p,boolean close)throws IOException{return track(delegate.createSocket(s,h,p,close));}
        public Socket createSocket(String h,int p)throws IOException{return track(delegate.createSocket(h,p));}
        public Socket createSocket(InetAddress h,int p)throws IOException{return track(delegate.createSocket(h,p));}
        public Socket createSocket(String h,int p,InetAddress l,int lp)throws IOException{return track(delegate.createSocket(h,p,l,lp));}
        public Socket createSocket(InetAddress h,int p,InetAddress l,int lp)throws IOException{return track(delegate.createSocket(h,p,l,lp));}
    }
    // Socket timeouts apply to individual operations. Count sleep and
    // fragmented replies against one budget per phase on both login paths.
    static final class Post {
        private static final int SETUP=6000,REPLY=7000;
        private final LongSupplier elapsed;
        private volatile long deadline;
        private enum End { FINISHED, CANCELLED, TIMEOUT }
        private final java.util.concurrent.atomic.AtomicReference<End> end=new java.util.concurrent.atomic.AtomicReference<>();
        private Thread monitor;
        private LoginSockets sockets;
        private BooleanSupplier running;
        private MacPath.Dial path;
        private volatile boolean cleanupFailed;
        Post(LongSupplier elapsed){this.elapsed=elapsed;}
        private long check()throws IOException{
            long now=elapsed.getAsLong();
            AslResolver.check(running);
            End state=end.get();
            if(state==End.CANCELLED)throw new IOException("AllStarLink cancelled");
            if(state==End.TIMEOUT||now>=deadline)throw new SocketTimeoutException();
            return now;
        }
        void finish()throws IOException{
            if(cleanupFailed)throw new EOFException();
            if(path!=null)path.check();
            check();
        }
        void disconnect(HttpsURLConnection connection){
            disconnect(connection,End.FINISHED);
        }
        private void disconnect(HttpsURLConnection connection,End reason){
            if(!end.compareAndSet(null,reason))return;
            if(monitor!=null&&monitor!=Thread.currentThread())monitor.interrupt();
            if(reason!=End.FINISHED)sockets.cancel();
            try{connection.disconnect();}
            catch(RuntimeException e){cleanupFailed=true;}
        }
        // A socket read timeout applies to one read. It cannot notice a
        // cancelled login during a blocked write or a trickling response.
        private void watch(HttpsURLConnection connection){
            Thread owner=Thread.currentThread();
            monitor=Thread.ofVirtual().name("Conduit AllStarLink login").unstarted(()->{
                try{
                    while(end.get()==null){
                        Thread.sleep(100);
                        if(end.get()!=null)return;
                        boolean cancelled=owner.isInterrupted()||!running.getAsBoolean();
                        if(cancelled||elapsed.getAsLong()>=deadline){
                            disconnect(connection,cancelled?End.CANCELLED:End.TIMEOUT);
                            return;
                        }
                    }
                }catch(InterruptedException finished){/* The request closed normally. */}
            });
            monitor.start();
        }
        void write(HttpsURLConnection connection,byte[] body,BooleanSupplier running,MacPath.Dial path)throws IOException{
            this.running=running;this.path=path;
            sockets=new LoginSockets(connection.getSSLSocketFactory());
            connection.setSSLSocketFactory(sockets);
            connection.setConnectTimeout(SETUP);
            connection.setReadTimeout(REPLY);
            AslResolver.check(running);
            if(path!=null)path.check();
            AslResolver.check(running);
            deadline=elapsed.getAsLong()+SETUP;
            watch(connection);
            try(OutputStream stream=connection.getOutputStream()){
                AslResolver.check(running);
                if(path!=null)path.check();
                deadline=check()+REPLY;
                stream.write(body);
            }
            check();
        }
        // Inspect HTTP refusal and Retry-After before accepting a success body.
        String reply(HttpsURLConnection connection,int limit,String tooLarge)throws IOException{
            check();
            String encoding=connection.getContentEncoding();
            long expected=(encoding==null||"identity".equalsIgnoreCase(encoding))
                &&connection.getHeaderField("Transfer-Encoding")==null?connection.getContentLengthLong():-1;
            if(expected>limit)throw new IOException(tooLarge);
            var out=new ByteArrayOutputStream();
            InputStream in=connection.getInputStream();
            try{
                byte[] chunk=new byte[512];
                while(true){
                    check();
                    int n=in.read(chunk);
                    if(n<0&&expected<0)break;
                    if(n<=0||expected>=0&&out.size()+n>expected)throw new EOFException();
                    if(out.size()+n>limit)throw new IOException(tooLarge);
                    out.write(chunk,0,n);
                    if(out.size()==expected)break;
                }
            }finally{
                try{in.close();}
                catch(IOException|RuntimeException failure){cleanupFailed=true;}
            }
            // Parse the complete refusal before finish() rechecks ownership.
            return out.toString(StandardCharsets.UTF_8);
        }
    }
    static byte[] exchange(HttpsURLConnection connection,byte[] body)throws IOException{
        return exchange(connection,body,()->true);
    }
    static byte[] exchange(HttpsURLConnection connection,byte[] body,BooleanSupplier running)throws IOException{
        return exchange(connection,body,running,Master::now);
    }
    static byte[] exchange(HttpsURLConnection connection,byte[] body,BooleanSupplier running,LongSupplier elapsed)throws IOException{
        return exchange(connection,body,running,elapsed,null);
    }
    static byte[] exchange(HttpsURLConnection connection,byte[] body,BooleanSupplier running,LongSupplier elapsed,MacPath.Dial path)throws IOException{
        Post post=new Post(elapsed);
        byte[] token;
        try{
            connection.setInstanceFollowRedirects(false);connection.setUseCaches(false);
            connection.setRequestMethod("POST");connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type","application/json; charset=utf-8");
            connection.setRequestProperty("Accept","application/json");
            connection.setFixedLengthStreamingMode(body.length);
            post.write(connection,body,running,path);
            int status=connection.getResponseCode();
            requests.pause.response(status,connection.getHeaderField("Retry-After"),Master.now(),System.currentTimeMillis());
            // The WT password has already been posted. A transient HTTP
            // refusal must not schedule another login on a recovering route.
            if(AslBackoff.temporary(status))
                throw new IOException("AllStarLink portal busy • reconnect manually");
            if(status==401||status==403)throw new IOException("AllStarLink declined login • check account");
            if(status!=200)throw new IOException("AllStarLink portal unavailable");
            token=parse(post.reply(connection,4096,"AllStarLink reply too large"));
        }finally{Arrays.fill(body,(byte)0);post.disconnect(connection);}
        try{post.finish();return token;}
        catch(IOException|RuntimeException stopped){Arrays.fill(token,(byte)0);throw stopped;}
    }
    public AslRoute open(String station,String node,BooleanSupplier running)throws IOException{
        return open(station,node,running,new AslRoute.History());
    }
    public AslRoute open(String station,String node,BooleanSupplier running,AslRoute.History history)throws IOException{
        requests.pause.check(Master.now());
        InetSocketAddress target=path.select(AslDirectory.resolve(node,running,history),history);
        if(!running.getAsBoolean())throw new IOException("AllStarLink address unavailable");
        byte[] body=request(station);
        try{
            if(!running.getAsBoolean())throw new IOException("AllStarLink cancelled");
            requests.await(running);
            AslResolver.check(running);
            byte[] token=exchange((HttpsURLConnection)new URL(URL_AUTH).openConnection(),body,running,MacPath::elapsed,path);
            if(!running.getAsBoolean()){Arrays.fill(token,(byte)0);throw new IOException("AllStarLink cancelled");}
            return new AslRoute(target.getAddress(),target.getPort(),token);
        }finally{Arrays.fill(body,(byte)0);}
    }
}
