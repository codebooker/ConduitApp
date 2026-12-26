package local.relay.voice;

import android.content.*;
import android.net.ConnectivityManager;
import android.os.SystemClock;
import android.util.Base64;
import android.util.JsonReader;
import android.util.JsonWriter;
import android.util.JsonToken;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;

/** ASL002. Only the fixed HTTPS portal receives the installation ID and portal password. */
final class AslPortal implements AslRoute.Access {
    private static final String URL_AUTH="https://api.allstarlink.org/v1/appauth/request";
    static final String ALIAS="relay.asl.portal.v1";
    private final ConnectivityManager connectivity;
    private final SharedPreferences store;
    private final String sealed;
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("aslPortal",0);}
    static String record(Context c,String station){return prefs(c).getString("login."+station,"");}
    AslPortal(Context c,String sealed){
        this.store=prefs(c);this.sealed=sealed;
        connectivity=c.getApplicationContext().getSystemService(ConnectivityManager.class);
    }
    static synchronized String client(SharedPreferences store)throws IOException{
        String id=store.getString("install","");
        if(id.isEmpty()){
            id=UUID.randomUUID().toString();
            if(!store.edit().putString("install",id).commit())throw new IOException("AllStarLink installation unavailable");
        }
        return id;
    }
    static void save(Context c,String station,String password)throws Exception{
        if(password.isEmpty()||password.codePointCount(0,password.length())>64)
            throw new IOException("Check portal password");
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,Login.loadKey(ALIAS,true));
        cipher.updateAAD(station.getBytes(StandardCharsets.US_ASCII));
        byte[] bytes=password.getBytes(StandardCharsets.UTF_8);
        try{
            if(cipher.getIV().length!=12)throw new IOException();
            ByteArrayOutputStream blob=new ByteArrayOutputStream();
            blob.write(cipher.getIV());blob.write(cipher.doFinal(bytes));
            client(prefs(c));
            if(!prefs(c).edit().putString("login."+station,Base64.encodeToString(blob.toByteArray(),Base64.NO_WRAP)).commit())
                throw new IOException();
        }finally{Arrays.fill(bytes,(byte)0);}
    }
    byte[] request(String station)throws IOException{
        if(sealed.isEmpty()||!sealed.equals(store.getString("login."+station,""))||!station.matches("[A-Z0-9]{1,64}"))
            throw new IOException("AllStarLink login changed");
        byte[] plain=null;
        try{
            byte[] blob=Base64.decode(sealed,Base64.NO_WRAP);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,Login.loadKey(ALIAS,false),new GCMParameterSpec(128,blob,0,12));
            cipher.updateAAD(station.getBytes(StandardCharsets.US_ASCII));
            plain=cipher.doFinal(blob,12,blob.length-12);
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            try(JsonWriter json=new JsonWriter(new OutputStreamWriter(out,StandardCharsets.UTF_8))){
                json.beginObject().name("username").value(station).name("password").value(new String(plain,StandardCharsets.UTF_8))
                    .name("client-id").value(client(store)).endObject();
            }
            return out.toByteArray();
        }catch(Exception e){throw new IOException("AllStarLink login unreadable");}
        finally{if(plain!=null)Arrays.fill(plain,(byte)0);}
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
            long deadline=SystemClock.elapsedRealtime()+1100;
            while(true){
                AslResolver.check(running);
                long delay=reserve(SystemClock.elapsedRealtime(),deadline);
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
        if("AllStarLink directory rate limited".equals(reason))
            return notice("AllStarLink directory",AslDirectory.pause.remainingSeconds(now));
        if("AllStarLink rate limit • wait before retrying".equals(reason))
            return notice("WT portal",requests.pause.remainingSeconds(now));
        return reason;
    }
    private static String notice(String service,long seconds){
        return service+(seconds==0?" busy · Try again":" · Retry in "+seconds+" s");
    }
    interface BeforeWrite {void verify()throws IOException;}
    static void verifyLogin(AslDns route,BooleanSupplier active,BooleanSupplier unchanged,String reason)throws IOException{
        route.checkPath(active);
        if(!unchanged.getAsBoolean())throw new IOException(reason);
    }
    // Socket timeouts apply to individual operations. Count sleep and
    // fragmented replies against one budget per phase on both login paths.
    static final class Post {
        private static final int SETUP=6000,REPLY=7000;
        private final LongSupplier elapsed;
        private volatile long deadline;
        private enum End { FINISHED, CANCELLED, TIMEOUT }
        private final CountDownLatch done=new CountDownLatch(1);
        private final AtomicReference<End> end=new AtomicReference<>();
        private void watch(HttpsURLConnection connection){
            // Android can stay inside a read long after the dial is retired.
            // Only monitor this POST. No timer remains between renewals.
            Thread owner=Thread.currentThread();
            Thread monitor=new Thread(()->{
                try{
                    while(!done.await(100,TimeUnit.MILLISECONDS)){
                        if(owner.isInterrupted()||!running.getAsBoolean()){
                            finish(connection,End.CANCELLED);
                            return;
                        }
                        if(elapsed.getAsLong()>=deadline){
                            finish(connection,End.TIMEOUT);
                            return;
                        }
                    }
                }catch(InterruptedException stop){Thread.currentThread().interrupt();}
                catch(RuntimeException lost){finish(connection,End.CANCELLED);}
            },"Relay ASL request");
            monitor.setDaemon(true);
            monitor.start();
        }
        private void finish(HttpsURLConnection connection,End reason){
            if(end.compareAndSet(null,reason)){
                done.countDown();
                disconnect(connection);
            }
        }
        void finish(HttpsURLConnection connection){finish(connection,End.FINISHED);}
        // Map transport errors raised by disconnect(). Keep complete HTTP
        // denials and application-level refusals outside this conversion.
        private void checkEnd()throws IOException{
            End reason=end.get();
            if(reason==End.CANCELLED)throw new IOException("AllStarLink cancelled");
            if(reason==End.TIMEOUT)throw new SocketTimeoutException();
        }
        private final BooleanSupplier running;
        Post(HttpsURLConnection connection,LongSupplier elapsed,BooleanSupplier running){
            this.running=running;
            this.elapsed=elapsed;
            connection.setConnectTimeout(SETUP);
            connection.setReadTimeout(REPLY);
        }
        long check()throws IOException{
            long now=elapsed.getAsLong();
            AslResolver.check(running);
            checkEnd();
            if(now>=deadline)throw new SocketTimeoutException();
            return now;
        }
        int send(HttpsURLConnection connection,byte[] body,BeforeWrite guard)throws IOException{
            try{
                write(connection,body,guard);
                return connection.getResponseCode();
            }catch(IOException failure){checkEnd();throw failure;}
        }
        private void write(HttpsURLConnection connection,byte[] body,BeforeWrite guard)throws IOException{
            AslResolver.check(running);
            deadline=elapsed.getAsLong()+SETUP;
            watch(connection);
            try(OutputStream stream=connection.getOutputStream()){
                // Opening the stream can span a network change or credential edit.
                // Include the final Binder lookup in the original setup budget.
                check();
                guard.verify();
                deadline=check()+REPLY;
                stream.write(body);
            }
            // A flush on close can outlive the caller or the reply budget.
            check();
        }
        // Inspect HTTP refusal and Retry-After before accepting a success body.
        String reply(HttpsURLConnection connection,int limit,String tooLarge)throws IOException{
            check();
            try{return read(connection,limit,tooLarge);}
            catch(IOException failure){checkEnd();throw failure;}
        }
        private String read(HttpsURLConnection connection,int limit,String tooLarge)throws IOException{
            // Only an unencoded, fixed-length body can finish before EOF.
            String encoding=connection.getContentEncoding();
            long expected=(encoding==null||"identity".equalsIgnoreCase(encoding))
                &&connection.getHeaderField("Transfer-Encoding")==null?connection.getContentLengthLong():-1;
            if(expected>limit)throw new IOException(tooLarge);
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            try(InputStream in=connection.getInputStream()){
                byte[] chunk=new byte[512];
                while(true){
                    check();
                    int n=in.read(chunk);
                    // A complete refusal is authoritative even if the route
                    // retires during the last read. Never parse a short body.
                    if(n<0&&expected<0)break;
                    if(n<=0||expected>=0&&out.size()+n>expected)throw new EOFException();
                    if(out.size()+n>limit)throw new IOException(tooLarge);
                    out.write(chunk,0,n);
                    if(out.size()==expected)break;
                }
            }
            // Both exchanges parse before their final post.check(). Only
            // a still-current route may return a token or refresh interval.
            return out.toString("UTF-8");
        }
    }
    static byte[] exchange(HttpsURLConnection connection,byte[] body)throws IOException{
        return exchange(connection,body,()->true);
    }
    static void disconnect(HttpsURLConnection connection){
        // A lost route during cleanup must not replace the HTTP outcome.
        try{connection.disconnect();}catch(RuntimeException ignored){}
    }
    static byte[] exchange(HttpsURLConnection connection,byte[] body,BooleanSupplier running)throws IOException{
        return exchange(connection,body,running,SystemClock::elapsedRealtime);
    }
    static byte[] exchange(HttpsURLConnection connection,byte[] body,BooleanSupplier running,LongSupplier elapsed)throws IOException{
        return exchange(connection,body,running,elapsed,()->{});
    }
    static byte[] exchange(HttpsURLConnection connection,byte[] body,BooleanSupplier running,LongSupplier elapsed,BeforeWrite guard)throws IOException{
        Post post=null;byte[] token;
        try{
            connection.setInstanceFollowRedirects(false);connection.setUseCaches(false);
            post=new Post(connection,elapsed,running);
            connection.setRequestMethod("POST");connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type","application/json; charset=utf-8");
            connection.setRequestProperty("Accept","application/json");
            connection.setFixedLengthStreamingMode(body.length);
            int status=post.send(connection,body,guard);
            requests.pause.response(status,connection.getHeaderField("Retry-After"),SystemClock.elapsedRealtime(),System.currentTimeMillis());
            // A completed HTTP refusal must not resubmit the WT password.
            if(AslBackoff.temporary(status))
                throw new IOException("AllStarLink portal busy • reconnect manually");
            if(status==401||status==403)throw new IOException("AllStarLink declined login • check account");
            if(status!=200)throw new IOException("AllStarLink portal unavailable");
            token=parse(post.reply(connection,4096,"AllStarLink reply too large"));
        }finally{
            Arrays.fill(body,(byte)0);
            if(post==null)disconnect(connection);else post.finish(connection);
        }
        try{post.check();return token;}
        catch(IOException|RuntimeException stopped){Arrays.fill(token,(byte)0);throw stopped;}
    }
    public AslRoute open(String station,String node,BooleanSupplier running)throws IOException{
        return open(station,node,running,new AslRoute.History());
    }
    public AslRoute open(String station,String node,BooleanSupplier running,AslRoute.History history)throws IOException{
        requests.pause.check(SystemClock.elapsedRealtime());
        AslDns attempt=AslDns.begin(connectivity,running);
        InetSocketAddress target=attempt.resolve(node,running,history);
        if(!running.getAsBoolean())throw new IOException("AllStarLink address unavailable");
        byte[] body=request(station);
        try{
            if(!running.getAsBoolean())throw new IOException("AllStarLink cancelled");
            attempt.checkPath(running);
            requests.await(running);
            AslResolver.check(running);
            if(!sealed.equals(store.getString("login."+station,"")))throw new IOException("AllStarLink login changed");
            attempt.checkPath(running);
            byte[] token=exchange((HttpsURLConnection)attempt.network.openConnection(new URL(URL_AUTH)),body,running,
                SystemClock::elapsedRealtime,()->verifyLogin(attempt,running,
                    ()->sealed.equals(store.getString("login."+station,"")),"AllStarLink login changed"));
            try{
                AslResolver.check(running);
                attempt.checkPath(running);
                if(!sealed.equals(store.getString("login."+station,"")))throw new IOException("AllStarLink login changed");
                return new AslRoute(target.getAddress(),target.getPort(),token);
            }catch(IOException|RuntimeException stopped){Arrays.fill(token,(byte)0);throw stopped;}
        }finally{Arrays.fill(body,(byte)0);}
    }
}
