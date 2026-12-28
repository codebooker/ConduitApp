package local.relay.voice;

/** A menu cannot become a radio control when Android pauses the activity. */
final class ControlAccess {
    // Adding Stop below a held button moves the touch target out from under
    // the finger. During a screen hold release is already the finish control.
    static boolean showAudioAction(boolean mic,boolean test,boolean busy,boolean held,String source){
        return !mic || (test && busy && !(held && "screen".equals(source)));
    }
    // XP8800 Android 10 sends system MCX PTT edges without a hardware clock.
    // This exception is only for the protected MCX receiver, never local key events.
    static boolean xp8UntimedPtt(String maker,String model,String key,int scan,int device,long down,long event){
        return "Sonimtech".equalsIgnoreCase(maker)&&"XP8800".equalsIgnoreCase(model)
            &&"KEYCODE_PTT".equals(key)&&scan==0&&device==-1&&down==0&&event==0;
    }
    // These controls have an independent release path after Home loses focus.
    // Touch and mapped keyboard keys depend on the foreground window.
    static boolean dedicatedPtt(String source){
        return "motorola".equals(source)||"ble".equals(source)||"side".equals(source);
    }
    static boolean backgroundRadio(boolean connected,boolean parrot,String source){
        return connected&&(!parrot||dedicatedPtt(source));
    }
    static boolean allowed(boolean ready,boolean visible,boolean focus,boolean menu,boolean background){
        return ready&&!menu&&(visible?focus:background);
    }
    /** KeyEvent downTime uses uptime. Only press edges go through this check.
     * Keep the last gesture per assignment, including rejected or canceled holds. */
    static final class KeyHistory {
        static final int SCREEN=7; // SIDE, six configurable actions, then touch
        private final long[] seen=new long[SCREEN+1];
        private long since;
        void interrupt(long now){
            // A key or touch in the same uptime tick as recovery may
            // have started while the network or audio was still blocked.
            since=Math.max(since,now);
            // Recovery also cancels a down already delivered before the
            // interruption. Fence its untimed copy until release or a new down.
            if(sideStart!=0){
                rejectedStart=sideStart;
                rejectSideCopy=true;
            }
        }
        // A local terminal event can beat the matching down broadcast.
        // Invalidate the gesture even if no hold was latched on this path.
        void released(int slot,long now){
            seen[slot]=Math.max(seen[slot],now);
            if(slot==0){rejectSideCopy=false;sideStart=rejectedStart=0;}
        }
        // One RS60 switch can arrive as a local event, MCX and an
        // untimestamped Sonim broadcast. Carry a rejected gesture across
        // screen/service transfers without losing the next distinct down.
        private boolean rejectSideCopy;
        private long sideStart,rejectedStart;
        // Local and MCX releases may arrive several short presses apart.
        // Ignore only exact pairs from completed, timestamped gestures
        // while holding a distinct newer key. Ambiguous events always stop.
        private final long[] completedDown=new long[4],completedUp=new long[4];
        // Keep the last rejected pair separate so it cannot evict a
        // completed press from the local/MCX duplicate window.
        private long blockedDown,blockedUp;
        private int next,blockedWindow;
        boolean releaseSide(long down,long up,long now){
            return releaseSide(down,up,now,true);
        }
        boolean releaseSide(long down,long up,long now,boolean latched){
            if(down>0&&up>=down&&up<=now){
                // Even an UP evicted from the duplicate history can be
                // proven older than this rejection. Stop any untimed hold
                // without enabling the interrupted Sonim down again.
                // If UP and the rejected DOWN share an uptime tick,
                // the earlier downTime still identifies the old gesture.
                if(rejectedStart>up||rejectedStart==up&&down<rejectedStart)return true;
                boolean duplicate=blockedWindow>0&&down==blockedDown&&up==blockedUp;
                for(int i=0;!duplicate&&i<completedDown.length;i++)
                    duplicate=down==completedDown[i]&&up==completedUp[i];
                if(duplicate){
                    if(sideStart>up)return false;
                    // Both copies of UP can precede a queued re-key. The
                    // first already fenced through its event time. Never move
                    // that cutoff to delivery unless a gesture needs stopping.
                    if(!latched&&sideStart==0&&!rejectSideCopy)return false;
                }
                // A rejected press still has a timestamped release. Use its
                // event time without moving the interruption cutoff back.
                if(sideStart==0&&down==rejectedStart){
                    blockedDown=down;blockedUp=up;blockedWindow=completedDown.length;
                    released(0,up);
                    return true;
                }
                if(down==sideStart){
                    if(blockedWindow>0)blockedWindow--;
                    completedDown[next]=down;completedUp[next]=up;
                    next=(next+1)%completedDown.length;
                    // A matched Android UP can wait in the same queue as
                    // the next physical press. Fence through the event time.
                    // Cancellation, untimed and unmatched releases still
                    // fence through dispatch. interrupt() has its own cutoff.
                    released(0,up);
                    return true;
                }
            }
            released(0,now);
            return true;
        }
        boolean sideDown(long down,int repeats,long now){
            rejectSideCopy=!fresh(0,down,now)||repeats!=0;
            if(!rejectSideCopy){
                if(sideStart==0||sideStart==rejectedStart)sideStart=down;
                rejectedStart=0;
            }else if((sideStart==0||sideStart==rejectedStart)&&down<=now&&down>rejectedStart){
                // Another blocked gesture may arrive before the earlier UP.
                sideStart=0;
                rejectedStart=down;
            }
            return !rejectSideCopy;
        }
        long sideDownTime(){return sideStart;}
        boolean allowSideCopy(){return !rejectSideCopy;}
        boolean fresh(int slot,long down,long now){
            if(down<=seen[slot]||down<=since||down>now||now-down>1000)return false;
            seen[slot]=down;
            return true;
        }
    }
    enum Edge {IGNORE, PRESS, RELEASE, CANCEL}
    /** A down rejected during setup stays rejected through duplicate callbacks until release. */
    static final class Switch {
        private boolean held,accepted;
        Edge change(boolean down,boolean allow){
            if(held==down)return Edge.IGNORE;
            held=down;
            if(down){
                accepted=allow;
                return allow?Edge.PRESS:Edge.IGNORE;
            }
            if(!accepted)return Edge.IGNORE;
            accepted=false;
            return allow?Edge.RELEASE:Edge.CANCEL;
        }
        boolean held(){return held;}
        void clear(){held=false;accepted=false;}
    }
}
