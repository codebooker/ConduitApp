package local.relay.voice;

import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.util.Iterator;

/** Connected UDP channels exclude unrelated stations. A single selector sleeps
 * until a message, the next scheduled task, or an explicit cancellation. */
final class EchoDirect implements EchoPeer.Transport {
    private final Selector selector;
    // A separate, nonblocking readiness check leaves the reader's selected
    // keys intact. Open lazily for PTT or a route change. No polling timer.
    private Selector pressSelector;
    public synchronized boolean quietForPress()throws IOException{
        if(!selector.isOpen()||!control.isOpen()||!audio.isOpen())return false;
        if(pressSelector==null){
            Selector check=Selector.open();
            try{
                control.register(check,SelectionKey.OP_READ);
                audio.register(check,SelectionKey.OP_READ);
                pressSelector=check;
            }finally{if(pressSelector==null)check.close();}
        }
        pressSelector.selectedKeys().clear();
        return pressSelector.selectNow()==0;
    }
    final InetAddress localAddress,remoteAddress;
    private final DatagramChannel audio,control;
    interface Receiver {SocketAddress receive(ByteBuffer buffer)throws IOException;}
    private final Receiver receiveAudio;
    private final ByteBuffer receive=ByteBuffer.allocate(4097);
    EchoDirect(Inet4Address address)throws IOException{
        this(null,address,5198,5199,5198,5199);
    }
    EchoDirect(InetAddress local,InetAddress peer,int rxAudio,int rxControl,int txAudio,int txControl)throws IOException{
        this(local,new InetSocketAddress(peer,txAudio),new InetSocketAddress(peer,txControl),rxAudio,rxControl);
    }
    EchoDirect(InetAddress local,InetSocketAddress voicePeer,InetSocketAddress controlPeer,int rxAudio,int rxControl)throws IOException{
        selector=Selector.open();
        try{
            audio=open(local,rxAudio,voicePeer);
            receiveAudio=audio::receive;
            localAddress=audio.socket().getLocalAddress();
            remoteAddress=audio.socket().getInetAddress();
            control=open(local,rxControl,controlPeer);
            // The default route can change between the two UDP connects.
            // Reject a split pair before SDES can mark a silent link online.
            if(localAddress==null||!localAddress.equals(control.socket().getLocalAddress()))
                throw new SocketException("EchoLink UDP route changed");
        }catch(IOException|RuntimeException error){
            try{close();}catch(IOException cleanup){error.addSuppressed(cleanup);}
            throw error;
        }
    }
    private DatagramChannel open(InetAddress local,int port,InetSocketAddress remote)throws IOException{
        DatagramChannel channel=DatagramChannel.open();
        try{
            channel.configureBlocking(false);
            channel.socket().bind(new InetSocketAddress(local,port));
            channel.connect(remote);
            channel.register(selector,SelectionKey.OP_READ);
            return channel;
        }catch(IOException|RuntimeException error){
            try{channel.close();}catch(IOException cleanup){error.addSuppressed(cleanup);}
            throw error;
        }
    }
    public void send(boolean ctrl,byte[] data)throws IOException{
        if((ctrl?control:audio).write(ByteBuffer.wrap(data))!=data.length)
            throw new IOException("EchoLink datagram not sent");
    }
    public void wake(){selector.wakeup();}
    // Reader thread only, after a media failure. The connected control
    // channel can still have a definitive BYE even if audio writes failed.
    // Do not dispatch SDES, renew timers or wait for more traffic here.
    // This is the final check before retiring the route. Match the iPhone
    // limit here only, keeping ordinary polling at eight packets for fairness.
    private static final int DEPARTURE_LIMIT=64;
    public boolean queuedGoodbye(String target){
        try{
            for(int i=0;i<DEPARTURE_LIMIT&&!Thread.currentThread().isInterrupted();i++){
                receive.clear();
                if(control.receive(receive)==null)break;
                EchoControl msg=EchoControl.parse(receive.array(),receive.position());
                if(msg!=null&&msg.bye&&(msg.call==null||target.equals(msg.call)))return true;
            }
        }catch(IOException unavailable){/* Keep the original transport outcome. */}
        return false;
    }
    interface Clock {long now();}
    void poll(EchoPeer peer,Clock clock)throws IOException{poll(peer,clock,null);}
    void poll(EchoPeer peer,Clock clock,EchoRegistration refresh)throws IOException{
        if(!peer.running())return;
        checkInterrupted();
        long until=peer.deadline();
        if(refresh!=null&&peer.state()==EchoPeer.State.ONLINE){
            // A long sleep can make both the station lease and the directory
            // refresh due. Give queued control and expiry the first turn.
            long time=clock.now();
            if(!peer.expiryDue(time))refresh.tick(selector,time);
            until=Math.min(until,refresh.deadline());
        }
        long wait=until-clock.now();
        await(selector,wait,peer);
        // Never let audio or a due probe expire a queued refusal or hangup.
        // Bound each pass so an ongoing stream cannot starve media or timers.
        SelectionKey decision=control.keyFor(selector);
        // The readiness snapshot may include only audio even though a BYE
        // has since reached the control queue. Check before decoding any
        // queued speech as well as at a due timer. Both sockets are nonblocking.
        boolean selected=decision!=null&&selector.selectedKeys().remove(decision);
        // Windows can consume wakeup without returning any ready keys. Check
        // queued control on this pass too, within the same eight-packet cap.
        if(decision!=null&&decision.isValid()&&(peer.pathPending()||(selected&&decision.isReadable())||clock.now()>=until||
                selector.selectedKeys().contains(audio.keyFor(selector)))){
            for(int i=0;i<8&&peer.running();i++){
                // Keep dequeue and delivery atomic with respect to a press.
                synchronized(peer){
                    receive.clear();
                    try{
                        // Unlike read(), receive() distinguishes empty datagrams from no data.
                        if(control.receive(receive)==null)break;
                    }catch(IOException failure){throw mediaError(peer,failure);}
                    peer.controlMessage(receive.array(),receive.position(),clock.now());
                }
            }
            if(!peer.running())return;
        }
        boolean readAudio=false;
        Iterator<SelectionKey> ready=selector.selectedKeys().iterator();
        while(ready.hasNext()&&peer.running()){
            SelectionKey key=ready.next();ready.remove();
            if(!key.isValid())continue;
            if(refresh!=null&&key.attachment()==refresh){
                // Sleep can also span the wait for a writable directory socket.
                long time=clock.now();
                if(!peer.expiryDue(time))refresh.ready(key,time);
                continue;
            }
            if(key.channel()!=audio||!key.isReadable())continue;
            readAudio=true;
            receiveBatch(peer,clock,receiveAudio);
        }
        // Audio can arrive after the readiness snapshot. Check once at
        // an expiring hole without waiting or running a second batch.
        long now=clock.now();
        if(!readAudio&&peer.gapDue(now)){
            receiveBatch(peer,clock,receiveAudio);
            now=clock.now();
        }
        peer.tick(now);
        if(refresh!=null&&peer.state()==EchoPeer.State.ONLINE)refresh.expire(now);
    }
    void receiveBatch(EchoPeer peer,Clock clock,Receiver source)throws IOException{
        // Catch up after a scheduling delay without another selector pass
        // per queued packet. Never wait to fill a batch. Yield to control
        // traffic and directory work after at most four audio datagrams.
        for(int i=0;i<4&&peer.running();i++){
            checkInterrupted();
            synchronized(peer){
                receive.clear();
                int length=read(source,receive,peer);
                long now=clock.now();
                if(peer.gapDue(now)){
                    // The timer and several datagrams may be ready together.
                    // Include only the unused portion of this pass, under the
                    // same PTT lock, and never wait for additional packets.
                    EchoVoice[] batch=new EchoVoice[4-i];
                    batch[0]=EchoVoice.parse(receive.array(),length);
                    if(batch[0]!=null)batch[0].arrived=now;
                    for(int j=1;j<batch.length;j++){
                        checkInterrupted();
                        receive.clear();
                        int next=read(source,receive,peer);
                        if(next<0)break;
                        batch[j]=EchoVoice.parse(receive.array(),next);
                        if(batch[j]!=null)batch[j].arrived=clock.now();
                    }
                    peer.receiveDue(batch,clock.now());
                    return;
                }
                if(length<0)return;
                if(length>0)peer.receive(false,receive.array(),length,now);
            }
        }
    }
    // A Java selector can return normally with its interrupt flag still set.
    // Another select would then return immediately until the next heartbeat.
    private static void checkInterrupted()throws java.io.InterruptedIOException{
        if(Thread.currentThread().isInterrupted())throw new java.io.InterruptedIOException();
    }
    static void await(Selector selector,long wait,EchoPeer peer)throws IOException{
        checkInterrupted();
        try{
            if(wait>0)selector.select(wait);
            else selector.selectNow();
        }catch(IOException failure){throw mediaError(peer,failure);}
        checkInterrupted();
    }
    static int read(Receiver channel,ByteBuffer buffer,EchoPeer peer)throws IOException{
        // An empty datagram consumes one slot. Only null ends this pass.
        try{return channel.receive(buffer)==null?-1:buffer.position();}
        catch(IOException failure){throw mediaError(peer,failure);}
    }
    // Only a broken media wait or UDP read is a route failure. Directory
    // renewal errors, peer refusals and cancellation have other policies.
    private static IOException mediaError(EchoPeer peer,IOException failure){
        // A socket timeout inherits InterruptedIOException but does not
        // mean the operator cancelled the route. Normal selector waits
        // simply return zero and never enter this failure path.
        if(!EchoDirectory.Direct.interrupted(failure))peer.mediaFailed();
        return failure;
    }
    public synchronized void close()throws IOException{
        try(Selector check=pressSelector;Selector s=selector;DatagramChannel a=audio;DatagramChannel c=control){}
    }
}
