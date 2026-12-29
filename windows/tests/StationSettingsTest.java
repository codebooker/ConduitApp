package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import javax.swing.*;
import java.util.HashSet;
import static local.relay.voice.QuickTune.Mode.*;

public final class StationSettingsTest {
    static JButton result(SettingsIndex settings,String query,String expected){
        settings.searchSettings.setText(query);
        var first=(JButton)settings.matches.getComponent(0);
        assert expected.equals(first.getAccessibleContext().getAccessibleName()):query;
        return first;
    }
    static void verify()throws Exception{
        FlatDarkLaf.setup();Skin.theme();
        var app=new Conduit();
        try{
            var station=app.station;
            var settings=app.desk.settings;
            var editors=settings.editors;
            assert station.current==BRANDMEISTER;
            for(var b:settings.keywords.keySet())assert !b.getAccessibleContext().getAccessibleName().equals("Favorites");
            for(String query:new String[]{"NXDN radio ID","P25 ID","callsign","DMR ID"})
                result(settings,query,StationEditors.IDENTITY);
            result(settings,"HamDB","Caller compass");
            result(settings,"BrandMeister master","DMR networks");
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
            station.masters.setSelectedItem(BrandMeisterMaster.options[1]);
            station.masters.setSelectedItem(BrandMeisterMaster.CUSTOM);
            assert station.host.getText().equals("custom.example");
            station.lock(true);assert !station.masters.isEnabled();
            station.lock(false);
            station.save();
            var restored=new Station(BRANDMEISTER);
            assert restored.masters.getSelectedItem()==BrandMeisterMaster.CUSTOM;
            assert restored.host.getText().equals("custom.example");
            station.mode.setSelectedIndex(P25.ordinal());
            station.target.setText("31313");
            station.prefs.node(TGIF.name()).put("id","7654321");
            station.id.setText("2345678");
            station.save();
            result(settings,"callsign",StationEditors.IDENTITY).doClick(0);
            assert settings.current==editors.identity;
            assert editors.p25.getText().equals("2345678");
            editors.call.setText("N0ABC");editors.dmr.setText("1234567");editors.nx.setText("4567");
            editors.saveIdentity();
            assert station.id.getText().equals("2345678");
            assert new Station(BRANDMEISTER).id.getText().equals("1234567");
            assert new Station(NXDN).id.getText().equals("4567");
            assert new Station(TGIF).id.getText().equals("7654321");
            assert new Station(FREE).id.getText().equals("1234567");
            assert Station.validNxdn("")&&Station.validNxdn("1")&&Station.validNxdn("65534");
            assert !Station.validNxdn("0")&&!Station.validNxdn("65535")&&!Station.validNxdn("-1");
            editors.open(false);editors.dmr.setText("7654321");settings.goBack();
            editors.open(false);assert editors.dmr.getText().equals("1234567");
            editors.p25.setText("");editors.saveIdentity();
            assert station.id.getText().equals("1234567");
            result(settings,"IAX node","IAX Direct").doClick(0);
            assert settings.current==editors.iax;
            editors.password.setText("fixture");editors.server.setText("test.invalid");
            assert editors.password.getPassword().length==0;
            editors.password.setText("fixture");settings.select("Settings");
            assert editors.password.getPassword().length==0;
            assert station.current==P25&&station.target.getText().equals("31313");
            assert app.prefs.getInt("lastNetwork",-1)==P25.ordinal()&&app.session==null;
            station.mode.setSelectedIndex(BRANDMEISTER.ordinal());
            station.target.setText("3100");station.save();station.protectLogin("fixture");
            assert station.savedLogin();
            station.masters.setSelectedItem(BrandMeisterMaster.options[0]);
            assert !station.savedLogin();
            station.masters.setSelectedItem(BrandMeisterMaster.CUSTOM);
            assert station.savedLogin();
            editors.open(true);editors.node.setText("12345");editors.server.setText("test.invalid:4569");
            editors.user.setText("fixture");editors.password.setText("fixture");editors.saveIax();
            assert settings.current!=editors.iax&&editors.password.getPassword().length==0;
            assert station.current==BRANDMEISTER&&station.target.getText().equals("3100")&&station.savedLogin();
            assert app.prefs.getInt("lastNetwork",-1)==BRANDMEISTER.ordinal()&&app.session==null;
            var saved=new Station(IAX);assert saved.savedLogin()&&saved.target.getText().equals("12345");
            saved.host.setText("other.invalid");assert !saved.savedLogin();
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
