package local.relay.voice;

/** Keep station names out of hidden notifications, including queued updates. */
final class NotificationText {
    static final String SHOW="showNotificationDestination";
    private static final String OFFLINE="Conduit  •  Offline";
    static String title(String status,String group,boolean show){
        // Local keeps hardware buttons available without a network session.
        if("Local".equals(status))return OFFLINE;
        String prefix="Conduit  •  "+(status==null?"Active":status);
        if(!show||group==null||group.trim().isEmpty())return prefix;
        return prefix+"  •  "+group;
    }
    // Same wording whether Home or the service owns playback.
    static String playback(boolean playing,boolean replay,boolean test,boolean waiting){
        if(playing)return replay?"Replaying":"Receiving";
        if(test)return waiting?"Waiting for echo":"Parrot ready";
        return "Listening";
    }
    // Only local network state belongs here. Keep the destination in the
    // redacted title and give the reason its own line on small screens.
    static String routeStatus(String playback,String reason,boolean receiveOnly){
        if(reason==null||receiveOnly)return playback;
        // Keep the hold visible even on narrow screens. Only append known
        // local states, never caller text or a stale ready-to-talk prompt.
        if("Receiving".equals(playback)||"Replaying".equals(playback)||"Muted".equals(playback)||
           "Check headset".equals(playback)||"Check audio".equals(playback)||"Waiting for echo".equals(playback))
            return "PTT paused · "+playback;
        return "PTT paused";
    }
    static String detail(boolean echo){
        return echo?"Private echo test · 10 seconds per press":"Tap to open Conduit";
    }

    // One pending notification. A privacy change or End PTT transition
    // can preempt a failed update without retaining the destination here.
    static final class Retry {
        private static final long[] DELAYS={1000,4000,16000};
        private long earliest,next,queued=-1;
        private int failures;
        private boolean hadGroup;
        private String stop;
        void reset(long now){
            failures=0;
            stop=null;
            hadGroup=false;
            queued=-1;
            earliest=next=now+400;
        }
        private boolean supersedesFailure(boolean group,String action){
            return failures!=0&&((hadGroup&&!group)||!java.util.Objects.equals(stop,action));
        }
        long schedule(boolean group,String action){
            long due=supersedesFailure(group,action)?earliest:next;
            if(queued==due)return -1;
            queued=due;
            return due;
        }
        void begin(long now,boolean group,String action){
            // Only the action actually being published gets a fresh retry
            // budget. Superseded queued updates cannot reset backoff.
            if(supersedesFailure(group,action))failures=0;
            queued=-1;
            earliest=next=now+400;
            hadGroup=false;
            stop=null;
        }
        void success(){failures=0;}
        long failed(long now,boolean group,String action){
            hadGroup=group;
            stop=action;
            if(failures>=DELAYS.length){
                next=now+30000;
                return -1;
            }
            next=now+DELAYS[failures++];
            return schedule(group,action);
        }
    }

    // Only retain the rendered title. Never cache a hidden destination.
    static final class State {
        final String title,detail,stop,audio;
        final boolean mute;
        final long elapsed;
        State(String title,boolean test,String stop,String audio,boolean mute,long elapsed){
            this(title,test,stop,audio,mute,elapsed,null);
        }
        State(String title,boolean test,String stop,String audio,boolean mute,long elapsed,String reason){
            this.title=title;
            this.detail=OFFLINE.equals(title)?"Tap to open Conduit":reason!=null?reason:NotificationText.detail(test);
            this.stop=stop;
            this.audio=audio;
            this.mute=mute;
            this.elapsed=elapsed;
        }
        boolean repeats(State last){
            // Allow a later refresh to restore a dismissed notification.
            return last!=null&&elapsed>=last.elapsed&&elapsed-last.elapsed<5000
                &&title.equals(last.title)&&detail.equals(last.detail)&&mute==last.mute
                &&java.util.Objects.equals(stop,last.stop)&&java.util.Objects.equals(audio,last.audio);
        }
    }
}
