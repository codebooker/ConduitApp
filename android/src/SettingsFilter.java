package local.relay.voice;

import java.util.Locale;

/** Match task names, never account values or live status. */
final class SettingsFilter {
    private final String[] words;
    private static String normalize(String text){
        return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+"," ").trim();
    }
    SettingsFilter(String query){words=normalize(query).split(" ");}
    boolean matches(String label){
        String text=normalize(label+" "+aliases(label));
        for(String word:words)if(!text.contains(word))return false;
        return true;
    }
    private static String aliases(String label){
        switch(label){
            case "Call sign & radio IDs":return "callsign station identity operator dmr id p25 id nxdn id radioid";
            case "Preferred names":return "nickname contacts aliases";
            case "DMR networks":return "master server country region brandmeister brand meister bm tgif freedmr free dmr system x adn password hotspot security login";
            case "AllStarLink Node":return "asl registered node login password";
            case "AllStarLink AppAuth":return "asl web transceiver wt login password";
            case "EchoLink":return "login password proxy";
            case "IAX Direct":return "iax2 node login password";
            case "RadioID lookup":return "directory callsign caller names dmr p25 first names d star dstar ysf system fusion m17";
            case "NXDN lookup":return "nxdn pi star local directory";
            case "Radio meter":return "audio level rx stats packet loss gaps underruns dbfs ping latency dmr server rtt";
            case "Caller compass":return "hamdb ham db caller globe gps location map grid locator bearing distance direction every transmission";
            case "Sound":return "audio equalizer eq calibration microphone usb mic gain speaker headset headphones bluetooth volume automatic leveling level incoming voices target peak dbfs too quiet playback p25 noise reduction audio report lighter m17 transmit gain boost talk permit tone beep chirp";
            case "Push to talk":return "ptt receive only listen only rx lock transmit limit timer device buttons keyboard on screen bluetooth ble tid mic tidmic aina motorola handset pmmn4096b poc keys rocker";
            case "Radio notifications":return "alerts background lock screen notification";
            case "Recording & transcripts":return "recordings transcription whisper audio files";
            case "QRZ Logbook":return "key upload automatic log caller band";
            case "DigiQSL":return "cards qsl token qr logbook automatic";
            case "World Radio League Logbook":return "wrl key upload automatic sync qr";
            case "Export logbook":return "csv spreadsheet adif lotw";
            case "Guided setup":return "start fresh wizard";
            case "Device sync":return "transfer migrate copy phone qr code";
            case "Audio tests":return "radio check offline voice test parrot echo playback";
            case "Help":return "troubleshooting support";
            case "Join Conduit Discord":return "community support bugs";
            case "Conduit":return "version build";
            case "Radio companion":return "silent receive";
            case "Interface size":return "bigger text font zoom scale accessibility large";
            default:return "";
        }
    }
}
