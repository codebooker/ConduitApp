package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import javax.swing.*;
import javax.swing.event.*;
import javax.sound.sampled.*;
import java.awt.*;
import java.awt.event.*;
import java.io.IOException;
import java.util.*;
import java.util.prefs.Preferences;
import java.nio.file.*;
import static local.relay.voice.TalkHold.Input.*;

public final class Conduit extends JFrame {
    static final Color NAVY=new Color(0x08151e),MINT=new Color(0x7ce7cb),MUTED=new Color(0xaabfce);
    static final Preferences profile=Boolean.getBoolean("conduit.layoutTest")?
        Preferences.userRoot().node("Conduit-layout-"+UUID.randomUUID()):Preferences.userNodeForPackage(Conduit.class);
    final Preferences prefs=profile;
    final Station station;
    final Desk desk;
    final Hotkey hotkey;
    final Accessory accessory;
    volatile byte[] lastAudio;
    final Replay replayAudio=new Replay(this);
    volatile String lastTiming="No transmission yet";
    final Journal journal;
    final Contacts contacts;
    final Logbooks books;
    final RadioSettings radio;
    final JLabel state=label("Disconnected",18,MINT),detail=label("Offline",13,MUTED),target=label("",28,Color.WHITE);
    final JButton ptt=new JButton("Hold Space to talk");
    final JCheckBox recordings=new JCheckBox("Save received audio locally",prefs.getBoolean("recordings",false));
    final JCheckBox p25Filter=new JCheckBox("P25 noise reduction",prefs.getBoolean("p25Noise",true));
    volatile boolean p25Noise=p25Filter.isSelected();
    final JCheckBox level=new JCheckBox("Level received speech",prefs.getBoolean("level",true));
    final JComboBox<Integer> seconds=new JComboBox<>(new Integer[]{15,30,60,90,120,180});
    final TransmitGain transmitGain;
    final AudioTests audioTests;
    final JComboBox<String> inputs=new JComboBox<>(),outputs=new JComboBox<>();
    final JButton refreshDevices=button("Refresh audio devices",this::refreshAudioDevices);
    final JButton testSpeakers=button("Test speakers",()->replayAudio.testSpeakers(this::output));
    private int audioScan;
    private boolean scanningAudio,scanAgain;
    java.util.function.Supplier<AudioRoute.Devices> audioDiscovery=AudioRoute::discover;
    AudioRoute.Devices detectedAudio;
    final JProgressBar meter=new JProgressBar(0,60);
    final JTabbedPane tabs=new JTabbedPane();
    final DefaultListModel<String> favs=new DefaultListModel<>();
    final Map<String,Integer> picks=new LinkedHashMap<>();
    volatile Session session;
    // Retired native lines can outlive their radio session during a driver hang.
    final java.util.concurrent.Semaphore speakerWorkers=new java.util.concurrent.Semaphore(4);
    static int savedChoice(Preferences prefs,String key,int count,int fallback){
        int value=prefs.getInt(key,fallback);
        return value>=0&&value<count?value:fallback;
    }
    volatile int volume=savedChoice(prefs,"volume",101,65);
    volatile int playbackGain;
    final JComboBox<String> gainChoice=new JComboBox<>(Arrays.stream(Speaker.DB)
        .mapToObj(db->db==0?"Off":"+"+db+" dB").toArray(String[]::new));
    boolean flashTimer=prefs.getBoolean("flashTimer",true);
    volatile boolean leveling=level.isSelected(),saveAudio=recordings.isSelected();
    volatile String mic,speaker;
    final MicGuard.Workers micWorkers=new MicGuard.Workers();
    static JLabel label(String s,int size,Color color){
        JLabel l=new JLabel(s);l.setFont(new Font("Segoe UI",Font.BOLD,size));l.setForeground(color);return l;
    }
    static JButton button(String text,Runnable action){
        var b=new JButton(text);b.setBackground(new Color(0x102b3c));b.setForeground(MINT);b.setFont(new Font("Segoe UI",Font.BOLD,15));b.addActionListener(e->action.run());return b;
    }
    static void watch(JTextField f,Runnable action){
        f.getDocument().addDocumentListener(new DocumentListener(){
            public void changedUpdate(DocumentEvent e){action.run();}
            public void removeUpdate(DocumentEvent e){action.run();}
            public void insertUpdate(DocumentEvent e){action.run();}
        });
    }
    static JPanel panel(int gap){
        JPanel p=new JPanel(new BorderLayout(gap,gap));
        p.setBorder(BorderFactory.createEmptyBorder(gap,gap,gap,gap));return p;
    }
    Conduit()throws Exception{
        super("Conduit");
        setIconImage(new ImageIcon(getClass().getResource("/icon.png")).getImage());
        addWindowStateListener(e->syncTray());
        station=new Station();journal=new Journal(this);
        contacts=new Contacts(this);
        books=new Logbooks(this);transmitGain=new TransmitGain(this);radio=new RadioSettings(this);
        audioTests=new AudioTests(this);
        accessory=new Accessory(this);
        hotkey=new Hotkey(this);
        desk=new Desk(this);journal.refreshNames();contacts.refresh();
        setContentPane(desk);
        desk.settings.resizeFonts(desk);
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("focusOwner",event->{
            desk.spaceHint((Component)event.getNewValue());
            if(event.getNewValue() instanceof JComponent c&&SwingUtilities.isDescendingFrom(c,desk))
                SwingUtilities.invokeLater(()->c.scrollRectToVisible(new Rectangle(0,0,c.getWidth(),c.getHeight())));
        });
        station.connect.addActionListener(e->connect());
        station.favorite.addActionListener(e->favorite());
        watch(station.target,this::preview);station.mode.addActionListener(e->SwingUtilities.invokeLater(this::preview));
        station.direct.addActionListener(e->preview());
        for(var field:new JTextField[]{station.call,station.target,station.id,station.suffix,station.host,station.secret})
            watch(field,this::clearLoginFailure);
        station.mode.addActionListener(e->clearLoginFailure());
        station.direct.addActionListener(e->clearLoginFailure());

        ptt.addHierarchyListener(e->{
            if((e.getChangeFlags()&(HierarchyEvent.PARENT_CHANGED|HierarchyEvent.SHOWING_CHANGED|
                    HierarchyEvent.DISPLAYABILITY_CHANGED))!=0&&!ptt.isShowing())cancelMouse();
        });
        ptt.addPropertyChangeListener("enabled",e->{if(!ptt.isEnabled())cancelMouse();});
        ptt.addMouseListener(new MouseAdapter(){
            public void mousePressed(MouseEvent e){
                if(SwingUtilities.isLeftMouseButton(e)&&ptt.isShowing()&&
                        (e.getWhen()>mouseRetired||Master.now()-mouseRetiredAt>300)){
                    mouseBegan=e.getWhen();press(MOUSE,mouseBegan);
                }
            }
            public void mouseReleased(MouseEvent e){if(SwingUtilities.isLeftMouseButton(e))mouseUp(e.getWhen());}
            public void mouseExited(MouseEvent e){mouseUp(e.getWhen());}
        });
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e->radioKey(e,isActive(),getFocusOwner()));
        addWindowFocusListener(new WindowAdapter(){public void windowLostFocus(WindowEvent e){
            accessory.background();
            if(audioTests.capturing)audioTests.stop();
            if(session!=null)session.hold.leaveWindow();
            releaseLocal();
        }
        public void windowGainedFocus(WindowEvent e){
            resumeSpace(Hotkey.spaceDown());
            accessory.foreground(Master.now());
            requestRouteCheck(session);
        }});
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter(){public void windowClosing(WindowEvent e){
            saveWindow();
            station.save();release();audioTests.leave();audioTests.worker.shutdownNow();books.stop();replayAudio.stop();accessory.close();hotkey.close();
            if(recovery!=null)recovery.stop();
            if(session!=null){session.cancelSwitch();session.manual=true;session.stop();}
            dispose();new java.util.Timer(true).schedule(new TimerTask(){public void run(){System.exit(0);}},700);
        }});
        finished("Disconnected");
        setMinimumSize(new Dimension(980,680));
        var bounds=GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        setSize(Math.min(bounds.width,Math.max(980,prefs.getInt("windowWidth",1180))),
                Math.min(bounds.height,Math.max(680,prefs.getInt("windowHeight",790))));
        setLocationRelativeTo(null);
        if(prefs.getBoolean("windowMaximized",!Boolean.getBoolean("conduit.layoutTest")))setExtendedState(MAXIMIZED_BOTH);
    }
    void saveWindow(){
        desk.split.savePosition(prefs);
        desk.recentPane.savePosition(prefs);
        int state=getExtendedState();
        boolean maximized=(state&MAXIMIZED_BOTH)==MAXIMIZED_BOTH;
        prefs.putBoolean("windowMaximized",maximized);
        if(!maximized&&(state&ICONIFIED)==0){
            prefs.putInt("windowWidth",getWidth());
            prefs.putInt("windowHeight",getHeight());
        }
    }
    long mouseBegan,mouseRetired,mouseRetiredAt;
    void cancelMouse(){
        mouseRetired=System.currentTimeMillis();mouseRetiredAt=Master.now();mouseBegan=0;
        if(session!=null)session.hold.cancel(MOUSE);
    }
    void mouseUp(long when){
        if(mouseBegan==0||when<mouseBegan)return;
        mouseBegan=0;release(MOUSE);
    }
    boolean keyHeld,spaceElsewhere,setupOpen;
    void resumeSpace(boolean down){
        // Do not turn a key held in a different app into a fresh press here.
        if(!down)keyHeld=false;
        spaceElsewhere=down&&!keyHeld;
        desk.spaceHint(getFocusOwner());
    }
    boolean radioFocus(Component focus){
        return desk!=null&&desk.page==0&&(focus==desk.radio||focus==desk.face||focus==ptt);
    }
    void endPtt(){
        var s=session;
        if(s==null||!s.transmitting)return;
        s.hold.stop();
        status("PTT stopped · Release before pressing again");
    }
    boolean radioKey(KeyEvent e,boolean active,Component focus){
        if(active&&e.getKeyCode()==KeyEvent.VK_ESCAPE&&e.getID()==KeyEvent.KEY_PRESSED&&
                session!=null&&session.transmitting){
            endPtt();return true;
        }
        if(e.getKeyCode()==KeyEvent.VK_SPACE){
            if(e.getID()==KeyEvent.KEY_RELEASED){
                spaceElsewhere=false;
                if(!keyHeld)return false;
                keyHeld=false;release(SPACE);return true;
            }
            if(e.getID()!=KeyEvent.KEY_PRESSED)return false;
            if(keyHeld)return true;
            // A held key must not turn into PTT when a control changes focus.
            boolean radioFocus=radioFocus(focus);
            boolean recordFocus=session==null&&audioTests.visibleTest()&&audioTests.record.isEnabled()&&
                (focus==audioTests.record||focus==audioTests);
            if(spaceElsewhere||!active||(setupOpen&&!recordFocus)||e.getModifiersEx()!=0||!desk.currentTestPress(e.getWhen())||
                    MenuSelectionManager.defaultManager().getSelectedPath().length!=0||!radioFocus&&!recordFocus){
                spaceElsewhere=true;return false;
            }
            keyHeld=true;
            if(recordFocus)audioTests.start();else press(SPACE,e.getWhen());
            return true;
        }
        if(!active||setupOpen||focus instanceof javax.swing.text.JTextComponent)return false;
        if(desk.page==0&&e.getID()==KeyEvent.KEY_PRESSED&&e.getModifiersEx()==InputEvent.ALT_DOWN_MASK){
            switch(e.getKeyCode()){
                case KeyEvent.VK_S->{if(session!=null)session.skipCurrent();return true;}
                case KeyEvent.VK_LEFT,KeyEvent.VK_RIGHT->{desk.step(e.getKeyCode()==KeyEvent.VK_LEFT?-1:1);return true;}
            }
        }
        return false;
    }
    void press(TalkHold.Input input,long when){
        if(setupOpen||!ptt.isEnabled()||desk.page!=0||!desk.currentTestPress(when))return;
        var radio=session;
        Object ticket=radio==null?null:radio.localPressTicket(when);
        if(radio!=null&&ticket==null)return;
        replayAudio.stop();
        if(radio==null)desk.check.start();
        else radio.talk(input,ticket,()->true);
    }
    void release(TalkHold.Input input){
        if(input==SPACE&&!audioTests.accessoryHeld)audioTests.release();
        if(desk!=null&&input==SPACE)desk.check.recording=false;
        if(session!=null)session.hold.release(input);
    }
    void releaseLocal(){release(MOUSE);release(SPACE);}
    void release(){audioTests.release();if(desk!=null)desk.check.recording=false;if(session!=null)session.hold.stop();}
    int limit(){return (Integer)seconds.getSelectedItem();}
    void error(Throwable e){JOptionPane.showMessageDialog(this,Session.message(e),"Conduit",JOptionPane.WARNING_MESSAGE);}
    void preview(){
        if(desk!=null)desk.refresh();
        if(session!=null)return;
        try{target.setText(QuickTune.preview(station.destination()));}
        catch(Exception e){target.setText(station.current.label);}
    }
    record LoginFailure(RadioFace.Notice notice,QuickTune.Mode mode,int destination,boolean parrot,boolean tune){}
    LoginFailure failedLogin;
    void clearLoginFailure(){
        if(failedLogin!=null&&session==null)status("Ready to connect");
    }
    void status(String s){status(s,null);}
    private void status(String s,LoginFailure failure){
        failedLogin=failure;
        if(s.equals("Disconnected"))s="Ready to connect";
        boolean tx=s.equals("Transmitting");
        state.setForeground(tx?new Color(0xFF947A):MINT);
        state.setText(s.length()>58?s.substring(0,55)+"…":s);state.setToolTipText(s);
        if(desk!=null){
            String shortText=waitingForRoute||waitingForNode()?"Retry paused":s.length()>17?s.substring(0,16)+"…":s;
            desk.feedback.setText(shortText);desk.feedback.setToolTipText(s);desk.refresh();
        }
    }
    final ArrayDeque<String> history=new ArrayDeque<>();
    String lastFailure="None";
    LoginFailure dmrFailure(Session old,String reason){
        if(old==null||old.link==null||old.manual||
                old.mode!=QuickTune.Mode.BRANDMEISTER&&old.mode.network==null)return null;
        var link=old.link;
        if(old.wasOnline&&old.switching!=0&&!Destination.reconnect(old.destination,old.switching)){
            int attempted=old.switching;
            String target=Destination.homebrew(attempted)?"TG "+Destination.number(attempted):Destination.target(attempted);
            String title=Destination.network(attempted).label+" · "+target;
            String advice=reason.equals("Switch unconfirmed")?"Switch unconfirmed · Direct Tune":"Switch failed · Details";
            return new LoginFailure(new RadioFace.Notice(title,advice+"  ›"),old.mode,attempted,false,true);
        }
        if(old.wasOnline||old.recoveryAttempt!=0)return null;
        String network=Destination.network(link.tg).label;
        String target=Destination.homebrew(link.tg)?"TG "+Destination.number(link.tg):link.target();
        boolean tune=reason.equals("Group subscription timed out")||reason.startsWith("Talkgroup request declined")||
            reason.equals("Subscription mismatch");
        String retry="Retry in Settings";
        try{if(station.current==old.mode&&station.destination()==link.tg&&station.parrot()==link.parrot)retry="Retry Connect";}
        catch(IllegalArgumentException incomplete){/* Review the attempted network in Settings. */}
        String advice;
        if(tune&&link.parrot)advice="Check private Parrot settings";
        else if(reason.equals("Group subscription timed out"))advice="Subscription timed out · Direct Tune";
        else if(tune)advice="Check the talkgroup · Details";
        else if(reason.equals("Authentication timed out")||reason.endsWith(" login timed out")||
                reason.contains("login reply expired")||reason.startsWith("Login reply expired"))
            advice="Login timed out · "+retry;
        else if(reason.startsWith("No terminal response on UDP ")||reason.equals(network+" did not answer"))
            advice="No reply · "+retry;
        else if(reason.startsWith(network+" declined login")||reason.equals("Login declined"))
            advice="Login declined · Check ID and key";
        else if(reason.startsWith("Terminal session closed"))advice="Session closed · See details";
        else if(reason.startsWith("Master busy"))advice="Master busy · Try again later";
        else return null;
        return new LoginFailure(new RadioFace.Notice(network+" · "+target,advice+"  ›"),old.mode,link.tg,link.parrot,tune&&!link.parrot);
    }
    javax.swing.Timer recovery;
    java.util.function.Predicate<Session> recoveryRoute=Session::recoveryRouteAvailable;
    java.util.function.Consumer<Session> startRecovered=Session::start;
    private final java.util.concurrent.atomic.AtomicBoolean routeQueryBusy=new java.util.concurrent.atomic.AtomicBoolean();
    private javax.swing.Timer checkingRoute;
    private long lastRouteRequest=Long.MIN_VALUE;
    boolean waitingForRoute;
    long nodeDeadline;
    boolean waitingForNode(){return nodeDeadline!=0;}
    long retryAt;
    int retrySeconds(long now){
        return (int)Math.clamp((retryAt-now+999_999_999L)/1_000_000_000L,0,9);
    }
    TrayIcon tray;
    private boolean trayDestination;
    // Derive this from audio ownership. Home text can contain caller details
    // and may still say Receiving while a skipped stream finishes.
    String trayState(Session s,boolean destination){
        if(s!=null&&s.signingOut()&&recovery==null)return EchoLink.Stage.ENDING.label;
        if(s!=null&&s.transmitting)return s.openingMic()?"Opening microphone":"Transmitting";
        if(desk.check.recording||audioTests.capturing)return "Recording test";
        if(replayAudio.testing())return "Testing speakers";
        if(replayAudio.previewing())return "Playing audio test";
        if(replayAudio.active()&&(s==null||s.speaker.isEmpty()))return "Replaying";
        if(recovery!=null)return waitingForRoute?"Waiting for network":"Reconnecting";
        if(s==null)return "Offline";
        if(s.switching!=0)return "Tuning";
        if(!s.online)return "Connecting";
        String warning=s.speakerWarning();
        if(!warning.isEmpty())return warning;
        if(desk.muted)return "Muted";
        if(!s.speaker.isEmpty()){
            if(s.stream<=s.skippedThrough)return "Listening";
            return s.silent?"Silent receive":"Receiving";
        }
        if(s.link.awaitingEcho())return "Waiting for echo";
        if(s.link.parrot&&destination&&!s.listen&&!s.silent&&!s.link.listenOnly&&!s.routePaused())return "Parrot ready";
        return s.silent?"Silent monitoring":"Listening";
    }
    String trayText(boolean destination){
        var s=session;
        String state=trayState(s,destination);
        // Route checks suspend transmit permission without stopping the
        // receive queue. Keep the audible state and the network reason.
        if(s!=null&&s.online&&s.switching==0&&recovery==null&&s.routePaused()){
            String reason=s.routeWarning();
            state=state+" · "+reason;
        }
        String text="Conduit · "+state;
        if(destination&&s!=null&&s.link!=null)text+=" · "+s.mode.label+" · "+s.link.target();
        return text;
    }
    void refreshTray(){
        if(tray==null)return;
        String text=trayText(trayDestination);
        if(!text.equals(tray.getToolTip()))tray.setToolTip(text);
    }
    private void removeTray(){
        if(tray==null)return;
        SystemTray.getSystemTray().remove(tray);tray=null;
    }
    void syncTray(){
        if(!isDisplayable()||(getExtendedState()&ICONIFIED)==0||!prefs.getBoolean("notify",false)||!SystemTray.isSupported()){
            removeTray();return;
        }
        trayDestination=prefs.getBoolean("notifyDestination",false);
        if(tray!=null){refreshTray();return;}
        try{
            var icon=new TrayIcon(getIconImage(),trayText(trayDestination));
            icon.setImageAutoSize(true);
            icon.addActionListener(e->{
                if(tray!=icon)return;
                setExtendedState(getExtendedState()&~ICONIFIED);toFront();
            });
            SystemTray.getSystemTray().add(icon);
            tray=icon;
        }catch(AWTException|UnsupportedOperationException|SecurityException ignored){}
    }
    void event(String message,boolean notify){
        String route=session==null?"":session.mode.label+" · "+session.link.target();
        history.addFirst(java.time.LocalTime.now().withNano(0)+"   "+route+"   "+message);
        while(history.size()>30)history.removeLast();
        if(!notify)return;
        syncTray();
        if(tray==null)return;
        try{
            tray.displayMessage("Conduit",message+(trayDestination?" · "+route:""),TrayIcon.MessageType.INFO);
        }catch(Exception ignored){}
    }
    ConnectionHistory historyWindow;
    void history(){
        if(historyWindow==null||!historyWindow.isDisplayable())historyWindow=new ConnectionHistory(this);
        historyWindow.refresh();
        historyWindow.setVisible(true);
        historyWindow.toFront();
    }
    void finished(String reason){finished(reason,true);}
    private void finished(String reason,boolean allowRecovery){
        waitingForRoute=false;nodeDeadline=0;lastRouteRequest=Long.MIN_VALUE;
        desk.face.grids.reset();desk.face.connection=null;desk.face.call=desk.face.grid="";
        desk.face.displayPoint=desk.face.city="";desk.face.until=0;
        var old=session;
        LoginFailure failure=null;
        if(old!=null&&old.replacement!=null){
            var next=old.replacement;old.replacement=null;
            selectDestination(old.switching,next.mode);station.save();station.lock(true);
            session=next;detail.setText(next.link.call+" · "+next.link.target());
            boolean proxy=next.link.el!=null&&next.link.tg==old.link.tg&&old.link.el!=null;
            event(proxy?"Trying EchoLink proxy":"Changing destination",false);status(proxy?"Connecting via proxy…":"Connecting…");next.start();return;
        }
        if(old!=null&&!old.manual&&!"Disconnected".equals(reason)){
            if(old.alternate&&old.switching==0&&old.mode==station.current){
                old.alternate=false;
                try{
                    if(!old.sameStation())throw new IllegalStateException("Station changed · Connect again");
                    var next=new Session(this,old.listen,old.mode);
                    next.link=station.create(next);
                    next.advanceRoute(old);
                    session=next;
                    event("No reply · Trying route "+next.routeAttempt+" of 3",false);
                    status("Trying another route · "+next.routeAttempt+" of 3");
                    next.start();return;
                }catch(Exception|LinkageError ex){reason=Session.message(ex);}
            }
            failure=dmrFailure(old,reason);
            lastFailure=failure==null?reason:failure.notice().title()+" · "+reason;
            boolean returning=old.switching!=0;
            event(returning&&failure!=null?lastFailure:reason,false);event("Connection interrupted",true);
            int attempt=allowRecovery?old.nextRecovery(reason):0;
            if(attempt!=0){
                if(returning&&failure!=null)old.failedSwitch=failure.notice().title();
                old.switching=0;old.hold.stop();station.connect.setEnabled(true);
                int delay=attempt*3000;
                retryAt=System.nanoTime()+delay*1_000_000L;
                recovery=new javax.swing.Timer(delay,e->checkRecoveryRoute((javax.swing.Timer)e.getSource(),old,attempt));
                recovery.setRepeats(false);recovery.start();
                String notice=returning?"Switch failed · Returning to "+old.link.target():
                    old.recoveryAttempt==0&&!old.wasOnline?"Network changed · Retrying login":"Link lost · Retry "+attempt+" of 3";
                event(notice,false);status(notice);return;
            }
        }else if(old!=null)event("Disconnected",true);
        session=null;station.lock(false);radio.companion.setEnabled(true);station.listen.setEnabled(!radio.companion.isSelected());station.connect.setEnabled(true);
        inputs.setEnabled(true);outputs.setEnabled(true);
        ptt.setEnabled(false);
        detail.setText("Offline   /   "+station.hosts.entries.size()+" M17 reflectors available");
        preview();status(failure==null?reason:lastFailure,failure);
        if(audioTests.visibleTest())audioTests.enter();
    }
    // Only expedite a parked route poll. Never shorten a login backoff,
    // change the attempt count, or carry a press into a replacement login.
    void requestRouteCheck(Session owner){
        var timer=recovery;
        if(owner==null||owner!=session||owner.manual||timer==null||!waitingForRoute||
                checkingRoute==timer||!timer.isRunning())return;
        long now=Master.now();
        if(lastRouteRequest!=Long.MIN_VALUE&&now-lastRouteRequest<1000)return;
        lastRouteRequest=now;
        timer.setInitialDelay(0);
        timer.restart();
    }
    void checkRecoveryRoute(javax.swing.Timer timer,Session old,int attempt){
        if(timer!=recovery||session!=old||old.manual||checkingRoute==timer)return;
        // A native route query can hang during adapter teardown. A missing
        // answer is inconclusive, unlike a confirmed outage. Allow the normal
        // bounded reconnect policy without spawning more blocked workers.
        if(!routeQueryBusy.compareAndSet(false,true)){
            resumeRecovery(timer,old,attempt,true);
            return;
        }
        // Distinguish duplicate signals for this query from an abandoned
        // native worker belonging to an earlier, timed-out check.
        checkingRoute=timer;
        var check=recoveryRoute;
        var answer=new java.util.concurrent.CompletableFuture<Boolean>();
        answer.completeOnTimeout(null,2,java.util.concurrent.TimeUnit.SECONDS)
            .thenAccept(ready->SwingUtilities.invokeLater(()->{
                if(checkingRoute==timer)checkingRoute=null;
                if(timer!=recovery||session!=old||old.manual)return;
                if(ready==null)event("Route check unavailable · Trying connection",false);
                resumeRecovery(timer,old,attempt,!Boolean.FALSE.equals(ready));
            }));
        Thread.ofPlatform().daemon().name("Conduit recovery route").start(()->{
            Boolean ready;
            try{ready=check.test(old);}
            catch(RuntimeException|LinkageError unavailable){ready=null;}
            finally{routeQueryBusy.set(false);}
            answer.complete(ready);
        });
    }
    void resumeRecovery(javax.swing.Timer timer,Session old,int attempt,boolean available){
        if(timer!=recovery||session!=old||old.manual)return;
        try{
            if(!old.sameStation())throw new IOException("Station changed · Connect again");
            // A stopped lease may still be inside an HTTPS refresh. Let its
            // final refusal reach the peer before authorizing another login.
            if(old.link.nodeRefreshPending()){
                if(!waitingForNode()){
                    waitingForRoute=false;
                    nodeDeadline=System.nanoTime()+20_000_000_000L;
                    event("Closing node registration",false);status("Closing node registration");
                }else if(System.nanoTime()-nodeDeadline>=0)
                    throw new IOException("Previous node registration still closing");
                recovery.setInitialDelay(1000);recovery.restart();
                return;
            }
            nodeDeadline=0;
            if(old.link.iax!=null){
                String ended=old.link.iax.peer.endReason();
                if(ended!=null)throw new IOException(ended);
            }
            if(!available){
                if(!waitingForRoute){
                    waitingForRoute=true;
                    event("Waiting for network",false);status("Waiting for network");
                }
                recovery.setInitialDelay(1000);recovery.restart();
                return;
            }
            waitingForRoute=false;recovery=null;
            var next=new Session(this,old.listen,old.mode);next.link=station.create(next);next.link.recoverFrom(old.link);
            next.recoveryPeer=old.recoveryPeer;
            next.recoveryAttempt=attempt;
            next.retryingSetup=old.recoveryAttempt==0&&!old.wasOnline;
            session=next;
            String notice=next.retryingSetup?"Network changed · Retrying login":"Reconnecting · "+attempt+" of 3";
            event(notice,false);status(notice);startRecovered.accept(next);
        }catch(Exception|LinkageError ex){
            recovery=null;
            finished(Session.message(ex),false);
        }
    }
    void connect(){
        if(setupOpen&&session==null){status("Finish or exit setup before connecting");return;}
        if(session!=null){release();session.cancelSwitch();session.manual=true;if(recovery!=null){recovery.stop();recovery=null;finished("Disconnected");return;}station.connect.setEnabled(false);session.stop();status("Disconnecting…");return;}
        try{
            if(desk.check.busy)return;
            audioTests.leave();station.save();replayAudio.stop();
            Session next=new Session(this,station.listen.isSelected());
            next.link=station.create(next);
            session=next;station.lock(true);radio.companion.setEnabled(false);inputs.setEnabled(false);outputs.setEnabled(false);
            detail.setText(next.link.call+"   /   "+(next.link.listenOnly?"Listen only":"Ready for push to talk"));
            desk.showPage(0);event("Connecting",false);status("Connecting…");next.start();
        }catch(Exception|LinkageError e){error(e);}
    }

    boolean canTune(){
        var s=session;
        return !setupOpen&&(desk==null||!desk.check.busy)&&(s==null||s.active&&s.online&&!s.transmitting&&!s.manual&&s.switching==0&&!s.link.parrot);
    }
    boolean offersEchoProxy(Session s){
        return s!=null&&s==session&&s.active&&s.online&&!s.manual&&s.switching==0&&s.link.el!=null&&s.link.el.offersProxy();
    }
    boolean tryEchoProxy(Session s)throws Exception{
        if(!offersEchoProxy(s)||!canTune()||!s.sameStation()||!s.speaker.isEmpty()||!s.queue.isEmpty())return false;
        var next=new Session(this,s.listen,s.mode);
        next.link=station.create(next);
        // Prepare the account first. The protocol checks pending media, the
        // playback deadline and caller generation again before committing.
        boolean accepted=false;
        try{
            if(!s.link.requestEchoProxy())return false;
            next.link.recoverFrom(s.link);
            s.replacement=next;s.switching=s.destination;accepted=true;
        }finally{if(!accepted)next.link.discardUnstarted();}
        s.clearForSwitch();s.stop();
        status("Closing Direct before proxy login…");
        return true;
    }
    void tune(int d){
        if(!canTune()){status("Finish the current operation before tuning");return;}
        var mode=Destination.direct(d)?QuickTune.Mode.BRANDMEISTER:QuickTune.retryMode(d);
        if(mode==null||!Destination.favorite(d))return;
        var s=session;
        if(s==null){selectDestination(d,mode);preview();desk.showPage(0);status("Ready to connect");return;}
        int from=station.destination();
        if(from==d){desk.showPage(0);return;}
        try{
            if(!Destination.reconnect(from,d)){
                if(Destination.self(d,s.link.id))throw new IllegalArgumentException(Destination.OWN_ID);
                s.switching=d;
                if(!s.link.tune(d)){s.switching=0;status("Could not switch · Try again");return;}
                s.clearForSwitch();
            }else{
                // Validate the next account before closing the working link.
                Station profile=mode==s.mode?station:new Station(mode);
                if(profile!=station)profile.call.setText(s.link.call);
                if(profile.secret.getParent()!=null&&profile.secret.getDocument().getLength()==0&&!profile.savedLogin())
                    throw new IllegalArgumentException("Save a login for "+mode.label+" in Settings first.");
                var next=new Session(this,s.listen,mode);
                next.link=profile.create(next,d,false);
                s.replacement=next;s.switching=d;s.clearForSwitch();s.stop();
            }
            desk.showPage(0);event("Joining "+Destination.target(d),false);
            status("Joining "+Destination.target(d)+"…");
        }catch(Exception|LinkageError ex){error(ex);}
    }
    void selectDestination(int d,QuickTune.Mode mode){
        if(station.mode.getSelectedIndex()!=mode.ordinal())station.mode.setSelectedIndex(mode.ordinal());
        station.direct.setSelected(Destination.direct(d));
        station.target.setText(Destination.direct(d)?Integer.toString(Destination.number(d)):QuickTune.retryText(d));
    }
    final JTextField favSearch=new JTextField();
    final JList<String> saved=new JList<>(favs);
    final JLabel favMessage=new JLabel();
    record RemovedFavorite(String name,int destination,String label,int position,String title){}
    RemovedFavorite removedFavorite;
    final JButton undoFavorite=button("Undo",this::restoreFavorite);
    final JButton removeFavorite=button("Remove",this::deleteFavorite);
    void deleteFavorite(){
        String name=saved.getSelectedValue();
        if(name==null||!picks.containsKey(name))return;
        int d=picks.get(name);
        removedFavorite=new RemovedFavorite(name,d,labelFor(d),new ArrayList<>(picks.keySet()).indexOf(name),favoriteTitle(d));
        picks.remove(name);
        for(String node:new String[]{"syncLabels","favorites","favoriteOrder"})prefs.node(node).remove("d"+d);
        filterFavorites(null);desk.refresh();
    }
    void restoreFavorite(){
        var old=removedFavorite;
        if(old==null)return;
        removedFavorite=null;
        if(!picks.containsValue(old.destination())&&!picks.containsKey(old.name())){
            var names=new ArrayList<>(picks.keySet());
            names.add(Math.min(old.position(),names.size()),old.name());
            picks.put(old.name(),old.destination());
            for(String name:names){int d=picks.remove(name);picks.put(name,d);}
            String key="d"+old.destination();
            prefs.node("favorites").putInt(key,old.destination());
            if(!old.label().isEmpty())prefs.node("syncLabels").put(key,old.label());
            order();
        }
        filterFavorites(old.name());desk.refresh();
    }
    void favorite(){
        try{
            if(station.parrot())throw new IllegalArgumentException("Use Audio tests for private Parrot. TG 9990 is public.");
            saveFavorite(station.destination());
        }catch(Exception e){error(e);}
    }
    void saveFavorite(int d){
        if(!Destination.favorite(d))return;
        String name=QuickTune.preview(d);
        if(!picks.containsValue(d)){picks.put(name,d);prefs.node("favorites").putInt("d"+d,d);order();}
        favSearch.setText("");filterFavorites(name);desk.refresh();desk.showPage(1);desk.favorites.setSelectedIndex(0);
    }
    void order(){
        int i=0;var order=prefs.node("favoriteOrder");
        for(int d:picks.values())order.putInt("d"+d,i++);
    }
    String labelFor(int d){return prefs.node("syncLabels").get("d"+d,"");}
    String destinationTitle(int d){
        String canonical=Destination.target(d);
        String custom=labelFor(d);
        if(custom.equals(QuickTune.preview(d)))custom="";
        if(Destination.direct(d)){
            var m=radio.directory.get(new CallerDirectory.Key("liveDirectory",Integer.toString(Destination.number(d))));
            canonical="Private DMR "+Destination.number(d);
            if(m!=null){
                String name=radio.names.get(m.call(),m.first());
                canonical=(name.isBlank()?"":name+" · ")+m.call()+" · "+canonical;
            }
        }
        if(custom.isBlank())custom=d==91?"Worldwide":d==3100?"USA":"";
        return custom.isBlank()?canonical:custom+" · "+canonical;
    }
    String favoriteTitle(int d){
        var mode=Destination.direct(d)?QuickTune.Mode.BRANDMEISTER:QuickTune.retryMode(d);
        String title=destinationTitle(d);
        return mode==null||title.startsWith(mode.label+" ")?title:mode.label+" · "+title;
    }
    void filterFavorites(String selected){
        String q=favSearch.getText().strip().toLowerCase(Locale.ROOT);favs.clear();
        picks.forEach((name,d)->{if((name+" "+favoriteTitle(d)).toLowerCase(Locale.ROOT).contains(q))favs.addElement(name);});
        if(selected!=null)saved.setSelectedValue(selected,true);
        if(removedFavorite!=null&&picks.containsValue(removedFavorite.destination()))removedFavorite=null;
        if(removedFavorite==null&&saved.getSelectedIndex()<0&&!favs.isEmpty())saved.setSelectedIndex(0);
        removeFavorite.setEnabled(saved.getSelectedIndex()>=0);
        undoFavorite.setVisible(removedFavorite!=null);
        favMessage.setText(removedFavorite!=null?"Removed "+removedFavorite.title():picks.isEmpty()?"Add a favorite or choose one in Directory":favs.isEmpty()?"No matching favorites":"Double-click or press Enter to tune");
        favMessage.setToolTipText(removedFavorite==null?null:favMessage.getText().replace('<',' '));
    }
    void moveFavorite(int delta){
        String name=saved.getSelectedValue();if(name==null)return;
        int next=saved.getSelectedIndex()+delta;if(next<0||next>=favs.size())return;
        var all=new ArrayList<>(picks.keySet());Collections.swap(all,all.indexOf(name),all.indexOf(favs.get(next)));
        for(String k:all){int d=picks.remove(k);picks.put(k,d);}order();filterFavorites(name);
    }
    JPanel favorites()throws Exception{
        var p=panel(10);var data=prefs.node("favorites");var order=prefs.node("favoriteOrder");
        if(!prefs.getBoolean("defaults",false)){
            for(int d:new int[]{91,3100,-103,-3003})data.putInt("d"+d,d);
            prefs.putBoolean("defaults",true);
        }
        var keys=data.keys();Arrays.sort(keys,Comparator.comparingInt(k->order.getInt(k,Integer.MAX_VALUE)));
        for(String key:keys){
            int d=data.getInt(key,0);if(Destination.favorite(d))picks.put(QuickTune.preview(d),d);
        }
        saved.setFixedCellHeight(38);saved.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        var labels=prefs.node("syncLabels");
        saved.setCellRenderer(new DefaultListCellRenderer(){
            public Component getListCellRendererComponent(JList<?> l,Object v,int index,boolean selected,boolean focus){
                String name=String.valueOf(v);Integer d=picks.get(name);
                if(d!=null)name=favoriteTitle(d);
                super.getListCellRendererComponent(l,name,index,selected,focus);
                putClientProperty("html.disable",Boolean.TRUE);setText(name);setToolTipText(name.replace('<',' '));return this;
            }
        });
        var top=panel(6);favSearch.putClientProperty("JTextField.placeholderText","Search saved names, modes, numbers or call signs");
        watch(favSearch,()->filterFavorites(saved.getSelectedValue()));filterFavorites(null);
        saved.addListSelectionListener(e->removeFavorite.setEnabled(saved.getSelectedIndex()>=0));
        var notice=new JPanel(new BorderLayout(8,0));notice.setOpaque(false);
        notice.add(favMessage);notice.add(undoFavorite,BorderLayout.EAST);
        top.add(favSearch);top.add(button("Add favorite",()->desk.direct()),BorderLayout.EAST);top.add(notice,BorderLayout.SOUTH);p.add(top,BorderLayout.NORTH);
        p.add(new JScrollPane(saved));
        var buttons=new JPanel(new FlowLayout(FlowLayout.LEFT));
        Runnable select=()->{if(saved.getSelectedValue()!=null)tune(picks.get(saved.getSelectedValue()));};
        saved.addMouseListener(new MouseAdapter(){public void mouseClicked(MouseEvent e){
            int i=saved.locationToIndex(e.getPoint());if(e.getClickCount()==2&&i>=0&&saved.getCellBounds(i,i).contains(e.getPoint()))select.run();
        }});
        saved.getInputMap().put(KeyStroke.getKeyStroke("ENTER"),"tune");
        saved.getActionMap().put("tune",new AbstractAction(){public void actionPerformed(ActionEvent e){select.run();}});
        buttons.add(button("Tune",select));
        buttons.add(button("Rename",()->{
            String choice=saved.getSelectedValue();if(choice==null)return;
            String key="d"+picks.get(choice);String name=JOptionPane.showInputDialog(this,"Favorite name",labels.get(key,""));
            if(name==null)return;
            if(name.isBlank())labels.remove(key);
            else if(StationCopy.clean(name.trim())&&!name.contains("<"))labels.put(key,name.trim());
            else{error(new IllegalArgumentException("Use up to 96 plain text characters."));return;}
            filterFavorites(choice);desk.refresh();
        }));
        buttons.add(button("Move up",()->moveFavorite(-1)));buttons.add(button("Move down",()->moveFavorite(1)));
        buttons.add(removeFavorite);
        p.add(buttons,BorderLayout.SOUTH);return p;
    }
    @Override public void dispose(){
        if(recovery!=null){recovery.stop();recovery=null;}
        accessory.close();
        removeTray();
        ++audioScan;
        hotkey.close();
        desk.check.capture.cancel();
        audioTests.leave();
        replayAudio.stop();
        super.dispose();
    }
    private boolean scanFailed;
    private String deviceLabel(String name,boolean input){
        if(name==null||name.equals("Windows default"))return name;
        if(scanFailed)return "Couldn’t check devices · "+name;
        if(detectedAudio!=null&&!(input?detectedAudio.inputs():detectedAudio.outputs()).contains(name))
            return "Not detected · "+name;
        return name;
    }
    private void describeDevice(JComboBox<String> box,boolean input){
        String name=(String)box.getSelectedItem(),label=deviceLabel(name,input);
        String kind=input?"microphone":"speaker";
        String hint=Objects.equals(name,label)?label:label+(scanFailed?" · Retry the device scan":
            " · Reconnect it and refresh, or choose another "+kind);
        box.setToolTipText(hint);
        box.getAccessibleContext().setAccessibleName((input?"Microphone":"Playback")+" · "+label);
        box.getAccessibleContext().setAccessibleDescription(hint);
        box.repaint();
    }
    private void device(JComboBox<String> box,boolean input){
        var renderer=box.getRenderer();
        box.setRenderer((list,value,index,selected,focus)->
            renderer.getListCellRendererComponent(list,deviceLabel(value,input),index,selected,focus));
        String key=input?"input":"output";
        String saved=prefs.get(key,"Windows default");
        box.addItem("Windows default");
        if(!saved.equals("Windows default"))box.addItem(saved);
        box.addActionListener(e->{
            String name=(String)box.getSelectedItem();
            String selected=box.getSelectedIndex()==0?null:name;
            if(input)mic=selected;else{
                boolean changed=!Objects.equals(speaker,selected);
                speaker=selected;
                if(changed){
                    if(session!=null)refreshOutput();
                    else replayAudio.stop();
                }
                loadTone();loadPlaybackGain();
            }
            describeDevice(box,input);prefs.put(key,name);
            accessory.audioCheck();
        });
        box.setSelectedItem(saved);
    }
    private static void choices(JComboBox<String> box,java.util.List<String> detected){
        // Keep the current selection even if it changed during the scan or
        // the operator's preferred headset is temporarily unplugged.
        String selected=Objects.toString(box.getSelectedItem(),"Windows default");
        var names=new LinkedHashSet<String>();
        names.add("Windows default");names.addAll(detected);names.add(selected);
        var model=new DefaultComboBoxModel<>(names.toArray(String[]::new));
        model.setSelectedItem(selected);
        box.setModel(model);
    }
    // Passive device checks must not cancel a user-requested speaker reopen.
    // Coalesce changes during enumeration into one fresh snapshot.
    void inspectAudio(){
        if(scanningAudio){scanAgain=true;return;}
        scanAudio(audioDiscovery);
    }
    void scanAudio(java.util.function.Supplier<AudioRoute.Devices> lookup){
        scanAudio(lookup,null);
    }
    private void scanAudio(java.util.function.Supplier<AudioRoute.Devices> lookup,Session refresh){
        scanAudio(lookup,refresh,null);
    }
    void checkHeadset(Runnable done){scanAudio(audioDiscovery,null,done);}
    private void scanAudio(java.util.function.Supplier<AudioRoute.Devices> lookup,Session refresh,Runnable done){
        int ticket=++audioScan;
        scanningAudio=true;scanAgain=false;
        String selected=speaker;
        long route=refresh==null?0:refresh.playback.route();
        refreshDevices.setText("Scanning devices…");
        Thread.ofVirtual().start(()->{
            var found=AudioRoute.scan(lookup);
            SwingUtilities.invokeLater(()->{
                if(ticket!=audioScan)return;
                scanningAudio=false;
                detectedAudio=found;
                scanFailed=found==null;
                refreshDevices.setText(found==null?"Retry device scan":"Refresh audio devices");
                refreshDevices.setToolTipText(found==null?"Couldn’t check devices · Retry the device scan":null);
                if(found!=null){
                    choices(inputs,found.inputs());
                    choices(outputs,found.outputs());
                    // Discovery may outlive a call, another output selection
                    // or the start of a transmission. Never reopen those.
                    if(refresh!=null&&session==refresh&&refresh.active&&refresh.online&&
                            !refresh.manual&&!refresh.transmitting&&refresh.switching==0&&
                            outputs.isEnabled()&&Objects.equals(selected,speaker)&&(selected==null||found.outputs().contains(selected))&&
                            !refresh.playback.changing()&&refresh.playback.route()==route)refreshOutput();
                }
                describeDevice(inputs,true);describeDevice(outputs,false);
                accessory.audioCheck();
                if(done!=null)done.run();
                if(scanAgain)inspectAudio();
            });
        });
    }
    void refreshOutput(){
        replayAudio.stop();
        session.playback.reopen();
    }
    void refreshAudioDevices(){
        refreshAudioDevices(audioDiscovery);
    }
    void refreshAudioDevices(java.util.function.Supplier<AudioRoute.Devices> lookup){
        if(session!=null&&!outputs.isEnabled()){status("Wait for playback controls to unlock");return;}
        scanAudio(lookup,session);
    }
    TargetDataLine input()throws LineUnavailableException{return AudioRoute.line(mic,TargetDataLine.class);}
    SourceDataLine output()throws LineUnavailableException{return AudioRoute.line(speaker,SourceDataLine.class);}
    String cueKey(){return "tone-"+UUID.nameUUIDFromBytes(Objects.toString(speaker,"Windows default").getBytes(java.nio.charset.StandardCharsets.UTF_8));}
    String gainKey(){return "playback-"+cueKey().substring(5);}
    void loadPlaybackGain(){
        int stored=prefs.getInt(gainKey(),0);
        playbackGain=stored>=0&&stored<Speaker.DB.length?stored:0;
        gainChoice.setSelectedIndex(playbackGain);
    }
    byte[] voiceOutput(short[] samples){return Session.pcm(Speaker.voice(samples,true,playbackGain),volume);}
    byte[] voiceOutput(byte[] bytes){
        var input=java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        var samples=new short[input.remaining()];input.get(samples);
        return voiceOutput(samples);
    }
    ReadyCue.Style cueStyle(){
        try{return ReadyCue.Style.valueOf(prefs.get(cueKey(),"NONE"));}catch(Exception e){return ReadyCue.Style.NONE;}
    }
    final JComboBox<String> toneChoice=new JComboBox<>(new String[]{"Regular","Motorola style","None"});
    void loadTone(){toneChoice.setSelectedIndex(switch(cueStyle()){case REGULAR->0;case MOTOROLA->1;case NONE->2;});}
    JPanel sound(){
        var panel=panel(12);var grid=new JPanel(new GridLayout(0,2,10,6));
        inputs.setPrototypeDisplayValue("Windows microphone");outputs.setPrototypeDisplayValue("Windows playback");
        device(inputs,true);device(outputs,false);
        inspectAudio();
        var routes=new JPanel(new GridBagLayout());
        var cell=new GridBagConstraints();
        cell.fill=GridBagConstraints.HORIZONTAL;
        for(var box:java.util.List.of(inputs,outputs)){
            cell.gridy=box==inputs?0:1;
            cell.gridx=0;cell.weightx=0;
            cell.insets=new Insets(0,0,6,12);
            var label=new JLabel(box==inputs?"Microphone":"Playback");
            label.setLabelFor(box);routes.add(label,cell);
            cell.gridx=1;cell.weightx=1;
            cell.insets=new Insets(0,0,6,0);
            routes.add(box,cell);
        }
        panel.add(routes,BorderLayout.NORTH);
        gainChoice.setToolTipText("Boost voice playback only. Start low, especially with headphones.");
        gainChoice.addActionListener(e->{
            playbackGain=gainChoice.getSelectedIndex();prefs.putInt(gainKey(),playbackGain);
        });
        grid.add(new JLabel("Playback gain · this output"));grid.add(gainChoice);
        grid.add(new JLabel("Transmit gain"));grid.add(transmitGain.shortcut);
        seconds.setSelectedItem(prefs.getInt("limit",180));seconds.addActionListener(e->prefs.putInt("limit",limit()));
        recordings.addActionListener(e->{saveAudio=recordings.isSelected();prefs.putBoolean("recordings",saveAudio);desk.refresh();});
        p25Filter.setToolTipText("Tap the P25 heading on Home to switch off speaker noise reduction for audio reports.");
        p25Filter.addActionListener(e->{
            p25Noise=p25Filter.isSelected();
            prefs.putBoolean("p25Noise",p25Noise);
            desk.refresh();
        });
        level.addActionListener(e->{leveling=level.isSelected();prefs.putBoolean("level",leveling);});
        toneChoice.addActionListener(e->prefs.put(cueKey(),new String[]{"REGULAR","MOTOROLA","NONE"}[toneChoice.getSelectedIndex()]));
        grid.add(new JLabel("Talk permit tone · this output"));grid.add(toneChoice);
        grid.add(new JLabel("TID-MIC uses its own beep"));grid.add(new JLabel("Tone plays after the first packet"));
        grid.add(p25Filter);grid.add(level);grid.add(radio.option("Lighter M17 voices","lighterRx",false));
        grid.add(testSpeakers);
        grid.add(button("Mic test and transmit EQ",()->desk.settings.setSelectedComponent(audioTests)));
        grid.add(refreshDevices);
        grid.add(button("Bluetooth PTT",()->desk.settings.setSelectedComponent(accessory)));
        grid.add(button("Push to talk",()->desk.settings.select("Push to talk")));
        grid.add(button("Audio tests",()->desk.settings.select("Audio tests")));
        panel.add(grid,BorderLayout.CENTER);
        return panel;
    }
    public static void main(String[] args){
        FlatDarkLaf.setup();
        Skin.theme();
        SwingUtilities.invokeLater(()->{
            try{
                System.loadLibrary("relay");
                var app=new Conduit();
                app.setVisible(true);
                if(Arrays.asList(args).contains("--grid-services"))GridServices.configure(app);
                if(args.length==0&&app.desk.settings.offerGuide())app.desk.settings.guide();
                if(Arrays.asList(args).contains("--smoke-test")){
                    app.desk.split.setDividerLocation(.59);app.validate();
                    var canvas=new java.awt.image.BufferedImage(app.getWidth(),app.getHeight(),java.awt.image.BufferedImage.TYPE_INT_RGB);
                    var graphics=canvas.createGraphics();app.printAll(graphics);graphics.dispose();
                    javax.imageio.ImageIO.write(canvas,"png",new java.io.File(args[1]+".png"));
                    if(Arrays.asList(args).contains("--check-playback")){
                        try(var output=app.output()){
                            output.open(Session.OUT,4800);output.start();output.stop();
                        }
                    }
                    Files.writeString(Path.of(args[1]),"Loaded "+app.station.mode.getItemCount()+" modes and "+app.station.hosts.entries.size()+" reflectors · "+
                        "Windows "+app.desk.settings.version()+" · "+java.nio.channels.spi.SelectorProvider.provider().getClass().getSimpleName()+" · sleep clock "+Session.sleepMillis()+" ms");
                    System.exit(0);
                }
            }catch(Throwable e){
                e.printStackTrace();
                if(args.length>1)try{Files.writeString(Path.of(args[1]),e.toString());}catch(Exception ignored){}
                else JOptionPane.showMessageDialog(null,e.toString(),"Conduit startup",JOptionPane.ERROR_MESSAGE);
                System.exit(1);
            }
        });
    }
}
