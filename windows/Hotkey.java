package local.relay.voice;

import javax.swing.*;
import java.awt.*;
import java.util.concurrent.atomic.AtomicInteger;

final class Hotkey {
    static native int bind(int key);
    static native void unbind();
    static native long tickMillis();
    static native long pollPress(int key,boolean held);
    static native boolean down(int key);
    static native boolean spaceDown();
    static native long localWindow();
    static native boolean primaryDown();
    static native long mouseCapture();
    final JCheckBox enabled=new JCheckBox("Global push to talk");
    final JComboBox<String> chord=new JComboBox<>();
    final JLabel info=new JLabel("Off");
    final AtomicInteger epoch=new AtomicInteger();
    final AtomicInteger pressId=new AtomicInteger();
    boolean current(int ticket,int press,long ageNanos){
        return ticket==epoch.get()&&press==pressId.get()&&ageNanos>=0&&ageNanos<=300_000_000L;
    }
    final Conduit ui;
    volatile int requested,active;
    volatile Session owner;
    private volatile boolean closed;
    final Thread worker;
    Hotkey(Conduit ui){
        this.ui=ui;
        chord.addItem("Ctrl + Alt + Space");
        for(int i=1;i<=11;i++)chord.addItem("Ctrl + Alt + F"+i);
        // Never silently bind a different system-wide transmit key after a
        // partial preferences restore or a downgrade with an unknown chord.
        int saved=Conduit.savedChoice(ui.prefs,"chord",chord.getItemCount(),-1);
        chord.setSelectedIndex(Math.max(0,saved));
        enabled.setSelected(saved>=0&&ui.prefs.getBoolean("globalPTT",false));
        chord.addActionListener(e->configure());enabled.addActionListener(e->configure());
        configure();
        worker=Thread.ofPlatform().daemon().name("Conduit global PTT").start(()->{
            try{loop();}
            finally{
                cancel();
                if(active!=0)unbind();
                active=0;
            }
        });
    }
    private volatile Object gesture=new Object();
    TalkHold.Chord captureChord(){
        int code=active;
        return captureChord(()->code!=0&&down(code));
    }
    TalkHold.Chord captureChord(java.util.function.BooleanSupplier physical){
        int ticket=epoch.get();
        Object original=gesture;
        return new TalkHold.Chord(physical,()->!closed&&ticket==epoch.get()&&gesture==original);
    }
    void nextGesture(){
        // MOD_NOREPEAT means even two key-downs with no observed key-up
        // between polls belong to different physical presses.
        gesture=new Object();
        pressId.incrementAndGet();
        cancel();
    }
    void cancel(){
        Session held=owner;owner=null;
        if(held!=null)held.hold.cancel(TalkHold.Input.GLOBAL);
    }
    void close(){
        if(closed)return;
        closed=true;requested=0;epoch.incrementAndGet();cancel();
        java.util.concurrent.locks.LockSupport.unpark(worker);
    }
    void configure(){
        if(closed)return;
        ui.prefs.putBoolean("globalPTT",enabled.isSelected());
        ui.prefs.putInt("chord",chord.getSelectedIndex());
        requested=enabled.isSelected()?(chord.getSelectedIndex()==0?32:111+chord.getSelectedIndex()):0;
        epoch.incrementAndGet();cancel();
        info.setText(requested==0?"Off":"Checking shortcut…");
    }
    void release(){
        Session held=owner;owner=null;
        if(held!=null)held.hold.release(TalkHold.Input.GLOBAL);
    }
    void loop(){
        int version=-1;
        boolean held=false;
        while(!closed){
            if(version!=epoch.get()){
                if(active!=0)unbind();
                cancel();active=0;held=false;
                version=epoch.get();
                int key=requested;
                if(key!=0){
                    int error=bind(key);
                    if(error==0)active=key;
                    int registration=version;
                    SwingUtilities.invokeLater(()->{
                        if(closed||key!=requested||epoch.get()!=registration)return;
                        info.setText(error==0?"Ready when connected":"Unavailable · Choose another");
                        if(error!=0)ui.status("Global shortcut unavailable • choose another in Settings");
                    });
                }
            }
            int code=active;
            if(code==0){java.util.concurrent.locks.LockSupport.parkNanos(80_000_000);continue;}
            long stamp=pollPress(code,held);
            if(closed||version!=epoch.get())continue;
            if(stamp<0){
                if(held&&!down(code)){held=false;pressId.incrementAndGet();release();}
                continue;
            }
            nextGesture();
            held=down(code);
            // Include time stalled after dequeue. Sample elapsed time first so a
            // scheduling delay can only make this edge look older.
            long now=System.nanoTime(),age=tickMillis()-stamp;
            if(age<0||age>300||!held)continue;
            long began=now-age*1_000_000L;
            Session s=ui.session;
            int ticket=version,press=pressId.get();
            Object epochAtPress=s==null?null:s.globalPressTicket(stamp,java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(began));
            if(epochAtPress!=null){
                SwingUtilities.invokeLater(()->{
                    if(ui.session!=s||!current(ticket,press,System.nanoTime()-began)||!down(code)||!s.acceptsPress(epochAtPress)||ui.desk.muted||
                        s.link.listenOnly||ui.audioTests.visibleTest()||ui.accessory.onPage()||!ui.isDisplayable())return;
                    ui.replayAudio.stop();
                    owner=s;s.talk(TalkHold.Input.GLOBAL,epochAtPress,()->owner==s&&current(ticket,press,System.nanoTime()-began)&&down(code));
                    if(pressId.get()!=press||!down(code))release();
                });
            }
        }
    }
}
