package local.relay.voice;

import android.content.*;
import java.util.*;
import java.util.concurrent.*;
import java.io.*;
import org.json.JSONObject;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import static java.nio.charset.StandardCharsets.UTF_8;

final class WrlSync {
    static final ExecutorService worker=Executors.newSingleThreadExecutor();
    static final Set<String> sending=ConcurrentHashMap.newKeySet();
    static final String STORAGE_ALIAS="conduit.wrl.v1";
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("wrl",0);}
    static String status(Main m){
        SharedPreferences p=prefs(m);
        return p.contains("sealed")?p.getString("name","")+" · "+p.getString("status","Connected"):"Sync saved contacts across devices";
    }
    static String seal(String token,String context)throws Exception{
        Cipher a=Cipher.getInstance("AES/GCM/NoPadding");
        a.init(Cipher.ENCRYPT_MODE,Login.loadKey(STORAGE_ALIAS,true));a.updateAAD(context.getBytes(UTF_8));
        if(a.getIV().length!=12)throw new IOException();
        return Base64.getEncoder().encodeToString(a.getIV())+Base64.getEncoder().encodeToString(a.doFinal(token.getBytes(UTF_8)));
    }
    static String open(String sealed,String context)throws Exception{
        Cipher a=Cipher.getInstance("AES/GCM/NoPadding");
        a.init(Cipher.DECRYPT_MODE,Login.loadKey(STORAGE_ALIAS,false),new GCMParameterSpec(128,Base64.getDecoder().decode(sealed.substring(0,16))));
        a.updateAAD(context.getBytes(UTF_8));
        byte[] bytes=a.doFinal(Base64.getDecoder().decode(sealed.substring(16)));
        try{return new String(bytes,UTF_8);}finally{Arrays.fill(bytes,(byte)0);}
    }
    static boolean enabled(Main m){return m.station().equals(prefs(m).getString("call",""))&&prefs(m).contains("sealed");}
    // Only the first explicit save can grant a later directory resolution.
    // This local marker is scoped to the paired logbook and never schedules a job.
    static void saved(Main m,JSONObject prior,JSONObject row){
        if(!enabled(m))return;
        String call=m.station(),id=row.optString("id"),marker="resolve."+id;
        SharedPreferences p=prefs(m);
        if(!prior.optBoolean("saved")&&!prior.optBoolean("sent")){
            if(WrlContact.waiting(row,call))p.edit().putString(marker,StationCopy.key(row)).apply();
            else queue(m,row);
            return;
        }
        if(WrlState.of(p,call,prior)==WrlState.MATCH&&WrlContact.eligible(row,call)){
            String suggested=WrlState.suggestion(p,prior);
            try{
                JSONObject match=new JSONObject(prior.toString()).put("peer",suggested);
                p.edit().remove(marker).remove("hint."+id).putString("seen."+id,StationCopy.key(match)).apply();
                return;
            }catch(org.json.JSONException ignored){return;}
        }
        if(!p.contains(marker))return;
        String number=prior.optString("peer");
        if(WrlState.of(p,call,prior)==WrlState.WAITING&&id.equals(prior.optString("id"))
                &&prior.optLong("time")==row.optLong("time")&&prior.optString("target").equals(row.optString("target"))){
            if(number.equals(row.optString("peer"))&&WrlContact.waiting(row,call))return;
            if(number.equals(row.optString("dmrId"))&&WrlContact.eligible(row,call)){
                queue(m,row);return;
            }
        }
        p.edit().remove(marker).apply();
    }
    static void queue(Main m,JSONObject o){
        if(!enabled(m)||!WrlContact.eligible(o,m.station()))return;
        prefs(m).edit().remove("resolve."+o.optString("id")).putString("send."+o.optString("id"),StationCopy.key(o)).apply();
        if(retrySoon(prefs(m),System.currentTimeMillis()))WrlJob.schedule(m,true);
        start(m,true,false);
    }
    // Keep at most one follow-up while a read is in flight. Saves arriving
    // after its snapshot still need a pass, repeated resumes do not.
    private static Pending queued;
    private static final class Pending {
        final Context app;
        final String session,call,book;
        boolean force;
        java.lang.ref.WeakReference<Main> notice;
        Pending(Context m,SharedPreferences p){
            app=m.getApplicationContext();session=p.getString("session","");
            call=p.getString("call","");book=p.getString("book","");
        }
    }
    static synchronized void start(Main m,boolean force,boolean report){
        if(!enabled(m))return;
        WrlJob.schedule(m,false);
        SharedPreferences p=prefs(m);
        String session=p.getString("session","");
        if(session.isEmpty())return;
        if(queued==null){
            queued=new Pending(m,p);
            worker.execute(WrlSync::drain);
        }else if(!queued.session.equals(session))queued=new Pending(m,p);
        queued.force|=force;
        if(report)queued.notice=new java.lang.ref.WeakReference<>(m);
    }
    private static void drain(){
        Pending job;
        synchronized(WrlSync.class){job=queued;queued=null;}
        perform(job,new WrlApi.Transfer());
    }
    static boolean background(Context c,boolean retry,WrlApi.Transfer transfer){
        SharedPreferences p=prefs(c);
        if(!p.contains("sealed")||retry&&!pending(p,c.getSharedPreferences("contacts",0)))return false;
        Pending pass=new Pending(c,p);
        pass.force=retry;
        perform(pass,transfer);
        return retrySoon(p,System.currentTimeMillis())&&pending(p,c.getSharedPreferences("contacts",0));
    }
    static boolean retrySoon(SharedPreferences p,long now){
        return p.getLong("wait",0)-now<900000L&&p.getLong("scanAfter",0)<=now;
    }
    // Only schedule a short retry for rows that can still be uploaded.
    // Edited and conflicting rows remain visible for review. A normal pull
    // can still reconcile them if a matching entry arrives from another phone.
    static boolean pending(SharedPreferences p,SharedPreferences contacts){
        String call=p.getString("call","");
        for(Map.Entry<String,?> item:p.getAll().entrySet()){
            if(!item.getKey().startsWith("send."))continue;
            String id=item.getKey().substring(5);
            if(p.contains("conflict."+id))continue;
            try{
                JSONObject row=new JSONObject(contacts.getString(id,"{}"));
                if(id.equals(row.optString("id"))&&WrlContact.eligible(row,call)
                        &&StationCopy.key(row).equals(item.getValue()))return true;
            }catch(org.json.JSONException ignored){}
        }
        return false;
    }
    static boolean due(long now,long last,long wait,boolean force){
        return now>=wait&&(force||last<=0||now<last||now-last>=WrlJob.HOUR);
    }
    private static WrlApi.Transfer active;
    private static void perform(Pending job,WrlApi.Transfer transfer){
        SharedPreferences p=prefs(job.app);
        SharedPreferences identity=job.app.getSharedPreferences("identity",0);
        SharedPreferences contacts=job.app.getSharedPreferences("contacts",0);
        String session=job.session,call=job.call,book=job.book;
        if(transfer.stopped()||session.isEmpty()||!session.equals(p.getString("session",""))||!call.equals(identity.getString("call","")))return;
        long now=System.currentTimeMillis();
        if(job.notice==null&&now<p.getLong("scanAfter",0))return;
        if(!due(now,p.getLong("last",0),p.getLong("wait",0),job.force)){
            notify(job,p,"Waiting before the next WRL check.");return;
        }
        String status;long wait=0;boolean serverDelay=false;
        try{
            synchronized(WrlSync.class){
                if(!session.equals(p.getString("session","")))return;
                active=transfer;
                p.edit().putString("status","Checking WRL…").apply();
            }
            String token=open(p.getString("sealed",""),call+"/"+book);
            status=scan(p,contacts,session,call,book,now,job.notice!=null,WrlApi.paced(transfer,(path,data)->{
                if(transfer.stopped()||session.isEmpty()||!session.equals(p.getString("session",""))||!call.equals(identity.getString("call","")))throw new IOException();
                JSONObject result=WrlApi.send(token,path,data,transfer);
                transfer.check();
                if(!call.equals(identity.getString("call","")))throw new IOException();
                return result;
            }));
        }catch(WrlApi.Incomplete incomplete){
            // A local scan limit isn't a server throttle. The user can check
            // again after changing the logbook. Automatic jobs wait a day.
            synchronized(WrlSync.class){
                if(!session.equals(p.getString("session","")))return;
                p.edit().putString("status",incomplete.getMessage())
                    .putLong("scanAfter",System.currentTimeMillis()+incomplete.backoff*1000).apply();
            }
            notify(job,p,incomplete.getMessage());
            return;
        }catch(WrlApi.Failure e){status=e.getMessage();wait=e.backoff;serverDelay=true;}
        catch(Exception e){status="Sync paused. Check internet and WRL access.";wait=60;}
        finally{
            synchronized(WrlSync.class){if(active==transfer)active=null;}
        }
        // Publish backoff here, before the single worker can take another job.
        // UI delivery may be delayed by a phone call or activity recreation.
        synchronized(WrlSync.class){
            if(!session.equals(p.getString("session","")))return;
            if(transfer.stopped()&&!serverDelay){
                p.edit().putString("status","Sync interrupted. Will check WRL again.").apply();
                return;
            }
            long done=System.currentTimeMillis();
            p.edit().putString("status",status).putLong("last",wait==0?now:done).putLong("wait",wait==0?0:done+wait*1000).apply();
        }
        if(wait<900&&pending(p,contacts))WrlJob.schedule(job.app,true);
        notify(job,p,status);
    }
    private static void notify(Pending job,SharedPreferences p,String result){
        if(job.notice==null)return;
        Main m=job.notice.get();
        if(m!=null)m.runOnUiThread(()->{
            if(!m.isDestroyed()&&job.session.equals(p.getString("session","")))m.journal.toast(result);
        });
    }
    static synchronized void disconnect(SharedPreferences p){
        if(active!=null)active.stop();
        p.edit().clear().apply();
    }
    private static synchronized void clear(SharedPreferences p,String session,String name,String id,Object expected){
        if(session.equals(p.getString("session",""))&&expected.equals(p.getString(name,"")))
            p.edit().remove(name).remove("conflict."+id).apply();
    }
    static synchronized void mark(SharedPreferences p,String session,String id,String key){
        if(session.equals(p.getString("session",""))&&key.equals(p.getString("send."+id,"")))
            p.edit().putString("seen."+id,key).remove("send."+id).remove("conflict."+id).apply();
    }
    static String run(SharedPreferences p,SharedPreferences contacts,String session,String call,String book,WrlApi.Request api)throws Exception{
        return scan(p,contacts,session,call,book,System.currentTimeMillis(),true,api);
    }
    // WRL filters by QSO time, not upload time. Overlap recent reads, cover
    // every pending upload and reconcile late historical imports weekly.
    static String scan(SharedPreferences p,SharedPreferences contacts,String session,String call,String book,
            long now,boolean manual,WrlApi.Request api)throws Exception{
        Map<String,?> pending=p.getAll();
        long last=p.getLong("cursorTime",0),full=p.getLong("fullTime",0);
        long from=manual||full<=0||now-full>=168*WrlJob.HOUR||last<full||last>now?0:last;
        if(from>0)for(Map.Entry<String,?> item:pending.entrySet()){
            if(!item.getKey().startsWith("send."))continue;
            String id=item.getKey().substring(5);
            if(pending.containsKey("conflict."+id))continue;
            try{
                JSONObject local=new JSONObject(contacts.getString(id,"{}"));
                if(WrlContact.eligible(local,call)&&StationCopy.key(local).equals(item.getValue()))
                    from=Math.min(from,local.getLong("time"));
            }catch(org.json.JSONException ignored){}
        }
        long since=Math.max(0,from-15*60000L);
        String filter=since==0?"":"&since="+java.net.URLEncoder.encode(java.time.Instant.ofEpochMilli(since).toString(),"UTF-8");
        WrlMatches imports=new WrlMatches();
        StationCopy pull=new StationCopy(call);
        Set<String> known=new HashSet<>(),ids=new HashSet<>(),ambiguous=new HashSet<>();
        WrlApi.pages(api,"contacts?limit=100&logbookId="+UUID.fromString(book)+filter,row->{
            JSONObject o=WrlContact.parse(row,call,book);
            if(o==null){imports.add(row,call,book);return;}
            String id=o.getString("id");
            if(ids.add(id))pull.add(o,o.getString("peer"));
            else ambiguous.add(id);
            known.add(StationCopy.key(o));
        });
        // Never upload after a partial read. Imported rows bypass all outgoing queues.
        if(!session.equals(p.getString("session","")))throw new IOException();
        Map<String,?> existing=contacts.getAll();
        // A copied numeric entry may already have been resolved on another phone.
        // Only offer a hint. Never merge a remote identity into the directory.
        Map<String,String> hints=new HashMap<>();
        for(String id:pull.contacts.keySet()){
            if(ambiguous.contains(id)||!(existing.get(id) instanceof String))continue;
            try{
                JSONObject local=new JSONObject((String)existing.get(id));
                if(!id.equals(local.optString("id"))||!WrlContact.waiting(local,call))continue;
                JSONObject other=new JSONObject(pull.contacts.get(id));
                if(local.getLong("time")==other.getLong("time")&&local.getString("target").equals(other.getString("target")))
                    hints.put("hint."+id,StationCopy.key(local)+"\n"+local.getLong("time")+"\n"+other.getString("peer"));
            }catch(org.json.JSONException ignored){}
        }
        pull.mergePlan(existing);
        SharedPreferences.Editor seen=p.edit();
        for(String key:pending.keySet())if(key.startsWith("hint.")&&!hints.containsKey(key)
                &&(since==0||ids.contains(key.substring(5))))seen.remove(key);
        for(Map.Entry<String,String> hint:hints.entrySet())seen.putString(hint.getKey(),hint.getValue());
        for(Map.Entry<String,?> entry:existing.entrySet()){
            try{
                JSONObject local=new JSONObject(entry.getValue().toString());
                if(!WrlContact.eligible(local,call))continue;
                String key=StationCopy.key(local),name="seen."+entry.getKey();
                if(known.contains(key)&&!key.equals(pending.get(name)))seen.putString(name,key);
            }catch(org.json.JSONException ignored){}
        }
        for(Map.Entry<String,String> entry:pull.contacts.entrySet())
            seen.putString("seen."+entry.getKey(),StationCopy.key(new JSONObject(entry.getValue())));
        synchronized(WrlSync.class){
            if(!session.equals(p.getString("session","")))throw new IOException();
            DeviceSync.fill(contacts,pull.contacts,"");
            seen.remove("scanAfter").putLong("cursorTime",now);
            if(since==0)seen.putLong("fullTime",now);
            seen.apply();
        }
        int sent=0,review=0,remaining=0,attempts=0;
        for(String name:pending.keySet()){
            if(!name.startsWith("send."))continue;
            if(!session.equals(p.getString("session","")))throw new IOException();
            String id=name.substring(5),raw=contacts.getString(id,"");
            if(raw.isEmpty()){clear(p,session,name,id,pending.get(name));continue;}
            JSONObject o=new JSONObject(raw);
            String key=StationCopy.key(o);
            if(!id.equals(o.optString("id"))||!WrlContact.eligible(o,call)||!key.equals(pending.get(name))){
                review++;continue;
            }
            if(!known.contains(key)){
                if(p.contains("conflict."+id)){review++;continue;}
                boolean possible=ids.contains(id)||imports.possible(o);
                if(!possible){
                    if(attempts>=20){remaining++;continue;}
                    synchronized(sending){
                        if(!raw.equals(contacts.getString(id,""))||!sending.add(id)){review++;continue;}
                    }
                    attempts++;
                    try{possible=!WrlApi.push(api,o,book);}finally{sending.remove(id);}
                }
                if(possible){
                    synchronized(WrlSync.class){
                        if(session.equals(p.getString("session","")))p.edit().putString("conflict."+id,
                        o.getString("peer")+" · "+Contact.utc(o.getLong("time"),"yyyy-MM-dd HH:mm")+" UTC").apply();
                    }
                    review++;continue;
                }
                sent++;known.add(key);
            }
            mark(p,session,id,key);
        }
        return pull.contacts.size()+" received · "+sent+" matched or sent"+(review>0?" · "+review+" local only, check WRL":"")
            +(remaining>0?" · "+remaining+" pending":"");
    }
}
