package local.relay.voice;

import java.time.Instant;
import java.util.*;
import org.json.JSONObject;

/** Unmarked QRZ/ADIF imports have no Conduit ID and may only retain UTC minutes. */
final class WrlMatches {
    private final Set<String> times=new HashSet<>();
    private static String mode(String s){
        return s.toUpperCase(Locale.ROOT).replace("-","").replace(" ","");
    }
    void add(JSONObject row,String station,String book){
        if(!station.equalsIgnoreCase(row.optString("stationCallsign").trim())||
            !book.equals(row.optString("logbookId")))return;
        String peer=row.optString("call").trim().toUpperCase(Locale.ROOT);
        if(!Contact.valid(peer))return;
        try{
            long minute=Instant.parse(row.getString("timestamp")).toEpochMilli()/60000;
            times.add(peer+"/"+minute+"/"+mode(row.getString("mode")));
        }catch(Exception ignored){}
    }
    boolean possible(JSONObject local){
        String prefix=local.optString("peer")+"/"+(local.optLong("time")/60000)+"/";
        return times.contains(prefix+"DIGITALVOICE")||times.contains(prefix+mode(Destination.mode(local.optString("target"))));
    }
}
