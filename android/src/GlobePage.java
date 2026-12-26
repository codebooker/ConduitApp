package local.relay.voice;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.graphics.drawable.ColorDrawable;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import static local.relay.voice.GlobeModel.*;

/** Local logbook view. Online estimates are separate from manually saved grids. */
final class GlobePage extends TabPage {
    final Library library;
    final Main m;
    final SharedPreferences cache;
    final GlobeView globe;
    final TextView count,status;
    final Button motion,places,settings,detail,plus,minus;
    final LinearLayout sky,browser;
    final ListView list;
    final EditText query;
    final BaseAdapter adapter;
    final ArrayList<Station> stations=new ArrayList<>(),rows=new ArrayList<>();
    final Set<String> tried=new HashSet<>(),near=new HashSet<>();
    final Set<String> upgrades=new HashSet<>();
    final LookupQueue jobs=new LookupQueue();
    boolean missing,busy,centered,hamPaused,radioPaused;
    volatile boolean closed;
    volatile int generation;
    String origin="";
    int total,unresolved,mapped;
    final Runnable next=this::lookup;
    final SharedPreferences.OnSharedPreferenceChangeListener grids=(p,key)->{
        if(key==null||key.startsWith("grid.")||key.equals("homeGrid"))refresh();
    };
    GlobePage(Library l){
        super(l.m);library=l;m=l.m;cache=m.getSharedPreferences("globe."+l.operator,0);
        LinearLayout root=l.column();root.setPadding(d(14),d(6),d(14),d(6));
        LinearLayout bar=l.line();root.addView(bar,-1,-2);
        Button back=button("‹ Back",this::onBackPressed);back.setBackgroundColor(m.base);
        bar.addView(back,d(69),d(48));
        TextView heading=l.txt("Contact globe",21,m.white,true);
        heading.setGravity(Gravity.CENTER);heading.setMaxLines(1);m.fit(heading,13,21);
        heading.setAccessibilityHeading(true);l.fill(bar,heading);
        settings=button("Lookup",this::options);settings.setBackgroundColor(m.base);
        bar.addView(settings,d(72),d(48));
        count=m.label("",16,m.white);count.setMaxLines(1);m.fit(count,12,16);root.addView(count,-1,d(28));
        sky=l.column();root.addView(sky,new LinearLayout.LayoutParams(-1,0,1));
        globe=new GlobeView(this);sky.addView(globe,new LinearLayout.LayoutParams(-1,0,1));
        detail=button("",this::details);detail.setMaxLines(2);m.fit(detail,12,16);
        sky.addView(detail,-1,d(58));
        browser=l.column();browser.setVisibility(View.GONE);root.addView(browser,new LinearLayout.LayoutParams(-1,0,1));
        browser.setFocusableInTouchMode(true);
        query=m.field(browser,"Search call sign, name or grid",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        query.setTextColor(m.white);query.setHintTextColor(m.muted);
        list=new ListView(m);list.setDividerHeight(d(5));
        browser.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        adapter=new BaseAdapter(){
            public int getCount(){return rows.size();}
            public Station getItem(int i){return rows.get(i);}
            public long getItemId(int i){return i;}
            public View getView(int i,View reuse,ViewGroup parent){
                Station s=rows.get(i);
                LinearLayout row=l.line();row.setBackground(m.shape(m.card,13));row.setPadding(d(14),d(10),d(14),d(10));
                LinearLayout left=l.column();l.fill(row,left);
                left.addView(l.txt(l.j.preferred.label(s.call),17,m.white,true));
                left.addView(l.txt(summary(s),14,m.muted,false));
                row.addView(l.txt(s.point==null?"Add grid  ›":s.label()+"  ›",15,m.mint,true));
                return row;
            }
        };
        list.setAdapter(adapter);list.setOnItemClickListener((a,v,i,id)->{
            Station s=rows.get(i);
            if(s.point==null)edit(s);else select(s);
        });
        query.addTextChangedListener(new TextWatcher(){
            public void onTextChanged(CharSequence s,int a,int b,int c){}
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void afterTextChanged(Editable e){filter();}
        });
        status=m.label("",14,m.muted);status.setMaxLines(2);m.fit(status,11,14);root.addView(status,-1,d(40));
        LinearLayout controls=l.line();root.addView(controls,-1,-2);
        motion=button("",()->{if(browsing())list(!missing);else spin(!globe.rotate);});
        places=button("",()->{if(browsing())map();else list(false);});
        minus=button("−",()->globe.zoom(.5f));plus=button("+",()->globe.zoom(2));
        minus.setContentDescription("Zoom out");plus.setContentDescription("Zoom in");
        controls.addView(minus,d(48),d(48));l.gap(controls);
        controls.addView(plus,d(48),d(48));l.gap(controls);
        l.fill(controls,motion);l.gap(controls);l.fill(controls,places);
        RadioTabs.install(this,m,root,RadioTabs.bar(m,RadioTabs.LOGBOOK));
        l.j.prefs.registerOnSharedPreferenceChangeListener(grids);
        onClose(()->{
            closed=true;generation++;status.removeCallbacks(next);jobs.close();
            l.j.prefs.unregisterOnSharedPreferenceChangeListener(grids);
            l.globe=null;
        });
        jobs.offer(()->{
            try{
                Point[] land=GlobeModel.land(m.getAssets().open("earth.dat"));
                byte[] coast=new byte[2880*720];
                try(java.io.DataInputStream in=new java.io.DataInputStream(m.getAssets().open("coast.dat"))){
                    in.readFully(coast);
                }
                m.runOnUiThread(()->{if(!closed){globe.coast=coast;globe.land(land);}});
            }catch(java.io.IOException e){m.runOnUiThread(()->{if(!closed)l.j.toast("Globe map unavailable");});}
        });
        reload();
    }
    int d(int n){return m.dp(n);}
    Button button(String text,Runnable action){
        Button b=library.btn(text,action);b.setPadding(d(4),0,d(4),0);b.setMaxLines(1);m.fit(b,12,16);return b;
    }
    boolean browsing(){return browser.getVisibility()==View.VISIBLE;}
    @Override public void onBackPressed(){if(browsing())map();else dismiss();}
    @Override public void onWindowFocusChanged(boolean focused){
        if(focused&&!closed){refresh();schedule();}
    }
    void reload(){
        if(closed||library.index==null)return;
        String current=globe.selected==null?"":globe.selected.call;
        GlobeModel model=library.index.world;
        total=model.total;unresolved=model.unresolved;
        stations.clear();stations.addAll(model.stations.values());
        globe.selected=model.stations.get(current);
        refresh();schedule();
    }
    void refresh(){
        if(closed)return;
        origin=m.localInfo.origin();
        if(!Bearing.valid(origin))origin="";
        if(!origin.isEmpty()){
            Bearing h=new Bearing(origin);globe.home=new Point(h.lat,h.lon);
            if(!centered){globe.center(origin);centered=true;}
        }else globe.home=null;
        mapped=0;
        for(Station s:stations){
            s.locate(library.j.prefs.getString("grid."+s.call,""),cache.getString("at."+s.call,""),cache.getString("city."+s.call,""));
            if(s.point!=null){
                mapped++;
                if(!centered){globe.center(s.grid);centered=true;}
            }
        }
        if(globe.selected!=null&&globe.selected.point==null)globe.selected=null;
        globe.invalidate();filter();labels();
    }
    String summary(Station s){
        return s.count+(s.count==1?" contact":" contacts")+"  ·  "+Contact.utc(s.latest,"MMM d, yyyy");
    }
    void labels(){
        Station s=globe.selected;
        int size=stations.size(),left=size-mapped;
        count.setText(total+(total==1?" contact":" contacts")+"    ·    "+mapped+" of "+size+" stations mapped");
        minus.setVisibility(browsing()?View.GONE:View.VISIBLE);
        plus.setVisibility(minus.getVisibility());
        motion.setText(browsing()?(missing?"All stations":"Unmapped ("+left+")"):globe.rotate?"Pause":"Rotate");
        places.setText(browsing()?"Globe":"Stations ("+size+")");
        if(s!=null){
            detail.setText(library.j.preferred.label(s.call)+"   ·   "+s.label()+"   ›\n"+summary(s));
        }else if(total==0)detail.setText("Log a contact to add your first station");
        else if(mapped==0)detail.setText(left==0?"Resolve call signs in the logbook":"Find station grids   ›");
        else detail.setText("Tap a pin for station details\nDrag to turn  ·  Zoom for grids");
        detail.setEnabled(total>0&&(size>0||s!=null));
        String line=browsing()?rows.isEmpty()?"No matching stations":near.isEmpty()?"Select a station to locate it or add a grid":"Stations near this pin":
            s==null?(origin.isEmpty()?"Gold  ·  Contact":"Blue  ·  My grid      Gold  ·  Contact"):
            (s.city?"City estimate":s.manual?"Saved grid":"Approximate grid")+(origin.isEmpty()?"":"   ·   "+Bearing.summary(origin,s.grid,library.j.prefs.getBoolean("miles",true)));
        if(busy)line="Looking up missing grids…";
        else if(hamPaused||radioPaused)line=(hamPaused&&radioPaused?"Lookups":hamPaused?"HamDB":"RadioID")+" paused. Tap Lookup to retry.";
        else if(!browsing()&&s==null){
            if(unresolved>0)line=unresolved+" contacts need a call sign";
            else if(left>0&&mapped==0)line="Use Lookup or enter a grid under Stations";
            else if(size==0)line="Only saved contacts appear here";
        }
        status.setText(line);
    }
    void filter(){
        if(!browsing())return;
        String q=Directory.fold(query.getText().toString());
        rows.clear();
        for(Station s:stations)if((!missing||s.point==null)&&(near.isEmpty()||near.contains(s.call))&&
            Directory.fold(library.j.preferred.label(s.call)+s.label()).contains(q))rows.add(s);
        adapter.notifyDataSetChanged();labels();
    }
    void list(boolean unmapped){near.clear();browse(unmapped);}
    void nearby(List<Station> hits){
        near.clear();for(Station s:hits)near.add(s.call);browse(false);
    }
    void browse(boolean unmapped){
        missing=unmapped;sky.setVisibility(View.GONE);browser.setVisibility(View.VISIBLE);
        browser.requestFocus();query.setText("");filter();list.setSelection(0);
    }
    void map(){
        m.getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(query.getWindowToken(),0);
        browser.setVisibility(View.GONE);sky.setVisibility(View.VISIBLE);labels();
    }
    void spin(boolean rotate){globe.cancelTick();globe.rotate=rotate;globe.selected=null;globe.invalidate();labels();}
    void select(Station s){
        spin(false);globe.selected=s;globe.center(s.grid);map();
    }
    void edit(Station s){
        new GridEditor(m,s.call,who->{
            refresh();if(who!=null&&s.point!=null)select(s);
        }).show();
    }
    void details(){
        Station s=globe.selected;
        if(s==null){if(mapped==0)options();else list(false);return;}
        Dialog dialog=sheet(library.j.preferred.label(s.call),summary(s)+"\n"+(s.city?"City estimate · Approximate city center":(s.manual?"Saved grid":"Approximate grid from HamDB")+"  ·  "+s.grid));
        action(dialog,"View contacts",()->{dismiss();library.dismiss();library.j.home(s.call);});
        action(dialog,s.manual?"Edit grid":"Set a grid",()->edit(s));
        open(dialog);
    }
    boolean cities(){return cache.getBoolean("cityLookup",false);}
    boolean enabled(){return cache.getBoolean("lookup",false);}
    void options(){
        Dialog dialog=sheet("Station locations","Saved grids take priority. Optional lookup sends saved call signs to HamDB while the globe is open. Estimates use all six characters when available, or four otherwise. Checking older estimates keeps existing pins if no finer grid is available. Optional RadioID lookup sends saved call signs missing a position to RadioID while this globe is open. City estimates use GeoNames (CC BY 4.0) and may differ from the operating site.\n\nMap data from Natural Earth.");
        action(dialog,enabled()?"Turn off HamDB lookup":"Enable HamDB lookup",()->{
            generation++;upgrades.clear();cache.edit().putBoolean("lookup",!enabled()).apply();tried.clear();hamPaused=radioPaused=false;labels();schedule();
        });
        action(dialog,cities()?"Turn off RadioID cities":"Enable RadioID cities",()->{
            generation++;cache.edit().putBoolean("cityLookup",!cities()).apply();tried.clear();hamPaused=radioPaused=false;schedule();
        });
        if(enabled()||cities())action(dialog,"Retry missing grids",this::retryLookups);
        long coarse=stations.stream().filter(Station::coarse).count();
        if(enabled()&&coarse>0)action(dialog,"Check for six-character grids ("+coarse+")",()->{
            for(Station station:stations)if(station.coarse())upgrades.add(station.call);
            hamPaused=false;schedule();
        });
        action(dialog,"Unmapped stations",()->list(true));
        if(!cache.getAll().isEmpty())action(dialog,"Clear estimates and turn off",()->{
            generation++;upgrades.clear();cache.edit().clear().apply();tried.clear();hamPaused=radioPaused=false;refresh();
        });
        open(dialog);
    }
    private Dialog sheet(String title,String text){
        Dialog dialog=new Dialog(m,android.R.style.Theme_Material_Dialog_NoActionBar);
        dialog.getWindow().setBackgroundDrawable(new ColorDrawable(0));
        ScrollView scroll=new ScrollView(m);scroll.setBackground(m.shape(m.card,20));
        LinearLayout body=library.column();body.setPadding(d(18),d(18),d(18),d(14));scroll.addView(body);
        body.addView(library.txt(title,22,m.white,true));body.addView(library.txt(text,15,m.muted,false));
        dialog.setContentView(scroll);dialog.getWindow().getDecorView().setTag(body);return dialog;
    }
    void action(Dialog dialog,String label,Runnable task){
        LinearLayout body=(LinearLayout)dialog.getWindow().getDecorView().getTag();
        Button b=button(label,()->{dialog.dismiss();task.run();});
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=d(8);body.addView(b,lp);
    }
    void open(Dialog dialog){
        action(dialog,"Close",()->{});dialog.show();
        dialog.getWindow().setLayout(Math.min(d(420),m.getResources().getDisplayMetrics().widthPixels-d(28)),-2);
    }
    void retryLookups(){
        generation++;tried.clear();hamPaused=radioPaused=false;labels();schedule();
    }
    void schedule(){status.removeCallbacks(next);status.postDelayed(next,800);}
    void lookup(){
        if(closed||busy||!surface.isShown()||!surface.hasWindowFocus())return;
        boolean hamAvailable=enabled()&&!hamPaused,radioAvailable=cities()&&!radioPaused;
        if(!hamAvailable&&!radioAvailable)return;
        for(Station s:stations){
            boolean ham=hamAvailable&&((s.coarse()&&upgrades.remove(s.call))||(s.eligible()&&tried.add(s.call)));
            boolean radio=!ham&&radioAvailable&&s.point==null&&s.eligible()&&tried.add("city."+s.call);
            if(!ham&&!radio)continue;
            int ticket=generation;busy=true;labels();
            jobs.offer(()->{
                String grid="";boolean error=false;
                try{if(!closed&&generation==ticket)grid=radio?Journal.fetch(s.call,m).city:Compass.lookup(s.call,m);}
                catch(Exception unavailable){error=true;}
                final String value=grid;final boolean failure=error;
                m.runOnUiThread(()->{
                    if(closed)return;
                    busy=false;
                    if(ticket==generation){
                        // A transport failure is a service outage, not a missing station.
                        if(failure){if(radio)radioPaused=true;else hamPaused=true;}
                        if(value.startsWith("~")&&library.index.world.stations.containsKey(s.call))
                            cache.edit().putString("city."+s.call,value).apply();
                        String key="at."+s.call;
                        if(Station.improves(cache.getString(key,""),value)&&
                           !library.j.prefs.contains("grid."+s.call)&&library.index.world.stations.containsKey(s.call))
                            cache.edit().putString(key,value).apply();
                    }
                    refresh();schedule();
                });
            });
            return;
        }
    }
}
