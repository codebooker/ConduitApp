package local.relay.voice;

import java.util.function.BooleanSupplier;

/** A normal release stops capture but allows buffered speech to finish. */
interface PttInput extends BooleanSupplier {
    static boolean useOwnTone(PttInput press,boolean enabled){
        return enabled&&press!=null&&press.hasOwnTone();
    }
    // Android elapsed realtime at the first accessory report. Screen and
    // physical key events use their separate KeyEvent uptime timestamps.
    default long receivedAt(){return 0;}
    default boolean hasOwnTone(){return false;}
    default boolean canFinish(){return true;}
}
