package local.relay.voice;

import java.awt.*;
import java.net.*;
import java.util.*;
import javax.swing.*;
import org.json.*;
import static local.relay.voice.Conduit.*;

final class RadioSettings extends JPanel {
    final Conduit app;
    final JCheckBox meter,compass,miles,words,companion;
    final CallerDirectory directory;
    final java.util.prefs.Preferences names;

    RadioSettings(Conduit app){
        super(new BorderLayout());this.app=app;names=app.prefs.node("preferred");directory=new CallerDirectory(app.prefs,this::refresh);
        var rows=new JPanel(new GridLayout(0,2,14,10));
        rows.setBorder(BorderFactory.createEmptyBorder(17,17,17,17));
        rows.add(label("Push to talk",18,MINT));rows.add(button("Push to talk settings",()->app.desk.settings.select("Push to talk")));
        rows.add(new JLabel("Disconnect before changing transmit access."));
        companion=option("Radio companion · silent RX","companion",false);rows.add(companion);
        companion.addActionListener(e->{
            if(companion.isSelected())app.station.listen.setSelected(true);
            app.station.listen.setEnabled(!companion.isSelected());
        });
        if(companion.isSelected()){app.station.listen.setSelected(true);app.station.listen.setEnabled(false);}
        rows.add(button("Transmit gain",app.transmitGain::open));rows.add(button("Sound",()->app.desk.settings.select("Sound")));
        rows.add(label("Caller information",18,MINT));rows.add(button("Preferred names",this::preferred));
        rows.add(option("RadioID lookup · DMR and P25","liveDirectory",true));
        rows.add(option("D-STAR first names","starNames",true));
        rows.add(option("System Fusion first names","ysfNames",true));
        rows.add(option("M17 first names","m17Names",true));
        rows.add(option("NXDN · local Pi-Star list","nxdnNames",true));
        rows.add(button("Look up selected history row",()->app.journal.selected(this::heard)));
        rows.add(new JLabel("<html>RadioID receives IDs or call signs.<br>NXDN uses a downloaded list.</html>"));rows.add(button("Home grid and globe",()->{app.desk.showPage(2);app.tabs.setSelectedComponent(app.contacts.globe);}));
        meter=option("Radio meter","radioMeter",true);rows.add(meter);
        compass=option("Caller compass","bearing",true);rows.add(compass);rows.add(button("Caller compass settings",()->app.desk.face.configure()));
        miles=app.contacts.globe.miles;var units=new JCheckBox("Show distance in miles",miles.isSelected());
        units.addActionListener(e->{if(units.isSelected()!=miles.isSelected())miles.doClick();});
        miles.addActionListener(e->units.setSelected(miles.isSelected()));rows.add(units);
        words=option("Transcribe saved calls locally","autoWords",false);
        rows.add(button("QRZ and WRL",()->app.desk.settings.setSelectedComponent(app.books)));
        var wrap=new JPanel(new BorderLayout());wrap.add(rows,BorderLayout.NORTH);
        var scroll=new JScrollPane(wrap);scroll.setBorder(null);scroll.getVerticalScrollBar().setUnitIncrement(16);add(scroll);
    }

    JCheckBox option(String label,String key,boolean def){
        var box=new JCheckBox(label,app.prefs.getBoolean(key,def));
        box.addActionListener(e->{
            app.prefs.putBoolean(key,box.isSelected());
            if(key.equals("bearing"))app.desk.face.refreshLocation();
            if(key.equals("liveDirectory")||key.endsWith("Names")){
                directory.reset();
                if(app.session!=null&&app.session.latest!=null&&!app.session.speaker.isEmpty())heard(app.session.latest);
                refresh();
            }else{app.desk.refresh();app.desk.face.repaint();}
        });return box;
    }
    void editName(String initial){
        var who=new JTextField(18);var name=new JTextField(18);
        watch(who,()->name.setText(names.get(Contacts.upper(who),"")));
        who.setText(initial);
        if(JOptionPane.showConfirmDialog(app,new Object[]{"Call sign",who,"Name · leave blank to remove",name},"Preferred names",JOptionPane.OK_CANCEL_OPTION)!=0)return;
        String call=Contacts.upper(who),value=name.getText().trim();
        if(!Contact.valid(call)||!value.isEmpty()&&!validName(value)){app.error(new IllegalArgumentException("Check call sign and name (32 characters maximum)."));return;}
        if(value.isEmpty())names.remove(call);else names.put(call,value);refresh();
    }
    static boolean validName(String name){return name.length()<=32&&name.matches("[\\p{L}\\p{N}][\\p{L}\\p{N}\\p{M} ’'.-]*");}
    void preferred(){
        var query=new JTextField(24);var list=new JList<String>();
        Runnable update=()->{
            try{list.setListData(Arrays.stream(names.keys()).sorted().map(c->c+" · "+names.get(c,""))
                .filter(s->s.toUpperCase(Locale.ROOT).contains(Contacts.upper(query))).toArray(String[]::new));}
            catch(Exception e){app.error(e);}
        };
        watch(query,update);update.run();
        var actions=new JPanel();
        actions.add(button("Add",()->{editName("");update.run();}));
        actions.add(button("Edit",()->{if(list.getSelectedValue()!=null)editName(list.getSelectedValue().split(" ")[0]);update.run();}));
        actions.add(button("Remove",()->{if(list.getSelectedValue()!=null&&JOptionPane.showConfirmDialog(app,"Remove "+list.getSelectedValue()+"?","Preferred names",JOptionPane.YES_NO_OPTION)==0){
            names.remove(list.getSelectedValue().split(" ")[0]);refresh();update.run();
        }}));
        JOptionPane.showMessageDialog(app,new Object[]{"Search call signs or names",query,new JScrollPane(list),actions},"Preferred names",JOptionPane.PLAIN_MESSAGE);
    }
    CallerDirectory.Key key(Journal.Entry e){return new CallerDirectory.Key(e.lookup(),e.caller());}
    String resolve(Journal.Entry e){var m=directory.get(key(e));return m==null?e.caller():m.call();}
    String display(Journal.Entry e){
        var m=directory.get(key(e));String c=m==null?e.caller():m.call();
        if(!Contact.valid(c))return c;
        String name=names.get(c,m==null?"":m.first());return name.isEmpty()?c:name+" · "+c;
    }
    void heard(Journal.Entry e){directory.request(key(e));}
    void refresh(){
        app.journal.refreshNames();app.filterFavorites(app.saved.getSelectedValue());var s=app.session;
        if(s!=null&&app.desk.homeGlobe.map.speaker!=null)app.contacts.globe.refreshBoth();
        if(app.desk.face.receiving()){
            app.desk.face.caller(resolve(s.latest));app.desk.face.grids.automatic(app.desk.face.call);
            if(app.state.getText().startsWith("Receiving"))app.status("Receiving  ·  "+display(s.latest));
        }
        app.desk.refresh();app.desk.face.repaint();
    }
    void callerMenu(Journal.Entry e){
        if(e==null)return;
        String call=resolve(e);
        var actions=new JPanel(new GridLayout(0,1,4,5));
        if(Contact.valid(call)){
            if(!directory.enabled(key(e))&&!e.lookup().isEmpty()&&!CallerDirectory.numeric(e.lookup()))
                actions.add(button("First-name settings",()->{SwingUtilities.getWindowAncestor(actions).dispose();app.desk.open(this);}));
            actions.add(button("Preferred name",()->editName(call)));
            var face=app.desk.face;
            String grid=face.gridFor(call),approx=face.grids.estimate(call);
            if(grid.isEmpty()&&GridLookup.eligible(face.grids.operator(),call)){
                var result=new JLabel(approx.isEmpty()?"Directory locations are approximate":"Approximate grid   ≈ "+approx);
                actions.add(button("Look up grid for "+call,()->{
                    result.setText("Looking up…");face.grids.manual(call,result::setText);
                }));
                actions.add(result);
            }
            actions.add(button("Caller grid",()->app.desk.face.editGrid(call)));
        }else if(CallerDirectory.numeric(e.lookup())){
            actions.add(new JLabel(directory.reason(key(e))+" · "+e.caller()));
            actions.add(new JLabel(e.lookup().equals("nxdnNames")?"Pi-Star list download · IDs stay local":"RadioID receives this numeric ID when enabled."));
            actions.add(button("Look up caller IDs",()->{
                Window window=SwingUtilities.getWindowAncestor(actions);window.dispose();
                app.desk.open(this);heard(e);
            }));
        }
        if(app.journal.availableQuiet(e))actions.add(button("Replay recording",()->{
            SwingUtilities.getWindowAncestor(actions).dispose();app.journal.play(e);
        }));
        actions.add(button("Review contact",()->{SwingUtilities.getWindowAncestor(actions).dispose();app.contacts.edit(null,e);}));
        JOptionPane.showMessageDialog(app,actions,display(e)+" · "+e.target(),JOptionPane.PLAIN_MESSAGE);
    }
}
