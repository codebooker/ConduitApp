package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import javax.naming.directory.InitialDirContext;
import javax.net.ssl.HttpsURLConnection;
import com.google.gson.*;

final class AslDirectory implements AslResolver.Records {
    interface Lookup {List<String> query(String host,String type,BooleanSupplier running)throws IOException;}
    private final Lookup dns;
    AslDirectory(){this(AslDirectory::query);}
    AslDirectory(Lookup dns){this.dns=dns;}
    static InetSocketAddress resolve(String node,BooleanSupplier running,AslRoute.History history)throws IOException{
        return AslResolver.resolve(node,running,new AslDirectory(),history);
    }
    // A new DNS context per query bypasses the JVM's negative InetAddress cache.
    static List<String> query(String host,String type,BooleanSupplier running)throws IOException{
        AslResolver.check(running);
        var result=new java.util.concurrent.CompletableFuture<List<String>>();
        var worker=Thread.ofVirtual().start(()->{
            var env=new Hashtable<String,String>();
            env.put("java.naming.factory.initial","com.sun.jndi.dns.DnsContextFactory");
            env.put("com.sun.jndi.dns.timeout.initial","1500");
            env.put("com.sun.jndi.dns.timeout.retries","1");
            try{
                var dns=new InitialDirContext(env);
                try{
                    var records=dns.getAttributes(host+".",new String[]{type}).get(type);
                    var values=new ArrayList<String>();
                    if(records!=null)for(int i=0;i<records.size();i++)values.add(records.get(i).toString());
                    result.complete(values);
                }finally{dns.close();}
            }catch(javax.naming.NameNotFoundException absent){result.complete(List.of());}
            catch(Exception unavailable){result.complete(null);}
        });
        try{return AslResolver.await(result,running,2200);}
        finally{worker.interrupt();}
    }
    static Map<Integer,Integer> ports(String node,List<String> records)throws IOException{
        if(records==null)return null;
        var ports=new LinkedHashMap<Integer,Integer>();
        for(String line:records){
            String[] r=line.trim().split("\\s+");
            if(r.length!=4||!r[3].equalsIgnoreCase(AslRoute.name(node)+"."))
                throw new IOException("Unexpected AllStarLink service target");
            try{
                int rank=Integer.parseInt(r[0]),weight=Integer.parseInt(r[1]),port=Integer.parseInt(r[2]);
                if(rank<0||rank>65535||weight<0||weight>65535||port<1||port>65535)throw new NumberFormatException();
                ports.merge(port,rank,Math::min);
            }catch(NumberFormatException bad){throw new IOException("Invalid AllStarLink service record");}
        }
        return ports;
    }
    public Map<Integer,Integer> priorities(String node,boolean fresh,BooleanSupplier running)throws IOException{
        return ports(node,dns.query(AslRoute.query(node),"SRV",running));
    }
    public List<InetAddress> addresses(String host,boolean fresh,BooleanSupplier running)throws IOException{
        var records=dns.query(host,"A",running);
        var ips=new ArrayList<InetAddress>();
        if(records!=null)for(String value:records){
            if(!value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))throw new IOException("Invalid node address");
            ips.add(InetAddress.getByName(value));
        }
        return ips;
    }
    public InetSocketAddress directory(String node,InetAddress[] addresses,boolean fresh,BooleanSupplier running)throws IOException{
        AslResolver.check(running);
        var c=(HttpsURLConnection)new URL("https://stats.allstarlink.org/api/stats/"+node).openConnection();
        c.setUseCaches(false);c.setInstanceFollowRedirects(false);c.setReadTimeout(5000);c.setConnectTimeout(5000);
        try(var in=c.getInputStream()){
            byte[] bytes=in.readNBytes(65537);
            if(bytes.length>65536)throw new IOException("Oversized node record");
            JsonObject response=JsonParser.parseString(new String(bytes,java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject info=response.getAsJsonObject("node");
            if(node.equals(response.getAsJsonObject("stats").get("node").getAsString())&&
                "Active".equals(info.get("Status").getAsString())&&new JsonPrimitive(false).equals(info.get("node_remotebase"))){
                for(var ip:addresses)if(AslRoute.usable(ip)&&ip.getHostAddress().equals(info.get("ipaddr").getAsString())){
                    int p=info.get("port").getAsInt();
                    if(p>0&&p<=65535)return new InetSocketAddress(ip,p);
                }
            }
        }catch(RuntimeException ex){throw new IOException("Invalid AllStarLink directory entry");}
        finally{c.disconnect();}
        throw new AslResolver.AddressMismatch();
    }
}

final class NodeRegistry implements NodeLease.Registry {
    final String source;
    final byte[] password;
    static final AslBackoff pause=new AslBackoff("AllStarLink registration rate limited");
    private static final java.util.concurrent.locks.ReentrantLock registration=new java.util.concurrent.locks.ReentrantLock(true);
    private final MacPath.Dial path;
    NodeRegistry(String source,byte[] password,MacPath.Dial path){
        this.source=source;this.password=password.clone();this.path=path;
    }
    public String number(){return source;}
    public InetSocketAddress resolve(String node,BooleanSupplier running)throws IOException{
        return resolve(node,running,new AslRoute.History());
    }
    public InetSocketAddress resolve(String node,BooleanSupplier running,AslRoute.History history)throws IOException{
        return path.select(AslDirectory.resolve(node,running,history),history);
    }
    static void reserve(BooleanSupplier active)throws IOException{
        long deadline=MacPath.elapsed()+15_000;
        try{
            while(true){
                AslResolver.check(active);
                if(MacPath.elapsed()>=deadline)throw new SocketTimeoutException("Previous node registration still closing");
                if(registration.tryLock(100,java.util.concurrent.TimeUnit.MILLISECONDS))return;
            }
        }catch(InterruptedException stopped){
            Thread.currentThread().interrupt();
            throw new IOException("AllStarLink cancelled");
        }
    }
    static void release(){registration.unlock();}
    public int register(String station,BooleanSupplier active)throws IOException{
        reserve(active);
        try{
            pause.check(Master.now());
            AslResolver.check(active);
            var data=Map.of("port",4569,"data",Map.of("nodes",Map.of(source,Map.of("node",source,"passwd",new String(password,java.nio.charset.StandardCharsets.UTF_8),"remote",0))));
            var c=(HttpsURLConnection)new URL("https://register.allstarlink.org/").openConnection();
            byte[] body=new Gson().toJson(data).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return exchange(c,body,source,active,MacPath::elapsed,path);
        }finally{release();}
    }
    static int exchange(HttpsURLConnection c,byte[] body,String source,BooleanSupplier active,
                        java.util.function.LongSupplier elapsed,MacPath.Dial path)throws IOException{
        var post=new AslPortal.Post(elapsed);
        int delay;
        try{
            c.setInstanceFollowRedirects(false);c.setUseCaches(false);
            c.setRequestMethod("POST");c.setDoOutput(true);
            c.setRequestProperty("Content-Type","application/json");c.setFixedLengthStreamingMode(body.length);
            post.write(c,body,active,path);
            int code=c.getResponseCode();
            pause.response(code,c.getHeaderField("Retry-After"),Master.now(),System.currentTimeMillis());
            checkStatus(code);
            delay=parse(post.reply(c,8192,"AllStarLink registration reply too large"),source);
        }finally{Arrays.fill(body,(byte)0);post.disconnect(c);}
        post.finish();
        return delay;
    }
    static void checkStatus(int code)throws IOException{
        if(AslBackoff.temporary(code))throw new IOException("AllStarLink registration service unavailable");
        if(code==401||code==403)throw new IOException("AllStarLink registration refused");
        if(code!=200)throw new IOException("AllStarLink registration unavailable");
    }
    static int parse(String reply,String source)throws IOException{
        try{
            var json=JsonParser.parseString(reply).getAsJsonObject();
            var result=json.get("data");
            if(result.isJsonObject())result=result.getAsJsonObject().get(source);
            if(!result.isJsonPrimitive()||!result.getAsJsonPrimitive().isString())
                throw new IOException("AllStarLink registration reply invalid");
            String msg=result.getAsString().toLowerCase(Locale.ROOT);
            if(!msg.contains("successfully registered")||msg.contains("unsuccessfully")||
                msg.contains("not successfully")||msg.contains("failed")||msg.contains("denied"))
                throw new IOException("AllStarLink registration declined • check node password");
            if(!XrfHosts.publicIPv4(json.get("ipaddr").getAsString()))
                throw new IOException("AllStarLink needs an IPv4 registration");
            int refresh=json.has("refresh")?json.get("refresh").getAsInt():60;
            return refresh<=0?60:Math.min(60,refresh);
        }catch(RuntimeException e){throw new IOException("AllStarLink registration reply invalid");}
    }
}
