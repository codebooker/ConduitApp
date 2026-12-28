package local.relay.voice;

import java.net.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Single, explicit Open DMR Terminal login. A group transmission requires a fresh permit tied to this connection and subscription. */
final class Master extends Thread {
    interface Listener extends ReflectorOrder.Playback {
        void online();
        default void stats(String text){}
        default void nodeIdentified(){}
        default void routeConfirmed(){}
        default void channelChanged(){}
        default void echoProgress(){}
        default void station(String name){}
        default boolean listenOnly(){return false;}
        default boolean pauseP25Decoder(){return false;}
        // Protocol liveness and transmit reservations must share a clock.
        default long buttonUptimeMs(){return Master.now();}
        default long elapsedTimeMs(){return Master.now();}
        default long suspendedMs(){return elapsedTimeMs()-Master.now();}
        default void p25Audio(int source,byte[] imbe,long arrived){audio(source,imbe);}
        default void p25Audio(int source,byte[] imbe,long arrived,long ready){p25Audio(source,imbe,arrived);}
        default void reflectorAudio(int source,byte[] frames,int skipped,long arrived){audio(source,frames,skipped);}
        default void reflectorAudio(byte[] frames,int skipped,long arrived){audio(0,frames,skipped);}
        default void echoAudio(byte[] pcm,int skipped,long arrived){audio(0,pcm,skipped);}
        default void dmrAudio(int source,byte[] frames,int skipped,long arrived){audio(source,frames,skipped);}
        default SessionDns sessionDns(){return null;}
        default boolean usePositions(){return false;}
        default void grid(String caller,String locator){}
        void audio(int source,byte[] frames);
        // Decoded PCM continuation or padding without a new wire packet.
        int PCM_ONLY=-1,PCM_GAP=-2,PCM_MIXED=-4;
        // Internal IAX repair map, one bit per sample. Plain PCM sinks
        // continue to receive exactly 320 bytes.
        default void iaxAudio(byte[] pcm,byte[] repairs,int valid,boolean gap,long arrived){
            if(gap)audio(0,pcm,PCM_GAP);
            else if(valid<160)partialAudio(pcm,repairs,valid);
            else if(repairs!=null)mixedAudio(pcm,repairs);
            else audio(0,pcm);
        }
        default void partialAudio(byte[] pcm,byte[] repairs,int valid){mixedAudio(pcm,repairs);}
        default void mixedAudio(byte[] pcm,byte[] repairs){audio(0,pcm);}
        default void audio(int source,byte[] frames,int skipped){audio(source,frames);}
        // Only playback sinks can consume a replaceable DMR gap token.
        int DMR_GAP=-3;
        default boolean dmrMarkers(){return false;}
        default void repairVoice(byte[] marker,byte[] voice){}
        void failed(String reason);
    }
    final String call,host;
    final boolean listenOnly;
    final DPlus star;
    final Tgif tgif;
    final P25Link p25;
    final NxdnLink nxdn;
    final IaxLink iax;
    final EchoLink el;
    Master(String call,int destination,byte[] account,Listener listener){
        super("Relay EchoLink");
        if(!Destination.echoLink(destination))throw new IllegalArgumentException();
        this.call=call;this.listener=listener;host="servers.echolink.org";port=5200;
        tg=destination;id=0;key=new byte[0];parrot=false;
        star=null;tgif=null;m17=null;ysf=null;nxdn=null;p25=null;iax=null;listenOnly=listener.listenOnly();
        el=new EchoLink(this,account);
    }
    Master(String call,IaxNode node,byte[] secret,Listener listener){
        super("Relay IAX Direct");
        this.call=call;this.listener=listener;host=node.host;port=node.port;
        tg=node.destination;id=0;key=new byte[0];parrot=false;
        star=null;tgif=null;m17=null;ysf=null;nxdn=null;p25=null;listenOnly=listener.listenOnly();
        el=null;iax=new IaxLink(this,node,secret);
    }
    Master(String call,int source,int destination,Listener listener){
        super(Destination.nxdn(destination)?"Conduit NXDN":"Relay P25");el=null;iax=null;
        this.call=call;this.listener=listener;host="";port=0;
        tg=destination;id=source;key=new byte[0];
        star=null;tgif=null;m17=null;ysf=null;parrot=false;
        boolean nx=Destination.nxdn(destination);
        listenOnly=listener.listenOnly()||nx&&source==0;
        nxdn=nx?new NxdnLink(this):null;
        p25=nx?null:new P25Link(this,Integer.toString(Destination.p25Id(destination)));
    }
    final YsfLink ysf;
    Master(String call,int destination,Listener listener){
        super("Relay YSF");el=null;iax=null;nxdn=null;p25=null;
        this.call=call;this.listener=listener;host="";port=0;
        tg=destination;id=0;key=new byte[0];
        star=null;tgif=null;m17=null;parrot=false;listenOnly=listener.listenOnly();
        ysf=new YsfLink(this,Destination.ysfId(destination));
    }
    final M17Link m17;
    Master(String call,M17Hosts.Entry entry,char module,Listener listener){
        this(call,entry,module,listener,false);
    }
    Master(String call,M17Hosts.Entry entry,char module,Listener listener,boolean echo){
        super("Relay M17");el=null;iax=null;nxdn=null;p25=null;ysf=null;
        this.call=call;this.listener=listener;host=entry.host;port=entry.port;
        if(echo&&(!entry.ref.equals(Destination.ref(Destination.M17_ECHO))||module!=Destination.module(Destination.M17_ECHO)))
            throw new IllegalArgumentException("Check M17 echo destination");
        tg=echo?Destination.M17_ECHO:Destination.m17Code(entry.ref+" "+module);id=0;key=new byte[0];
        star=null;tgif=null;parrot=false;listenOnly=listener.listenOnly();
        m17=new M17Link(this,entry,module);
    }
    synchronized boolean filterChanged(){
        if(tgif==null||request==0)return false;
        tg=request;request=0;return true;
    }
    Master(String call,String ref,char module,String host,int port,Listener listener){
        super("Relay D-STAR");el=null;iax=null;
        if(!call.matches("[A-Z0-9]{3,7}")||!call.matches(".*[A-Z].*")||!call.matches(".*[0-9].*"))
            throw new IllegalArgumentException("Check your call sign");
        this.call=call;this.host=host;this.port=port;this.listener=listener;listenOnly=ref.startsWith("XRF")||listener.listenOnly();
        id=0;key=new byte[0];parrot=false;tg=module;
        nxdn=null;p25=null;ysf=null;m17=null;tgif=null;star=new DPlus(this,ref,module);
    }
    int interval(){return nxdn!=null?80:el!=null||iax!=null||p25!=null?20:ysf!=null?100:m17!=null?40:star==null?60:20;}
    int burst(){return nxdn!=null?196:el!=null?640:iax!=null?320:p25!=null?11:ysf!=null?245:m17!=null?16:star==null?27:9;}
    // Only shorten the turnaround once the receiver has ended the call.
    // Live traffic still blocks a press through gaps in packet delivery.
    static final int TURNAROUND_MS=180;
    private long trafficTime(){
        if(iax!=null||star!=null||nxdn!=null||m17!=null||ysf!=null||p25!=null)return now();
        return listener.elapsedTimeMs();
    }
    // UI snapshot only. Never wait for the media lock on the main thread.
    // A negative value means an explicit carrier end will wake the UI.
    long channelWaitMillis(){
        if(el!=null&&el.busy||iax!=null&&iax.active)return -1;
        return Math.max(0,occupiedUntil-trafficTime());
    }
    private void occupy(long time,boolean end){
        boolean changed=end||time>=occupiedUntil;
        occupiedUntil=time+(end?TURNAROUND_MS:1500);
        if(changed)listener.channelChanged();
    }
    synchronized void traffic(boolean end){
        if(!end&&transmitting&&(nxdn!=null||m17!=null&&!m17.radio.echo)){
            if(nxdn!=null)nxdn.relinquish();
            else m17.stop();
            transmitting=false;
        }
        occupiedGeneration++;occupy(trafficTime(),end);
    }
    final int id,port;
    volatile int tg;
    private volatile int request;
    boolean receivingOn(int destination){
        return connected&&!cancelled&&!parrot&&request==0&&tg==destination;
    }
    synchronized boolean tune(int next){
        if(m17!=null||Destination.reconnect(tg,next)||star!=null||transmitting||parrot||!Destination.valid(next)||Destination.self(next,id)||request!=0||next==tg||cancelled)return false;
        lockGroup();request=next;wakeReceiver();return true;
    }
    private byte[] group(int number){return parrot||Destination.direct(number)?le(8).putInt(5).putInt(id).array():le(8).putInt(7).putInt(number).array();}
    final byte[] key;
    final Listener listener;
    volatile boolean cancelled,stopRequested;
    volatile SessionSocket socket;
    boolean nodeRefreshPending(){return iax!=null&&iax.nodeRefreshPending();}
    // Identity only. A new path can reuse the previous local IP.
    Object loginTransport(){
        SessionSocket current=socket;
        return current==null&&el!=null?el.loginTransport():current;
    }
    InetAddress localAddress(){
        SessionSocket current=socket;
        return current==null?(el==null?null:el.localAddress()):current.localAddress;
    }
    private boolean outputFailed(){
        SessionSocket current=socket;
        return current!=null&&current.outputFailed();
    }
    void wakeReceiver(){
        SessionSocket current=socket;
        if(current!=null)current.wake();
    }
    volatile boolean connected;
    final boolean parrot;
    private boolean speaking;
    private int source,seq;
    private long lastVoice;
    static long now(){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());}
    Master(String call,int id,String host,int port,int tg,byte[] secret,Listener listener){
        this(call,id,host,port,tg,secret,listener,false);
    }
    Master(String call,int id,String host,int port,int tg,byte[] secret,Listener listener,boolean parrot){
        super("Relay DMR terminal");el=null;iax=null;
        this.parrot=parrot;nxdn=null;p25=null;star=null;m17=null;ysf=null;
        if(!call.matches("[A-Z0-9]{3,7}")||!call.matches(".*[A-Z].*")||!call.matches(".*[0-9].*"))
            throw new IllegalArgumentException("Check the call sign");
        tgif=Destination.homebrew(tg)?new Tgif(this,id):null;
        if(tgif!=null){
            if(parrot||id<100000000||id>999999999)throw new IllegalArgumentException("Check DMR ID and suffix");
            id/=100;
        }
        if(id<1000000||id>9999999)throw new IllegalArgumentException("Use a seven-digit DMR ID");
        if(Destination.self(tg,id))throw new Destination.OwnId();
        if(!Destination.valid(tg))throw new IllegalArgumentException("Check the talkgroup number");
        if(Destination.network(tg).custom()&&host.indexOf(':')>=0)LoginInput.ipv6(host);
        else if(host.length()>253||!host.matches("[A-Za-z0-9][A-Za-z0-9.-]*[A-Za-z0-9]"))
            throw new IllegalArgumentException("Enter only the master hostname or IPv4 address");
        if(secret.length==0)throw new IllegalArgumentException("Enter a hotspot security password");
        this.call=call;this.id=id;this.host=host;this.port=port;this.tg=tg;
        key=secret.clone();this.listener=listener;listenOnly=listener.listenOnly();
    }
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static ByteBuffer le(int length){return ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);}
    private void send(int type,byte[] data)throws IOException{
        byte[] packet=le(18+data.length).put(ascii("REWIND01")).putShort((short)type)
            .putShort((short)0).putInt(seq++).putShort((short)data.length).put(data).array();
        socket.send(packet);
    }
    private void hello()throws IOException{
        byte[] agent=ascii("Relay Android 0.4");
        send(0,le(5+agent.length).putInt(id).put((byte)0x21).put(agent).array());
    }
    String target(){return m17!=null?m17.target:star!=null?star.target:parrot?"Parrot 9990":Destination.target(tg);}
    private int rtSeq;
    private volatile boolean transmitting;
    boolean transmitting(){return transmitting;}
    volatile long occupiedUntil,lastAck;
    private volatile int permittedGroup;
    private int limitSeconds;
    private byte[] txHeader;
    private int txLimitMs;
    private boolean oneShot;
    private long armDeadline;
    private boolean claimed;
    private volatile long occupiedGeneration,claimGeneration;
    // Audio setup polls this without holding the network lock. A short
    // caller can finish before the recorder or the main queue wakes.
    long reservedTurn(){return claimGeneration;}
    long channelTurn(){return el!=null?el.generation:occupiedGeneration;}
    synchronized boolean unlockGroup(int displayed,int seconds,boolean once){
        if(outputFailed()||listenOnly||star!=null&&!star.writable||parrot||cancelled||!connected||request!=0||transmitting||claimed||tg!=displayed||
                (seconds!=15 && !(seconds==10&&tg==Destination.M17_ECHO) && seconds!=30 && seconds!=60 && seconds!=90 && seconds!=120 && seconds!=180))return false;
        permittedGroup=tg;limitSeconds=tg==Destination.M17_ECHO?10:seconds;oneShot=once;
        armDeadline=once?listener.elapsedTimeMs()+60000:Long.MAX_VALUE;
        return true;
    }
    synchronized boolean enabled(){return !outputFailed()&&!listenOnly&&permittedGroup==tg && !parrot && connected && !cancelled &&
        request==0 && (claimed||listener.elapsedTimeMs()<armDeadline);}
    // Buffered packets are not speech yet. Do not refresh a heartbeat,
    // create a caller, or extend the PTT reservation with this clock.
    private volatile long openingUntil;
    void reflectorOpening(int millis){
        // Leave the worker one packet period to publish the result of its
        // timer before a simultaneous main-thread handoff tears it down.
        int period=p25!=null?20:m17!=null?40:100;
        openingUntil=millis>0?listener.elapsedTimeMs()+millis+period:0;
    }
    void voiceHeader(long time,int idle){
        // One window per turn. Retransmitted headers cannot restart it.
        if(openingUntil==0)openingUntil=time+idle;
    }
    void clearOpening(){openingUntil=0;}
    // Only a validated terminator may release a pending handoff early.
    // A header replacement or rejected packet must not tear down the route.
    volatile Runnable openingEnded;
    void endOpening(){
        if(openingUntil==0)return;
        clearOpening();
        Runnable callback=openingEnded;
        if(callback!=null)callback.run();
    }
    long bufferedOpeningMillis(){
        // D-STAR headers still use uptime. DMR and the reflector
        // receivers use elapsed time so sleep counts toward a handoff.
        return bufferedOpeningMillis(star!=null?now():listener.elapsedTimeMs());
    }
    long bufferedOpeningMillis(long time){
        long until=openingUntil;
        return until==0?0:Math.max(0L,until-time);
    }
    long iaxHoldMillis(){return iax==null?0:iax.peer.keyedRemaining();}
    private boolean mayChangeEchoRoute(){
        return el!=null&&connected&&!cancelled&&!stopRequested&&!claimed&&!transmitting&&!occupied();
    }
    boolean requestEchoProxy(){
        long turn;
        synchronized(this){
            if(!mayChangeEchoRoute())return false;
            turn=el.generation;
        }
        // The media worker can call back while holding the peer lock.
        // Never wait for that lock while holding the radio reservation.
        if(!el.idleForProxy())return false;
        synchronized(this){
            return mayChangeEchoRoute()&&el.commitProxy(turn);
        }
    }
    // EchoLink publishes the playback deadline before clearing busy.
    synchronized boolean occupied(){return el!=null&&el.busy||trafficTime()<occupiedUntil||iax!=null&&!iax.peer.ready();}
    // Protocol timers can use uptime. A transmit permit must also count
    // sleep, including a hardware press before the network worker wakes.
    static final long CONFIRMATION_MS=11000;
    // Allow for clock sampling skew, but require a new confirmation
    // if setup straddles a short device suspend.
    static final long SETUP_SLEEP_MS=250;
    // Owned by the reflector receiver. A queued packet still advances
    // protocol timers, but cannot authorize a new hardware or screen press.
    boolean queuedReflectorReply,reflectorSetupPollPending;
    // ReflectorRoute records elapsed time at dequeue, before a callback,
    // codec or PONG write can stall. Other transports supply their own time.
    long reflectorReceipt=Long.MAX_VALUE;
    long reflectorPollTime=Long.MIN_VALUE;
    long confirmationTime(long now){
        // M17 and DPlus receive unsolicited keepalives. The three polling
        // modes need a new outbound poll after a retained-socket handoff.
        long floor=confirmAfter;
        if(floor!=Long.MIN_VALUE&&(p25!=null||ysf!=null||nxdn!=null)&&reflectorPollTime<=floor)
            return Long.MIN_VALUE;
        return queuedReflectorReply||reflectorSetupPollPending?Long.MIN_VALUE:Math.min(now,reflectorReceipt);
    }
    private volatile long confirmedElapsed=Long.MIN_VALUE;
    private volatile long confirmAfter=Long.MIN_VALUE;
    // A delayed key may reach the UI after the new path has already
    // answered. Keep the first confirmation in both input clock domains.
    // Subsequent heartbeats must not keep moving the press boundary.
    static final class RoutePermit {
        final boolean pending;
        final long uptime,elapsed;
        RoutePermit(){pending=true;uptime=elapsed=0;}
        RoutePermit(Listener clock){
            pending=false;
            uptime=clock.buttonUptimeMs();
            elapsed=clock.elapsedTimeMs();
        }
    }
    private final java.util.concurrent.atomic.AtomicReference<RoutePermit> routePermit=
        new java.util.concurrent.atomic.AtomicReference<>();
    private RoutePermit claimedRoute;
    RoutePermit pressRoute(){return routePermit.get();}
    boolean checkingRoute(){
        RoutePermit current=routePermit.get();
        return current!=null&&current.pending;
    }
    private void checkRouteReply(){
        RoutePermit request=routePermit.get();
        if(request!=null&&request.pending&&freshAck()&&routePermit.compareAndSet(request,new RoutePermit(listener)))
            listener.routeConfirmed();
    }
    volatile Object reflectorBoundary;
    void requireAckAfter(long elapsed){
        confirmAfter=elapsed;
        routePermit.set(new RoutePermit());
        checkRouteReply(); // A valid reply may have raced publication of the request.
        if(el!=null&&!listenOnly)el.pathChanged();
        if(m17!=null||ysf!=null||p25!=null||nxdn!=null||star!=null){
            reflectorBoundary=new Object();
            wakeReceiver();
        }
    }
    void acknowledge(long protocolTime){
        acknowledge(protocolTime,confirmationTime(listener.elapsedTimeMs()));
    }
    void acknowledge(long protocolTime,long receivedElapsed){
        lastAck=protocolTime;
        confirmedElapsed=receivedElapsed;
        checkRouteReply();
    }
    void acknowledgeVoice(long receivedElapsed){
        // A reorder timer may run after the socket drains, after a newer
        // heartbeat, or after another sleep. Playback cannot renew a permit.
        if(receivedElapsed<=confirmedElapsed||queuedReflectorReply||reflectorSetupPollPending)return;
        long age=listener.elapsedTimeMs()-receivedElapsed;
        if(age<0||age>CONFIRMATION_MS)return;
        lastAck=now()-age;
        confirmedElapsed=receivedElapsed;
        checkRouteReply();
    }
    boolean freshAck(){
        long confirmed=confirmedElapsed;
        if(confirmed<=confirmAfter)return false;
        long elapsed=listener.elapsedTimeMs();
        return elapsed>=confirmed&&elapsed-confirmed<=CONFIRMATION_MS&&
            (iax!=null?elapsed:now())-lastAck<=CONFIRMATION_MS;
    }
    enum Reservation {
        READY(null),
        BUSY("Channel busy • release PTT"),
        EXPIRED("PTT delayed. Release and press again."),
        WAS_BUSY("Channel was busy. Release and press again."),
        WAITING("Waiting for station • release PTT"),
        UNAVAILABLE("PTT unavailable • release PTT");
        final String message;
        Reservation(String message){this.message=message;}
    }
    // Android key downTime is uptime, but some modes use elapsed realtime.
    // Compare durations only, including time spent waiting for this lock.
    Reservation reserve(long down,java.util.function.LongSupplier uptime){
        return reserve(down,uptime,false);
    }
    Reservation reserveAccessory(long received,java.util.function.LongSupplier elapsed){
        return reserve(received,elapsed,true);
    }
    private synchronized Reservation reserve(long down,java.util.function.LongSupplier clock,boolean accessory){
        RoutePermit route=routePermit.get();
        if(down!=0){
            long time=trafficTime();
            long age=clock.getAsLong()-down;
            if(age<0||age>1000)return Reservation.EXPIRED;
            if(time-age<occupiedUntil)return occupied()?Reservation.BUSY:Reservation.WAS_BUSY;
        }
        if(!enabled()||claimed||transmitting)return Reservation.UNAVAILABLE;
        if(occupied())return Reservation.BUSY;
        Reservation result=admitRoute(route,down,accessory);
        if(result!=Reservation.READY)return result;
        claimedRoute=route;
        claimed=true;claimGeneration=channelTurn();
        return Reservation.READY;
    }
    synchronized boolean reserve(){
        return reserve(0,null)==Reservation.READY;
    }
    synchronized boolean canStart(){
        return claimed && enabled() && claimGeneration==channelTurn() && !occupied() && freshAck() && claimedRoute==routePermit.get();
    }
    synchronized void lockGroup(){permittedGroup=0;claimed=false;}
    synchronized void releaseGroup(){
        if(oneShot)lockGroup();
        claimed=false;
    }
    synchronized void startGroup()throws IOException{
        if(!canStart()||transmitting)throw new IOException("Group locked or busy");
        if(el!=null)el.begin();
        if(el!=null||iax!=null){started=listener.elapsedTimeMs();txLimitMs=limitSeconds*1000;transmitting=true;return;}
        if(nxdn!=null||p25!=null||ysf!=null||m17!=null||star!=null||tgif!=null){
            started=listener.elapsedTimeMs();txLimitMs=limitSeconds*1000;
            if(nxdn!=null)nxdn.begin();else if(p25!=null)p25.begin();else if(ysf!=null)ysf.begin();else if(m17!=null)m17.begin();else if(tgif!=null)tgif.begin();else star.begin();
            transmitting=true;return;
        }
        int dest=Destination.number(permittedGroup);
        startCall(new byte[]{(byte)(Destination.direct(permittedGroup)?3:0),0,4,(byte)(dest>>16),(byte)(dest>>8),(byte)dest,
            (byte)(id>>16),(byte)(id>>8),(byte)id,0,0,0},limitSeconds*1000);
    }
    private void startCall(byte[] header,int limit)throws IOException{
        started=listener.elapsedTimeMs();txLimitMs=limit;txHeader=header;
        if(claimedRoute!=pressRoute())throw new IOException("Network changed • release PTT");
        realtime(0x911,txHeader);
        transmitting=true;
    }
    private volatile long echoUntil;
    private long started;
    private byte[] privateLC(){
        return new byte[]{3,0,4,0,0x27,0x06,(byte)(id>>16),(byte)(id>>8),(byte)id,0,0,0};
    }
    private void realtime(int type,byte[] data)throws IOException{
        byte[] packet=le(18+data.length).put(ascii("REWIND01")).putShort((short)type)
            .putShort((short)1).putInt(rtSeq++).putShort((short)data.length).put(data).array();
        socket.send(packet);
    }
    // Private 9990 does not claim a talkgroup. Validate the original
    // accessory report or Android key before opening the audio route.
    Reservation echoAdmission(long down,long received){
        RoutePermit route=pressRoute();
        boolean accessory=received!=0;
        long edge=accessory?received:down;
        if(edge!=0){
            long at=accessory?listener.elapsedTimeMs():listener.buttonUptimeMs();
            if(edge>at||at-edge>1000)return Reservation.EXPIRED;
        }
        if(!parrot||listenOnly||!connected||cancelled||transmitting||outputFailed())return Reservation.UNAVAILABLE;
        return admitRoute(route,edge,accessory);
    }
    private Reservation admitRoute(RoutePermit route,long edge,boolean accessory){
        if(!freshAck()||route!=pressRoute()||route!=null&&route.pending)return Reservation.WAITING;
        if(route!=null&&edge!=0&&edge<=(accessory?route.elapsed:route.uptime))return Reservation.EXPIRED;
        return Reservation.READY;
    }
    synchronized boolean canBeginEcho(){
        return parrot&&!listenOnly&&connected&&!cancelled&&!transmitting&&!outputFailed()&&freshAck();
    }
    synchronized void beginEcho(RoutePermit route)throws IOException{
        if(!canBeginEcho()||route!=pressRoute()||route!=null&&route.pending)
            throw new IOException("Parrot connection changed • release PTT");
        // The previous reply may have lost its END or still be reordering.
        // Never carry its anonymous speech across a new private request.
        echoUntil=0;
        finishReceive(listener.elapsedTimeMs());
        claimedRoute=route;
        startCall(privateLC(),10500);
    }
    void writeVoice(byte[] bytes)throws IOException{write(bytes,false);}
    void writeTail(byte[] bytes)throws IOException{write(bytes,true);}
    private synchronized void write(byte[] bytes,boolean last)throws IOException{
        if((nxdn!=null||m17!=null)&&claimed&&claimGeneration!=occupiedGeneration)
            throw new IOException("Channel busy • release PTT and wait for a gap");
        if(outputFailed()||listenOnly||!transmitting||cancelled||!connected||bytes.length!=burst()||listener.elapsedTimeMs()-started>=txLimitMs||
                (parrot?!freshAck()||claimedRoute!=pressRoute():!canStart()))
            throw new IOException("Transmit stopped");
        if(el!=null)el.write(bytes,last);else if(iax!=null)iax.peer.write(IaxLink.unpack(bytes));else if(nxdn!=null)nxdn.voice(bytes);else if(p25!=null)p25.voice(bytes,last);else if(ysf!=null)ysf.voice(bytes,last);else if(m17!=null)m17.voice(bytes,last);else if(tgif!=null)tgif.voice(bytes,last);else if(star!=null)star.voice(bytes);else realtime(0x920,bytes);
    }
    synchronized void endCall()throws IOException{
        if(!transmitting)return;
        transmitting=false;
        if(parrot)echoUntil=listener.elapsedTimeMs()+25000;
        if(el!=null)el.release();else if(iax!=null)iax.peer.release();else if(nxdn!=null)nxdn.stop();else if(p25!=null)p25.stop();else if(ysf!=null)ysf.stop();else if(m17!=null)m17.stop();else if(tgif!=null)tgif.stop();else if(star!=null)star.end();else realtime(0x912,txHeader);
    }
    // No worker will run its normal cleanup for an expired login.
    void discardUnstarted(){
        disconnect();
        Arrays.fill(key,(byte)0);
        if(el!=null)el.clearProfile();
        if(iax!=null)iax.peer.close();
    }
    void disconnect(){stopRequested=true;cancelled=true;wakeReceiver();if(el!=null)el.stop();lockGroup();}
    private int u24(byte[] b,int i){return ((b[i]&255)<<16)|((b[i+1]&255)<<8)|(b[i+2]&255);}
    static final int BURST_WAIT=75;
    private final DmrOrder bursts=new DmrOrder(-1,this::emitBurst);
    // Rewind speech and empty terminators have no station ID. Only use
    // sequence continuity across a rapid handoff on the same subscription.
    private int headerSerial,headerSource,priorSerial,priorSource;
    private long handoffUntil;
    private boolean previousCall(int serial,long time){
        // Subtract before comparing so the interval can cross 32-bit wrap.
        return acceptAudio&&time<handoffUntil&&serial-priorSerial>=0&&headerSerial-serial>0;
    }
    private boolean previousTail(int serial,long time){
        // A separate voice counter may restart far behind the header.
        // Only anonymous packets inside the four-burst window are ambiguous.
        return previousCall(serial,time)&&headerSerial-serial<=4;
    }
    private void startReceive(int serial,int from,long time){
        int step=bursts.distance(serial);
        if(headerSource!=0&&headerSource!=from&&time-lastVoice<=1200&&
                step>0&&step<=4&&serial-headerSerial>0){
            priorSerial=headerSerial;priorSource=headerSource;handoffUntil=time+1200;
        }else handoffUntil=0;
        headerSerial=serial;headerSource=from;
        if(from!=0)voiceHeader(time,Destination.BM_IDLE_MS);
        lastVoice=time;bursts.start(serial);
    }
    private void emitBurst(byte[] payload,long time){
        if(payload==null){endOpening();finishReceive(time);return;}
        boolean first=!speaking;
        int skipped=first?0:bursts.skipped;
        speaking=true;
        if(!cancelled)bursts.deliver(listener,source,payload,skipped,time);
        if(first)clearOpening();
    }
    private void finishReceive(long time){
        if(acceptAudio&&!parrot)occupy(time,true);
        complete();source=0;acceptAudio=false;
    }
    // The UI can stop waiting while a reply is in flight to its main queue.
    // Retire only unanswered requests. Never cut off speech already underway.
    synchronized boolean stopWaitingForEcho(){
        if(!parrot||speaking||transmitting||echoUntil==0)return false;
        echoUntil=0;
        finishReceive(listener.elapsedTimeMs());
        return true;
    }
    private void complete(){
        // Explicit END, idle expiry and a superseding header all consume
        // the one private reply. A header alone does not count as speech.
        if(parrot&&speaking)echoUntil=0;
        clearOpening();
        bursts.clear();
        if(!cancelled && speaking)listener.audio(source,null);
        speaking=false;
    }
    private boolean acceptAudio=false;
    // Once a missing terminator closes a call, late payloads have no reliable
    // speaker or destination. Wait for a fresh header before accepting audio.
    synchronized void expireReceive(long time){
        if(cancelled||request!=0){bursts.clear();return;}
        if(parrot&&time>=echoUntil){complete();source=0;acceptAudio=false;return;}
        // A wake after idle must not play a held burst from the old turn.
        if(acceptAudio&&time-lastVoice>=Destination.BM_IDLE_MS){
            complete();source=0;acceptAudio=false;
        }else bursts.expire(time);
    }
    // A pending reorder timer may yield to the packet we just read.
    // A closed subscription, expired call or Parrot window never does.
    synchronized void receiveSpeech(int serial,byte[] payload,long time){
        if(time-lastVoice>=Destination.BM_IDLE_MS||parrot&&time>=echoUntil||request!=0)
            expireReceive(time);
        voice(0x920,serial,payload,time);
    }
    void voice(int type,int serial,byte[] payload){voice(type,serial,payload,listener.elapsedTimeMs());}
    synchronized void voice(int type,int serial,byte[] payload,long time){
        if(cancelled||request!=0||parrot&&(time>=echoUntil||echoUntil==0))return;
        boolean repair=type==0x920&&payload.length==27&&acceptAudio&&
            time-lastVoice<Destination.BM_IDLE_MS&&!previousTail(serial,time)&&bursts.fillsDue(serial,time);
        if(!repair)bursts.expire(time);
        // Expiry may have just delivered a queued terminator.
        if(parrot&&echoUntil==0)return;
        if(type==0x911 && payload.length>=9){
            int from=u24(payload,6);
            int dst=u24(payload,3);
            boolean wanted=parrot ? (payload[0]&63)==3 && dst==id && from==9990
                : Destination.direct(tg)?(payload[0]&63)==3&&dst==id&&from==Destination.number(tg)
                : (payload[0]&63)==0 && dst==tg;
            if(wanted&&from==priorSource&&previousCall(serial,time))return;
            boolean duplicate=acceptAudio&&wanted&&headerSource==from&&headerSerial==serial&&time<handoffUntil;
            if(wanted&&!parrot){
                if(from==id && transmitting){complete();acceptAudio=false;return;}
                occupiedGeneration++;occupy(time,false);
            }
            // A new header beyond a held end starts another call even
            // when the same operator immediately presses PTT again.
            if(!wanted||source!=from||bursts.afterEnd(serial)){
                complete();
                if(parrot&&echoUntil==0){source=0;acceptAudio=false;return;}
            }
            source=from;acceptAudio=wanted;
            if(wanted&&!duplicate&&!speaking&&!bursts.pending())startReceive(serial,from,time);
        }else if(type==0x912){
            // A delayed end carrying link control belongs to its own caller.
            // Some servers send an empty end, with no identity to compare.
            if(acceptAudio&&payload.length!=0){
                boolean individual=parrot||Destination.direct(tg);
                if(payload.length<9||u24(payload,6)!=source||u24(payload,3)!=(individual?id:tg)
                    ||(payload[0]&63)!=(individual?3:0))return;
            }
            if(!acceptAudio||bursts.ending()||(payload.length==0&&previousTail(serial,time)))return;
            if(bursts.distance(serial)<=0){bursts.flush(time);endOpening();finishReceive(time);}
            else bursts.offer(serial,null,time);
        }else if(type==0x920 && acceptAudio && payload.length==27){
            if(previousTail(serial,time))return;
            // Some peers start speech on a different counter from the header.
            if(!speaking&&!bursts.pending()&&bursts.distance(serial)<=0)bursts.start(serial-1);
            if(speaking&&bursts.distance(serial)<0){
                bursts.late(listener,serial,payload,time);
                return;
            }
            if(!bursts.offer(serial,payload,time,listener.radioPlaybackGuard()))return;
            if(!parrot&&acceptAudio){occupiedGeneration++;occupy(time,false);}
            lastVoice=time;
        }
    }
    interface Resolver {InetAddress[] resolve(String name)throws UnknownHostException;}
    // Set on the new worker before start. A network change can invalidate
    // cached addresses and DNS64 prefixes even when the hostname is unchanged.
    private boolean recovering;
    // Only a fully accepted DMR session can nominate a route. A failed
    // replacement never forwards the old preference to a later attempt.
    private volatile InetAddress confirmedDmr;
    private InetAddress preferredDmr;
    ReflectorRoute.Path dialingReflector,preferredReflector;
    private volatile ReflectorRoute.Path confirmedReflector;
    boolean reflectorEstablished(){return confirmedReflector!=null;}
    void reflectorLinked(){
        confirmedReflector=dialingReflector;
        connected=true;
    }
    void recoverFrom(Master previous){
        recovering=true;
        if(previous!=null&&previous.confirmedDmr!=null&&previous.port==port&&previous.host.equals(host)
                &&previous.call.equals(call)&&previous.id==id&&previous.listenOnly==listenOnly
                &&previous.tg==tg&&previous.parrot==parrot
                &&(tgif==null?previous.tgif==null:previous.tgif!=null&&previous.tgif.endpoint==tgif.endpoint))
            preferredDmr=previous.confirmedDmr;
        if(previous!=null&&previous.confirmedReflector!=null&&previous.tg==tg
                &&previous.call.equals(call)&&previous.id==id&&previous.listenOnly==listenOnly
                &&(star==null?previous.star==null:previous.star!=null&&star.ref.equals(previous.star.ref)))
            preferredReflector=previous.confirmedReflector;
        if(iax!=null)iax.recoverFrom(previous);
        if(el!=null)el.recoverFrom(previous);
    }
    boolean refreshDns(){return recovering||iax!=null&&iax.history.freshLookup();}
    Resolver resolver=this::lookup;
    private InetAddress[] lookup(String name)throws UnknownHostException{
        if(cancelled)throw new UnknownHostException();
        SessionDns dns=listener.sessionDns();
        if(dns==null)return InetAddress.getAllByName(name);
        try{
            InetAddress[] addresses=dns.radio(name,()->!cancelled,refreshDns());
            if(!cancelled&&addresses.length>0)return addresses;
        }catch(IOException unavailable){}
        throw new UnknownHostException();
    }
    private static boolean terminalReply(int type){
        return type==1||type==0x929||type==0x200||type==8;
    }
    private static String terminalReason(int type,int stage){
        return (type==8?"Master requested a redirect":type==0x200?"Master busy":stage==2?"Talkgroup request declined":"Terminal session closed")
            +" • code "+Integer.toHexString(type);
    }
    // Only the initial station identification can go to another address.
    // Close each unanswered socket before trying the next. Hand the first login
    // packet back to the normal state machine without sending a second hello.
    private enum LoginAction { REPEAT_HELLO, NEXT_ADDRESS, REPLACE_PORT }
    // Set before start. Never query Android on the connected media path.
    java.util.function.Supplier<?> setupPath;
    static final class SetupPathLost extends IOException {}
    private Object initialPath;
    void checkSetupPath()throws IOException{
        if(setupPath==null)return;
        if(cancelled)throw new InterruptedIOException();
        SessionSocket.checkInterrupted();
        Object current=setupPath.get();
        if(cancelled)throw new InterruptedIOException();
        SessionSocket.checkInterrupted();
        if(current==null||initialPath!=null&&!initialPath.equals(current))throw new SetupPathLost();
        initialPath=current;
    }
    // One immutable sample from this link, independent of the current caller.
    private static final class PingSample {
        final long sent,received;
        PingSample(long sent,long received){this.sent=sent;this.received=received;}
    }
    private volatile PingSample dmrPing;
    String dmrPingText(){
        if(!connected||cancelled||star!=null||p25!=null||nxdn!=null||ysf!=null||
            m17!=null||iax!=null||el!=null)return null;
        PingSample sample=dmrPing;
        if(sample==null||sample.sent<=confirmAfter)return "Waiting for reply";
        long age=listener.elapsedTimeMs()-sample.received;
        if(age<0||age>CONFIRMATION_MS)return "Waiting for reply";
        long ms=sample.received-sample.sent;
        return ms==0?"<1 ms":ms+" ms";
    }
    class DmrDial {
        void checkPath()throws IOException{checkSetupPath();}
        // An expired reply cannot advance login. Keep draining for a
        // definitive refusal even if the old network has disappeared.
        void checkLoginPath(long start)throws IOException{
            if(setupPath==null||loginExpired(start))return;
            try{checkPath();}
            catch(SetupPathLost moved){if(!loginExpired(start))throw moved;}
        }
        long time(){return Master.now();}
        long started,ping;
        // Login phases have a real elapsed budget, including deep sleep.
        // Translate the remaining budget to the socket's uptime clock.
        private long loginElapsed,setupSleep;
        long loginReceipt(){
            // A queued reply still establishes listening. Subsequent
            // ping/pong must independently establish transmit readiness.
            return listener.suspendedMs()-setupSleep>SETUP_SLEEP_MS?Long.MIN_VALUE:receipt;
        }
        long beginLoginPhase(){
            loginElapsed=listener.elapsedTimeMs();
            return time();
        }
        long loginDeadline(long start,long now){
            return Math.min(start+16000,now+16000-(listener.elapsedTimeMs()-loginElapsed));
        }
        // Joining the new group and dropping the old one each get five
        // seconds. A suspended socket wait must not renew either window.
        private long switchUntil,switchElapsedUntil;
        void beginSwitchStep(){
            switchElapsedUntil=listener.elapsedTimeMs()+5000;
            switchUntil=time()+5000;
        }
        long switchDeadline(long now){
            return Math.min(switchUntil,now+(switchElapsedUntil-listener.elapsedTimeMs()));
        }
        boolean switchExpired(){
            long now=time();
            return now>=switchDeadline(now);
        }
        boolean loginExpired(long start){
            long now=time();
            return now>=loginDeadline(start,now);
        }
        private boolean identificationTooLate(){
            long now=time();
            return now+5000>=loginDeadline(started,now);
        }
        // Only the receiver thread owns these timers. Neither protocol
        // reliably echoes a request ID. Count at most one reply per probe.
        private boolean awaitingPong,unambiguousProbe;
        private static final int QUEUE_LIMIT=8;
        private int examined,voiceSlots;
        // A heartbeat or explicit close can sit behind a second of DMR
        // audio. Discount at most 16 distinct queued voice positions per
        // probe. Duplicates still count and speech never renews the link.
        void queuedVoice(int serial){
            int bit=1<<(serial&15);
            if((voiceSlots&bit)==0){
                examined--;
                voiceSlots|=bit;
            }
        }
        // Once login expires, parse up to eight waiting datagrams with the
        // ordinary phase checks. A close or refusal outranks a late ACK.
        // Never treat a delayed reply as silence and automatically redial.
        boolean lateLogin;
        // A reply queued across deep sleep cannot establish a fresh route.
        // Drain already waiting datagrams before opening a new probe window.
        private long probeElapsed=Long.MIN_VALUE;
        void beginProbe(){
            // Neither DMR protocol echoes a nonce. A retry can get the old reply.
            unambiguousProbe=!awaitingPong;
            probeElapsed=listener.elapsedTimeMs();
            // At the drain limit we never observed an empty socket. The next
            // datagram may be an old reply, indistinguishable from a new one.
            // Keep the normal ping cadence but skip credit for this probe.
            awaitingPong=examined<QUEUE_LIMIT;
            examined=voiceSlots=0;
        }
        boolean staleProbe(){
            return probeElapsed!=Long.MIN_VALUE&&listener.elapsedTimeMs()-probeElapsed>CONFIRMATION_MS;
        }
        // Consume already queued packets in order before opening a new
        // response window or declaring a live session lost. Leave parsing,
        // group checks, explicit close and endpoint validation to the caller.
        boolean queuedSession(byte[] data)throws IOException{
            while(buffered==0&&examined<QUEUE_LIMIT&&!cancelled){
                int n=socket.readNow(data);
                if(n<0)break;
                examined++;
                bufferReply(n);
            }
            if(cancelled)throw new InterruptedIOException();
            return buffered>0;
        }
        // UDP delivery can finish just after the final empty read. Give
        // the selector a single bounded window to classify the failure.
        // Keep the original login deadline and eight-datagram budget.
        // Neither a late ACK nor a socket error can reopen authentication.
        private long classifyUntil;
        boolean expiredLoginReply(byte[] data)throws InterruptedIOException{
            try{
                if(queuedSession(data))return true;
                if(cancelled||examined>=QUEUE_LIMIT)return false;
                long now=Master.now();
                if(classifyUntil==0)classifyUntil=now+25;
                if(now>=classifyUntil)return false;
                bufferReply(socket.readFor(data,classifyUntil-now));
                if(cancelled)throw new InterruptedIOException();
                if(buffered<=0)return false;
                examined++;
                return true;
            }catch(InterruptedIOException interrupted){throw interrupted;}
            catch(IOException closed){
                // A path that disappeared after a late login reply must
                // not turn it into a retryable transport failure.
                return false;
            }
        }
        void subscribed(){dmrPing=null;awaitingPong=false;probeElapsed=Long.MIN_VALUE;}
        boolean takePong(){
            if(!awaitingPong)return false;
            awaitingPong=false;
            if(staleProbe())return false;
            if(unambiguousProbe&&probeElapsed>confirmAfter&&receipt>=probeElapsed&&
                receipt-probeElapsed<=CONFIRMATION_MS)dmrPing=new PingSample(probeElapsed,receipt);
            return true;
        }
        // A pre-handoff ping can keep the socket alive, but only a probe
        // sent after the route recovered may restore a transmit permit.
        long pongReceipt(){return probeElapsed<=confirmAfter?Long.MIN_VALUE:receipt;}
        int buffered;
        // Audio callbacks can run between a nonblocking read and parsing.
        // Keep the original receipt time for the transmit readiness check.
        long receipt;
        private void bufferReply(int n){
            buffered=n;
            if(n>0)receipt=listener.elapsedTimeMs();
        }
        private InetAddress selected;
        // Multi-address logins already have a fallback. For a single
        // silent Homebrew address allow one more identification only.
        long identifyAgain=Long.MAX_VALUE;
        SessionSocket retryIdentification(byte[] data)throws IOException{
            identifyAgain=Long.MAX_VALUE;
            // Leave at least one full five-second window before expiry.
            if(buffered!=0||cancelled||identificationTooLate())return socket;
            // Bind before releasing the first port so a delayed challenge
            // from the lost exchange cannot be used on the replacement.
            SessionSocket replacement=new SessionSocket(selected,port);
            try{
                // A late heartbeat or voice burst cannot answer RPTL. Check
                // the original port before replacing it. If all eight reads
                // are spent, stay on it in case a refusal follows the noise.
                checkPath();
                if(queuedLogin(data,LoginAction.REPLACE_PORT))return socket;
                if(cancelled||identificationTooLate())return socket;
                SessionSocket original=socket;
                socket=replacement;
                original.close();
                if(cancelled)throw new InterruptedIOException();
                tgif.identify(replacement);
                return replacement;
            }finally{
                // Once installed, the session's outer finally owns it.
                if(socket!=replacement)replacement.close();
            }
        }
        void confirmed(){confirmedDmr=selected;}
        List<InetAddress> candidates(InetAddress[] answers){
            InetAddress preferred=preferredDmr;
            preferredDmr=null;
            return SessionSocket.candidates(answers,preferred);
        }
        // Delayed voice and keepalives do not answer the initial hello.
        // A challenge or explicit refusal must still pin us to this peer.
        private boolean loginReply(byte[] b,int n){
            if(tgif!=null){
                String tag=new String(b,0,Math.min(7,n),StandardCharsets.US_ASCII);
                return Tgif.refused(tag)||n==10&&tag.startsWith("RPTACK");
            }
            if(n<18||!new String(b,0,8,StandardCharsets.US_ASCII).equals("REWIND01"))return false;
            ByteBuffer packet=ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
            int type=packet.getShort(8)&65535;
            return (packet.getShort(16)&65535)==n-18&&(type==2||terminalReply(type));
        }
        private int challengeSerial,challengeFlags,challengeWord;
        private long duplicateUntil;
        private boolean repeatedChallenge(ByteBuffer b,int stage){
            // During login the master may repeat the nonce under a new serial.
            return stage!=0&&b.getShort(16)==4&&b.getInt(18)==challengeWord&&
                (stage==1||b.getInt(12)==challengeSerial&&b.getShort(10)==challengeFlags&&time()<duplicateUntil);
        }
        // REWIND acknowledgments can be empty or identical on a return visit.
        // Neither switch step may spend a reply that preceded its request.
        // Old media is already suppressed while tuning. Preserve refusals.
        String beforeSwitch(byte[] data)throws IOException{
            for(int i=0;i<QUEUE_LIMIT&&!cancelled;i++){
                int n=socket.readNow(data);
                if(n<0)return null;
                if(!loginReply(data,n))continue;
                ByteBuffer b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
                int type=b.getShort(8)&65535;
                if(terminalReply(type))return terminalReason(type,3);
                if(!repeatedChallenge(b,3))return "Unexpected authentication challenge";
            }
            // Without an empty read, fall back to the last confirmed group.
            return "Switch unconfirmed";
        }
        // Before retiring a port or repeating identification, allow one
        // bounded selector window for a challenge or refusal racing the
        // final empty read. Noise cannot reset either budget.
        int readLoginBoundary(byte[] data,long wait)throws IOException{
            return socket.readFor(data,wait);
        }
        private boolean queuedLogin(byte[] buffer,LoginAction action)throws IOException{
            long until=0;
            for(int i=0;buffered==0&&i<QUEUE_LIMIT&&!cancelled;i++){
                int n=socket.readNow(buffer);
                if(n<0){
                    long now=time();
                    if(until==0)until=Master.now()+Math.min(25,loginDeadline(started,now)-now);
                    long wait=until-Master.now();
                    if(wait<=0)break;
                    n=readLoginBoundary(buffer,wait);
                    if(n<=0)break;
                }
                if(n<0)break;
                if(n>0&&loginReply(buffer,n))bufferReply(n);
                // A full queue does not establish silence. Keep reading
                // this port instead of repeating a login on the same peer.
                if(i==QUEUE_LIMIT-1&&action!=LoginAction.NEXT_ADDRESS&&!cancelled)return true;
            }
            if(cancelled)throw new InterruptedIOException();
            return buffered>0;
        }
        SessionSocket open(byte[] buffer)throws IOException{
            if(cancelled)throw new InterruptedIOException();
            SessionSocket.checkInterrupted();
            checkPath();
            List<InetAddress> paths=candidates(host.indexOf(':')>=0?
                new InetAddress[]{LoginInput.ipv6(host)}:resolver.resolve(host));
            SessionSocket.checkInterrupted();
            if(paths.isEmpty())throw new UnknownHostException();
            setupSleep=listener.suspendedMs();
            started=beginLoginPhase();
            for(int i=0;i<paths.size();i++){
                if(cancelled)throw new InterruptedIOException();
                long until=loginDeadline(started,time());
                if(time()>=until)throw new SocketTimeoutException();
                boolean last=i+1==paths.size();
                SessionSocket attempt=null;
                boolean retain=false;
                try{
                    socket=attempt=new SessionSocket(paths.get(i),port);
                    if(cancelled)throw new InterruptedIOException();
                    SessionSocket.checkInterrupted();
                    checkPath();
                    if(setupPath!=null&&loginExpired(started))throw new SocketTimeoutException();
                    ping=time();
                    if(tgif==null)hello();else tgif.identify(attempt);
                    // The final address uses the remaining normal login timer.
                    if(!last){
                        long deadline=Math.min(until,ping+5000);
                        while(!cancelled&&time()<deadline&&!loginExpired(started)){
                            int n=attempt.readFor(buffer,deadline-time());
                            if(n>0&&loginReply(buffer,n)){bufferReply(n);break;}
                        }
                        if(!queuedLogin(buffer,LoginAction.NEXT_ADDRESS))continue;
                    }
                    selected=paths.get(i);
                    if(tgif!=null&&paths.size()==1)identifyAgain=ping+5000;
                    retain=true;
                    return attempt;
                }catch(SocketException|java.nio.channels.UnsupportedAddressTypeException error){
                    if(last||cancelled)throw error;
                }finally{
                    if(!retain&&attempt!=null){attempt.close();socket=null;}
                }
            }
            throw new SocketTimeoutException();
        }
        // Only convert a finite media deadline at the socket boundary.
        // Heartbeats and login continue to use protocol time.
        long mediaWake(long due){
            if(due==Long.MAX_VALUE)return due;
            return time()+Math.max(0L,due-listener.elapsedTimeMs());
        }
        // A selector can time out just as the missing burst reaches UDP.
        // Check once before advancing the reorder queue. Keep normal packet
        // validation and never poll again for idle, login or tune wakeups.
        int receiveMedia(byte[] buffer,long deadline,long burstDue)throws IOException{
            boolean queued=buffered>0;
            int n=receive(buffer,deadline);
            if(n==0&&burstDue!=Long.MAX_VALUE&&!cancelled&&request==0&&
                listener.elapsedTimeMs()>=burstDue)n=Math.max(0,socket.readNow(buffer));
            if(n>0&&!queued)receipt=listener.elapsedTimeMs();
            return n;
        }
        int receive(byte[] buffer,long deadline)throws IOException{
            SessionSocket.checkInterrupted();
            if(buffered>0){int result=buffered;buffered=0;return result;}
            return socket.readFor(buffer,deadline-time());
        }
    }
    public void run(){
        if(el!=null){el.run();return;}
        if(iax!=null){iax.run();return;}
        // Capture before reflector directory and hostname resolution.
        if(nxdn!=null||p25!=null||ysf!=null||m17!=null||star!=null){
            try{checkSetupPath();}
            catch(IOException moved){
                boolean report=!cancelled;
                cancelled=true;
                if(report)listener.failed("Network unavailable");
                return;
            }
        }
        if(nxdn!=null){nxdn.run();return;}
        if(p25!=null){p25.run();return;}
        if(ysf!=null){ysf.run();return;}
        if(m17!=null){m17.run();return;}
        if(star!=null){star.run();return;}
        runDmr(new DmrDial());
    }
    void runDmr(DmrDial dial){
        if(tgif!=null){tgif.run(dial);return;}
        String reason="Network unavailable";
        try{
            byte[] buf=new byte[2048];
            dial.open(buf);
            long last=dial.started,ping=dial.ping;
            int stage=0,changing=0;
            long leaveElapsed=Long.MIN_VALUE;
            long retryGroup=Long.MAX_VALUE;
            while(!cancelled){
                if(connected && request!=0 && changing==0){
                    speaking=false;source=0;acceptAudio=false;bursts.clear();clearOpening();
                    headerSource=0;handoffUntil=0;
                    if(Destination.direct(tg)&&Destination.direct(request)){
                        tg=request;request=0;listener.online();continue;
                    }
                    String blocked=dial.beforeSwitch(buf);
                    if(blocked!=null){reason=blocked;break;}
                    send(0x901,group(request));changing=1;dial.beginSwitchStep();
                }
                long now=dial.time();
                long deadline=changing==0?Long.MAX_VALUE:dial.switchDeadline(now);
                boolean switchExpired=now>=deadline;
                long expiry=stage<3?dial.loginDeadline(last,now):last+16000;
                boolean expired=now>=expiry;
                boolean probe=((stage==0||stage==3)&&now-ping>=5000)||(stage==3&&dial.staleProbe());
                boolean retryDue=stage==2&&now>=retryGroup;
                boolean queued=expired&&stage<3?dial.expiredLoginReply(buf):
                    (switchExpired||expired||probe||retryDue)&&
                    (stage>=2?dial.queuedSession(buf):dial.queuedLogin(buf,LoginAction.REPEAT_HELLO));
                if(switchExpired&&!queued){reason="Switch unconfirmed";break;}
                if(expired&&!queued){
                    if(dial.lateLogin){reason="Login reply expired • tap Connect";break;}
                    reason=new String[]{"No terminal response on UDP 54006","Authentication timed out","Group subscription timed out","Master stopped responding"}[stage];
                    break;
                }
                // The login proof has already been accepted. Repeat only the
                // destination request, skipping missed slots after a stall.
                if(retryDue&&!queued){
                    dial.checkLoginPath(last);
                    long at=dial.time();
                    if(dial.loginExpired(last))continue;
                    send(0x901,group(tg));
                    retryGroup=at-last<9000?last+9000:Long.MAX_VALUE;
                    dial.examined=0;
                }
                // On a full queue, skip only this retry slot. The ordinary
                // receive below can consume the next reply immediately.
                if(stage==0&&probe&&dial.buffered==0){
                    if(!queued)dial.checkLoginPath(last);
                    if(dial.loginExpired(last))continue;
                    if(!queued)hello();
                    ping=dial.time();
                }else if(stage==3&&probe&&!queued){
                    dial.beginProbe();
                    hello();ping=dial.time();
                }
                long wake=Math.min(expiry,retryGroup);
                if(stage==0||stage==3)wake=Math.min(wake,ping+5000);
                if(changing!=0)wake=Math.min(wake,deadline);
                // A new private test may clear the previous receive queue.
                // Snapshot both deadlines under the same lock, never the socket wait.
                long burstDue;
                synchronized(this){
                    burstDue=bursts.due();
                    long due=burstDue;
                    if(acceptAudio)due=Math.min(due,lastVoice+Destination.BM_IDLE_MS);
                    wake=Math.min(wake,dial.mediaWake(due));
                }
                int received=dial.receiveMedia(buf,wake,burstDue);
                if(cancelled)break;
                long arrival=received>0&&!queued?dial.receipt:listener.elapsedTimeMs();
                if(received<18 || !new String(buf,0,8,StandardCharsets.US_ASCII).equals("REWIND01")){
                    expireReceive(arrival);continue;
                }
                ByteBuffer b=ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
                int type=b.getShort(8)&65535,serial=b.getInt(12),length=b.getShort(16)&65535;
                if(length!=received-18){expireReceive(arrival);continue;}
                byte[] payload=Arrays.copyOfRange(buf,18,18+length);
                if(type==0x920&&connected&&changing==0&&request==0){
                    receiveSpeech(serial,payload,arrival);
                    if(queued&&length==27&&acceptAudio)dial.queuedVoice(serial);
                    continue;
                }
                expireReceive(arrival);
                if(terminalReply(type)){
                    reason=terminalReason(type,stage);break;
                }
                // After the switch deadline only a terminal response matters.
                // Use the existing bounded, nonblocking drain to find it even
                // behind stale ACKs. Never send a probe or commit a late tune.
                if(changing!=0&&dial.switchExpired())continue;
                // Check only a reply which can advance setup. Recheck the
                // elapsed deadline after a possibly delayed platform query.
                if((stage==0&&type==2&&length==4)||(stage==1&&type==0)||(stage==2&&type==0x901))
                    dial.checkLoginPath(last);
                if(stage<3&&dial.loginExpired(last)){
                    if(type==2||stage==1&&type==0||stage==2&&type==0x901){
                        dial.lateLogin=true;
                    }
                    continue;
                }
                if(type==2){
                    // The answer may overtake a duplicate challenge. Ignore
                    // an exact duplicate for one heartbeat, without sending
                    // another proof, extending liveness or resetting a tune.
                    if(dial.repeatedChallenge(b,stage))continue;
                    if(stage!=0 || length!=4){reason="Unexpected authentication challenge";break;}
                    dial.challengeSerial=serial;dial.challengeFlags=b.getShort(10);dial.challengeWord=b.getInt(18);
                    dial.duplicateUntil=dial.time()+5000;
                    MessageDigest d=MessageDigest.getInstance("SHA-256");
                    d.update(payload);byte[] digest=d.digest(key);Arrays.fill(key,(byte)0);
                    try{send(3,digest);}finally{Arrays.fill(digest,(byte)0);}
                    stage=1;last=dial.beginLoginPhase();
                }else if(type==0 && stage>=1){
                    if(stage==1){
                        send(0x901,group(tg));
                        stage=2;last=dial.beginLoginPhase();retryGroup=last+3000;
                    }else if(stage==3&&dial.takePong()){last=dial.time();acknowledge(last,dial.pongReceipt());}
                }else if(type==0x901 && stage==2){
                    if(length!=0&&!Arrays.equals(payload,group(tg))){reason="Subscription mismatch";break;}
                    retryGroup=Long.MAX_VALUE;dial.examined=0;
                    stage=3;ping=last=dial.time();acknowledge(last,dial.loginReceipt());dial.confirmed();connected=true;listener.online();
                }else if(connected && changing==1 && type==0x901){
                    if(length!=0&&!Arrays.equals(payload,group(request)))continue;
                    String blocked=dial.beforeSwitch(buf);
                    if(blocked!=null){reason=blocked;break;}
                    leaveElapsed=listener.elapsedTimeMs();
                    send(0x902,group(tg));changing=2;dial.beginSwitchStep();
                }else if(connected && changing==2 && type==0x902){
                    if(length!=0&&!Arrays.equals(payload,group(tg)))continue;
                    tg=request;request=0;changing=0;dial.subscribed();last=dial.time();
                    // The server confirmed the switch, but a leave sent on
                    // the previous route cannot prove the new outbound path.
                    acknowledge(last,leaveElapsed<=confirmAfter?Long.MIN_VALUE:dial.receipt);
                    acceptAudio=false;listener.online();
                }else if(connected && changing==0&&request==0)voice(type,serial,payload,arrival);
            }
        }catch(SetupPathLost moved){reason="Network unavailable";}
        catch(UnknownHostException e){reason="Master hostname not found";}
        catch(Exception e){reason="Could not reach terminal server";}
        finally{
            boolean notifyFailure=!cancelled;cancelled=true;lockGroup();Arrays.fill(key,(byte)0);
            if(socket!=null){
                try{endCall();}catch(IOException ignored){}
                if(connected)try{send(1,new byte[0]);}catch(IOException ignored){}
                connected=false;socket.close();socket=null;
            }
            if(notifyFailure)listener.failed(reason);
        }
    }
}
