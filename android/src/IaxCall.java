package local.relay.voice;

import java.io.IOException;
import java.security.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static local.relay.voice.IaxFrame.*;

/** One connected UDP peer, one outbound IAX2 call. Caller serializes signaling and media. */
final class IaxCall implements AutoCloseable {
    interface Sink extends ReflectorOrder.Playback {
        void send(byte[] frame)throws IOException;
        void answered(IaxCodec codec);
        void receive(short[] pcm);
        default void conceal(short[] pcm){receive(pcm);}
        default void receiveAt(short[] pcm,boolean gap,long arrived){
            if(gap)conceal(pcm);else receive(pcm);
        }
        void carrier(boolean active);
    }
    enum State {IDLE,DIALING,AUTHENTICATING,ACCEPTED,ANSWERED,CLOSED}
    // Only automatic replacements of this same call share the final
    // disposition. Never retain a previous call, credential or raw message.
    private AtomicReference<String> disposition=new AtomicReference<>();
    void inheritEnd(IaxCall previous){disposition=previous.disposition;}
    String endReason(){return disposition.get();}
    // A portal or registry reply can arrive after a replacement has
    // inherited this call. Only share explicit, fixed local refusal labels.
    void accessDenied(String reason){
        if("AllStarLink registration declined • check node password".equals(reason)||
           "AllStarLink registration refused".equals(reason)||
           "AllStarLink declined login • check account".equals(reason))
            disposition.compareAndSet(null,reason);
    }
    private IOException ended(String reason){
        disposition.compareAndSet(null,reason);
        return failed(reason);
    }
    final int local;
    final String call,user,extension,context;
    private final byte[] secret;
    private byte[] publicName;
    private String publicNumber,registered;
    void registered(String number){
        if(state!=State.IDLE||!user.equals("radio")||!number.matches("[1-9][0-9]{3,6}")||number.equals(extension))
            throw new IllegalArgumentException("Check local and destination node numbers");
        registered=number;
    }
    void appAuth(String node,byte[] token)throws IOException{
        if(state!=State.IDLE||publicName!=null||!node.matches("[1-9][0-9]{3,6}")||
            !call.matches("[A-Z0-9]+")||!AslRoute.validToken(token)||!user.equals("allstar-public"))
            throw new IOException("Invalid AllStarLink identity");
        publicNumber=node;
        byte[] suffix=("/"+call).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        publicName=Arrays.copyOf(token,token.length+suffix.length);
        System.arraycopy(suffix,0,publicName,token.length,suffix.length);
    }
    private void forgetName(){
        if(publicName!=null){Arrays.fill(publicName,(byte)0);publicName=null;}
    }
    private final Sink sink;
    private final boolean listenOnly;
    private static final long CONTROL_WINDOW_MS=15000,CONTROL_TIMEOUT_MS=30000;
    private static final class Pending {
        final long sentAt;
        final boolean pong;
        final byte[] wire;
        long due;
        int retries;
        boolean requested;
        Pending(byte[] wire,long now,boolean pong){
            this.wire=wire;sentAt=now;due=now+500;this.pong=pong;
        }
    }
    private final LinkedHashMap<Integer,Pending> pending=new LinkedHashMap<>();
    private int remote,out,in;
    private long requestAgain=Long.MIN_VALUE;
    private long announceAt=-1,admissionFloor=-1;
    // AppAuth deliberately withholds the greeting until rejection is ruled
    // out. Only time beyond that gate counts as a delayed opening.
    long openingEligibleAt(long received){return Math.max(received,admissionFloor);}
    private long started,lastSeen,confirmedAt,nextPing,lastVoice=-1,txTime=-1;
    // Batched speech may run ahead of the local clock. Keep the next
    // KEY or handoff HANGUP strictly after the preceding UNKEY.
    private long afterRelease;
    // Retry and disconnect timers measure progress when the ACK arrives.
    // PTT uses the original send time because an ACK may have queued
    // across suspend. ANSWER establishes the initial permit.
    private long acknowledgedSend;
    long acknowledgedSend(){return acknowledgedSend;}
    private boolean tokenSent,remoteKey,muted,keyed,closingBurst;
    private boolean repeated,voiceDriven,iaxKeySeen,explicitCarrier;
    private long repeatAt;
    private void negotiation(byte[] data,long now)throws IOException{
        if(data.length<6||data.length>32)return;
        int n=data.length;
        if(data[n-1]==0)n--;
        String text=new String(data,0,n,java.nio.charset.StandardCharsets.US_ASCII);
        String reply;
        switch(text){
            case "!IAXKEY!":
                if(iaxKeySeen)return;
                iaxKeySeen=true;reply="!IAXKEY! 1 1 0 0";break;
            case "!NEWKEY1!":
                if(voiceDriven||repeated||keyed)return;
                voiceDriven=true;reply=text;break;
            case "!NEWKEY!":
                if(voiceDriven||repeated||keyed)return;
                repeated=true;reply=text;break;
            default:return;
        }
        reliable(TEXT,0,now-started,(reply+"\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII),now);
    }
    private IaxCodec codec,receiveCodec;
    private GsmVoice gsm;
    private GsmVoice gsm(){
        if(gsm==null)gsm=new GsmVoice();
        return gsm;
    }
    private State state=State.IDLE;
    State state(){return state;}
    IaxCall(int local,String call,String user,String extension,String context,byte[] password,boolean listenOnly,Sink sink){
        if(local<1||local>32767||!call.matches("[A-Z0-9/]{3,15}")||!user.matches("[a-zA-Z0-9_.@-]{1,80}")||
            !extension.matches("[a-zA-Z0-9_.-]{1,64}")||!context.matches("[a-zA-Z0-9_.-]{0,64}")||
            password.length==0&&!user.equals("radio")||password.length>255)throw new IllegalArgumentException("Check IAX station details");
        this.local=local;this.call=call;this.user=user;this.extension=extension;this.context=context;
        this.listenOnly=listenOnly;this.sink=sink;secret=password.clone();
    }
    void start(long now)throws IOException{
        if(state!=State.IDLE)throw new IllegalStateException();
        String reason=endReason();
        if(reason!=null)throw failed(reason);
        started=lastSeen=confirmedAt=now;state=State.DIALING;
        dial(EMPTY,now);
    }
    private void dial(byte[] token,long now)throws IOException{
        Elements e=new Elements().number(11,2,2).text(1,extension).text(45,"DEC").text(2,registered!=null?registered:publicNumber==null?"0":publicNumber)
            .put(4,publicName==null?(registered!=null?call:"0"+call).getBytes(java.nio.charset.StandardCharsets.US_ASCII):publicName)
            .number(38,0,1).number(39,0,1).number(40,0,2).text(6,user);
        if(!context.isEmpty())e.text(5,context);
        e.number(9,4,4).number(8,14,4).put(54,token);
        reliable(IAX,NEW,now-started,e.bytes(),now);
    }
    private void reliable(int type,int code,long ts,byte[] data,long now)throws IOException{
        if(pending.size()>=32)throw localFailure("IAX peer not acknowledging frames",now);
        byte[] bytes=full(local,remote,ts,out,in,type,code,data);
        pending.put(out,new Pending(bytes,now,type==IAX&&code==PONG));out=(out+1)&255;
        sink.send(bytes);
    }
    // Only a cumulative ACK that moves the window proves fresh progress.
    private boolean acknowledge(int next,long now){
        if(pending.isEmpty())return false;
        Iterator<Integer> it=pending.keySet().iterator();
        int count=(next-it.next())&255;
        if(count==0||count>pending.size())return false;
        // A retry carries the same sequence. Measure from the original
        // send of the newest frame covered by this cumulative ACK.
        Pending newest=pending.get((next-1)&255);
        long sentAt=newest.sentAt;
        it=pending.keySet().iterator();
        while(count-->0){
            Pending packet=pending.get(it.next());
            if(publicNumber!=null)Arrays.fill(packet.wire,(byte)0);
            it.remove();
        }
        // Retire delayed ACKs, but never let a packet older than the
        // Android PTT permit renew it after a suspend. Probe again now.
        if(state==State.ANSWERED&&now-sentAt>Master.CONFIRMATION_MS){
            nextPing=Math.min(nextPing,now);
            return false;
        }
        if(state==State.ANSWERED){
            acknowledgedSend=Math.max(acknowledgedSend,sentAt);
            // A timer can defer the next ping while the old one is still
            // outstanding. Do not leave a second full interval after its ACK.
            nextPing=Math.min(nextPing,acknowledgedSend+10000);
        }
        // A promptly acknowledged PONG already checked both directions.
        // Count from send time so a delayed reply cannot extend the interval.
        if(state==State.ANSWERED&&!keyed&&!remoteKey&&pending.isEmpty()&&
            newest.pong&&!newest.requested&&newest.retries==0&&now<newest.due&&now<nextPing)
            nextPing=sentAt+10000;
        return true;
    }
    private void resend(Pending p,long now)throws IOException{
        if(p.retries>=4){
            // Let an ongoing reply finish without sending more retries or
            // postponing the absolute no-progress deadline.
            if(p==pingFrame&&now<speechUntil){
                p.requested=true;
                p.due=Math.min(speechUntil,confirmedAt+CONTROL_TIMEOUT_MS);
                return;
            }
            throw localFailure("IAX acknowledgment timed out",now);
        }
        p.due=now+Math.min(4000,500L<<++p.retries);
        p.requested=false;
        repeat(p);
        if(p==pingFrame){
            lastPingSend=now;
            // A retry may fall after the idle check. Count the first such
            // send only if no fresh status arrived in between. Later retries
            // must not move the probe time past a real response.
            if(lastSeen==seenAtCarrierCheck)pingAt=now;
            seenAtCarrierCheck=Long.MIN_VALUE;
        }
    }
    private void repeat(Pending p)throws IOException{
        byte[] copy=p.wire.clone();copy[2]|=(byte)128;copy[9]=(byte)in;
        sink.send(copy);
    }
    private void auth(IaxFrame f,long now)throws IOException{
        if(registered!=null)throw localFailure("AllStarLink node requires another access method",now);
        if(state!=State.DIALING)throw localFailure("Unexpected IAX authentication",now);
        byte[] nonce;
        int modes;
        try{nonce=f.field(15);modes=f.number(14,2);}
        catch(IOException invalid){throw localFailure(invalid,now);}
        if((modes&2)==0||nonce==null||nonce.length==0)
            throw localFailure("Node must support IAX MD5 challenge authentication",now);
        try{
            MessageDigest md=MessageDigest.getInstance("MD5");
            md.update(nonce);
            byte[] hash=md.digest(secret),hex=new byte[32];
            for(int j=0;j<hash.length;j++){
                hex[2*j]=(byte)Character.forDigit((hash[j]&255)>>>4,16);
                hex[2*j+1]=(byte)Character.forDigit(hash[j]&15,16);
            }
            state=State.AUTHENTICATING;
            reliable(IAX,AUTHREP,now-started,new Elements().put(16,hex).bytes(),now);
            Arrays.fill(hash,(byte)0);Arrays.fill(hex,(byte)0);
        }catch(NoSuchAlgorithmException e){throw localFailure("IAX authentication unavailable",now);}
        finally{Arrays.fill(secret,(byte)0);}
    }
    // Report only a new liveness sample. An ignored packet must not make
    // the session owner extend its transmit deadline from an earlier reply.
    // Let the reader finish its bounded batch before tick owns the timeout.
    // Late audio and ACKs cannot renew the call or mask a queued hangup.
    boolean acceptQueued(IaxFrame f,long now)throws IOException{
        if(state==State.ANSWERED&&now-confirmedAt>=CONTROL_TIMEOUT_MS&&!confirmsEnd(f))return false;
        return accept(f,now);
    }
    boolean accept(IaxFrame f,long now)throws IOException{
        playoutTime=now;
        boolean answered=state==State.ANSWERED;
        long previous=confirmedAt,previousSend=acknowledgedSend;
        if(f!=null&&(f.mini||f.type==VOICE))f.playbackGuard=sink.radioPlaybackGuard();
        try{process(f,now);}
        catch(IaxPeer.SetupFailure|IaxPeer.TransportFailure lost){
            // Keep the sequence and call numbers until the worker checks for
            // a queued remote end. It blocks PTT and closes in finally.
            throw lost;
        }catch(IOException error){close();throw error;}
        return state==State.ANSWERED&&(!answered||confirmedAt!=previous||acknowledgedSend!=previousSend);
    }
    // Ask immediately on the first observation of a gap. Limit duplicates
    // while the same full frame is in flight, even if mini frames keep coming.
    private void requestMissing(long now)throws IOException{
        if(now<requestAgain)return;
        requestAgain=now+100;
        sink.send(full(local,remote,now-started,in,in,IAX,VNAK,EMPTY));
    }
    private static final class VoiceBlock {
        final IaxFrame frame;
        IaxFrame gsmRepair;
        final long arrival;
        VoiceBlock(IaxFrame frame,long arrival){this.frame=frame;this.arrival=arrival;}
        // A delayed full frame can change the codec before playout. Keep
        // the original G.711 data and at most one usable GSM alternative.
        void duplicate(IaxFrame copy){
            if(gsmRepair==null&&!IaxCodec.validGsm(frame.data)&&
                IaxCodec.validGsm(copy.data))gsmRepair=copy;
        }
        IaxFrame select(IaxCodec codec){
            return codec==IaxCodec.GSM&&gsmRepair!=null?gsmRepair:frame;
        }
    }
    private final ArrayDeque<VoiceBlock> early=new ArrayDeque<>();
    private long lastArrival;
    private void expireOpening(long now){
        while(!early.isEmpty()&&now-early.peekFirst().arrival>MAX_REORDER_MS)early.removeFirst();
    }
    private void rememberOpening(IaxFrame f,long now){
        expireOpening(now);
        for(VoiceBlock block:early)if(block.frame.time==f.time){
            block.duplicate(f);
            return;
        }
        if(early.size()<MAX_PACKETS)early.addLast(new VoiceBlock(f,now));
    }
    private static final byte[] DISCONNECT="!!DISCONNECT!!".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private boolean nodeDisconnect(IaxFrame f){
        if(state!=State.ANSWERED||f.type!=TEXT||f.code!=0)return false;
        int n=DISCONNECT.length;
        if(f.data.length!=n&&(f.data.length!=n+1||f.data[n]!=0))return false;
        for(int i=0;i<n;i++)if(f.data[i]!=DISCONNECT[i])return false;
        return true;
    }
    // After a failed write, process only a final response for this call.
    // INVAL does not participate in the normal sequence window.
    boolean confirmsEnd(IaxFrame f){
        return remote!=0&&f.destination==local&&f.source==remote&&
            (f.command(INVAL)||f.out==in&&(f.terminal()||nodeDisconnect(f)));
    }
    boolean openingRefusal(IaxFrame f){
        return state==State.DIALING&&remote==0&&f.destination==local&&f.out==0&&f.terminal();
    }
    private String terminalReason(IaxFrame f){
        int cause=f.cause();
        if(f.type==CONTROL&&f.code==BUSY||cause==17)return "IAX node busy";
        if(f.type==CONTROL&&f.code==CONGESTION)return "IAX congestion • try later";
        if(cause==34)return "IAX no channel available";
        if(cause==18||cause==19)return "IAX destination did not answer";
        if(f.command(REJECT)||cause==21)return publicNumber==null?"IAX node declined the call":
            "27339".equals(publicNumber)?"IAX 27339 declined • ECR apps use ASL 598529":
            "IAX "+publicNumber+" declined • check app access";
        return "27339".equals(publicNumber)&&announceAt>=0?
            "IAX 27339 ended setup • ECR apps use ASL 598529":"IAX call ended";
    }
    // An earlier worker may finish a portal request, node renewal or
    // remote hangup after its replacement has already sent NEW.
    private void checkDisposition(long now)throws IOException{
        String reason=endReason();
        if(reason!=null)throw localFailure(reason,now);
    }
    private void process(IaxFrame f,long now)throws IOException{
        if(f==null||state==State.IDLE||state==State.CLOSED)return;
        checkDisposition(now);
        if(f.mini){
            if(f.source!=remote||state!=State.ANSWERED||f.data.length>960)return;
            if(receiveCodec!=null)voice(f,now);
            else if(!keyed){
                // The first full voice frame identifies the codec and upper
                // timestamp bits. Keep only a short prefix until it arrives.
                if(f.data.length!=0)rememberOpening(f,now);
                requestMissing(now);
            }
            return;
        }
        if(f.destination!=local||remote!=0&&f.source!=remote)return;
        // A reader stalled in receive can resume after the setup deadline.
        // Still honor a refusal, but never restart authentication or open audio.
        if(setupExpired(now)&&!confirmsEnd(f)&&!openingRefusal(f))return;
        if(f.command(CALLTOKEN)){
            if(tokenSent||state!=State.DIALING||remote!=0)return;
            byte[] token=f.field(54);
            if(token==null||token.length==0)return;
            tokenSent=true;clearPending();out=in=0;dial(token,now);return;
        }
        if(remote==0){
            if(!f.command(AUTHREQ)&&!f.command(ACCEPT)&&!f.terminal())return;
            if(f.out!=0)return;
            remote=f.source;forgetName();
        }
        if(f.command(INVAL))throw ended("IAX call no longer exists");
        // Incoming status can show a live carrier even when our uplink is gone.
        // Only forward progress in the peer's receive window renews PTT.
        // A queued response can beat tick() on resume. Allow a real
        // hangup to end the session without an automatic redial.
        if(state==State.ANSWERED&&now-confirmedAt>=CONTROL_TIMEOUT_MS&&!confirmsEnd(f))
            throw localFailure("IAX connection timed out",now);
        if(acknowledge(f.in,now))lastSeen=confirmedAt=now;
        if(f.command(ACK))return;
        if(f.command(VNAK)){
            // acknowledge() already retired the prefix. Only a request for a
            // still outstanding sequence can trigger a fast retransmission.
            // Duplicate requests neither spend nor extend the timeout budget.
            if(!pending.containsKey(f.in))return;
            for(Pending p:pending.values()){
                if(p.requested||now>=p.due)continue;
                p.requested=true;
                repeat(p);
            }
            return;
        }
        int distance=(f.out-in)&255;
        if(distance!=0&&distance<128){
            requestMissing(now);return;
        }
        if(distance==0){in=(in+1)&255;requestAgain=Long.MIN_VALUE;}
        byte[] ack=full(local,remote,f.time,f.in,in,IAX,ACK,EMPTY);
        if(distance==0&&(f.terminal()||nodeDisconnect(f))){
            // A local failure to send the final ACK must never turn a
            // definitive refusal into a retry on another route.
            IOException terminal=ended(f.type==TEXT?"IAX node disconnected":terminalReason(f));
            try{sink.send(ack);}catch(IOException unavailable){terminal.addSuppressed(unavailable);}
            throw terminal;
        }
        sink.send(ack);
        if(distance!=0)return;
        lastSeen=now;
        if(f.command(PING)||f.command(LAGRQ)){
            reliable(IAX,f.command(PING)?PONG:LAGRP,f.time,EMPTY,now);return;
        }
        if(f.command(AUTHREQ)){auth(f,now);return;}
        if(f.command(ACCEPT)&&(state==State.DIALING||state==State.AUTHENTICATING)){
            try{codec=f.negotiated();}catch(IOException invalid){throw localFailure(invalid,now);}
            Arrays.fill(secret,(byte)0);state=State.ACCEPTED;return;
        }
        if(f.type==CONTROL&&f.code==ANSWER&&state==State.ACCEPTED){
            state=State.ANSWERED;acknowledgedSend=confirmedAt=now;nextPing=now+10000;
            // The ASL public rejection path answers for one second before hanging up.
            if(registered!=null){
                negotiation("!NEWKEY1!".getBytes(java.nio.charset.StandardCharsets.US_ASCII),now);
                sink.answered(codec);
            }else if(publicNumber!=null)announceAt=admissionFloor=now+1600;
            else sink.answered(codec);
            return;
        }
        if(state!=State.ANSWERED)return;
        if(f.type==TEXT&&f.code==0){negotiation(f.data,now);return;}
        if(f.command(QUELCH)||f.command(UNQUELCH)){
            muted=f.command(QUELCH);if(muted)release(now);
        }else if(f.type==CONTROL&&(f.code==KEY||f.code==UNKEY)){
            // UNKEY is already acknowledged. Only an existing hole in a
            // keyed burst needs time to close. Never start a second timer.
            if(closingBurst){
                if(f.code==UNKEY){
                    if(now>=deadline)finishBurst();
                    return;
                }
                finishBurst();
            }else if(f.code==UNKEY&&remoteKey&&!voiceDriven&&!waiting.isEmpty()&&now<deadline){
                closingBurst=true;
                return;
            }
            // Minis can overtake the first KEY and codec announcement.
            // Only the full voice frame can match them to this opening.
            boolean resume=f.code==KEY&&!remoteKey&&explicitCarrier&&!voiceDriven&&receiveCodec!=null;
            if(f.code==UNKEY){
                // Repeated idle indications can also trail the next reply.
                consumeBefore(lastVoice+(int)(f.time-lastVoice));
                keyStart=-1;
            }
            if(f.code==UNKEY||!remoteKey&&receiveCodec!=null)finishBurst();
            remoteKey=f.code==KEY;
            if(remoteKey)explicitCarrier=true;
            if(remoteKey)release(now);
            sink.carrier(remoteKey);
            if(resume)beginReply(f.time,now);
        }else if(f.type==VOICE){
            if(IaxCodec.forMask(f.code)==null)throw localFailure("Unsupported IAX voice codec",now);
            // Reject damaged full frames before they can displace a valid
            // mini, flush a pending reply or change the receive format.
            if(f.code==IaxCodec.GSM.mask&&!IaxCodec.validGsm(f.data))return;
            voice(f,now);
            if(receiveCodec!=null&&!early.isEmpty()){
                expireOpening(now);
                while(!early.isEmpty()){
                    VoiceBlock block=early.removeFirst();
                    int offset=(short)(block.frame.time-f.time);
                    if(offset>0&&offset<=MAX_REORDER_MS)voice(block.frame,now,block);
                }
            }
        }
    }
    // The first packet and all contiguous packets pass straight through.
    // Only hold a packet if a small hole precedes it. Keep compressed data
    // until playout so reordering also preserves the GSM predictor.
    private static final int WAIT_MS=45,MAX_PACKETS=6,MAX_GAP=60,MAX_REORDER_MS=120;
    private final TreeMap<Long,VoiceBlock> waiting=new TreeMap<>();
    private long deadline=Long.MAX_VALUE,expected=-1,lastFormat=-1;
    private short tail;
    private final short[] pitchTail=new short[160];
    private boolean havePitchTail;
    private long playoutTime;
    private long tailAt=Long.MIN_VALUE;
    private java.util.function.BooleanSupplier tailGuard;
    // Decide after tick and while holding the same guard used by the audio writer.
    long nextEvent(){
        long next=Math.min(confirmedAt+CONTROL_TIMEOUT_MS,state==State.ANSWERED?nextPing:started+20000);
        if(announceAt>=0)next=Math.min(next,announceAt);
        for(Pending p:pending.values())next=Math.min(next,p.due);
        return waiting.isEmpty()?next:Math.min(next,deadline);
    }
    void finishBurst(){
        early.clear();drain(true);
        decodedAt=-1;speechUntil=0;
        expected=-1;
        if(closingBurst){
            closingBurst=remoteKey=false;
            keyStart=-1;
            sink.carrier(false);
        }
    }
    private void drain(boolean force){
        while(!waiting.isEmpty()){
            long stamp=waiting.firstKey();
            if(!force&&stamp>expected+4)return;
            VoiceBlock block=waiting.remove(stamp);
            play(stamp,block.select(receiveCodec),true,block.arrival);
        }
        deadline=Long.MAX_VALUE;
    }
    // An established, explicitly keyed call may send minis immediately
    // after silence. Hold possible openings without waking the reader or
    // reserving the floor. Idle GSM still advances the receive predictor.
    private final TreeMap<Long,VoiceBlock> idle=new TreeMap<>();
    private long keyStart=-1;
    private void consumeIdle(){
        Map.Entry<Long,VoiceBlock> e=idle.pollFirstEntry();
        if(e.getKey()<=lastVoice)return;
        play(e.getKey(),e.getValue().select(receiveCodec),false,e.getValue().arrival);
        if(lastVoice==e.getKey())lastArrival=e.getValue().arrival;
    }
    private void consumeBefore(long stamp){
        while(!idle.isEmpty()&&idle.firstKey()<stamp)consumeIdle();
    }
    private void clearIdle(){
        while(!idle.isEmpty())consumeIdle();
    }
    private void holdIdle(long ts,IaxFrame f,long now,VoiceBlock block){
        if(ts<=lastVoice)return;
        VoiceBlock old=idle.get(ts);
        if(old!=null){
            old.duplicate(f);
            return;
        }
        idle.put(ts,block!=null?block:new VoiceBlock(f,now));
        while(idle.size()>MAX_PACKETS)consumeIdle();
    }
    private void beginReply(long stamp,long now){
        keyStart=lastVoice+(int)(stamp-lastVoice);
        while(!idle.isEmpty()){
            long ts=idle.firstKey();
            if(ts<keyStart||now-idle.get(ts).arrival>MAX_REORDER_MS){
                consumeIdle();continue;
            }
            if(ts-keyStart>MAX_REORDER_MS){clearIdle();break;}
            VoiceBlock block=idle.pollFirstEntry().getValue();
            voiceAt(block.frame,now,ts,block);
        }
    }
    private void voice(IaxFrame f,long now){voice(f,now,null);}
    private void voice(IaxFrame f,long now,VoiceBlock block){
        if(f.data.length==0||f.data.length>960)return;
        if(closingBurst&&(!f.mini||now>=deadline))finishBurst();
        long ts=f.time;
        if(f.mini){
            if(lastVoice<0)return;
            long delta=(short)(ts-lastVoice);
            // Asterisk can resume with mini frames after more than half a
            // 16-bit timestamp cycle. Use elapsed time only between bursts
            // and only if the low bits agree within two seconds of it.
            long elapsed=now-lastArrival;
            if(expected<0&&elapsed>=30000){
                long candidate=elapsed+(short)(delta-elapsed);
                if(Math.abs(candidate-elapsed)<=2000)delta=candidate;
            }
            // KEY carries the full timestamp. While the first reply is
            // still in the jitter queue, lastVoice may be many cycles old.
            ts=keyStart>lastVoice?keyStart+(short)(ts-keyStart):lastVoice+delta;
        }else if(lastVoice>=0)ts=lastVoice+(int)(ts-lastVoice);
        if(closingBurst){
            // Only fill holes through the last packet already queued at
            // UNKEY. Later minis may belong to a reply ahead of its KEY.
            if(ts<=waiting.lastKey()){
                voiceAt(f,now,ts,block);
                if(waiting.isEmpty())finishBurst();
                return;
            }
            if(idle.size()>=MAX_PACKETS&&!idle.containsKey(ts))finishBurst();
            holdIdle(ts,f,now,block);
            return;
        }
        if(explicitCarrier&&!voiceDriven&&!remoteKey&&!keyed){
            if(f.mini){holdIdle(ts,f,now,block);return;}
            // A reliable idle packet may have been overtaken by minis from
            // the next KEY. Only older samples belong to the previous codec.
            // The full packet replaces a mini at the same timestamp unless
            // it is malformed. Keep later packets compressed until KEY.
            consumeBefore(ts);
            idle.remove(ts);
        }else clearIdle();
        voiceAt(f,now,ts,block);
    }
    private void voiceAt(IaxFrame f,long now,long ts,VoiceBlock block){
        if(f.mini&&keyStart>=0&&ts<keyStart)return;
        // Even after KEY, a mini can overtake the first block or a format
        // change. Use the existing gap timer only when a block is missing.
        if(f.mini&&expected<0&&keyStart>lastVoice&&ts-keyStart<=MAX_REORDER_MS)
            expected=keyStart;
        // tick() expires an open gap after IaxPeer checks its bounded batch
        // of ready datagrams. A duplicate or newer mini can precede the
        // missing packet in that batch. Keep the original deadline intact,
        // but reject repairs after a stall beyond the reorder window.
        if(now>=deadline&&now-deadline>MAX_REORDER_MS-WAIT_MS)drain(true);
        if(ts<=lastVoice){
            // A reliable format announcement may arrive after the jitter deadline.
            // Never replay its audio, but keep subsequent minis in the new format.
            if(!f.mini&&ts>lastFormat){
                receiveCodec=IaxCodec.forMask(f.code);lastFormat=ts;
            }
            return;
        }
        VoiceBlock existing=waiting.get(ts);
        if(existing!=null){
            if(!existing.frame.mini)return;
            if(f.mini){existing.duplicate(f);return;}
            // A valid full frame supersedes all minis at this timestamp.
        }
        boolean audible=!keyed&&(voiceDriven||remoteKey||!explicitCarrier&&!repeated);
        if(!audible||expected>=0&&ts-expected>MAX_REORDER_MS){
            finishBurst();
            if(ts<=lastVoice)return;
        }
        if(audible&&expected>=0&&ts>expected+4){
            if(waiting.isEmpty())deadline=now+WAIT_MS;
            waiting.put(ts,block!=null?block:new VoiceBlock(f,now));
            lastArrival=now;
            drain(waiting.size()>=MAX_PACKETS);
            return;
        }
        play(ts,block==null?f:block.select(receiveCodec),audible,block==null?now:block.arrival);
        if(lastVoice==ts)lastArrival=now;
        if(!waiting.isEmpty())drain(false);
    }
    private long decodedAt=-1,speechUntil;
    private void play(long ts,IaxFrame frame,boolean audible,long arrival){
        // Mini frames inherit the last preceding full frame in media time,
        // including when a codec change itself is waiting behind a gap.
        IaxCodec format=frame.mini?receiveCodec:IaxCodec.forMask(frame.code);
        byte[] payload=format==IaxCodec.GSM?IaxCodec.normalize(frame.data):frame.data;
        if(payload==null)return;
        if(!frame.mini){receiveCodec=format;lastFormat=ts;}
        boolean firstReply=lastVoice<keyStart;
        lastVoice=ts;
        // Idle GSM frames still advance the predictor on keyed links.
        if(!audible){
            if(receiveCodec==IaxCodec.GSM)gsm().advanceFrames(payload);
            return;
        }
        long gap=expected<0?0:ts-expected;
        // A longer packet may cover some or all of a queued mini. Keep
        // the full frame's codec announcement but play each sample once.
        boolean compressed=format==IaxCodec.GSM;
        int samples=compressed?payload.length/33*160:payload.length;
        int trim=0;
        if(gap < -4){
            if(-gap*8>=samples)return;
            trim=(int)(-gap*8);
            // GSM decoder history must advance only for unseen frames.
            if(compressed&&trim>=160){
                payload=Arrays.copyOfRange(payload,trim/160*33,payload.length);
                trim%=160;
            }
        }
        short[] decoded=compressed?gsm().decodeFrames(payload):format.law.decode(payload);
        if(trim>0)decoded=Arrays.copyOfRange(decoded,trim,decoded.length);
        // Keep the codec predictor and media clock advancing, but never
        // bridge a phone interruption with samples from the previous owner.
        // Both a timer and a later packet can drain the queue after a stall.
        // Advance codec and sequence state without replaying expired samples.
        boolean expired=EchoPeer.stale(playoutTime,arrival);
        boolean retired=expired||sink.retiredAudio(frame.playbackGuard);
        if(!retired&&!EchoPeer.stale(playoutTime,tailAt)&&!sink.retiredAudio(tailGuard)&&!firstReply&&gap>4&&gap<=MAX_GAP){
            // Conceal a short timestamp gap only within the same keyed stream.
            short[] pad=new short[(int)gap*8];
            boolean pitched=havePitchTail&&Incoming.Playback.extendPitch(pitchTail,pad);
            int ramp=Math.min(24,pad.length/2);
            for(int i=0;i<ramp;i++){
                if(!pitched)pad[i]=(short)(tail*(ramp-i-1)/ramp);
                int end=pad.length-1-i;
                pad[end]=(short)((decoded[0]*(ramp-i-1)+pad[end]*(i+1))/ramp);
            }
            sink.receiveAt(pad,true,arrival);
        }
        tailGuard=frame.playbackGuard;
        tailAt=arrival;
        havePitchTail=!retired&&decoded.length>=160;
        if(havePitchTail)System.arraycopy(decoded,decoded.length-160,pitchTail,0,160);
        tail=decoded[decoded.length-1];
        expected=Math.max(expected,ts+(samples+4)/8);
        // Use packet arrival, not the time a jitter queue finally drains.
        if(decodedAt>=0&&Math.abs(arrival-decodedAt)<=320)
            speechUntil=Math.max(arrival,decodedAt)+700;
        decodedAt=Math.max(arrival,decodedAt);
        if(!retired)sink.receiveAt(decoded,false,arrival);
    }
    private long pingAt=Long.MIN_VALUE,lastPingSend=Long.MIN_VALUE;
    private Pending pingFrame,carrierProbe;
    private long seenAtCarrierCheck=Long.MIN_VALUE;
    private boolean awaitingPing(){return pingFrame!=null&&pending.containsValue(pingFrame);}
    // Reuse the normal reliable PING if one is already outstanding.
    void checkCarrier(long now)throws IOException{
        if(state!=State.ANSWERED)return;
        if(!awaitingPing())ping(now);
        carrierProbe=pingFrame;
        // A KEY can cross an earlier unanswered PING. Count a retry sent
        // after that KEY as the carrier check. Freeze the evidence here so
        // later retries cannot move the deadline or hide a fresh response.
        if(lastPingSend>lastSeen){
            pingAt=lastPingSend;
            seenAtCarrierCheck=Long.MIN_VALUE;
        }else seenAtCarrierCheck=lastSeen;
    }
    private void ping(long now)throws IOException{
        seenAtCarrierCheck=Long.MIN_VALUE;
        lastPingSend=pingAt=now;int sequence=out;
        reliable(IAX,PING,now-started,EMPTY,now);pingFrame=pending.get(sequence);nextPing=now+10000;
    }
    // Only the probe selected for this burst can extend the silence
    // deadline. Acknowledgment, fresh signaling or a replacement PING
    // immediately ends that allowance. Retries keep the original deadline.
    private static final long CARRIER_REPLY_MS=3000;
    long carrierDeadline(long normal){
        return carrierProbe==pingFrame&&lastSeen<pingAt&&awaitingPing()?
            Math.max(normal,pingAt+CARRIER_REPLY_MS):normal;
    }
    boolean carrierUnreachable(long now){
        return pingAt!=Long.MIN_VALUE&&now-pingAt>=CARRIER_REPLY_MS&&lastSeen<pingAt&&awaitingPing();
    }
    private boolean setupExpired(long now){return state!=State.ANSWERED&&now-started>=20000;}
    void tick(long now)throws IOException{
        playoutTime=now;
        if(state==State.CLOSED||state==State.IDLE)return;
        checkDisposition(now);
        if(now>=deadline){
            if(closingBurst)finishBurst();else drain(true);
        }
        if(setupExpired(now))throw localFailure("IAX node did not answer",now);
        if(now-confirmedAt>=CONTROL_TIMEOUT_MS)throw localFailure("IAX connection timed out",now);
        for(Pending p:pending.values())if(now>=p.due)resend(p,now);
        if(state==State.ANSWERED&&announceAt>=0&&now>=announceAt){
            announceAt=-1;sink.answered(codec);
        }
        if(state==State.ANSWERED&&now>=nextPing){
            // The retry window lasts longer than the ten-second heartbeat.
            // Never replace a live probe while its last ACK is still due.
            if(awaitingPing())nextPing=now+10000;
            else ping(now);
        }
    }
    boolean fresh(long now){return state==State.ANSWERED&&endReason()==null&&now-confirmedAt<CONTROL_WINDOW_MS;}
    boolean canKey(long now){
        expireOpening(now);
        return early.isEmpty()&&waiting.isEmpty()&&announceAt<0&&fresh(now)&&!listenOnly&&!muted&&!remoteKey;
    }
    void transmit(short[] pcm,long now)throws IOException{
        if(!canKey(now)||pcm==null||pcm.length!=160)throw new IOException("IAX transmit unavailable");
        long ts=Math.max(now-started,afterRelease);
        if(!keyed){
            clearIdle();
            if(!voiceDriven)reliable(CONTROL,KEY,ts,EMPTY,now);
            expected=-1;keyed=true;repeatAt=now+2000;txTime=-1;
        }else{
            ts=Math.max(ts,txTime+20);
            if(repeated&&now>=repeatAt){
                reliable(CONTROL,KEY,ts,EMPTY,now);repeatAt=now+2000;
            }
        }
        byte[] speech=codec==IaxCodec.GSM?gsm().encodeFrame(pcm):codec.law.encode(pcm);
        if(txTime<0||ts>>>15!=txTime>>>15)reliable(VOICE,codec.mask,ts,speech,now);
        else sink.send(mini(local,ts,speech));
        txTime=ts;
    }
    private long releaseStamp(long now){
        long stamp=Math.max(now-started,txTime+1);
        afterRelease=stamp+1;
        return stamp;
    }
    void release(long now)throws IOException{
        if(!keyed)return;
        // Stay keyed until reliable() has admitted the release. A full
        // retry window goes through the untracked shutdown path below.
        try{reliable(CONTROL,UNKEY,releaseStamp(now),EMPTY,now);}
        finally{keyed=false;}
    }
    void disconnect(long now)throws IOException{
        try{
            if(remote==0||state==State.CLOSED)return;
            // Nothing can be retransmitted after close. Neither final frame
            // needs a retry slot, and a failed UNKEY must not skip HANGUP.
            IOException failure=null;
            if(keyed){
                keyed=false;
                int seq=out;out=(out+1)&255;
                try{sink.send(full(local,remote,releaseStamp(now),seq,in,CONTROL,UNKEY,EMPTY));}
                catch(IOException e){failure=e;}
            }
            try{
                sink.send(full(local,remote,Math.max(now-started,afterRelease),out,in,IAX,HANGUP,
                    new Elements().number(42,16,1).bytes()));
            }catch(IOException e){
                if(failure==null)throw e;
                if(failure!=e)failure.addSuppressed(e);
            }
            if(failure!=null)throw failure;
        }finally{close();}
    }
    private IOException localFailure(String reason,long now){
        // AUTHREQ and ACCEPT already establish a remote call number.
        // Release it even before ANSWER. disconnect skips unknown peers
        // and closes the call so the worker cannot send a second hangup.
        return localFailure(new IOException(reason),now);
    }
    private IOException localFailure(IOException cause,long now){
        try{disconnect(now);}catch(IOException failure){cause.addSuppressed(failure);}
        return cause;
    }
    private IOException failed(String reason){close();return new IOException(reason);}
    private void clearPending(){
        if(publicNumber!=null)for(Pending p:pending.values())Arrays.fill(p.wire,(byte)0);
        pending.clear();
    }
    @Override public void close(){
        idle.clear();early.clear();waiting.clear();deadline=Long.MAX_VALUE;
        if(gsm!=null){gsm.close();gsm=null;}
        forgetName();Arrays.fill(secret,(byte)0);clearPending();state=State.CLOSED;keyed=false;
    }
}
