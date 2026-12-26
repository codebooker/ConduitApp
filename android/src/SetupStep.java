package local.relay.voice;

/** Derived only from current state. No first-run flag or changes to station preferences. */
enum SetupStep {
    NONE, STATION, MICROPHONE, SETTINGS;
    static SetupStep next(boolean offlineIdle,boolean station,boolean allowed,boolean blocked){
        if(!offlineIdle)return NONE;
        if(!station)return STATION;
        if(allowed)return NONE;
        return blocked?SETTINGS:MICROPHONE;
    }
    static boolean compact(int heightDp,float fontScale){
        return heightDp<600||heightDp<720&&fontScale>=1.3f;
    }
    static boolean idleMessage(String message){
        return message.startsWith("Selected • ")||message.equals("Choose a favorite and connect")
            ||message.equals("Ready to connect")||message.equals("Listen only");
    }
    static String offlineStatus(int destination,boolean locked){
        return locked||Destination.xrf(destination)?"Listen only":"Ready to connect";
    }
    static String call(String typed){
        String value=typed.trim().toUpperCase(java.util.Locale.ROOT);
        return value.matches("(?=.*[0-9])(?=.*[A-Z])[A-Z0-9]{3,7}")?value:"";
    }
    static String connect(int destination,boolean saved){
        if(destination<0||saved)return "Connect  ·  "+Destination.target(destination);
        return "Set up "+Destination.network(destination).label;
    }
}
