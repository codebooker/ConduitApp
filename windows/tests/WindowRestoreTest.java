package local.relay.voice;

import javax.swing.*;
import java.awt.Frame;
import com.formdev.flatlaf.FlatDarkLaf;

public class WindowRestoreTest {
    static Conduit open() throws Exception {
        var frame=new Conduit();
        frame.setLocation(-5000,-5000);frame.setVisible(true);frame.validate();
        return frame;
    }
    static void check(Conduit a,int width,int height){
        a.validate();
        assert Math.abs(a.desk.split.getLeftComponent().getWidth()-width)<=1:
            a.desk.split.getLeftComponent().getWidth()+" expected "+width;
        assert a.desk.recentPane.getBottomComponent().getHeight()==height:
            a.desk.recentPane.getBottomComponent().getHeight()+" expected "+height;
    }
    static void test()throws Exception{
        FlatDarkLaf.setup();Skin.theme();
        var a=open();
        a.setSize(2000,1200);a.validate();
        a.desk.split.setDividerLocation(620);a.validate();
        var pane=a.desk.recentPane;
        pane.setDividerLocation(pane.span()-600);a.validate();
        check(a,620,600);
        ((JCheckBoxMenuItem)pane.columnMenu().getComponent(5)).doClick(0);
        assert !pane.selected.contains(RecentPane.Field.DURATION);
        a.saveWindow();a.dispose();
        var b=open();assert b.getWidth()==Math.min(2000,java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds().width);
        b.setSize(980,680);b.validate();
        assert b.desk.split.getLeftComponent().getWidth()>=414;
        assert b.desk.recentPane.getBottomComponent().getHeight()<600;
        b.saveWindow();b.dispose();
        var c=open();assert c.getWidth()==980;
        c.setSize(2000,1200);check(c,620,600);
        assert !c.desk.recentPane.selected.contains(RecentPane.Field.DURATION);
        assert c.desk.recentPane.selected.contains(RecentPane.Field.LOCATION);
        c.setExtendedState(Frame.MAXIMIZED_BOTH);c.saveWindow();c.dispose();
        var d=new Conduit();assert (d.getExtendedState()&Frame.MAXIMIZED_BOTH)==Frame.MAXIMIZED_BOTH;
        // The frame starts at its restored size. Check the real components only
        // after Windows has delivered the native maximize and paint events.
        d.setAutoRequestFocus(false);d.setVisible(true);
        var timer=new Timer(1200,e->{
            try{
                var split=d.desk.split;var recent=d.desk.recentPane;
                int expected=Math.clamp(Math.round(620.0/a.desk.split.span()*split.span()),414,split.span()-300);
                int height=Math.min(600,recent.span()-206);
                check(d,expected,height);
                System.out.println("PASS maximized relaunch after paint, radio width "+expected+", recent height "+height);
                d.dispatchEvent(new java.awt.event.WindowEvent(d,java.awt.event.WindowEvent.WINDOW_CLOSING));
                assert !d.isDisplayable()&&Conduit.profile.getBoolean("windowMaximized",false);
                assert Conduit.profile.getInt("recentHeight",0)==600;
                assert Math.abs(Conduit.profile.getDouble("stationWidthFraction",0)-620.0/a.desk.split.span())<.00001;
                Conduit.profile.removeNode();
                System.out.println("PASS close event saved both dividers and maximized state");
                System.exit(0);
            }catch(Throwable t){t.printStackTrace();System.exit(1);}
        });
        timer.setRepeats(false);timer.start();
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest"))throw new AssertionError();
        SwingUtilities.invokeLater(()->{try{test();}catch(Throwable t){t.printStackTrace();System.exit(1);}});
    }
}
