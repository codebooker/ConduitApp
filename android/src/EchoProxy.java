package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** One trusted proxy connection for both directory commands and UDP.
 * Read on the network worker only. Closing the socket cancels a pending read. */
final class EchoProxy implements EchoPeer.Transport,EchoDirectory.Route {
    // No proxy response or station credentials have been sent. A partial
    // greeting always pins the session, even if the remaining bytes time out.
    static final class EmptyGreeting extends EOFException {
        EmptyGreeting(){}
        EmptyGreeting(IOException cause){initCause(cause);}
    }
    static final class SilentGreeting extends SocketTimeoutException {
        SilentGreeting(SocketTimeoutException cause){super("EchoLink proxy greeting timed out");initCause(cause);}
    }
    private final Socket socket;
    private EchoTunnel tunnel;
    private volatile boolean media;
    // Never hold the writer lock on the phone's cancellation thread.
    private final Object listGate=new Object();
    private volatile boolean listing;
    private long stopDeadline=Long.MAX_VALUE;
    public void wake(){
        synchronized(listGate){
            if(stopping)return;
            stopping=true;
            if(tunnel!=null&&(media||awaitingLoginStatus||listing))tunnel.wake();
        }
    }
    // Directory logout owns the tunnel after the media session closes.
    EchoPeer.Transport borrowMedia(){
        return new EchoPeer.Transport(){
            public void send(boolean ctrl,byte[] data)throws IOException{EchoProxy.this.send(ctrl,data);}
            public void wake(){EchoProxy.this.wake();}
            public boolean quietForPress()throws IOException{return EchoProxy.this.quietForPress();}
            public boolean queuedGoodbye(String station){return EchoProxy.this.queuedGoodbye(station);}
            public void close(){}
        };
    }
    void finishMedia(){media=false;if(tunnel!=null)tunnel.resume();}
    private final EchoProxyFrame.Reader reader=new EchoProxyFrame.Reader();
    private final OutputStream output;
    private final InputStream input;
    // Sole reader. A fill may include several records, or just the start
    // of one whose remaining bytes arrive after a timeout or sleep.
    private long recordStarted;
    private Inet4Address target;
    private long deadline;
    private EchoPeer renewing;
    private volatile boolean stopping,awaitingLoginStatus;
    private boolean commandPending;
    // Only a transport close between frames qualifies. A partial status
    // could still be a proxy refusal. Never replay an ambiguous login.
    boolean partialLoginStatus(){return awaitingLoginStatus&&reader.partial();}
    boolean lostBeforeStatus(IOException error){
        return awaitingLoginStatus&&!stopping&&!reader.partial()&&
            (error instanceof EOFException||error instanceof SocketException);
    }
    private EchoControl departure;
    static final class Unavailable extends IOException {
        Unavailable(){super("EchoLink proxy directory unavailable");}
    }
    private final InputStream bounded;
    private final EchoDirect.Clock clock;
    private long now(){return clock.now();}
    private int remaining()throws SocketTimeoutException{
        long left=deadline-now();
        if(left<=0)throw new SocketTimeoutException("EchoLink proxy timeout");
        return (int)Math.min(Integer.MAX_VALUE,left);
    }
    EchoProxy(Socket connected,String call,byte[] password)throws IOException{
        this(connected,call,password,ignored->{});
    }
    EchoProxy(Socket connected,String call,byte[] password,java.util.function.Consumer<EchoTunnel> opening)throws IOException{
        this(connected,call,password,opening,()->TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
    }
    EchoProxy(Socket connected,String call,byte[] password,java.util.function.Consumer<EchoTunnel> opening,
              EchoDirect.Clock clock)throws IOException{
        this(connected,call,password,opening,clock,Long.MAX_VALUE,clock.now()+6000);
    }
    EchoProxy(Socket connected,String call,byte[] password,java.util.function.Consumer<EchoTunnel> opening,
              EchoDirect.Clock clock,long firstByteUntil,long greetingUntil)throws IOException{
        this.clock=clock;
        socket=connected;
        try{
            try{socket.setTcpNoDelay(true);}
            catch(SocketException reset){throw new EmptyGreeting(reset);}
            if(socket.getChannel()!=null)tunnel=new EchoTunnel(socket.getChannel(),clock);
            input=new BufferedInputStream(tunnel!=null?tunnel.input:socket.getInputStream()){
                private long filled;
                @Override public synchronized int read(byte[] b,int off,int len)throws IOException{
                    int buffered=count-pos;
                    // Do not span two fills with different arrival times.
                    int limit=buffered>0?buffered:reader.partial()?len:1;
                    int n=super.read(b,off,Math.min(len,limit));
                    if(n>0){
                        if(buffered==0)filled=now();
                        if(!reader.partial())recordStarted=filled;
                    }
                    return n;
                }
            };
            output=tunnel==null?socket.getOutputStream():null;
            bounded=new FilterInputStream(input){
                @Override public int read(byte[] data,int start,int size)throws IOException{
                    int ms=remaining();
                    if(tunnel!=null)tunnel.boundRead(deadline,ms);
                    else if(input.available()==0)socket.setSoTimeout(ms);
                    return super.read(data,start,size);
                }
            };
            if(tunnel!=null)opening.accept(tunnel);
            deadline=Math.min(firstByteUntil,greetingUntil);
            byte[] challenge=new byte[8];
            int count;
            // Read exactly one byte before pinning this proxy address. A
            // reset can also surface while setting up the connected socket.
            try{count=bounded.read(challenge,0,1);}
            catch(SocketTimeoutException timeout){
                if(timeout.bytesTransferred!=0)throw timeout;
                throw new SilentGreeting(timeout);
            }
            catch(IOException reset){
                // Android SocketChannel can report ECONNRESET as a plain
                // IOException. Only this first read is safe to retry.
                if(EchoDirectory.Direct.interrupted(reset))throw reset;
                throw new EmptyGreeting(reset);
            }
            if(count<0)throw new EmptyGreeting();
            deadline=greetingUntil;
            new DataInputStream(bounded).readFully(challenge,count,challenge.length-count);
            byte[] reply=EchoProxyFrame.login(call,password,challenge);
            // A blocking read may return the last nonce byte after sleep.
            // Preserve a definitive refusal, but never send a stale response.
            try{remaining();sendBytes(reply,deadline);}
            finally{Arrays.fill(reply,(byte)0);}
        }catch(IOException|RuntimeException e){
            try{close();}catch(IOException ignored){}
            throw e;
        }
    }
    public boolean quietForPress()throws IOException{
        return media&&!stopping&&(tunnel==null||tunnel.quietForPress());
    }
    // Worker only. Never ask BufferedInputStream.available on the PTT
    // thread, where it could wait on the reader for an entire heartbeat.
    private void dispatched()throws IOException{
        if(tunnel!=null&&!reader.partial()&&input.available()==0)tunnel.drained();
    }
    private EchoProxyFrame read()throws IOException{
        dispatched();
        return read(bounded);
    }
    private EchoProxyFrame read(InputStream source)throws IOException{
        EchoProxyFrame f=reader.read(source);
        if(f.type==EchoProxyFrame.SYSTEM)
            throw new EchoProxyFrame.Refusal(f.payload[0]==1?"EchoLink proxy password rejected":"EchoLink proxy access denied");
        // A microphone failure can retire the peer between this read and
        // dispatch, including while directory renewal is draining its reply.
        if(media&&f.type==EchoProxyFrame.CONTROL&&f.address.equals(target)){
            EchoControl control=EchoControl.parse(f.payload,f.payload.length);
            if(control!=null&&control.bye)departure=control;
        }
        return f;
    }
    // Only the session thread reads. Consume buffered bytes before trying
    // the nonblocking channel. Reader retains split headers and bodies.
    private final InputStream pending=new InputStream(){
        public int read(){throw new UnsupportedOperationException();}
        public int read(byte[] data,int start,int size)throws IOException{
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            int ready=input.available();
            if(ready>0)return input.read(data,start,Math.min(size,ready));
            int n=tunnel==null?0:tunnel.readNow(data,start,size);
            if(n==0)throw new SocketTimeoutException();
            if(n>0&&!reader.partial())recordStarted=now();
            return n;
        }
    };
    private boolean departed(String station){
        return departure!=null&&(departure.call==null||station.equals(departure.call));
    }
    // Called by the media reader on loss or cancellation. A failed TCP write may
    // already have closed the channel, but complete buffered frames survive.
    // Do not advance a pending directory transaction or wait for a fragment.
    public boolean queuedGoodbye(String station){
        if(!media)return false;
        if(departed(station))return true;
        if(commandPending||Thread.currentThread().isInterrupted())return false;
        if(tunnel!=null)tunnel.resume();
        try{
            for(int i=0;i<8;i++){
                EchoProxyFrame f=read(pending);
                if(f.type!=EchoProxyFrame.AUDIO&&f.type!=EchoProxyFrame.CONTROL)break;
                if(departed(station))return true;
            }
        }catch(IOException unavailable){/* Preserve the original failure. */}
        return false;
    }
    // A queued BYE is authoritative at expiry. Bound work per tick and
    // preserve the next directory response for the renewal state machine.
    private EchoProxyFrame due(EchoPeer peer)throws IOException{return due(peer,null);}
    private EchoProxyFrame due(EchoPeer peer,EchoProxyFrame first)throws IOException{
        for(int i=0;i<8&&!stopping&&peer.running();i++){
            EchoProxyFrame f;
            if(i==0&&first!=null)f=first;
            else try{f=read(pending);}
            catch(SocketTimeoutException empty){break;}
            if(f.type!=EchoProxyFrame.AUDIO&&f.type!=EchoProxyFrame.CONTROL)return f;
            if(!f.address.equals(target))continue;
            long time=now();
            if(f.type==EchoProxyFrame.CONTROL)peer.controlMessage(f.payload,f.payload.length,time,recordStarted);
            else if(!peer.expiryDue(time))peer.receive(false,f.payload,f.payload.length,time,recordStarted);
        }
        return null;
    }
    private void sendBytes(byte[] frame,long end)throws IOException{
        if(tunnel!=null)tunnel.write(frame,end);
        else{
            if(now()>=end)throw new SocketTimeoutException("EchoLink proxy write expired");
            output.write(frame);
        }
    }
    private synchronized void write(int type,InetAddress host,byte[] data,long end)throws IOException{
        byte[] frame=EchoProxyFrame.pack(type,host,data);
        try{sendBytes(frame,end);}
        finally{if(type==EchoProxyFrame.DATA)Arrays.fill(frame,(byte)0);}
    }
    /** Single reader throughout renewal. Keep the audio clock, packet order and
     * SDES heartbeats running while waiting for the directory response. */
    void refresh(EchoPeer peer,EchoDirectory directory,byte[] password,EchoRefresh schedule,EchoDirect.Clock clock)throws IOException{
        if(now()>=peer.deadline()){
            due(peer);
            peer.tick(now());
            if(!peer.running())return;
        }
        renewing=peer;
        try{
            directory.update(EchoDirectory.Status.BUSY,password);
        }catch(EOFException empty){
            // If media ended before STATUS we closed the command without
            // sending BUSY. Only a complete TCP_CLOSE ends that command.
            if(!commandPending&&!peer.running())return;
            throw empty;
        }catch(EchoDirectory.Rejected rejected){
            if(stopping||!peer.running())return;
            throw rejected;
        }catch(Unavailable transientError){
            schedule.done(clock.now(),transientError);
            return;
        }finally{renewing=null;}
        schedule.done(clock.now(),null);
    }
    private EchoProxyFrame dispatch(EchoPeer peer,EchoProxyFrame frame)throws IOException{
        long time=now();
        // A successful read can cross expiry just like a timed-out read.
        // Count this record against the same eight-frame budget and hand
        // any interleaved directory response back to the renewal reader.
        if(peer.expiryDue(time)){
            EchoProxyFrame reply=due(peer,frame);
            peer.tick(now());
            return reply;
        }
        if((frame.type==EchoProxyFrame.AUDIO||frame.type==EchoProxyFrame.CONTROL)&&frame.address.equals(target)){
            if(frame.type==EchoProxyFrame.CONTROL){
                peer.controlMessage(frame.payload,frame.payload.length,time,recordStarted);
                peer.tick(time);
            }else peer.receive(false,frame.payload,frame.payload.length,time,recordStarted);
        }else peer.tick(time);
        return null;
    }
    // Only the read-only list can be closed early. A submitted login,
    // renewal or logout must keep its own reply and command boundary.
    private EchoProxyFrame nextDirectoryFrame(long end,boolean canCloseList)throws IOException{
        while(true){
            if((listing&&stopping)||(renewing!=null&&(stopping||!renewing.running()))){
                // One cleanup window, even across split replies and duplicate cancels.
                if(stopDeadline==Long.MAX_VALUE)stopDeadline=now()+1500;
                end=Math.min(end,stopDeadline);
                if(canCloseList)return null;
            }else if(renewing!=null){
                EchoProxyFrame queued=now()<end&&now()>=renewing.deadline()?due(renewing):null;
                renewing.tick(now());
                if(queued!=null)return queued;
            }
            if(now()>=end)throw new SocketTimeoutException("EchoLink directory timed out");
            deadline=renewing!=null&&!stopping&&renewing.running()?Math.min(end,renewing.deadline()):end;
            EchoProxyFrame frame;
            try{frame=read();}
            catch(SocketTimeoutException timeout){
                if(now()>=end||(renewing==null&&!(listing&&stopping)))throw timeout;
                continue;
            }
            if(frame.type!=EchoProxyFrame.AUDIO&&frame.type!=EchoProxyFrame.CONTROL)return frame;
            if(renewing!=null&&!stopping&&renewing.running()){
                EchoProxyFrame reply=dispatch(renewing,frame);
                if(reply!=null)return reply;
            }
        }
    }
    /** Close each tunneled TCP command when its response is complete.
     * No station credentials are sent until TCP_STATUS confirms success. */
    public byte[] directory(Inet4Address server,byte[] request,int limit)throws IOException{
        return directory(server,request,limit,now()+15000,null);
    }
    byte[] directory(Inet4Address server,byte[] request,int limit,long end,EchoDirectory.LoginGate beginLogin)throws IOException{
        if(request[0]!='s')return command(server,request,limit,end,beginLogin);
        synchronized(listGate){
            if(stopping)throw new InterruptedIOException();
            listing=true;
        }
        try{return command(server,request,limit,end,beginLogin);}
        finally{
            synchronized(listGate){
                listing=false;
                // A cancellation racing the final CLOSE must not interrupt logout.
                if(tunnel!=null)tunnel.resume();
            }
        }
    }
    private byte[] command(Inet4Address server,byte[] request,int limit,long end,EchoDirectory.LoginGate beginLogin)throws IOException{
        boolean login=beginLogin!=null;
        if(limit<1||limit>8*1024*1024)throw new IllegalStateException();
        if(commandPending)throw new IOException("EchoLink directory stream interrupted");
        commandPending=true;
        awaitingLoginStatus=login;
        if(login&&stopping)throw new InterruptedIOException();
        write(EchoProxyFrame.OPEN,server,new byte[0],end);
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        boolean opened=false,closing=false;
        EchoDirectory.Reply reply=new EchoDirectory.Reply(request[0]=='s');
        while(true){
            EchoProxyFrame frame=nextDirectoryFrame(end,listing&&opened&&!closing);
            if(frame==null){
                write(EchoProxyFrame.CLOSE,null,new byte[0],Math.min(end,stopDeadline));closing=true;
                continue;
            }
            if(frame.type==EchoProxyFrame.STATUS&&!opened){
                awaitingLoginStatus=false;
                for(byte b:frame.payload)if(b!=0){commandPending=false;throw new Unavailable();}
                if(login&&(stopping||!beginLogin.begin()))throw new InterruptedIOException();
                opened=true;
                if((listing&&stopping)||(renewing!=null&&(stopping||!renewing.running()))){
                    write(EchoProxyFrame.CLOSE,null,new byte[0],Math.min(end,stopDeadline));closing=true;
                }else write(EchoProxyFrame.DATA,null,request,end);
            }else if(opened&&frame.type==EchoProxyFrame.DATA){
                if(bytes.size()+frame.payload.length>limit)throw new IOException("EchoLink directory too large");
                bytes.write(frame.payload);
                if(!closing&&reply.append(frame.payload,0,frame.payload.length)){
                    write(EchoProxyFrame.CLOSE,null,new byte[0],end);closing=true;
                }
            }else if(opened&&frame.type==EchoProxyFrame.CLOSE){
                commandPending=false;
                if(listing&&stopping)throw new InterruptedIOException();
                // The proxy can end the directory TCP stream normally before
                // the list terminator. Match direct EOF after freeing this
                // command so the confirmed login can still be logged out.
                if(listing&&!closing)throw new EOFException("Incomplete EchoLink station list");
                return bytes.toByteArray();
            }else throw new IOException("Unexpected EchoLink directory response");
        }
    }
    void select(Inet4Address peer)throws IOException{
        if(target!=null||peer==null)throw new IllegalStateException();
        // The last directory reply or greeting is no longer pending.
        // Preserve any read-ahead bytes that belong to the media path.
        dispatched();
        target=peer;media=true;
    }
    public void send(boolean control,byte[] data)throws IOException{
        if(target==null)throw new IOException("EchoLink station not selected");
        write(control?EchoProxyFrame.CONTROL:EchoProxyFrame.AUDIO,target,data,Long.MAX_VALUE);
    }
    // Network callbacks run on the UI thread. Never wait on the peer
    // monitor there: a heartbeat write can hold it for two seconds.
    // The sole reader marks the interval between draining the tunnel
    // and publishing speech. PTT still uses its synchronized peer check.
    private volatile boolean dispatching;
    boolean pendingMedia()throws IOException{
        return !quietForPress()||dispatching;
    }
    void recheckPath(){if(tunnel!=null)tunnel.recheckPath();}
    void poll(EchoPeer peer)throws IOException{
        if(!peer.running())return;
        deadline=peer.deadline();
        EchoProxyFrame frame;
        // Only the media read may yield early. A route check must never
        // abort a directory refresh, authentication or a pending logout.
        if(tunnel!=null)tunnel.polling=peer;
        try{frame=read();}
        catch(SocketTimeoutException timeout){
            // A route change wakes the reader like a timeout. Let the
            // final nonblocking BYE check run before expiring the peer.
            if(stopping)return;
            if(now()>=peer.deadline())due(peer);
            peer.tick(now());return;
        }finally{if(tunnel!=null)tunnel.polling=null;}
        synchronized(peer){
            // Transfer ownership to the peer before its online callback.
            // Additional buffered records still keep the gate closed.
            dispatching=true;
            try{
                dispatched();
                if(stopping)return; // read() retained any terminal control frame
                dispatch(peer,frame);
            }finally{dispatching=false;}
        }
    }
    public void close()throws IOException{if(tunnel!=null)tunnel.close();else socket.close();}
}
