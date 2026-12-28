package local.relay.voice;

import java.awt.Frame;
import java.awt.event.WindowStateListener;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;

/** Change real window state while another process keeps the foreground. */
final class BackgroundReply {
    private final Session session;
    private final Master master;
    private final SessionSocket socket;
    private final boolean proxy;

    static void show(Conduit app){
        app.setAutoRequestFocus(false);
        app.setFocusableWindowState(false);
        app.setLocation(-5000,-5000);
        app.setVisible(true);
    }
    BackgroundReply(Session session){
        this.session=session;
        master=session.link;
        socket=master.socket;
        proxy=master.el!=null&&master.el.proxy;
        assert socket!=null||master.el!=null;
    }
    void connected(){
        assert session.ui.session==session&&session.online&&session.link==master&&master.connected;
        assert master.socket==socket;
        if(master.el!=null)assert master.el.proxy==proxy;
    }
    void decoded(int blocks)throws InterruptedException{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
        while(session.queue.size()<blocks&&System.nanoTime()<deadline)Thread.sleep(2);
        assert session.queue.size()>=blocks:session.mode+" stalled at "+session.queue.size()+" of "+blocks;
        connected();
    }
    void change(int blocks,boolean minimize)throws Exception{
        decoded(blocks);
        var app=session.ui;
        var changed=new CountDownLatch(1);
        WindowStateListener listener=e->{
            if(((e.getNewState()&Frame.ICONIFIED)!=0)==minimize)changed.countDown();
        };
        SwingUtilities.invokeAndWait(()->{
            app.addWindowStateListener(listener);
            app.setState(minimize?Frame.ICONIFIED:Frame.NORMAL);
        });
        try{assert changed.await(2,TimeUnit.SECONDS):session.mode+" missing window event at "+blocks;}
        finally{SwingUtilities.invokeAndWait(()->app.removeWindowStateListener(listener));}
        assert ((app.getExtendedState()&Frame.ICONIFIED)!=0)==minimize;
        assert !app.isFocused()&&Hotkey.localWindow()==0;
        connected();
    }
}
