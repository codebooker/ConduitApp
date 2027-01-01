package local.relay.voice;

import javax.swing.SwingUtilities;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import com.formdev.flatlaf.FlatDarkLaf;

/** Exercise the protocol queues before decoded speech reaches the speaker. */
public final class WindowsMuteTest {
    static void protocolRecovery(Conduit app,QuickTune.Mode mode)throws Exception{
        boolean dmr=mode!=QuickTune.Mode.M17&&mode!=QuickTune.Mode.YSF;
        var s=app.session=dmr?new Session(app,false,mode,()->0,()->257):new Session(app,false,mode);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        s.beginPlayout();
        try{
            if(m.m17!=null){
                var rx=new M17Receiver.Stream(m.m17);
                long base=Master.now()-450;
                rx.accept(M17Test.frame(1,0,false),base+0);
                rx.accept(M17Test.frame(1,3,false),base+120);
                rx.expire(base+175);
                rx.accept(M17Test.frame(1,2,false),base+176);
                rx.accept(M17Test.frame(1,1,false),base+177);
            }else if(m.ysf!=null){
                var rx=new YsfReceiver.Stream(m.ysf);
                long base=Master.now()-1500;
                rx.accept(new Ysf.Frame(Ysf.VOICE,1,"K1XYZ",new byte[245]),base+1000);
                rx.accept(new Ysf.Frame(Ysf.VOICE,4,"K1XYZ",new byte[245]),base+1300);
                rx.expire(base+1385);
                rx.accept(new Ysf.Frame(Ysf.VOICE,3,"K1XYZ",new byte[245]),base+1386);
                rx.accept(new Ysf.Frame(Ysf.VOICE,2,"K1XYZ",new byte[245]),base+1387);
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
            for(int i=0;i<4;i++)assert s.nextBlock()!=null;
            assert s.queue.isEmpty()&&s.signal.filledMs()==0&&RadioSignal.missing(s.signal.snapshot())==2:mode;
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void delayedDecode(Conduit app)throws Exception{
        var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,()->0);
        var m=s.link=WindowsCallerLevelTest.radio(s);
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
            var window=new Session.LiveWindow(-250);
            window.resume(0);
            assert !window.take(restored,receivedBy/1_000_000L+101,0):"stale repair survived catch-up";
            assert !window.take(successor,receivedBy/1_000_000L+101,0):"stale successor survived catch-up";
            assert s.lateMs<=Math.max(0,(receivedBy-first.queuedAt())/1_000_000L-60):"driver stall counted as jitter";
            s.audio(1,null);
            assert s.startupMs==s.baseMs():"following call delayed "+s.startupMs;
        }finally{app.session=null;s.end();m.discardUnstarted();}
        System.out.println("PASS queued repairs retain age across speaker stall, no extra startup delay on next call");
    }
    static void lateAudio(Conduit app,QuickTune.Mode mode,boolean low)throws Exception{
        for(String action:new String[]{"repair","partial","expired","played","muted","ended","sleep"}){
            var sleep=new java.util.concurrent.atomic.AtomicLong();
            var s=app.session=new Session(app,false,mode,sleep::get);
            var m=s.link=WindowsCallerLevelTest.radio(s);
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
                    ref.link=WindowsCallerLevelTest.radio(ref);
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
    static void blockedSpeaker(Conduit app,QuickTune.Mode mode)throws Exception{
        var old=new WindowsRecoveryTest.Endpoint();
        var fresh=new WindowsRecoveryTest.Endpoint();
        var devices=new java.util.ArrayDeque<>(java.util.List.of(old,fresh));
        var release=new CountDownLatch(1);
        var closed=new CountDownLatch(1);
        for(var device:devices){
            device.capture=new java.io.ByteArrayOutputStream();
            device.flush=device.capture::reset;
        }
        old.closing=closed::countDown;
        old.afterWrite=()->{
            try{if(!release.await(6,TimeUnit.SECONDS))throw new AssertionError("speaker not released");}
            catch(InterruptedException e){throw new AssertionError(e);}
        };
        var s=app.session=new Session(app,false,mode,()->devices.remove().line());
        var m=s.link=WindowsCallerLevelTest.radio(s);
        try{
            s.playback.openForSession(false,System.nanoTime());
            var window=new Session.LiveWindow(s.suspendedMs());
            byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
            if(m.iax!=null)m.iax.audio(new short[160]);
            else{
                m.voice(0x911,0,header,s.elapsedTimeMs());
                m.receiveSpeech(1,new byte[27],s.elapsedTimeMs());
            }
            var b=s.queue.remove();
            assert window.take(b,s.elapsedTimeMs(),s.suspendedMs());
            var bytes=app.voiceOutput(b.samples());
            assert !s.playback.write(bytes,false,s.signal,()->window.current(b,s.elapsedTimeMs(),s.suspendedMs()));
            assert s.playback.missing&&old.capture.size()==bytes.length;
            Thread.sleep(Math.max(0,b.arrival().millis()+1205-s.elapsedTimeMs()));
            assert !window.current(b,s.elapsedTimeMs(),s.suspendedMs());
            s.playback.reopen();
            assert s.playback.ready(System.nanoTime());
            if(m.iax!=null)m.iax.audio(new short[160]);
            else m.receiveSpeech(2,new byte[27],s.elapsedTimeMs());
            var next=s.queue.remove();
            assert window.take(next,s.elapsedTimeMs(),s.suspendedMs());
            assert s.playback.write(app.voiceOutput(next.samples()),false,s.signal,
                ()->window.current(next,s.elapsedTimeMs(),s.suspendedMs()));
            release.countDown();
            assert closed.await(3,TimeUnit.SECONDS);
            assert old.capture.size()==0&&fresh.capture.size()==bytes.length&&!s.playback.missing;
        }finally{
            release.countDown();s.playback.close();app.session=null;s.end();m.discardUnstarted();
        }
        System.out.println("PASS "+mode+" driver blocked past 1200 ms, fresh speech survives late flush");
    }
    static void pitch(Conduit app){
        var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        s.link=WindowsCallerLevelTest.radio(s);
        s.stream=1;
        try{
            short[] voice=new short[160];
            for(int i=0;i<160;i++)voice[i]=(short)(2800*Math.sin(.13*i));
            for(boolean during:new boolean[]{false,true}){
                if(during)app.desk.mute();
                s.offer(voice,false);
                if(!during)app.desk.mute();
                app.desk.mute();
                s.offer(new short[160],true);
                for(short sample:s.queue.remove().samples())assert sample==0:"Muted pitch repeated after Unmute";
                s.offer(voice,false);
                s.queue.remove();
                s.offer(new short[160],true);
                assert !java.util.Arrays.equals(new short[160],s.queue.remove().samples()):"Fresh repair lost";
            }
        }finally{
            if(app.desk.muted)app.desk.mute();
            app.session=null;s.end();s.link.discardUnstarted();
        }
        System.out.println("PASS muted pitch excluded from first repair, fresh speech repairs normally");
    }
    static void dmrAge(Conduit app){
        for(boolean repair:new boolean[]{false,true})for(int age:new int[]{1200,1199,1220,1300}){
            long[] clock={10};
            var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,()->0,()->clock[0]);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[]{0},s);
            try{
                byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
                byte[] voice=new byte[27];
                m.voice(0x911,0,header,0);
                m.receiveSpeech(1,voice,10);
                m.receiveSpeech(3,voice,30);
                m.receiveSpeech(4,voice,50);
                int now=30+age;clock[0]=now;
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
                    var live=new Session.LiveWindow(b.arrival().suspended());
                    assert live.current(b,1229,b.arrival().suspended());
                    assert !live.current(b,1230,b.arrival().suspended());
                }
                if(age<1220)assert s.queue.remove().arrival().millis()==50;
                clock[0]=now+2;
                m.receiveSpeech(4,voice,now+1);
                m.receiveSpeech(5,voice,now+2);
                assert s.queue.size()==1&&s.queue.remove().arrival().millis()==now+2;
                m.voice(0x912,6,header,now+3);
                assert s.speaker.isEmpty();
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS BrandMeister queued burst age, mixed freshness, repair, recording, duplicate and fresh speech");
    }
    static void resumeAudio(Conduit app){
        for(int pause:new int[]{249,250})
        for(boolean repair:new boolean[]{false,true}){
            var sleep=new java.util.concurrent.atomic.AtomicLong();
            var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,sleep::get,()->480);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[]{0},s);
            try{
                byte[] header={0,0,4,0,0,91,0,0,5,0,0,0},voice=new byte[27];
                m.voice(0x911,0,header,0);
                m.voice(0x920,1,voice,10);
                s.queue.remove();
                m.voice(0x920,3,voice,30);
                assert s.queue.isEmpty();
                sleep.set(pause);
                if(repair)m.voice(0x920,2,voice,280);
                else m.expireReceive(280);
                assert s.queue.size()==(pause<250?2:repair?1:0):
                    "DMR pause "+pause+" repair "+repair+" queued "+s.queue.size();
                s.queue.clear();
                for(int i=4;i<=7;i++)m.voice(0x920,i,voice,300+60*(i-4));
                assert s.queue.size()==4:"Lost fresh speech after wake";
                s.queue.clear();
                short[] tone=new short[160];
                for(int i=0;i<160;i++)tone[i]=(short)(2800*Math.sin(.13*i));
                s.offer(tone,false);s.queue.remove();
                sleep.addAndGet(250);
                s.offer(new short[160],true);
                for(short sample:s.queue.remove().samples())assert sample==0:"Pre-sleep pitch repeated on wake";
            }finally{app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS 249/250 ms DMR expiry and repair, four fresh bursts and pitch reset on second sleep");
    }
    static void dmr(Conduit app){
        for(boolean mutedAtArrival:new boolean[]{false,true})for(boolean repair:new boolean[]{false,true}){
            var live=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,()->0,()->130);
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
    static void homebrew(Conduit app,QuickTune.Mode mode,boolean wake)throws Exception{
        var sleep=new java.util.concurrent.atomic.AtomicLong();
        var s=app.session=new Session(app,false,mode,sleep::get,()->330);
        var m=s.link=new Master("N0ABC",123456701,"127.0.0.1",62031,mode.network.group(91),new byte[]{0},s);
        try{
            var sender=new TgifTest(){
                long time;
                @Override void send(byte[] packet){m.tgif.parse(packet,time);}
            };
            sender.frame(91,0,33);
            sender.time=10;sender.frame(91,1,16);
            assert s.queue.size()==1;
            if(wake)s.queue.remove();else app.desk.mute();
            sender.time=30;sender.frame(91,3,2);
            if(wake)sleep.set(250);else app.desk.mute();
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
        }finally{
            if(app.desk.muted)app.desk.mute();
            app.session=null;s.end();m.discardUnstarted();
        }
    }
    static void repeatedRestoration(Conduit app)throws Exception{
        for(var input:TalkHold.Input.values()){
            var devices=new java.util.ArrayDeque<WindowsRecoveryTest.Endpoint>();
            for(int i=0;i<3;i++)devices.add(new WindowsRecoveryTest.Endpoint());
            var s=app.session=new Session(app,false,QuickTune.Mode.IAX,()->devices.remove().line());
            var m=s.link=WindowsCallerLevelTest.radio(s);
            try{
                var current=devices.element();
                s.playback.openForSession(false,System.nanoTime());
                s.hold.start(input,System.nanoTime(),15);
                for(int cycle=0;cycle<2;cycle++){
                    var retired=s.radioPlaybackGuard();
                    current.open=false;
                    long now=System.nanoTime();
                    assert !s.readyOutput(now)&&s.playback.missing;
                    assert !retired.getAsBoolean()&&s.queue.isEmpty():"Lost speaker still owns queued speech";
                    assert !s.hold.canDrain();
                    m.iax.audio(new short[80]);
                    current=devices.element();
                    assert s.readyOutput(now+1_100_000_000L);
                    var restored=s.radioPlaybackGuard();
                    m.iax.audio(new short[80]);
                    assert s.queue.isEmpty():"Reused speech received without a speaker";
                    assert s.readyOutput(now+1_200_000_000L);
                    m.iax.audio(new short[80]);
                    var fresh=s.queue.element();
                    assert s.readyOutput(now+1_300_000_000L);
                    assert s.queue.size()==1&&s.queue.element()==fresh&&restored==s.radioPlaybackGuard();
                    assert !s.hold.live(System.nanoTime())&&!s.hold.canDrain();
                }
                assert devices.isEmpty()&&s.queue.size()==1;
            }finally{s.playback.close();app.session=null;s.end();m.discardUnstarted();}
        }
        System.out.println("PASS duplicate speaker recovery preserves fresh IAX speech, second loss retires it and keeps PTT cancelled");
    }
    static void check(Conduit app,QuickTune.Mode mode,boolean during,boolean wake,boolean speaker)throws Exception{
        var sleep=new java.util.concurrent.atomic.AtomicLong();
        var s=app.session=speaker?new Session(app,false,mode,()->new WindowsRecoveryTest.Endpoint().line()):
            new Session(app,false,mode,sleep::get);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        if(speaker)s.playback.openForSession(false,System.nanoTime());
        Runnable resume=()->{
            if(speaker){
                try{
                    s.playback.reopen();
                    assert s.readyOutput(System.nanoTime());
                }catch(Exception ex){throw new AssertionError(ex);}
                return;
            }
            if(wake){
                sleep.set(250);
                var window=new Session.LiveWindow(0);
                for(var b:s.queue)assert !window.take(b,s.elapsedTimeMs(),s.suspendedMs());
                s.queue.clear();
                return;
            }
            if(!during)app.desk.mute();
            app.desk.mute();
            assert !app.desk.muted&&s.queue.isEmpty();
        };
        try{
            if(during)app.desk.mute();
            switch(mode){
                case BRANDMEISTER->{
                    long base=Master.now()-200;
                    m.voice(0x911,0,new byte[]{0,0,4,0,0,91,0,0,5,0,0,0},base);
                    m.voice(0x920,1,new byte[27],base+10);
                    m.voice(0x920,3,new byte[27],base+30);
                    assert s.queue.size()==1;
                    resume.run();
                    m.voice(0x920,2,new byte[27],base+50);
                    m.voice(0x920,4,new byte[27],base+70);
                    assert s.queue.size()==2:mode;
                }
                case TGIF,FREE,SYSTEM_X,ADN->{
                    long base=Master.now()-200;
                    var sender=new TgifTest(){
                        long time;
                        @Override void send(byte[] packet){m.tgif.parse(packet,base+time);}
                    };
                    sender.frame(91,0,33);
                    sender.time=10;sender.frame(91,1,16);
                    sender.time=30;sender.frame(91,3,2);
                    assert s.queue.size()==1;
                    resume.run();
                    sender.time=50;sender.frame(91,2,1);
                    sender.time=70;sender.frame(91,4,3);
                    assert s.queue.size()==2:mode;
                }
                case IAX,NODE,ASL->{
                    m.iax.audio(new short[80]);
                    resume.run();
                    m.iax.audio(new short[80]);
                    assert s.queue.isEmpty():"Old IAX half-block was spliced into fresh speech";
                    m.iax.audio(new short[80]);
                    assert s.queue.size()==1;
                }
                case M17->{
                    var rx=new M17Receiver.Stream(m.m17);
                    long base=Master.now()-450;
                    rx.accept(M17Test.frame(1,0,false),base+0);
                    rx.accept(M17Test.frame(1,2,false),base+45);
                    resume.run();
                    rx.accept(M17Test.frame(1,1,false),base+50);
                    rx.accept(M17Test.frame(1,3,true),base+90);
                    assert s.queue.size()==2:s.queue.size();
                }
                case YSF->{
                    var rx=new YsfReceiver.Stream(m.ysf);
                    long base=Master.now()-450;
                    rx.accept(new Ysf.Frame(Ysf.VOICE,1,"K1XYZ",new byte[245]),base+0);
                    rx.accept(new Ysf.Frame(Ysf.VOICE,3,"K1XYZ",new byte[245]),base+105);
                    resume.run();
                    rx.accept(new Ysf.Frame(Ysf.VOICE,2,"K1XYZ",new byte[245]),base+120);
                    rx.accept(new Ysf.Frame(Ysf.VOICE,4,"K1XYZ",new byte[245]),base+210);
                    assert s.queue.size()==2:s.queue.size();
                }
                case P25->{
                    var tx=new P25("K1XYZ",7654321,m.p25.radio.group);
                    var rx=new P25Stream(m.p25.radio,m.p25);
                    long base=Master.now()-450;
                    for(int i=0;i<18;i++){
                        if(i==10)resume.run();
                        byte[] data=tx.packet(i,new byte[11]);
                        rx.fromSocket(P25.parse(data,data.length),base+20L*i);
                    }
                    rx.end();
                    // Only the eight fresh words survive the output boundary.
                    // Filter 14 then releases its final half-frame exactly once.
                    for(int i=0;i<8;i++)assert s.queue.remove().samples().length==160;
                    if(app.p25Noise)assert s.queue.remove().samples().length==80;
                    assert s.queue.isEmpty():s.queue.size();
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
            s.playback.close();app.session=null;s.end();m.discardUnstarted();
        }
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsMuteTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                Conduit app;
                try{app=new Conduit();}catch(Exception e){throw new RuntimeException(e);}
                try{
                    repeatedRestoration(app);
                    for(var mode:new QuickTune.Mode[]{QuickTune.Mode.NODE,QuickTune.Mode.ASL,QuickTune.Mode.BRANDMEISTER,
                            QuickTune.Mode.TGIF,QuickTune.Mode.FREE,QuickTune.Mode.SYSTEM_X,QuickTune.Mode.ADN})
                        check(app,mode,false,false,true);
                    System.out.println("PASS AllStarLink and five DMR networks discard buffered speech on speaker replacement");
                    pitch(app);
                    delayedDecode(app);
                    for(var mode:new QuickTune.Mode[]{QuickTune.Mode.BRANDMEISTER,QuickTune.Mode.TGIF,
                            QuickTune.Mode.FREE,QuickTune.Mode.SYSTEM_X,QuickTune.Mode.ADN,QuickTune.Mode.M17,QuickTune.Mode.YSF}){
                        protocolRecovery(app,mode);
                        lateAudio(app,mode,false);
                    }
                    lateAudio(app,QuickTune.Mode.M17,true);
                    resumeAudio(app);
                    dmrAge(app);
                    blockedSpeaker(app,QuickTune.Mode.IAX);
                    blockedSpeaker(app,QuickTune.Mode.BRANDMEISTER);
                    dmr(app);
                    for(var mode:new QuickTune.Mode[]{QuickTune.Mode.TGIF,QuickTune.Mode.FREE,
                            QuickTune.Mode.SYSTEM_X,QuickTune.Mode.ADN}){
                        homebrew(app,mode,false);homebrew(app,mode,true);
                    }
                    System.out.println("PASS TGIF, FreeDMR, System X and ADN mute, sleep, original reply and repair arrival times");
                    for(var mode:new QuickTune.Mode[]{QuickTune.Mode.IAX,QuickTune.Mode.M17,
                            QuickTune.Mode.YSF,QuickTune.Mode.P25,QuickTune.Mode.ECHOLINK}){
                        check(app,mode,false,false,false);check(app,mode,true,false,false);check(app,mode,false,true,false);
                        check(app,mode,false,false,true);
                        System.out.println("PASS "+mode+" pending voice before and during Mute, short sleep, speaker replacement and fresh speech on return");
                    }
                }catch(Exception e){throw new RuntimeException(e);}
                finally{app.dispose();}
            });
        }catch(Throwable t){t.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
