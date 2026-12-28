package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import javax.swing.SwingUtilities;
import java.nio.file.Files;

final class MacLogTest {
    static Journal.Entry heard(long when,String target){
        return new Journal.Entry(when+"-"+java.util.UUID.randomUUID(),"12:00","K1ABC",target,7,"","BRANDMEISTER");
    }
    static void verify() throws Exception{
        FlatDarkLaf.setup();Skin.theme();
        var app=new Conduit();
        var s=app.session=new Session(app,false,QuickTune.Mode.BRANDMEISTER,()->0);
        s.link=MacCallerLevelTest.radio(s);
        try{
            app.station.call.setText("N0ABC");
            app.prefs.putBoolean("autoDrafts",true);
            app.prefs.putBoolean("hamdb",false);
            var c=app.contacts;
            assert !app.books.onLog.isSelected()&&!app.books.wrlHome.isSelected()&&!app.books.auto.isSelected();
            long now=System.currentTimeMillis();
            var first=heard(now-4000,"TG 91");
            var next=heard(now,"TG 91");
            var other=heard(now,"TG 3100");
            c.suggest(first,now);c.suggest(other,now);
            assert c.drafts.size()==2;
            c.logCaller(next,"K1ABC");
            assert c.list.size()==1&&c.list.getFirst().getLong("time")==now;
            assert c.drafts.size()==1&&c.drafts.getFirst().entry()==other;
            c.suggest(next,now);
            c.logCaller(first,"K1ABC");
            assert c.list.size()==1&&c.drafts.size()==1;
            assert !c.logged("N0ABC","K1ABC",next,true);
            assert !c.logged("N0XYZ","K1ABC",next,false);
            assert !c.logged("N0ABC","K1ABC",heard(now+600000,"TG 91"),false);
            c.logCaller(other,"K1ABC");
            assert c.list.size()==2&&c.drafts.isEmpty();
            assert app.books.uploading.isEmpty()&&app.books.homeQueue.isEmpty();
            try(var files=Files.list(c.folder)){assert files.count()==2;}
            System.out.println("PASS one-tap draft cleanup, heard time, duplicate scope and opt-outs");
        }finally{app.session=null;s.end();s.link.discardUnstarted();app.dispose();}
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacLogTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            SwingUtilities.invokeAndWait(()->{try{verify();}catch(Exception e){throw new RuntimeException(e);}});
            Conduit.profile.removeNode();System.exit(0);
        }catch(Throwable error){error.printStackTrace();System.exit(1);}
    }
}
