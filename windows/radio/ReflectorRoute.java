package local.relay.voice;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.UnsupportedAddressTypeException;
import java.util.*;

/** DPlus, M17, YSF and P25 each have a fixed budget of connection polls.
 * Spend those polls on distinct current addresses while the peer is silent. */
final class ReflectorRoute implements ReflectorPeer,AutoCloseable {
    static boolean eligible(InetAddress ip)throws UnknownHostException{
        if(ip instanceof Inet4Address)return XrfHosts.publicIPv4(ip.getHostAddress());
        if(!(ip instanceof Inet6Address)||((Inet6Address)ip).getScopeId()!=0)return false;
        byte[] bytes=ip.getAddress();
        ByteBuffer data=ByteBuffer.wrap(bytes);
        int prefix=data.getInt();
        // Well-known NAT64 prefix. Apply the IPv4 policy to the embedded host.
        if(prefix==0x0064ff9b&&data.getLong()==0)
            return eligible(InetAddress.getByAddress(Arrays.copyOfRange(bytes,12,16)));
        // Global unicast excluding IETF protocol assignments, documentation
        // networks and 6to4. See the IANA IPv6 special-purpose registry.
        return (prefix>>>29)==1&&(prefix&0xfffffe00)!=0x20010000&&
            prefix!=0x20010db8&&(prefix>>>16)!=0x2002&&(prefix&0xfff00000)!=0x3ff00000;
    }
    static List<InetAddress> paths(InetAddress[] answers)throws UnknownHostException{
        return paths(answers,null);
    }
    static List<InetAddress> paths(InetAddress[] answers,InetAddress preferred)throws UnknownHostException{
        List<InetAddress> valid=new ArrayList<>();
        for(InetAddress ip:answers)if(eligible(ip))valid.add(ip);
        if(valid.isEmpty())throw new UnknownHostException();
        return SessionSocket.candidates(valid.toArray(new InetAddress[0]),preferred);
    }
    static ReflectorRoute resolve(Master owner,String host,int port)throws IOException{
        InetAddress preferred=preference(owner,host,port);
        return new ReflectorRoute(owner,host,paths(owner.resolver.resolve(host),preferred),port);
    }
    // Directory-backed sessions learn their real endpoint after worker creation.
    static final class Path {
        final String host;
        final int port;
        final InetAddress address;
        Path(String host,int port,InetAddress address){
            this.host=host;this.port=port;this.address=address;
        }
    }
    static InetAddress preference(Master owner,String host,int port){
        Path prior=owner.preferredReflector;
        owner.preferredReflector=null;
        return prior!=null&&prior.port==port&&prior.host.equalsIgnoreCase(host)?prior.address:null;
    }
    private final String host;
    private final Master owner;
    private final Iterator<InetAddress> remaining;
    private final int port;
    private SessionSocket active;
    private byte[] request;
    private boolean answered;
    private long lastRead,setupSleep;
    private long setupUntil=Long.MAX_VALUE;
    private Object boundary;
    // A short network interruption can leave replies in the UDP queue
    // well inside the normal liveness window. Keep processing them, but
    // require an empty read on the new path before allowing PTT again.
    private void checkBoundary(){
        // A short suspend during sign-in can leave the first answer
        // queued. Let it link for reception. Drain before accepting an
        // unsolicited keepalive, or require a new poll in polling modes.
        if(!owner.connected){
            long sleep=owner.listener.suspendedMs();
            if(sleep-setupSleep>=Master.SETUP_SLEEP_MS){
                setupSleep=sleep;
                owner.queuedReflectorReply=true;
                owner.reflectorSetupPollPending=owner.ysf!=null||owner.p25!=null||owner.nxdn!=null;
            }
        }
        Object current=owner.reflectorBoundary;
        if(current!=boundary){
            boundary=current;
            owner.queuedReflectorReply=true;
        }
    }
    // UDP has no arrival timestamp here. After a long receiver stall or
    // suspend, keep parsing the backlog until we observe an empty socket.
    // An ordinary blocking wait for an unsolicited M17 PING is safe.
    private long beforeRead(){
        long now=owner.listener.elapsedTimeMs();
        checkBoundary();
        if(now-lastRead>=Master.CONFIRMATION_MS)owner.queuedReflectorReply=true;
        return now;
    }
    private int immediate(byte[] buffer)throws IOException{
        int n=active.readNow(buffer);
        long finished=owner.listener.elapsedTimeMs();
        if(n<0)owner.queuedReflectorReply=false;
        else if(finished-lastRead>=Master.CONFIRMATION_MS)owner.queuedReflectorReply=true;
        checkBoundary();
        lastRead=finished;
        owner.reflectorReceipt=n>0?finished:Long.MAX_VALUE;
        return n;
    }

    ReflectorRoute(Master owner,List<InetAddress> paths,int port){
        this(owner,owner.host,paths,port);
    }
    private ReflectorRoute(Master owner,String host,List<InetAddress> paths,int port){
        this.host=host;
        boundary=owner.reflectorBoundary;
        lastRead=owner.listener.elapsedTimeMs();
        owner.queuedReflectorReply=false;
        this.owner=owner;remaining=paths.iterator();this.port=port;
    }
    public void checkSetupPath()throws IOException{
        owner.checkSetupPath();
        // The final ownership check may itself straddle a suspend after
        // dequeue. Preserve listening, but never credit a pre-sleep ACK.
        checkBoundary();
        if(owner.listener.elapsedTimeMs()>=setupUntil)
            throw new SocketTimeoutException("Reflector setup timed out");
    }
    public void sendPoll(byte[] packet)throws IOException{
        long sent=owner.listener.elapsedTimeMs();
        send(packet);
        owner.reflectorPollTime=sent;
        owner.reflectorSetupPollPending=false;
    }
    public void send(byte[] packet)throws IOException{
        // Once a packet has arrived, even a rejection pins this session.
        // This includes all voice, keepalive and final unlink traffic.
        if(answered){
            if(!owner.connected&&!owner.reflectorEstablished())checkSetupPath();
            active.send(packet);return;
        }
        // Start with the first attempt, not construction. Rotating to
        // another address never resets the elapsed setup budget.
        if(request==null)setupUntil=owner.listener.elapsedTimeMs()+(owner.star==null?9000:10000);
        request=packet;
        while(!owner.cancelled){
            SessionSocket.checkInterrupted();
            try{
                if(remaining.hasNext()){
                    close();
                    InetAddress address=remaining.next();
                    active=new SessionSocket(address,port);
                    setupSleep=owner.listener.suspendedMs();
                    owner.dialingReflector=new Path(host,port,address);
                    owner.socket=active;
                    owner.listener.udpSocketReady();
                }
                checkSetupPath();
                if(!owner.cancelled)active.send(packet);
                return;
            }catch(SocketException|UnsupportedAddressTypeException e){
                if(!remaining.hasNext())throw e;
            }
        }
    }
    public int readNow(byte[] buffer)throws IOException{
        if(!answered||owner.cancelled||active==null)return -1;
        beforeRead();
        return immediate(buffer);
    }
    public int pendingReply(byte[] buffer)throws IOException{
        if(active==null||answered||owner.cancelled)return -1;
        try{
            beforeRead();
            // Bound work even if the peer is flooding empty packets.
            for(int i=0;i<8&&!owner.cancelled;i++){
                SessionSocket.checkInterrupted();
                int n=immediate(buffer);
                if(n<0)break;
                if(n>0){answered=true;return n;}
            }
        }catch(SocketException e){
            if(!remaining.hasNext())throw e;
            // The caller's scheduled send will advance exactly once.
        }
        return -1;
    }
    public int readFor(byte[] buffer,long wait)throws IOException{
        return read(buffer,wait,0,null);
    }
    public int readUntil(byte[] buffer,long deadline,java.util.function.LongSupplier clock)throws IOException{
        long left=deadline-clock.getAsLong();
        return left>0?read(buffer,left,deadline,clock):0;
    }
    private int read(byte[] buffer,long wait,long deadline,java.util.function.LongSupplier clock)throws IOException{
        if(owner.cancelled)return 0;
        try{
            long start=beforeRead();
            if(owner.queuedReflectorReply){
                int queued=immediate(buffer);
                if(queued>=0){
                    if(queued>0)answered=true;
                    return queued;
                }
            }
            // Route checks and the nonblocking drain count against the same
            // poll budget. Let the receiver handle expiry before blocking.
            if(clock!=null){
                wait=Math.min(wait,deadline-clock.getAsLong());
                if(wait<=0)return 0;
            }
            long uptime=Master.now();
            int n=active.readFor(buffer,wait);
            lastRead=owner.listener.elapsedTimeMs();
            checkBoundary();
            owner.reflectorReceipt=n>0?lastRead:Long.MAX_VALUE;
            if(lastRead-start-Math.min(wait,Master.now()-uptime)>=Master.CONFIRMATION_MS)
                owner.queuedReflectorReply=true;
            if(n>0)answered=true;
            return n;
        }catch(SocketException e){
            if(answered||!remaining.hasNext())throw e;
            send(request);
            return 0;
        }
    }
    public void close(){
        if(active!=null){active.close();active=null;owner.socket=null;}
    }
}
