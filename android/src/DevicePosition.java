package local.relay.voice;

import android.content.pm.PackageManager;
import android.location.*;
import android.os.*;

/** One foreground position shared by the compass and the optional weather display. */
final class DevicePosition {
    static final String COARSE=android.Manifest.permission.ACCESS_COARSE_LOCATION;
    static final String FINE=android.Manifest.permission.ACCESS_FINE_LOCATION;
    private final Main m;
    private final Runnable changed;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private LocationManager manager;
    private long fixTime,nextGps;
    private static final long GPS_MS=30000;
    private static final long[] CLEANUP_MS={250,1000,4000};
    private Updates general,satellite;
    private String grid="",area="";
    DevicePosition(Main m,Runnable changed){this.m=m;this.changed=changed;}
    boolean allowed(){return m.checkSelfPermission(COARSE)==PackageManager.PERMISSION_GRANTED;}
    boolean precise(){return m.checkSelfPermission(FINE)==PackageManager.PERMISSION_GRANTED;}
    boolean gps(){return m.journal.prefs.getBoolean("localGps",false)&&precise();}
    private LocationManager enabledManager(){
        try{
            LocationManager lm=m.getSystemService(LocationManager.class);
            return lm!=null&&lm.isLocationEnabled()?lm:null;
        }catch(RuntimeException unavailable){return null;}
    }
    boolean systemOn(){return enabledManager()!=null;}
    boolean recent(){
        long age=SystemClock.elapsedRealtime()-fixTime;
        return !grid.isEmpty()&&age>=0&&age<10*LocalWeather.MINUTE&&allowed();
    }
    String grid(){return recent()?grid:"";}
    String area(){return recent()?area:"";}
    private void forget(){grid=area="";fixTime=nextGps=0;}
    private final Runnable stopSearch=this::timeout;
    private void timeout(){stopGps();changed.run();}
    // A removal can finish after a new search starts. Never reuse the old
    // listener or let a pending cleanup retain the screen through its owner.
    private static final class Updates implements LocationListener {
        private DevicePosition owner;
        Updates(DevicePosition owner){this.owner=owner;}
        public void onLocationChanged(Location fix){
            DevicePosition p=owner;
            if(p==null)return;
            if(this==p.general)p.locationChanged(fix);
            else if(this==p.satellite&&p.accept(fix)){
                if(SystemClock.elapsedRealtime()-p.fixTime<GPS_MS)p.stopGps();
                p.changed.run();
            }
        }
        public void onProviderDisabled(String name){
            DevicePosition p=owner;
            if(p==null)return;
            if(!p.systemOn()){p.forget();p.stopGps();p.changed.run();}
            else if(this==p.satellite){p.stopGps();p.changed.run();}
        }
        public void onProviderEnabled(String name){
            DevicePosition p=owner;
            if(p!=null&&this==p.general){p.nextGps=0;p.changed.run();}
        }
        public void onStatusChanged(String name,int status,Bundle b){}
        void retire(){
            DevicePosition p=owner;
            owner=null;
            remove(p.manager,p.handler,0);
        }
        private void remove(LocationManager manager,Handler handler,int attempt){
            try{manager.removeUpdates(this);}
            catch(RuntimeException unavailable){
                if(attempt<CLEANUP_MS.length)
                    handler.postDelayed(()->remove(manager,handler,attempt+1),CLEANUP_MS[attempt]);
            }
        }
    }
    private void stopGps(){
        handler.removeCallbacks(stopSearch);
        if(satellite!=null){satellite.retire();satellite=null;}
    }
    void pause(){
        stopGps();
        if(general!=null){general.retire();general=null;}
        manager=null;
    }
    void start(boolean wanted){
        pause();
        if(wanted&&allowed())manager=enabledManager();
        if(manager==null){forget();return;}
        java.util.List<String> providers;
        try{providers=manager.getAllProviders();}
        catch(RuntimeException unavailable){providers=java.util.Collections.emptyList();}
        for(String provider:new String[]{"fused",LocationManager.NETWORK_PROVIDER,LocationManager.PASSIVE_PROVIDER}){
            try{
                if(!providers.contains(provider))continue;
                if(general==null)general=new Updates(this);
                manager.requestLocationUpdates(provider,60000,0,general,Looper.getMainLooper());
                accept(manager.getLastKnownLocation(provider));
            }catch(SecurityException denied){
                // Access can change between registration and the cached fix.
                if(!allowed()){pause();forget();return;}
            }catch(RuntimeException unavailable){/* Other providers may still work. */}
        }
        if(gps())try{accept(manager.getLastKnownLocation(LocationManager.GPS_PROVIDER));}
            catch(SecurityException denied){if(!allowed()){pause();forget();}}
            catch(RuntimeException unavailable){/* No cached fix. */}
    }
    @android.annotation.TargetApi(31)
    private static final class Modern {
        static void search(LocationManager lm,java.util.concurrent.Executor executor,Updates listener) throws SecurityException{
            LocationRequest request=new LocationRequest.Builder(1000).setDurationMillis(GPS_MS).build();
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER,request,executor,listener);
        }
    }
    void poll(){
        if(manager==null||satellite!=null||!gps())return;
        long now=SystemClock.elapsedRealtime();
        if(now<nextGps||recent()&&now-fixTime<120000)return;
        nextGps=now+2*LocalWeather.MINUTE;
        try{
            if(!manager.isProviderEnabled(LocationManager.GPS_PROVIDER))return;
            satellite=new Updates(this);
            handler.postDelayed(stopSearch,GPS_MS);
            if(Build.VERSION.SDK_INT>=31)Modern.search(manager,m.getMainExecutor(),satellite);
            else manager.requestLocationUpdates(LocationManager.GPS_PROVIDER,1000,0,satellite,Looper.getMainLooper());
        }catch(SecurityException denied){
            if(!allowed()){pause();forget();}
            else stopGps();
        }catch(RuntimeException unavailable){stopGps();}
    }
    String status(){
        if(!allowed())return "Location permission needed";
        if(!systemOn())return "Android Location is off";
        if(recent())return "Current grid  ·  "+grid;
        if(satellite!=null)return "Finding GPS location…";
        return gps()?"Waiting for GPS · Try near a window or outdoors":"Waiting for location · Try GPS below";
    }
    private boolean accept(Location l){
        if(manager==null||!allowed()||l==null||!l.hasAccuracy()||l.getAccuracy()<0||!(l.getAccuracy()<=25000)
            ||!(Math.abs(l.getLatitude())<=90&&Math.abs(l.getLongitude())<=180))return false;
        long time=l.getElapsedRealtimeNanos()/1000000,now=SystemClock.elapsedRealtime();
        if(time<=fixTime||time>now||now-time>=10*LocalWeather.MINUTE)return false;
        fixTime=time;
        grid=Bearing.locator(l.getLatitude(),l.getLongitude());
        area=LocalWeather.area(l.getLatitude(),l.getLongitude());
        return true;
    }
    private void locationChanged(Location l){
        if(!accept(l))return;
        // A fresh fused or network fix can arrive during a satellite search.
        // Do not keep GPS powered until the full 30-second timeout.
        if(satellite!=null&&l.getAccuracy()<=100&&SystemClock.elapsedRealtime()-fixTime<GPS_MS)stopGps();
        changed.run();
    }
}
