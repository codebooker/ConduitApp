package local.relay.voice;

import javax.swing.*;
import java.awt.*;
import java.util.concurrent.atomic.AtomicInteger;

final class Hotkey {
    static native int bind(int key);
    static native void unbind();
    static native long pressed(int key);
    static native long stamp(int key);
    static native long ageMs(long token);
    final JCheckBox enabled=new JCheckBox("Global push to talk");
    final JComboBox<String> chord=new JComboBox<>();
    final JLabel info=new JLabel("Off");
    final AtomicInteger epoch=new AtomicInteger();
    final Conduit ui;
    volatile int requested,active;
    volatile Session owner;
    Hotkey(Conduit ui){
        this.ui=ui;
        chord.addItem("Control + Option + Space");
        for(int i=1;i<=11;i++)chord.addItem("Control + Option + F"+i);
        int saved=Conduit.savedChoice(ui.prefs,"chord",chord.getItemCount(),-1);
        boolean wanted=ui.prefs.getBoolean("globalPTT",false);
        // A partial restore must never arm the fallback shortcut.
        chord.setSelectedIndex(Math.max(0,saved));
        enabled.setSelected(wanted&&saved>=0);
        chord.addActionListener(e->configure());enabled.addActionListener(e->configure());
        worker=Thread.ofPlatform().daemon().name("Conduit global PTT").unstarted(this::loop);
        configure();
        if(wanted&&saved<0)info.setText("Off · Check shortcut before enabling");
        worker.start();
    }
    void configure(){
        if(closed)return;
        ui.prefs.putBoolean("globalPTT",enabled.isSelected());
        ui.prefs.putInt("chord",chord.getSelectedIndex());
        requested=enabled.isSelected()?(chord.getSelectedIndex()==0?32:111+chord.getSelectedIndex()):0;
        epoch.incrementAndGet();release();
        java.util.concurrent.locks.LockSupport.unpark(worker);
        info.setText(requested==0?"Off":"Checking shortcut…");
    }
    void release(){
        Session held=owner;owner=null;
        if(held!=null)held.hold.release(TalkHold.Input.GLOBAL);
    }
    volatile long edge;
    volatile boolean closed;
    final Thread worker;
    void close(){
        if(closed)return;
        closed=true;requested=0;epoch.incrementAndGet();
        release();
        java.util.concurrent.locks.LockSupport.unpark(worker);
    }
    void loop(){
        try{listen();}
        finally{
            release();
            if(active!=0)unbind();
            active=0;
        }
    }
    private void listen(){
        int version=-1;
        while(!closed){
            if(version!=epoch.get()){
                if(active!=0)unbind();
                release();active=0;
                version=epoch.get();
                int key=requested;
                if(key!=0){
                    int error=bind(key);
                    if(error==0)active=key;
                    SwingUtilities.invokeLater(()->{
                        if(closed||key!=requested)return;
                        info.setText(error==0?"Ready when connected":"Shortcut unavailable • choose another");
                        if(error!=0)ui.status("Global shortcut unavailable • choose another in Settings");
                    });
                }
            }
            int code=active;
            if(code==0){java.util.concurrent.locks.LockSupport.park();continue;}
            long token=pressed(code);
            if(token<=0||stamp(code)!=token)continue;
            long now=Accessory.elapsed(),age=ageMs(token);
            if(age<0)continue;
            Session s=ui.session;
            int ticket=version;
            long route=s==null?0:s.pressGeneration();
            long press=++edge,at=now-age;
            if(s!=null&&s.acceptsEdge(route,at)){
                SwingUtilities.invokeLater(()->{
                    if(ui.session!=s||ticket!=epoch.get()||press!=edge||Accessory.elapsed()-at>300||stamp(code)!=token||!s.acceptsEdge(route,at)||ui.desk.muted||
                        s.link.listenOnly||ui.audioTests.visibleTest()||ui.accessory.onPage()||!ui.isDisplayable())return;
                    ui.replayAudio.stop();
                    owner=s;s.talk(TalkHold.Input.GLOBAL,()->owner==s&&ticket==epoch.get()&&press==edge&&
                        Accessory.elapsed()-at<=300&&s.acceptsEdge(route,at)&&stamp(code)==token,()->stamp(code));
                    if(stamp(code)!=token)release();
                });
            }
            while(!closed&&ticket==epoch.get()&&stamp(code)==token)java.util.concurrent.locks.LockSupport.parkNanos(10_000_000);
            edge++;release();
        }
    }
}
