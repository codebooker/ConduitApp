package local.relay.voice;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;

/** Observe an interactive wake while connection timers or monitor registration need it. */
final class ScreenWake {
    // The framework can keep a receiver after a failed binder operation.
    // Clear its callback before cleanup so it cannot retain a radio session.
    private static final class Observer extends BroadcastReceiver implements Runnable {
        private final Context app;
        private Runnable wake;
        Observer(Context app,Runnable wake){this.app=app;this.wake=wake;}
        @Override public void onReceive(Context context,Intent event){
            if(wake!=null&&Intent.ACTION_SCREEN_ON.equals(event.getAction()))wake.run();
        }
        @Override public void run(){
            if(wake==null)return;
            wake=null;
            remove(app,this,true);
        }
    }
    // Both screen and Bluetooth observers detach their radio callbacks
    // first. Retry transient framework cleanup only once, without waking.
    static void remove(Context app,BroadcastReceiver receiver,boolean retry){
        try{app.unregisterReceiver(receiver);}
        catch(IllegalArgumentException|SecurityException terminal){/* Already removed or denied. */}
        catch(RuntimeException failure){
            if(retry)new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(()->remove(app,receiver,false),250);
        }
    }
    static Runnable listen(Context app,Runnable wake){
        Observer observer=new Observer(app,wake);
        IntentFilter filter=new IntentFilter(Intent.ACTION_SCREEN_ON);
        try{
            if(Build.VERSION.SDK_INT>=33)app.registerReceiver(observer,filter,Context.RECEIVER_NOT_EXPORTED);
            else app.registerReceiver(observer,filter);
            return observer;
        }catch(RuntimeException unavailable){
            observer.run();
            // Activity resume and network callbacks still reconcile elapsed time.
            return null;
        }
    }
}
