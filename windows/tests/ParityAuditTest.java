package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.*;
import org.json.JSONObject;

// No network workers, real profiles, physical input, or remote logbook operations.
public class ParityAuditTest {
    static Conduit a;
    static KeyEvent key(int code){
        return new KeyEvent(a,KeyEvent.KEY_PRESSED,System.currentTimeMillis(),code==KeyEvent.VK_SPACE?0:KeyEvent.ALT_DOWN_MASK,code,KeyEvent.CHAR_UNDEFINED);
    }
    static <T> List<T> find(Container root,Class<T> type){
        var result=new ArrayList<T>();
        for(Component c:root.getComponents()){
            if(type.isInstance(c))result.add(type.cast(c));
            if(c instanceof Container child&&!(c instanceof JComboBox))result.addAll(find(child,type));
        }
        return result;
    }
    static JButton button(Container root,String text){
        return find(root,JButton.class).stream().filter(b->b.getText()!=null&&b.getText().startsWith(text))
            .findFirst().orElseThrow(()->new AssertionError(text));
    }
    static void dialog(Runnable open,Consumer<JDialog> action){
        Throwable[] failure={null};boolean[] handled={false};
        var existing=java.util.Arrays.stream(Window.getWindows()).filter(Window::isShowing).toList();
        Timer timer=new Timer(30,null);
        timer.addActionListener(e->{
            for(Window w:Window.getWindows())if(w instanceof JDialog d&&d.isShowing()&&d.isModal()&&!existing.contains(w)){
                timer.stop();handled[0]=true;
                try{action.accept(d);}catch(Throwable problem){failure[0]=problem;}finally{d.dispose();}
                break;
            }
        });
        timer.start();try{open.run();}finally{timer.stop();}
        if(failure[0]!=null)throw new AssertionError(failure[0]);
        assert handled[0];
    }
    static void names(){
        a.radio.names.remove("K1ABC");
        dialog(a.radio::preferred,d->{
            var list=find(d,JList.class).getFirst();
            var search=find(d,JTextField.class).getFirst();
            for(String action:List.of("Add","Edit")){
                dialog(()->button(d,action).doClick(0),edit->{
                    var fields=find(edit,JTextField.class);
                    if(action.equals("Add"))fields.getFirst().setText("K1ABC");
                    else assert fields.getFirst().getText().equals("K1ABC");
                    fields.get(1).setText(action.equals("Add")?"Sam":"Pat");
                    find(edit,JOptionPane.class).getFirst().setValue(JOptionPane.OK_OPTION);
                });
                search.setText(action.equals("Add")?"sam":"pat");
                assert list.getModel().getSize()==1;list.setSelectedIndex(0);
            }
            dialog(()->button(d,"Remove").doClick(0),confirm->find(confirm,JOptionPane.class).getFirst().setValue(JOptionPane.YES_OPTION));
            assert list.getModel().getSize()==0;
        });
        assert a.radio.names.get("K1ABC",null)==null;
        System.out.println("PASS preferred name add, search, edit, confirmed removal");
    }
    static void holds()throws Exception{
        a.station.target.setText("91");a.station.id.setText("3100001");a.station.secret.setText("fixture");
        var audio=new Session(a,true);audio.link=a.station.create(audio);audio.stream=1;
        try{
            assert a.leveling;
            short[] loud=new short[480],quiet=new short[480];
            for(int i=0;i<480;i++){
                loud[i]=(short)(20000*Math.sin(i*Math.PI/30));quiet[i]=(short)(loud[i]/20);
            }
            for(int n=0;n<10;n++)audio.offer(loud,false);
            var pending=audio.queue.peek();int peak=audio.signal.highest;
            a.level.doClick(0);assert !a.leveling;
            audio.offer(quiet,false);assert audio.queue.peek()==pending;
            assert audio.signal.highest==peak&&RadioSignal.original(audio.signal.averages())<1000;
            assert RadioSignal.original(audio.signal.averages())==RadioSignal.leveled(audio.signal.averages());
            while(audio.queue.size()>1)audio.queue.remove();
            assert java.util.Arrays.equals(audio.queue.remove().samples(),quiet);
            a.level.doClick(0);assert a.leveling;
            audio.offer(quiet,false);
            // Past the DMR opening ramp, a fresh leveler feeds the fixed -0.2 dB playback trim.
            assert audio.mode==QuickTune.Mode.BRANDMEISTER;
            var expectedQuiet=new ReceiveLevel().apply(quiet);
            for(int i=0;i<expectedQuiet.length;i++)expectedQuiet[i]=(short)Math.round(expectedQuiet[i]*0.97723722);
            assert java.util.Arrays.equals(audio.queue.remove().samples(),expectedQuiet);
            var reference=new RadioSignal();Session.measure(reference,new ReceiveLevel(),quiet,true,false);
            assert audio.signal.averages()==reference.averages()&&audio.signal.callAverages()==reference.averages();
            System.out.println("PASS level bypass and fresh gain on mid-call re-enable");
        }finally{audio.link.discardUnstarted();}
        var s=new Session(a,false);s.link=a.station.create(s);a.session=s;s.online=true;
        assert s.transmitLimit()==180;
        a.setupOpen=true;assert !a.canTune();
        s.talk(TalkHold.Input.GLOBAL);assert !s.transmitting;a.setupOpen=false;
        a.accessory.testing=true;
        a.accessory.event(a.accessory.generation,true,true);a.accessory.event(a.accessory.generation,false,true);
        assert !s.transmitting&&a.accessory.downs==1&&a.accessory.ups==1;
        for(int mode:new int[]{0,1,2}){
            a.prefs.putInt("screenPTT",mode);a.desk.refresh();
            assert a.ptt.isVisible()==(mode!=2);
        }
        a.prefs.putInt("screenPTT",0);
        a.desk.history();
        try{
            assert a.historyWindow.isShowing()&&!a.historyWindow.isModal();
            var report=a.historyWindow.details.getText();
            assert report.contains("TG 91")&&report.contains("Last failure")&&report.contains("Recent events"):report;
            s.waitingForPeer=true;a.historyWindow.refresh();
            assert a.historyWindow.state.getText().equals("Checking route");
            s.waitingForPeer=false;
        }finally{a.historyWindow.dispose();}
        for(int i=0;i<39;i++)s.signal.accept(false,false,i==0?1:0);
        s.signal.filled(480);s.signal.underruns=6;
        s.startStats();
        var speech=new short[160];java.util.Arrays.fill(speech,(short)1024);
        s.signal.receivedAudio(speech,speech,0,160);
        for(int i=0;i<78;i++)s.signal.accept(false,false,i==0?2:0);
        s.signal.filled(960);s.signal.underruns+=4;
        String last=s.lastStats(5);
        assert last.contains("2.5% loss")&&last.contains("120 ms filled")&&last.contains("Underruns 4"):last;
        a.desk.lastReceive.put(s.mode,last);
        dialog(a.desk::statistics,d->{
            var labels=find(d,JLabel.class).stream().map(JLabel::getText).toList().toString();
            assert labels.contains("Last call    -30 dBFS before")&&labels.contains("-30 dBFS after"):labels;
            for(String field:List.of("This connection","Startup buffer target","2.5%","Received    117","Missing    3","Active speech","Full-scale","underruns    10","180 ms","Queue drops","Output","Last completed call per mode"))
                assert labels.contains(field):labels;
        });
        // The modal stats dialog processes the queued accessory UI events.
        assert a.accessory.count.getText().contains("Presses 1")&&a.accessory.count.getText().contains("Releases 1");
        a.desk.lastReceive.clear();
        s.latest=new Journal.Entry("1700000000000-abc","2026-01-01 01:30:00","K1ABC","TG 91",1,"","BRANDMEISTER");
        s.live=s.latest;s.speaker="K1ABC";s.stream=1;
        s.offer(new short[480],false);
        var first=s.queue.element();
        var window=new Session.LiveWindow(first.arrival().suspended());
        assert first.arrival().millis()<=first.queuedAt()/1_000_000L;
        assert !window.take(first,first.arrival().millis()+1200,first.arrival().suspended());
        assert s.clip.size()==960;
        assert s.waitNanos(first,first.queuedAt())==100_000_000L;
        assert s.initialWaitNanos(first,first.queuedAt()+60_000_000L)==40_000_000L;
        dialog(a.desk::statistics,d->{
            var timing=find(d,JLabel.class).stream().filter(l->l.getText()!=null&&l.getText().contains("Initial wait")).findFirst().orElseThrow();
            assert timing.getText().equals("Startup buffer target    100 ms    ·    Initial wait    40 ms");
            assert timing.getWidth()>=timing.getPreferredSize().width:"Receive timing clipped";
        });
        assert s.waitNanos(first,first.queuedAt()+110_000_000L)==0;
        s.speaker="";assert s.waitNanos(first,first.queuedAt())==0;s.speaker="K1ABC";
        assert Session.nextTarget(100,100,0,true)==140;
        assert Session.nextTarget(100,140,0,false)==120;
        assert Session.nextTarget(100,100,121,true)==220;
        assert Session.nextTarget(100,220,240,true)==240;
        assert Session.nextTarget(100,100,0,false)==100;
        a.desk.showPage(0);
        assert a.radioKey(key(KeyEvent.VK_S),true,a.desk.radio)&&s.skippedThrough==1;
        assert s.waitNanos(first,first.queuedAt())==0;
        s.speaker="";
        a.recordings.setSelected(true);a.journal.addCall(s.latest,new byte[16000],1);a.recordings.setSelected(false);
        a.desk.update.run();
        assert a.desk.recentPane.lines.getFirst().name.getToolTipText().contains("K1ABC");
        dialog(a.desk::recentStations,d->{
            assert find(d,JList.class).getFirst().getModel().getSize()==1;
            button(d,"Back to radio").doClick(0);
        });
        dialog(()->a.radio.callerMenu(s.latest),d->{
            for(String field:List.of("Preferred name","Caller grid","Replay recording","Review contact"))assert button(d,field).isEnabled();
        });
        if(!Boolean.getBoolean("conduit.layoutTest")||a.books.auto.isSelected()||a.books.onLog.isSelected()
                ||!a.contacts.folder.toAbsolutePath().startsWith(java.nio.file.Path.of("build").toAbsolutePath()))
            throw new AssertionError("Test requires disposable files and disabled uploads");
        var simulated=List.copyOf(a.contacts.list);a.contacts.list.clear();
        a.desk.updateLog();a.desk.log.doClick(0);a.desk.log.doClick(0);
        assert a.contacts.list.size()==1&&a.state.getText().contains("Already logged");
        var logged=a.contacts.list.getFirst();
        assert logged.getString("band").equals(a.books.defaultBand())&&!logged.has("sent")&&!logged.has("wrlQueue");
        a.contacts.list.addAll(simulated);
        for(var source:List.of(TalkHold.Input.AINA,TalkHold.Input.TID,TalkHold.Input.CONTROLLER))
        for(String event:List.of("release","lost","mute","disconnect")){
            a.accessory.source=source;a.accessory.owner=s;s.hold.start(source,0,180);
            a.desk.showPage(1);a.desk.showPage(2);a.release(TalkHold.Input.SPACE);
            assert s.hold.live(61_000_000_000L);
            switch(event){
                case "release" -> a.accessory.release();
                case "lost" -> a.accessory.close();
                case "mute" -> {a.desk.mute();a.desk.mute();}
                case "disconnect" -> s.stop();
            }
            assert !s.hold.live(62_000_000_000L);
            if(event.equals("lost"))assert !s.hold.canDrain();
        }
        a.accessory.release();s.link.discardUnstarted();a.session=null;
        a.station.target.setText("PARROT");var echo=new Session(a,false);echo.link=a.station.create(echo);
        assert echo.transmitLimit()==10;echo.link.discardUnstarted();
        System.out.println("PASS simulated AINA and TID hold, release, removal, mute, disconnect, setup guard and private echo limit");
    }
    static void favorites(){
        var desk=a.desk;
        int bm=91,tgif=Destination.Network.TGIF_NET.group(91),direct=Destination.PRIVATE+3100002;
        a.tune(bm);a.picks.clear();a.saveFavorite(bm);
        assert !desk.steps[0].isEnabled()&&!desk.steps[1].isEnabled();
        a.saveFavorite(tgif);assert a.picks.size()==2;
        assert !a.favoriteTitle(bm).equals(a.favoriteTitle(tgif));
        a.prefs.node("syncLabels").put("d91","World chat");desk.refresh();
        assert desk.destination.getText().equals("World chat · TG 91")&&desk.destination.getIcon()!=null;
        assert desk.star.getToolTipText().startsWith("Saved")&&desk.steps[0].isEnabled();
        var original=java.util.List.copyOf(a.picks.values());
        a.saved.setSelectedValue(QuickTune.preview(bm),true);
        a.removeFavorite.doClick(0);a.removeFavorite.doClick(0);a.deleteFavorite();
        assert a.picks.size()==1&&a.saved.isSelectionEmpty()&&!a.removeFavorite.isEnabled();
        assert a.favMessage.getText().contains("World chat")&&a.undoFavorite.isVisible();
        a.radio.refresh();assert a.saved.isSelectionEmpty()&&a.station.destination()==bm;
        a.undoFavorite.doClick(0);
        assert original.equals(java.util.List.copyOf(a.picks.values()))&&a.labelFor(bm).equals("World chat");
        assert a.prefs.node("favoriteOrder").getInt("d91",-1)==0;
        a.favSearch.setText("world chat");assert a.favs.size()==1;
        a.removeFavorite.doClick(0);assert a.favs.isEmpty();
        a.undoFavorite.doClick(0);assert a.favs.size()==1&&a.favSearch.getText().equals("world chat");
        assert original.equals(java.util.List.copyOf(a.picks.values()))&&a.station.destination()==bm;
        a.favSearch.setText("TGIF");assert a.favs.size()==1;
        a.favSearch.setText("absent");assert a.favs.isEmpty()&&a.favMessage.getText().contains("No matching");
        a.saveFavorite(direct);a.prefs.putBoolean("liveDirectory",true);
        a.prefs.node("callerCache/liveDirectory").put("3100002","K1ABC;Alex;"+(System.currentTimeMillis()+60000));
        a.radio.names.put("K1ABC","Sam");a.radio.refresh();a.favSearch.setText("k1abc");
        assert a.favs.size()==1&&a.favoriteTitle(direct).contains("Sam · K1ABC · Private DMR 3100002");
        a.prefs.putBoolean("liveDirectory",false);a.radio.refresh();assert a.favs.isEmpty();
        a.favSearch.setText("world chat");a.saved.getActionMap().get("tune").actionPerformed(null);
        assert desk.page==0&&a.station.destination()==91&&a.session==null;
        var dir=(Reflectors)desk.favorites.getComponentAt(1);
        dir.search.setText("zzzz-nothing");assert dir.message.getText().startsWith("No matching")&&!dir.save.isEnabled();
        dir.search.setText("");assert dir.save.isEnabled();
        int before=a.picks.size();dir.save.doClick(0);
        assert a.picks.size()==before+1&&a.station.destination()==91;
        dir.all.clear();dir.filter();assert dir.message.getText().contains("empty");
        dir.state="Directory unavailable. Try Refresh.";dir.filter();assert dir.message.getText().contains("unavailable");
        dialog(desk::direct,d->{
            assert d.getTitle().equals("Direct Tune");
            var boxes=find(d,JComboBox.class);var input=find(d,JTextField.class).getFirst();
            var mode=boxes.getFirst();mode.setSelectedItem("D-STAR");
            assert boxes.get(1).isEnabled();
            input.setText("bad");button(d,"Tune").doClick(0);
            assert find(d,JTextArea.class).getFirst().getText().contains("Check the destination");
            assert a.station.destination()==91&&a.session==null;
            input.setText("REF030");boxes.get(1).setSelectedItem("C");
            assert find(d,JTextArea.class).getFirst().getText().equals(a.favoriteTitle(Destination.reflector("REF030 C")));
            button(d,"Add favorite").doClick(0);
        });
        assert a.picks.containsValue(Destination.reflector("REF030 C"))&&a.station.destination()==91;
        desk.showPage(0);
        for(int code:new int[]{KeyEvent.VK_SPACE,KeyEvent.VK_S,KeyEvent.VK_LEFT,KeyEvent.VK_RIGHT}){
            assert !a.radioKey(key(code),true,a.favSearch)&&!a.radioKey(key(code),false,desk.radio);
        }
        assert a.radioKey(key(KeyEvent.VK_RIGHT),true,desk.radio)&&a.station.destination()==tgif;
        assert a.radioKey(key(KeyEvent.VK_LEFT),true,desk.radio)&&a.station.destination()==bm;
        System.out.println("PASS private caller search, network identity, Home, Enter, directory states, module and invalid tune");
    }
    static void locations(){
        var face=a.desk.face;var globe=a.contacts.globe;
        globe.home.setText("FN20");a.prefs.node("callerGrids").put("K1ABC","JO61VC");
        a.prefs.node("callerGrids").put("N1XYZ","FN31");
        a.session=new Session(a,true);
        long start=Master.now();face.begin("K1ABC");assert face.until>=start+4000&&face.until<=Master.now()+4000;
        face.begin("K1ABC");assert face.until==0;
        face.begin("N1XYZ");assert face.until>0;
        a.session=new Session(a,true);face.begin("K1ABC");assert face.until>0;
        a.session=null;
        dialog(face::configure,d->{
            var boxes=find(d,JComboBox.class);
            boxes.get(0).setSelectedIndex(1);boxes.get(1).setSelectedIndex(1);
            boxes.get(2).setSelectedItem(8);boxes.get(3).setSelectedItem("Kilometers");
            assert find(d,JLabel.class).stream().anyMatch(l->l.getText()!=null&&l.getText().endsWith(" km"));
            find(d,JOptionPane.class).getFirst().setValue(JOptionPane.OK_OPTION);
        });
        assert a.prefs.getBoolean("callerGlobe",false)&&a.prefs.getBoolean("repeatLocation",false);
        globe.home.setText("");face.begin("K1ABC");face.begin("K1ABC");assert face.until>Master.now()+7800;
        assert a.contacts.list.isEmpty()&&Bearing.summary("FN20","JO61VC",true).endsWith(" mi");
        a.prefs.node("starPositions").put("W1XYZ","FN22");assert face.gridFor("W1XYZ").isEmpty();
        a.prefs.putBoolean("starGrid",true);assert face.gridFor("W1XYZ").equals("FN22");
        for(String grid:List.of("JO61","JO61VC"))a.contacts.list.add(new JSONObject().put("peer","K2XYZ").put("mine","N0ABC").put("grid",grid));
        a.contacts.list.add(new JSONObject().put("mine","N0ABC").put("peer","W2XYZ"));
        a.contacts.list.add(new JSONObject().put("mine","N1XYZ").put("peer","N2XYZ"));
        assert globe.stations().size()==2&&globe.stations().get("K2XYZ").equals("JO61VC")&&face.gridFor("K2XYZ").equals("JO61VC");
        dialog(globe::browse,d->{
            var list=find(d,JList.class).getFirst();
            assert list.getModel().getElementAt(0).toString().contains("Unmapped");
            find(d,JTextField.class).getFirst().setText("JO61VC");assert list.getModel().getSize()==1;
            list.setSelectedIndex(0);button(d,"Center on station").doClick(0);
        });
        assert globe.other.getText().equals("JO61VC")&&globe.map.lat==new Bearing("JO61VC").lat;
        System.out.println("PASS compass A/A/B/reconnect, units, 4/8 s, offline preview, D-STAR consent, precision and station centering");
    }
    static void logbook()throws Exception{
        a.desk.showPage(2);a.tabs.setSelectedIndex(0);
        assert a.tabs.getTitleAt(0).equals("Contacts")&&a.tabs.getTitleAt(1).equals("Recordings")&&a.tabs.getTitleAt(2).equals("Call history");
        a.contacts.refresh();
        var filter=find(a.contacts,JTextField.class).getFirst();filter.setText("K2XYZ");
        assert a.contacts.table.getRowCount()==2;
        a.contacts.table.getRowSorter().toggleSortOrder(5);
        assert a.contacts.table.getValueAt(0,5).equals("JO61");
        filter.setText("");
        var row=LogbookTest.row("K1ABC",1700000000000L);
        a.books.prefs.put("book","fixture");
        row.put("wrlQueue","fixture").put("wrlKey",StationCopy.key(row));assert a.contacts.wrlState(row).equals("Queued");
        row.put("wrlSent","fixture");assert a.contacts.wrlState(row).equals("Sent");
        row.put("wrlConflict","fixture");assert a.contacts.wrlState(row).equals("Review");
        a.books.prefs.put("book","second");assert a.contacts.wrlState(row).equals("—");
        for(int kind=0;kind<3;kind++){
            String exported=LogExport.row(kind,"N0ABC","K1ABC","TG 91",1700000000000L,"70CM",false,false);
            assert exported!=null&&exported.contains("K1ABC");
        }
        var raw=java.nio.file.Files.createTempFile(a.journal.dir,"synthetic-",".pcm");
        var wave=java.nio.file.Files.createTempFile(a.journal.dir,"synthetic-",".wav");
        try{
            java.nio.file.Files.write(raw,new byte[16000]);Journal.writeWave(raw,wave.toFile());
            try(var audio=javax.sound.sampled.AudioSystem.getAudioInputStream(wave.toFile())){
                assert audio.getFrameLength()==8000&&audio.getFormat().matches(Session.OUT);
            }
        }finally{java.nio.file.Files.deleteIfExists(raw);java.nio.file.Files.deleteIfExists(wave);}
        System.out.println("PASS contact filtering and sorting, WRL status isolation, three contact export formats and WAV round trip");
    }
    static void firstRun(){
        var settings=a.desk.settings;
        a.station.call.setText("INVALID");a.station.save();
        assert settings.offerGuide();
        a.prefs.putBoolean("guided",true);a.desk.showPage(0);
        assert !settings.offerGuide()&&a.desk.setupLink.isVisible()&&a.desk.setupLink.getText().equals("Resume setup");
        a.prefs.remove("guided");a.station.call.setText("");a.station.save();
        for(boolean skip:new boolean[]{false,true}){
            int[] step={0};Throwable[] failure={null};
            Timer timer=new Timer(35,e->{
                for(Window w:Window.getWindows())if(w instanceof JDialog d&&d.isModal()&&d.isShowing()){
                    try{
                        if(step[0]++==0)button(d,"I understand").doClick(0);
                        else if(skip)button(d,"Skip setup").doClick(0);
                        else d.dispatchEvent(new java.awt.event.WindowEvent(d,java.awt.event.WindowEvent.WINDOW_CLOSING));
                    }catch(Throwable t){failure[0]=t;d.dispose();}
                    break;
                }
            });
            timer.start();try{a.desk.setupLink.doClick(0);}finally{timer.stop();}
            if(failure[0]!=null)throw new AssertionError(failure[0]);
            assert step[0]==2&&!a.setupOpen&&a.desk.page==0&&!settings.offerGuide();
            assert a.desk.setupLink.isVisible()&&a.desk.setupLink.getText().equals(skip?"Set callsign":"Resume setup");
            assert a.prefs.getBoolean("setupSkipped",false)==skip;
        }
        a.desk.setupLink.doClick(0);
        assert a.desk.page==3&&settings.title.getText().equals("Station");
        a.station.call.setText("n0abc");a.station.save();a.desk.showPage(0);
        assert !a.desk.setupLink.isVisible()&&!settings.offerGuide();
        a.prefs.remove("setupSkipped");a.prefs.remove("setupStarted");
        assert !settings.offerGuide()&&a.prefs.get("call","").equals("N0ABC");
        System.out.println("PASS legacy setup, invalid saved call, cancel, resume, skip, manual callsign and launch suppression");
    }
    static void guide(){
        var settings=a.desk.settings;
        int contacts=a.contacts.list.size(),favorites=a.picks.size();
        int[] step={0};Throwable[] error={null};
        Timer wizard=new Timer(35,e->{
            for(Window w:Window.getWindows())if(w instanceof JDialog d&&d.isModal()&&d.isShowing()){
                try{
                    assert a.setupOpen&&!a.canTune();
                    var option=find(d,JOptionPane.class).getFirst();
                    switch(step[0]++){
                        case 0 -> {assert d.getTitle().equals("Operator acknowledgment");button(d,"I understand").doClick(0);}
                        case 1 -> {assert button(d,"Transfer from another device").isEnabled()&&button(d,"Skip setup").isEnabled();button(d,"Start fresh").doClick(0);}
                        case 2 -> {
                            var fields=find(d,JTextField.class);
                            assert fields.getFirst().getText().equals("N0ABC");
                            fields.getFirst().setText("BAD");fields.get(1).setText("XX99");button(d,"Continue").doClick(0);
                            assert d.isShowing()&&"error".equals(fields.getFirst().getClientProperty("JComponent.outline"));
                            assert fields.get(1).getText().equals("XX99");
                            fields.getFirst().setText("N0ABC");button(d,"Continue").doClick(0);
                            assert d.isShowing()&&"error".equals(fields.get(1).getClientProperty("JComponent.outline"));
                            assert fields.getFirst().getClientProperty("JComponent.outline")==null;
                            fields.get(1).setText("FN20");button(d,"Continue").doClick(0);
                        }
                        default -> throw new AssertionError(d.getTitle());
                    }
                }catch(Throwable t){error[0]=t;d.dispose();}
                break;
            }
        });
        wizard.start();try{settings.guide();}finally{wizard.stop();}
        if(error[0]!=null)throw new AssertionError(error[0]);
        assert step[0]==3&&a.station.listen.isSelected()&&a.contacts.globe.home.getText().equals("FN20");
        for(String page:List.of("Station","Sound","Offline audio test","Push to talk")){
            assert settings.title.getText().equals(page)&&a.setupOpen;
            settings.next.doClick(0);
        }
        assert a.desk.page==0&&!a.setupOpen&&a.picks.size()==favorites&&a.contacts.list.size()==contacts;
        System.out.println("PASS setup acknowledgement, station and grid, listen only, sound, PTT, preservation and exit");
    }
    static void settings(){
        var settings=a.desk.settings;a.desk.showPage(3);settings.select("Help");
        var page=(Container)settings.current;var search=find(page,JTextField.class).getFirst();search.setText("TID-MIC");
        var toggle=button(page,"TID-MIC");assert toggle.getParent().isVisible()&&!button(page,"QRZ").getParent().isVisible();
        toggle.doClick(0);var link=button(page,"Open Bluetooth PTT");assert link.getParent().isVisible();
        toggle.doClick(0);assert !link.getParent().isVisible();toggle.doClick(0);link.doClick(0);
        assert settings.current==a.accessory;
        settings.select("Recording & transcripts");assert settings.logBand.getText().startsWith("Default band ·");
        settings.logBand.doClick(0);assert settings.current==a.books;
        settings.select("Audio tests");button((Container)settings.current,"Private echo").doClick(0);
        assert a.session==null&&a.station.parrot();
        for(long n:new long[]{49,50,51,59,60,61}){
            Desk.timer(a.desk.hint,n,180,true);
            assert a.desk.hint.getForeground().equals(n>=60?new Color(0xff7979):n>=50&&n%2==0?new Color(0xffbe66):Conduit.MINT);
        }
        a.seconds.setSelectedItem(120);assert a.prefs.getInt("limit",0)==120;
        settings.select("Push to talk");
        var globe=a.contacts.globe;globe.home.setText("FN20");
        var p=new Bearing("FN20");String area=LocalWeather.area(p.lat,p.lon);
        globe.reading=new LocalWeather(area,20,System.currentTimeMillis());
        assert globe.temperature().equals("68°F");
        settings.select("Settings");
        for(String[] example:new String[][]{{"callsign",StationEditors.IDENTITY},{"bigger text","Interface size"},
                {"USB mic","Sound"},{"headphones","Sound"},{"too quiet","Sound"},{"transmit limit","Push to talk"},
                {"TIDMIC","Bluetooth / USB PTT"},{"text size","Interface size"},{"mic gain","Sound"},{"DMR ID",StationEditors.IDENTITY},
                {"BM password","DMR networks"},{"receive-only","Push to talk"},{"TID-MIC","Bluetooth / USB PTT"},
                {"radio check","Offline audio test"},{"WRL","World Radio League Logbook"}}){
            settings.searchSettings.setText(example[0]);
            assert settings.matches.getComponentCount()>0&&settings.matches.getComponent(0).getAccessibleContext().getAccessibleName().equals(example[1]):example[0];
        }
        var priorMode=a.station.current;
        String priorTarget=a.station.target.getText();
        a.station.mode.setSelectedIndex(QuickTune.Mode.TGIF.ordinal());
        a.station.target.setText("91");a.station.secret.setText("synthetic");
        for(String query:new String[]{"TGIF password","BM password"}){
            settings.searchSettings.setText(query);((JButton)settings.matches.getComponent(0)).doClick(0);
            assert settings.title.getText().equals("Station");
            a.desk.showPage(0);
            assert a.station.current==QuickTune.Mode.TGIF&&a.station.destination()==Destination.Network.TGIF_NET.group(91);
            assert a.station.secret.getDocument().getLength()==9;
            a.desk.showPage(3);settings.select("Settings");
        }
        a.station.secret.setText("");a.station.mode.setSelectedIndex(priorMode.ordinal());a.station.target.setText(priorTarget);
        settings.searchSettings.setText("N0ABC");assert settings.matches.getComponent(0) instanceof JLabel;
        settings.searchSettings.setText("receive only");((JButton)settings.matches.getComponent(0)).doClick(0);
        assert settings.title.getText().equals("Push to talk");settings.back.doClick(0);
        assert settings.searchSettings.getText().equals("receive only");
        settings.searchSettings.setText("temperature");
        dialog(()->((JButton)settings.matches.getComponent(0)).doClick(0),d->{
            find(d,JComboBox.class).getFirst().setSelectedIndex(1);
            find(d,JOptionPane.class).getFirst().setValue(JOptionPane.OK_OPTION);
        });
        settings.searchSettings.setText("");assert settings.browse.getParent()==settings.index;
        System.out.println("PASS Settings search aliases, local labels only, deep link, return and clear");
        assert globe.temperature().equals("20°C")&&globe.weather.getText().contains("20°C");
        globe.reading=new LocalWeather(area,20,1);assert globe.temperature().isEmpty();
        globe.home.setText("FN21");assert globe.reading==null;
        System.out.println("PASS PTT display choices, simulated button counters, weather units and stale reading removal");
        System.out.println("PASS Help search, collapse and deep link, band link, private Parrot, timer boundaries and saved limit");
    }
    static void transferKeys()throws Exception{
        System.loadLibrary("relay");
        if(!Vault.keys.absolutePath().startsWith("/Conduit-layout-"))throw new AssertionError();
        var b=a.books;b.station();
        dialog(()->GridServices.configure(a),d->{
            assert button(d,"Test QRZ XML").isEnabled();
            var tabs=find(d,JTabbedPane.class).getFirst();
            assert tabs.getTabCount()==2&&tabs.getTitleAt(1).equals("HamQTH");
            assert find(d,JPasswordField.class).size()==2;
            assert d.getWidth()<=a.getWidth()&&d.getHeight()<=a.getHeight();
        });
        String id=java.util.UUID.randomUUID().toString(),q=b.slot(false),w=b.slot(true);
        String qr="EXAMPLE-123456",wr="wrl_live_example";
        Vault.save(q,qr);Vault.save(w,wr);
        try{
            byte[] base=DeviceSyncTest.sample();
            var out=new DeviceCopy.ExportKeys(b.call,true,id,"Test book");
            byte[] packet=out.pack(base);
            Vault.forget(q);Vault.forget(w);
            var c=DeviceCopy.decode(packet,b.call);
            java.util.Arrays.fill(packet,(byte)0);
            assert c.qrz!=null&&c.wrl!=null&&id.equals(c.bookId);
            c.saveKeys(b,false,false);assert !Vault.has(q)&&!Vault.has(w);
            c.saveKeys(b,true,true);
            assert Vault.get(q).equals(qr)&&Vault.get(w).equals(wr)&&b.bookId().equals(id);
            assert !b.auto.isSelected()&&!b.onLog.isSelected()&&b.wrl.getText().contains("Test book");
            Vault.save(q,"DIFFERENT-1234");c.saveKeys(b,true,true);
            assert Vault.get(q).equals("DIFFERENT-1234");
            assert DeviceCopy.decode(c.encode(),b.call).qrz==null;
            byte[] bad=out.pack(base);bad[base.length]='x';
            try{DeviceCopy.decode(bad,b.call);throw new AssertionError();}catch(java.io.IOException expected){}
            System.out.println("PASS protected QRZ and WRL round trip, cancellation, existing keys, unknown slots and uploads off");
        }finally{Vault.forget(q);Vault.forget(w);b.prefs.remove("book");b.prefs.remove("name");b.reload();}
    }
    static void homeDelivery()throws Exception{
        var digi=new java.util.concurrent.atomic.AtomicInteger();
        var q=new java.util.concurrent.atomic.AtomicInteger();
        var w=new java.util.concurrent.atomic.AtomicInteger();
        SwingUtilities.invokeAndWait(()->{
            try{
                var b=a.books;a.station.call.setText("N0ABC");b.station();
                if(!Vault.keys.absolutePath().startsWith("/Conduit-layout-"))throw new AssertionError();
                Vault.save(b.slot(false),"EXAMPLE-123456");Vault.save(b.slot(true),"wrl_live_example");
                b.prefs.put("book",LogbookTest.book);b.prefs.put("band","70CM");
                b.prefs.putBoolean("onLog",true);b.prefs.putBoolean("wrlHome",true);b.reload();
                assert !b.auto.isSelected();
                Vault.save(b.digi.slot(),java.util.UUID.randomUUID().toString());
                b.digi.transport=token->(path,payload)->{
                    assert path.equals("qsos")&&!payload.getBoolean("send");
                    assert payload.getString("adif").contains("<RST_SENT:2>59");
                    digi.incrementAndGet();
                    return new org.json.JSONObject().put("results",new org.json.JSONArray().put(
                        new org.json.JSONObject().put("status","created").put("qsoId","example")));
                };
                b.reload();b.digi.log.doClick(0);
                b.post=(token,record)->{assert record.contains("K8XYZ")&&record.contains("Conduit Radio App | DMR BM TG 3100"):record;q.incrementAndGet();return "OK";};
                b.wrlRequest=(token,job)->(path,payload)->{
                    if(payload==null)return LogbookTest.page(new org.json.JSONArray(),"");
                    assert payload.getString("call").equals("K8XYZ");
                    assert payload.getString("notes").matches("Conduit Radio App [|] DMR BM TG 3100 [|] [a-f0-9-]{36}"):payload;w.incrementAndGet();return new JSONObject().put("data",payload);
                };
                a.station.mode.setSelectedIndex(QuickTune.Mode.BRANDMEISTER.ordinal());
                a.station.target.setText("3100");a.station.id.setText("3100001");a.station.secret.setText("fixture");
                var s=new Session(a,false);s.link=a.station.create(s);a.session=s;s.online=true;
                s.latest=new Journal.Entry("1700000123000-test","","K8XYZ","TG 3100",1,"","BRANDMEISTER");
                a.desk.updateLog();assert a.desk.log.getText().contains("QRZ 70CM + WRL"):a.desk.log.getText();
                a.prefs.putBoolean("autoDrafts",true);
                a.contacts.suggest(s.latest,System.currentTimeMillis());
                assert a.contacts.drafts.stream().anyMatch(d->d.entry()==s.latest);
                a.desk.log.doClick(0);
                assert a.contacts.drafts.stream().noneMatch(d->d.entry()==s.latest);
                var saved=a.contacts.list.stream().filter(r->"K8XYZ".equals(r.optString("peer"))).findFirst().orElseThrow();
                assert saved.getLong("time")==1700000123000L&&a.contacts.wrlState(saved).equals("Queued");
                assert b.uploading.contains(saved.getString("id"));
                a.desk.log.doClick(0);
            }catch(Exception e){throw new RuntimeException(e);}
        });
        for(int i=0;i<100&&(q.get()==0||w.get()==0);i++)Thread.sleep(25);
        for(int i=0;i<100;i++){
            var done=new java.util.concurrent.atomic.AtomicBoolean();
            SwingUtilities.invokeAndWait(()->{
                var hits=a.contacts.list.stream().filter(o->"K8XYZ".equals(o.optString("peer"))).toList();
                assert hits.size()==1;
                var row=hits.getFirst();done.set(row.optBoolean("sent")&&LogbookTest.book.equals(row.optString("wrlSent")));
            });
            if(done.get()&&digi.get()>0){assert q.get()==1&&w.get()==1&&digi.get()==1;System.out.println("PASS Home double press saved once and delivered once to each fake logbook");return;}
            Thread.sleep(20);
        }
        throw new AssertionError("Home delivery incomplete");
    }
    public static void main(String[] args){
        try{
            if(!Boolean.getBoolean("conduit.layoutTest"))throw new AssertionError();
            System.loadLibrary("relay");
            SwingUtilities.invokeAndWait(()->{
                try{
                    FlatDarkLaf.setup();Skin.theme();a=new Conduit();a.setLocation(-5000,-5000);a.setVisible(true);
                    firstRun();a.station.call.setText("N0ABC");transferKeys();favorites();names();locations();holds();logbook();settings();guide();
                }catch(Exception e){throw new RuntimeException(e);}
            });
            homeDelivery();
            SwingUtilities.invokeAndWait(()->{
                a.dispose();
                try{Conduit.profile.removeNode();}catch(Exception ex){throw new RuntimeException(ex);}
                System.exit(0);
            });
        }catch(Throwable e){e.printStackTrace();System.exit(1);}
    }
}
