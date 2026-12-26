package local.relay.voice;

import android.media.AudioManager;
import android.media.AudioTrack;

/** Each resource still needs releasing if a previous driver operation failed. */
final class AudioCleanup {
    static void safe(Runnable action){
        try{action.run();}catch(RuntimeException unavailable){/* Audio service may have restarted. */}
    }
    static void release(AudioTrack track,boolean stream){
        if(stream){
            safe(track::pause);
            safe(track::flush);
        }
        safe(track::release);
    }
    static void disconnect(AudioManager manager,boolean changed){
        safe(manager::stopBluetoothSco);
        if(changed)safe(()->{
            // Do not change routing underneath a phone call or if ownership is unknown.
            if(manager.getMode()==AudioManager.MODE_NORMAL)manager.setBluetoothScoOn(false);
        });
    }
}
