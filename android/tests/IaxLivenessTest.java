package local.relay.voice;

import java.io.IOException;
import static local.relay.voice.IaxFrame.*;

/** In-memory peer. No sockets, microphone, or wall-clock sleeps. */
final class IaxLivenessTest implements IaxPeer.Listener,ReflectorPeer {
    private long now;
    private boolean connected,busy,done;
    private int beats,probes,step;
    private final boolean carrier;
    private final int kind;
    private final IaxPeer peer=new IaxPeer(99,"N0ABC","fixture","12345","iaxrpt",
        new byte[]{1},false,this,()->now);
    IaxLivenessTest(boolean carrier,int kind){this.carrier=carrier;this.kind=kind;}
    public void online(IaxCodec codec){connected=true;}
    public boolean running(){return !done;}
    public void heartbeat(){beats++;}
    public void busy(boolean value){busy=value;}
    public void offline(){connected=false;}
    public void audio(short[] pcm){throw new AssertionError("unexpected audio");}
    public void send(byte[] data){
        IaxFrame f=parse(data,data.length);
        assert f.type==IAX;
        if(f.command(PING))probes++;
    }
    public int readFor(byte[] buffer,long wait){
        assert wait>0&&now<30000;
        byte[] packet;
        if(step==0)packet=full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());
        else if(step==1)packet=full(47,99,20,1,1,CONTROL,ANSWER,EMPTY);
        else if(carrier&&step==2)packet=full(47,99,30,2,1,CONTROL,KEY,EMPTY);
        else if(probes==0){now+=wait;return 0;}
        else if(step==(carrier?3:2)){
            // A repeated ACK, impossible forward ACK, wrong call, duplicate
            // answer or a genuine acknowledgment of our outstanding PING.
            switch(kind){
            case 0:packet=full(47,99,20,2,1,IAX,ACK,EMPTY);break;
            case 1:packet=full(47,99,21,2,5,IAX,ACK,EMPTY);break;
            case 2:packet=full(48,99,21,2,2,IAX,ACK,EMPTY);break;
            case 3:packet=full(47,99,20,1,1,CONTROL,ANSWER,EMPTY);break;
            default:packet=full(47,99,now,2,2,IAX,ACK,EMPTY);
            }
        }else{
            assert connected&&busy==carrier;
            assert beats==1+(kind==4?1:0):"unexpected heartbeat "+kind+" count "+beats;
            if(!carrier){
                now=15041;
                assert peer.ready()==(kind==4):"stale PTT readiness";
                done=true;return 0;
            }
            now+=wait;return 0;
        }
        step++;now+=20;
        System.arraycopy(packet,0,buffer,0,packet.length);return packet.length;
    }
    void check()throws Exception{
        try{peer.run(this);assert !carrier;}
        catch(IOException failure){
            assert carrier&&now==10060:failure;
            assert failure.getMessage().equals(kind==4?"IAX carrier stalled":"IAX connection timed out"):failure;
            assert RouteChange.retryable(failure.getMessage())==(kind!=4);
        }
        assert probes>0&&!connected&&!peer.ready();
    }
    // Distinct, in-order KEY frames can refresh radio status during a burst.
    // Only actual speech or an intervening UNKEY starts a fresh silence window.
    static class Refresh implements ReflectorPeer,IaxPeer.Listener {
        long now,next=0,firstProbe=-1;
        int sequence,ack=1,blocks,ends;
        boolean busy;
        enum Event { STATUS_ONLY, AUDIO, RELEASE }
        final Event mode;
        enum Route { DIRECT, PUBLIC, NODE }
        final IaxPeer peer;
        boolean online;
        Refresh(Event mode,Route route)throws IOException{
            this.mode=mode;
            boolean app=route==Route.PUBLIC;
            String user=app?"allstar-public":route==Route.NODE?"radio":"fixture";
            peer=new IaxPeer(99,"N0ABC",user,app?"s":"12345",app?user:"iaxrpt",
                new byte[]{1},false,this,()->now);
            if(app){
                byte[] token=new byte[64];
                java.util.Arrays.fill(token,(byte)'a');
                peer.appAuth("12345",token);
            }else if(route==Route.NODE)peer.registered("54321");
        }
        public void online(IaxCodec codec){online=true;}
        public boolean running(){return true;}
        public void heartbeat(){}
        public void busy(boolean value){busy=value;}
        public void offline(){}
        public void audio(short[] block){if(block==null){assert now==10540;ends++;}else blocks++;}
        public void send(byte[] data){
            IaxFrame f=parse(data,data.length);
            if(f.type==TEXT)ack=f.out+1; // Node key negotiation
            if(f.command(PING)){
                if(firstProbe<0)firstProbe=now;
                ack=f.out+1;
            }
        }
        public int readFor(byte[] b,long wait){
            assert wait>0&&now<21000:"KEY refresh kept a silent call alive";
            if(now+wait<next){now+=wait;return 0;}
            now=next;
            byte[] f;
            if(sequence==0)f=full(47,99,now,0,ack,IAX,ACCEPT,new Elements().number(9,4,4).bytes());
            else if(sequence==1)f=full(47,99,now,1,ack,CONTROL,ANSWER,EMPTY);
            else{
                // At 9040 ms either keep refreshing, send audio, or release
                // and start a distinct burst one second later.
                if(!online)assert !peer.ready();
                else if(sequence==12&&mode==Event.RELEASE)assert !busy&&peer.ready();
                else if(sequence>2)assert busy&&!peer.ready();
                if(sequence==11&&mode==Event.AUDIO)f=full(47,99,now,sequence,ack,VOICE,4,new byte[160]);
                else f=full(47,99,now,sequence,ack,CONTROL,sequence==11&&mode==Event.RELEASE?UNKEY:KEY,EMPTY);
            }
            next+=sequence++<2?20:1000;
            System.arraycopy(f,0,b,0,f.length);return f.length;
        }
        void verify()throws Exception{
            try{peer.run(this);throw new AssertionError();}
            catch(IOException failure){
                assert "IAX carrier stalled".equals(failure.getMessage()):failure;
                assert online&&firstProbe==1540&&now==10040+modeOffset():firstProbe+" "+now;
                assert blocks==(mode==Event.AUDIO?1:0)&&ends==blocks&&!busy&&!peer.ready();
            }
        }
        long modeOffset(){return mode==Event.STATUS_ONLY?0:mode==Event.AUDIO?9000:10000;}
    }
    // A remote KEY crosses a routine PING. The node has not seen it yet.
    // Its ACK can arrive later or the network may vanish with the KEY.
    static final class Crossing extends Refresh {
        final long keyTime;
        final boolean reply;
        int initial,duplicates,afterKey;
        int lateMs,retriesOnPing;
        boolean negotiationAck;
        long statusAt;
        int outstanding=-1;
        Crossing(Route route,long keyTime,boolean reply)throws IOException{
            super(Event.STATUS_ONLY,route);this.keyTime=keyTime;this.reply=reply;
        }
        @Override public void send(byte[] bytes){
            IaxFrame f=parse(bytes,bytes.length);
            if(f.type==TEXT)ack=f.out+1;
            if(!f.command(PING))return;
            if(f.retry){
                assert f.out==outstanding;
                duplicates++;retriesOnPing++;
                assert retriesOnPing<=4;
            }else{
                initial++;outstanding=f.out;retriesOnPing=0;
            }
            if(now>keyTime)afterKey++;
        }
        @Override public int readFor(byte[] b,long wait){
            assert wait>0&&now<=keyTime+10000;
            // Node sends a separate key negotiation. Acknowledge it before
            // its own retry limit so the test isolates the routine PING.
            if(lateMs>0&&sequence==2&&ack>1&&!negotiationAck){
                negotiationAck=true;
                now+=10;
                byte[] response=full(47,99,now,2,ack,IAX,ACK,EMPTY);
                System.arraycopy(response,0,b,0,response.length);return response.length;
            }
            // The 1.5 s carrier check falls between routine PING retries.
            // A delayed reader pushes ACK expiry past the 10 s audio deadline.
            long when=sequence<2?sequence*20:sequence==2?keyTime:
                sequence==3&&reply?(statusAt==0?15000:statusAt):Long.MAX_VALUE;
            if(now+wait==13520&&lateMs>0&&now+wait<when){now+=wait+lateMs;return 0;}
            if(now+wait<when){now+=wait;return 0;}
            assert when>=now;
            now=when;
            byte[] f;
            if(sequence==0)f=full(47,99,now,0,ack,IAX,ACCEPT,new Elements().number(9,4,4).bytes());
            else if(sequence==1)f=full(47,99,now,1,ack,CONTROL,ANSWER,EMPTY);
            else if(sequence==2)f=full(47,99,now,2,ack,CONTROL,KEY,EMPTY);
            else if(statusAt!=0)f=full(47,99,now,3,ack,CONTROL,KEY,EMPTY);
            else f=full(47,99,10020,3,outstanding+1,IAX,ACK,EMPTY);
            sequence++;
            System.arraycopy(f,0,b,0,f.length);return f.length;
        }
        @Override void verify()throws Exception{
            try{peer.run(this);throw new AssertionError();}
            catch(IOException failure){
                assert online&&now==keyTime+10000&&!busy&&!peer.ready():now+" "+statusAt+" "+failure;
                String reason=failure.getMessage();
                assert (reply?"IAX carrier stalled":"IAX connection timed out").equals(reason):keyTime+" "+reason;
                assert RouteChange.retryable(reason)!=reply;
                assert afterKey>0&&(lateMs>0||duplicates<=4):keyTime+" "+statusAt+" "+afterKey+" "+duplicates;
                if(!reply)assert initial==1&&duplicates==4:initial+" "+duplicates;
            }
        }
    }
    // The receive worker wakes late for the first silence check. A probe
    // still needs time to distinguish lost transport from a live carrier.
    static final class LateCheck extends Refresh {
        final int delay;
        enum Result { SILENT, ACK_ONLY, RELEASE }
        final Result result;
        boolean done;
        @Override public boolean running(){return !done;}
        LateCheck(Route route,int delay,Result result)throws IOException{
            super(Event.STATUS_ONLY,route);
            this.delay=delay;this.result=result;
        }
        @Override public int readFor(byte[] data,long wait){
            if(sequence<3)return super.readFor(data,wait);
            if(sequence==4&&result==Result.RELEASE){
                assert !busy&&peer.ready();
                done=true;return 0;
            }
            assert (busy||!online)&&!peer.ready()&&wait>0&&now<30000;
            if(firstProbe<0){now=40+delay;return 0;}
            if(result!=Result.SILENT&&sequence==3){
                now+=20;
                byte[] f=result==Result.RELEASE?full(47,99,now,sequence++,ack,CONTROL,UNKEY,EMPTY):
                    full(47,99,firstProbe,sequence++,ack,IAX,ACK,EMPTY);
                System.arraycopy(f,0,data,0,f.length);return f.length;
            }
            now+=wait;return 0;
        }
        @Override void verify()throws Exception{
            try{peer.run(this);assert result==Result.RELEASE&&done&&online;}
            catch(IOException error){
                assert result!=Result.RELEASE:error;
                boolean reply=result==Result.ACK_ONLY;
                long expected=Math.max(10040,40+delay+(reply?20:3000));
                assert now==expected:delay+" "+reply+" "+now+" "+error;
                assert firstProbe==40+delay&&online&&!peer.ready()&&!busy;
                assert (reply?"IAX carrier stalled":"IAX connection timed out").equals(error.getMessage()):error;
                assert RouteChange.retryable(error.getMessage())!=reply;
            }
        }
    }
    static void cumulativeWrap()throws Exception{
        IaxCallTest fixture=new IaxCallTest();
        fixture.setup(true,IaxCodec.ULAW);
        try(IaxCall call=fixture.call){
            // Three PONGs in flight. The first group crossing 255 contains
            // sequence numbers 254, 255 and 0. Only forward progress counts.
            for(int j=0;j<540;j+=3){
                long t=100+j*4L;
                for(int i=0;i<3;i++)fixture.from(3+j+i,2+j,IAX,PING,t+i,EMPTY);
                int next=5+j;
                byte[] wire=full(567,321,t+2,6+j,next,IAX,ACK,EMPTY);
                IaxFrame ack=parse(wire,wire.length);
                assert call.accept(ack,t+3);
                assert !call.accept(ack,t+4);
                fixture.from(6+j,next-1,IAX,ACK,t+5,EMPTY);
                assert call.fresh(t+15002)&&!call.fresh(t+15003);
            }
        }
    }
    static void delayedReply()throws Exception{
        // Two queued ACKs can share a receive millisecond while proving
        // different send times. Publish the newer permit exactly once.
        IaxCallTest batch=new IaxCallTest();
        batch.setup(false,IaxCodec.ULAW);
        try(IaxCall call=batch.call){
            call.tick(10012);
            batch.from(3,2,IAX,PING,18012,EMPTY);
            assert batch.last().command(PONG);
            IaxFrame first=IaxCallTest.parse(full(567,321,10012,4,3,IAX,ACK,EMPTY));
            IaxFrame second=IaxCallTest.parse(full(567,321,18012,4,4,IAX,ACK,EMPTY));
            assert call.acceptQueued(first,18020)&&call.acknowledgedSend()==10012;
            assert call.acceptQueued(second,18020)&&call.acknowledgedSend()==18012;
            assert !call.acceptQueued(second,18020);
        }
        // The worker woke before the ACK, retried the old PING and deferred
        // the next one. Retiring the old sequence must unblock a fresh probe.
        IaxCallTest delayed=new IaxCallTest();
        delayed.setup(false,IaxCodec.ULAW);
        try(IaxCall call=delayed.call){
            call.tick(10012);
            call.tick(20012);
            assert delayed.last().command(PING)&&delayed.last().retry;
            delayed.from(3,3,IAX,ACK,20013,EMPTY);
            assert call.acknowledgedSend()==10012;
            assert call.nextEvent()<=20013:"new probe deferred past PTT expiry";
            call.tick(20013);
            assert delayed.last().command(PING)&&!delayed.last().retry&&delayed.last().out==3;
            delayed.from(3,4,IAX,ACK,20015,EMPTY);
            assert call.acknowledgedSend()==20013&&call.nextEvent()==30013;
        }
        for(boolean terminated:new boolean[]{false,true}){
            IaxCallTest node=new IaxCallTest();
            node.setup(false,IaxCodec.ULAW);
            try(IaxCall call=node.call){
                byte[] msg=IaxCallTest.ascii("!!DISCONNECT!!"+(terminated?"\0":""));
                IaxCallTest.denied(()->node.from(3,2,TEXT,0,30012,msg));
                assert "IAX node disconnected".equals(call.endReason());
                assert node.last().command(ACK)&&!call.canKey(30012);
            }
        }
        // ANSWER at 12 ms, first ping at 10012. Deliver a queued reply
        // before the worker gets to tick after suspension.
        for(long now:new long[]{21012,21013,21512,25011,25012,30011,30012,33000}){
            IaxCallTest f=new IaxCallTest();
            f.setup(false,IaxCodec.ULAW);
            try(IaxCall call=f.call){
                call.tick(10012);
                call.tick(10512);
                assert f.last().command(PING)&&f.last().retry;
                IaxFrame ack=IaxCallTest.parse(full(567,321,10012,3,3,IAX,ACK,EMPTY));
                if(now>=30012){
                    IaxCallTest.denied(()->call.accept(ack,now));
                    assert !call.canKey(now)&&f.last().command(HANGUP);
                    call.disconnect(now+1);
                    assert f.sent.stream().filter(frame->frame.command(HANGUP)).count()==1;
                    continue;
                }
                boolean recent=now<=21012;
                assert call.accept(ack,now)==recent:"expired probe renewed readiness";
                assert call.canKey(now)==recent;
                assert !call.accept(ack,now);
                call.tick(now);
                assert f.last().command(PING)&&!f.last().retry&&f.last().out==3;
                if(now<30011){
                    f.from(3,4,IAX,ACK,now+1,EMPTY);
                    assert call.canKey(now+1);
                }
            }
        }
        IaxCallTest f=new IaxCallTest();
        f.setup(false,IaxCodec.ULAW);
        try(IaxCall call=f.call){
            call.tick(10012);
            f.from(3,2,IAX,PING,25020,EMPTY);
            assert !call.canKey(25020)&&f.last().command(PONG);
            f.from(4,4,IAX,ACK,25021,EMPTY);
            assert call.canKey(25021):"fresh cumulative progress rejected";
        }
    }
    static void staleDuringPress()throws Exception{
        IaxCallTest f=new IaxCallTest();
        f.setup(false,IaxCodec.ULAW);
        try(IaxCall call=f.call){
            for(long t:new long[]{10012,10512,11512,13512})call.tick(t);
            short[] samples=new short[160];
            call.transmit(samples,14992);
            f.from(3,2,TEXT,0,15011,IaxCallTest.ascii("status"));
            int before=f.sent.size();
            IaxCallTest.denied(()->call.transmit(samples,15012));
            assert f.sent.size()==before;
            call.release(15012);
            assert f.last().type==CONTROL&&f.last().code==UNKEY;
            f.from(4,f.last().out+1,IAX,ACK,15020,EMPTY);
            assert call.canKey(15020);
            call.tick(17512);
            assert f.sent.size()==before+1:"old speech replayed after recovery";
        }
    }
    static void oneWay(boolean recovers,boolean sustained)throws Exception{
        IaxCallTest f=new IaxCallTest();
        f.setup(false,IaxCodec.ULAW);
        try(IaxCall call=f.call){
            for(long t:new long[]{10012,10512,11512,13512})call.tick(t);
            f.from(3,2,TEXT,0,15013,IaxCallTest.ascii("status"));
            assert !call.fresh(15013)&&!call.canKey(15013):"one-way status reopened PTT";
            call.tick(17512);call.tick(20012);
            byte[] audio=new byte[160];
            int seq=4;
            for(int t=21472;t<=21512;t+=20)f.from(seq++,2,VOICE,4,t,audio);
            call.tick(21512);
            assert !call.fresh(21512)&&f.audio.size()==3;
            if(recovers){
                // Late progress on the old probe retires it. A full frame
                // acknowledging its replacement restores the return path.
                f.from(seq++,3,TEXT,0,21812,IaxCallTest.ascii("status"));
                call.tick(21812);
                assert !call.fresh(21812)&&f.last().command(PING)&&!f.last().retry;
                f.from(seq,4,TEXT,0,21832,IaxCallTest.ascii("status"));
                call.tick(22212);
                assert call.fresh(22212)&&call.canKey(22212);
            }else{
                int limit=sustained?30012:22212;
                if(sustained)for(int t=21532;t<limit;t+=20){
                    f.from(seq++&255,2,VOICE,4,t,audio);
                    call.tick(t);
                    assert !call.fresh(t);
                }
                call.tick(limit-1);
                IaxCallTest.denied(()->call.tick(limit));
                assert f.last().command(HANGUP)&&f.last().out==3;
                call.disconnect(limit+1);
                assert call.state()==IaxCall.State.CLOSED;
            }
            assert f.sent.stream().filter(frame->frame.command(HANGUP)).count()==(recovers?0:1);
            assert f.sent.stream().filter(frame->frame.command(PING)).count()==(recovers?6:5);
        }
    }
    public static void main(String[] args)throws Exception{
        for(Refresh.Route route:Refresh.Route.values())
            for(int delay:new int[]{7000,7001,9500,10000,11700})
                for(LateCheck.Result result:LateCheck.Result.values())new LateCheck(route,delay,result).verify();
        System.out.println("PASS 45 delayed carrier checks across IAX Direct, Web Transceiver and Node Mode");
        delayedReply();
        System.out.println("PASS IAX queued ACK age, cumulative progress and hard expiry before worker tick");
        staleDuringPress();
        oneWay(true,false);oneWay(false,false);oneWay(false,true);
        System.out.println("PASS IAX one-way media keeps bounded playback without renewing PTT or resending expired probes");
        for(Refresh.Route route:Refresh.Route.values())
            for(Refresh.Event event:Refresh.Event.values())new Refresh(event,route).verify();
        System.out.println("PASS IAX Direct, AllStarLink public and Node repeated KEY cannot hide stalled audio, speech and real re-key reset the deadline");
        for(Refresh.Route route:Refresh.Route.values())
            for(long time:new long[]{10021,10020,10520,11020,11519,9980,9000})
                for(boolean reply:new boolean[]{false,true})new Crossing(route,time,reply).verify();
        System.out.println("PASS IAX Direct and both AllStarLink modes distinguish outage from held carrier across a routine PING");
        for(Refresh.Route route:Refresh.Route.values())
            for(long time:new long[]{11520,11521,11600,11999})
                for(long status:new long[]{-1,0,13500,15000}){
                    Crossing delayed=new Crossing(route,time,status>=0);
                    delayed.statusAt=status;
                    delayed.lateMs=600;
                    delayed.verify();
                }
        System.out.println("PASS delayed post-KEY retries classify loss without redialing a responsive node");
        cumulativeWrap();
        System.out.println("PASS IAX cumulative acknowledgment across two sequence wraps, stale and repeated ACK expiry");
        for(boolean keyed:new boolean[]{false,true})for(int kind=0;kind<5;kind++)
            new IaxLivenessTest(keyed,kind).check();
        System.out.println("PASS IAX stale, impossible, unrelated and duplicate replies cannot refresh PTT or block recovery");
    }
}
