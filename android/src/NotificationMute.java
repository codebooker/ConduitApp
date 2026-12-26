package local.relay.voice;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Build;

/** This receiver can only change the audio of a matching, existing session.
 * A tap on an old notification cannot start the service, dial or key PTT. */
public final class NotificationMute extends BroadcastReceiver {
    private static final String ACTION="local.relay.voice.SET_MUTED";
    private static final String END="local.relay.voice.END_PTT";
    static void add(Context context,Notification.Builder builder,Intent info){
        String stop=info.getStringExtra("endPtt");
        if(stop!=null){
            Intent intent=new Intent(context,NotificationMute.class).setAction(END)
                .setData(Uri.fromParts("relay-end",stop,null));
            PendingIntent pending=PendingIntent.getBroadcast(context,1,intent,PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(android.R.drawable.ic_btn_speak_now,"End PTT",pending);
            return;
        }
        String token=info.getStringExtra("audioAction");
        if(token==null)return;
        boolean mute=info.getBooleanExtra("mute",true);
        Intent intent=new Intent(context,NotificationMute.class).setAction(ACTION)
            .setData(Uri.fromParts("relay-volume",token,null)).putExtra("mute",mute);
        PendingIntent pending=PendingIntent.getBroadcast(context,0,intent,PendingIntent.FLAG_IMMUTABLE);
        Notification.Action.Builder action=new Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(context,mute?android.R.drawable.ic_lock_silent_mode:
                android.R.drawable.ic_lock_silent_mode_off),mute?"Mute":"Unmute",pending);
        if(!mute&&Build.VERSION.SDK_INT>=31)action.setAuthenticationRequired(true);
        builder.addAction(action.build());
    }
    static boolean unlocked(Context context){
        KeyguardManager manager=context.getSystemService(KeyguardManager.class);
        return manager!=null&&!manager.isDeviceLocked();
    }
    @Override public void onReceive(Context context,Intent action){
        if(action==null||action.getData()==null)return;
        Main ui=Side.current.get();
        if(!Pocket.running())return;
        boolean attached=ui!=null&&!ui.isDestroyed()&&!ui.isFinishing();
        if(END.equals(action.getAction())){
            String token=action.getData().getSchemeSpecificPart();
            // A replacement Activity registers in onCreate, before it takes
            // the active press back from the service in onResume.
            if(attached&&!ui.licenseSetup&&ui.canEndPtt()&&ui.echo.consumeStop(token,ui.master))
                ui.endPtt();
            else Pocket.endDetached(token);
            return;
        }
        if(!attached){
            if(!ACTION.equals(action.getAction())||!action.hasExtra("mute"))return;
            boolean mute=action.getBooleanExtra("mute",true);
            Pocket.changeVolume(action.getData().getSchemeSpecificPart(),mute);
            return;
        }
        if(ui.licenseSetup)return;
        if(!ACTION.equals(action.getAction())||!action.hasExtra("mute")||!ui.audioActionAllowed())return;
        boolean mute=action.getBooleanExtra("mute",true);
        if(!ui.audioAction.permits(action.getData().getSchemeSpecificPart(),ui.master,ui.master.tg,
                ui.rx.muted,mute,()->unlocked(context),ui.calls::pressBlocked))return;
        ui.changeMute();
    }
}
