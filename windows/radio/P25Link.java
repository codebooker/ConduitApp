package local.relay.voice;

import java.io.IOException;
import java.net.*;

/** One half-duplex reflector connection. Feed the same caller and audio queue as other networks. */
final class P25Link implements P25Receiver.Sink {
    final Master owner;
    final P25 radio;
    final String id;
    volatile P25Stream.Stats stats;

    // Session lifetime and all writes are serialized by the Master monitor.
    private P25Sender sender;
    void attach(P25Sender.Output output){
        synchronized(owner){
            if(sender!=null||owner.cancelled||owner.connected)throw new IllegalStateException();
            if(!owner.listenOnly)sender=new P25Sender(radio,output);
        }
    }
    void begin()throws IOException{
        if(sender==null)throw new IOException("P25 connection unavailable");
        sender.begin();
    }
    void voice(byte[] bytes,boolean last)throws IOException{
        if(sender==null)throw new IOException("P25 connection lost");
        sender.voice(bytes);if(last)sender.finish();
    }
    // Complete the 18-record pair with fresh encoded silence. No more mic reads.
    static int padding(int sent){return Imbe.TAIL+(18-(sent+Imbe.TAIL)%18)%18;}
    void drain(Imbe codec,int sent,java.util.function.BooleanSupplier current)throws IOException,InterruptedException{
        drain(codec,sent,current,current);
    }
    void drain(Imbe codec,int sent,java.util.function.BooleanSupplier current,
               java.util.function.BooleanSupplier fast)throws IOException,InterruptedException{
        if(sent<=0)return;
        short[] silence=new short[320];
        long due=Master.now();
        for(int i=padding(sent);i>0;i--){
            if(!current.getAsBoolean()||!running())return;
            due+=20;
            long wait=due-Master.now();
            if(wait>0)Thread.sleep(wait);
            if(!current.getAsBoolean()||!running())return;
            byte[] bits=codec.microphone(silence);
            synchronized(owner){
                if(!fast.getAsBoolean()||!running())return;
                if(i==1)owner.writeTail(bits);else owner.writeVoice(bits);
            }
        }
    }
    void stop(){if(sender!=null)sender.cancel();}
    @Override public void opening(int millis){owner.reflectorOpening(millis);}
    @Override public void activity(){if(running())owner.traffic(false);}
    @Override public void heartbeat(){if(running())owner.acknowledge(Master.now());}
    @Override public void offline(){
        synchronized(owner){
            owner.connected=false;owner.lockGroup();stop();sender=null;
        }
    }
    P25Link(Master owner,String id){
        this.owner=owner;this.id=id;
        radio=new P25(owner.call,owner.id,Integer.parseInt(id));
    }
    @Override public java.util.function.BooleanSupplier radioPlaybackGuard(){
        return owner.listener.radioPlaybackGuard();
    }
    @Override public boolean running(){return !owner.cancelled;}
    @Override public void linked(){
        if(!running())return;
        owner.acknowledge(Master.now());owner.reflectorLinked();owner.listener.online();
    }
    @Override public void p25Audio(int source,byte[] bits,long arrived,long ready){
        if(running())owner.listener.p25Audio(source,bits,arrived,ready);
    }
    @Override public void audio(int source,byte[] bits){
        if(!running())return;
        if(bits==null)owner.traffic(true);
        owner.listener.audio(source,bits);
    }
    @Override public boolean pauseP25Decoder(){
        if(!running()||!owner.listener.pauseP25Decoder())return false;
        owner.traffic(true);
        return true;
    }
    void receive(ReflectorPeer socket)throws IOException{
        try{
            attach(socket::send);
            P25Receiver receiver=new P25Receiver(radio,this,owner.listener::elapsedTimeMs);
            stats=receiver.stream.stats;
            receiver.run(socket);
        }finally{offline();}
    }
    void run(){
        String reason="P25 connection lost";
        try{
            YsfHosts.Entry entry=YsfHosts.directory(true,this::running).get(id);
            if(!running())return;
            if(entry==null)throw new IOException("P25 reflector missing from directory");
            try(ReflectorRoute socket=ReflectorRoute.resolve(owner,entry.host,entry.port)){
                if(running())receive(socket);
            }
        }catch(Master.SetupPathLost moved){reason="Network unavailable";}
        catch(UnknownHostException e){reason="P25 reflector address unavailable";}
        catch(SocketException e){reason="P25 network unavailable";}
        catch(IOException e){
            if(e.getMessage()!=null&&e.getMessage().startsWith("P25 "))reason=e.getMessage();
        }catch(RuntimeException e){reason="P25 connection failed";}
        if(running())owner.listener.failed(reason);
    }
}
