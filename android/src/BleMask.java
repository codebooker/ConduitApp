package local.relay.voice;

/** AINA PTT Smart Button v2. Only a fresh, isolated PTT1 press can key. */
final class BleMask {
    enum Edge { NONE, PRESS, RELEASE, LOST }
    static final long LIMIT=1500;
    // TID-MIC sends edges without AINA's heartbeat. A missed release
    // must still end the hold, even when the UI thread is suspended.
    // The session enforces shorter operator and echo limits independently.
    static final long TID_LIMIT_MS=180_000L;
    volatile boolean tid;
    boolean armed,held;
    private boolean needsRelease;
    private static boolean neutral(byte[] data){
        return data!=null&&data.length==1&&(data[0]&127)==0;
    }
    // Notifications can precede a stale read response. Neither can be
    // interpreted as a press. Require agreement before arming PTT1.
    void beforeRead(byte[] data){needsRelease=!neutral(data);}
    void initial(byte[] data){
        boolean safe=!needsRelease&&neutral(data);
        reset();
        armed=safe;
    }
    private long last;
    private int heartbeat;
    Edge reset(){
        armed=false;needsRelease=false;
        boolean release=held;
        held=false;
        return release?Edge.LOST:Edge.NONE;
    }
    Edge report(byte[] data,long now){
        if(data==null||data.length!=1||tid&&(data[0]&255)>1)return reset();
        if(expired(now)){
            // An all-up notification can beat the uptime watchdog after sleep.
            // Cancel the stale hold, but accept the release for the next press.
            boolean safe=now>=last&&neutral(data);
            Edge loss=reset();
            armed=safe;
            return loss;
        }
        int raw=data[0]&255,keys=raw&127;
        if(keys==0){
            armed=true;
            if(!held)return Edge.NONE;
            held=false;return Edge.RELEASE;
        }
        if(keys!=1)return reset();
        if(!armed)return Edge.NONE;
        if(!held||heartbeat!=(raw&128)){
            last=now;heartbeat=raw&128;
        }
        if(held)return Edge.NONE;
        held=true;return Edge.PRESS;
    }
    long remaining(long now){return now<last?0:Math.max(0,(tid?TID_LIMIT_MS:LIMIT)-(now-last));}
    boolean expired(long now){return held&&remaining(now)==0;}
}
