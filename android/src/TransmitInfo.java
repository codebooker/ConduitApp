package local.relay.voice;

import android.content.*;

import android.os.*;
import android.view.View;
import android.widget.TextView;
import java.io.*;
import java.net.*;
import java.util.Date;
import org.json.JSONObject;

/** Foreground-only display. The radio worker never waits for location or HTTP. */
final class TransmitInfo {
    private static final int WEATHER=392, GRID=393, GPS=394;
    private final DevicePosition position;
    private final Main m;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private TextView line;
    private final LocalWeather.Requests requests=new LocalWeather.Requests();
    private LocalWeather reading;
    private boolean running;
    private int generation;
    private final Runnable minute=()->{refresh();schedule();};
    TransmitInfo(Main m){this.m=m;position=new DevicePosition(m,this::refresh);}
    private SharedPreferences prefs(){return m.journal.prefs;}
    boolean enabled(){return prefs().getBoolean("txClock",false);}
    boolean weather(){return enabled()&&prefs().getBoolean("txWeather",false);}
    boolean locationOn(){return position.systemOn();}
    boolean autoGrid(){return prefs().getBoolean("deviceGrid",false);}
    String origin(){
        String live=autoGrid()?position.grid():"";
        return live.isEmpty()?prefs().getString("homeGrid",""):live;
    }
    TextView create(){
        line=m.label("",18,m.mint);
        line.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        line.setMaxLines(1);m.fit(line,12,18);line.setVisibility(View.GONE);
        return line;
    }
    void display(){
        boolean show=m.echo.active&&m.echo.pressed&&enabled()&&!m.calls.active&&!m.diagnostic;
        line.setVisibility(show?View.VISIBLE:View.GONE);
        if(show){
            m.state.setVisibility(View.GONE);
            if(m.compass.getVisibility()==View.VISIBLE)m.compass.dismissBearing();
            draw();
        }
    }
    private void draw(){
        long now=System.currentTimeMillis();
        boolean valid=weather()&&reading!=null&&reading.fresh(position.area(),now);
        java.text.DateFormat clock=android.text.format.DateFormat.getTimeFormat(m);
        if(valid&&reading.zone!=null)clock.setTimeZone(reading.zone);
        String text="Local  "+clock.format(new Date(now));
        if(valid)text+="  ·  "+reading.degrees(prefs().getBoolean("txF",true));
        else if(weather())text+="  ·  "+(!position.allowed()?"Allow location":!position.systemOn()?"Location off":
            !position.recent()?"Locating…":waiting()?"Weather…":"Weather unavailable");
        if(autoGrid()&&(!weather()||valid)&&!position.grid().isEmpty())text+="  ·  "+position.grid();
        if(!text.contentEquals(line.getText()))line.setText(text);
    }
    private void schedule(){
        if(running)handler.postDelayed(minute,60000-System.currentTimeMillis()%60000+50);
    }
    void pause(){
        running=false;handler.removeCallbacks(minute);
        position.pause();
    }
    void resume(){
        pause();
        if(!m.visible)return;
        position.start(weather()||autoGrid());
        if(!weather()){generation++;reading=null;requests.forget();}
        if(!enabled()&&!autoGrid())return;
        running=true;schedule();refresh();
    }
    private void redraw(){
        if(line.getVisibility()==View.VISIBLE)draw();
        SettingsPage page=m.journal.page;
        if(page!=null&&(page.page==SettingsPage.LOCAL||page.page==SettingsPage.COMPASS))page.render();
    }
    private boolean waiting(){
        return requests.waiting(position.area(),SystemClock.elapsedRealtime());
    }
    private String widgetGrid="";
    private void refresh(){
        if(!running)return;
        position.poll();
        if(autoGrid()){
            String grid=position.grid();
            if(!grid.equals(widgetGrid)){
                widgetGrid=grid;
                ContactEarth.requestRefresh();
            }
        }
        String here=weather()?position.area():"";
        if(requests.start(here,SystemClock.elapsedRealtime())){
            int token=generation;
            new Thread(()->{
                LocalWeather value=null;
                try{value=fetch(here);}catch(Exception ignored){/* The clock works offline. */}
                LocalWeather result=value;
                handler.post(()->{
                    boolean accepted=token==generation&&running&&weather()&&result!=null&&
                        result.fresh(position.area(),System.currentTimeMillis());
                    if(accepted)reading=result;
                    // A discarded response is not a provider outage. Preserve
                    // the movement limit but allow the current area next minute.
                    else if(!running||token!=generation||!here.equals(position.area()))requests.forget();
                    requests.finish(accepted,SystemClock.elapsedRealtime());
                    if(running)redraw();
                });
            },"Local weather").start();
        }
        redraw();
    }
    static LocalWeather fetch(String area)throws Exception{
        URL url=new URL("https://api.open-meteo.com/v1/forecast?"+area+"&current=temperature_2m&timeformat=unixtime&timezone=auto");
        HttpURLConnection c=(HttpURLConnection)url.openConnection();
        try{
            c.setConnectTimeout(5000);c.setReadTimeout(5000);c.setInstanceFollowRedirects(false);
            if(c.getResponseCode()!=200)throw new IOException();
            try(Reader reader=new InputStreamReader(c.getInputStream(),"UTF-8")){
                char[] data=new char[8192];int size=0,n;
                long deadline=SystemClock.elapsedRealtime()+5000;
                while(size<data.length&&(n=reader.read(data,size,data.length-size))>0){
                    if(SystemClock.elapsedRealtime()>=deadline)throw new IOException();
                    size+=n;
                }
                JSONObject response=new JSONObject(new String(data,0,size));
                JSONObject current=response.getJSONObject("current");
                return new LocalWeather(area,current.getDouble("temperature_2m"),Math.multiplyExact(current.getLong("time"),1000L),response.optString("timezone"));
            }
        }finally{c.disconnect();}
    }
    boolean permissionResult(int request){
        if(request!=WEATHER&&request!=GRID&&request!=GPS)return false;
        boolean granted=request==GPS?position.precise():position.allowed();
        String key=request==GPS?"localGps":request==GRID?"deviceGrid":"txWeather";
        prefs().edit().putBoolean(key,granted).apply();
        if(!granted)m.journal.toast(request==GPS?"GPS needs precise location":"Allow location in Android app settings");
        resume();
        if(m.journal.page!=null)m.journal.page.render();
        return true;
    }
    private void toggle(SettingsPage page,String key,boolean value,int request){
        if(value&&request==GPS&&!position.precise()){
            m.requestPermissions(new String[]{DevicePosition.COARSE,DevicePosition.FINE},GPS);return;
        }
        if(value&&!position.allowed()){m.requestPermissions(new String[]{DevicePosition.COARSE},request);return;}
        prefs().edit().putBoolean(key,value).apply();
        resume();page.render();
    }
    private void locationSettings(SettingsPage page){
        if(!position.allowed())page.row("Allow location","Open Android app settings",()->m.startActivity(new Intent(
            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,android.net.Uri.parse("package:"+m.getPackageName()))));
        else if(!position.systemOn())page.row("Turn on Android Location","Open device settings",()->m.startActivity(new Intent(
            android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)));
        else page.item("Use GPS","Short GPS checks for weather and grid while Conduit is open. Requires precise location.",
            position.gps(),()->toggle(page,"localGps",!position.gps(),GPS));
    }
    void gridSettings(SettingsPage page){
        page.item("Use device location","Update my Maidenhead grid as I move",autoGrid(),
            ()->toggle(page,"deviceGrid",!autoGrid(),GRID));
        if(autoGrid()){
            locationSettings(page);
            page.note(position.status()+(position.recent()||origin().isEmpty()?"":" · Using "+origin()));
        }
    }
    void settings(SettingsPage page){
        page.section("While transmitting");
        page.item("Local time","Use the phone’s clock and time zone",enabled(),()->{
            prefs().edit().putBoolean("txClock",!enabled()).putBoolean("txWeather",false).apply();
            resume();page.render();
        });
        if(!enabled())return;
        page.item("Local temperature","Send approximate coordinates to Open-Meteo while Conduit is open",weather(),()->{
            toggle(page,"txWeather",!weather(),WEATHER);
        });
        if(!weather())return;
        locationSettings(page);
        page.note(!position.recent()?position.status():reading!=null&&reading.fresh(position.area(),System.currentTimeMillis())
            ?"Local estimate  ·  "+reading.degrees(prefs().getBoolean("txF",true))+"  ·  "+position.grid()
            :waiting()?"Checking weather…":"Weather unavailable · Check internet access");
        boolean f=prefs().getBoolean("txF",true);
        page.section("Temperature");
        page.choice("Fahrenheit","°F",f,()->page.toggle("txF",true));
        page.choice("Celsius","°C",!f,()->page.toggle("txF",false));
        page.row("Weather by Open-Meteo","Local estimate  ·  CC BY 4.0",()->{
            try{m.startActivity(new Intent(Intent.ACTION_VIEW,android.net.Uri.parse("https://open-meteo.com/")));}
            catch(ActivityNotFoundException e){m.journal.toast("open-meteo.com");}
        });
    }
}
