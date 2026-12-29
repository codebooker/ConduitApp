package local.relay.voice;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.util.Locale;

/** Optional setup after the local license confirmation. Only completed steps persist. */
final class StartupGuide extends Dialog {
    static final String STEP="guidedSetupStep";
    static final int LOCATION=695;
    private final Main m;
    private final SharedPreferences setup,prefs,identity;
    private final LinearLayout body;
    private final ScrollView scroll;
    private final Button back,next,skip;
    private final TextView progress;
    private int step;
    private boolean saving;
    private EditText password;
    private CheckBox automatic,weather,gps;
    private final boolean newStation;
    private boolean locationRequested;

    static void resumeIfNeeded(Main m){
        int step=m.getSharedPreferences("setup",0).getInt(STEP,-1);
        if(m.guide!=null&&m.guide.step==5)m.guide.page(5);
        if(step>=0&&m.guide==null&&m.master==null&&m.deviceSync==null&&!m.isFinishing())
            start(m,step);
    }
    static void start(Main m,int step){
        if(m.guide!=null||m.held||m.switching||m.diagnostic||m.dial.active||m.master!=null){
            m.journal.toast("Finish your current session first");return;
        }
        StartupGuide g=new StartupGuide(m);
        m.guide=g;
        g.page(step);
        g.show();
    }
    private StartupGuide(Main main){
        super(main,android.R.style.Theme_Material_NoActionBar);
        m=main;newStation=m.station().isEmpty();setup=m.getSharedPreferences("setup",0);prefs=m.journal.prefs;identity=m.getSharedPreferences("identity",0);
        setCanceledOnTouchOutside(false);
        Window w=getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LinearLayout root=m.box(false);root.setBackgroundColor(m.base);ScreenInsets.apply(root);
        LinearLayout bar=m.box(true);bar.setPadding(d(16),d(4),d(8),d(4));
        progress=m.label("",15,m.mint);progress.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        bar.addView(progress,new LinearLayout.LayoutParams(0,-1,1));
        skip=button("Skip setup",false,this::finishGuide);bar.addView(skip);
        root.addView(bar,-1,-2);
        scroll=new ScrollView(m);body=m.box(false);body.setPadding(d(20),d(12),d(20),d(20));
        scroll.addView(body);root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout footer=m.box(true);footer.setPadding(d(14),d(6),d(14),d(12));
        back=button("Back",false,this::onBackPressed);
        next=button("Next",true,()->{});
        footer.addView(back,new LinearLayout.LayoutParams(0,-2,1));
        footer.addView(new View(m),d(10),1);
        footer.addView(next,new LinearLayout.LayoutParams(0,-2,2));
        root.addView(footer,-1,-2);setContentView(root);
    }
    private int d(int n){return m.dp(n);}
    private Button button(String title,boolean primary,Runnable action){
        Button b=m.button(title,primary?m.mint:m.card,primary?m.base:m.white);
        b.setMinHeight(d(52));b.setMinimumHeight(d(52));b.setPadding(d(14),d(9),d(14),d(9));
        b.setOnClickListener(v->{if(!saving)action.run();});return b;
    }
    private void add(View view){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.bottomMargin=d(12);body.addView(view,p);
    }
    private void text(String label,boolean title){
        TextView t=m.label(label,title?25:17,title?m.white:m.muted);t.setGravity(Gravity.START);
        t.setLineSpacing(d(2),1);
        if(title){t.setTypeface(Typeface.DEFAULT_BOLD);t.setAccessibilityHeading(true);body.setAccessibilityPaneTitle(label);}
        add(t);
    }
    private CheckBox check(String label,boolean enabled){
        CheckBox box=new CheckBox(m);box.setText(label);box.setTextColor(m.white);box.setTextSize(17);
        box.setButtonTintList(android.content.res.ColorStateList.valueOf(m.mint));box.setChecked(enabled);
        box.setPadding(d(10),d(6),0,d(6));box.setMinimumHeight(d(48));add(box);return box;
    }
    private EditText field(String label,String hint,int type,String value){
        EditText e=m.loginField(body,label,hint,type);e.setText(value);e.setMinimumHeight(d(50));return e;
    }
    private void error(EditText field,String reason){field.requestFocus();field.setError(reason);}
    private void forward(String label,Runnable run){
        next.setText(label);next.setOnClickListener(v->{if(!saving)run.run();});
    }
    private void clearPassword(){if(password!=null){password.getText().clear();password=null;}}
    @Override public void dismiss(){
        clearPassword();if(m.guide==this)m.guide=null;super.dismiss();
    }
    private void finishGuide(){
        if(saving)return;
        setup.edit().remove(STEP).apply();dismiss();m.update();
    }
    @Override public void onBackPressed(){
        if(saving)return;
        if(step==0)finishGuide();else page(step-1);
    }
    private void page(int n){
        clearPassword();
        View focus=getCurrentFocus();
        if(focus!=null)m.getSystemService(android.view.inputmethod.InputMethodManager.class)
            .hideSoftInputFromWindow(focus.getWindowToken(),0);
        step=n>=0&&n<=5?n:0;
        setup.edit().putInt(STEP,step).apply();
        body.removeAllViews();scroll.scrollTo(0,0);
        progress.setText(step==0?"Conduit":step==5?"Review":"Step "+step+" of 4");
        skip.setVisibility(step==5?View.GONE:View.VISIBLE);
        skip.setText(step==0?(m.station().isEmpty()?"Skip setup":"Close"):"Skip rest");
        back.setVisibility(step==0?View.GONE:View.VISIBLE);
        next.setVisibility(step==0?View.GONE:View.VISIBLE);
        switch(step){
            case 0:
                // Back navigation can return here after saving a call sign.
                // Use the current station, even within the first setup session.
                boolean fresh=m.station().isEmpty();
                text(fresh?"Welcome to Conduit":"Station setup  ·  "+m.station(),true);
                if(!fresh){
                    text("Adjust your radio IDs, location and audio. Your saved logins stay in place.",false);
                    add(button("Run guided setup",true,()->page(1)));
                }
                text(fresh?"Already using Conduit? Bring over your station, saved logins, favorites and contacts.":
                    "Copy settings and contacts from another device using the same call sign.",false);
                add(button("Transfer from another device",fresh,()->new DeviceSync(m).open()));
                if(fresh){
                    text("Set up just the modes you use. Each step saves when you continue.",false);
                    add(button("Start fresh",false,()->page(1)));
                    text("You can return to Guided setup in Settings → Tools.",false);
                }
                break;
            case 1:station();break;
            case 2:network();break;
            case 3:location();break;
            case 4:audio();break;
            case 5:review();break;
        }
    }
    private void station(){
        text("Your station",true);
        text("D-STAR, M17 and System Fusion use your call sign. You can leave both ID fields blank for those modes.",false);
        EditText call=field("Amateur radio call sign","Your call sign",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS,m.station());
        if(!m.station().isEmpty()&&(!newStation||m.login.present())){
            call.setEnabled(false);call.setTextColor(m.white);
            text("To change your call sign, use Settings → Call sign & radio IDs.",false);
        }
        String radio=Login.suggestedDmr(m,m.station());
        EditText id=field("DMR ID  ·  Optional","7 digits",InputType.TYPE_CLASS_NUMBER,radio);
        boolean special=m.p25Id()!=0&&radio.isEmpty();
        text(special?"Your existing P25 ID will be kept. Set up DMR separately in Settings → DMR networks.":
            "DMR and P25 use the same ID. Leave it blank to set up those modes later.",false);
        if(special||m.login.present()&&!radio.isEmpty()){
            id.setEnabled(false);id.setTextColor(m.white);
            if(!special)text("To change a saved login, use Settings → DMR networks.",false);
        }
        EditText nx=field("NXDN ID  ·  Optional","1 to 65534",InputType.TYPE_CLASS_NUMBER,m.nxdnId()==0?"":String.valueOf(m.nxdnId()));
        text("NXDN has a separate ID. Without one you can listen, but you can’t transmit on NXDN. RadioID.net issues both kinds of ID.",false);
        forward("Next",()->{
            String name=SetupStep.call(call.getText().toString());
            String number=id.getText().toString().trim(),other=nx.getText().toString().trim();
            if(name.isEmpty()){error(call,"Use 3 to 7 letters and digits, including at least one of each.");return;}
            if(!number.isEmpty()&&!LoginInput.id(number)){error(id,"Enter a seven-digit DMR ID or leave blank.");return;}
            if(!other.isEmpty()&&Nxdn.radioId(other)==0){error(nx,"Enter an NXDN ID from 1 to 65534 or leave blank.");return;}
            if(!name.equals(m.station()))m.saveCall(name);
            SharedPreferences.Editor edit=identity.edit();
            if(!number.isEmpty()&&(!number.equals(radio)||newStation))edit.putString("p25."+name,number);
            else if(number.isEmpty()&&newStation&&!m.login.present())edit.remove("p25."+name);
            if(!other.isEmpty())edit.putString("nxdn."+name,other);
            else if(newStation)edit.remove("nxdn."+name);
            edit.apply();page(2);
        });
    }
    private void network(){
        text("BrandMeister DMR",true);
        forward("Next",()->page(3));
        if(m.login.present()){
            text(LoginInput.sameStation(m.login.identity(),m.station())?"Your BrandMeister login is already saved.":"Review your existing login in Settings → DMR networks.",false);
            return;
        }
        String id=Login.suggestedDmr(m,m.station());
        if(id.isEmpty()){
            text("DMR needs a seven-digit ID. Go back to add it or continue with other modes.",false);
            if(m.p25Id()==0)text("P25 also needs a radio ID before you can connect.",false);
            return;
        }
        text("P25 can use your ID now. For BrandMeister, enter the hotspot security password from SelfCare. Your website password is separate.",false);
        EditText host=field("BrandMeister master","Master hostname",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,"3102.master.brandmeister.network");
        BrandMeisterMaster.attach(m,body,host);
        EditText key=password=field("Hotspot security password","Optional",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD,"");
        text("Next saves the login encrypted on this device. Conduit checks it when you connect. Leave it blank to set up later or use another DMR network.",false);
        forward("Next",()->{
            if(key.length()==0){page(3);return;}
            String server=host.getText().toString().trim();
            if(!LoginInput.host(server)){error(host,"Enter a master hostname without a port.");return;}
            if(key.getText().toString().trim().isEmpty()){error(key,"Enter your hotspot password or clear the field.");return;}
            byte[] secret=key.getText().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String station=m.station();key.getText().clear();key.setEnabled(false);host.setEnabled(false);
            saving=true;next.setText("Saving…");next.setEnabled(false);skip.setEnabled(false);back.setEnabled(false);
            m.worker.execute(()->{
                String sealed=null;
                try{sealed=m.login.seal(station,Integer.parseInt(id),server,secret);}
                catch(Exception ignored){}finally{java.util.Arrays.fill(secret,(byte)0);}
                String record=sealed;
                m.runOnUiThread(()->{
                    if(m.guide!=this||!isShowing())return;
                    saving=false;next.setEnabled(true);skip.setEnabled(true);back.setEnabled(true);next.setText("Next");
                    key.setEnabled(true);host.setEnabled(true);
                    if(record==null||m.login.present()||!m.station().equals(station)){error(key,"Could not save. Try again or leave blank.");return;}
                    m.controls.prefs.edit().putBoolean("phone",m.phone).apply();
                    if(!m.login.save(record)){error(key,"Could not save login. Try again.");return;}
                    page(3);
                });
            });
        });
    }
    private void location(){
        text("Location and compass",true);
        text("Use your phone’s location as you travel, or enter a home grid for a fixed starting point.",false);
        automatic=check("Update my grid from this device",m.localInfo.autoGrid());
        gps=check("Use precise GPS when available",prefs.getBoolean("localGps",false));
        EditText home=field("Home grid  ·  Optional","For example, FM18 or FM18LW",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS,prefs.getString("homeGrid",""));
        CheckBox compass=check("Show the caller compass",prefs.getBoolean("bearing",false));
        text("The compass needs both grids. It shows the direction and distance when a station first speaks.",false);
        CheckBox lookup=check("Look up missing grids with HamDB",prefs.getBoolean("hamdb",true));
        text("HamDB receives the caller’s call sign and returns an approximate location.",false);
        CheckBox metric=check("Show kilometers instead of miles",!prefs.getBoolean("miles",true));
        CheckBox clock=check("Show local time while talking",m.localInfo.enabled());
        weather=check("Include local temperature",m.localInfo.weather());
        text("Weather sends your approximate area to Open-Meteo. Location is used while Conduit is open.",false);
        weather.setOnCheckedChangeListener((v,on)->{if(on)clock.setChecked(true);});
        clock.setOnCheckedChangeListener((v,on)->{if(!on)weather.setChecked(false);});
        gps.setOnCheckedChangeListener((v,on)->{if(on&&!weather.isChecked())automatic.setChecked(true);});
        forward("Next",()->{
            String grid=home.getText().toString().trim().toUpperCase(Locale.ROOT);
            if(!grid.isEmpty()&&!Bearing.valid(grid)){error(home,"Use a four or six character Maidenhead grid.");return;}
            if(compass.isChecked()&&!automatic.isChecked()&&grid.isEmpty()){
                error(home,"Enter a home grid or turn on device location for the compass.");return;
            }
            boolean use=automatic.isChecked()||weather.isChecked();
            boolean precise=use&&gps.isChecked();
            if(use&&!granted(precise?DevicePosition.FINE:DevicePosition.COARSE)){
                if(locationRequested){
                    m.journal.toast("Allow location in Android settings or turn off the location options.");
                    return;
                }
                locationRequested=true;
                m.requestPermissions(precise?new String[]{DevicePosition.COARSE,DevicePosition.FINE}:new String[]{DevicePosition.COARSE},LOCATION);
                return;
            }
            boolean ok=granted(DevicePosition.COARSE);
            prefs.edit().putString("homeGrid",grid).putBoolean("deviceGrid",ok&&automatic.isChecked())
                .putBoolean("localGps",precise&&granted(DevicePosition.FINE)).putBoolean("bearing",compass.isChecked())
                .putBoolean("hamdb",lookup.isChecked()).putBoolean("miles",!metric.isChecked())
                .putBoolean("txClock",clock.isChecked()).putBoolean("txWeather",ok&&weather.isChecked()).apply();
            m.compass.reset();m.compass.reserve();m.localInfo.resume();page(4);
        });
    }
    private boolean granted(String permission){
        return m.checkSelfPermission(permission)==android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
    void locationResult(){
        if(step!=3||!isShowing())return;
        if(!granted(DevicePosition.FINE))gps.setChecked(false);
        if(!granted(DevicePosition.COARSE)){
            automatic.setChecked(false);weather.setChecked(false);
            m.journal.toast("Location off. Enter a home grid or leave the compass off.");
            return;
        }
        if(!granted(DevicePosition.FINE))m.journal.toast("Using approximate location.");
        next.performClick();
    }
    private void audio(){
        text("Sound and controls",true);
        RadioGroup output=new RadioGroup(m);
        String[] routes={"This device","Bluetooth headset","Motorola only"};
        for(String name:routes){
            RadioButton option=new RadioButton(m);
            option.setId(View.generateViewId());option.setText(name);
            option.setTextSize(17);option.setTextColor(m.white);option.setMinHeight(d(48));
            output.addView(option,new RadioGroup.LayoutParams(-1,-2));
        }
        output.check(output.getChildAt(m.headset?1:m.phone?0:2).getId());
        add(output);
        text("Pair headsets in Android first. Bluetooth headset uses call audio. Motorola only requires Kodiak. Both keep audio off the phone speaker.",false);
        CheckBox level=check("Balance incoming voices",m.levelReceived);
        CheckBox talk=check("Always show the talk button",m.controls.displayMode()==1);
        CheckBox listen=check("Listen only",m.listenOnly());
        text("Listen only prevents transmitting. You can change this later in Settings → Push to talk.",false);
        text("For larger text and controls, use Interface size at the top of Settings.",false);
        forward("Review",()->{
            prefs.edit().putBoolean("listenOnly",listen.isChecked()).apply();
            m.levelReceived=level.isChecked();
            m.rx.levelPlayback=m.levelReceived;
            m.getSharedPreferences("audio",0).edit().putBoolean("levelReceived",m.levelReceived).apply();
            if(talk.isChecked()!=(m.controls.displayMode()==1))
                m.getSharedPreferences("display",0).edit().putInt("ptt",talk.isChecked()?1:0).apply();
            int chosen=output.getCheckedRadioButtonId();
            m.selectAudio(chosen!=output.getChildAt(2).getId(),chosen==output.getChildAt(1).getId());
            m.controls.prefs.edit().putBoolean("phone",m.phone).apply();
            page(5);
        });
    }
    private void review(){
        text("Your station  ·  "+m.station(),true);
        text("D-STAR, System Fusion and M17 use your call sign.",false);
        text(m.p25Id()==0?"DMR and P25 need a radio ID.":"P25 radio ID  ·  "+m.p25Id(),false);
        text(LoginInput.sameStation(m.login.identity(),m.station())?"BrandMeister login saved. Connect from Home to check it.":"For DMR, add a login in Settings → DMR networks.",false);
        text(m.nxdnId()==0?"NXDN  ·  Listen only until you add an NXDN ID":"NXDN ID  ·  "+m.nxdnId(),false);
        text(m.audioLabel()+(m.listenOnly()?"  ·  Listen only":""),false);
        if(m.localInfo.autoGrid()||m.localInfo.weather()){
            if(m.localInfo.locationOn())text("Device location enabled",false);
            else add(button("Turn on Android Location",false,()->{
                try{m.startActivity(new android.content.Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS));}
                catch(android.content.ActivityNotFoundException|SecurityException unavailable){m.journal.toast("Open Android settings and turn on Location.");}
            }));
        }
        if(prefs.getBoolean("bearing",false))text("Caller compass on  ·  "+(m.localInfo.autoGrid()?"Device grid":m.localInfo.origin()),false);
        text(m.allowed()?"Choose a favorite on Home and tap Connect when ready.":"On Home, tap Allow microphone to enable voice. Choose a favorite and tap Connect when ready.",false);
        if(!m.journal.companion()&&!m.audioStopped){
            text("Set your mic level offline. Speak for five seconds at your usual distance. Conduit will set all transmit gains for peaks near −15 dBFS. Skip to keep existing levels or the −12 dB default.",false);
            add(button("Skip mic test and go to Home",false,this::finishGuide));
            forward("Test mic and set gain",()->{
                finishGuide();m.enterAudioTest(true);
                if(!m.allowed())m.askMic();
            });
        }else forward("Go to Home",this::finishGuide);
    }
}
