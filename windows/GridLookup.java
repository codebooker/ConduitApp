package local.relay.voice;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import javax.swing.*;

/** Heard-only estimates expire with the session. A logged station can keep its estimate. */
final class GridLookup {
    interface Source { String fetch(String call)throws Exception; }
    Source source=this::lookup;
    final GridServices services=new GridServices();
    final RadioFace face;
    final CompassSession session=new CompassSession();
    volatile int generation;
    final ExecutorService worker=Executors.newSingleThreadExecutor(r->{
        Thread t=new Thread(r,"Caller grids");t.setDaemon(true);return t;
    });
    GridLookup(RadioFace face){this.face=face;}
    String operator(){return Contacts.upper(face.app.station.call);}
    static boolean eligible(String mine,String call){
        return Contact.valid(mine)&&!mine.equals(call)&&Contact.valid(call)&&call.matches("(?=.*[A-Z])(?=.*[0-9])[A-Z0-9]{3,15}");
    }
    static String saved(Conduit app,String mine,String call){
        return eligible(mine,call)?app.prefs.node("gridEstimates").node(mine.replace('/','_')).get(call,""):"";
    }
    static String preferredEstimate(Conduit app,String mine,String call,String logged){
        String cached=saved(app,mine,call);
        if(!Bearing.valid(logged))logged="";
        return Bearing.valid(cached)&&cached.length()>logged.length()?cached:logged;
    }
    String estimate(String call){
        String mine=operator(),best="";
        for(var row:face.app.contacts.list)if(mine.equals(row.optString("mine"))&&call.equals(row.optString("peer"))){
            String grid=row.optString("estimate");
            if(Bearing.valid(grid)&&grid.length()>best.length())best=grid;
        }
        best=preferredEstimate(face.app,mine,call,best);
        if(!best.isEmpty())return best;
        return enabled()&&face.connection==face.app.session?session.estimate(call):"";
    }
    boolean callerLookup(){
        var prefs=face.app.prefs;
        return prefs.getBoolean("callerHamDB",prefs.getBoolean("hamdb",true));
    }
    boolean enabled(){return face.needsLocation()&&callerLookup();}
    record Place(String grid,String name){}
    final Map<String,Place> places=new HashMap<>();
    final Set<String> requestedPlaces=new HashSet<>();
    void reset(){generation++;session.reset();places.clear();requestedPlaces.clear();}
    String place(String call,String grid){
        var s=face.app.session;
        return place(call,grid,s==null?null:s.live);
    }
    String cityHint(String call,Journal.Entry entry){
        if(!Contact.valid(call))return "";
        String city=place(call,"",entry);
        if(!city.isEmpty()&&!CityIndex.projection(city).isEmpty())return city;
        String saved=savedCity(face.app,operator(),call);
        if(city.isEmpty())return saved;
        // A partial directory reply can omit the region or contain only the
        // country. Never replace a conflicting QTH with an older location.
        if(!saved.isEmpty()){
            var parts=saved.split(", *");
            var incoming=city.split(", *");
            if(incoming.length<parts.length){
                String first=CityIndex.key(incoming[0]),last=CityIndex.key(parts[parts.length-1]);
                if(!first.isEmpty()&&(incoming.length==1&&(first.equals(CityIndex.key(parts[0]))||first.equals(last))
                    ||incoming.length==2&&first.equals(CityIndex.key(parts[0]))&&last.equals(CityIndex.key(incoming[1]))))
                    return saved;
            }
        }
        return city;
    }
    String place(String call,String grid,Journal.Entry entry){
        var p=places.get(call);
        if(enabled()&&p!=null&&(!p.grid.isEmpty()||grid.isEmpty())){
            if(!p.grid.startsWith(grid)&&!grid.startsWith(p.grid))return "";
            if(!p.name.isEmpty())return p.name;
        }
        if(entry==null)return "";
        var match=face.app.radio.directory.get(face.app.radio.key(entry));
        return match!=null&&call.equals(match.call())?match.place():"";
    }
    // Separate operator-local display hints. Never export a synthetic grid.
    static String savedCity(Conduit app,String mine,String call){
        return eligible(mine,call)?app.prefs.node("globeCities").node(mine).get(call,""):"";
    }
    void rememberCity(String mine,String call,String place){
        if(eligible(mine,call)&&place.contains(", ")&&!place.equals(savedCity(face.app,mine,call)))
            face.app.prefs.node("globeCities").node(mine).put(call,place);
    }
    final Set<String> pendingLogs=new HashSet<>();
    void logged(org.json.JSONObject row){
        String mine=operator(),call=row.optString("peer");
        if(!face.app.prefs.getBoolean("hamdb",false)||!mine.equals(row.optString("mine"))||
           !eligible(mine,call)||!face.gridFor(call).isEmpty())return;
        String cached=estimate(call);
        if(Bearing.valid(cached)){pin(mine,call,cached);return;}
        String key=mine+"/"+call;
        if(!pendingLogs.add(key))return;
        // Run behind any live lookup. Its EDT callback may have populated the session.
        worker.execute(()->SwingUtilities.invokeLater(()->{
            if(!operator().equals(mine)||!face.app.prefs.getBoolean("hamdb",false)||!face.gridFor(call).isEmpty()){
                pendingLogs.remove(key);return;
            }
            String ready=estimate(call);
            if(Bearing.valid(ready)){pendingLogs.remove(key);pin(mine,call,ready);return;}
            worker.execute(()->{
                String result=services.resolve(mine,call,source,()->face.app.prefs.getBoolean("hamdb",false));
                SwingUtilities.invokeLater(()->{pendingLogs.remove(key);pin(mine,call,result);});
            });
        }));
    }
    void pin(String mine,String call,String grid){
        if(!Bearing.valid(grid)||!operator().equals(mine)||!face.app.prefs.getBoolean("hamdb",false)
            ||!face.gridFor(call).isEmpty()||face.app.contacts.list.stream().noneMatch(o->
                mine.equals(o.optString("mine"))&&call.equals(o.optString("peer"))))return;
        if(saved(face.app,mine,call).length()<grid.length())
            face.app.prefs.node("gridEstimates").node(mine.replace('/','_')).put(call,grid);
        if(call.equals(face.call))face.caller(call);
        face.app.contacts.refresh();face.app.desk.homeGlobe.map.repaint();face.app.desk.refresh();
    }
    void preview(String call,Consumer<String> done){
        String mine=operator();
        if(!eligible(mine,call)){done.accept("");return;}
        String local=face.gridFor(call);
        if(local.isEmpty())local=estimate(call);
        if(!local.isEmpty()){done.accept(local);return;}
        int ticket=generation;
        worker.execute(()->{
            String result=services.resolve(mine,call,source,()->ticket==generation);
            SwingUtilities.invokeLater(()->{if(ticket==generation&&mine.equals(operator()))done.accept(result);});
        });
    }
    void automatic(String call){
        var s=face.app.session;
        String mine=operator();
        if(s==null||s!=face.connection||!s.active||!enabled()||!eligible(mine,call))return;
        boolean known=!face.grid.isEmpty();
        if(known){
            if(!face.app.prefs.getBoolean("hamdb",false))return;
            if(!place(call,face.grid).isEmpty()||places.containsKey(call)||!requestedPlaces.add(call))return;
        }else{
            session.receive(call,false,true,false);
            if(!session.request(call))return;
        }
        int ticket=generation;
        worker.execute(()->{
            if(ticket!=generation||!s.active)return;
            String result=services.resolve(mine,call,source,()->ticket==generation&&s.active,face.app.prefs.getBoolean("hamdb",false));
            String name=services.place;
            boolean checkXml=services.fromLog&&name.isEmpty();
            SwingUtilities.invokeLater(()->{
                if(ticket!=generation||face.app.session!=s||!s.active||!enabled()||!operator().equals(mine))return;
                if(result.isEmpty()){
                    if(!known){
                        session.failed(call,Master.now());
                        if(!name.isEmpty())places.put(call,new Place("",name));
                    }
                    return;
                }
                places.put(call,new Place(result,name));
                if(!known)session.remember(call,result);
                if(face.call.equals(call)&&face.connection==s){
                    face.caller(call);
                    face.app.contacts.globe.refreshBoth();
                }
                if(checkXml&&ticket==generation&&enabled()&&s.active&&face.call.equals(call)){
                    worker.execute(()->{
                        var extra=services.matchingPlace(mine,call,result,()->ticket==generation&&s.active);
                        SwingUtilities.invokeLater(()->{
                            if(extra.isEmpty()||ticket!=generation||face.app.session!=s||!s.active||!enabled()||!operator().equals(mine))return;
                            places.put(call,new Place(result,extra));
                            if(face.call.equals(call))face.app.contacts.globe.refreshBoth();
                        });
                    });
                }
            });
        });
    }
    void manual(String call,Consumer<String> done){manual(call,()->true,done);}
    void manual(String call,java.util.function.BooleanSupplier active,Consumer<String> done){
        String mine=operator();
        if(!face.gridFor(call).isEmpty()){done.accept("Using saved grid");return;}
        if(!eligible(mine,call)){done.accept("Enter your call and a different valid caller first.");return;}
        worker.execute(()->{
            if(!active.getAsBoolean())return;
            String grid=services.resolve(mine,call,source,active);
            SwingUtilities.invokeLater(()->{
                if(!active.getAsBoolean())return;
                if(!mine.equals(operator())){done.accept("Station changed");return;}
                if(!face.gridFor(call).isEmpty()){done.accept("Using saved grid");return;}
                if(grid.isEmpty()){done.accept("No grid found · Check grid lookup services");return;}
                face.app.prefs.node("gridEstimates").node(mine.replace('/','_')).put(call,grid);
                if(call.equals(face.call))face.caller(call);
                if(face.app.contacts.list.stream().anyMatch(row->mine.equals(row.optString("mine"))&&call.equals(row.optString("peer"))))face.app.contacts.refresh();
                face.app.repaint();
                done.accept(call+"  ≈ "+grid);
            });
        });
    }
    String lookup(String station)throws Exception{
        javax.net.ssl.HttpsURLConnection c=(javax.net.ssl.HttpsURLConnection)
            new java.net.URL(CompassSession.endpoint(station)).openConnection();
        try{
            c.setUseCaches(false);c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(4000);c.setReadTimeout(6000);
            if(c.getResponseCode()!=200)throw new java.io.IOException("HamDB unavailable");
            try(java.io.InputStream in=c.getInputStream();java.io.ByteArrayOutputStream raw=new java.io.ByteArrayOutputStream()){
                byte[] chunk=new byte[1024];
                for(int n;(n=in.read(chunk))!=-1;){
                    if(raw.size()+n>16384)return "";
                    raw.write(chunk,0,n);
                }
                org.json.JSONObject result=new org.json.JSONObject(raw.toString("UTF-8")).getJSONObject("hamdb");
                if(!"OK".equals(result.getJSONObject("messages").optString("status")))return "";
                org.json.JSONObject record=result.getJSONObject("callsign");
                return services.hamdb(station,record);
            }
        }finally{c.disconnect();}
    }

}
