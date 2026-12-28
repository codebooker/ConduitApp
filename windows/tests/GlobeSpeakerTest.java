package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.awt.image.BufferedImage;
import javax.swing.*;

public final class GlobeSpeakerTest {
    static void toggle(World globe){
        for(var child:globe.layersMenu().getComponents())
            if(child instanceof JCheckBoxMenuItem item&&item.getText().equals("Show live caller on globe")){
                item.doClick(0);return;
            }
        throw new AssertionError("Missing live caller layer");
    }
    static void verify()throws Exception{
        FlatDarkLaf.setup();Skin.theme();
        var app=new Conduit();
        try{
            app.station.call.setText("N0ABC");
            var desk=app.desk;var face=desk.face;var home=desk.homeGlobe;
            var earth=home.map;var log=app.contacts.globe;
            log.home.setText("FN20");earth.setSize(380,360);earth.rotate=true;
            app.radio.compass.doClick(0);
            assert !app.radio.compass.isSelected()&&!face.grids.enabled();
            app.prefs.putBoolean("hamdb",true);assert face.grids.enabled();
            app.prefs.putBoolean("hamdb",false);
            app.prefs.putBoolean("liveDirectory",true);
            app.station.id.setText("1234567");app.station.secret.setText("fixture");
            var s=app.session=new Session(app,true);s.link=app.station.create(s);
            s.online=true;s.stream=1;s.speaker="3100002";
            s.latest=s.live=new Journal.Entry("1700000000000-abc","",s.speaker,"TG 91",12,"","BRANDMEISTER");
            face.begin(s.speaker);desk.trackSpeaker(System.nanoTime());assert earth.speaker==null;
            app.prefs.node("callerGrids").put("K1ABC","JO61VC");
            app.prefs.node("callerCache/liveDirectory").put(s.speaker,"K1ABC;Alex;"+(System.currentTimeMillis()+60000));
            app.state.setText("Transcription saved");app.radio.refresh();
            assert app.state.getText().equals("Transcription saved");
            assert !face.showingLocation()&&earth.speaker!=null&&earth.speaker.call().equals("K1ABC");
            assert earth.speaker.equals(log.map.speaker)&&home.receiving.getText().contains("JO61VC");
            var start=earth.view();long now=earth.motionStart;
            earth.animate(now+260_000_000L);assert !earth.view().equals(start)&&earth.to!=null;
            earth.animate(now+520_000_000L);assert earth.to==null;
            var image=new BufferedImage(380,360,BufferedImage.TYPE_INT_RGB);
            var g=image.createGraphics();
            try{
                earth.render(g,now);assert earth.visibleAt==now&&earth.drawAt==Long.MIN_VALUE;
                earth.render(g,now+230_000_000L);assert earth.drawAt==now+230_000_000L;
                earth.render(g,now+570_000_000L);assert earth.route("FN20","JO61VC")!=null;
            }finally{g.dispose();}
            toggle(home);assert earth.speaker==null&&log.map.speaker==null;
            app.radio.compass.doClick(0);assert face.showingLocation()&&earth.speaker==null;
            toggle(log);assert face.showingLocation()&&earth.speaker!=null;
            app.radio.compass.doClick(0);assert !face.showingLocation()&&earth.speaker!=null;
            s.skippedThrough=1;desk.trackSpeaker(System.nanoTime());assert earth.speaker==null;
            s.stream=2;desk.trackSpeaker(System.nanoTime());assert earth.speaker!=null;
            s.speaker="";desk.trackSpeaker(System.nanoTime());
            earth.animate(earth.motionStart+600_000_000L);
            assert earth.speaker==null&&earth.view().equals(start)&&earth.rotate;
            s.stream=3;s.speaker="3100003";
            s.latest=s.live=new Journal.Entry("1700000000000-def","",s.speaker,"TG 91",12,"","BRANDMEISTER");
            face.begin(s.speaker);desk.trackSpeaker(System.nanoTime());assert earth.speaker==null;
            app.contacts.list.add(LogbookTest.row("LA1ABC",1700000000000L));
            app.prefs.node("callerCache/liveDirectory").put(s.speaker,"LA1ABC;Alex;"+(System.currentTimeMillis()+60000)+";Oslo, Norway");
            app.radio.refresh();desk.trackSpeaker(System.nanoTime());
            assert earth.speaker!=null&&earth.speaker.equals(log.map.speaker);
            String oslo=earth.speaker.grid();
            assert home.receiving.getText().contains("City estimate")&&home.receiving.getText().contains("Oslo");
            assert !home.receiving.getText().contains(oslo)&&face.grid.isEmpty()&&face.gridFor("LA1ABC").isEmpty();
            assert !face.showingLocation();
            app.radio.compass.doClick(0);
            assert face.showingLocation()&&face.displayPoint.equals(oslo)&&face.city.equals("Oslo, Norway");
            assert face.globe.onlyGrid.equals(oslo)&&face.until>Master.now();
            var pane=desk.recentPane;
            app.journal.insert(s.live);pane.history.setSize(1100,300);pane.refresh();
            var line=pane.lines.getFirst();
            assert line.grid.getText().equals("—")&&line.distance.getText().equals(home.gridDistance(oslo));
            assert line.distance.getToolTipText().contains("City estimate");
            var fields=pane.selected.clone();
            pane.selected.clear();pane.selected.add(RecentPane.Field.DISTANCE);
            pane.history.setSize(420,300);pane.refresh();
            assert !line.location.isVisible()&&!line.grid.isVisible()&&line.distance.isVisible();
            assert line.distance.getText().equals(home.gridDistance(oslo))&&line.distance.getToolTipText().contains("Oslo");
            log.home.setText("");pane.refresh();
            assert line.distance.getText().equals("—")&&line.distance.getToolTipText()==null;
            log.home.setText("FN20");pane.selected.addAll(fields);pane.history.setSize(1100,300);pane.refresh();
            assert line.distance.getText().equals(home.gridDistance(oslo));
            System.out.println("PASS city distance with Location and Grid hidden, missing home and restored home");
            log.miles.doClick(0);pane.refresh();assert line.distance.getText().endsWith(" km");log.miles.doClick(0);
            now=earth.motionStart;earth.animate(now+530_000_000L);
            var canvas=image.createGraphics();
            try{
                earth.render(canvas,now+530_000_000L);earth.render(canvas,now+850_000_000L);
                assert earth.drawAt!=Long.MIN_VALUE&&earth.route("FN20",oslo)!=null;
            }finally{canvas.dispose();}
            s.speaker="";desk.trackSpeaker(System.nanoTime());
            assert earth.speaker==null&&log.stations().get("LA1ABC").equals(oslo)&&log.pinLabel("LA1ABC",oslo).contains("Oslo");
            assert log.missingGrids().contains("LA1ABC");
            app.prefs.node("callerCache/liveDirectory").put("3100003","LA1ABC;Alex;"+(System.currentTimeMillis()+60000)+";Norway");
            s.speaker="3100003";face.begin("LA1ABC");desk.trackSpeaker(System.nanoTime());pane.refresh();
            assert face.showingLocation()&&face.displayPoint.equals(oslo)&&face.city.equals("Oslo, Norway");
            assert line.grid.getText().equals("—")&&line.distance.getText().equals(home.gridDistance(oslo));
            app.prefs.node("callerCache/liveDirectory").put("3100003","LA1ABC;Alex;"+(System.currentTimeMillis()+60000)+";Sweden");
            desk.trackSpeaker(System.nanoTime());pane.refresh();
            assert face.displayPoint.isEmpty()&&line.distance.getText().equals("—");
            s.speaker="";
            app.prefs.node("callerCache/liveDirectory").put("3100003","LA1ABC;Alex;"+(System.currentTimeMillis()+60000));
            pane.refresh();assert line.distance.getText().equals(home.gridDistance(oslo));
            assert GridLookup.savedCity(app,"N1ABC","LA1ABC").isEmpty();
            var copy=DeviceCopy.capture(app,"N0ABC");
            assert !copy.grids.containsKey("LA1ABC")&&!copy.estimates.containsKey("LA1ABC");
            assert !app.contacts.list.getFirst().has("grid")&&!app.contacts.list.getFirst().has("estimate");
            app.prefs.node("callerGrids").put("LA1ABC","JO59AX");
            s.speaker="3100003";face.begin("LA1ABC");desk.trackSpeaker(System.nanoTime());
            assert earth.speaker.label().equals("JO59AX")&&log.stations().get("LA1ABC").equals("JO59AX")&&log.cities.isEmpty();
            assert !log.missingGrids().contains("LA1ABC");
            pane.refresh();
            assert face.displayPoint.equals("JO59AX")&&face.city.isEmpty()&&line.grid.getText().equals("JO59AX");
            assert !line.distance.getToolTipText().contains("City estimate");
            s.stream++;s.speaker="3100004";
            s.latest=s.live=new Journal.Entry("1700000000001-aaa","",s.speaker,"TG 91",12,"","BRANDMEISTER");
            face.begin(s.speaker);app.radio.refresh();desk.trackSpeaker(System.nanoTime());assert earth.speaker==null;
            app.prefs.node("callerCache/liveDirectory").put(s.speaker,"LA2ABC;Pat;"+(System.currentTimeMillis()+60000)+";Oslo, Norway");
            app.radio.refresh();assert earth.speaker!=null&&earth.speaker.call().equals("LA2ABC");
            toggle(home);assert earth.speaker==null&&face.showingLocation()&&face.displayPoint.equals(oslo);
            app.journal.rows.set(0,s.live);
            for(String[] hint:new String[][]{
                    {"Kyoto-City Kyoto, Kinki, Japan","Kyoto, Japan"},
                    {"Saidabad. Hyderabad, Telangana, India","Hyderabad, Telangana, India"},
                    {"Estero, FL, United States","Estero, Florida, USA"}}){
                app.prefs.node("callerCache/liveDirectory").put(s.speaker,"LA2ABC;Pat;"+(System.currentTimeMillis()+60000)+";"+hint[0]);
                app.radio.refresh();pane.refresh();
                String point=CityIndex.projection(hint[1]);
                assert Bearing.valid(point)&&face.showingLocation()&&face.displayPoint.equals(point):hint[0];
                assert face.grid.isEmpty()&&line.grid.getText().equals("—");
                assert line.distance.getText().equals(home.gridDistance(point))&&line.distance.getToolTipText().contains(hint[0]);
            }
            assert CityIndex.projection("Kyoto-City Kyoto, Tokyo, Japan").isEmpty();
            assert CityIndex.projection("Saidabad. Hyderabad, Kerala, India").isEmpty();
            app.prefs.node("callerCache/liveDirectory").put(s.speaker,"LA2ABC;Pat;"+(System.currentTimeMillis()+60000)+";Springfield, USA");
            app.radio.refresh();assert !face.showingLocation()&&face.displayPoint.isEmpty();
            app.journal.rows.set(0,s.live);pane.refresh();assert line.distance.getText().equals("—");
            System.out.println("PASS city compass without globe, Recent distance in both units, grid override and ambiguous city");
            s.speaker="";desk.trackSpeaker(System.nanoTime());
            assert earth.speaker==null&&!log.stations().containsKey("LA2ABC")&&GridLookup.savedCity(app,"N0ABC","LA2ABC").isEmpty();
            System.out.println("PASS Oslo city animation, logbook fallback, ambiguity and saved grid priority");
            System.out.println("PASS independent globe and compass, delayed DMR, animated camera and arc, skip, return");
        }finally{app.session=null;app.dispose();}
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!GlobeSpeakerTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            assert CityIndex.ready.get()!=null;
            assert CityIndex.projection("Oslo, Norway").equals(Bearing.locator(59.91273,10.74609));
            assert CityIndex.projection("Springfield, USA").isEmpty();
            assert CityIndex.projection("Portland, Oregon, USA").startsWith("CN85");
            assert CityIndex.projection("Oslo, Florida, Norway").isEmpty();
            assert CityIndex.projection("Norway").isEmpty();
            assert CityIndex.projection(GridServices.place("","Oslo","Norway")).isEmpty();
            assert CityIndex.projection(GridServices.place("Oslo","Oslo","Norway")).startsWith("JO59");
            var service=new GridServices();
            assert service.resolve("N0ABC","LA1ABC",call->{service.place="Oslo, Norway";return "";},()->true).isEmpty();
            assert service.place.equals("Oslo, Norway");
            SwingUtilities.invokeAndWait(()->{try{verify();}catch(Exception ex){throw new RuntimeException(ex);}});
        }catch(Throwable failure){failure.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
