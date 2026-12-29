package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.awt.Component;
import java.util.Arrays;
import java.util.concurrent.*;
import javax.swing.*;

/** Exercise real Windows focus traversal with a disposable profile and no radio connection. */
public final class WindowsSettingsSearchTest {
    static Conduit app;
    static <T>T ui(Callable<T> action)throws Exception{
        var job=new FutureTask<>(action);
        SwingUtilities.invokeAndWait(job);
        return job.get();
    }
    static void focus(Component expected,String query)throws Exception{
        long until=System.nanoTime()+2_000_000_000L;
        while(System.nanoTime()<until){
            if(ui(expected::isFocusOwner))return;
            Thread.sleep(20);
        }
        throw new AssertionError(query+" focus "+ui(()->app.getFocusOwner()==null?"none":app.getFocusOwner().getClass().getName()));
    }
    static void search(String query,String page,Component field)throws Exception{
        var d=app.desk;
        var index=d.settings;
        var first=ui(()->{
            d.showPage(3);index.select("Settings");
            index.searchSettings.setText(query);
            index.searchSettings.requestFocusInWindow();
            return (JButton)index.matches.getComponent(0);
        });
        focus(index.searchSettings,query);
        ui(()->{index.searchSettings.postActionEvent();return null;});
        focus(first,query);
        ui(()->{first.doClick(0);return null;});
        if(field!=null)focus(field,query);
        ui(()->{
            assert index.title.getText().equals(page):query;
            if(page.equals("Push to talk")){
                var form=app.seconds.getParent();
                int count=0;
                for(var component:form.getComponents()){
                    if(!(component instanceof JComboBox<?> box))continue;
                    String expected=box==app.seconds?"Transmit limit (seconds)":
                        box==app.hotkey.chord?"Global PTT shortcut":"On-screen PTT";
                    assert expected.equals(box.getAccessibleContext().getAccessibleName()):expected;
                    if(expected.equals("On-screen PTT"))assert "Auto".equals(box.getSelectedItem());
                    count++;
                }
                assert count==3;
                System.out.println("PASS all three Windows PTT selectors expose names and transmit limit units");
            }
            var st=app.station;
            assert st.current==QuickTune.Mode.TGIF&&st.destination()==Destination.Network.TGIF_NET.group(3100);
            assert Arrays.equals(st.secret.getPassword(),"synthetic".toCharArray());
            assert app.session==null;
            d.showPage(0);
            return null;
        });
    }
    static void tabTo(JButton target)throws Exception{
        var before=ui(()->{
            var root=target.getFocusCycleRootAncestor();
            var previous=root.getFocusTraversalPolicy().getComponentBefore(root,target);
            assert previous!=null&&previous!=target;
            previous.requestFocusInWindow();
            return previous;
        });
        focus(before,"before "+target.getText());
        ui(()->{before.transferFocus();return null;});
        focus(target,target.getText());
        ui(()->{
            assert target.getVisibleRect().contains(new java.awt.Rectangle(target.getSize())):target.getText();
            return null;
        });
    }
    static void traverse(JButton target)throws Exception{
        tabTo(target);
        ui(()->{
            for(boolean up:new boolean[]{false,true}){
                var e=new java.awt.event.KeyEvent(target,up?java.awt.event.KeyEvent.KEY_RELEASED:
                    java.awt.event.KeyEvent.KEY_PRESSED,System.currentTimeMillis(),0,java.awt.event.KeyEvent.VK_SPACE,' ');
                java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().dispatchEvent(e);
            }
            return null;
        });
    }
    static void loginFocus()throws Exception{
        ui(()->{
            app.setSize(980,680);
            var size=ParityAuditTest.find(app.desk.settings,JComboBox.class).stream()
                .filter(b->b.getItemCount()==3&&"Compact".equals(b.getItemAt(0))).findFirst().orElseThrow();
            size.setSelectedIndex(2);
            app.selectDestination(3100,QuickTune.Mode.BRANDMEISTER);
            var attempt=app.session=new Session(app,true,QuickTune.Mode.TGIF);
            attempt.link=new Master("N0ABC",123456701,"127.0.0.1",62031,Destination.Network.TGIF_NET.group(3100),new byte[]{1},attempt);
            attempt.link.discardUnstarted();app.finished("TGIF login timed out");
            app.historyWindow=new ConnectionHistory(app);
            app.historyWindow.setLocation(-5000,-5000);app.historyWindow.addNotify();
            app.validate();return null;
        });
        traverse(app.desk.badge);
        var dialog=ui(()->app.historyWindow);
        focus(dialog.details,"connection details");
        traverse(dialog.review);
        ui(()->{
            assert app.desk.page==3&&app.desk.settings.title.getText().equals("Station");
            assert app.station.current==QuickTune.Mode.TGIF&&app.station.destination()==Destination.Network.TGIF_NET.group(3100);
            assert app.session==null&&!app.keyHeld&&!app.desk.check.recording;
            System.out.println("PASS 980x680 Extra large, focus traversal and Space on Offline and TGIF settings");
            return null;
        });
    }
    static void logbookFocus()throws Exception{
        var band=ui(()->{
            app.desk.showPage(2);app.desk.logOptions();app.validate();
            return app.desk.settings.logBand;
        });
        traverse(band);
        var last=ui(()->{
            app.validate();
            var b=ParityAuditTest.button(app.books,"View contacts");
            var pane=(JScrollPane)SwingUtilities.getAncestorOfClass(JScrollPane.class,b);
            pane.getViewport().setViewPosition(new java.awt.Point());
            assert !b.getVisibleRect().contains(new java.awt.Rectangle(b.getSize()));
            return b;
        });
        tabTo(last);
        ui(()->{
            assert last.getVisibleRect().contains(new java.awt.Rectangle(last.getSize())):last.getVisibleRect();
            var status=app.books.status;
            status.setText("WRL connected. Sync now imports Conduit contacts.");
            app.validate();
            assert status.isShowing()&&status.getVisibleRect().width>=status.getPreferredSize().width;
            assert status.getVisibleRect().height>=status.getPreferredSize().height;
            System.out.println("PASS minimum window, Log options to Default band, View contacts scrolled into view and WRL feedback visible");
            return null;
        });
    }
    static void enterWithDevices(String page,AudioRoute.Devices devices)throws Exception{
        ui(()->{
            assert app.detectedAudio!=devices;
            app.audioDiscovery=()->devices;
            app.desk.settings.select(page);
            return null;
        });
        long until=System.nanoTime()+3_000_000_000L;
        while(!ui(()->app.detectedAudio==devices)&&System.nanoTime()<until)Thread.sleep(10);
        assert ui(()->app.detectedAudio==devices):page;
    }
    static void longDevices()throws Exception{
        String name="Headset (TID-MIC123456 Bluetooth Hands-Free Audio)";
        var devices=new AudioRoute.Devices(java.util.List.of(name),java.util.List.of(name));
        enterWithDevices("Sound",devices);
        ui(()->{
            assert app.detectedAudio==devices;
            var index=app.desk.settings;
            var page=(JScrollPane)index.getSelectedComponent();
            var size=ParityAuditTest.find(index,JComboBox.class).stream()
                .filter(b->b.getItemCount()==3&&"Compact".equals(b.getItemAt(0))).findFirst().orElseThrow();
            app.inputs.setSelectedItem(name);app.outputs.setSelectedItem(name);
            for(int scale=0;scale<3;scale++){
                size.setSelectedIndex(scale);app.validate();
                assert !page.getHorizontalScrollBar().isVisible();
                for(var box:java.util.List.of(app.inputs,app.outputs)){
                    assert name.equals(box.getSelectedItem())&&name.equals(box.getToolTipText());
                    assert box.getAccessibleContext().getAccessibleName().contains(name);
                    int text=box.getFontMetrics(box.getFont()).stringWidth(name);
                    int space=box.getWidth()-box.getInsets().left-box.getInsets().right-box.getHeight();
                    assert space>=text:space+" available for "+text;
                }
                System.out.println("PASS device scale "+scale+", full Bluetooth names, width "+app.inputs.getWidth());
            }
            app.accessory.devices.addItem("T TID-MIC123456 P"+"A".repeat(64));
            return null;
        });
        enterWithDevices("Bluetooth PTT",new AudioRoute.Devices(java.util.List.of(),java.util.List.of()));
        ui(()->{
            assert app.accessory.audioStatus.getText().contains("Mic not found");
            assert app.accessory.audioStatus.getText().contains("Speaker not found");
            for(var box:java.util.List.of(app.inputs,app.outputs)){
                assert name.equals(box.getSelectedItem());
                assert box.getToolTipText().startsWith("Not detected");
            }
            return null;
        });
        enterWithDevices("Sound",devices);
        ui(()->{
            assert app.accessory.audioStatus.getText().contains("Mic selected");
            assert app.accessory.audioStatus.getText().contains("Speaker selected");
            assert name.equals(app.mic)&&name.equals(app.speaker)&&app.session==null;
            System.out.println("PASS Sound and Bluetooth PTT recheck missing and returned devices on entry, selections preserved");
            return null;
        });
    }
    static void chooseTid(AudioRoute.Devices devices,boolean leave)throws Exception{
        ui(()->{
            app.audioDiscovery=()->devices;
            var button=app.accessory.useAudio;
            assert button.isShowing()&&button.getVisibleRect().contains(new java.awt.Rectangle(button.getSize()));
            button.doClick(0);
            // Completion is queued on Swing, so this exit always precedes it.
            if(leave)app.desk.showPage(0);
            return null;
        });
        long until=System.nanoTime()+3_000_000_000L;
        while(!ui(()->app.detectedAudio==devices)&&System.nanoTime()<until)Thread.sleep(10);
        assert ui(()->app.detectedAudio==devices);
    }
    static void tidAudio()throws Exception{
        String mic="Microphone (2- TID-MIC123456)",speaker="Speakers (TID MIC-123456)";
        String other="Headset (TID-MIC654321)";
        var inputs=java.util.List.of(other,mic);
        var outputs=java.util.List.of(other,speaker);
        enterWithDevices("Bluetooth PTT",new AudioRoute.Devices(inputs,outputs));
        var a=app.accessory;
        ui(()->{
            app.inputs.setSelectedIndex(0);app.outputs.setSelectedIndex(0);
            assert a.testing&&!a.ready;
            var live=app.session=new Session(app,true,QuickTune.Mode.IAX);
            live.link=WindowsCallerLevelTest.radio(live);
            try{
                a.useAudio.doClick(0);
                assert a.audioStatus.getText().startsWith("Disconnect")&&app.mic==null&&app.speaker==null;
            }finally{app.session=null;live.link.discardUnstarted();}
            return null;
        });
        for(var invalid:java.util.List.of(
                new AudioRoute.Devices(inputs,java.util.List.of(other)),
                new AudioRoute.Devices(inputs,java.util.List.of("TID-MIC")),
                new AudioRoute.Devices(inputs,java.util.List.of("TID-MIC1234567")),
                new AudioRoute.Devices(inputs,java.util.List.of(speaker,speaker)),
                new AudioRoute.Devices(java.util.List.of(mic,"TID-MIC123456"),outputs))){
            chooseTid(invalid,false);
            assert ui(()->app.mic==null&&app.speaker==null&&a.audioStatus.getText().contains("Sound"));
        }
        chooseTid(new AudioRoute.Devices(inputs,outputs),true);
        assert ui(()->app.mic==null&&app.speaker==null);
        ui(()->{app.desk.showPage(3);return null;});
        chooseTid(new AudioRoute.Devices(inputs,outputs),false);
        ui(()->{
            assert mic.equals(app.mic)&&speaker.equals(app.speaker);
            assert mic.equals(app.prefs.get("input",""))&&speaker.equals(app.prefs.get("output",""));
            assert a.testing&&!a.ready&&app.session==null&&!a.use.isEnabled();
            assert a.audioStatus.getText().contains("Mic selected")&&a.audioStatus.getText().contains("Speaker selected");
            a.devices.addItem("A ASB123456 R001122334455");a.devices.setSelectedIndex(1);
            assert !a.useAudio.isVisible();
            System.out.println("PASS TID paired audio selection, ambiguity, partial names, page exit and independent PTT lock");
            return null;
        });
    }
    static void verify()throws Exception{
        ui(()->{
            FlatDarkLaf.setup();Skin.theme();
            var p=Conduit.profile;
            for(String value:new String[]{"bad","-1","12","2147483648"}){
                p.put("chord",value);
                assert Conduit.savedChoice(p,"chord",12,-1)==-1;
            }
            for(int key=0;key<12;key++){
                p.putInt("chord",key);
                assert Conduit.savedChoice(p,"chord",12,-1)==key;
            }
            p.putInt("chord",99);p.putBoolean("globalPTT",true);
            p.putInt("volume",101);p.putInt("screenPTT",-2);
            p.node("ECHOLINK").putInt("route",-1);
            app=new Conduit();
            assert app.volume==65;
            assert !app.hotkey.enabled.isSelected()&&app.hotkey.requested==0&&app.hotkey.active==0;
            assert app.hotkey.chord.getSelectedIndex()==0&&!p.getBoolean("globalPTT",true);
            app.station.mode.setSelectedIndex(QuickTune.Mode.ECHOLINK.ordinal());
            assert app.station.route.getSelectedIndex()==0;
            assert app.station.binding().endsWith("\n"+app.station.route.getItemAt(0));
            int last=app.station.route.getItemCount()-1;
            p.node("ECHOLINK").putInt("route",last);
            app.station.change();
            assert app.station.route.getSelectedIndex()==last;
            System.out.println("PASS invalid saved volume, screen PTT, shortcut and EchoLink route recovered without binding a shortcut");
            app.setLocation(-5000,-5000);app.setVisible(true);
            app.station.mode.setSelectedIndex(QuickTune.Mode.TGIF.ordinal());
            app.station.target.setText("3100");app.station.secret.setText("synthetic");
            return null;
        });
        try{
            ui(()->{app.station.call.setText("N0ABC");return null;});
            for(String query:new String[]{"callsign","DMR ID","P25 ID","NXDN ID"})
                search(query,StationEditors.IDENTITY,null);
            search("IAX node","IAX Direct",null);
            search("BrandMeister master","Station",app.station.mode);
            search("TGIF password","Station",app.station.secret);
            search("BM password","Station",app.station.mode);
            search("USB mic","Sound",app.inputs);
            search("Headphones","Sound",app.outputs);
            search("too quiet","Sound",app.gainChoice);
            search("transmit limit","Push to talk",app.seconds);
            search("TIDMIC","Bluetooth PTT",null);
            search("TID-MIC","Bluetooth PTT",null);
            System.out.println("PASS Windows Settings Enter, focus and navigation for 14 queries, TGIF 3100 and unsaved password intact");
            loginFocus();
            logbookFocus();
            longDevices();
            tidAudio();
        }finally{ui(()->{app.dispose();return null;});}
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsSettingsSearchTest.class.desiredAssertionStatus())throw new AssertionError();
        try{System.loadLibrary("relay");try{verify();}finally{Conduit.profile.removeNode();}System.exit(0);}
        catch(Throwable failure){failure.printStackTrace();System.exit(1);}
    }
}
