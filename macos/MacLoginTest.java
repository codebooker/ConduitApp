package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import javax.swing.*;
import java.io.*;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import java.awt.Container;
import static local.relay.voice.QuickTune.Mode.*;

final class MacLoginTest {
    static Session attempt(Conduit app,QuickTune.Mode mode,int target,boolean echo){
        var s=new Session(app,true,mode);
        s.link=new Master("N0ABC",mode.network==null?1234567:123456701,"127.0.0.1",62031,target,new byte[]{1},s,echo);
        return s;
    }
    static JButton find(Container root,String action){
        for(var child:root.getComponents()){
            if(child instanceof JButton b&&action.equals(b.getText()))return b;
            if(child instanceof Container c){var b=find(c,action);if(b!=null)return b;}
        }
        return null;
    }
    static void space(Conduit app,JButton b){
        for(String key:new String[]{"pressed SPACE","released SPACE"}){
            var stroke=KeyStroke.getKeyStroke(key);
            var event=new java.awt.event.KeyEvent(b,stroke.getKeyEventType(),System.currentTimeMillis(),0,stroke.getKeyCode(),' ');
            assert !app.radioKey(event,true,b);
            var action=b.getActionMap().get(b.getInputMap().get(stroke));
            assert SwingUtilities.notifyAction(action,stroke,event,b,0);
        }
    }
    static void sound(Conduit app){
        var settings=app.desk.settings;
        settings.select("Sound");app.desk.showPage(3);
        var scroll=(JScrollPane)settings.pages.get("Sound");
        String name="Long name external Bluetooth device on USB 1";
        for(int scale:new int[]{0,1,2}){
            settings.scale=scale;settings.resizeFonts(app.desk);
            app.choices(app.outputs,java.util.Set.of(name),name);
            app.refreshAudio.setText("Refresh audio devices");
            app.validate();
            assert !scroll.getHorizontalScrollBar().isVisible();
            assert app.outputs.getWidth()==app.inputs.getWidth();
            assert app.outputs.getWidth()>app.outputs.getFontMetrics(app.outputs.getFont()).stringWidth(name)+50;
        }
        System.out.println("PASS Mac Sound after model refresh at 980x680 across all three sizes");
    }
    static void test(Conduit app){
        app.station.mode.setSelectedIndex(BRANDMEISTER.ordinal());
        app.station.target.setText("91");
        for(var mode:QuickTune.Mode.values()){
            if(mode!=BRANDMEISTER&&mode.network==null)continue;
            int target=mode.network==null?91:mode.network.group(91);
            String network=Destination.network(target).label;
            var s=app.session=attempt(app,mode,target,false);
            String why=mode==BRANDMEISTER?"Authentication timed out":network+" login timed out";
            app.finished(why);
            var failure=app.failedLogin;
            assert app.session==null&&app.recovery==null&&failure!=null;
            assert failure.mode()==mode&&!failure.tune()&&failure.destination()==target;
            assert failure.notice().title().equals(network+" · TG 91");
            assert app.desk.face.getAccessibleContext().getAccessibleName().contains("Login timed out");
            assert app.lastFailure.contains(why)&&app.lastFailure.contains(network);
            assert Conduit.dmrFailure(s,"Speaker unavailable")==null;
            assert Conduit.dmrFailure(s,"Other declined login")==null;
            if(mode!=BRANDMEISTER){
                var declined=Conduit.dmrFailure(s,network+" declined login • verify ID");
                assert declined.notice().detail().contains("Login declined")&&declined.advice().contains("suffix");
            }
            s.retryAttempt=1;assert Conduit.dmrFailure(s,why)==null;
            s.retryAttempt=0;s.wasOnline=true;assert Conduit.dmrFailure(s,why)==null;
            s.wasOnline=false;s.manual=true;assert Conduit.dmrFailure(s,why)==null;
            app.station.target.setText("3100");
            assert app.failedLogin==null;
            app.reviewLogin(failure);
            assert app.desk.page==0&&app.station.current==BRANDMEISTER&&app.station.destination()==3100;
            app.station.target.setText("91");
        }
        System.out.println("PASS Mac DMR failure history, five network identities, stale action, live and retry guards");
        for(int target:new int[]{3100,Destination.PRIVATE+7654321}){
            app.session=attempt(app,BRANDMEISTER,target,false);
            app.finished("Group subscription timed out");
            var issue=app.failedLogin;
            assert issue.tune()&&issue.action().equals("Direct Tune");
            var dialog=app.desk.tuneDialog(issue);
            try{
                var fields=(Container)((java.awt.BorderLayout)dialog.getContentPane().getLayout()).getLayoutComponent("North");
                assert ((JComboBox<?>)fields.getComponent(0)).getSelectedItem().equals(BRANDMEISTER.label);
                assert ((JTextField)fields.getComponent(1)).getText().equals(Integer.toString(Destination.number(target)));
                assert ((JCheckBox)fields.getComponent(3)).isSelected()==Destination.direct(target);
            }finally{dialog.dispose();}
            assert app.session==null&&app.station.destination()==91;
        }
        var echo=attempt(app,BRANDMEISTER,9990,true);
        var issue=Conduit.dmrFailure(echo,"Subscription mismatch");
        assert !issue.tune()&&issue.notice().title().contains("Private Parrot");
        app.session=attempt(app,TGIF,Destination.TGIF+91,false);
        app.finished("TGIF declined login • verify ID");
        app.pack();app.setSize(980,680);
        var settings=app.desk.settings;
        settings.scale=2;settings.resizeFonts(app.desk);
        app.desk.refresh();app.validate();
        assert app.desk.face.getAccessibleContext().getAccessibleName().contains("Login declined");
        app.desk.showPage(3);app.validate();
        assert app.desk.feedback.getPreferredSize().width<=app.desk.feedback.getWidth();
        app.desk.showPage(0);app.validate();
        String action=app.failedLogin.action();
        var timer=new Timer(50,null);
        timer.addActionListener(e->{
            for(var w:app.getOwnedWindows())if(w instanceof JDialog d&&d.isShowing()&&"Connection history".equals(d.getTitle())){
                timer.stop();
                try{
                    assert d.getWidth()<=980&&d.getHeight()<=680:d.getSize();
                    var review=find(d,action);
                    assert review!=null;
                    space(app,review);
                }finally{d.dispose();}
            }
        });
        timer.start();
        try{space(app,app.desk.badge);}finally{timer.stop();}
        assert app.station.current==TGIF&&app.desk.page==3&&app.session==null;
        sound(app);
        System.out.println("PASS Mac Direct Tune private and TG prefill, Parrot isolation and TGIF settings without reconnect");
    }
    static class Fake extends HttpsURLConnection {
        final ByteArrayOutputStream posted=new ByteArrayOutputStream();
        final int status;
        final String response;
        boolean closed;
        Fake(int status,String response)throws Exception{
            super(new URL("https://example.invalid/"));this.status=status;this.response=response;
        }
        public void connect(){throw new AssertionError();}
        public void disconnect(){closed=true;}
        public boolean usingProxy(){return false;}
        public String getCipherSuite(){throw new AssertionError();}
        public java.security.cert.Certificate[] getLocalCertificates(){throw new AssertionError();}
        public java.security.cert.Certificate[] getServerCertificates(){throw new AssertionError();}
        public OutputStream getOutputStream(){return posted;}
        public int getResponseCode(){return status;}
        public String getHeaderField(String name){return null;}
        public InputStream getInputStream(){throw new AssertionError("read refusal body");}
    }
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static void servicePauses()throws Exception{
        var gate=new AslBackoff("test");
        try{gate.response(503,"37",100,0);throw new AssertionError();}catch(IOException expected){}
        check(gate.remainingSeconds(100)==37&&gate.remainingSeconds(1100)==36);
        check(gate.remainingSeconds(37099)==1&&gate.remainingSeconds(37100)==0);
        for(int code:new int[]{408,502,503,504,429})for(String wait:new String[]{null,"137"}){
            var http=new Fake(code,""){
                public String getHeaderField(String key){return "Retry-After".equalsIgnoreCase(key)?wait:null;}
            };
            byte[] body={1,2,3};
            try{AslPortal.exchange(http,body);throw new AssertionError("accepted "+code);}
            catch(IOException failure){
                String reason=failure.getMessage();
                check(!RouteChange.retryable(reason));
                String notice=AslPortal.waitNotice(reason,Master.now());
                if(wait!=null||code==429)check(notice.startsWith("WT portal · Retry in "));
                else check(notice.equals("AllStarLink portal busy • reconnect manually"));
            }
            check(http.closed&&http.posted.size()==3&&java.util.Arrays.equals(body,new byte[3]));
        }
        long now=Master.now()+300000;
        try{NodeRegistry.pause.response(429,"37",now,0);throw new AssertionError();}
        catch(IOException held){
            check(AslPortal.waitNotice(held.getMessage(),now+36001).equals("Node registration · Retry in 1 s"));
            check(AslPortal.waitNotice(held.getMessage(),now+37000).equals("Node registration busy · Try again"));
        }
        System.out.println("PASS WT HTTP refusals, one submission per attempt, service-specific pause and exact expiry");
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacLoginTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        servicePauses();
        try{
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                try{
                    var app=new Conduit();
                    try{test(app);}finally{app.dispose();}
                }catch(Exception e){throw new RuntimeException(e);}
            });
            // Let queued mode changes finish before removing the isolated test profile.
            SwingUtilities.invokeAndWait(()->{
                try{Conduit.profile.removeNode();}catch(Exception e){throw new RuntimeException(e);}
                System.exit(0);
            });
        }catch(Throwable error){error.printStackTrace();System.exit(1);}
    }
}
