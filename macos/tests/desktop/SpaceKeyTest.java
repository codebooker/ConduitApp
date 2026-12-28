package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.awt.Component;
import java.awt.event.KeyEvent;
import javax.swing.*;

// Isolated profile, inert session, no microphone, radio transport or global hotkey.
public final class SpaceKeyTest {
    static boolean space(Conduit app, Component focus, boolean active, boolean down, int modifiers) {
        return app.radioKey(new KeyEvent(app,down?KeyEvent.KEY_PRESSED:KeyEvent.KEY_RELEASED,
            System.currentTimeMillis(),modifiers,KeyEvent.VK_SPACE,' '),active,focus);
    }
    static void check(Conduit app) {
        app.session=new Session(app,true);
        app.session.link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[]{1},app.session);
        app.ptt.setEnabled(true);
        var panel=app.desk.radio;
        var hold=app.session.hold;
        for(Component control:new Component[]{app.desk.connect,app.desk.mute,app.desk.badge,
                app.desk.replay,app.desk.network,app.desk.nav[1],new JSlider(),app.station.mode,
                app.station.call,new JTable(),new JList<>(),null}) {
            assert !space(app,control,true,true,0):"Space stolen from "+control;
            assert !space(app,panel,true,true,0):"repeat after focus change";
            assert !space(app,panel,true,false,0);
        }
        var menus=MenuSelectionManager.defaultManager();
        menus.setSelectedPath(new MenuElement[]{new JPopupMenu()});
        assert !space(app,panel,true,true,0);
        menus.clearSelectedPath();
        assert !space(app,panel,true,true,0);
        assert !space(app,panel,true,false,0);
        assert !space(app,panel,true,true,KeyEvent.SHIFT_DOWN_MASK);
        assert !space(app,panel,true,true,0);
        assert !space(app,panel,true,false,0);
        for(Component target:new Component[]{panel,app.desk.face,app.ptt}) {
            assert space(app,target,true,true,0);
            hold.start(TalkHold.Input.SPACE,System.nanoTime(),60);
            assert space(app,app.desk.mute,true,true,0);
            assert space(app,app.station.call,false,false,KeyEvent.SHIFT_DOWN_MASK);
            assert !hold.live(System.nanoTime());
            assert space(app,target,true,true,0);
            hold.start(TalkHold.Input.SPACE,System.nanoTime(),60);
            app.releaseLocal();
            assert !hold.live(System.nanoTime());
            hold.start(TalkHold.Input.TID,System.nanoTime(),60);
            assert space(app,target,true,true,0);
            assert space(app,app.desk.mute,true,false,0);
            assert hold.live(System.nanoTime());
            hold.stop();
        }
        app.session.transmitting=true;
        app.desk.showPage(1);
        hold.start(TalkHold.Input.TID,System.nanoTime(),60);
        app.desk.refresh();
        assert app.desk.badge.getText().equals("End PTT");
        app.desk.badge.doClick(0);
        assert !hold.live(System.nanoTime())&&!hold.canDrain();
        hold.start(TalkHold.Input.MOUSE,System.nanoTime(),60);
        assert app.radioKey(new KeyEvent(app,KeyEvent.KEY_PRESSED,1,0,KeyEvent.VK_ESCAPE,(char)27),true,app.desk.nav[1]);
        assert !hold.live(System.nanoTime())&&!hold.canDrain();
        for(boolean lost:new boolean[]{false,true}){
            hold.start(TalkHold.Input.TID,System.nanoTime(),60);
            app.accessory.owner=app.session;
            if(lost)app.accessory.lost();else app.accessory.release();
            assert !hold.live(System.nanoTime())&&hold.canDrain()!=lost;
        }
        System.out.println("PASS End PTT on Favorites, Escape and TID release vs loss");
        System.out.println("PASS focused controls, repeat, modified Space, focus loss, PTT and TID ownership");
    }
    public static void main(String[] args) {
        if(!Boolean.getBoolean("conduit.layoutTest")||!SpaceKeyTest.class.desiredAssertionStatus())throw new AssertionError();
        try {
            SwingUtilities.invokeAndWait(()->{
                try {
                    FlatDarkLaf.setup();Skin.theme();
                    var app=new Conduit();
                    try { check(app); } finally { app.dispose();Conduit.profile.removeNode(); }
                } catch(Exception e){throw new RuntimeException(e);}
            });
            System.exit(0);
        } catch(Throwable e){e.printStackTrace();System.exit(1);}
    }
}
