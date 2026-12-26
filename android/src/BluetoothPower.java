package local.relay.voice;

import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;

/** A saved button follows adapter power without keeping a timer or Activity alive. */
final class BluetoothPower {
    // A local class would capture the original method argument, keeping
    // the radio owner alive if Android retains the receiver after cleanup.
    private static final class Observer extends BroadcastReceiver implements Runnable {
        private final Context app;
        private Runnable sample;
        Observer(Context app,Runnable sample){this.app=app;this.sample=sample;}
        @Override public void onReceive(Context context,Intent event){
            // Use the broadcast only to recheck adapter state, never trust extras.
            if(sample==null||event==null)return;
            String action=event.getAction();
            if(BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)||Intent.ACTION_SCREEN_ON.equals(action))
                sample.run();
        }
        @Override public void run(){
            if(sample==null)return;
            sample=null;
            ScreenWake.remove(app,this,true);
        }
    }
    static Runnable listen(Context app,Runnable sample){
        Observer receiver=new Observer(app,sample);
        IntentFilter filter=new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        try{
            if(Build.VERSION.SDK_INT>=33)app.registerReceiver(receiver,filter,Context.RECEIVER_EXPORTED);
            else app.registerReceiver(receiver,filter);
            return receiver;
        }catch(RuntimeException unavailable){
            // A failed registration can still leave a queued broadcast.
            receiver.run();
            return null;
        }
    }
}
