package local.relay.voice;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Legacy directory. Caller owns the credential. Send only through a chosen route. */
final class EchoDirectory {
    static final int MAX=8*1024*1024;
    interface LoginGate {boolean begin()throws IOException;}
    interface Route {
        byte[] directory(Inet4Address server,byte[] request,int limit)throws IOException;
    }
    static final class IncompleteReply extends EOFException {}
    // A complete directory decision survives a handoff during logout.
    // Never classify partial listings or transport failures by message text.
    static class Decision extends IOException {
        private Decision(String message){super(message);}
    }
    static final class MediaCloseFailed extends Decision {
        MediaCloseFailed(IOException setup){
            super("EchoLink direct UDP connection did not close");
            initCause(setup);
        }
    }
    static final class StationChanged extends Decision {
        StationChanged(){super("EchoLink station changed. Check the destination before reconnecting.");}
    }
    static final class Rejected extends Decision{
        Rejected(){super("EchoLink directory rejected login");}
        private Rejected(boolean validating){
            super(validating?"EchoLink station awaiting validation":"EchoLink station password rejected");
        }
    }
    static final class Station {
        final String call,node,description;
        final Inet4Address address;
        Station(String call,String node,String description,Inet4Address address){
            this.call=call;this.node=node;this.description=description;this.address=address;
        }
    }
    private final Inet4Address server;
    private final Route route;
    private final String local;
    private final java.util.function.Consumer<Status> acknowledged;
    EchoDirectory(Route route,Inet4Address server,String call){
        this(route,server,call,status->{});
    }
    EchoDirectory(Route route,Inet4Address server,String call,java.util.function.Consumer<Status> acknowledged){
        this.acknowledged=acknowledged;
        this.route=route;this.server=server;local=EchoControl.station(call);
        if(local.isEmpty()||local.startsWith("*"))throw new IllegalArgumentException();
    }
    enum Status{ONLINE,BUSY,OFFLINE}
    static boolean accepted(byte[] response){
        return response.length>=2&&response[0]=='O'&&response[1]=='K';
    }
    static byte[] command(String local,Status status,byte[] secret)throws IOException{
        if(secret.length==0||secret.length>128)throw new IOException("Invalid EchoLink password");
        for(byte b:secret)if(b<32||b>126)throw new IOException("Invalid EchoLink password");
        String time=LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm",Locale.US));
        String value=status==Status.OFFLINE?"OFF-V3.40":(status==Status.ONLINE?"ONLINE3.38":"BUSY3.40")+"("+time+")";
        byte[] id=("l"+local).getBytes(StandardCharsets.US_ASCII);
        byte[] info=("\r"+value+"\rRelay\r").getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(id.length+2+secret.length+info.length)
            .put(id).putShort((short)0xacac).put(secret).put(info).array();
    }
    void update(Status status,byte[] secret)throws IOException{
        byte[] request=command(local,status,secret);
        try{
            byte[] response=route.directory(server,request,4096);
            if(response.length<2)throw new EOFException("Incomplete EchoLink directory response");
            if(!accepted(response))throw new Rejected();
            acknowledged.accept(status);
        }finally{Arrays.fill(request,(byte)0);}
    }
    Station find(String target)throws IOException{
        return lookup(route.directory(server,new byte[]{'s'},MAX),target);
    }
    static Inet4Address publicAddress(String s)throws IOException{
        String[] parts=s.split("\\.",-1);
        if(parts.length!=4)return null;
        byte[] raw=new byte[4];
        for(int i=0;i<4;i++){
            if(!parts[i].matches("0|[1-9][0-9]{0,2}"))return null;
            int n=Integer.parseInt(parts[i]);
            if(n>255)return null;
            raw[i]=(byte)n;
        }
        InetAddress ip=InetAddress.getByAddress(raw);
        int a=raw[0]&255,b=raw[1]&255;
        if(a==0||a>=224||a==100&&b>=64&&b<=127||ip.isLoopbackAddress()||
           ip.isSiteLocalAddress()||ip.isLinkLocalAddress())return null;
        return (Inet4Address)ip;
    }
    private static IOException invalid(){return new IOException("Invalid EchoLink directory");}
    private static final class Lines {
        final byte[] bytes;
        int position;
        Lines(byte[] bytes){this.bytes=bytes;}
        String line()throws IOException{
            int start=position;
            while(position<bytes.length&&bytes[position]!=10){
                if(position-start>=512||bytes[position]==0)throw invalid();
                position++;
            }
            if(position==bytes.length)throw invalid();
            int end=position++;
            if(end>start&&bytes[end-1]==13)end--;
            return new String(bytes,start,end-start,StandardCharsets.ISO_8859_1);
        }
    }
    static Station lookup(byte[] data,String query)throws IOException{
        if(data==null||data.length>MAX||query==null)throw invalid();
        String target=EchoControl.station(query);
        boolean numeric=query.matches("[1-9][0-9]{0,8}");
        if(!numeric&&target.isEmpty())throw new IOException("Invalid EchoLink station");
        Lines lines=new Lines(data);
        if(!lines.line().equals("@@@"))throw invalid();
        String value=lines.line().trim();
        if(!value.matches("[0-9]{1,6}"))throw invalid();
        int count=Integer.parseInt(value),notes=0;
        if(count>100000)throw invalid();
        Station match=null;
        boolean busy=false,denied=false,validating=false;
        while(count>0){
            String call=lines.line().trim(),info=lines.line(),node=lines.line().trim(),host=lines.line().trim();
            if(call.equals(".")||call.isEmpty()){
                if(call.isEmpty())count--;
                else if(++notes>256)throw invalid();
                String message=info.toLowerCase(Locale.US);
                denied|=message.contains("incorrect password")||message.contains("invalid password")||
                    message.contains("wrong password")||message.contains("bad password");
                validating|=message.contains("being validated");
                continue;
            }
            count--;
            if(!(numeric?node.equals(query):call.equalsIgnoreCase(target)))continue;
            String id=EchoControl.station(call);
            Inet4Address address=publicAddress(host);
            if(match!=null||id.isEmpty()||!node.matches("[1-9][0-9]{0,8}")||address==null)throw invalid();
            int marker=info.lastIndexOf('[');
            String status=marker<0?"":info.substring(marker).trim().toUpperCase(Locale.US);
            busy=status.startsWith("[BUSY");
            String desc=marker<0?info:info.substring(0,marker);
            match=new Station(id,node,desc.replaceAll("[\\p{Cntrl}\\p{Cf}]","").trim(),address);
        }
        if(data.length-lines.position<3||data.length-lines.position>5)throw invalid();
        String end=new String(data,lines.position,data.length-lines.position,StandardCharsets.US_ASCII);
        // Both transports can finish as soon as +++ arrives. A read
        // ending between CR and LF has the same complete station list.
        if(!(end.equals("+++")||end.equals("+++\r")||end.equals("+++\n")||end.equals("+++\r\n")))throw invalid();
        if(denied||validating)throw denied&&validating?new Rejected():new Rejected(validating);
        if(match==null)throw new Decision("EchoLink station offline");
        if(busy)throw new Decision("EchoLink station busy");
        return match;
    }
    // Both transports may split a reply at any byte. After two header
    // lines each station or server message occupies four lines. A plus
    // sequence in a description is data even at a packet boundary.
    static final class Reply {
        private final boolean listing;
        private int lines,used;
        private boolean marker=true;
        Reply(boolean listing){this.listing=listing;}
        boolean append(byte[] data,int offset,int length){
            if(!listing)return (used+=length)>=2;
            for(int i=offset;i<offset+length;i++){
                byte b=data[i];
                if(b=='\n'){
                    lines++;used=0;marker=true;
                }else{
                    if(b!='+')marker=false;
                    if(++used==3&&marker&&(lines&3)==2)return true;
                }
            }
            return false;
        }
    }
    static final class Direct implements Route {
        private final int port;
        private Socket pending;
        // Session thread only. Listing and logout use separate TCP sockets.
        private InetAddress loginAddress;
        private boolean cleanupFailed;
        private static final String CLOSE_FAILED="EchoLink directory connection did not close";
        void requireClosed()throws Decision{
            if(cleanupFailed)throw new Decision(CLOSE_FAILED);
        }
        private long listingUntil;
        long listingUntil(){return listingUntil;}
        InetAddress loginAddress(){return loginAddress;}
        private boolean cancelled;
        synchronized void cancel(){
            cancelled=true;
            if(pending!=null)try{pending.close();}catch(IOException ignored){}
        }
        private synchronized void track(Socket socket)throws InterruptedIOException{
            if(cancelled)throw new InterruptedIOException();
            pending=socket;
        }
        private synchronized void release(Socket socket){
            if(pending==socket)pending=null;
        }
        static final class Unreachable extends ConnectException{
            Unreachable(IOException why){super("EchoLink directory unreachable");initCause(why);}
        }
        static OutputStream connect(Socket socket,InetSocketAddress endpoint)throws IOException{
            return connect(socket,endpoint,6000);
        }
        private static OutputStream connect(Socket socket,InetSocketAddress endpoint,int timeout)throws IOException{
            // No request bytes can leave before both setup steps complete.
            // Keep the write outside this catch, even if it throws immediately.
            try{
                socket.connect(endpoint,timeout);
                return socket.getOutputStream();
            }catch(IOException error){
                if(interrupted(error))throw error;
                throw new Unreachable(error);
            }
        }
        static boolean interrupted(IOException error){
            return Thread.currentThread().isInterrupted()||error instanceof java.nio.channels.ClosedByInterruptException||
                error instanceof InterruptedIOException&&!(error instanceof SocketTimeoutException);
        }
        Direct(){this(5200);}
        private final EchoDirect.Clock clock;
        Direct(int port){this(port,()->TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));}
        Direct(int port,EchoDirect.Clock clock){this.port=port;this.clock=clock;}
        public byte[] directory(Inet4Address server,byte[] request,int limit)throws IOException{
            return directory(server,request,limit,6000,null);
        }
        byte[] directory(Inet4Address server,byte[] request,int limit,int timeout,LoginGate active)throws IOException{
            if(limit<1||limit>MAX)throw invalid();
            return exchange(new Socket(),server,request,limit,timeout,active);
        }
        // A network change can surface as a plain stream IOException.
        // Classify only read-only list I/O, never parsing, login or cleanup.
        private static IOException transferFailure(boolean listing,IOException failure){
            if(!listing||interrupted(failure)||failure instanceof SocketException||
                    failure instanceof SocketTimeoutException||failure instanceof EOFException)return failure;
            SocketException lost=new SocketException("EchoLink station list interrupted");
            lost.initCause(failure);
            return lost;
        }
        byte[] exchange(Socket socket,Inet4Address server,byte[] request,int limit,int timeout,LoginGate active)throws IOException{
            byte[] complete=null;
            try(socket){
                // Cancellation may interrupt TCP setup or a read-only list, never
                // the result of a submitted login or its compensating logout.
                boolean listing=request[0]=='s';
                // One elapsed budget covers list setup, parsing and the first
                // station probe. A connect can complete while Android sleeps.
                if(listing){requireClosed();listingUntil=clock.now()+15000;}
                if(active!=null||listing)track(socket);
                OutputStream out=connect(socket,new InetSocketAddress(server,port),timeout);
                if(active!=null){
                    loginAddress=socket.getLocalAddress();
                    release(socket);
                    if(!active.begin())throw new InterruptedIOException();
                }
                // Listing opens a separate TCP connection after login. A handoff
                // can move it before UDP setup. Leave logout available so Auto
                // can sign out before trying the configured proxy.
                if(listing&&loginAddress!=null&&!loginAddress.equals(socket.getLocalAddress()))
                    throw new SocketException("EchoLink directory route changed");
                if(listing&&clock.now()>=listingUntil)throw new SocketTimeoutException();
                InputStream input;
                try{
                    out.write(request);
                    input=socket.getInputStream();
                }catch(IOException failure){throw transferFailure(listing,failure);}
                byte[] data=new byte[Math.min(8192,limit)];
                int used=0;
                long end=listing?listingUntil:clock.now()+15000;
                Reply reply=new Reply(listing);
                while(true){
                    long wait=end-clock.now();
                    if(wait<=0)throw new SocketTimeoutException();
                    socket.setSoTimeout((int)wait);
                    if(used==limit)throw invalid();
                    if(used==data.length)data=Arrays.copyOf(data,Math.min(limit,2*used));
                    int n;
                    try{n=input.read(data,used,data.length-used);}
                    catch(IOException failure){throw transferFailure(listing,failure);}
                    if(n<0&&used==1&&request[0]!='s')throw new IncompleteReply();
                    if(n<0)throw new EOFException("Incomplete EchoLink directory response");
                    boolean done=reply.append(data,used,n);
                    used+=n;
                    if(done)break;
                }
                complete=Arrays.copyOf(data,used);
                return complete;
            }catch(IOException failure){
                // close() can fail after a complete reply. Preserve the
                // directory decision and let EchoRoute sign out an accepted
                // login, but forbid a new lookup or media on this path.
                // A failed exchange can hide a second failure from close().
                // Stop address rotation and automatic proxy fallback for
                // pre-write and listing failures. Keep ambiguous login and
                // logout results intact, and let the owner sign out once.
                if(complete==null){
                    if((active!=null&&failure instanceof Unreachable||request[0]=='s')&&
                            !interrupted(failure)&&failure.getSuppressed().length!=0){
                        cleanupFailed=true;
                        Decision stopped=new Decision(CLOSE_FAILED);
                        stopped.initCause(failure);
                        throw stopped;
                    }
                    throw failure;
                }
                if(active==null&&request[0]!='s')throw failure;
                cleanupFailed=true;
                return complete;
            }finally{release(socket);}
        }
    }
}
