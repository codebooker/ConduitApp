package local.relay.voice;

import java.awt.*;
import java.awt.event.*;
import java.time.*;import java.util.ArrayList;
import java.time.format.DateTimeFormatter;
import javax.swing.*;
import static local.relay.voice.Conduit.*;
import static local.relay.voice.Skin.*;

final class Desk extends JPanel {
    final Conduit ui;
    final RadioFace face;
    final World homeGlobe;
    final RecentPane recentPane;
    final JButton log=Skin.action("Log contact",this::logContact);
    final JButton stats=link("Stats  ›",this::statistics);
    final CardLayout cards=new CardLayout();
    final JPanel pages=clear(cards);
    final JButton[] nav=new JButton[4];
    final javax.swing.Timer meterTimer,clockTimer;
    void stopTimers(){meterTimer.stop();clockTimer.stop();}
    final JButton badge=link("OFFLINE",this::history);
    void history(){
        if(ui.session!=null&&ui.session.transmitting)ui.endPtt();
        else ui.history();
    }
    final JLabel mode=label("",16,MINT);
    static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("HH:mm:ss",java.util.Locale.ROOT);
    final JLabel[] clocks={label("",16,WHITE),label("",16,WHITE)};
    final JLabel[] zones={label("",13,MINT),label("",13,MINT)};
    void updateClocks(Instant instant,ZoneId local,boolean localFirst){
        int localRow=localFirst?0:1;
        clocks[localRow].setText(TIME.format(instant.atZone(local)));
        clocks[1-localRow].setText(TIME.format(instant.atOffset(ZoneOffset.UTC)));
        zones[localRow].setText("Local");
        zones[1-localRow].setText("UTC");
    }
    final JLabel ident=label("",15,MUTED),last=label("",15,WHITE),meterText=label("—",14,MUTED);
    final JButton[] steps=new JButton[2];
    JButton star;
    final JButton destination=link("",this::presets);
    final JButton connect=Skin.action("Connect",this::join);
    final CardLayout mainAction=new CardLayout();
    final JPanel primary=clear(mainAction);
    final JButton listenSettings=link("Listen only  ·  Push to talk settings  ›",this::openPtt);
    void openPtt(){settings.select("Push to talk");showPage(3);}
    final JButton network=Skin.action("",this::audioOrDisconnect);
    void audioOrDisconnect(){
        if(ui.session!=null)join();
        else {settings.select("Sound");showPage(3);}
    }
    final JButton mute=Skin.action("Mute voice",this::mute),replay=Skin.action("Replay",this::replay);
    final JLabel feedback=label("",13,MINT);
    final JLabel source=label("RX",14,MINT);
    final JLabel hint=label("",14,MUTED);
    final JTabbedPane favorites=new JTabbedPane();
    SettingsIndex settings;
    final StationSplit split;
    final JPanel radio=clear(new BorderLayout(0,14));
    final JPanel reading=clear(new BorderLayout(0,4));
    final RadioSignal local=new RadioSignal();
    final LocalCheck check;
    Runnable update;
    int page;
    volatile boolean muted;
    Desk(Conduit ui)throws Exception{
        super(new BorderLayout(22,18));this.ui=ui;check=new LocalCheck(this);
        setBackground(NAVY);setBorder(BorderFactory.createEmptyBorder(18,22,22,22));
        var bar=clear(new BorderLayout(22,0));bar.add(logo(),BorderLayout.WEST);
        var tools=clear(new FlowLayout(FlowLayout.RIGHT,10,2));
        badge.setToolTipText("Connection history");badge.setFont(new Font("Helvetica Neue",Font.BOLD,13));badge.setHorizontalAlignment(SwingConstants.CENTER);badge.setBorder(BorderFactory.createEmptyBorder(7,14,7,14));
        badge.setContentAreaFilled(true);
        var tune=link("Direct Tune",this::direct);tune.setIcon(glyph(4));tune.setIconTextGap(9);
        tools.add(ident);tools.add(badge);tools.add(tune);tools.add(link("Help",()->{settings.select("Help");showPage(3);}));
        bar.add(tools,BorderLayout.EAST);add(bar,BorderLayout.NORTH);
        var rail=card(10,false);rail.setPreferredSize(new Dimension(182,100));
        var items=clear(new GridLayout(0,1,0,6));
        String[] titles={"Home","Favorites","Logbook","Settings"};
        for(int i=0;i<4;i++){
            int n=i;var b=nav[i]=Skin.action(titles[i],()->{if(n==3)settings.select("Settings");showPage(n);});
            b.setHorizontalAlignment(SwingConstants.LEFT);b.setIcon(glyph(i));b.setIconTextGap(13);
            b.setPreferredSize(new Dimension(150,54));b.setBorderPainted(false);items.add(b);
        }
        rail.add(items,BorderLayout.NORTH);
        feedback.setHorizontalAlignment(SwingConstants.CENTER);
        rail.add(feedback);
        var footer=clear(new GridLayout(0,1,0,4));footer.setBorder(BorderFactory.createEmptyBorder(0,12,12,0));
        var stationTime=label("Station time",13,MUTED);
        footer.add(stationTime);
        for(int i=0;i<2;i++){
            var line=clear(new BorderLayout(8,0));
            line.add(clocks[i],BorderLayout.WEST);line.add(zones[i]);footer.add(line);
        }
        rail.add(footer,BorderLayout.SOUTH);
        add(rail,BorderLayout.WEST);add(pages);
        var hero=card(18,true);
        var head=clear(new BorderLayout());mode.setHorizontalAlignment(SwingConstants.CENTER);
        mode.addMouseListener(new java.awt.event.MouseAdapter(){
            public void mouseClicked(java.awt.event.MouseEvent e){
                if(mode.getToolTipText()!=null&&SwingUtilities.isLeftMouseButton(e))ui.p25Filter.doClick(0);
            }
        });
        mode.setFont(new Font("Helvetica Neue",Font.BOLD,19));head.add(mode);
        star=link("",ui::favorite);star.setIcon(glyph(1));star.setToolTipText("Save favorite");head.add(star,BorderLayout.EAST);head.add(Box.createHorizontalStrut(star.getPreferredSize().width),BorderLayout.WEST);
        hero.add(head,BorderLayout.NORTH);
        var dial=clear(new BorderLayout(6,10));
        var arrows=clear(new BorderLayout(8,0){
            public void layoutContainer(Container parent){
                super.layoutContainer(parent);
                fitDestination();
            }
        });
        for(int dir:new int[]{-1,1}){
            var b=Skin.action(dir<0?"‹":"›",()->step(dir));
            b.setBackground(new Color(0x0c202e));b.setFont(new Font("Helvetica Neue",Font.BOLD,29));b.setMargin(new Insets(0,0,3,0));b.setPreferredSize(new Dimension(48,54));
            steps[dir<0?0:1]=b;b.setToolTipText(dir<0?"Previous favorite":"Next favorite");arrows.add(b,dir<0?BorderLayout.WEST:BorderLayout.EAST);
        }
        destination.setFont(new Font("Helvetica Neue",Font.BOLD,34));destination.setForeground(WHITE);
        destination.setHorizontalTextPosition(SwingConstants.LEFT);destination.setIconTextGap(10);
        destination.setIcon(new Icon(){
            public int getIconWidth(){return 14;}public int getIconHeight(){return 10;}
            public void paintIcon(Component c,Graphics g,int x,int y){g.setColor(MINT);g.fillPolygon(new int[]{x,x+12,x+6},new int[]{y+1,y+1,y+8},3);}
        });
        destination.setMargin(new Insets(0,0,0,0));arrows.add(destination);
        dial.add(arrows,BorderLayout.NORTH);
        face=new RadioFace(ui);
        face.setBorder(BorderFactory.createMatteBorder(1,0,0,0,new Color(0x33505f)));
        dial.add(face);hero.add(dial);
        // Font changes can occur after the Home screen has been laid out.
        source.addPropertyChangeListener("font",e->sizeMeterLabel());
        sizeMeterLabel();
        source.setHorizontalAlignment(SwingConstants.CENTER);
        var levels=clear(new BorderLayout(11,4));levels.add(source,BorderLayout.WEST);
        var bars=new JComponent(){
            protected void paintComponent(Graphics raw){
                Graphics2D g=(Graphics2D)raw.create();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
                float step=getWidth()/24f;
                for(int i=0;i<24;i++){
                    g.setColor(i>=Desk.this.ui.meter.getValue()?new Color(0x345263):i>21?new Color(0xff7979):i>=18?new Color(0xffc16b):MINT);
                    g.fillRoundRect(Math.round(i*step),getHeight()/2-8,Math.max(2,Math.round(step*.84f)),16,1,1);
                }
                g.dispose();
            }
        };
        levels.add(bars);meterText.setPreferredSize(new Dimension(104,24));meterText.setHorizontalAlignment(SwingConstants.RIGHT);
        levels.add(meterText,BorderLayout.EAST);reading.add(levels);stats.setMargin(new Insets(2,1,2,1));
        reading.add(stats,BorderLayout.SOUTH);hero.add(reading,BorderLayout.SOUTH);
        radio.add(hero);
        var dock=clear(new BorderLayout(0,10));
        var audio=clear(new BorderLayout(14,0));
        var volume=new JSlider(0,100,ui.volume);volume.setOpaque(false);
        volume.addChangeListener(e->{ui.volume=volume.getValue();ui.prefs.putInt("volume",ui.volume);});
        volume.setPreferredSize(new Dimension(96,34));volume.setToolTipText("Voice volume");
        audio.add(log);audio.add(volume,BorderLayout.EAST);
        var permission=clear(new BorderLayout());
        face.addMouseListener(new MouseAdapter(){
            public void mousePressed(MouseEvent e){if(SwingUtilities.isLeftMouseButton(e))radio.requestFocusInWindow();}
        });
        radio.setFocusable(true);
        radio.getAccessibleContext().setAccessibleName("Radio panel");
        hint.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        hint.setToolTipText("Click to focus the radio for Space. This click never starts PTT.");
        hint.addMouseListener(new MouseAdapter(){
            public void mousePressed(MouseEvent e){if(SwingUtilities.isLeftMouseButton(e))radio.requestFocusInWindow();}
        });
        permission.add(hint);
        var upper=clear(new BorderLayout(0,5));upper.add(audio);upper.add(permission,BorderLayout.SOUTH);
        upper.setPreferredSize(new Dimension(100,74));dock.add(upper,BorderLayout.NORTH);
        ui.ptt.setPreferredSize(new Dimension(100,72));ui.ptt.setFont(new Font("Helvetica Neue",Font.BOLD,20));ui.ptt.setIcon(glyph(5));ui.ptt.setIconTextGap(12);
        connect.setFont(ui.ptt.getFont());connect.setBackground(MINT);connect.setForeground(NAVY);
        connect.setPreferredSize(new Dimension(100,72));connect.setMargin(new Insets(4,8,4,8));
        primary.add(link("Push to talk settings  ›",()->{settings.select("Push to talk");showPage(3);}),"hidden");
        primary.add(listenSettings,"listen");
        primary.add(connect,"offline");primary.add(ui.ptt,"ptt");dock.add(primary);
        var actions=clear(new GridLayout(1,3,9,0));actions.add(replay);actions.add(mute);actions.add(network);
        actions.setPreferredSize(new Dimension(100,55));
        for(var c:actions.getComponents())((JButton)c).setMargin(new Insets(4,5,4,5));
        dock.add(actions,BorderLayout.SOUTH);radio.add(dock,BorderLayout.SOUTH);

        var world=card(16,false);var heading=clear(new BorderLayout());
        var title=label("Globe",18,WHITE);title.setToolTipText("Logged contacts");title.setIcon(glyph(6));title.setIconTextGap(9);
        homeGlobe=new World(ui.contacts);
        var globeTools=clear(new FlowLayout(FlowLayout.RIGHT,2,0));
        var openGlobe=link("Open",()->{showPage(2);ui.tabs.setSelectedComponent(ui.contacts.globe);});
        openGlobe.setMargin(new Insets(4,5,4,5));
        globeTools.add(homeGlobe.layersButton());globeTools.add(openGlobe);
        heading.add(title);heading.add(globeTools,BorderLayout.EAST);world.add(heading,BorderLayout.NORTH);
        watch(ui.contacts.globe.home,()->homeGlobe.home.setText(ui.contacts.globe.home.getText()));
        homeGlobe.map.setOpaque(false);homeGlobe.map.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        world.add(homeGlobe.map);
        var count=homeGlobe.idle;count.setHorizontalAlignment(SwingConstants.CENTER);
        var globeFooter=clear(new BorderLayout());globeFooter.add(count);globeFooter.add(homeGlobe.receiving,BorderLayout.SOUTH);
        world.add(globeFooter,BorderLayout.SOUTH);

        var recent=card(16,false);
        var right=recentPane=new RecentPane(this,world,recent);
        split=new StationSplit(JSplitPane.HORIZONTAL_SPLIT,radio,right,ui.prefs);
        split.setBorder(null);split.setBackground(NAVY);split.setDividerSize(20);split.setResizeWeight(.59);
        radio.setMinimumSize(new Dimension(414,400));right.setMinimumSize(new Dimension(300,400));
        pages.add(split,"0");
        favorites.addTab("Favorites",ui.favorites());favorites.addTab("Directory",new Reflectors(ui));
        pages.add(favorites,"1");
        var recordings=new JPanel(new BorderLayout());var calls=new JPanel(new BorderLayout());
        ui.tabs.addTab("Contacts",ui.contacts);ui.tabs.addTab("Recordings",recordings);ui.tabs.addTab("Call history",calls);ui.tabs.addTab("Globe",ui.contacts.globe);
        ui.tabs.addChangeListener(e->{
            var chosen=ui.tabs.getSelectedComponent();
            if(chosen==recordings||chosen==calls){
                ui.journal.recordingsOnly=chosen==recordings;ui.journal.filter();
                ((JPanel)chosen).add(ui.journal);chosen.revalidate();chosen.repaint();
            }
        });
        var logPage=clear(new BorderLayout(0,6));var logHead=clear(new BorderLayout());
        var logTools=clear(new FlowLayout(FlowLayout.RIGHT,6,0));var options=link("Log options",this::logOptions);options.setForeground(WHITE);
        logTools.add(options);logTools.add(link("Globe",()->ui.tabs.setSelectedComponent(ui.contacts.globe)));
        logHead.add(logTools,BorderLayout.EAST);logHead.add(label("Logbook",19,WHITE));logPage.add(logHead,BorderLayout.NORTH);logPage.add(ui.tabs);
        pages.add(logPage,"2");
        var config=card(18,false);
        var form=clear(new BorderLayout(36,0));form.add(ui.station);
        var note=clear(new BorderLayout(0,12));note.setPreferredSize(new Dimension(240,300));
        note.add(label("Station setup",20,WHITE),BorderLayout.NORTH);
        var guide=new JTextArea();
        Runnable explain=()->{
            String login=ui.station.current==QuickTune.Mode.BRANDMEISTER
                ?"Choose a nearby master or Custom hostname. Use your seven-digit DMR ID and Hotspot Security password from BrandMeister SelfCare. Your website password is separate."
                :"Enter the destination for your network. Save login stores credentials in Keychain.";
            guide.setText(login+"\n\nStart in Listen only. You can enable your microphone later under Push to talk.");
            guide.setCaretPosition(0);
        };
        ui.station.mode.addActionListener(e->SwingUtilities.invokeLater(explain));explain.run();
        guide.setEditable(false);guide.setLineWrap(true);guide.setWrapStyleWord(true);guide.setForeground(MUTED);guide.setOpaque(false);
        var guideScroll=new JScrollPane(guide,JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        guideScroll.setBorder(null);guideScroll.getViewport().setOpaque(false);guideScroll.setOpaque(false);
        note.add(guideScroll);note.add(button("Device sync",()->DeviceSync.open(ui)),BorderLayout.SOUTH);form.add(note,BorderLayout.EAST);config.add(form);

        settings=new SettingsIndex(this,config);pages.add(settings,"3");
        ui.station.listen.addItemListener(e->refresh());
        watch(ui.station.call,this::refresh);
        meterTimer=new javax.swing.Timer(80,e->{
            var s=ui.session;
            refreshChannel();
            trackSpeaker(System.nanoTime());
            String mode=check.recording?"MIC":s==null?"RX":s.meterSource();
            if(s!=null&&s.transmitting){
                long elapsed=Math.max(0,(System.nanoTime()-s.began)/1000000000L);
                if("TX".equals(mode))timer(hint,elapsed,s.stopAt,ui.flashTimer);
                else {hint.setText("Opening microphone");hint.setForeground(MUTED);}
            }else hint.setForeground(MUTED);
            long now=System.nanoTime();
            int value=s==null||check.recording?local.level(now):"RX".equals(mode)?s.signal.level(now):s.micLevel(now);
            ui.meter.setValue(Math.min(24,Math.max(0,(RadioSignal.db(value)+49)/2)));
            source.setText(mode);meterText.setText(RadioSignal.display(value));bars.repaint();
        });
        meterTimer.start();
        update=()->{
            ui.contacts.globe.showWeather();
            var temp=ui.contacts.globe.temperature();
            stationTime.setText(temp.isEmpty()?"Station time":"Station · "+temp);
            updateClocks(Instant.now(),ZoneId.systemDefault(),ui.prefs.getBoolean("localTime",false));
            String operator=Contacts.upper(ui.station.call);
            long n=ui.contacts.list.stream().filter(o->operator.equals(o.optString("mine"))).count();
            var locations=homeGlobe.stations();long mapped=locations.values().stream().filter(Bearing::valid).count();
            if(face.receiving()&&face.needsLocation()&&locations.containsKey(face.call)
                &&!homeGlobe.cities.containsKey(face.call)&&!locations.get(face.call).equals(face.grid))face.caller(face.call);
            trackSpeaker(System.nanoTime());
            if(face.receiving()&&face.globeEnabled()&&homeGlobe.map.speaker==null){
                if(!Contact.valid(face.call))count.setText("Waiting for a call sign");
                else count.setText(face.call+(face.grids.enabled()?"  ·  No grid yet":"  ·  Grid lookup off"));
            }else count.setText(mapped+" of "+locations.size()+" mapped  ·  "+n+" QSOs");
            face.repaint();
            recentPane.refresh();
            var s=ui.session;
            stats.setText(s==null?"Audio stats  ›":loss(s)+"   ·   Stats  ›");
            updateLog();updateReplay();
        };

        update.run();
        clockTimer=new javax.swing.Timer(1000,e->{update.run();ui.refreshTray();});
        clockTimer.start();
        showPage(0);
    }
    void recentStations(){
        var entries=new ArrayList<Journal.Entry>();var seen=new java.util.HashSet<String>();
        var model=new DefaultListModel<String>();
        for(var e:ui.journal.rows){
            String c=ui.radio.resolve(e);
            if(!seen.add(c+" "+e.lookup()))continue;
            entries.add(e);model.addElement(ui.radio.display(e)+"  ·  "+e.target()+"  ·  "+e.time());
        }
        if(entries.isEmpty()){JOptionPane.showMessageDialog(ui,"No calls received yet.");return;}
        var list=new JList<>(model);list.setSelectedIndex(0);list.setFixedCellHeight(34);
        if(JOptionPane.showOptionDialog(ui,new JScrollPane(list),"Recent stations",0,JOptionPane.PLAIN_MESSAGE,null,new String[]{"Caller options","Back to radio"},"Caller options")==0&&list.getSelectedIndex()>=0)
            ui.radio.callerMenu(entries.get(list.getSelectedIndex()));
    }
    void trackSpeaker(long now){
        var s=ui.session;
        Earth.Speaker live=null;
        if(face.receiving()&&face.globeEnabled()
            &&Contact.valid(face.call)&&face.call.equals(ui.radio.resolve(s.latest))){
            if(Bearing.valid(face.grid))live=new Earth.Speaker(face.call,face.grid,face.approximate);
            else{
                String mine=face.grids.operator();
                String city=face.grids.place(face.call,"",s.latest);
                if(city.isEmpty())city=GridLookup.savedCity(ui,mine,face.call);
                String projection=CityIndex.projection(city);
                if(!projection.isEmpty()){
                    live=new Earth.Speaker(face.call,projection,true,city);
                    if(!live.equals(homeGlobe.map.speaker)&&ui.contacts.list.stream().anyMatch(row->
                        mine.equals(row.optString("mine"))&&face.call.equals(row.optString("peer"))))
                        face.grids.rememberCity(mine,face.call,city);
                }
            }
        }
        if(!java.util.Objects.equals(live,homeGlobe.map.speaker))face.repaint();
        homeGlobe.map.follow(live,now);ui.contacts.globe.map.follow(live,now);
    }
    void logOptions(){settings.select("Recording & transcripts");showPage(3);}
    Journal.Entry shown;
    String shownCall="";
    private void sizeMeterLabel(){
        var fm=source.getFontMetrics(source.getFont());
        var in=source.getInsets();
        int width=Math.max(fm.stringWidth("MIC"),Math.max(fm.stringWidth("RX"),fm.stringWidth("TX")));
        source.setPreferredSize(new Dimension(width+in.left+in.right,fm.getHeight()+in.top+in.bottom));
        source.revalidate();
    }
    void updateLog(){
        shown=ui.session==null?null:ui.session.latest;
        String c=shown==null?"":ui.radio.resolve(shown);
        shownCall=c;
        String title=c.isEmpty()?"Log caller":"Log "+c;
        if(Contact.valid(c)&&ui.session!=null&&ui.session.link!=null){
            boolean qrz=ui.books.quick(c)&&ui.books.call.equals(ui.session.link.call);
            boolean wrl=ui.books.homeWrl(c);
            title+=qrz?"  ·  QRZ "+ui.books.defaultBand()+(wrl?" + WRL":""):wrl?"  ·  WRL":ui.books.digi.active()?"":"  ·  Local only";
            if(ui.books.digi.active())title+=(qrz||wrl?" + ":"  · ")+"DigiQSL";
        }
        log.setFont(log.getFont().deriveFont(scaled(title.length()>25?12:15)));
        log.setText(title);log.setToolTipText(title);
        log.setEnabled(shown!=null&&ui.session.online&&!ui.session.transmitting);
    }
    void logContact(){
        if(ui.session==null||shown==null||shown!=ui.session.latest||!ui.session.online||ui.session.transmitting)return;
        if(!shownCall.equals(ui.radio.resolve(shown))){updateLog();return;}
        ui.contacts.logCaller(shown,shownCall);
    }
    static void timer(JLabel label,long elapsed,int limit,boolean flash){
        label.setText("TX   "+elapsed+" s   ·   Stop at "+limit+" s");
        label.setForeground(elapsed>=60?new Color(0xff7979):elapsed>=50&&(!flash||elapsed%2==0)?new Color(0xffbe66):MINT);
    }
    static String loss(Session s){
        if(s.link.iax!=null)return "Filled audio   "+s.signal.filledMs()+" ms";
        if(!s.packetCounts())return "Loss unavailable";
        return (s.link.p25!=null?"Frame loss   ":"Packet loss   ")+(s.signal.snapshot()==0?"Unavailable":RadioSignal.loss(s.signal.snapshot()));
    }
    final java.util.Map<QuickTune.Mode,String> lastReceive=new java.util.EnumMap<>(QuickTune.Mode.class);
    void statistics(){
        var s=ui.session;
        var signal=s==null?local:s.signal;
        long snapshot=signal.snapshot();
        boolean measured=s!=null&&s.packetCounts()&&snapshot!=0;
        String route=s==null?"Local microphone":s.mode.label;
        if(s!=null&&s.link.el!=null)route+=s.link.el.proxy?" · Proxy":" · Direct";
        if(s!=null&&s.link.m17!=null&&snapshot!=0)route+=s.high?" · Codec2 3200":" · Codec2 1600";
        var history=new JList<>(lastReceive.values().toArray(String[]::new));
        history.setVisibleRowCount(Math.min(5,lastReceive.size()));
        var scroll=new JScrollPane(history);
        scroll.setPreferredSize(new Dimension(Math.min(610,history.getPreferredSize().width+36),Math.min(155,history.getPreferredSize().height+26)));
        String ping=s==null||s.link==null?null:s.link.dmrPingText();
        JOptionPane.showMessageDialog(ui,new Object[]{
            s==null?route:"This connection   ·   "+route+"   ·   "+loss(s),
            ping==null?null:"DMR server ping    "+ping,
            ui.lastTiming,
            "Peak before gain    "+RadioSignal.display(signal.highest)+"   ·   Full-scale samples    "+signal.fullScale,
            "Active speech    "+RadioSignal.display(RadioSignal.original(signal.averages())),
            "After leveling    "+RadioSignal.display(RadioSignal.leveled(signal.averages())),
            "Received    "+(measured?RadioSignal.received(snapshot):"Unavailable"),"Missing    "+(measured?RadioSignal.missing(snapshot):"Unavailable"),
            "Filled audio    "+signal.filledMs()+" ms"+(s!=null&&s.recovered>0?"    ·    Late packets recovered    "+s.recovered:""),
            "Playback underruns    "+signal.underruns+"    ·    Queue drops    "+(s==null?"—":s.drops),
            s==null||s.silent?null:"Startup buffer target    "+(s.startupMs==0?s.baseMs():s.startupMs)+" ms",
            "Output    "+ui.outputs.getSelectedItem(),
            s!=null&&s.recovered>0?"Missing includes packets recovered before playback.":null,
            "Underruns and queue drops happen on this Mac.",
            lastReceive.isEmpty()?"No completed calls yet":"Last completed call per mode   ·   Single-call totals",lastReceive.isEmpty()?"":scroll
        },"Receive diagnostics",JOptionPane.PLAIN_MESSAGE);
    }
    void open(Component c){settings.setSelectedComponent(c);showPage(3);}
    void showPage(int n){
        if(page==3&&n!=3)settings.editors.password.setText("");
        if(page==3&&n!=3){if(ui.accessory.onPage())ui.accessory.leavePicker();ui.audioTests.leave();if(settings.stage>0)settings.endGuide();}

        var panel=settings==null?null:settings.getSelectedComponent();
        if(page!=n&&(page==3||n==3)&&(panel==ui.accessory||panel==ui.audioTests))ui.testPageChanged();
        page=n;feedback.setVisible(page!=0);ui.releaseLocal();cards.show(pages,""+n);
        if(n==3&&(settings.getSelectedComponent()==ui.audioTests||settings.getSelectedComponent()==ui.accessory))ui.release();
        if(n==3&&settings.getSelectedComponent()==ui.audioTests)ui.audioTests.enter();
        for(int i=0;i<4;i++){
            nav[i].setForeground(i==n?MINT:MUTED);
            nav[i].setBackground(i==n?SOFT:CARD);
        }
        if(n==0){refresh();radio.requestFocusInWindow();}
    }
    void login(){settings.select("Station");showPage(3);ui.station.call.requestFocusInWindow();}
    boolean resumeSetup(){
        return ui.prefs.getBoolean("setupStarted",false)&&!ui.prefs.getBoolean("setupSkipped",false);
    }
    void join(){
        if(check.busy){ui.status("Finish the mic test before connecting");return;}
        if(ui.session==null){
            if(!Contact.valid(Contacts.upper(ui.station.call))){
                if(resumeSetup())settings.guide();else login();
                return;
            }
            if(ui.station.secret.getParent()!=null&&ui.station.secret.getDocument().getLength()==0&&!ui.station.savedLogin()){
                login();ui.station.secret.requestFocusInWindow();return;
            }
        }
        ui.connect();
    }
    void direct(){direct(null);}
    void direct(Conduit.LoginFailure issue){
        if(!ui.canTune()){ui.status("Finish the current operation before tuning");return;}
        var dialog=tuneDialog(issue);
        dialog.setVisible(true);
    }
    JDialog tuneDialog(Conduit.LoginFailure issue){
        var dialog=new JDialog(ui,"Direct Tune",true);var form=panel(16);
        var entry=new JTextField(30);var choices=new JComboBox<String>();choices.addItem("Detect from entry");
        for(var m:QuickTune.Mode.values())choices.addItem(m.label);
        var module=new JComboBox<String>();module.addItem("Module in entry");for(char c='A';c<='Z';c++)module.addItem(""+c);
        var direct=new JCheckBox("Private DMR · seven-digit contact ID");var note=new JTextArea(3,32);
        note.setEditable(false);note.setLineWrap(true);note.setWrapStyleWord(true);note.setForeground(MUTED);
        var fields=new JPanel(new GridLayout(0,1,6,8));fields.add(choices);fields.add(entry);fields.add(module);fields.add(direct);
        form.add(fields,BorderLayout.NORTH);form.add(note);
        java.util.function.Supplier<QuickTune.Mode> selected=()->choices.getSelectedIndex()==0?null:QuickTune.Mode.values()[choices.getSelectedIndex()-1];
        java.util.function.IntSupplier parsed=()->{
            String value=entry.getText().strip();
            if(module.isEnabled()&&module.getSelectedIndex()>0)value=value.replaceFirst(" [a-zA-Z]$","")+" "+module.getSelectedItem();
            return direct.isSelected()?(LoginInput.id(value)?Destination.PRIVATE+Integer.parseInt(value):0):QuickTune.parse(value,selected.get());
        };
        Runnable explain=()->{
            var m=selected.get();module.setEnabled(m==QuickTune.Mode.DSTAR||m==QuickTune.Mode.M17);
            direct.setEnabled(m==QuickTune.Mode.BRANDMEISTER);if(!direct.isEnabled())direct.setSelected(false);
            String example=direct.isSelected()?"Private contact ID, such as 1234567":m==null?"Try TG 3100, REF030 C, YSF 12345 or M17-M17 C":m.hint;
            entry.putClientProperty("JTextField.placeholderText",example);note.setText(example);
            try{
                int d=parsed.getAsInt();
                if(d!=0&&Destination.favorite(d))note.setText(ui.favoriteTitle(d));
            }catch(IllegalArgumentException incomplete){/* Keep the mode hint until valid. */}
        };
        watch(entry,explain);module.addActionListener(e->explain.run());
        choices.addActionListener(e->explain.run());direct.addActionListener(e->explain.run());explain.run();
        if(issue!=null){
            choices.setSelectedIndex(issue.mode().ordinal()+1);
            direct.setSelected(Destination.direct(issue.destination()));
            entry.setText(Integer.toString(Destination.number(issue.destination())));
            entry.selectAll();
        }
        java.util.function.IntConsumer choose=action->{
            try{
                int d=parsed.getAsInt();
                if(d==0||!Destination.favorite(d))throw new IllegalArgumentException();
                dialog.dispose();if(action==0)ui.tune(d);else ui.saveFavorite(d);
            }catch(RuntimeException ex){note.setText("Check the destination and network. "+entry.getClientProperty("JTextField.placeholderText"));entry.requestFocusInWindow();}
        };
        var buttons=new JPanel(new GridLayout(1,3,8,0));var tune=button("Tune",()->choose.accept(0));
        buttons.add(tune);buttons.add(button("Add favorite",()->choose.accept(1)));buttons.add(button("Cancel",dialog::dispose));form.add(buttons,BorderLayout.SOUTH);
        dialog.setContentPane(form);dialog.getRootPane().setDefaultButton(tune);dialog.pack();dialog.setLocationRelativeTo(ui);
        SwingUtilities.invokeLater(entry::requestFocusInWindow);return dialog;
    }
    JPopupMenu presetMenu(){
        var menu=new JPopupMenu();var rows=new JPanel(new GridLayout(0,1,0,3));
        int selected=0;try{selected=ui.station.destination();}catch(Exception ignored){}
        JButton focus=null;
        for(var entry:ui.picks.entrySet()){
            int d=entry.getValue();String name=ui.favoriteTitle(d);
            var item=button("",()->{menu.setVisible(false);ui.tune(d);});
            item.putClientProperty("html.disable",true);item.setText(name);item.setToolTipText(name);
            item.setHorizontalAlignment(SwingConstants.LEFT);item.setEnabled(ui.canTune());
            if(d==selected){item.setBackground(SOFT);item.setForeground(WHITE);focus=item;}
            rows.add(item);
        }
        if(!ui.picks.isEmpty()){
            var pane=new JScrollPane(rows);pane.setBorder(null);pane.getVerticalScrollBar().setUnitIncrement(36);
            pane.setPreferredSize(new Dimension(Math.max(340,Math.min(520,rows.getPreferredSize().width+26)),Math.min(282,rows.getPreferredSize().height+4)));
            menu.add(pane);
        }
        menu.add(link("Manage favorites  ›",()->{menu.setVisible(false);favorites.setSelectedIndex(0);showPage(1);}));
        var current=focus;
        if(current!=null)SwingUtilities.invokeLater(()->{if(current.isShowing())current.scrollRectToVisible(new Rectangle(current.getSize()));});
        return menu;
    }
    void presets(){presetMenu().show(destination,0,destination.getHeight());}
    void step(int dir){
        if(!ui.canTune())return;
        int d=0;try{d=ui.station.destination();}catch(Exception ignored){}
        var all=new ArrayList<>(ui.picks.values());
        if(all.isEmpty()){showPage(1);return;}
        if(all.size()==1&&all.getFirst()==d)return;
        int i=all.indexOf(d);ui.tune(all.get(Math.floorMod(i<0?(dir>0?0:-1):i+dir,all.size())));
    }
    void mute(){
        muted=!muted;
        if(ui.session!=null)ui.session.muteChanged(muted);
        mute.setText(muted?"Unmute":"Mute voice");ui.replayAudio.stop();
        if(muted)ui.release();refresh();
    }
    boolean replaying(){return ui.replayAudio.active();}
    boolean canTestSpeakers(){
        var s=ui.session;
        return !muted&&!check.busy&&!ui.audioTests.capturing&&!ui.audioTests.processing&&(s==null||!s.transmitting&&s.speaker.isEmpty());
    }
    void updateReplay(){
        ui.refreshTray();
        boolean test=ui.replayAudio.testing();
        ui.testSpeakers.setText(test?"Stop test":"Test speakers");
        ui.testSpeakers.setEnabled(test||canTestSpeakers());
        ui.testSpeakers.setToolTipText(test||ui.testSpeakers.isEnabled()?null:
            muted?"Unmute on Home first":"Wait for the call or audio check to finish");
        var s=ui.session;boolean rx=s!=null&&!s.speaker.isEmpty(),skipped=rx&&s.stream<=s.skippedThrough;
        replay.setText(rx?skipped?"Skipped":"Skip":test?"Stop test":replaying()?"Stop replay":"Replay");
        replay.setEnabled(!muted&&!skipped&&(s==null||!s.transmitting)&&(rx||replaying()||check.audio!=null||ui.lastAudio!=null||!ui.journal.rows.isEmpty()&&ui.journal.availableQuiet(ui.journal.rows.getFirst())));
    }
    void replay(){
        var s=ui.session;
        if(s!=null&&!s.speaker.isEmpty()){s.skipCurrent();return;}
        if(replaying()){ui.replayAudio.stop();updateReplay();return;}
        if(muted||check.busy||ui.session!=null&&ui.session.transmitting)return;
        if(ui.lastAudio!=null)check.play(ui.lastAudio);
        else if(check.audio!=null)check.play(check.audio);
        else if(!ui.journal.rows.isEmpty())ui.journal.play(ui.journal.rows.getFirst());
    }
    float scaled(int size){return size*(settings==null?1f:settings.factor());}
    void fitDestination(){
        String full=destination.getToolTipText();if(full==null)return;
        destination.getAccessibleContext().setAccessibleName(full);
        int width=destination.getWidth();
        int available=width-destination.getInsets().left-destination.getInsets().right-28;
        int size=Math.round(scaled(29));
        var font=new Font("Helvetica Neue",Font.BOLD,size);
        if(width>0){
            while(size>Math.round(scaled(18))&&destination.getFontMetrics(font).stringWidth(full)>available)font=font.deriveFont((float)--size);
        }
        destination.setFont(font);
        String text=full;
        // Keep the actual target visible even when a long custom name needs truncating.
        if(width>0&&destination.getFontMetrics(font).stringWidth(full)>available){
            int cut=full.lastIndexOf(" · ");
            if(cut>0){
                String tail="…"+full.substring(cut);
                while(cut>0&&destination.getFontMetrics(font).stringWidth(full.substring(0,cut)+tail)>available)
                    cut=full.offsetByCodePoints(cut,-1);
                text=cut==0?tail.substring(4):full.substring(0,cut)+tail;
            }
        }
        destination.setText(text);
    }
    // Share the existing meter tick so a lost END cannot leave a stale
    // busy label behind. Only refresh controls on a change of state.
    private enum Channel { CLEAR, BUSY, RX, SKIPPED }
    private Channel displayed=Channel.CLEAR;
    private Channel channel(){
        var s=ui.session;
        if(s==null||!s.online||s.transmitting||s.switching!=0||s.link==null)return Channel.CLEAR;
        if(!s.speaker.isEmpty())return s.stream<=s.skippedThrough?Channel.SKIPPED:Channel.RX;
        return s.link.channelBusy(0)?Channel.BUSY:Channel.CLEAR;
    }
    void refreshChannel(){
        if(displayed!=channel())refresh();
    }
    private boolean waitingForGap(){
        var s=ui.session;
        return displayed!=Channel.CLEAR&&s!=null&&s.online&&!s.transmitting&&!s.link.parrot;
    }
    void updateTalkHint(){
        var s=ui.session;
        if(s!=null&&ui.recovery==null&&s.signingOut()){hint.setText(EchoLink.Stage.ENDING.label);return;}
        if(s!=null&&(s.transmitting||s.switching!=0))return;
        if(ui.recovery!=null){hint.setText("Waiting to reconnect");return;}
        if(s!=null&&s.online){
            var route=s.path.state;
            if(route!=MacPath.State.READY){
                hint.setText(route==MacPath.State.MISSING?"Waiting for network":"Waiting for station confirmation");
                return;
            }
        }
        boolean focused=radio.isFocusOwner()||face.isFocusOwner()||ui.ptt.isFocusOwner();
        if(s==null){
            hint.setText(muted?"Unmute to test mic":focused?"Hold Space to test mic   ·   15 s max":"Click here to focus the mic test");
            return;
        }
        hint.setText(!s.online?"Waiting for network":s.playback.missing?"Waiting for the selected speaker":
            s.link.listenOnly?"Disconnect to change transmit access":muted?"Unmute to talk":
            waitingForGap()?"Channel busy · Wait for a gap":focused?"Hold Space to talk":"Click here to use Space for PTT");
    }
    void refresh(){
        var s=ui.session;var st=ui.station;
        if(update!=null)update.run();
        if(s==null||!s.transmitting)hint.setForeground(MUTED);
        reading.setVisible(ui.radio.meter.isSelected());updateLog();updateReplay();
        boolean ending=s!=null&&ui.recovery==null&&s.signingOut();
        boolean online=s!=null&&!ending&&s.online,tx=s!=null&&!ending&&s.transmitting;
        source.setText(check.recording?"MIC":s==null?"RX":s.meterSource());
        String call=st.call.getText().trim().toUpperCase(java.util.Locale.ROOT);if(call.length()>12)call=call.substring(0,12)+"…";
        ident.setText((ui.saveAudio?"Auto REC     ":"")+(call.isBlank()?"":call));
        boolean p25Control=false;
        String text="Choose destination",family=st.current.label,connectText="Connect";
        boolean canStep=ui.canTune()&&!ui.picks.isEmpty();
        try{
            int d=st.destination();
            if(ui.picks.size()==1&&ui.picks.containsValue(d))canStep=false;
            connectText+="  ·  "+(st.parrot()?"Private Parrot":Destination.target(d));
            text=st.parrot()?"Parrot  ·  9990":ui.destinationTitle(d);
            boolean saved=!st.parrot()&&ui.picks.containsValue(d);
            star.setForeground(saved?new Color(0xffcf78):MINT);star.setToolTipText(saved?"Saved · Open favorites":"Save favorite");
            if(Destination.m17(d))family+="   ·   Codec2";
            if(Destination.p25(d)){
                p25Control=true;
                family+=ui.p25Noise?"   ·   Noise reduction on":"   ·   Noise reduction off";
            }
            if(Destination.nxdn(d))family+="   ·   AMBE+2";
            if(Destination.ysf(d))family+="   ·   DN";
        }catch(Exception ignored){star.setForeground(MINT);star.setToolTipText("Choose a destination");}
        for(var step:steps)step.setEnabled(canStep);
        destination.setToolTipText(text);fitDestination();
        mode.setText(family);
        mode.setToolTipText(p25Control?"Click to toggle speaker noise reduction for an audio report":null);
        mode.setCursor(java.awt.Cursor.getPredefinedCursor(p25Control?java.awt.Cursor.HAND_CURSOR:java.awt.Cursor.DEFAULT_CURSOR));
        mode.setForeground(MINT);
        var route=online?s.path.state:MacPath.State.READY;
        boolean paused=route!=MacPath.State.READY;
        String networkWait=route==MacPath.State.MISSING?"Waiting for network":"Waiting for station";
        displayed=channel();
        String label=ending?"SIGNING OUT":tx?"End PTT":s!=null&&s.switching!=0?"TUNING":check.recording?"TEST":
            ui.recovery!=null?"RETRY":route==MacPath.State.MISSING?"NO ROUTE":paused?"CHECKING":
            online&&s.playback.missing?"AUDIO PAUSED":muted?"MUTED":s==null?"OFFLINE":!online?"LINKING":displayed==Channel.RX&&s.silent?"SILENT RX":displayed==Channel.CLEAR?"READY":displayed.name();
        badge.setText(label);
        badge.getAccessibleContext().setAccessibleDescription(ending?EchoLink.Stage.ENDING.label:s==null&&ui.failedLogin!=null?
            ui.failedLogin.notice().title()+" · Open connection details":null);
        badge.setToolTipText(tx?"Stop transmitting (Esc)":paused?networkWait+" · Connection history":"Connection history");
        boolean warn=paused||ui.recovery!=null;
        badge.setOpaque(true);
        badge.setBackground(tx?new Color(0x51282b):warn?new Color(0x392d19):online?SOFT:CARD);
        badge.setForeground(tx?new Color(0xffb7b0):warn?new Color(0xffcf78):online?MINT:MUTED);
        boolean needsCall=s==null&&!Contact.valid(Contacts.upper(st.call));
        if(needsCall)connectText=resumeSetup()?"Resume setup":"Set call sign";
        if("Ready to connect".equals(feedback.getToolTipText()))
            feedback.setText(ui.setupOpen?"Setting up":needsCall?connectText:"Offline");
        connect.setText(connectText);
        connect.setFont(ui.ptt.getFont().deriveFont(scaled(connectText.length()>25?16:20)));
        connect.setToolTipText(needsCall?connectText:st.listen.isSelected()?"Connect in listen-only mode":"Connect to this destination");
        int screen=Conduit.savedChoice(ui.prefs,"screenPTT",3,0);
        boolean hidden=screen==2||screen==0&&!ui.accessory.testing&&ui.accessory.ready;
        mainAction.show(primary,ending?"ptt":s==null&&!check.recording?"offline":online&&s.link.listenOnly?"listen":s!=null&&!tx&&hidden?"hidden":"ptt");
        network.setText(s==null?"Audio":"Disconnect");
        network.setToolTipText(s==null?"Microphone and playback settings":"Leave the network");
        network.setBackground(s==null?CARD:new Color(0x37252c));network.setForeground(s==null?MINT:new Color(0xffb7b0));

        updateTalkHint();
        boolean gap=waitingForGap();
        boolean ok=ui.recovery==null&&!muted&&!gap&&(s==null||online&&s.switching==0&&!s.playback.missing&&!paused&&!s.link.listenOnly);
        ui.ptt.setEnabled(ok);
        ui.ptt.setBackground(tx||check.recording?new Color(0xffb65e):ok?MINT:CARD);ui.ptt.setForeground(NAVY);
        if(check.recording||tx)ui.ptt.setText("Release to finish");
        else if(s==null)ui.ptt.setText(muted?"Unmute to test mic":"Hold Space to test");
        else if(!online)ui.ptt.setText("Connecting…");
        else if(s.link.listenOnly)ui.ptt.setText("Listen only");
        else if(muted)ui.ptt.setText("Unmute to talk");
        else if(gap)ui.ptt.setText("Channel busy · Wait for a gap");
        else ui.ptt.setText(ok?"Hold to talk · "+s.link.target():"Transmit locked");
        if(!tx){
            if(ui.recovery!=null)ui.ptt.setText("Waiting to reconnect");
            else if(paused)ui.ptt.setText(networkWait);
            else if(online&&s.playback.missing){
                ui.ptt.setText("Waiting for speaker");
                hint.setText("Reconnecting to the selected audio output");
            }
        }
        if(ending)ui.ptt.setText("Signing out…");
        else if(s!=null&&s.switching!=0){ui.ptt.setText("Switching…");hint.setText("Waiting for the new destination");}
        String action=ending?EchoLink.Stage.ENDING.label:ok&&s!=null&&!tx?"Hold Space to talk":ui.ptt.getText();
        String panel="Radio panel. "+action;
        var access=radio.getAccessibleContext();
        if(!panel.equals(access.getAccessibleName()))access.setAccessibleName(panel);
        ui.ptt.setFont(ui.ptt.getFont().deriveFont(scaled(ui.ptt.getText().length()>29?15:20)));
        if(s==null)ui.detail.setText(call.isEmpty()?"Select Connect to set up your station":st.listen.isSelected()?"Listen only · Change in Push to talk":"Connect to enable network PTT");
        face.refreshNotice();
    }
}
