package local.relay.voice;

import java.awt.*;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;
import javax.swing.*;
import com.formdev.flatlaf.FlatDarkLaf;

/** Exercise the actual Home dialog with a simulated clock and no radio socket. */
public final class WindowsPingStatsTest {
    static JCheckBox find(Container parent,String prefix){
        for(Component child:parent.getComponents()){
            if(child instanceof JCheckBox box&&box.getText()!=null&&box.getText().startsWith(prefix))return box;
            if(child instanceof Container nested){
                var found=find(nested,prefix);
                if(found!=null)return found;
            }
        }
        return null;
    }
    static void directorySwitches(Conduit app){
        var names=new String[]{"RadioID lookup","D-STAR first names","System Fusion first names",
            "M17 first names","NXDN "};
        var keys=new String[]{"liveDirectory","starNames","ysfNames","m17Names","nxdnNames"};
        for(int i=0;i<keys.length;i++){
            assert find(app.radio,names[i]).isSelected():keys[i];
            app.prefs.putBoolean(keys[i],false);
        }
        var reopened=new RadioSettings(app);
        for(int i=0;i<keys.length;i++){
            assert !find(reopened,names[i]).isSelected():keys[i];
            assert !reopened.directory.enabled(new CallerDirectory.Key(keys[i],"N0ABC"));
        }
        System.out.println("PASS all five caller switches default on and preserve explicit off");
    }
    static void labels(Container parent,ArrayList<String> lines){
        for(Component child:parent.getComponents()){
            if(child instanceof JLabel label && label.getText()!=null &&
                    label.getText().startsWith("DMR server ping"))lines.add(label.getText());
            if(child instanceof Container nested)labels(nested,lines);
        }
    }
    static void check(Conduit app,String expected){
        var lines=new ArrayList<String>();
        boolean[] opened={false};
        var timer=new Timer(40,e->{
            for(Window w:Window.getWindows()){
                if(w instanceof JDialog d && d.isShowing() && "Receive diagnostics".equals(d.getTitle())){
                    opened[0]=true;
                    labels(d,lines);
                    d.dispose();
                }
            }
        });
        timer.start();
        try{app.desk.stats.doClick(0);}finally{timer.stop();}
        assert opened[0];
        assert expected==null?lines.isEmpty():lines.size()==1&&lines.getFirst().endsWith(expected):lines;
    }
    static void run()throws Exception{
        FlatDarkLaf.setup();Skin.theme();
        var app=new Conduit();
        var clock=new AtomicLong(1000);
        try{
            directorySwitches(app);
            check(app,null);
            var s=app.session=new Session(app,true,QuickTune.Mode.BRANDMEISTER,()->0L,clock::get);
            var link=s.link=new Master("N0ABC",1234567,"127.0.0.1",62031,
                Destination.Network.BM.group(91),new byte[]{1},s);
            link.connected=s.online=true;
            check(app,"Waiting for reply");
            var dial=link.new DmrDial();
            dial.beginProbe();dial.receipt=clock.addAndGet(42);
            assert dial.takePong();
            check(app,"42 ms");
            clock.addAndGet(60000);
            check(app,"Waiting for reply");
            var star=app.session=new Session(app,true,QuickTune.Mode.DSTAR);
            star.link=new Master("N0ABC","REF001",'C',"127.0.0.1",0,star);
            star.link.connected=star.online=true;
            check(app,null);
        }finally{app.session=null;app.dispose();Conduit.profile.removeNode();}
    }
    public static void main(String[] args){
        if(!WindowsPingStatsTest.class.desiredAssertionStatus()||!Boolean.getBoolean("conduit.layoutTest"))
            throw new AssertionError();
        try{SwingUtilities.invokeAndWait(()->{try{run();}catch(Exception ex){throw new RuntimeException(ex);}});}
        catch(Throwable e){e.printStackTrace();System.exit(1);}
        System.out.println("PASS Home Stats waiting, 42 ms, expired, disconnected and D-STAR");
        System.exit(0);
    }
}
