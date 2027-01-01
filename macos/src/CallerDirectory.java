package local.relay.voice;

import java.net.*;
import java.util.*;
import java.util.prefs.Preferences;
import java.util.concurrent.*;
import javax.swing.SwingUtilities;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

final class CallerDirectory {
    record Key(String type,String raw){}
    record Match(String call,String first,String place){
        Match(String call,String first){this(call,first,"");}
    }
    record Miss(String reason,long until){}
    interface Source { Match fetch(Key key,java.util.function.BooleanSupplier active)throws Exception; }
    final Preferences prefs;
    final Runnable changed;
    final Map<Key,Miss> misses=new LinkedHashMap<>();
    final Set<Key> pending=new HashSet<>();
    final Semaphore workers=new Semaphore(3);
    volatile int epoch;
    Source source=CallerDirectory::fetch;
    CallerDirectory(Preferences prefs,Runnable changed){
        this.prefs=prefs;this.changed=changed;
        // Keep the separate cache namespaces, but collapse old opt-outs.
        for(String key:new String[]{"starNames","ysfNames","m17Names"}){
            if(prefs.get(key,null)==null)continue;
            if(!prefs.getBoolean(key,true))prefs.putBoolean("liveDirectory",false);
            prefs.remove(key);
        }
    }
    static String type(QuickTune.Mode mode){
        return switch(mode){
            case DSTAR->"starNames";case M17->"m17Names";case YSF->"ysfNames";case NXDN->"nxdnNames";
            case BRANDMEISTER,P25->"liveDirectory";default->mode.network!=null?"liveDirectory":"";
        };
    }
    static boolean numeric(String type){return type.equals("liveDirectory")||type.equals("nxdnNames");}
    boolean enabled(Key k){return !k.type.isEmpty()&&prefs.getBoolean(k.type.equals("nxdnNames")?"nxdnNames":"liveDirectory",true);}
    Preferences cache(Key k){return prefs.node("callerCache").node(k.type);}
    Match get(Key k){
        if(!enabled(k)||k.raw.length()>32||k.raw.isBlank())return null;
        String[] fields=cache(k).get(k.raw,"").split(";",-1);
        if((fields.length!=3&&fields.length!=4)||!Contact.valid(fields[0]))return null;
        try{if(Long.parseLong(fields[2])>System.currentTimeMillis())return new Match(fields[0],fields[1],fields.length==4?fields[3]:"");}
        catch(NumberFormatException ignored){}
        return null;
    }
    String reason(Key k){
        if(!enabled(k))return "Lookup off";
        if(pending.contains(k))return "Looking up";
        var miss=misses.get(k);
        return miss!=null&&miss.until>Master.now()?miss.reason:"Look up caller ID";
    }
    void reset(){epoch++;pending.clear();misses.clear();}
    void request(Key k){
        if(!enabled(k)||(k.type.equals("nxdnNames")?Nxdn.radioId(k.raw)==0:numeric(k.type)?!LoginInput.id(k.raw):!Contact.valid(k.raw))||get(k)!=null)return;
        var miss=misses.get(k);
        if(miss!=null&&miss.until>Master.now()||pending.size()>=32||!pending.add(k))return;
        int ticket=epoch;
        Thread.ofVirtual().start(()->{
            Match value=null;String error="No match";
            try{
                workers.acquire();
                try{if(ticket==epoch&&enabled(k))value=source.fetch(k,()->ticket==epoch&&enabled(k));}
                finally{workers.release();}
            }catch(Exception ex){error="Directory unavailable";}
            Match result=value;String reason=error;
            SwingUtilities.invokeLater(()->{
                if(ticket!=epoch)return;
                pending.remove(k);if(!enabled(k))return;
                if(result==null){
                    if(misses.size()>=256)misses.remove(misses.keySet().iterator().next());
                    misses.put(k,new Miss(reason,Master.now()+60000));
                }else cache(k).put(k.raw,result.call+";"+result.first+";"+(System.currentTimeMillis()+86400000L)+";"+result.place);
                changed.run();
            });
        });
    }
    static final Object NXDN_LOCK=new Object();
    static Match fetch(Key k,java.util.function.BooleanSupplier active)throws Exception{
        if(k.type.equals("nxdnNames")){
            synchronized(NXDN_LOCK){
                if(!active.getAsBoolean())return null;
                if(NxdnDirectory.due())NxdnDirectory.refresh(active);
                var row=NxdnDirectory.current.find(Nxdn.radioId(k.raw));
                return row==null?null:new Match(row.call,row.first);
            }
        }
        var conn=(HttpURLConnection)URI.create("https://radioid.net/api/users?"+(numeric(k.type)?"id=":"callsign=")+URLEncoder.encode(k.raw,UTF_8)).toURL().openConnection();
        conn.setInstanceFollowRedirects(false);conn.setConnectTimeout(6000);conn.setReadTimeout(8000);
        var match=new CallerName(k.raw);
        String place="";
        try(var in=conn.getInputStream()){
            byte[] data=in.readNBytes(65537);if(data.length>65536)throw new java.io.IOException();
            var json=new JSONObject(new String(data,UTF_8));var list=json.getJSONArray("results");
            if(json.optInt("pages",1)>1||json.optInt("count",list.length())>list.length())return null;
            for(int i=0;i<list.length();i++){
                var row=list.getJSONObject(i);String id=row.optString("id");
                if(id.isEmpty())id=row.optString("radio_id");
                match.add(id,row.optString("callsign"),row.optString("fname"));
                if(k.raw.equalsIgnoreCase(numeric(k.type)?id:row.optString("callsign")))
                    place=GridServices.place(row.optString("city"),row.optString("state"),row.optString("country"));
            }
        }finally{conn.disconnect();}
        return match.call().isEmpty()?null:new Match(match.call(),match.firstFor(match.call()),place);
    }
}
