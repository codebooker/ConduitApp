package local.relay.voice;
import android.content.*;
import android.view.KeyEvent;
import java.lang.ref.WeakReference;

/** Accept the system-routed side key only for an existing Activity or retained session. */
public final class Side extends BroadcastReceiver {
    static WeakReference<Main> current=new WeakReference<>(null);
    public void onReceive(Context context,Intent i){
        Main ui=current.get();
        if(i==null)return;
        if(ui!=null&&(ui.licenseSetup||ui.controls==null||ui.isDestroyed()||ui.isFinishing()))return;
        String a=i.getAction();
        boolean down;
        if("com.mcx.intent.action.CRITICAL_COMMUNICATION_CONTROL_KEY".equals(a)){
            Object payload;
            try{payload=i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);}
            catch(RuntimeException invalid){return;}
            if(!(payload instanceof KeyEvent))return;
            KeyEvent e=(KeyEvent)payload;
            // Preserve the original terminal event, including cancellation. Only a
            // first press can start a gesture. Never refresh stale, dated presses.
            if(e.getAction()==KeyEvent.ACTION_DOWN&&!e.isCanceled()&&e.getRepeatCount()==0
                &&ControlAccess.xp8UntimedPtt(android.os.Build.MANUFACTURER,android.os.Build.MODEL,
                    KeyEvent.keyCodeToString(e.getKeyCode()),e.getScanCode(),e.getDeviceId(),
                    e.getDownTime(),e.getEventTime())){
                long now=android.os.SystemClock.uptimeMillis();
                e=new KeyEvent(now,now,e.getAction(),e.getKeyCode(),0,e.getMetaState(),
                    e.getDeviceId(),e.getScanCode(),e.getFlags(),e.getSource());
            }
            if(ui!=null)ui.controls.sideKey(e);
            else if(e.getAction()==KeyEvent.ACTION_UP||e.getAction()==KeyEvent.ACTION_DOWN&&e.isCanceled())Pocket.side(false,e);
            else if(e.getAction()==KeyEvent.ACTION_DOWN)Pocket.sidePress(e.getDownTime(),e.getRepeatCount());
            return;
        }else if("com.sonim.intent.action.PTT_KEY_DOWN".equals(a))down=true;
        else if("com.sonim.intent.action.PTT_KEY_UP".equals(a))down=false;
        else return;
        if(ui==null)Pocket.side(down);else ui.controls.side(down);
    }
}
