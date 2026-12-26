package local.relay.voice;

import java.net.*;
import java.io.*;
import java.util.UUID;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

final class WrlApi {
    static class Failure extends IOException{
        final long backoff;
        Failure(String message,long seconds){super(message);backoff=seconds;}
    }
    static final class Incomplete extends Failure {
        Incomplete(String message){super(message,86400);}
    }
    interface Request { JSONObject send(String path,JSONObject payload)throws Exception; }
    // Leave headroom for a second phone using the same WRL key. All
    // entry points share this clock, including setup and manual checks.
    static final class Pace {
        private long readAt,writeAt,limitedUntil;
        synchronized long reserve(boolean write,long now)throws Failure{
            if(now<limitedUntil)throw new Failure("WRL limit reached. Sync will wait.",(limitedUntil-now+999)/1000);
            long due=write?writeAt:readAt;
            if(now<due)return due-now;
            if(write)writeAt=now+3000;
            else readAt=now+1500;
            return 0;
        }
        synchronized Failure limited(long now,int seconds){
            long delay=Math.max(60,seconds);
            limitedUntil=Math.max(limitedUntil,now+delay*1000);
            return new Failure("WRL limit reached. Sync will wait.",delay);
        }
    }
    private static final Pace pace=new Pace();
    static Request paced(Transfer transfer,Request request){
        return (path,data)->{
            transfer.awaitSlot(pace,data!=null);
            // Recheck the station and contact in the caller after any delay.
            return request.send(path,data);
        };
    }
    // One handle per pass. A cancelled job cannot close the next job's socket.
    static final class Transfer {
        private volatile boolean cancelled;
        private HttpURLConnection current;
        boolean stopped(){return cancelled;}
        void check()throws IOException{if(cancelled)throw new InterruptedIOException();}
        synchronized void awaitSlot(Pace clock,boolean write)throws IOException{
            for(;;){
                check();
                long delay=clock.reserve(write,android.os.SystemClock.elapsedRealtime());
                if(delay==0)return;
                try{wait(delay);}
                catch(InterruptedException e){
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
            }
        }
        synchronized void attach(HttpURLConnection conn)throws IOException{
            check();
            current=conn;
        }
        synchronized boolean detach(HttpURLConnection conn){
            if(current!=conn)return false;
            current=null;
            return true;
        }
        synchronized void stop(){
            if(cancelled)return;
            cancelled=true;notifyAll();
            HttpURLConnection conn=current;
            current=null;
            // JobService callbacks run on the main thread. TLS shutdown can block.
            if(conn!=null)new Thread(()->{
                try{conn.disconnect();}catch(RuntimeException ignored){}
            },"WRL-close").start();
        }
    }
    static JSONObject send(String key,String path,JSONObject payload,Transfer transfer)throws Exception{
        HttpsURLConnection conn=(HttpsURLConnection)new URL("https://api.worldradioleague.com/v1/"+path).openConnection();
        transfer.attach(conn);
        try{
            conn.setInstanceFollowRedirects(false);conn.setUseCaches(false);
            conn.setConnectTimeout(8000);conn.setReadTimeout(12000);
            conn.setRequestProperty("Authorization","Bearer "+key);
            conn.setRequestProperty("Accept","application/json");
            if(payload!=null){
                byte[] data=payload.toString().getBytes(UTF_8);
                conn.setRequestMethod("POST");conn.setDoOutput(true);conn.setFixedLengthStreamingMode(data.length);
                conn.setRequestProperty("Content-Type","application/json");
                transfer.check();
                try(OutputStream out=conn.getOutputStream()){transfer.check();out.write(data);}
            }
            transfer.check();
            int code=conn.getResponseCode();
            if(code==429)throw pace.limited(android.os.SystemClock.elapsedRealtime(),conn.getHeaderFieldInt("Retry-After",60));
            transfer.check();
            if(code==401||code==403)throw new Failure("Check your WRL key and read/write access.",3600);
            if(code==400||code==422)throw new Failure("WRL rejected the contact or filter. Check the logbook.",900);
            if(code!=409&&code!=(payload==null?200:201))throw new Failure("WRL returned HTTP "+code+". Check the logbook and retry.",120);
            try(InputStream in=code==409?conn.getErrorStream():conn.getInputStream()){
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();byte[] buf=new byte[8192];
                for(int n;(n=in.read(buf))!=-1;){
                    transfer.check();
                    if(bytes.size()+n>2097152)throw new IOException();bytes.write(buf,0,n);
                }
                JSONObject answer=new JSONObject(bytes.toString("UTF-8"));
                if(code==409&&(payload==null||!"DUPLICATE_CONTACT".equals(answer.getJSONObject("error").getString("code"))))
                    throw new IOException();
                return answer;
            }
        }finally{if(transfer.detach(conn))conn.disconnect();}
    }
    interface Row {void add(JSONObject row)throws Exception;}
    static void pages(Request api,String path,Row rows)throws Exception{
        java.util.Set<String> visited=new java.util.HashSet<>();
        String next="";
        for(int i=0;i<100;i++){
            JSONObject page=api.send(path+(next.isEmpty()?"":"&cursor="+URLEncoder.encode(next,"UTF-8")),null);
            JSONArray a=page.getJSONArray("data");
            for(int j=0;j<a.length();j++)rows.add(a.getJSONObject(j));
            JSONObject meta=page.getJSONObject("meta");
            if(meta.isNull("nextCursor"))return;
            String cursor=meta.getString("nextCursor");if(cursor.isEmpty())return;
            if(!visited.add(cursor))throw new Incomplete("WRL repeated a page. No uploads. Automatic retry in 24 hours.");
            next=cursor;
        }
        throw new Incomplete("Over 10,000 rows. Choose a smaller WRL logbook. Automatic retry in 24 hours.");
    }
    // A one-contact check leaves sync off. Read every page before deciding
    // whether to create anything, then verify using the WRL-assigned ID.
    static String verifyOne(Request api,JSONObject local,String book)throws Exception{
        String call=local.getString("mine");
        JSONObject payload=WrlContact.create(local,book);
        String[] existing={null};
        boolean[] changed={false};
        WrlMatches imports=new WrlMatches();
        pages(api,"contacts?limit=100&logbookId="+UUID.fromString(book),row->{
            JSONObject old=WrlContact.parse(row,call,book);
            if(old==null)imports.add(row,call,book);
            if(WrlContact.same(local,old))existing[0]=row.getString("id");
            else if(old!=null&&local.getString("id").equals(old.getString("id")))changed[0]=true;
        });
        if(changed[0])return "The WRL copy differs. Check that entry before syncing.";
        String id=existing[0];
        boolean created=false;
        if(id==null&&imports.possible(local))return "Possible imported QSO for this station and UTC minute. Nothing uploaded.";
        if(id==null){
            JSONObject reply=api.send("contacts",payload);
            if(reply.isNull("error")){id=reply.getJSONObject("data").getString("id");created=true;}
            else{
                JSONObject error=reply.getJSONObject("error");
                if(!"DUPLICATE_CONTACT".equals(error.getString("code")))throw new IOException();
                id=error.getString("existingContactId");
            }
        }
        JSONObject row=api.send("contacts/"+UUID.fromString(id),null).getJSONObject("data");
        if(!WrlContact.same(local,WrlContact.parse(row,call,book)))
            return created?"WRL accepted the entry but the returned details differ. Check the logbook.":"WRL found a different nearby contact. Nothing uploaded.";
        return created?"Sent and verified in WRL.":"Already in WRL. Verified without a new upload.";
    }
    static boolean push(Request api,JSONObject local,String book)throws Exception{
        JSONObject reply=api.send("contacts",WrlContact.create(local,book));
        if(reply.isNull("error"))return WrlContact.same(local,WrlContact.parse(reply.getJSONObject("data"),local.getString("mine"),book));
        JSONObject err=reply.getJSONObject("error");
        if(!"DUPLICATE_CONTACT".equals(err.getString("code")))throw new IOException();
        String id=java.util.UUID.fromString(err.getString("existingContactId")).toString();
        JSONObject other=api.send("contacts/"+id,null).getJSONObject("data");
        return WrlContact.same(local,WrlContact.parse(other,local.getString("mine"),book));
    }
}
