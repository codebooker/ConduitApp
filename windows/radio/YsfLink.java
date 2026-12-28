package local.relay.voice;

import java.io.IOException;
import java.net.*;

/** One half-duplex reflector connection. Feed the same caller and audio queue as other networks. */
final class YsfLink implements YsfReceiver.Sink {
    final Master owner;
    final Ysf radio;
    final String id;
    private boolean speaking;
    // Session-only counts. A parrot may send two distinct streams in
    // quick succession. Keep both boundaries, without keeping audio or IDs.
    private int blocks,gaps;
    private final ReflectorGaps late=new ReflectorGaps(127);
    @Override public void lateVoice(Ysf.Frame f){
        if(running())late.late(owner.listener,f.sequence,f.voice,Master.now());
    }
    private String lastReport;
    volatile String reports;

    // Session lifetime and all writes are serialized by the Master monitor.
    private YsfSender sender;
    void attach(YsfSender.Output output){
        synchronized(owner){
            if(sender!=null||owner.cancelled||owner.connected)throw new IllegalStateException();
            if(!owner.listenOnly)sender=new YsfSender(radio,output);
        }
    }
    void begin()throws IOException{
        if(sender==null)throw new IOException("YSF connection unavailable");
        sender.begin();
    }
    void voice(byte[] bytes,boolean last)throws IOException{
        if(sender==null)throw new IOException("YSF connection lost");
        sender.voice(bytes);if(last)sender.finish();
    }
    void stop(){if(sender!=null)sender.cancel();}
    @Override public void opening(int millis){
        if(running()){owner.reflectorOpening(millis);owner.traffic(false);}
    }
    @Override public void activity(){if(running())owner.traffic(false);}
    @Override public long confirmationTime(long now){return owner.confirmationTime(now);}
    @Override public void heartbeat(){if(running())owner.acknowledge(Master.now());}
    @Override public void offline(){
        synchronized(owner){
            owner.connected=false;owner.lockGroup();stop();sender=null;
        }
    }
    YsfLink(Master owner,String id){
        this.owner=owner;this.id=id;
        radio=new Ysf(owner.call,"22022".equals(id));
    }
    @Override public java.util.function.BooleanSupplier radioPlaybackGuard(){
        return owner.listener.radioPlaybackGuard();
    }
    @Override public boolean running(){return !owner.cancelled;}
    @Override public void linked(){
        if(!running())return;
        owner.acknowledge(Master.now());owner.reflectorLinked();owner.listener.online();
    }
    @Override public void voice(Ysf.Frame f,int missing){
        if(!running())return;
        owner.traffic(false);owner.acknowledgeVoice(f.confirmationTime);
        if(!speaking){owner.listener.station(f.caller);speaking=true;}
        blocks++;gaps+=missing;
        late.before(owner.listener,f.sequence,missing,Master.now(),0,false,f.receivedAt);
        owner.listener.reflectorAudio(0,f.voice,missing,f.receivedAt);
        owner.reflectorOpening(0);
    }
    @Override public void end(){end(false);}
    @Override public void end(boolean marker){
        if(speaking&&running()){
            String report=(blocks*100L)+" ms received · "+gaps+" missing · "+
                (marker?"end marker":"no end marker");
            reports=lastReport==null?report:lastReport+"\n"+report;
            lastReport=report;
            owner.listener.audio(0,null);owner.traffic(true);
        }
        late.clear();
        blocks=gaps=0;
        speaking=false;
    }
    void receive(ReflectorPeer socket)throws IOException{
        try{
            attach(socket::send);
            new YsfReceiver(radio,this,owner.listener::elapsedTimeMs).run(socket);
        }finally{offline();}
    }
    void run(){
        String reason="YSF connection lost";
        try{
            YsfHosts.Entry entry=YsfHosts.directory(false,this::running).get(id);
            if(!running())return;
            if(entry==null)throw new IOException("YSF reflector missing from directory");
            try(ReflectorRoute socket=ReflectorRoute.resolve(owner,entry.host,entry.port)){
                if(running())receive(socket);
            }
        }catch(Master.SetupPathLost moved){reason="Network unavailable";}
        catch(UnknownHostException e){reason="YSF reflector address unavailable";}
        catch(SocketException e){reason="YSF network unavailable";}
        catch(IOException e){
            if(e.getMessage()!=null&&e.getMessage().startsWith("YSF "))reason=e.getMessage();
        }catch(RuntimeException e){reason="YSF connection failed";}
        if(running())owner.listener.failed(reason);
    }
}
