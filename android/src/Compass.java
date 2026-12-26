package local.relay.voice;
import android.graphics.*;
import android.view.*;
import android.widget.*;
import java.util.*;

final class Compass extends LinearLayout {
    final Main m;
    final TextView title,detail,source;
    final ImageView needle;
    final CompassSession session;
    View normal;
    int height(){return m.dp(m.getResources().getConfiguration().fontScale>1.2f?88:74);}
    void reserve(){
        if(normal==null)return;
        boolean enabled=m.journal.prefs.getBoolean("bearing",false);
        int minimum=m.compactRadio&&m.diagnostic?m.dp(38):enabled?height():m.dp(61);
        if(normal.getMinimumHeight()!=minimum)normal.setMinimumHeight(minimum);
        if(!enabled&&getVisibility()==VISIBLE)dismissBearing();
    }
    private String grid="";
    private boolean directoryEstimate,cityDisplay;
    private final java.util.Map<String,String> cities=new java.util.HashMap<>();
    void city(String call,String hint){
        if(hint.startsWith("~")&&Bearing.valid(hint.substring(1)))cities.put(call,hint);
    }
    void saveCity(String call){
        String hint=cities.get(call);
        if(hint!=null&&Contact.valid(m.station()))m.getSharedPreferences("globe."+m.station(),0).edit().putString("city."+call,hint).apply();
    }
    void name(String call,String first){
        if(getVisibility()!=VISIBLE||grid.isEmpty())return;
        String heading=session.heading(cityDisplay?"City estimate":grid,call,first);
        if(!heading.contentEquals(title.getText()))title.setText(heading);
    }
    final Runnable hide=this::dismissBearing;
    void dismissBearing(){session.dismiss();clearDisplay();}
    private int imageTicket;
    private void clearDisplay(){
        imageTicket++;
        grid="";cityDisplay=false;directoryEstimate=false;detail.setContentDescription(null);removeCallbacks(hide);setVisibility(GONE);source.setVisibility(GONE);title.setText("");detail.setText("");needle.setImageDrawable(null);
        if(normal!=null)normal.setVisibility(VISIBLE);
    }
    Compass(Main m){this(m,new CompassSession());}
    Compass(Main m,CompassSession session){
        super(m);this.session=session;this.m=m;setGravity(Gravity.CENTER_VERTICAL);setBackground(m.shape(m.card,14));
        setPadding(m.dp(4),m.dp(6),m.dp(4),m.dp(6));needle=new ImageView(m);needle.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout icon=m.box(false);addView(icon,m.dp(58),height()-m.dp(12));
        icon.addView(needle,new LayoutParams(-1,0,1));
        source=m.label("D-PRS",12,m.muted);source.setIncludeFontPadding(false);source.setMaxLines(1);
        m.fit(source,10,13);source.setVisibility(GONE);icon.addView(source,-1,m.dp(18));
        LinearLayout labels=m.box(false);labels.setPadding(m.dp(8),0,m.dp(6),0);
        title=m.label("",17,m.white);detail=m.label("",15,m.mint);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        for(TextView t:new TextView[]{title,detail}){
            t.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            t.setIncludeFontPadding(false);t.setMaxLines(1);t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            m.fit(t,10,17);labels.addView(t,-1,(height()-m.dp(12))/2);
        }
        addView(labels,new LayoutParams(0,-2,1));
    }
    void showPath(String call,String origin,String to,boolean miles){
        int ticket=++imageTicket;
        if(m.journal.prefs.getBoolean("callerGlobe",false)){
            title.setText(call+" · "+to);
            detail.setText(Bearing.valid(origin)?Bearing.summary(origin,to,miles).replace("   ·   "," · ").replace("≈ ","≈"):"Approximate station location");
            needle.setImageDrawable(null);
            var assets=m.getAssets();
            CallerGlobe.render(assets,to,bitmap->{
                if(imageTicket==ticket)needle.setImageBitmap(bitmap);
            });
            return;
        }
        double[] path=Bearing.path(origin,to);
        double angle=path[0];
        title.setText(call+" · "+to);
        detail.setText(Bearing.summary(origin,to,miles).replace("   ·   "," · ").replace("≈ ","≈"));
        Bitmap bitmap=Bitmap.createBitmap(200,200,Bitmap.Config.ARGB_8888);
        Canvas c=new Canvas(bitmap);Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xff385265);p.setStrokeWidth(5);p.setStyle(Paint.Style.STROKE);c.drawCircle(100,100,88,p);
        for(int k=0;k<24;k++){p.setColor(k==0?m.mint:m.muted);c.drawLine(100,12,100,k%6==0?30:20,p);c.rotate(15,100,100);}
        p.setStyle(Paint.Style.FILL);p.setColor(m.mint);
        if(Double.isNaN(angle))c.drawCircle(100,100,12,p);
        else{
            c.rotate((float)angle,100,100);Path arrow=new Path();arrow.moveTo(100,36);arrow.lineTo(139,145);
            arrow.lineTo(100,120);arrow.lineTo(61,145);arrow.close();c.drawPath(arrow,p);
        }
        needle.setImageBitmap(bitmap);
    }
    private volatile int revision;
    void reset(){revision++;cities.clear();session.reset();clearDisplay();}
    static String lookup(String station,android.content.Context context)throws Exception{
        javax.net.ssl.HttpsURLConnection c=(javax.net.ssl.HttpsURLConnection)
            new java.net.URL(CompassSession.endpoint(station)).openConnection();
        try{
            c.setUseCaches(false);c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(4000);c.setReadTimeout(6000);
            int status=c.getResponseCode();
            if(status==404)return "";
            if(status!=200)throw new java.io.IOException("HamDB unavailable");
            try(java.io.InputStream in=c.getInputStream();java.io.ByteArrayOutputStream raw=new java.io.ByteArrayOutputStream()){
                byte[] chunk=new byte[1024];
                for(int n;(n=in.read(chunk))!=-1;){
                    if(raw.size()+n>16384)return "";
                    raw.write(chunk,0,n);
                }
                org.json.JSONObject result=new org.json.JSONObject(raw.toString("UTF-8")).getJSONObject("hamdb");
                if(!"OK".equals(result.getJSONObject("messages").optString("status")))return "";
                org.json.JSONObject record=result.getJSONObject("callsign");
                String locator=record.optString("grid").toUpperCase(Locale.ROOT);
                if(!station.equalsIgnoreCase(record.optString("call")))return "";
                return Bearing.valid(locator)?locator:CityMap.city(context,record,"addr2");
            }
        }finally{c.disconnect();}
    }
    private void requestGrid(String station){
        var prefs=m.journal.prefs;
        if(m.journal.gridLookups.paused(android.os.SystemClock.elapsedRealtime())||!prefs.getBoolean("hamdb",false)||!session.request(station,java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()),cityDisplay))return;
        int ticket=revision;
        if(!m.journal.gridLookups.offer(()->{
            if(ticket!=revision||!prefs.getBoolean("bearing",false)||!prefs.getBoolean("hamdb",false))return;
            try{
                if(m.journal.gridLookups.paused(android.os.SystemClock.elapsedRealtime())){
                    m.runOnUiThread(()->{if(ticket==revision)session.retry(station);});
                    return;
                }
                String result=lookup(station,m);
                if(!result.isEmpty())m.runOnUiThread(()->{
                    if(ticket!=revision||m.compass!=this||!prefs.getBoolean("hamdb",false)||prefs.contains("grid."+station))return;
                    if(result.startsWith("~"))city(station,result);
                    else session.remember(station,result);
                    caller(station,result,true);
                    if(!session.showing(station))session.failed(station,java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
                });
            }catch(Exception unavailable){
                m.journal.gridLookups.unavailable(android.os.SystemClock.elapsedRealtime());
                m.runOnUiThread(()->{if(ticket==revision&&m.compass==this)session.retry(station);});
            }
        }))session.retry(station);
    }
    void caller(String call){caller(call,"");}
    void caller(String call,String transmitted){caller(call,transmitted,false);}
    private void caller(String call,String transmitted,boolean directory){
        var prefs=m.journal.prefs;
        boolean report=!transmitted.isEmpty();
        if(report&&!directory&&!prefs.getBoolean("dprs",false))return;
        String station=call!=null&&Contact.valid(call)?call:"";
        String origin=m.localInfo.origin(),to=prefs.getString("grid."+station,transmitted);
        boolean located=Bearing.valid(origin)||prefs.getBoolean("callerGlobe",false);
        if(!report&&to.isEmpty()&&prefs.getBoolean("hamdb",false)){
            to=session.estimate(station);
            directory=!to.isEmpty();
        }
        if(!report&&to.isEmpty()&&prefs.getBoolean("callerGlobe",false)){
            var cache=m.getSharedPreferences("globe."+m.station(),0);
            to=cache.getString("at."+station,"");
            if(to.isEmpty())to=cities.getOrDefault(station,cache.getString("city."+station,""));
            directory=!to.isEmpty();
        }
        boolean isCity=to.startsWith("~");
        if(isCity){
            if(!prefs.getBoolean("callerGlobe",false))return;
            to=to.substring(1);
        }
        CompassSession.Action action=session.receive(station,report,m.visible&&m.hasWindowFocus()&&!m.controls.menu()&&prefs.getBoolean("bearing",false),
            located&&Bearing.valid(to));
        if(action==CompassSession.Action.KEEP){
            // Upgrade an estimate only while this same caller is still displayed.
            if(report&&!isCity&&(!directory||cityDisplay)&&directoryEstimate&&getVisibility()==VISIBLE
                &&session.showing(station)&&located&&Bearing.valid(to)){
                grid=to;cityDisplay=false;directoryEstimate=directory;detail.setContentDescription(null);source.setVisibility(directory?GONE:VISIBLE);showPath(station,origin,to,prefs.getBoolean("miles",true));
                Journal j=m.journal;
                name(j.shown.call,j.shownFirst());
            }
            return;
        }
        clearDisplay();
        if(action==CompassSession.Action.HIDE){
            if(!report&&located&&to.isEmpty())requestGrid(station);
            return;
        }
        showPath(station,origin,to,prefs.getBoolean("miles",true));
        if(isCity){
            cityDisplay=true;title.setText(station+" · City estimate");
            if(!report)requestGrid(station);
        }
        if((report||directory)&&!prefs.contains("grid."+station)){
            directoryEstimate=directory;
            if(directory)detail.setContentDescription(detail.getText()+(isCity?", approximate city center":", approximate location from HamDB"));
            else source.setVisibility(VISIBLE);
        }
        reserve();if(normal!=null)normal.setVisibility(INVISIBLE);
        setVisibility(VISIBLE);
        grid=to;
        // D-PRS can arrive after the directory response.
        if(report||isCity){
            Journal j=m.journal;
            name(j.shown.call,j.shownFirst());
        }
        postDelayed(hide,1000L*prefs.getInt("secondsCompass",4));
    }
    static void settings(SettingsPage page){
        Main m=page.m;var prefs=page.j.prefs;
        String home=m.localInfo.origin(),manual=prefs.getString("homeGrid","");boolean miles=prefs.getBoolean("miles",true);
        page.section("Caller location");
        boolean globe=prefs.getBoolean("callerGlobe",false);
        boolean every=prefs.getBoolean("callerEvery",false);
        page.item("Show caller location","Use the caller’s grid when available",prefs.getBoolean("bearing",false),()->{page.toggle("bearing",!prefs.getBoolean("bearing",false));m.compass.reserve();});
        page.choice("Compass","Bearing from true north",!globe,()->page.toggle("callerGlobe",false));
        page.choice("Globe","Show a grid or an approximate city center",globe,()->page.toggle("callerGlobe",true));
        page.item("Every transmission",every?"Show each time a station speaks.":"Show once per station on each connection.",every,()->page.toggle("callerEvery",!every));
        page.section("Location and distance");
        if(prefs.getBoolean("bearing",false)&&!home.isEmpty()&&!prefs.getBoolean("hamdb",false))
            page.note(globe?"The globe can also use city estimates from caller lookups.":"Only saved station grids"+(prefs.getBoolean("dprs",false)?" and D-STAR position reports":"")+" can show a location. Enable HamDB lookup for other callers.");
        m.localInfo.gridSettings(page);
        page.row(m.localInfo.autoGrid()?"Manual fallback grid":"My grid",manual.isEmpty()?"Enter a Maidenhead locator":manual,()->edit(page,null));
        page.item("HamDB lookup","Send heard call signs to HamDB for missing grids. Directory locations are approximate.",prefs.getBoolean("hamdb",false),()->{
            m.compass.reset();page.toggle("hamdb",!prefs.getBoolean("hamdb",false));
        });
        page.item("D-STAR positions","Use a caller’s GPS-A report for this call only. Saved grids take priority.",prefs.getBoolean("dprs",false),()->{
            if(m.compass.source.getVisibility()==VISIBLE)m.compass.dismissBearing();
            page.toggle("dprs",!prefs.getBoolean("dprs",false));
        });
        int duration=prefs.getInt("secondsCompass",4);
        page.row("Display time",duration+" seconds",()->page.open(SettingsPage.COMPASS_TIME));
        page.row("Distance",miles?"Miles":"Kilometers",()->page.toggle("miles",!miles));
        GridDirectory directory=new GridDirectory(prefs.getAll());
        List<String> stations=Bearing.valid(home)?directory.find(""):Collections.emptyList();
        boolean saved=!stations.isEmpty();
        if(!stations.contains(page.previewStation))page.previewStation=saved?stations.get(0):"";
        String from=saved?home:"FN31",sample=saved?page.previewStation:"G0ABC";
        String previewGrid=saved?prefs.getString("grid."+sample,""):"IO91";
        page.section((saved?"Saved station":"Example")+"  ·  "+from+" to "+previewGrid);
        Compass demo=new Compass(m);demo.showPath(sample,from,previewGrid,miles);page.group.addView(demo,-1,demo.height());
        if(stations.size()>1){
            page.row("Choose station","Preview a saved call sign or grid",
                ()->new GridBrowser(page,directory,home,miles,true).show());
            page.row("Next station",(stations.indexOf(sample)+1)+" of "+stations.size()+" saved",()->{
                page.previewStation=stations.get((stations.indexOf(sample)+1)%stations.size());
                page.render();
            });
        }
        page.note("Uses approximate grid centers. Your grid is calculated locally and is not sent to radio networks. Received locations are never saved. Unknown stations stay hidden. Each caller appears once until you switch destinations or reconnect.");
        page.section("Station locations");
        if(!directory.stations.isEmpty())page.row("Saved grids",directory.stations.size()+" saved  ·  Find a call sign or grid",
            ()->new GridBrowser(page,directory,home,miles).show());
        page.row("Add station grid","Enter a call sign and grid square",()->edit(page,""));
        Set<String> recent=new LinkedHashSet<>();
        for(Heard.Entry e:m.history.rows)if(Contact.valid(e.call)&&!prefs.contains("grid."+e.call)&&recent.add(e.call)){
            page.row(e.call,"Recently heard  ·  Add grid",()->edit(page,e.call));
            if(recent.size()==5)break;
        }
        if(directory.stations.size()<=5){
            for(String call:directory.stations.keySet()){
                String dest=directory.stations.get(call);
                String label=Bearing.valid(home)?dest+"   ·   "+Bearing.summary(home,dest,miles):dest;
                page.row(call,label,()->edit(page,call));
            }
        }
    }
    static void edit(SettingsPage page,String call){
        new GridEditor(page,call).show();
    }
}
