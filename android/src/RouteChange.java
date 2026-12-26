package local.relay.voice;

import java.net.InetAddress;
import java.util.Set;

/** One main-thread recovery window per confirmed session. */
final class RouteChange {
    private Object current;
    Object currentPath(){return current;}
    private boolean seen,announced;
    boolean offline,waiting;
    int attempts;
    private boolean blocked,suspended,portal,validating,capabilitiesKnown;
    // Validation can arrive via the registration snapshot before a speech
    // handoff exists. Its lifetime belongs to the default network.
    private long readySince=-1;
    private boolean validatedInternet;
    void validation(boolean validated,long now){
        validatedInternet=validated;
        if(!validated||hold()!=null)readySince=-1;
        else if(readySince<0)readySince=now;
    }
    long settledFor(long now){return readySince<0?0:Math.max(0,now-readySince);}
    boolean hasCapabilities(){return capabilitiesKnown;}
    private Set<InetAddress> addresses=java.util.Collections.emptySet();
    private boolean wifi;
    private Set<InetAddress> routers=java.util.Collections.emptySet();
    void wifi(Object network,boolean enabled){
        if(!network.equals(current))return;
        wifi=enabled;
        if(!wifi)routers=java.util.Collections.emptySet();
    }
    // rememberRouters replaces this set, so a deferred handoff can keep a snapshot.
    Set<InetAddress> gateways(){return wifi?routers:java.util.Collections.emptySet();}
    // Link properties can arrive before transport capabilities. Save the
    // baseline but only compare it after Wi-Fi without VPN is confirmed.
    // wifi(false) and resetPath() discard provisional routes.
    boolean collectsRouters(Object network){return (wifi||!capabilitiesKnown)&&network.equals(current);}
    boolean watchesRouters(Object network){return wifi&&network.equals(current);}
    // Compare only gateways for the socket's own address family. A dual-stack
    // router can advertise a new IPv6 default while IPv4 keeps working.
    boolean routerChanged(Object network,Set<InetAddress> next,InetAddress source){
        return watchesRouters(network)&&different(routers,next,source);
    }
    private static boolean different(Set<InetAddress> previous,Set<InetAddress> next,InetAddress source){
        if(next.isEmpty())return false;
        if(source==null||previous.isEmpty())return false;
        boolean before=false,after=false;
        for(InetAddress ip:previous)if(ip.getClass()==source.getClass()){
            if(next.contains(ip))return false;
            before=true;
        }
        for(InetAddress ip:next)if(ip.getClass()==source.getClass())after=true;
        return before&&after;
    }
    // Link updates may precede the first transport report. Keep the original
    // gateways only for a socket that actually witnessed a change. Never
    // retain a stopped socket, or apply the change to its replacement.
    private static final class EarlyMove {
        final java.lang.ref.WeakReference<Object> socket;
        final Set<InetAddress> before;
        EarlyMove(Object token,Set<InetAddress> previous){
            socket=new java.lang.ref.WeakReference<>(token);before=previous;
        }
    }
    private EarlyMove earlyOwner,earlySwitch;
    Set<InetAddress> observeEarly(boolean pending,Object token,InetAddress source,Set<InetAddress> next){
        if(token==null)return null;
        EarlyMove previous=pending?earlySwitch:earlyOwner;
        if(previous!=null&&previous.socket.get()==token){
            // Before transport identification the intermediate baseline
            // would otherwise discard A on A -> B -> B+A. Only a socket
            // that witnessed A may prefer it over the intermediate route.
            return previous.before;
        }
        if(!different(routers,next,source))return null;
        EarlyMove move=new EarlyMove(token,routers);
        if(pending)earlySwitch=move;else earlyOwner=move;
        return null;
    }
    boolean hasEarlyMoves(){return earlyOwner!=null||earlySwitch!=null;}
    Set<InetAddress> originalRouters(Object token,InetAddress source){
        if(wifi&&token!=null){
            if(earlyOwner!=null&&earlyOwner.socket.get()==token&&different(earlyOwner.before,routers,source))
                return earlyOwner.before;
            if(earlySwitch!=null&&earlySwitch.socket.get()==token&&different(earlySwitch.before,routers,source))
                return earlySwitch.before;
        }
        return null;
    }
    void clearEarlyMoves(){earlyOwner=earlySwitch=null;}
    static void preferReturning(Set<InetAddress> next,Set<InetAddress> original,InetAddress source){
        if(original==null||source==null)return;
        for(InetAddress old:original){
            if(old.getClass()!=source.getClass()||!next.contains(old))continue;
            next.removeIf(ip->ip.getClass()==source.getClass()&&!original.contains(ip));
            return;
        }
    }
    void rememberRouters(Object network,Set<InetAddress> next){
        if(!collectsRouters(network)||next.isEmpty())return;
        // A -> A+B -> B is a replacement. While routes overlap, only
        // continuously present gateways can vouch for the original path.
        // Keep each family independent through partial notifications.
        boolean v4=false,v6=false,shared4=false,shared6=false;
        for(InetAddress ip:next){
            if(ip instanceof java.net.Inet4Address){
                v4=true;
                shared4|=routers.contains(ip);
            }else{
                v6=true;
                shared6|=routers.contains(ip);
            }
        }
        if(shared4||shared6){
            for(var it=next.iterator();it.hasNext();){
                InetAddress ip=it.next();
                if((ip instanceof java.net.Inet4Address?shared4:shared6)&&!routers.contains(ip))it.remove();
            }
        }
        for(InetAddress old:routers)if(!(old instanceof java.net.Inet4Address?v4:v6))next.add(old);
        routers=next;
    }
    // Take ownership of each snapshot. Only a witnessed loss of the actual
    // socket address matters. A temporary IPv6 address may rotate alongside it.
    Set<InetAddress> addresses(){return addresses;}
    boolean hasAddress(InetAddress source){return source!=null&&addresses.contains(source);}
    boolean removed(Object network,Set<InetAddress> next,InetAddress source){
        return network.equals(current)&&source!=null&&addresses.contains(source)&&!next.contains(source);
    }
    boolean addressLost(Object network,Set<InetAddress> next,InetAddress source){
        if(!network.equals(current))return false;
        boolean lost=removed(network,next,source);
        addresses=next;
        return lost;
    }
    private void resetPath(){
        clearFailureHistory();
        readySince=-1;validatedInternet=false;
        clearEarlyMoves();
        routers=java.util.Collections.emptySet();wifi=false;
        addresses=java.util.Collections.emptySet();
        blocked=suspended=portal=validating=capabilitiesKnown=false;
    }
    boolean blocked(Object network,boolean value,long now){
        if(!network.equals(current)||blocked==value)return false;
        // Android reports per-app access separately from network validation.
        // An unblock may arrive without a second capabilities callback.
        blocked=value;
        validation(validatedInternet,now);
        return true;
    }
    boolean capabilities(Object network,boolean paused,boolean captive,boolean checking){
        if(!network.equals(current))return false;
        capabilitiesKnown=true;
        if(suspended==paused&&portal==captive&&validating==checking)return false;
        suspended=paused;portal=captive;validating=checking;
        return true;
    }
    // A validated snapshot can clear a capabilities hold, never an
    // explicit per-app block or loss of the default network.
    boolean waitingOnCapabilities(){return !offline&&!blocked&&(suspended||portal);}
    // A captive portal can still pass local traffic, including direct IAX.
    boolean dataStopped(){return offline||blocked||suspended;}
    String hold(){
        if(offline)return "Waiting for network";
        if(blocked)return "Network access blocked for Conduit";
        return capabilityHold(suspended,portal);
    }
    static String capabilityHold(boolean suspended,boolean portal){
        if(portal)return "Sign in to the network to reconnect";
        if(suspended)return "Waiting for data service";
        return null;
    }
    boolean validating(){return validating;}
    boolean hasAnnouncement(){return announced;}
    boolean hasBaseline(){return seen;}
    boolean announced(Object next){
        boolean changed=available(next);
        announced=true;
        return changed;
    }
    boolean available(Object next){
        if(next.equals(current))return false;
        boolean changed=seen;seen=true;announced=false;current=next;offline=false;resetPath();
        return changed;
    }
    boolean lost(Object old){
        return old.equals(current)&&lostDefault();
    }
    // A null default snapshot also means Android has blocked this app.
    // Keep the path identity so an unblock callback can release the hold.
    // Explicit onLost still retires the path even while blocked.
    // The first blocked status can arrive after the null snapshot. Once
    // announced, the subscription supplies loss and replacement events.
    boolean missingDefault(){return !announced&&!blocked&&lostDefault();}
    private boolean lostDefault(){
        if(offline)return false;
        seen=true;announced=false;current=null;offline=true;resetPath();
        return true;
    }
    // A server can acknowledge every login and drop it a second later.
    // Keep successful recovery separate from attempts so an online radio
    // never looks like a pending login. A new path gets its own history.
    private boolean repairingFailure;
    private int recentAttempts;
    // Stability needs 30 seconds awake. Path and login deadlines still
    // include deep sleep, so only these history calls take uptime.
    private long confirmedUptime;
    void clearFailureHistory(){
        recentAttempts=0;
        repairingFailure=false;
    }
    int failureAttempts(long now){
        return attempts==0&&now-confirmedUptime<30000?recentAttempts:attempts;
    }
    void failed(long now){
        if(attempts!=0)return;
        recentAttempts=failureAttempts(now);
        attempts=recentAttempts;
        repairingFailure=true;
    }
    void confirmed(long now){
        if(attempts>0){
            // Count confirmed repairs only. A login that needed three
            // tries is still just one successful return to service.
            recentAttempts=repairingFailure?recentAttempts+1:0;
            confirmedUptime=now;
        }
        repairingFailure=false;
        waiting=false;
        attempts=0;
    }
    static final long SETTLE_MS=900;
    long backoff(){
        switch(attempts){
            case 0:return SETTLE_MS;
            case 1:return 3000;
            case 2:return 9000;
            default:return -1;
        }
    }
    boolean begin(){
        if(!waiting||hold()!=null||backoff()<0)return false;
        waiting=false;attempts++;return true;
    }
    static boolean retryable(String why){
        switch(why){
            case "AllStarLink registration service unavailable":
            case "AllStarLink network unavailable": case "AllStarLink lookup unavailable":
            // No station login was sent through the disconnected preferred proxy.
            case "EchoLink proxy disconnected before login":
            case "EchoLink station list interrupted":case "EchoLink directory unreachable":case "EchoLink proxy directory unavailable":
            case "EchoLink direct UDP setup failed":case "EchoLink connection lost":case "EchoLink connection timed out":case "EchoLink network unavailable":
            case "IAX connection lost":case "IAX connection timed out": case "IAX acknowledgment timed out":
            case "IAX node did not answer": case "IAX node unavailable": case "IAX peer not acknowledging frames":
            case "NXDN connection timed out": case "NXDN reflector did not respond":
            case "NXDN network unavailable": case "NXDN reflector address unavailable":
            case "NXDN connection lost": case "NXDN directory unavailable":
            case "P25 connection timed out": case "P25 reflector did not respond":
            case "P25 network unavailable": case "P25 reflector address unavailable":
            case "P25 connection lost": case "P25 directory unavailable":
            case "YSF connection timed out": case "YSF reflector did not respond":
            case "YSF network unavailable": case "YSF reflector address unavailable":
            case "YSF connection lost": case "YSF directory unavailable":
            case "M17 connection lost": case "M17 network unavailable": case "M17 reflector address unavailable":
            case "M17 connection timed out": case "M17 reflector did not respond":
            case "XRF connection lost": case "DExtra unavailable • check UDP 30001":
            case "Could not load XRF directory • check internet":
            // A lost BrandMeister subscribe or unsubscribe reply leaves the
            // socket ambiguous. NetworkWatch reopens the confirmed group only.
            case "Switch unconfirmed":
            case "Network unavailable": case "Master stopped responding":
            case "Master hostname not found": case "Could not reach terminal server":
            case "No terminal response on UDP 54006": case "DPlus network unavailable":
            case "Reflector hostname not found":case "Reflector timed out":
            case "DPlus login timed out":case "Group subscription timed out":
            case "Reflector did not respond":case "TGIF stopped responding":
            case "Could not reach TGIF • check internet and UDP 62031":return true;
            default:return why.matches("(TGIF|FreeDMR|System X|ADN) (did not answer|connection lost)")||
                why.matches("(FreeDMR|System X|ADN) stopped responding")||
                why.matches("Could not reach (FreeDMR|System X|ADN) • check internet and UDP [0-9]{1,5}")||
                why.matches("XRF[0-9]{3} did not answer • try another XRF");
        }
    }
}
