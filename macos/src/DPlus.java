package local.relay.voice;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/** One DPlus connection, pinned to one reflector and module until disconnect. */
final class DPlus {
    final Master m;
    final String ref,target;
    volatile boolean writable,serverReadOnly;
    private int rx=-1,seq=-1,tx=-1,frame;
    private long lastVoice,lastFrame;
    private String station="";
    private final Dprs position=new Dprs();
    private int headers,changes,accepted,discarded,gaps;
    private void stats(String cause){
        m.listener.stats((ref.startsWith("XRF")?"DExtra ":"DPlus ")+cause+" headers="+headers+" idChanges="+changes+
            " frames="+accepted+" rejected="+discarded+" seqGaps="+gaps);
    }
    private static final byte[] LINK={5,0,24,0,1},UNLINK={5,0,24,0,0},PING={3,96,0};
    DPlus(Master m,String ref,char module){
        this.m=m;this.ref=ref;target=ref+" "+module;
        if(!ref.matches("(REF|XRF)[0-9]{3}")||module<'A'||module>'Z')throw new IllegalArgumentException("Check reflector and module");
    }
    static String field(byte[] b,int p,int len){return new String(b,p,len,StandardCharsets.US_ASCII).trim();}
    static void put(byte[] b,int p,String s){
        byte[] bytes=s.getBytes(StandardCharsets.US_ASCII);System.arraycopy(bytes,0,b,p,bytes.length);
    }
    void send(byte[] b)throws IOException{
        if(m.listenOnly&&b!=LINK&&b!=UNLINK&&b!=PING&&!(b.length==28&&b[2]==4))
            throw new IOException("Listen only");
        SessionSocket socket=m.socket;
        if(socket==null)throw new IOException("DPlus disconnected");
        socket.send(b);
    }
    byte[] login(){
        byte[] b=new byte[28];b[0]=28;b[1]=(byte)192;b[2]=4;
        put(b,4,m.call);put(b,20,"HS"+ThreadLocalRandom.current().nextInt(100000,1000000));return b;
    }
    // A missing end marker must finish the call even if the peer goes quiet.
    private static final int TAIL_MS=Destination.DSTAR_IDLE_MS;
    long deadline(long control,long loss){
        long next=Math.min(control,loss);
        return rx<0?next:Math.min(next,lastVoice+TAIL_MS);
    }
    void expire(long now){if(rx>=0&&now-lastVoice>=TAIL_MS)finish("timeout");}
    private ReflectorRoute route()throws UnknownHostException{
        List<InetAddress> paths=SessionSocket.candidates(m.resolver.resolve(m.host),ReflectorRoute.preference(m,m.host,m.port));
        if(paths.isEmpty())throw new UnknownHostException();
        return new ReflectorRoute(m,paths,m.port);
    }
    void run(){
        if(ref.startsWith("XRF")){new DExtra(m,this).run();return;}
        String why="DPlus connection failed";
        try(ReflectorRoute s=route()){
            if(m.cancelled)return;
            why=serve(s,Master::now);
        }catch(UnknownHostException e){why="Reflector hostname not found";}
        catch(IOException e){why="DPlus network unavailable";}
        finally{
            boolean report=!m.cancelled;m.connected=false;m.cancelled=true;m.lockGroup();m.socket=null;
            if(report)m.listener.failed(why);
        }
    }
    String serve(ReflectorPeer s,java.util.function.LongSupplier clock)throws IOException{
        String why="DPlus connection failed";
        boolean linked=false;
        // Only LINK probes may rotate. The first reply pins the socket
        // before a station login, including retries and disconnect.
        s.send(LINK);
        long start=clock.getAsLong(),ping=start;
        int phase=0,attempts=1;
        ReflectorPeer.Expiry expiry=new ReflectorPeer.Expiry();
        byte[] login=login(),buf=new byte[1024];
        while(!m.cancelled){
            long now=clock.getAsLong();
            expire(now);
            long loss=linked?m.lastAck+16000:start+10000;
            int length=linked&&now>=loss?expiry.queued(s,buf,m.lastAck):-1;
            if(now>=loss&&length<0){
                why=linked?"Reflector timed out":phase==0?"Reflector did not respond":"DPlus login timed out";
                break;
            }
            boolean retry=!linked&&now-ping>=2500&&attempts<3;
            // A selector timeout can coincide with the first LINK response.
            // Check the old socket before a retry can rotate to another address.
            // Once pinned, check up to eight packets before repeating login.
            // A duplicate LINK must neither trigger nor postpone a login.
            if(retry)length=phase==0?s.pendingReply(buf):expiry.queued(s,buf,ping);
            if(length<0){
                if(retry){
                    if(phase==0)s.send(LINK);
                    else{
                        s.checkSetupPath();
                        if(clock.getAsLong()>=loss)continue;
                        send(login);
                    }
                    ping=now;attempts++;
                }
                if(linked&&now-ping>=3000){send(PING);ping=now;}
                long control=linked?ping+3000:attempts<3?ping+2500:loss;
                length=s.readFor(buf,deadline(control,loss)-clock.getAsLong());
            }
            if(m.cancelled)break;
            if(length<=0)continue;
            long received=m.listener.elapsedTimeMs();
            byte[] b=Arrays.copyOf(buf,length);
            if(Arrays.equals(b,UNLINK)){why="Reflector disconnected";break;}
            if(!linked&&phase==0&&Arrays.equals(b,LINK)){
                s.checkSetupPath();
                if(clock.getAsLong()>=loss)continue;
                // A lost LINK probe must not consume a pinned login retry.
                // Both phases still share the original ten-second deadline.
                phase=1;attempts=1;send(login);ping=clock.getAsLong();continue;
            }
            if(!linked&&phase==1&&b.length==8&&b[0]==8&&b[1]==(byte)192&&b[2]==4){
                String status=field(b,4,4);
                if(!status.equals("OKRW")&&!status.equals("OKRO")){why=status.equals("BUSY")?"Reflector busy":"DPlus login declined";break;}
                s.checkSetupPath();
                // A refusal remains authoritative, but a late acceptance
                // cannot bring an expired session online.
                if(clock.getAsLong()>=loss)continue;
                serverReadOnly=status.equals("OKRO");
                writable=!m.listenOnly&&status.equals("OKRW");linked=true;m.acknowledge(clock.getAsLong());m.reflectorLinked();
                m.listener.online();continue;
            }
            if(!linked)continue;
            if(Arrays.equals(b,PING)){m.acknowledge(clock.getAsLong());continue;}
            if(frameShape(b)&&(b[0]&255)==b.length&&b[1]==(byte)128&&field(b,2,4).equals("DSVT")){
                long arrival=clock.getAsLong();m.acknowledge(arrival);receive(b,arrival,received);
            }
        }
        synchronized(m){m.lockGroup();if(linked){m.endCall();send(UNLINK);}}
        return why;
    }
    private void finish(String cause){
        if(rx>=0){stats(cause);m.listener.audio(rx,null);}
        position.reset();station="";headers=changes=accepted=discarded=gaps=0;
        rx=seq=-1;m.clearOpening();
    }
    static boolean frameShape(byte[] b){
        return b.length==58&&b[6]==16||(b.length==29||b.length==32)&&b[6]==32;
    }
    void receive(byte[] b){receive(b,Master.now());}
    void receive(byte[] b,long now){receive(b,now,m.listener.elapsedTimeMs());}
    // Protocol deadlines use uptime. Audio age uses the listener clock,
    // including Android sleep and contention on the transmit monitor.
    void receive(byte[] b,long now,long received){
        if(!frameShape(b))return;
        // A read started before the idle deadline can finish after it.
        // Retire the old ID before a late frame or a reused header arrives.
        expire(now);
        int id=((b[14]&255)<<8)|(b[15]&255);
        if(b.length==58){
            if(!target.equals(field(b,20,8))&&!target.equals(field(b,28,8))){
                if(rx==id)finish("module changed");
                return;
            }
            String caller=field(b,44,8);
            // A delayed local echo or an unnamed stream cannot displace a
            // named remote caller. Keep idle echoes and gateway ID refreshes.
            if(rx>=0&&id!=rx&&!station.isEmpty()&&!station.equals(m.call)
                    &&(caller.isEmpty()||caller.equals(m.call)))return;
            synchronized(m){
                if(id==tx&&caller.equals(m.call))return;
                m.traffic(false);
            }
            // A gateway can refresh the header with a new stream ID mid-sentence.
            // Keep the audio session until end, timeout or a real change of speaker.
            if(rx>=0&&(!station.equals(caller)||(rx!=id&&now-lastVoice>650)))finish("handoff");
            if(rx<0){
                if(!caller.isEmpty())m.voiceHeader(now,TAIL_MS);
                station=caller;m.listener.station(caller);
            }
            else if(rx!=id){changes++;seq=-1;position.reset();}
            rx=id;headers++;
            lastVoice=now;return;
        }
        if(id!=rx)return;
        if(b.length==32||(b[16]&64)!=0){m.traffic(true);m.endOpening();finish("end");return;}
        int n=b[16]&31;
        if(n>20){discarded++;return;}
        int skipped=0;
        if(seq>=0){
            // A cycle has 21 slots of 20 ms. A short backward jump usually
            // means delayed audio. After a gap the same slot can be new.
            int advance=(n-seq+21)%21;
            if(advance==0)advance=21;
            if(advance>10&&now-lastFrame<(advance-5)*20L){discarded++;return;}
            skipped=advance-1;
            if(advance!=1)gaps++;
        }
        lastFrame=now;
        if(++accepted%500==0)stats("active");
        seq=n;lastVoice=now;m.traffic(false);
        m.listener.reflectorAudio(id,Arrays.copyOfRange(b,17,26),skipped,received);
        if(accepted==1)m.clearOpening();
        if(m.listener.usePositions()){
            String grid=position.accept(station,n,b);
            if(grid!=null)m.listener.grid(station,grid);
        }else position.reset();
    }
    private byte[] packet(int len){
        byte[] b=new byte[len];b[0]=(byte)len;b[1]=(byte)128;put(b,2,"DSVT");
        b[6]=(byte)(len==58?16:32);b[10]=32;b[12]=2;b[13]=1;
        b[14]=(byte)(tx>>8);b[15]=(byte)tx;b[16]=(byte)frame;return b;
    }
    void header()throws IOException{
        byte[] b=packet(58);b[16]=(byte)128;Arrays.fill(b,20,56,(byte)32);
        put(b,20,target);put(b,28,m.call);b[35]=(byte)target.charAt(7);put(b,36,"CQCQCQ");put(b,44,m.call);put(b,52,"RLY ");
        int crc=0xffff;
        for(int i=17;i<56;i++){
            crc^=b[i]&255;
            for(int j=0;j<8;j++)crc=(crc>>>1)^((crc&1)==0?0:0x8408);
        }
        b[56]=(byte)~crc;b[57]=(byte)(~crc>>8);send(b);
    }
    void begin()throws IOException{
        if(!writable)throw new IOException("Receive only");
        tx=ThreadLocalRandom.current().nextInt(1,65536);frame=0;header();
    }
    void voice(byte[] data)throws IOException{
        byte[] b=packet(29);System.arraycopy(data,0,b,17,9);
        if(frame==0){b[26]=0x55;b[27]=0x2d;b[28]=0x16;}
        else{b[26]=0x16;b[27]=0x29;b[28]=(byte)0xf5;}
        send(b);frame=(frame+1)%21;
        if(frame==0)header();
    }
    void end()throws IOException{
        byte[] b=packet(32);b[16]|=64;Arrays.fill(b,26,30,(byte)0x55);b[30]=(byte)0xc8;b[31]=0x7a;tx=-1;send(b);
    }
}
