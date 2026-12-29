package local.relay.voice;

import java.awt.*;
import java.awt.geom.*;
import java.util.*;
import javax.swing.*;
import static local.relay.voice.Conduit.*;

final class RadioFace extends JComponent {
    final Conduit app;
    String grid="",call="";boolean approximate;
    // Display point only. Grid lookup, logging and sync must keep using grid.
    String displayPoint="",city="";
    final GridLookup grids=new GridLookup(this);
    final Set<String> seen=new HashSet<>();
    long until;Session connection;Earth globe;
    RadioFace(Conduit app)throws Exception{
        this.app=app;
        app.state.addPropertyChangeListener("text",e->repaint());
        app.detail.addPropertyChangeListener("text",e->repaint());
        globe=new Earth(app.contacts.globe);
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        addMouseListener(new java.awt.event.MouseAdapter(){public void mouseClicked(java.awt.event.MouseEvent e){
            if(app.recovery!=null)app.history();
            else if(app.session!=null)app.radio.callerMenu(app.session.latest);
            else if(app.failedLogin!=null)app.history();
        }});
        setToolTipText("");
    }
    String gridFor(String who){
        if(!Contact.valid(who))return "";
        String saved=app.prefs.node("callerGrids").get(who,"");if(Bearing.valid(saved))return saved;
        if(app.prefs.getBoolean("starGrid",false)){
            String position=app.prefs.node("starPositions").get(who,"");if(Bearing.valid(position))return position;
        }
        String mine=Contacts.upper(app.station.call);
        String best="";
        for(var o:app.contacts.list)if(mine.equals(o.optString("mine"))&&who.equals(o.optString("peer"))){
            String value=o.optString("grid");
            if(Bearing.valid(value)&&value.length()>best.length())best=value;
        }
        return best;
    }
    void editGrid(String who){
        if(!Contact.valid(who))return;
        var field=new JTextField(gridFor(who),8);
        String estimate=grids.estimate(who);
        var result=new JLabel(estimate.isEmpty()?"Directory locations are approximate":"Approximate grid   ≈ "+estimate);
        var lookup=button("Look up grid for "+who,()->{
            result.setText("Looking up "+who+"…");grids.manual(who,result::setText);
        });
        if(JOptionPane.showConfirmDialog(app,new Object[]{"Grid for "+who+" · blank removes override",field,result,lookup},"Caller grid",JOptionPane.OK_CANCEL_OPTION)!=0)return;
        String value=Contacts.upper(field);
        if(!value.isEmpty()&&!Bearing.valid(value)){app.error(new IllegalArgumentException("Enter a four or six character grid."));return;}
        if(value.isEmpty())app.prefs.node("callerGrids").remove(who);else app.prefs.node("callerGrids").put(who,value);
        if(who.equals(call)){seen.remove(who);call="";caller(who);}
        app.repaint();
    }
    void begin(String who){
        if(connection!=app.session){connection=app.session;seen.clear();grids.reset();}
        call="";until=0;caller(who);grids.automatic(who);
    }
    void caller(String who){
        boolean upgrade=approximate&&who.equals(call)&&Master.now()<until;
        String next=gridFor(who);
        approximate=next.isEmpty();if(approximate)next=grids.estimate(who);
        boolean changed=!who.equals(call)||!next.equals(grid);
        call=who;grid=next;
        if(changed){
            displayPoint=city="";until=0;
            if(Bearing.valid(grid))display(grid,"",upgrade);
        }
        if(grid.isEmpty()&&receiving())updateCity(connection.latest);
        repaint();
    }
    void updateCity(Journal.Entry entry){
        String hint=grids.cityHint(call,entry);
        String point=CityIndex.projection(hint);
        if(!point.equals(displayPoint)||!point.isEmpty()&&!hint.equals(city)){
            display(point,point.isEmpty()?"":hint,Master.now()<until);
            repaint();
        }
    }
    void display(String point,String hint,boolean upgrade){
        displayPoint=point;city=hint;until=0;
        if(!Bearing.valid(point))return;
        if(seen.add(call)||upgrade||app.prefs.getBoolean("repeatLocation",false))
            until=Master.now()+1000L*app.prefs.getInt("locationSeconds",4);
        var p=new Bearing(point);globe.lat=p.lat;globe.lon=p.lon;globe.onlyGrid=point;
    }
    void configure(){
        var home=new JTextField(Contacts.upper(app.contacts.globe.home));
        var peer=new JTextField(Contact.valid(call)?call:"N0ABC");
        var preview=new JLabel();var target=new JTextField(grid.isEmpty()?"JO61VC":grid);
        var style=new JComboBox<>(new String[]{"Compass","Globe"});style.setSelectedIndex(app.prefs.getBoolean("callerGlobe",false)?1:0);
        var repeat=new JComboBox<>(new String[]{"First call per connection","Every transmission · timed","Follow live speaker"});
        repeat.setSelectedIndex(app.prefs.getBoolean("followSpeaker",true)?2:app.prefs.getBoolean("repeatLocation",false)?1:0);
        var seconds=new JComboBox<>(new Integer[]{2,4,8});seconds.setSelectedItem(app.prefs.getInt("locationSeconds",4));
        seconds.setEnabled(repeat.getSelectedIndex()!=2);
        repeat.addActionListener(e->seconds.setEnabled(repeat.getSelectedIndex()!=2));
        var enabled=new JCheckBox("Show location in the radio panel",app.radio.compass.isSelected());
        var hamdb=new JCheckBox("HamDB lookup · send heard call signs for location",grids.callerLookup());
        var star=new JCheckBox("Use received D-STAR positions",app.prefs.getBoolean("starGrid",false));
        var units=new JComboBox<>(new String[]{"Miles","Kilometers"});units.setSelectedIndex(app.radio.miles.isSelected()?0:1);
        var status=new JLabel();
        Runnable update=()->{
            String a=Contacts.upper(home),b=Contacts.upper(target);
            status.setText(!enabled.isSelected()?"Radio panel location is off":Bearing.valid(a)?"Ready · "+a:
                style.getSelectedIndex()==1?"Globe ready · add My grid for distance":"Enter My grid for direction and distance");
            preview.setText(!Bearing.valid(b)?"Enter a valid caller grid":!Bearing.valid(a)?"My grid needed for direction and distance":Bearing.summary(a,b,units.getSelectedIndex()==0));
        };
        enabled.addActionListener(e->update.run());style.addActionListener(e->update.run());
        watch(home,update);watch(target,update);units.addActionListener(e->update.run());update.run();
        var tabs=new JTabbedPane();
        var display=new JPanel(new GridLayout(0,1,0,4));
        display.add(status);
        for(Component c:new Component[]{enabled,new JLabel("My grid"),home,style,repeat,new JLabel("Display time (seconds)"),seconds,units,star,hamdb,new JLabel("Logbook lookup is separate under Globe → Layers.")})display.add(c);
        var tools=new JPanel(new GridLayout(0,1,0,4));
        for(Component c:new Component[]{new JLabel("Offline preview · sample caller grid"),target,preview,new JLabel("Edit a station by call sign"),peer,button("Edit caller grid",()->editGrid(Contacts.upper(peer)))})tools.add(c);
        var scroll=new JScrollPane(display);
        scroll.getVerticalScrollBar().setUnitIncrement(20);
        var size=display.getPreferredSize();
        scroll.setPreferredSize(new Dimension(size.width+30,Math.min(size.height+6,Math.max(220,GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds().height-230))));
        tabs.addTab("Caller location",scroll);tabs.addTab("Preview and edit",tools);
        if(JOptionPane.showConfirmDialog(app,tabs,"Caller compass",JOptionPane.OK_CANCEL_OPTION,JOptionPane.PLAIN_MESSAGE)!=0)return;
        if(!home.getText().isBlank()&&!Bearing.valid(Contacts.upper(home))){app.error(new IllegalArgumentException("Invalid home grid"));return;}
        if(!Contacts.upper(home).equals(Contacts.upper(app.contacts.globe.home)))app.contacts.globe.home.setText(Contacts.upper(home));
        if(home.getText().isBlank())app.prefs.remove("homeGrid");
        if((units.getSelectedIndex()==0)!=app.radio.miles.isSelected())app.radio.miles.doClick();
        app.prefs.putBoolean("starGrid",star.isSelected());
        if(hamdb.isSelected()!=grids.callerLookup())grids.reset();
        app.prefs.putBoolean("callerHamDB",hamdb.isSelected());
        app.prefs.putBoolean("callerGlobe",style.getSelectedIndex()==1);
        app.prefs.putBoolean("followSpeaker",repeat.getSelectedIndex()==2);
        if(repeat.getSelectedIndex()!=2)app.prefs.putBoolean("repeatLocation",repeat.getSelectedIndex()==1);
        app.prefs.putInt("locationSeconds",(Integer)seconds.getSelectedItem());caller(call);
        if(enabled.isSelected()!=app.radio.compass.isSelected())app.radio.compass.doClick();
        else refreshLocation();
    }
    void setLookup(boolean enabled){
        if(enabled==app.prefs.getBoolean("hamdb",false))return;
        app.prefs.putBoolean("callerHamDB",grids.callerLookup());
        grids.reset();
        app.prefs.putBoolean("hamdb",enabled);
    }
    record Notice(String title,String detail,String prefix){
        Notice(String title,String detail){this(title,detail,"");}
    }
    private Notice notice;
    private Notice playbackNotice(){
        var s=app.session;
        if(s==null)return app.failedLogin==null?null:app.failedLogin.notice();
        if(app.recovery==null&&s.signingOut())
            return new Notice(EchoLink.Stage.ENDING.label,"Waiting for logout confirmation");
        if(app.recovery!=null&&!s.failedSwitch.isEmpty()){
            String confirmed=s.link.target();
            String detail=app.waitingForRoute?"Waiting for network · "+confirmed:"Returning to "+confirmed;
            return new Notice(s.failedSwitch+" failed",detail+"  ›");
        }
        if(!s.online||s.transmitting||s.switching!=0||app.recovery!=null)return null;
        if(s.routePaused()){
            String warning=s.speakerWarning();
            String reason=s.routeWarning();
            if(!warning.isEmpty())return new Notice(reason,warning+" · PTT paused");
            if(s.unverifiedRoute())return new Notice(reason,"Retrying · PTT paused");
            return new Notice(reason,s.routeMissing?"Check your connection · PTT paused":"Waiting for a fresh radio reply");
        }
        if(s.playback.missing)return new Notice("Speaker unavailable","Retrying · Check Settings → Sound");
        if(s.playback.changing())return new Notice("Changing speaker","PTT resumes when audio is ready");
        if(s.speaker.isEmpty())return null;
        String who=s.latest!=null&&s.latest==s.live?app.radio.display(s.latest):s.speaker;
        if(s.stream<=s.skippedThrough)return new Notice("Skipped · "+who,
            app.desk.muted?"Unmute for the next call":s.silent?"Radio companion mode":"Audio resumes with the next call");
        if(s.silent)return new Notice("Silent RX · "+who,"Radio companion mode","Silent RX");
        if(app.desk.muted)return new Notice("Muted · "+who,"Select Unmute to hear the call","Muted");
        return null;
    }
    void refreshNotice(){
        var next=playbackNotice();
        if(!Objects.equals(notice,next)){notice=next;repaint();}
        getAccessibleContext().setAccessibleName(getToolTipText(null));
    }
    @Override public javax.accessibility.AccessibleContext getAccessibleContext(){
        if(accessibleContext==null)accessibleContext=new AccessibleJComponent(){};
        return accessibleContext;
    }
    public String getToolTipText(java.awt.event.MouseEvent e){
        if(notice!=null)return notice.title+"  •  "+notice.detail;
        return app.state.getToolTipText()+"  •  "+app.detail.getText();
    }
    static void centered(Graphics2D g,String text,int x,int y,int width,int size,Color color){
        if(text==null||width<5)return;
        Font f=new Font("Segoe UI",Font.BOLD,size);
        while(size>13&&g.getFontMetrics(f).stringWidth(text)>width)f=f.deriveFont((float)--size);
        g.setFont(f);g.setColor(color);FontMetrics fm=g.getFontMetrics();
        if(fm.stringWidth(text)>width){
            int l=text.length();while(l>0&&fm.stringWidth(text.substring(0,l)+"…")>width)l--;
            text=text.substring(0,l)+"…";
        }
        g.drawString(text,x-fm.stringWidth(text)/2,y+(fm.getAscent()-fm.getDescent())/2);
    }
    boolean globeEnabled(){return app.prefs.getBoolean("globeSpeaker",true);}
    boolean needsLocation(){return app.radio.compass.isSelected()||globeEnabled();}
    boolean receiving(){
        var s=app.session;
        return s!=null&&s==connection&&s.active&&s.online&&!s.transmitting&&!s.speaker.isEmpty()
            &&s.stream>s.skippedThrough&&s.latest!=null&&s.latest==s.live;
    }
    void refreshLocation(){
        if(!needsLocation())grids.reset();
        else if(receiving()){
            caller(app.radio.resolve(connection.latest));
            grids.automatic(call);
        }
        app.desk.trackSpeaker(System.nanoTime());
        repaint();
    }
    boolean showingLocation(){
        if(!app.radio.compass.isSelected()||!Bearing.valid(displayPoint)||call.isEmpty())return false;
        if(!app.prefs.getBoolean("followSpeaker",true))return Master.now()<until;
        return receiving()&&call.equals(app.radio.resolve(connection.latest));
    }
    protected void paintComponent(Graphics raw){
        Graphics2D g=(Graphics2D)raw.create();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        int w=getWidth(),h=getHeight(),x=w/2,y=h/2;
        if(notice!=null&&(notice.prefix.isEmpty()||!showingLocation()||h<42||w<240)){
            int offset=h<38?0:Math.min(17,h/4);
            centered(g,notice.title,x,y-offset,w-8,offset<12?15:21,Skin.WHITE);
            if(offset>0)centered(g,notice.detail,x,y+offset,w-8,15,MINT);
            g.dispose();return;
        }
        String home=Contacts.upper(app.contacts.globe.home);
        var s=app.session;boolean rx=s!=null&&!s.signingOut()&&s.latest!=null&&app.state.getText().startsWith("Receiving");
        boolean earth=app.prefs.getBoolean("callerGlobe",false);
        boolean show=s!=null&&!s.signingOut()&&!s.transmitting&&s.latest!=null&&showingLocation()&&(rx||app.prefs.getBoolean("followSpeaker",true));
        boolean bearing=show&&(earth||Bearing.valid(home))&&h>=42&&w>=240;
        String location=city.isEmpty()?(approximate?"≈ ":"")+grid:"City estimate";
        String summary=show&&Bearing.valid(home)?Bearing.summary(home,displayPoint,app.radio.miles.isSelected()):"Set My grid for distance";
        String sub=app.detail.getText();
        if(s!=null&&s.transmitting)sub=s.openingMic()?"No voice sent yet":s.link.target()+" · Release to finish";
        if(rx){
            if(!Contact.valid(call)&&CallerDirectory.numeric(s.latest.lookup()))sub=app.radio.directory.reason(app.radio.key(s.latest))+" · Look up caller IDs  ›";
            else if(app.radio.compass.isSelected()&&displayPoint.isEmpty())sub="Caller grid missing · Look up or enter  ›";
            else if(show)sub=location+" · "+summary;
            else sub=call+" · Caller options  ›";
        }
        String title=(notice==null?app.state.getText():notice.title)+(rx?"  ·  "+Math.max(0,(System.currentTimeMillis()-s.receivedAt)/1000)+" s":"");
        if(notice!=null)sub=notice.detail;
        boolean compact=bearing&&(h<96||w<300);
        if(!compact)centered(g,title,x,y-(bearing?34:Math.min(19,h/5)),w-8,21,app.state.getText().equals("Transmitting")?new Color(0xffb65e):Skin.WHITE);
        if(bearing){
            double heading=Bearing.valid(home)?Bearing.path(home,displayPoint)[0]:Double.NaN;
            int center=compact?x+33:x+37,room=compact?w-76:w-100;
            String id=call+" · "+location;
            if(compact)id=(notice==null?"RX":notice.prefix)+" · "+id+" · "+Math.max(0,(System.currentTimeMillis()-s.receivedAt)/1000)+" s";
            centered(g,id,center,y+(compact?-10:4),room,compact?16:18,Skin.WHITE);
            centered(g,summary,center,y+(compact?10:28),room,compact?15:16,MINT);
            g.translate(compact?34:x-100,compact?y:y+15);
            if(compact){double scale=Math.min(1,(h-4)/(earth?66.0:56.0));g.scale(scale,scale);}
            if(earth){globe.setSize(66,66);var canvas=g.create(-33,-33,66,66);globe.paint(canvas);canvas.dispose();g.dispose();return;}
            g.setColor(new Color(0x0c202e));g.fillOval(-27,-27,54,54);
            for(int i=0;i<32;i++){g.setColor(i==0?MINT:MUTED);g.drawLine(0,-26,0,i%4==0?-21:-24);g.rotate(Math.PI/16);}
            if(Double.isFinite(heading)){
                g.rotate(Math.toRadians(heading));g.setColor(MINT);
                g.fillPolygon(new int[]{0,10,0,-10},new int[]{-19,15,9,15},4);
            }
        }else centered(g,sub,x,y+Math.min(19,h/5),w-8,15,MUTED);
        g.dispose();
    }
}
