package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import javax.swing.SwingUtilities;
import java.util.concurrent.TimeUnit;
import static local.relay.voice.IaxFrame.*;

final class WindowsJitterTest {
    static void iax(Conduit app,QuickTune.Mode mode)throws Exception{
        var s=app.session=new Session(app,false,mode,()->0);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        boolean wt=mode==QuickTune.Mode.ASL,node=mode==QuickTune.Mode.NODE;
        long base=Master.now()-(wt?1900:300);
        long[] clock={base};
        long voiceAt=base+(wt?1500:0);
        var peer=new IaxPeer(99,"N0ABC",wt?"allstar-public":node?"radio":"fixture","12345",
                "iaxrpt",new byte[]{1},true,m.iax,()->clock[0]);
        if(wt)peer.appAuth("12345",IaxCallTest.ascii("a".repeat(64)));
        if(node)peer.registered("54321");
        var wire=new ReflectorPeer(){
            int step;
            public void send(byte[] data){}
            public int readFor(byte[] dst,long wait){
                byte[] packet;
                switch(step++){
                    case 0->{clock[0]=base+10;packet=full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());}
                    case 1->{clock[0]=base+20;packet=full(47,99,20,1,1,CONTROL,ANSWER,EMPTY);}
                    case 2->{clock[0]=voiceAt+40;packet=full(47,99,40,2,1,VOICE,4,new byte[160]);}
                    case 3->{clock[0]=voiceAt+60;packet=mini(47,80,new byte[160]);}
                    case 4->{clock[0]=voiceAt+75;packet=mini(47,60,new byte[160]);}
                    case 5->{
                        if(wt){
                            assert s.queue.isEmpty()&&s.clip.size()==0:"early WT audio";
                            clock[0]=base+1620;return 0;
                        }
                        m.cancelled=true;return 0;
                    }
                    default->{m.cancelled=true;return 0;}
                }
                System.arraycopy(packet,0,dst,0,packet.length);return packet.length;
            }
        };
        try{
            peer.run(wire);
            assert s.queue.size()==3:mode+" blocks "+s.queue.size();
            for(int offset:new int[]{40,75,60}){
                var block=s.queue.remove();
                long at=base+(wt?1620:offset);
                assert block.arrival().millis()==at:mode+" time "+(block.arrival().millis()-base)+" expected "+(at-base);
                assert block.queuedAt()==TimeUnit.MILLISECONDS.toNanos(at);
                assert s.waitNanos(block,TimeUnit.MILLISECONDS.toNanos(at+40))==20_000_000L;
            }
            assert s.clip.size()==960;
            System.out.println("PASS "+mode+" out-of-order IAX voice timing and admission");
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void iaxBlocks(Conduit app,QuickTune.Mode mode)throws Exception{
        var s=app.session=new Session(app,false,mode,()->0);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        try{
            var rx=m.iax;
            if(mode==QuickTune.Mode.IAX){
                // Delay admission to Session after the link has checked freshness.
                Thread worker=new Thread(()->rx.audioAt(new short[160],false,Master.now()));
                synchronized(s){
                    worker.start();
                    long deadline=System.nanoTime()+2_000_000_000L;
                    while(worker.getState()!=Thread.State.BLOCKED&&System.nanoTime()<deadline)Thread.sleep(1);
                    assert worker.getState()==Thread.State.BLOCKED;
                    Thread.sleep(1250);
                }
                worker.join(2000);
                assert !worker.isAlive()&&s.drops==1&&s.clip.size()==0&&s.sampleCount==0&&s.queue.isEmpty();
            }
            int prior=s.drops;
            long at=Master.now()-400;
            rx.audioAt(new short[80],false,at);
            assert s.queue.isEmpty();
            rx.audioAt(new short[240],false,at+10);
            assert s.queue.remove().arrival().millis()==at;
            assert s.queue.remove().arrival().millis()==at+10;
            rx.audioAt(new short[160],true,at+50);
            assert s.queue.remove().arrival().millis()==at+50;
            assert s.signal.filledMs()==20;
            rx.audioAt(new short[80],true,at+70);
            rx.audioAt(new short[80],false,at+60);
            assert s.queue.remove().arrival().millis()==at+60;
            assert s.signal.filledMs()==30;
            rx.audioAt(new short[80],false,at+90);
            rx.audio(null);
            assert s.queue.remove().arrival().millis()==at+90;
            assert s.queue.isEmpty()&&s.sampleCount==0;
            rx.audioAt(new short[160],false,Master.now()-1200);
            assert s.drops==prior+1&&s.queue.isEmpty();
            rx.audioAt(new short[80],false,Master.now()-1200);
            rx.audioAt(new short[160],false,at+120);
            assert s.queue.size()==1&&s.queue.remove().arrival().millis()==at+120;
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void sourceAge(Conduit app)throws Exception{
        for(boolean nx:new boolean[]{false,true})for(int delay:new int[]{0,40,1199,1200,1250}){
            long[] now={10000};
            var mode=nx?QuickTune.Mode.NXDN:QuickTune.Mode.DSTAR;
            var s=app.session=new Session(app,false,mode,()->0,()->now[0]);
            var m=s.link=WindowsCallerLevelTest.radio(s);
            try{
                var radio=nx?new Nxdn("K1XYZ",4321,m.nxdn.radio.group):null;
                if(!nx)m.star.receive(DPlusReceiveTest.header(7,"K1XYZ"),now[0]-20);
                byte[] frame=nx?radio.packet(false,0,new byte[196]):DPlusReceiveTest.packet(29,32,7,0);
                var worker=new Thread(()->{
                    if(nx)m.nxdn.accept(frame,frame.length,now[0]);
                    else m.star.receive(frame,now[0]);
                });
                synchronized(m){
                    worker.start();
                    long deadline=System.nanoTime()+2_000_000_000L;
                    while(worker.getState()!=Thread.State.BLOCKED&&System.nanoTime()<deadline)Thread.sleep(1);
                    assert worker.getState()==Thread.State.BLOCKED;
                    now[0]+=delay;
                }
                worker.join(2000);
                assert !worker.isAlive();
                if(delay>=1200){
                    assert s.live==null&&s.queue.isEmpty()&&s.clip.size()==0&&s.drops==1;
                    if(nx)m.nxdn.accept(radio.packet(false,1,new byte[196]),43,now[0]);
                    else{
                        m.star.receive(DPlusReceiveTest.header(8,"K1XYZ"),now[0]);
                        m.star.receive(DPlusReceiveTest.packet(29,32,8,0),now[0]);
                    }
                }
                var block=s.queue.remove();
                assert s.queue.isEmpty()&&block.arrival().millis()==(delay>=1200?now[0]:10000);
                long remaining=Math.max(0,s.baseMs()-(delay>=1200?0:delay));
                assert s.waitNanos(block,now[0]*1_000_000L)==remaining*1_000_000L;
                if(nx)m.nxdn.accept(radio.packet(true,0,null),43,now[0]+80);
                else m.star.receive(DPlusReceiveTest.packet(32,32,delay>=1200?8:7,64),now[0]+20);
                assert s.speaker.isEmpty();
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS D-STAR and NXDN radio lock stall, original timestamps, expiry, fresh next turn and end");
    }
    static void p25StalledTail(Conduit app)throws Exception{
        for(int age:new int[]{1199,1200,1220}){
            var rx=new WindowsReflectorTest.TimedP25(app);
            var s=rx.session;
            try{
                WindowsReflectorTest.cycle(rx,new P25("K1XYZ",2345678,10200),0,15);
                for(int i=0;i<15;i++)assert s.queue.remove().arrival().millis()==20L*i;
                // Verification releases the gap and both tail words at 500.
                // Only the session clock advances while dispatch is blocked.
                var worker=new Thread(()->rx.expire(500));
                synchronized(s){
                    worker.start();
                    long deadline=System.nanoTime()+2_000_000_000L;
                    while(worker.getState()!=Thread.State.BLOCKED&&System.nanoTime()<deadline)Thread.sleep(1);
                    assert worker.getState()==Thread.State.BLOCKED;
                    rx.now=320+age;
                }
                worker.join(2000);
                assert !worker.isAlive();
                if(age<1200){
                    assert s.queue.remove().arrival().millis()==320;
                    assert s.queue.remove().arrival().millis()==320;
                }
                if(age<1220)assert s.queue.remove().arrival().millis()==340;
                int expired=age<1200?0:age==1200?2:3;
                assert s.queue.isEmpty()&&s.drops==expired&&s.clip.size()==(18-expired)*320;
            }finally{app.session=null;rx.end();s.end();s.link.discardUnstarted();}
        }
        System.out.println("PASS P25 verification then blocked dispatch, gap and tail at 1199/1200/1220 ms");
    }
    static void heldRepairs(Conduit app,QuickTune.Mode mode,int bytes)throws Exception{
        for(int age:new int[]{1199,1200,1250}){
            long[] now={10000};
            var s=app.session=new Session(app,false,mode,()->0,()->now[0]);
            var m=s.link=WindowsCallerLevelTest.radio(s);
            s.beginPlayout();
            try{
                int gap=bytes==27?Master.Listener.DMR_GAP:0;
                byte[] voice=new byte[bytes],old=new byte[0],fresh=new byte[0];
                s.audio(1,voice);
                int samples=s.nextBlock().samples().length;
                // A newer gap ahead of a reordered old one cannot vouch for it.
                s.reflectorAudio(1,fresh,gap,now[0]);
                s.reflectorAudio(1,old,gap,now[0]-1199);
                s.reflectorAudio(1,voice,0,now[0]-1199);
                s.reflectorAudio(1,voice,0,now[0]);
                now[0]+=age-1199;
                s.repairVoice(old,voice);
                s.repairVoice(fresh,voice);
                int recovered=age<1200?2:1;
                assert s.recovered==recovered:mode+" age "+age+" recovered "+s.recovered;
                int kept=age<1200?4:2;
                for(int i=0;i<kept;i++){
                    var block=s.nextBlock();
                    assert block!=null&&block.arrival().millis()==(i==0||i==kept-1?10000:8801);
                }
                assert s.queue.isEmpty()&&s.drops==4-kept&&s.clip.size()==2*samples*(kept+1);
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS "+mode+" "+bytes+" bytes, reordered repairs and successors at 1199/1200/1250 ms");
    }
    static void dispatchStall(Conduit app,QuickTune.Mode mode,int bytes)throws Exception{
        long[] now={10000};
        var s=app.session=new Session(app,false,mode,()->0,()->now[0]);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        s.beginPlayout();
        try{
            byte[] speech=new byte[bytes],marker=new byte[0];
            int samples=switch(bytes){
                case 9,11->160;
                case 27->480;
                case 196->640;
                case 245->800;
                default->320;
            };
            java.util.function.LongConsumer submit=time->{
                if(bytes==27)s.dmrAudio(1,speech,0,time);
                else s.reflectorAudio(1,speech,0,time);
            };
            long at=now[0];
            Thread worker=new Thread(()->submit.accept(at));
            synchronized(s){
                worker.start();
                long deadline=System.nanoTime()+2_000_000_000L;
                while(worker.getState()!=Thread.State.BLOCKED&&System.nanoTime()<deadline)Thread.sleep(1);
                assert worker.getState()==Thread.State.BLOCKED;
                now[0]+=1250;
            }
            worker.join(2000);
            assert !worker.isAlive()&&s.clip.size()==0&&s.queue.isEmpty()&&s.sampleCount==0&&s.drops==1:
                    mode+" stale replay bytes "+s.clip.size();
            assert s.live==null&&s.speaker.isEmpty();
            submit.accept(now[0]-1200);
            assert s.live==null&&s.speaker.isEmpty()&&s.clip.size()==0&&s.drops==2;
            submit.accept(now[0]-1199);
            assert s.live!=null&&!s.speaker.isEmpty();
            assert s.queue.remove().samples().length==samples;
            if(mode!=QuickTune.Mode.M17&&mode!=QuickTune.Mode.YSF){
                s.reflectorAudio(0,null,0,at);
                assert s.speaker.isEmpty()&&s.clip.size()==0&&s.sampleCount==0;
                System.out.println("PASS "+mode+" delayed dispatch, 1199/1200 ms replay and old end");
                return;
            }
            long delayed=now[0];
            s.reflectorAudio(0,marker,0,delayed);
            s.repairVoice(marker,speech);
            assert s.recovered==1;
            now[0]+=20;
            s.reflectorAudio(0,speech,0,delayed+20);
            now[0]+=1200;
            long fresh=now[0]-1199;
            s.reflectorAudio(0,speech,0,fresh);
            var next=s.nextBlock();
            assert next!=null&&next.arrival().millis()==fresh&&s.queue.isEmpty();
            assert s.clip.size()==4*samples&&s.sampleCount==2*samples&&s.drops==4;
            s.reflectorAudio(0,null,0,delayed);
            assert s.speaker.isEmpty()&&s.clip.size()==0&&s.sampleCount==0;
            System.out.println("PASS "+mode+" "+bytes+" bytes, delayed dispatch and held repair expiry, fresh replay");
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void reflector(Conduit app,QuickTune.Mode mode)throws Exception{
        var s=app.session=new Session(app,false,mode,()->0);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        s.beginPlayout();
        try{
            long at=Master.now()-500;
            int delay=40,count=1;
            switch(mode){
                case M17->{
                    var rx=new M17Receiver.Stream(m.m17);
                    rx.accept(M17Test.frame(1,1,false),at);
                    delay=55;
                    rx.expire(at+delay-1);assert s.queue.isEmpty();
                    rx.expire(at+delay);
                }
                case YSF->{
                    var rx=new YsfReceiver.Stream(m.ysf);
                    rx.accept(new Ysf.Frame(Ysf.VOICE,2,"K1XYZ",new byte[245]),at);
                    delay=85;
                    rx.expire(at+delay-1);assert s.queue.isEmpty();
                    rx.expire(at+delay);
                }
                case P25->{
                    var tx=new P25("K1XYZ",7654321,m.p25.radio.group);
                    var rx=new P25Stream(m.p25.radio,m.p25);
                    count=18;delay=280;
                    for(int i=0;i<count;i++){
                        byte[] packet=tx.packet(i,new byte[11]);
                        rx.fromSocket(P25.parse(packet,packet.length),at+20*i);
                        if(i<14)assert s.queue.isEmpty();
                    }
                }
                case DSTAR->{
                    m.star.receive(DPlusReceiveTest.header(1,"K1XYZ"),at-20);
                    m.star.receive(DPlusReceiveTest.packet(29,32,1,0),at);
                }
                case NXDN->{
                    var tx=new Nxdn("K1XYZ",4321,m.nxdn.radio.group);
                    byte[] packet=tx.packet(false,0,new byte[196]);
                    m.nxdn.accept(packet,packet.length,at);
                }
                default->throw new AssertionError(mode);
            }
            assert s.queue.size()==count:mode+" "+s.queue.size();
            for(int i=0;i<count;i++){
                var block=s.queue.remove();
                long expected=at+20*i;
                assert block.arrival().millis()==expected:mode+" lost receipt "+i;
                boolean p25=mode==QuickTune.Mode.P25;
                if(i==0){
                    int remaining=p25?100:Math.max(0,s.baseMs()-delay);
                    if(p25){
                        long ready=TimeUnit.MILLISECONDS.toNanos(at+delay);
                        assert s.waitNanos(block,ready)==100_000_000L:"P25 verification left "+s.waitNanos(block,ready)+" ns";
                        assert s.waitNanos(block,ready+40_000_000L)==60_000_000L;
                        assert s.waitNanos(block,ready+100_000_000L)==0;
                    }
                    assert s.initialWaitNanos(block,TimeUnit.MILLISECONDS.toNanos(at+delay))==
                            TimeUnit.MILLISECONDS.toNanos(remaining):mode;
                    s.initialWaitNanos(block,TimeUnit.MILLISECONDS.toNanos(at+500));
                    assert s.startupReport().endsWith("Initial wait    "+remaining+" ms"):s.startupReport();
                }
                long eligible=p25?Math.max(expected,at+delay):expected;
                assert block.queuedAt()==TimeUnit.MILLISECONDS.toNanos(eligible):mode+" ready "+i;
                var window=new Session.LiveWindow(0);
                assert window.current(block,expected+1199,0)&&!window.current(block,expected+1200,0);
            }
            System.out.println("PASS "+mode+" original receive time, startup and expiry");
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void dstarReply(Conduit app,boolean cleanEnd)throws Exception{
        var s=app.session=new Session(app,false,QuickTune.Mode.DSTAR,()->0);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        var d=m.star;
        try{
            long at=Master.now()-300;
            d.receive(DPlusReceiveTest.header(1,"K1AAA"),at);
            d.receive(DPlusReceiveTest.packet(29,32,1,0),at+20);
            // A gateway may refresh the stream ID while the same caller talks.
            d.receive(DPlusReceiveTest.header(2,"K1AAA"),at+30);
            d.receive(DPlusReceiveTest.packet(29,32,2,0),at+40);
            assert s.clip.size()==640&&s.queue.size()==2;
            if(cleanEnd)d.receive(DPlusReceiveTest.packet(32,32,2,64),at+50);
            d.receive(DPlusReceiveTest.header(3,"K2BBB"),at+60);
            assert s.clip.size()==0&&s.queue.size()==2;
            d.receive(DPlusReceiveTest.packet(29,32,3,0),at+80);
            d.receive(DPlusReceiveTest.packet(32,32,2,64),at+90);
            d.receive(DPlusReceiveTest.packet(29,32,3,1),at+100);
            var prior=s.queue.remove();
            assert prior.id()==s.queue.remove().id();
            var first=s.queue.remove();
            var second=s.queue.remove();
            assert s.speaker.equals("K2BBB")&&s.queue.isEmpty();
            assert first.id()!=prior.id()&&second.id()==first.id();
            assert s.waitNanos(prior,TimeUnit.MILLISECONDS.toNanos(at+100))==0;
            assert first.targetMs()==60;
            for(int spent:new int[]{0,20,40,60,100,140})
                assert s.waitNanos(first,TimeUnit.MILLISECONDS.toNanos(at+80+spent))==
                        TimeUnit.MILLISECONDS.toNanos(Math.max(0,60-spent));
            var reply=new java.io.ByteArrayOutputStream();
            reply.writeBytes(Session.pcm(first.samples(),100));
            reply.writeBytes(Session.pcm(second.samples(),100));
            assert java.util.Arrays.equals(s.clip.toByteArray(),reply.toByteArray());
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void callerChange(Conduit app,QuickTune.Mode mode)throws Exception{
        var s=app.session=new Session(app,false,mode,()->0);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        s.beginPlayout();
        try{
            boolean echo=mode==QuickTune.Mode.ECHOLINK;
            long start=Master.now()-300;
            for(int caller=0;caller<2;caller++){
                s.station(caller==0?"K1AAA":"K2BBB");
                long at=start+caller*100L;
                if(echo){
                    var samples=new short[160];
                    java.util.Arrays.fill(samples,(short)(caller==0?900:-1900));
                    s.echoAudio(IaxLink.pack(samples),0,at);
                }else s.dmrAudio(1+caller,new byte[27],0,at);
                if(caller==0){
                    assert s.clip.size()==(echo?320:960);
                    s.audio(0,null);
                    assert s.clip.size()==0&&s.queue.size()==1;
                }
            }
            var prior=s.queue.remove();
            var reply=s.queue.remove();
            assert prior.id()!=reply.id()&&s.speaker.equals("K2BBB");
            assert java.util.Arrays.equals(s.clip.toByteArray(),Session.pcm(reply.samples(),100));
            long arrived=TimeUnit.MILLISECONDS.toNanos(start+100);
            assert s.waitNanos(prior,arrived)==0;
            // A 40 ms reorder wait leaves 60 ms. Another 20 ms spent
            // draining earlier speech reduces the wait to 40 ms.
            for(int spent:new int[]{40,60,100,140})
                assert s.waitNanos(reply,arrived+spent*1_000_000L)==Math.max(0,100-spent)*1_000_000L;
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void echoOpening(Conduit app,boolean direct)throws Exception{
        var s=app.session=new Session(app,false,QuickTune.Mode.ECHOLINK,()->0);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        try(var decoder=new GsmVoice()){
            var queue=new EchoPlayout((frame,missing)->m.el.packetAt(decoder.decode(frame.payload),missing,frame.arrived));
            long at=Master.now()-50;
            var first=EchoVoice.parse(EchoPeerTest.voice(1),144);
            first.arrived=at;
            assert queue.accept(first,at,direct);
            if(direct){
                queue.drain(at+39);
                assert s.queue.isEmpty();
                queue.drain(at+40);
            }
            assert s.queue.size()==4;
            long now=TimeUnit.MILLISECONDS.toNanos(at+(direct?40:0));
            for(var block:s.queue){
                assert block.arrival().millis()==at;
                assert s.waitNanos(block,now)==(direct?60:100)*1_000_000L;
            }
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    // EchoLink dispatches four 20 ms PCM blocks with one wire timestamp.
    // Replay a queued batch without making its dispatch cadence look like jitter.
    static void echo(Conduit app,int delay,boolean gap)throws Exception{
        var s=app.session=new Session(app,false,QuickTune.Mode.ECHOLINK,()->0);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        try{
            var data=IaxLink.pack(new short[160]);
            long start=Master.now()-960;
            for(int i=0;i<9;i++){
                long at=start+i*80+(i==8?delay:0);
                if(gap&&i==4)continue;
                boolean missing=gap&&i==5;
                if(missing)for(int j=0;j<4;j++)s.echoAudio(data,Master.Listener.PCM_GAP,at);
                for(int j=0;j<4;j++)s.echoAudio(data,j>0?Master.Listener.PCM_ONLY:missing?1:0,at);
                for(int j=0;j<(missing?8:4);j++){
                    var block=s.queue.remove();
                    assert block.arrival().millis()==at;
                    assert block.queuedAt()==TimeUnit.MILLISECONDS.toNanos(at):"EchoLink restarted buffer at dispatch";
                    assert s.waitNanos(block,TimeUnit.MILLISECONDS.toNanos(at+40))==60_000_000L;
                    assert s.waitNanos(block,TimeUnit.MILLISECONDS.toNanos(at+100))==0;
                }
            }
            assert s.signal.filledMs()==(gap?80:0);
            assert s.sampleCount==5760&&s.drops==0;
            s.audio(0,null);
            assert s.startupMs==(delay==0?100:240):s.startupMs;
            s.echoAudio(data,0,Master.now()-1200);
            assert s.drops==1&&s.queue.isEmpty()&&s.sampleCount==0;
            s.echoAudio(data,0,Long.MIN_VALUE);
            var current=s.queue.remove();
            assert current.arrival().millis()!=Long.MIN_VALUE;
            assert current.queuedAt()/1_000_000==current.arrival().millis();
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static int run(Conduit app,boolean muted,int delay,String stall)throws Exception{
        var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,()->0);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        s.beginPlayout();
        try{
            byte[] voice=new byte[27];
            if(muted)app.desk.mute();
            long start=Master.now();
            for(int i=0;i<12;i++){
                if(i==1){
                    var first=s.queue.peek();
                    if(first!=null){
                        long instant=TimeUnit.MILLISECONDS.toNanos(start+40);
                        assert s.waitNanos(first,instant)==60_000_000L;
                        var window=new Session.LiveWindow(0);
                        assert window.current(first,start+1199,0);
                        assert !window.current(first,start+1200,0);
                    }else assert muted;
                    if(muted)app.desk.mute();
                }
                long target=start+i*60+(i==11?delay:0);
                Thread.sleep(Math.max(0,target-Master.now()));
                long at=target;
                if(i==11&&stall.equals("monitor")){
                    Thread worker;
                    synchronized(s){
                        worker=Thread.ofPlatform().daemon().start(()->s.dmrAudio(1,voice,0,at));
                        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
                        while(worker.getState()!=Thread.State.BLOCKED&&System.nanoTime()<until)Thread.sleep(1);
                        assert worker.getState()==Thread.State.BLOCKED;
                        Thread.sleep(760);
                    }
                    worker.join(2000);
                    assert !worker.isAlive();
                }else{
                    if(i==11&&stall.equals("dispatch"))Thread.sleep(760);
                    s.dmrAudio(1,voice,0,at);
                }
            }
            assert s.sampleCount==5760;
            var last=s.queue.stream().reduce((a,b)->b).orElseThrow();
            assert last.queuedAt()/1_000_000L==start+660+delay;
            s.audio(1,null);
            System.out.println(stall+" muted="+muted+" network delay="+delay+" startup="+s.startupMs);
            return s.startupMs;
        }finally{
            if(app.desk.muted)app.desk.mute();
            app.session=null;s.end();m.discardUnstarted();
        }
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsJitterTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                try{
                    var app=new Conduit();
                    try{
                        sourceAge(app);p25StalledTail(app);
                        for(var mode:new QuickTune.Mode[]{QuickTune.Mode.BRANDMEISTER,QuickTune.Mode.TGIF,
                                QuickTune.Mode.FREE,QuickTune.Mode.SYSTEM_X,QuickTune.Mode.ADN}){
                            dispatchStall(app,mode,27);
                            heldRepairs(app,mode,27);
                        }
                        heldRepairs(app,QuickTune.Mode.M17,8);heldRepairs(app,QuickTune.Mode.M17,16);
                        heldRepairs(app,QuickTune.Mode.YSF,245);
                        dispatchStall(app,QuickTune.Mode.P25,11);
                        dispatchStall(app,QuickTune.Mode.NXDN,196);
                        dispatchStall(app,QuickTune.Mode.DSTAR,9);
                        dispatchStall(app,QuickTune.Mode.M17,8);
                        dispatchStall(app,QuickTune.Mode.M17,16);
                        dispatchStall(app,QuickTune.Mode.YSF,245);
                        for(var mode:new QuickTune.Mode[]{QuickTune.Mode.IAX,QuickTune.Mode.NODE,QuickTune.Mode.ASL}){
                            iax(app,mode);iaxBlocks(app,mode);
                        }
                        for(var mode:new QuickTune.Mode[]{QuickTune.Mode.BRANDMEISTER,QuickTune.Mode.TGIF,
                                QuickTune.Mode.FREE,QuickTune.Mode.SYSTEM_X,QuickTune.Mode.ADN,QuickTune.Mode.ECHOLINK})
                            callerChange(app,mode);
                        System.out.println("PASS six caller changes, independent replay and remaining startup delay");
                        dstarReply(app,true);dstarReply(app,false);
                        System.out.println("PASS D-STAR stream refresh, clean and overlapping replies, late end, startup and replay");
                        echoOpening(app,true);echoOpening(app,false);
                        for(boolean gap:new boolean[]{false,true})for(int delay:new int[]{0,180})echo(app,delay,gap);
                        System.out.println("PASS EchoLink startup, loss pad, true network delay, stale and unstamped PCM");
                        for(var mode:new QuickTune.Mode[]{QuickTune.Mode.M17,QuickTune.Mode.YSF,QuickTune.Mode.P25,
                                QuickTune.Mode.DSTAR,QuickTune.Mode.NXDN})reflector(app,mode);
                        int failures=0;
                        for(String stall:new String[]{"control","monitor","dispatch"})for(boolean muted:new boolean[]{false,true})
                            for(int delay:new int[]{0,180})if(run(app,muted,delay,stall)!=(delay==0?100:240))failures++;
                        assert failures==0:failures;
                    }finally{app.dispose();}
                }catch(Exception e){throw new RuntimeException(e);}
            });
        }catch(Throwable e){e.printStackTrace();System.exit(1);}
        System.out.println("PASS 12 DMR timing cases, 40/60 ms startup, 1200 ms expiry, first burst mute, monitor and dispatch stalls");
        System.exit(0);
    }
}
