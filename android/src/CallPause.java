package local.relay.voice;

import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/** Observe audio ownership without requesting phone state or reading caller details. */
final class CallPause {
    interface Observer {
        AudioManager manager();
        java.util.concurrent.Executor executor();
        void changed(boolean active);
    }
    private final Main ui;
    private final Observer observer;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Runnable check=this::sync;
    private volatile AudioManager manager;
    AudioManager service(){return manager;}
    private Runnable unregister;
    // A queued interruption permanently invalidates the current press, even
    // if the system is back in normal mode by the next microphone read.
    static final class PressGuard implements java.util.function.BooleanSupplier {
        public boolean getAsBoolean(){return clear();}
        private volatile boolean interrupted,failed;
        // Listener delivery can precede main-thread dispatch by a whole call.
        private volatile long interruptedThrough=-1;
        private volatile boolean normalReported; // Writes under the CallPause lock.
        boolean clear(){return !interrupted&&!failed;}
    }
    private volatile PressGuard guard=new PressGuard();
    private PressGuard recoveredFrom;
    private long recoveredStart;
    // A second call can interrupt a hangup read while the first call
    // already owns the guard. The interrupted bit alone cannot show that.
    private volatile long interruptions;
    private final Runnable workerCall=()->{if(guard.interrupted)workerInterrupted();};
    PressGuard pressGuard(){return guard;}
    // Bind to this generation only. Do not retain a screen via CallPause.
    java.util.function.BooleanSupplier playbackGuard(){return guard;}
    PressGuard transfer(PressGuard previous){
        return previous!=null&&!previous.clear()?previous:guard;
    }
    private long nextCheck,nextRegistration,retryAt,checkUptime;
    private int registrationFailures;
    private static final long[] RETRY_MS={1000,4000,16000,60000};
    private volatile boolean closed,unknown;
    private int failures,callChecks,legacyChecks;
    volatile boolean active;
    // A failed read can finish after an entire phone call. Bind the
    // queued failure to the same audio generation as the worker read.
    private Runnable failureFor(long generation){
        return ()->{if(!closed&&!active&&generation==epoch)unavailable();};
    }
    private volatile Runnable lostMode=failureFor(0);
    // A Bluetooth callback can sit on the main queue across both ends of a call.
    volatile long epoch;
    CallPause(Main ui){this.ui=ui;observer=null;}
    CallPause(Observer observer){ui=null;this.observer=observer;}
    void start(){sync();}
    // Opening the screen can coincide with a pending hangup or service retry.
    void resume(){
        if(unknown)recoverIfDue();
        // Rejoin can beat a queued ring after an unreported hangup. Retire
        // the interrupted gesture before sampling so the late ring checks
        // current ownership instead of pausing the recovered session.
        else if(!active&&guard.interrupted)workerInterrupted();
        else sample(true);
    }
    private boolean attach(){
        if(manager==null){
            try{manager=observer!=null?observer.manager():ui.getSystemService(AudioManager.class);}
            catch(RuntimeException unavailable){return false;}
            if(manager==null)return false;
        }
        // Retry a transient subscription failure on the next eligible mode
        // sample. No extra timer when the handset is sitting idle.
        if(Build.VERSION.SDK_INT>=31&&unregister==null&&SystemClock.elapsedRealtime()>=nextRegistration){
            try{unregister=Modern.watch(this);}
            catch(SecurityException denied){nextRegistration=Long.MAX_VALUE;}
            catch(RuntimeException unavailable){
                nextRegistration=SystemClock.elapsedRealtime()+RETRY_MS[registrationFailures];
                registrationFailures=Math.min(RETRY_MS.length-1,registrationFailures+1);
            }
        }
        return true;
    }
    @android.annotation.TargetApi(31)
    private static final class Modern {
        private static final class Listener implements AudioManager.OnModeChangedListener {
            private volatile CallPause owner;
            private java.util.concurrent.Executor executor;
            Listener(CallPause pause){
                executor=pause.observer!=null?pause.observer.executor():pause.ui.getMainExecutor();
            }
            synchronized void bind(CallPause pause){
                owner=pause;
                if(pause==null)executor=null;
            }
            public void onModeChanged(int mode){
                long received=SystemClock.elapsedRealtime();
                long sent;
                java.util.concurrent.Executor target;
                synchronized(this){
                    CallPause pause=owner;
                    if(pause==null)return;
                    target=executor;
                    synchronized(pause){
                        sent=pause.epoch;
                        if(mode!=AudioManager.MODE_NORMAL){
                            pause.interruptions++;
                            pause.guard.normalReported=false;
                            pause.guard.interruptedThrough=Math.max(received,pause.guard.interruptedThrough);
                            pause.guard.interrupted=true;
                        }else if(pause.guard.interrupted&&!pause.guard.normalReported&&
                                received>=pause.guard.interruptedThrough){
                            // Keep the first hangup boundary until a new interruption.
                            // Duplicate reports must not discard already queued speech.
                            pause.guard.normalReported=true;
                            pause.guard.interruptedThrough=received;
                        }
                    }
                }
                target.execute(()->{
                    CallPause pause=owner;
                    if(pause==null)return;
                    if(mode!=AudioManager.MODE_NORMAL&&!pause.active&&sent!=pause.epoch){
                        pause.sample(true);
                    }else pause.changed(mode,received);
                });
            }
        }
        // A service failure can arrive after Android has already installed
        // or removed the listener. Only retry this exact subscription. Keep
        // the retry independent of the screen and the replacement session.
        private static void remove(AudioManager manager,Listener listener,Handler handler,int attempt){
            try{manager.removeOnModeChangedListener(listener);}
            catch(IllegalArgumentException|SecurityException terminal){/* absent or denied */}
            catch(RuntimeException unavailable){
                if(attempt<2)handler.postDelayed(()->remove(manager,listener,handler,attempt+1),attempt==0?50:150);
            }
        }
        static Runnable watch(CallPause pause){
            Listener listener=new Listener(pause);
            AudioManager manager=pause.manager;
            Handler handler=pause.main;
            try{
                manager.addOnModeChangedListener(Runnable::run,listener);
            }catch(RuntimeException failure){
                listener.bind(null);
                remove(manager,listener,handler,0);
                throw failure;
            }
            listener.bind(pause);
            return ()->{
                listener.bind(null);
                remove(manager,listener,handler,0);
            };
        }
    }
    private void detach(){
        if(unregister!=null){
            try{unregister.run();}catch(RuntimeException ignored){}
            unregister=null;
        }
        manager=null;
    }
    void close(){
        // Serialize shutdown with worker posts. Detach outside this lock
        // because the mode listener can take its own lock before ours.
        synchronized(this){
            closed=true;
            main.removeCallbacks(check);
            main.removeCallbacks(lostMode);
            main.removeCallbacks(workerCall);
        }
        detach();
    }
    boolean modeNotifications(){return unregister!=null;}
    void sync(){sample(false);}
    private void sample(boolean keepDeadline){
        if(closed)return;
        // Rejoin or a new press can beat the posted worker failure.
        if(!active&&guard.failed){unavailable();return;}
        if(!attach()){unavailable();return;}
        long before;
        PressGuard observed;
        boolean alreadyEnded;
        synchronized(this){
            before=interruptions;
            observed=guard;
            alreadyEnded=observed.normalReported;
        }
        int mode;
        try{mode=manager.getMode();}
        catch(RuntimeException failure){unavailable();return;}
        // A busy read after a known hangup can discover a missed second
        // ring. A hangup delivered DURING that read is newer than the
        // snapshot. Keep its boundary for speech queued before dispatch.
        if(mode!=AudioManager.MODE_NORMAL){
            synchronized(this){
                if(guard==observed&&before==interruptions&&alreadyEnded==observed.normalReported){
                    guard.normalReported=false;
                    guard.interruptedThrough=SystemClock.elapsedRealtime();
                }
            }
        }
        // A working listener and mode read end this outage. A successful
        // fallback read alone must not reset a failing subscription's backoff.
        if(unregister!=null)registrationFailures=0;
        apply(mode!=AudioManager.MODE_NORMAL,false,before,keepDeadline);
    }
    // Handler time stops in deep sleep. On the next interaction move
    // the callback earlier by the time asleep, without adding an alarm.
    private void rebaseCheck(long remaining){
        long due=SystemClock.uptimeMillis()+remaining;
        if(due>=checkUptime)return;
        main.removeCallbacks(check);
        checkUptime=due;
        main.postDelayed(check,remaining);
    }
    private void recoverIfDue(){
        if(closed||!active)return;
        long remaining=retryAt-SystemClock.elapsedRealtime();
        if(remaining>0)rebaseCheck(remaining);
        else{
            nextCheck=SystemClock.elapsedRealtime()+250;
            sync();
        }
    }
    // A new PTT edge can precede the mode callback or fall inside the
    // legacy receive cache. Check once before reserving a destination.
    boolean pressBlocked(){
        if(closed)return true;
        if(active||unknown){
            recoverIfDue();
            return true; // Never promote the interrupted gesture to a fresh press.
        }
        nextCheck=SystemClock.elapsedRealtime()+250;
        sync();
        return closed||active||!guard.clear();
    }
    // A release is a safe point to recover a missed hangup. Never turn
    // the interrupted hold into another press or bypass outage backoff.
    void released(){
        if(unknown)recoverIfDue();
        else if(active&&!closed)sample(true);
        // A hardware UP can beat the main-thread ringtone callback.
        // Retire the old gesture before checking for a missed hangup.
        else if(guard.interrupted)workerInterrupted();
    }
    boolean blockedForAudio(Handoff.Tail tail,boolean ending,PressGuard queued){
        return blockedForAudio(tail,ending,queued,Long.MIN_VALUE);
    }
    boolean blockedForAudio(Handoff.Tail tail,boolean ending,PressGuard queued,long arrived){
        if(ending||queued==null)return blockedForAudio(tail,ending);
        // A healthy handoff changes guards too. Only a revoked guard makes
        // a queued packet stale. A new caller may already have several frames
        // queued after the hangup callback but before the main thread ran.
        PressGuard current=guard;
        if(queued!=current&&!queued.clear()&&
            (queued!=recoveredFrom||queued.failed||arrived<recoveredStart))return true;
        // Still sample ownership so a missed hangup can recover on this burst.
        boolean blocked=blockedForAudio(tail,false);
        // Sampling can retire a second call that interrupted a different
        // guard while a post-hangup packet from the first was still queued.
        if(blocked||(current!=queued&&!current.clear())||
            (queued.interruptedThrough>=0&&arrived<=queued.interruptedThrough))return true;
        // If Android missed hangup, the first admitted packet established
        // recovery. Keep its queued successors without reviving older audio.
        if(queued==current&&queued==recoveredFrom&&arrived>=0&&recoveredStart==Long.MAX_VALUE)
            recoveredStart=arrived;
        return false;
    }
    boolean blockedForAudio(Handoff.Tail tail,boolean ending){
        // Android can miss either edge of a call. Check ownership once before
        // admitting the first packet, including on devices with a registered
        // listener. Never reopen a skipped fragment or bypass outage backoff.
        if(!active&&!closed&&!guard.clear()){
            // A burst beat the queued mode notification. Drop the interrupted
            // fragment and recheck ownership before admitting the next caller.
            boolean fresh=tail.fresh();
            workerInterrupted();
            return !fresh||closed||active||!guard.clear();
        }
        if(active&&tail.skipping()){
            // Packets can resume before the uptime timer after deep sleep.
            // Recover phone ownership without admitting the interrupted tail.
            recoverIfDue();
            return true;
        }
        if(unknown){recoverIfDue();return active||closed||!guard.clear();}
        if(!closed&&!ending&&tail.fresh()){
            nextCheck=SystemClock.elapsedRealtime()+250;
            sample(true);
            // A worker can revoke playback during getMode(), before its
            // queued interruption has updated the main thread's active flag.
            return active||closed||!guard.clear();
        }
        return blocked();
    }
    // Older releases have no mode callback. Sample on use, never poll while idle.
    boolean blocked(){
        // Repeated hardware reports must not bypass the in-call timer on
        // phones without a mode listener. Release and fresh speech still
        // sample immediately. An overdue check cannot promote this edge.
        if(active||unknown){recoverIfDue();return true;}
        if(!closed&&unregister==null&&SystemClock.elapsedRealtime()>=nextCheck){
            nextCheck=SystemClock.elapsedRealtime()+250;
            sample(true);
        }
        return active||closed||!guard.clear();
    }
    // A worker can catch a short call that has ended by the time the
    // main queue runs. Invalidate that gesture before sampling again.
    void workerInterrupted(){
        if(closed||active)return;
        if(guard.failed){unavailable();return;}
        apply(true,false);
        // The immediate ownership read is not the first timed check.
        // Keep the one-second deadline if the call is still active.
        sample(true);
    }
    // Revoke this worker's hold and playback immediately, before a
    // service transfer can copy them. An old read cannot pause a new call.
    private synchronized void failedRead(PressGuard observed){
        observed.failed=true;
        if(!closed&&!active&&observed==guard)main.post(lostMode);
    }
    private synchronized void interruptedRead(PressGuard observed){
        // Invalidate the old press even if the screen or service has moved on.
        // A queued receive can beat workerCall after a short phone call.
        // Preserve any explicit hangup that raced this worker read.
        if(!observed.normalReported)observed.interruptedThrough=SystemClock.elapsedRealtime();
        observed.interrupted=true;
        if(!closed&&!active&&observed==guard&&!main.hasCallbacks(workerCall))
            main.post(workerCall);
    }
    boolean audioFree(AudioManager audio){
        PressGuard observed=guard;
        if(closed||active||!observed.clear())return false;
        try{
            if(audio==null){failedRead(observed);return false;}
            if(audio.getMode()==AudioManager.MODE_NORMAL)return !closed&&!active&&observed.clear();
        }catch(RuntimeException failure){
            failedRead(observed);
            return false;
        }
        // A worker may beat both the main queue and the mode listener.
        // Invalidate only the audio generation that started this binder read.
        interruptedRead(observed);
        return false;
    }
    String reason(){return unknown?"Audio service unavailable":"Call in progress";}
    boolean unavailableNow(){return unknown;}
    private void changed(int mode,long received){
        if(closed)return;
        // An earlier call can finish while a second one is starting.
        // Never release the pause from an old queued notification alone.
        // Repeated mode changes during one call must not postpone a
        // scheduled hangup check or restart the one-second polling phase.
        if(mode==AudioManager.MODE_NORMAL){
            if(active)sample(true);
            // A hangup can reach the main queue before the ringing task.
            // Retire the interrupted hold and verify current ownership now.
            // The late ring will see the new epoch and recheck the mode.
            else if(guard.interrupted)workerInterrupted();
        }else if(!active){
            // A queued ring invalidates PTT immediately. Count time on the
            // executor (including deep sleep) toward the first hangup check.
            // Retire the old press before sampling, even if already overdue.
            long generation=epoch;
            apply(true,false);
            if(active&&!closed&&!unknown&&epoch==generation+1&&retryAt>received+FIRST_CHECK_MS){
                retryAt=received+FIRST_CHECK_MS;
                recoverIfDue();
            }
        }else{
            // A repeated call report can be the first event after sleep.
            // Honor the existing elapsed deadline even if the final mode
            // notification was lost. Never restart the polling cadence.
            recoverIfDue();
        }
    }
    private void unavailable(){
        // A dead AudioManager can continue to throw after the service returns.
        // Invalidate its queued callbacks before resolving it on the next retry.
        detach();
        apply(true,true);
    }
    // Use the same deadline for Handler delivery and the first interaction
    // after sleep. A missed call-end callback should not cost another full
    // polling interval when the screen stays locked.
    private static final long FIRST_CHECK_MS=1000L;
    private void scheduleCheck(long delay){
        checkUptime=SystemClock.uptimeMillis()+delay;
        retryAt=SystemClock.elapsedRealtime()+delay;
        main.postDelayed(check,delay);
    }
    private void updateChecks(boolean now,boolean failed){
        main.removeCallbacks(check);
        // A concurrent normal read must not consume a posted failure.
        if(now||active){
            main.removeCallbacks(lostMode);
            main.removeCallbacks(workerCall);
        }
        if(failed){
            // Back off during an outage, even if network audio keeps arriving.
            long delay=Math.min(30000L,250L<<failures);
            scheduleCheck(delay);
            failures=Math.min(7,failures+1);
        }else{
            failures=0;
            // A missing final callback must not leave a background session
            // paused forever. Handler checks do not wake a sleeping phone.
            if(!now)callChecks=legacyChecks=0;
            else if(unregister==null){
                // Keep short calls responsive. During long calls the next
                // fresh burst and interrupted key release still check immediately.
                scheduleCheck(legacyChecks<8?1000:legacyChecks==8?2000:4000);
                legacyChecks=Math.min(9,legacyChecks+1);
            }else{
                scheduleCheck(FIRST_CHECK_MS<<callChecks);
                callChecks=Math.min(3,callChecks+1);
            }
        }
    }
    private void apply(boolean now,boolean failed){
        apply(now,failed,interruptions,false);
    }
    private void apply(boolean now,boolean failed,long before,boolean keepDeadline){
        boolean entering;
        synchronized(this){
            // Commit a normal result under the same lock as the listener.
            // Never hold it during getMode() or when notifying UI/service.
            if(!now&&before!=interruptions)now=true;
            if(keepDeadline&&active&&!unknown&&now){
                // This sample covered any missed check during sleep. Leave the
                // Handler deadline intact and use its remaining time if the
                // handset sleeps again before that callback runs.
                long elapsed=SystemClock.elapsedRealtime();
                if(elapsed>=retryAt)
                    retryAt=elapsed+Math.max(1L,checkUptime-SystemClock.uptimeMillis());
                else rebaseCheck(retryAt-elapsed);
                return;
            }
            updateChecks(now,failed);
            entering=now&&!active;
            if(now)guard.interrupted=true;
            else if(active){
                recoveredFrom=guard;
                recoveredStart=guard.normalReported?guard.interruptedThrough+1:Long.MAX_VALUE;
                guard=new PressGuard();
            }
            if(now==active&&unknown==failed)return;
            unknown=failed;
            if(now!=active){
                if(!now)lostMode=failureFor(epoch+1);
                active=now;epoch++;
            }
        }
        if(observer!=null){observer.changed(now);return;}
        if(entering){
            ui.interruptDeviceSync();
            ui.rx.pauseForSwitch();
            ui.journal.stopPlayback();
            ui.dial.abort();
            ui.echo.reset();
            // Leave physical down edges latched until their matching release.
            if(ui.busy||ui.held)ui.cancel();
            ui.compass.dismissBearing();
        }
        if(!now){
            ui.echo.interruptInput();
            ui.watch.audioRestored();
        }
        ui.notice();
        if(ui.online||ui.diagnostic){
            ui.message(now?reason():ui.online?ui.listeningStatus():"Ready to record");
        }else ui.update();
    }
}
