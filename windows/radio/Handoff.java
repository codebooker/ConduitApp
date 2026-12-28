package local.relay.voice;

/** Evaluate on the UI thread at delivery, never at callback creation. */
final class Handoff {
    // The worker writes these clocks even when playback bypasses the UI.
    static final class Speech {
        volatile long speechUntil,drainUntil;
        private volatile boolean open;
        void voice(long now){speechUntil=now+1000;open=true;}
        void end(long now){open=false;drainUntil=now+500;}
        long until(int target,long now){
            boolean active=open;
            long base=speechUntil;
            // Recheck only when the existing timer fires. An explicit end
            // before then still takes the ordinary one-second path.
            if(!active||base>now)return base;
            if(Destination.dstar(target))return base+(Destination.DSTAR_IDLE_MS-1000);
            return target>0&&!Destination.homebrew(target)?base+(Destination.BM_IDLE_MS-1000):base;
        }
    }
    enum Phase { CURRENT, PREVIEW, JOINING }
    // Audio announcements and network handoffs finish independently.
    static Phase phase(boolean switching,boolean announcing,boolean released,int result){
        if(switching)return Phase.JOINING;
        return announcing&&!released&&result==0?Phase.PREVIEW:Phase.CURRENT;
    }
    // A call already in progress when browsing another network must not
    // restart halfway through if the operator stays on the original network.
    static final class Tail {
        private boolean skipped,started;
        boolean skipping(){return skipped;}
        boolean fresh(){return !started&&!skipped;}
        void pause(boolean receiving){skipped|=receiving||started;}
        void reset(){skipped=started=false;}
        boolean accept(boolean pending,boolean ending){
            if(ending){reset();return true;}
            started=true;
            if(pending)skipped=true;
            return !skipped;
        }
    }
    static int display(int selected,boolean linkingDmr,int requested){
        return linkingDmr?requested:selected;
    }
    static String connectionError(int selected,int attempted,String reason){
        if(selected==attempted)return reason;
        String network=Destination.homebrew(attempted)||attempted<0?"":"BrandMeister ";
        return network+Destination.target(attempted)+"\n"+reason;
    }
    enum Cancel { NONE, STAY, OFFLINE }
    static Cancel cancellation(Object current,Object pending,boolean online,boolean switching){
        if(!switching||current==null||pending==null||current==pending)return Cancel.NONE;
        return online?Cancel.STAY:Cancel.OFFLINE;
    }
    static String failureMessage(int requested,String why,boolean online,int previous){
        String target=Destination.target(requested);
        String detail=requested<0&&why.startsWith("Reflector ")
            ?target+why.substring("Reflector".length()):target+" • "+why;
        String outcome=online?"Still on "+Destination.target(previous):"Offline";
        return outcome+"\n"+detail;
    }
    static final class Issue {
        final String message,title,advice,outcome;
        final int previous,requested;
        final boolean connected;
        Issue(int target,String why,boolean online,int current){
            requested=target;message=failureMessage(target,why,online,current);
            connected=online;previous=current;
            outcome=online?"Still on "+Destination.target(current):"Offline";
            String reason=why.toLowerCase(java.util.Locale.ROOT);
            if(reason.contains("busy")){
                title="Network busy";advice="Wait a moment before trying again.";
            }else if(reason.contains("timed out")||reason.contains("did not respond")||reason.contains("did not answer")){
                title=reason.contains("login")||reason.contains("authentication")?"Login timed out":"No response";
                advice="Check your internet connection. If other destinations work, try this one again later.";
            }else if(reason.contains("settings")){
                title="Check settings";advice="Review the saved settings for the requested network.";
            }else{
                title="Switch failed";advice="Check the destination and network before trying again.";
            }
        }
        boolean matches(CharSequence status,boolean online,int current){
            return connected==online&&previous==current&&message.contentEquals(status);
        }
    }
    enum Failure { STALE, KEEP_ACTIVE, WAIT_FOR_REPLACEMENT, DISCONNECT }
    static boolean canCommit(Object current,Object pending,Object source){
        return source!=null && source==(pending!=null?pending:current);
    }
    static Failure failed(Object current,Object pending,Object source,boolean online){
        if(source==null)return Failure.STALE;
        if(source==pending)return current!=null&&online?Failure.KEEP_ACTIVE:Failure.DISCONNECT;
        if(source!=current)return Failure.STALE;
        return pending!=null?Failure.WAIT_FOR_REPLACEMENT:Failure.DISCONNECT;
    }
}
