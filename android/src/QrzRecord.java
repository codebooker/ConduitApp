package local.relay.voice;

import android.content.SharedPreferences;
import org.json.JSONObject;

/** The per-contact processing lock is held by Journal or QrzJob for the whole attempt. */
final class QrzRecord {
    private final SharedPreferences db;
    private final String id;
    private String expected;
    boolean claimed;
    QrzRecord(SharedPreferences db,String id,String snapshot){
        this.db=db;this.id=id;expected=snapshot;
    }
    boolean current(){return QrzDelivery.unchanged(expected,db.getString(id,null));}
    boolean claim()throws Exception{
        if(claimed||!current())return false;
        JSONObject contact=new JSONObject(expected);
        if(!id.equals(contact.optString("id"))||!contact.optBoolean("saved")||contact.optBoolean("sent")||contact.optBoolean("qrzFound"))return false;
        // Persist the uncertain outcome before the HTTP request. A restart cannot requeue it.
        contact.remove("qrzQueue");contact.put("qrzIssue",QrzDelivery.UNKNOWN);
        String marker=contact.toString();
        if(!db.edit().putString(id,marker).commit())throw new java.io.IOException();
        expected=marker;claimed=true;
        return true;
    }
    boolean finish(String result)throws Exception{
        if(!current())return false;
        JSONObject contact=new JSONObject(expected);
        if(!id.equals(contact.optString("id"))||contact.optBoolean("sent")||contact.optBoolean("qrzFound"))return false;
        contact.remove("qrzQueue");
        if("OK".equals(result)){
            if(!claimed)return false;
            contact.remove("qrzIssue");contact.put("sent",true);
        }else contact.put("qrzIssue",result);
        return db.edit().putString(id,contact.toString()).commit();
    }
}
