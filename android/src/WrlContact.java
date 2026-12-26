package local.relay.voice;

import org.json.JSONObject;
import java.time.Instant;
import java.util.UUID;

/** Only explicitly tagged Conduit internet QSOs cross this boundary. */
final class WrlContact {
    static final String PREFIX="Conduit internet contact. 70cm / 440 MHz are placeholders, no local RF. ";
    static final String TITLE="Conduit Radio App | ";
    // The destination is part of the sync key. Preserve network spellings
    // from both clients and undo only the display prefixes we add here.
    static String label(String target){
        if(target.matches("(REF|XRF|DCS)[0-9]{3} [A-Z]"))return "D-Star "+target.replace(" ","");
        if(target.startsWith("TG "))return "DMR BM "+target;
        if(target.matches("(TGIF|FreeDMR|System X|ADN|Direct|Private|PC|BrandMeister) .+"))return "DMR "+target;
        return target;
    }
    static String destination(String label){
        if(label.matches("D-Star (REF|XRF|DCS)[0-9]{3}[A-Z]"))return label.substring(7,13)+" "+label.substring(13);
        if(label.startsWith("DMR BM TG "))return label.substring(7);
        if(label.matches("DMR (TGIF|FreeDMR|System X|ADN|Direct|Private|PC|BrandMeister) .+"))return label.substring(4);
        return label;
    }
    static boolean eligible(JSONObject o,String call){
        String peer=o.optString("peer");
        return Contact.valid(peer)&&!call.equals(peer)&&savedInternet(o,call);
    }
    static boolean waiting(JSONObject o,String call){
        String peer=o.optString("peer"),target=o.optString("target");
        return LoginInput.id(peer)&&savedInternet(o,call)&&("DMR".equals(Destination.mode(target))||Destination.p25(target))
            &&DmrIdentity.mayResolve(peer,target,peer,o.optString("dmrId"));
    }
    private static boolean savedInternet(JSONObject o,String call){
        String target=o.optString("target");
        return call.equals(o.optString("mine"))&&Contact.valid(call)
            &&o.optBoolean("saved")&&!o.optBoolean("radio")&&o.optLong("time")>0
            &&StationCopy.clean(target)&&o.optString("id").matches("[a-f0-9-]{36}");
    }
    static JSONObject create(JSONObject o,String book)throws Exception{
        String target=o.getString("target");
        if(!eligible(o,o.getString("mine")))throw new IllegalArgumentException();
        return new JSONObject().put("programId","Conduit").put("logbookId",book)
            .put("stationCallsign",o.getString("mine")).put("call",o.getString("peer"))
            .put("timestamp",Instant.ofEpochMilli(o.getLong("time")).toString())
            .put("mode",Destination.mode(target)).put("band","70cm").put("freq",440.0)
            .put("notes",TITLE+label(target)+" | "+o.getString("id"));
    }
    static JSONObject parse(JSONObject remote,String call,String book){
        try{
            String notes=remote.getString("notes");
            if(!call.equals(remote.getString("stationCallsign"))||!book.equals(remote.getString("logbookId")))return null;
            String id,target;
            if(notes.startsWith(TITLE)){
                int split=notes.lastIndexOf(" | ");
                if(split<=TITLE.length())return null;
                id=notes.substring(split+3);
                target=destination(notes.substring(TITLE.length(),split));
            }else if(notes.startsWith(PREFIX)){
                String tail=notes.substring(PREFIX.length());
                if(tail.charAt(36)!=' ')return null;
                id=tail.substring(0,36);
                target=tail.substring(37);
            }else return null;
            if(id.length()!=36||!UUID.fromString(id).toString().equals(id))return null;
            JSONObject o=new JSONObject().put("id",id).put("mine",call).put("peer",remote.getString("call"))
                .put("time",Instant.parse(remote.getString("timestamp")).toEpochMilli())
                .put("target",target).put("band","").put("saved",true).put("radio",false);
            return eligible(o,call)?o:null;
        }catch(Exception ignored){return null;}
    }
    static boolean same(JSONObject a,JSONObject b){
        return b!=null&&StationCopy.key(a).equals(StationCopy.key(b));
    }
}
