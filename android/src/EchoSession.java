package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** A directory registration and the media path must use the same public endpoint.
 * Each instance handles one outgoing call, with at most one proxy fallback. */
final class EchoSession implements EchoRoute.Factory {
    interface Listener extends EchoPeer.Listener {
        default long elapsedTimeMs(){return EchoSession.now();}
        boolean running();
        default Object network(){return this;}
        void route(boolean proxy);
        void offline();
        default void preparingLogin(){}
        default void incompleteProxyOpen(){}
        default void signingIn(){}
        default void calling(){}
        default void selectedStation(String call)throws EchoDirectory.StationChanged{}
        default void mediaClosed(){}
        default void acknowledged(EchoDirectory.Status status){}
    }
    private final String call,name;
    // Media and proxy directory deadlines share the same elapsed clock.
    // Renewal tests may advance only the registration schedule.
    private final EchoDirect.Clock mediaClock,registrationClock;
    private final boolean listenOnly;
    private final Listener listener;
    private final java.util.List<Inet4Address> directories;
    private final int directoryPort;
    private final EchoDirectory.Direct direct;
    static java.util.List<Inet4Address> servers(InetAddress[] answers)throws UnknownHostException{
        java.util.List<Inet4Address> out=new java.util.ArrayList<>(3);
        for(InetAddress ip:answers){
            if(AslRoute.usable(ip)&&!out.contains(ip))out.add((Inet4Address)ip);
            if(out.size()==3)break;
        }
        if(out.isEmpty())throw new UnknownHostException();
        return out;
    }
    // Proxy frames need IPv4 destinations, even on IPv6-only cellular links.
    // Never truncate arbitrary IPv6 addresses or try a translated address as
    // a direct socket. The configured proxy resolves independently.
    private boolean translated;
    private SessionDns.EchoLookup dns;
    private final Object directoryNetwork;
    // Retire unsent logins when the default network changes. An interrupt-style
    // failure skips the same worker's proxy fallback and allows fresh discovery.
    private static void checkNetwork(Listener listener,Object original)throws InterruptedIOException{
        if(original==null||!original.equals(listener.network()))
            throw new InterruptedIOException("EchoLink network unavailable");
    }
    static EchoSession lookup(String call,String name,boolean listenOnly,Listener listener,
                              InetSocketAddress trusted,SessionDns resolver)throws IOException{
        Object network=listener.network();
        if(network==null)throw new InterruptedIOException("EchoLink network unavailable");
        SessionDns.EchoLookup dns=resolver.new EchoLookup();
        String host="servers.echolink.org";
        InetAddress[] answers=dns.lookup(host,false,listener::running);
        checkNetwork(listener,network);
        EchoSession session;
        try{session=resolved(call,name,listenOnly,listener,answers,trusted);}
        catch(UnknownHostException unavailable){
            if(trusted==null)throw unavailable;
            // A carrier-specific IPv6 prefix cannot be decoded locally.
            // Ask for A records for the proxy protocol only. Never bypass
            // a filtered IPv4 response or try these as direct sockets.
            for(InetAddress address:answers)if(!(address instanceof Inet6Address))throw unavailable;
            InetAddress[] records=dns.lookup(host,true,listener::running);
            session=new EchoSession(call,name,listenOnly,listener,servers(records),trusted,
                listener::elapsedTimeMs,InetAddress::getAllByName,5200);
            session.translated=true;
        }
        if(!network.equals(session.directoryNetwork))
            throw new InterruptedIOException("EchoLink network unavailable");
        session.dns=dns;
        return session;
    }
    static EchoSession resolved(String call,String name,boolean listenOnly,Listener listener,
                                InetAddress[] answers,InetSocketAddress trusted)throws UnknownHostException{
        java.util.List<Inet4Address> hosts;
        boolean translated=false;
        try{hosts=servers(answers);}
        catch(UnknownHostException noIPv4){
            if(trusted==null)throw noIPv4;
            java.util.List<InetAddress> embedded=new java.util.ArrayList<>();
            for(InetAddress answer:answers){
                if(!(answer instanceof Inet6Address)||((Inet6Address)answer).getScopeId()!=0)continue;
                byte[] raw=answer.getAddress();
                java.nio.ByteBuffer b=java.nio.ByteBuffer.wrap(raw);
                if(b.getInt()==0x0064ff9b&&b.getLong()==0)
                    embedded.add(InetAddress.getByAddress(Arrays.copyOfRange(raw,12,16)));
            }
            hosts=servers(embedded.toArray(new InetAddress[0]));
            translated=true;
        }
        EchoSession session=new EchoSession(call,name,listenOnly,listener,hosts,trusted,
            listener::elapsedTimeMs,InetAddress::getAllByName,5200);
        session.translated=translated;
        return session;
    }
    private final InetSocketAddress trusted;
    interface Resolver {InetAddress[] resolve(String host)throws UnknownHostException;}
    private final Resolver resolver;
    private byte[] proxySecret;
    private volatile EchoPeer active;
    interface DirectMedia {EchoDirect open(Inet4Address station)throws IOException;}
    private final DirectMedia mediaFactory;
    private volatile EchoDirect udp;
    private volatile Socket tunnel;
    private ProxyHint preferred;
    static final class ProxyHint {
        private final InetSocketAddress endpoint;
        private final InetAddress peer;
        ProxyHint(InetSocketAddress endpoint,InetAddress peer){
            this.endpoint=endpoint;this.peer=peer;
        }
        private static boolean scoped(InetAddress ip){
            return ip instanceof Inet6Address&&((Inet6Address)ip).getScopeId()!=0;
        }
        InetAddress[] order(InetSocketAddress target,InetAddress[] fresh){
            if(!endpoint.equals(target)||scoped(peer))return fresh;
            for(int i=0;i<fresh.length;i++){
                if(!peer.equals(fresh[i])||scoped(fresh[i]))continue;
                if(i==0)return fresh;
                // Use the answer from this network and leave DNS storage alone.
                InetAddress[] ordered=fresh.clone();
                System.arraycopy(fresh,0,ordered,1,i);
                ordered[0]=fresh[i];
                return ordered;
            }
            return fresh;
        }
    }
    ProxyHint confirmedProxy(){
        Socket current=tunnel;
        if(current==null||trusted==null||!trusted.isUnresolved())return null;
        InetAddress peer=current.getInetAddress();
        return peer==null?null:new ProxyHint(trusted,peer);
    }
    void preferProxy(ProxyHint hint){preferred=hint;}
    private volatile InetAddress tunnelAddress;
    Object loginTransport(){
        EchoDirect media=udp;
        return media==null?tunnel:media;
    }
    InetAddress localAddress(){
        EchoDirect media=udp;
        if(media!=null)return media.localAddress;
        return tunnel==null?null:tunnelAddress;
    }
    private volatile EchoProxy proxyPath;
    // Closing the socket alone need not wake a selector already waiting
    // for a proxy challenge. Publish the selector before the first read.
    private EchoTunnel opening;
    private volatile boolean cancelled;
    private boolean started,automatic;
    static long now(){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());}
    EchoSession(String call,String name,boolean listenOnly,Listener listener,Inet4Address directory,InetSocketAddress trusted){
        this(call,name,listenOnly,listener,directory,trusted,listener::elapsedTimeMs);
    }
    EchoSession(String call,String name,boolean listenOnly,Listener listener,Inet4Address directory,InetSocketAddress trusted,EchoDirect.Clock registrationClock){
        this(call,name,listenOnly,listener,directory,trusted,registrationClock,InetAddress::getAllByName);
    }
    EchoSession(String call,String name,boolean listenOnly,Listener listener,Inet4Address directory,
                InetSocketAddress trusted,EchoDirect.Clock registrationClock,Resolver resolver){
        this(call,name,listenOnly,listener,java.util.Collections.singletonList(directory),trusted,registrationClock,resolver,5200);
    }
    EchoSession(String call,String name,boolean listenOnly,Listener listener,java.util.List<Inet4Address> servers,
                InetSocketAddress trusted,EchoDirect.Clock registrationClock,Resolver resolver,int directoryPort){
        this(call,name,listenOnly,listener,servers,trusted,registrationClock,resolver,directoryPort,EchoDirect::new);
    }
    EchoSession(String call,String name,boolean listenOnly,Listener listener,java.util.List<Inet4Address> servers,
                InetSocketAddress trusted,EchoDirect.Clock registrationClock,Resolver resolver,int directoryPort,DirectMedia factory){
        directoryNetwork=listener.network();
        mediaFactory=factory;
        this.directoryPort=directoryPort;
        direct=new EchoDirectory.Direct(directoryPort,listener::elapsedTimeMs);
        this.resolver=resolver;
        this.registrationClock=registrationClock;
        mediaClock=listener::elapsedTimeMs;
        this.call=call;this.name=name;this.listenOnly=listenOnly;this.listener=listener;
        this.directories=new java.util.ArrayList<>(servers);this.trusted=trusted;
        EchoControl.hello(call,name);
    }
    private boolean running(){return !cancelled&&listener.running();}
    // Recheck after the platform query even if the default did not
    // change. A stop may have arrived while the query was in progress.
    // Use before login and station setup. Never suppress a required logout.
    private void checkDialPath()throws InterruptedIOException{
        checkNetwork(listener,directoryNetwork);
        if(!running()||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
    }
    void recheckPath(){
        EchoDirect direct=udp;
        if(direct!=null)direct.wake();
        EchoProxy proxy=proxyPath;
        if(proxy!=null)proxy.recheckPath();
    }
    void cancel(){
        cancelled=true;
        direct.cancel();
        EchoDirect media=udp;
        if(media!=null)media.wake();
        synchronized(this){
            if(proxyPath!=null)proxyPath.wake();
            else if(tunnel!=null){
                if(opening!=null)opening.wake();
                try{tunnel.close();}catch(IOException ignored){}
            }
        }
    }
    // Recovery must classify the same first path that will actually dial.
    // A translated directory address is usable only inside the proxy protocol.
    EchoRoute.Mode firstRoute(EchoRoute.Mode mode){
        return translated&&mode==EchoRoute.Mode.AUTO?EchoRoute.Mode.PROXY:mode;
    }
    EchoPeer.State connect(EchoRoute.Mode mode,String target,byte[] password,byte[] proxyPassword)throws IOException{
        synchronized(this){
            if(started)throw new IllegalStateException();
            started=true;
        }
        if(translated&&mode==EchoRoute.Mode.DIRECT)throw new UnknownHostException();
        mode=firstRoute(mode);
        if(mode!=EchoRoute.Mode.DIRECT&&(trusted==null||proxyPassword==null||proxyPassword.length==0))
            throw new IOException("Choose a trusted EchoLink proxy first");
        automatic=mode==EchoRoute.Mode.AUTO;
        proxySecret=mode==EchoRoute.Mode.DIRECT?new byte[0]:proxyPassword.clone();
        try{return EchoRoute.connect(mode,this,target,password,this::running);}
        // A queued network replacement still needs a definitive refusal
        // even if Android cancelled this worker during socket teardown.
        catch(EchoProxyFrame.Refusal|EchoDirectory.Decision refusal){throw refusal;}
        catch(IOException e){if(cancelled)return EchoPeer.State.CLOSED;throw e;}
        finally{Arrays.fill(proxySecret,(byte)0);listener.offline();}
    }
    public EchoRoute.Attempt open(boolean useProxy)throws IOException{
        listener.route(useProxy);
        if(!running())throw new InterruptedIOException();
        checkDialPath();
        if(!useProxy)return new Path(null);
        return connectProxy();
    }
    // Only the last attempted address matters. Keep the original I/O
    // exception for address rotation and cancellation inside connectProxy.
    private boolean greetingFailed;
    boolean greetingFailed(){return greetingFailed;}
    private Path openProxy(Socket socket,long firstByteUntil,long deadline)throws IOException{
        try{
            if(!running())throw new InterruptedIOException();
            EchoProxy proxy=new EchoProxy(socket,call,proxySecret,selector->{
                synchronized(this){
                    opening=selector;
                    if(cancelled)selector.wake();
                }
            },mediaClock,firstByteUntil,deadline);
            tunnelAddress=socket.getLocalAddress();
            synchronized(this){opening=null;proxyPath=proxy;}
            return new Path(proxy);
        }catch(IOException|RuntimeException e){
            greetingFailed=!(e instanceof EchoProxy.EmptyGreeting||e instanceof EchoProxy.SilentGreeting);
            synchronized(this){opening=null;tunnel=null;}
            socket.close();throw e;
        }
    }
    // Even a partial challenge pins this attempt to one proxy address.
    // Keep the original connect budget across empty TCP greetings.
    private Path connectProxy()throws IOException{
        InetAddress[] answers;
        if(!trusted.isUnresolved())answers=new InetAddress[]{trusted.getAddress()};
        else if(dns!=null)answers=dns.lookup(trusted.getHostString(),false,this::running);
        else answers=resolver.resolve(trusted.getHostString());
        if(preferred!=null)answers=preferred.order(trusted,answers);
        java.util.List<InetAddress> paths=SessionSocket.candidates(answers);
        if(paths.isEmpty())throw new UnknownHostException();
        long deadline=mediaClock.now()+6000;
        for(int i=0;i<paths.size();i++){
            if(!running())throw new InterruptedIOException();
            Socket socket=java.nio.channels.SocketChannel.open().socket();
            // cancel() wakes the selector and closes this socket under
            // the same monitor. Keep address rotation out of that interval.
            synchronized(this){tunnel=socket;}
            boolean connected=false;
            try{
                if(!running())throw new InterruptedIOException();
                // The active network query can block across sleep or stop.
                // Divide only the remaining budget between proxy addresses.
                checkDialPath();
                long budget=deadline-mediaClock.now();
                if(budget<=0)throw new SocketTimeoutException();
                int timeout=(int)Math.max(1,budget/(paths.size()-i));
                socket.connect(new InetSocketAddress(paths.get(i),trusted.getPort()),timeout);
                checkDialPath();
                // A socket can complete while the device sleeps. Recheck
                // before transferring ownership or starting a fresh greeting.
                long connectedAt=mediaClock.now();
                long left=deadline-connectedAt;
                if(left<=0)throw new SocketTimeoutException();
                connected=true;
                // A TCP accept alone does not prove the proxy is reachable.
                // Reserve part of the existing connect deadline for siblings.
                // Absolute times also count sleep during tunnel setup.
                long firstByteUntil=connectedAt+Math.max(1,left/(paths.size()-i));
                return openProxy(socket,firstByteUntil,deadline);
            }catch(IOException|java.nio.channels.UnsupportedAddressTypeException failure){
                if(connected&&!(failure instanceof EchoProxy.EmptyGreeting||failure instanceof EchoProxy.SilentGreeting))throw failure;
                if(failure instanceof IOException&&EchoDirectory.Direct.interrupted((IOException)failure))throw failure;
                if(!running()||i+1==paths.size())throw failure;
            }finally{
                if(!connected){
                    synchronized(this){tunnel=null;}
                    socket.close();
                }
            }
        }
        throw new SocketTimeoutException();
    }
    interface MediaPoll {void poll()throws IOException;}
    static EchoPeer.State runMedia(EchoPeer peer,boolean direct,boolean automatic,
            java.util.function.BooleanSupplier running,MediaPoll media)throws IOException{
        return runMedia(peer,direct,automatic,running,EchoSession::now,media);
    }
    private static EchoPeer.State runMedia(EchoPeer peer,boolean direct,boolean automatic,
            java.util.function.BooleanSupplier running,EchoDirect.Clock clock,MediaPoll media)throws IOException{
        try{
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            // Progress delivery can retire this worker after media setup.
            // Keep the peer NEW so cleanup signs out without a hello or BYE.
            if(!running.getAsBoolean())return EchoPeer.State.CLOSED;
            peer.start(clock.now(),automatic&&direct);
            while(peer.running()&&running.getAsBoolean())media.poll();
        }catch(IOException failure){
            if(peer.state()!=EchoPeer.State.LOST){
                // DatagramChannel can also report a plain IOException on a
                // failed write. Never turn a proxy or online fault into a dial.
                if(!direct||EchoDirectory.Direct.interrupted(failure)||!peer.failedProbe())throw failure;
            }
        }
        // A BYE parsed during the final poll is authoritative even if
        // Android retired the socket before this thread resumed.
        EchoPeer.State result=peer.mediaOutcome();
        if(result==EchoPeer.State.REFUSED||result==EchoPeer.State.LEFT)return result;
        return running.getAsBoolean()?result:EchoPeer.State.CLOSED;
    }
    static final class ProxyDisconnected extends IOException {
        ProxyDisconnected(IOException cause){super("EchoLink proxy failed before station login",cause);}
    }
    private final class Path implements EchoRoute.Attempt {
        final EchoProxy proxy;
        private final long registrationStart=registrationClock.now();
        Path(EchoProxy proxy){this.proxy=proxy;}
        private Inet4Address selected;
        public EchoDirectory directory(){
            return new EchoDirectory(this::command,directories.get(0),call,listener::acknowledged);
        }
        private boolean loginStarted;
        private long listingUntil;
        // Keep definitive directory decisions, but never start a call on
        // an old address after sleep. Only Direct can fall back once.
        private void checkListing()throws IOException{
            if(mediaClock.now()<listingUntil)return;
            SocketTimeoutException stale=new SocketTimeoutException("EchoLink station lookup timed out");
            if(proxy==null&&automatic)throw new EchoRoute.MediaUnavailable(stale);
            throw stale;
        }
        private boolean beginLogin(long deadline)throws IOException{
            if(!running()||Thread.currentThread().isInterrupted())return false;
            // The progress callback can retire this worker. Recheck before
            // committing to a write whose outcome must survive handoff.
            listener.preparingLogin();
            if(!running()||Thread.currentThread().isInterrupted())return false;
            checkDialPath();
            // Sleep during connect or the progress callback can use up the
            // entire route budget. Only pre-write expiry permits fallback.
            if(mediaClock.now()>=deadline){
                SocketTimeoutException timeout=new SocketTimeoutException();
                if(proxy==null)throw new EchoDirectory.Direct.Unreachable(timeout);
                throw timeout;
            }
            loginStarted=true;
            listener.signingIn();
            return true;
        }
        private byte[] command(Inet4Address ignored,byte[] request,int limit)throws IOException{
            // Listing, renewal and logout must stay on the server that accepted login.
            if(selected!=null&&request[0]=='s'){
                if(proxy!=null){
                    listingUntil=mediaClock.now()+15000;
                    return proxy.directory(selected,request,limit,listingUntil,null);
                }
                byte[] list=direct.directory(selected,request,limit);
                listingUntil=direct.listingUntil();
                return list;
            }
            if(selected!=null)return (proxy==null?direct:proxy).directory(selected,request,limit);
            long deadline=mediaClock.now()+(proxy==null?6000:15000);
            IOException failure=null;
            for(int i=0;i<directories.size();i++){
                if(!running())throw new InterruptedIOException();
                checkDialPath();
                long left=deadline-mediaClock.now();
                if(left<=0)break;
                Inet4Address address=directories.get(i);
                int timeout=(int)Math.max(1,left/(directories.size()-i));
                try{
                    byte[] reply=proxy==null?
                        direct.directory(address,request,limit,timeout,()->beginLogin(deadline)):
                        proxy.directory(address,request,limit,deadline,()->beginLogin(deadline));
                    // A proxy may send a normal TCP_CLOSE without a complete
                    // directory reply. That is ambiguous after station login.
                    if(proxy!=null&&reply.length<2)
                        throw new EchoDirectory.IncompleteReply();
                    selected=address;
                    return reply;
                }catch(EchoDirectory.Direct.Unreachable|EchoProxy.Unavailable beforeLogin){
                    // A failed connect or a negative proxy TCP_STATUS proves
                    // no station credentials were sent. All other errors stop.
                    failure=beforeLogin;
                }catch(IOException error){
                    // Cancellation can suppress delivery of this failure while
                    // another login is already queued on the registration lock.
                    if(proxy!=null&&!loginStarted&&proxy.partialLoginStatus())
                        listener.incompleteProxyOpen();
                    if(!running()||error instanceof EchoProxyFrame.Refusal||error instanceof EchoDirectory.Decision)throw error;
                    if(!loginStarted&&EchoDirectory.Direct.interrupted(error))throw error;
                    if(proxy!=null&&!loginStarted){
                        if(proxy.lostBeforeStatus(error))throw new ProxyDisconnected(error);
                        throw new IOException("EchoLink proxy failed before station login",error);
                    }
                    throw new IOException("EchoLink login unconfirmed",error);
                }
            }
            if(failure!=null)throw failure;
            throw new EchoDirectory.Direct.Unreachable(new SocketTimeoutException());
        }
        public EchoPeer.State dial(EchoDirectory.Station station,byte[] password)throws IOException{
            // Verify the directory identity before opening either media path.
            listener.selectedStation(station.call);
            if(proxy==null)direct.requireClosed();
            if(!running())return EchoPeer.State.CLOSED;
            checkDialPath();
            checkListing();
            EchoPeer.Transport media;
            if(proxy==null){
                try{
                    EchoDirect channels=mediaFactory.open(station.address);
                    // Both UDP sockets can move together after directory login.
                    // Reject the new source before sending even the first hello.
                    if(!channels.localAddress.equals(direct.loginAddress())){
                        try(channels){throw new SocketException("EchoLink directory route changed");}
                    }
                    media=udp=channels;
                }
                catch(java.nio.channels.UnsupportedAddressTypeException unsupported){
                    // Directory TCP can work while the UDP channel rejects
                    // the station address family. No probe has been sent.
                    throw new EchoRoute.MediaUnavailable(unsupported);
                }
                catch(IOException setup){
                    if(EchoDirectory.Direct.interrupted(setup)||!running())throw setup;
                    throw new EchoRoute.MediaUnavailable(setup);
                }
            }else{
                proxy.select(station.address);
                media=proxy.borrowMedia();
            }
            EchoRefresh schedule=new EchoRefresh(registrationStart);
            try(EchoPeer peer=new EchoPeer(media,listener,call,name,station.call,listenOnly);
                EchoRegistration refresh=proxy==null?new EchoRegistration(registrationStart,
                    new InetSocketAddress(selected,directoryPort),udp.localAddress,call,password,EchoSession.this::running):null){
                if(!running())return EchoPeer.State.CLOSED;
                listener.calling();
                if(!running())return EchoPeer.State.CLOSED;
                // Media setup and the progress callback can span a gateway
                // change. Sign out on the registered path before rediscovery.
                checkDialPath();
                checkListing();
                active=peer;
                return runMedia(peer,proxy==null,automatic,EchoSession.this::running,mediaClock,()->{
                    if(proxy==null)udp.poll(peer,mediaClock,refresh);
                    else if(peer.state()==EchoPeer.State.ONLINE&&schedule.due(registrationClock.now())){
                        proxy.refresh(peer,directory(),password,schedule,registrationClock);
                    }else proxy.poll(peer);
                });
            }finally{
                active=null;udp=null;
                listener.mediaClosed();
                if(proxy!=null)synchronized(EchoSession.this){proxy.finishMedia();}
            }
        }
        public void close()throws IOException{
            if(proxy!=null){synchronized(EchoSession.this){tunnel=null;proxyPath=null;}proxy.close();}
        }
    }
    boolean pendingMedia(){
        EchoPeer peer=active;
        if(peer==null||!running())return false;
        // Direct serializes delivery on the peer. Proxy tracks buffered TCP frames.
        // Only check readiness here. The media worker stays the sole reader.
        EchoProxy proxy=proxyPath;
        try{return (proxy==null?!peer.idleForChange():proxy.pendingMedia())&&peer==active;}
        catch(IOException|RuntimeException closed){return false;}
    }
    boolean offersProxy(){return automatic&&active!=null&&running();}
    boolean idleForProxy()throws IOException{
        EchoPeer peer=active;
        return peer!=null&&offersProxy()&&peer.idleForChange()&&active==peer;
    }
    boolean readyForPress()throws IOException{
        EchoPeer peer=active;
        return peer!=null&&running()&&peer.readyForPress()&&active==peer;
    }
    boolean begin()throws IOException{
        EchoPeer peer=active;
        return peer!=null&&running()&&peer.begin(mediaClock.now());
    }
    void microphone(short[] pcm)throws IOException{
        EchoPeer peer=active;
        if(peer==null||!running())throw new IOException("EchoLink disconnected");
        peer.microphone(pcm,mediaClock.now());
    }
    void abortVoice(){EchoPeer peer=active;if(peer!=null)peer.cancel();}
    void release()throws IOException{
        EchoPeer peer=active;
        if(peer!=null){
            if(running())peer.release(mediaClock.now());
            else peer.cancel();
        }
    }
}
