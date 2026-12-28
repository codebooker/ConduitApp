package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import javax.swing.SwingUtilities;
import java.awt.Toolkit;

// Isolated profile. The Master never starts and cannot reserve the radio.
public final class MacDispatchTest {
    static void flush(){
        var queue=Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
        SwingUtilities.invokeLater(queue::exit);
        if(!queue.enter())throw new AssertionError();
    }
    static void waitFor(java.util.function.BooleanSupplier ready){
        long end=System.nanoTime()+4_000_000_000L;
        while(!ready.getAsBoolean()){
            if(System.nanoTime()>end)throw new AssertionError("UI timeout");
            flush();
            java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
        }
    }
    static void checkLabel(javax.swing.JComboBox<String> box,String prefix,String hint){
        String name=(String)box.getSelectedItem();
        String expected=prefix+name;
        var row=(javax.swing.JLabel)box.getRenderer().getListCellRendererComponent(
            new javax.swing.JList<String>(),name,-1,false,false);
        assert row.getText().equals(expected):row.getText();
        var a=box.getAccessibleContext();
        assert a.getAccessibleName().endsWith(expected):a.getAccessibleName();
        assert a.getAccessibleDescription().equals(box.getToolTipText())&&box.getToolTipText().contains(hint);
    }
    static void playback(Conduit a,Session s){
        var gate=new java.util.concurrent.CountDownLatch(1);
        var opened=new java.util.concurrent.atomic.AtomicBoolean();
        var closed=new java.util.concurrent.atomic.AtomicInteger();
        var count=new java.util.concurrent.atomic.AtomicInteger();
        var type=javax.sound.sampled.SourceDataLine.class;
        LiveOutput.Factory mock=()->type.cast(java.lang.reflect.Proxy.newProxyInstance(
            type.getClassLoader(),new Class<?>[]{type},(p,m,args)->{
                assert !SwingUtilities.isEventDispatchThread();
                switch(m.getName()){
                    case "open":
                        opened.set(true);
                        if(!gate.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError();
                        break;
                    case "close":closed.incrementAndGet();break;
                    case "available":return 960;
                    case "write":
                        int n=Math.min(80,(int)args[2]);count.addAndGet(n);return n;
                }
                return null;
            }));
        var audio=a.replayAudio;
        a.desk.refresh();
        assert a.ptt.isEnabled();
        audio.testSpeakers(mock);
        waitFor(opened::get);
        try{
            assert a.testSpeakers.getText().equals("Stop test")&&a.desk.replaying();
            s.online=false; // The disconnected fixture must never capture the microphone.
            a.press(TalkHold.Input.SPACE);
            assert !audio.active()&&!s.transmitting;
        }finally{gate.countDown();s.online=true;}
        waitFor(()->closed.get()==1);
        assert count.get()==0;
        audio.play(()->new byte[1920],mock);
        waitFor(()->!audio.active());
        assert count.get()==1920&&closed.get()==2;
        audio.testSpeakers(mock);
        waitFor(()->!audio.active());
        assert count.get()==8320&&closed.get()==3;
        s.speaker="K1ABC";
        audio.testSpeakers(mock);assert !audio.active();
        s.speaker="";
        var read=new java.util.concurrent.CountDownLatch(1);
        var entered=new java.util.concurrent.atomic.AtomicBoolean();
        var stale=new java.util.concurrent.atomic.AtomicBoolean();
        audio.play(()->{
            entered.set(true);
            read.await(4,java.util.concurrent.TimeUnit.SECONDS);return new byte[320];
        },()->{stale.set(true);return mock.get();});
        waitFor(entered::get);
        a.outputs.addItem("Other output");a.outputs.setSelectedItem("Other output");
        assert !audio.active();
        a.outputs.setSelectedIndex(0);
        read.countDown();
        audio.play(()->new byte[320],mock);
        waitFor(()->!audio.active());
        assert !stale.get()&&count.get()==8640;
        var paused=new java.util.concurrent.CountDownLatch(1);
        entered.set(false);
        audio.play(()->{
            entered.set(true);
            paused.await(4,java.util.concurrent.TimeUnit.SECONDS);
            return new byte[640];
        },mock);
        waitFor(entered::get);
        s.stream++; // RX started and ended before the UI could dispatch its cancellation.
        paused.countDown();
        waitFor(()->!audio.active());
        assert count.get()==8640;
        System.out.println("PASS Mac delayed speaker open canceled on PTT, partial writes, busy RX and device change during recording read");
    }
    static void discovery(Conduit a){
        waitFor(()->a.scan==null);
        var gate=new java.util.concurrent.CountDownLatch(1);
        var entered=new java.util.concurrent.atomic.AtomicInteger();
        var stale=new Conduit.Devices(java.util.Set.of("Old mic"),java.util.Set.of("Old speaker"));
        var fresh=new Conduit.Devices(java.util.Set.of("New mic"),java.util.Set.of("New speaker"));
        java.util.function.Supplier<Conduit.Devices> stalled=()->{
            entered.incrementAndGet();
            long deadline=System.nanoTime()+5_000_000_000L;
            while(gate.getCount()>0&&System.nanoTime()<deadline)try{gate.await(100,java.util.concurrent.TimeUnit.MILLISECONDS);}catch(InterruptedException ignored){}
            return stale;
        };
        a.inputs.addItem("Saved mic");a.outputs.addItem("Saved speaker");
        try{
            for(int i=1;i<=2;i++){
                int count=i;
                long start=System.nanoTime();
                a.refreshDevices(stalled,350);
                waitFor(()->entered.get()==count);
                a.inputs.setSelectedItem("Saved mic");a.outputs.setSelectedItem("Saved speaker");
                assert a.scan!=null&&System.nanoTime()-start<300_000_000L;
                System.out.println("Control delay ms "+(System.nanoTime()-start)/1_000_000);
                waitFor(()->a.scan==null);
                assert a.refreshAudio.isEnabled()&&a.detected==null;
                checkLabel(a.inputs,"Couldn’t check devices · ","Retry");
                checkLabel(a.outputs,"Couldn’t check devices · ","Retry");
            }
            a.refreshDevices(stalled,3000);
            waitFor(()->a.scan==null);
            assert entered.get()==2&&a.refreshAudio.isEnabled();
        }finally{gate.countDown();}
        waitFor(()->Conduit.discovery.getActiveCount()==0);
        a.inputs.setEnabled(false);
        a.refreshDevices(()->fresh,2000);
        waitFor(()->a.scan==null);
        flush();
        assert a.detected==fresh&&!a.inputs.isEnabled();
        assert a.inputs.getItemCount()==3&&a.inputs.getItemAt(1).equals("New mic");
        assert a.outputs.getItemCount()==3&&a.outputs.getItemAt(1).equals("New speaker");
        assert "Saved mic".equals(a.mic)&&"Saved speaker".equals(a.speaker);
        assert a.inputs.getSelectedItem().equals(a.mic)&&a.outputs.getSelectedItem().equals(a.speaker);
        checkLabel(a.inputs,"Not detected · ","another microphone");
        checkLabel(a.outputs,"Not detected · ","another speaker");
        var restored=new Conduit.Devices(java.util.Set.of(a.mic),java.util.Set.of(a.speaker));
        a.refreshDevices(()->restored,2000);
        waitFor(()->a.scan==null);
        checkLabel(a.inputs,"","Saved mic");checkLabel(a.outputs,"","Saved speaker");
        a.inputs.setEnabled(true);a.inputs.setSelectedIndex(0);a.outputs.setSelectedIndex(0);
        checkLabel(a.inputs,"","Mac default");checkLabel(a.outputs,"","Mac default");
        assert a.mic==null&&a.speaker==null;
        System.out.println("PASS Mac mixer stalls, saturation, late results, saved selection and recovery");
    }
    static void picker(Conduit a)throws Exception{
        var b=a.accessory;
        a.desk.open(b);
        String mic="T TID-MIC123ABC ";
        String first=mic+"00000000-0000-4000-8000-000000000001";
        String second=mic+"00000000-0000-4000-8000-000000000002";
        int scan=b.generation;
        b.discovered(scan,first);
        assert b.devices.getItemAt(0).toString().equals("TID-MIC123ABC"):"Helper ID exposed in picker";
        b.discovered(scan,first.toLowerCase(java.util.Locale.ROOT));
        b.discovered(scan,first+" extra");
        b.discovered(scan,mic+"not-a-uuid");
        assert b.devices.getItemCount()==1;
        b.discovered(scan,second);
        assert b.selected()==null;
        b.open();
        assert b.child==null&&b.status.getText().contains("Choose");
        assert b.devices.getItemAt(0).toString().equals("TID-MIC123ABC · Button 1");
        assert b.devices.getItemAt(1).toString().equals("TID-MIC123ABC · Button 2");
        b.devices.setSelectedIndex(1);
        var old=b.selected();
        assert old.command().equals(second);
        var renderer=b.devices.getRenderer();
        var row=renderer.getListCellRendererComponent(new javax.swing.JList<>(),old,1,false,false);
        assert row.getAccessibleContext().getAccessibleName().equals("TID-MIC123ABC · Button 2");
        a.desk.settings.select("Settings");
        assert b.devices.getItemCount()==0;
        a.desk.open(b);
        b.discovered(scan,first);
        assert b.devices.getItemCount()==0;
        b.discovered(b.generation,second);
        b.discovered(b.generation,first);
        b.devices.setSelectedIndex(0);
        assert b.selected()!=old&&b.selected().command().equals(second);
        // The pipe stays idle. Feed simulated edges to the real test and enable paths.
        for(int step=0;step<4;step++){
            var proc=new ProcessBuilder("/bin/cat").start();
            try{
                b.beginTest(b.generation,step==0?old:b.selected(),proc);
                if(step==0){assert b.child==null;continue;}
                assert b.child==proc&&b.testing&&!b.ready;
                b.event(b.generation,true,true);flush();
                assert !b.use.isEnabled();
                b.event(b.generation,false,true);flush();
                assert b.ready&&b.use.isEnabled()&&b.testing;
                assert b.count.getText().equals("Presses 1     Releases 1");
                if(step==1){
                    int retired=b.generation;
                    b.devices.setSelectedIndex(1);
                    b.event(retired,true,true);b.event(retired,false,true);flush();
                    assert b.child==null&&!b.use.isEnabled()&&!b.ready;
                    assert b.count.getText().equals("Presses 0     Releases 0");
                }else if(step==2){
                    a.desk.showPage(0);
                    assert b.child==null&&b.devices.getItemCount()==0;
                    a.desk.open(b);
                    b.discovered(b.generation,first);
                }else{
                    b.use.doClick(0);
                    assert a.desk.page==0&&!b.testing&&b.child==proc&&b.ready;
                    assert !b.devices.isEnabled();
                    b.disconnected(scan,"Old device lost");flush();
                    assert !b.testing&&b.child==proc&&b.ready;
                    b.close();
                    assert b.devices.isEnabled();
                }
            }finally{proc.destroyForcibly();}
        }
        System.out.println("PASS Mac identical names, accessible labels, reverse scan, retired choices, test ownership and enabled navigation");
    }
    static void favorites(Conduit a)throws Exception{
        var desk=a.desk;
        int bm=91,tgif=Destination.Network.TGIF_NET.group(91),direct=Destination.PRIVATE+3100002;
        a.tune(bm);a.picks.clear();a.saveFavorite(bm);
        assert !desk.steps[0].isEnabled()&&!desk.steps[1].isEnabled();
        a.saveFavorite(tgif);assert a.picks.size()==2;
        assert !a.favoriteTitle(bm).equals(a.favoriteTitle(tgif));
        a.prefs.node("syncLabels").put("d91","World chat");desk.refresh();
        assert desk.destination.getText().equals("World chat · TG 91")&&desk.destination.getIcon()!=null;
        assert desk.star.getToolTipText().startsWith("Saved")&&desk.steps[0].isEnabled();
        var original=java.util.List.copyOf(a.picks.values());
        a.saved.setSelectedValue(QuickTune.preview(bm),true);
        a.removeFavorite.doClick(0);a.removeFavorite.doClick(0);a.deleteFavorite();
        assert a.picks.size()==1&&a.saved.isSelectionEmpty()&&!a.removeFavorite.isEnabled();
        assert a.favMessage.getText().contains("World chat")&&a.undoFavorite.isVisible();
        a.radio.refresh();assert a.saved.isSelectionEmpty()&&a.station.destination()==bm;
        a.undoFavorite.doClick(0);
        assert original.equals(java.util.List.copyOf(a.picks.values()))&&a.labelFor(bm).equals("World chat");
        assert a.prefs.node("favoriteOrder").getInt("d91",-1)==0;
        a.favSearch.setText("world chat");assert a.favs.size()==1;
        a.removeFavorite.doClick(0);assert a.favs.isEmpty();
        a.undoFavorite.doClick(0);assert a.favs.size()==1&&a.favSearch.getText().equals("world chat");
        assert original.equals(java.util.List.copyOf(a.picks.values()))&&a.station.destination()==bm;
        a.favSearch.setText("TGIF");assert a.favs.size()==1;
        a.removeFavorite.doClick(0);a.saveFavorite(tgif);
        assert !a.undoFavorite.isVisible()&&a.picks.size()==2;
        System.out.println("PASS Mac favorites repeated removal, label, order, filtered Undo and re-add");
    }
    static void mouse(Conduit a,TalkHold hold){
        var parent=a.ptt.getParent();
        for(var source:TalkHold.Input.values()){
            for(int step=0;step<2;step++){
                a.ptt.setEnabled(true);
                hold.start(source,System.nanoTime(),180);
                if(step==0)parent.remove(a.ptt);else a.ptt.setEnabled(false);
                boolean other=source!=TalkHold.Input.MOUSE;
                assert hold.live(System.nanoTime())==other:"PTT control loss "+source+" step "+step;
                assert hold.canDrain()==other;
                hold.stop();
                if(step==0)parent.add(a.ptt,"ptt");
            }
        }
        a.ptt.setEnabled(true);
        var input=TalkHold.Input.MOUSE;
        long[] physical={42};
        java.util.function.LongSupplier probe=()->physical[0];
        assert MacLifecycle.mouseStamp()>=-1;
        assert !hold.startIfCurrent(input,0,180,()->true,probe,41);
        assert hold.startIfCurrent(input,0,180,()->true,probe,42);
        assert hold.live(1);
        physical[0]=43;
        assert !hold.live(2)&&!hold.canDrain();
        assert hold.startIfCurrent(input,0,180,()->true,probe,43);
        physical[0]=-1;
        assert !hold.live(1)&&hold.canDrain();
        assert !hold.startIfCurrent(input,0,180,()->true,probe,-1);
        long now=System.currentTimeMillis();
        a.cancelMouse();
        assert !a.freshMouse(now,now)&&!a.freshMouse(now+10,now+311);
        a.mouseBegan=a.mouseRetired+1;
        assert a.freshMouse(a.mouseBegan,a.mouseBegan);
        hold.start(input,0,180);
        a.mouseUp(a.mouseBegan-1);
        assert hold.live(1);
        a.mouseUp(a.mouseBegan);
        assert !hold.live(2)&&hold.canDrain();
        System.out.println("PASS Mac mouse removal and disable across four owners, stale clicks, missed release and second click");
    }
    static void busyChannel(Conduit a,Session s){
        var d=a.desk;
        var stale=new Journal.Entry("old","","K1OLD","TG 91",0,"");
        var current=new Journal.Entry("new","","K1NEW","TG 91",0,"");
        d.showPage(0);
        s.latest=stale;
        for(boolean keyboard:new boolean[]{false,true}){
            s.live=current;s.stream++;s.speaker="K1NEW";
            d.refreshChannel();
            assert !a.ptt.isEnabled()&&a.ptt.getText().startsWith("Channel busy"):a.ptt.getText();
            assert d.badge.getText().equals("RX")&&d.replay.isEnabled();
            if(keyboard){
                var event=new java.awt.event.KeyEvent(d.radio,java.awt.event.KeyEvent.KEY_PRESSED,0,
                    java.awt.event.InputEvent.ALT_DOWN_MASK,java.awt.event.KeyEvent.VK_S,'s');
                assert a.radioKey(event,true,d.radio);
            }else d.replay.doClick(0);
            assert s.stream==s.skippedThrough&&!d.replay.isEnabled();
            assert d.badge.getText().equals("SKIPPED")&&!a.ptt.isEnabled();
            assert d.face.getAccessibleContext().getAccessibleName().startsWith("Skipped · K1NEW");
            s.path.state=MacPath.State.MISSING;
            a.status("Receiving · K1OLD");
            assert d.face.getToolTipText(null).startsWith("Network unavailable");
            s.path.state=MacPath.State.READY;
            s.playback.missing=true;d.refresh();
            assert d.face.getToolTipText(null).startsWith("Speaker unavailable");
            s.playback.missing=false;
            d.muted=true;d.refresh();
            assert a.ptt.getText().equals("Unmute to talk")&&!a.ptt.isEnabled();
            d.muted=false;
            s.speaker="";s.link.occupiedUntil=Master.now()+1500;
            d.refreshChannel();
            assert d.badge.getText().equals("BUSY")&&!a.ptt.isEnabled();
            s.link.occupiedUntil=Master.now();
            d.refreshChannel();
            assert a.ptt.isEnabled()&&d.badge.getText().equals("READY");
        }
        s.latest=s.live=null;
        long route=s.pressGeneration();
        s.link.occupiedUntil=Master.now()-20;
        assert !s.acceptsEdge(route,Accessory.elapsed()-80);
        assert s.acceptsEdge(route,Accessory.elapsed());
        assert !s.acceptsEdge(route,Accessory.elapsed()-301);
        var b=a.accessory;
        b.event(b.generation,true,true,Accessory.elapsed()-80);flush();
        assert b.owner==null&&!s.transmitting;
        b.event(b.generation,false,true);flush();
        s.link.occupiedUntil=0;
        System.out.println("PASS Mac stale TID press rejected after channel clearance, fresh edge eligible");
        a.status("Listening");
        System.out.println("PASS Mac live Skip and Option-S with stale identity, recovery priority and automatic channel clearance");
    }
    static void badges(Conduit a,Session s){
        var d=a.desk;
        var route=new MacPath.Route(java.net.InetAddress.getLoopbackAddress(),1);
        var button=a.accessory;
        boolean ready=button.ready;
        try{
            for(boolean hardware:new boolean[]{false,true}){
                button.ready=hardware;
                for(int page=0;page<4;page++){
                    d.showPage(page);
                    s.path.observe(s.link,s.hold,null,0);
                    d.refresh();d.updateTalkHint();
                    assert d.badge.getText().equals("NO ROUTE"):d.badge.getText()+" / "+a.ptt.getText();
                    assert !a.ptt.isEnabled()&&d.hint.getText().contains("network");
                    assert a.ptt.isVisible()!=hardware;
                    d.muted=true;d.refresh();assert d.badge.getText().equals("NO ROUTE");d.muted=false;
                    s.transmitting=true;d.refresh();
                    assert d.badge.getText().equals("End PTT")&&a.ptt.isVisible();
                    s.transmitting=false;
                    s.path.observe(s.link,s.hold,route,0);
                    s.path.observe(s.link,s.hold,route,0);
                    d.refresh();d.updateTalkHint();
                    assert d.badge.getText().equals("CHECKING")&&!a.ptt.isEnabled();
                    assert d.hint.getText().contains("station")&&a.ptt.getText().equals("Waiting for station");
                    assert !d.badge.getForeground().equals(Conduit.MINT);
                    java.util.concurrent.locks.LockSupport.parkNanos(3_000_000L);
                    s.link.acknowledge(Master.now());
                    s.path.observe(s.link,s.hold,route,0);
                    d.refresh();
                    assert d.badge.getText().equals("READY")&&a.ptt.isEnabled():d.badge.getText();
                }
            }
            System.out.println("PASS Mac route loss, waiting, fresh acknowledgment and TX stop on four pages with Auto PTT shown and hidden");
        }finally{button.ready=ready;d.showPage(0);}
    }
    static void test(Conduit a){
        var s=a.session=new Session(a,false);
        var button=a.accessory;
        var link=s.link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[1],s);
        s.online=true;link.connected=false;button.testing=false;
        try{
            playback(a,s);
            badges(a,s);
            busyChannel(a,s);
            mouse(a,s.hold);
            for(var panel:new String[]{"Bluetooth PTT","Offline audio test"})for(boolean back:new boolean[]{true,false}){
                a.desk.settings.select(panel);a.desk.showPage(3);
                button.event(button.generation,true,true);
                if(back)a.desk.settings.select("Settings");
                a.desk.showPage(0);
                flush();
                assert button.owner==null&&!s.transmitting:panel;
                button.event(button.generation,false,true);flush();
            }
            System.out.println("PASS queued TID down discarded across both test panels and both exit paths");
            // A helper may deliver a down only after the navigation has completed.
            a.desk.settings.select("Bluetooth PTT");a.desk.showPage(3);
            long oldEdge=Accessory.elapsed()-1;
            a.desk.showPage(0);
            assert !s.acceptsEdge(s.pressGeneration(),oldEdge);
            button.event(button.generation,true,true,oldEdge);flush();
            button.event(button.generation,true,true);flush();
            assert button.owner==null&&!s.transmitting;
            button.event(button.generation,false,true);flush();
            java.util.concurrent.locks.LockSupport.parkNanos(4_000_000);
            assert s.acceptsEdge(s.pressGeneration(),Accessory.elapsed());
            System.out.println("PASS timestamped TID and global edge gate after navigation, held repeat rejected");
            for(int phase=0;phase<8;phase++){
                s.path.state=switch(phase){
                    case 0->MacPath.State.MISSING;
                    case 1->MacPath.State.WAITING;
                    default->MacPath.State.READY;
                };
                s.switching=phase==2?3100:0;
                s.playback.missing=phase==6;
                button.event(button.generation,true,true);
                s.playback.missing=false;
                if(phase==7)s.playback.generation++;
                if(phase==4)s.path.generation++;
                if(phase==5)s.clearForSwitch();
                s.online=true;
                s.path.state=MacPath.State.READY;s.switching=0;
                flush();
                assert (button.owner==s)==(phase==3):"Unexpected PTT dispatch in phase "+phase;
                assert !s.transmitting&&!s.hold.live(System.nanoTime());
                button.event(button.generation,false,true);flush();
                assert button.owner==null;
            }
            System.out.println("PASS Mac TID presses during route loss, confirmation and retune ignored, fresh press dispatched");
        }finally{
            button.testing=true;a.session=null;link.discardUnstarted();
        }
    }
    static void settings(Conduit app){
        var desk=app.desk;
        var ui=desk.settings;
        desk.showPage(3);
        var mode=app.station.current;
        var target=app.station.target.getText();
        for(String[] pair:new String[][]{{"USB mic","Sound"},{"BM password","DMR networks"},
                {"TID-MIC","Push to talk"},{"transmit limit","Push to talk"},{"WRL","World Radio League Logbook"},
                {"too quiet","Sound"},{"TGIF password","DMR networks"},{"CSV","Export logbook"}}){
            ui.search.setText(pair[0]);
            assert ui.choices.get(pair[1]).getParent()==ui.matches:pair[0];
            assert app.session==null&&app.station.current==mode&&app.station.target.getText().equals(target);
        }
        int limit=app.seconds.getSelectedIndex(),shortcut=app.hotkey.chord.getSelectedIndex();
        boolean enabled=app.hotkey.enabled.isSelected();
        ui.search.setText("listen only");
        ui.choices.get("Push to talk").doClick(0);
        var names=new java.util.HashSet<String>();
        for(var child:app.seconds.getParent().getComponents()){
            if(child instanceof javax.swing.JComboBox<?> combo){
                names.add(combo.getAccessibleContext().getAccessibleName());
            }
        }
        assert names.equals(java.util.Set.of("Transmit limit (seconds)","On-screen PTT","Global PTT shortcut")):names;
        ui.back.doClick(0);
        assert app.session==null&&app.seconds.getSelectedIndex()==limit
            &&app.hotkey.chord.getSelectedIndex()==shortcut&&app.hotkey.enabled.isSelected()==enabled;
        System.out.println("PASS all three PTT selector accessibility names and unchanged settings after Back");
        ui.search.setText("TGIF password");
        ui.choices.get("DMR networks").doClick(0);
        assert app.station.current==mode&&app.station.target.getText().equals(target);
        ui.back.doClick(0);
        assert ui.current==ui.index&&ui.search.getText().equals("TGIF password");
        ui.search.setText("");
        app.prefs.remove("guided");app.prefs.remove("setupStarted");app.prefs.remove("setupSkipped");app.prefs.remove("call");
        assert ui.offerGuide();
        app.prefs.putBoolean("setupStarted",true);
        assert !ui.offerGuide()&&desk.resumeSetup();
        app.prefs.putBoolean("setupSkipped",true);
        assert !ui.offerGuide()&&!desk.resumeSetup();
        app.setupOpen=true;ui.advance();
        assert !app.station.connect.isVisible()&&ui.next.isVisible();
        long before=System.currentTimeMillis()-1;
        ui.advance();ui.select("Offline audio test");
        assert !app.currentLocalPress(before);
        var record=app.audioTests.record;
        var stale=new java.awt.event.KeyEvent(record,java.awt.event.KeyEvent.KEY_PRESSED,before,0,java.awt.event.KeyEvent.VK_SPACE,' ');
        assert app.radioKey(stale,true,record)&&!app.keyHeld&&app.spaceElsewhere;
        assert !app.radioKey(stale,true,record)&&!app.audioTests.capturing;
        var up=new java.awt.event.KeyEvent(record,java.awt.event.KeyEvent.KEY_RELEASED,System.currentTimeMillis(),0,java.awt.event.KeyEvent.VK_SPACE,' ');
        assert !app.radioKey(up,true,record)&&!app.spaceElsewhere;
        System.out.println("PASS old Space and repeats blocked on guided recording entry until release");
        assert ui.stage==2&&ui.back.isVisible()&&!ui.next.isVisible()&&!app.audioTests.returnLink.isVisible();
        ui.back.doClick(0);
        assert ui.stage==2&&ui.current==ui.pages.get("Sound")&&app.setupOpen;
        ui.previous.doClick(0);assert ui.stage==1;
        ui.endGuide();
        assert !app.setupOpen&&app.station.connect.isVisible();
        ui.select("Settings");desk.showPage(0);
        System.out.println("PASS Mac Settings search, read-only network navigation and guided audio return");
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest"))throw new AssertionError();
        System.loadLibrary("relay");
        try{
            SwingUtilities.invokeAndWait(()->{
                try{
                    FlatDarkLaf.setup();Skin.theme();
                    var prefs=Conduit.profile;
                    prefs.putInt("volume",101);
                    prefs.putInt("screenPTT",3);
                    prefs.node(QuickTune.Mode.BRANDMEISTER.name()).putInt("route",Integer.MAX_VALUE);
                    for(String chord:new String[]{null,"-1","12","invalid"}){
                        if(chord==null)prefs.remove("chord");else prefs.put("chord",chord);
                        prefs.putBoolean("globalPTT",true);
                        var recovered=new Conduit();
                        try{
                            var key=recovered.hotkey;
                            assert !key.enabled.isSelected()&&key.requested==0&&key.active==0;
                            assert !prefs.getBoolean("globalPTT",true)&&key.info.getText().contains("Off");
                            assert recovered.volume==65&&recovered.station.route.getSelectedIndex()==0;
                        }finally{recovered.dispose();}
                    }
                    prefs.putInt("volume",0);prefs.putInt("chord",11);prefs.putInt("screenPTT",0);
                    var a=new Conduit();
                    assert a.volume==0&&a.hotkey.chord.getSelectedIndex()==11&&!a.hotkey.enabled.isSelected();
                    System.out.println("PASS malformed or missing global key stays off, invalid volume, route and screen choices, preserved mute and F11");
                    try{settings(a);discovery(a);a.station.call.setText("N0ABC");picker(a);test(a);favorites(a);}
                    finally{a.dispose();Conduit.profile.removeNode();}
                }catch(Exception e){throw new RuntimeException(e);}
            });
        }catch(Throwable e){e.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
