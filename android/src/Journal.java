package local.relay.voice;
import android.app.AlertDialog;
import android.content.*;
import android.widget.*;
import android.view.*;
import android.os.*;
import java.util.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import org.json.JSONObject;
import org.json.JSONArray;

final class Journal {
    static native byte[] words(String model,String path,int rate);
    final Main ui;
    final PreferredNames preferred;
    final SharedPreferences prefs,contacts,clips,pins;
    StationHistory history=new StationHistory();
    final ExecutorService indexer=Executors.newSingleThreadExecutor();
    final SharedPreferences.OnSharedPreferenceChangeListener reindex=(db,key)->rebuild();
    volatile int revision;
    private ExchangeIndex exchanges;
    private int indexedRevision;
    final SharedPreferences.OnSharedPreferenceChangeListener onIdentity=(db,key)->{
        if(key==null||key.startsWith("dmr."))rebuild();
    };
    // SharedPreferences reports each key in a batch separately on the main
    // thread. Invalidate immediately but copy favorites and index only once.
    private final Handler changes=new Handler(Looper.getMainLooper());
    private final Runnable submitIndex=this::indexLatest;
    private boolean scheduled;
    void rebuild(){
        if(indexer.isShutdown())return;
        revision++;
        if(scheduled)return;
        scheduled=true;
        changes.post(submitIndex);
    }
    private void indexLatest(){
        scheduled=false;
        if(indexer.isShutdown())return;
        Map<Integer,String> favorites=new HashMap<>(ui.groups.names);
        int version=revision;
        indexer.execute(()->{
            if(version!=revision)return;
            StationHistory snapshot=new StationHistory();
            ExchangeIndex saved=new ExchangeIndex();
            for(Object raw:contacts.getAll().values())try{
                if(version!=revision||Thread.currentThread().isInterrupted())return;
                JSONObject o=new JSONObject(raw.toString());
                String peer=display(o,favorites),local=o.optString("mine");
                long when=o.optLong("time");
                snapshot.add(local,peer,when,o.optBoolean("saved"),o.optBoolean("sent"));
                saved.add(o.optString("id"),local,peer,o.optString("target"),o.optBoolean("radio"),when,
                    o.optBoolean("saved")||o.optBoolean("sent"));
            }catch(Exception ignored){}
            ui.runOnUiThread(()->{
                if(version!=revision||ui.isDestroyed()||indexer.isShutdown())return;
                history=snapshot;exchanges=saved;indexedRevision=version;ui.drawHistory();update();
            });
        });
    }
    void close(){changes.removeCallbacks(submitIndex);lookups.close();gridLookups.close();prefs.unregisterOnSharedPreferenceChangeListener(onIdentity);contacts.unregisterOnSharedPreferenceChangeListener(reindex);indexer.shutdownNow();}
    boolean pinned(String id){return pins.getBoolean(id,false);}
    void togglePin(String id){
        if(!clips.contains(id))return;
        boolean remove=pinned(id);
        if(remove)pins.edit().remove(id).apply();else pins.edit().putBoolean(id,true).apply();
        toast(remove?"Recording unpinned":"Pinned in Recordings");
    }
    final Whisper whisper;
    final ClipWriter writer;
    Button log,book,recall;
    final File folder;
    int recentNx;
    String recentId="",recent="",target="",txTarget="";
    long heard,tx;
    boolean nextReply;
    static final Set<String> processing=ConcurrentHashMap.newKeySet();
    static final ExecutorService network=Executors.newSingleThreadExecutor();
    Journal(Main m){
        ui=m;preferred=new PreferredNames(m);prefs=m.getSharedPreferences("journal",0);contacts=m.getSharedPreferences("contacts",0);
        // Preserve the old local roster setting and never silently opt a mode back in.
        if(!prefs.contains("nxdnNames")){
            prefs.edit().putBoolean("nxdnNames",directory())
                .putBoolean("liveDirectory",directory()&&prefs.getBoolean("starNames",true)
                    &&prefs.getBoolean("ysfNames",true)&&prefs.getBoolean("m17Names",true))
                .remove("starNames").remove("ysfNames").remove("m17Names").apply();
        }
        pins=m.getSharedPreferences("recordingPins",0);
        clips=m.getSharedPreferences("clips",0);whisper=new Whisper(m);
        folder=new File(m.getFilesDir(),"calls");folder.mkdirs();
        writer=new ClipWriter(this);
        buttons();
        prefs.registerOnSharedPreferenceChangeListener(onIdentity);
        contacts.registerOnSharedPreferenceChangeListener(reindex);rebuild();
        QrzJob.kick(ui);
    }
    void buttons(){
        Main m=ui;
        book=m.button("Logbook",m.card,m.white);log=m.button("Log caller",m.card,m.mint);
        recall=m.button("History",m.card,m.mint);
        recall.setOnClickListener(v->{
            Object call=v.getTag();
            if(call instanceof String)home((String)call);
        });
        log.setOnClickListener(v->draft(true));book.setOnClickListener(v->home());
    }
    void toast(String s){ui.runOnUiThread(()->{if(!ui.isDestroyed())Toast.makeText(ui,s,Toast.LENGTH_LONG).show();});}
    final Companion monitor=new Companion();
    boolean companion(){return prefs.getBoolean("companion",false);}
    void observe(int from,String station,boolean ending){
        if(ui.master==null||ui.echo.session())return;
        if(ending){
            if(monitor.active&&monitor.own)tx=System.currentTimeMillis();
            monitor.clear();return;
        }
        if(!monitor.begin(ui.station(),ui.master.id,station,from))return;
        if(monitor.own){
            sent(ui.master,System.currentTimeMillis());
            ui.message("Your radio heard • "+ui.station());
        }else{
            received(from,station);
            ui.message("Receiving  •  "+peer(from,station));
        }
    }
    boolean rec(){return !companion()&&prefs.getBoolean("record",false);}
    String defaultBand(){return prefs.getString("defaultBand",Bands.DEFAULT);}
    boolean auto(){return prefs.getBoolean("draft",true);}
    CallerName.Display shown=new CallerName.Display("","",false);
    void update(){
        boolean connected=ui.online&&ui.master!=null&&!ui.echo.session()&&!ui.switching;
        if(connected&&ui.master.nxdn!=null){
            loadNx();
            if(recentNx!=0&&target.equals(ui.master.target()))
                recent=nxCall(recentNx);
        }
        boolean current=connected&&!recent.isEmpty()&&ui.master.target().equals(target);
        Incoming.Call audio=connected&&ui.rx!=null?ui.rx.playing:null;
        if(audio!=null){
            String number=String.valueOf(audio.source);
            shown=new CallerName.Display(peer(audio.source,audio.station),audio.nxdn||LoginInput.id(number)?number:"",audio.station!=null);
        }else shown=new CallerName.Display(current?recent:"",current?recentNumber():"",current&&CallerName.byCall(target));
        boolean ok=current&&shown.matches(recent,recentNumber(),CallerName.byCall(target));
        log.setEnabled(ok);log.setText(ok?"Log "+recent+(QrzJob.enabled(ui,ui.station())?"  ·  QRZ  "+defaultBand():"")+(DigiPage.enabled(ui)?" · DigiQSL":""):"Log caller");log.setAlpha(ok?1f:.5f);
        StationHistory.Summary summary=ok?history.find(ui.station(),recent):null;
        recall.setVisibility(summary!=null?View.VISIBLE:View.GONE);
        recall.setEnabled(summary!=null&&!ui.held&&!ui.dial.active);
        if(summary!=null){
            recall.setTag(recent);
            recall.setText("History ("+summary.count+")");
            recall.setContentDescription("Saved history for "+recent+", "+summary.count+" contacts");
        }
        ui.records.setVisibility(ok&&!ui.diagnostic?View.VISIBLE:View.GONE);
        String first=connected?shownFirst():"";
        if(ui.compass!=null)ui.compass.name(shown.call,first);
        ui.callerLine.setVisibility(first.isEmpty()||ui.diagnostic||ui.dial.arrows?View.GONE:View.VISIBLE);
        ui.callerLine.setText(first.isEmpty()?"":first+"  ·  "+shown.call);
        ui.recording.setVisibility(rec()?View.VISIBLE:View.GONE);
        book.setEnabled(!ui.held&&!ui.dial.active);
    }
    void clear(){monitor.clear();recentNx=0;recentId=recent=target=txTarget="";heard=tx=0;nextReply=false;}
    private long nextNx;
    private boolean loadingNx;
    private void loadNx(){
        if(!nxDirectory()||loadingNx||Master.now()<nextNx||!NxdnDirectory.due())return;
        nextNx=Master.now()+300000;
        loadingNx=lookups.offer(()->{
            try{NxdnDirectory.refresh(()->nxDirectory()&&!indexer.isShutdown());}
            catch(IOException|RuntimeException ignored){}
            ui.runOnUiThread(this::nxLoaded);
        });
    }
    void nxLoaded(){
        loadingNx=false;
        if(ui.isDestroyed()||indexer.isShutdown()||!nxDirectory())return;
        rebuild();ui.drawHistory();
        if(ui.panel!=null&&ui.panel.screen==0&&ui.panel.tab==1)ui.panel.renderList();
        if(ui.master==null||ui.master.nxdn==null)return;
        Incoming.Call c=ui.rx.playing;
        int id=c!=null&&c.nxdn?c.source:recentNx;
        if(id!=0&&NxdnDirectory.current.find(id)!=null){
            String call=nxCall(id);
            if(c!=null&&c.nxdn&&!ui.rx.replaying)ui.compass.caller(call);
            String prefix=ui.rx.replaying?"Replay  •  ":"Receiving  •  ";
            if(ui.status.getText().toString().equals(prefix+id))ui.message(prefix+call);
        }
        ui.update();
    }
    String recentNumber(){return recentNx==0?recentId:String.valueOf(recentNx);}
    String nxCall(int id){
        NxdnDirectory.Station station=nxDirectory()?NxdnDirectory.current.find(id):null;
        return station==null?String.valueOf(id):station.call;
    }
    String shownFirst(){
        String saved=preferred.get(shown.call);
        if(!saved.isEmpty())return saved;
        if(ui.master!=null&&ui.master.nxdn!=null){
            NxdnDirectory.Station row=nxDirectory()?NxdnDirectory.current.find(Nxdn.radioId(shown.id)):null;
            return row!=null&&row.call.equals(shown.call)?row.first:"";
        }
        return shown.first(identities,directory(),namesFor(target));
    }
    String peer(int source,String station){
        if(ui.master!=null&&ui.master.nxdn!=null&&station==null)return nxCall(source);
        if(station!=null)return station.trim().toUpperCase(Locale.US);
        return display(String.valueOf(source),"",ui.groups.names);
    }
    String display(JSONObject o,Map<Integer,String> names){
        return display(o.optString("peer"),o.optString("target"),names);
    }
    String display(String s,String channel,Map<Integer,String> names){
        if(Destination.nxdn(channel))return nxDirectory()?NxdnDirectory.current.display(s):s;
        if(!LoginInput.id(s))return s;
        return DmrIdentity.display(s,channel,names,prefs.getString("dmr."+s,""));
    }
    boolean directory(){return prefs.getBoolean("liveDirectory",true);}
    final Map<String,CallerName> identities=new LinkedHashMap<String,CallerName>(128,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<String,CallerName> e){return size()>256;}
    };
    boolean nxDirectory(){return prefs.getBoolean("nxdnNames",true);}
    boolean namesFor(String destination){
        return directory()&&(Destination.ysf(destination)||Destination.star(destination)||Destination.m17(destination));
    }
    String heardCall(Heard.Entry row){
        return Destination.nxdn(row.target)&&nxDirectory()?NxdnDirectory.current.display(row.call):row.call;
    }
    String heardLabel(Heard.Entry row){
        String call=heardCall(row);
        if(!preferred.get(call).isEmpty())return preferred.label(call);
        if(Destination.nxdn(row.target)){
            NxdnDirectory.Station s=nxDirectory()?NxdnDirectory.current.find(Nxdn.radioId(row.call)):null;
            return s==null?row.call:s.first.isEmpty()?s.call:s.call+"  ·  "+s.first;
        }
        return CallerName.heard(row,identities,directory(),namesFor(row.target));
    }
    void refreshName(){
        if(recent.isEmpty()||!directory())return;
        boolean star=CallerName.byCall(target);
        String key=star?recent:recentId;
        if(star?(!namesFor(target)||!Contact.valid(key)):!LoginInput.id(key))return;
        if(!identities.containsKey(key))resolve(key,true);
    }
    final LookupQueue lookups=new LookupQueue(),gridLookups=new LookupQueue();
    final Map<String,Long> retry=new LinkedHashMap<String,Long>(){
        protected boolean removeEldestEntry(Map.Entry<String,Long> entry){return size()>256;}
    };
    final Set<String> pending=new HashSet<>();
    void resolve(String number){resolve(number,false);}
    private void resolve(String number,boolean displayOnly){
        boolean star=!LoginInput.id(number);
        final String origin=target;
        if(!directory()||lookups.paused(SystemClock.elapsedRealtime())||(star&&(!displayOnly||!namesFor(origin)||!Contact.valid(number)))||pending.contains(number)
            ||retry.getOrDefault(number,0L)>SystemClock.elapsedRealtime())return;
        pending.add(number);
        if(!lookups.offer(()->{
            CallerName result=null;
            boolean attempted=false;
            try{
                if(!lookups.paused(SystemClock.elapsedRealtime())&&(star?namesFor(origin):directory())){
                    result=fetch(number,ui);
                    attempted=true;
                }
            }catch(Exception unavailable){lookups.unavailable(SystemClock.elapsedRealtime());}
            final CallerName match=result;
            final boolean completed=attempted;
            ui.runOnUiThread(()->{
                pending.remove(number);
                if(!completed||ui.isDestroyed()||!directory()||star&&!namesFor(origin))return;
                if(match==null||match.call().isEmpty()){
                    retry.put(number,SystemClock.elapsedRealtime()+300000L);
                    return;
                }
                retry.remove(number);
                identities.put(number,match);
                if(!match.city.isEmpty()){
                    ui.compass.city(match.call(),match.city);
                    if(ui.rx.playing!=null&&!ui.rx.replaying&&match.call().equals(peer(ui.rx.playing.source,ui.rx.playing.station)))
                        ui.compass.caller(match.call());
                }
                if(displayOnly){ui.drawHistory();ui.update();return;}
                String cached=prefs.getString("dmr."+number,"");
                if(!Contact.valid(cached))prefs.edit().putString("dmr."+number,match.call()).apply();
                String resolved=display(number,"",ui.groups.names);
                applyDirectoryMatch(number,resolved);
                identify(number,resolved);
                ui.update();
            });
        }))pending.remove(number);
    }
    // Parse old contacts away from the radio UI. Never write back an entry
    // edited, deleted or synced while this snapshot was being examined.
    void applyDirectoryMatch(String number,String name){
        if(indexer.isShutdown())return;
        indexer.execute(()->{
            Map<String,?> snapshot=contacts.getAll();
            List<JSONObject> matches=new ArrayList<>();
            for(Map.Entry<String,?> e:snapshot.entrySet()){
                if(Thread.currentThread().isInterrupted())return;
                if(!(e.getValue() instanceof String)||!e.getValue().toString().contains(number))continue;
                try{
                    JSONObject o=new JSONObject(e.getValue().toString());
                    if(e.getKey().equals(o.optString("id"))&&DmrIdentity.mayResolve(number,o.optString("target"),
                        o.optString("peer"),o.optString("dmrId")))matches.add(o);
                }catch(Exception ignored){}
            }
            ui.runOnUiThread(()->{
                if(ui.isDestroyed()||indexer.isShutdown()||!directory()||!name.equals(display(number,"",ui.groups.names)))return;
                for(JSONObject o:matches){
                    String id=o.optString("id");
                    synchronized(WrlSync.sending){
                        if(!snapshot.get(id).equals(contacts.getString(id,null))||WrlSync.sending.contains(id))continue;
                        try{put(contacts,o.put("dmrId",number).put("peer",name));}catch(Exception ignored){}
                    }
                }
            });
        });
    }
    void identify(String number,String name){
        if(!LoginInput.id(number)||!Contact.valid(name))return;
        ui.history.resolve(number,name);ui.drawHistory();
        if(number.equals(recentId)&&number.equals(recent)){
            recent=name;update();
            if(ui.rx.playing!=null&&ui.rx.playing.station==null&&ui.rx.playing.source==Integer.parseInt(number))ui.compass.caller(name);
            if(companion()&&ui.status.getText().toString().equals("Receiving  •  "+number))ui.message("Receiving  •  "+name);
        }
        Incoming.Call c=ui.rx.playing;
        if(c!=null&&c.station==null&&number.equals(String.valueOf(c.source))){
            String prefix=ui.rx.replaying?"Replay  •  ":"Receiving  •  ";
            if(ui.status.getText().toString().equals(prefix+number))ui.message(prefix+name);
        }
    }
    static String lookup(String number)throws Exception{
        return LoginInput.id(number)?fetch(number).call():"";
    }
    static CallerName fetch(String number)throws Exception{return fetch(number,null);}
    static CallerName fetch(String number,android.content.Context context)throws Exception{
        CallerName match=new CallerName(number);
        if(match.byCall&&!Contact.valid(number))return match;
        String query=match.byCall?"callsign="+java.net.URLEncoder.encode(number,"UTF-8"):"id="+number;
        javax.net.ssl.HttpsURLConnection c=(javax.net.ssl.HttpsURLConnection)new java.net.URL("https://radioid.net/api/users?"+query).openConnection();
        try{
            c.setInstanceFollowRedirects(false);c.setConnectTimeout(9000);c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent","Relay-Android");
            int status=c.getResponseCode();
            if(status==404)return match;
            if(status!=200)throw new IOException("RadioID unavailable");
            try(InputStream in=c.getInputStream();ByteArrayOutputStream buf=new ByteArrayOutputStream()){
                byte[] data=new byte[4096];int n;
                while((n=in.read(data))>0){if(buf.size()+n>65536)return match;buf.write(data,0,n);}
                JSONObject response=new JSONObject(buf.toString("UTF-8"));
                CallerName result=parseIdentity(number,response);
                JSONArray rows=response.getJSONArray("results");
                if(context!=null&&!result.call().isEmpty()&&rows.length()==1)
                    result.city=CityMap.city(context,rows.optJSONObject(0),"city");
                return result;
            }
        }finally{c.disconnect();}
    }
    static CallerName parseIdentity(String number,JSONObject response)throws Exception{
        CallerName match=new CallerName(number);
        JSONArray rows=response.getJSONArray("results");
        if(response.optInt("pages",1)>1||response.optInt("count",rows.length())>rows.length())return match;
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.optJSONObject(i);
            if(row==null)continue;
            String id=row.optString("id","");
            if(id.isEmpty())id=row.optString("radio_id","");
            match.add(id,row.optString("callsign",""),row.optString("fname",""));
        }
        return match;
    }
    void received(int source,String station){
        ui.compass.session.begin(prefs.getBoolean("callerEvery",false));
        received(source,station,System.currentTimeMillis());
    }
    void received(int source,String station,long began){
        if(ui.master==null||ui.echo.session()||station==null&&source==ui.master.id){ui.compass.dismissBearing();return;}
        String caller=peer(source,station);
        if(caller.isEmpty()||caller.equals(ui.station())){ui.compass.dismissBearing();return;}
        ui.compass.caller(caller);recent=caller;target=ui.master.target();heard=began;
        recentId=station==null&&LoginInput.id(String.valueOf(source))?String.valueOf(source):"";
        recentNx=ui.master.nxdn==null?0:source;
        ui.history.add(recentNx==0?caller:String.valueOf(source),target,heard,recentId);ui.drawHistory();ui.update();
        if(station==null&&LoginInput.id(caller))resolve(caller);else refreshName();
        if(auto()&&nextReply&&Contact.match(ui.station(),caller,target,txTarget,heard-tx)){
            nextReply=false;draft(false);
        }
    }
    void sent(Master m,long start){
        if(m.parrot||ui.master!=m)return;
        tx=System.currentTimeMillis();txTarget=m.target();nextReply=true;
        if(auto()&&Contact.match(ui.station(),recent,target,txTarget,start-heard))draft(false);
    }
    void storeLog(JSONObject o,boolean manual)throws Exception{
        String station=ui.station(),grant=QrzJob.session(ui,station);
        String band=o.optString("band"),peer=o.optString("peer");
        boolean send=band.equals(defaultBand())&&QrzDelivery.eligible(manual,o.optBoolean("saved"),o.optBoolean("sent"),
            grant,station,o.optString("mine"),peer,band);
        if(send)o.put("qrzQueue",grant);
        boolean digi=manual&&!o.optBoolean("saved")&&DigiPage.enabled(ui);
        if(manual)o.put("saved",true);
        put(contacts,o);
        if(digi)DigiPage.upload(ui,o,DigiPage.prefs(ui).getBoolean("card."+station,false),"",true);
        if(o.optBoolean("saved")&&station.equals(o.optString("mine")))ui.compass.saveCity(peer);
        if(send)QrzJob.kick(ui);
        if(manual)toast("Logged "+peer+" • "+Bands.label(band)+(send?" • QRZ queued":grant.isEmpty()?"":" • Check details before sending to QRZ"));
    }
    static String receivedIds(JSONObject row){
        String channel=row.optString("target");
        String first=DmrIdentity.id(channel,row.optString("peer"),row.optString("dmrId"));
        return DmrIdentity.ids(channel,first,row.optString("dmrIds"));
    }
    private boolean includeId(JSONObject row)throws Exception{
        if(recentId.isEmpty())return false;
        String original=receivedIds(row);
        String ids=DmrIdentity.ids(row.optString("target"),original.isEmpty()?recentId:"",original,recentId);
        if(ids.equals(original))return false;
        if(original.isEmpty())row.put("dmrId",recentId);
        else row.put("dmrIds",ids);
        return true;
    }
    private void repeat(JSONObject row,boolean manual)throws Exception{
        String id=row.optString("id");
        boolean logged=row.optBoolean("saved")||row.optBoolean("sent");
        if(!processing.add(id)){
            if(manual)toast("Contact busy • check Logbook");return;
        }
        try{
            if(!row.toString().equals(contacts.getString(id,null))){
                if(manual)toast("Contact changed • check Logbook");return;
            }
            boolean added=includeId(row);
            if(manual&&!logged){
                if(LoginInput.id(row.optString("peer"))&&Contact.valid(recent))row.put("peer",recent);
                storeLog(row,true);
            }else{
                // Local metadata only. Do not queue or reapprove an upload.
                if(added)contacts.edit().putString(id,row.toString()).apply();
                if(manual)toast("Already logged • "+recent+(added?" • ID added":""));
            }
        }finally{processing.remove(id);}
    }
    private boolean matchesExchange(JSONObject row){
        return Contact.duplicate(ui.station(),recent,target,companion(),heard,row.optString("mine"),
            display(row,ui.groups.names),row.optString("target"),row.optBoolean("radio"),row.optLong("time"));
    }
    JSONObject previous(){
        if(exchanges!=null&&indexedRevision==revision){
            String id=exchanges.repeat(ui.station(),recent,target,companion(),heard);
            if(id.isEmpty())return null;
            try{
                JSONObject row=new JSONObject(contacts.getString(id,""));
                if(id.equals(row.optString("id"))&&matchesExchange(row))return row;
            }catch(Exception ignored){}
        }
        // First launch or a write during indexing. Preserve the same preference
        // for saved contacts without sorting or retaining unrelated rows.
        JSONObject saved=null,draft=null;
        for(Object raw:contacts.getAll().values())try{
            JSONObject row=new JSONObject(raw.toString());
            if(!matchesExchange(row))continue;
            if(row.optBoolean("saved")||row.optBoolean("sent")){
                if(saved==null||row.optLong("time")>saved.optLong("time"))saved=row;
            }else if(draft==null||row.optLong("time")>draft.optLong("time"))draft=row;
        }catch(Exception ignored){}
        return saved!=null?saved:draft;
    }
    void draft(boolean manual){
        if(recent.isEmpty())return;
        try{
            JSONObject existing=previous();
            if(existing!=null){repeat(existing,manual);return;}
            JSONObject o=new JSONObject().put("id",UUID.randomUUID().toString()).put("time",heard)
                .put("radio",companion()).put("peer",recent).put("mine",ui.station()).put("target",target).put("band",defaultBand()).put("saved",false);
            if(recentNx!=0)o.put("nxdnId",String.valueOf(recentNx));
            if(!recentId.isEmpty())o.put("dmrId",recentId);
            storeLog(o,manual);if(!recentId.isEmpty())resolve(recent);
        }catch(Exception e){toast("Could not save contact");}
    }
    void put(SharedPreferences db,JSONObject o){
        String id=o.optString("id");
        JSONObject prior=null;
        if(db==contacts&&o.optBoolean("saved")&&WrlSync.enabled(ui))try{
            prior=new JSONObject(db.getString(id,"{}"));
        }catch(Exception ignored){}
        db.edit().putString(id,o.toString()).apply();
        if(prior!=null)WrlSync.saved(ui,prior,o);
    }
    List<JSONObject> list(SharedPreferences db){
        List<JSONObject> all=new ArrayList<>();
        for(Object s:db.getAll().values())try{all.add(new JSONObject(s.toString()));}catch(Exception ignored){}
        all.sort((a,b)->Long.compare(b.optLong("time"),a.optLong("time")));return all;
    }
    VoiceClip create(String station,String dest,String dir,int hz){
        if(!rec())return null;
        if(folder.getUsableSpace()<RecordingIndex.RESERVE){prefs.edit().putBoolean("record",false).apply();toast("Recording stopped • low storage");return null;}
        return new VoiceClip(folder,station,dest,dir,hz,"TX".equals(dir)?station:ui.station());
    }
    void finish(VoiceClip c){writer.accept(c);}

    /** Ongoing recordings survive recreation without owning the old Activity. */
    static final class ClipWriter implements java.util.function.Consumer<VoiceClip>{
        final SharedPreferences prefs,clips;
        final Whisper whisper;
        final File folder;
        final java.lang.ref.WeakReference<Journal> view;
        final Handler handler=new Handler(Looper.getMainLooper());
        ClipWriter(Journal j){
            prefs=j.prefs;clips=j.clips;whisper=j.whisper;folder=j.folder;
            view=new java.lang.ref.WeakReference<>(j);
        }
        private void toast(String message){
            Journal j=view.get();if(j!=null)j.toast(message);
        }
        VoiceClip transmission(Master client){
            if(!prefs.getBoolean("record",false)||prefs.getBoolean("companion",false))return null;
            if(folder.getUsableSpace()<RecordingIndex.RESERVE){
                prefs.edit().putBoolean("record",false).apply();toast("Recording stopped • low storage");return null;
            }
            return new VoiceClip(folder,client.call,client.target(),"TX",16000,client.call);
        }
        public void accept(VoiceClip c){
            if(c==null)return;
            if(!c.finish()){if(c.failed)toast("Recording failed");return;}
            try{
                JSONObject o=new JSONObject().put("id",c.file.getName()).put("time",c.time).put("peer",c.station)
                    .put("mine",c.operator).put("target",c.target).put("dir",c.side).put("rate",c.rate).put("sec",c.bytes/(2*c.rate));
                if(!c.dmrId.isEmpty())o.put("dmrId",c.dmrId);
                String id=c.file.getName();
                clips.edit().putString(id,o.toString()).apply();
                if((Whisper.checking||whisper.ready())&&prefs.getBoolean("transcribe",false)&&
                    RecordingIndex.size(folder,id,c.rate)>0&&processing.add(id))queue(o,id,false);
            }catch(Exception e){toast("Clip could not be indexed");}
        }
        void queue(JSONObject o,String id,boolean show){
            Whisper.jobs.execute(()->{
                try{
                    if(!clips.contains(id))return;
                    if(!whisper.verifyForLoad()){
                        if(show)toast(Whisper.INVALID);
                        return;
                    }
                    String text=new String(words(whisper.model.getPath(),new File(folder,id).getPath(),o.optInt("rate")),StandardCharsets.UTF_8).trim();
                    if(text.isEmpty()){if(show)toast("No speech recognized");return;}
                    handler.post(()->{
                        if(!clips.contains(id))return;
                        try{
                            JSONObject current=new JSONObject(clips.getString(id,""));
                            if(!id.equals(current.optString("id"))||!current.optString("correction").isEmpty())return;
                            clips.edit().putString(id,current.put("words",text).toString()).apply();
                            if(show)toast("Transcript saved");
                        }catch(Exception e){if(show)toast("Could not save transcript");}
                    });
                }catch(Exception e){toast("Transcription failed");}
                finally{handler.post(()->{
                    processing.remove(id);
                    Journal j=view.get();
                    if(j!=null&&j.library!=null)j.library.adapter.notifyDataSetChanged();
                });}
            });
        }
    }
    void transcribe(JSONObject o,boolean show){
        String id=o.optString("id");
        if(!RecordingTools.available(this,o)){if(show)toast("Audio unavailable");return;}
        if(!o.optString("correction").isEmpty()){if(show)toast("Restore the original before transcribing again");return;}
        if(!whisper.ready()){options();return;}
        if(!processing.add(id)){toast("Transcription in progress");return;}
        if(show)toast("Transcribing locally…");
        writer.queue(o,id,show);
    }
    Library library;
    void home(){home("");}
    void home(String peer){
        if(ui.held||ui.dial.active||ui.switching||library!=null)return;
        library=new Library(this,peer);library.show();
    }
    SettingsPage page;
    void openPage(int which){
        if(page!=null){page.render();return;}
        page=new SettingsPage(ui,which);page.show();
    }
    void options(){openPage(SettingsPage.LOG);}
    static final int EXPORT=469;
    byte[] pendingFile;
    void exports(){new ExportPage(this).open();}
    void saveExport(int type,byte[] data){
        boolean csv=type==LogExport.CSV;
        String name="Relay-"+(type==LogExport.LOTW?"TQSL-":"")+Contact.utc(System.currentTimeMillis(),"yyyyMMdd-HHmmss")+(csv?".csv":".adi");
        Intent save=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(csv?"text/csv":"application/octet-stream").putExtra(Intent.EXTRA_TITLE,name);
        pendingFile=data;
        try{ui.startActivityForResult(save,EXPORT);}catch(Exception e){pendingFile=null;toast("No Android file picker available");}
    }
    void writeFile(android.net.Uri uri){
        byte[] data=pendingFile;pendingFile=null;
        if(uri==null)return;
        if(data==null){toast("Export expired. Please export again.");return;}
        network.execute(()->{
            try{
                try(OutputStream out=ui.getContentResolver().openOutputStream(uri,"wt")){out.write(data);}
                toast("Logbook file saved");
            }catch(Exception e){toast("Could not save the file. Choose a different location.");}
        });
    }
    String title(JSONObject o){
        return o.optString("dir","")+" "+o.optString("peer")+"  ·  "+o.optString("target")+"\n"+Contact.utc(o.optLong("time"),"MMM d, yyyy  HH:mm:ss")+" UTC";
    }
    String playingId="";
    PlaybackClock clock;
    int playbackGeneration;
    void stopPlayback(){
        if(playingId.isEmpty())return;
        playingId="";clock=null;
        if(playbackGeneration==ui.generation){
            ui.generation++;ui.busy=false;ui.message(ui.currentName());ui.rx.resume();
        }
        if(library!=null)library.playback("");
    }
    void play(JSONObject o){
        if(ui.calls.blocked()){toast(ui.calls.reason());return;}
        String id=o.optString("id");
        int rate=o.optInt("rate");
        long bytes=RecordingIndex.size(folder,id,rate);
        if(bytes==0){toast("Audio unavailable");return;}
        PlaybackClock cursor=new PlaybackClock(bytes,rate);
        if(!playingId.isEmpty())stopPlayback();
        PlaybackAccess access=PlaybackAccess.check(ui.audioStopped,ui.busy||ui.held,
            ui.switching||ui.dial.active||ui.joining!=null,ui.ready,ui.phone,ui.master==null&&!ui.online);
        if(access!=PlaybackAccess.PLAY){toast(access.message);return;}
        boolean deviceOutput=ui.builtIn();
        int g=++ui.generation;ui.busy=true;ui.message("Playing recording");
        playbackGeneration=g;playingId=id;clock=cursor;
        if(library!=null)library.playback(o.optString("dir")+"   "+library.peer(o));
        ui.worker.execute(()->{
            try(Audio a=new Audio(ui,()->ui.generation==g);DataInputStream in=new DataInputStream(new FileInputStream(new File(folder,id)))){
                if(ui.generation!=g)return;
                if(deviceOutput!=a.phone)throw new IOException("Output changed");
                if(in.available()!=bytes)throw new IOException("Recording changed");
                byte[] b=new byte[(int)bytes];in.readFully(b);short[] pcm=new short[b.length/2];
                ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);
                a.openRecordingOutput();
                a.interrupt=()->{
                    if(ui.generation!=g)return true;
                    cursor.update(a.track.getPlaybackHeadPosition());
                    return false;
                };
                a.play(Speaker.voice(pcm,a.builtInSpeaker(),ui.boost),rate,a.speaker);
            }catch(Exception e){if(ui.generation==g)toast("Unable to play recording");}
            finally{ui.runOnUiThread(()->{if(g==playbackGeneration&&!ui.isDestroyed())stopPlayback();});}
        });
    }
    void submit(JSONObject o,String adif,String typed){
        String station=o.optString("mine"),id=o.optString("id");
        if(o.optBoolean("sent")||o.optBoolean("qrzFound")||QrzJob.queued(ui,o)||!processing.add(id))return;
        String reviewed=o.toString();
        if(!QrzDelivery.unchanged(reviewed,contacts.getString(id,null))){
            processing.remove(id);toast(QrzDelivery.CHANGED);return;
        }
        if(library!=null)library.render();
        toast("Sending one contact to QRZ…");
        network.execute(()->{
            String result;
            try{
                String loaded;
                try{loaded=typed.isEmpty()?QrzKey.read(ui,station):typed;}catch(Exception e){loaded="";}
                final String token=loaded;
                if(token.isEmpty())result="Save the key again in Settings → QRZ Logbook.";
                else{
                    QrzRecord entry=new QrzRecord(contacts,id,reviewed);
                    result=QrzDelivery.deliver(true,new QrzDelivery.Attempt(){
                        public boolean claim()throws Exception{return entry.claim();}
                        public String post()throws Exception{
                            return entry.current()?Qrz.send(token,adif):QrzDelivery.CHANGED;
                        }
                    });
                    if(result==null)result=QrzDelivery.CHANGED;
                    else if(entry.claimed&&!entry.finish(result))result=QrzDelivery.UNSAVED;
                }
            }catch(Exception e){result=QrzDelivery.UNKNOWN;}
            String outcome=result;
            ui.runOnUiThread(()->uploadResult(o,outcome));
        });
    }
    void uploadResult(JSONObject o,String result){
        processing.remove(o.optString("id"));
        boolean ok="OK".equals(result);
        if(ui.isDestroyed()||ui.isFinishing())return;
        if(library!=null){
            library.render();
            new ContactPage(library,o).result(ok,result);
        }else toast(ok?"Uploaded to QRZ":result);
    }
}
