package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.awt.*;
import java.util.Arrays;
import javax.swing.*;

/** Disposable native menu bar item, no visible window, user profile, audio or radio. */
final class MacTrayTest {
    static void check(Conduit app,String expected){
        String text="Conduit · "+expected;
        assert app.tray!=null;
        assert text.equals(app.tray.getToolTip()):app.tray.getToolTip();
        assert text.equals(app.tray.getPopupMenu().getItem(0).getLabel());
    }
    enum Action { LIVE, SKIP, MUTE, END }
    static void handoff(Conduit app,Action action)throws Exception{
        var s=app.session=new Session(app,true,QuickTune.Mode.IAX);
        var m=s.link=MacCallerLevelTest.radio(s);
        try{
            s.online=true;
            var local=new MacPath.Route(java.net.InetAddress.getLoopbackAddress(),1);
            var moved=new MacPath.Route(local.source(),2);
            short[] pcm=new short[160];
            for(int i=0;i<pcm.length;i++)pcm[i]=(short)(i-80);
            assert !s.path.observe(m,s.hold,local,0);
            assert s.path.observe(m,s.hold,moved,0);
            s.audio(0,IaxLink.pack(pcm));app.desk.refresh();
            check(app,"Receiving · Checking connection");
            assert s.path.observe(m,s.hold,null,0);
            s.audio(0,IaxLink.pack(pcm));app.desk.refresh();
            check(app,"Receiving · Network unavailable");
            var face=app.desk.face.getAccessibleContext();
            assert !face.getAccessibleName().contains("PTT paused"):face.getAccessibleName();
            assert s.path.observe(m,s.hold,moved,0);
            s.audio(0,IaxLink.pack(pcm));app.desk.refresh();
            assert s.queue.size()==3&&s.stream==1&&s.drops==0;
            for(var block:s.queue)assert Arrays.equals(block.samples(),pcm);
            switch(action){
                case LIVE->{}
                case SKIP->app.desk.replay();
                case MUTE->app.desk.mute();
                case END->{s.audio(0,null);app.desk.refresh();}
            }
            String state=switch(action){
                case LIVE->"Receiving";
                case SKIP,END->"Listening";
                case MUTE->"Muted";
            };
            check(app,state+" · Checking connection");
            String detail=switch(action){case SKIP->"Skipped";case END->"Waiting for a fresh radio reply";default->state;};
            assert face.getAccessibleName().equals("Checking connection  •  "+detail):face.getAccessibleName();
            assert s.path.paused()&&!app.ptt.isEnabled();
            Thread.sleep(10);
            m.acknowledge(s.elapsedTimeMs());
            assert s.path.observe(m,s.hold,moved,0)&&!s.path.paused();
            app.desk.refresh();check(app,state);
            assert !app.ptt.isEnabled();
            if(action==Action.MUTE)app.desk.mute();
            System.out.println("PASS Mac listen-only IAX route change, loss, "+action+" before fresh acknowledgment");
        }finally{app.session=null;m.discardUnstarted();}
    }
    static void speakerLoss(Conduit app,boolean listener,boolean show,boolean speakerFirst)throws Exception{
        var s=app.session=new Session(app,listener,QuickTune.Mode.IAX);
        var m=s.link=MacCallerLevelTest.radio(s);
        try{
            s.online=true;
            var route=new MacPath.Route(java.net.InetAddress.getLoopbackAddress(),1);
            assert !s.path.observe(m,s.hold,route,0);
            app.prefs.putBoolean("notifyDestination",show);app.syncTray();
            String suffix=show?" · "+s.mode.label+" · "+m.target():"";
            s.playback.missing=true;
            assert s.path.observe(m,s.hold,null,0);
            var face=app.desk.face.getAccessibleContext();
            for(String reason:new String[]{"Network unavailable","Checking connection"}){
                if(reason.startsWith("Checking"))assert s.path.observe(m,s.hold,route,0);
                app.desk.refresh();
                check(app,"Speaker unavailable · "+reason+suffix);
                assert !app.ptt.isEnabled();
                assert face.getAccessibleName().equals(reason+"  •  Speaker unavailable"+(listener?"":" · PTT paused")):face.getAccessibleName();
            }
            if(speakerFirst){
                s.playback.missing=false;app.desk.refresh();
                check(app,"Listening · Checking connection"+suffix);
                assert !app.ptt.isEnabled();
            }
            Thread.sleep(10);
            m.acknowledge(s.elapsedTimeMs());
            assert s.path.observe(m,s.hold,route,0)&&!s.path.paused();
            if(!speakerFirst){
                app.desk.refresh();check(app,"Speaker unavailable"+suffix);
                assert !app.ptt.isEnabled();
                s.playback.missing=false;
            }
            app.desk.refresh();check(app,"Listening"+suffix);
            if(listener)assert !app.ptt.isEnabled();
        }finally{app.session=null;m.discardUnstarted();}
    }
    static void run(Conduit app)throws Exception{
        var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER);
        var m=s.link=MacCallerLevelTest.radio(s);
        try{
            s.online=true;
            app.setExtendedState(Frame.ICONIFIED);
            app.pack();
            app.syncTray();
            assert app.tray==null;
            app.prefs.putBoolean("notify",true);
            app.syncTray();
            check(app,"Listening");
            var icon=app.tray;
            assert Arrays.asList(SystemTray.getSystemTray().getTrayIcons()).contains(icon);
            int events=app.history.size();
            app.replayAudio.play(()->new byte[0],()->{throw new AssertionError();});
            check(app,"Replaying");
            app.desk.replay();check(app,"Listening");
            s.speaker="K1ABC";s.stream=1;
            s.live=s.latest=new Journal.Entry("test","","K1ABC","TG 91",1,"");
            app.desk.refresh();check(app,"Receiving");
            app.prefs.putBoolean("notifyDestination",true);app.syncTray();
            check(app,"Receiving · "+s.mode.label+" · "+m.target());
            app.prefs.putBoolean("notifyDestination",false);app.syncTray();
            check(app,"Receiving");
            s.path.state=MacPath.State.WAITING;app.desk.refresh();
            check(app,"Receiving · Checking connection");
            assert !app.ptt.isEnabled();
            app.desk.mute();check(app,"Muted · Checking connection");
            s.path.state=MacPath.State.MISSING;app.desk.refresh();
            check(app,"Muted · Network unavailable");
            app.desk.mute();check(app,"Receiving · Network unavailable");
            s.path.state=MacPath.State.READY;app.desk.refresh();check(app,"Receiving");
            m.traffic(false);app.desk.replay();check(app,"Listening");
            assert s.skippedThrough==1&&m.channelBusy(0)&&!app.ptt.isEnabled();
            s.stream++;app.desk.refresh();check(app,"Receiving");
            app.desk.mute();check(app,"Muted");app.desk.mute();
            s.speaker="";
            s.path.state=MacPath.State.MISSING;app.desk.refresh();check(app,"Listening · Network unavailable");
            s.path.state=MacPath.State.WAITING;app.desk.refresh();check(app,"Listening · Checking connection");
            s.path.state=MacPath.State.READY;app.desk.refresh();check(app,"Listening");
            assert app.history.size()==events&&app.tray==icon;
            app.prefs.putBoolean("notify",false);app.syncTray();
            assert app.tray==null&&!Arrays.asList(SystemTray.getSystemTray().getTrayIcons()).contains(icon);
            app.prefs.putBoolean("notify",true);app.syncTray();check(app,"Listening");
            for(var action:Action.values())handoff(app,action);
            for(boolean listener:new boolean[]{false,true})for(boolean show:new boolean[]{false,true})
                for(boolean first:new boolean[]{false,true})speakerLoss(app,listener,show,first);
            System.out.println("PASS eight Mac speaker and network recoveries, both orders, privacy and accessible status");
            app.setExtendedState(Frame.NORMAL);app.syncTray();assert app.tray==null;
            System.out.println("PASS Mac menu bar privacy, replay, Skip while busy, mute, path changes, disable and restore");
        }finally{app.session=null;m.discardUnstarted();app.dispose();}
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacTrayTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                try{run(new Conduit());}catch(Exception e){throw new RuntimeException(e);}
            });
            Conduit.profile.removeNode();
        }catch(Throwable t){t.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
