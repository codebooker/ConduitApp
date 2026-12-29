package local.relay.voice;

final class SettingsFilterTest {
    public static void main(String[] args){
        for(String term:new String[]{"call sign","DMR ID","P25 radio ID","NXDN ID","callsign"})
            assert new SettingsFilter(term).matches("Call sign & radio IDs"):term;
        assert new SettingsFilter("BrandMeister master").matches("DMR networks");
        assert new SettingsFilter("HamDB").matches("Caller compass");
        assert new SettingsFilter("IAX node").matches("IAX Direct");
        System.out.println("PASS station settings search");
    }
}
