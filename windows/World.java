package local.relay.voice;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.util.*;

final class World extends JPanel {
    final Contacts book;
    final byte[] land;
    final Earth map;
    final JCheckBox miles;
    final JTextField home,other=new JTextField(7);
    final JLabel range=new JLabel("Enter two grids for distance and bearing"),weather=new JLabel();
    final JLabel receiving=Conduit.label("",13,Conduit.MINT);
    final JLabel idle=Conduit.label("",13,Conduit.MUTED);
    LocalWeather reading;
    String temperature(){
        String grid=Contacts.upper(home);
        if(reading==null||!Bearing.valid(grid))return "";
        var point=new Bearing(grid);
        if(!reading.fresh(LocalWeather.area(point.lat,point.lon),System.currentTimeMillis()))return "";
        return reading.degrees(book.ui.prefs.getBoolean("fahrenheit",true));
    }
    void showWeather(){
        String text=temperature();
        weather.setText(text.isEmpty()?"":"Open-Meteo  "+text);
    }
    World(Contacts book)throws Exception{
        super(new BorderLayout());this.book=book;
        try(var in=getClass().getResourceAsStream("/coast.dat")){land=in.readAllBytes();}
        map=new Earth(this);
        home=new JTextField(book.ui.prefs.get("homeGrid",""),7);
        var controls=new JPanel(new FlowLayout(FlowLayout.LEFT));
        miles=new JCheckBox("Miles",book.ui.prefs.getBoolean("miles",true));
        miles.addActionListener(e->{
            book.ui.prefs.putBoolean("miles",miles.isSelected());
            updateRange();refreshBoth();
        });
        controls.add(new JLabel("Home"));controls.add(home);controls.add(new JLabel("Target"));controls.add(other);controls.add(miles);
        controls.add(Conduit.button("Weather • Open-Meteo",()->{
            if(!Bearing.valid(Contacts.upper(home))){range.setText("Enter your home grid first");return;}
            var point=new Bearing(Contacts.upper(home));
            String area=LocalWeather.area(point.lat,point.lon);
            book.request("https://api.open-meteo.com/v1/forecast?"+area+"&current=temperature_2m&timeformat=unixtime&timezone=auto",json->{
                var c=json.getJSONObject("current");
                var current=Contacts.upper(home);
                if(!Bearing.valid(current))return;
                var p=new Bearing(current);
                if(!area.equals(LocalWeather.area(p.lat,p.lon)))return;
                reading=new LocalWeather(area,c.getDouble("temperature_2m"),c.getLong("time")*1000);
                showWeather();
            });
        }));
        Runnable refresh=()->{
            String a=Contacts.upper(home);
            if(Bearing.valid(a)){
                book.ui.prefs.put("homeGrid",a);
                map.takeControl();var point=new Bearing(a);map.lat=point.lat;map.lon=point.lon;
            }
            updateRange();showSpeaker();
            map.repaint();
        };
        Conduit.watch(home,()->{reading=null;weather.setText("");refresh.run();});
        receiving.setHorizontalAlignment(SwingConstants.CENTER);
        // A text-size change can leave the map width unchanged. Reflow the
        // whole distance together before Swing wraps just the unit.
        receiving.addPropertyChangeListener("font",e->showSpeaker());
        map.addComponentListener(new ComponentAdapter(){
            public void componentResized(ComponentEvent e){showSpeaker();}
        });
        Conduit.watch(other,refresh);refresh.run();
        add(controls,BorderLayout.NORTH);add(map);
        var footer=new JPanel(new BorderLayout());
        var info=new JPanel(new FlowLayout(FlowLayout.CENTER,12,4));info.add(range);info.add(receiving);info.add(weather);footer.add(info,BorderLayout.NORTH);
        var buttons=new JPanel(new FlowLayout(FlowLayout.CENTER,8,4));
        buttons.add(Conduit.button("−",()->map.zoom(.5)));buttons.add(Conduit.button("+",()->map.zoom(2)));
        buttons.add(Conduit.button("Reset",this::focusMapped));
        buttons.add(Conduit.button("Rotate / pause",()->{map.takeControl();map.rotate=!map.rotate;}));
        buttons.add(layersButton());buttons.add(Conduit.button("Stations",this::browse));
        footer.add(buttons);add(footer,BorderLayout.SOUTH);focusMapped();
    }
    void updateRange(){
        String a=Contacts.upper(home),b=Contacts.upper(other);
        range.setText(Bearing.valid(a)&&Bearing.valid(b)?Bearing.summary(a,b,miles.isSelected()):"Enter home and target grids • drag to rotate");
    }
    void refreshBoth(){
        book.globe.showSpeaker();
        book.ui.desk.homeGlobe.showSpeaker();
    }
    String distance(Earth.Speaker live){
        return book.ui.prefs.getBoolean("speakerDistance",true)?gridDistance(live.grid()):"";
    }
    String gridDistance(String to){
        String from=map.homeGrid();
        if(!Bearing.valid(from)||!Bearing.valid(to))return "";
        if(from.startsWith(to)||to.startsWith(from))return "Same grid";
        boolean mi=book.globe.miles.isSelected();
        double km=Bearing.path(from,to)[1];
        return String.format(Locale.US,"≈ %,d %s",Math.round(km*(mi?.621371:1)),mi?"mi":"km");
    }
    void showSpeaker(){
        var live=map.speaker;
        idle.setVisible(live==null);range.setVisible(live==null);receiving.setVisible(live!=null);
        if(live==null)return;
        String id="RX  ·  "+live.call()+"  ·  "+live.label();
        String dist=distance(live);
        String text=dist.isEmpty()?id:id+"  ·  "+dist;
        String location=live.city().isEmpty()?book.ui.desk.face.grids.place(live.call(),live.grid()):live.city();
        receiving.setToolTipText(location.isEmpty()?text:text+" · "+location+" (directory)");
        var metrics=receiving.getFontMetrics(receiving.getFont());
        int width=map.getWidth()>0?map.getWidth()-6:320;
        boolean wrap=!dist.isEmpty()&&metrics.stringWidth(text)>width;
        if(wrap||!location.isEmpty()){
            if(metrics.stringWidth(location)>width){
                while(!location.isEmpty()&&metrics.stringWidth(location+"…")>width)
                    location=location.substring(0,location.offsetByCodePoints(location.length(),-1));
                location+="…";
            }
            String line=location.isEmpty()?"":"<br><font color='#b4cad7'>"+location.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")+"</font>";
            text="<html><center>"+(wrap?id+"<br>"+dist:text)+line+"</center></html>";
        }
        receiving.setText(text);
    }
    JButton layersButton(){
        var layers=new JButton("Layers");
        layers.getAccessibleContext().setAccessibleName("Globe layers and distance settings");
        layers.setMargin(new Insets(4,5,4,5));layers.setForeground(Conduit.MINT);
        layers.setFont(new Font("Segoe UI",Font.BOLD,14));layers.setContentAreaFilled(false);layers.setBorderPainted(false);
        layers.setToolTipText("Live caller, distance and map detail · City estimates © GeoNames (CC BY 4.0)");
        layers.addActionListener(e->layersMenu().show(layers,0,layers.getHeight()));
        return layers;
    }
    JPopupMenu layersMenu(){
        var menu=new JPopupMenu();var group=new ButtonGroup();
        for(boolean borders:new boolean[]{false,true}){
            var item=new JRadioButtonMenuItem(borders?"Country borders and US state lines":"Grid squares",
                book.ui.prefs.getBoolean("mapBorders",false)==borders);
            item.addActionListener(e->{
                book.ui.prefs.putBoolean("mapBorders",borders);
                book.globe.map.repaint();book.ui.desk.homeGlobe.map.repaint();
            });
            group.add(item);menu.add(item);
        }
        menu.addSeparator();
        var face=book.ui.desk.face;
        var live=new JCheckBoxMenuItem("Show live caller on globe",face.globeEnabled());
        live.addActionListener(e->{
            book.ui.prefs.putBoolean("globeSpeaker",live.isSelected());
            face.refreshLocation();
            book.ui.desk.update.run();
        });
        menu.add(live);
        var lookup=new JCheckBoxMenuItem("Logbook lookup and extra directories",book.ui.prefs.getBoolean("hamdb",false));
        lookup.setToolTipText("Shares call signs with HamDB, QRZ and HamQTH for logged contacts and adds fallbacks for enabled caller lookup");
        lookup.addActionListener(e->{
            if(lookup.isSelected()&&JOptionPane.showConfirmDialog(book.ui,
                "Allow Conduit to send call signs to HamDB, QRZ and HamQTH for logged contacts and as fallbacks for enabled caller lookup?",
                "Online grid lookup",JOptionPane.YES_NO_OPTION)!=JOptionPane.YES_OPTION)return;
            face.setLookup(lookup.isSelected());
            face.refreshLocation();
            book.ui.desk.update.run();
        });
        menu.add(lookup);
        var show=new JCheckBoxMenuItem("Show speaker distance",book.ui.prefs.getBoolean("speakerDistance",true));
        show.addActionListener(e->{
            book.ui.prefs.putBoolean("speakerDistance",show.isSelected());refreshBoth();
        });
        menu.add(show);
        var units=new ButtonGroup();
        for(boolean mi:new boolean[]{true,false}){
            var item=new JRadioButtonMenuItem(mi?"Miles (mi)":"Kilometers (km)",book.globe.miles.isSelected()==mi);
            item.addActionListener(e->{if(book.globe.miles.isSelected()!=mi)book.globe.miles.doClick(0);});
            units.add(item);menu.add(item);
        }
        return menu;
    }
    void focusMapped(){
        map.takeControl();
        var positions=stations();
        String mine=Contacts.upper(home);
        if(Bearing.valid(mine)){
            var origin=new Bearing(mine);
            map.lat=origin.lat;map.lon=origin.lon;
        }
        map.zoom=1;map.rotate=false;
        var camera=new GlobeModel.Camera();camera.center(map.lat,map.lon);
        String first=null;
        for(var grid:positions.values())if(Bearing.valid(grid)){
            if(first==null)first=grid;
            var p=new Bearing(grid);
            if(camera.geo(p.lat,p.lon,new float[2],0)>0){first=null;break;}
        }
        if(first!=null){var p=new Bearing(first);map.lat=p.lat;map.lon=p.lon;}
        map.repaint();
    }
    final Set<String> approximate=new HashSet<>();
    final Map<String,String> cities=new HashMap<>();
    String pinLabel(String peer,String grid){
        if(cities.containsKey(peer))return "City estimate · "+cities.get(peer);
        return grid+(approximate.contains(peer)?" · Approximate":"");
    }
    Map<String,String> stations(){
        cities.clear();
        String operator=Contacts.upper(book.ui.station.call);
        var result=new TreeMap<String,String>();var estimates=new HashMap<String,String>();approximate.clear();
        for(var row:book.list)if(operator.equals(row.optString("mine"))){
            String peer=row.optString("peer");result.putIfAbsent(peer,"");
            String estimate=row.optString("estimate");
            if(Bearing.valid(estimate)&&estimate.length()>estimates.getOrDefault(peer,"").length())estimates.put(peer,estimate);
            if(Bearing.valid(row.optString("grid"))&&row.optString("grid").length()>result.get(peer).length())result.put(peer,row.optString("grid"));
        }
        var overrides=book.ui.prefs.node("callerGrids");
        result.replaceAll((peer,grid)->{
            String saved=overrides.get(peer,grid);if(Bearing.valid(saved))return saved;
            String local=GridLookup.preferredEstimate(book.ui,operator,peer,estimates.getOrDefault(peer,""));
            if(!local.isEmpty()){approximate.add(peer);return local;}
            String city=GridLookup.savedCity(book.ui,operator,peer);
            if(!city.isEmpty()){
                String projection=CityIndex.projection(city);
                if(!projection.isEmpty()){cities.put(peer,city);return projection;}
            }
            return "";
        });
        return result;
    }
    java.util.List<String> missingGrids(){
        String mine=book.ui.desk.face.grids.operator();
        return stations().entrySet().stream().filter(e->(e.getValue().isEmpty()||cities.containsKey(e.getKey()))&&GridLookup.eligible(mine,e.getKey()))
            .map(Map.Entry::getKey).toList();
    }
    void fillMissing(Runnable update){
        var grids=book.ui.desk.face.grids;
        String mine=grids.operator();
        var calls=missingGrids();
        if(calls.isEmpty()){JOptionPane.showMessageDialog(this,"No eligible missing grids for this station.");return;}
        if(JOptionPane.showConfirmDialog(this,new Object[]{"Look up "+calls.size()+" call signs without grids?","Try HamDB, then configured QRZ and HamQTH services.",
                "Estimates are saved locally and included in device sync.","No contacts will be logged or uploaded to logbooks."},
                "Look up missing grids",JOptionPane.OK_CANCEL_OPTION)!=0)return;
        var progress=new JLabel("Starting lookup…");
        var pane=new JOptionPane(progress,JOptionPane.PLAIN_MESSAGE,JOptionPane.DEFAULT_OPTION,null,new String[]{"Stop"},"Stop");
        var running=new java.util.concurrent.atomic.AtomicBoolean(true);
        var dialog=pane.createDialog(this,"Missing grids");
        dialog.setSize(Math.max(dialog.getWidth(),360),dialog.getHeight());
        class Batch implements Runnable{
            int index,found;
            public void run(){
                if(!dialog.isShowing()||!mine.equals(grids.operator())){dialog.dispose();return;}
                if(index==calls.size()){dialog.dispose();return;}
                String call=calls.get(index++);
                progress.setText("Checking "+index+" of "+calls.size()+"  ·  "+found+" found");
                grids.manual(call,running::get,message->{
                    if(message.contains("≈"))found++;
                    var timer=new javax.swing.Timer(1050,e->run());timer.setRepeats(false);timer.start();
                });
            }
        }
        var batch=new Batch();SwingUtilities.invokeLater(batch);dialog.setVisible(true);running.set(false);dialog.dispose();
        update.run();focusMapped();
        JOptionPane.showMessageDialog(this,batch.found+" approximate grids found. Unresolved stations can be edited manually.");
    }
    void browse(){
        var search=new JTextField(24);var list=new JList<String>();
        Runnable update=()->list.setListData(stations().entrySet().stream().sorted(Comparator.comparing(e->!e.getValue().isEmpty()))
            .map(e->e.getKey()+" · "+(e.getValue().isEmpty()?"Unmapped":pinLabel(e.getKey(),e.getValue()))).filter(v->v.toUpperCase(Locale.ROOT).contains(Contacts.upper(search))).toArray(String[]::new));
        Conduit.watch(search,update);update.run();
        var edit=Conduit.button("Edit grid",()->{if(list.getSelectedValue()!=null){book.ui.desk.face.editGrid(list.getSelectedValue().split(" ")[0]);update.run();}});
        if(JOptionPane.showOptionDialog(this,new Object[]{"Search stations or grids",search,new JScrollPane(list),edit,Conduit.button("Look up missing grids",()->fillMissing(update))},"Logged stations",0,JOptionPane.PLAIN_MESSAGE,null,new String[]{"Center on station","Close"},"Close")==0&&list.getSelectedValue()!=null){
            String peer=list.getSelectedValue().split(" ")[0];
            String grid=stations().get(peer);
            if(Bearing.valid(grid)){map.takeControl();other.setText(cities.containsKey(peer)?"":grid);var p=new Bearing(grid);map.rotate=false;map.lat=p.lat;map.lon=p.lon;map.repaint();}
        }
    }
}
