package local.relay.voice;

import javax.swing.SwingUtilities;
import com.formdev.flatlaf.FlatDarkLaf;

/** Exercise the protocol queues before decoded speech reaches the speaker. */
public final class MacMuteTest {
    // Receiver, expiry and Session share one monotonic time base.
    static final class P25Clock implements java.util.function.LongSupplier {
        long now,delay;
        P25Stream stream;
        public long getAsLong(){return now+delay;}
        void attach(Master m){stream=new P25Stream(m.p25.radio,m.p25);}
        void fromSocket(P25.Frame frame,long at){now=at;stream.fromSocket(frame,at);}
        void expire(long at){now=at;stream.expire(at);}
        long waitMillis(long at){return stream.waitMillis(at);}
        void end(){stream.end();}
    }
    static void cycle(P25Clock rx,P25 sender,long at,int omitted){
        for(int slot=0;slot<18;slot++){
            if(slot==omitted)continue;
            byte[] packet=sender.packet(slot,new byte[11]);
            rx.fromSocket(P25.parse(packet,packet.length),at+20L*slot);
        }
    }
    static void dropout(Conduit app)throws Exception{
        for(int age:new int[]{1199,1200,1220}){
            var rx=new P25Clock();
            var s=app.session=new Session(app,false,QuickTune.Mode.P25,()->0,Master::now,rx);
            var m=s.link=receiver(s);
            rx.attach(m);
            try{
                cycle(rx,new P25("K1XYZ",2345678,10200),0,15);
                assert s.queue.size()==15;
                Thread worker;
                synchronized(s){
                    worker=Thread.ofPlatform().start(()->rx.expire(500));
                    long deadline=System.nanoTime()+2_000_000_000L;
                    while(worker.getState()!=Thread.State.BLOCKED&&System.nanoTime()<deadline)Thread.sleep(1);
                    assert worker.getState()==Thread.State.BLOCKED;
                    rx.delay=320+age-500;
                }
                worker.join(2000);
                assert !worker.isAlive();
                var expected=age<1200?java.util.List.of(320L,320L,340L):age==1200?java.util.List.of(340L):java.util.List.<Long>of();
                assert s.queue.stream().skip(15).map(b->b.arrival().millis()).toList().equals(expected);
                assert s.clip.size()==(15+expected.size())*320&&s.drops==3-expected.size();
                rx.end();
                assert s.speaker.isEmpty();
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS P25 tail expires under Session monitor after verification, 18/16/15 replay blocks and normal end");
        for(int spacing:new int[]{0,20}){
            var rx=new P25Clock();
            var s=app.session=new Session(app,false,QuickTune.Mode.P25,()->0,Master::now,rx);
            var m=s.link=receiver(s);
            rx.attach(m);
            var tx=new P25("K1XYZ",2345678,10200);
            try{
                for(int i=0;i<15;i++){
                    byte[] packet=tx.packet(i,new byte[11]);
                    rx.fromSocket(P25.parse(packet,packet.length),i*spacing);
                }
                var first=s.queue.element();
                assert first.arrival().millis()==0;
                for(int delay:new int[]{0,40,100,300})
                    assert s.waitNanos(first,(14L*spacing+delay)*1_000_000L)==Math.max(0,100-delay)*1_000_000L:"P25 startup "+spacing+" "+delay;
            }finally{app.session=null;rx.end();s.end();m.discardUnstarted();}
        }
        System.out.println("PASS P25 normal verification preserves startup cushion, worker stalls consume it");
        // Voice waits 280 ms for verification. Even a shorter Session stall can
        // expire early words while later words in the same batch remain usable.
        for(int age:new int[]{1199,1200,1220,1480}){
            var rx=new P25Clock();
            var s=app.session=new Session(app,false,QuickTune.Mode.P25,()->0,Master::now,rx);
            var m=s.link=receiver(s);
            rx.attach(m);
            var tx=new P25("K1XYZ",2345678,10200);
            try{
                rx.delay=age-280;
                for(int i=0;i<15;i++){
                    byte[] packet=tx.packet(i,new byte[11]);
                    rx.fromSocket(P25.parse(packet,packet.length),20L*i);
                }
                int lost=age<1200?0:1+(age-1200)/20;
                assert s.drops==lost&&s.queue.size()==15-lost&&s.clip.size()==(15-lost)*320:age;
                assert (s.live==null)==(lost==15);
                for(int i=lost;i<15;i++)assert s.queue.remove().arrival().millis()==20L*i:"P25 verification reset age";
                rx.delay=0;
                rx.expire(age+1400);
                cycle(rx,tx,age+1500,-1);
                assert s.queue.size()==18&&s.clip.size()==5760;
            }finally{app.session=null;rx.end();s.end();m.discardUnstarted();}
        }
        System.out.println("PASS P25 verification plus Session delay, exact 1199/1200 ms, partial and full expiry, fresh caller");
        for(int age:new int[]{1199,1200,1220}){
            var rx=new P25Clock();
            var s=app.session=new Session(app,false,QuickTune.Mode.P25,()->0,Master::now,rx);
            var m=s.link=new Master("N0ABC",1234567,Destination.p25Code("10200"),s);
            rx.attach(m);
            var first=new P25("K1XYZ",2345678,10200);
            try{
                // Slot 15 is lost. The receiver stalls with 16 and 17 queued.
                for(int slot=0;slot<18;slot++)if(slot!=15){
                    byte[] packet=first.packet(slot,new byte[11]);
                    rx.fromSocket(P25.parse(packet,packet.length),slot*20);
                }
                assert s.clip.size()==15*320&&s.queue.size()==15;
                rx.expire(320+age);
                // At exactly 1200 ms only the newer slot 17 survives.
                int blocks=age<1200?18:age==1200?16:15;
                assert s.clip.size()==blocks*320:"P25 tail age "+age+" ms, bytes "+s.clip.size();
                if(blocks==18)assert s.queue.stream().skip(15).map(b->b.arrival().millis()).toList().equals(java.util.List.of(320L,320L,340L));
                if(blocks==16)assert s.queue.stream().skip(15).findFirst().orElseThrow().arrival().millis()==340;
                assert s.queue.size()==blocks:"P25 tail age "+age+" ms, queued "+s.queue.size();
                rx.expire(1399+(blocks>15?340:280));
                assert !s.speaker.isEmpty():"Caller expired before the last fresh word deadline";
                rx.expire(1400+(blocks>15?340:280));
                assert s.speaker.isEmpty():"Expired tail renewed caller";
            }finally{app.session=null;rx.end();s.end();m.discardUnstarted();}
        }
        System.out.println("PASS P25 queued tail and missing word at 1199/1200 ms, recording and caller expiry");
        {
            var rx=new P25Clock();
            var s=app.session=new Session(app,false,QuickTune.Mode.P25,()->0,Master::now,rx);
            var m=s.link=new Master("N0ABC",1234567,Destination.p25Code("10200"),s);
            rx.attach(m);
            var first=new P25("K1XYZ",2345678,10200);
            try{
                cycle(rx,first,0,15);
                // The next unverified opening overtakes a held tail.
                byte[] opening=first.packet(0,new byte[11]);
                rx.fromSocket(P25.parse(opening,opening.length),360);
                rx.expire(420);
                assert s.clip.size()==18*320;
                rx.expire(1050);
                rx.expire(1739);
                assert !s.speaker.isEmpty();
                rx.expire(1740);
                assert s.speaker.isEmpty():"Late opening renewed verified speech";
            }finally{app.session=null;rx.end();s.end();m.discardUnstarted();}
        }
        for(int gap:new int[]{200,950})for(boolean slow:new boolean[]{false,true}){
            var rx=new P25Clock();
            var s=app.session=new Session(app,false,QuickTune.Mode.P25,()->0,Master::now,rx);
            var m=s.link=new Master("N0ABC",1234567,Destination.p25Code("10200"),s);
            rx.attach(m);
            var first=new P25("K1XYZ",2345678,10200);
            try{
                cycle(rx,first,0,-1);
                var entry=s.live;
                s.skip(entry);
                rx.expire(340+gap);
                cycle(rx,first,340+gap,-1);
                assert s.live==entry&&s.stream==1&&s.skippedThrough==1&&s.queue.isEmpty():gap;
                assert s.clip.size()==36*320;
                long last=680+gap;
                // Repeated partial cycles never reach the clear-voice marker.
                for(int cycle=0;cycle<(slow?1:4);cycle++)for(int slot=0;slot<14;slot++){
                    byte[] packet=first.packet(slot,new byte[11]);
                    rx.fromSocket(P25.parse(packet,packet.length),last+20+cycle*360+(slow?100:20)*slot);
                }
                rx.expire(last+1399);
                assert s.live==entry&&!s.speaker.isEmpty()&&s.clip.size()==36*320;
                assert s.imbe==null:"Incomplete cycles kept P25 decoder alive";
                assert rx.waitMillis(last+1399)==1:"Unverified cycles moved the caller deadline";
                rx.expire(last+1400);
                assert s.speaker.isEmpty():"Unverified cycles retained the previous speaker";
            }finally{app.session=null;rx.end();s.end();m.discardUnstarted();}
        }
        System.out.println("PASS P25 200/950 ms skipped calls and repeated incomplete cycles at exact expiry");
        for(String action:new String[]{"resume","change","end","timeout","idle","unskipped","invalid"}){
            var rx=new P25Clock();
            var s=app.session=new Session(app,false,QuickTune.Mode.P25,()->0,Master::now,rx);
            var m=s.link=new Master("N0ABC",1234567,Destination.p25Code("10200"),s);
            rx.attach(m);
            var first=new P25("K1XYZ",2345678,10200);
            try{
                cycle(rx,first,0,-1);
                assert s.clip.size()==18*320&&s.speaker.equals("2345678");
                var entry=s.live;
                boolean skipped=!action.equals("unskipped");
                if(skipped)s.skip(entry);else s.queue.clear();
                assert s.queue.isEmpty();
                if(!action.equals("idle"))cycle(rx,first,360,4);
                rx.expire(1290); // 950 ms after the last verified speech.
                assert s.imbe==null:"Decoder retained across invalid control";
                assert s.live==entry&&s.speaker.equals("2345678")&&s.clip.size()==18*320:
                    "P25 lost the current call on a short gap";
                if(action.equals("timeout")||action.equals("invalid")){
                    if(action.equals("invalid")){
                        cycle(rx,first,1300,4);
                        assert s.clip.size()==18*320&&s.imbe==null;
                    }
                    rx.expire(1739);
                    assert !s.speaker.isEmpty()&&rx.waitMillis(1739)==1;
                    rx.expire(1740);
                }else{
                    if(!action.equals("end")){
                        boolean change=action.equals("change");
                        cycle(rx,change?new P25("K2XYZ",3456789,10200):first,1290,-1);
                        if(change){
                            assert s.live!=entry&&s.speaker.equals("3456789")&&s.queue.size()==18;
                            assert s.clip.size()==18*320;
                        }else{
                            assert s.live==entry&&(s.stream==s.skippedThrough)==skipped;
                            assert s.queue.size()==(skipped?0:18);
                            assert s.clip.size()==36*320;
                        }
                    }
                    byte[] end=P25.end();
                    rx.fromSocket(P25.parse(end,end.length),action.equals("end")?1300:1650);
                }
                assert s.speaker.isEmpty()&&s.clip.size()==0:action;
            }finally{app.session=null;rx.end();s.end();m.discardUnstarted();}
        }
        System.out.println("PASS P25 missing source, 950 ms idle, Skip, 36/18 recorded blocks, caller change, END and expiry");
    }
    static void tail(Conduit app){
        var sleep=new java.util.concurrent.atomic.AtomicLong();
        var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,sleep::get);
        var m=s.link=MacCallerLevelTest.radio(s);
        try{
            s.stream=1;
            short[] tone=new short[160];
            for(int i=0;i<160;i++)tone[i]=(short)(4000*Math.sin(2*Math.PI*i/40));
            app.desk.mute();
            var old=s.radioPlaybackGuard();
            s.offer(tone,false);
            assert s.queue.isEmpty()&&s.tail.ready&&s.clip.size()==320;
            app.desk.mute();
            assert !old.getAsBoolean();
            s.offer(tone,false,0,old); // A decoder already running at Unmute.
            assert s.queue.isEmpty();
            s.offer(new short[160],true);
            assert java.util.Arrays.equals(s.queue.remove().samples(),new short[160]):"Muted speech repeated";
            s.offer(tone,false);
            s.offer(new short[160],true);
            s.queue.remove();
            assert !java.util.Arrays.equals(s.queue.remove().samples(),new short[160]):"Fresh repair lost";
            s.offer(tone,false);
            s.queue.remove();
            sleep.addAndGet(250);
            s.offer(new short[160],true);
            assert java.util.Arrays.equals(s.queue.remove().samples(),new short[160]):"Pre-sleep speech repeated";
        }finally{
            if(app.desk.muted)app.desk.mute();
            app.session=null;s.end();m.discardUnstarted();
        }
        System.out.println("PASS Mac muted replay retained, stale decode and pitch tail suppressed, fresh repair preserved");
    }
    static void dmr(Conduit app){
        for(boolean mutedAtArrival:new boolean[]{false,true})for(boolean repair:new boolean[]{false,true}){
            var live=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,()->0,Master::now,()->130);
            var m=live.link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[]{0},live);
            try{
                byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
                byte[] voice=new byte[27];
                m.voice(0x911,0,header,0);
                m.voice(0x920,1,voice,10);
                assert live.queue.size()==1;
                if(mutedAtArrival)app.desk.mute();
                m.voice(0x920,3,voice,30); // Held for the missing second burst.
                if(!mutedAtArrival)app.desk.mute();
                app.desk.mute();
                assert live.queue.isEmpty();
                if(repair)m.voice(0x920,2,voice,60);
                else m.expireReceive(110);
                assert live.queue.size()==(repair?1:0):"Buffered DMR speech escaped Mute";
                m.voice(0x920,3,voice,115); // Late duplicate must stay retired.
                m.voice(0x920,4,voice,120);
                assert live.queue.size()==(repair?2:1):"Fresh speech or duplicate handling changed";
                m.voice(0x912,5,header,130);
                assert live.speaker.isEmpty();
            }finally{
                if(app.desk.muted)app.desk.mute();
                app.session=null;live.end();m.discardUnstarted();
            }
        }
        System.out.println("PASS DMR pending speech before and during Mute, timer, late predecessor, duplicate and fresh voice");
    }
    static void dmrWake(Conduit app){
        for(boolean repair:new boolean[]{false,true})for(int delay:new int[]{250,249,1000}){
            var sleep=new java.util.concurrent.atomic.AtomicLong(1000);
            var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,sleep::get,Master::now,()->360);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[]{0},s);
            try{
                byte[] header={0,0,4,0,0,91,0,0,5,0,0,0},voice=new byte[27];
                m.voice(0x911,0,header,0);
                m.receiveSpeech(1,voice,10);
                var prior=s.queue.remove().epoch();
                m.receiveSpeech(3,voice,30);
                sleep.addAndGet(delay);
                if(repair)m.receiveSpeech(2,voice,60);
                else m.expireReceive(110);
                int count=delay<250?2:repair?1:0;
                assert s.queue.size()==count:"wake "+delay+" repair "+repair+" queued "+s.queue.size();
                assert prior.getAsBoolean()==(delay<250);
                assert s.clip.size()==(count+1)*960;
                for(int i=4;i<=7;i++)m.receiveSpeech(i,voice,120+60L*(i-4));
                assert s.queue.size()==count+4;
                var next=s.radioPlaybackGuard();
                assert next.getAsBoolean();
                sleep.addAndGet(250);
                assert !next.getAsBoolean();
                m.voice(0x912,8,header,360);
                assert s.speaker.isEmpty();
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS Mac DMR wake on expiry or predecessor, 249 ms control, fresh speech and second wake");
    }
    static void dmrAge(Conduit app){
        for(boolean repair:new boolean[]{false,true})for(int age:new int[]{1200,1199,1220,1300}){
            long[] time={50};
            var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,()->0,Master::now,()->time[0]);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[]{0},s);
            try{
                byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
                byte[] voice=new byte[27];
                m.voice(0x911,0,header,0);
                m.receiveSpeech(1,voice,10);
                m.receiveSpeech(3,voice,30);
                m.receiveSpeech(4,voice,50);
                int now=30+age;time[0]=now;
                if(repair)m.receiveSpeech(2,voice,now);
                else m.expireReceive(now);
                int count=1+(repair||age<1200?1:0)+(age<1200?1:0)+(age<1220?1:0);
                assert s.queue.size()==count:"DMR age "+age+" repair "+repair+" queued "+s.queue.size();
                assert s.clip.size()==count*960:s.clip.size();
                assert s.queue.remove().arrival().millis()==10;
                if(repair)assert s.queue.remove().arrival().millis()==now;
                else if(age<1200)assert s.queue.remove().arrival().millis()==30;
                if(age<1200){
                    var b=s.queue.remove();
                    assert b.arrival().millis()==30;
                    assert b.arrival().current(1229,b.arrival().suspended());
                    assert !b.arrival().current(1229,b.arrival().suspended()+1);
                    assert !b.arrival().current(1230,b.arrival().suspended());
                }
                if(age<1220)assert s.queue.remove().arrival().millis()==50;
                time[0]=now+3;
                m.receiveSpeech(4,voice,now+1);
                m.receiveSpeech(5,voice,now+2);
                assert s.queue.size()==1&&s.queue.remove().arrival().millis()==now+2;
                m.voice(0x912,6,header,now+3);
                assert s.speaker.isEmpty();
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS BrandMeister queued burst age, mixed freshness, repair, recording, duplicate and fresh speech");
    }
    static void homebrew(Conduit app,QuickTune.Mode mode)throws Exception{
        var clock=new java.util.concurrent.atomic.AtomicLong(330);
        var s=app.session=new Session(app,false,mode,()->0,Master::now,clock::get);
        var m=s.link=new Master("N0ABC",123456701,"127.0.0.1",62031,mode.network.group(91),new byte[]{0},s);
        try{
            var sender=new TgifTest(){
                long time;
                @Override void send(byte[] packet){m.tgif.parse(packet,time);}
            };
            sender.frame(91,0,33);
            sender.time=10;sender.frame(91,1,16);
            assert s.queue.size()==1;
            app.desk.mute();
            sender.time=30;sender.frame(91,3,2);
            app.desk.mute();
            sender.time=50;sender.frame(91,2,1);
            assert s.queue.size()==1:mode;
            sender.time=70;sender.frame(91,4,3);
            sender.time=90;sender.frame(91,5,34);
            assert s.queue.size()==2&&s.speaker.isEmpty():mode;
            s.queue.clear();
            sender.time=100;sender.frame(91,0,33,48);
            sender.time=110;sender.frame(91,1,16,48);
            assert s.queue.remove().arrival().millis()==110;
            // The next stream overtakes the old caller's end, in reverse order.
            sender.time=130;sender.frame(91,2,1,49);
            sender.time=175;sender.frame(91,1,16,49);
            assert s.queue.isEmpty();
            m.tgif.advance(230);
            assert s.queue.size()==2&&s.clip.size()==1920:mode;
            assert s.queue.remove().arrival().millis()==175;
            assert s.queue.remove().arrival().millis()==130;
            sender.time=240;sender.frame(91,4,3,49);
            m.tgif.advance(315);
            assert s.queue.size()==2;
            assert s.queue.remove().arrival().millis()==240;
            assert s.queue.remove().arrival().millis()==240;
            sender.time=330;sender.frame(91,5,34,49);
            assert s.speaker.isEmpty();
            // No leading header or burst A. Give B a chance to reorder.
            clock.set(430);sender.time=340;sender.frame(91,2,1,50);
            assert m.bufferedOpeningMillis(340)==Master.BURST_WAIT+60:mode;
            assert m.bufferedOpeningMillis(340+Master.BURST_WAIT+60)==0;
            m.tgif.advance(340+Master.BURST_WAIT);
            assert m.bufferedOpeningMillis(340+Master.BURST_WAIT)==0;
            assert !s.speaker.isEmpty();
            sender.time=430;sender.frame(91,3,34,50);
            assert s.speaker.isEmpty();
        }finally{
            if(app.desk.muted)app.desk.mute();
            app.session=null;s.end();m.discardUnstarted();
        }
    }
    static void check(Conduit app,QuickTune.Mode mode,boolean during)throws Exception{
        var s=app.session=new Session(app,false,mode);
        var m=s.link=MacCallerLevelTest.radio(s);
        Runnable resume=()->{
            if(!during)app.desk.mute();
            app.desk.mute();
            assert !app.desk.muted&&s.queue.isEmpty();
        };
        try{
            if(during)app.desk.mute();
            switch(mode){
                case IAX->{
                    m.iax.audio(new short[80]);
                    resume.run();
                    m.iax.audio(new short[80]);
                    assert s.queue.isEmpty():"Old IAX half-block was spliced into fresh speech";
                    m.iax.audio(new short[80]);
                    assert s.queue.size()==1;
                }
                case M17->{
                    var rx=new M17Receiver.Stream(m.m17);
                    long start=Master.now()-90;
                    rx.accept(M17Test.frame(1,0,false),start);
                    rx.accept(M17Test.frame(1,2,false),start+45);
                    resume.run();
                    rx.accept(M17Test.frame(1,1,false),start+50);
                    rx.accept(M17Test.frame(1,3,true),start+90);
                    assert s.queue.size()==2:s.queue.size();
                }
                case YSF->{
                    var rx=new YsfReceiver.Stream(m.ysf);
                    long start=Master.now()-210;
                    rx.accept(new Ysf.Frame(Ysf.VOICE,1,"K1XYZ",new byte[245]),start);
                    rx.accept(new Ysf.Frame(Ysf.VOICE,3,"K1XYZ",new byte[245]),start+105);
                    resume.run();
                    rx.accept(new Ysf.Frame(Ysf.VOICE,2,"K1XYZ",new byte[245]),start+120);
                    rx.accept(new Ysf.Frame(Ysf.VOICE,4,"K1XYZ",new byte[245]),start+210);
                    assert s.queue.size()==2:s.queue.size();
                }
                case P25->{
                    var tx=new P25("K1XYZ",7654321,m.p25.radio.group);
                    var rx=new P25Stream(m.p25.radio,m.p25);
                    long start=Master.now()-340;
                    for(int i=0;i<18;i++){
                        if(i==10)resume.run();
                        byte[] data=tx.packet(i,new byte[11]);
                        rx.fromSocket(P25.parse(data,data.length),start+20L*i);
                    }
                    rx.end();
                    assert s.queue.size()==(app.p25Noise?9:8):s.queue.size();
                    for(int i=0;i<8;i++)assert s.queue.remove().samples().length==160;
                    if(app.p25Noise)assert s.queue.remove().samples().length==80;
                    assert s.queue.isEmpty();
                }
                case ECHOLINK->{
                    var fixture=new EchoPeerTest.Fixture(){
                        public java.util.function.BooleanSupplier radioPlaybackGuard(){
                            return m.el.radioPlaybackGuard();
                        }
                    };
                    try(var peer=fixture.peer){
                        peer.start(0,true);
                        peer.receive(true,EchoPeerTest.hello,EchoPeerTest.hello.length,1);
                        peer.receive(false,EchoPeerTest.voice(1),144,10);
                        peer.receive(false,EchoPeerTest.voice(3),144,90);
                        resume.run();
                        peer.receive(false,EchoPeerTest.voice(2),144,100);
                        peer.receive(false,EchoPeerTest.voice(4),144,180);
                        assert fixture.speech.size()==3:fixture.speech.size();
                    }
                }
                default->throw new AssertionError(mode);
            }
        }finally{
            if(app.desk.muted)app.desk.mute();
            app.session=null;s.end();m.discardUnstarted();
        }
    }
    static void recordedDropout(Conduit app)throws Exception{
        var entries=new Journal.Entry[2];
        int before=app.journal.rows.size();
        boolean recording=app.recordings.isSelected();
        try{
            SwingUtilities.invokeAndWait(()->{
                app.recordings.setSelected(true);
                var rx=new P25Clock();
                var s=app.session=new Session(app,false,QuickTune.Mode.P25,()->0,Master::now,rx);
                var m=s.link=new Master("N0ABC",1234567,Destination.p25Code("10200"),s);
                rx.attach(m);
                var first=new P25("K1XYZ",2345678,10200);
                try{
                    cycle(rx,first,0,-1);entries[0]=s.live;
                    s.skip(entries[0]);
                    cycle(rx,first,360,4);
                    cycle(rx,first,1290,-1);
                    cycle(rx,new P25("K2XYZ",3456789,10200),1650,-1);
                    entries[1]=s.live;
                    rx.expire(3390);
                    assert s.speaker.isEmpty();
                }finally{
                    // Let the actual journal callbacks run, without caller lookups.
                    s.active=false;rx.end();m.discardUnstarted();
                }
            });
            SwingUtilities.invokeAndWait(()->{
                assert app.journal.rows.size()==before+2;
                assert entries[0].caller().equals("2345678")&&entries[1].caller().equals("3456789");
            });
            assert java.nio.file.Files.size(app.journal.file(entries[0]))==36*320;
            assert java.nio.file.Files.size(app.journal.file(entries[1]))==18*320;
            System.out.println("PASS isolated P25 journal saved exactly two recordings, 11520 and 5760 PCM bytes");
        }finally{
            SwingUtilities.invokeAndWait(()->{app.session=null;app.recordings.setSelected(recording);});
        }
    }
    static Master receiver(Session s){
        return switch(s.mode){
            case TGIF,FREE,SYSTEM_X,ADN->new Master("N0ABC",123456701,"127.0.0.1",62031,s.mode.network.group(91),new byte[]{0},s);
            default->MacCallerLevelTest.radio(s);
        };
    }
    static void echoOpening(Conduit app)throws Exception{
        var s=app.session=new Session(app,false,QuickTune.Mode.ECHOLINK,()->0);
        var m=s.link=MacCallerLevelTest.radio(s);
        s.beginPlayout();
        try{
            byte[] pcm=new byte[320];
            Thread callback;
            synchronized(s){
                long old=Master.now()-1100;
                callback=Thread.startVirtualThread(()->s.echoAudio(pcm,0,old));
                Thread.sleep(130);
            }
            callback.join(2000);
            assert !callback.isAlive();
            assert s.speaker.isEmpty()&&s.live==null&&s.clip.size()==0&&s.queue.isEmpty()&&s.drops==1
                :"expired EchoLink opener reached caller history or replay";
            for(int wait:new int[]{40,0}){
                long now=Master.now(),start=now-wait;
                for(int i=0;i<4;i++)s.echoAudio(pcm,i==0?0:Master.Listener.PCM_ONLY,start);
                assert s.queue.size()==4&&s.clip.size()==1280&&s.sampleCount==640;
                for(int i=0;i<4;i++){
                    var b=s.nextBlock();
                    assert b.queuedAt()==start*1_000_000L;
                    assert s.waitNanos(b,now*1_000_000L)==(100-wait)*1_000_000L;
                }
                s.audio(0,null);
            }
            System.out.println("PASS EchoLink expired opener excluded from history and replay, Direct and Proxy startup");
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void jitter(Conduit app)throws Exception{
        for(int lag:new int[]{0,180}){
            var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,()->0);
            var m=s.link=receiver(s);
            s.beginPlayout();
            try{
                long start=Master.now()-660-lag;
                for(int i=0;i<11;i++)s.dmrAudio(1,new byte[27],0,start+i*60);
                long at=start+660+lag;
                Thread last;
                synchronized(s){
                    last=Thread.startVirtualThread(()->s.dmrAudio(1,new byte[27],0,at));
                    Thread.sleep(760);
                }
                last.join(2000);
                assert !last.isAlive()&&s.queue.size()==12;
                for(int i=0;i<11;i++)s.nextBlock();
                var block=s.nextBlock();
                assert block.queuedAt()/1_000_000L==at&&s.waitNanos(block,System.nanoTime())==0;
                assert s.lateMs==lag:s.lateMs;
                s.audio(1,null);
                assert s.startupMs==(lag==0?100:240):s.startupMs;
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        var muted=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,()->0);
        var radio=muted.link=receiver(muted);
        try{
            long start=Master.now()-660;
            app.desk.muted=true;muted.muteChanged(true);
            muted.dmrAudio(1,new byte[27],0,start);
            app.desk.muted=false;muted.muteChanged(false);
            for(int i=1;i<12;i++)muted.dmrAudio(1,new byte[27],0,start+i*60);
            assert muted.queue.size()==11&&muted.lateMs==0;
            muted.audio(1,null);
            assert muted.startupMs==100;
        }finally{app.desk.muted=false;app.session=null;muted.end();radio.discardUnstarted();}
        System.out.println("PASS DMR 760 ms session stall keeps 100 ms startup, real arrival gap raises target");
    }
    static void protocolRecovery(Conduit app,QuickTune.Mode mode)throws Exception{
        var s=app.session=new Session(app,false,mode,()->0,Master::now,()->mode==QuickTune.Mode.M17||mode==QuickTune.Mode.YSF?Master.now():257);
        var m=s.link=receiver(s);
        s.beginPlayout();
        try{
            if(m.m17!=null){
                var rx=new M17Receiver.Stream(m.m17);
                long start=Master.now()-177;
                rx.accept(M17Test.frame(1,0,false),start);
                rx.accept(M17Test.frame(1,3,false),start+120);
                rx.expire(start+175);
                rx.accept(M17Test.frame(1,2,false),start+176);
                rx.accept(M17Test.frame(1,1,false),start+177);
            }else if(m.ysf!=null){
                var rx=new YsfReceiver.Stream(m.ysf);
                long start=Master.now()-1387;
                rx.accept(new Ysf.Frame(Ysf.VOICE,1,"K1XYZ",new byte[245]),start+1000);
                rx.accept(new Ysf.Frame(Ysf.VOICE,4,"K1XYZ",new byte[245]),start+1300);
                rx.expire(start+1385);
                rx.accept(new Ysf.Frame(Ysf.VOICE,3,"K1XYZ",new byte[245]),start+1386);
                rx.accept(new Ysf.Frame(Ysf.VOICE,2,"K1XYZ",new byte[245]),start+1387);
            }else if(m.tgif!=null){
                var sender=new TgifTest(){
                    long time;
                    @Override void send(byte[] packet){m.tgif.parse(packet,time);}
                };
                sender.frame(91,0,33);
                sender.time=1;sender.frame(91,1,16);
                sender.time=180;sender.frame(91,4,3);
                m.tgif.advance(255);
                sender.time=256;sender.frame(91,3,2);
                sender.time=257;sender.frame(91,2,1);
            }else{
                byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
                m.voice(0x911,0,header,0);
                m.voice(0x920,1,new byte[27],1);
                m.voice(0x920,4,new byte[27],180);
                m.expireReceive(255);
                m.voice(0x920,3,new byte[27],256);
                m.voice(0x920,2,new byte[27],257);
            }
            assert s.recovered==2:mode+" recovered "+s.recovered;
            assert s.lastStats(1).contains("2 recovered");
            for(int i=0;i<4;i++)assert s.nextBlock()!=null;
            assert s.queue.isEmpty()&&s.signal.filledMs()==0&&RadioSignal.missing(s.signal.snapshot())==2:mode;
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void delayedDecode(Conduit app)throws Exception{
        var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,()->0);
        var m=s.link=receiver(s);
        s.beginPlayout();
        try{
            byte[] burst=new byte[27],marker=new byte[0];
            s.audio(1,burst);
            var first=s.nextBlock();
            for(int i=1;i<10;i++){s.audio(1,burst);s.nextBlock();}
            s.audio(1,marker,Master.Listener.DMR_GAP);
            s.audio(1,burst);
            long receivedBy=System.nanoTime();
            s.repairVoice(marker,burst);
            assert s.recovered==1;
            // Simulate a driver stall after the receiver has submitted both bursts.
            Thread.sleep(760);
            var restored=s.nextBlock();
            var successor=s.nextBlock();
            assert restored.queuedAt()<=receivedBy&&successor.queuedAt()<=receivedBy:"decode reset queue age";
            assert !restored.arrival().current(restored.arrival().millis()+1200,0);
            assert !successor.arrival().current(successor.arrival().millis()+1200,0);
            assert s.lateMs<=Math.max(0,(receivedBy-first.queuedAt())/1_000_000L-60):"driver stall counted as jitter";
            s.audio(1,null);
            assert s.startupMs==s.baseMs():"following call delayed "+s.startupMs;
        }finally{app.session=null;s.end();m.discardUnstarted();}
        System.out.println("PASS queued repairs retain age across speaker stall, no extra startup delay on next call");
    }
    static void sourceAge(Conduit app)throws Exception{
        for(boolean nx:new boolean[]{false,true})for(int delay:new int[]{0,40,1199,1200,1250}){
            long[] now={10000};
            var s=app.session=new Session(app,false,nx?QuickTune.Mode.NXDN:QuickTune.Mode.DSTAR,
                ()->0,Master::now,()->now[0]);
            var m=s.link=receiver(s);
            var tx=new Nxdn("K1XYZ",123,65000);
            byte[] star=new byte[29];star[6]=32;star[15]=7;
            try{
                if(!nx){
                    byte[] header=new byte[58];header[6]=16;header[15]=7;
                    DPlus.put(header,20,"REF001 C");DPlus.put(header,44,"K1XYZ");
                    m.star.receive(header,1000,9980);
                }
                Thread worker;
                synchronized(m){
                    worker=Thread.ofPlatform().start(()->{
                        if(nx)m.nxdn.accept(tx.packet(false,0,new byte[196]),43,10000);
                        else m.star.receive(star,1020,10000);
                    });
                    long limit=System.nanoTime()+2_000_000_000L;
                    while(worker.getState()!=Thread.State.BLOCKED&&System.nanoTime()<limit)Thread.sleep(1);
                    assert worker.getState()==Thread.State.BLOCKED;
                    now[0]+=delay;
                }
                worker.join(2000);
                assert !worker.isAlive();
                if(delay>=1200){
                    assert s.drops==1&&s.live==null&&s.queue.isEmpty()&&s.clip.size()==0;
                    if(nx)m.nxdn.accept(tx.packet(false,1,new byte[196]),43,now[0]);
                    else {star[16]=1;m.star.receive(star,1040,now[0]);}
                }
                assert s.speaker.equals(nx?"123":"K1XYZ")&&s.queue.size()==1&&s.clip.size()==(nx?1280:320);
                var b=s.queue.element();
                assert b.arrival().millis()==(delay>=1200?now[0]:10000);
                assert s.waitNanos(b,now[0]*1_000_000L)==Math.max(0,(nx?100:60)-(delay>=1200?0:delay))*1_000_000L;
                if(nx)m.nxdn.accept(tx.packet(true,0,null),43,now[0]+80);
                else {star[16]=64;m.star.receive(star,1060,now[0]);}
                assert s.speaker.isEmpty();
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS Mac NXDN and D-STAR pre-dispatch monitor delay, caller, startup, expiry, replay and end");
    }
    static void heldAge(Conduit app)throws Exception{
        for(int size:new int[]{8,16,245,27,11}){
            var mode=switch(size){
                case 27->QuickTune.Mode.BRANDMEISTER;
                case 245->QuickTune.Mode.YSF;
                case 11->QuickTune.Mode.P25;
                default->QuickTune.Mode.M17;
            };
            var s=app.session=new Session(app,false,mode);
            var m=s.link=receiver(s);
            try{
                Thread worker;
                synchronized(s){
                    worker=Thread.ofPlatform().start(()->s.audio(1,new byte[size],0));
                    long limit=System.nanoTime()+2_000_000_000L;
                    while(worker.getState()!=Thread.State.BLOCKED&&System.nanoTime()<limit)Thread.sleep(1);
                    assert worker.getState()==Thread.State.BLOCKED;
                    Thread.sleep(1250);
                }
                worker.join(2000);
                assert !worker.isAlive()&&s.drops==1&&s.sampleCount==0&&s.live==null;
                assert s.speaker.isEmpty()&&s.queue.isEmpty()&&s.clip.size()==0;
                s.audio(1,new byte[size],0);
                assert s.queue.size()==1&&s.clip.size()>0;
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS Mac worker stalled 1250 ms before caller creation, both M17 rates, Fusion, DMR and P25");
        for(int size:new int[]{8,16,245,27}){
            var mode=size==27?QuickTune.Mode.BRANDMEISTER:size==245?QuickTune.Mode.YSF:QuickTune.Mode.M17;
            byte[] voice=new byte[size];
            for(int age:new int[]{1199,1200,1250})for(boolean late:new boolean[]{false,true}){
                long[] now={10000};
                var s=app.session=new Session(app,false,mode,()->0,Master::now,()->now[0]);
                var m=s.link=receiver(s);
                s.beginPlayout();
                try{
                    s.audio(1,voice);
                    int samples=s.nextBlock().samples().length;
                    byte[] marker=new byte[0];
                    if(size==27)s.dmrAudio(1,marker,Master.Listener.DMR_GAP,10000);
                    else s.reflectorAudio(marker,0,10000);
                    s.audio(1,voice);
                    if(late)now[0]+=age;
                    s.repairVoice(marker,voice);
                    now[0]=10000+age;
                    s.audio(1,voice);
                    var block=s.nextBlock();
                    assert block!=null&&block.arrival().millis()==(age<1200?10000:now[0]):size+" at "+age;
                    assert s.recovered==(late&&age>=1200?0:1);
                    assert s.drops==(age<1200?0:2);
                    assert s.sampleCount==samples*(age<1200?4:2);
                    assert s.clip.size()==2*s.sampleCount;
                    assert s.queue.size()==(age<1200?2:0);
                }finally{app.session=null;s.end();m.discardUnstarted();}
            }
            var s=app.session=new Session(app,false,mode,()->0,Master::now,()->10000);
            var m=s.link=receiver(s);
            try{
                if(size==27)s.dmrAudio(1,voice,0,8800);else s.reflectorAudio(voice,0,8800);
                assert s.drops==1&&s.sampleCount==0&&s.live==null&&s.speaker.isEmpty()&&s.queue.isEmpty()&&s.clip.size()==0;
                if(size==27)s.dmrAudio(1,voice,0,8801);else s.reflectorAudio(voice,0,8801);
                assert s.queue.size()==1&&s.clip.size()>0;
                s.dmrAudio(1,null,0,8800);
                assert s.speaker.isEmpty();
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS DMR, both M17 rates and Fusion opener, repair, held successor and fresh tail at replay deadline");
    }
    static void lateAudio(Conduit app,QuickTune.Mode mode,boolean low)throws Exception{
        for(String action:new String[]{"repair","partial","expired","played","muted","skip","ended","sleep"}){
            var sleep=new java.util.concurrent.atomic.AtomicLong();
            var s=app.session=new Session(app,false,mode,sleep::get);
            var m=s.link=receiver(s);
            s.beginPlayout();
            var gaps=new ReflectorGaps(255);
            boolean dmr=m.m17==null&&m.ysf==null;
            try(var tx=new Session.Encoder(m);var codec=low?new Codec2(false,true):null){
                byte[][] frames=new byte[4][];
                short[] input=new short[m.interval()*16];
                for(int j=0;j<4;j++){
                    for(int i=0;i<input.length;i++)input[i]=(short)(6500*Math.sin((.08+j*.015)*i));
                    frames[j]=low?codec.microphone(input):tx.encode(input);
                }
                s.audio(1,frames[0]);
                gaps.before(s,1,2,100,1,dmr);
                s.audio(1,frames[3],dmr?0:2);
                assert s.recovered==0&&s.signal.filledMs()==0;
                var live=new java.io.ByteArrayOutputStream();
                live.writeBytes(Session.pcm(s.nextBlock().samples(),100));
                assert live.size()==input.length;
                switch(action){
                    case "played"->{s.nextBlock();s.nextBlock();}
                    case "partial"->s.nextBlock();
                    case "muted"->{s.muteChanged(true);s.muteChanged(false);}
                    case "skip"->s.skipCurrent();
                    case "ended"->s.audio(1,null);
                    case "sleep"->sleep.set(250);
                }
                long now=action.equals("expired")?400:399;
                gaps.late(s,0,frames[2],now);
                gaps.late(s,255,frames[1],now);
                gaps.late(s,0,frames[2],now);
                if(action.equals("repair")){
                    assert s.recovered==2:mode;
                    for(int i=1;i<=3;i++)live.writeBytes(Session.pcm(s.nextBlock().samples(),100));
                    assert java.util.Arrays.equals(live.toByteArray(),s.clip.toByteArray());
                    var ref=new Session(app,false,mode);
                    ref.link=receiver(ref);
                    try{
                        for(byte[] frame:frames)ref.audio(1,frame);
                        assert java.util.Arrays.equals(ref.clip.toByteArray(),s.clip.toByteArray()):mode+" reference";
                    }finally{ref.end();ref.link.discardUnstarted();}
                    assert s.signal.filledMs()==0&&s.clip.size()==4*input.length;
                    assert RadioSignal.missing(s.signal.snapshot())==2;
                }else if(action.equals("partial")){
                    assert s.recovered==1;
                    assert s.nextBlock()!=null&&s.nextBlock()!=null&&s.queue.isEmpty();
                    assert s.signal.filledMs()==m.interval();
                }else{
                    assert s.recovered==0:action;
                    if(action.equals("expired")){s.nextBlock();s.nextBlock();}
                    if(action.equals("expired")||action.equals("played"))
                        assert s.signal.filledMs()==m.interval()*2:mode+" "+s.signal.filledMs();
                }
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS late "+mode+(low?" 1600":"")+" reverse repair, wrap, timeout, playout, mute, sleep and call end");
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacMuteTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            var holder=new Conduit[1];
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                try{holder[0]=new Conduit();}catch(Exception e){throw new RuntimeException(e);}
            });
            Conduit app=holder[0];
            recordedDropout(app);
            SwingUtilities.invokeAndWait(()->{
                try{
                    echoOpening(app);
                    jitter(app);
                    sourceAge(app);
                    heldAge(app);
                    delayedDecode(app);
                    for(var mode:new QuickTune.Mode[]{QuickTune.Mode.BRANDMEISTER,QuickTune.Mode.TGIF,
                            QuickTune.Mode.FREE,QuickTune.Mode.SYSTEM_X,QuickTune.Mode.ADN,QuickTune.Mode.M17,QuickTune.Mode.YSF}){
                        protocolRecovery(app,mode);
                        lateAudio(app,mode,false);
                    }
                    lateAudio(app,QuickTune.Mode.M17,true);
                    dropout(app);tail(app);dmr(app);dmrAge(app);dmrWake(app);
                    for(var mode:new QuickTune.Mode[]{QuickTune.Mode.TGIF,QuickTune.Mode.FREE,
                            QuickTune.Mode.SYSTEM_X,QuickTune.Mode.ADN})homebrew(app,mode);
                    System.out.println("PASS TGIF, FreeDMR, System X and ADN buffered speech across Mute");
                    for(var mode:new QuickTune.Mode[]{QuickTune.Mode.IAX,QuickTune.Mode.M17,
                            QuickTune.Mode.YSF,QuickTune.Mode.P25,QuickTune.Mode.ECHOLINK}){
                        check(app,mode,false);check(app,mode,true);
                        System.out.println("PASS "+mode+" pending voice before and during Mute, fresh speech on return");
                    }
                }catch(Exception e){throw new RuntimeException(e);}
                finally{app.dispose();}
            });
        }catch(Throwable t){t.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
