package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.awt.Frame;
import java.net.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.swing.*;
import static local.relay.voice.IaxFrame.*;
import static local.relay.voice.IaxLoopbackTest.*;

/** Interactive desktop required. Two off-screen windows, one local receive-only call. */
public final class WindowsBackgroundTest {
    static Conduit app;
    static JFrame other;
    static void await(BooleanSupplier ready,String operation)throws Exception{
        long deadline=System.nanoTime()+3_000_000_000L;
        while(!ready.getAsBoolean()){
            if(System.nanoTime()>deadline)throw new AssertionError(operation);
            Thread.sleep(15);
        }
    }
    static void speech(DatagramSocket server,Session s,int local,int seq)throws Exception{
        send(server,full(567,local,20*(seq-1),seq,1,VOICE,4,IaxJitterTest.packet(seq)));
        assert read(server).command(ACK);
        var block=s.queue.poll(2,TimeUnit.SECONDS);
        assert block!=null&&block.samples().length==160&&s.active&&s.online&&s.link.connected;
        assert java.util.Arrays.equals(block.samples(),G711.ULAW.decode(IaxJitterTest.packet(seq))):"wrong audio at "+seq;
        assert app.session==s&&!s.transmitting&&!s.link.reserve();
    }
    static void replaceControl(Session s){
        var d=app.desk;
        for(var source:TalkHold.Input.values()){
            d.mainAction.show(d.primary,"ptt");
            assert app.ptt.isShowing();
            s.hold.start(source,System.nanoTime(),30);
            d.primary.remove(app.ptt);
            if(source==TalkHold.Input.MOUSE)assert !s.hold.live(System.nanoTime())&&!s.hold.canDrain();
            else assert s.hold.live(System.nanoTime()):source;
            d.primary.add(app.ptt,"ptt");s.hold.stop();
        }
        d.mainAction.show(d.primary,"ptt");
        s.hold.start(TalkHold.Input.MOUSE,System.nanoTime(),30);
        app.mouseBegan=900;
        app.mouseUp(899);assert s.hold.live(System.nanoTime());
        app.mouseUp(900);assert !s.hold.live(System.nanoTime())&&s.hold.canDrain();
        s.hold.start(TalkHold.Input.MOUSE,System.nanoTime(),30);
        d.mainAction.show(d.primary,"listen");
        assert !s.hold.live(System.nanoTime())&&!s.hold.canDrain();
        d.refresh();
        System.out.println("PASS detached and hidden mouse PTT, stale release, other owners preserved on live receive-only IAX");
    }
    static void background(Session s,DatagramSocket server,int local)throws Exception{
        await(()->!app.isFocused()&&Hotkey.localWindow()==0,"external foreground");
        speech(server,s,local,2);
        SwingUtilities.invokeAndWait(()->replaceControl(s));
        int seq=3;
        for(var input:new TalkHold.Input[]{TalkHold.Input.TID,TalkHold.Input.AINA,
                TalkHold.Input.CONTROLLER,TalkHold.Input.GLOBAL}){
            var down=new java.util.concurrent.atomic.AtomicBoolean(true);
            if(input==TalkHold.Input.GLOBAL)
                s.hold.startGlobal(System.nanoTime(),30,new TalkHold.Chord(down::get,()->true));
            else s.hold.start(input,System.nanoTime(),30);
            speech(server,s,local,seq++);
            SwingUtilities.invokeAndWait(()->app.setState(Frame.ICONIFIED));
            await(()->(app.getExtendedState()&Frame.ICONIFIED)!=0,"background minimize");
            speech(server,s,local,seq++);
            s.hold.release(TalkHold.Input.SPACE);
            assert s.hold.live(System.nanoTime()):input;
            SwingUtilities.invokeAndWait(()->app.setState(Frame.NORMAL));
            await(()->(app.getExtendedState()&Frame.ICONIFIED)==0,"background restore");
            speech(server,s,local,seq++);
            assert !app.isFocused()&&Hotkey.localWindow()==0&&s.hold.live(System.nanoTime()):input;
            if(input==TalkHold.Input.GLOBAL)down.set(false);
            else s.hold.release(input);
            assert !s.hold.live(System.nanoTime())&&s.hold.canDrain():input;
            down.set(true);
            speech(server,s,local,seq++);
            assert !s.hold.live(System.nanoTime())&&s.drops==0;
            if(input==TalkHold.Input.GLOBAL)assert !s.hold.canDrain();
        }
    }
    static void foreground(Session s,DatagramSocket server,int local)throws Exception{
        await(()->app.isFocused()&&Hotkey.localWindow()!=0,"Conduit foreground");
        long window=Hotkey.localWindow();
        speech(server,s,local,2);
        SwingUtilities.invokeAndWait(()->replaceControl(s));
        // Only the hold state is simulated. The session is listen-only.
        s.hold.start(TalkHold.Input.SPACE,System.nanoTime(),30,new TalkHold.Local(window,Hotkey::localWindow,()->true));
        assert s.hold.live(System.nanoTime());
        SwingUtilities.invokeAndWait(()->other.setVisible(true));
        await(()->other.isFocused()&&Hotkey.localWindow()!=window,"second window foreground");
        assert !s.hold.live(System.nanoTime())&&!s.hold.canDrain();
        speech(server,s,local,3);
        SwingUtilities.invokeAndWait(()->app.setState(Frame.ICONIFIED));
        await(()->(app.getExtendedState()&Frame.ICONIFIED)!=0,"minimize");
        speech(server,s,local,4);
        SwingUtilities.invokeAndWait(()->{app.setState(Frame.NORMAL);other.dispose();app.toFront();});
        await(()->app.isFocused()&&Hotkey.localWindow()==window,"restore");
        assert !s.hold.live(System.nanoTime());
        speech(server,s,local,5);
        s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
        SwingUtilities.invokeAndWait(()->other.setVisible(true));
        await(()->other.isFocused()&&!app.isFocused(),"background hardware hold");
        SwingUtilities.invokeAndWait(()->{});
        assert s.hold.live(System.nanoTime());
        s.hold.release(TalkHold.Input.TID);assert !s.hold.live(System.nanoTime());
        speech(server,s,local,6);
        assert s.drops==0;
    }
    static void call(boolean external)throws Exception{
        try(var server=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            server.setSoTimeout(3000);
            var s=new Session(app,true,QuickTune.Mode.IAX);
            var node=new IaxNode(Destination.iaxCode("12345"),"127.0.0.1:"+server.getLocalPort(),"fixture","12345","iaxrpt");
            Master m=s.link=new Master("N0ABC",node,new byte[]{1},s);
            // Bypass leveling only in this isolated profile to compare every decoded sample.
            SwingUtilities.invokeAndWait(()->{app.leveling=false;app.session=s;});
            m.start();
            try{
                int local=incoming(server);
                send(server,full(567,local,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()));
                assert read(server).command(ACK);
                send(server,full(567,local,2,1,1,CONTROL,ANSWER,EMPTY));
                assert read(server).command(ACK);
                await(()->s.online,"local IAX answer");
                if(external)background(s,server,local);
                else foreground(s,server,local);
            }finally{
                SwingUtilities.invokeAndWait(()->app.session=null);
                m.disconnect();m.join(3000);
            }
            assert !m.isAlive()&&read(server).command(HANGUP);
            System.out.println(external?"PASS external foreground, TID, AINA, controller and global holds, minimize and restore on one receive-only Windows IAX socket":
                "PASS foreground, second window, minimized and restored audio on one Windows IAX socket, no transmit");
        }
    }
    static void waitForButton(boolean enabled)throws Exception{
        await(()->{
            var result=new java.util.concurrent.FutureTask<>(()->app.ptt.isEnabled()==enabled);
            try{SwingUtilities.invokeAndWait(result);return result.get();}
            catch(Exception e){throw new AssertionError(e);}
        },"PTT enabled="+enabled);
    }
    static void pressBoundaries()throws Exception{
        int cases=0;
        for(var mode:QuickTune.Mode.values()){
            var s=new Session(app,false,mode);
            var m=s.link=WindowsCallerLevelTest.radio(s);
            try{
                s.online=s.wasOnline=m.connected=true;
                Thread.sleep(8);
                long down=Master.now();
                Object queued=s.elapsedPressTicket(down);
                assert queued!=null:mode;
                // Use one fixed edge so a clock tick between checks cannot
                // move the boundary. The channel is clear at the deadline.
                for(int delta=-300;delta<=300;delta++){
                    m.occupiedUntil=down+delta;
                    assert s.acceptsPress(queued)==(delta<=0):mode+" delta "+delta;
                    assert (s.elapsedPressTicket(down)!=null)==(delta<=0):mode+" late "+delta;
                    cases++;
                }
                m.occupiedUntil=0;
                m.traffic(false);m.traffic(true);
                long firstEnd=m.occupiedUntil;
                Thread.sleep(2);
                m.traffic(false);m.traffic(true);
                assert m.occupiedUntil>firstEnd;
                Thread.sleep(Master.TURNAROUND_MS+12);
                assert !s.channelBusy()&&!s.acceptsPress(queued):mode;
                assert s.elapsedPressTicket(Master.now())!=null:mode;
            }finally{m.discardUnstarted();}
        }
        System.out.println("PASS "+cases+" PTT timing boundaries, two completed callers before dispatch, immediate fresh press");
    }
    static void busyChannel()throws Exception{
        var s=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        try{
            SwingUtilities.invokeAndWait(()->{
                app.session=s;s.online=true;
                app.desk.refresh();
                assert app.ptt.isEnabled();
            });
            var queued=s.pressTicket();
            assert queued!=null;
            m.traffic(false);
            // The EDT must be able to display a busy channel while the reader
            // owns the protocol lock. No network or microphone is opened.
            synchronized(m){waitForButton(false);}
            SwingUtilities.invokeAndWait(()->{
                s.speaker="K1ABC";s.stream=1;
                s.latest=s.live=new Journal.Entry("busy","","K1ABC","TG 91",1,"");
                app.desk.replay();
                assert s.skippedThrough==1&&app.ptt.getText().equals("Channel busy");
                app.desk.mute();assert app.ptt.getText().equals("Unmute to talk");
                s.waitingForPeer=true;app.desk.refresh();
                assert app.ptt.getText().equals("Waiting for station");
                s.waitingForPeer=false;app.desk.mute();s.speaker="";
                app.desk.refresh();assert app.desk.badge.getText().equals("BUSY");
            });
            m.traffic(true);
            assert s.pressTicket()==null;
            Thread.sleep(60);
            m.traffic(false); // New caller before the old turnaround deadline.
            Thread.sleep(200);
            assert s.channelBusy()&&s.pressTicket()==null;
            SwingUtilities.invokeAndWait(()->{assert !app.ptt.isEnabled();});
            long last=Master.now();
            m.traffic(false); // No END. The last packet must extend the guard.
            waitForButton(true);
            assert Master.now()-last>=1500&&!s.acceptsPress(queued);
            m.traffic(true);
            long pressed=Master.now(),wall=System.currentTimeMillis();
            Thread.sleep(Master.TURNAROUND_MS+10);
            assert s.pressTicket()!=null&&s.elapsedPressTicket(pressed)==null&&s.localPressTicket(wall)==null;
            assert !s.transmitting&&!s.hold.live(System.nanoTime());
            System.out.println("PASS skipped DMR, mute, network priority, second caller, missing END and delayed button rejection");
        }finally{
            SwingUtilities.invokeAndWait(()->{app.session=null;app.desk.refresh();});
            m.discardUnstarted();
        }
        for(var mode:new QuickTune.Mode[]{QuickTune.Mode.IAX,QuickTune.Mode.ECHOLINK}){
            var radio=new Session(app,false,mode);
            var link=radio.link=WindowsCallerLevelTest.radio(radio);
            try{
                if(link.iax!=null)link.iax.busy(true);else link.el.speechStarted();
                link.occupiedUntil=0;
                assert radio.channelBusy()&&link.reservationLost();
                if(link.iax!=null)link.iax.busy(false);else link.el.end();
                link.occupiedUntil=0;
                assert !radio.channelBusy()&&link.reservationLost();
            }finally{link.discardUnstarted();}
        }
        System.out.println("PASS IAX and EchoLink carrier remains busy beyond the packet guard");
        for(var mode:new QuickTune.Mode[]{QuickTune.Mode.ECHOLINK,QuickTune.Mode.M17,QuickTune.Mode.YSF,QuickTune.Mode.P25,QuickTune.Mode.NXDN}){
            var radio=new Session(app,false,mode);
            var link=radio.link=WindowsCallerLevelTest.radio(radio);
            try{
                radio.online=link.connected=true;link.acknowledge(Master.now());
                assert link.unlockGroup(link.tg,30,true)&&link.reserve()&&!link.reservationLost():mode;
                radio.hold.start(TalkHold.Input.AINA,System.nanoTime(),30);
                assert radio.reserveMicrophone("fixture");
                if(link.nxdn!=null){
                    int group=link.nxdn.radio.group;
                    var peer=new Nxdn("K1ABC",54321,group);
                    var other=new Nxdn("W1XYZ",123,group);
                    var wrongGroup=new Nxdn("K1ABC",54321,group-1);
                    var rx=link.nxdn;
                    rx.accept(peer.packet(false,0,null),43,Master.now());
                    long busy=link.occupiedUntil;
                    assert radio.channelBusy()&&busy-Master.now()>1000;
                    rx.accept(other.packet(true,0,null),43,Master.now());
                    rx.accept(wrongGroup.packet(true,0,null),43,Master.now());
                    rx.accept(peer.packet(true,0,null),42,Master.now());
                    assert link.occupiedUntil==busy:"unmatched NXDN END shortened busy time";
                    long at=Master.now();
                    rx.accept(peer.packet(true,0,null),43,at);
                    long until=link.occupiedUntil;
                    assert until>=at+Master.TURNAROUND_MS&&until<=Master.now()+Master.TURNAROUND_MS:
                        "matching NXDN END left "+(until-at)+" ms";
                    assert radio.channelBusy()&&radio.stream==0&&radio.queue.isEmpty();
                    Thread.sleep(Master.TURNAROUND_MS+15);
                    rx.accept(peer.packet(true,0,null),43,Master.now());
                    assert link.occupiedUntil==until:"duplicate NXDN END restarted turnaround";
                    System.out.println("PASS NXDN header-only 180 ms turnaround, foreign, wrong group, short and duplicate ends ignored");
                }else{
                    if(link.el!=null){link.el.speechStarted();link.el.end();}
                    else{link.traffic(false);link.traffic(true);}
                    // Simulate a stalled dispatch returning after the turnaround.
                    link.occupiedUntil=0;
                }
                assert link.reservationLost()&&!radio.channelBusy();
                radio.captureReserved(30,0,new ReadyCue(ReadyCue.Style.NONE),
                    ()->{throw new AssertionError("Opened a microphone on stale "+mode+" press");},
                    ()->{throw new AssertionError("Probed a microphone on stale "+mode+" press");},
                    0,()->0,"fixture");
                assert !radio.hold.canDrain()&&!radio.transmitting&&!link.transmitting();
                assert link.unlockGroup(link.tg,30,true)&&link.reserve()&&link.canStart()&&!link.reservationLost():mode;
                link.releaseGroup();
            }finally{link.discardUnstarted();}
        }
        System.out.println("PASS EchoLink, M17, YSF, P25 and NXDN retire stale reservation before opening mic and accept fresh hold");
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsBackgroundTest.class.desiredAssertionStatus())throw new AssertionError();
        var failureSeen=new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread.setDefaultUncaughtExceptionHandler((thread,error)->failureSeen.compareAndSet(null,error));
        try{
            System.loadLibrary("relay");
            boolean external=args.length==1&&args[0].equals("--external-foreground");
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                try{app=new Conduit();}catch(Exception e){throw new RuntimeException(e);}
                app.station.call.setText("N0ABC");app.setLocation(-5000,-5000);
                other=new JFrame("Focus test");other.setBounds(-5000,-5000,200,100);
                if(external){app.setAutoRequestFocus(false);app.setFocusableWindowState(false);}
                app.setVisible(true);
            });
            call(external);
            if(external&&Boolean.getBoolean("conduit.silentOutputCheck"))WindowsSpeakerPathTest.run(app);
            SwingUtilities.invokeAndWait(()->{
                try{pressBoundaries();}catch(Exception error){throw new RuntimeException(error);}
            });
            busyChannel();
            SwingUtilities.invokeAndWait(()->{other.dispose();app.dispose();});
            app.hotkey.worker.join(1000);
            assert !app.hotkey.worker.isAlive()&&app.hotkey.active==0&&app.hotkey.owner==null;
            System.out.println("PASS global hotkey worker terminated on disposal");
            Conduit.profile.removeNode();
            Thread.sleep(1150);
            SwingUtilities.invokeAndWait(()->{});
            if(failureSeen.get()!=null)throw new AssertionError("Background exception",failureSeen.get());
            System.out.println("PASS no callbacks into removed profile after disposal");
        }catch(Throwable failure){failure.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
