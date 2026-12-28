package local.relay.voice;

import java.util.function.BooleanSupplier;

/** A normal release stops capture but allows buffered speech to finish. */
interface PttInput extends BooleanSupplier {
    static boolean useOwnTone(PttInput press,boolean enabled){
        return enabled&&press!=null&&press.hasOwnTone();
    }
    default boolean hasOwnTone(){return false;}
    default boolean canFinish(){return true;}
}
