package local.relay.voice;

import android.app.job.*;
import android.content.*;
import android.net.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/** A queued entry carries a grant ID, never the API key. Revocation invalidates every pending grant. */
public final class QrzJob extends JobService {
    static final int ID=8942;
    static final ExecutorService worker=Executors.newSingleThreadExecutor();
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("qrz_auto",0);}
    static String session(Context c,String station){
        SharedPreferences p=prefs(c);
        return !station.isEmpty()&&station.equals(p.getString("station",""))&&QrzKey.has(c,station)?p.getString("session",""):"";
    }
    static boolean enabled(Context c,String station){return !session(c,station).isEmpty();}
    static void enable(Context c,String station){
        if(!QrzKey.has(c,station))return;
        prefs(c).edit().putString("station",station).putString("session",UUID.randomUUID().toString()).apply();
    }
    static void disable(Context c){
        prefs(c).edit().clear().apply();
        c.getSystemService(JobScheduler.class).cancel(ID);
    }
    static boolean queued(Context c,JSONObject o){
        String grant=o.optString("qrzQueue");
        return !grant.isEmpty()&&!o.optBoolean("sent")&&!o.optBoolean("qrzFound")&&grant.equals(session(c,o.optString("mine")));
    }
    static boolean connected(Context c){
        ConnectivityManager cm=c.getSystemService(ConnectivityManager.class);
        NetworkCapabilities n=cm.getNetworkCapabilities(cm.getActiveNetwork());
        return n!=null&&n.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }
    static void kick(Context context){
        Context c=context.getApplicationContext();
        if(prefs(c).getString("session","").isEmpty())return;
        worker.execute(()->{
            if(drain(c,()->false))schedule(c);
        });
    }
    static void schedule(Context c){
        if(prefs(c).getString("session","").isEmpty())return;
        JobScheduler js=c.getSystemService(JobScheduler.class);
        js.schedule(new JobInfo.Builder(ID,new ComponentName(c,QrzJob.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
            .setBackoffCriteria(60000,JobInfo.BACKOFF_POLICY_EXPONENTIAL).build());
    }
    static boolean drain(Context c,java.util.function.BooleanSupplier stopped){
        SharedPreferences db=c.getSharedPreferences("contacts",0);
        boolean pending=false;
        for(Map.Entry<String,?> item:db.getAll().entrySet()){
            if(stopped.getAsBoolean())return true;
            String id=item.getKey();
            if(!item.getValue().toString().contains("\"qrzQueue\""))continue;
            if(!Journal.processing.add(id)){pending=true;continue;}
            try{
                String snapshot=db.getString(id,"{}");
                JSONObject o=new JSONObject(snapshot);
                QrzRecord entry=new QrzRecord(db,id,snapshot);
                if(!queued(c,o)||!o.optBoolean("saved")||!id.equals(o.optString("id")))continue;
                boolean online=connected(c);
                if(!online)return true;
                String call=o.getString("mine"),grant=o.getString("qrzQueue");
                String result=QrzDelivery.deliver(online,new QrzDelivery.Attempt(){
                    String token,record;
                    public boolean claim()throws Exception{
                        token=QrzKey.read(c,call);
                        if(token.isEmpty())throw new IllegalStateException();
                        record=Contact.adif(call,o.getString("peer"),o.getString("target"),o.getLong("time"),o.getString("band"),o.optBoolean("radio"));
                        return queued(c,o)&&!stopped.getAsBoolean()&&entry.claim();
                    }
                    public String post()throws Exception{
                        if(stopped.getAsBoolean()||!grant.equals(session(c,call))||!entry.current())return "Automatic upload canceled. Check QRZ before retrying.";
                        return Qrz.send(token,record);
                    }
                });
                if(result==null){pending|=queued(c,o);continue;}
                if(entry.finish(result)){
                    String summary="OK".equals(result)?"QRZ accepted "+o.optString("peer"):"Check QRZ in Logbook • "+o.optString("peer");
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(()->{
                        Main m=Side.current.get();
                        if(m!=null&&m.visible&&!m.isDestroyed())m.journal.toast(summary);
                    });
                }
            }catch(Exception ignored){pending=true;}
            finally{
                Journal.processing.remove(id);
                // A timeout can leave the persisted marker unchanged, with no preference callback.
                new android.os.Handler(android.os.Looper.getMainLooper()).post(()->{
                    Main m=Side.current.get();
                    if(m==null||m.isDestroyed()||m.journal==null)return;
                    Library l=m.journal.library;
                    if(l!=null&&l.isShowing()&&id.equals(l.contact))l.render();
                });
            }
        }
        return pending;
    }
    volatile JobParameters active;
    @Override public boolean onStartJob(JobParameters params){
        active=params;worker.execute(()->{
            boolean retry=drain(this,()->active!=params);
            if(active==params)jobFinished(params,retry);
        });return true;
    }
    @Override public boolean onStopJob(JobParameters params){if(active==params)active=null;return true;}
}
