package local.relay.voice;

import javax.swing.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.formdev.flatlaf.FlatDarkLaf;

public class GridLookupTest {
    static Conduit app;
    static RadioFace face;
    static Session radio;
    static void fallback()throws Exception{
        if(!Vault.keys.absolutePath().startsWith("/Conduit-layout-"))throw new AssertionError();
        System.loadLibrary("relay");
        var services=new GridServices();
        String mine="N0ABC",peer="OK2CQR";
        var calls=new java.util.ArrayList<String>();
        assert services.hamdb("K1ABC",new org.json.JSONObject().put("call","K1ABC").put("grid","FN20").put("addr1","123 Main").put("addr2","Trenton").put("state","NJ").put("country","USA")).equals("FN20");
        assert services.place.equals("Trenton, NJ, USA");
        assert GridServices.place("München","","Germany").equals("München, Germany");
        assert GridServices.place("unknown","null","").isEmpty();
        var slot="qrz."+mine;
        Vault.save(slot,"fixture");
        Vault.save("qrzxml."+mine,new org.json.JSONObject().put("user",mine).put("pass","fixture").toString());
        Vault.save("hamqth."+mine,"hqk_"+"a".repeat(64));
        String result="RESULT=OK&COUNT=1&ADIF=&lt;call:6&gt;OK2CQR\n&lt;my_gridsquare:4&gt;FN20\n&lt;gridsquare:6&gt;jo70gg\n&lt;eor&gt;";
        assert GridServices.logGrid(result,peer).equals("JO70GG");
        assert GridServices.logGrid(result,mine).isEmpty();
        assert GridServices.logGrid(result.replace("jo70gg","ZZ99XX"),peer).isEmpty();
        services.transport=(url,form,bearer)->{
            calls.add(url);
            if(url.equals(GridServices.BOOK)){
                assert form.contains("ACTION=FETCH")&&form.contains("CALL%3AOK2CQR")&&bearer==null;
                return result;
            }
            if(url.equals(GridServices.XML)){
                assert bearer==null;
                return form.startsWith("username=")?"<QRZDatabase><Session><Key>test</Key></Session></QRZDatabase>":
                    "<QRZDatabase><Callsign><call>OK2CQR</call><grid>JO70</grid><addr2>Neratovice</addr2><country>Czech Republic</country></Callsign><Session><Key>test</Key></Session></QRZDatabase>";
            }
            assert url.startsWith(GridServices.HQ+peer)&&form==null&&bearer.startsWith("hqk_");
            return new org.json.JSONObject().put("callsign",peer).put("location",new org.json.JSONObject().put("grid","JO70GG")).toString();
        };
        assert services.resolve(mine,peer,c->"JN89",()->true).equals("JN89")&&calls.isEmpty();
        assert services.resolve(mine,peer,c->"",()->true).equals("JO70GG")&&calls.size()==1;
        Vault.forget(slot);
        assert services.resolve(mine,peer,c->{throw new java.io.IOException();},()->true).equals("JO70")&&calls.size()==3;
        assert services.resolve(mine,peer,c->"",()->true).equals("JO70")&&calls.size()==4;
        assert services.place.equals("Neratovice, Czech Republic");
        Vault.forget("qrzxml."+mine);
        assert services.resolve(mine,peer,c->"",()->true).equals("JO70GG")&&calls.size()==5;
        assert services.resolve(mine,peer,c->"",()->false).isEmpty()&&calls.size()==5;
        Vault.forget("hamqth."+mine);
        assert services.resolve(mine,peer,c->"",()->true).isEmpty()&&calls.size()==5;
        var credentials=new org.json.JSONObject().put("user",mine).put("pass","fixture");
        assert services.testXml(credentials,peer).startsWith("Verified · OK2CQR · JO70");
        services.transport=(url,form,bearer)->"<QRZDatabase><Session><Error>Login failed</Error></Session></QRZDatabase>";
        assert services.testXml(credentials,peer).startsWith("Login failed");
        System.out.println("PASS HamDB, read-only QRZ log, XML session reuse, HamQTH, missing credentials and cancellation");
    }
    static void drain()throws Exception{
        face.grids.worker.submit(()->{}).get(3,TimeUnit.SECONDS);
        SwingUtilities.invokeAndWait(()->{});
    }
    public static void main(String[] args){
        try{
            if(!Boolean.getBoolean("conduit.layoutTest"))throw new AssertionError();
            fallback();
            var requests=new AtomicInteger();
            var gate=new CountDownLatch(1);
            SwingUtilities.invokeAndWait(()->{
                try{
                    FlatDarkLaf.setup();Skin.theme();app=new Conduit();app.station.call.setText("N0ABC");
                    app.station.target.setText("91");app.station.id.setText("3100001");app.station.secret.setText("fixture");
                    radio=new Session(app,true);radio.link=app.station.create(radio);app.session=radio;
                    face=app.desk.face;app.contacts.globe.home.setText("FN20");
                    face.grids.source=call->{requests.incrementAndGet();gate.await(3,TimeUnit.SECONDS);return "JO61VC";};
                    assert face.grids.enabled();
                    app.prefs.putBoolean("hamdb",false);
                    app.state.setText("Receiving");face.begin("K1ABC");
                    assert face.grid.isEmpty()&&!face.grids.enabled();
                    app.prefs.putBoolean("hamdb",true);
                    for(String bad:new String[]{"1234567","N0ABC","K1ABC/P",""})face.begin(bad);
                    face.begin("K1ABC");face.begin("K1ABC");face.begin("N0ABC");
                    radio.signal.accept(false,false,4);radio.startStats();radio.signal.accept(false,false,1);
                    radio.signal.filled(160);radio.drops++;radio.signal.underruns++;
                    String stats=radio.lastStats(1);
                    assert stats.contains("50% loss")&&stats.contains("20 ms filled")&&stats.contains("Drops 1"):stats;
                }catch(Exception e){throw new RuntimeException(e);}
            });
            gate.countDown();drain();
            SwingUtilities.invokeAndWait(()->{
                assert face.call.equals("N0ABC")&&face.grid.isEmpty()&&requests.get()==1;
                face.begin("K1ABC");
                assert face.approximate&&face.grid.equals("JO61VC")&&face.until>Master.now();
                assert face.gridFor("K1ABC").isEmpty()&&GridLookup.saved(app,"N0ABC","K1ABC").isEmpty();
                var logged=LogbookTest.row("K1ABC",1700000000000L);
                app.contacts.list.add(logged);face.grids.logged(logged);
                assert GridLookup.saved(app,"N0ABC","K1ABC").equals("JO61VC")&&requests.get()==1;
                app.contacts.list.remove(logged);app.prefs.node("gridEstimates").node("N0ABC").remove("K1ABC");
                face.grids.reset();app.prefs.putBoolean("hamdb",false);face.begin("K1ABC");assert face.grid.isEmpty();
                face.grids.manual("K1ABC",message->{});
            });
            drain();
            SwingUtilities.invokeAndWait(()->{
                assert requests.get()==2&&app.contacts.list.isEmpty()&&face.grid.equals("JO61VC");
                assert GridLookup.saved(app,"N0XYZ","K1ABC").isEmpty();
                app.contacts.list.add(new org.json.JSONObject().put("mine","N0ABC").put("peer","K1ABC"));
                var map=app.contacts.globe;
                assert map.stations().get("K1ABC").equals("JO61VC")&&map.approximate.contains("K1ABC");
                app.prefs.node("callerGrids").put("K1ABC","FN31");face.begin("K1ABC");
                assert !face.approximate&&face.grid.equals("FN31")&&map.stations().get("K1ABC").equals("FN31");
            });
            SwingUtilities.invokeAndWait(()->{
                app.prefs.putBoolean("hamdb",true);app.radio.compass.setSelected(false);
                var row=LogbookTest.row("K2ABC",1700000001000L);app.contacts.list.add(row);
                face.grids.logged(row);face.grids.logged(row);
            });
            drain();drain();
            Vault.save("hamqth.N0ABC","hqk_"+"a".repeat(64));
            SwingUtilities.invokeAndWait(()->{
                assert requests.get()==3;
                for(var globe:new World[]{app.contacts.globe,app.desk.homeGlobe})
                    assert "JO61VC".equals(globe.stations().get("K2ABC"))&&globe.approximate.contains("K2ABC");
                app.radio.compass.setSelected(true);
                radio.online=true;radio.stream=7;radio.speaker="VK2GAP";
                radio.latest=radio.live=new Journal.Entry("1700000000100-abc","","VK2GAP","TG 91",15,"","BRANDMEISTER");
                face.grids.source=call->"";
                face.grids.services.transport=(url,form,bearer)->{
                    assert url.startsWith(GridServices.HQ+"VK2GAP");
                    return "{\"callsign\":\"VK2GAP\",\"qth\":\"Sydney\",\"country\":\"Australia\",\"location\":{\"grid\":\"QF56IF\"}}";
                };
                face.begin("VK2GAP");app.state.setText("Transcription saved");
            });
            drain();
            SwingUtilities.invokeAndWait(()->{
                app.desk.trackSpeaker(System.nanoTime());
                assert face.grid.equals("QF56IF")&&face.approximate&&face.showingLocation();
                assert app.desk.homeGlobe.receiving.getText().contains("Sydney, Australia");
                assert app.contacts.globe.receiving.getText().contains("Sydney, Australia");
                assert face.grids.place("VK2GAP","FN20").isEmpty();
                assert face.grids.place("K2ABC","QF56IF").isEmpty();
                face.until=0;assert face.showingLocation();
                face.begin("VK2GAP");app.desk.trackSpeaker(System.nanoTime());
                assert face.showingLocation()&&face.until==0;
                app.prefs.putBoolean("followSpeaker",false);assert !face.showingLocation();
                app.prefs.putBoolean("followSpeaker",true);
                app.contacts.list.add(new org.json.JSONObject().put("mine","N0ABC").put("peer","VK2GAP").put("estimate","QF56AB"));
                app.desk.update.run();
                assert face.grid.equals("QF56AB")&&face.showingLocation()&&app.desk.homeGlobe.map.speaker.grid().equals(face.grid);
                radio.speaker="";app.desk.trackSpeaker(System.nanoTime());assert !face.showingLocation();
            });
            Conduit.profile.removeNode();
            System.out.println("PASS opt-in, late caller, deduplication, session estimates, manual pins, saved priority and per-call counters");
            System.exit(0);
        }catch(Throwable e){e.printStackTrace();System.exit(1);}
    }
}
