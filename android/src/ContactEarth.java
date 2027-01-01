package local.relay.voice;

import android.app.PendingIntent;
import android.appwidget.*;
import android.content.*;
import android.graphics.*;
import android.os.*;
import android.widget.RemoteViews;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/** Home-screen globe. No service, network access or background GPS requests. */
public final class ContactEarth extends AppWidgetProvider {
    private static final String TOGGLE="local.relay.voice.GLOBE_PINS";
    private static final ExecutorService worker=Executors.newSingleThreadExecutor();
    private static final Handler main=new Handler(Looper.getMainLooper());
    private static SharedPreferences.OnSharedPreferenceChangeListener listener;
    private static SharedPreferences estimates;
    private static String owner;
    private static Runnable refresh;
    private static GlobeModel.WidgetFrame published; // worker only
    static void requestRefresh(){
        if(listener!=null&&!main.hasCallbacks(refresh))main.postDelayed(refresh,500);
    }
    private static int[] ids(Context c){
        return AppWidgetManager.getInstance(c).getAppWidgetIds(new ComponentName(c,ContactEarth.class));
    }
    static void observe(Context context){
        Context c=context.getApplicationContext();
        try{
            if(ids(c).length==0)return;
            if(listener==null){
                refresh=()->update(c,null);
                listener=(p,k)->{
                    if(p==c.getSharedPreferences("identity",0)&&!"call".equals(k)&&k!=null)return;
                    if(p==c.getSharedPreferences("journal",0)&&k!=null&&!k.startsWith("grid.")&&
                        !k.startsWith("dmr.")&&!k.equals("deviceGrid")&&!k.equals("homeGrid")&&!k.equals("liveDirectory")&&!k.equals("nxdnNames"))return;
                    requestRefresh();
                };
                for(String file:new String[]{"identity","contacts","journal"})
                    c.getSharedPreferences(file,0).registerOnSharedPreferenceChangeListener(listener);
            }
            main.removeCallbacks(refresh);
            main.postDelayed(refresh,500);
        }catch(RuntimeException unavailable){/* launcher unavailable */}
    }
    @Override public void onDisabled(Context c){
        if(listener==null)return;
        main.removeCallbacks(refresh);
        for(String file:new String[]{"identity","contacts","journal"})
            c.getSharedPreferences(file,0).unregisterOnSharedPreferenceChangeListener(listener);
        if(estimates!=null)estimates.unregisterOnSharedPreferenceChangeListener(listener);
        estimates=null;listener=null;owner=null;
        worker.execute(()->published=null);
    }
    @Override public void onReceive(Context c,Intent i){
        // Android 10 launchers can retain RemoteViews pointing to the previous
        // installation path. Republish with this APK's resources after updates.
        if(Intent.ACTION_MY_PACKAGE_REPLACED.equals(i.getAction())){
            int[] widgets=ids(c);
            if(widgets.length!=0)onUpdate(c,AppWidgetManager.getInstance(c),widgets);
        }else if(TOGGLE.equals(i.getAction())){
            SharedPreferences p=c.getSharedPreferences("globeWidget",0);
            p.edit().putBoolean("hide",!p.getBoolean("hide",false)).apply();
            update(c.getApplicationContext(),goAsync());
        }else super.onReceive(c,i);
    }
    @Override public void onUpdate(Context context,AppWidgetManager manager,int[] widgets){
        Context c=context.getApplicationContext();
        observe(c);
        if(refresh!=null)main.removeCallbacks(refresh);
        update(c,goAsync());
    }
    private static void update(Context c,PendingResult pending){
        try{
            String call=c.getSharedPreferences("identity",0).getString("call","");
            if(!call.equals(owner)){
                if(estimates!=null&&listener!=null)estimates.unregisterOnSharedPreferenceChangeListener(listener);
                owner=call;
                estimates=c.getSharedPreferences("globe."+call,0);
                if(listener!=null)estimates.registerOnSharedPreferenceChangeListener(listener);
            }
            SharedPreferences cache=estimates;
            Main ui=Side.current.get();
            boolean live=ui!=null&&ui.localInfo!=null&&call.equals(ui.station());
            String origin=live?ui.localInfo.origin():c.getSharedPreferences("journal",0).getString("homeGrid","");
            Map<Integer,String> names=live?new HashMap<>(ui.groups.names):Collections.emptyMap();
            worker.execute(()->{
                try{
                    int[] widgets=ids(c);
                    if(widgets.length!=0)render(c,widgets,call,origin,cache,names,pending!=null);
                }catch(IOException|RuntimeException unavailable){/* retry at the next scheduled refresh */}
                finally{if(pending!=null)pending.finish();}
            });
        }catch(RuntimeException unavailable){if(pending!=null)pending.finish();}
    }
    private static int resource(Context c,String name,String type){
        return c.getResources().getIdentifier(name,type,c.getResources().getResourcePackageName(c.getApplicationInfo().icon));
    }
    private static void render(Context c,int[] widgets,String call,String origin,SharedPreferences cache,
                               Map<Integer,String> names,boolean force)throws IOException{
        SharedPreferences prefs=c.getSharedPreferences("journal",0);
        RemoteViews view=new RemoteViews(c.getPackageName(),resource(c,"contact_globe","layout"));
        int earth=resource(c,"earth","id"),pins=resource(c,"pins","id");
        PendingIntent open=PendingIntent.getActivity(c,0,new Intent(c,Main.class),PendingIntent.FLAG_IMMUTABLE);
        view.setOnClickPendingIntent(resource(c,"brand","id"),open);
        GlobeModel.WidgetFrame frame=null;
        if(call.isEmpty()||!Bearing.valid(origin)){
            view.setViewVisibility(earth,android.view.View.GONE);
            view.setViewVisibility(pins,android.view.View.VISIBLE);
            view.setTextViewText(pins,"Set your station grid in Conduit");
            view.setOnClickPendingIntent(pins,open);
        }else{
            boolean hide=c.getSharedPreferences("globeWidget",0).getBoolean("hide",false);
            frame=new GlobeModel.WidgetFrame(System.currentTimeMillis(),origin,hide,widgets);
            List<GlobeModel.Point> points=new ArrayList<>();
            if(!hide){
                GlobeModel model=new GlobeModel();
                for(Object raw:c.getSharedPreferences("contacts",0).getAll().values())try{
                    JSONObject o=new JSONObject(raw.toString());
                    String peer=o.optString("peer"),target=o.optString("target");
                    if(Destination.nxdn(target)){
                        if(prefs.getBoolean("nxdnNames",true))peer=NxdnDirectory.current.display(peer);
                    }else if(LoginInput.id(peer))peer=DmrIdentity.display(peer,target,names,prefs.getString("dmr."+peer,""));
                    model.add(call,o.optString("mine"),peer,o.optBoolean("saved"),o.optBoolean("sent"),o.optLong("time"));
                }catch(org.json.JSONException malformed){/* skip a damaged entry */}
                for(GlobeModel.Station s:model.stations.values()){
                    s.locate(prefs.getString("grid."+s.call,""),cache.getString("at."+s.call,""),cache.getString("city."+s.call,""));
                    if(s.point!=null){points.add(s.point);frame.grids.add(s.grid);}
                }
            }
            // Android update requests and button taps always get a reply.
            if(!force&&frame.unchanged(published))return;
            byte[] mask=new byte[720*2880];
            try(DataInputStream input=new DataInputStream(c.getAssets().open("coast.dat"))){input.readFully(mask);}
            view.setImageViewBitmap(earth,image(mask,new Bearing(origin),points,frame.time));
            view.setViewVisibility(earth,android.view.View.VISIBLE);
            view.setViewVisibility(pins,android.view.View.GONE);
            view.setContentDescription(earth,hide?"Show contact pins":points.size()+" mapped. Hide contact pins");
            view.setOnClickPendingIntent(earth,PendingIntent.getBroadcast(c,0,
                new Intent(c,ContactEarth.class).setAction(TOGGLE),PendingIntent.FLAG_IMMUTABLE));
        }
        AppWidgetManager.getInstance(c).updateAppWidget(widgets,view);
        published=frame;
    }
    static Bitmap image(byte[] mask,Bearing center,List<GlobeModel.Point> points,long time){
        GlobeModel.Camera camera=new GlobeModel.Camera();
        camera.center(center.lat,center.lon);
        float[] xy=new float[2];
        float sun=camera.project(GlobeModel.sun(time),xy,0);
        int n=256,r=n/2;
        int[] pixels=new int[n*n];
        for(int j=0;j<n;j++)for(int i=0;i<n;i++){
            double x=(i+.5-r)/r,y=(j+.5-r)/r,z2=1-x*x-y*y;
            if(z2<0)continue;
            double light=xy[0]*x+xy[1]*y+sun*Math.sqrt(z2);
            double brightness=.32+.68*Math.max(0,Math.min(1,(light+.13)*4));
            int color=camera.landAt(mask,x,y)?0x45b69e:0x10577c;
            pixels[j*n+i]=Color.rgb((int)((color>>16)*brightness),(int)(((color>>8)&255)*brightness),(int)((color&255)*brightness));
        }
        Bitmap globe=Bitmap.createBitmap(n,n,Bitmap.Config.ARGB_8888);
        globe.setPixels(pixels,0,n,0,0,n,n);
        Canvas canvas=new Canvas(globe);
        Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        for(GlobeModel.Point p:points)if(camera.project(p,xy,0)>0){
            float x=r*(1+xy[0]),y=r*(1+xy[1]);
            paint.setColor(0xbb000000);canvas.drawCircle(x,y,5,paint);
            paint.setColor(0xffffd452);canvas.drawCircle(x,y,4,paint);
        }
        return globe;
    }
}
