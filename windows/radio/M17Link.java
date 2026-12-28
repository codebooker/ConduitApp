package local.relay.voice;

import java.io.IOException;
import java.net.*;

/** One half-duplex reflector connection. Feed the same caller and audio queue as other networks. */
final class M17Link implements M17Receiver.Sink {
    final Master owner;
    final M17 radio;
    // Retain the selected listing, never a socket or a resolved address.
    final M17Hosts.Entry entry;
    final String target;
    private boolean speaking;
    private final ReflectorGaps late=new ReflectorGaps(32767);
    @Override public void lateVoice(M17.Frame f){
        if(running())late.late(owner.listener,f.sequence,f.speech,Master.now());
    }
    // Session lifetime and all writes are serialized by the Master monitor.
    private M17Sender sender;
    void attach(M17Sender.Output output){
        synchronized(owner){
            if(sender!=null||owner.cancelled||owner.connected)throw new IllegalStateException();
            if(!owner.listenOnly)sender=new M17Sender(radio,output);
        }
    }
    void begin()throws IOException{
        if(sender==null)throw new IOException("M17 connection unavailable");
        sender.begin();
    }
    void voice(byte[] bytes,boolean last)throws IOException{
        if(sender==null)throw new IOException("M17 connection lost");
        sender.voice(bytes,last);
    }
    void stop(){if(sender!=null)sender.cancel();}
    // Check under the same lock as voice(). A reply is valid immediately
    // after the final packet, even while the microphone worker is cleaning up.
    @Override public boolean acceptingEcho(){
        synchronized(owner){return sender==null||!sender.active();}
    }
    @Override public long confirmationTime(long now){return owner.confirmationTime(now);}
    @Override public void heartbeat(){if(running())owner.acknowledge(Master.now());}
    @Override public void offline(){
        synchronized(owner){
            owner.connected=false;owner.lockGroup();stop();sender=null;
        }
    }
    M17Link(Master owner,M17Hosts.Entry entry,char module){
        if(!entry.offers(module))throw new IllegalArgumentException("Choose a listed M17 module");
        this.owner=owner;this.entry=entry;
        radio=new M17(owner.call,'D',entry.ref,module,owner.tg==Destination.M17_ECHO);
        target=Destination.target(owner.tg);
    }
    @Override public java.util.function.BooleanSupplier radioPlaybackGuard(){
        return owner.listener.radioPlaybackGuard();
    }
    @Override public boolean running(){return !owner.cancelled;}
    @Override public void linked(){
        if(!running())return;
        owner.acknowledge(Master.now());owner.reflectorLinked();owner.listener.online();
    }
    @Override public void activity(){
        if(running()){owner.reflectorOpening(M17Receiver.Stream.REORDER_MS);owner.traffic(false);}
    }
    @Override public void frame(M17.Frame f,int missing){
        if(!running())return;
        owner.traffic(false);owner.acknowledgeVoice(f.confirmationTime);
        if(!speaking){owner.listener.station(f.caller);speaking=true;}
        // Keep short gaps in time. Never feed fabricated codewords to the vocoder.
        late.before(owner.listener,f.sequence,missing,Master.now(),0,false,f.receivedAt);
        owner.listener.reflectorAudio(0,f.speech,missing,f.receivedAt);
        owner.reflectorOpening(0);
    }
    @Override public void end(){
        if(speaking&&running()){owner.listener.audio(0,null);owner.traffic(true);}
        late.clear();
        speaking=false;
    }
    void receive(ReflectorPeer socket)throws IOException{
        try{
            attach(socket::send);
            new M17Receiver(radio,this,owner.listener::elapsedTimeMs).run(socket);
        }finally{offline();}
    }
    void run(){
        String reason="M17 connection lost";
        try{
            try(ReflectorRoute socket=ReflectorRoute.resolve(owner,owner.host,owner.port)){
                if(running())receive(socket);
            }
        }catch(Master.SetupPathLost moved){reason="Network unavailable";}
        catch(UnknownHostException e){reason="M17 reflector address unavailable";}
        catch(SocketException e){reason="M17 network unavailable";}
        catch(IOException e){
            if(e.getMessage()!=null&&e.getMessage().startsWith("M17 "))reason=e.getMessage();
        }catch(RuntimeException e){reason="M17 connection failed";}
        if(running())owner.listener.failed(reason);
    }
}
