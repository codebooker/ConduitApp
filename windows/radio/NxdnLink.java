package local.relay.voice;

import java.io.IOException;
import java.net.*;

/** A single reflector session. Voice writes run only under the Master's PTT lock. */
final class NxdnLink {
    final Master owner;
    final Nxdn radio;
    private ReflectorPeer peer;
    private static final int IDLE_MS=1000;
    private int source,phase,openingSource;
    private boolean keyed;
    private long last;
    private byte[] prior;
    private int lastPhase=-1,steady;
    // A two-bit SACCH cycle cannot count arbitrary losses. Infer just
    // one slot after three consecutive valid headers on a steady path.
    // Arrival jitter or a phase jump alone is insufficient.
    private int gap(byte[] b,long elapsed){
        int next=Nxdn.controlPhase(b);
        boolean same=prior!=null&&next>=0&&lastPhase>=0&&((b[11]^prior[11])&63)==0;
        int advance=(next-lastPhase)&3;
        boolean missing=same&&steady>=2&&advance==2&&elapsed>=135&&elapsed<=195;
        steady=same&&advance==1&&elapsed>=45&&elapsed<=115?Math.min(2,steady+1):0;
        lastPhase=next;
        return missing?1:0;
    }
    NxdnLink(Master owner){
        this.owner=owner;
        radio=new Nxdn(owner.call,owner.id,Destination.nxdnId(owner.tg));
    }
    void begin()throws IOException{
        if(peer==null||owner.listenOnly||radio.id==0||keyed)throw new IOException("NXDN unavailable");
        peer.send(radio.packet(false,0,null));phase=0;keyed=true;
    }
    void voice(byte[] data)throws IOException{
        if(!keyed||peer==null)throw new IOException("NXDN connection lost");
        peer.send(radio.packet(false,phase++,data));
    }
    // Called under the owner's PTT lock. Another station has the group,
    // so a later microphone cleanup must not put our end marker on the wire.
    void relinquish(){keyed=false;}
    void stop()throws IOException{
        if(!keyed)return;
        keyed=false;
        if(peer!=null)peer.send(radio.packet(true,0,null));
    }
    private void end(){
        if(source!=0){owner.listener.audio(source,null);owner.traffic(true);}
        openingSource=0;owner.clearOpening();
        source=0;prior=null;lastPhase=-1;steady=0;
    }
    // Return the validated SACCH phase only for delivered voice.
    int accept(byte[] b,int n,long time){
        if(!radio.accepts(b,n,false))return -1;
        int from=Nxdn.number(b,5),type=b[10]&0xfd;
        if(type==0x81){
            if(b[9]==9&&(from==source||from==openingSource)&&b[15]==8){
                // A validated end for a header-only call has no audio to
                // finish, but Home still needs the normal turnaround.
                if(source==0)owner.traffic(true);
                owner.endOpening();end();
            }
            if(b[9]==5&&b[15]==1){
                // A header can be the only packet we get. After a full idle
                // interval, allow the same station a new handoff window.
                // Duplicates update the last arrival, never the window.
                if(from!=openingSource||time-last>=IDLE_MS){
                    end();openingSource=from;owner.voiceHeader(time,IDLE_MS);
                }
                last=time;
                owner.traffic(false);
            }
            return -1;
        }
        if(type!=0xac||b[9]!=1)return -1;
        if(source!=0&&source!=from)end();
        if(prior!=null&&time-last<60&&matchesPrior(b))return -1;
        owner.traffic(false);
        int skipped=gap(b,time-last);
        source=from;last=time;
        if(prior==null)prior=new byte[43];
        System.arraycopy(b,0,prior,0,prior.length);
        owner.listener.reflectorAudio(from,Nxdn.words(b),skipped,time);
        if(openingSource!=0){openingSource=0;owner.clearOpening();}
        return lastPhase;
    }
    private boolean matchesPrior(byte[] packet){
        for(int i=0;i<prior.length;i++)if(prior[i]!=packet[i])return false;
        return true;
    }
    void receive(ReflectorPeer socket)throws IOException{receive(socket,owner.listener::elapsedTimeMs);}
    void receive(ReflectorPeer socket,java.util.function.LongSupplier clock)throws IOException{
        byte[] in=new byte[44];
        long seen=clock.getAsLong(),poll=seen;
        boolean linked=false;
        ReflectorPeer.Expiry expiry=new ReflectorPeer.Expiry();
        try{
            while(!owner.cancelled){
                long now=clock.getAsLong();
                if(source!=0&&now-last>=IDLE_MS)end();
                long deadline=seen+(linked?30000:9000);
                int n;
                boolean draining=linked&&now-seen>=30000;
                if(draining){
                    n=expiry.next(socket,in,seen,"NXDN connection timed out");
                    if(n==0)continue;
                }else{
                    if(!linked&&now-seen>=9000)throw new IOException("NXDN reflector did not respond");
                    n=!linked&&now>=poll&&poll!=seen?socket.pendingReply(in):-1;
                }
                if(n<=0){
                    if(now>=poll){socket.sendPoll(radio.poll());poll=now+(linked?5000:3000);}
                    long wake=Math.min(deadline,poll);
                    if(source!=0)wake=Math.min(wake,last+IDLE_MS);
                    n=socket.readUntil(in,wake,clock);
                }
                if(n<=0||owner.cancelled)continue;
                now=clock.getAsLong();
                if(!linked&&now-seen>=9000)throw new IOException("NXDN reflector did not respond");
                if(radio.accepts(in,n,true)){
                    if(!linked){
                        socket.checkSetupPath();
                        now=clock.getAsLong();
                        if(now-seen>=9000)throw new IOException("NXDN reflector did not respond");
                    }
                    seen=now;owner.acknowledge(Master.now());
                    if(!linked){
                        synchronized(owner){
                            if(owner.cancelled)break;
                            peer=socket;linked=true;owner.reflectorLinked();
                            poll=now+5000;
                        }
                        owner.listener.online();
                    }
                }else if(linked){
                    int slot=accept(in,n,now);
                    // A poll reply can be queued behind speech at wake. Count
                    // each of the four valid phases once, even across wraps.
                    // Only a matching poll can renew the 30-second deadline.
                    if(draining&&slot>=0)expiry.creditSlot(slot);
                }
            }
        }finally{
            synchronized(owner){
                owner.connected=false;owner.lockGroup();
                try{stop();}catch(IOException ignored){}
                peer=null;
            }
            end();
            if(linked)try{socket.send(radio.unlink());}catch(IOException ignored){}
        }
    }
    void run(){
        String reason="NXDN connection lost";
        try{
            YsfHosts.Entry entry=YsfHosts.nxdn(()->!owner.cancelled).get(Integer.toString(radio.group));
            if(owner.cancelled)return;
            if(entry==null)throw new IOException("NXDN reflector missing from directory");
            try(ReflectorRoute socket=ReflectorRoute.resolve(owner,entry.host,entry.port)){
                if(!owner.cancelled)receive(socket);
            }
        }catch(Master.SetupPathLost moved){reason="Network unavailable";}
        catch(UnknownHostException e){reason="NXDN reflector address unavailable";}
        catch(SocketException e){reason="NXDN network unavailable";}
        catch(IOException e){if(e.getMessage()!=null&&e.getMessage().startsWith("NXDN "))reason=e.getMessage();}
        catch(RuntimeException e){reason="NXDN connection failed";}
        if(!owner.cancelled)owner.listener.failed(reason);
    }
}
