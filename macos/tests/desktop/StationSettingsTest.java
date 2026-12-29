package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import javax.swing.*;
import java.util.HashSet;
import static local.relay.voice.QuickTune.Mode.*;

public final class StationSettingsTest {
    static void verify()throws Exception{
        FlatDarkLaf.setup();Skin.theme();
        var app=new Conduit();
        try{
            var station=app.station;
            var settings=app.desk.settings;
            var editors=settings.editors;
            assert station.current==BRANDMEISTER;
            assert !settings.choices.containsKey("Favorites");
            for(String query:new String[]{"NXDN radio ID","P25 ID","callsign","DMR ID"})
                assert new SettingsFilter(query).matches(StationEditors.IDENTITY);
            assert new SettingsFilter("HamDB").matches("Caller compass");
            assert new SettingsFilter("BrandMeister master").matches("DMR networks");
            assert station.masters.getSelectedItem().toString().equals("United States · 3102");
            var hosts=new HashSet<String>();
            for(var master:BrandMeisterMaster.options){
                assert hosts.add(master.host());
                assert BrandMeisterMaster.find(master.host())==master;
            }
            assert hosts.size()==41;
            station.secret.setText("fixture");
            station.masters.setSelectedItem(BrandMeisterMaster.find("5051.master.brandmeister.network"));
            assert station.host.getText().equals("5051.master.brandmeister.network");
            assert !station.host.isEditable()&&station.secret.getPassword().length==0;
            station.masters.setSelectedItem(BrandMeisterMaster.CUSTOM);
            assert station.host.isEditable()&&station.host.getText().isEmpty();
            station.host.setText("custom.example");
            station.lock(true);assert !station.masters.isEnabled();
            station.lock(false);
            station.save();
            var restored=new Station(BRANDMEISTER);
            assert restored.masters.getSelectedItem()==BrandMeisterMaster.CUSTOM;
            assert restored.host.getText().equals("custom.example");
            station.mode.setSelectedIndex(P25.ordinal());
            station.target.setText("31313");
            station.id.setText("2345678");
            station.save();
            settings.choices.get(StationEditors.IDENTITY).doClick(0);
            assert settings.current==editors.identity;
            assert editors.p25.getText().equals("2345678");
            editors.call.setText("N0ABC");editors.dmr.setText("1234567");editors.nx.setText("4567");
            editors.saveIdentity();
            assert station.id.getText().equals("2345678");
            assert new Station(BRANDMEISTER).id.getText().equals("1234567");
            assert new Station(NXDN).id.getText().equals("4567");
            editors.open(false);
            editors.p25.setText("");editors.saveIdentity();
            assert station.id.getText().equals("1234567");
            settings.choices.get("IAX Direct").doClick(0);
            assert settings.current==editors.iax;
            editors.password.setText("fixture");editors.server.setText("test.invalid");
            assert editors.password.getPassword().length==0;
            editors.password.setText("fixture");settings.select("Settings");
            assert editors.password.getPassword().length==0;
            assert station.current==P25&&station.target.getText().equals("31313");
            assert app.prefs.getInt("lastNetwork",-1)==P25.ordinal()&&app.session==null;
            var face=app.desk.face;
            assert face.grids.callerLookup()&&!app.prefs.getBoolean("hamdb",false);
            app.prefs.putBoolean("hamdb",false);
            assert !face.grids.callerLookup();
            face.setLookup(true);assert !face.grids.callerLookup();
            face.setLookup(false);app.prefs.putBoolean("callerHamDB",true);
            assert face.grids.callerLookup()&&!app.prefs.getBoolean("hamdb",false);
            var services=face.grids.services;
            services.transport=(url,form,bearer)->{throw new AssertionError("unexpected fallback");};
            assert services.resolve("N0ABC","K1ABC",c->"FN20",()->true,false).equals("FN20");
            assert services.resolve("N0ABC","K1ABC",c->"",()->true,false).isEmpty();
            System.out.println("PASS station IDs, master selection, IAX isolation and caller privacy defaults");
        }finally{app.dispose();}
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!StationSettingsTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            SwingUtilities.invokeAndWait(()->{try{verify();}catch(Exception ex){throw new AssertionError(ex);}});
        }catch(Throwable t){t.printStackTrace();System.exit(1);}
        System.exit(0);
    }
}
