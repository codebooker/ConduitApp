package local.relay.voice;

import android.app.job.*;
import android.content.*;
import android.os.*;

/** Network-constrained catch-up, independent of the radio and its wake lock. */
public final class WrlJob extends JobService {
    static final long HOUR=3600000L;
    static final int PERIODIC=8943,RETRY=8944;
    private final java.util.Map<Integer,WrlApi.Transfer> running=new java.util.HashMap<>();
    static void schedule(Context c,boolean retry){
        SharedPreferences prefs=WrlSync.prefs(c);
        if(!prefs.contains("sealed"))return;
        try{
            JobScheduler js=c.getSystemService(JobScheduler.class);
            int id=retry?RETRY:PERIODIC;
            JobInfo existing=js.getPendingJob(id);
            if(existing!=null&&(retry||existing.getIntervalMillis()==HOUR))return;
            JobInfo.Builder job=new JobInfo.Builder(id,new ComponentName(c,WrlJob.class))
                .setPersisted(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
            if(retry)job.setMinimumLatency(60000).setBackoffCriteria(60000,JobInfo.BACKOFF_POLICY_EXPONENTIAL);
            else job.setPeriodic(HOUR);
            js.schedule(job.build());
        }catch(RuntimeException ignored){} // Resume and explicit sync remain available.
    }
    static void stop(Context c){
        try{
            JobScheduler js=c.getSystemService(JobScheduler.class);
            js.cancel(RETRY);js.cancel(PERIODIC);
        }catch(RuntimeException ignored){}
    }
    public boolean onStartJob(JobParameters params){
        SharedPreferences p=WrlSync.prefs(this);
        String call=p.getString("call","");
        if(call.isEmpty()||!p.contains("sealed")||!call.equals(getSharedPreferences("identity",0).getString("call","")))return false;
        WrlApi.Transfer transfer=new WrlApi.Transfer();
        WrlApi.Transfer old=running.put(params.getJobId(),transfer);
        if(old!=null)old.stop();
        WrlSync.worker.execute(()->{
            boolean again=false;
            try{
                if(!transfer.stopped())again=WrlSync.background(this,params.getJobId()==RETRY,transfer);
            }catch(RuntimeException failure){again=true;}
            boolean reschedule=again&&params.getJobId()==RETRY;
            new Handler(Looper.getMainLooper()).post(()->{
                if(running.remove(params.getJobId(),transfer))jobFinished(params,reschedule);
            });
        });
        return true;
    }
    public boolean onStopJob(JobParameters params){
        WrlApi.Transfer flag=running.remove(params.getJobId());
        if(flag!=null)flag.stop();
        return params.getJobId()==RETRY&&WrlSync.prefs(this).contains("sealed");
    }
}
