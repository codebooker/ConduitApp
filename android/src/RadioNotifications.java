package local.relay.voice;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.provider.Settings;

/** Android owns both switches. Opening the panel never changes a preference by itself. */
final class RadioNotifications {
    static final String CHANNEL="radio";

    static boolean channelBlocked(NotificationManager manager){
        NotificationChannel channel=manager.getNotificationChannel(CHANNEL);
        return channel!=null&&channel.getImportance()==NotificationManager.IMPORTANCE_NONE;
    }
    static String summary(Main m){
        try{
            NotificationManager manager=m.getSystemService(NotificationManager.class);
            if(!manager.areNotificationsEnabled())return "Off · Allow notifications to see Stop Conduit";
            if(channelBlocked(manager))return "Handset connection is off · Enable it to see Stop Conduit";
            return "On · Expand to mute or stop Conduit";
        }catch(RuntimeException unavailable){return "Notification status unavailable";}
    }
    static void open(Main m){
        boolean channel=false;
        try{
            NotificationManager manager=m.getSystemService(NotificationManager.class);
            channel=manager.areNotificationsEnabled()&&channelBlocked(manager);
        }catch(RuntimeException unavailable){/* Fall back to app notification settings. */}
        Intent intent=new Intent(channel?Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS:
            Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,m.getPackageName());
        if(channel)intent.putExtra(Settings.EXTRA_CHANNEL_ID,CHANNEL);
        try{m.startActivity(intent);}
        catch(ActivityNotFoundException|SecurityException error){
            m.journal.toast("Open Android Settings → Apps → Conduit → Notifications");
        }
    }
}
