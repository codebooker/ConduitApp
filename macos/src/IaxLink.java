package local.relay.voice;

import java.io.IOException;
import java.net.*;
import java.nio.*;
import java.util.concurrent.ThreadLocalRandom;

/** Keep all call state under the same monitor as the PTT reservation. */
final class IaxLink implements IaxPeer.Listener {
    final Master owner;
    final IaxPeer peer;
    volatile boolean hamvoip;
    volatile IaxCodec format;
    private final InetAddress literal;
    // Check the default Network only during setup, never on the media path.
    java.util.function.Supplier<?> currentNetwork;
    private void checkNetwork(Object original)throws IOException{
        // The platform can return the same path after the user has
        // disconnected. Recheck before registration or UDP setup.
        if(!mayDial())throw new java.io.InterruptedIOException();
        Object active=original==null?null:currentNetwork.get();
        if(!mayDial())throw new java.io.InterruptedIOException();
        if(original!=null&&!original.equals(active))
            throw new IOException(registry==null&&portal==null?"IAX node unavailable":"AllStarLink network unavailable");
    }
    private final AslRoute.Access portal;
    private final NodeLease.Registry registry;
    private volatile NodeLease lease;
    boolean nodeRefreshPending(){
        NodeLease current=lease;
        return current!=null&&!current.terminated();
    }
    final AslRoute.History history=new AslRoute.History();
    void recoverFrom(Master previous){
        if(previous!=null&&previous.iax!=null&&previous.tg==owner.tg&&previous.port==owner.port&&
           previous.host.equals(owner.host)&&previous.call.equals(owner.call)&&previous.listenOnly==owner.listenOnly){
            history.inherit(previous.iax.history);
            peer.inheritEnd(previous.iax.peer);
        }
    }
    // Allow the initial connection to advance only on silence or an
    // unreachable route. A challenge, refusal or other reply pins the peer.
    private volatile boolean unreachable;
    private int routeNumber=1;
    void advanceFrom(IaxLink previous){
        routeNumber=previous.routeNumber+1;
        history.requireNew();
    }
    boolean canAdvance(){
        return peer.endReason()==null&&routeNumber<3&&unreachable&&!peer.responded()&&
            (history.hasAlternative()||history.mayRecheck())&&
            format==null&&!owner.cancelled&&(lease==null||lease.failure==null);
    }
    private final short[] buffer=new short[160];
    private int filled;
    private long partialAt;
    private java.util.function.BooleanSupplier partialGuard;
    private byte[] repairs;
    private void emit(){
        byte[] pcm=pack(buffer),mask=repairs;
        int valid=filled;
        filled=0;repairs=null;
        if(valid<160&&mask==null)mask=new byte[20];
        owner.listener.iaxAudio(pcm,mask,valid,false,partialAt);
        // Publish playback before retiring any short opening.
        owner.clearOpening();
    }
    volatile boolean active;
    IaxLink(Master owner,IaxNode route,byte[] secret){
        this.owner=owner;literal=route.literal;portal=route.portal;registry=route.registry;
        peer=new IaxPeer(ThreadLocalRandom.current().nextInt(1,32768),owner.call,route.user,
            route.extension,route.context,registry!=null?new byte[0]:portal==null?secret:"allstar".getBytes(java.nio.charset.StandardCharsets.US_ASCII),owner.listenOnly,this,owner.listener::elapsedTimeMs,owner);
        if(registry!=null)peer.registered(registry.number());
    }
    // A remote hangup stops a queued replacement. The original peer
    // still needs to flush the last partial PCM block and end its burst.
    private boolean mayDial(){return !Thread.currentThread().isInterrupted()&&running()&&peer.endReason()==null;}
    public java.util.function.BooleanSupplier radioPlaybackGuard(){
        return owner.listener.radioPlaybackGuard();
    }
    public boolean running(){return !owner.cancelled&&(lease==null||lease.failure==null);}
    private long setupSleep,confirmSentAfter=Long.MIN_VALUE;
    public void dialing(){
        setupSleep=owner.listener.suspendedMs();
    }
    public void online(IaxCodec codec){
        format=codec;
        if(!running())return;
        // ANSWER can sit in the socket during suspend. WT also delays
        // publication after ANSWER. In either case keep listening, but
        // require acknowledgement of a packet sent after setup resumed.
        if(owner.listener.suspendedMs()-setupSleep>Master.SETUP_SLEEP_MS)
            confirmSentAfter=owner.listener.elapsedTimeMs();
        history.answered();heartbeat();owner.connected=true;owner.listener.online();
    }
    public void heartbeat(){
        // IAX tracks the original send on the same elapsed clock as a route
        // hold. A delayed cumulative ACK can retire frames and keep the lease
        // alive, but cannot prove the new route carried an outbound packet.
        long sent=peer.acknowledgedSend();
        owner.acknowledge(sent,sent>confirmSentAfter?sent:Long.MIN_VALUE);
        NodeLease current=lease;
        if(current!=null)current.heartbeat();
    }
    public void busy(boolean value){
        if(active==value)return;
        active=value;owner.traffic(!value);
    }
    static byte[] pack(short[] pcm){
        if(pcm.length!=160)throw new IllegalArgumentException();
        ByteBuffer data=ByteBuffer.allocate(320).order(ByteOrder.LITTLE_ENDIAN);
        data.asShortBuffer().put(pcm);return data.array();
    }
    static short[] unpack(byte[] bytes){
        if(bytes.length!=320)throw new IllegalArgumentException();
        short[] pcm=new short[160];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);return pcm;
    }
    public void audio(short[] pcm){audioAt(pcm,false,owner.listener.elapsedTimeMs());}
    public void conceal(short[] pcm){audioAt(pcm,true,owner.listener.elapsedTimeMs());}
    @Override public void audioAt(short[] pcm,boolean gap,long arrived){
        if(!running())return;
        // A short IAX packet may leave a partial 20 ms block across hangup.
        long now=owner.listener.elapsedTimeMs();
        if(filled!=0&&(retiredAudio(partialGuard)||EchoPeer.stale(now,partialAt))){
            filled=0;repairs=null;
            owner.clearOpening();
        }
        if(pcm==null){
            if(filled!=0){
                java.util.Arrays.fill(buffer,filled,160,(short)0);
                emit();
            }
            owner.listener.audio(0,null);return;
        }
        // A busy callback may stall after decoding. Keep expired samples
        // out of a still-fresh partial block. End markers above always pass.
        if(EchoPeer.stale(now,arrived))return;
        // An unkeyed G.711 peer can send less than one playback block.
        // Preserve the socket through the idle flush plus one output period.
        // Repeated fragments and generated repairs cannot renew this wait.
        if(!gap&&pcm.length>0&&filled+pcm.length<buffer.length)
            owner.voiceHeader(now,IaxPeer.UNKEYED_IDLE_MS+20);
        for(int i=0;i<pcm.length;){
            if(filled==0){
                partialGuard=radioPlaybackGuard();
                partialAt=arrived;
            }else{
                // Reordered minis can complete a block with older samples.
                partialAt=Math.min(partialAt,arrived);
            }
            int n=Math.min(pcm.length-i,160-filled);
            if(gap&&n==160){
                System.arraycopy(pcm,i,buffer,0,n);
                owner.listener.iaxAudio(pack(buffer),null,160,true,partialAt);
                i+=n;
                continue;
            }
            if(gap){
                if(repairs==null)repairs=new byte[20];
                for(int j=filled;j<filled+n;j++)repairs[j>>>3]|=1<<(j&7);
            }
            System.arraycopy(pcm,i,buffer,filled,n);filled+=n;i+=n;
            if(filled==160)emit();
        }
    }
    public void offline(){
        synchronized(owner){owner.connected=false;owner.lockGroup();filled=0;repairs=null;active=false;}
    }
    interface Transport {DatagramSocket create()throws IOException;}
    interface Exchange {void start(DatagramSocket socket)throws IOException;}
    void run(){
        run(()->java.nio.channels.DatagramChannel.open().socket(),this::exchange);
    }
    void exchange(DatagramSocket connected)throws IOException{
        try(SessionSocket socket=new SessionSocket(connected.getChannel())){
            owner.socket=socket;
            if(running())peer.run(socket,history.hasAlternative());
        }finally{owner.socket=null;}
    }
    interface Addresses {InetAddress[] lookup(String host)throws UnknownHostException;}
    void run(Transport transport,Exchange exchange){
        run(transport,exchange,owner.resolver::resolve);
    }
    void run(Transport transport,Exchange exchange,Addresses resolver){
        String reason=registry==null&&portal==null?"IAX node unavailable":"AllStarLink network unavailable";
        try(DatagramSocket socket=mayDial()?transport.create():null){
            if(!mayDial())return;
            Object network=currentNetwork==null?null:currentNetwork.get();
            if(!mayDial())return;
            if(currentNetwork!=null&&network==null)throw new IOException(reason);
            if(registry!=null){
                lease=new NodeLease(registry,owner.call,this::mayDial,socket,owner::wakeReceiver,peer::accessDenied);
                lease.start(owner.target().substring(5),history,()->checkNetwork(network));
                if(!mayDial())return;
            }else if(portal==null){
                boolean hostname=literal==null&&!owner.host.matches("[0-9.]+");
                InetAddress[] addresses=literal==null?resolver.lookup(owner.host):new InetAddress[]{literal};
                if(!mayDial())return;
                checkNetwork(network);
                InetSocketAddress target=history.choose(java.util.Arrays.asList(addresses),
                    java.util.Collections.singletonList(owner.port),false);
                // A hostname may move even if the initial lookup returned
                // only one address. Never retry a literal through DNS.
                if(hostname)target=history.resolved(target,owner.refreshDns());
                history.connect(socket,target);
            }else{
                String number=owner.target().substring(4);
                AslRoute route;
                try{route=portal.open(owner.call,number,this::mayDial,history);}
                catch(IOException failure){
                    if(failure.getClass()==IOException.class)peer.accessDenied(failure.getMessage());
                    throw failure;
                }
                peer.appAuth(number,route.take());
                if(!mayDial())return;
                checkNetwork(network);
                history.connect(socket,new InetSocketAddress(route.address,route.port));
            }
            // UDP connect selects the route without sending a login.
            // If it changed, leave recovery to a fresh lookup.
            checkNetwork(network);
            if(mayDial())exchange.start(socket);
        }catch(IOException|RuntimeException e){
            String message=e.getMessage();
            unreachable=e instanceof PortUnreachableException||e instanceof NoRouteToHostException||
                e.getClass()==IOException.class&&("IAX acknowledgment timed out".equals(message)||
                    "IAX node did not answer".equals(message));
            // A challenge or token pins setup to this peer. The service
            // must not turn an ambiguous sign-in into a fresh login on
            // another address. An established call may still reconnect.
            if(e instanceof IaxPeer.SetupFailure){
                unreachable=((IaxPeer.SetupFailure)e).alternate&&!peer.responded();
                if(!unreachable)reason="IAX setup interrupted";
            }else if(e instanceof IaxPeer.TransportFailure){
                reason="IAX connection lost";
            }else if(format==null&&peer.responded()&&(unreachable||e instanceof SocketException)){
                reason=e instanceof SocketException?"IAX setup interrupted":"IAX setup timed out";
            }else if(e instanceof javax.net.ssl.SSLException&&(portal!=null||registry!=null)){
                reason="AllStarLink secure connection failed";
            }else if(e.getClass()==IOException.class&&message!=null){
                if(message.startsWith("AllStarLink ")||message.equals("Remote base not supported")||message.startsWith("IAX ")||message.equals("Unsupported IAX voice codec")||
                   message.equals("Node must support IAX MD5 challenge authentication"))reason=message;
                else reason="IAX setup failed";
            }
        }finally{
            if(lease!=null){
                lease.close();
                if(lease.failure!=null)reason=lease.failure;
            }
            peer.close();offline();
            // A simultaneous route failure must not authorize another NEW
            // after the worker was interrupted. Preserve established calls'
            // normal recovery policy and any definitive remote response.
            if(Thread.currentThread().isInterrupted()&&format==null){
                unreachable=false;
                if(lease==null||lease.failure==null)reason="IAX setup interrupted";
            }
            String terminal=peer.endReason();
            if(!owner.cancelled)owner.listener.failed(terminal==null?reason:terminal);
        }
    }
}
