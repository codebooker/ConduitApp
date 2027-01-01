package local.relay.voice;

import javax.swing.*;
import java.awt.*;
import java.util.*;
import static local.relay.voice.Conduit.*;
import static local.relay.voice.Skin.*;
import static local.relay.voice.QuickTune.Mode.*;

final class SettingsIndex extends JPanel {
    final Conduit ui;
    final Desk desk;
    final CardLayout cards=new CardLayout();
    final JPanel body=clear(cards),index=clear(new BorderLayout(16,0));
    final JPanel groups=clear(new GridLayout(0,1,0,6)),lists=clear(new CardLayout());
    final JTextField searchSettings=new JTextField();
    final JPanel matches=clear(new GridLayout(0,1,0,6)),browse=clear(new BorderLayout(16,0));
    final JScrollPane results=scroll(matches);
    final Map<JButton,String> keywords=new LinkedHashMap<>();
    final Map<String,Component> pages=new LinkedHashMap<>();
    final JPanel wizard=clear(new BorderLayout(8,0));
    final JLabel step=label("",14,MINT);
    final JButton next=button("Next",this::advance);
    final JButton previous=button("Back",this::previousStage);
    final JLabel accessHint=new JLabel();
    final JButton logBand=button("Default band",()->select("Logbooks"));
    int stage;
    boolean calibrationDone;
    final JLabel title=label("Settings",20,WHITE);
    final JButton back=link("‹  Settings",this::goBack);
    final Map<Component,Font> fonts=new WeakHashMap<>();
    Component current;
    int scale;
    final StationEditors editors;
    SettingsIndex(Desk desk,JComponent station){
        super(new BorderLayout(0,10));this.desk=desk;ui=desk.ui;
        setOpaque(false);
        var top=clear(new BorderLayout(12,0));top.add(back,BorderLayout.WEST);top.add(title);
        var right=clear(new FlowLayout(FlowLayout.RIGHT,8,0));
        var size=new JComboBox<>(new String[]{"Compact","Large","Extra large"});
        scale=Math.clamp(ui.prefs.getInt("interfaceSize",0),0,2);size.setSelectedIndex(scale);
        size.addActionListener(e->{scale=size.getSelectedIndex();ui.prefs.putInt("interfaceSize",scale);resizeFonts(desk);desk.refresh();desk.revalidate();desk.repaint();});
        right.add(new JLabel("Interface size"));right.add(size);top.add(right,BorderLayout.EAST);
        var header=clear(new BorderLayout(0,6));header.add(top,BorderLayout.NORTH);
        wizard.add(step);var controls=clear(new FlowLayout(FlowLayout.RIGHT,4,0));
        next.setBackground(MINT);next.setForeground(NAVY);
        var exit=link("Exit setup",this::endGuide);exit.setFocusPainted(true);
        controls.add(exit);controls.add(previous);controls.add(next);wizard.add(controls,BorderLayout.EAST);
        wizard.setVisible(false);add(wizard,BorderLayout.SOUTH);add(header,BorderLayout.NORTH);add(body);
        var left=card(10,false);left.add(groups,BorderLayout.NORTH);left.setPreferredSize(new Dimension(162,100));
        browse.add(left,BorderLayout.WEST);browse.add(lists);
        var searchBar=clear(new BorderLayout(10,0));
        searchBar.setBorder(BorderFactory.createEmptyBorder(0,0,10,0));
        var caption=label("Search settings",15,MINT);caption.setLabelFor(searchSettings);
        searchSettings.putClientProperty("JTextField.placeholderText","Try callsign, BM password or receive only");
        searchSettings.putClientProperty("JTextField.showClearButton",true);
        searchBar.add(caption,BorderLayout.WEST);searchBar.add(searchSettings);
        index.add(searchBar,BorderLayout.NORTH);index.add(browse);
        watch(searchSettings,this::filterSettings);
        searchSettings.addActionListener(e->{
            if(matches.getComponentCount()>0&&matches.getComponent(0) instanceof JButton first)first.requestFocusInWindow();
        });
        searchSettings.registerKeyboardAction(e->searchSettings.setText(""),KeyStroke.getKeyStroke("ESCAPE"),WHEN_FOCUSED);
        page("Settings",index);page("Station",station);page("Sound",soundScroll(ui.sound()));
        editors=new StationEditors(this);
        page(StationEditors.IDENTITY,editors.identity);page(IAX.label,editors.iax);
        page("Offline audio test",ui.audioTests);page("Transmit gain",ui.transmitGain);page("Bluetooth PTT",ui.accessory);
        page("Caller information",ui.radio);page("Logbooks",ui.books);page("Push to talk",ptt());
        page("Recording & transcripts",recording());page("Audio tests",tests());page("Help",help());
        group("Station");
        row(StationEditors.IDENTITY,"Call sign, DMR, P25 and NXDN",()->editors.open(false));
        row("Preferred names","Private names for callers",ui.radio::preferred);
        row("DMR networks","BrandMeister, TGIF, FreeDMR, System X and ADN",()->networkSettings(null));
        for(var mode:new QuickTune.Mode[]{NODE,ASL,ECHOLINK})row(mode.label,"Server and login",()->networkSettings(mode));
        row(IAX.label,"Node login",()->editors.open(true));
        group("Radio");
        row("Caller information","RadioID, NXDN and first names",()->select("Caller information"));
        row("Radio meter","RX level, packet loss and DMR ping",()->select("Caller information"));
        row("Caller compass","Grids, globe, direction and distance",desk.face::configure);
        row("Grid lookup services","HamDB, QRZ and HamQTH",()->GridServices.configure(ui));
        row("Radio companion","Silent receive, no network PTT",()->select("Caller information"));
        row("Sound","Input, output, voice leveling and transmit gain",()->select("Sound"));
        row("Offline audio test","Mic calibration, transmit EQ and codec previews",()->select("Offline audio test"));
        row("Bluetooth / USB PTT","Hardware buttons and switches",()->select("Bluetooth PTT"));
        row("Push to talk","Listen only, keyboard, Bluetooth and timer",()->select("Push to talk"));
        row("Time and temperature","Local clock, UTC and weather units",this::timeSettings);
        row("Globe and weather","Map and station conditions",()->{desk.showPage(2);ui.tabs.setSelectedComponent(ui.contacts.globe);});
        row("Radio notifications","Tray status, connection alerts and destination privacy",this::notifications);
        group("Logbook");
        row("Recording & transcripts","Saved audio and Whisper models",()->select("Recording & transcripts"));
        row("QRZ Logbook","Key, default band and manual logging",()->select("Logbooks"));
        row("DigiQSL","API token, QR code and automatic QSL cards",ui.books.digi::showSettings);
        row("World Radio League Logbook","Choose a logbook, review contacts or sync",()->select("Logbooks"));
        row("Export logbook","Confirmed contacts · CSV, ADIF or LoTW ADIF",ui.contacts::export);
        group("Tools");
        row("Interface size","Compact, Large or Extra large",()->size.requestFocusInWindow());
        row("Guided setup","Start here or transfer from a phone",this::guide);
        row("Device sync","Scan the Windows QR code on your phone",()->DeviceSync.open(ui));
        row("Audio tests","Offline comparison and network echo tests",()->select("Audio tests"));
        group("Support");
        row("Help","Search topics and open related settings",()->select("Help"));
        row("Join Conduit Discord","Ask questions and report bugs",()->{try{Desktop.getDesktop().browse(java.net.URI.create("https://discord.gg/qA8uEFPEtJ"));}catch(Exception ex){ui.error(ex);}});
        row("Conduit for Windows","Development build · "+version(),()->JOptionPane.showMessageDialog(ui,
            "Windows x64 · "+version()+"\nDevelopment build · "+buildInfo("build.txt")+"\nJava "+Runtime.version(),
            "Conduit for Windows",JOptionPane.INFORMATION_MESSAGE));
        ((JButton)groups.getComponent(0)).doClick(0);select("Settings");
    }
    String version(){return buildInfo("version.txt");}
    private String buildInfo(String file){
        try(var in=getClass().getResourceAsStream("/"+file)){return in==null?"local":new String(in.readAllBytes()).trim();}
        catch(Exception e){return "local";}
    }
    float factor(){return switch(scale){case 1->1.12f;case 2->1.25f;default->1f;};}
    void resizeFonts(Component c){
        Font f=fonts.computeIfAbsent(c,k->k.getFont());if(f!=null)c.setFont(f.deriveFont(f.getSize2D()*factor()));
        if(c instanceof Container p)for(var child:p.getComponents())resizeFonts(child);
        if(c==desk)desk.fitRail();
    }
    // Device discovery and the scaled combo-box renderer can change the
    // preferred width. Give both Sound columns the actual viewport width.
    static JScrollPane soundScroll(Component sound){
        class SoundView extends JPanel implements Scrollable {
            SoundView(){super(new BorderLayout());add(sound,BorderLayout.NORTH);}
            public Dimension getPreferredScrollableViewportSize(){return getPreferredSize();}
            public int getScrollableUnitIncrement(Rectangle r,int axis,int direction){return 22;}
            public int getScrollableBlockIncrement(Rectangle r,int axis,int direction){return Math.max(22,r.height-22);}
            public boolean getScrollableTracksViewportWidth(){return true;}
            public boolean getScrollableTracksViewportHeight(){return false;}
        }
        var scroll=new JScrollPane(new SoundView());scroll.setBorder(null);return scroll;
    }
    static JScrollPane scroll(Component c){
        var wrap=new JPanel(new BorderLayout());wrap.add(c,BorderLayout.NORTH);
        var scroll=new JScrollPane(wrap);scroll.setBorder(null);scroll.getVerticalScrollBar().setUnitIncrement(22);return scroll;
    }
    void page(String name,Component page){pages.put(name,page);body.add(page,name);}
    Component getSelectedComponent(){return current;}
    void setSelectedComponent(Component c){for(var e:pages.entrySet())if(e.getValue()==c){select(e.getKey());return;}throw new IllegalArgumentException();}
    void select(String name){
        if(name.equals("Recording & transcripts"))logBand.setText("Default band · "+Bands.compact(ui.books.defaultBand())+"  ›");
        if(stage>0&&name.equals("Settings"))endGuide();
        var next=Objects.requireNonNull(pages.get(name));
        if(next!=current&&(next==ui.accessory||name.equals("Sound")))ui.inspectAudio();
        if(current==editors.iax&&next!=current)editors.password.setText("");
        if(current==ui.audioTests&&next!=current)ui.audioTests.endCalibration();
        if(current==ui.accessory&&next!=current)ui.accessory.leaveSetup();
        current=next;title.setText(name);cards.show(body,name);
        if(desk.settings!=null)desk.syncTestPage();
        updateNavigation();
        if(name.equals("Push to talk"))accessHint.setText(ui.session==null?"Blocks all transmissions":"Disconnect to change this");
        if(current==ui.audioTests||current==ui.accessory)ui.release();
        if(current==ui.audioTests)ui.audioTests.enter();else ui.audioTests.stop();
        if(current==ui.audioTests)ui.audioTests.record.requestFocusInWindow();
        else if(back.isVisible())back.requestFocusInWindow();
    }
    JPanel rows;
    void group(String name){
        var b=button(name,()->{
            for(var c:groups.getComponents())c.setBackground(((JButton)c).getText().equals(name)?SOFT:CARD);
            ((CardLayout)lists.getLayout()).show(lists,name);
        });
        b.setHorizontalAlignment(SwingConstants.LEFT);b.setPreferredSize(new Dimension(136,47));groups.add(b);
        rows=new JPanel(new GridLayout(0,1,0,6));rows.setBorder(BorderFactory.createEmptyBorder(8,8,8,8));
        lists.add(scroll(rows),name);
    }
    void row(String name,String detail,Runnable run){
        rows.add(settingButton(name,detail,run));
        String aliases=switch(name){
            case "Caller information"->"caller names callsign call sign radio id lookup dmr p25 m17 d star system fusion ysf pi star";
            case "Radio meter"->"rx stats packet loss gaps underruns ping latency dmr server rtt";
            case StationEditors.IDENTITY->"callsign identity operator dmr id p25 id nxdn id radioid";
            case "IAX Direct"->"iax node login server password extension context";
            case "Caller compass"->"hamdb ham db location map bearing";
            case "DMR networks"->"bm password hotspot security login brandmeister master country hostname";
            case "Sound"->"audio microphone usb mic gain speaker headset headphones bluetooth volume automatic leveling too quiet playback p25 noise reduction audio report";
            case "Push to talk"->"ptt receive only rx lock transmit limit shortcut hotkey space";
            case "Bluetooth / USB PTT"->"ble poc tid-mic tidmic aina hid controller switch";
            case "Interface size"->"bigger text size font zoom scale accessibility";
            case "Offline audio test"->"radio check microphone mic playback equalizer eq calibration calibrate transmit gain frequency bass treble";
            case "World Radio League Logbook"->"wrl";
            default->"";
        };
        var result=settingButton(name,detail,()->{
            run.run();
            String query=normalize(searchSettings.getText());
            if(name.equals("Sound")){
                if(query.contains("quiet")||query.contains("volume"))ui.gainChoice.requestFocusInWindow();
                else if(query.contains("mic")&&query.contains("gain"))ui.transmitGain.shortcut.requestFocusInWindow();
                else if(query.contains("mic"))ui.inputs.requestFocusInWindow();
                else ui.outputs.requestFocusInWindow();
            }else if(name.equals("Push to talk")&&query.contains("limit"))ui.seconds.requestFocusInWindow();
        });
        result.putClientProperty("searchTerms",normalize(name+" "+aliases));
        keywords.put(result,normalize(name+" "+detail+" "+aliases));
    }
    static String normalize(String value){
        return value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+"," ").strip().replaceAll("\\btid mic\\b","tidmic");
    }
    void filterSettings(){
        String query=normalize(searchSettings.getText());
        matches.removeAll();index.remove(browse);index.remove(results);
        if(query.isEmpty()){index.add(browse);resizeFonts(browse);}
        else{
            String[] terms=query.split(" ");
            var ranked=new ArrayList<JButton>();
            keywords.forEach((button,text)->{
                for(String term:terms)if(!text.contains(term))return;
                ranked.add(button);
            });
            ranked.sort(Comparator.comparing(b->!b.getClientProperty("searchTerms").toString().contains(query)));
            for(var button:ranked){resizeFonts(button);matches.add(button);}
            if(matches.getComponentCount()==0)matches.add(label("No matching settings",16,MUTED));
            index.add(results);results.getViewport().setViewPosition(new Point());
        }
        index.revalidate();index.repaint();
    }
    JButton settingButton(String name,String detail,Runnable run){
        var b=button("",run);b.setLayout(new BorderLayout(8,2));
        var copy=clear(new GridLayout(2,1));copy.add(label(name,16,WHITE));copy.add(label(detail,13,MUTED));b.add(copy);b.add(label("›",24,MINT),BorderLayout.EAST);
        b.getAccessibleContext().setAccessibleName(name);b.setMargin(new Insets(10,14,10,14));b.setToolTipText(detail);return b;
    }
    void networkSettings(QuickTune.Mode mode){
        // Opening a settings result must not retune the station or clear a
        // session-only password. Leave any network change to the operator.
        select("Station");
        var st=ui.station;
        boolean matches=mode==null?st.current==BRANDMEISTER||st.current.network!=null:st.current==mode;
        if(mode==null){
            String query=" "+normalize(searchSettings.getText())+" ";
            var requested=query.contains(" tgif ")?TGIF:query.contains(" freedmr ")?FREE:
                    query.contains(" system x ")?SYSTEM_X:query.contains(" adn ")?ADN:
                    query.contains(" brandmeister ")||query.contains(" bm ")?BRANDMEISTER:null;
            matches=requested==st.current;
        }
        if(!matches)st.mode.requestFocusInWindow();
        else if(st.current==BRANDMEISTER&&normalize(searchSettings.getText()).contains("master"))st.masters.requestFocusInWindow();
        else st.secret.requestFocusInWindow();
    }
    void station(QuickTune.Mode m){
        if(ui.session!=null){ui.error(new IllegalStateException("Disconnect before changing networks."));return;}
        if(ui.station.current!=m)ui.station.mode.setSelectedIndex(m.ordinal());select("Station");
    }
    static JScrollPane form(Component... entries){
        var panel=new JPanel(new GridLayout(0,2,12,12));panel.setBorder(BorderFactory.createEmptyBorder(20,20,20,20));
        for(var c:entries)panel.add(c);return scroll(panel);
    }
    JComponent ptt(){
        var flash=new JCheckBox("Flash from 50 to 60 seconds",ui.prefs.getBoolean("flashTimer",true));
        flash.addActionListener(e->ui.prefs.putBoolean("flashTimer",ui.flashTimer=flash.isSelected()));
        var screen=new JComboBox<>(new String[]{"Auto","Always show","Hide"});
        screen.setSelectedIndex(Conduit.savedChoice(ui.prefs,"screenPTT",screen.getItemCount(),0));
        screen.addActionListener(e->{ui.prefs.putInt("screenPTT",screen.getSelectedIndex());desk.refresh();});
        var screenLabel=new JLabel("On-screen PTT");
        screenLabel.setLabelFor(screen);
        var limitLabel=new JLabel("Transmit limit (seconds)");
        limitLabel.setLabelFor(ui.seconds);
        ui.hotkey.chord.getAccessibleContext().setAccessibleName("Global PTT shortcut");
        return form(ui.station.listen,accessHint,
            screenLabel,screen,button("Bluetooth / USB PTT",()->select("Bluetooth PTT")),button("Audio devices",()->select("Sound")),
            new JLabel("Hold Space on Home to talk"),new JLabel("Alt + S skips · Alt + arrows tune"),
            ui.hotkey.enabled,ui.hotkey.chord,new JLabel("Global shortcut status"),ui.hotkey.info,
            limitLabel,ui.seconds,flash,button("Preview timer",()->{
                var t=label("",18,MINT);long start=System.nanoTime();
                var demo=new javax.swing.Timer(80,e->Desk.timer(t,48+(System.nanoTime()-start)/1_000_000_000L%16,180,flash.isSelected()));
                demo.start();try{JOptionPane.showMessageDialog(ui,t,"Transmit timer preview",JOptionPane.PLAIN_MESSAGE);}finally{demo.stop();}
            }));
    }
    void timeSettings(){
                var local=new JCheckBox("Show local time above UTC in the sidebar",ui.prefs.getBoolean("localTime",false));
                var degrees=new JComboBox<>(new String[]{"Fahrenheit (°F)","Celsius (°C)"});
                degrees.setSelectedIndex(ui.prefs.getBoolean("fahrenheit",true)?0:1);
                if(JOptionPane.showConfirmDialog(ui,new Object[]{local,"Recently heard stays in UTC.","Temperature",degrees,
                        "Use Weather on the globe to share your rounded location with Open-Meteo."},"Time and temperature",JOptionPane.OK_CANCEL_OPTION,JOptionPane.PLAIN_MESSAGE)==0){
                    ui.prefs.putBoolean("localTime",local.isSelected());ui.prefs.putBoolean("fahrenheit",degrees.getSelectedIndex()==0);
                    desk.update.run();
                }
    }
    JComponent recording(){
        var drafts=ui.radio.option("Suggest contacts after a reply","autoDrafts",false);
        var models=ui.journal.models;
        return form(drafts,new JLabel("Drafts stay local until closed or reviewed"),ui.recordings,ui.radio.words,new JLabel("English speech model"),models.choice,
            new JLabel(models.threads+" CPU threads · "+models.memory+" GiB RAM"),new JLabel("Recommended · "+models.recommended.title),
            models.status,models.install,
            new JLabel("Requires saved audio"),new JLabel("Audio stays on this PC"),
            button("Open log folder",()->{try{Desktop.getDesktop().open(ui.journal.dir.toFile());}catch(Exception e){ui.error(e);}}),logBand);
    }
    JComponent tests(){
        var panel=new JPanel(new GridLayout(0,1,6,8));panel.setBorder(BorderFactory.createEmptyBorder(14,16,14,16));
        panel.add(button("Offline audio test  ·  EQ and mic level",()->select("Offline audio test")));
        panel.add(button("Last PTT timing and receive diagnostics",desk::statistics));
        panel.add(button("Private echo  ·  BrandMeister Parrot",()->{
            if(ui.session!=null){ui.error(new IllegalStateException("Disconnect first."));return;}
            station(BRANDMEISTER);ui.station.direct.setSelected(false);ui.station.target.setText("PARROT");desk.showPage(0);
        }));
        panel.add(new JLabel("Other stations may hear these tests. Check the destination before connecting."));
        var names=new String[]{"M17 · Parrot (10 s)","EchoLink · ECHOTEST","AllStarLink · AppAuth test","AllStarLink · Node test","TGIF · Parrot","System X · Parrot","System Fusion · US-PA Parrot"};
        int[] codes={Destination.M17_ECHO,Destination.echoCode("9999"),Destination.aslCode("2002"),Destination.nodeCode("2002"),Destination.Network.TGIF_NET.group(9990),Destination.Network.SYSTEM_X.group(9990),Destination.ysfCode("22022")};
        for(int i=0;i<codes.length;i++){int d=codes[i];panel.add(button(names[i],()->ui.tune(d)));}
        return scroll(panel);
    }
    JComponent help(){
        var pane=panel(10);var search=new JTextField();search.putClientProperty("JTextField.placeholderText","Search help");
        pane.add(search,BorderLayout.NORTH);
        var topics=new JPanel();topics.setLayout(new BoxLayout(topics,BoxLayout.Y_AXIS));
        String[][] items={
            {"Connect and missing IDs","Station","Open Settings → Station → Call sign & radio IDs. Blank P25 uses your DMR ID. For BrandMeister, open DMR networks and choose a master by country and number or Custom hostname. Use your hotspot password. Edit an IAX node under Station → IAX Direct without switching networks. NXDN without an ID is listen-only. Save login uses Windows protection."},
            {"Caller names and grids","Caller information","Caller lookups are on by default. Open Settings → Radio → Caller information to change them. Click Stats under the RX meter for DMR server ping and packet loss. Click a caller to review their number, set a preferred name or enter a grid. Set My grid in Caller compass for bearing and distance. On the globe, open Layers to show the live caller independently of the radio panel. Caller compass sends heard call signs to HamDB by default for missing grids. Disable this in Caller compass. Globe → Layers controls logbook lookup and optional QRZ and HamQTH fallback. Use Test QRZ XML to check directory access. Click a caller to save an approximate grid locally. Globe → Stations can look up missing pins."},
            {"TID-MIC and AINA buttons","Bluetooth PTT","Wake the button and match its number. For AINA Smart Button v2, release all buttons and test PTT1. Choose a microphone and speaker separately in Sound."},
            {"USB, Bluetooth and HID switch PTT","Bluetooth PTT","Choose Find devices, select your controller or HID switch and choose Connect & test. Compatible PoC handsets expose a standard HID button. Release all buttons, tap just PTT and check its number. Enable button allows background use. If an enabled TID-MIC or AINA drops, Conduit retries that device. Choose Retest on Home, tap and release PTT here, then enable it again. Disconnect stops retries. Audio is separate."},
            {"Transmit timer and keyboard","Push to talk","Disconnect to change Listen only. Hold Space on Home. The one-minute warning is a reminder. New profiles stop at 180 seconds. Ctrl + Alt + Space is optional."},
            {"Offline tests and private echo","Audio tests","Focus Record and hold Space for five seconds of normal speech. Setup sets all gains near −15 dBFS on the first valid take. In Settings, try the equalizer and Preview gain, then save EQ only or apply to all modes. Each codec restarts the same sample. Choose private BrandMeister Parrot for echo. Public TG 9990 is a different destination."},
            {"DigiQSL cards","Logbooks","Paste a personal token and select Log to DigiQSL. Automatic card requests are optional. Select a saved contact and click DigiQSL to request a card or check its status. Mobile QR code works offline for 60 seconds. Keep that code private."},
            {"QRZ and WRL","Logbooks","QRZ Send on Log caller only applies to new manual Home logs. Select a WRL logbook and review past contacts before syncing. Internet contacts use a placeholder band."},
            {"Device transfer","Settings","Open Tools → Device sync. Disconnect both radios and use the same private LAN. Scan the PC with your phone in either direction. Compare six digits. Credentials stay local."},
            {"Recording and transcription","Recording & transcripts","Record only where permitted. Received clips are limited to three minutes. Double-click a history row for caller options. Speech recognition runs locally."},
            {"P25 noise reduction","Sound","P25 noise reduction is on by default. Tap its label on Home to hear a live call without the filter before giving an audio report. You can also change it in Sound. It leaves recordings and transmitted audio unchanged."},
            {"Playback devices and gain","Sound","Switch speakers while listening. Refresh to find new devices. Windows default follows system changes. Start low on headphones. Gain affects live audio, replay and offline tests. It leaves your microphone, recordings and meter unchanged."},
            {"Transmit gain","Transmit gain","Use the offline test to compare gain across modes. All DMR networks share a level. Set gain between −24 and +6 dB."}
        };
        for(var item:items){
            var block=new JPanel(new BorderLayout(8,6));var body=new JPanel(new BorderLayout());
            var copy=new JTextArea(item[2]);copy.setEditable(false);copy.setLineWrap(true);copy.setWrapStyleWord(true);copy.setRows(4);copy.setColumns(30);copy.setMargin(new Insets(8,12,4,12));
            body.add(copy);body.add(link("Open "+item[1]+"  ›",()->select(item[1])),BorderLayout.SOUTH);body.setVisible(false);
            var toggle=button(item[0]+"  +",()->{body.setVisible(!body.isVisible());topics.revalidate();});
            toggle.addActionListener(e->toggle.setText(item[0]+(body.isVisible()?"  +":"  −")));
            toggle.setHorizontalAlignment(SwingConstants.LEFT);block.add(toggle,BorderLayout.NORTH);block.add(body);topics.add(block);
            watch(search,()->block.setVisible(String.join(" ",item).toLowerCase(Locale.ROOT).contains(search.getText().toLowerCase(Locale.ROOT))));
        }
        pane.add(scroll(topics));return pane;
    }
    static final String[] STEPS={"","Station","Sound","Offline audio test","Push to talk"};
    void goBack(){select(stage==0?"Settings":STEPS[stage]);}
    void updateNavigation(){
        boolean nested=stage>0&&current!=pages.get(STEPS[stage]);
        back.setVisible(stage==0?current!=index:nested);
        back.setText(stage==0?"‹  Settings":"‹  "+STEPS[stage]);
        back.setFocusPainted(true);
        previous.setVisible(stage>1&&!nested);next.setVisible(!nested);
        ui.station.connect.setVisible(stage==0);
    }
    void endGuide(){
        ui.audioTests.endCalibration();
        calibrationDone=false;stage=0;ui.setupOpen=false;wizard.setVisible(false);updateNavigation();
        if(current==ui.audioTests)ui.audioTests.returnLink.setVisible(true);
    }
    void previousStage(){if(stage>1){stage-=2;advance();}}
    void advance(){
        if(stage==4){ui.station.save();endGuide();desk.showPage(0);ui.status("Setup saved · Review your destination");return;}
        stage++;wizard.setVisible(true);
        if(stage==3&&!calibrationDone)ui.audioTests.beginCalibration();
        select(STEPS[stage]);
        step.setText(new String[]{"","1 of 4 · Station","2 of 4 · Sound","3 of 4 · Mic check (optional)","4 of 4 · Transmit access"}[stage]);
        next.setText(stage==4?"Finish":stage==3&&!calibrationDone?"Skip mic check":"Next");
    }
    boolean offerGuide(){
        // Old builds wrote guided for both cancellation and skip. Leave a Home shortcut.
        return !Contact.valid(ui.prefs.get("call","").trim().toUpperCase(Locale.ROOT))
            &&!ui.prefs.getBoolean("guided",false)&&!ui.prefs.getBoolean("setupStarted",false)
            &&!ui.prefs.getBoolean("setupSkipped",false);
    }
    boolean stationForm(JTextField call,JTextField grid){
        var warning=new JLabel(" ");
        warning.setForeground(new Color(0xffb7b0));
        var accept=new JButton("Continue");
        var pane=new JOptionPane(new Object[]{"Call sign",call,"Home grid (optional)",grid,
            "Listen only will be enabled.",warning},JOptionPane.PLAIN_MESSAGE,JOptionPane.DEFAULT_OPTION,
            null,new Object[]{accept,"Cancel"},accept);
        var dialog=pane.createDialog(ui,"Station");
        accept.addActionListener(e->{
            boolean badCall=!Contact.valid(Contacts.upper(call));
            boolean badGrid=!grid.getText().isBlank()&&!Bearing.valid(Contacts.upper(grid));
            call.putClientProperty("JComponent.outline",badCall?"error":null);
            grid.putClientProperty("JComponent.outline",!badCall&&badGrid?"error":null);
            if(!badCall&&!badGrid){pane.setValue(accept);return;}
            warning.setText(badCall?"Enter a call sign with letters and digits.":"Enter a grid like FN20 or leave it blank.");
            dialog.pack();
            var field=badCall?call:grid;field.requestFocusInWindow();field.selectAll();
        });
        dialog.getRootPane().setDefaultButton(accept);
        try{dialog.setVisible(true);return pane.getValue()==accept;}finally{dialog.dispose();}
    }
    void guide(){
        if(ui.session!=null){ui.error(new IllegalStateException("Disconnect before setup."));return;}
        ui.release();ui.setupOpen=true;
        try{
            ui.prefs.putBoolean("setupStarted",true);
            if(JOptionPane.showOptionDialog(ui,"Use your own station identity. Transmit only where authorized.\nReview the destination and listen before transmitting.","Operator acknowledgment",JOptionPane.DEFAULT_OPTION,JOptionPane.PLAIN_MESSAGE,null,new String[]{"I understand","Cancel"},"Cancel")!=0)return;
            int option=JOptionPane.showOptionDialog(ui,"Your existing settings and logbook will be preserved.","Guided setup",0,JOptionPane.PLAIN_MESSAGE,null,new String[]{"Transfer from another device","Start fresh","Skip setup"},"Start fresh");
            if(option==2){ui.prefs.putBoolean("setupSkipped",true);desk.showPage(0);return;}
            if(option==0){DeviceSync.open(ui);return;}if(option!=1)return;
            var call=new JTextField(Contacts.upper(ui.station.call),14);var grid=new JTextField(Contacts.upper(ui.contacts.globe.home));
            if(!stationForm(call,grid))return;
            ui.station.call.setText(Contacts.upper(call));ui.contacts.globe.home.setText(Contacts.upper(grid));
            if(grid.getText().isBlank())ui.prefs.remove("homeGrid");
            ui.station.listen.setSelected(true);ui.station.save();desk.showPage(3);advance();
        }finally{if(stage==0){ui.setupOpen=false;desk.refresh();}}
    }
    void notifications(){
        var enabled=new JCheckBox("Show tray status and connection alerts when minimized",ui.prefs.getBoolean("notify",false));
        var dest=new JCheckBox("Include the destination",ui.prefs.getBoolean("notifyDestination",false));
        if(JOptionPane.showConfirmDialog(ui,new Object[]{enabled,dest},"Radio notifications",JOptionPane.OK_CANCEL_OPTION)==0){
            ui.prefs.putBoolean("notify",enabled.isSelected());ui.prefs.putBoolean("notifyDestination",dest.isSelected());
            ui.syncTray();
        }
    }
}
