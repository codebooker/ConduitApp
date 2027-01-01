package local.relay.voice;

final class SettingsFilterTest {
    public static void main(String[] args){
        for(String term:new String[]{"call sign","DMR ID","P25 radio ID","NXDN ID","callsign"})
            assert new SettingsFilter(term).matches("Call sign & radio IDs"):term;
        assert new SettingsFilter("BrandMeister master").matches("DMR networks");
        assert new SettingsFilter("HamDB").matches("Caller compass");
        assert new SettingsFilter("IAX node").matches("IAX Direct");
        for(String term:new String[]{"D-STAR","M17","System Fusion","first names","P25"})
            assert new SettingsFilter(term).matches("RadioID lookup"):term;
        assert new SettingsFilter("target peak").matches("Sound");
        System.out.println("PASS station settings search");
    }
}
