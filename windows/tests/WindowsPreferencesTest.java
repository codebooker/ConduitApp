package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import javax.swing.*;

/** Reopen a disposable station after changing exactly one saved control. */
public final class WindowsPreferencesTest {
    static void check(String key,String value)throws Exception{
        var p=Conduit.profile;
        var echo=p.node("ECHOLINK");
        p.put("call","N0ABC");
        p.putInt("lastNetwork",QuickTune.Mode.ECHOLINK.ordinal());
        p.putBoolean("defaults",true);
        p.node("favorites").putInt("d3148",3148);
        p.putInt("volume",37);
        p.putInt("screenPTT",2);
        p.putInt("chord",11);
        p.putBoolean("globalPTT",key.equals("chord"));
        int route=EchoRoute.Mode.values().length-1;
        echo.putInt("route",route);
        if(!key.isEmpty()){
            var node=key.equals("route")?echo:p;
            if(value==null)node.remove(key);else node.put(key,value);
        }
        for(int i=0;i<2;i++){
            var app=new Conduit();
            try{
                assert app.station.call.getText().equals("N0ABC");
                assert app.station.current==QuickTune.Mode.ECHOLINK;
                assert app.picks.size()==1&&app.picks.containsValue(3148);
                assert app.station.route.getSelectedIndex()==(key.equals("route")?0:route);
                assert app.volume==(key.equals("volume")?65:37);
                assert app.hotkey.chord.getSelectedIndex()==(key.equals("chord")?0:11);
                assert !app.hotkey.enabled.isSelected()&&app.hotkey.requested==0&&app.hotkey.active==0;
                assert !p.getBoolean("globalPTT",true);
                boolean found=false;
                for(var c:app.seconds.getParent().getComponents())
                    if(c instanceof JComboBox<?> box&&"Auto".equals(box.getItemAt(0))){
                        assert box.getSelectedIndex()==(key.equals("screenPTT")?0:2);
                        found=true;
                    }
                assert found&&app.session==null;
                app.station.save();p.flush();
            }finally{app.dispose();}
        }
        System.out.println("PASS reopened "+(key.isEmpty()?"valid station":key+"="+value));
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsPreferencesTest.class.desiredAssertionStatus())
            throw new AssertionError();
        System.loadLibrary("relay");
        int exit=0;
        try{
            SwingUtilities.invokeAndWait(()->{
                try{
                    FlatDarkLaf.setup();Skin.theme();check("",null);
                    for(String key:new String[]{"volume","screenPTT","chord","route"})
                        for(String value:new String[]{"999","-1",null,"bad"})check(key,value);
                }catch(Exception ex){throw new RuntimeException(ex);}
            });
            System.out.println("PASS 17 Windows settings cases, identity and favorite intact, no replacement global binding");
        }catch(Throwable error){error.printStackTrace();exit=1;}
        finally{Conduit.profile.removeNode();}
        System.exit(exit);
    }
}
