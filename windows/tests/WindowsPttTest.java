package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.awt.Component;
import java.awt.event.KeyEvent;
import java.net.*;
import javax.swing.*;

public class WindowsPttTest {
    static javax.sound.sampled.TargetDataLine splitMic(long[] now,int delay){
        var type=javax.sound.sampled.TargetDataLine.class;
        int[] reads={0};
        return (javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
            new Class[]{type},(proxy,method,args)->switch(method.getName()){
                case "isOpen"->true;
                case "available"->{
                    if(reads[0]++==0)yield 2;
                    if(reads[0]==2)now[0]+=delay;
                    yield 1920;
                }
                case "read"->args[2];
                default->throw new AssertionError(method);
            });
    }
    static void delayedMic(Master m,Loop listener)throws Exception{
        for(int opening:new int[]{179,180}){
            long[] time={0};
            var guard=new MicGuard(()->1,()->time[0]);
            assert guard.read(splitMic(time,320),new byte[1920],0,1920,()->true);
            assert m.reserve();
            var gate=new Press(m,()->true,30);
            try{
                assert gate.put(new byte[27],()->{
                    if(m.transmitting())time[0]+=opening;
                    guard.verify();
                });
                assert opening==179;
            }catch(java.io.IOException failure){
                assert opening==180&&failure.getMessage().contains("timed out");
            }finally{m.endCall();m.releaseGroup();}
            listener.recv(0x911);
            if(opening==179)listener.recv(0x920);
            listener.recv(0x912);
        }
        long[] time={0};
        var guard=new MicGuard(()->1,()->time[0]);
        var mic=splitMic(time,320);
        assert guard.read(mic,new byte[1920],0,1920,()->true);
        guard.sent();time[0]=450;
        assert guard.read(mic,new byte[1920],0,1920,()->true);
        guard.beginTail();time[0]=500;assert !guard.current();
        System.out.println("PASS Windows partial microphone at 499/500 ms, header-only expiry and original tail age");
    }
    static class Reports extends Process {
        final java.io.ByteArrayInputStream pipe;
        volatile boolean live=true;
        volatile boolean blockedRead,returnedFromRead;
        boolean freeze;
        int stallAfter=-1;
        Runnable beforeClose=()->{};
        Runnable beforeDestroy=()->{};
        Reports(String text){pipe=new java.io.ByteArrayInputStream(text.getBytes(java.nio.charset.StandardCharsets.US_ASCII));}
        Reports(int... states){
            var text=new StringBuilder();
            long time=System.currentTimeMillis();
            for(int state:states)text.append("BUTTON ").append(state).append(' ').append(time).append('\n');
            pipe=new java.io.ByteArrayInputStream(text.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }
        public java.io.OutputStream getOutputStream(){return java.io.OutputStream.nullOutputStream();}
        public java.io.InputStream getInputStream(){
            return new java.io.FilterInputStream(pipe){
                public int available()throws java.io.IOException{
                    return freeze?Math.max(1,super.available()):super.available();
                }
                public int read(byte[] buf,int start,int len)throws java.io.IOException{
                    if(stallAfter>0){
                        int chunk=stallAfter;stallAfter=0;
                        return super.read(buf,start,Math.min(chunk,len));
                    }
                    if(stallAfter==0){
                        stallAfter=-1;
                        try{Thread.sleep(360);}
                        catch(InterruptedException stopped){throw new java.io.InterruptedIOException();}
                    }
                    if(!freeze||pipe.available()!=0)return super.read(buf,start,len);
                    blockedRead=true;
                    long end=Master.now()+2400;
                    while(live&&Master.now()<end){
                        java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
                        Thread.interrupted(); // Simulate a synchronous native pipe read.
                    }
                    returnedFromRead=true;
                    return -1;
                }
                public void close()throws java.io.IOException{beforeClose.run();super.close();}
            };
        }
        void awaitExit(){
            long end=Master.now()+1000;
            while(live&&Master.now()<end)java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
            assert !live;
        }
        public java.io.InputStream getErrorStream(){return java.io.InputStream.nullInputStream();}
        public int waitFor(){return 0;}
        public int exitValue(){if(live)throw new IllegalThreadStateException();return 0;}
        public void destroy(){beforeDestroy.run();live=false;}
    }
    // The UI remains blocked throughout. Feed the actual helper parser and
    // watchdog, without letting EOF or process cleanup cancel the tail for us.
    static void readerRekey(Conduit app)throws Exception{
        assert SwingUtilities.isEventDispatchThread();
        var button=app.accessory;
        var s=app.session=new Session(app,false);
        s.active=s.online=s.transmitting=true;
        int cases=0;
        try{
            for(String transport:new String[]{"FF01","FFE1","BEEF","BUTTON","HID"})
            for(int chunk:new int[]{1024,7,1})for(boolean separate:new boolean[]{true,false}){
                boolean hid=transport.equals("HID"),controller=hid||transport.equals("BUTTON");
                boolean tid=transport.startsWith("FF");
                var input=controller?TalkHold.Input.CONTROLLER:tid?TalkHold.Input.TID:TalkHold.Input.AINA;
                button.close();button.source=input;button.testing=false;button.enabledAt=0;
                button.downs=button.ups=0;
                int ticket=button.generation;
                try(var channel=new java.io.PipedInputStream();var writer=new java.io.PipedOutputStream(channel)){
                    Reports helper=new Reports(""){
                        @Override public java.io.InputStream getInputStream(){
                            return new java.io.FilterInputStream(channel){
                                @Override public int read(byte[] bytes,int off,int len)throws java.io.IOException{
                                    return super.read(bytes,off,Math.min(chunk,len));
                                }
                            };
                        }
                    };
                    Thread monitor=Thread.ofPlatform().daemon().start(()->button.listen(helper,ticket,tid,hid));
                    try{
                        long time=System.currentTimeMillis()-20;
                        String header=controller?"":(tid?"":"INITIAL 0\n")+"READY "+transport+" "+time+"\n";
                        String key=controller?transport+" ":"KEY ";
                        String down=key+(controller?"7 ":"1 ");
                        String up=key+"0 ";
                        String repeat=transport.equals("BEEF")?"KEY 129 ":down;
                        long edge=button.edgeNumber;
                        feed(writer,header+up+(time+1)+"\n"+down+(time+2)+"\n"+repeat+(time+3)+"\n");
                        awaitEdge(button,edge+1,monitor);
                        button.owner=s;
                        s.hold.start(input,System.nanoTime(),30);
                        assert s.hold.live(System.nanoTime());
                        String release=repeat+(time+4)+"\n"+up+(time+5)+"\n";
                        String press=down+(time+6)+"\n"+repeat+(time+7)+"\n";
                        if(separate){
                            feed(writer,release);
                            awaitEdge(button,edge+2,monitor);
                            assert !s.hold.live(System.nanoTime())&&s.canFinishVoice():transport;
                            feed(writer,press);
                        }else feed(writer,release+press);
                        awaitEdge(button,edge+3,monitor);
                        assert !s.canFinishVoice()&&!s.hold.canDrain():transport+" stale tail";
                        assert button.physical&&button.owner==null&&button.downs==2&&button.ups==1;
                        assert monitor.isAlive()&&!button.testing;
                        // A repeat must leave the new owner alone.
                        button.owner=s;s.hold.start(input,System.nanoTime(),30);
                        feed(writer,repeat+(time+8)+"\n"+up+(time+9)+"\n");
                        awaitEdge(button,edge+4,monitor);
                        assert !button.physical&&button.downs==2&&button.ups==2&&s.canFinishVoice();
                        cases++;
                    }finally{
                        helper.live=false;
                        monitor.join(1500);
                        assert !monitor.isAlive();
                        button.close();
                    }
                }
            }
        }finally{s.hold.stop();s.transmitting=false;app.session=null;}
        System.out.println("PASS "+cases+" stalled UI re-keys through TID FF01/FFE1, AINA, controller and HID readers");
    }
    static void feed(java.io.OutputStream out,String data)throws java.io.IOException{
        out.write(data.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        out.flush();
    }
    static void awaitEdge(Accessory button,long edge,Thread monitor)throws Exception{
        long limit=System.nanoTime()+1_000_000_000L;
        while(button.edgeNumber<edge&&monitor.isAlive()&&System.nanoTime()<limit)Thread.sleep(1);
        synchronized(button){
            assert monitor.isAlive()&&button.edgeNumber==edge:button.source+" "+button.edgeNumber+" expected "+edge;
        }
    }
    static void subscription(Accessory control,boolean tid)throws Exception{
        var ticks=new java.util.ArrayDeque<>(java.util.List.of(105L,120L,120L,120L));
        var delayed=new Accessory.Reports(tid);
        if(!tid)delayed.accept("INITIAL 0",0);
        delayed.notification("KEY 0",900,5,5);
        assert delayed.notification("KEY 1",1000,105,105)==BleMask.Edge.PRESS;
        long release=Accessory.Reports.eventTime(1000,ticks::remove,()->1015L);
        assert release==105&&delayed.notification("KEY 0",1000,release,120)==BleMask.Edge.RELEASE;
        try{
            var clock=new java.util.concurrent.atomic.AtomicLong(105);
            Accessory.Reports.eventTime(1000,clock::incrementAndGet,()->1015L);
            throw new AssertionError("Unstable button clock accepted");
        }catch(java.io.IOException expected){}
        for(int skew:new int[]{0,1,2}){
            var reports=new Accessory.Reports(tid);
            if(!tid)reports.accept("INITIAL 0",0);
            reports.notification("KEY 0",900,5,5);
            assert reports.notification("KEY 1",1000,105,105)==BleMask.Edge.PRESS;
            assert reports.notification(tid?"KEY 0":"KEY 128",1000,105-skew,106)==BleMask.Edge.RELEASE;
            reports.notification("KEY 0",1100,205,205);
            assert reports.notification("KEY 1",1200,305,305)==BleMask.Edge.PRESS;
            assert reports.notification("KEY 0",1199,304,306)==BleMask.Edge.LOST;
            reports.notification("KEY 0",1300,405,405);
            assert reports.notification("KEY 1",1400,505,505)==BleMask.Edge.PRESS;
            long timeout=tid?BleMask.TID_LIMIT_MS:BleMask.LIMIT;
            assert reports.notification("KEY 0",1400+timeout-1,504+timeout,505+timeout)==BleMask.Edge.LOST;
        }
        String ready=tid?"READY FF01 #\n":"READY BEEF #\n";
        String tap="KEY 1 @\nKEY 0 @\n";
        String initial=tid?"":"INITIAL 0\n";
        for(String service:tid?new String[]{ready,"READY FFE1 #\n"}:new String[]{ready})
        for(boolean sameTick:new boolean[]{false,true})
        for(boolean prior:new boolean[]{false,true})
        for(boolean fresh:new boolean[]{false,true}){
            control.close();
            control.source=tid?TalkHold.Input.TID:TalkHold.Input.AINA;
            control.downs=control.ups=0;
            long now=System.currentTimeMillis();
            String previous=prior?"KEY 0 "+(now-9)+"\nKEY 1 "+(now-8)+"\n":"";
            // GATT callbacks can share a millisecond. Once up is observed,
            // neither a tied down nor its next heartbeat is a new press.
            String tied=(tid?"KEY 0 ":"KEY 128 ")+(now-6)+"\nKEY 1 "+(now-6)+"\n"+
                (tid?"KEY 1 ":"KEY 129 ")+(now-5)+"\n";
            // GATT can queue a press callback behind the matching release.
            // Neither a late down nor another older neutral may roll time back.
            String reordered="KEY 0 "+(now-4)+"\nKEY 0 "+(now-7)+"\nKEY 1 "+(now-6)+"\n";
            String neutral=sameTick?"KEY 0 "+(now-3)+"\n":"";
            String next=fresh?neutral+tap.replace("@",""+now):"";
            control.listen(new Reports(initial+service.replace("#",""+(now-10))+previous+
                (sameTick?tied:reordered)+next),control.generation,tid);
            int count=(prior?1:0)+(fresh?1:0);
            assert control.downs==count&&control.ups==count&&control.ready==(count>0):
                control.source+" delayed down after release, same tick "+sameTick+" downs "+control.downs+" ups "+control.ups;
        }
        for(String early:new String[]{tap+ready,"KEY 1 @\n"+ready+tap,ready+"KEY 1 ~\n"+tap,ready+tap.replace("@","#")}){
            for(boolean fresh:new boolean[]{false,true}){
                control.close();
                control.source=tid?TalkHold.Input.TID:TalkHold.Input.AINA;
                control.downs=control.ups=0;
                long now=System.currentTimeMillis();
                // The independent test tap must follow the setup release
                // in source time, even if all callbacks arrive together.
                var pipe=new Reports((initial+early.replace("@",""+(now-2))+(fresh?tap:"")).replace("@",""+now)
                    .replace("#",""+(now-10)).replace("~",""+(now-20)));
                control.listen(pipe,control.generation,tid);
                int count=fresh?1:0;
                assert control.ready==fresh&&control.downs==count&&control.ups==count:
                    control.source+" counted a pre-subscription tap or lost the fresh tap";
                assert !control.physical&&control.testing&&control.owner==null;
            }
        }
        // GATT supplies an immutable source timestamp. Block the helper pipe
        // after subscription and before the parser sees the complete edge.
        for(int split:new int[]{0,5}){
            control.close();
            control.source=tid?TalkHold.Input.TID:TalkHold.Input.AINA;
            control.downs=control.ups=0;
            long now=System.currentTimeMillis();
            String prefix=initial+ready.replace("#",""+(now-10))+"KEY 0 "+(now-5)+"\n";
            var stalled=new Reports(prefix+tap.replace("@",""+now));
            stalled.stallAfter=prefix.length()+split;
            control.listen(stalled,control.generation,tid);
            assert stalled.stallAfter==-1&&control.downs==0&&control.ups==0&&!control.ready;
            assert !control.physical&&control.testing&&control.owner==null;
        }
        System.out.println("PASS "+control.source+" rejected 360 ms stalls before and within button reports");
        for(String invalid:new String[]{tid?"BEEF":"FFE1",tid?"FFE1":"BEEF"}){
            control.close();
            control.downs=control.ups=0;
            long now=System.currentTimeMillis();
            long stamp=invalid.equals(tid?"FFE1":"BEEF")?now-1000:now-1;
            var pipe=new Reports(initial+"READY "+invalid+" "+stamp+"\n"+tap.replace("@",""+now));
            control.listen(pipe,control.generation,tid);
            assert !control.ready&&control.downs==0&&control.ups==0:"wrong service or stale readiness accepted";
        }
        control.close();
    }
    static void controllers()throws Exception{
        assert Accessory.hid("H HID-1234-ABCD-10001")&&!Accessory.hid("H HID-1234-ABCD-10001 extra");
        for(int key=1;key<=128;key++){
            var h=new ControllerButton();
            assert h.hid(-2,0)==BleMask.Edge.NONE&&!h.neutral;
            assert h.hid(key,10)==BleMask.Edge.PRESS;
            assert h.hid(key,20)==BleMask.Edge.NONE;
            assert h.hid(0,30)==BleMask.Edge.RELEASE;
            assert h.hid(key,40)==BleMask.Edge.PRESS;
            try{h.hid(-2,50);throw new AssertionError();}catch(java.io.IOException expected){}
            var b=new ControllerButton();
            assert b.sample(key,0)==BleMask.Edge.NONE;
            assert b.sample(0,10)==BleMask.Edge.NONE;
            assert b.sample(-1,20)==BleMask.Edge.NONE;
            assert b.sample(key,30)==BleMask.Edge.NONE&&b.number==0;
            assert b.sample(0,40)==BleMask.Edge.NONE;
            assert b.sample(key,50)==BleMask.Edge.PRESS&&b.number==key;
            for(int n=1;n<=610;n++)assert b.sample(key,50+n*100)==BleMask.Edge.NONE;
            assert b.sample(0,61100)==BleMask.Edge.RELEASE;
            assert b.sample(1+key%128,61200)==BleMask.Edge.NONE;
            assert b.sample(key,61300)==BleMask.Edge.NONE;
            b.sample(0,61400);
            assert b.sample(key,61500)==BleMask.Edge.PRESS;
            assert b.sample(-1,61600)==BleMask.Edge.LOST;
            b.check(62050);
            try{b.sample(0,62051);throw new AssertionError();}catch(java.io.IOException expected){}
        }
        System.out.println("PASS controller neutral training, 61 s holds, conflicts and stalled reports");
    }
    static boolean space(Conduit a,Component focus,boolean down){
        return a.radioKey(new KeyEvent(a,down?KeyEvent.KEY_PRESSED:KeyEvent.KEY_RELEASED,
            System.currentTimeMillis(),0,KeyEvent.VK_SPACE,' '),true,focus);
    }
    static void guidedRecording(Conduit a)throws Exception{
        var d=a.desk;var settings=d.settings;var audio=a.audioTests;
        // Hold route discovery behind a barrier. Never open the real microphone.
        var gate=new java.util.concurrent.CountDownLatch(1);
        var original=audio.capture.guard;
        audio.capture.guard=()->{gate.await();throw new java.io.IOException("Cancelled fixture");};
        try{
            a.setupOpen=true;d.showPage(3);settings.advance();settings.advance();
            long beforeEntry=System.currentTimeMillis();
            settings.setSelectedComponent(audio);
            assert !a.radioKey(new KeyEvent(a,KeyEvent.KEY_PRESSED,beforeEntry,0,KeyEvent.VK_SPACE,' '),true,audio.record);
            assert !space(a,audio.record,true)&&!audio.capturing;
            assert !space(a,audio.record,false);
            Thread.sleep(10);
            assert !space(a,a.station.call,true)&&!space(a,a.station.call,false);
            assert space(a,audio.record,true):"Setup rejected focused local Record";
            assert audio.capturing&&audio.held&&!d.check.recording&&a.session==null;
            int ticket=audio.generation;
            assert space(a,audio.record,true)&&ticket==audio.generation;
            assert space(a,settings.next,false)&&!audio.held;
            audio.stop();
            assert space(a,audio.record,true)&&audio.held;
            a.releaseLocal();assert !audio.held;
            assert space(a,audio.record,false);
            settings.back.doClick(0);
            assert a.setupOpen&&settings.stage==2&&settings.title.getText().equals("Sound")&&!audio.capturing;
            assert !space(a,d.radio,true)&&!space(a,d.radio,false)&&!a.canTune();
            a.connect();assert a.session==null;
        }finally{
            audio.leave();audio.capture.guard=original;gate.countDown();settings.endGuide();d.showPage(0);
        }
        System.out.println("PASS guided local recording, repeat, focus loss, Sound return and radio lock");
    }
    static void stalledDispatcher(){
        Hotkey.localWindow();Hotkey.primaryDown();Hotkey.mouseCapture();
        var hold=new TalkHold();
        for(var input:TalkHold.Input.values()){
            long[] foreground={42};boolean[] down={true};
            if(input!=TalkHold.Input.SPACE&&input!=TalkHold.Input.MOUSE){
                assert TalkHold.Local.capture(input)==null;
                hold.start(input,0,30);hold.leaveWindow();assert hold.live(1);hold.stop();
                continue;
            }
            var check=new TalkHold.Local(42,()->foreground[0],()->down[0]);
            hold.start(input,0,30,check);assert hold.live(1);
            down[0]=false;assert !hold.live(2)&&hold.canDrain();
            down[0]=true;assert !hold.live(3);
            foreground[0]=0;assert !hold.canDrain();
            foreground[0]=42;hold.start(input,0,30,check);
            foreground[0]=43;assert !hold.live(4)&&!hold.canDrain();
            foreground[0]=42;assert !hold.live(5);
            hold.start(input,0,30,check);hold.leaveWindow();assert !hold.live(6)&&!hold.canDrain();
        }
        long[] capture={12};boolean[] primary={true};
        var mouse=new TalkHold.Local(42,()->42,()->primary[0],12,()->capture[0]);
        for(long other:new long[]{0,13}){
            capture[0]=12;hold.start(TalkHold.Input.MOUSE,0,30,mouse);assert hold.live(1);
            capture[0]=other;assert !hold.live(2)&&!hold.canDrain();
            capture[0]=12;assert !hold.live(3);
        }
        hold.start(TalkHold.Input.MOUSE,0,30,mouse);
        primary[0]=false;capture[0]=0;assert !hold.live(1)&&hold.canDrain();
        System.out.println("PASS stalled UI, mouse capture loss and transfer, physical release, foreground switch and independent background inputs");
    }
    static void delayedLocal(Conduit a,Session s)throws Exception{
        var d=a.desk;
        d.showPage(0);assert a.ptt.isEnabled()&&!s.link.connected;
        long wall=System.currentTimeMillis(),elapsed=Master.now();
        var tid=new Accessory.Reports(true);
        assert tid.notification("KEY 0",100,elapsed-1,elapsed-1)==BleMask.Edge.NONE;
        Object beforeMute=s.pressTicket();assert beforeMute!=null;
        d.mute();Thread.sleep(25);d.mute();
        Thread.sleep(10);
        long restored=Master.now();
        assert restored-elapsed<300:"fixture exceeded input timeout";
        assert !s.acceptsPress(beforeMute);
        assert tid.notification("KEY 1",101,elapsed,restored)==BleMask.Edge.PRESS;
        assert s.elapsedPressTicket(elapsed)==null;
        assert s.elapsedPressTicket(restored)!=null;
        assert tid.notification("KEY 1",102,restored,restored)==BleMask.Edge.NONE;
        assert tid.notification("KEY 0",103,restored,restored)==BleMask.Edge.RELEASE;
        Thread.sleep(5);
        long fresh=Master.now();
        assert tid.notification("KEY 1",104,fresh,fresh)==BleMask.Edge.PRESS;
        assert s.elapsedPressTicket(fresh)!=null;
        assert tid.notification("KEY 0",105,fresh,fresh)==BleMask.Edge.RELEASE;
        System.out.println("PASS TID queued down, repeat, release and re-key across brief mute");
        assert s.localPressTicket(wall)==null&&s.elapsedPressTicket(elapsed)==null;
        assert s.localPressTicket(wall-500)==null&&s.localPressTicket(wall+5000)==null;
        for(var owner:TalkHold.Input.values()){
            Object pending=s.pressTicket();assert pending!=null;
            s.hold.start(owner,System.nanoTime(),30);s.transmitting=true;
            wall=System.currentTimeMillis();elapsed=Master.now();
            assert s.pressTicket()==null;
            s.finishTransmission();
            assert !s.acceptsPress(pending)&&s.localPressTicket(wall)==null&&s.elapsedPressTicket(elapsed)==null;
            assert !s.hold.live(System.nanoTime())&&s.acceptsPress();
        }
        System.out.println("PASS older presses cannot key after any previous Windows PTT owner");
        // A valid press stops replay even before checking the native keys.
        // A queued press must leave it alone. The fixture radio is unkeyable.
        var opening=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var closed=new java.util.concurrent.CountDownLatch(1);
        var endpoint=new WindowsRecoveryTest.Endpoint();
        endpoint.closing=closed::countDown;
        a.replayAudio.play(()->new byte[320],()->{
            assert !SwingUtilities.isEventDispatchThread();
            opening.countDown();
            try{release.await(3,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException e){throw new AssertionError(e);}
            return endpoint.line();
        });
        assert opening.await(1,java.util.concurrent.TimeUnit.SECONDS);
        a.resumeSpace(false);
        assert a.radioKey(new KeyEvent(a,KeyEvent.KEY_PRESSED,wall,0,KeyEvent.VK_SPACE,' '),true,d.radio);
        assert a.keyHeld&&space(a,d.radio,true)&&a.replayAudio.active();
        assert space(a,d.radio,false);
        a.press(TalkHold.Input.MOUSE,wall);
        assert a.replayAudio.active()&&!s.transmitting;
        Thread.sleep(25);
        assert s.elapsedPressTicket(Master.now())!=null&&s.localPressTicket(System.currentTimeMillis())!=null;
        assert space(a,d.radio,true)&&space(a,d.radio,false);
        assert !a.replayAudio.active()&&!s.transmitting;
        release.countDown();
        assert closed.await(1,java.util.concurrent.TimeUnit.SECONDS)&&endpoint.accepted==0;
        var checking=new java.util.concurrent.CountDownLatch(1);
        var finishCheck=new java.util.concurrent.CountDownLatch(1);
        var flushed=new java.util.concurrent.CountDownLatch(1);
        var test=new WindowsRecoveryTest.Endpoint();
        test.flush=flushed::countDown;
        test.query=()->{
            checking.countDown();
            try{finishCheck.await(3,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException e){throw new AssertionError(e);}
        };
        a.replayAudio.testSpeakers(test::line);
        try{
            assert checking.await(1,java.util.concurrent.TimeUnit.SECONDS);
            assert a.replayAudio.testing()&&space(a,d.radio,true)&&space(a,d.radio,false);
            assert !a.replayAudio.active()&&!s.transmitting;
        }finally{finishCheck.countDown();}
        assert flushed.await(1,java.util.concurrent.TimeUnit.SECONDS)&&test.accepted==0;
        System.out.println("PASS fresh Space cancels a pending speaker test before its first sample");
        System.out.println("PASS queued mouse, Space and key repeat leave replay alone across mute and unmute, fresh Space accepted");
    }
    static void deviceSelection(Conduit a){
        var names=java.util.List.of("Headset (TID-MICAA11CC)","Microphone (2- TID-MIC123456)");
        assert Accessory.endpoint(names,names.get(0),"123456").equals("found");
        assert Accessory.endpoint(names,names.get(0),"aa11cc").equals("selected");
        assert Accessory.endpoint(names,names.get(1),"BBBBBB").equals("not found");
        assert Accessory.endpoint(java.util.List.of("TID MIC"),"TID MIC","BBBBBB").contains("verify ID");
        assert Accessory.endpoint(java.util.List.of(),"TID-MIC123456","123456").equals("not found");
        var c=a.accessory;
        a.desk.openAccessory();
        int old=c.generation;
        c.close();
        String paired="T TID-MIC123456 P"+"A".repeat(64);
        String other="T TID-MIC123456 P"+"A".repeat(63)+"B";
        String nearby="A ASBABCDEF R001122334455";
        String second="A ASBABCDEF B001122334455";
        c.discovered(old,paired);
        for(String invalid:new String[]{"T TID-MIC123456","T ASBABCDEF P"+"A".repeat(64),nearby+" extra","A ASBABCDEF 1"})
            c.discovered(c.generation,invalid);
        assert c.devices.getItemCount()==0;
        var labels=new java.util.HashSet<String>();
        for(String choice:new String[]{paired,other,nearby,second}){
            c.discovered(c.generation,choice);c.discovered(c.generation,choice);
            assert labels.add(Accessory.deviceLabel(choice));
        }
        assert c.devices.getItemCount()==4&&paired.equals(c.devices.getSelectedItem());
        assert Accessory.deviceLabel(paired).contains("Paired")&&Accessory.deviceLabel(nearby).contains("Nearby");
        c.devices.removeAllItems();
        for(String choice:new String[]{second,nearby,other,paired}){
            c.discovered(c.generation,choice);c.devices.setSelectedItem(choice);
            String label=Accessory.deviceLabel(choice);
            assert labels.remove(label)&&!label.contains(choice.split(" ")[2]);
            assert c.devices.getAccessibleContext().getAccessibleName().equals("PTT device · "+label);
            var cell=c.devices.getRenderer().getListCellRendererComponent(new JList<String>(),choice,0,false,false);
            assert cell.getAccessibleContext().getAccessibleName().equals(label);
        }
        assert labels.isEmpty();
        var first=new Reports("");c.child=first;c.connectedChoice=paired;c.ready=true;c.use.setEnabled(true);
        int ticket=c.generation;
        var blocked=new java.util.concurrent.CountDownLatch(1);
        var entered=new java.util.concurrent.CountDownLatch(1);
        first.beforeDestroy=()->{
            entered.countDown();
            try{assert blocked.await(2,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException e){throw new AssertionError(e);}
        };
        try{
            c.devices.setSelectedItem(other);c.use.doClick(0);assert c.testing&&c.onPage();
            assert entered.await(1,java.util.concurrent.TimeUnit.SECONDS)&&first.live&&c.child==null;
        }catch(InterruptedException e){throw new AssertionError(e);}
        finally{blocked.countDown();}
        first.awaitExit();
        assert !first.isAlive()&&c.generation!=ticket&&!c.use.isEnabled()&&!c.ready&&c.child==null;
        c.devices.setSelectedItem(paired);c.use.doClick(0);assert c.testing&&!c.ready;
        for(boolean home:new boolean[]{true,false}){
            var pending=new Reports("");c.child=pending;c.connectedChoice=paired;c.ready=true;c.use.setEnabled(true);
            if(home)a.desk.showPage(0);else a.desk.settings.select("Sound");
            pending.awaitExit();
            assert !pending.isAlive()&&!c.use.isEnabled()&&!c.ready&&c.testing;
            a.desk.openAccessory();c.use.doClick(0);assert c.testing&&c.onPage();
        }
        c.child=new Reports("");c.connectedChoice=paired;c.ready=true;c.use.setEnabled(true);
        c.use.doClick(0);assert !c.testing&&a.desk.page==0&&!c.devices.isEnabled();
        c.find();c.open();assert !c.testing&&c.child.isAlive();
        c.close();c.devices.removeAllItems();
        System.out.println("PASS duplicate BLE names, paired and nearby identities, stale results and off-page actions");
    }
    static void waitUi(java.util.function.BooleanSupplier condition)throws Exception{
        long end=Master.now()+4000;
        while(!condition.getAsBoolean()){
            assert Master.now()<end:"PTT recovery timed out";
            Thread.sleep(4);dispatchPending();
        }
    }
    static void fireRetry(javax.swing.Timer timer){
        timer.stop();
        timer.getActionListeners()[0].actionPerformed(new java.awt.event.ActionEvent(timer,0,"retry"));
    }
    static void helperStartup(Conduit app)throws Exception{
        var c=app.accessory;
        var original=c.helperLauncher;
        String aina="A ASBABCDEF R001122334455",hid="H HID-0123-4567-89";
        app.desk.openAccessory();
        c.devices.addItem(aina);c.devices.addItem(hid);
        try{
            for(String action:new String[]{"leave","switch","disconnect","timeout","retry"}){
                c.devices.setSelectedItem(aina);
                var started=new java.util.concurrent.CountDownLatch(1);
                var resume=new java.util.concurrent.CountDownLatch(1);
                var late=new Reports("");
                c.helperLauncher=value->{
                    assert !SwingUtilities.isEventDispatchThread()&&value.equals(aina);
                    started.countDown();
                    try{assert resume.await(4,java.util.concurrent.TimeUnit.SECONDS);}
                    catch(InterruptedException e){throw new java.io.InterruptedIOException();}
                    return late;
                };
                if(action.equals("retry")){
                    c.connectedChoice=aina;c.source=TalkHold.Input.AINA;
                    c.disconnected(c.generation,true,"Lost");
                    fireRetry(c.recovery.timer);
                }else c.open();
                try{
                    assert started.await(2,java.util.concurrent.TimeUnit.SECONDS);
                    var deadline=c.opening;
                    assert deadline.getInitialDelay()==10_000&&deadline.isRunning()&&c.testing&&!c.ready;
                    switch(action){
                        case "leave"->app.desk.showPage(0);
                        case "switch"->c.devices.setSelectedItem(hid);
                        case "disconnect"->c.close();
                        default->fireRetry(deadline);
                    }
                    assert c.child==null&&c.opening==null&&!deadline.isRunning();
                    if(action.equals("retry")){
                        assert c.recovery.timer.getInitialDelay()==2000&&c.needsRetest;
                        c.close();
                    }else if(action.equals("timeout"))assert c.status.getText().contains("timed out");
                    else if(action.equals("leave"))app.desk.openAccessory();
                    if(action.equals("switch")){
                        var replacement=new Reports("HID -2 "+System.currentTimeMillis()+"\n");
                        replacement.freeze=true;
                        c.helperLauncher=value->{assert hid.equals(value);return replacement;};
                        c.open();
                        waitUi(()->c.child==replacement);
                        fireRetry(deadline);
                        assert c.child==replacement&&replacement.isAlive();
                    }
                }finally{resume.countDown();}
                waitUi(()->!late.isAlive());
                assert c.testing&&!c.ready&&c.owner==null;
                if(action.equals("switch"))assert c.child!=null&&c.child.isAlive();
                c.close();
            }
            // Repeated clicks cannot accumulate blocked native startup threads.
            c.devices.setSelectedItem(aina);
            var first=new java.util.concurrent.CountDownLatch(1);
            var second=new java.util.concurrent.CountDownLatch(1);
            var release=new java.util.concurrent.CountDownLatch(1);
            var calls=new java.util.concurrent.atomic.AtomicInteger();
            Reports[] stuck={new Reports(""),new Reports("")};
            c.helperLauncher=value->{
                int index=calls.getAndIncrement();
                (index==0?first:second).countDown();
                try{assert release.await(4,java.util.concurrent.TimeUnit.SECONDS);}
                catch(InterruptedException e){throw new java.io.InterruptedIOException();}
                return stuck[index];
            };
            try{
                c.open();assert first.await(1,java.util.concurrent.TimeUnit.SECONDS);
                c.open();assert second.await(1,java.util.concurrent.TimeUnit.SECONDS);
                for(int n=0;n<32;n++)c.open();
                assert calls.get()==2&&c.child==null&&c.opening==null&&c.testing;
                assert c.status.getText().contains("busy");
            }finally{release.countDown();}
            waitUi(()->!stuck[0].isAlive()&&!stuck[1].isAlive());
            c.helperLauncher=value->{throw new java.io.IOException("simulated startup failure");};
            c.open();
            waitUi(()->c.opening==null);
            assert c.status.getText().contains("unavailable")&&c.child==null&&!c.ready;
        }finally{c.helperLauncher=original;c.close();c.devices.removeAllItems();app.desk.showPage(0);}
        System.out.println("PASS stalled PTT startup, leave, device switch, disconnect, timeout, BLE retry, late disposal and 32 blocked repeat attempts");
    }
    static void retryButton(Conduit a)throws Exception{
        var c=a.accessory;
        var original=c.helperLauncher;
        try{
            for(boolean tid:new boolean[]{true,false}){
                var choice=tid?"T TID-MIC123456 P"+"A".repeat(64):"A ASBABCDEF R001122334455";
                var duplicate=choice.substring(0,choice.length()-1)+"B";
                c.devices.addItem(choice);c.devices.addItem(duplicate);
                c.source=tid?TalkHold.Input.TID:TalkHold.Input.AINA;
                c.connectedChoice=choice;c.testing=false;
                var launches=new java.util.concurrent.atomic.AtomicInteger();
                Accessory.Launcher available=value->{
                    assert choice.equals(value)&&!SwingUtilities.isEventDispatchThread();
                    launches.incrementAndGet();
                    var fake=new Reports((tid?"READY FFE1 ":"INITIAL 0\nREADY BEEF ")+System.currentTimeMillis()+"\n");
                    fake.freeze=true;
                    return fake;
                };
                c.helperLauncher=available;
                c.disconnected(c.generation,true,"Button disconnected");
                var pending=c.recovery;
                assert pending.timer.getInitialDelay()==1000&&c.testing&&c.needsRetest;
                assert a.desk.retest.getText().contains("reconnecting");
                waitUi(()->pending.subscribed);
                assert launches.get()==1&&a.desk.retest.getText().contains("reconnected");
                c.event(c.generation,true,true);c.event(c.generation,false,true);
                c.event(c.generation,true,true);
                a.desk.retest.doClick(0);assert c.onPage();
                Thread.sleep(4);
                c.event(c.generation,true,true);c.event(c.generation,false,true);dispatchPending();
                assert !c.ready&&!c.use.isEnabled()&&c.downs==0&&c.ups==0;
                // A delayed pre-entry report and its post-entry repeats
                // must also wait for a real release and a fresh tap.
                for(long stamp:new long[]{c.testSince-1,c.testSince}){
                    c.event(c.generation,true,true,stamp);
                    for(int n=0;n<8;n++)c.event(c.generation,true,true);
                    c.event(c.generation,false,true);dispatchPending();
                    assert !c.ready&&!c.use.isEnabled()&&c.downs==0&&c.ups==0;
                }
                c.event(c.generation,true,true);c.event(c.generation,false,true);dispatchPending();
                assert c.ready&&c.use.isEnabled()&&c.testing&&c.owner==null;
                c.use.doClick(0);
                assert !c.testing&&!c.needsRetest&&c.recovery==null&&a.desk.page==0;
                c.disconnected(c.generation,true,"Button disconnected");
                var stale=c.recovery.timer;
                c.devices.setSelectedItem(duplicate);
                fireRetry(stale);
                assert c.recovery==null&&c.child==null&&!stale.isRunning();
                c.devices.setSelectedItem(choice);c.connectedChoice=choice;
                c.helperLauncher=value->{launches.incrementAndGet();throw new java.io.IOException("Offline");};
                c.disconnected(c.generation,true,"Button disconnected");
                int limit=tid?5:3;
                for(int n=0;n<limit;n++){
                    var timer=c.recovery.timer;
                    assert timer.getInitialDelay()==(1000<<n);
                    int ticket=c.generation;
                    fireRetry(timer);fireRetry(timer);
                    waitUi(()->ticket!=c.generation);
                    assert launches.get()==n+2;
                }
                var exhausted=c.recovery;
                assert exhausted.exhaustedAt>=0&&c.testing&&c.needsRetest&&!c.use.isEnabled();
                long loss=exhausted.exhaustedAt;
                c.foreground(loss+59_999);
                assert exhausted.timer==null&&launches.get()==limit+1;
                c.foreground(loss+60_000);
                var probe=exhausted.timer;
                for(int j=1;j<=12;j++)c.foreground(loss+60_000+j);
                assert probe!=null&&probe==exhausted.timer&&probe.getInitialDelay()==0;
                c.background();
                waitUi(()->exhausted.exhaustedAt>=0);
                assert launches.get()==limit+2&&exhausted.timer==null&&exhausted.attempts==limit;
                // A late disconnect may run after the focus event, including
                // a second focus loss while the callback was still queued.
                long at=Master.now();
                exhausted.exhaustedAt=-1;
                c.foreground(at);
                c.background();
                c.disconnected(c.generation,false,"late",at-60_000);
                assert exhausted.timer==null;
                exhausted.exhaustedAt=-1;
                c.foreground(at);
                c.disconnected(c.generation,false,"late",at-60_000);
                assert exhausted.timer!=null&&exhausted.timer.getInitialDelay()==0;
                c.background();
                waitUi(()->exhausted.exhaustedAt>=0);
                assert launches.get()==limit+3&&exhausted.timer==null;
                c.helperLauncher=available;
                c.foreground(exhausted.exhaustedAt+60_000);
                c.background();
                waitUi(()->exhausted.subscribed);
                assert launches.get()==limit+4&&c.needsRetest&&c.testing&&!c.ready;
                c.event(c.generation,true,true);c.event(c.generation,false,true);
                dispatchPending();
                assert !c.use.isEnabled()&&c.owner==null&&!c.ready&&c.downs==0;
                c.close();
                // Closing while Windows is opening the helper must retire
                // its late result without attaching it to another selection.
                var late=new Reports("");
                var opening=new java.util.concurrent.CountDownLatch(1);
                var unblock=new java.util.concurrent.CountDownLatch(1);
                c.helperLauncher=value->{
                    opening.countDown();
                    try{assert unblock.await(3,java.util.concurrent.TimeUnit.SECONDS);}
                    catch(InterruptedException e){throw new java.io.InterruptedIOException();}
                    return late;
                };
                c.connectedChoice=choice;
                c.disconnected(c.generation,true,"Button disconnected");
                fireRetry(c.recovery.timer);
                try{
                    assert opening.await(2,java.util.concurrent.TimeUnit.SECONDS);
                    c.close();
                }finally{unblock.countDown();}
                waitUi(()->!late.isAlive());
                assert c.recovery==null&&c.child==null&&c.testing&&!c.ready;
                c.devices.removeAllItems();
            }
        }finally{c.helperLauncher=original;c.close();a.desk.showPage(0);}
        System.out.println("PASS BLE exact identity, bounded retries, off-page hold, fresh tap and explicit enable");
    }
    static void micAttempt(Conduit app,String name,java.util.concurrent.Callable<javax.sound.sampled.TargetDataLine> source)throws Exception{
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        s.link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[]{1},s,false);
        try{
            s.link.connected=true;
            s.link.acknowledge(Master.now());
            assert s.link.unlockGroup(91,30,true)&&s.link.reserve();
            s.online=s.transmitting=true;
            s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            if(s.reserveMicrophone(name))
                s.captureReserved(30,0,new ReadyCue(ReadyCue.Style.NONE),source,()->new MicGuard(()->1,Master::now),0,()->0,name);
            assert !s.transmitting&&!s.hold.canDrain();
            assert !s.link.enabled():"One-shot permission survived a failed mic attempt";
            assert s.link.unlockGroup(91,30,true)&&s.link.reserve():"DMR group still reserved after mic failure";
            s.link.releaseGroup();
        }finally{s.link.discardUnstarted();}
    }
    static void boundedMicrophones(Conduit app)throws Exception{
        var limits=new MicGuard.Workers();
        for(String name:new String[]{"a","b","c","d"})assert limits.acquire(name);
        assert !limits.acquire("e");
        limits.release("b");
        assert limits.acquire("e");
        var release=new java.util.concurrent.CountDownLatch(1);
        var closing=new java.util.concurrent.CountDownLatch(1);
        var opening=new java.util.concurrent.CountDownLatch(1);
        var closer=new java.util.concurrent.atomic.AtomicReference<Thread>();
        var tasks=new java.util.ArrayList<java.util.concurrent.FutureTask<Void>>();
        var type=javax.sound.sampled.TargetDataLine.class;
        for(boolean blockOpen:new boolean[]{true,false}){
            var task=new java.util.concurrent.FutureTask<Void>(()->{
                micAttempt(app,null,()->(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(
                    type.getClassLoader(),new Class[]{type},(proxy,method,args)->{
                        String op=method.getName();
                        if(blockOpen&&op.equals("open"))opening.countDown();
                        else if(!blockOpen&&op.equals("close")){
                            closer.set(Thread.currentThread());closing.countDown();
                        }else{
                            if(op.equals("start"))assert closing.await(3,java.util.concurrent.TimeUnit.SECONDS);
                            return null;
                        }
                        assert release.await(8,java.util.concurrent.TimeUnit.SECONDS);
                        return null;
                    }));
                return null;
            });
            tasks.add(task);
            Thread.ofPlatform().daemon().start(task);
        }
        int[] opens={0};
        java.util.concurrent.Callable<javax.sound.sampled.TargetDataLine> probe=()->{
            opens[0]++;throw new javax.sound.sampled.LineUnavailableException("test");
        };
        try{
            assert opening.await(2,java.util.concurrent.TimeUnit.SECONDS);
            tasks.get(1).get(4,java.util.concurrent.TimeUnit.SECONDS);
            assert !tasks.get(0).isDone()&&closing.getCount()==0;
            for(int i=0;i<50;i++)micAttempt(app,null,probe);
            assert opens[0]==0;
            micAttempt(app,"USB",probe);
            assert opens[0]==1;
        }finally{release.countDown();}
        tasks.get(0).get(2,java.util.concurrent.TimeUnit.SECONDS);
        closer.get().join(2000);
        assert !closer.get().isAlive();
        micAttempt(app,null,probe);
        assert opens[0]==2;
        System.out.println("Bounded stalled mic open/close across reconnects, alternate input and recovery passed");
    }
    static void dispatchPending(){
        var loop=java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
        SwingUtilities.invokeLater(loop::exit);assert loop.enter();
    }
    enum Startup { SPEECH, CARRIER, RELEASE, ESCAPE }
    static void accessoryCollision(Conduit app,TalkHold.Input input,Startup action)throws Exception{
        boolean speech=action==Startup.SPEECH;
        var opening=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var returned=new java.util.concurrent.CountDownLatch(1);
        var opens=new java.util.concurrent.atomic.AtomicInteger();
        var mic=new Session.Microphone(){
            public MicGuard guard(String name)throws java.io.IOException{return new MicGuard(()->1,Master::now);}
            public javax.sound.sampled.TargetDataLine line(String name)throws Exception{
                if(opens.incrementAndGet()==1){
                    opening.countDown();
                    try{
                        assert resume.await(4,java.util.concurrent.TimeUnit.SECONDS);
                        throw new java.io.IOException("Old microphone failed");
                    }finally{returned.countDown();}
                }
                var type=javax.sound.sampled.TargetDataLine.class;
                int[] reads={0};
                return (javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                    new Class[]{type},(proxy,method,args)->switch(method.getName()){
                        case "open","start","stop","close"->null;
                        case "isOpen"->true;
                        case "available"->reads[0]==0?1920:0;
                        case "read"->{reads[0]++;yield args[2];}
                        default->throw new AssertionError(method);
                    });
            }
        };
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER,app::output,()->1,x->true,mic);
        var button=app.accessory;
        var local=InetAddress.getByName("127.0.0.1");
        try(var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},s,false);
            m.socket=peer;s.online=s.wasOnline=m.connected=true;m.acknowledge(Master.now());
            app.session=s;button.source=input;button.testing=false;
            var history=new ConnectionHistory(app);
            try{
                if(action==Startup.RELEASE){
                    for(var page:new javax.swing.JComponent[]{button,app.audioTests}){
                        for(boolean home:new boolean[]{true,false})for(boolean delayed:new boolean[]{false,true}){
                            app.desk.open(page);
                            Thread.sleep(8);
                            long at=Master.now(),wall=System.currentTimeMillis();
                            var pending=s.elapsedPressTicket(at);
                            if(!delayed)button.event(button.generation,true,true,at);
                            if(home)app.desk.showPage(0);else app.desk.settings.select("Station");
                            // A native helper can deliver the original timestamp
                            // after navigation. A held repeat still isn't a new press.
                            Thread.sleep(5);
                            if(delayed)button.event(button.generation,true,true,at);
                            dispatchPending();
                            button.event(button.generation,true,true);dispatchPending();
                            assert !s.transmitting&&opens.get()==0:input+" queued test press opened mic";
                            assert !s.acceptsPress(pending)&&s.elapsedPressTicket(at)==null&&s.localPressTicket(wall)==null;
                            button.event(button.generation,false,true);dispatchPending();
                            assert !button.physical&&opens.get()==0;
                            app.desk.showPage(0);
                        }
                    }
                    // A radio accessory is independent of desktop focus.
                    // Merely visiting an ordinary menu must not drop its hold.
                    for(int releasePage:new int[]{1,2,3}){
                        button.owner=s;button.physical=true;
                        s.hold.start(input,System.nanoTime(),30);
                        int presses=button.downs;
                        for(int page=1;page<=releasePage;page++){
                            if(page==3)app.desk.settings.select("Settings");
                            app.desk.showPage(page);
                            if(page==3)app.desk.settings.select("Sound");
                            s.hold.leaveWindow();
                            button.event(button.generation,true,true);dispatchPending();
                            assert s.hold.live(System.nanoTime())&&button.owner==s&&button.physical;
                            assert button.downs==presses&&opens.get()==0;
                        }
                        button.event(button.generation,false,true);dispatchPending();
                        assert !s.hold.live(System.nanoTime())&&!button.physical&&button.owner==null;
                        s.hold.stop();app.desk.showPage(0);
                    }
                    System.out.println("PASS "+input+" hold across Favorites, Logbook, Sound and focus loss until release");
                    button.owner=s;button.physical=true;
                    s.hold.start(input,System.nanoTime(),30);
                    assert s.hold.live(System.nanoTime());
                    app.desk.openAccessory();
                    assert !s.hold.live(System.nanoTime());
                    button.event(button.generation,false,true);dispatchPending();
                    assert button.owner==null&&!button.physical&&!s.hold.canDrain()&&opens.get()==0;
                    app.desk.showPage(0);
                    System.out.println("PASS "+input+" live hold stopped on setup entry and key-up cleared ownership");
                    System.out.println("PASS "+input+" queued test-page presses, late delivery and held repeats discarded on Home and Settings navigation");
                    Thread.sleep(60);
                    long down=Master.now();
                    Object queued=s.elapsedPressTicket(down);
                    assert queued!=null;
                    m.traffic(false);
                    long during=Master.now();
                    m.traffic(true);
                    Thread.sleep(Master.TURNAROUND_MS+100);
                    assert !s.channelBusy()&&!s.acceptsPress(queued);
                    s.talk(input,queued,()->{throw new AssertionError("Stale press reached radio reservation");});
                    assert !m.enabled()&&!s.hold.canDrain();
                    button.event(button.generation,true,true,during);
                    dispatchPending();
                    assert !m.enabled()&&!s.transmitting&&opens.get()==0:input+" accepted a press from the last caller";
                    button.event(button.generation,false,true);dispatchPending();
                    assert s.elapsedPressTicket(Master.now()-301)==null:input+" accepted expired press";
                    assert s.elapsedPressTicket(Master.now()-1001)==null:input+" accepted a second-old press";
                    assert s.elapsedPressTicket(Master.now()+1000)==null:input+" accepted future press";
                    System.out.println("PASS "+input+" delayed down 100 ms after turnaround, expired and future presses rejected");
                }
                Thread.sleep(5);
                button.event(button.generation,true,true);dispatchPending();
                assert opening.await(1,java.util.concurrent.TimeUnit.SECONDS):app.state.getText();
                history.refresh();
                assert app.desk.badge.getText().equals("End PTT")&&app.desk.txHistory.isVisible();
                assert app.desk.txHistory.getText().equals("MIC"):app.desk.txHistory.getText();
                assert app.desk.source.getText().equals("MIC");
                assert !app.desk.hint.getText().startsWith("TX")&&history.state.getText().startsWith("Opening mic");
                long start=Master.now();
                byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
                if(action==Startup.RELEASE)button.event(button.generation,false,true);
                else if(action==Startup.ESCAPE)history.escape();
                else{
                    m.voice(0x911,0,header);
                    if(speech)m.receiveSpeech(1,new byte[27],s.elapsedTimeMs());
                    m.voice(0x912,speech?2:1,header);
                }
                while(s.transmitting&&Master.now()-start<150)Thread.sleep(2);
                assert !s.transmitting&&!s.hold.canDrain():input+" still opening after "+action;
                assert button.physical==(action!=Startup.RELEASE)&&s.queue.size()==(speech?1:0);
                Thread.sleep(Master.TURNAROUND_MS+15);
                if(button.physical)button.event(button.generation,true,true);
                dispatchPending();
                assert opens.get()==1&&!s.transmitting&&!s.channelBusy();
                assert app.state.getText().equals("Listening"):app.state.getText();
                sink.setSoTimeout(40);
                try{sink.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("unexpected TX");}
                catch(SocketTimeoutException expected){}
                button.event(button.generation,false,true);
                button.event(button.generation,true,true);dispatchPending();
                Loop packets=new Loop();packets.s=sink;sink.setSoTimeout(1000);
                packets.recv(0x911);packets.recv(0x920);
                resume.countDown();assert returned.await(1,java.util.concurrent.TimeUnit.SECONDS);
                Thread.sleep(15);dispatchPending();
                assert opens.get()==2&&s.hold.live(System.nanoTime())&&m.transmitting();
                history.refresh();
                assert app.desk.txHistory.getText().equals("TX")&&app.desk.hint.getText().startsWith("TX");
                assert app.desk.source.getText().equals("TX");
                assert history.state.getText().startsWith("Transmitting")&&app.state.getText().equals("Transmitting");
                button.event(button.generation,false,true);
                packets.recv(0x920);packets.recv(0x912);
                while(s.transmitting&&Master.now()-start<1500)Thread.sleep(2);
                assert !s.transmitting&&!button.physical;
                System.out.println("PASS "+input+" "+action+
                    " cancels mic startup, fresh press survives old driver failure, TX only after voice");
            }finally{
                history.dispose();
                resume.countDown();button.interruptPress();button.physical=false;button.testing=true;
                app.session=null;m.disconnect();
            }
        }
    }
    enum Collision { ACTIVE, REPLACE, SHORT, NEXT_CALLER }
    static void incomingDuringOpen(Conduit app,Collision turn)throws Exception{
        boolean replace=turn==Collision.REPLACE,second=turn==Collision.NEXT_CALLER;
        var opening=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        var local=InetAddress.getByName("127.0.0.1");
        try(var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},s,false);
            m.socket=peer;s.online=s.wasOnline=m.connected=true;m.acknowledge(Master.now());
            assert m.unlockGroup(91,30,true)&&m.reserve();
            s.transmitting=true;s.hold.start(TalkHold.Input.GLOBAL,System.nanoTime(),30);
            var task=new java.util.concurrent.FutureTask<Void>(()->{
                assert s.reserveMicrophone(app.mic);
                s.captureReserved(30,0,new ReadyCue(ReadyCue.Style.NONE),()->{
                    opening.countDown();
                    if(!resume.await(4,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError();
                    throw new java.io.IOException("late microphone failure");
                },()->new MicGuard(()->1,Master::now),0,()->0,app.mic);
                return null;
            });
            Thread.ofPlatform().daemon().start(task);
            try{
                assert opening.await(2,java.util.concurrent.TimeUnit.SECONDS);
                app.session=s;
                byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
                long now=Master.now();
                if(turn==Collision.SHORT||second){
                    // The receiver owns the radio lock until the short turn ends.
                    // Let Swing consume both callbacks before capture can retire.
                    synchronized(m){
                        m.voice(0x911,0,header,now);
                        m.receiveSpeech(1,new byte[27],now);
                        assert s.clip.size()==960;
                        s.audio(0,null);m.traffic(true);
                        if(second){
                            m.traffic(false);s.station("N0XYZ");
                            s.audio(6,new byte[27]);
                        }
                        var flush=java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
                        SwingUtilities.invokeLater(flush::exit);assert flush.enter();
                        assert s.speaker.equals(second?"N0XYZ":"")&&s.transmitting;
                    }
                    while(s.transmitting&&Master.now()-now<500)Thread.sleep(2);
                    assert !s.transmitting&&!task.isDone();
                    resume.countDown();task.get(2,java.util.concurrent.TimeUnit.SECONDS);
                    var flush=java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
                    SwingUtilities.invokeLater(flush::exit);assert flush.enter();
                    if(second){
                        assert app.state.getText().contains("N0XYZ")&&app.desk.badge.getText().equals("RX"):app.state.getText();
                        assert s.clip.size()==960;
                    }else assert app.state.getText().equals("Listening"):app.state.getText();
                    assert s.queue.size()==(second?2:1)&&app.lastAudio.length==960;
                    sink.setSoTimeout(100);
                    try{sink.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("unexpected TX");}
                    catch(SocketTimeoutException expected){}
                    System.out.println(second?"PASS second caller keeps RX and replay through late microphone completion":
                        "PASS short incoming turn ends before microphone retires, replay retained and Listening restored");
                    return;
                }
                m.voice(0x911,0,header,now);
                m.receiveSpeech(1,new byte[27],now);
                assert s.queue.size()==1&&s.clip.size()==960:"lost first burst during microphone startup";
                while(s.transmitting&&Master.now()-now<350)Thread.sleep(2);
                assert !s.transmitting&&!s.hold.canDrain()&&!task.isDone();
                assert !s.acceptsPress()&&s.speaker.equals("5");
                m.receiveSpeech(2,new byte[27],Master.now());
                assert s.queue.size()==2&&s.clip.size()==1920;
                var dispatch=java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
                SwingUtilities.invokeLater(dispatch::exit);assert dispatch.enter();
                assert app.state.getText().startsWith("Receiving")&&app.desk.badge.getText().equals("RX");
                assert !app.ptt.isEnabled()&&app.ptt.getText().equals("Channel busy");
                if(replace){
                    s.end();m.traffic(true);
                    Thread.sleep(Master.TURNAROUND_MS+10);
                    m.acknowledge(Master.now());
                    assert m.unlockGroup(91,30,true)&&m.reserve();
                    s.hold.start(TalkHold.Input.AINA,System.nanoTime(),30);s.transmitting=true;
                }
                resume.countDown();task.get(2,java.util.concurrent.TimeUnit.SECONDS);
                SwingUtilities.invokeLater(dispatch::exit);assert dispatch.enter();
                assert s.queue.size()==2&&!m.transmitting()&&s.transmitting==replace;
                if(replace){
                    assert s.hold.live(System.nanoTime())&&m.canStart();
                    s.finishTransmission();m.releaseGroup();
                }else assert app.state.getText().startsWith("Receiving")&&app.desk.badge.getText().equals("RX");
                sink.setSoTimeout(100);
                try{sink.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("unexpected TX");}
                catch(SocketTimeoutException expected){}
            }finally{app.session=null;resume.countDown();s.end();m.disconnect();}
        }
        System.out.println(replace?"PASS late microphone failure preserves the next AINA reservation":
            "PASS incoming BrandMeister caller during blocked mic startup, first two bursts preserved and no TX");
    }
    static void fastHandoff(Conduit app,boolean parrot)throws Exception{
        var ip=InetAddress.getByName("127.0.0.1");
        var loop=new Loop();
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        try(var sink=new DatagramSocket(0,ip);var peer=new SessionSocket(ip,sink.getLocalPort())){
            loop.s=sink;sink.setSoTimeout(500);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),parrot?9990:91,new byte[]{1},loop,parrot);
            m.socket=peer;s.wasOnline=s.online=m.connected=true;m.acknowledge(Master.now());
            long[] path={7,8,9};
            s.observeRoute(path.clone(),0);
            var opening=new java.util.concurrent.CountDownLatch(1);
            var resume=new java.util.concurrent.CountDownLatch(1);
            var type=javax.sound.sampled.TargetDataLine.class;
            var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(
                type.getClassLoader(),new Class[]{type},(proxy,method,args)->{
                    switch(method.getName()){
                        case "open" -> {
                            opening.countDown();
                            assert resume.await(4,java.util.concurrent.TimeUnit.SECONDS);
                        }
                        case "start","read" -> throw new AssertionError("old microphone resumed");
                    }
                    return null;
                });
            if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
            s.transmitting=true;s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            var worker=new java.util.concurrent.FutureTask<Void>(()->{
                assert s.reserveMicrophone(app.mic);
                s.captureReserved(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic,
                    ()->new MicGuard(()->1,Master::now),0,()->0,app.mic);
                return null;
            });
            Thread.ofPlatform().daemon().start(worker);
            try{
                assert opening.await(2,java.util.concurrent.TimeUnit.SECONDS);
                s.observeRoute(new long[]{7,++path[1],9},0);
                Thread.sleep(5);
                m.acknowledge(Master.now());s.observeRoute(path.clone(),0);
                assert !s.routePaused()&&!s.hold.live(System.nanoTime());
            }finally{resume.countDown();}
            worker.get(3,java.util.concurrent.TimeUnit.SECONDS);
            assert !s.transmitting&&!m.transmitting()&&!m.canStart();
            for(boolean started:new boolean[]{false,true}){
                if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
                try(var gate=new Press(m,()->true)){
                    if(started){
                        assert gate.put(new byte[m.burst()]);
                        loop.recv(0x911);loop.recv(0x920);
                    }
                    var ticket=s.pressTicket();
                    assert ticket!=null;
                    s.observeRoute(new long[]{7,++path[1],9},0);
                    assert s.routePaused()&&!m.freshAck();
                    Thread.sleep(5);
                    long wall=System.currentTimeMillis(),elapsed=Master.now(),tick=Hotkey.tickMillis();
                    m.acknowledge(Master.now());s.observeRoute(path.clone(),0);
                    assert !s.routePaused()&&m.freshAck();
                    Thread.sleep(40);
                    assert !s.acceptsPress(ticket);
                    assert s.globalPressTicket(tick,Master.now())==null:"forward-dated hotkey";
                    assert s.globalPressTicket(Hotkey.tickMillis(),Master.now())!=null;
                    for(int offset:new int[]{-1,0}){
                        assert s.localPressTicket(wall+offset)==null:"stale Space";
                        assert s.elapsedPressTicket(elapsed+offset)==null:"stale global or accessory press";
                    }
                    assert !m.canStart():"group reservation revived after gateway change";
                    assert !gate.put(new byte[m.burst()]):"old gesture wrote speech after recovery";
                    assert !gate.tail(new byte[m.burst()],()->{},()->true):"old tail after recovery";
                    if(started){
                        try{m.writeVoice(new byte[m.burst()]);throw new AssertionError("revived radio");}
                        catch(java.io.IOException expected){}
                    }
                }finally{m.releaseGroup();}
                if(started)loop.recv(0x912);
                sink.setSoTimeout(70);
                try{sink.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("late TX");}
                catch(SocketTimeoutException expected){}
                sink.setSoTimeout(500);
                long wall=System.currentTimeMillis(),elapsed=Master.now();
                Thread.sleep(5);
                m.acknowledge(Master.now());s.observeRoute(path.clone(),0);
                assert s.localPressTicket(wall)!=null&&s.elapsedPressTicket(elapsed)!=null;
                if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
                try(var fresh=new Press(m,()->true)){assert fresh.put(new byte[m.burst()]);}
                finally{m.releaseGroup();}
                loop.recv(0x911);loop.recv(0x920);loop.recv(0x912);
            }
            m.disconnect();
        }
        System.out.println("PASS "+(parrot?"Parrot":"group")+" gateway recovery during microphone open, reservation and voice, queued Space, global and accessory edges, fresh press");
    }
    static void stalledMicrophone(Conduit app,String stall)throws Exception{
        stalledMicrophone(app,stall,false);
    }
    static void stalledMicrophone(Conduit app,String stall,boolean parrot)throws Exception{
        boolean slowRead=stall.equals("slowReadRelease");
        boolean blockedRelease=stall.endsWith("ReadRelease");
        boolean blockedCancel=stall.endsWith("Cancel")||blockedRelease;
        var suspended=new java.util.concurrent.atomic.AtomicLong();
        boolean speakerFailure=stall.equals("flushCancel")||stall.equals("cueCancel")||stall.equals("partialCueCancel");
        boolean replacement=stall.equals("repress")||stall.equals("globalCancel");
        boolean global=stall.equals("global")||replacement||stall.equals("globalReadRelease");
        var chordDown=new java.util.concurrent.atomic.AtomicBoolean(true);
        boolean accessory=stall.equals("accessory");
        boolean route=stall.equals("route");
        boolean wake=stall.startsWith("wake");
        boolean wakeOpenBlocked=stall.equals("wakeBlockedOpen");
        boolean beforeKey=stall.equals("wakeFinalKey"),beforeSpeech=stall.equals("wakeFinalSpeech");
        boolean beforeTail=stall.equals("wakeFinalTail");
        boolean nextSpeech=stall.equals("wakeNextSpeech");
        var returned=new java.util.concurrent.CountDownLatch(1);
        boolean startup=stall.equals("open")||stall.equals("start")||stall.equals("wakeOpen")||wakeOpenBlocked||beforeKey;
        var loop=new Loop();
        var local=InetAddress.getByName("127.0.0.1");
        var blocked=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var closed=new java.util.concurrent.atomic.AtomicInteger();
        var speaker=new WindowsRecoveryTest.Endpoint();
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER,speaker::line);
        try(var output=s.playback;var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
            if(speakerFailure)output.openForSession(false,System.nanoTime());
            loop.s=sink;sink.setSoTimeout(2000);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),parrot?9990:91,new byte[]{1},loop,parrot);
            m.socket=peer;s.wasOnline=s.online=m.connected=true;m.acknowledge(Master.now());
            if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
            s.transmitting=true;
            if(global){
                app.hotkey.nextGesture();
                s.hold.startGlobal(System.nanoTime(),30,app.hotkey.captureChord(chordDown::get));
                s.hold.leaveWindow();
                assert s.hold.live(System.nanoTime());
            }else s.hold.start(speakerFailure?TalkHold.Input.AINA:TalkHold.Input.TID,System.nanoTime(),30);
            var type=javax.sound.sampled.TargetDataLine.class;
            int[] reads={0},tailChecks={0};
            boolean[] stopped={false};
            var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class[]{type},(proxy,method,args)->{
                    String name=method.getName();
                    assert !Thread.holdsLock(m):"Driver operation inside radio lock "+name;
                    if(stall.equals("wakeOpen")&&name.equals("open")){suspended.set(250);blocked.countDown();}
                    if(name.equals("stop"))stopped[0]=true;
                    if(name.equals("close"))closed.incrementAndGet();
                    if((name.equals(stall)||wakeOpenBlocked&&name.equals("open")||blockedCancel&&name.equals("read"))&&
                            (!(name.equals("read")||name.equals("available"))||reads[0]==1)){
                        blocked.countDown();
                        if(!resume.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("stalled "+stall);
                    }
                    return switch(name){
                        case "open","start","stop","close"->null;
                        case "isOpen"->closed.get()==0;
                        case "available"->{
                            if(blockedCancel)yield 1920;
                            if((accessory||route||global)&&reads[0]>0)yield 0;
                            if(reads[0]>(nextSpeech?1:0)&&!stall.equals("read")&&!stall.equals("wakeRead"))s.hold.release(TalkHold.Input.TID);
                            yield 1920;
                        }
                        case "read"->{
                            if(++reads[0]==2&&stall.equals("wakeRead")){suspended.set(250);blocked.countDown();}
                            yield args[2];
                        }
                        default->throw new AssertionError(method);
                    };
                });
            var task=new java.util.concurrent.FutureTask<Void>(()->{
                assert s.reserveMicrophone(app.mic);
                s.captureReserved(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic,()->new MicGuard(()->{
                    if((stall.equals("wakeTail")&&stopped[0])||(stall.equals("wakeHeader")&&m.transmitting())){
                        suspended.set(250);blocked.countDown();
                    }
                    boolean header=stall.startsWith("header")&&m.transmitting();
                    boolean tail=stall.equals("tail")&&stopped[0]&&++tailChecks[0]==2;
                    if(header||tail){
                        blocked.countDown();
                        try{if(!resume.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError(stall);}
                        catch(InterruptedException e){throw new AssertionError(e);}
                    }
                    assert !Thread.holdsLock(m):"Endpoint check inside radio lock";
                    return 1;
                },()->{
                    // Advance suspend time inside the last age check. The timer
                    // cannot acquire the radio lock before this write returns.
                    if(Thread.holdsLock(m)&&(beforeKey&&!m.transmitting()||
                            beforeSpeech&&m.transmitting()||nextSpeech&&reads[0]==2||
                            beforeTail&&stopped[0]&&++tailChecks[0]==2)){
                        suspended.set(250);blocked.countDown();
                    }
                    return Master.now();
                }),0,()->suspended.getAndUpdate(value->value==250&&!beforeKey&&!beforeSpeech&&!beforeTail&&!nextSpeech?249:value),app.mic);
                return null;
            });
            var control=app.accessory;
            var cleanup=new java.util.concurrent.FutureTask<Void>(()->{
                var lost=new Reports("ERROR Button disconnected\n");
                lost.beforeClose=()->{
                    blocked.countDown();
                    try{assert resume.await(5,java.util.concurrent.TimeUnit.SECONDS);}
                    catch(InterruptedException e){throw new AssertionError(e);}
                };
                control.listen(lost,control.generation,true);
                return null;
            });
            if(accessory){
                control.close();control.source=TalkHold.Input.TID;control.owner=s;
                control.testing=false;control.physical=true;
            }
            Thread.ofPlatform().daemon().start(task);
            try{
                if(!startup){loop.recv(0x911);if(!stall.startsWith("header")&&!stall.equals("wakeHeader")&&!beforeSpeech)loop.recv(0x920);}
                long lostAt=Master.now();
                // No key-up callback from the shortcut thread. The microphone
                // worker or its watchdog must observe the modifier release.
                if(wakeOpenBlocked){
                    assert blocked.await(1,java.util.concurrent.TimeUnit.SECONDS);
                    assert s.openingMic()&&!m.transmitting()&&!task.isDone();
                    lostAt=Master.now();
                    suspended.set(250);
                }else if(blockedCancel){
                    assert blocked.await(1,java.util.concurrent.TimeUnit.SECONDS);
                    assert !s.openingMic()&&m.transmitting()&&!task.isDone();
                    lostAt=Master.now();
                    if(blockedRelease){
                        if(global)chordDown.set(false);
                        else s.hold.release(TalkHold.Input.TID);
                        if(slowRead){Thread.sleep(35);resume.countDown();}
                    }else if(stall.equals("wakeBlockedCancel")){
                        suspended.set(250);
                    }else if(speakerFailure){
                        if(stall.equals("partialCueCancel"))speaker.firstWrite=2;
                        else speaker.broken=true;
                        if(stall.equals("flushCancel"))output.flush();
                        else output.cue(new byte[320],()->true);
                    }else if(global)app.hotkey.nextGesture();
                    else if(stall.equals("tidCancel"))s.hold.cancel(TalkHold.Input.TID);
                    else s.hold.stop();
                }else if(global){
                    if(replacement)app.hotkey.nextGesture();
                    else chordDown.set(false);
                    blocked.countDown();
                }
                if(accessory)Thread.ofPlatform().daemon().start(cleanup);
                if(route){
                    s.checkPeerRoute(()->{
                        blocked.countDown();
                        try{resume.await(2,java.util.concurrent.TimeUnit.SECONDS);}
                        catch(InterruptedException e){throw new AssertionError(e);}
                        finally{returned.countDown();}
                        return new long[]{99,99,99};
                    });
                    assert Master.now()-lostAt<350&&returned.getCount()==1:"Route probe blocked Swing";
                    assert s.routePaused()&&!s.hold.canDrain()&&!s.acceptsPress();
                }
                assert blocked.await(1,java.util.concurrent.TimeUnit.SECONDS);
                if(stall.equals("headerRelease")){
                    assert s.openingMic()&&m.transmitting();
                    s.hold.release(TalkHold.Input.TID);
                    lostAt=Master.now();
                }
                if(accessory)assert !control.physical&&control.owner==null&&!s.hold.canDrain();
                if(slowRead||stall.equals("close")||global&&!replacement&&!blockedRelease)loop.recv(0x920); // Normal release drained the codec.
                if(!startup)loop.recv(0x912);
                if(blockedCancel||stall.equals("stop")||stall.equals("tail")){
                    long elapsed=Master.now()-lostAt;
                    assert elapsed<150:stall+" waited "+elapsed+" ms for blocked microphone";
                    System.out.println("PASS "+stall+" ended active DMR in "+elapsed+" ms during microphone delay");
                }
                if(stall.equals("headerRelease"))assert Master.now()-lostAt<150:"stalled after DMR header";
                if(global){
                    long elapsed=Master.now()-lostAt;
                    assert elapsed<400:elapsed;
                    chordDown.set(true);
                    assert !s.hold.live(System.nanoTime());
                    System.out.println(replacement?"PASS new global press without observed key-up cancels the old DMR tail":
                        "PASS global chord release terminated DMR in "+elapsed+" ms without hotkey thread");
                }
                if(route){
                    long elapsed=Master.now()-lostAt;
                    assert elapsed<400:elapsed;
                    task.get(1,java.util.concurrent.TimeUnit.SECONDS);
                    s.checkPeerRoute();
                    assert !s.routeMissing&&s.waitingForPeer&&!s.acceptsPress();
                    Thread.sleep(4);m.acknowledge(Master.now());s.checkPeerRoute();
                    assert !s.routePaused()&&!s.hold.live(System.nanoTime())&&!s.hold.canDrain();
                    System.out.println("PASS blocked route check to DMR end in "+elapsed+" ms, fresh path and peer required");
                }
                if(accessory){
                    long elapsed=Master.now()-lostAt;
                    assert elapsed<400:elapsed;
                    System.out.println("PASS TID loss to DMR end in "+elapsed+" ms with stream close blocked");
                    task.get(1,java.util.concurrent.TimeUnit.SECONDS);
                    Thread.sleep(750);
                    assert !cleanup.isDone()&&!control.physical&&!s.hold.live(System.nanoTime())&&!s.hold.canDrain();
                    control.close();
                }
                long until=System.nanoTime()+1_500_000_000L;
                while(s.transmitting&&System.nanoTime()<until)Thread.sleep(2);
                if(wakeOpenBlocked)assert Master.now()-lostAt<150&&!task.isDone():"Opening microphone survived wake";
                assert (slowRead||wake||accessory||route||global||!task.isDone())&&!m.transmitting()&&!s.transmitting&&!s.hold.canDrain():stall;
                // A late return must not send a tail or end somebody else's press.
                if(speakerFailure){
                    assert output.missing&&!s.acceptsPress()&&!s.canFinishVoice();
                    speaker.broken=false;
                    output.reopen();
                    assert output.ready(System.nanoTime())&&!output.missing&&!s.hold.live(System.nanoTime());
                }
                m.acknowledge(Master.now());
                if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
                s.transmitting=true;s.hold.start(TalkHold.Input.AINA,System.nanoTime(),30);
                if(parrot)m.beginEcho();else m.startGroup();
                loop.recv(0x911);
                resume.countDown();task.get(2,java.util.concurrent.TimeUnit.SECONDS);
                if(accessory)cleanup.get(1,java.util.concurrent.TimeUnit.SECONDS);
                if(route){
                    assert returned.await(1,java.util.concurrent.TimeUnit.SECONDS);
                    s.checkPeerRoute();
                    assert !s.routePaused();
                }
                assert closed.get()==1&&s.transmitting&&m.transmitting()&&s.hold.live(System.nanoTime()):stall;
                m.endCall();loop.recv(0x912);m.releaseGroup();s.finishTransmission();
                sink.setSoTimeout(80);
                try{sink.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("extra packet");}
                catch(SocketTimeoutException expected){}
            }finally{resume.countDown();m.disconnect();}
        }
        System.out.println(global?"PASS re-press without a new shortcut event stays idle, independent AINA hold succeeds":
            wake?"PASS "+stall+" cancels old "+(parrot?"Parrot":"DMR")+" speech and tail before route poll, fresh PTT remains usable":
            route?"PASS late route result cannot cancel replacement AINA call":
            accessory?"PASS delayed TID cleanup preserves replacement AINA call without extra packets":
            "PASS stalled microphone "+stall+", network release before driver return and independent new PTT");
    }
    static void p25Release(Conduit app,boolean cancel,int wakeAfter)throws Exception{
        var s=new Session(app,false,QuickTune.Mode.P25);
        var sleep=new java.util.concurrent.atomic.AtomicLong();
        var m=s.link=new Master("N0ABC",1234567,Destination.p25Code("10200"),new Loop());
        var packets=new java.util.ArrayList<byte[]>();
        // Fifteen voice blocks require the longest paced finish, 21 blocks.
        m.p25.attach(packet->{
            packets.add(packet);
            if(cancel&&packets.size()==21)s.hold.stop();
        });
        m.p25.linked();s.online=true;
        assert m.unlockGroup(m.tg,30,false)&&m.reserve();
        int[] reads={0};
        var type=javax.sound.sampled.TargetDataLine.class;
        var mic=(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
            new Class[]{type},(proxy,method,args)->switch(method.getName()){
                case "open","start","stop","close"->null;
                case "isOpen"->true;
                case "available"->{
                    if(reads[0]==15)s.hold.release(TalkHold.Input.TID);
                    yield 640;
                }
                case "read"->{reads[0]++;yield args[2];}
                default->throw new AssertionError(method);
            });
        assert s.reserveMicrophone("p25-release");
        s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
        s.captureReserved(30,0,new ReadyCue(ReadyCue.Style.NONE),()->mic,
            ()->new MicGuard(()->1,()->{
                if(wakeAfter>0&&Thread.holdsLock(m)&&packets.size()==wakeAfter)sleep.set(250);
                return Master.now();
            }),0,sleep::get,"p25-release");
        assert reads[0]==15&&!m.transmitting()&&!s.transmitting;
        assert packets.size()==(cancel?21:wakeAfter>0?wakeAfter:37):"wake after "+wakeAfter+" delivered "+packets.size();
        assert java.util.Arrays.equals(packets.getLast(),P25.end())==(!cancel&&wakeAfter==0);
        if(wakeAfter>0)assert sleep.get()==250&&m.unlockGroup(m.tg,30,false)&&m.reserve():"fresh P25 reservation";
        m.releaseGroup();
    }
    static void verify()throws Exception{
        stalledDispatcher();
        FlatDarkLaf.setup();Skin.theme();
        Conduit a=new Conduit();
        try{
            var d=a.desk;d.showPage(0);
            readerRekey(a);
            fastHandoff(a,false);fastHandoff(a,true);
            deviceSelection(a);
            helperStartup(a);retryButton(a);
            guidedRecording(a);
            boundedMicrophones(a);
            p25Release(a,false,0);p25Release(a,true,0);
            for(int sent=15;sent<36;sent++)p25Release(a,false,sent);
            System.out.println("PASS P25 normal and cancelled release, sleep at all 21 padding checks and fresh reservation");
            for(var turn:Collision.values())incomingDuringOpen(a,turn);
            for(var input:new TalkHold.Input[]{TalkHold.Input.TID,TalkHold.Input.AINA,TalkHold.Input.CONTROLLER}){
                for(var action:Startup.values())accessoryCollision(a,input,action);
            }
            for(String stall:new String[]{"open","start","available","read","header","headerRelease","tail","stop","close","accessory","route",
                    "global","repress","tidCancel","globalCancel","stopCancel","flushCancel","cueCancel","partialCueCancel","tidReadRelease","globalReadRelease",
                    "slowReadRelease","wakeBlockedOpen","wakeBlockedCancel","wakeOpen","wakeHeader","wakeRead","wakeTail",
                    "wakeFinalKey","wakeFinalSpeech","wakeNextSpeech","wakeFinalTail"})stalledMicrophone(a,stall);
            for(String stall:new String[]{"wakeBlockedCancel","wakeFinalKey","wakeFinalSpeech","wakeNextSpeech","wakeFinalTail"})
                stalledMicrophone(a,stall,true);
            Hotkey.spaceDown(); // Resolve the native method without synthesizing system keys.
            var hot=a.hotkey;
            int ticket=hot.epoch.get(),press=hot.pressId.get();
            assert hot.current(ticket,press,300_000_000L)&&!hot.current(ticket,press,300_000_001L);
            assert !hot.current(ticket-1,press,0)&&!hot.current(ticket,press-1,0);
            d.spaceHint(d.connect);assert d.hint.getText().contains("focus the mic test");
            d.spaceHint(d.radio);assert d.hint.getText().contains("Hold Space to test");
            Session s=a.session=new Session(a,false);
            assert !hot.enabled.isSelected();
            boolean[] down={true};
            s.hold.startGlobal(0,30,hot.captureChord(()->down[0]));
            assert s.hold.live(5_000_000_000L);
            down[0]=false;
            assert !s.hold.live(5_010_000_000L)&&s.hold.canDrain();
            down[0]=true;
            assert !s.hold.canDrain()&&!s.hold.live(5_020_000_000L);
            System.out.println("PASS sustained shortcut and immediate physical re-press before worker delivery");
            s.hold.startGlobal(System.nanoTime(),30,new TalkHold.Chord(()->true,()->true));
            hot.owner=s;
            hot.chord.setSelectedIndex(1);
            assert !s.hold.live(System.nanoTime())&&!s.hold.canDrain()&&hot.owner==null;
            assert !hot.current(ticket,press,0);
            s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
            hot.chord.setSelectedIndex(0);
            assert s.hold.live(System.nanoTime());
            s.hold.stop();
            System.out.println("PASS chord change interrupts only global PTT and invalidates pending shortcut events");
            InetAddress local=InetAddress.getByName("127.0.0.1");
            Loop listener=new Loop();
            try(var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
                sink.setSoTimeout(1000);listener.s=sink;
                Master m=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),91,new byte[]{1},listener,false);
                s.link=m;m.socket=peer;s.wasOnline=s.online=m.connected=true;m.acknowledge(Master.now());
                String selected=a.mic;
                assert a.micWorkers.acquire(selected)&&a.micWorkers.acquire(selected);
                var oldPress=s.pressTicket();
                var badgeChanges=new java.util.ArrayList<String>();
                java.beans.PropertyChangeListener changed=e->badgeChanges.add((String)e.getNewValue());
                d.badge.addPropertyChangeListener("text",changed);
                try{
                    s.talk(TalkHold.Input.TID);
                    String busy="Microphone busy · Choose another input in Sound";
                    assert a.state.getText().equals(busy):a.state.getText();
                    assert a.history.getFirst().endsWith(busy)&&!a.history.getFirst().contains("TX •");
                    assert !badgeChanges.contains("End PTT")&&!d.txHistory.isVisible();
                    assert !m.enabled()&&!s.transmitting&&!s.hold.canDrain();
                }finally{
                    d.badge.removePropertyChangeListener("text",changed);
                    a.micWorkers.release(selected);a.micWorkers.release(selected);
                }
                assert oldPress!=null&&!s.acceptsPress(oldPress)&&s.pressTicket()!=null&&!m.transmitting();
                System.out.println("PASS busy microphone status and history, no TX badge or deferred press");
                d.spaceHint(new JSlider());assert d.hint.getText().contains("Click here");
                d.hint.dispatchEvent(new java.awt.event.MouseEvent(d.hint,java.awt.event.MouseEvent.MOUSE_CLICKED,
                    1,0,3,3,1,false,java.awt.event.MouseEvent.BUTTON1));
                assert !s.transmitting&&!s.hold.live(System.nanoTime());
                d.spaceHint(d.radio);assert d.hint.getText().equals("Hold Space to talk");
                s.transmitting=true; // Never open a real microphone in the key tests.
                var late=new KeyEvent(a,KeyEvent.KEY_PRESSED,System.currentTimeMillis()-500,0,KeyEvent.VK_SPACE,' ');
                assert !a.radioKey(late,true,d.radio)&&!space(a,d.radio,true)&&!a.keyHeld;
                assert !space(a,d.radio,false);
                d.spaceHint(d.network);assert d.hint.getText().startsWith("TX");
                // Space released outside the app must not swallow the next deliberate press.
                assert space(a,d.radio,true);a.releaseLocal();a.resumeSpace(false);
                assert !a.keyHeld&&space(a,d.radio,true);
                a.releaseLocal();a.resumeSpace(true);
                assert a.keyHeld&&space(a,d.radio,true)&&!s.hold.live(System.nanoTime());
                assert space(a,d.radio,false)&&!a.keyHeld;
                // A press that began in another app cannot start PTT on return.
                a.resumeSpace(true);
                assert !space(a,d.radio,true)&&!a.keyHeld&&!space(a,d.radio,false);
                assert !space(a,d.network,true);a.resumeSpace(false);
                assert space(a,d.radio,true)&&space(a,d.radio,false);
                for(Component c:new Component[]{d.network,d.replay,d.mute,d.nav[1],d.destination,new JSlider(),new JComboBox<>(),new JTextField()}){
                    assert !space(a,c,true)&&!a.keyHeld;
                    assert !space(a,d.radio,true)&&!a.keyHeld;
                    assert !space(a,d.radio,false);
                }
                for(Component c:new Component[]{d.radio,a.ptt}){
                    assert space(a,c,true)&&a.keyHeld&&space(a,c,true);
                    s.hold.start(TalkHold.Input.SPACE,System.nanoTime(),30);
                    assert space(a,d.network,false)&&!a.keyHeld&&!s.hold.live(System.nanoTime());
                }
                assert space(a,d.radio,true);
                s.hold.start(TalkHold.Input.SPACE,System.nanoTime(),30);
                a.releaseLocal();assert !s.hold.live(System.nanoTime());
                assert space(a,d.network,false)&&!a.keyHeld;
                s.hold.start(TalkHold.Input.SPACE,System.nanoTime(),30);
                d.refresh();assert d.badge.getText().equals("End PTT");d.badge.doClick(0);
                assert !s.hold.canDrain()&&!s.hold.live(System.nanoTime());
                s.hold.start(TalkHold.Input.MOUSE,System.nanoTime(),30);
                assert a.radioKey(new KeyEvent(a,KeyEvent.KEY_PRESSED,1,0,KeyEvent.VK_ESCAPE,(char)27),true,d.network);
                assert !s.hold.canDrain()&&!s.hold.live(System.nanoTime());
                assert m.unlockGroup(91,30,false);
                delayedMic(m,listener);
                for(var input:new TalkHold.Input[]{TalkHold.Input.SPACE,TalkHold.Input.MOUSE}){
                    long[] window={42};
                    var held=new TalkHold.Local(42,()->window[0],()->true);
                    assert m.reserve();
                    s.hold.start(input,System.nanoTime(),30,held);
                    var gate=new Press(m,()->s.hold.live(System.nanoTime()),30);
                    try{
                        // Lose focus during the second microphone check, after the header.
                        // No Swing release is dispatched before the worker tries to send.
                        assert !gate.put(new byte[27],()->{if(m.transmitting())window[0]=0;});
                        assert gate.count==0&&!s.hold.canDrain();
                    }finally{m.endCall();m.releaseGroup();}
                    listener.recv(0x911);listener.recv(0x912);
                }
                System.out.println("PASS Space and mouse foreground loss after DMR header, no speech, clean terminator");
                for(var input:new TalkHold.Input[]{TalkHold.Input.TID,TalkHold.Input.AINA,TalkHold.Input.CONTROLLER}){
                    var button=a.accessory;
                    button.source=input;button.owner=s;button.physical=true;
                    s.hold.start(input,System.nanoTime(),30);
                    d.showPage(1);assert s.hold.live(System.nanoTime());
                    d.badge.doClick(0);
                    long edge=button.edgeNumber;
                    button.event(button.generation,true,true);
                    assert button.edgeNumber==edge&&button.physical&&!s.hold.live(System.nanoTime())&&!s.hold.canDrain();
                    button.event(button.generation,false,true);
                    assert !button.physical&&button.owner==null&&!s.hold.canDrain();
                    d.showPage(0);
                    assert m.reserve();
                    a.accessory.source=input;a.accessory.owner=s;
                    s.hold.start(input,System.nanoTime(),30);
                    a.releaseLocal();assert s.hold.live(System.nanoTime());
                    Press gate=new Press(m,()->s.hold.live(System.nanoTime()),30);
                    byte[] voice=new byte[27];
                    try{assert !gate.put(voice,()->{if(m.transmitting())a.accessory.interruptPress();});}
                    finally{m.endCall();m.releaseGroup();}
                    assert gate.count==0&&!s.hold.canDrain();
                    listener.recv(0x911);listener.recv(0x912);
                    s.hold.start(input,System.nanoTime(),30);
                    assert m.reserve()&&new Press(m,()->s.hold.live(System.nanoTime()),30).put(voice);
                    s.hold.release(input);m.endCall();m.releaseGroup();
                    listener.recv(0x911);listener.recv(0x920);listener.recv(0x912);
                    for(String action:new String[]{"release","repress","disconnect","other"}){
                        assert m.reserve();
                        s.hold.start(input,System.nanoTime(),30);
                        button.owner=s;button.physical=true;
                        Press tail=new Press(m,()->s.hold.live(System.nanoTime()),30);
                        try{
                            assert tail.put(voice);
                            button.event(button.generation,false,true);
                            assert s.hold.canDrain()&&!s.hold.live(System.nanoTime());
                            boolean expected=action.equals("release")||action.equals("other");
                            boolean sent=tail.tail(voice,()->{
                                if(action.equals("repress"))button.event(button.generation,true,true);
                                if(action.equals("disconnect"))button.interruptPress();
                                if(action.equals("other")){
                                    button.source=input==TalkHold.Input.TID?TalkHold.Input.AINA:TalkHold.Input.TID;
                                    try{button.interruptPress();}finally{button.source=input;}
                                }
                            },s.hold::canDrain);
                            assert sent==expected:input+" "+action+" sent="+sent;
                        }finally{m.endCall();m.releaseGroup();button.event(button.generation,false,true);}
                        listener.recv(0x911);listener.recv(0x920);
                        if(action.equals("release")||action.equals("other"))listener.recv(0x920);
                        listener.recv(0x912);
                    }
                    System.out.println("PASS "+input+" tail on release, interrupted by replacement or disconnect");
                }
                // Pass helper output through the actual monitor and interrupt the
                // trained button during a hold. Keep the radio entirely local.
                var control=a.accessory;
                subscription(control,true);subscription(control,false);
                System.out.println("PASS TID and AINA ignore early taps and held repeats until a fresh test press");
                control.close();control.source=TalkHold.Input.CONTROLLER;
                control.downs=control.ups=0;
                var pipe=new Reports(8,0,7,7,0,3,0,7,-1);
                control.listen(pipe,control.generation,false);
                assert !pipe.isAlive()&&control.controllerKey==7&&control.downs==2&&control.ups==1:
                    control.controllerKey+" "+control.downs+" "+control.ups;
                assert control.testing&&!control.physical;
                control.close();
                int previous=control.generation;
                long time=System.currentTimeMillis();
                var hid=new Reports(("HID -2 @\nHID 8 @\nHID 8 @\nHID 0 @\nHID 8 @\nHID -1 @\n").replace("@",""+time));
                control.downs=control.ups=0;
                control.listen(hid,previous,false,true);
                assert !hid.isAlive()&&control.testing&&!control.physical&&control.controllerKey==8;
                assert control.downs==2&&control.ups==1;
                control.close();
                control.testing=false;control.owner=s;
                s.hold.start(TalkHold.Input.CONTROLLER,System.nanoTime(),30);
                control.listen(new Reports(0,1,0),previous,false);
                assert !control.testing&&control.owner==s&&s.hold.live(System.nanoTime());
                control.close();
                assert !s.hold.live(System.nanoTime())&&!s.hold.canDrain();
                System.out.println("PASS HID training, conflicts, duplicate reports and retired helper isolation");
                control.owner=s;s.hold.start(TalkHold.Input.CONTROLLER,System.nanoTime(),30);
                var stalled=new Reports(0,7);
                stalled.freeze=true;
                stalled.beforeDestroy=()->{
                    assert stalled.blockedRead&&!stalled.returnedFromRead:"Controller watchdog waited for pipe read";
                    assert control.controllerKey==7&&control.downs>0&&!s.hold.live(System.nanoTime())&&!s.hold.canDrain();
                };
                long controllerStart=Master.now();
                control.listen(stalled,control.generation,false);
                assert Master.now()-controllerStart>=450&&Master.now()-controllerStart<1500;
                assert !stalled.isAlive()&&!s.hold.canDrain()&&!s.hold.live(System.nanoTime());
                control.close();
                control.source=TalkHold.Input.TID;control.owner=s;
                s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
                long stamp=System.currentTimeMillis();
                var frozen=new Reports("READY FFE1 "+(stamp-1)+"\r\nALIVE "+stamp+"\r\nKEY 1 "+stamp+"\r\nKEY ");
                frozen.freeze=true;
                frozen.beforeDestroy=()->{
                    assert frozen.blockedRead&&!frozen.returnedFromRead:"BLE watchdog waited for pipe read";
                    assert control.owner==null&&!s.hold.live(System.nanoTime())&&!s.hold.canDrain();
                };
                boolean[] closedAfterRelease={false};
                frozen.beforeClose=()->closedAfterRelease[0]=control.owner==null&&!s.hold.live(System.nanoTime())&&!s.hold.canDrain();
                long started=Master.now();
                control.listen(frozen,control.generation,true);
                assert closedAfterRelease[0]:"Pipe closed before PTT release";
                System.out.println("PASS frozen TID releases before pipe cleanup and blocked helper termination leaves setup responsive");
                assert Master.now()-started>=700&&Master.now()-started<1800&&!frozen.isAlive()&&!s.hold.live(System.nanoTime())&&!s.hold.canDrain();
                System.out.println("PASS controller and BLE watchdogs cancel PTT while native reads are still blocked");
                control.close();
                control.source=TalkHold.Input.CONTROLLER;
                control.owner=s;control.testing=false;control.downs=0;
                s.hold.start(TalkHold.Input.CONTROLLER,System.nanoTime(),30);
                var helper=new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"),"bin","java.exe").toString(),
                    "-ea","-Dconduit.layoutTest=true","-cp",System.getProperty("java.class.path"),
                    WindowsPttTest.class.getName(),"partial-report").start();
                try{
                    long start=Master.now();
                    control.listen(helper,control.generation,false);
                    long elapsed=Master.now()-start;
                    assert control.downs==1&&control.controllerKey==5&&elapsed>=450&&elapsed<3000:elapsed;
                    assert !s.hold.live(System.nanoTime())&&!s.hold.canDrain()&&control.owner==null;
                    assert helper.waitFor(1,java.util.concurrent.TimeUnit.SECONDS);
                    System.out.println("PASS Windows child stalled mid-report, release and termination in "+elapsed+" ms including launch");
                }finally{if(helper.isAlive())helper.destroyForcibly();}
                control.close();
                s.transmitting=false;
                for(var input:new TalkHold.Input[]{TalkHold.Input.TID,TalkHold.Input.AINA,TalkHold.Input.CONTROLLER,TalkHold.Input.GLOBAL}){
                    boolean[] checked={false};
                    s.talk(input,()->{checked[0]=true;return false;});
                    assert checked[0]&&!s.transmitting&&!s.hold.live(System.nanoTime())&&!s.hold.canDrain()&&!m.enabled();
                }
                System.out.println("PASS frozen TID helper mid-report and button release during radio reservation");
                // Reject even a valid press at the radio layer so a regression
                // in the dispatcher cannot open a physical microphone.
                m.connected=false;
                delayedLocal(a,s);
                control.testing=false;
                for(var source:new TalkHold.Input[]{TalkHold.Input.TID,TalkHold.Input.AINA,TalkHold.Input.CONTROLLER}){
                    control.source=source;
                    for(int state=0;state<=6;state++){
                        s.playback.missing=state==0;s.routeMissing=state==1;s.waitingForPeer=state==2;s.switching=state==3?3100:0;
                        assert s.acceptsPress()==(state>=4);
                        if(state>=4)Thread.sleep(3);
                        control.event(control.generation,true,true);
                        s.playback.missing=s.routeMissing=s.waitingForPeer=false;s.switching=0;
                        if(state==5){
                            s.routeChanged(false);s.routeChanged(true);
                            Thread.sleep(4);m.acknowledge(Master.now());s.routeChanged(true);
                        }
                        if(state==6){
                            s.switching=3100;s.clearForSwitch();
                            s.destination=3100;s.switching=0;s.online=true;
                        }
                        assert s.acceptsPress();
                        var dispatch=java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
                        SwingUtilities.invokeLater(dispatch::exit);
                        assert dispatch.enter();
                        assert (control.owner==s)==(state==4):source+" state "+state;
                        assert !s.transmitting;
                        control.event(control.generation,false,true);
                    }
                }
                control.close();
                System.out.println("PASS delayed TID, AINA and controller presses during speaker, route and tune recovery");
                for(var input:new TalkHold.Input[]{TalkHold.Input.TID,TalkHold.Input.AINA,TalkHold.Input.CONTROLLER}){
                    for(int screen=0;screen<3;screen++){
                        a.prefs.putInt("screenPTT",screen);
                        control.source=input;control.ready=true;control.testing=false;
                        control.owner=s;control.physical=true;
                        s.hold.start(input,System.nanoTime(),30);
                        d.refresh();assert a.ptt.isVisible()==(screen==1);
                        int prior=control.generation;
                        // A BLE helper can stay alive in GATT disposal after reporting loss.
                        // The terminal line alone must release PTT, without EOF or a missed pulse.
                        boolean bluetooth=input!=TalkHold.Input.CONTROLLER;
                        long pulse=System.currentTimeMillis();
                        String prefix=switch(input){
                            case TID->"READY FFE1 "+pulse+"\n";
                            case AINA->"INITIAL 0\nREADY BEEF "+pulse+"\n";
                            default->"";
                        };
                        var lost=new Reports(prefix+(bluetooth?"ALIVE "+pulse+"\n":"")+"ERROR Button disconnected\n");
                        lost.freeze=bluetooth;
                        lost.beforeDestroy=()->{
                            assert !s.hold.live(System.nanoTime())&&!s.hold.canDrain()&&control.owner==null;
                            assert !Thread.holdsLock(control);
                            lost.beforeDestroy=()->{};
                            throw new IllegalStateException("Simulated helper shutdown failure");
                        };
                        control.child=lost;
                        control.listen(lost,prior,input==TalkHold.Input.TID);
                        assert !s.hold.live(System.nanoTime())&&!s.hold.canDrain()&&control.testing;
                        var dispatch=java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
                        SwingUtilities.invokeLater(dispatch::exit);assert dispatch.enter();
                        if(bluetooth)assert control.status.getText().equals("Button disconnected"):control.status.getText();
                        assert !lost.isAlive()&&control.needsRetest&&d.retest.isVisible()&&!d.hint.isVisible();
                        assert a.ptt.isVisible()==(screen!=2)&&!control.use.isEnabled()&&control.owner==null;
                        assert a.history.getFirst().contains("PTT unavailable");
                        s.routeMissing=true;d.refresh();assert !d.retest.isVisible()&&d.hint.isVisible();
                        s.routeMissing=false;d.refresh();d.retest.doClick(0);
                        assert control.onPage()&&a.session==s&&s.online;
                        control.close();d.showPage(0);
                        control.disconnected(prior,true,"stale");
                        assert !d.retest.isVisible()&&!control.needsRetest&&d.hint.isVisible();
                    }
                }
                System.out.println("PASS TID, AINA and controller loss restores Auto PTT, honors Hide and offers retest");
                m.disconnect();
            }
        }finally{a.session=null;a.dispose();}
        System.out.println("PASS Space focus, Escape, End PTT, TID, AINA and controller startup disconnect and fresh press");
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsPttTest.class.desiredAssertionStatus())throw new AssertionError();
        if(args.length==1&&args[0].equals("partial-report")){
            long stamp=System.currentTimeMillis();
            System.out.print("BUTTON 0 "+stamp+"\r\nBUTTON 5 "+stamp+"\r\nBUTTON ");
            System.out.flush();
            Thread.sleep(5000);
            return;
        }
        System.loadLibrary("relay");
        controllers();
        assert Hotkey.pollPress(0,false)==-1&&Hotkey.pollPress(0,true)==-1;
        Loop.openingInterruption();
        try{SwingUtilities.invokeAndWait(()->{try{verify();}catch(Exception e){throw new RuntimeException(e);}});}
        catch(Throwable t){t.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
