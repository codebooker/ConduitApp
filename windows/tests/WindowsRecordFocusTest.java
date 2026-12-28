package local.relay.voice;

import java.awt.KeyboardFocusManager;
import java.awt.event.KeyEvent;
import java.util.concurrent.CountDownLatch;
import javax.swing.*;
import com.formdev.flatlaf.FlatDarkLaf;

// Standalone foreground test. Block the capture worker before dispatching keys.
public final class WindowsRecordFocusTest {
    static Conduit app;
    static JButton findTest(java.awt.Container parent){
        for(var c:parent.getComponents()){
            if(c instanceof JButton b && b.getText()!=null && b.getText().startsWith("Offline audio test"))return b;
            if(c instanceof java.awt.Container child){var b=findTest(child);if(b!=null)return b;}
        }
        return null;
    }
    static void checkKeys(){
        var test=app.audioTests;
        var focus=app.getFocusOwner();
        assert app.isActive() && focus==test.record : "Focus was "+focus;
        var manager=KeyboardFocusManager.getCurrentKeyboardFocusManager();
        int ticket=test.generation;
        for(int id:new int[]{KeyEvent.KEY_PRESSED,KeyEvent.KEY_PRESSED,KeyEvent.KEY_RELEASED}){
            manager.dispatchEvent(new KeyEvent(focus,id,System.currentTimeMillis(),0,KeyEvent.VK_SPACE,' '));
            assert test.visibleTest() && test.capturing && app.session==null;
            assert test.generation==ticket+1;
            assert test.held==(id==KeyEvent.KEY_PRESSED);
        }
        test.stop();
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsRecordFocusTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        try{
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                try{app=new Conduit();}catch(Exception e){throw new IllegalStateException(e);}
                app.audioTests.capture.guard=()->{
                    new CountDownLatch(1).await();
                    throw new AssertionError("Never open the microphone");
                };
                app.setVisible(true);app.toFront();
            });
            Thread.sleep(700);
            SwingUtilities.invokeAndWait(()->{
                app.desk.nav[3].doClick(0);
                var settings=app.desk.settings;
                settings.select("Audio tests");
                findTest((java.awt.Container)settings.getSelectedComponent()).doClick(0);
            });
            Thread.sleep(350);
            SwingUtilities.invokeAndWait(()->{
                checkKeys();
                var settings=app.desk.settings;
                settings.back.doClick(0);
                assert !app.audioTests.visibleTest();
                app.setupOpen=true;
                settings.advance();settings.advance();settings.advance();
            });
            Thread.sleep(350);
            SwingUtilities.invokeAndWait(()->{
                checkKeys();
                assert app.desk.settings.stage==3;
            });
            System.out.println("PASS Space press, repeat and release in Settings and guided setup");
        }catch(Throwable e){e.printStackTrace();System.exit(1);}
        finally{SwingUtilities.invokeAndWait(()->{app.dispose();try{Conduit.profile.removeNode();}catch(Exception ignored){}});}
        System.exit(0);
    }
}
