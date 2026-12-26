package local.relay.voice;

import android.content.SharedPreferences;
import org.json.JSONObject;

enum WrlState {
    MATCH("WRL · Review call sign"),EXCLUDED(""),WAITING("WRL · Needs call sign"),PAST("WRL · Local only"),PENDING("WRL pending"),SYNCED("WRL synced"),
    REVIEW("WRL · Check match"),CHANGED("WRL · Changed locally");
    private final String text;
    WrlState(String text){this.text=text;}
    String label(){return text;}
    boolean pending(){return this==PENDING||this==WAITING;}
    boolean needsReview(){return this==MATCH||this==REVIEW||this==CHANGED;}
    static String suggestion(SharedPreferences p,JSONObject row){
        String raw=p.getString("hint."+row.optString("id"),"");
        String prefix=StationCopy.key(row)+"\n"+row.optLong("time")+"\n";
        if(!raw.startsWith(prefix))return "";
        String peer=raw.substring(prefix.length());
        return Contact.valid(peer)&&!peer.equals(row.optString("mine"))?peer:"";
    }
    static WrlState of(SharedPreferences p,String call,JSONObject row){
        if(call.isEmpty()||!p.contains("sealed")||!call.equals(p.getString("call","")))return EXCLUDED;
        String id=row.optString("id"),key=StationCopy.key(row);
        if(!WrlContact.eligible(row,call)){
            if(!WrlContact.waiting(row,call))return EXCLUDED;
            if(!suggestion(p,row).isEmpty())return MATCH;
            return key.equals(p.getString("resolve."+id,""))?WAITING:EXCLUDED;
        }
        if(p.contains("send."+id)){
            if(!key.equals(p.getString("send."+id,"")))return CHANGED;
            return p.contains("conflict."+id)?REVIEW:PENDING;
        }
        if(p.contains("seen."+id))return key.equals(p.getString("seen."+id,""))?SYNCED:CHANGED;
        return PAST;
    }
}
