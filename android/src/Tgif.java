package local.relay.voice;

import java.net.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Homebrew simplex endpoint. Changing a favorite never sends a voice packet. */
final class Tgif {
    static final String HOST="tgif.network";
    static final int PORT=62031;
    final Master m;
    final int endpoint;
    static boolean echoGroup(int n){
        return n==Destination.Network.TGIF_NET.group(9990)||n==Destination.Network.TGIF_NET.group(31000)
            ||n==Destination.Network.SYSTEM_X.group(9990);
    }
    private String network(){return Destination.network(m.tg).label;}
    private int source,slot,stream;
    static final int IDLE_MS=751;
    private long voiceAt;
    // Several calls can end during a quick round trip through favorites.
    // Bounded and session-local, with no caller information persisted.
    private static final class Ended {
        final int source,slot,stream,group;
        final long until;
        Ended(int from,int ts,int sid,int tg,long now){
            source=from;slot=ts;stream=sid;group=tg;until=now+1200;
        }
    }
    private final ArrayDeque<Ended> ended=new ArrayDeque<>();
    private boolean late(int from,int ts,int sid,int tg,long now){
        while(!ended.isEmpty()&&ended.peekFirst().until<=now)ended.removeFirst();
        for(Ended call:ended){
            if(from==call.source&&ts==call.slot&&sid==call.stream&&tg==call.group)return true;
        }
        return false;
    }
    // Access the sender only under the session lock. Use the endpoint ID in
    // the outer packet and the seven-digit station ID in voice link control.
    private HomebrewSender sender;
    void linked(HomebrewSender.Output output){
        linked(output,Master.now(),m.listener.elapsedTimeMs());
    }
    private void linked(HomebrewSender.Output output,long ack,long receipt){
        synchronized(m){
            if(m.cancelled||m.connected)return;
            if(!m.listenOnly)sender=new HomebrewSender(m.id,endpoint,2,output);
            m.acknowledge(ack,receipt);m.connected=true;
        }
        m.listener.online();
    }
    void offline(){
        synchronized(m){m.connected=false;m.lockGroup();stop();sender=null;}
    }
    void begin()throws IOException{
        if(sender==null||!Destination.homebrew(m.tg))throw new IOException(network()+" unavailable");
        sender.begin(Destination.number(m.tg));
    }
    void voice(byte[] bytes,boolean last)throws IOException{
        if(sender==null)throw new IOException(network()+" disconnected");
        sender.voice(bytes,last);
    }
    void stop(){if(sender!=null)sender.cancel();}
    private int group;
    Tgif(Master master,int endpoint){m=master;this.endpoint=endpoint;}
    static byte[] bytes(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private byte[] config(){
        // Simplex software endpoint, no RF hardware or published position.
        return bytes(String.format(Locale.ROOT,"%-8s%09d%09d%02d%02d%08.4f%09.4f%03d%-20s%-19s4%-124s%-40s%-40s",
            m.call,0,0,0,1,0.,0.,0,"Internet",m.listenOnly?"Receive only":"Relay voice","","Relay Android","Relay"));
    }
    void identify(SessionSocket s)throws IOException{send(s,"RPTL",new byte[0]);}
    private void send(SessionSocket s,String tag,byte[] data)throws IOException{
        byte[] b=ByteBuffer.allocate(tag.length()+4+data.length).put(bytes(tag)).putInt(endpoint).put(data).array();
        try{s.send(b);}finally{Arrays.fill(b,(byte)0);}
    }
    private final DmrOrder bursts=new DmrOrder(255,this::emit);
    private boolean heard;
    private void emit(byte[] frames,long now){
        if(frames==null){m.endOpening();finish(now);return;}
        boolean first=!heard;
        int skipped=first?0:bursts.skipped;
        heard=true;
        if(!m.cancelled)bursts.deliver(m.listener,source,frames,skipped,now);
        if(first)m.clearOpening();
    }
    private void finish(long now){
        if(source!=0){
            if(ended.size()>=32)ended.removeFirst();
            ended.addLast(new Ended(source,slot,stream,group,now));
            m.traffic(true);
            if(heard&&!m.cancelled)m.listener.audio(source,null);
        }
        source=0;heard=false;bursts.clear();m.clearOpening();
    }
    // A late header or lost terminator can put the first speech of the
    // reply inside the previous call. Retain only one distinct stream.
    private static final class Reply {
        final int from,sid,ts,tg;
        long until;
        final byte[][] packets=new byte[4][];
        final BooleanSupplier[] guards=new BooleanSupplier[4];
        final long[] arrivals=new long[4];
        Reply(int from,int sid,int ts,int tg,long now,int seq){
            this.from=from;this.sid=sid;this.ts=ts;this.tg=tg;
            until=now+Master.BURST_WAIT+(seq==1?60:0);
        }
        boolean matches(int id,int stream,int slot,int group){
            return from==id&&sid==stream&&ts==slot&&tg==group;
        }
        boolean openingVoice(){
            return packets[0]!=null||packets[1]!=null&&(packets[1][15]&63)!=34;
        }
        boolean ready(){
            return packets[0]!=null&&packets[1]!=null||
                openingVoice()&&packets[2]!=null&&(packets[2][15]&63)==2&&packets[3]!=null;
        }
        boolean confirmed(){
            // After the old stream ends, a later burst can corroborate a
            // missing first or second packet. A lone end is never speech.
            return ready()||(packets[2]!=null||packets[3]!=null)&&
                openingVoice();
        }
    }
    private Reply reply;
    private void collect(byte[] b,int from,int sid,int ts,int to,int seq,int type,long now,BooleanSupplier guard){
        if(seq<1||seq>4||sid==0||seq==1&&type!=16||
                seq>1&&type!=seq-1&&type!=34)return;
        if(reply==null){
            if(seq>2)return;
            reply=new Reply(from,sid,ts,to,now,seq);
        }
        if(!reply.matches(from,sid,ts,to)||reply.packets[seq-1]!=null)return;
        // Only a distinct third voice burst can buy one more burst interval.
        if(seq==3&&type==2&&reply.openingVoice()&&!reply.ready())
            reply.until=Math.max(reply.until,Math.min(reply.until+60,now+Master.BURST_WAIT));
        reply.packets[seq-1]=Arrays.copyOf(b,55);
        reply.guards[seq-1]=guard;
        reply.arrivals[seq-1]=now;
        checkReply(now);
    }
    private boolean canTakeOver(){return reply!=null&&reply.ready()&&!bursts.ending();}
    private void checkReply(long now){
        if(reply==null)return;
        if(!reply.ready()&&now>=reply.until){reply=null;return;}
        if(source==0?reply.confirmed():canTakeOver()&&now-voiceAt>=120)switchToReply(now);
    }
    private void switchToReply(long now){
        Reply next=reply;
        reply=null;
        if(m.cancelled||next.tg!=Destination.number(m.tg))return;
        bursts.flush(now);finish(now);
        // Seed the sequence before replay so burst 2 cannot displace a
        // reordered burst 1. The normal gap timer still bounds the wait.
        source=next.from;slot=next.ts;stream=next.sid;group=next.tg;
        voiceAt=now;bursts.start(0);
        replay(next,now);
    }
    private void replay(Reply next,long now){
        for(int i=0;i<next.packets.length;i++)
            if(next.packets[i]!=null)parse(next.packets[i],now,null,next.guards[i],next.arrivals[i]);
    }
    void advance(long now){
        // The next speaker can straddle the old stream's idle deadline.
        // Keep an unconfirmed burst only until its own fixed deadline.
        if(source!=0&&now-voiceAt>=IDLE_MS){
            if(reply!=null&&reply.ready())reply=null;
            finish(now);
        }else bursts.expire(now);
        checkReply(now);
    }
    void parse(byte[] b){parse(b,m.listener.elapsedTimeMs());}
    void parse(byte[] b,long now){parse(b,now,null);}
    private void parse(byte[] b,long now,Master.DmrDial queued){
        parse(b,now,queued,m.listener.radioPlaybackGuard(),now);
    }
    private void parse(byte[] b,long now,Master.DmrDial queued,BooleanSupplier guard,long received){
        if(m.cancelled||b.length<55)return;
        ByteBuffer buf=ByteBuffer.wrap(b);
        int f=b[15]&255,from=buf.getInt(4)&0xffffff,to=buf.getInt(7)&0xffffff;
        int sid=buf.getInt(16),ts=f>>7,seq=b[4]&255,type=f&63;
        boolean wanted=from!=0&&(from!=m.id||m.listenOnly||echoGroup(m.tg)&&!m.transmitting())&&
            to==Destination.number(m.tg)&&(f&64)==0;
        boolean repair=wanted&&source==from&&slot==ts&&stream==sid&&group==to&&
            (type<=5||type==16)&&now-voiceAt<IDLE_MS&&bursts.fillsDue(seq,now);
        if(!repair)advance(now);
        if(!wanted)return;
        if(queued!=null&&(type<=5||type==16))queued.queuedVoice(seq);
        boolean same=source==from&&stream==sid&&slot==ts;
        if(!same&&late(from,ts,sid,to,now))return;
        if(type==33){
            // A fresh voice header on the same slot can replace a stream
            // whose terminator was lost. An unrelated burst cannot.
            if(same)return;
            if(source!=0){
                if(slot!=ts||stream==sid)return;
                bursts.flush(now);finish(now);
            }
            Reply early=reply;
            reply=null;
            source=from;slot=ts;stream=sid;group=to;voiceAt=now;bursts.start(seq);
            m.voiceHeader(now,IDLE_MS);m.traffic(false);
            if(seq==0&&early!=null&&early.matches(from,sid,ts,to))
                replay(early,now);
            return;
        }
        if(source!=0&&!same){
            if(slot==ts&&stream!=sid)collect(b,from,sid,ts,to,seq,type,now,guard);
            return;
        }
        if(source==0&&reply!=null){
            if(reply.matches(from,sid,ts,to)&&seq<=4){
                collect(b,from,sid,ts,to,seq,type,now,guard);
                return;
            }
            reply=null;
        }
        int distance=bursts.distance(seq);
        if(same&&distance>127){
            if(distance>=253&&heard&&group==to&&(type<=5||type==16))
                bursts.late(m.listener,seq,unpackVoice(b),now);
            return;
        }
        if(type==34){
            if(same&&!bursts.ending()){
                if(distance==0){m.endOpening();finish(now);}
                else bursts.offer(seq,null,now);
            }
            return;
        }
        if(type>5&&type!=16)return;
        // A lost header can leave burst B ahead of voice sync. Seed
        // the normal reorder queue only for a distinct numbered stream.
        if(!same&&seq==2&&type==1&&sid!=0)bursts.start(0);
        else if(!same||distance==0&&!heard&&!bursts.pending())bursts.start((seq-1)&255);
        if(!bursts.acceptsVoice(seq))return;
        // Both a new stream and a confirmed reply can start with burst B.
        // Keep the route for one burst beyond the reorder deadline so the
        // worker can publish speech before a simultaneous handoff runs.
        if(!heard&&!bursts.pending()&&bursts.distance(seq)==2)
            m.voiceHeader(now,Master.BURST_WAIT+60);
        // With an end already queued, this burst only fills a hole in
        // the old call. It cannot be evidence that the caller resumed.
        if(!bursts.ending())reply=null;
        m.traffic(false);
        group=to;source=from;stream=sid;slot=ts;voiceAt=now;
        bursts.offer(seq,unpackVoice(b),now,guard,received);
        if(source==0)checkReply(now);
    }
    private static byte[] unpackVoice(byte[] b){
        byte[] frames=new byte[27];
        System.arraycopy(b,20,frames,0,13);
        frames[13]=(byte)((b[33]&240)|(b[39]&15));
        System.arraycopy(b,40,frames,14,13);
        return frames;
    }
    static String status(int target){
        return Destination.network(target).label+" connected • Local filter "+Destination.number(target);
    }
    static boolean refused(String tag){
        return tag.startsWith("MSTNAK")||tag.startsWith("RPTNAK")||tag.startsWith("MSTCL");
    }
    void run(Master.DmrDial dial){
        String why=network()+" unavailable";
        int phase=0;
        byte[] empty=new byte[0];
        byte[] b=new byte[1024];
        try{
            SessionSocket s=dial.open(b);
            long ack=dial.started,nextProbe=Long.MAX_VALUE;
            boolean confirming=false;
            try{
                while(!m.cancelled){
                    long now=dial.time();
                    long expiry=phase<3?dial.loginDeadline(ack,now):ack+16000;
                    boolean expired=now>=expiry;
                    if(phase==0&&!expired&&now>=dial.identifyAgain){
                        s=dial.retryIdentification(b);
                        continue;
                    }
                    boolean probe=phase>=2&&(now>=nextProbe||dial.staleProbe());
                    boolean queued=expired&&phase<3?dial.expiredLoginReply(b):
                        (expired||probe)&&dial.queuedSession(b);
                    if(expired&&!queued){
                        if(dial.lateLogin){why=network()+" login reply expired • tap Connect";break;}
                        // A silent identification sent no proof. Once challenged, keep
                        // login timeouts terminal even if the master never sends a NAK.
                        why=network()+(phase==0?" did not answer":phase==3?" stopped responding":" login timed out");
                        break;
                    }
                    if(probe&&!queued){
                        if(phase==2){
                            dial.checkLoginPath(ack);
                            if(dial.loginExpired(ack))continue;
                        }
                        dial.beginProbe();
                        send(s,"RPTPING",empty);
                        confirming=phase==2;
                        nextProbe=now+5000;
                    }
                    if(phase==3){
                        long mediaNow=m.listener.elapsedTimeMs();
                        if(m.filterChanged()){reply=null;finish(mediaNow);m.listener.online();}
                        else advance(mediaNow);
                    }
                    long wake=expiry;
                    if(phase==0)wake=Math.min(wake,dial.identifyAgain);
                    if(phase>=2)wake=Math.min(wake,nextProbe);
                    long burstDue=bursts.due();
                    long due=burstDue;
                    if(source!=0)due=Math.min(due,voiceAt+IDLE_MS);
                    if(canTakeOver())due=Math.min(due,voiceAt+120);
                    wake=Math.min(wake,dial.mediaWake(due));
                    int n=dial.receiveMedia(b,wake,burstDue);
                    if(m.cancelled)break;
                    if(n<=0)continue;
                    String tag=new String(b,0,Math.min(7,n),StandardCharsets.US_ASCII);
                    if(refused(tag)){
                        why=phase==3?network()+" closed the session":network()+" declined login • verify ID, suffix and "+network()+" key before retrying";break;
                    }
                    if(phase<3&&n==10&&tag.startsWith("RPTACK")){
                        if(phase==0||phase==1&&ByteBuffer.wrap(b).getInt(6)==endpoint)dial.checkLoginPath(ack);
                        if(dial.loginExpired(ack)){dial.lateLogin=true;continue;}
                        if(phase==0){
                            MessageDigest hash=MessageDigest.getInstance("SHA-256");
                            hash.update(b,6,4);byte[] proof=hash.digest(m.key);Arrays.fill(m.key,(byte)0);
                            try{send(s,"RPTK",proof);}finally{Arrays.fill(proof,(byte)0);}
                        }else if(ByteBuffer.wrap(b).getInt(6)!=endpoint)continue;
                        else if(phase==1)send(s,"RPTC",config());
                        else{
                            // Proof and config ACKs are indistinguishable. An
                            // ACK can expedite the first probe, never unlock
                            // PTT, extend login or trigger repeated probes.
                            if(!confirming)nextProbe=dial.time();
                            continue;
                        }
                        ack=dial.beginLoginPhase();
                        if(++phase==2)nextProbe=ack+5000;
                    }else if(phase>=2&&n==11&&tag.equals("MSTPONG")&&ByteBuffer.wrap(b).getInt(7)==endpoint&&dial.takePong()){
                        long received=dial.time();
                        if(phase==2){
                            dial.checkLoginPath(ack);
                            if(dial.loginExpired(ack)){dial.lateLogin=true;continue;}
                            phase=3;
                            nextProbe=received+5000;
                            dial.confirmed();
                            linked(s::send,received,dial.loginReceipt());
                        }else m.acknowledge(received,dial.pongReceipt());
                        ack=received;
                    }else if(phase==3&&n==55&&tag.startsWith("DMRD"))
                        parse(b,queued?m.listener.elapsedTimeMs():dial.receipt,queued?dial:null);
                }
            }finally{
                offline();
                if(phase==3)try{send(s,"RPTCL",empty);}catch(Exception ignored){}
            }
        }catch(Master.SetupPathLost moved){why="Network unavailable";}
        catch(Exception error){
            why=phase==3&&error instanceof IOException?network()+" connection lost":
                "Could not reach "+network()+" • check internet and UDP "+m.port;
        }
        finally{
            if(m.socket!=null)m.socket.close();
            boolean report=!m.cancelled;m.cancelled=true;m.connected=false;m.socket=null;Arrays.fill(m.key,(byte)0);
            if(report)m.listener.failed(why);
        }
    }
}
