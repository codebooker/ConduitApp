package local.relay.voice;

/** Main-thread ordering for the activity and Pocket service in the same process. */
final class ServiceStart<T> {
    interface Launch { boolean start(long token); }
    private boolean pendingPhone;
    private T replacement;
    // Before promotion there is no live service to refresh. Reuse the
    // accepted start only if it requests the same foreground service type.
    boolean submit(boolean phone,T update,Launch launch){
        if(pending!=0&&!stopping&&pendingPhone==phone){
            replacement=update;
            return true;
        }
        if(!launch.start(nextToken()))return false;
        request();
        pendingPhone=phone;
        return true;
    }
    T latest(long token,T original){
        return token!=0&&token==pending&&replacement!=null?replacement:original;
    }

    private long next,pending;
    private boolean stopping;
    boolean canRefresh(){return next!=0&&pending==0&&!stopping;}
    long nextToken(){return next+1;}
    long request(){replacement=null;stopping=false;return pending=++next;}
    boolean stop(){
        replacement=null;stopping=true;
        return pending==0;
    }
    // Activity cleanup also runs before the first accepted launch. Avoid
    // contacting Android in that case. Once accepted, promotion owns any
    // deferred stop. Never post a retry that could stop a replacement.
    boolean stopFromActivity(java.util.function.BooleanSupplier systemStop,Runnable selfStop){
        if(!stop()||next==0)return true;
        try{
            if(systemStop.getAsBoolean()||selfStop==null)return true;
        }catch(RuntimeException unavailable){
            // Even a failed stop must allow hardware and audio teardown.
        }
        if(selfStop==null)return false;
        try{selfStop.run();return true;}
        catch(RuntimeException unavailable){return false;}
    }
    // A rejected promotion has no later success callback. Ignore superseded
    // requests and let an explicit stop win over the error screen.
    boolean rejected(long token){
        if(token==0||token!=pending)return false;
        replacement=null;pending=0;
        boolean report=!stopping;stopping=true;return report;
    }
    // Android must receive startForeground before we honor a pending stop.
    boolean promoted(long token){
        if(token==0||token!=pending)return false;
        replacement=null;pending=0;
        return stopping;
    }
}
