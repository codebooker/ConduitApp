package local.relay.voice;

/** Main-thread retry budget for an existing timed session wake lock. */
final class LeaseRetry {
    private static final long MARGIN_MS=2000,MIN_RETRY_MS=250;
    private long expires;
    private boolean marginUsed,recoveryUsed;
    private boolean deniedOnce,permissionHold;
    // A blocked route releases the token, but cannot restore permission.
    boolean permissionHold(){return permissionHold;}

    void acquired(long expiresAt){
        expires=expiresAt;
        marginUsed=recoveryUsed=false;
        deniedOnce=permissionHold=false;
    }
    void released(){expires=0;recoveryUsed=false;}
    // Once there is no lease left to protect, allow one earlier recovery
    // during a prolonged service outage. Further failures keep the normal
    // renewal interval. A denied permission cannot be fixed by polling.
    long afterFailure(long now,long backoff,boolean denied){
        // Allow one transient denial to recover on the normal short retry.
        // Consecutive denials cannot benefit from last-second lease retries.
        permissionHold=denied&&deniedOnce;
        deniedOnce=denied;
        if(permissionHold)return 240000;
        long next=delay(now,backoff);
        if(expires==0&&!denied&&!recoveryUsed&&next>60000){
            recoveryUsed=true;
            return 60000;
        }
        return next;
    }
    long expiresAt(){return expires;}

    // Only shorten a retry already scheduled after a failed acquisition.
    // Keep one last chance if the first attempt inside the margin fails.
    long delay(long now,long backoff){
        if(expires==0)return backoff;
        long left=expires-now;
        if(left<2*MIN_RETRY_MS){
            released();
            return backoff;
        }
        long target=left-(marginUsed?2*MIN_RETRY_MS:MARGIN_MS);
        if(target>backoff)return backoff;
        if(marginUsed)released();
        else marginUsed=true;
        return Math.min(backoff,Math.max(MIN_RETRY_MS,target));
    }
}
