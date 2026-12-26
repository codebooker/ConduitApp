package local.relay.voice;

/** A permanent setup error needs a user action. Only link loss retries on a timer. */
enum HandsetIssue {
    PERMISSION("Nearby devices permission needed","Allow Conduit to connect to your Motorola.","Allow nearby devices"),
    UNAVAILABLE("Bluetooth unavailable","Use device audio or a phone with Bluetooth.","Open Sound settings"),
    DISABLED("Bluetooth is off","Turn on Bluetooth, then return to Conduit.","Open Bluetooth settings"),
    OTHER_MODE("Kodiak pairing needed","Android has saved OCW_RSM_TPP.","Show Kodiak setup"),
    UNPAIRED("Pair the Motorola","Choose OCW_RSM_KODIAK in Android Bluetooth settings.","Open Bluetooth settings"),
    MULTIPLE("Several Motorola handsets paired","Keep just one OCW_RSM_KODIAK paired with this phone.","Open Bluetooth settings"),
    TIMEOUT("Handset didn’t respond","Tap Try again, then restart the Motorola.","Try again"),
    UNSTABLE("Motorola keeps disconnecting","Tap Try again, then restart the Motorola.","Try again"),
    SETUP("Couldn’t start Bluetooth","Check Bluetooth and try starting the handset connection again.","Try again");

    final String title,detail,action;
    HandsetIssue(String title,String detail,String action){this.title=title;this.detail=detail;this.action=action;}
    // The radio and foreground service share this budget across replacement RFCOMM listeners.
    // A brief successful greeting is not evidence of a stable connection.
    static final class Retry {
        private static final int[] DELAYS={1200,3000,9000};
        private int failures;
        private long lastLoss;
        void reset(){failures=0;}
        int afterLoss(long now){
            if(now-lastLoss>=60000)reset();
            lastLoss=now;
            if(failures<=DELAYS.length)failures++;
            return remaining(now);
        }
        // Recheck the same deadline after a paused Activity loses its callbacks.
        int remaining(long now){
            long elapsed=now-lastLoss;
            if(failures==0||elapsed>=60000)return 0;
            if(failures>DELAYS.length)return -1;
            return (int)Math.max(0,DELAYS[failures-1]-elapsed);
        }
    }
    static HandsetIssue paired(int count,boolean otherMode){
        if(count==0)return otherMode?OTHER_MODE:UNPAIRED;
        return count>1?MULTIPLE:null;
    }
    static boolean askAutomatically(boolean denied,boolean pending,boolean visible){
        return !denied&&!pending&&visible;
    }
}
