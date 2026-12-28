package local.relay.voice;

import javax.swing.*;
import java.net.*;
import java.util.Arrays;
import com.formdev.flatlaf.FlatDarkLaf;

// Real BrandMeister wire exchange on loopback. No microphone or Internet connection.
public class PresetSyncTest extends Loop {
    Conduit app;
    Session radio;
    void nextDPlusCaller(){
        // Wire arrival and Session's stale-audio check must use the same clock.
        var now=new java.util.concurrent.atomic.AtomicLong(1000);
        var session=new Session(app,true,QuickTune.Mode.DSTAR,()->0L,now::get);
        var link=session.link=new Master("N0ABC","REF001",'C',"127.0.0.1",0,session);
        session.online=link.connected=true;
        var d=link.star;
        try{
            d.receive(DPlusReceiveTest.header(1,"W1ABC"),now.get());
            d.receive(DPlusReceiveTest.packet(29,32,1,0),now.addAndGet(20));
            d.receive(DPlusReceiveTest.packet(29,32,1,1),now.addAndGet(20));
            session.routeChanged(false);
            d.receive(DPlusReceiveTest.header(2,"K2ABC"),now.addAndGet(800));
            d.expire(now.addAndGet(349));
            assert link.bufferedOpeningMillis(now.get())>0;
            d.receive(DPlusReceiveTest.packet(29,32,2,0),now.incrementAndGet());
            assert session.speaker.equals("K2ABC")&&link.bufferedOpeningMillis(now.get())==0;
            assert session.routeMissing&&session.online&&session.queue.size()==3&&session.drops==0;
            var first=session.queue.remove();var second=session.queue.remove();var third=session.queue.remove();
            assert first.id()==second.id()&&third.id()>second.id()&&third.samples().length==160;
            d.receive(DPlusReceiveTest.packet(32,32,2,64),now.addAndGet(20));
            assert session.speaker.isEmpty();
            System.out.println("PASS Windows DPlus native decode retained the next caller through an 800 + 350 ms route gap");
        }finally{session.stop();session.end();}
    }
    // Keep the local socket alive through a simulated Windows route gap.
    // Master runs normally, with this test consuming decoded playback blocks.
    void nextCaller()throws Exception{
        byte[] header={0,0,4,0,0,91,0,0,5,0,0,0};
        byte[] audio=new byte[27];audio[3]=8;
        var link=radio.link;
        send(0x911,header);send(0x920,audio);send(0x920,audio);
        var one=radio.queue.poll(2,java.util.concurrent.TimeUnit.SECONDS);
        var two=radio.queue.poll(2,java.util.concurrent.TimeUnit.SECONDS);
        assert one!=null&&two!=null&&one.id()==two.id();
        radio.routeChanged(false);
        Thread.sleep(800);
        header[8]=6;send(0x911,header);
        Thread.sleep(350);
        send(0x920,audio);send(0x912,header);
        var third=radio.queue.poll(2,java.util.concurrent.TimeUnit.SECONDS);
        assert third!=null&&third.id()>two.id()&&third.samples().length==480;
        SwingUtilities.invokeAndWait(()->{
            assert app.session==radio&&radio.link==link&&radio.online&&link.isAlive();
            assert radio.routeMissing&&!app.ptt.isEnabled()&&app.recovery==null;
            radio.routeChanged(true);
        });
        System.out.println("PASS DMR second caller after 800 ms plus 350 ms during a Windows route gap without a second login");
    }
    void ready(int target)throws Exception{
        for(int i=0;i<200;i++){
            if(radio.online&&radio.switching==0&&radio.link.receivingOn(target)){
                SwingUtilities.invokeAndWait(()->{
                    assert app.station.destination()==target;
                    assert app.session==radio&&app.desk.steps[0].isEnabled();
                    assert app.desk.destination.getText().contains(""+target);
                });
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("No confirmed destination "+target);
    }
    byte[] change(byte[] original,int target)throws Exception{
        byte[] next=recv(0x901);
        SwingUtilities.invokeAndWait(()->{
            assert !app.canTune()&&!app.ptt.isEnabled()&&radio.latest==null;
            assert app.station.destination()!=target;
        });
        send(0x901,next);assert Arrays.equals(original,recv(0x902));send(0x902,original);
        ready(target);return next;
    }
    void sync()throws Exception{
        var copy=DeviceCopy.decode(DeviceSyncTest.sample(),"N0ABC");
        copy.grids.clear();copy.estimates.put("K1ABC","JO61VC");
        var fromPhone=DeviceCopy.decode(copy.encode(),"N0ABC");
        var row=copy.contacts.getFirst();row.put("grid","").put("imported",true);
        app.contacts.list.add(row);app.contacts.persist(row);
        assert app.station.listen.isSelected();
        fromPhone.mergePlan(app.contacts);assert fromPhone.contacts.isEmpty();fromPhone.apply(app);
        assert app.station.listen.isSelected():"Import changed the new profile default";
        app.station.listen.setSelected(false);
        fromPhone.apply(app);
        assert !app.station.listen.isSelected():"Repeat import reset PTT";
        assert app.contacts.list.size()==1;
        var map=app.contacts.globe;
        assert map.stations().get("K1ABC").equals("JO61VC")&&map.approximate.contains("K1ABC");
        assert app.desk.homeGlobe.stations().equals(map.stations());
        for(var view:new World[]{map,app.desk.homeGlobe}){
            view.map.setSize(340,340);
            var canvas=new java.awt.image.BufferedImage(340,340,java.awt.image.BufferedImage.TYPE_INT_RGB);
            var g=canvas.createGraphics();view.map.paint(g);g.dispose();
            assert view.map.pins.values().stream().anyMatch(v->v.contains("K1ABC")&&v.contains("Approximate")&&v.contains("JO61VC"));
        }
        assert DeviceCopy.capture(app,"N0ABC").estimates.get("K1ABC").equals("JO61VC");
        var persisted=new org.json.JSONObject(java.nio.file.Files.readString(app.contacts.folder.resolve(row.getString("id")+".json")));
        assert persisted.getString("estimate").equals("JO61VC");
        copy.grids.put("K1ABC","FN31");copy.mergePlan(app.contacts);copy.apply(app);
        assert !app.station.listen.isSelected():"Grid update reset PTT";
        app.station.listen.setSelected(true);copy.apply(app);
        assert app.station.listen.isSelected():"Import disabled Listen only";
        System.out.println("PASS fresh profile and repeat transfers preserve both Windows PTT choices");
        assert map.stations().get("K1ABC").equals("FN31")&&!map.approximate.contains("K1ABC");
        app.prefs.node("callerGrids").put("K1ABC","FN20AB");assert map.stations().get("K1ABC").equals("FN20AB");
        assert app.contacts.list.size()==1;
    }
    void runChecks()throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest"))throw new AssertionError();
        try(var socket=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=socket;s.setSoTimeout(3500);
            SwingUtilities.invokeAndWait(()->{
                try{
                    FlatDarkLaf.setup();Skin.theme();app=new Conduit();
                    app.station.call.setText("N0ABC");app.station.target.setText("91");sync();
                    app.picks.clear();for(int d:new int[]{91,3100})app.picks.put(QuickTune.preview(d),d);
                    radio=new Session(app,!Boolean.getBoolean("conduit.routeTest"));
                    radio.link=new Master("N0ABC",1234567,"127.0.0.1",s.getLocalPort(),91,"fixture".getBytes(),radio);
                    app.session=radio;app.station.lock(true);radio.link.start();
                }catch(Exception ex){throw new RuntimeException(ex);}
            });
            recv(0);send(2,new byte[4]);recv(3);send(0,new byte[0]);
            byte[] original=recv(0x901);send(0x901,original);ready(91);
            nextCaller();
            SwingUtilities.invokeAndWait(()->{
                radio.latest=new Journal.Entry("1700000000000-abc","","K1ABC","TG 91",1,"");
                app.desk.steps[1].doClick(0);
            });
            assert radio.routeAvailable();
            radio.hold.start(TalkHold.Input.SPACE,System.nanoTime(),10);
            radio.routeChanged(false);
            assert !radio.hold.live(System.nanoTime());
            var next=change(original,3100);
            SwingUtilities.invokeAndWait(()->{
                assert radio.routeMissing&&!app.ptt.isEnabled()&&app.desk.radioState(radio).equals("NO ROUTE");
                radio.routeChanged(true);app.desk.refresh();
                assert !radio.routeMissing&&radio.routeAvailable();
                assert radio.waitingForPeer&&!app.ptt.isEnabled()&&!radio.link.freshAck();
                assert app.desk.radioState(radio).equals("CHECKING");
            });
            s.setSoTimeout(7000);
            recv(0);
            long previous=radio.link.lastAck;
            radio.routeChanged(false);radio.routeChanged(true);
            send(0,new byte[0]);
            for(int i=0;i<200&&radio.link.lastAck==previous;i++)Thread.sleep(10);
            assert radio.link.lastAck!=previous&&!radio.link.freshAck();
            radio.checkPeerRoute();
            assert radio.waitingForPeer;
            recv(0);send(0,new byte[0]);
            for(int i=0;i<200&&!radio.link.freshAck();i++)Thread.sleep(10);
            radio.checkPeerRoute();
            s.setSoTimeout(3500);
            Object beforeTune=radio.pressTicket();
            long[] duringTune=new long[2];
            SwingUtilities.invokeAndWait(()->{
                app.desk.refresh();
                assert !radio.routePaused()&&radio.link.freshAck();
                assert app.ptt.isEnabled()==!radio.listen;
                assert !radio.hold.live(System.nanoTime());
                System.out.println("PASS old DMR probe stays locked, post-return heartbeat restores readiness without login or resuming PTT");
                var menu=app.desk.presetMenu();
                var list=(JPanel)((JScrollPane)menu.getComponent(0)).getViewport().getView();
                ((JButton)list.getComponent(0)).doClick(0);
                duringTune[0]=System.currentTimeMillis();duringTune[1]=Master.now();
            });
            change(next,91);
            if(!radio.listen){
                assert beforeTune!=null&&!radio.acceptsPress(beforeTune);
                assert radio.localPressTicket(duringTune[0])==null&&radio.elapsedPressTicket(duringTune[1])==null;
                assert radio.acceptsPress(radio.pressTicket());
                System.out.println("PASS completed TG 3100 to TG 91 retune rejects queued press and permits fresh press");
            }
            SwingUtilities.invokeAndWait(()->{
                radio.transmitting=true;app.desk.step(1);assert radio.switching==0;radio.transmitting=false;
                app.tune(Destination.reflector("REF030 C"));
                assert radio.replacement!=null&&radio.replacement.listen==radio.listen&&radio.replacement.mode==QuickTune.Mode.DSTAR;
                app.connect();assert radio.replacement==null&&radio.manual;
            });
            radio.link.join(2000);assert !radio.link.isAlive();
            nextDPlusCaller();
        }
    }
    public static void main(String[] args){
        try{
            System.loadLibrary("relay");
            new PresetSyncTest().runChecks();
            System.out.println("PASS connected arrow and dropdown, confirmed TG 91 → 3100 → 91, pending PTT lock, cross-mode cancellation and duplicate estimate repair");
            Conduit.profile.removeNode();System.exit(0);
        }catch(Throwable ex){ex.printStackTrace();System.exit(1);}
    }
}
