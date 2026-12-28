package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.awt.*;
import java.net.*;
import java.util.Arrays;
import javax.swing.*;

/** Exercise the native tray in a disposable profile without sending notifications. */
public final class WindowsTrayTest {
    static Conduit app;
    static void check(String expected){
        assert app.tray!=null;
        assert app.tray.getToolTip().equals("Conduit · "+expected):app.tray.getToolTip();
    }
    static void playback(){
        var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        try{
            s.online=true;
            app.prefs.putBoolean("notify",true);app.syncTray();
            check("Listening");
            var icon=app.tray;
            assert Arrays.asList(SystemTray.getSystemTray().getTrayIcons()).contains(icon);
            int changes=app.history.size();
            app.replayAudio.play(()->new byte[0],()->{throw new AssertionError();});
            check("Replaying");
            app.desk.replay();check("Listening");
            s.speaker="K1ABC";s.stream=1;
            s.live=s.latest=new Journal.Entry("test","","K1ABC","TG 91",1,"");
            app.desk.refresh();check("Receiving");
            app.prefs.putBoolean("notifyDestination",true);app.syncTray();
            check("Receiving · "+s.mode.label+" · "+m.target());
            app.prefs.putBoolean("notifyDestination",false);app.syncTray();
            m.traffic(false);
            app.desk.replay();check("Listening");
            assert s.skippedThrough==1&&s.channelBusy()&&!app.ptt.isEnabled();
            s.stream++;app.desk.refresh();check("Receiving");
            app.desk.mute();check("Muted");app.desk.mute();
            s.speaker="";s.routeMissing=true;app.desk.refresh();check("Listening · Network unavailable");
            s.routeMissing=false;s.transmitting=true;app.desk.refresh();check("Transmitting");
            s.transmitting=false;app.desk.refresh();check("Listening");
            assert app.tray==icon&&app.history.size()==changes;
            app.prefs.putBoolean("notify",false);app.syncTray();
            assert app.tray==null&&!Arrays.asList(SystemTray.getSystemTray().getTrayIcons()).contains(icon);
        }finally{app.session=null;m.discardUnstarted();}
    }
    enum Handoff { LIVE, SKIP, MUTE, END, SPEAKER, SPEAKER_FIRST }
    static void listenerRoute(Handoff action)throws Exception{
        var s=app.session=new Session(app,true,QuickTune.Mode.IAX);
        var m=s.link=WindowsCallerLevelTest.radio(s);
        try{
            s.wasOnline=s.online=m.connected=true;
            app.prefs.putBoolean("notify",true);app.syncTray();
            int changes=app.history.size();
            long sleep=s.suspendedMs();
            s.observeRoute(new long[]{1},sleep);
            s.station("K1ABC");
            app.leveling=false;
            var pcm=new short[160];
            Arrays.fill(pcm,(short)1234);
            s.audio(0,IaxLink.pack(pcm));app.desk.refresh();check("Receiving");
            s.observeRoute(new long[]{2},sleep);
            s.audio(0,IaxLink.pack(pcm));app.desk.refresh();check("Receiving · Checking connection");
            assert s.waitingForPeer&&s.pressTicket()==null;
            s.observeRoute(null,sleep);app.desk.refresh();check("Receiving · Network unavailable");
            assert s.routeMissing&&s.pressTicket()==null;
            if(action==Handoff.LIVE){
                var original=s.link;
                for(int i=0;i<100;i++){
                    boolean failed=i%2==0;
                    s.checkPeerRoute(()->{
                        if(failed)throw new IllegalStateException("adapter unavailable");
                        return null;
                    });
                    s.audio(0,IaxLink.pack(pcm));
                    assert Arrays.equals(s.queue.remove().samples(),pcm);
                    app.desk.refresh();
                    String reason=failed?"Network check failed":"Network unavailable";
                    check("Receiving · "+reason);
                    assert app.desk.face.getAccessibleContext().getAccessibleName().startsWith(reason);
                    assert s.link==original&&s.online&&s.routeMissing&&!s.waitingForPeer&&!s.link.freshAck();
                }
                System.out.println("PASS 100 overlapping adapter errors and missing routes with uninterrupted IAX samples");
            }
            s.observeRoute(new long[]{3},sleep);
            app.desk.refresh();check("Receiving · Checking connection");
            app.prefs.putBoolean("notifyDestination",true);app.syncTray();
            check("Receiving · Checking connection · "+s.mode.label+" · "+m.target());
            app.prefs.putBoolean("notifyDestination",false);app.syncTray();
            s.audio(0,IaxLink.pack(pcm));
            for(int i=0;i<3;i++)assert Arrays.equals(s.queue.remove().samples(),pcm);
            assert s.stream==1&&s.drops==0;
            switch(action){
                case LIVE->{}
                case SKIP->app.desk.replay();
                case MUTE->app.desk.mute();
                case END->{s.audio(0,null);app.desk.refresh();}
                case SPEAKER,SPEAKER_FIRST->{
                    s.playback.missing=true;app.desk.refresh();
                    check("Speaker unavailable · Checking connection");
                    app.prefs.putBoolean("notifyDestination",true);app.syncTray();
                    check("Speaker unavailable · Checking connection · "+s.mode.label+" · "+m.target());
                    app.prefs.putBoolean("notifyDestination",false);app.syncTray();
                    if(action==Handoff.SPEAKER_FIRST){
                        s.playback.missing=false;app.desk.refresh();
                        check("Receiving · Checking connection");
                    }
                }
            }
            String state=switch(action){
                case LIVE,SPEAKER_FIRST->"Receiving";
                case SKIP,END->"Listening";
                case MUTE->"Muted";
                case SPEAKER->"Speaker unavailable";
            };
            check(state+" · Checking connection");
            assert s.waitingForPeer&&s.pressTicket()==null;
            Thread.sleep(8);
            m.acknowledge(s.elapsedTimeMs());s.routeChanged(true);app.desk.refresh();
            check(state);
            assert !s.routePaused()&&s.pressTicket()==null&&app.history.size()==changes;
            if(action==Handoff.MUTE){app.desk.mute();check("Receiving");}
            if(action==Handoff.SPEAKER){s.playback.missing=false;app.desk.refresh();check("Receiving");}
            System.out.println("PASS receive-only tray, three exact IAX blocks, route loss, "+action+" before fresh acknowledgment and recovery");
        }finally{app.session=null;m.discardUnstarted();}
    }
    static void overlappingLoss()throws Exception{
        for(boolean listen:new boolean[]{true,false})for(boolean show:new boolean[]{true,false})
        for(boolean audioFirst:new boolean[]{true,false}){
            var speaker=new WindowsRecoveryTest.Endpoint();
            var s=app.session=new Session(app,listen,QuickTune.Mode.IAX,speaker::line);
            var m=s.link=WindowsCallerLevelTest.radio(s);
            String suffix=show?" · "+s.mode.label+" · "+m.target():"";
            try(var output=s.playback){
                output.openForSession(false,System.nanoTime());
                s.wasOnline=s.online=m.connected=true;
                app.prefs.putBoolean("notifyDestination",show);app.syncTray();
                check("Listening"+suffix);
                Object old=s.pressTicket();
                assert (old==null)==listen;
                if(!listen)s.hold.start(TalkHold.Input.AINA,System.nanoTime(),30);
                speaker.open=false;
                assert !output.ready(System.nanoTime())&&!s.hold.live(System.nanoTime());
                s.routeChanged(false);app.desk.refresh();
                check("Speaker unavailable · Network unavailable"+suffix);
                s.routeChanged(true);app.desk.refresh();
                check("Speaker unavailable · Checking connection"+suffix);
                assert s.pressTicket()==null;
                if(audioFirst){
                    output.reopen();assert output.ready(System.nanoTime());app.desk.refresh();
                    check("Listening · Checking connection"+suffix);
                    assert s.pressTicket()==null;
                }
                Thread.sleep(5);
                m.acknowledge(s.elapsedTimeMs());s.routeChanged(true);app.desk.refresh();
                assert !s.routePaused();
                if(!audioFirst){
                    check("Speaker unavailable"+suffix);
                    assert s.pressTicket()==null;
                    output.reopen();assert output.ready(System.nanoTime());app.desk.refresh();
                }
                check("Listening"+suffix);
                assert !s.acceptsPress(old)&&!s.hold.live(System.nanoTime())&&!s.transmitting;
                assert (s.pressTicket()==null)==listen;
            }finally{app.session=null;m.discardUnstarted();}
        }
        app.prefs.putBoolean("notifyDestination",false);app.syncTray();
        System.out.println("PASS 8 minimized speaker and route recovery cases, destination privacy, listen lock and fresh PTT");
    }
    static void parrot()throws Exception{
        var local=InetAddress.getByName("127.0.0.1");
        try(var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
            var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
            var m=s.link=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),9990,new byte[]{1},s,true);
            m.socket=peer;s.online=m.connected=true;m.acknowledge(Master.now());
            app.prefs.putBoolean("notify",true);app.syncTray();check("Listening");
            assert app.trayText(true).startsWith("Conduit · Parrot ready · ");
            m.beginEcho();m.endCall();app.refreshTray();check("Waiting for echo");
            assert m.stopWaitingForEcho();app.refreshTray();check("Listening");
            app.session=null;m.disconnect();
        }
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsTrayTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        int exit=0;
        try{
            SwingUtilities.invokeAndWait(()->{
                try{
                    FlatDarkLaf.setup();Skin.theme();app=new Conduit();BackgroundReply.show(app);
                    app.setState(Frame.ICONIFIED);
                }catch(Exception e){throw new RuntimeException(e);}
            });
            WindowsBackgroundTest.await(()->app.getState()==Frame.ICONIFIED,"minimize");
            SwingUtilities.invokeAndWait(()->{
                assert app.tray==null;
                playback();
                try{
                    for(var action:Handoff.values())listenerRoute(action);
                    overlappingLoss();
                    parrot();
                }catch(Exception e){throw new RuntimeException(e);}
                var icon=app.tray;
                for(var action:icon.getActionListeners())
                    action.actionPerformed(new java.awt.event.ActionEvent(icon,0,"restore"));
            });
            WindowsBackgroundTest.await(()->app.getState()==Frame.NORMAL&&app.tray==null,"tray removal on restore");
            // Notifications were enabled before this minimize. No connection
            // change should be necessary for the tray icon to return.
            SwingUtilities.invokeAndWait(()->app.setState(Frame.ICONIFIED));
            WindowsBackgroundTest.await(()->app.getState()==Frame.ICONIFIED&&app.tray!=null,"tray on minimize");
            SwingUtilities.invokeAndWait(()->{
                check("Offline");
                app.prefs.putBoolean("notify",false);app.syncTray();
                assert app.tray==null;
            });
            System.out.println("PASS Windows tray opt-in, replay, live receive, Skip, privacy, mute, TX, route loss, Parrot and restore");
        }catch(Throwable e){e.printStackTrace();exit=1;}
        finally{SwingUtilities.invokeAndWait(()->{if(app!=null)app.dispose();});Conduit.profile.removeNode();}
        System.exit(exit);
    }
}
