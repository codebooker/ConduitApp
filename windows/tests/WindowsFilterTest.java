package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import javax.swing.*;
import java.awt.event.MouseEvent;
import java.util.Arrays;

public final class WindowsFilterTest {
    static void verify()throws Exception{
        FlatDarkLaf.setup();Skin.theme();
        var app=new Conduit();
        try{
            app.prefs.putBoolean("liveDirectory",false);app.prefs.putBoolean("callerHamDB",false);
            app.selectDestination(Destination.p25Code("10200"),QuickTune.Mode.P25);
            app.desk.refresh();
            var label=app.desk.mode;
            assert app.p25Noise&&label.getText().contains("Noise reduction on");
            label.dispatchEvent(new MouseEvent(label,MouseEvent.MOUSE_CLICKED,System.currentTimeMillis(),
                0,1,1,1,false,MouseEvent.BUTTON1));
            assert !app.p25Noise&&!app.p25Filter.isSelected()&&!app.prefs.getBoolean("p25Noise",true);
            var again=new Conduit();
            try{assert !again.p25Noise;}finally{again.dispose();}
            app.p25Filter.doClick(0);
            assert app.p25Noise&&label.getText().contains("Noise reduction on");
            var eq=app.audioTests.eq;
            eq.setBands(0x32c);
            for(int b=0;b<3;b++)eq.centers[b].setSelectedIndex(SpeechEQ.LAST[b]);
            int saved=eq.profile();eq.saveEQ();
            eq.flat.doClick(0);assert eq.profile()==0&&eq.saved()==saved;
            app.audioTests.leave();assert eq.profile()==saved;
            var reopened=new Conduit();
            try{assert reopened.audioTests.eq.profile()==saved;}finally{reopened.dispose();}
            System.out.println("PASS Home and Sound toggles, persisted bypass, EQ save, reset, cancel and reopen");
            byte[] word;
            try(var tx=new Imbe(true)){
                short[] tone=new short[320];
                for(int i=0;i<320;i++)tone[i]=(short)(8000*Math.sin(i*.065));
                word=tx.microphone(tone);
            }
            byte[] dry=null;
            for(String action:new String[]{"off","on","mute","skip","route","fresh"}){
                var s=new Session(app,true,QuickTune.Mode.P25);
                s.link=WindowsCallerLevelTest.radio(s);
                app.p25Noise=!action.equals("off");
                try{
                    for(int i=0;i<12;i++)s.audio(1234567,word);
                    assert s.clip.size()==12*320&&s.queue.size()==12:action;
                    if(dry==null)dry=s.clip.toByteArray();
                    else assert Arrays.equals(dry,s.clip.toByteArray()):action;
                    s.queue.clear();
                    if(action.equals("mute")){s.muteChanged(true);s.muteChanged(false);}
                    if(action.equals("skip"))s.skipCurrent();
                    if(action.equals("route")){
                        var method=Session.class.getDeclaredMethod("retireAudio");
                        method.setAccessible(true);method.invoke(s);
                    }
                    s.audio(0,null);
                    if(action.equals("on")||action.equals("fresh")){
                        assert s.queue.size()==1&&s.queue.remove().samples().length==80:action;
                    }
                    assert s.queue.isEmpty():action;
                    if(action.equals("fresh")){
                        for(int i=0;i<12;i++)s.audio(2345678,word);
                        assert s.queue.size()==12&&Arrays.equals(dry,s.clip.toByteArray());
                        s.audio(0,null);
                    }
                }finally{s.link.discardUnstarted();}
            }
            System.out.println("PASS P25 dry recording parity, single speaker tail, mute, skip, retired output and fresh caller");
        }finally{app.dispose();}
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsFilterTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            SwingUtilities.invokeAndWait(()->{try{verify();}catch(Exception e){throw new RuntimeException(e);}});
            SwingUtilities.invokeAndWait(()->{});
            SwingUtilities.invokeAndWait(()->{});
            Conduit.profile.removeNode();System.exit(0);
        }catch(Throwable e){e.printStackTrace();System.exit(1);}
    }
}
