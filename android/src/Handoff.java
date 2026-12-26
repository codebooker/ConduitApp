package local.relay.voice;

/** Evaluate on the UI thread at delivery, never at callback creation. */
final class Handoff {
    // The worker writes these clocks even when playback bypasses the UI.
    static final class Speech {
        volatile long speechUntil,drainUntil;
        private volatile boolean open;
        private volatile long latestArrival;
        void voice(long now){voice(now,now);}
        void voice(long now,long arrived){
            // P25 can deliver several verified words together, out of order.
            // Match the receiver's newest real word, not the validation time.
            latestArrival=open?Math.max(latestArrival,arrived):arrived;
            speechUntil=now+1000;open=true;
        }
        void end(long now){open=false;drainUntil=now+500;}
        long until(int target,long now){
            boolean active=open;
            long base=speechUntil;
            // Recheck only when the existing timer fires. An explicit end
            // before then still takes the ordinary one-second path.
            if(!active||base>now)return base;
            if(Destination.p25(target))return Math.max(base,latestArrival+Destination.P25_CALLER_MS);
            if(Destination.dstar(target))return base+(Destination.DSTAR_IDLE_MS-1000);
            return target>0&&!Destination.homebrew(target)?base+(Destination.BM_IDLE_MS-1000):base;
        }
    }
    // The previous caller can still be audible during a path change.
    // Keep the recovery reason visible when a late name lookup completes.
    enum Notice {
        NONE, CHECKING, NETWORK, MUTED;
        static Notice current(boolean checking,String hold,boolean muted){
            if(hold!=null)return NETWORK;
            if(checking)return CHECKING;
            return muted?MUTED:NONE;
        }
        boolean recovering(){return this==CHECKING||this==NETWORK;}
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
        final boolean connected,initial,reviewLogin;
        static Issue login(int selected,int attempted,String why){
            if(!Destination.valid(attempted)||why==null)return null;
            String network=Destination.network(attempted).label;
            // Limit this action to DMR client outcomes. Never redirect an
            // unrelated audio, route or station identity error to a login.
            boolean known=Destination.homebrew(attempted)
                ?why.startsWith(network+" declined login")||why.equals(network+" login timed out")
                    ||why.equals(network+" login reply expired • tap Connect")
                    ||why.equals(network+" did not answer")||why.startsWith("Could not reach "+network+" •")
                :why.equals("Authentication timed out")||why.equals("Group subscription timed out")
                    ||why.equals("Login reply expired • tap Connect")||why.startsWith("Terminal session closed")
                    ||why.equals("Subscription mismatch")||why.startsWith("Talkgroup request declined")
                    ||why.equals("No terminal response on UDP 54006")||why.equals("Master hostname not found")
                    ||why.equals("Could not reach terminal server")||why.startsWith("Master busy");
            if(!known)return null;
            return new Issue(attempted,why,false,selected,true);
        }
        Issue(int target,String why,boolean online,int current){this(target,why,online,current,false);}
        private Issue(int target,String why,boolean online,int current,boolean initial){
            this.initial=initial;
            requested=target;
            String network=Destination.network(target).label;
            String destination=Destination.target(target);
            if(initial&&!Destination.homebrew(target))destination=network+" "+destination;
            message=initial?destination+"\n"+why:failureMessage(target,why,online,current);
            connected=online;previous=current;
            outcome=online?"Still on "+Destination.target(current):initial?destination:"Offline";
            String reason=why.toLowerCase(java.util.Locale.ROOT);
            boolean group=target>0&&(reason.startsWith("talkgroup request declined")
                ||reason.equals("group subscription timed out")||reason.equals("subscription mismatch"));
            boolean declined=target>0&&why.startsWith(network+" declined login");
            reviewLogin=!online&&(declined||initial&&!group&&!reason.contains("busy"));
            if(declined){
                title="Login declined";
                advice="Check the DMR ID, two-digit suffix and key in "+network+" settings before reconnecting.";
            }else if(group){
                title=reason.contains("declined")?"Request declined":reason.contains("timed out")?"Join timed out":"Wrong destination";
                advice=Destination.direct(target)?"Check the seven-digit DMR ID in Favorites or choose another contact."
                    :"The master did not confirm the requested destination. Check the number or try a different destination.";
            }else if(initial&&reason.startsWith("terminal session closed")){
                title="Session closed";advice="The master closed the session. Try connecting again.";
            }else if(reason.contains("busy")){
                title="Network busy";advice="Wait a moment before trying again.";
            }else if(reason.contains("timed out")||reason.contains("login reply expired")||reason.contains("did not respond")||reason.contains("did not answer")||reason.startsWith("no terminal response")){
                title=reason.contains("login")||reason.contains("authentication")?"Login timed out":"No response";
                advice=initial?"Check your internet connection and try again before changing any saved login details."
                    :"Check your internet connection. If other destinations work, try this one again later.";
            }else if(initial){
                title="Master unreachable";
                advice="Check your internet connection and the master address in "+network+" settings. Try again on another network if needed.";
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
