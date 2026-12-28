package local.relay.voice;
import java.awt.*;
import java.awt.image.*;
import javax.swing.*;
import java.nio.file.*;
import java.util.*;
import com.formdev.flatlaf.FlatDarkLaf;

public class LayoutCheck {
    static Set<String> warnings=new TreeSet<>();
    static Conduit a;
    static int count;
    static void spaceButton(JButton button){
        assert button.isFocusable()&&button.isEnabled()&&button.isShowing():button.getText();
        for(boolean up:new boolean[]{false,true}){
            var event=new java.awt.event.KeyEvent(button,up?java.awt.event.KeyEvent.KEY_RELEASED:
                java.awt.event.KeyEvent.KEY_PRESSED,System.currentTimeMillis(),0,java.awt.event.KeyEvent.VK_SPACE,' ');
            assert !a.radioKey(event,true,button);
            var key=KeyStroke.getKeyStrokeForEvent(event);
            var action=button.getActionMap().get(button.getInputMap().get(key));
            assert SwingUtilities.notifyAction(action,key,event,button,0):key;
        }
        assert !a.keyHeld&&!a.desk.check.recording&&a.session==null;
    }
    static void reviewTune(ConnectionHistory history,String number,boolean direct){
        boolean[] matched={false};
        SwingUtilities.invokeLater(()->{
            for(var window:a.getOwnedWindows()){
                if(!(window instanceof JDialog d)||!d.isShowing()||!d.getTitle().equals("Direct Tune"))continue;
                try{
                    matched[0]=ParityAuditTest.find(d,JTextField.class).stream().anyMatch(f->f.getText().equals(number))
                        &&ParityAuditTest.find(d,JComboBox.class).stream().anyMatch(b->QuickTune.Mode.BRANDMEISTER.label.equals(b.getSelectedItem()))
                        &&ParityAuditTest.find(d,JCheckBox.class).stream().anyMatch(b->b.getText().startsWith("Private DMR")&&b.isSelected()==direct);
                }finally{d.dispose();}
            }
        });
        history.review.doClick(0);
        assert matched[0]&&a.session==null&&a.station.destination()==3100;
    }
    static void loginFailures()throws Exception{
        var saved=a.saved.getSelectedValue();
        var favorites=new LinkedHashMap<>(a.picks);
        a.selectDestination(3100,QuickTune.Mode.BRANDMEISTER);
        a.setSize(980,680);
        var switching=a.session=new Session(a,true,QuickTune.Mode.BRANDMEISTER);
        switching.link=new Master("N0ABC",1234567,"127.0.0.1",62031,3100,new byte[]{1},switching);
        switching.link.discardUnstarted();switching.active=false;switching.wasOnline=true;
        switching.destination=3100;switching.switching=91;
        a.finished("Switch unconfirmed");
        assert a.recovery!=null&&!a.ptt.isEnabled()&&a.station.destination()==3100;
        capture("failed-switch",true);
        assert a.desk.face.getToolTipText(null).contains("Returning to TG 3100");
        a.connect();
        assert a.session==null&&a.recovery==null&&a.failedLogin==null;
        assert !a.desk.face.getToolTipText(null).contains("TG 91");
        for(var mode:new QuickTune.Mode[]{QuickTune.Mode.TGIF,QuickTune.Mode.FREE,QuickTune.Mode.SYSTEM_X,
                QuickTune.Mode.ADN,QuickTune.Mode.BRANDMEISTER}){
            var network=mode.network==null?Destination.Network.BM:mode.network;
            boolean bm=network==Destination.Network.BM;
            for(boolean timeout:new boolean[]{false,true}){
                var attempt=a.session=new Session(a,true,mode);
                attempt.link=new Master("N0ABC",bm?1234567:123456701,"127.0.0.1",62031,network.group(3100),new byte[]{1},attempt);
                attempt.link.discardUnstarted();
                String reason=timeout?(bm?"Authentication timed out":network.label+" login timed out"):
                    (bm?"Talkgroup request declined • code 929":network.label+" declined login • verify ID, suffix and "+network.label+" key before retrying");
                a.finished(reason);
                assert a.recovery==null&&a.session==null&&a.station.current==QuickTune.Mode.BRANDMEISTER;
                assert a.station.destination()==3100&&favorites.equals(a.picks)&&Objects.equals(saved,a.saved.getSelectedValue());
                String text=a.desk.face.getAccessibleContext().getAccessibleName();
                assert text.contains(network.label+" · TG 3100"):text;
                assert text.contains(timeout?(bm?"Retry Connect":"Retry in Settings"):bm?"Check the talkgroup":"Login declined"):text;
                boolean keyboard=mode==QuickTune.Mode.TGIF&&timeout;
                if(keyboard){
                    a.historyWindow=new ConnectionHistory(a);
                    a.historyWindow.setAutoRequestFocus(false);
                    a.historyWindow.setLocation(-5000,-5000);
                    a.historyWindow.addNotify();
                    spaceButton(a.desk.badge);
                }
                var history=keyboard?a.historyWindow:new ConnectionHistory(a);
                history.refresh();
                assert history.details.getText().contains(network.label+" · TG 3100 · "+reason);
                assert history.review.getText().equals(bm&&!timeout?"Direct Tune":network.label+" settings");
                if(mode==QuickTune.Mode.TGIF)capture(timeout?"tgif-timeout":"tgif-declined",true);
                if(bm&&!timeout){
                    reviewTune(history,"3100",false);
                    assert favorites.equals(a.picks);
                }
                if(keyboard){
                    spaceButton(history.review);
                    assert a.station.current==mode&&a.station.destination()==network.group(3100);
                    assert a.session==null&&a.failedLogin==null&&favorites.equals(a.picks);
                    a.selectDestination(3100,QuickTune.Mode.BRANDMEISTER);
                    a.desk.showPage(0);
                    continue;
                }
                a.station.target.setText("3100");
                assert a.failedLogin==null;
                history.review.doClick(0);assert a.station.current==QuickTune.Mode.BRANDMEISTER;
                history.refresh();assert !history.review.isVisible();history.dispose();
            }
        }
        for(int target:new int[]{7654321,Destination.PRIVATE+7654321,9990}){
            boolean parrot=target==9990;
            var attempt=a.session=new Session(a,true,QuickTune.Mode.BRANDMEISTER);
            attempt.link=new Master("N0ABC",1234567,"127.0.0.1",62031,target,new byte[]{1},attempt,parrot);
            attempt.link.discardUnstarted();
            a.finished("Group subscription timed out");
            var history=new ConnectionHistory(a);history.refresh();
            if(parrot){
                assert !a.failedLogin.tune()&&history.review.getText().equals("BrandMeister settings");
                history.review.doClick(0);
                assert a.station.parrot()&&a.session==null;
                a.selectDestination(3100,QuickTune.Mode.BRANDMEISTER);a.desk.showPage(0);
            }else reviewTune(history,"7654321",Destination.direct(target));
            assert favorites.equals(a.picks);
        }
        System.out.println("PASS Extra large DMR keyboard actions, five networks, same-number direct/group and private Parrot separation");
    }
    static void meterLabels(int scale){
        var source=a.desk.source;
        var levels=source.getParent();
        var bars=((BorderLayout)levels.getLayout()).getLayoutComponent(BorderLayout.CENTER);
        var size=a.getSize();
        String old=source.getText();
        for(int width:new int[]{980,1180}){
            a.setSize(width,680);a.validate();
            var bounds=bars.getBounds();
            for(String mode:new String[]{"RX","MIC","TX","RX"}){
                source.setText(mode);a.validate();
                var fm=source.getFontMetrics(source.getFont());
                var view=SwingUtilities.calculateInnerArea(source,new Rectangle());
                String visible=SwingUtilities.layoutCompoundLabel(source,fm,mode,null,
                    source.getVerticalAlignment(),source.getHorizontalAlignment(),
                    source.getVerticalTextPosition(),source.getHorizontalTextPosition(),
                    view,new Rectangle(),new Rectangle(),source.getIconTextGap());
                assert visible.equals(mode)&&view.height>=fm.getHeight():mode+" "+visible+" "+view+" "+scale;
                assert bounds.width>0&&bounds.equals(bars.getBounds()):bounds;
            }
        }
        source.setText(old);a.setSize(size);a.validate();
        System.out.println("PASS RX/MIC/TX/RX at 980 and 1180, interface size "+scale);
    }
    static void inspect(Container c,String key){
        for(Component k:c.getComponents()){
            if(!k.isVisible()||k instanceof CellRendererPane)continue;
            if(k instanceof JScrollPane scroll&&scroll.getHorizontalScrollBar().isVisible()&&key.contains("Sound"))warnings.add(key+" horizontal scroll");
            if(c instanceof JViewport||k instanceof JViewport||k instanceof JScrollBar){}
            else if(k.getX()+k.getWidth()>c.getWidth()+2||k.getY()+k.getHeight()>c.getHeight()+2||k.getX()<-2||k.getY()<-2)
                warnings.add(key+" overflow "+k.getClass().getSimpleName()+" "+k.getBounds()+" in "+c.getSize());
            String text=k instanceof JLabel l?l.getText():k instanceof AbstractButton b?b.getText():"";
            if(text!=null&&!text.isBlank()&&!text.startsWith("<html")&&k.getPreferredSize().width>k.getWidth()+3)
                warnings.add(key+" "+text+" needs "+k.getPreferredSize().width+" got "+k.getWidth());
            if(k instanceof Container child&&!(k instanceof JComboBox))inspect(child,key);
        }
    }
    static void pttChoices(int scale)throws Exception{
        var settings=a.desk.settings;
        settings.select("Push to talk");
        capture("ptt-choices-"+scale,true);
        var scroll=(JScrollPane)settings.current;
        assert !scroll.getHorizontalScrollBar().isVisible():"PTT controls extend beyond viewport at "+scale;
        int boxes=0,values=0;
        for(var child:a.seconds.getParent().getComponents()){
            if(!(child instanceof JComboBox<?> box))continue;
            var arrow=Arrays.stream(box.getComponents()).filter(c->c instanceof JButton&&c.isVisible())
                .findFirst().orElseThrow();
            var view=scroll.getViewport();
            var bounds=SwingUtilities.convertRectangle(box,arrow.getBounds(),view);
            assert bounds.x>=0&&bounds.getMaxX()<=view.getWidth():bounds;
            var inset=box.getInsets();
            var padding=UIManager.getInsets("ComboBox.padding");
            int width=arrow.getX()-inset.left-(padding==null?0:padding.left+padding.right);
            int height=box.getHeight()-inset.top-inset.bottom;
            var fm=box.getFontMetrics(box.getFont());
            assert box.getFont().getSize2D()>=UIManager.getFont("ComboBox.font").getSize2D()*settings.factor();
            for(int i=0;i<box.getItemCount();i++){
                String text=box.getItemAt(i).toString();
                assert fm.stringWidth(text)<=width&&fm.getHeight()<=height:
                    text+" needs "+fm.stringWidth(text)+"x"+fm.getHeight()+" in "+width+"x"+height;
                values++;
            }
            boxes++;
        }
        assert boxes==3&&values==21;
        System.out.println("PASS "+values+" PTT values at "+settings.factor()+" scale, including arrow clearance");
    }
    static void playbackNotices(Session s)throws Exception{
        var desk=a.desk;
        var entry=s.live;
        var previous=new Journal.Entry("previous","","W1OLD","TG 3100",1,"");
        var original=a.getSize();
        a.setSize(960,650);
        desk.mute();
        s.playback.missing=true;
        a.radio.names.put("K1ABC","Late name");a.radio.refresh();
        var context=desk.face.getAccessibleContext();
        assert context.getAccessibleName().contains("Settings → Sound")&&!a.ptt.isEnabled();
        assert desk.badge.getText().equals("AUDIO PAUSED");
        capture("home-speaker-retry",true);
        s.waitingForPeer=true;desk.refresh();
        assert context.getAccessibleName().startsWith("Checking connection");
        assert context.getAccessibleName().contains("Speaker unavailable")&&!a.ptt.isEnabled();
        assert desk.badge.getToolTipText().contains("Speaker unavailable");
        capture("home-checking-speaker",true);
        s.routeMissing=true;desk.refresh();
        assert context.getAccessibleName().startsWith("Network unavailable");
        assert context.getAccessibleName().contains("Speaker unavailable")&&!a.ptt.isEnabled();
        capture("home-network-speaker",true);
        s.playback.missing=false;desk.refresh();
        assert context.getAccessibleName().startsWith("Network unavailable")&&!context.getAccessibleName().contains("Speaker unavailable");
        assert !desk.badge.getToolTipText().contains("Speaker unavailable")&&!a.ptt.isEnabled();
        s.routeMissing=s.waitingForPeer=s.playback.missing=false;desk.refresh();
        assert context.getAccessibleName().startsWith("Muted · Late name")&&!a.ptt.isEnabled();
        capture("home-muted",true);
        desk.mute();
        assert context.getAccessibleName().startsWith("Receiving")&&a.ptt.isEnabled();
        s.latest=previous;
        desk.replay.doClick(0);
        assert s.skippedThrough==s.stream&&desk.badge.getText().equals("SKIPPED");
        assert context.getAccessibleName().startsWith("Skipped · "+s.speaker);
        s.stream++;desk.refresh();
        var key=new java.awt.event.KeyEvent(a,java.awt.event.KeyEvent.KEY_PRESSED,System.currentTimeMillis(),
            java.awt.event.KeyEvent.ALT_DOWN_MASK,java.awt.event.KeyEvent.VK_S,'s');
        assert a.radioKey(key,true,desk.radio)&&s.skippedThrough==s.stream;
        s.latest=entry;a.radio.refresh();
        assert context.getAccessibleName().startsWith("Skipped · Late name");
        capture("home-skipped",true);
        s.stream++;a.radio.names.remove("K1ABC");a.radio.refresh();
        assert desk.badge.getText().equals("RX")&&context.getAccessibleName().startsWith("Receiving");
        a.setSize(original);a.validate();
    }
    static void capture(String key,boolean save)throws Exception{
        a.setLocation(-5000,-5000);a.invalidate();a.validate();a.desk.revalidate();a.validate();
        a.desk.update.run();a.validate();
        var canvas=new BufferedImage(a.getWidth(),a.getHeight(),BufferedImage.TYPE_INT_RGB);
        var graphics=canvas.createGraphics();a.printAll(graphics);graphics.dispose();
        for(var b:a.desk.nav){
            var in=b.getInsets();
            int room=b.getWidth()-in.left-in.right-b.getIcon().getIconWidth()-b.getIconTextGap();
            int needed=b.getFontMetrics(b.getFont()).stringWidth(b.getText());
            if(needed>room)warnings.add(key+" rail "+b.getText()+" needs "+needed+" got "+room);
        }
        inspect(a.getContentPane(),key);count++;
        if(save)javax.imageio.ImageIO.write(canvas,"png",Path.of("build",key+".png").toFile());
    }
    static void layer(World globe,String name){
        for(var child:globe.layersMenu().getComponents())if(child instanceof JMenuItem item&&name.equals(item.getText())){
            item.doClick(0);return;
        }
        throw new AssertionError(name);
    }
    static void playbackGain(){
        String old=a.speaker;int volume=a.volume;a.volume=100;
        a.speaker="Fixture speaker";a.loadPlaybackGain();assert a.playbackGain==0;
        short[] values={1000,-1000,32767,-32768,0};
        byte[] original=Session.pcm(values,100),saved=original.clone();
        assert java.util.Arrays.equals(original,a.voiceOutput(values));
        for(int index=1;index<Speaker.DB.length;index++){
            a.gainChoice.setSelectedIndex(index);
            var played=a.voiceOutput(original);
            assert java.util.Arrays.equals(played,a.voiceOutput(values));
            var out=java.nio.ByteBuffer.wrap(played).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            assert out.getShort()>1000&&out.getShort()<-1000;
            assert out.getShort()<=31000&&out.getShort()>=-31000&&out.getShort()==0;
        }
        a.volume=0;assert java.util.Arrays.equals(a.voiceOutput(values),new byte[10]);
        assert java.util.Arrays.equals(original,saved);
        a.speaker="Fixture headphones";a.loadPlaybackGain();assert a.playbackGain==0;
        a.speaker="Fixture speaker";a.loadPlaybackGain();assert a.playbackGain==Speaker.DB.length-1;
        a.volume=volume;a.speaker=old;a.loadPlaybackGain();
    }
    static void test()throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest"))throw new AssertionError("Use an isolated profile");
        FlatDarkLaf.setup();Skin.theme();a=new Conduit();playbackGain();a.setLocation(-5000,-5000);a.setVisible(true);
        System.out.println("Java display scale "+a.getGraphicsConfiguration().getDefaultTransform().getScaleX());
        var book=a.contacts;
        assert book.empty.isVisible()&&!book.editContact.isEnabled()&&!book.sendQrz.isEnabled()&&!book.sendWrl.isEnabled();
        book.list.add(LogbookTest.row("K1ABC",1700000000000L));book.refresh();
        book.table.setRowSelectionInterval(0,0);
        assert !book.empty.isVisible()&&book.editContact.isEnabled()&&book.sendQrz.isEnabled()&&book.sendWrl.isEnabled();
        var filter=(JTextField)((BorderLayout)book.getLayout()).getLayoutComponent(BorderLayout.NORTH);
        filter.setText("unmatched");
        assert book.empty.isVisible()&&book.empty.getText().contains("match")&&!book.sendQrz.isEnabled()&&!book.sendWrl.isEnabled();
        filter.setText("");book.list.clear();book.refresh();
        assert book.empty.isVisible()&&book.empty.getText().contains("exchange");
        var eastern=java.time.ZoneId.of("America/New_York");
        a.desk.updateClocks(java.time.Instant.parse("2026-12-18T02:15:09Z"),eastern,false);
        assert a.desk.clocks[0].getText().equals("02:15:09")&&a.desk.zones[0].getText().equals("UTC");
        assert a.desk.clocks[1].getText().equals("21:15:09")&&a.desk.zones[1].getText().equals("Local");
        a.desk.updateClocks(java.time.Instant.parse("2026-07-18T02:15:09Z"),eastern,true);
        assert a.desk.clocks[0].getText().equals("22:15:09")&&a.desk.zones[0].getText().equals("Local");
        assert a.desk.clocks[1].getText().equals("02:15:09")&&a.desk.zones[1].getText().equals("UTC");
        a.setSize(1840,900);a.validate();a.desk.split.setDividerLocation(.35);a.validate();
        var wide=a.desk.recentPane;
        wide.setDividerLocation(wide.getHeight()-350);
        a.contacts.globe.home.setText("FN20");
        a.prefs.putBoolean("liveDirectory",true);
        var samples=new String[][]{{"K1ABC","Alex","Boston, MA, United States","FN42"},{"VK2ABC","Sam","Sydney, NSW, Australia","QF56"},{"G1ABC","Jo","London, England, United Kingdom","IO91"},{"JA1ABC","Kai","Tokyo, Japan","PM95"},{"K2ABC","Lee","",""},{"VA3ABC","Chris","Toronto, ON, Canada","FN03"},{"W1ABC","Max","Portland, ME, United States","FN43"},{"N1ABC","Kim","Providence, RI, United States","FN41"}};
        for(int i=0;i<samples.length;i++){
            var row=samples[i];
            a.prefs.node("callerCache/liveDirectory").put(row[0],row[0]+";"+row[1]+";"+(System.currentTimeMillis()+60000)+";"+row[2]);
            a.prefs.node("callerGrids").put(row[0],row[3]);
            a.journal.rows.add(new Journal.Entry((1700000000000L-i*60000L)+"-demo","",row[0],"TG 91",12+i*9,"","BRANDMEISTER"));
        }
        capture("wide-recent",true);
        var firstLine=wide.lines.getFirst();
        assert firstLine.location.isVisible()&&firstLine.location.getText().startsWith("Boston")&&firstLine.grid.getText().equals("FN42");
        assert firstLine.distance.getText().endsWith(" mi")&&firstLine.duration.getText().equals("12 s");
        assert wide.lines.get(4).distance.getText().equals("—");
        var choices=wide.columnMenu();
        for(int i:new int[]{1,3,5,6})((JCheckBoxMenuItem)choices.getComponent(i)).doClick(0);
        capture("custom-recent",true);
        assert firstLine.location.isVisible()&&firstLine.distance.isVisible()&&!firstLine.time.isVisible();
        assert !firstLine.grid.isVisible()&&!firstLine.duration.isVisible()&&!firstLine.name.getText().contains("TG");
        for(int i:new int[]{0,2,4})((JCheckBoxMenuItem)choices.getComponent(i)).doClick(0);
        assert firstLine.name.getText().equals("K1ABC")&&!firstLine.location.isVisible()&&!firstLine.distance.isVisible();
        ((JMenuItem)choices.getComponent(8)).doClick(0);assert firstLine.time.isVisible()&&firstLine.duration.isVisible();
        a.contacts.globe.miles.doClick(0);wide.refresh();assert firstLine.distance.getText().endsWith(" km");
        a.contacts.globe.miles.doClick(0);
        for(var row:samples){a.prefs.node("callerCache/liveDirectory").remove(row[0]);a.prefs.node("callerGrids").remove(row[0]);}
        a.prefs.remove("liveDirectory");a.contacts.globe.home.setText("");a.prefs.remove("homeGrid");a.journal.rows.clear();
        for(int width:new int[]{980,1180,1500}){
            a.setSize(width,width==980?680:width==1180?790:900);a.validate();
            a.desk.showPage(0);a.validate();a.desk.split.setDividerLocation(.59);
            capture("home"+width,true);
            var pane=a.desk.recentPane;
            for(int n=0;n<28;n++)a.journal.rows.add(new Journal.Entry((1700000000000L-n*60000L)+"-demo","","K"+n+"ABC","TG 3100",10,"","BRANDMEISTER"));
            pane.setDividerLocation(pane.getMinimumDividerLocation());capture("expanded"+width,true);
            int expanded=(int)pane.lines.stream().filter(l->l.name.isVisible()).count();
            assert expanded>3:expanded;
            if(width==980)assert !pane.lines.getFirst().location.isVisible()&&!pane.lines.getFirst().duration.isVisible();
            assert pane.lines.get(3).entry==a.journal.rows.get(3);
            pane.setDividerLocation(pane.getMaximumDividerLocation());capture("collapsed"+width,true);
            assert pane.lines.stream().filter(l->l.name.isVisible()).count()<expanded;
            assert pane.getBottomComponent().getHeight()>=130;
            pane.setDividerLocation(pane.getHeight()-pane.getDividerSize()-174);
            var globe=a.desk.homeGlobe;
            ((JRadioButtonMenuItem)globe.layersMenu().getComponent(1)).doClick(0);
            assert ((JRadioButtonMenuItem)a.contacts.globe.layersMenu().getComponent(1)).isSelected();
            globe.map.lat=39;globe.map.lon=-97;globe.map.zoom=3;
            capture("borders"+width,true);
            assert globe.map.borders!=null&&!globe.map.borders.paths[2].getBounds().isEmpty();
            a.desk.showPage(2);a.tabs.setSelectedComponent(a.contacts.globe);
            var big=a.contacts.globe.map;big.lat=39;big.lon=-97;big.zoom=2.5;
            capture("states"+width,true);assert big.borders!=null;
            ((JRadioButtonMenuItem)a.contacts.globe.layersMenu().getComponent(0)).doClick(0);
            assert !a.prefs.getBoolean("mapBorders",true);
            globe.focusMapped();a.contacts.globe.focusMapped();a.desk.showPage(0);
            a.journal.rows.clear();a.validate();pane.refresh();
            a.prefs.node("syncLabels").put("d91","Long station name ".repeat(5));
            a.desk.refresh();a.desk.fitDestination();
            assert a.desk.destination.getText().endsWith("TG 91");
            capture("long-favorite"+width,width==980);
            a.prefs.node("syncLabels").remove("d91");a.desk.refresh();
            for(int page=1;page<4;page++){
                a.desk.showPage(page);
                var tabs=page==1?a.desk.favorites:a.tabs;
                var settings=a.desk.settings;
                var names=new ArrayList<>(settings.pages.keySet());
                for(int i=0;i<(page==3?names.size():tabs.getTabCount());i++){
                    if(page==3)settings.select(names.get(i));else tabs.setSelectedIndex(i);
                    a.validate();capture("p"+page+"t"+i+"w"+width,width==980);
                    if(page==3&&names.get(i).equals("Station")){
                        int old=a.station.mode.getSelectedIndex();
                        for(int n=0;n<a.station.mode.getItemCount();n++){
                            a.station.mode.setSelectedIndex(n);capture("station"+n+"w"+width,width==980&&n==6);
                        }
                        a.station.mode.setSelectedIndex(old);
                    }
                }
            }
        }
        a.favSearch.setText("3100");assert a.favs.size()==1;a.favSearch.setText("");
        a.saved.setSelectedIndex(1);String moved=a.saved.getSelectedValue();a.moveFavorite(-1);assert a.picks.keySet().iterator().next().equals(moved);
        assert a.prefs.node("favoriteOrder").getInt("d"+a.picks.get(moved),-1)==0;
        a.desk.showPage(2);a.tabs.setSelectedComponent(a.contacts.globe);a.contacts.globe.map.zoom=4;capture("fields",true);
        a.contacts.globe.map.zoom=32;capture("grids",true);
        var sync=new DeviceSync(a);
        sync.setModal(false);sync.setLocation(-5000,-5000);sync.setVisible(true);
        sync.validate();inspect(sync.getContentPane(),"sync-start");
        sync.page("Scan with your phone  ·  N0ABC","In Device sync, choose Receive from another device. Scan this private code within two minutes. Keep it out of screenshots and screen shares.",
            new JLabel(new ImageIcon(DeviceSync.qr("Conduit layout preview only"))),null,null);
        sync.validate();inspect(sync.getContentPane(),"sync-qr");
        var canvas=new BufferedImage(sync.getWidth(),sync.getHeight(),BufferedImage.TYPE_INT_RGB);
        var graphics=canvas.createGraphics();sync.printAll(graphics);graphics.dispose();
        javax.imageio.ImageIO.write(canvas,"png",Path.of("build","sync-qr.png").toFile());
        sync.review(DeviceCopy.decode(DeviceSyncTest.sample(),"N0ABC"));sync.validate();
        inspect(sync.getContentPane(),"sync-review");sync.dispose();count+=3;
        a.desk.showPage(0);a.setSize(980,680);a.validate();a.desk.split.setDividerLocation(.59);
        a.station.mode.setSelectedIndex(QuickTune.Mode.BRANDMEISTER.ordinal());
        a.station.direct.setSelected(false);a.station.target.setText("3100");a.desk.refresh();
        if(!a.desk.connect.getText().contains("TG 3100")||!a.desk.connect.isVisible())throw new AssertionError();
        capture("connect3100",true);
        a.station.mode.setSelectedIndex(QuickTune.Mode.DSTAR.ordinal());
        a.station.target.setText("REF001 C");a.station.call.setText("N0ABC");
        for(boolean locked:new boolean[]{true,false}){
            var session=new Session(a,locked);session.link=a.station.create(session);
            session.online=true;session.latest=new Journal.Entry("1700000000000-test","","K1ABC","REF001 C",1,"");
            a.session=session;a.detail.setText("N0ABC · REF001 C");a.status("Listening");
            assert a.desk.badge.getText().equals(locked?"LISTEN ONLY":"READY");
            session.playback.missing=true;a.desk.refresh();assert a.desk.badge.getText().equals("AUDIO PAUSED");
            session.playback.missing=false;a.desk.refresh();
            if(a.ptt.isEnabled()==locked||a.ptt.isVisible()==locked||a.desk.listenSettings.isVisible()!=locked||!a.desk.log.getText().equals("Log K1ABC  ·  Local only"))throw new AssertionError();
            capture(locked?"receive-only":"ptt-ready",true);
            if(!locked){
                a.accessory.needsRetest=true;a.desk.refresh();
                capture("ptt-retest",true);
                var reconnect=a.accessory.recovery=new Accessory.Recovery("T TID-MIC123456 P"+"A".repeat(64));
                a.desk.refresh();capture("ptt-reconnecting",true);
                reconnect.subscribed=true;
                a.desk.refresh();capture("ptt-reconnected",true);
                a.accessory.recovery=null;
                a.accessory.needsRetest=false;a.desk.refresh();
            }
            if(locked){
                a.desk.listenSettings.doClick(0);
                assert a.desk.page==3&&a.desk.settings.title.getText().equals("Push to talk");
                a.desk.showPage(0);
            }
            session.online=false;session.link.discardUnstarted();a.session=null;
        }
        a.desk.mute();
        assert !a.ptt.isEnabled()&&a.ptt.getText().equals("Unmute to test mic");
        assert a.desk.radio.getAccessibleContext().getAccessibleName().contains("Unmute to test mic");
        assert a.desk.hint.getText().equals("Unmute to test mic");
        a.desk.mute();
        var echoSize=ParityAuditTest.find(a.desk.settings,JComboBox.class).stream()
            .filter(b->b.getItemCount()==3&&"Compact".equals(b.getItemAt(0))).findFirst().orElseThrow();
        int previousSize=echoSize.getSelectedIndex();
        a.station.mode.setSelectedIndex(QuickTune.Mode.ECHOLINK.ordinal());
        a.station.target.setText("123456");
        for(boolean locked:new boolean[]{true,false}){
            var ending=a.session=new Session(a,locked);
            ending.link=new Master("N0ABC",Destination.echoCode("123456"),new byte[0],ending);
            ending.online=true;ending.wasOnline=true;
            a.detail.setText("N0ABC · EL 123456");a.status("Listening");
            assert a.desk.radio.getAccessibleContext().getAccessibleName().contains(locked?"Listen only":"Hold Space to talk");
            ending.latest=ending.live=new Journal.Entry("1700000000000-el","","K1XYZ-R","EL 123456",1,"");
            ending.speaker="K1XYZ-R";ending.stream=1;ending.receivedAt=System.currentTimeMillis();
            ending.link.el.stage=EchoLink.Stage.ENDING;ending.echoMediaEnded();
            a.status(EchoLink.Stage.ENDING.label);
            for(int scale=0;scale<3;scale++){
                echoSize.setSelectedIndex(scale);a.setSize(980,680);a.desk.refresh();
                assert !a.ptt.isEnabled()&&a.desk.badge.getText().equals("SIGNING OUT");
                assert a.desk.radio.getAccessibleContext().getAccessibleName().contains("Signing out");
                assert a.desk.face.getAccessibleContext().getAccessibleName().contains("Waiting for logout confirmation");
                assert a.desk.replay.getText().equals("Replay");
                ending.skipCurrent();assert ending.skippedThrough==0;
                capture("echo-logout-"+locked+"-"+scale,true);
            }
            ending.link.discardUnstarted();a.session=null;
        }
        echoSize.setSelectedIndex(previousSize);
        a.setSize(1180,790);a.validate();a.desk.split.setDividerLocation(.59);
        a.station.mode.setSelectedIndex(QuickTune.Mode.BRANDMEISTER.ordinal());a.station.target.setText("3100");
        a.station.id.setText("3100001");a.station.secret.setText("test-only");a.station.listen.setSelected(false);
        var s=new Session(a,false);s.link=a.station.create(s);s.online=true;a.session=s;a.detail.setText("N0ABC · TG 3100");
        a.setSize(980,680);
        a.desk.refresh();a.validate();
        var levels=a.desk.source.getParent();
        var segments=((BorderLayout)levels.getLayout()).getLayoutComponent(BorderLayout.CENTER);
        var meterBounds=segments.getBounds();
        assert a.desk.source.getText().equals("RX")&&meterBounds.width>0;
        // Match the real group admission path before simulating microphone startup.
        s.link.connected=true;s.link.acknowledge(Master.now());
        assert s.link.unlockGroup(3100,30,true)&&s.link.reserve();
        s.hold.start(TalkHold.Input.TID,System.nanoTime(),30);
        assert s.reserveMicrophone("layout");
        int beforeOpening=count;
        s.captureReserved(30,0,new ReadyCue(ReadyCue.Style.NONE),()->{throw new AssertionError("Unexpected mic open");},()->{
            a.status("Opening microphone");
            assert a.desk.txHistory.getText().equals("MIC")&&a.desk.badge.getText().equals("End PTT");
            assert a.ptt.getText().equals("Release to cancel");
            capture("opening-mic",true);
            assert a.desk.source.getText().equals("MIC")&&meterBounds.equals(segments.getBounds());
            s.hold.stop();
            return new MicGuard(()->1,Master::now);
        },0,()->0,"layout");
        assert count==beforeOpening+1&&!s.transmitting;
        s.link.connected=false;
        s.transmitting=true;a.status("Transmitting");a.validate();
        assert a.desk.source.getText().equals("TX")&&meterBounds.equals(segments.getBounds());
        s.transmitting=false;
        a.setSize(1180,790);a.validate();
        var entry=new Journal.Entry("1700000000000-abc","2026-12-17 18:20:00","3100002","TG 3100",12,"","BRANDMEISTER");
        s.live=s.latest=entry;s.stream=1;s.speaker=entry.caller();s.receivedAt=System.currentTimeMillis()-12000;
        for(int i=0;i<199;i++)s.signal.accept(false,false,i==3?1:0);
        a.status("Receiving  ·  "+entry.caller());a.desk.face.begin(entry.caller());capture("caller-number",true);
        assert a.desk.badge.getText().equals("RX");
        a.prefs.putBoolean("liveDirectory",true);
        a.prefs.node("callerCache/liveDirectory").put(entry.caller(),"K1ABC;Alex;"+(System.currentTimeMillis()+60000));
        a.recordings.setSelected(true);a.journal.addCall(entry,new byte[16000],1);a.recordings.setSelected(false);a.radio.refresh();a.journal.search.setText("K1ABC");assert a.journal.table.getRowCount()==1;
        a.journal.search.setText("3100002");assert a.journal.table.getRowCount()==1;
        a.journal.table.setRowSelectionInterval(0,0);a.radio.names.put("K1ABC","Sam");a.radio.refresh();
        assert a.journal.table.getSelectedRow()==0&&a.journal.label(entry).contains("Sam");
        a.radio.names.remove("K1ABC");a.radio.refresh();a.journal.search.setText("");
        playbackNotices(s);
        assert a.desk.log.getText().equals("Log K1ABC  ·  Local only")&&a.contacts.list.isEmpty():a.desk.log.getText()+" contacts="+a.contacts.list.size();capture("missing-grid",true);
        a.contacts.globe.home.setText("FN20");a.prefs.node("callerGrids").put("K1ABC","JO61VC");
        a.prefs.node("callerCache/liveDirectory").put(entry.caller(),"K1ABC;Alex;"+(System.currentTimeMillis()+60000)+";Dresden, Saxony, Germany");
        var face=a.desk.face;face.caller("K1ABC");assert face.until>Master.now();
        var earth=a.desk.homeGlobe.map;
        var initial=earth.view();long clockNow=System.nanoTime();
        a.desk.trackSpeaker(clockNow);
        assert earth.speaker!=null&&earth.speaker.call().equals("K1ABC")&&earth.view().equals(initial);
        earth.animate(clockNow+260_000_000L);
        assert Math.abs(earth.zoom-initial.zoom()*1.14)<.001;
        earth.animate(clockNow+520_000_000L);
        assert Math.abs(earth.zoom-initial.zoom()*1.28)<.001;
        var frame=new BufferedImage(earth.getWidth(),earth.getHeight(),BufferedImage.TYPE_INT_RGB);
        var pen=frame.createGraphics();
        long first=clockNow-1_200_000_000L;
        earth.render(pen,first);
        assert earth.reveal(first)==0&&earth.drawAt==Long.MIN_VALUE;
        earth.render(pen,first+110_000_000L);
        assert earth.reveal(first+110_000_000L)==.5&&earth.drawAt==Long.MIN_VALUE;
        earth.render(pen,first+220_000_000L);
        assert earth.drawAt==first+220_000_000L;
        earth.render(pen,first+560_000_000L);pen.dispose();
        var line=earth.route("FN20","JO61VC");
        var half=Earth.prefix(line,.5);
        assert line.getP1().distance(earth.cx,earth.cy)<line.getP2().distance(earth.cx,earth.cy);
        assert line.getP2().distance(earth.cx,earth.cy)<Math.min(earth.cx,earth.cy)*.91;
        var xy=new float[2];earth.cam.project(Earth.location("JO61VC"),xy,0);
        assert line.getP1().distance(earth.cx+earth.r*xy[0],earth.cy+earth.r*xy[1])<.01;
        earth.cam.project(Earth.location("FN20"),xy,0);
        assert line.getP2().distance(earth.cx+earth.r*xy[0],earth.cy+earth.r*xy[1])<.01;
        assert half.getP1().equals(line.getP1())&&half.getP2().distance(line.getP2())>10;
        var mini=a.desk.homeGlobe;var large=a.contacts.globe;
        assert mini.receiving.getText().contains(" mi")&&large.receiving.getText().contains(" mi");
        assert mini.distance(new Earth.Speaker("TEST","FN20AA",false)).equals("Same grid");
        layer(mini,"Kilometers (km)");
        assert !a.radio.miles.isSelected()&&mini.receiving.getText().contains(" km")&&large.receiving.getText().contains(" km");
        layer(large,"Show speaker distance");
        assert !mini.receiving.getText().contains(" km")&&large.receiving.getText().contains("JO61VC");
        layer(mini,"Show speaker distance");
        layer(large,"Miles (mi)");
        capture("live-speaker",true);assert mini.receiving.getText().contains("Dresden, Saxony, Germany");
        assert earth.route("FN20","JO61VC")!=null;
        assert earth.route("","JO61VC")==null&&earth.route("FN20","FN20")==null;
        assert earth.pins.values().stream().anyMatch(v->v.contains("Home"));
        var across=Earth.frame("AJ00","RJ90",1.1);
        assert Math.abs(across.lon())>170;
        earth.cam.center(0,180);assert earth.route("FN20","JO61VC")==null;
        assert earth.pins.values().stream().anyMatch(v->v.contains("Receiving K1ABC"));
        assert a.contacts.list.isEmpty();
        s.speaker="";a.desk.trackSpeaker(clockNow+600_000_000L);
        assert mini.idle.isVisible()&&large.range.isVisible()&&!mini.receiving.isVisible();
        assert earth.speaker==null&&earth.visibleAt==Long.MIN_VALUE&&earth.drawAt==Long.MIN_VALUE;
        earth.animate(clockNow+860_000_000L);assert earth.zoom>initial.zoom();
        earth.animate(clockNow+1_120_000_000L);assert earth.view().equals(initial);
        s.speaker=entry.caller();a.desk.trackSpeaker(System.nanoTime());
        var full=a.contacts.globe.map;full.zoom(2);var custom=full.view();
        full.follow(null,System.nanoTime());full.animate(System.nanoTime()+600_000_000L);
        assert full.view().equals(custom);full.zoom(.5);
        earth.animate(System.nanoTime()+600_000_000L);
        a.meter.setValue(16);a.desk.meterText.setText("−16 dBFS");capture("caller-compass",true);
        a.setSize(980,680);a.validate();face.until=0;
        capture("compact-compass",true);assert face.showingLocation()&&face.getHeight()>=42:face.getSize();
        var interfaceSize=ParityAuditTest.find(a.desk.settings,JComboBox.class).stream()
            .filter(b->b.getItemCount()==3&&"Compact".equals(b.getItemAt(0))).findFirst().orElseThrow();
        s.link.traffic(false);
        interfaceSize.setSelectedIndex(2);
        assert !a.ptt.isEnabled()&&a.ptt.getText().equals("Channel busy");
        capture("channel-busy",true);
        s.link.occupiedUntil=0;
        a.desk.mute();
        for(int scale:new int[]{0,1,2}){
            interfaceSize.setSelectedIndex(scale);
            capture("muted-compass-"+scale,true);
            meterLabels(scale);
            assert face.showingLocation()&&face.getAccessibleContext().getAccessibleName().startsWith("Muted");
            if(scale==2)assert mini.receiving.getText().contains("<br>≈ 4,074 mi"):mini.receiving.getText();
            s.playback.missing=true;a.desk.refresh();
            capture("paused-compass-"+scale,true);
            assert face.getAccessibleContext().getAccessibleName().startsWith("Speaker unavailable");
            s.playback.missing=false;a.desk.refresh();
        }
        interfaceSize.setSelectedIndex(0);a.desk.mute();a.validate();
        var callerCache=a.prefs.node("callerCache/liveDirectory");
        String original=callerCache.get(entry.caller(),"");
        assert CityIndex.ready.get()!=null;
        a.prefs.node("callerGrids").remove("K1ABC");
        callerCache.put(entry.caller(),original.replace("Dresden, Saxony, Germany","Oslo, Norway"));
        face.caller("K1ABC");a.desk.trackSpeaker(System.nanoTime());
        assert face.grid.isEmpty()&&face.showingLocation()&&face.city.equals("Oslo, Norway");
        capture("city-compact",true);
        a.setSize(1840,900);a.validate();a.desk.split.setDividerLocation(.35);a.validate();
        earth.animate(System.nanoTime()+600_000_000L);
        capture("city-distance",true);
        assert wide.lines.getFirst().distance.getToolTipText().contains("City estimate");
        a.setSize(980,680);a.validate();a.desk.split.setDividerLocation(.59);a.validate();
        a.prefs.node("callerGrids").put("K1ABC","JO61VC");face.caller("K1ABC");a.desk.trackSpeaker(System.nanoTime());
        callerCache.put(entry.caller(),original.replace("Dresden, Saxony, Germany","Saint-Jean-sur-Richelieu, Quebec, Canada (long location test)"));
        mini.refreshBoth();capture("long-location",false);
        assert mini.receiving.getText().contains("…")&&mini.receiving.getToolTipText().contains("Canada");
        callerCache.put(entry.caller(),original);mini.refreshBoth();
        a.setSize(1180,790);a.validate();
        a.prefs.putBoolean("callerGlobe",true);capture("caller-globe",true);
        a.prefs.putBoolean("liveDirectory",false);a.radio.directory.reset();a.radio.refresh();
        assert a.desk.log.getText().equals("Log 3100002")&&a.journal.label(entry).equals("3100002");
        a.prefs.putBoolean("liveDirectory",true);a.radio.refresh();
        assert a.limit()==180;
        a.prefs.putBoolean("autoDrafts",true);a.contacts.suggest(entry,s.receivedAt);assert a.contacts.drafts.size()==1&&a.contacts.list.isEmpty();
        a.desk.showPage(2);a.tabs.setSelectedIndex(1);assert a.journal.table.getRowCount()==1;capture("recordings",true);
        a.desk.showPage(0);
        face.begin("K1ABC");assert face.until==0;a.prefs.putBoolean("repeatLocation",true);face.begin("K1ABC");assert face.until>Master.now();
        s.offer(new short[160],false);assert s.queue.size()==1;a.desk.replay();assert s.queue.isEmpty();
        s.offer(new short[160],false);assert s.queue.isEmpty();s.stream++;s.offer(new short[160],false);assert s.queue.size()==1;
        for(int i=0;i<31;i++)s.offer(new short[160],false);assert s.drops==2&&RadioSignal.missing(s.signal.snapshot())==1&&RadioSignal.received(s.signal.snapshot())==199;
        s.speaker="";s.transmitting=true;s.stopAt=180;s.hold.start(TalkHold.Input.TID,0,180);a.status("Transmitting");
        Desk.timer(a.desk.hint,61,180,true);capture("tx-timer",true);
        a.desk.showPage(1);a.desk.showPage(2);a.release(TalkHold.Input.SPACE);assert s.hold.live(61_000_000_000L);
        assert a.desk.txHistory.isVisible()&&a.desk.badge.getText().equals("End PTT");
        a.desk.settings.select("Bluetooth PTT");assert !s.hold.live(61_000_000_001L);
        s.link.discardUnstarted();s.wasOnline=true;s.transmitting=s.online=false;
        a.desk.muted=true;a.finished("Master stopped responding");assert a.recovery!=null;
        assert a.desk.badge.getText().equals("RETRY 3 s")&&a.desk.network.getText().equals("Cancel retry");
        assert !a.desk.txHistory.isVisible()&&!a.ptt.isEnabled();
        for(int n=2;n>0;n--){a.desk.retryBadge(a.retryAt-n*1_000_000_000L);assert a.desk.badge.getText().equals("RETRY "+n+" s");}
        a.retryAt=System.nanoTime();a.desk.retryBadge(a.retryAt);
        assert a.desk.badge.getText().equals("CHECKING")&&!a.ptt.isEnabled();
        capture("checking-network",true);
        a.waitingForRoute=true;a.status("Waiting for network");
        assert a.desk.badge.getText().equals("NO ROUTE")&&!a.ptt.isEnabled();
        assert a.desk.network.getText().equals("Cancel retry")&&a.ptt.getText().equals("Waiting for network");
        assert a.desk.feedback.getText().equals("Retry paused");
        a.desk.showPage(0);
        capture("waiting-for-network",true);
        a.desk.network.doClick(0);assert a.recovery==null&&a.session==null&&a.desk.badge.getText().equals("OFFLINE");
        a.desk.muted=false;
        a.session=s;a.finished("Login declined");assert a.recovery==null;
        a.session=null;a.station.secret.setText("");a.finished("Disconnected");
        interfaceSize.setSelectedIndex(2);
        loginFailures();
        interfaceSize.setSelectedIndex(0);
        a.station.target.setText("PARROT");assert a.station.parrot()&&a.desk.connect.getText().contains("Private Parrot");
        a.station.target.setText("9990");assert !a.station.parrot()&&!a.desk.connect.getText().contains("Parrot");
        a.station.target.setText("3100");
        a.desk.showPage(3);a.desk.settings.select("Settings");
        for(var c:a.desk.settings.groups.getComponents()){var b=(JButton)c;b.doClick(0);capture("index-"+b.getText(),true);}
        a.setupOpen=true;
        for(int i=1;i<=4;i++){a.desk.settings.advance();capture("guided-"+i,true);}
        a.desk.settings.endGuide();
        pttChoices(0);
        for(int scale=1;scale<=2;scale++){
            a.setSize(980,680);
            var size=ParityAuditTest.find(a.desk.settings,JComboBox.class).stream()
                .filter(b->b.getItemCount()==3&&"Compact".equals(b.getItemAt(0))).findFirst().orElseThrow();
            size.setSelectedIndex(scale);
            assert a.prefs.getInt("interfaceSize",-1)==scale;
            pttChoices(scale);
            assert a.desk.connect.getFont().getSize2D()>=20*a.desk.settings.factor();
            var guide=a.desk.settings;
            guide.select("Settings");guide.searchSettings.setText("speaker");capture("search-Sound-"+scale,true);
            guide.searchSettings.setText("");a.setupOpen=true;
            guide.advance();capture("station-guide-"+scale,false);
            guide.advance();guide.setSelectedComponent(a.audioTests);capture("guided-test-"+scale,true);
            for(var label:new JLabel[]{a.audioTests.state,a.audioTests.detail,a.audioTests.duration})
                assert label.getHeight()>=label.getPreferredSize().height:label.getText()+" "+label.getSize();
            guide.back.doClick(0);assert guide.stage==2;guide.previous.doClick(0);assert guide.stage==1;
            guide.advance();guide.advance();capture("mic-guide-"+scale,false);guide.advance();capture("ptt-guide-"+scale,false);guide.endGuide();
            for(String name:a.desk.settings.pages.keySet()){a.desk.settings.select(name);capture("scale"+scale+name,name.equals("Sound"));}
            guide.select("Bluetooth PTT");
            var picker=a.accessory.devices;
            for(String choice:new String[]{"T TID-MIC123456 P"+"A".repeat(64),"A ASB123456 R001122334455"}){
                picker.addItem(choice);picker.setSelectedItem(choice);
                capture("button-picker-"+scale+"-"+choice.charAt(0),true);
                var label=picker.getRenderer().getListCellRendererComponent(new JList<String>(),choice,-1,false,false);
                label.setFont(picker.getFont());
                assert label.getPreferredSize().width+42<=picker.getWidth():Accessory.deviceLabel(choice)+" "+picker.getWidth();
            }
            picker.removeAllItems();
        }
        a.desk.showPage(0);a.desk.split.setDividerLocation(.59);capture("large-home",true);
        Conduit.profile.removeNode();
        warnings.forEach(System.out::println);System.out.println(count+" layouts, "+warnings.size()+" warnings");if(!warnings.isEmpty())throw new AssertionError("Layout warnings");
    }
    public static void main(String[] args){
        System.loadLibrary("relay");
        SwingUtilities.invokeLater(()->{try{test();System.exit(0);}catch(Throwable t){t.printStackTrace();System.exit(1);}});
    }
}
