package local.relay.voice;

/** The XP8 side accessory presents an analog headset on Android 10. */
final class Xp8Audio {
    static boolean supported(String maker,String model){
        return "Sonimtech".equalsIgnoreCase(maker)&&"XP8800".equalsIgnoreCase(model);
    }
    // Never mix a handset and a built-in endpoint during partial attachment.
    enum Route { DEVICE, WIRED, WAIT }
    static Route select(boolean wiredOutput,boolean wiredInput,boolean outputOnly){
        if(wiredOutput&&(outputOnly||wiredInput))return Route.WIRED;
        return wiredOutput||wiredInput?Route.WAIT:Route.DEVICE;
    }
}
