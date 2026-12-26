package local.relay.voice;

import android.content.*;
import android.net.*;
import android.os.SystemClock;
import android.util.Base64;
import android.util.JsonWriter;
import org.json.JSONObject;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** ASL HTTP registration for an assigned, dedicated outbound node. */
final class NodeRegistry implements NodeLease.Registry {
    private static final String SERVER="https://register.allstarlink.org/";
    static final String ALIAS="relay.asl.node.v1";
    private final Context context;
    private final String record,source;
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("aslNodes",0);}
    static String record(Context c,String call){return prefs(c).getString("node."+call,"");}
    static String number(String record){
        int split=record.indexOf(':');
        if(split<4||split>7)return "";
        String n=record.substring(0,split);
        return n.matches("[1-9][0-9]{3,6}")?n:"";
    }
    public String number(){return source;}
    NodeRegistry(Context c,String record){
        context=c.getApplicationContext();this.record=record;source=number(record);
        if(source.isEmpty())throw new IllegalArgumentException("Check node login");
    }
    static void save(Context c,String call,String n,String password)throws Exception{
        if(!n.matches("[1-9][0-9]{3,6}")||password.isEmpty()||password.length()>128)throw new IOException();
        byte[] plain=password.getBytes(StandardCharsets.UTF_8);
        try{
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,Login.loadKey(ALIAS,true));
            cipher.updateAAD((call+":"+n).getBytes(StandardCharsets.US_ASCII));
            if(cipher.getIV().length!=12)throw new IOException();
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            out.write(cipher.getIV());out.write(cipher.doFinal(plain));
            String sealed=n+":"+Base64.encodeToString(out.toByteArray(),Base64.NO_WRAP);
            if(!prefs(c).edit().putString("node."+call,sealed).commit())throw new IOException();
        }finally{Arrays.fill(plain,(byte)0);}
    }
    byte[] request(String call)throws IOException{
        if(!record.equals(record(context,call)))throw new IOException("AllStarLink node login changed");
        byte[] plain=null;
        try{
            byte[] blob=Base64.decode(record.substring(source.length()+1),Base64.NO_WRAP);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,Login.loadKey(ALIAS,false),new GCMParameterSpec(128,blob,0,12));
            cipher.updateAAD((call+":"+source).getBytes(StandardCharsets.US_ASCII));
            plain=cipher.doFinal(blob,12,blob.length-12);
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            try(JsonWriter w=new JsonWriter(new OutputStreamWriter(bytes,StandardCharsets.UTF_8))){
                w.beginObject().name("port").value(4569).name("data").beginObject().name("nodes").beginObject()
                    .name(source).beginObject().name("node").value(source).name("passwd").value(new String(plain,StandardCharsets.UTF_8))
                    .name("remote").value(0).endObject().endObject().endObject().endObject();
            }
            return bytes.toByteArray();
        }catch(Exception e){throw new IOException("AllStarLink node login unreadable");}
        finally{if(plain!=null)Arrays.fill(plain,(byte)0);}
    }
    private static int parse(String reply,String source)throws IOException{
        try{
            JSONObject json=new JSONObject(reply);
            // Never search a serialized object for another node's confirmation.
            Object status=json.opt("data");
            if(status instanceof JSONObject)status=((JSONObject)status).opt(source);
            if(!(status instanceof String))throw new IOException("AllStarLink registration reply invalid");
            String data=((String)status).toLowerCase(java.util.Locale.ROOT);
            if(!data.contains("successfully registered")||data.contains("unsuccessfully")||
                data.contains("not successfully")||data.contains("failed")||data.contains("denied"))
                throw new IOException("AllStarLink registration declined • check node password");
            InetAddress publicIp=InetAddresses.parseNumericAddress(json.getString("ipaddr"));
            if(!AslRoute.usable(publicIp))throw new IOException("AllStarLink needs an IPv4 registration");
            int seconds=json.optInt("refresh",60);
            return seconds<=0?60:Math.min(seconds,60);
        }catch(IOException e){throw e;}
        catch(Exception e){throw new IOException("AllStarLink registration reply invalid");}
    }
    static final AslBackoff pause=new AslBackoff("AllStarLink registration rate limited");
    int exchange(HttpsURLConnection conn,byte[] body)throws IOException{
        return exchange(conn,body,source,()->true);
    }
    static int exchange(HttpsURLConnection conn,byte[] body,String source,BooleanSupplier running)throws IOException{
        return exchange(conn,body,source,running,SystemClock::elapsedRealtime);
    }
    static int exchange(HttpsURLConnection conn,byte[] body,String source,BooleanSupplier running,java.util.function.LongSupplier elapsed)throws IOException{
        return exchange(conn,body,source,running,elapsed,()->{});
    }
    static int exchange(HttpsURLConnection conn,byte[] body,String source,BooleanSupplier running,
                        java.util.function.LongSupplier elapsed,AslPortal.BeforeWrite guard)throws IOException{
        AslPortal.Post post=null;int refresh;
        try{
            conn.setInstanceFollowRedirects(false);conn.setUseCaches(false);
            post=new AslPortal.Post(conn,elapsed,running);
            conn.setRequestMethod("POST");conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type","application/json");conn.setFixedLengthStreamingMode(body.length);
            int status=post.send(conn,body,guard);
            pause.response(status,conn.getHeaderField("Retry-After"),SystemClock.elapsedRealtime(),System.currentTimeMillis());
            if(AslBackoff.temporary(status))
                throw new IOException("AllStarLink registration service unavailable");
            // Only a definitive refusal should suppress an already queued replacement.
            if(status==401||status==403)throw new IOException("AllStarLink registration refused");
            if(status!=200)throw new IOException("AllStarLink registration unavailable");
            refresh=parse(post.reply(conn,8192,"AllStarLink registration reply too large"),source);
        }finally{
            Arrays.fill(body,(byte)0);
            if(post==null)AslPortal.disconnect(conn);else post.finish(conn);
        }
        post.check();return refresh;
    }
    // Registry instances belong to one dial. Only its initial registration
    // uses the DNS snapshot. Later renewals check their own current path.
    private AslDns discovery;
    public InetSocketAddress resolve(String n,BooleanSupplier active)throws IOException{
        return resolve(n,active,new AslRoute.History());
    }
    public InetSocketAddress resolve(String n,BooleanSupplier active,AslRoute.History history)throws IOException{
        pause.check(SystemClock.elapsedRealtime());
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        AslDns attempt=AslDns.begin(cm,active);
        InetSocketAddress target=attempt.resolve(n,active,history);
        discovery=attempt;
        return target;
    }
    // Android can keep the same Network through DHCP renumbering or
    // a router change. Only reuse a node registration on a witnessed path.
    static final class RegistrationPath {
        private final String name;
        private final Set<InetAddress> addresses=new HashSet<>(),routers=new HashSet<>();
        RegistrationPath(String name){this.name=name;}
        void add(InetAddress ip,boolean gateway){
            // DNS and HTTPS can use a link-local IPv6 gateway even for
            // IPv4 nodes. Ignore rotating local IPv6 privacy addresses.
            if(gateway&&ip instanceof Inet6Address&&!ip.isLoopbackAddress()&&!ip.isMulticastAddress())
                routers.add(ip);
            if(ip instanceof Inet4Address&&!ip.isAnyLocalAddress()&&!ip.isLoopbackAddress()&&!ip.isLinkLocalAddress())
                (gateway?routers:addresses).add(ip);
        }
        static RegistrationPath read(ConnectivityManager cm,Network network){
            LinkProperties links;
            try{links=cm.getLinkProperties(network);}
            catch(RuntimeException unavailable){links=null;}
            RegistrationPath path=new RegistrationPath(links==null?null:links.getInterfaceName());
            if(links!=null){
                for(LinkAddress link:links.getLinkAddresses())path.add(link.getAddress(),false);
                for(RouteInfo route:links.getRoutes())if(route.isDefaultRoute())path.add(route.getGateway(),true);
            }
            return path;
        }
        // Compare by value across callbacks, independent of route order.
        // Copy the sets so later updates cannot change an earlier snapshot.
        Object dialKey(Network network){
            return java.util.Collections.unmodifiableList(Arrays.asList(network,name,
                new HashSet<>(addresses),new HashSet<>(routers)));
        }
        boolean compatible(RegistrationPath next){
            // Missing link metadata is inconclusive. Network identity is
            // still checked, but missing addresses cannot authorize reuse.
            if(next==null)return false;
            if(name==null||next.name==null)return true;
            return name.equals(next.name)&&routers.equals(next.routers)&&addresses.equals(next.addresses);
        }
        boolean matches(RegistrationPath next){
            return next!=null&&!addresses.isEmpty()&&addresses.equals(next.addresses)&&
                routers.equals(next.routers)&&java.util.Objects.equals(name,next.name);
        }
        boolean confirm(RegistrationPath next)throws IOException{
            // Missing link details alone must not break a successful
            // registration. Allow this call but disable cache reuse.
            if(addresses.isEmpty()||next.addresses.isEmpty())return false;
            if(!matches(next))throw new IOException("AllStarLink network unavailable");
            return true;
        }
    }
    static void verifyRegistration(RegistrationPath original,java.util.function.Supplier<RegistrationPath> current,
                                   AslDns route,BooleanSupplier active,BooleanSupplier unchanged)throws IOException{
        original.confirm(AslDns.snapshot(current,active));
        AslPortal.verifyLogin(route,active,unchanged,"AllStarLink node login changed");
    }
    private static RegistrationPath registeredPath;
    private static String previous;
    private static Network registeredOn;
    private static long refreshAt;
    public long elapsedMillis(){return SystemClock.elapsedRealtime();}
    // A new POST can supersede a still-running registration. Serialize
    // cache access and requests, but let a retired dial leave the queue.
    private static final Semaphore registrations=new Semaphore(1,true);
    interface Registration {int run()throws IOException;}
    static int serialized(BooleanSupplier active,Registration registration)throws IOException{
        return serialized(active,registration,SystemClock::elapsedRealtime);
    }
    static int serialized(BooleanSupplier active,Registration registration,java.util.function.LongSupplier elapsed)throws IOException{
        // A stalled binder or transport cleanup must not block the next dial indefinitely.
        long deadline=elapsed.getAsLong()+15_000;
        try{
            do{
                AslResolver.check(active);
                if(elapsed.getAsLong()>=deadline)throw new SocketTimeoutException();
            }while(!registrations.tryAcquire(100,TimeUnit.MILLISECONDS));
        }catch(InterruptedException stopped){
            Thread.currentThread().interrupt();
            throw new IOException("AllStarLink cancelled",stopped);
        }
        try{
            AslResolver.check(active);
            if(elapsed.getAsLong()>=deadline)throw new SocketTimeoutException();
            return registration.run();
        }finally{registrations.release();}
    }
    public int register(String call,BooleanSupplier active)throws IOException{
        return serialized(active,()->{
            if(!record.equals(record(context,call)))throw new IOException("AllStarLink node login changed");
            ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
            AslDns attempt=discovery;
            discovery=null;
            // A renewal needs the same before/after path checks as a first dial.
            AslDns route=attempt!=null?attempt:AslDns.begin(cm,active);
            if(attempt!=null)route.checkPath(active);
            Network network=route.network;
            RegistrationPath path=AslDns.snapshot(()->RegistrationPath.read(cm,network),active);
            long now=SystemClock.elapsedRealtime();
            if(record.equals(previous)&&network.equals(registeredOn)&&now+30000<refreshAt&&path.matches(registeredPath)){
                route.checkPath(active);
                return (int)((refreshAt-now)/1000);
            }
            pause.check(now);
            byte[] body=request(call);
            try{
                if(!active.getAsBoolean())throw new IOException("AllStarLink cancelled");
                route.checkPath(active);
                // A new POST may supersede the previous registration even
                // if its reply is lost or delivered on a displaced path.
                registeredPath=null;
                int seconds=exchange((HttpsURLConnection)network.openConnection(new URL(SERVER)),body,source,active,
                    SystemClock::elapsedRealtime,()->verifyRegistration(path,()->RegistrationPath.read(cm,network),
                        route,active,()->record.equals(record(context,call))));
                RegistrationPath after=AslDns.snapshot(()->RegistrationPath.read(cm,network),active);
                route.checkPath(active);
                if(!record.equals(record(context,call)))throw new IOException("AllStarLink node login changed");
                AslResolver.check(active);
                if(path.confirm(after)){
                    previous=record;registeredOn=network;registeredPath=path;
                    refreshAt=SystemClock.elapsedRealtime()+seconds*1000L;
                }
                return seconds;
            }finally{Arrays.fill(body,(byte)0);}
        });
    }
}
