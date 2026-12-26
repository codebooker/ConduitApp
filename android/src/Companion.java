package local.relay.voice;

/** Network metadata only. No inference from a voice transcript. */
final class Companion {
    boolean active,own;
    static boolean mine(String local,int myId,String call,int from){
        if(call==null)return myId>0&&from==myId;
        return !local.isEmpty()&&local.equalsIgnoreCase(call.trim());
    }
    boolean begin(String local,int myId,String call,int from){
        if(active)return false;
        active=true;own=mine(local,myId,call,from);return true;
    }
    void clear(){active=own=false;}
}
