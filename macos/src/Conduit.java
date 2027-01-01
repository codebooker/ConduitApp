package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import javax.swing.*;
import javax.swing.event.*;
import javax.sound.sampled.*;
import java.awt.*;
import java.awt.event.*;
import java.util.*;
import java.util.prefs.Preferences;
import java.nio.file.*;
import static local.relay.voice.TalkHold.Input.*;

public final class Conduit extends JFrame {
    static final Color NAVY=new Color(0x08151e),MINT=new Color(0x7ce7cb),MUTED=new Color(0xaabfce);
    static final Preferences profile=Boolean.getBoolean("conduit.layoutTest")?
        Preferences.userRoot().node("Conduit-layout-"+UUID.randomUUID()):Preferences.userNodeForPackage(Conduit.class);
    final Preferences prefs=profile;
    final Replay replayAudio=new Replay(this);
    final JButton testSpeakers=button("Test speakers",()->replayAudio.testSpeakers(this::output));
    final Station station;
    final Desk desk;
    final Hotkey hotkey;
    final Accessory accessory;
    volatile byte[] lastAudio;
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
    final JProgressBar meter=new JProgressBar(0,60);
    final JTabbedPane tabs=new JTabbedPane();
    final DefaultListModel<String> favs=new DefaultListModel<>();
    final Map<String,Integer> picks=new LinkedHashMap<>();
    volatile Session session;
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
    final MacMic.Workers micWorkers=new MacMic.Workers();
    static JLabel label(String s,int size,Color color){
        JLabel l=new JLabel(s);l.setFont(new Font("Helvetica Neue",Font.BOLD,size));l.setForeground(color);return l;
    }
    static JButton button(String text,Runnable action){
        var b=new JButton(text);b.setBackground(new Color(0x102b3c));b.setForeground(MINT);b.setFont(new Font("Helvetica Neue",Font.BOLD,15));b.addActionListener(e->action.run());return b;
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
            desk.updateTalkHint();
            if(event.getNewValue() instanceof JComponent c&&SwingUtilities.isDescendingFrom(c,desk))
                SwingUtilities.invokeLater(()->c.scrollRectToVisible(new Rectangle(0,0,c.getWidth(),c.getHeight())));
        });
        station.connect.addActionListener(e->connect());
        station.favorite.addActionListener(e->favorite());
        for(var field:new JTextField[]{station.call,station.target,station.id,station.suffix,station.host,station.secret})
            watch(field,this::clearLoginFailure);
        station.mode.addActionListener(e->clearLoginFailure());
        station.direct.addActionListener(e->clearLoginFailure());
        watch(station.target,this::preview);station.mode.addActionListener(e->SwingUtilities.invokeLater(this::preview));
        station.direct.addActionListener(e->preview());

        ptt.addHierarchyListener(e->{
            if((e.getChangeFlags()&(HierarchyEvent.PARENT_CHANGED|HierarchyEvent.SHOWING_CHANGED|
                    HierarchyEvent.DISPLAYABILITY_CHANGED))!=0&&!ptt.isShowing())cancelMouse();
        });
        ptt.addPropertyChangeListener("enabled",e->{if(!ptt.isEnabled())cancelMouse();});
        ptt.addMouseListener(new MouseAdapter(){
            public void mousePressed(MouseEvent e){
                if(!SwingUtilities.isLeftMouseButton(e)||!ptt.isShowing()||!ptt.isEnabled()||
                        !isActive()||session==null||desk.page!=0||!freshMouse(e.getWhen(),System.currentTimeMillis()))return;
                mouseBegan=e.getWhen();
                press(MOUSE,e.getWhen());
            }
            public void mouseReleased(MouseEvent e){if(SwingUtilities.isLeftMouseButton(e))mouseUp(e.getWhen());}
            public void mouseExited(MouseEvent e){mouseUp(e.getWhen());}
        });
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e->radioKey(e,isActive(),getFocusOwner()));
        addWindowFocusListener(new WindowAdapter(){public void windowLostFocus(WindowEvent e){
            releaseLocal();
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
    boolean freshMouse(long when,long now){
        return when>0&&when<=now&&now-when<=300&&
                (when>mouseRetired||Master.now()-mouseRetiredAt>300);
    }
    void cancelMouse(){
        mouseRetired=System.currentTimeMillis();
        mouseRetiredAt=Master.now();
        mouseBegan=0;
        if(session!=null)session.hold.cancel(MOUSE);
    }
    void mouseUp(long when){
        if(mouseBegan==0||when<mouseBegan)return;
        mouseBegan=0;
        release(MOUSE);
    }
    boolean keyHeld,spaceElsewhere,setupOpen;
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
            boolean radioFocus=desk.page==0&&(focus==desk.radio||focus==desk.face||focus==ptt);
            boolean recordFocus=audioTests.visibleTest()&&(focus==audioTests.record||focus==audioTests);
            if(spaceElsewhere||!active||(setupOpen&&!(recordFocus&&session==null&&(desk.settings.stage==2||desk.settings.stage==3)))||e.getModifiersEx()!=0||
                    MenuSelectionManager.defaultManager().getSelectedPath().length!=0||!radioFocus&&!recordFocus){
                spaceElsewhere=true;return false;
            }
            if(!currentLocalPress(e.getWhen())){
                spaceElsewhere=true;
                return true;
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
    void press(TalkHold.Input input){press(input,System.currentTimeMillis());}
    void press(TalkHold.Input input,long when){
        if(!ptt.isEnabled()||desk.page!=0||!currentLocalPress(when))return;
        var s=session;
        if(s==null){replayAudio.stop();desk.check.start();return;}
        long delay=System.currentTimeMillis()-when;
        if(delay<0||delay>300)return;
        long route=s.pressGeneration();
        // An offline or receive-only session has no live input clock.
        if(!s.acceptsPress(route)){replayAudio.stop();return;}
        long at=Accessory.elapsed()-delay;
        replayAudio.stop();
        if(s==session&&s.acceptsEdge(route,at))
            s.talk(input,()->session==s&&s.acceptsEdge(route,at));
    }
    void release(TalkHold.Input input){
        if(input==SPACE&&!audioTests.accessoryHeld)audioTests.release();
        if(desk!=null&&input==SPACE)desk.check.recording=false;
        if(session!=null)session.hold.release(input);
    }
    void releaseLocal(){cancelMouse();release(SPACE);}
    void release(){audioTests.release();if(desk!=null)desk.check.recording=false;if(session!=null)session.hold.stop();}
    int limit(){return (Integer)seconds.getSelectedItem();}
    void error(Throwable e){JOptionPane.showMessageDialog(this,Session.message(e),"Conduit",JOptionPane.WARNING_MESSAGE);}
    void preview(){
        if(desk!=null)desk.refresh();
        if(session!=null)return;
        try{target.setText(QuickTune.preview(station.destination()));}
        catch(Exception e){target.setText(station.current.label);}
    }
    // Keep only the attempted destination and presentation data, never a login or Session.
    record LoginFailure(RadioFace.Notice notice,QuickTune.Mode mode,int destination,boolean tune,String advice){
        String action(){return tune?"Direct Tune":mode.label.replace(" DMR","")+" settings";}
    }
    LoginFailure failedLogin;
    volatile long testTransitions;
    private volatile long testChangedAt;
    private long testChangedWall;
    void testPageChanged(){
        testChangedWall=System.currentTimeMillis();
        testChangedAt=Master.now();
        testTransitions++;
    }
    boolean currentLocalPress(long when){
        long now=System.currentTimeMillis();
        return when>0&&when<=now&&now-when<=300&&(testTransitions==0||
            when>testChangedWall||Master.now()-testChangedAt>300);
    }
    long buttonAge(long at){
        // Button timestamps include sleep. Compare age rather than mixing clock origins.
        long since=Master.now()-testChangedAt;
        long age=Accessory.elapsed()-at;
        return age>=0&&age<=300&&(testTransitions==0||age<since)?age:-1;
    }
    static String dmrTarget(int d){
        return Destination.homebrew(d)?"TG "+Destination.number(d):Destination.target(d);
    }
    void clearLoginFailure(){
        if(failedLogin!=null&&session==null)status("Ready to connect");
    }
    static LoginFailure dmrFailure(Session old,String reason){
        if(old==null||old.link==null||old.manual||
           old.mode!=QuickTune.Mode.BRANDMEISTER&&old.mode.network==null)return null;
        var link=old.link;
        if(old.wasOnline&&old.switching!=0&&old.switchFrom!=0&&!Destination.reconnect(old.switchFrom,old.switching)){
            String title=Destination.network(old.switching).label+" · "+dmrTarget(old.switching);
            return new LoginFailure(new RadioFace.Notice(title,"Switch failed · Details  ›"),old.mode,old.switching,true,
                "Last confirmed destination was "+dmrTarget(old.switchFrom)+". Review the requested destination before reconnecting.");
        }
        if(old.wasOnline||old.retryAttempt!=0)return null;
        String network=Destination.network(link.tg).label;
        String target=link.parrot?"Private Parrot 9990":Destination.homebrew(link.tg)?"TG "+Destination.number(link.tg):link.target();
        boolean join=reason.equals("Group subscription timed out")||reason.startsWith("Talkgroup request declined")||
            reason.equals("Subscription mismatch");
        String detail,advice;
        if(join){
            detail=reason.contains("timed out")?"Join timed out":reason.contains("declined")?"Request declined":"Destination mismatch";
            advice=link.parrot?"Check the private Parrot setup.":"Check the destination number in Direct Tune or try another destination.";
        }else if(reason.startsWith(network+" declined login")){
            detail="Login declined";
            advice="Check your DMR ID, two-digit suffix and network key.";
        }else if(reason.startsWith("Master busy")){
            detail="Master busy";advice="Wait a moment before trying again.";
        }else if(reason.equals("Authentication timed out")||reason.equals(network+" login timed out")||
                 reason.startsWith(network+" login reply expired")||reason.startsWith("Login reply expired")){
            detail="Login timed out";advice="Check your internet connection and retry before changing a saved key.";
        }else if(reason.startsWith("No terminal response on UDP ")||reason.equals(network+" did not answer")||
                 reason.equals("Master hostname not found")||reason.equals("Could not reach terminal server")||
                 reason.startsWith("Could not reach "+network+" •")){
            detail="No reply";advice="Check your internet connection and the master address for "+network+".";
        }else if(reason.startsWith("Terminal session closed")){
            detail="Session closed";advice="The master closed the session. Try connecting again.";
        }else return null;
        return new LoginFailure(new RadioFace.Notice(network+" · "+target,detail+" · Details  ›"),
            old.mode,link.tg,join&&!link.parrot,advice);
    }
    void status(String s){status(s,null);}
    private void status(String s,LoginFailure failure){
        if(session!=null&&recovery==null&&session.signingOut())s=EchoLink.Stage.ENDING.label;
        failedLogin=failure;
        if(s.equals("Disconnected"))s="Ready to connect";
        boolean tx=s.equals("Transmitting");
        state.setForeground(tx?new Color(0xFF947A):MINT);
        state.setText(s.length()>58?s.substring(0,55)+"…":s);state.setToolTipText(s);
        if(desk!=null){
            String shortText=s.length()>17?s.substring(0,16)+"…":s;
            if(failure!=null)shortText=failure.tune()?"Tune failed":"Login failed";
            desk.feedback.setText(shortText);desk.feedback.setToolTipText(s);desk.refresh();
        }
    }
    final ArrayDeque<String> history=new ArrayDeque<>();
    String lastFailure="None";
    javax.swing.Timer recovery;
    TrayIcon tray;
    private boolean trayDestination;
    // Derive this from audio ownership. Home text can contain caller details
    // and may still say Receiving while a skipped stream finishes.
    String trayState(Session s,boolean destination,MacPath.State path){
        if(s!=null&&recovery==null&&s.signingOut())return EchoLink.Stage.ENDING.label;
        if(s!=null&&s.transmitting)return "MIC".equals(s.meterSource())?"Opening microphone":"Transmitting";
        if(desk.check.recording||audioTests.capturing)return "Recording test";
        if(replayAudio.testing())return "Testing speakers";
        if(replayAudio.active()&&(s==null||s.speaker.isEmpty()))return "Replaying";
        if(recovery!=null)return s!=null&&s.path.state==MacPath.State.MISSING?"Waiting for network":"Reconnecting";
        if(s==null)return "Offline";
        if(s.switching!=0)return "Tuning";
        if(!s.online||s.link==null)return "Connecting";
        if(s.playback.missing)return "Speaker unavailable";
        if(desk.muted)return "Muted";
        if(!s.speaker.isEmpty()){
            if(s.stream<=s.skippedThrough)return "Listening";
            return s.silent?"Silent receive":"Receiving";
        }
        if(destination&&s.link.awaitingEcho())return "Waiting for echo";
        if(path==MacPath.State.READY&&s.link.parrot&&destination&&!s.listen&&!s.silent&&!s.link.listenOnly)return "Parrot ready";
        return s.silent?"Silent monitoring":"Listening";
    }
    String trayText(boolean destination){
        var s=session;
        // A route check blocks PTT while buffered speech can still play.
        var path=s==null?MacPath.State.READY:s.path.state;
        String text="Conduit · "+trayState(s,destination,path);
        if(s!=null&&s.online&&s.link!=null&&s.switching==0&&recovery==null){
            if(path==MacPath.State.MISSING)text+=" · Network unavailable";
            if(path==MacPath.State.WAITING)text+=" · Checking connection";
        }
        if(destination&&s!=null&&s.link!=null)text+=" · "+s.mode.label+" · "+s.link.target();
        return text;
    }
    void refreshTray(){
        if(tray==null)return;
        String text=trayText(trayDestination);
        if(text.equals(tray.getToolTip()))return;
        tray.setToolTip(text);
        tray.getPopupMenu().getItem(0).setLabel(text);
    }
    private void removeTray(){
        if(tray==null)return;
        SystemTray.getSystemTray().remove(tray);
        tray=null;
    }
    void syncTray(){
        if(!isDisplayable()||(getExtendedState()&ICONIFIED)==0||!prefs.getBoolean("notify",false)||!SystemTray.isSupported()){
            removeTray();return;
        }
        trayDestination=prefs.getBoolean("notifyDestination",false);
        if(tray!=null){refreshTray();return;}
        try{
            var menu=new PopupMenu();
            String text=trayText(trayDestination);
            var status=new MenuItem(text);
            status.setEnabled(false);
            menu.add(status);
            menu.addSeparator();
            var show=new MenuItem("Show Conduit");
            menu.add(show);
            var icon=new TrayIcon(getIconImage(),text,menu);
            icon.setImageAutoSize(true);
            show.addActionListener(e->{
                if(tray!=icon)return;
                setExtendedState(getExtendedState()&~ICONIFIED);
                toFront();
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
    void history(){
        String route=session==null?"Offline":session.mode.label+" · "+session.link.target();
        if(session!=null&&session.link.el!=null)route+=session.link.el.proxy?" · Proxy":" · Direct";
        var text=new JTextArea("Route    "+route+"\nOutput    "+outputs.getSelectedItem()+"\nLast failure    "+lastFailure+"\nRecovery    "+(recovery==null?"Idle":"Waiting to reconnect")+"\n\n"+String.join("\n",history),14,48);
        text.setFont(text.getFont().deriveFont(text.getFont().getSize2D()*desk.settings.factor()));
        text.setLineWrap(true);text.setWrapStyleWord(true);text.setEditable(false);text.setCaretPosition(0);
        var issue=session==null?failedLogin:null;
        if(issue==null){
            JOptionPane.showMessageDialog(this,new JScrollPane(text),"Connection history",JOptionPane.PLAIN_MESSAGE);
            return;
        }
        var options=new Object[]{issue.action(),"Close"};
        if(JOptionPane.showOptionDialog(this,new Object[]{issue.notice().title(),issue.advice(),new JScrollPane(text)},
                "Connection history",JOptionPane.DEFAULT_OPTION,JOptionPane.PLAIN_MESSAGE,null,options,options[1])==0)
            reviewLogin(issue);
    }
    void reviewLogin(LoginFailure issue){
        if(issue==null||issue!=failedLogin||session!=null||!canTune())return;
        if(issue.tune())desk.direct(issue);
        else{
            desk.settings.station(issue.mode());
            desk.showPage(3);
        }
    }
    boolean stillSelected(Session old){
        try{return station.current==old.mode&&station.destination()==old.switchFrom;}
        catch(IllegalArgumentException invalid){return false;}
    }
    void finished(String reason){
        replayAudio.stop();
        desk.face.grids.reset();desk.face.connection=null;desk.face.call=desk.face.grid="";desk.face.until=0;
        var old=session;
        if(old!=null&&old.replacement!=null){
            var next=old.replacement;old.replacement=null;
            selectDestination(old.switching,next.mode);station.save();station.lock(true);
            session=next;detail.setText(next.link.call+" · "+next.link.target());
            event("Changing destination",false);status("Connecting…");next.start();return;
        }
        var failure=dmrFailure(old,reason);
        if(old!=null&&!old.manual&&!"Disconnected".equals(reason)){
            lastFailure=failure==null?reason:failure.notice().title()+" · "+reason;event(lastFailure,false);event("Connection interrupted",true);
            int attempt=old.nextRetry(Master.now());
            boolean rollback=old.switching!=0&&failure!=null&&old.wasOnline&&stillSelected(old);
            if((old.switching==0||rollback)&&attempt>0&&RouteChange.retryable(reason)){
                if(rollback){
                    old.returning=new RadioFace.Notice(dmrTarget(old.switching)+" unconfirmed","Returning to "+dmrTarget(old.switchFrom));
                    old.switching=0;
                    event(old.returning.detail(),false);
                }
                String binding=station.binding(),target=station.target.getText();
                boolean direct=station.direct.isSelected();
                int delay=3*attempt;
                old.hold.stop();station.connect.setEnabled(true);
                recovery=new javax.swing.Timer(delay*1000,e->{
                    if(e.getSource()!=recovery||session!=old||old.manual)return;
                    recovery=null;
                    if(!binding.equals(station.binding())||!target.equals(station.target.getText())||
                            direct!=station.direct.isSelected()||station.listen.isSelected()!=old.listen){
                        old.manual=true;finished("Station changed · Connect again");return;
                    }
                    try{
                        var next=new Session(this,old.listen);
                        next.link=station.create(next);
                        next.prepareRetry(old,attempt);
                        session=next;event("Retrying",false);status("Reconnecting…");next.start();
                    }catch(Exception|LinkageError ex){old.manual=true;finished(Session.message(ex));}
                });recovery.setRepeats(false);recovery.start();
                status("Link lost · retrying in "+delay+" s");return;
            }
        }else if(old!=null)event("Disconnected",true);
        session=null;station.lock(false);radio.companion.setEnabled(true);station.listen.setEnabled(!radio.companion.isSelected());station.connect.setEnabled(true);
        inputs.setEnabled(true);outputs.setEnabled(true);
        ptt.setEnabled(false);
        detail.setText("Offline   /   "+station.hosts.entries.size()+" M17 reflectors available");
        preview();status(failure==null?reason:lastFailure,failure);
        if(audioTests.visibleTest())audioTests.enter();
    }
    void connect(){
        if(setupOpen&&session==null){status("Finish or exit setup before connecting");return;}
        if(session!=null){replayAudio.stop();release();session.cancelSwitch();session.manual=true;if(recovery!=null){recovery.stop();recovery=null;finished("Disconnected");return;}station.connect.setEnabled(false);session.stop();status("Disconnecting…");return;}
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
                s.switchFrom=from;s.switching=d;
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
    record Devices(Set<String> microphones,Set<String> speakers){
        static Devices scan(){
            var in=new LinkedHashSet<String>();
            var out=new LinkedHashSet<String>();
            for(var info:AudioSystem.getMixerInfo()){
                try{
                    var mixer=AudioSystem.getMixer(info);
                    if(mixer.isLineSupported(AudioRoute.spec(true)))in.add(info.getName());
                    if(mixer.isLineSupported(AudioRoute.spec(false)))out.add(info.getName());
                }catch(IllegalArgumentException changed){ /* Bluetooth device disappeared. */ }
            }
            return new Devices(in,out);
        }
    }
    // A native mixer query can outlive cancellation. Allow one replacement but never queue scans.
    static final java.util.concurrent.ThreadPoolExecutor discovery=new java.util.concurrent.ThreadPoolExecutor(
        0,2,15,java.util.concurrent.TimeUnit.SECONDS,new java.util.concurrent.SynchronousQueue<>(),
        Thread.ofPlatform().daemon().name("audio-discovery-",0).factory());
    final JButton refreshAudio=new JButton("Refresh audio devices");
    Devices detected;
    java.util.concurrent.FutureTask<Devices> scan;
    void refreshDevices(java.util.function.Supplier<Devices> query,int limit){
        if(scan!=null)return;
        refreshAudio.setEnabled(false);
        refreshAudio.setText("Checking audio devices…");
        long end=System.nanoTime()+limit*1_000_000L;
        var timeout=new javax.swing.Timer(limit,null);
        timeout.setRepeats(false);
        scan=new java.util.concurrent.FutureTask<>(query::get){
            protected void done(){SwingUtilities.invokeLater(this::publish);}
            private void publish(){
                timeout.stop();
                if(scan!=this)return;
                scan=null;
                refreshAudio.setEnabled(true);
                refreshAudio.setText("Retry audio devices");
                detected=null;
                try{
                    if(!isCancelled()&&System.nanoTime()-end<0){
                        detected=get();
                        choices(inputs,detected.microphones(),(String)inputs.getSelectedItem());
                        choices(outputs,detected.speakers(),(String)outputs.getSelectedItem());
                        refreshAudio.setText("Refresh audio devices");
                    }
                }catch(java.util.concurrent.ExecutionException failed){ /* Keep previous choices for retry. */ }
                catch(InterruptedException e){Thread.currentThread().interrupt();}
                scanFailed=detected==null;
                describeDevice(inputs,true);
                describeDevice(outputs,false);
                refreshAudio.setToolTipText(scanFailed?"Couldn’t check devices · Retry the device scan":null);
                accessory.audioCheck();
            }
        };
        var pending=scan;
        timeout.addActionListener(e->pending.cancel(true));
        timeout.start();
        try{discovery.execute(pending);}
        catch(java.util.concurrent.RejectedExecutionException busy){pending.cancel(false);}
    }
    @Override public void dispose(){
        removeTray();
        if(hotkey!=null)hotkey.close();
        replayAudio.stop();
        if(desk!=null)desk.stopTimers();
        var pending=scan;
        scan=null;
        if(pending!=null)pending.cancel(true);
        super.dispose();
    }
    void choices(JComboBox<String> box,Set<String> detected,String saved){
        var names=new LinkedHashSet<String>();
        names.add("Mac default");
        names.addAll(detected);
        names.add(saved);
        var model=new DefaultComboBoxModel<>(names.toArray(String[]::new));
        model.setSelectedItem(saved);
        box.setModel(model);
    }
    private boolean scanFailed;
    private String deviceLabel(String name,boolean input){
        if(name==null||name.equals("Mac default"))return name;
        if(scanFailed)return "Couldn’t check devices · "+name;
        if(detected!=null&&!(input?detected.microphones():detected.speakers()).contains(name))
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
        String saved=prefs.get(key,"Mac default");
        choices(box,Set.of(),saved);
        box.addActionListener(e->{
            String name=(String)box.getSelectedItem();
            String selected=box.getSelectedIndex()==0?null:name;
            if(input)mic=selected;else{
                if(!Objects.equals(speaker,selected))replayAudio.stop();
                speaker=selected;loadTone();loadPlaybackGain();
            }
            describeDevice(box,input);prefs.put(key,name);
        });
        box.setSelectedItem(saved);
    }
    TargetDataLine input()throws LineUnavailableException{return AudioRoute.line(mic,TargetDataLine.class);}
    // Retired sessions can still be inside a native close after reconnect.
    final java.util.concurrent.Semaphore speakerSlots=new java.util.concurrent.Semaphore(4);
    LiveOutput.Factory radioOutput=this::output;
    java.util.function.Predicate<String> speakerPresent=name->{
        for(var info:AudioSystem.getMixerInfo()){
            if(name.equals(info.getName())&&AudioSystem.getMixer(info).isLineSupported(AudioRoute.spec(false)))return true;
        }
        return false;
    };
    SourceDataLine output()throws LineUnavailableException{return AudioRoute.line(speaker,SourceDataLine.class);}
    String cueKey(){return "tone-"+UUID.nameUUIDFromBytes(Objects.toString(speaker,"Mac default").getBytes(java.nio.charset.StandardCharsets.UTF_8));}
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
        inputs.setPrototypeDisplayValue("Mac microphone");outputs.setPrototypeDisplayValue("Mac playback");
        device(inputs,true);device(outputs,false);
        refreshDevices(Devices::scan,3000);
        var routes=new JPanel(new BorderLayout(10,0));
        var labels=new JPanel(new GridLayout(2,1,0,6));
        var selectors=new JPanel(new GridLayout(2,1,0,6));
        var microphone=new JLabel("Microphone");microphone.setLabelFor(inputs);
        var playback=new JLabel("Playback");playback.setLabelFor(outputs);
        labels.add(microphone);labels.add(playback);
        selectors.add(inputs);selectors.add(outputs);
        routes.add(labels,BorderLayout.WEST);routes.add(selectors,BorderLayout.CENTER);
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
        grid.add(button("Transmit EQ and mic test",()->desk.settings.setSelectedComponent(audioTests)));
        refreshAudio.addActionListener(e->{
            if(session!=null){error(new IllegalStateException("Disconnect before changing audio devices"));return;}
            refreshDevices(Devices::scan,3000);
        });
        grid.add(refreshAudio);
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
                MacLifecycle.install(app);app.setVisible(true);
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
                        java.nio.channels.spi.SelectorProvider.provider().getClass().getSimpleName()+" · sleep clock "+Session.sleepMillis()+" ms");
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
