package local.relay.voice;

import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.SystemClock;
import android.os.Looper;
import java.net.InetAddress;
import java.util.Set;

/** Reopen a previously confirmed route. The radio screen still owns cancellation. */
final class NetworkWatch {
    interface Background {
        Master reopen(Master previous,int destination,String record)throws Exception;
        void status(String message);
        void transmitPathChanged();
        void refreshPathStatus();
        default Master pendingSwitch(){return null;}
    }
    private Background background;
    void background(Background owner){
        background=owner;
        resume();
    }
    private boolean initial;
    private Master displacedLogin;
    // A login may still be in flight on the lost path. A fresh socket
    // selected by the same worker is allowed to complete normally.
    private Object displacedTransport;
    // Retain only the identity of the displaced transport across screen
    // changes. A replacement socket on the same worker can still succeed.
    private java.lang.ref.WeakReference<Object> lostSwitch;
    private Master pendingSwitch(){
        return ui!=null?ui.joining:background==null?null:background.pendingSwitch();
    }
    private static Object switchToken(Master pending){
        Object socket=pending.loginTransport();
        return socket==null&&pending.connected?pending:socket;
    }
    boolean staleSwitch(Master pending){
        if(lostSwitch==null||pending==null)return false;
        Object token=lostSwitch.get();
        return token!=null&&token==switchToken(pending);
    }
    private SpeechMove speechMove;
    // A new default may arrive while the old socket still carries speech.
    // Recheck only during this transition, with no additional wake lock.
    private final class SpeechMove implements Runnable {
        final Object origin;
        final Master session=owner;
        final Object originalTransport=session.loginTransport();
        final EchoLink link=session.el;
        final long until=SystemClock.elapsedRealtime()+180000;
        final Runnable fallback=()->finish();
        long drainUntil,openingUntil,openingVoice;
        long lastVoice(){
            return session.listener instanceof Pocket.Events?
                ((Pocket.Events)session.listener).speech.speechUntil:0;
        }
        void watchOpening(){
            session.openingEnded=ended;
            // The worker may have finished between sampling and registration.
            if(session.bufferedOpeningMillis()==0)ended.run();
        }
        long checkedDrain=-1;
        long echoDrain(){
            return session.listener instanceof Pocket.Events?
                ((Pocket.Events)session.listener).speech.drainUntil:0;
        }
        final Runnable ended=()->main.post(this::finishOpening);
        void finishOpening(){
            if(speechMove!=this||openingUntil==0||session.bufferedOpeningMillis()>0)return;
            openingUntil=0;
            if(session.openingEnded==ended)session.openingEnded=null;
            main.removeCallbacks(quiet);
            check();
        }
        final Runnable quiet=this::check;
        final Set<InetAddress> originalGateways;
        InetAddress originalSource;
        boolean sourceSeen;
        SpeechMove(Object origin,Set<InetAddress> gateways,Set<InetAddress> addresses){
            this.origin=origin;
            // Allow one opening per verified speech window.
            long opening=session.bufferedOpeningMillis();
            if(opening>0){
                openingVoice=lastVoice();
                openingUntil=SystemClock.elapsedRealtime()+opening;
            }
            // A network ID can return before Android reports its addresses.
            // Require router confirmation only if this socket had a known
            // gateway in its own address family before the detour.
            InetAddress source=session.localAddress();
            Set<InetAddress> known=null;
            if(source!=null)for(InetAddress ip:gateways){
                if(ip.getClass()==source.getClass()){known=gateways;break;}
            }
            originalGateways=known;
            // Network identity can survive renumbering, including on paths
            // without a reported gateway. Keep a witnessed socket address
            // across the detour until link properties confirm its return.
            sourceSeen=source!=null&&addresses.contains(source);
            originalSource=(known!=null||sourceSeen)?source:null;
        }
        boolean returned(){
            if(!origin.equals(route.currentPath()))return false;
            if(originalSource==null)return true;
            if(!originalSource.equals(session.localAddress())||!route.hasAddress(originalSource))return false;
            if(originalGateways==null)return true;
            for(InetAddress old:originalGateways)
                if(old.getClass()==originalSource.getClass()&&route.gateways().contains(old))return true;
            return false;
        }
        boolean defer(){
            if(session!=owner||!session.connected||session.stopRequested||session.cancelled||
               session.transmitting())return false;
            if(link!=null&&link.whenQuiet(this))return true;
            long now=SystemClock.elapsedRealtime();
            // Snapshot before checking the timer. A turn ending during the
            // check must retain its own chance to probe after playback.
            long completed=link==null?0:echoDrain();
            long left=quietUntil(now)-now;
            if(link!=null&&left<=0){
                // Wait until playback drains before spending this turn's one
                // packet interval on queued voice or BYE. Noise cannot renew it.
                // An entire turn can finish before the main queue runs again.
                // Its playback deadline advances even without a quiet callback.
                boolean pending=completed>checkedDrain&&link.pendingMedia();
                // A proxy frame may have become active speech during the probe.
                if(link.whenQuiet(this))return true;
                if(pending){
                    checkedDrain=completed;
                    drainUntil=SystemClock.elapsedRealtime()+80;
                }
                now=SystemClock.elapsedRealtime();
                left=quietUntil(now)-now;
            }
            // A second caller can be in the receiver's opening buffer as the
            // previous speaker expires. Only actual voice earns another wait.
            if(left<=0&&speechMove==this&&link==null){
                long voice=lastVoice();
                if(voice>openingVoice){
                    long opening=session.bufferedOpeningMillis();
                    if(opening>0){
                        openingVoice=voice;
                        openingUntil=now+opening;
                        watchOpening();
                    }
                    // Voice may have replaced the buffer during the probe.
                    left=quietUntil(now)-now;
                }
            }
            if(left<=0)return false;
            main.postDelayed(quiet,left);
            return true;
        }
        long quietUntil(long now){
            // A remote KEY can arrive before the first PCM block. The
            // peer still considers a keyed turn live through 1.5 s gaps.
            long keyed=Math.max(openingUntil,now+session.iaxHoldMillis());
            if(!(session.listener instanceof Pocket.Events))return Math.max(drainUntil,keyed);
            Pocket.Events events=(Pocket.Events)session.listener;
            // A second short turn may have started and ended inside the
            // previous playback tail, without a registered end callback.
            return link==null?Math.max(drainUntil,Math.max(keyed,events.speech.until(destination,now))):Math.max(drainUntil,events.speech.drainUntil);
        }
        void scheduleDeadline(){
            // Handler time pauses in deep sleep. Preserve the original elapsed
            // budget across service transfers and post teardown after restore.
            long now=SystemClock.elapsedRealtime();
            main.removeCallbacks(fallback);
            main.postDelayed(fallback,Math.max(0L,until-now));
            if(main.hasCallbacks(quiet)){
                long left=quietUntil(now)-now;
                main.removeCallbacks(quiet);
                if(now<until)main.postDelayed(quiet,Math.max(0L,left));
            }
        }
        void check(){
            if(speechMove==this&&(SystemClock.elapsedRealtime()>=until||!defer()))finish();
        }
        public void run(){
            // Called by the media worker. Count time already spent waiting
            // for the main queue, then recheck the speaker before moving.
            long end=SystemClock.elapsedRealtime()+500;
            main.post(()->{
                if(speechMove!=this)return;
                // Only a confirmed turn ending earns another reader check.
                checkedDrain=-1;
                drainUntil=end;
                check();
            });
        }
        void finish(){
            if(speechMove!=this)return;
            cancelMove();
            // A remote hangup marks the media offline before the directory
            // logout finishes. Let the worker report its actual reason.
            if(owner!=session||!owner.connected||owner.stopRequested||owner.cancelled)return;
            transportChanged(validationCredit());
        }
        long validationCredit(){
            // Count continuous validation during speech. Leave at least
            // 300 ms for teardown and inspect the old worker at retry time.
            return !origin.equals(route.currentPath())&&Destination.favorite(destination)&&
                route.attempts==0&&route.hold()==null?
                Math.min(RouteChange.SETTLE_MS-300,route.settledFor(SystemClock.elapsedRealtime())):0;
        }
    }
    private void cancelMove(){
        SpeechMove move=speechMove;
        if(move==null)return;
        speechMove=null;
        syncWake();
        if(move.session.openingEnded==move.ended)move.session.openingEnded=null;
        if(move.link!=null)move.link.forgetQuiet(move);
        main.removeCallbacks(move.quiet);
        main.removeCallbacks(move.fallback);
    }
    private boolean cancelReturnedMove(){
        if(speechMove==null||!speechMove.returned())return false;
        cancelMove();
        invalidatePress();
        return true;
    }
    private void defaultReplaced(Object origin,boolean stopped,Set<InetAddress> gateways,Set<InetAddress> addresses){
        if(stopWake!=null||main.hasCallbacks(retryWake))syncWake();
        if(stopped){
            // A gateway change can already be waiting for the caller to
            // finish when Android blocks or suspends the old default.
            // A stopped intermediate network says nothing about the caller.
            if(speechMove!=null&&speechMove.origin.equals(origin)){
                speechMove.finish();
                return;
            }
            if(origin==null&&speechMove==null){changed();return;}
        }
        replacement(stopped?null:origin,gateways,addresses,false);
    }
    private void replacement(Object origin,Set<InetAddress> gateways,Set<InetAddress> addresses,boolean routerOnly){
        if(speechMove!=null){
            if(!cancelReturnedMove()){
                // Replacing an intermediate blocked path resets its data hold.
                // PTT stays paused for speech, so no notice refreshes the lease.
                syncPower.run();
            }
            return;
        }
        if(origin!=null&&owner!=null&&owner.connected&&!owner.cancelled&&
           !owner.stopRequested&&!observeOnly&&!connecting()&&!route.waiting&&
           !backgroundSwitch&&pendingSwitch()==null&&(ui==null||ownsSession())){
            SpeechMove move=new SpeechMove(origin,gateways,addresses);
            if(move.defer()){
                speechMove=move;
                if(move.openingUntil>0)move.watchOpening();
                sleepOffset=sleepTime();
                syncWake();
                main.postDelayed(move.fallback,Math.max(0L,move.until-SystemClock.elapsedRealtime()));
                invalidatePress();
                return;
            }
        }
        // A router update already checked the candidate's own address family.
        if(routerOnly)ownerPathChanged();else transportChanged();
    }
    private Object lostPath;
    private Network wakeCandidate,provisionalPath;
    private boolean canFollowReplacement;
    private long offlineOffset,lastReplacementCheck;
    private void markOffline(){
        offlineOffset=sleepTime();
        lastReplacementCheck=SystemClock.elapsedRealtime();
    }
    private void queueReplacement(long offset,boolean interactive){
        // Never retry an ambiguous replacement without a new announcement.
        if(!monitoring||!route.waiting||!route.offline||monitorHold!=null||offlineOffset==Long.MAX_VALUE)return;
        if(offset<=offlineOffset&&(!interactive||SystemClock.elapsedRealtime()-lastReplacementCheck<1000))return;
        offlineOffset=offset;
        if(!main.hasCallbacks(confirmReplacement)){
            canFollowReplacement=true;
            main.post(confirmReplacement);
        }
    }
    private final Runnable confirmReplacement=this::checkReplacement;
    private void cancelReplacement(){
        main.removeCallbacks(confirmReplacement);
        wakeCandidate=null;
    }
    // Conflicting callbacks for another network make further snapshots
    // ambiguous for this outage, even across another sleep. Wait for an
    // explicit announcement. A fresh loss starts a new observation window.
    private void rejectReplacement(Network network){
        if(network.equals(lostPath))return;
        if(!route.offline&&(provisionalPath==null||network.equals(provisionalPath)))return;
        cancelReplacement();
        offlineOffset=Long.MAX_VALUE;
    }
    // A lost default can be followed by a missed onAvailable during sleep.
    // Confirm a different usable path twice, outside Android callbacks. Keep
    // the old reconnect deadline and no CPU lease while the reports settle.
    private void checkReplacement(){
        lastReplacementCheck=SystemClock.elapsedRealtime();
        Network candidate=wakeCandidate;
        wakeCandidate=null;
        if(!monitoring||!route.waiting||!route.offline||monitorHold!=null||!withinWindow())return;
        Network active;
        try{active=manager.getActiveNetwork();}
        catch(RuntimeException unavailable){return;}
        inspectReplacement(active,candidate);
    }
    private void inspectReplacement(Network active,Network candidate){
        if(active==null||active.equals(lostPath))return;
        if(candidate!=null&&!candidate.equals(active)){
            // The second snapshot found a new default. It counts as the
            // first sighting of that path, never as its confirmation.
            if(!canFollowReplacement)return;
            canFollowReplacement=false;
            candidate=null;
        }
        NetworkCapabilities caps;
        try{
            caps=manager.getNetworkCapabilities(active);
        }catch(RuntimeException unavailable){return;}
        if(caps==null||hardBlock(caps)||!usableOnWake(caps)||!withinWindow())return;
        if(candidate==null){
            wakeCandidate=active;
            main.postDelayed(confirmReplacement,250);
            return;
        }
        route.available(active);
        provisionalPath=active;
        updateCapabilities(active,caps);
        changed();
    }
    // The replacement was inferred from snapshots. It can disappear during
    // settling or login backoff without a corresponding loss notification.
    // Check only at dial time. An actual announcement supersedes the guess.
    private void refreshReplacement(){
        Network path=provisionalPath;
        provisionalPath=null;
        if(!path.equals(route.currentPath())||route.hasAnnouncement())return;
        Network active;
        try{
            active=manager.getActiveNetwork();
            if(path.equals(active)){
                NetworkCapabilities caps=manager.getNetworkCapabilities(path);
                if(caps!=null)updateCapabilities(path,caps);
                return;
            }
        }catch(RuntimeException unavailable){
            // A failed binder read alone is not evidence of a lost path.
            return;
        }
        // A null default may also indicate per-app restrictions. Return to
        // the same wait, preserving the original loss, deadline and attempts.
        if(route.missingDefault()){
            // A conflicting callback while settling still outranks a stale
            // snapshot on the next wake. Only a new loss resets that veto.
            if(offlineOffset!=Long.MAX_VALUE)markOffline();
            changed();
            // A second handoff can beat the deferred login while the phone
            // stays locked. Confirm one new default, never chase a flapping
            // route or reuse the explicitly lost network.
            if(canFollowReplacement&&offlineOffset!=Long.MAX_VALUE&&monitoring&&route.waiting&&route.offline&&withinWindow()){
                canFollowReplacement=false;
                inspectReplacement(active,null);
            }
        }
    }
    private void lostDefault(Object lost){
        lostPath=lost;
        markOffline();
        if(stopWake!=null||main.hasCallbacks(retryWake))syncWake();
        // A short-lived replacement can disappear before the original
        // socket finishes playing. Its loss says nothing about that socket.
        // Keep the existing speech deadline and PTT hold until quiet, a
        // confirmed return, or loss of the actual receive path.
        if(speechMove!=null&&!speechMove.origin.equals(lost))return;
        transportChanged();
    }
    private void transportChanged(){transportChanged(0);}
    private void transportChanged(long credit){
        Master pending=pendingSwitch();
        if(pending!=null)lostSwitch=new java.lang.ref.WeakReference<>(switchToken(pending));
        ownerPathChanged(credit);
    }
    private void ownerPathChanged(){ownerPathChanged(0);}
    private void ownerPathChanged(long credit){
        if(initial&&owner!=null){
            if(owner.connected)displacedLogin=owner;
            else displacedTransport=owner.loginTransport();
        }
        changed(credit);
    }
    // One DMR socket can change groups without logging in again. Keep the
    // old recovery destination until the worker confirms the new filter.
    private int tuning;
    boolean keepTune(Master client,int next){
        if(ui==null||client==null||owner!=client||!ui.online||
            client.parrot||client.stopRequested||connecting()||route.waiting||
            destination!=ui.groups.selected||next==destination||!Destination.valid(next)||
            Destination.reconnect(destination,next))return false;
        // A transport failure can close the worker just before Activity
        // destruction. Pocket will claim its queued result or retain the
        // original session for the bounded close-report interval.
        if(client.cancelled||!client.connected)return !observeOnly&&route.attempts<3;
        tuning=next;
        startWindow();
        return true;
    }
    private boolean displacedDuringSwitch,backgroundSwitch;
    void holdSwitch(){
        backgroundSwitch=true;
        monitorSwitch();
    }
    void monitorSwitch(){
        // EchoLink must close the first registration before placing the next.
        if(owner==null){owner=ui.master;observeOnly=true;}
        monitor();
    }
    void releaseSwitch(){backgroundSwitch=false;}
    // The pending favorite has a separate timeout from recovery of the
    // original session. Keep its elapsed deadline when ownership changes.
    private Runnable switchTimeout;
    private long switchUntil,switchDue=Long.MAX_VALUE;
    void scheduleSwitch(long until,Runnable timeout){
        if(switchTimeout!=null)main.removeCallbacks(switchTimeout);
        switchDue=Long.MAX_VALUE;
        switchTimeout=timeout;
        switchUntil=until;
        if(deadline==0&&speechMove==null)sleepOffset=sleepTime();
        syncWake();
        rearmSwitch();
    }
    // A candidate has its own timeout. Its expiry must leave a working
    // previous destination alone, even after preparing an alternate route.
    void startSwitch(Master candidate){
        rearmSwitch();
        if(switchTimeout!=null&&SystemClock.elapsedRealtime()<switchUntil)candidate.start();
        else candidate.discardUnstarted();
    }
    void cancelSwitchTimeout(){
        if(switchTimeout==null)return;
        main.removeCallbacks(switchTimeout);
        switchTimeout=null;
        switchUntil=0;
        syncWake();
    }
    private void rearmSwitch(){
        if(switchTimeout==null)return;
        switchDue=armEarlier(switchTimeout,switchDue,switchUntil-SystemClock.elapsedRealtime());
    }
    // An unconfirmed account can time out on screen but cannot be
    // transferred to the service before its first successful login.
    private static boolean transferable(Master client,String record){
        return client!=null&&(client.star!=null||client.m17!=null||client.ysf!=null||
            client.nxdn!=null||client.p25!=null||record!=null&&!record.isEmpty());
    }
    boolean keepInitial(Master client,String record){
        return transferable(client,record)&&beginInitial(client,record);
    }
    boolean beginInitial(Master client,String record){
        if(owner!=null||ui==null||client==null||client.cancelled||client.parrot)return false;
        int selected=ui.groups.selected;
        if(selected==Destination.M17_ECHO||!client.target().equals(Destination.target(selected)))return false;
        owner=client;destination=selected;saved=record;initial=observeOnly=true;
        monitor();startWindow();
        return true;
    }
    // A silent initial IAX route may have a different address. Preserve the
    // elapsed deadline and block late replies from the displaced worker.
    boolean initialRoute(Master client){
        return initial&&owner==client&&!client.stopRequested&&!client.cancelled&&
            !client.connected&&route.hold()==null&&withinWindow();
    }
    void advanced(Master previous,Master next){
        if(initial&&owner==previous)owner=next;
    }
    // A queued login can run before the Handler timeout after deep sleep.
    // Check elapsed time before either owner commits any session state.
    boolean acceptsLogin(Master client){
        // A worker can post online and close before the main queue runs.
        // Leave the retry budget and any previous channel intact until
        // the queued failure tells the current owner how to recover.
        if(client==null||!client.connected||client.cancelled||client.stopRequested)return false;
        if(staleSwitch(client))return false;
        if(tuning!=0&&!client.receivingOn(tuning))return false;
        if(closingUntil!=0||route.waiting||connecting()&&(owner!=client||!withinWindow()))return false;
        if(initial&&(displacedLogin==client||
                displacedTransport!=null&&displacedTransport==client.loginTransport())){
            // Authentication succeeded. Reopen through the normal bounded
            // recovery path before the screen or service can expose PTT.
            if(!transferable(client,saved)){
                stopWith("Network changed • tap Connect to try again");
                return false;
            }
            observeOnly=false;
            cancelTimers();route.confirmed(SystemClock.uptimeMillis());
            changed();
            return false;
        }
        return true;
    }
    boolean linked(Master client){
        if(ui!=null||background==null||owner!=client||!acceptsLogin(client))return false;
        if(initial)observeOnly=false;
        if(tuning!=0&&tuning!=destination){
            route.clearFailureHistory();
            destination=tuning;
        }
        cancelTimers();route.confirmed(SystemClock.uptimeMillis());return true;
    }
    private Main ui;
    private ConnectivityManager manager;
    private Runnable interrupted,expired;
    // Main thread only. Keep the application callback and the original deadline.
    // No Activity or plaintext credential is needed while the screen is absent.
    void detach(Runnable waiting,Runnable timeout){
        ui=null;background=null;interrupted=waiting;expired=timeout;
    }
    void attach(Main next){
        ui=next;background=null;interrupted=expired=null;
        resume();
    }
    // The timer belongs to this route. Moving between the service and
    // Activity must neither postpone a retry nor restart validation.
    void resume(){
        // Owner return can recover a missed subscription immediately.
        if(stopWake==null)syncWake();
        rearmSwitch();
        resumeMonitor();
        if(ui!=null)queueParkedPathCheck();
        if(speechMove!=null)speechMove.scheduleDeadline();
        // Handler uptime stops in deep sleep, even while a login is already
        // in flight. Only re-arm existing deadlines. Post expired work so
        // ownership and the screen finish restoring before teardown.
        if(!route.waiting){
            queueInteractiveValidation();
            if(deadline!=0&&withinWindow())rearmClose();
            return;
        }
        // Owner restoration can race SCREEN_ON or be the only wake signal.
        // Keep an in-flight confirmation until an actual path change.
        if(route.offline||route.waitingOnCapabilities())queueInteractiveValidation();
        if(retryAt==0||ui!=null&&!ownsSession()){changed();return;}
        pendingStatus=null; // Refresh the new owner's screen or notification.
        checkPath(true);
    }
    private long failureUptime(Master client){
        // Keep the retry budget based on usable media, even when EchoLink
        // waits for directory logout before reporting its final result.
        if(client.el!=null){
            long ended=client.el.mediaEndedUptime;
            if(ended>=0)return ended;
        }
        if(client.listener instanceof Pocket.Events){
            long at=((Pocket.Events)client.listener).failedUptime();
            if(at>=0)return at;
        }
        return SystemClock.uptimeMillis();
    }
    boolean recoverable(Master client,String reason){
        return !observeOnly&&client!=null&&owner==client&&reason!=null&&RouteChange.retryable(reason)
            &&route.attempts<3&&(speechMove!=null||route.failureAttempts(failureUptime(client))<3);
    }
    // A socket error can beat the speech drain timer. Reuse only time
    // validated on the replacement path, just as on a normal speech end.
    private void retryFailedSession(){
        if(route.waiting)return;
        if(speechMove==null)route.failed(failureUptime(owner));
        changed(speechMove!=null&&speechMove.session==owner?speechMove.validationCredit():0);
    }
    boolean detachedFailure(Master client,String reason){
        if(ui!=null||!recoverable(client,reason))return false;
        if(!finishClosing())return false;
        retryFailedSession();
        return true;
    }
    private final Handler main=new Handler(Looper.getMainLooper());
    // Android can retain a callback when unregister throws. Hand it a
    // detachable forwarder, never an object that captures the Activity.
    // Registration, callbacks and teardown all run on the main handler.
    static final class PathCallback extends ConnectivityManager.NetworkCallback {
        private ConnectivityManager.NetworkCallback events;
        PathCallback(ConnectivityManager.NetworkCallback events){this.events=events;}
        boolean attached(){return events!=null;}
        void detach(){events=null;}
        @Override public void onAvailable(Network next){
            if(events!=null)events.onAvailable(next);
        }
        @Override public void onLost(Network old){
            if(events!=null)events.onLost(old);
        }
        @Override public void onBlockedStatusChanged(Network network,boolean blocked){
            if(events!=null)events.onBlockedStatusChanged(network,blocked);
        }
        @Override public void onCapabilitiesChanged(Network network,NetworkCapabilities caps){
            if(events!=null)events.onCapabilitiesChanged(network,caps);
        }
        @Override public void onLinkPropertiesChanged(Network network,android.net.LinkProperties links){
            if(events!=null)events.onLinkPropertiesChanged(network,links);
        }
    }
    // A failed unregister may leave a callback consuming Android's network
    // request quota. Only retain the application service and detached token.
    // Handler delays use uptime and neither wake the phone nor reopen a path.
    private static final long[] CLEANUP_DELAYS={250,2000,10000};
    private static void unregister(Handler handler,ConnectivityManager service,
                                   ConnectivityManager.NetworkCallback token,int attempt){
        try{service.unregisterNetworkCallback(token);}
        catch(IllegalArgumentException|SecurityException terminal){
            // Already gone, never registered, or permission denied.
        }catch(RuntimeException unavailable){
            if(attempt<CLEANUP_DELAYS.length)
                handler.postDelayed(()->unregister(handler,service,token,attempt+1),CLEANUP_DELAYS[attempt]);
        }
    }
    private PathCallback callback;
    private PathCallback detachCallback(){
        PathCallback old=callback;
        callback=null;
        if(old!=null)old.detach();
        return old;
    }
    private RouteChange route=new RouteChange();
    private Master owner;
    private String saved;
    // A waiting worker may no longer have a screen listener after a second
    // handoff. The route owns the sealed profile until cancellation.
    String savedLogin(Master client){
        return client!=null&&owner==client&&(initial||!observeOnly)?saved:null;
    }
    private int destination;
    int confirmedDestination(){return destination;}
    private boolean monitoring,observeOnly;
    // Keep only application context while registration is pending. These
    // short Handler retries neither wake a sleeping phone nor redial a peer.
    private java.util.function.Supplier<ConnectivityManager> connectivity;
    private static final long[] MONITOR_DELAYS={1000,4000,16000};
    private int monitorFailures;
    private final Runnable retryMonitor=this::registerMonitor;
    private long monitorDue;
    // Only while reconnecting on a missing, captive or suspended default.
    // Handler uptime never wakes the phone. Recheck the path even when the
    // registration throttle still applies, within the original login window.
    private static final long HOLD_CHECK_MS=10000,FINAL_LOGIN_MS=15000;
    private long holdDue;
    private final Runnable recheckHold=this::recheckHold;
    private void recheckHold(){
        if(monitorHold==null||!route.waiting||!withinWindow())return;
        resumeMonitor();
        releaseMonitorWait();
    }
    private boolean monitorDenied;
    private void resumeMonitor(){
        if(owner==null||connectivity==null||callback!=null||monitorDenied)return;
        long left=monitorDue-SystemClock.elapsedRealtime();
        // The timed retries use uptime. Count deep sleep on return, without
        // acquiring a lock or scheduling an alarm to wake the phone.
        main.removeCallbacks(retryMonitor);
        if(left<=0)registerMonitor();
        else if(monitorFailures<=MONITOR_DELAYS.length)main.postDelayed(retryMonitor,left);
        else rearmHold();
    }
    private void rearmHold(){
        if(main.hasCallbacks(recheckHold)){
            main.removeCallbacks(recheckHold);
            main.postDelayed(recheckHold,Math.max(0L,holdDue-SystemClock.elapsedRealtime()));
        }
    }
    // A failure can be queued ahead of the Handler timeout across deep sleep.
    // Returning to the activity must not extend the service's switch budget.
    boolean mayRetrySwitch(long until){
        return SystemClock.elapsedRealtime()<until&&transmitHold()==null;
    }
    // A blocked default path can outlive a PTT gesture but clear before
    // the peer times out. Keep the receiver and discard the gesture.
    String transmitHold(){
        if(speechMove!=null)return "Network changed • finishing incoming audio";
        return owner==null?null:route.hold();
    }
    private void invalidatePress(){
        // Every connected transport uses Master.freshAck(). IAX checks
        // the original probe send time, including Node and WT sessions.
        if(owner!=null&&owner.connected)owner.requireAckAfter(SystemClock.elapsedRealtime());
        if(ui!=null&&ui.master==owner&&ui.online)ui.transmitPathChanged();
        else if(background!=null)background.transmitPathChanged();
    }
    private final Runnable syncPower;
    NetworkWatch(Main ui){this(ui,()->{});}
    NetworkWatch(Main ui,Runnable syncPower){this.ui=ui;this.syncPower=syncPower;}
    private long retryAt,backoffUntil,validationStarted;
    private String monitorHold;
    // A failed capabilities read is not evidence that the last observed
    // data suspension or portal has cleared. Only retain one same-path check.
    private Network blockedDefault;
    private String blockedReason;
    private void forgetBlock(){blockedDefault=null;blockedReason=null;}
    private long monitorSleepOffset,lastParkedCheck;
    // Screen-on and owner return can arrive together, or without CPU sleep.
    // Check once on a fresh event without moving the passive fallback timer.
    private void queueParkedPathCheck(){
        if(monitorHold==null||connectivity==null||main.hasCallbacks(checkParkedPath))return;
        if(sleepTime()>monitorSleepOffset||SystemClock.elapsedRealtime()-lastParkedCheck>=1000)
            main.post(checkParkedPath);
    }
    private final Runnable checkParkedPath=this::checkParkedPath;
    // While Android cannot register the listener, no capability callback
    // will release a parked login. On wake, accept only positive evidence
    // of recovery. Keep the original timers if the snapshot is inconclusive.
    private void checkParkedPath(){
        if(monitorHold==null||!route.waiting||connectivity==null||!withinWindow())return;
        monitorSleepOffset=sleepTime();
        lastParkedCheck=SystemClock.elapsedRealtime();
        NetworkCapabilities caps;
        try{
            ConnectivityManager cm=connectivity.get();
            Network active=cm==null?null:cm.getActiveNetwork();
            if(active==null)return;
            caps=cm.getNetworkCapabilities(active);
        }catch(RuntimeException unavailable){return;}
        if(caps!=null&&!hardBlock(caps)&&usableOnWake(caps)&&withinWindow()){
            forgetBlock();
            releaseMonitorWait();
        }
    }
    private boolean restingForValidation;
    private final Runnable retry=this::retryDue;
    private void refreshPathPower(){syncPower.run();}
    private final Runnable refreshPower=this::refreshPathPower;
    private final Runnable expire=()->{
        if(expired!=null)expired.run();
        else stopWith("Connection lost • tap Connect to try again");
    };
    private void cancelAttempt(){
        backoffUntil=0;
        clearPathTimer();
    }
    private void clearPathTimer(){
        main.removeCallbacks(afterHangup);
        forgetBlock();
        main.removeCallbacks(wakeValidation);
        main.removeCallbacks(checkParkedPath);
        main.removeCallbacks(recheckHold);
        main.removeCallbacks(retry);
        blockedOnWake=null;monitorHold=null;restingForValidation=false;retryAt=0;pendingStatus=null;
    }
    // Network workers close audio and sockets before reporting the reason.
    // Carry that short interval across screen changes without guessing why
    // the connection ended. No PTT, new login or timer reset during the gap.
    private long closingUntil;
    private final Runnable missingReport=()->stopWith("Connection closed • tap Connect");
    boolean retain(Master client){
        if(initial&&(owner!=client||!transferable(client,saved)))return false;
        if(route.waiting)return true;
        if(client.stopRequested)return false;
        if(closingUntil!=0)return owner==client&&SystemClock.elapsedRealtime()<closingUntil;
        if(!client.cancelled&&(client.connected||connecting()))return true;
        if(observeOnly||owner!=client||route.attempts>=3)return false;
        awaitClose();
        return true;
    }
    private void awaitClose(){
        startWindow();
        long now=SystemClock.elapsedRealtime();
        closingUntil=Math.min(deadline,now+5000);
        rearmClose();
    }
    private void rearmClose(){
        if(closingUntil==0)return;
        main.removeCallbacks(missingReport);
        main.postDelayed(missingReport,Math.max(0L,closingUntil-SystemClock.elapsedRealtime()));
    }
    private boolean finishClosing(){
        if(closingUntil==0)return true;
        if(SystemClock.elapsedRealtime()>=closingUntil)return false;
        main.removeCallbacks(missingReport);
        closingUntil=0;
        return true;
    }
    private java.util.function.Supplier<Runnable> listenForWake;
    private Runnable stopWake;
    private long deadline,sleepOffset;
    private static long sleepTime(){
        return SystemClock.elapsedRealtime()-SystemClock.uptimeMillis();
    }
    // Share one passive screen observer between connection deadlines and
    // missing network callbacks. A healthy linked session needs neither.
    private boolean powerRetry;
    void powerRetry(boolean pending){
        if(powerRetry==pending)return;
        powerRetry=pending;
        syncWake();
    }
    // A locked service may see neither an owner change nor a network
    // callback. Give a failed subscription one uptime retry, without an alarm.
    private final Runnable retryWake=this::retryWake;
    private long wakeRetryOffset;
    private void retryWake(){
        // The screen may already have woken before this callback ran.
        rearmSwitch();
        if(speechMove!=null)speechMove.scheduleDeadline();
        if(!withinWindow())return;
        // Registration can miss the only wake event. Rebase elapsed deadlines
        // even if the second registration fails. Do not start another observer
        // retry or redial inline while the service is restoring ownership.
        rearmClose();
        syncWake(false);
        long offset=sleepTime();
        if(offset>wakeRetryOffset){
            // The network may have recovered before we could observe the screen.
            queueWakeValidation(offset);
            // A failed screen subscription can also hide the wake from
            // the pending network registration. Rebase only an existing
            // retry, preserving its budget and keeping registration queued.
            if(main.hasCallbacks(retryMonitor)){
                main.removeCallbacks(retryMonitor);
                main.postDelayed(retryMonitor,Math.max(0L,monitorDue-SystemClock.elapsedRealtime()));
            }else rearmHold(); // The monitor budget may already be exhausted.
            if(route.waiting&&!waitingForPath())checkPath(true);
            if(powerRetry)syncPower.run();
        }
    }
    private void syncWake(){syncWake(true);}
    private void syncWake(boolean allowRetry){
        if(powerRetry||deadline!=0||speechMove!=null||connectivity!=null||switchTimeout!=null||liveCapabilityHold()){
            if(stopWake==null&&listenForWake!=null){
                stopWake=listenForWake.get();
                if(stopWake!=null)main.removeCallbacks(retryWake);
                else if(allowRetry&&!main.hasCallbacks(retryWake)){
                    wakeRetryOffset=sleepTime();
                    main.postDelayed(retryWake,1000);
                }
            }
        }else{
            main.removeCallbacks(retryWake);
            if(stopWake!=null){stopWake.run();stopWake=null;}
        }
    }
    // A hotspot, captive portal or suspended data connection can recover
    // without another capability callback. Check once after sleep,
    // behind already queued events. Keep the original fallback for
    // missing or stale snapshots.
    // Any network event can rebase the retry timers, including onLost
    // for an old path. Only a wake, restored access or fresh capabilities
    // for the current path should consume this sleep's validation check.
    private long validationSleepOffset,linkSleepOffset;
    private boolean linkOnlyCheck;
    private Network blockedOnWake;
    private static boolean hardBlock(NetworkCapabilities caps){
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
    }
    // A single wake snapshot can be stale. Confirm a hard block only
    // at the existing final retry, without polling or extending backoff.
    private boolean stillBlockedOnWake(){
        Network path=blockedOnWake;
        blockedOnWake=null;
        if(path==null||!monitoring||!path.equals(route.currentPath()))return false;
        NetworkCapabilities caps;
        try{
            if(!path.equals(manager.getActiveNetwork()))return false;
            caps=manager.getNetworkCapabilities(path);
        }catch(RuntimeException unavailable){return false;}
        if(caps==null||!hardBlock(caps))return false;
        updateCapabilities(path,caps);
        return route.hold()!=null;
    }
    private final Runnable wakeValidation=()->checkWakeValidation(linkOnlyCheck);
    // A live socket may survive suspended data or a sign-in page. If Android
    // misses the clearance callback, recheck the same path after sleep.
    // Explicit per-app blocks still require Android's unblock notification.
    private boolean liveCapabilityHold(){
        return monitoring&&owner!=null&&!route.waiting&&!connecting()&&route.waitingOnCapabilities();
    }
    private boolean needsWakeValidation(){
        if(liveCapabilityHold())return true;
        return monitoring&&route.waiting&&monitorHold==null&&
            (route.waitingOnCapabilities()||restingForValidation&&route.hold()==null&&route.validating());
    }
    private void checkWakeValidation(boolean linkOnly){
        if(!needsWakeValidation()||!withinWindow())return;
        // A link update can precede usable data. Keep the screen/unblock
        // check available if the earlier link snapshot was inconclusive.
        lastPathCheck=SystemClock.elapsedRealtime();
        if(linkOnly)linkSleepOffset=sleepTime();
        else validationSleepOffset=sleepTime();
        String previousHold=route.hold();
        Network active;
        NetworkCapabilities caps;
        try{
            active=manager.getActiveNetwork();
            if(active==null||!active.equals(route.currentPath()))return;
            caps=manager.getNetworkCapabilities(active);
        }catch(RuntimeException unavailable){return;}
        if(caps==null)return;
        boolean blocked=hardBlock(caps);
        blockedOnWake=restingForValidation&&blocked?active:null;
        // A held path can change from captive to suspended while asleep
        // or vice versa. Refresh its reason and CPU policy without allowing
        // a dial. A previously unblocked path still needs final confirmation.
        if(blocked ? !route.waitingOnCapabilities() : !usableOnWake(caps))return;
        if(withinWindow()&&updateCapabilities(active,caps))pathChanged(previousHold);
    }
    private boolean usableOnWake(NetworkCapabilities caps){
        // A Direct IAX node can be local to the same Wi-Fi network. Match
        // the ordinary retry path without treating a LAN as public Internet.
        boolean localPath=Destination.iax(destination)&&caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        boolean validated=caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)&&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        return localPath||validated;
    }
    private void queueWakeValidation(long offset){
        queueWakeValidation(offset,false);
    }
    private void queueWakeValidation(long offset,boolean linkOnly){
        if(!linkOnly&&route.offline){
            queueReplacement(offset,false);
            return;
        }
        if(!needsWakeValidation()||offset<=validationSleepOffset||linkOnly&&offset<=linkSleepOffset)return;
        if(main.hasCallbacks(wakeValidation)){
            if(!linkOnly)linkOnlyCheck=false;
            return;
        }
        linkOnlyCheck=linkOnly;
        main.post(wakeValidation);
    }
    // A portal can keep the CPU awake while the display is off. Allow a
    // fresh screen event to reconcile even without elapsed deep sleep.
    // Do not poll, or override a capability callback already in the queue.
    private long lastPathCheck;
    private void queueInteractiveValidation(){
        long offset=sleepTime();
        if(route.offline){
            queueReplacement(offset,true);
            return;
        }
        // A suspended or captive link can lose its socket before the
        // display returns. A pending dial needs the same one-shot refresh
        // as a live session, even if the CPU never went to sleep.
        if(route.waitingOnCapabilities()&&needsWakeValidation()&&SystemClock.elapsedRealtime()-lastPathCheck>=1000){
            linkOnlyCheck=false;
            if(!main.hasCallbacks(wakeValidation))main.post(wakeValidation);
        }else queueWakeValidation(offset);
    }
    // A hardware edge can be the only wake signal while locked. Never
    // run a network lookup inline or preserve the press for a later login.
    void hardwareWake(){
        if(background!=null)recheckStalledPath();
    }
    // Hangup can be the only evidence that data resumed. If a recent
    // path event still throttles snapshots, retain one check until that
    // interval ends. This callback never reschedules itself.
    private final Runnable afterHangup=this::recheckStalledPath;
    // The modem can lag the audio service. Allow one more snapshot on
    // uptime, without waking the phone or extending the login deadline.
    private final Runnable dataSettled=this::recheckStalledPath;
    private void cancelHangupChecks(){
        main.removeCallbacks(afterHangup);
        main.removeCallbacks(dataSettled);
    }
    void audioRestored(){
        if(!waitingForPath()&&!liveCapabilityHold())return;
        if(!withinWindow())return;
        long offset=sleepTime(),last,observedSleep;
        if(monitorHold!=null){last=lastParkedCheck;observedSleep=monitorSleepOffset;}
        else if(route.offline){
            if(offlineOffset==Long.MAX_VALUE)return;
            last=lastReplacementCheck;observedSleep=offlineOffset;
        }else if(route.waitingOnCapabilities()){last=lastPathCheck;observedSleep=validationSleepOffset;}
        else return; // Explicit Android block requires an unblock callback.
        cancelHangupChecks();
        main.postDelayed(dataSettled,2000);
        long left=last+1000-SystemClock.elapsedRealtime();
        if(offset<=observedSleep&&left>0){
            main.postDelayed(afterHangup,left);
        }else recheckStalledPath();
    }
    private void recheckStalledPath(){
        if(!waitingForPath()&&!liveCapabilityHold())return;
        if(!withinWindow())return;
        queueInteractiveValidation();
        queueParkedPathCheck();
    }
    private void screenOn(){
        queueInteractiveValidation();
        if(deadline==0||SystemClock.elapsedRealtime()<deadline){
            resumeMonitor();
            queueParkedPathCheck();
        }
        networkWake();
        if(powerRetry)syncPower.run();
    }
    // A callback can wake a locked phone even when none of the network
    // flags changed. Rebase pending uptime timers only after elapsed sleep.
    private void networkWake(){
        if(deadline==0&&speechMove==null&&switchTimeout==null)return;
        long offset=sleepTime();
        if(offset<=sleepOffset)return;
        sleepOffset=offset;
        // An unchanged network hold has no dial timer to rebase. Only
        // preserve the elapsed deadline. The callback that changes the
        // hold will refresh the UI and power state after applying its data.
        if(waitingForPath())withinWindow();
        else if(route.waiting)checkPath(true);
        else resume();
    }
    private void cancelTimers(){
        // The modem check belongs to this session. A new default may
        // arrive suspended before Android finishes restoring its data.
        main.removeCallbacks(dataSettled);
        cancelMove();
        displacedLogin=null;displacedTransport=null;initial=false;tuning=0;main.removeCallbacks(missingReport);closingUntil=0;cancelAttempt();main.removeCallbacks(expire);deadline=0;expiryDue=Long.MAX_VALUE;
        syncWake();
    }
    // Handler delays exclude deep sleep. Keep the original elapsed deadline even
    // when a blocked path lets the CPU sleep. No wakeup alarm or polling.
    private long expiryDue=Long.MAX_VALUE;
    // Rebase after sleep, but never send an already due timeout to the
    // back of the main queue when more callbacks arrive in the same tick.
    private long armEarlier(Runnable task,long scheduled,long remaining){
        long due=SystemClock.uptimeMillis()+Math.max(0L,remaining);
        if(due>=scheduled)return scheduled;
        if(scheduled!=Long.MAX_VALUE)main.removeCallbacks(task);
        main.postAtTime(task,due);
        return due;
    }
    private boolean withinWindow(){
        if(deadline==0)return true;
        long left=deadline-SystemClock.elapsedRealtime();
        expiryDue=armEarlier(expire,expiryDue,left);
        return left>0;
    }
    private void startWindow(){
        if(deadline!=0)return;
        sleepOffset=sleepTime();
        long window=initial&&owner.el!=null?170000L:90000L;
        deadline=SystemClock.elapsedRealtime()+window;
        // A suspended live socket may already have scheduled its one retry.
        if(!main.hasCallbacks(retryWake))syncWake();
        withinWindow();
    }
    // Keep the CPU for login and shutdown deadlines. An already linked
    // socket can stay open without a CPU lease while Android blocks data.
    boolean canSleep(){
        // While the network is blocked, screen and service owners can
        // both park a pending dial. No alarm or polling during sleep.
        if(backgroundSwitch&&switchTimeout==null)return false;
        // A blocked replacement default says nothing about speech still
        // arriving over a different network. Keep the existing lease until
        // that turn drains, its path fails or the handoff deadline fires.
        if(speechMove!=null&&!speechMove.origin.equals(route.currentPath()))return false;
        return restingForValidation||waitingForPath()||!connecting()&&route.dataStopped();
    }
    boolean waitingForPath(){return route.waiting&&(monitorHold!=null||route.hold()!=null);}
    boolean waiting(){return route.waiting;}
    boolean connecting(){return initial||tuning!=0||closingUntil!=0||route.attempts>0&&!route.waiting;}
    private String pendingStatus;
    String notificationStatus(){
        return tuning!=0?"Joining":initial?"Connecting":pendingStatus==null?"Reconnecting":pendingStatus;
    }
    String notificationGroup(Master client){
        return tuning!=0?Destination.target(tuning):client.target();
    }
    String summary(){
        if(tuning!=0)return "Joining "+Destination.target(tuning);
        if(initial)return "Connecting to "+owner.target();
        return notificationStatus();
    }
    private void report(String message){
        boolean changed=!message.equals(pendingStatus);
        pendingStatus=message;
        if(ui==null){
            if(changed&&background!=null)background.status(message);
            return;
        }
        ui.message(message);
        if(changed)ui.notice();
    }
    void clear(){
        cancelSwitchTimeout();
        lostSwitch=null;displacedDuringSwitch=backgroundSwitch=false;
        powerRetry=false;connectivity=null;owner=null;cancelTimers();listenForWake=null;saved=null;route=new RouteChange();
        lostPath=null;offlineOffset=0;
        cancelPathCheck();
        main.removeCallbacks(verifyDefault);
        main.removeCallbacks(verifyMissing);
        main.removeCallbacks(refreshPower);
        main.removeCallbacks(recheckDefault);
        main.removeCallbacks(retryMonitor);monitorFailures=0;monitorDue=0;monitorDenied=false;
        ConnectivityManager.NetworkCallback old=detachCallback();
        if(monitoring&&old!=null)unregister(main,manager,old,0);
        monitoring=false;manager=null;background=null;interrupted=expired=null;
    }
    void confirmed(Master session,String record){
        confirmed(session,record,ui.groups.selected);
        monitor();
    }
    void confirmed(Master session,String record,int selected){
        backgroundSwitch=false;
        // One-time and Parrot sessions also need PTT interruption, without
        // retaining credentials or permitting automatic sign-in.
        observeOnly=session.parrot||!transferable(session,record);
        lostSwitch=null;displacedDuringSwitch=false;
        if(selected!=destination)route.clearFailureHistory();
        cancelTimers();route.confirmed(SystemClock.uptimeMillis());owner=session;destination=selected;saved=record;
    }
    private void monitor(){
        if(callback!=null||connectivity!=null||monitorDenied)return;
        var app=ui.getApplicationContext();
        listenForWake=()->ScreenWake.listen(app,this::screenOn);
        connectivity=()->app.getSystemService(ConnectivityManager.class);
        registerMonitor();
    }
    // Losing or replacing the default during registration can precede
    // Android's first callback. Reconcile once after login, then let the
    // subscription own updates. A late copy must not reset the retry.
    private boolean updateCapabilities(Network network,NetworkCapabilities caps){
        if(network.equals(blockedOnWake))blockedOnWake=null;
        route.wifi(network,caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)&&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN));
        boolean paused=!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED);
        boolean captive=caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
        boolean checking=caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)&&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        boolean changed=pathFlags(network,paused,captive,checking);
        if(network.equals(route.currentPath())){
            // A registration snapshot already accounts for all sleep up
            // to this point, even before the first capabilities callback.
            if(paused||captive)linkSleepOffset=sleepTime();
            lastPathCheck=SystemClock.elapsedRealtime();
            boolean validated=!checking&&caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            route.validation(validated,SystemClock.elapsedRealtime());
            // Losing Internet capability may leave all hold flags
            // unchanged. Restore the ordinary timer in that case too.
            if((!validated||route.hold()!=null)&&route.waiting&&retryAt>0&&retryAt<backoffUntil){
                retryAt=backoffUntil;
                changed=true;
            }
        }
        if(route.hasEarlyMoves()&&network.equals(route.currentPath()))resolveEarlyMoves(network);
        // A returning route may have already supplied the socket address
        // and gateway. Reconcile even when the block flags did not change.
        if(speechMove!=null&&owner!=null&&owner.connected&&route.watchesRouters(network))
            cancelReturnedMove();
        return changed;
    }
    private void resolveEarlyMoves(Network network){
        Master pending=pendingSwitch();
        if(pending!=null){
            Object token=switchToken(pending);
            if(route.originalRouters(token,pending.localAddress())!=null&&token==switchToken(pending))
                lostSwitch=new java.lang.ref.WeakReference<>(token);
        }
        Object token=owner==null?null:switchToken(owner);
        Set<InetAddress> before=owner==null?null:route.originalRouters(token,owner.localAddress());
        route.clearEarlyMoves();
        if(before==null||route.waiting||owner.cancelled||owner.stopRequested||token!=switchToken(owner))return;
        if(owner.connected)replacement(network,before,route.addresses(),true);
        else if(initial)displacedTransport=token;
        else if(connecting())changed();
    }
    private boolean pathFlags(Object network,boolean paused,boolean captive,boolean checking){
        // Time one continuous validation check, including time spent asleep
        // or blocked. A retry does not give the same path another six seconds.
        // RouteChange resets validating on replacement and rejects stale callbacks.
        boolean alreadyChecking=route.validating();
        String previousHold=route.hold();
        boolean stopped=route.dataStopped();
        if(!route.capabilities(network,paused,captive,checking))return false;
        if(checking&&!alreadyChecking)validationStarted=SystemClock.elapsedRealtime();
        // Keep the latest validation state for unblocking, but leave a parked
        // retry and its power lease alone while the same hold still applies.
        // A portal may stay visible even as data service suspends or resumes.
        return previousHold==null||!previousHold.equals(route.hold())||stopped!=route.dataStopped();
    }
    private final Runnable verifyDefault=()->verifyDefault(true,false);
    private final Runnable recheckDefault=()->verifyDefault(false,false);
    private void verifyDefault(boolean retryOnce,boolean atRetry){
        if(!monitoring||owner==null)return;
        Network active;
        try{active=manager.getActiveNetwork();}
        catch(SecurityException denied){return;}
        catch(RuntimeException unavailable){
            // No onLost is guaranteed if the path vanished before registration.
            // Never infer a loss from an exception or keep polling the service.
            if(retryOnce)main.postDelayed(recheckDefault,1000);
            return;
        }
        if(active==null){
            Object previous=route.currentPath();
            if(route.missingDefault()){
                if(previous!=null)lostDefault(previous);else {markOffline();changed();}
            }
            return;
        }
        boolean stopped=route.dataStopped();
        Object origin=route.currentPath();
        Set<InetAddress> gateways=route.gateways();
        Set<InetAddress> addresses=route.addresses();
        boolean replaced=route.available(active);
        if(replaced)cancelPathCheck();
        // Registration may finish on the original path before Android
        // reports suspension or a portal. Never overwrite a callback that
        // already described this path, including a fully usable network.
        String previousHold=route.hold();
        boolean updated=!route.hasCapabilities()&&snapshotPath(active,!atRetry||replaced);
        if(replaced)defaultReplaced(origin,stopped,gateways,addresses);
        else if(updated)pathChanged(previousHold);
    }
    // No onLost is owed for a network already gone at registration.
    // A newer callback is authoritative even if getActiveNetwork still returns null.
    private final Runnable verifyMissing=()->{
        if(!route.hasBaseline())verifyDefault.run();
    };
    // onAvailable can precede the capabilities callback by an entire retry.
    // Check only the announced network, outside Android's callback. Never
    // replace it with a stale default or override a delivered capability set.
    private Network uncheckedPath,missingCaps;
    private boolean snapshotPath(Network network,boolean allowRetry){
        missingCaps=null;
        NetworkCapabilities caps=null;
        try{caps=manager.getNetworkCapabilities(network);}
        catch(SecurityException denied){return false;}
        catch(RuntimeException unavailable){} // Treat a transient failure like a missing snapshot.
        if(caps!=null)return updateCapabilities(network,caps);
        if(allowRetry)missingCaps=network;
        return false;
    }
    // Reuse the scheduled retry, never poll or wake the device. A
    // capability callback always takes precedence over a snapshot.
    private void retryDue(){
        // A callback for the displaced path can rebase an overdue final
        // retry before SCREEN_ON queues its check, or wake a locked phone
        // on its own. Check the current path outside the network callback.
        // A fresh capability event already consumed this sleep's check.
        if(restingForValidation&&sleepTime()>validationSleepOffset&&needsWakeValidation()){
            main.removeCallbacks(wakeValidation);
            checkWakeValidation(false);
            if(!route.waiting)return; // Validation may have started the login.
        }
        // The phone may sleep again between socket failure and login.
        // If registration is due, let its path snapshot run before dialing.
        if(route.waiting&&connectivity!=null&&main.hasCallbacks(retryMonitor)&&withinWindow()){
            long left=monitorDue-SystemClock.elapsedRealtime();
            main.removeCallbacks(retryMonitor);
            if(left<=0){
                monitorHold="Waiting for network";
                registerMonitor();
                return;
            }
            main.postDelayed(retryMonitor,left);
        }
        // The first retry (900 ms) can beat the one registration recheck
        // (1 s), especially after sleep. Consume it once before dialing.
        if(main.hasCallbacks(recheckDefault)&&route.waiting&&route.hold()==null&&
                SystemClock.elapsedRealtime()<deadline){
            main.removeCallbacks(recheckDefault);
            verifyDefault(false,true);
            if(!route.waiting||route.hold()!=null||retryAt>SystemClock.elapsedRealtime())return;
        }
        Network pending=missingCaps;
        missingCaps=null;
        if(pending!=null&&monitoring&&route.waiting&&route.hold()==null&&
                !route.hasCapabilities()&&SystemClock.elapsedRealtime()<deadline)
            snapshotPath(pending,false);
        if(provisionalPath!=null&&route.waiting&&route.hold()==null&&
                SystemClock.elapsedRealtime()>=retryAt&&withinWindow())refreshReplacement();
        checkPath();
    }
    private void cancelPathCheck(){
        main.removeCallbacks(afterHangup);
        cancelReplacement();
        provisionalPath=null;
        blockedOnWake=null;
        missingCaps=null;
        main.removeCallbacks(checkAnnouncedPath);
        uncheckedPath=null;
    }
    private final Runnable checkAnnouncedPath=()->{
        Network next=uncheckedPath;
        uncheckedPath=null;
        if(next==null||!monitoring||owner==null||route.hasCapabilities()||next.equals(missingCaps))return;
        String previousHold=route.hold();
        if(snapshotPath(next,true))pathChanged(previousHold);
    };
    private void linkAddresses(Object network,java.util.Set<java.net.InetAddress> next,java.net.InetAddress source,Object transport,
            java.util.Set<java.net.InetAddress> routers){
        boolean early=!route.hasCapabilities()&&network.equals(route.currentPath())&&!routers.isEmpty();
        Set<InetAddress> prior=null,priorPending=null;
        if(early&&owner!=null&&transport==owner.loginTransport())
            prior=route.observeEarly(false,transport==null&&owner.connected?owner:transport,source,routers);
        InetAddress pendingSource=null;
        // Both sockets share the previous snapshot. Check the pending
        // destination first, before addressLost advances the snapshot.
        Master pending=pendingSwitch();
        if(pending!=null){
            Object token=switchToken(pending);
            pendingSource=pending.localAddress();
            if(early)priorPending=route.observeEarly(true,token,pendingSource,routers);
            if(token!=null&&(route.removed(network,next,pendingSource)||route.routerChanged(network,routers,pendingSource))
                    &&token==switchToken(pending))
                lostSwitch=new java.lang.ref.WeakReference<>(token);
        }
        // Compare both sockets against the full report before narrowing
        // the shared baseline. A new candidate may still be using B.
        SpeechMove move=speechMove;
        boolean returning=move!=null&&move.origin.equals(network)&&move.session==owner;
        // During a detour, provisional routers seen before capabilities
        // belong to the returning network. The playing socket predates them.
        // Preserve its gateway before narrowing an overlapping report.
        if(returning)
            RouteChange.preferReturning(routers,move.originalGateways,move.originalSource);
        if(prior!=null)RouteChange.preferReturning(routers,prior,source);
        if(priorPending!=null)RouteChange.preferReturning(routers,priorPending,pendingSource);
        boolean moved=route.routerChanged(network,routers,source);
        Set<InetAddress> previous=route.gateways();
        // A final link update for the displaced network can precede onLost.
        // Its address list belongs to the old socket, never the new default.
        // A gateway alone does not prove the socket address was present.
        if(returning&&!network.equals(route.currentPath())){
            if(transport==move.originalTransport&&source!=null&&(move.originalSource==null||source.equals(move.originalSource))&&
               transport==owner.loginTransport()){
                if(next.contains(source)){
                    move.originalSource=source;
                    move.sourceSeen=true;
                }
                else if(move.sourceSeen)move.finish();
            }
            return;
        }
        route.rememberRouters(network,routers);
        boolean lost=route.addressLost(network,next,source);
        // Keep the new default's baseline, but its addresses and gateways
        // do not describe the socket still playing on the original path.
        // Private addresses can coincide on unrelated networks.
        if(move!=null&&!returning&&move.session==owner&&transport==move.originalTransport)return;
        if(route.waiting||owner==null||owner.cancelled||owner.stopRequested)return;
        // First link properties after a return establish a new baseline,
        // so routerChanged alone cannot recognize the original path.
        if(transport!=owner.loginTransport())return;
        if(!lost&&!moved){
            if(owner.connected&&network.equals(route.currentPath()))cancelReturnedMove();
            return;
        }
        // An address loss invalidates the socket immediately. A changed
        // gateway with the same address may still be carrying the caller.
        if(owner.connected&&moved&&!lost)replacement(network,previous,route.addresses(),true);
        else if(owner.connected)ownerPathChanged();
        else if(initial)displacedTransport=transport;
        else if(connecting())changed();
    }
    private void registerMonitor(){
        if(owner==null||connectivity==null||callback!=null)return;
        // A delayed registration can run before the uptime timeout after
        // deep sleep. Recheck elapsed time before touching ConnectivityManager.
        if(!withinWindow())return;
        callback=new PathCallback(new ConnectivityManager.NetworkCallback(){
            private boolean live(){
                if(callback==null||callback.events!=this)return false;
                networkWake();
                // Apply the path event first. A newly blocked path can cancel
                // the lease before an overdue retry touches PowerManager.
                if(powerRetry&&!main.hasCallbacks(refreshPower))main.post(refreshPower);
                return callback!=null&&callback.events==this;
            }
            public void onAvailable(Network next){
                if(!live())return;
                main.removeCallbacks(verifyMissing);
                // A queued copy of the pre-registration path says nothing
                // about the current default. Keep the one-shot check.
                boolean first=!route.hasBaseline();
                boolean firstAnnouncement=!route.hasAnnouncement();
                // A first answer may already be on the returning path.
                // Only replacement of a live default witnesses displacement.
                boolean stopped=route.dataStopped();
                Object origin=route.currentPath();
                Set<InetAddress> gateways=route.gateways();
                Set<InetAddress> addresses=route.addresses();
                if(!next.equals(route.currentPath()))main.removeCallbacks(wakeValidation);
                provisionalPath=null;
                boolean replaced=route.announced(next);
                if(replaced)main.removeCallbacks(verifyDefault);
                if(first||replaced){
                    main.removeCallbacks(recheckDefault);
                    cancelPathCheck();
                }
                // The first callback can match the pre-registration snapshot
                // while getActiveNetwork() hides that same path or throws.
                // Keep the default reconciliation, but also check the actual
                // announcement if no capability result arrived in the meantime.
                if((firstAnnouncement||replaced)&&!route.hasCapabilities()&&missingCaps==null){
                    uncheckedPath=next;
                    main.post(checkAnnouncedPath);
                }
                if(replaced)defaultReplaced(origin,stopped,gateways,addresses);
                else if(!first)checkHeldPath(next);
            }
            // Duplicate availability, access and link events can be the only
            // callback after sleep. Share one deferred read for this path,
            // preserving the screen wake check if the snapshot is too early.
            private void checkHeldPath(Network network){
                // The final hotspot retry can also be asleep without a portal or suspension.
                // Let needsWakeValidation gate both cases before posting a single read.
                if(network.equals(route.currentPath()))queueWakeValidation(sleepTime(),true);
            }
            // Only wait for speech while the old socket can carry it.
            // A late failure of the origin must not block the new default.
            private boolean originStopped(Network network){
                if(speechMove==null||!network.equals(speechMove.origin)||network.equals(route.currentPath()))
                    return false;
                speechMove.finish();
                return true;
            }
            @Override public void onBlockedStatusChanged(Network network,boolean blocked){
                if(!live()||(blocked&&originStopped(network)))return;
                if(blocked)rejectReplacement(network);
                String previousHold=route.hold();
                if(route.blocked(network,blocked,SystemClock.elapsedRealtime())){
                    if(blocked&&retryAt>0)retryAt=Math.max(retryAt,backoffUntil);
                    pathChanged(previousHold);
                    // Android can lift a per-app block while the screen stays
                    // locked, without repeating the network's data status.
                    if(!blocked)queueWakeValidation(sleepTime());
                }else if(!blocked)checkHeldPath(network);
            }
            @Override public void onCapabilitiesChanged(Network network,NetworkCapabilities caps){
                if(!live())return;
                String previousHold=route.hold();
                if((route.offline||provisionalPath!=null)&&hardBlock(caps))rejectReplacement(network);
                if(network.equals(route.currentPath())){
                    provisionalPath=null;
                    main.removeCallbacks(wakeValidation);
                    validationSleepOffset=sleepTime();
                }
                if(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)&&originStopped(network))return;
                if(network.equals(uncheckedPath)||network.equals(missingCaps))cancelPathCheck();
                if(updateCapabilities(network,caps))pathChanged(previousHold);
            }
            @Override public void onLinkPropertiesChanged(Network network,android.net.LinkProperties links){
                if(!live()||owner==null)return;
                java.util.Set<java.net.InetAddress> next=new java.util.HashSet<>();
                for(android.net.LinkAddress address:links.getLinkAddresses())next.add(address.getAddress());
                // An address fallback can replace the socket during this callback.
                Object transport=owner.loginTransport();
                java.util.Set<java.net.InetAddress> routers=java.util.Collections.emptySet();
                if(route.collectsRouters(network)){
                    routers=new java.util.HashSet<>();
                    for(android.net.RouteInfo entry:links.getRoutes()){
                        java.net.InetAddress gateway=entry.getGateway();
                        if(entry.isDefaultRoute()&&gateway!=null&&!gateway.isAnyLocalAddress())routers.add(gateway);
                    }
                }
                linkAddresses(network,next,owner.localAddress(),transport,routers);
                checkHeldPath(network);
            }
            public void onLost(Network old){
                if(!live())return;
                if(originStopped(old))return;
                rejectReplacement(old);
                if(route.lost(old)){
                    // The queued registration snapshot can still name this lost
                    // default. Never restore that path from a snapshot.
                    main.removeCallbacks(verifyDefault);
                    main.removeCallbacks(recheckDefault);
                    cancelPathCheck();
                    lostDefault(old);
                }
            }
        });
        try{
            manager=connectivity.get();
            if(manager==null)throw new IllegalStateException("Connectivity service unavailable");
            // A switch can precede even the first successful registration's
            // queued onAvailable. Keep the earliest known path across retries.
            boolean missing=false;
            if(!route.hasBaseline()){
                try{
                    Network first=manager.getActiveNetwork();
                    if(first!=null)route.available(first);
                    else missing=true;
                }catch(RuntimeException unavailable){
                    // A missing callback is normal when already offline.
                    // Recheck once unless onAvailable supplies the baseline.
                    missing=true;
                }
            }
            manager.registerDefaultNetworkCallback(callback,main);
            forgetBlock();
            monitoring=true;connectivity=null;monitorFailures=0;monitorDue=0;
            if(route.hasBaseline())main.post(verifyDefault);
            if(missing&&!route.hasBaseline())main.post(verifyMissing);
        }catch(RuntimeException failure){
            // Invalidate late events before cleanup, even if the service
            // retained our listener and then reported registration failure.
            ConnectivityManager.NetworkCallback failed=detachCallback();
            monitoring=false;
            if(manager!=null)unregister(main,manager,failed,0);
            if(failure instanceof SecurityException){
                monitorDenied=true;connectivity=null;
            }else if(monitorFailures<MONITOR_DELAYS.length){
                long delay=MONITOR_DELAYS[monitorFailures++];
                monitorDue=SystemClock.elapsedRealtime()+delay;
                main.postDelayed(retryMonitor,delay);
            }else{
                // Keep the original path for reconciliation. After the timed
                // budget, a wake, owner return or new connection failure can retry. Coalesce
                // repeated activity/service handoffs during persistent errors.
                monitorDue=SystemClock.elapsedRealtime()+(monitorFailures==MONITOR_DELAYS.length?0:30000);
                monitorFailures=MONITOR_DELAYS.length+1;
            }
            manager=null;
        }
        releaseMonitorWait();
        syncWake();
    }
    private void releaseMonitorWait(){
        // Finish registration reconciliation before releasing a parked retry.
        // A successful snapshot can replace the retry or put it on hold.
        if(monitorHold!=null){
            main.removeCallbacks(checkParkedPath);
            main.removeCallbacks(recheckHold);
            monitorHold=null;
            main.removeCallbacks(retry);
            main.post(retry);
            // Reconcile power after the queued snapshot and retry, when we
            // know whether the same offline notice still applies.
            main.removeCallbacks(refreshPower);
            main.post(refreshPower);
        }
    }
    private boolean ownsSession(){
        return ui!=null&&owner!=null&&ui.master==owner&&ui.ready&&ui.foreground&&!ui.isDestroyed()
            &&!ui.isFinishing()&&ui.joining==null&&ui.groups.selected==destination
            // A visible DMR retune still owns the original socket until confirmation.
            &&(!ui.switching||ui.online&&destination>0&&Destination.valid(destination));
    }
    boolean failed(Master failed,String reason){
        if(!ownsSession()||!recoverable(failed,reason)||!finishClosing())return false;
        retryFailedSession();
        return true;
    }
    // A surviving channel has no new login callback to reconcile a missed
    // hangup. If the original path needs repair, defer to that login instead.
    boolean resumePrevious(CallPause calls){
        if(returnToPrevious())return true;
        if(owner!=null&&owner.connected&&!owner.cancelled&&!terminalFailureQueued())calls.resume();
        return false;
    }
    // A second client owns the pending destination. Do not race its login.
    // Only repair the original socket if the user actually returns to it.
    boolean returnToPrevious(){
        if(!displacedDuringSwitch)return false;
        displacedDuringSwitch=false;
        if(background==null&&(!ownsSession()||!ui.online))return false;
        if(terminalFailureQueued())return false;
        changed();
        return true;
    }
    boolean tryEchoProxy(Master current){
        if(current==null||current!=owner||!ownsSession()||!ui.online||ui.switching||observeOnly||
                backgroundSwitch||route.waiting||connecting()||transmitHold()!=null||terminalFailureQueued()||
                !current.requestEchoProxy())return false;
        changed();
        return true;
    }
    private boolean terminalFailureQueued(){
        if(owner==null||!(owner.listener instanceof Pocket.Events))return false;
        String failure=((Pocket.Events)owner.listener).failure();
        return failure!=null&&!recoverable(owner,failure);
    }
    private void changed(){changed(0);}
    private void changed(long credit){
        cancelMove();
        // A path replacement or loss can bypass the usual status refresh
        // while the second client is still waiting for its first reply.
        if(switchTimeout!=null)syncPower.run();
        if(observeOnly){invalidatePress();return;}
        if(backgroundSwitch){displacedDuringSwitch=true;return;}
        if(closingUntil!=0)return;
        // Both the Activity and service ignore failure deliveries while
        // waiting. Let a refusal already posted by this worker reach its
        // owner before retiring it. A waiting placeholder is already stale.
        if(!route.waiting&&owner!=null&&owner.listener instanceof Pocket.Events){
            boolean closing=owner.cancelled&&!owner.stopRequested;
            String reason=((Pocket.Events)owner.listener).failure();
            if(reason!=null&&!recoverable(owner,reason))return;
            if(closing&&reason==null&&(ui==null||ownsSession())){
                // Even the last dial needs a bounded wait for the worker's
                // reason. This timer never grants another login attempt.
                awaitClose();
                // The old blocked path may have released its CPU lease.
                // No status update is due until the worker reports back.
                syncPower.run();
                return;
            }
        }
        tuning=0;
        if(route.waiting&&!withinWindow())return;
        if(ui==null&&background==null){
            clearPathTimer(); // Preserve the pending login backoff across owner changes.
            if(owner!=null&&!route.waiting){
                route.waiting=true;
                startWindow();
                owner.disconnect();interrupted.run();
            }
            return;
        }
        if(ui!=null&&!ownsSession()){
            if(ui.switching&&ui.joining!=null&&ui.online&&ui.master==owner)
                displacedDuringSwitch=true;
            if(route.waiting)stopWith("Session changed • tap Connect");
            return;
        }
        if(ui!=null&&ui.switching){
            // Abandon the preview before reopening the confirmed destination.
            ui.switching=false;
        }
        clearPathTimer();
        if(!route.waiting){
            route.waiting=true;
            startWindow();
            // A socket failure may be the only wake signal on a locked
            // phone. Count sleep toward a pending registration delay and
            // honor the same throttle after timed retries are exhausted.
            resumeMonitor();
            // Keep the disconnected client as a cancellable placeholder. No voice
            // or late callback from it is accepted during this interval.
            owner.disconnect();
            if(ui!=null){
                ui.online=false;ui.echo.reset();ui.dial.abort();
                ui.rx.clear();ui.compass.reset();ui.journal.clear();ui.cancel();
            }
        }
        long delay=route.backoff();
        if(delay<0){stopWith("Network unavailable • tap Connect");return;}
        // Backoff belongs to the failed login. Replacing Wi-Fi with cellular
        // restarts only the short settling interval, even across onLost or
        // sleep. A new attempt, confirmation or cancellation clears both.
        long now=SystemClock.elapsedRealtime();
        if(backoffUntil==0)backoffUntil=now+delay;
        if(route.offline){report(route.hold());return;}
        retryAt=Math.max(backoffUntil,now+RouteChange.SETTLE_MS)-credit;
        checkPath();
    }
    // A hard block can arrive after a retry opens its socket. Retire that
    // attempt before a late login can confirm it. Keep established calls.
    private void pathChanged(String previousHold){
        if(!route.waitingOnCapabilities())cancelHangupChecks();
        if(switchTimeout!=null)syncPower.run();
        if(!route.waiting&&!connecting()){
            if(!liveCapabilityHold()||!main.hasCallbacks(retryWake))syncWake();
            String currentHold=route.hold();
            if((previousHold==null)!=(currentHold==null)){
                // Restore or release the live socket lease even if the owner's
                // notification is delayed or skipped during a handoff.
                if(switchTimeout==null)syncPower.run();
                invalidatePress();
            }else if(previousHold!=null){
                // A block can replace a portal or suspension without changing
                // PTT eligibility. Refresh the explanation, never the press.
                if(speechMove==null&&!previousHold.equals(currentHold)){
                    if(ui!=null&&ui.master==owner&&ui.online)ui.refreshPathStatus();
                    else if(background!=null)background.refreshPathStatus();
                }
                // A suspension behind a portal also changes the power policy
                // even though the visible reason stays the same.
                syncPower.run();
            }
        }
        if(connecting()&&route.hold()!=null)changed();
        else checkPath();
    }
    private boolean cleanupPending(){
        if(owner==null)return false;
        if(owner.loginTransport()!=null)return true;
        // Directory cleanup can outlive media. Registered nodes also have
        // a separate renewal executor which may outlive the session worker.
        if(Destination.node(destination))return owner.isAlive()||owner.nodeRefreshPending();
        return (Destination.asl(destination)||Destination.echoLink(destination))&&owner.isAlive();
    }
    // Handler delays exclude deep sleep. Recompute remaining time on
    // every callback and handoff. A blocked network needs no retry wakeup.
    private void checkPath(){checkPath(false);}
    private void checkPath(boolean transferring){
        if(!route.waiting||ui==null&&background==null||!withinWindow())return;
        main.removeCallbacks(retry);
        String reason=monitorHold!=null?monitorHold:route.hold();
        if(reason!=null){restingForValidation=false;report(reason);return;}
        long now=SystemClock.elapsedRealtime();
        if(retryAt<backoffUntil&&now>=retryAt&&cleanupPending())
            retryAt=backoffUntil;
        boolean checking=route.validating()&&!Destination.iax(destination);
        // Fast failures can spend all three attempts before a hotspot's
        // upstream service returns. Give the final attempt up to 12 extra
        // seconds within the first 30 seconds of continuous validation.
        // A validated callback immediately restores the normal backoff.
        long ordinaryValidation=validationStarted+6000;
        long validationUntil=ordinaryValidation;
        if(route.attempts==2)
            validationUntil=Math.max(validationUntil,Math.min(validationStarted+30000,retryAt+12000));
        long next=checking?Math.max(retryAt,validationUntil):retryAt;
        // Finish restoring the Activity or service before launching a due
        // login. Cancellation and newer network events can still supersede it.
        // An unblock after sleep may precede the posted capability read.
        // Queue the overdue retry behind that read, outside the callback.
        if(now>=next&&!transferring&&missingCaps==null&&uncheckedPath==null&&
                !main.hasCallbacks(recheckDefault)&&provisionalPath==null){reopen();return;}
        // Keep the usual retry deadline on uptime. Once it arrives, the
        // optional hotspot extension can wait without the session wake lock.
        // Both callbacks rebase the fallback timer after deep sleep.
        boolean extended=checking&&next>Math.max(retryAt,ordinaryValidation)
            &&monitoring&&stopWake!=null;
        long due=extended&&now<retryAt?retryAt:next;
        main.postDelayed(retry,Math.max(0L,due-now));
        boolean rest=extended&&now>=retryAt&&now<next;
        if(now<next&&restingForValidation!=rest){
            if(rest)validationSleepOffset=sleepTime();
            restingForValidation=rest;
            syncPower.run();
        }
        report(checking&&now<validationUntil?"Checking internet access":"Reconnecting · "+(route.attempts+1)+" of 3");
    }
    // Credentials, permission checks and notification updates can cross
    // the elapsed deadline after the retry callback has already fired.
    // Rebase the timer before starting either owner's new socket worker.
    void startPrepared(Master next){
        if(withinWindow())next.start();
        else next.discardUnstarted();
    }
    private void reopen(){
        if(!route.waiting||monitorHold!=null)return;
        if(restingForValidation){
            boolean blocked=stillBlockedOnWake();
            if(!withinWindow())return;
            // Keep the CPU lease released until the path clears. The
            // existing recovery window still bounds the wait.
            if(blocked){report(route.hold());return;}
            restingForValidation=false;
            syncPower.run();
            if(!withinWindow())return;
        }
        // The 900 ms login can beat the 1 s monitor retry. A default
        // can exist behind a sign-in page or with cellular data suspended.
        // Without a listener, a missing default can also mean Android
        // hid it. Allow a blind login after registration retries run out,
        // but if two logins have failed, save the last one for returning
        // service. Leave time for a final blind login if visibility never
        // returns. Reuse the passive hold check and original deadline.
        if(connectivity!=null){
            boolean scheduled=main.hasCallbacks(retryMonitor);
            String hold=null;
            Network previous=blockedDefault;
            String previousReason=blockedReason;
            forgetBlock();
            try{
                ConnectivityManager cm=connectivity.get();
                if(cm!=null){
                    Network active=cm.getActiveNetwork();
                    if(active==null){
                        if(scheduled||(route.attempts==2&&
                                deadline-SystemClock.elapsedRealtime()>HOLD_CHECK_MS+FINAL_LOGIN_MS))
                            hold="Waiting for network";
                    }else{
                        NetworkCapabilities caps;
                        try{caps=cm.getNetworkCapabilities(active);}
                        catch(RuntimeException unavailable){caps=null;}
                        if(caps!=null){
                            hold=RouteChange.capabilityHold(
                                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
                                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL));
                            if(hold!=null){blockedDefault=active;blockedReason=hold;}
                        }else if(active.equals(previous)&&
                                deadline-SystemClock.elapsedRealtime()>HOLD_CHECK_MS+FINAL_LOGIN_MS){
                            // Reuse the existing passive timer once. Repeated
                            // binder failures cannot exhaust the login window.
                            hold=previousReason;
                        }
                    }
                }
            }catch(RuntimeException unavailable){ /* No evidence of loss. */ }
            if(!withinWindow())return;
            if(hold!=null){
                monitorHold=hold;monitorSleepOffset=sleepTime();lastParkedCheck=SystemClock.elapsedRealtime();
                if(!scheduled){
                    holdDue=SystemClock.elapsedRealtime()+HOLD_CHECK_MS;
                    main.postDelayed(recheckHold,HOLD_CHECK_MS);
                }
                report(hold);
                return;
            }
        }
        if(ui==null){
            if(background==null||!route.begin())return;
            cancelAttempt();
            try{
                Master next=background.reopen(owner,destination,saved);
                if(next==null||next==owner){expired.run();return;}
                owner=next;
                startPrepared(next);
            }catch(Exception failure){expired.run();}
            return;
        }
        if(!ownsSession()||!LoginInput.sameStation(owner.call,ui.station())||!ServiceRoute.sameRadio(ui,owner,destination)||
            owner.listenOnly!=(ui.listenOnly()||ui.journal.companion()||Destination.xrf(destination)||Destination.nxdn(destination)&&owner.id==0)){
            stopWith("Session changed • tap Connect");return;
        }
        if(!route.begin())return;
        cancelAttempt();
        try{
            if((Destination.echoLink(destination)||Destination.node(destination)||Destination.asl(destination)||Destination.iax(destination))&&(saved==null||!saved.equals(ui.iaxRecord(destination)))){
                stopWith("Login changed • tap Connect");return;
            }
            if(destination<0)ui.connectStar(destination);
            else{
                Login login=ui.loginFor(destination);
                if(saved==null||!saved.equals(login.record())){stopWith("Login changed • tap Connect");return;}
                login.connect(ui,false,destination);
            }
            // A directory refresh can invalidate a module without throwing.
            // Never leave the disconnected placeholder as a pending session.
            if(ui.master==owner||ui.master==null){stopWith("Could not reopen destination • tap Connect");return;}
            owner=ui.master;
        }catch(Exception error){stopWith("Could not reconnect • check settings");}
    }
    private void stopWith(String reason){
        if(ui==null){if(expired!=null)expired.run();return;}
        if(owner!=null&&owner==ui.master){ui.disconnect();ui.message(reason);}
        else clear();
    }
}
