package local.relay.voice;
import android.app.*;
import android.os.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.view.*;
import android.widget.*;
import android.util.Log;
import android.content.pm.PackageManager;
import java.util.concurrent.*;
import java.util.Arrays;

public class Main extends Activity{
    BleButton ble=new BleButton(this);
    static{System.loadLibrary("relay");}
    static native short[] render(short[] raw,int mode);
    static native short[] decode(byte[] data);
    static native long newDecoder();
    static native long starDecoder();
    static native void freeStar(long decoder);
    static native short[] starFrame(long decoder,byte[] data);
    static native void freeDecoder(long decoder);
    static native short[] chunk(long decoder,byte[] data);
    PairScanner scanner;
    StartupGuide guide;
    DeviceSync deviceSync;
    void interruptDeviceSync(){
        if(deviceSync!=null)deviceSync.interrupt();
    }
    WrlPage wrlScan;
    DigiPage digiScan;
    Journal journal;
    final TransmitInfo localInfo=new TransmitInfo(this);
    Compass compass;
    Groups groups;
    Dial dial;
    Incoming rx;
    RadioMeter meter;
    boolean switching,visible;
    Button minus,plus,favorites,mute;
    LinearLayout versions;
    Master master;
    final CallPause calls=new CallPause(this);
    NetworkWatch watch=new NetworkWatch(this,Pocket::pathPower);
    // Pocket and the active single-task activity share the main thread and process.
    void stopFromNotification(){
        audioStopped=true;
        stop(true); // Pocket owns this notification command and stops itself.
        message("Conduit stopped • Settings → Sound to restart");
    }
    Button reflect;
    boolean star(){return master!=null&&master.star!=null;}
    int displayDestination(){
        // A login from Settings can target a different network from the saved favorite.
        return Handoff.display(groups.selected,master!=null&&!star()&&master.el==null&&master.iax==null&&master.m17==null&&master.nxdn==null&&master.p25==null&&master.ysf==null&&!echo.session()&&!online&&!switching,master==null?0:master.tg);
    }
    private static final String CHECKING_STATION="PTT paused • Waiting for station";
    private boolean receiveOnly(){
        return master==null||master.listenOnly||reflectorReadOnly()||journal.companion();
    }
    boolean checkingStation(){
        return online&&!switching&&!receiveOnly()&&!echo.active&&master.checkingRoute();
    }
    void transmitPathChanged(){
        boolean talking=echo.pathChanged();
        // During destruction Pocket is about to claim the session. Updating
        // the outgoing screen here would release the service wake lock.
        if(!foreground||isDestroyed()||isFinishing())return;
        if(talking)rx.resume();
        refreshPathStatus();
    }
    void refreshPathStatus(){
        if(!foreground||isDestroyed()||isFinishing())return;
        notice();
        if(!switching&&!calls.active&&!rx.muted&&rx.playing==null)
            message(listeningStatus());
        else update();
    }
    // A call or incoming burst may finish before the data block clears.
    // Recompute the current reason when returning to the idle display.
    String listeningStatus(){
        if(online&&!switching&&!echo.active){
            String hold=watch.transmitHold();
            if(hold!=null)return (receiveOnly()?"":"PTT paused • ")+hold;
            if(checkingStation())return CHECKING_STATION;
        }
        return rx.listeningStatus(echo.session()?echo.testStatus():idleDestination());
    }
    private String idleDestination(){
        if(master!=null&&master.el!=null&&!master.el.remote.isEmpty())return "Listening • "+master.el.remote;
        // The compact selector already names the destination above the status.
        if(master!=null&&master.tgif!=null)return compactRadio?"Local filter":Tgif.status(master.tg);
        if(compactRadio)return "Listening";
        return "Listening • "+currentName();
    }
    String currentName(){
        if(master!=null&&(master.nxdn!=null||master.p25!=null||master.ysf!=null||master.m17!=null)||star()||echo.session())return master.target();
        int n=displayDestination();
        return groups.names.containsKey(n)?groups.title(n):Destination.target(n);
    }
    boolean serviceBlocked;
    long serviceEpoch;
    void serviceUnavailable(){
        if(licenseSetup||!ready||isDestroyed()||isFinishing()||Side.current.get()!=this)return;
        serviceBlocked=audioStopped=true;diagnostic=false;
        stop();
        update();
    }
    final AudioAction audioAction=new AudioAction();
    private boolean signingOut(){
        return master!=null&&master.el!=null&&master.el.signingOut(switching,watch.waiting());
    }
    boolean canEndPtt(){
        return ready&&online&&master!=null&&!master.cancelled&&echo.active&&!switching&&!signingOut();
    }
    void endPtt(){
        if(!canEndPtt())return;
        // Invalidate the capture worker and its delayed callbacks. Keep the
        // physical edge latched until release, even if a button repeats.
        cancel();
        message("Transmission stopped • release PTT");
        rx.resume();
    }
    boolean audioActionAllowed(){
        return ready&&online&&master!=null&&!master.cancelled&&!switching&&!calls.active&&!echo.active
            &&!echo.session()&&!journal.companion()&&!held&&!dial.active&&!watch.waiting()&&!signingOut();
    }
    void changeMute(){
        if(echo.active)return;
        echo.reset();rx.toggle();notice();
    }
    void notice(){
        if(!ready)return;
        long epoch=++serviceEpoch;
        boolean accepted=Pocket.start(this,noticeRequest());
        // Finish the caller's UI transition before releasing the session.
        if(!accepted)new android.os.Handler(getMainLooper()).post(()->{
            if(epoch==serviceEpoch)serviceUnavailable();
        });
    }
    private String lastPlayback;
    private String playbackNotice(){
        if(signingOut())return EchoLink.Stage.ENDING.label;
        return NotificationText.playback(rx.playing!=null,rx.replaying,echo.session(),echo.waiting);
    }
    android.content.Intent noticeRequest(){
        lastPlayback=playbackNotice();
        boolean closing=signingOut();
        boolean live=online&&!closing&&!calls.active&&!switching&&!watch.waiting()&&!echo.active;
        String reason=live?watch.transmitHold():null;
        if(reason==null&&live&&checkingStation())reason="Waiting for station";
        String stateName=closing?EchoLink.Stage.ENDING.label:calls.active?calls.reason():switching?"Switching":watch.waiting()?watch.notificationStatus():
            online?(echo.active?echo.pressStatus():rx.muted?"Muted":rx.outputStatus(lastPlayback)):
            master!=null?"Connecting":"Local";
        android.content.Intent request=new android.content.Intent(this,Pocket.class)
            .putExtra("phone",phone||journal.companion())
            .putExtra("status",NotificationText.routeStatus(stateName,reason,receiveOnly()))
            .putExtra("routeReason",reason)
            .putExtra("test",echo.session());
        if(journal.prefs.getBoolean(NotificationText.SHOW,true))
            request.putExtra("group",switching?groups.title(dial.preview):currentName());
        if(audioActionAllowed())
            request.putExtra("audioAction",audioAction.offer(master,master.tg,rx.muted)).putExtra("mute",!rx.muted);
        else audioAction.clear();
        if(canEndPtt())request.putExtra("endPtt",echo.offerStop(master));
        return request;
    }
    boolean online;
    // phone selects local controls (screen, device keys, AINA) instead of Kodiak.
    volatile boolean phone,headset;
    boolean builtIn(){return phone&&!headset;}
    String audioLabel(){return headset?"Bluetooth headset":phone?"This device":"Motorola only";}
    Controls controls;
    Button talk,route;
    TabPage.Host tabs;
    public boolean dispatchKeyEvent(KeyEvent e){
        if(tabs!=null&&tabs.top()!=null){
            // Settings may need the same edge for key assignment. Keep
            // Android's normal menu handling for navigation and volume.
            boolean handled=tabs.top().dispatchKeyEvent(e);
            if(controls!=null)controls.tabKey(e);
            return handled||super.dispatchKeyEvent(e);
        }
        return controls!=null&&controls.key(e)||super.dispatchKeyEvent(e);
    }
    public void onWindowFocusChanged(boolean focus){
        super.onWindowFocusChanged(focus);
        if(tabs!=null&&tabs.top()!=null)tabs.top().onWindowFocusChanged(focus);
        // Retire touches and mapped key presses that began while a call or another window
        // covered Home and were not dispatched until focus returned.
        if(focus&&controls!=null)controls.windowBoundary();
        if(!focus&&controls!=null){
            controls.blur();
            if(dial!=null&&controls.menu())dial.cancelGesture();
        }
    }
    volatile int boost;
    volatile boolean levelReceived;
    String gainTitle(){return boost==0?"Off":"+"+Speaker.DB[boost]+" dB";}
    void preferences(){
        if(held||dial.active||form!=null||!controls.owner.isEmpty())return;
        journal.openPage(SettingsPage.HOME);
    }
    boolean diagnostic;
    int comparisonGeneration=-1;
    boolean comparing(){
        return diagnostic&&master==null&&clips!=null&&busy&&generation==comparisonGeneration;
    }
    boolean canCompare(){
        return !calls.active&&diagnostic&&master==null&&!held&&!dial.active&&!switching&&!journal.companion()
            &&(!busy||comparing())&&(clips==null||ready);
    }
    LinearLayout records,selector,connectRow,playbackRow,controlRow,radioInfo,radioNav;
    boolean compactRadio,singleControlRow;
    static boolean fitsControlRow(android.content.res.Configuration screen){
        return screen.screenWidthDp>=Math.max(340,340*screen.fontScale);
    }
    void leaveTest(){
        diagnostic=false;clips=null;
        if(busy)cancel();
        message("Select a favorite to connect");
    }
    @Override public void onBackPressed(){
        if(licenseSetup){finish();return;}
        if(tabs!=null&&tabs.top()!=null){tabs.top().onBackPressed();return;}
        if(diagnostic){leaveTest();return;}
        // A non-launcher entry (for example a hardware shortcut) can finish
        // even a root activity on Back. Keep the session owner in its task.
        if(ready&&Pocket.running()&&(master!=null||joining!=null||watch.waiting())){
            if(!moveTaskToBack(true))message("Use Disconnect to leave this session");
            return;
        }
        super.onBackPressed();
    }
    void companionMode(){
        if(master!=null||busy||held||switching||diagnostic){journal.toast("Disconnect and exit audio tests first");return;}
        boolean enable=!journal.companion();
        stop();journal.prefs.edit().putBoolean("companion",enable).apply();
        if(!audioStopped&&allowed())listen();else update();
    }
    void selectAudio(boolean device){selectAudio(device,device&&headset);}
    void selectAudio(boolean device,boolean bluetooth){
        if(bluetooth&&!device)return;
        if(phone==device&&headset==bluetooth)return;
        boolean stayStopped=audioStopped;
        stop(false,phone&&device&&!stayStopped&&ready&&allowed()&&!journal.companion());
        handsetRetry.reset();
        headset=bluetooth;phone=device;controls.prefs.edit().putBoolean("phone",device).putBoolean("voiceHeadset",bluetooth).apply();
        setVolumeControlStream(builtIn()?android.media.AudioManager.STREAM_MUSIC:android.media.AudioManager.STREAM_VOICE_CALL);
        if(stayStopped)message("Audio off • Settings → Sound");
        else if(allowed())listen();else message("Allow microphone to begin");
    }
    Login login,tgifLogin;
    boolean audioStopped,nearbyPending;
    HandsetIssue handsetIssue;
    // Main thread only. Keep the retry budget when Android replaces Home.
    static final HandsetIssue.Retry handsetRetry=new HandsetIssue.Retry();
    final java.util.EnumMap<Destination.Network,Login> logins=new java.util.EnumMap<>(Destination.Network.class);
    Login loginFor(int n){return logins.get(Destination.network(n));}
    Master joining;
    private Runnable joinDeadline;
    long joinUntil;
    void scheduleJoin(long until){
        joinUntil=until;
        joinDeadline=()->{
            Master pending=joining;
            if(pending==null)return;
            pending.disconnect();
            pending.listener.failed("Destination timed out");
        };
        watch.scheduleSwitch(until,joinDeadline);
    }
    void releasePending(){
        if(joinDeadline!=null)watch.cancelSwitchTimeout();
        joinDeadline=null;joinUntil=0;joining=null;
    }
    String callSign="";
    String station(){return callSign;}
    void saveCall(String value){
        if(!value.equals(callSign))QrzJob.disable(this);
        callSign=value;
        if(journal!=null&&historyBox!=null)drawHistory();
        getSharedPreferences("identity",0).edit().putString("call",value).apply();
        getSharedPreferences("dplus",0).edit().remove("call").apply();
    }
    void identity(){
        if(master!=null){message("Disconnect before changing your call sign");return;}
        if(form!=null||held||switching||dial.active)return;
        ScrollView scroll=new ScrollView(this);
        LinearLayout panel=box(false);panel.setPadding(dp(18),dp(18),dp(18),dp(18));
        panel.setBackground(shape(card,22));scroll.addView(panel);
        TextView title=label("Station call sign",21,white);title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.START);title.setAccessibilityHeading(true);panel.addView(title,-1,-2);
        EditText input=field(panel,"Call sign",android.text.InputType.TYPE_CLASS_TEXT|
            android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setId(View.generateViewId());title.setLabelFor(input.getId());input.setTextColor(white);
        input.setHintTextColor(muted);input.setTextSize(20);input.setText(station());input.setSelectAllOnFocus(true);
        input.setBackground(shape(base,13));input.setPadding(dp(12),dp(9),dp(12),dp(9));
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        ((LinearLayout.LayoutParams)input.getLayoutParams()).topMargin=dp(12);
        TextView note=label("Used for DMR, D-STAR, M17, System Fusion, P25 and NXDN.",15,muted);
        note.setGravity(Gravity.START);note.setPadding(0,dp(9),0,dp(10));
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);panel.addView(note,-1,-2);
        boolean warnUpload=!station().isEmpty()&&QrzJob.enabled(this,station());
        boolean warnLogin=logins.values().stream().anyMatch(Login::present);
        if(warnLogin){
            TextView info=label("Saved network logins only work with their original call sign. You can switch back or replace them in Settings.",15,0xffffc183);
            info.setGravity(Gravity.START);info.setPadding(0,0,0,dp(12));panel.addView(info,-1,-2);
        }
        if(warnUpload){
            TextView warning=label("Changing your call sign turns off automatic QRZ uploads.",15,0xffffc183);
            warning.setGravity(Gravity.START);warning.setPadding(0,0,0,dp(12));panel.addView(warning,-1,-2);
        }
        Button save=button("Save call sign",mint,base),cancel=button("Cancel",card,white);
        for(Button action:new Button[]{save,cancel}){
            action.setMinHeight(dp(50));action.setMinimumHeight(dp(50));action.setPadding(dp(7),dp(8),dp(7),dp(8));
            panel.addView(action,-1,-2);
        }
        AlertDialog dialog=new AlertDialog.Builder(this).setView(scroll).create();
        form=dialog;dialog.setOnDismissListener(d->{if(form==dialog)form=null;});
        cancel.setOnClickListener(v->dialog.dismiss());
        save.setOnClickListener(v->{
            String value=SetupStep.call(input.getText().toString());
            if(value.isEmpty()){
                note.setText("Use 3 to 7 letters and digits. Include at least one of each.");
                note.setTextColor(0xffffc183);input.requestFocus();input.selectAll();
                getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(input.getWindowToken(),0);
                scroll.scrollTo(0,0);return;
            }
            if(master!=null||held||switching||dial.active){journal.toast("Wait until disconnected to change your call sign");return;}
            saveCall(value);dialog.dismiss();message("Station saved");
        });
        input.setOnEditorActionListener((v,id,e)->{
            if(id!=android.view.inputmethod.EditorInfo.IME_ACTION_DONE)return false;
            if(warnUpload||warnLogin){
                getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(input.getWindowToken(),0);
                scroll.post(()->scroll.fullScroll(View.FOCUS_DOWN));
            }else save.performClick();
            return true;
        });
        Window window=dialog.getWindow();window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();window.setLayout(Math.min(dp(440),getResources().getDisplayMetrics().widthPixels-dp(24)),-2);
        input.requestFocus();
    }
    volatile M17Hosts m17Hosts;
    M17Hosts.Entry m17Entry(int n){
        // An activity restored by Pocket may still be reading its assets.
        // Only reuse the active session's own listing for an exact retry.
        if(master!=null&&master.m17!=null&&master.tg==n&&!switching&&watch.connecting())
            return master.m17.entry;
        M17Hosts hosts=m17Hosts;
        return hosts==null?null:hosts.entries.get(Destination.ref(n));
    }
    String checkModule(int n){
        if(!Destination.m17(n))return "";
        String ref=Destination.ref(n);
        M17Hosts.Entry entry=m17Entry(n);
        if(entry==null)return m17Hosts==null?"M17 directory unavailable":"Reflector missing from the M17 directory";
        return entry.offers(Destination.module(n))?"":"Available modules for "+ref+" · "+entry.modules;
    }
    int nxdnId(){return Nxdn.radioId(getSharedPreferences("identity",0).getString("nxdn."+station(),""));}
    int p25Id(){return Login.radioId(this,station());}
    String iaxRecord(int n){return Destination.echoLink(n)?EchoSetup.record(this):Destination.node(n)?NodeRegistry.record(this,station()):Destination.asl(n)?AslPortal.record(this,station()):IaxSetup.record(this,n);}
    void connectStar(int n){
        if(Destination.echoLink(n)){
            try{EchoSetup.connect(this,n);}
            catch(Exception e){
                if(switching||master!=null)throw new IllegalArgumentException("Check EchoLink login");
                message("Set up EchoLink in Settings");
                if(visible)EchoSetup.show(this,()->message("EchoLink saved • tap Connect"));
            }
            return;
        }
        if(Destination.node(n)){
            String sealed=iaxRecord(n),source=NodeRegistry.number(sealed);
            if(source.isEmpty()||source.equals(Destination.target(n).substring(5))){
                if(switching||master!=null)throw new IllegalArgumentException("Check local node");
                message(source.isEmpty()?"Set up your AllStarLink node":"Choose a different destination node");
                if(source.isEmpty()&&visible)NodeSetup.show(this,()->message("Node login saved • tap Connect"));
                return;
            }
            IaxNode route=new IaxNode(n,new NodeRegistry(this,sealed));
            join(station(),0,route.host,n,null,false,false,Destination.target(n),sealed,route);
            return;
        }
        if(Destination.asl(n)){
            String sealed=iaxRecord(n);
            if(sealed.isEmpty()){
                if(switching||master!=null)throw new IllegalArgumentException("Set up AllStarLink");
                message("Set up AllStarLink in Settings");
                if(visible)AslSetup.show(this,()->message("Login saved • tap Connect"));
                return;
            }
            IaxNode route=new IaxNode(n,new AslPortal(getApplicationContext(),sealed));
            join(station(),0,route.host,n,null,false,false,Destination.target(n),sealed,route);
            return;
        }
        if(Destination.iax(n)){
            try{IaxSetup.connect(this,n);}
            catch(Exception failure){
                if(switching||master!=null)throw new IllegalArgumentException("Check IAX login");
                message("Set up "+Destination.target(n)+" in Settings");
                if(visible)IaxSetup.show(this,n,()->message("IAX login saved • tap Connect"));
            }
            return;
        }
        if(Destination.nxdn(n)){
            join(station(),nxdnId(),"",n,null,false,false,Destination.target(n));
            return;
        }
        if(Destination.p25(n)){
            int id=p25Id();
            if(id==0){
                if(switching)throw new IllegalArgumentException("Set your P25 ID");
                message("Set your P25 ID in Settings");
                if(master==null&&visible)P25Setup.show(this,()->message("P25 ID saved • tap Connect"));
                return;
            }
            join(station(),id,"",n,null,false,false,Destination.target(n));
            return;
        }
        if(Destination.ysf(n)){
            join(station(),0,"",n,null,false,false,Destination.target(n));
            return;
        }
        if(Destination.m17(n)){
            String problem=checkModule(n);
            if(!problem.isEmpty()){
                if(switching)throw new IllegalArgumentException(problem);
                message(problem);return;
            }
            M17Hosts.Entry entry=m17Entry(n);
            join(station(),0,entry.host,n,null,false,false,entry.ref);
            return;
        }
        String ref=Destination.ref(n);
        join(station(),0,Destination.host(n),Destination.module(n),null,false,false,ref);
    }
    void cancelReplacement(){
        Handoff.Cancel action=Handoff.cancellation(master,joining,online,switching);
        if(action==Handoff.Cancel.NONE)return;
        if(action==Handoff.Cancel.OFFLINE){
            dial.abort();disconnect();message("Connection cancelled • Offline");return;
        }
        Master pending=joining;
        releasePending();switching=false;
        pending.disconnect();dial.abort();
        if(watch.resumePrevious(calls))return;
        notice();
        message(calls.active?calls.reason():"Still listening • "+currentName());
        if(!calls.active)rx.resume();
    }
    void changeNetwork(int n){
        switching=true;
        try{
            if(n<0)connectStar(n);
            else loginFor(n).connect(this,false,n);
        }catch(Login.StationMismatch|Destination.OwnId e){
            switching=false;notice();dial.failed(e.getMessage());
        }catch(Exception e){switching=false;notice();dial.failed(Destination.echoLink(n)?"Check Settings → EchoLink":Destination.node(n)?"Check Settings → AllStarLink Node":Destination.asl(n)?"Check Settings → AllStarLink":Destination.iax(n)?"Check Settings → IAX Direct":Destination.nxdn(n)?"Check NXDN talkgroup":Destination.p25(n)?"Check Settings → Call sign & radio IDs → DMR & P25 radio ID":Destination.ysf(n)?"Check YSF reflector":Destination.m17(n)?"Check M17 reflector and module":n<0?"Check D-STAR destination":"Check Settings → DMR networks → "+Destination.network(n).label);}
    }
    Parrot echo=new Parrot(this);
    Button test;
    Button account;
    Button network,cancelSwitch,tryProxy;
    void askEchoProxy(Master current){
        if(current==null||current.el==null||!current.el.offersProxy()||form!=null)return;
        Dialog dialog=new Dialog(this,android.R.style.Theme_Material_Dialog_NoActionBar);
        ScrollView scroll=new ScrollView(this);
        LinearLayout body=box(false);
        body.setPadding(dp(18),dp(16),dp(18),dp(16));
        body.setBackground(shape(card,20));
        scroll.addView(body);
        TextView title=label("Try your EchoLink proxy?",20,white);
        title.setAccessibilityHeading(true);
        body.addView(title,-1,-2);
        TextView info=label("A quiet node can be normal. This disconnects and calls "+current.target()+
                " again through your trusted proxy. Your route stays on Automatic.",16,white);
        info.setPadding(0,dp(12),0,dp(16));body.addView(info,-1,-2);
        Button retry=button("Reconnect via proxy",mint,base);
        retry.setOnClickListener(v->{
            if(form!=dialog)return;
            dialog.dismiss();
            if(held||busy||dial.active||rx.playing!=null||!watch.tryEchoProxy(current))
                journal.toast("Wait for an idle direct EchoLink connection");
        });
        Button cancel=button("Stay connected",card,mint);
        cancel.setOnClickListener(v->dialog.dismiss());
        for(Button b:new Button[]{retry,cancel}){b.setMinHeight(dp(50));body.addView(b,-1,-2);}
        dialog.setContentView(scroll);dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        form=dialog;dialog.setOnDismissListener(d->{if(form==dialog)form=null;});
        dialog.show();dialog.getWindow().setLayout(Math.min(dp(416),getResources().getDisplayMetrics().widthPixels-dp(24)),-2);
    }
    TextView badge,modeLabel,recording,identityLine;
    LinearLayout historyBox,hero;
    Button shortcuts,helpButton,goTo;
    final Heard history=new Heard();
    void drawHistory(){
        historyBox.removeAllViews();
        if(history.rows.isEmpty())return;
        LinearLayout historyHeader=box(true);
        TextView title=label("RECENTLY HEARD   /   UTC",12,muted);
        title.setGravity(Gravity.START);title.setLetterSpacing(.07f);
        historyHeader.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        historyHeader.addView(label("View all  ›",14,mint),-2,-2);
        historyHeader.setMinimumHeight(dp(32));historyHeader.setFocusable(true);
        historyHeader.setContentDescription("Search recently heard stations this session");
        historyHeader.setOnClickListener(v->RadioPages.open(this,RadioPages.HEARD));
        historyBox.addView(historyHeader,-1,-2);
        for(Heard.Entry entry:history.rows.subList(0,Math.min(3,history.rows.size()))){
            LinearLayout row=box(true);
            String whoLabel=journal.heardLabel(entry);
            TextView who=label(whoLabel,16,white);who.setTypeface(Typeface.DEFAULT_BOLD);
            who.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            // Keep the call sign first. A long first name should not displace the next caller.
            if(singleControlRow){
                who.setMaxLines(1);
                who.setEllipsize(android.text.TextUtils.TruncateAt.END);
            }
            row.addView(who,new LinearLayout.LayoutParams(0,-2,singleControlRow?1.6f:1));
            row.addView(label(entry.target,14,muted),new LinearLayout.LayoutParams(0,-2,1));
            row.addView(label(Contact.utc(entry.time,"HH:mm"),14,muted),dp(54),-2);
            StationHistory.Summary saved=journal.history.find(station(),journal.heardCall(entry));
            LinearLayout item=box(false);item.setMinimumHeight(dp(saved==null?32:48));item.setPadding(dp(10),dp(4),dp(10),dp(4));
            item.setBackground(shape(card,12));item.addView(row,-1,-2);
            if(saved!=null){
                String recap=saved.count+" saved   ·   Last "+Contact.utc(saved.latest,"MMM d, yyyy")+"   ›";
                TextView line=label(recap,14,mint);line.setGravity(Gravity.START);
                item.addView(line,-1,-2);item.setFocusable(true);
                item.setContentDescription("Open saved contacts with "+whoLabel+", "+recap);
                item.setOnClickListener(v->journal.home(journal.heardCall(entry)));
            }
            String call=journal.heardCall(entry);
            if(Contact.valid(call)){
                if(saved==null)item.setOnClickListener(v->journal.preferred.edit(call,null));
                else item.setOnLongClickListener(v->{journal.preferred.edit(call,null);return true;});
                item.setTooltipText(saved==null?"Set preferred name":"Hold to edit preferred name");
            }
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=dp(4);
            historyBox.addView(item,lp);
        }
    }
    void fit(TextView v,int min,int max){
        v.setAutoSizeTextTypeUniformWithConfiguration(min,max,1,android.util.TypedValue.COMPLEX_UNIT_SP);
    }
    boolean reflectorReadOnly(){
        return online&&star()&&master.star.serverReadOnly;
    }
    void favoriteLabel(){
        if(echo.session()){
            favorites.setText("Parrot  ·  9990");
            favorites.setContentDescription("Private echo. Parrot 9990");
            return;
        }
        int n=dial.phase()==Handoff.Phase.CURRENT?displayDestination():dial.preview;
        if(!groups.numbers.contains(groups.selected)){
            int cursor=dial.arrows?dial.preview:groups.selected;
            minus.setContentDescription("Previous. "+groups.title(groups.step(cursor,-1)));
            plus.setContentDescription("Next. "+groups.title(groups.step(cursor,1)));
        }else{
            minus.setContentDescription("Previous favorite");
            plus.setContentDescription("Next favorite");
        }
        String target=Destination.target(n);
        String name=n>0?groups.names.get(n):null;
        if(name!=null)name=name.trim().replaceAll("\\s+"," ");
        boolean named=name!=null&&!name.isEmpty()&&!name.equalsIgnoreCase(target);
        String full=named?name+"  ·  "+target:target;
        String arrow=" ▾";
        String label=full+arrow;
        int width=favorites.getWidth()-favorites.getCompoundPaddingLeft()-favorites.getCompoundPaddingRight();
        if(named&&width>dp(8)){
            android.text.TextPaint paint=new android.text.TextPaint(favorites.getPaint());
            paint.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                14,getResources().getDisplayMetrics()));
            if(paint.measureText(label)>width){
                // Keep the destination number intact even for very long aliases.
                paint.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                    10,getResources().getDisplayMetrics()));
                String bottom=target+arrow;
                if(paint.measureText(bottom)>width-dp(4))bottom=Destination.number(n)+arrow;
                CharSequence shortName=android.text.TextUtils.ellipsize(name,paint,width-dp(6),android.text.TextUtils.TruncateAt.END);
                label=shortName+"\n"+bottom;
            }
        }
        int lines=label.indexOf('\n')<0?1:2;
        if(favorites.getMaxLines()!=lines)favorites.setMaxLines(lines);
        if(!label.contentEquals(favorites.getText()))favorites.setText(label);
        favorites.setContentDescription("Choose favorite. "+modeLabel.getText()+". "+full);
    }
    void toggleP25Noise(){
        rx.p25Noise=!rx.p25Noise;
        getSharedPreferences("audio",0).edit().putBoolean("p25Noise",rx.p25Noise).apply();
    }
    void radioFace(boolean net){
        Handoff.Phase phase=dial.phase();
        boolean current=phase==Handoff.Phase.CURRENT;
        int n=current?displayDestination():dial.preview;
        boolean ref=current&&net?star():n<0;
        int color=ref?0xff9fcaff:Destination.homebrew(n)?0xffffc183:mint;
        String family=Destination.echoLink(n)?"EchoLink  ·  "+(master!=null&&master.el!=null&&master.el.proxy?"Proxy":"GSM"):Destination.node(n)?"AllStarLink  ·  Node Mode":Destination.asl(n)?"AllStarLink  ·  AppAuth":Destination.iax(n)?"IAX Direct  ·  "+(master!=null&&master.tg==n&&master.iax!=null&&master.iax.format==IaxCodec.GSM?"GSM":"G.711"):Destination.nxdn(n)?"NXDN  ·  AMBE+2":Destination.p25(n)?(rx.p25Noise?"P25  ·  Noise reduction on":"P25  ·  Noise reduction off"):Destination.ysf(n)?"System Fusion  ·  DN":Destination.m17(n)?"M17  ·  Codec2":Destination.xrf(n)?"D-STAR  ·  XRF listen only":ref?"D-STAR":Destination.homebrew(n)?Destination.network(n).label+"  ·  DMR":"BrandMeister DMR";
        boolean idle=compactRadio&&!net&&!diagnostic&&!busy&&ready&&!held&&!switching&&!dial.active
            &&!station().isEmpty()&&!journal.companion()&&SetupStep.idleMessage(status.getText().toString());
        if(current&&net&&master!=null&&master.iax!=null&&master.tg==n&&master.iax.hamvoip)
            family=Destination.node(n)?"HamVOIP  ·  Node Mode":"HamVOIP  ·  AppAuth";
        if(current&&reflectorReadOnly())family="D-STAR  ·  Reflector RX only";
        if(idle&&Destination.xrf(n))family="D-STAR  ·  XRF";
        if(idle&&Destination.homebrew(n))family=Destination.network(n).label;
        modeLabel.setText(diagnostic?"LOCAL AUDIO TEST":echo.session()?"PRIVATE ECHO":(phase==Handoff.Phase.PREVIEW?"Preview   ·   ":"")+family);
        modeLabel.setTextColor(color);
        boolean p25Control=current&&!diagnostic&&!echo.session()&&Destination.p25(n);
        modeLabel.setOnClickListener(p25Control?v->{toggleP25Noise();radioFace(net);}:null);
        modeLabel.setClickable(p25Control);
        identityLine.setText(station().isEmpty()?"Station setup":station());
        if(!echo.active){
            hint.setBackgroundColor(base);hint.setTextColor(muted);
        }
        state.setText(journal.companion()?"Silent companion":headset?(ready?"Bluetooth headset only":"Headset audio off"):phone?(ready?deviceAudioLabel:"Device audio off"):ready?"Motorola connected":link!=null?"Waiting for Kodiak":"Motorola offline");
        if(!journal.companion()&&!ready&&allowed()&&link==null)state.setText(audioStopped?audioLabel():"Audio off  ·  Settings → Sound");
        state.setTextColor(ready?muted:0xffffc183);
        int ink=echo.active?0xffffa98d:net&&online?color:net?0xffffc183:muted;
        badge.setTextColor(ink);badge.setBackground(shape((ink&0xffffff)|0x21000000,14));
        shortcuts.setEnabled(!diagnostic&&favorites.isEnabled());
        goTo.setEnabled(shortcuts.isEnabled()&&!echo.session());
        goTo.setAlpha(goTo.isEnabled()?1:.45f);
        shortcuts.setAlpha(shortcuts.isEnabled()?1:.45f);
        helpButton.setEnabled(!held&&!dial.active);
        network.setBackground(shape(net?0xff33262d:color,16));
        network.setTextColor(net?0xffffb6ad:base);
        historyBox.setVisibility(diagnostic||history.rows.isEmpty()?View.GONE:View.VISIBLE);

        if(!diagnostic&&!net&&Destination.nxdn(n)&&nxdnId()==0)hint.setText("Listen only  ·  Set NXDN ID in Settings for PTT");
        else if(!diagnostic&&!net&&listenOnly())hint.setText("Listen only  ·  Network PTT locked");
        if(!diagnostic&&!net&&!busy&&ready&&!journal.companion()&&(status.getText().toString().startsWith("Selected • ")||status.getText().toString().equals("Choose a favorite and connect")))
            status.setText("Ready to connect");
        if(journal.companion())hint.setText("Radio companion   ·   Silent   ·   PTT off");
        if(idle)status.setText(SetupStep.offlineStatus(n,listenOnly()||Destination.nxdn(n)&&nxdnId()==0));
        hint.setVisibility(idle||!allowed()&&!net?View.GONE:View.VISIBLE);
    }
    boolean licenseSetup;
    Dialog form;
    RadioPages panel;
    ExecutorService worker=Executors.newSingleThreadExecutor();
    final String[] labels={"Original","Filtered","D-STAR","DMR","M17 3200","M17 1600","YSF DN","P25","IAX","EchoLink","AllStar","NXDN"};
    final Button[] choices=new Button[labels.length];
    private final Button[] m17Styles=new Button[2];
    private LinearLayout m17Options;
    private boolean testLighter;
    private boolean m17Test(int choice){return choice==4||choice==5;}
    int testEQ;
    private boolean autoSetup,autoSaved;
    private Button equalizer,autoGain;
    private CheckBox previewGain;
    private TextView levelAdvice;
    private MicSetup measurement;
    void changeEQ(int eq){
        if(!canCompare())return;
        if(busy)cancel();
        previewGain.setChecked(false);
        testEQ=eq;measurement=null;autoSaved=false;
        if(clips==null){update();return;}
        int g=++generation;
        short[] raw=clips[0];
        busy=true;message("Checking peak level…");
        worker.execute(()->{
            MicSetup result;
            try{result=MicSetup.measure(raw,eq,()->g==generation);}
            catch(RuntimeException e){post(g,()->{busy=false;message("Try another recording");});return;}
            post(g,()->{busy=false;measurement=result;message("Tap a mode to preview");});
        });
    }
    void enterAudioTest(){enterAudioTest(false);}
    void enterAudioTest(boolean setup){
        if(master!=null||joining!=null||held||busy||journal.companion())return;
        if(audioStopped){journal.toast("Start audio in Settings → Sound first");return;}
        previewGain.setChecked(false);
        testEQ=MicSetup.profile(this);autoSetup=setup;autoSaved=false;measurement=null;
        clips=null;filteredMode=1;filteredDb=TxGain.DMR.read(this);
        if(setup)mode=0;
        testLighter=rx.lighterM17;
        diagnostic=true;
        message("Ready to record");
    }
    final int base=0xff09121a,card=0xff142532,mint=0xff67efc3,white=0xffeef7fa,muted=0xffaabfce;
    volatile String address;
    volatile int generation;
    volatile boolean held;
    boolean foreground,busy,ready;
    int mode=3;
    private int filteredMode=1,filteredDb;
    String source="";
    Handset link;
    TextView state,status,clip,hint,callerLine;
    Button switchIssue;
    Dialog issueDialog;
    Handoff.Issue shownIssue;
    void showSwitchIssue(){
        Handoff.Issue issue=dial.issue;
        if(issue==null||form!=null||held||switching||!issue.matches(status.getText(),online,groups.selected))return;
        Dialog dialog=new Dialog(this,android.R.style.Theme_Material_Dialog_NoActionBar);
        ScrollView scroll=new ScrollView(this);
        LinearLayout frame=box(false);frame.setPadding(dp(18),dp(14),dp(18),dp(16));frame.setBackground(shape(card,20));
        LinearLayout body=box(false);scroll.addView(body);
        frame.addView(scroll,new LinearLayout.LayoutParams(-1,-2,1));
        TextView title=label(issue.title,22,white);title.setAccessibilityHeading(true);title.setTypeface(Typeface.DEFAULT_BOLD);
        body.addView(title,-1,-2);
        TextView info=label(issue.message,17,0xffffc183);info.setPadding(0,dp(14),0,dp(14));
        body.addView(info,-1,-2);
        boolean direct=Destination.direct(issue.requested);
        TextView next=label(issue.advice+(issue.connected||issue.reviewLogin?"":" After selecting, tap Connect."),16,white);
        next.setPadding(0,0,0,dp(18));body.addView(next,-1,-2);
        Button retry=button(issue.reviewLogin?"Review "+Destination.network(issue.requested).label+" settings":direct?"Open Favorites":"Review destination",mint,base);
        retry.setMinHeight(dp(52));retry.setTextSize(16);
        retry.setOnClickListener(v->{
            if(form!=dialog||dial.issue!=issue||!issue.matches(status.getText(),online,groups.selected))return;
            dialog.dismiss();
            getWindow().getDecorView().post(()->{
                if(!isFinishing()&&!isDestroyed()&&dial.issue==issue&&!diagnostic&&!echo.session()
                    &&issue.matches(status.getText(),online,groups.selected)){
                    if(issue.reviewLogin)NetworkLogin.open(this,Destination.network(issue.requested));
                    else RadioPages.open(this,direct?0:RadioPages.GO,issue.requested);
                }
            });
        });
        retry.setMaxLines(1);fit(retry,11,16);
        LinearLayout.LayoutParams actionRow=new LinearLayout.LayoutParams(-1,dp(52));actionRow.topMargin=dp(8);
        frame.addView(retry,actionRow);
        Button done=button("Done",card,white);done.setOnClickListener(v->dialog.dismiss());
        LinearLayout.LayoutParams footer=new LinearLayout.LayoutParams(-1,dp(52));footer.topMargin=dp(10);
        frame.addView(done,footer);
        dialog.setContentView(frame);dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        form=issueDialog=dialog;shownIssue=issue;
        dialog.setOnDismissListener(d->{
            if(form==dialog)form=null;
            if(issueDialog==dialog){issueDialog=null;shownIssue=null;}
        });
        dialog.show();dialog.getWindow().setLayout(Math.min(dp(416),getResources().getDisplayMetrics().widthPixels-dp(24)),-2);
    }
    Button ptt,action;
    short[][] clips;
    int dp(int x){return Math.round(x*getResources().getDisplayMetrics().density);}
    GradientDrawable shape(int color,int radius){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;
    }
    LinearLayout box(boolean horizontal){
        LinearLayout b=new LinearLayout(this);b.setOrientation(horizontal?LinearLayout.HORIZONTAL:LinearLayout.VERTICAL);b.setGravity(Gravity.CENTER);return b;
    }
    TextView label(String s,int size,int color){
        TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(color);t.setGravity(Gravity.CENTER);return t;
    }
    Button button(String s,int color,int text){
        return styleButton(new Button(this),s,color,text);
    }
    Button styleButton(Button b,String s,int color,int text){
        b.setText(s);b.setTextSize(15);b.setAllCaps(false);b.setTextColor(text);
        b.setBackground(shape(color,15));b.setPadding(dp(4),0,dp(4),0);return b;
    }
    void add(LinearLayout parent,View v,int height){
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,dp(height));lp.setMargins(0,dp(4),0,dp(4));parent.addView(v,lp);
    }
    public void onCreate(Bundle b){
        interfaceSize=InterfaceSize.read(getBaseContext());
        displayResources=interfaceSize.scaled(getBaseContext());
        super.onCreate(b);
        getWindow().setStatusBarColor(base);getWindow().setNavigationBarColor(base);
        // No handset, hardware keys, network clients or radio UI until local confirmation.
        licenseSetup=!RadioNoticePage.confirmed(this);
        if(licenseSetup){RadioNoticePage.show(this);return;}
        serviceBlocked=b!=null&&b.getBoolean("serviceBlocked",false);
        audioStopped=b!=null&&b.getBoolean("audioStopped",false);
        login=new Login(this);tgifLogin=new Login(this,true);
        logins.put(Destination.Network.BM,login);logins.put(Destination.Network.TGIF_NET,tgifLogin);
        for(Destination.Network profile:Destination.Network.values())if(profile.custom())logins.put(profile,new Login(this,profile));
        callSign=getSharedPreferences("identity",0).getString("call","");
        if(callSign.isEmpty()){
            String old=login.identity();
            if(old.isEmpty())old=getSharedPreferences("dplus",0).getString("call","");
            if(!old.isEmpty())saveCall(old);
        }
        groups=new Groups(this);journal=new Journal(this);dial=new Dial(this);rx=new Incoming(this,SystemClock::elapsedRealtime);
        rx.lighterM17=getSharedPreferences("audio",0).getBoolean("lighterM17",false);
        controls=new Controls(this);Side.current=new java.lang.ref.WeakReference<>(this);
        boost=getSharedPreferences("audio",0).getInt("boost",Speaker.DEFAULT);
        if(boost<0||boost>=Speaker.DB.length)boost=Speaker.DEFAULT;
        rx.targetPeak=ReceiveLevel.target(getSharedPreferences("audio",0).getInt("targetPeak",0));
        rx.p25Noise=getSharedPreferences("audio",0).getBoolean("p25Noise",true);
        levelReceived=getSharedPreferences("audio",0).getBoolean("levelReceived",true);
        dial.voice=getSharedPreferences("audio",0).getInt("favoriteVoice",Dial.MOTOROLA);
        if(dial.voice<0||dial.voice>=Dial.VOICES.length)dial.voice=Dial.MOTOROLA;
        phone=controls.prefs.getBoolean("phone",!login.present());
        headset=phone&&controls.prefs.getBoolean("voiceHeadset",false);
        setVolumeControlStream(builtIn()?3:0);
        buildRadio();
        calls.start();update();
        worker.execute(()->{
            try{m17Hosts=new M17Hosts(getAssets().open("m17.tsv"));}
            catch(java.io.IOException ignored){/* Other radio modes remain available. */}
        });
        worker.execute(()->{
            Parrot.checkCodec();
            short[] test=new short[16000];for(int i=0;i<test.length;i++)test[i]=(short)(6000*Math.sin(i*.13));
            for(int i=1;i<=3;i++){short[] testOut=render(test,i);
                if(testOut==null){Log.w("RelayVoice","Offline codec unavailable");continue;}
                int peak=0;for(short s:testOut)peak=Math.max(peak,Math.abs((int)s));
                if(peak==0)Log.w("RelayVoice","No output from offline codec check");}
        });
    }

    InterfaceSize interfaceSize=InterfaceSize.COMPACT;
    private volatile android.content.res.Resources displayResources;
    @Override public android.content.res.Resources getResources(){
        android.content.res.Resources local=displayResources;
        return local==null?super.getResources():local;
    }
    void chooseSize(SettingsPage source,InterfaceSize size){
        if(source!=journal.page||tabs.top()!=source||source.page!=SettingsPage.SIZE||isFinishing()||isDestroyed())return;
        if(size==interfaceSize)return;
        if(held||busy||switching||dial.active||echo.active||!controls.owner.isEmpty()){
            journal.toast("Finish talking or switching first");return;
        }
        android.content.res.Resources next=size.scaled(getBaseContext());
        getSharedPreferences("appearance",0).edit().putInt("size",size.percent).apply();
        source.dismiss();
        interfaceSize=size;displayResources=next;
        rebuildDisplay();
        journal.openPage(SettingsPage.HOME);
        journal.page.open(SettingsPage.SIZE);
        journal.page.title.announceForAccessibility(size.label+" selected");
    }

    private int radioDensity;
    private float radioScale;
    private final CompassSession bearings=new CompassSession();
    private final android.os.Handler sessionClock=new android.os.Handler(android.os.Looper.getMainLooper());

    // Keep the existing audio, network and button owners through configuration
    // changes. Only recreate the layout when its dimensions actually change.
    @Override public void onConfigurationChanged(android.content.res.Configuration next){
        displayResources=interfaceSize.scaled(getBaseContext());
        super.onConfigurationChanged(next);
        next=getResources().getConfiguration();
        if(licenseSetup){RadioNoticePage.show(this);return;}
        if(status==null||isFinishing()||isDestroyed())return;
        if(compactRadio==SetupStep.compact(next.screenHeightDp,next.fontScale)
                &&singleControlRow==fitsControlRow(next)&&radioScale==next.fontScale&&radioDensity==next.densityDpi){
            favoriteLabel();
            return;
        }
        rebuildDisplay();
    }
    private void rebuildDisplay(){
        // A detached touch target cannot be relied on to deliver ACTION_UP.
        // A held hardware control still owns its own release.
        controls.releaseScreen(true);
        CharSequence message=status.getText();
        compass.dismissBearing();
        journal.buttons();
        buildRadio();
        status.setText(message);
        drawHistory();
        update();
    }

    private void buildRadio(){
        android.content.res.Configuration screen=getResources().getConfiguration();
        singleControlRow=fitsControlRow(screen);
        radioDensity=screen.densityDpi;radioScale=screen.fontScale;
        compactRadio=SetupStep.compact(screen.screenHeightDp,screen.fontScale);
        LinearLayout shell=box(false);shell.setBackgroundColor(base);
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);
        shell.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout root=box(false);root.setGravity(Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(16),dp(2),dp(16),dp(6));scroll.addView(root);
        LinearLayout bar=box(true);
        // Reserve the controls first. Keep the logo at the leading edge on wide displays.
        FrameLayout brand=new FrameLayout(this);
        ImageView logo=new ImageView(this);
        String namespace=getResources().getResourcePackageName(getApplicationInfo().icon);
        logo.setImageResource(getResources().getIdentifier("conduit_logo","drawable",namespace));
        logo.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        logo.setContentDescription("Conduit");
        brand.setPaddingRelative(0,0,dp(8),0);
        brand.addView(logo,new FrameLayout.LayoutParams(-2,-1,Gravity.START|Gravity.CENTER_VERTICAL));
        bar.addView(brand,new LinearLayout.LayoutParams(0,-1,1));
        LinearLayout info=radioInfo=box(true);info.setPadding(dp(19),0,dp(19),0);
        identityLine=label("",15,white);identityLine.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        identityLine.setTypeface(Typeface.DEFAULT_BOLD);fit(identityLine,11,15);
        info.addView(identityLine,new LinearLayout.LayoutParams(0,-1,1));
        recording=label("Auto REC",13,muted);recording.setMaxLines(1);fit(recording,9,13);recording.setContentDescription("Automatic call recording enabled");
        info.addView(recording,dp(80),-1);
        TextClock utc=new TextClock(this);utc.setTimeZone("UTC");
        utc.setFormat12Hour("HH:mm 'UTC'");utc.setFormat24Hour("HH:mm 'UTC'");
        utc.setTextColor(muted);utc.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);utc.setMaxLines(1);fit(utc,10,15);
        info.addView(utc,dp(104),-1);shell.addView(info,-1,dp(30));
        badge=label("OFFLINE",12,muted);badge.setMaxLines(1);badge.setLetterSpacing(.04f);fit(badge,8,13);
        bar.addView(badge,dp(91),dp(30));
        goTo=button("",base,mint);
        goTo.setContentDescription("Direct Tune");goTo.setTooltipText("Direct Tune");
        goTo.setPadding(dp(9),0,0,0);
        goTo.setCompoundDrawables(new RadioTabs.Symbol(this,RadioTabs.TUNE,mint),null,null,null);
        goTo.setOnClickListener(v->RadioPages.open(this,RadioPages.GO));
        bar.addView(goTo,dp(48),dp(48));
        helpButton=button("Help",base,mint);helpButton.setMaxLines(1);fit(helpButton,10,15);
        helpButton.setOnClickListener(v->RadioPages.open(this,3));bar.addView(helpButton,dp(55),dp(48));
        root.addView(bar,-1,dp(52));
        radioNav=RadioTabs.home(this);shell.addView(radioNav,-1,-2);
        int inset=dp(6);
        hero=box(false);hero.setPadding(dp(9),inset,dp(9),inset);
        GradientDrawable face=new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,new int[]{0xff1c3646,card});
        face.setCornerRadius(dp(22));hero.setBackground(face);
        modeLabel=label("",16,mint);modeLabel.setTypeface(Typeface.DEFAULT_BOLD);hero.addView(modeLabel,-1,-2);
        status=label("Starting…",17,white);status.setMinHeight(dp(38));status.setGravity(Gravity.CENTER);
        state=label("",15,muted);
        reflect=button("‹   Back to radio",card,mint);
        reflect.setOnClickListener(v->leaveTest());
        records=box(true);
        journal.log.setMaxLines(2);fit(journal.log,12,16);
        records.addView(journal.log,new LinearLayout.LayoutParams(0,-1,1));
        LinearLayout.LayoutParams historyButton=new LinearLayout.LayoutParams(dp(111),-1);historyButton.leftMargin=dp(7);
        fit(journal.recall,12,15);records.addView(journal.recall,historyButton);
        
        add(root,reflect,46);
        selector=box(true);
        minus=button("‹",card,mint);plus=button("›",card,mint);
        fit(minus,21,32);fit(plus,21,32);
        minus.setContentDescription("Previous favorite");plus.setContentDescription("Next favorite");
        minus.setOnClickListener(v->dial.arrow(-1));plus.setOnClickListener(v->dial.arrow(1));
        favorites=button("Favorites",card,white);favorites.setOnClickListener(v->groups.picker());
        favorites.setBackgroundColor(Color.TRANSPARENT);favorites.setTypeface(Typeface.DEFAULT_BOLD);
        favorites.setIncludeFontPadding(false);
        favorites.addOnLayoutChangeListener((v,l,t,r,bottom,ol,ot,or,ob)->{
            if(r-l!=or-ol)favoriteLabel();
        });
        favorites.setMaxLines(2);fit(favorites,10,26);favorites.setEllipsize(android.text.TextUtils.TruncateAt.END);
        selector.addView(minus,dp(48),dp(52));
        LinearLayout.LayoutParams center=new LinearLayout.LayoutParams(0,-1,1);center.setMargins(dp(5),0,dp(5),0);
        selector.addView(favorites,center);selector.addView(plus,dp(48),dp(52));hero.addView(selector,-1,dp(56));
        View divider=new View(this);divider.setBackgroundColor(0xff33505f);hero.addView(divider,-1,dp(1));
        callerLine=label("",19,white);callerLine.setTypeface(Typeface.DEFAULT_BOLD);
        callerLine.setMaxLines(1);fit(callerLine,11,19);callerLine.setEllipsize(android.text.TextUtils.TruncateAt.END);
        callerLine.setVisibility(View.GONE);
        callerLine.setTooltipText("Edit preferred name");
        callerLine.setOnClickListener(v->journal.preferred.edit(journal.shown.call,null));
        FrameLayout infoPanel=new FrameLayout(this);
        LinearLayout normal=box(false);normal.addView(status,-1,-2);
        normal.addView(callerLine,-1,dp(30));
        normal.addView(state,-1,-2);
        normal.addView(localInfo.create(),-1,dp(24));
        switchIssue=button("",card,0xffffc183);switchIssue.setMaxLines(2);fit(switchIssue,10,16);
        switchIssue.setVisibility(View.GONE);switchIssue.setOnClickListener(v->showSwitchIssue());
        normal.addView(switchIssue,-1,dp(64));
        infoPanel.addView(normal,-1,-2);compass=new Compass(this,bearings);compass.setVisibility(View.GONE);
        compass.normal=normal;compass.reserve();infoPanel.addView(compass,-1,-1);hero.addView(infoPanel,-1,-2);meter=new RadioMeter(this);hero.addView(meter,-1,-2);root.addView(hero,-1,-2);
        versions=box(false);
        levelAdvice=label("",14,muted);versions.addView(levelAdvice,-1,-2);
        equalizer=button("Transmit EQ",card,mint);
        equalizer.setOnClickListener(v->MicSetup.edit(this));
        add(versions,equalizer,48);
        previewGain=new CheckBox(this);
        previewGain.setText("Preview suggested gain");
        previewGain.setTextColor(white);
        previewGain.setMinHeight(dp(48));
        versions.addView(previewGain,-1,-2);
        autoGain=button("Apply EQ and auto-set all gains",card,mint);
        autoGain.setOnClickListener(v->{
            if(!canCompare()||measurement==null||measurement.db==MicSetup.NONE)return;
            previewGain.setChecked(false);
            measurement.save(this,testEQ);autoSaved=true;filteredDb=measurement.db;
            update();
        });
        add(versions,autoGain,48);
        clip=label("",13,muted);clip.setMaxLines(1);fit(clip,10,14);add(root,clip,28);
        for(int[] order:new int[][]{{0,1,11},{2,3,6},{4,5,7},{8,10,9}}){
            LinearLayout row=box(true);
            for(int j=0;j<order.length;j++){
                final int k=order[j];
                Button choice=choices[k]=button(labels[k],card,white);
                choice.setMaxLines(1);fit(choice,k==4||k==5?9:12,17);choice.setOnClickListener(v->select(k));
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,-1,k==8?.62f:1);lp.setMargins(j==0?0:dp(4),0,j==order.length-1?0:dp(4),0);
                row.addView(choice,lp);
            }
            if(compactRadio){
                LinearLayout.LayoutParams pair=new LinearLayout.LayoutParams(-1,dp(48));
                pair.bottomMargin=dp(4);versions.addView(row,pair);
            }else add(versions,row,48);
        }
        m17Options=box(false);
        TextView m17Title=label("M17 playback  ·  Test only",14,muted);
        m17Options.addView(m17Title,-1,-2);
        LinearLayout styles=box(true);
        for(int i=0;i<m17Styles.length;i++){
            final boolean lighter=i==1;
            Button style=m17Styles[i]=button(lighter?"Lighter":"Standard",card,white);
            style.setMaxLines(1);fit(style,11,17);
            style.setOnClickListener(v->{
                if(!canCompare()||!m17Test(mode))return;
                testLighter=lighter;
                select(mode);
            });
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(48),1);
            lp.setMargins(lighter?dp(4):0,dp(4),lighter?0:dp(4),0);
            styles.addView(style,lp);
        }
        m17Options.addView(styles,-1,-2);
        versions.addView(m17Options,-1,-2);
        root.addView(versions);
        hint=label("",14,muted);hint.setMinHeight(dp(40));hint.setPadding(0,dp(4),0,dp(4));root.addView(hint,-1,-2);
        ptt=styleButton(new PlaybackButton(this),"Replay",card,mint);ptt.setTextSize(15);ptt.setTypeface(Typeface.DEFAULT_BOLD);
        talk=button("Hold to test",mint,base);talk.setMaxLines(2);fit(talk,11,20);
        talk.setOnTouchListener((v,e)->{
            int t=e.getActionMasked();
            if(t==MotionEvent.ACTION_DOWN){
                v.getParent().requestDisallowInterceptTouchEvent(true);controls.screenDown(e.getDownTime());
            }else if(t==MotionEvent.ACTION_UP||t==MotionEvent.ACTION_CANCEL||t==MotionEvent.ACTION_POINTER_DOWN||
                (t==MotionEvent.ACTION_MOVE&&(e.getX()<0||e.getX()>v.getWidth()||e.getY()<0||e.getY()>v.getHeight()))){
                controls.releaseScreen(t!=MotionEvent.ACTION_UP);if(v.getParent()!=null)v.getParent().requestDisallowInterceptTouchEvent(false);
            }
            return true;
        });
        add(root,records,48);
        mute=button("Mute voice",card,mint);
        mute.setOnClickListener(v->changeMute());
        ptt.setOnClickListener(v->{
            if(echo.active){endPtt();return;}
            if(online&&!dial.active){if(rx.playing!=null)rx.skipCurrent();else rx.replay();}
        });
        action=button("Allow microphone",card,mint);
        fit(action,14,18);
        action.setTypeface(Typeface.DEFAULT_BOLD);
        action.setOnClickListener(v->{
            if(!allowed())askMic();
            else if(dial.active){dial.abort();message(currentName());}
            else if(rx.playing!=null)rx.skipCurrent();
            else if(busy)cancel();
            
        });
        test=button("Parrot  ·  9990",card,mint);
        test.setOnClickListener(v->echo.click());
        add(root,test,46);
        tryProxy=button("No audio? Try proxy",card,mint);
        tryProxy.setOnClickListener(v->askEchoProxy(master));
        add(root,tryProxy,48);
        network=styleButton(new ConnectionButton(this),"BrandMeister  ·  Listen",card,mint);
        connectRow=box(true);
        cancelSwitch=styleButton(new ConnectionButton(this),"Cancel switch",card,mint);
        fit(cancelSwitch,12,18);
        cancelSwitch.setOnClickListener(v->cancelReplacement());
        connectRow.addView(cancelSwitch,new LinearLayout.LayoutParams(0,-1,1));
        connectRow.addView(network,new LinearLayout.LayoutParams(0,-1,1));
        account=button("Login",card,white);account.setTextSize(13);
        account.setOnClickListener(v->manage());
        LinearLayout.LayoutParams ap=new LinearLayout.LayoutParams(dp(68),-1);ap.leftMargin=dp(6);
        connectRow.addView(account,ap);
        network.setTypeface(Typeface.DEFAULT_BOLD);
        // Keep the connection control in one place across a session change.
        LinearLayout dock=box(false);dock.setPadding(dp(16),0,dp(16),0);
        shell.addView(dock,1,new LinearLayout.LayoutParams(-1,-2));
        add(dock,talk,76);
        network.setMaxLines(2);fit(network,11,18);
        playbackRow=box(true);
        for(Button control:new Button[]{ptt,mute}){
            control.setMinWidth(0);control.setMinimumWidth(0);
            control.setMaxLines(2);fit(control,11,16);
            LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(0,-1,1);
            if(control==mute)size.leftMargin=dp(8);
            playbackRow.addView(control,size);
        }
        controlRow=null;
        if(singleControlRow){
            controlRow=box(true);
            LinearLayout.LayoutParams playback=new LinearLayout.LayoutParams(0,-1,1.55f);
            playback.rightMargin=dp(10);
            controlRow.addView(playbackRow,playback);
            controlRow.addView(connectRow,new LinearLayout.LayoutParams(0,-1,1));
            add(dock,controlRow,48);
        }else{
            add(dock,playbackRow,48);
            add(dock,connectRow,48);
        }
        add(dock,action,48);
        historyBox=box(false);historyBox.setPadding(0,dp(4),0,0);root.addView(historyBox,-1,-2);
        network.setOnClickListener(v->{
            if(handsetIssue!=null&&!audioStopped&&master==null&&!phone&&!journal.companion()&&allowed()&&!station().isEmpty()){
                recoverHandset();return;
            }
            if(audioStopped&&master==null){
                if(serviceBlocked)resumeAudio();
                else if(!journal.companion())journal.openPage(SettingsPage.AUDIO);
                else resumeAudio();
                return;
            }
            if(master!=null){
                boolean linked=online;
                disconnect();cancel();
                message(linked?"Disconnected • choose a favorite":"Connection cancelled • Offline");
            }
            else if(station().isEmpty())identity();
            else if(!busy&&groups.selected<0)connectStar(groups.selected);
            else if(!busy&&Destination.homebrew(groups.selected)){
                Login account=loginFor(groups.selected);
                Destination.Network profile=Destination.network(groups.selected);
                if(!account.present())NetworkLogin.open(this,profile);
                else try{account.connect(this,false,groups.selected);}
                catch(Login.StationMismatch ex){message(ex.getMessage());}
                catch(Exception ex){message("Check Settings → DMR networks → "+profile.label);}
            }else if(!busy && login.present()){
                try{login.connect(this);}
                catch(Login.StationMismatch|Destination.OwnId ex){message(ex.getMessage());}
                catch(Exception ex){message("Check Settings → DMR networks → BrandMeister");}
            }else if(!busy)settings();
        });
        ScreenInsets.apply(shell);
        if(tabs==null){
            tabs=new TabPage.Host(this);setContentView(tabs);
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        tabs.home(shell);
    }
    boolean listenOnly(){return journal.prefs.getBoolean("listenOnly",false);}
    boolean micBlocked(){
        return !allowed()&&getSharedPreferences("permissions",0).getBoolean("micDenied",false)
            &&!shouldShowRequestPermissionRationale(android.Manifest.permission.RECORD_AUDIO);
    }
    void openPermissions(){
            try{
                startActivity(new android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:"+getPackageName())));
            }catch(android.content.ActivityNotFoundException e){journal.toast("Open Android Settings → Apps → Conduit → Permissions");}
    }
    void askMic(){
        if(micBlocked())openPermissions();
        else requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},1);
    }
    boolean allowed(){return checkSelfPermission("android.permission.RECORD_AUDIO")==PackageManager.PERMISSION_GRANTED;}
    public void onRequestPermissionsResult(int r,String[] p,int[] results){
        super.onRequestPermissionsResult(r,p,results);
        if(licenseSetup)return;
        if(r==StartupGuide.LOCATION){if(guide!=null)guide.locationResult();return;}
        if(localInfo.permissionResult(r))return;
        if(r==BleButton.PAIRED_ACCESS){ble.pairedResult(results);return;}
        if(r==391){ble.permissionResult(results);return;}
        if(r==485){
            DigiPage page=digiScan;digiScan=null;
            if(page!=null){
                if(results.length>0&&results[0]==0)page.scan();
                else{journal.toast("Allow camera access or paste the token.");page.show();}
            }
            return;
        }
        if(r==484){
            WrlPage page=wrlScan;wrlScan=null;
            if(page!=null){
                if(results.length>0&&results[0]==0)page.scan();
                else{journal.toast("Allow camera access or paste the key.");page.show();}
            }
            return;
        }
        if(r==483){
            if(deviceSync!=null)deviceSync.permissionResult(results.length>0&&results[0]==0);
            return;
        }
        if(r==1&&results.length>0)getSharedPreferences("permissions",0).edit().putBoolean("micDenied",!allowed()).apply();
        if(r==2){
            nearbyPending=false;
            boolean denied=results.length==0||results[0]!=PackageManager.PERMISSION_GRANTED;
            getSharedPreferences("permissions",0).edit().putBoolean("nearbyDenied",denied).apply();
            if(denied&&!phone&&!journal.companion()&&!audioStopped){
                handsetIssue=HandsetIssue.PERMISSION;message(handsetIssue.title);return;
            }
        }
        if(!audioStopped&&foreground&&allowed()&&link==null&&!ready)listen();else update();
    }
    protected void onActivityResult(int request,int result,android.content.Intent data){
        super.onActivityResult(request,result,data);
        if(licenseSetup)return;
        if(request==DeviceSync.VERIFY_OWNER&&Build.VERSION.SDK_INT==29&&deviceSync!=null){
            deviceSync.verified(deviceSync.auth,result==RESULT_OK);return;
        }
        if(request==Journal.EXPORT)journal.writeFile(result==RESULT_OK&&data!=null?data.getData():null);
    }
    @Override protected void onSaveInstanceState(Bundle out){
        super.onSaveInstanceState(out);
        out.putBoolean("audioStopped",audioStopped);
        out.putBoolean("serviceBlocked",serviceBlocked);
    }
    private String deviceAudioLabel="Device speaker & mic";
    private android.media.AudioDeviceCallback wiredObserver;
    private void watchWiredAudio(){
        if(!Audio.XP8||wiredObserver!=null)return;
        android.media.AudioManager manager=getSystemService(android.media.AudioManager.class);
        wiredObserver=new android.media.AudioDeviceCallback(){
            private void refresh(){
                if(wiredObserver!=this)return;
                android.media.AudioDeviceInfo[] ports=manager.getDevices(
                    android.media.AudioManager.GET_DEVICES_OUTPUTS | android.media.AudioManager.GET_DEVICES_INPUTS);
                Xp8Audio.Route route=Xp8Audio.select(Audio.wiredPort(ports,true)!=null,Audio.wiredPort(ports,false)!=null,false);
                deviceAudioLabel=route==Xp8Audio.Route.WIRED?"Wired handset & mic":
                    route==Xp8Audio.Route.WAIT?"Check wired handset":"Device speaker & mic";
                update();
            }
            @Override public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] added){refresh();}
            @Override public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] removed){refresh();}
        };
        manager.registerAudioDeviceCallback(wiredObserver,new Handler(Looper.getMainLooper()));
    }
    protected void onResume(){

        super.onResume();if(licenseSetup)return;foreground=true;visible=true;calls.resume();localInfo.resume();ContactEarth.observe(this);
        WrlSync.start(this,false,false);
        if(deviceSync!=null)deviceSync.resumed();
        if(!ready&&master==null&&link==null)Pocket.restore(this);
        else if(ready){watch.resume();ble.resume();}
        controls.windowBoundary();
        if(journal.page!=null&&journal.page.page==SettingsPage.NOTIFICATIONS)journal.page.render();
        if(ready&&allowed()&&Pocket.running())notice();
        if(allowed()&&getSharedPreferences("permissions",0).getBoolean("micDenied",false))
            getSharedPreferences("permissions",0).edit().remove("micDenied").apply();
        if(audioStopped)message("Audio off • Settings → Sound");
        else if(allowed()&&link==null&&!ready)listen();else if(!allowed())update();
        if(online||!"".equals(controls.binding(0)))update();
        watchWiredAudio();
        StartupGuide.resumeIfNeeded(this);
        if(echo.active)echo.refreshTimer();
        if(journal.library!=null)journal.library.onWindowFocusChanged(hasWindowFocus());
    }
    @Override protected void onStop(){
        if(deviceSync!=null)deviceSync.stopped();
        super.onStop();
    }
    protected void onPause(){
        if(wiredObserver!=null){
            getSystemService(android.media.AudioManager.class).unregisterAudioDeviceCallback(wiredObserver);
            wiredObserver=null;
        }
        if(licenseSetup){super.onPause();return;}
        if(scanner!=null)scanner.dismiss();
        if(deviceSync!=null)deviceSync.pause();
        if(journal.library!=null)journal.library.onWindowFocusChanged(false);
        sessionClock.removeCallbacks(channelRefresh);
        localInfo.pause();ble.pauseScan();visible=false;controls.stopWatching();echo.pauseTimer();compass.dismissBearing();controls.blur();dial.cancelArrows();
        if(echo.cancelOnPause())echo.cancelTest();
        if(held&&!echo.active)cancel();
        if(form!=null)form.dismiss();
        if(!ready){foreground=false;stop();}
        super.onPause();
    }
    protected void onDestroy(){if(guide!=null)guide.dismiss();if(deviceSync!=null)deviceSync.dismiss();if(tabs!=null)tabs.close();calls.close();if(licenseSetup){worker.shutdown();super.onDestroy();return;}foreground=false;
        boolean kept=!isFinishing()&&Pocket.keep(this);
        stop(kept);
        if(Side.current.get()==this)Side.current.clear();groups.close();journal.close();if(!kept)worker.shutdown();super.onDestroy();}
    // Refresh at the end of the guard. New packets can extend it without
    // queuing work for each frame. Never replay a press after the wait.
    private final Runnable channelRefresh=new Runnable(){
        public void run(){
            if(!visible||master==null||!online||held||isFinishing()||isDestroyed())return;
            long remaining=master.channelWaitMillis();
            if(remaining>0)sessionClock.postDelayed(this,remaining);
            else if(remaining==0)update();
        }
    };
    void message(String s){status.setText(s);update();}
    void update(){
        // Capture playback edges only. A late audio callback must never
        // launch a service, interrupt a pending stop or renew a stale UI.
        if(ready&&online&&master!=null&&!master.cancelled&&Side.current.get()==this&&
            !isFinishing()&&!isDestroyed()&&Pocket.running()&&!playbackNotice().equals(lastPlayback))
            Pocket.refreshPlayback(this);
        journal.update();
        if(journal.page!=null)journal.page.refreshAudio();
        if(form instanceof NetworkLogin)((NetworkLogin)form).refreshRecovery();
        badge.setText(master==null?(diagnostic?"TEST":"OFFLINE"):online?"RX ONLY":"LINKING");
        boolean net=master!=null;
        meter.refresh();
        boolean linking=net&&!online&&!switching;
        if(compactRadio){
            compass.reserve();
            int height=dp(diagnostic?48:76);
            if(talk.getLayoutParams().height!=height){talk.getLayoutParams().height=height;talk.requestLayout();}
        }
        radioInfo.setVisibility(diagnostic?View.GONE:View.VISIBLE);
        radioNav.setVisibility(diagnostic?View.GONE:View.VISIBLE);
        reflect.setVisibility(diagnostic?View.VISIBLE:View.GONE);
        selector.setVisibility(diagnostic?View.GONE:View.VISIBLE);

        connectRow.setVisibility(diagnostic||!allowed()&&!net?View.GONE:View.VISIBLE);
        talk.setVisibility(controls.showTalk(diagnostic&&!comparing()||net&&!master.listenOnly&&!reflectorReadOnly())?View.VISIBLE:View.GONE);
        reflect.setEnabled(!held&&!dial.active&&(!busy||comparing()));
        reflect.setAlpha(reflect.isEnabled()?1f:.45f);
        versions.setVisibility(diagnostic?View.VISIBLE:View.GONE);
        clip.setVisibility(diagnostic?View.VISIBLE:View.GONE);
        mute.setVisibility(net?View.VISIBLE:View.GONE);
        mute.setText(rx.muted?"Unmute incoming voice":"Mute incoming voice");
        mute.setTextColor(rx.muted?0xffffb65e:mint);
        mute.setEnabled(!dial.active&&!held);
        route.setEnabled(!held&&!dial.active);

        boolean unlocked=echo.available();
        sessionClock.removeCallbacks(channelRefresh);
        long wait=unlocked&&!held&&!master.parrot?master.channelWaitMillis():0;
        if(visible&&wait>0)sessionClock.postDelayed(channelRefresh,wait);
        boolean occupied=unlocked&&!held&&!master.parrot&&(rx.receiving!=null||wait!=0);
        boolean canTalk=net?unlocked&&!occupied:ready;
        talk.setEnabled(controls.owner.equals("screen")||(canTalk&&!busy&&!dial.active&&allowed()&&ready));
        talk.setText(held?"Release to finish":!net?"Hold to test":occupied?"Channel busy · Wait for a gap":canTalk?"Hold to talk  ·  "+master.target():rx.muted?"Unmute to talk":echo.waiting?"Waiting for echo":online?"Receive only":"Connecting…");
        talk.setBackground(shape(held?0xffffb65e:canTalk?mint:card,18));
        talk.setTextColor(held||canTalk?base:muted);
        if(unlocked)badge.setText(echo.active?echo.pressBadge():rx.playing!=null?"RECEIVING":occupied?"BUSY":"READY");
        if(online&&rx.playing!=null&&!echo.active&&!echo.session())badge.setText(rx.replaying?"REPLAY":"RECEIVING");
        // The hardware PTT countdown shares the notice line. Keep it through UI refreshes.
        if(!echo.active)hint.setText("");
        if(diagnostic)hint.setText(clips!=null?"Tap a version to play from the start":held?"Release to hear "+labels[mode]:busy?"Preparing your recording…":"Hold PTT and speak for up to 15 seconds");
        favorites.setEnabled(!linking && !dial.active && !switching && !held);
        plus.setEnabled(dial.canArrow());
        minus.setEnabled(plus.isEnabled());
        network.setText(master==null?SetupStep.connect(groups.selected,loginFor(groups.selected).present()):linking?"Cancel connection":singleControlRow?"Disconnect":"Disconnect  ·  "+master.target());
        network.setContentDescription(net&&!linking?"Disconnect from "+master.target():null);
        account.setVisibility(View.GONE);

        account.setEnabled(!busy && !dial.active && ready);
        Handoff.Cancel actionOnCancel=Handoff.cancellation(master,joining,online,switching);
        boolean canCancel=actionOnCancel!=Handoff.Cancel.NONE;
        cancelSwitch.setText(actionOnCancel==Handoff.Cancel.OFFLINE?"Cancel connection":"Cancel switch");
        cancelSwitch.setVisibility(canCancel?View.VISIBLE:View.GONE);
        network.setVisibility(canCancel?View.GONE:View.VISIBLE);
        network.setEnabled(!dial.active && !switching && (master!=null||(!busy && ready)));
        network.setAlpha(network.isEnabled()?1f:.5f);

        if(diagnostic){
            m17Options.setVisibility(m17Test(mode)?View.VISIBLE:View.GONE);
            if(m17Test(mode)){
                for(int i=0;i<m17Styles.length;i++){
                    Button style=m17Styles[i];
                    boolean selected=(i==1)==testLighter;
                    style.setSelected(selected);
                    style.setTextColor(selected?mint:white);
                    style.setBackground(shape(selected?0xff164837:card,15));
                    style.setEnabled(canCompare());
                    style.setAlpha(style.isEnabled()?1f:.5f);
                    style.setContentDescription((clips==null?"Select ":"Play ")+labels[mode]+" "+style.getText());
                }
            }
            equalizer.setEnabled(canCompare());
            equalizer.setText(testEQ==MicSetup.profile(this)?"Transmit EQ":"Transmit EQ · Preview");
            levelAdvice.setText(clips==null||measurement==null?
                "Speak normally for five seconds, including a louder word."+(autoSetup?" Release to set all gains offline.":""):
                (autoSaved?"Saved for all modes · ":measurement.db==MicSetup.NONE?"":"Suggested · ")+measurement.result);
            autoGain.setVisibility(clips!=null&&measurement!=null&&!autoSaved&&measurement.db!=MicSetup.NONE?View.VISIBLE:View.GONE);
            autoGain.setEnabled(canCompare());
            previewGain.setVisibility(autoGain.getVisibility());
            previewGain.setEnabled(canCompare());
            clip.setText(clips==null?"First playback  ·  "+playbackName(mode):
                String.format(java.util.Locale.US,"%.1f s  ·  %s",clips[0].length/16000.,playbackName(mode)));
            for(int i=0;i<choices.length;i++){
                Button button=choices[i];
                button.setSelected(mode==i);
                button.setContentDescription((clips==null?"Select ":comparing()&&mode==i?"Restart ":"Play ")+playbackName(i));
                button.setTextColor(mode==i?mint:white);
                button.setBackground(shape(mode==i?0xff164837:card,15));
                button.setEnabled(canCompare());button.setAlpha(button.isEnabled()?1f:.5f);
            }
        }
        boolean end=canEndPtt()&&!echo.session(); // Parrot already has Cancel echo test.
        ptt.setEnabled(end||net && !held && online && !dial.active && !rx.muted && (rx.playing!=null||rx.last!=null));
        ptt.setText(end?"End PTT":rx.replaying?"Stop replay":rx.playing!=null?"Skip this transmission":"Replay last call");
        ptt.setBackground(shape(card,18));
        ptt.setTextColor(end?0xffffb65e:ptt.isEnabled()?mint:muted);
        boolean privateTest=echo.session();
        boolean engaged=echo.active||echo.waiting;
        test.setVisibility(privateTest&&engaged?View.VISIBLE:View.GONE);
        test.setText("Cancel echo test");
        tryProxy.setVisibility(ready&&online&&!switching&&master!=null&&master.el!=null&&master.el.offersProxy()?View.VISIBLE:View.GONE);
        tryProxy.setEnabled(!held&&!busy&&!dial.active&&rx.playing==null);
        if(privateTest){
            badge.setText(echo.active?echo.pressBadge():"PRIVATE");
            favorites.setEnabled(false);
            minus.setEnabled(false);plus.setEnabled(false);
            hint.setText("Hold PTT for up to 10 seconds, then release");

            mute.setVisibility(View.GONE);
        }
        ptt.setVisibility(end||net && !rx.muted && !engaged && (rx.playing!=null||rx.last!=null)?View.VISIBLE:View.GONE);
        if(net&&master.listenOnly)hint.setText("Listen only  ·  All PTT controls locked");
        if(net&&master.nxdn!=null&&master.id==0)hint.setText("Listen only  ·  Set NXDN ID in Settings for PTT");
        if(net&&master.tgif!=null)hint.setText(master.listenOnly?(Destination.tgif(master.tg)?"Listen only  ·  Set static groups in TGIF Self-Care":"Listen only  ·  All PTT controls locked"):"PTT sends to "+master.target()+"  ·  Slot 2");
        action.setVisibility(ControlAccess.showAudioAction(allowed(),diagnostic,busy,held,source)?View.VISIBLE:View.GONE);
        if(journal.companion()){
            talk.setVisibility(View.GONE);mute.setVisibility(View.GONE);ptt.setVisibility(View.GONE);
            if(net&&online)badge.setText("RX ONLY");
            hint.setText("Radio companion  •  Silent  •  PTT off");
            if(!net)state.setText("Radio companion");
            if(ready)action.setVisibility(View.GONE);
        }
        if(switching){
            badge.setText(compactRadio?"JOINING":"SWITCHING");
            network.setText("Joining  ·  "+Destination.target(dial.preview));
            hint.setText("Waiting for the new destination");
            talk.setText("Switching…");
            talk.setEnabled(false);
            mute.setEnabled(false);
            ptt.setEnabled(false);
        }
        String holdReason=net&&online&&!switching&&!receiveOnly()&&!echo.active?watch.transmitHold():null;
        Handoff.Notice notice=net&&online&&!switching&&!echo.active&&!journal.companion()
            ?Handoff.Notice.current(checkingStation(),holdReason,rx.muted):Handoff.Notice.NONE;
        if(notice.recovering()){
            boolean checking=notice==Handoff.Notice.CHECKING;
            badge.setText(checking?"CHECKING":"PTT PAUSED");
            if(!held){
                talk.setEnabled(false);
                talk.setText(checking?"Waiting for station":"Waiting for network");
                talk.setBackground(shape(card,18));talk.setTextColor(muted);
            }
            hint.setText(checking?"PTT resumes after the station replies":holdReason);
        }else if(notice==Handoff.Notice.MUTED)badge.setText("MUTED");
        radioFace(net);
        if(linking){
            talk.setVisibility(View.GONE);mute.setVisibility(View.GONE);ptt.setVisibility(View.GONE);
            if(compactRadio)selector.setVisibility(View.GONE);
            if(!watch.waiting())status.setText((compactRadio?"Joining ":"Connecting to ")+master.target().replace(' ','\u00a0'));
            hint.setText("Cancel to go offline");
        }
        if(canCancel){
            if(compactRadio){
                selector.setVisibility(View.GONE);
                status.setText("Joining "+Destination.target(dial.preview));
            }
            mute.setVisibility(View.GONE);talk.setVisibility(View.GONE);ptt.setVisibility(View.GONE);
            hint.setText(actionOnCancel==Handoff.Cancel.OFFLINE
                ?(compactRadio&&master.el==null?"Previous link lost. Cancel to go offline.":"Cancel to go offline")
                :"Cancel to stay on "+(compactRadio?master.target():currentName()));
        }

        Master pendingLink=canCancel&&joining!=null?joining:linking?master:null;
        if(pendingLink!=null&&pendingLink.el!=null&&!watch.waiting()){
            EchoLink el=pendingLink.el;
            status.setText(el.stage.label);
            if(!canCancel)hint.setText(pendingLink.target()+(el.proxy?" via proxy":"")+" · Cancel to stop");
        }
        if(signingOut()){
            badge.setText("CLOSING");
            status.setText(EchoLink.Stage.ENDING.label);
            talk.setText("Signing out…");
            talk.setBackground(shape(card,18));talk.setTextColor(muted);
            mute.setEnabled(false);
            hint.setText("");
            talk.setEnabled(false);ptt.setEnabled(false);
        }
        boolean mic=allowed(),blocked=!mic&&micBlocked();
        action.setText(mic?(comparing()?"Stop playback":"Stop test"):blocked?"Open app settings":"Allow microphone");
        action.setBackground(shape(mic?card:mint,16));action.setTextColor(mic?mint:base);
        SetupStep step=SetupStep.next(!net&&!diagnostic&&!busy&&!held&&!dial.active&&!switching&&!audioStopped,
            !station().isEmpty(),mic,blocked);
        // Keep setup actions visible on short screens. Favorites remain available in navigation.
        if(audioStopped&&!net&&!diagnostic&&!busy&&!held){
            status.setText(journal.companion()?"Companion stopped":"Audio stopped");hint.setVisibility(View.GONE);
            connectRow.setVisibility(View.VISIBLE);
            network.setText(journal.companion()?"Resume companion":"Open Sound settings");network.setEnabled(true);network.setAlpha(1f);
            if(serviceBlocked){
                selector.setVisibility(View.GONE);
                modeLabel.setText("Radio paused");
                status.setText("Android blocked startup");
                state.setText("Keep Conduit open and retry");
                network.setText(mic?"Try again":blocked?"Open app settings":"Allow microphone");
                action.setVisibility(View.GONE);
            }
        }
        if(handsetIssue!=null&&!phone&&!journal.companion()&&!net&&!audioStopped&&!ready&&mic&&step==SetupStep.NONE){
            if(compactRadio){
                selector.setVisibility(View.GONE);
                modeLabel.setText("Handset setup");modeLabel.setTextColor(mint);
                network.setBackground(shape(mint,16));
            }
            status.setText(handsetIssue.title);
            state.setText("Motorola only");
            hint.setVisibility(View.VISIBLE);hint.setText(handsetIssue.detail);
            connectRow.setVisibility(View.VISIBLE);
            network.setEnabled(!nearbyPending);network.setAlpha(nearbyPending?.5f:1f);
            network.setText(handsetAction());
        }
        if(!net&&!diagnostic&&!ready&&!phone&&!journal.companion()&&mic&&link!=null&&step==SetupStep.NONE){
            state.setText("Motorola only");
            if(link.checking)status.setText("Checking handset…");
            else status.setText("Waiting for Kodiak");
            hint.setVisibility(compactRadio?View.GONE:View.VISIBLE);
            hint.setText(link.checking?"Waiting for button controls":"Turn on the Motorola. Restart it if it’s already on.");
            if(compactRadio){
                selector.setVisibility(View.GONE);
                modeLabel.setText("Handset setup");
                modeLabel.setTextColor(mint);
                if(!link.checking)state.setText("Turn on or restart the Motorola");
            }
            connectRow.setVisibility(View.GONE);
        }
        if(step!=SetupStep.NONE){
            selector.setVisibility(View.GONE);
            modeLabel.setText(step==SetupStep.STATION?"Welcome to Conduit":"Voice setup");
            modeLabel.setTextColor(mint);
        }
        if(step==SetupStep.STATION){
            connectRow.setVisibility(View.VISIBLE);
            network.setEnabled(true);network.setAlpha(1f);network.setText("Set call sign");
            hint.setVisibility(View.GONE);
            if(!mic||ready){
                status.setText("DMR · D-STAR · M17 · YSF · P25 · NXDN");
                state.setText(journal.companion()?"Silent companion":phone?"One shared call sign":"Motorola only");
                state.setTextColor(muted);
            }
            action.setBackground(shape(card,16));action.setTextColor(mint);
        }else if(step==SetupStep.MICROPHONE||step==SetupStep.SETTINGS){
            status.setText(blocked?"Permissions → Microphone → Allow":"Conduit needs microphone access for voice.");
            state.setText(blocked?"Change this in Android settings":headset?"Bluetooth headset":phone?"No handset needed":"Motorola only");
            state.setTextColor(muted);
        }
        boolean voice=mute.getVisibility()==View.VISIBLE;
        if(compactRadio){
            boolean compactNetwork=voice&&online&&!switching&&(!dial.active||dial.canArrow())&&!echo.session();
            if(compactNetwork){
                if(reflectorReadOnly())state.setText("Reflector RX only");
                else if(master.listenOnly)state.setText(headset?"Listen only · Bluetooth":phone?"Listen only · Device":"Listen only · Motorola");
                if(!echo.active&&master.tgif==null&&!notice.recovering())hint.setVisibility(View.GONE);
            }
            // Split the correction over the two existing lines on short displays.
            if(Destination.OWN_ID.contentEquals(status.getText())||"That’s your DMR ID".contentEquals(status.getText())){
                status.setText("That’s your DMR ID");
                state.setText("Pick another contact");
            }
        }
        boolean canReplay=ptt.getVisibility()==View.VISIBLE;
        playbackRow.setVisibility(voice||canReplay?View.VISIBLE:View.GONE);
        if(controlRow!=null)controlRow.setVisibility(voice||canReplay||connectRow.getVisibility()==View.VISIBLE?View.VISIBLE:View.GONE);
        // Keep both targets in the same place as calls start and end.
        ptt.setVisibility(voice||canReplay?View.VISIBLE:View.GONE);
        if(!canReplay)ptt.setEnabled(false);
        ptt.setAlpha(ptt.isEnabled()?1f:.55f);
        ptt.setContentDescription(ptt.getText());
        ptt.setText(end?"End PTT":rx.replaying?"Stop replay":rx.playing!=null?"Skip":"Replay");
        mute.setContentDescription(mute.getText());
        mute.setText(rx.muted?"Unmute":"Mute");
        Handoff.Issue issue=dial.issue;
        boolean show=!switching&&!diagnostic&&issue!=null&&(!issue.initial||master==null)&&issue.matches(status.getText(),online,groups.selected);
        if(issueDialog!=null&&(shownIssue!=issue||!show))
            issueDialog.dismiss();
        switchIssue.setVisibility(show?View.VISIBLE:View.GONE);
        if(show)callerLine.setVisibility(View.GONE);
        boolean named=callerLine.getVisibility()==View.VISIBLE;
        String currentStatus=status.getText().toString();
        boolean speaker=named&&!held&&!rx.muted&&journal.shown.label(currentStatus,rx.replaying);
        if(speaker&&notice==Handoff.Notice.NONE&&!switching&&online)badge.setText(rx.replaying?"REPLAY":"RECEIVING");
        if(ready&&ble.needsTidRelease()&&!calls.active&&!busy&&!held&&!show&&!named
                &&!journal.companion()&&(!net||online&&!master.listenOnly&&!reflectorReadOnly())){
            state.setText("TID-MIC · Tap and release PTT to enable");
            state.setTextColor(0xffffc183);
        }
        state.setVisibility(show||named&&!speaker?View.GONE:View.VISIBLE);
        status.setVisibility(show||speaker?View.GONE:View.VISIBLE);
        if(show){
            if(!online)hint.setVisibility(View.GONE);
            switchIssue.setText(issue.outcome+"\n"+(compactRadio||issue.initial?"":Destination.target(issue.requested)+" · ")+issue.title+"  ›");
            switchIssue.setContentDescription(issue.message+(issue.initial?". Open connection details":". Open switch details"));
        }
        if(compactRadio&&diagnostic){
            badge.setText("TEST");
            // Use a single line for the idle route or active feedback on short screens.
            boolean idleTest="Ready to record".equals(currentStatus)||"Ready to compare".equals(currentStatus);
            state.setVisibility(idleTest?View.VISIBLE:View.GONE);
            status.setVisibility(idleTest?View.GONE:View.VISIBLE);
            if(talk.getVisibility()==View.VISIBLE){
                hint.setVisibility(View.GONE);
                if(!held&&!busy)talk.setText("Hold to test · 15 s max");
            }else if(clips!=null)hint.setVisibility(View.GONE);
            else if(!held&&!busy)hint.setText("PTT · 15 s max");
        }
        if(calls.active){
            talk.setEnabled(false);ptt.setEnabled(false);mute.setEnabled(false);
            plus.setEnabled(false);minus.setEnabled(false);favorites.setEnabled(false);
            shortcuts.setEnabled(false);goTo.setEnabled(false);
            for(Button choice:choices)choice.setEnabled(false);
            if(online||diagnostic){
                badge.setText("PAUSED");
                status.setText(calls.reason());
                status.setVisibility(View.VISIBLE);callerLine.setVisibility(View.GONE);
                talk.setVisibility(View.GONE);
                hint.setVisibility(View.VISIBLE);
                hint.setText(rx.muted?"Radio stays muted":calls.unavailableNow()?"Retrying audio automatically":diagnostic?"Wait until the call ends":"Audio resumes with the next caller");
            }
        }
        if(!echo.active&&hint.length()==0)hint.setVisibility(View.GONE);
        localInfo.display();
        favoriteLabel();
        if(echo.active)echo.refreshTimer();
    }
    EditText field(LinearLayout box,String hint,int flags){
        EditText t=new EditText(this);
        t.setHint(hint);t.setSingleLine(true);t.setInputType(flags);
        t.setTextSize(16);t.setSaveEnabled(false);
        t.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        t.setMinHeight(dp(48));box.addView(t,new LinearLayout.LayoutParams(-1,-2));
        return t;
    }
    EditText loginField(LinearLayout box,String title,String hint,int flags){
        TextView name=label(title,14,mint);name.setGravity(Gravity.START);
        name.setPadding(dp(4),dp(12),0,0);box.addView(name);
        EditText field=field(box,hint,flags);
        field.setId(View.generateViewId());name.setLabelFor(field.getId());
        return field;
    }
    void manage(){NetworkLogin.open(this,false);}
    void settings(){NetworkLogin.open(this,false);}
    void join(String call,int id,String host,int tg,byte[] secret,boolean remember){
        if(Destination.homebrew(tg))throw new IllegalArgumentException("Check the BrandMeister group");
        join(call,id,host,tg,secret,remember,false);
    }
    void join(String call,int id,String host,int tg,byte[] secret,boolean remember,boolean parrot){
        join(call,id,host,tg,secret,remember,parrot,null);
    }
    void join(String call,int id,String host,int tg,byte[] secret,boolean remember,boolean parrot,String ref){
        join(call,id,host,tg,secret,remember,parrot,ref,null);
    }
    void join(String call,int id,String host,int tg,byte[] secret,boolean remember,boolean parrot,String ref,String sealed){
        join(call,id,host,tg,secret,remember,parrot,ref,sealed,null);
    }
    final class Session implements Master.Listener{
        String record;
        Master client; String pending;
        void ui(Runnable r){runOnUiThread(()->{if((master==client||joining==client)&&foreground&&!watch.waiting())r.run();});}
        public void station(String name){ui(()->{if(master==client)rx.station=name;});}
        public boolean listenOnly(){return Main.this.listenOnly()||journal.companion();}
        public boolean usePositions(){
            return journal.prefs.getBoolean("bearing",false)&&journal.prefs.getBoolean("dprs",false);
        }
        public void grid(String caller,String locator){ui(()->{
            if(master==client&&online&&!switching&&usePositions()&&rx.playing!=null&&
                rx.receiving==rx.playing&&!rx.muted&&caller.equals(rx.playing.station))
                compass.caller(caller,locator);
        });}
        public void echoProgress(){ui(()->{
            if(!client.cancelled&&!client.connected&&(joining==client||!online||
                client.el!=null&&client.el.stage==EchoLink.Stage.ENDING))update();
        });}
        public void channelChanged(){ui(()->{
            if(master==client&&online&&!switching&&echo.yieldOpening(client))return;
            if(master==client&&visible&&online&&!held&&!switching&&!client.cancelled
                    &&!isFinishing()&&!isDestroyed())update();
        });}
        public void routeConfirmed(){ui(()->{
            if(master!=client||!online||switching||client.cancelled||client.checkingRoute()||
                watch.transmitHold()!=null||isDestroyed()||isFinishing())return;
            // A new press might already own the mic. Do not invalidate it on confirmation.
            notice();
            if(!echo.active&&!calls.active&&!rx.muted&&rx.playing==null&&CHECKING_STATION.contentEquals(status.getText()))
                message(listeningStatus());
            else update();
        });}
        public void nodeIdentified(){ui(()->{
            if(master==client&&online&&client.connected&&!client.cancelled)update();
        });}
        public void online(){ui(()->{
            if(joining==client&&joinDeadline!=null&&android.os.SystemClock.elapsedRealtime()>=joinUntil){
                joinDeadline.run();return;
            }
            if(joining==client&&watch.staleSwitch(client)){
                client.disconnect();
                failed("Network changed • select the favorite again");
                return;
            }
            if(!Handoff.canCommit(master,joining,client)||!watch.acceptsLogin(client))return;
            echo.interruptInput();journal.clear();if(compass!=null)compass.reset();
            if(joining==client){
                Master previous=master;master=client;releasePending();previous.disconnect();rx.clear();
            }
            // A network retry can outlive a phone call without a mode callback.
            // Recheck only accepted logins, before publishing the channel state.
            calls.resume();
            if(client.el!=null||client.iax!=null||client.star!=null||client.m17!=null||client.ysf!=null||client.nxdn!=null||client.p25!=null){
                groups.select(client.el!=null||client.iax!=null||client.nxdn!=null||client.p25!=null||client.ysf!=null||client.m17!=null?client.tg:Destination.reflector(client.target()));watch.confirmed(client,client.el!=null||client.iax!=null?record:null);
                if(client.iax!=null)AslDirectory.identify(client);
                if(switching)dial.result=1;switching=false;online=true;notice();message(listeningStatus());return;}
            if(client.parrot){watch.confirmed(client,null);online=true;rx.muted=false;notice();message("Parrot ready • hold PTT to test");return;}
            boolean moved=switching;
            online=true;switching=false;groups.select(client.tg);
            if(moved)dial.result=1;
            boolean saved=pending==null||login.save(pending);
            if(saved&&pending!=null)record=pending;
            watch.confirmed(client,record);notice();
            pending=null;
            message(saved?listeningStatus():"Listening • could not save login");
        });}
        private boolean advanceRoute(){
            if(client.iax==null||!client.iax.canAdvance()||watch.connecting()&&!watch.initialRoute(client)||
                    !Handoff.canCommit(master,joining,client)||joining!=client&&online||
                    isFinishing()||isDestroyed()||!ready||record==null)return false;
            if(joining==client&&!watch.mayRetrySwitch(joinUntil))return false;
            Session next=new Session();
            next.record=record;
            try{
                next.client=ServiceRoute.open(getApplicationContext(),client,client.tg,record,
                    new Pocket.Events(next),phone,headset,journal.companion());
            }catch(Exception changed){return false;}
            // Resolve again before each try. Never reuse a WT token, carry
            // over a transmit permit or repeat a previously attempted address.
            next.client.iax.advanceFrom(client.iax);
            watch.advanced(client,next.client);
            if(joining==client)joining=next.client;
            else master=next.client;
            client.disconnect();
            notice();message("Trying another route to "+next.client.target()+"…");
            if(joining==next.client)watch.startSwitch(next.client);
            else watch.startPrepared(next.client);
            return true;
        }
        public void failed(String reason){ui(()->{
            if(advanceRoute())return;
            String why=AslPortal.waitNotice(reason,SystemClock.elapsedRealtime());
            switch(Handoff.failed(master,joining,client,online)){
                case STALE:return;
                case KEEP_ACTIVE:
                    releasePending();switching=false;
                    if(watch.resumePrevious(calls)){journal.toast(why);return;}
                    dial.failed(why);notice();return;
                case WAIT_FOR_REPLACEMENT:
                    online=false;rx.clear();journal.clear();notice();
                    message("Previous connection lost • joining "+joining.target());return;
                case DISCONNECT:
                    if(joining==client&&master!=null&&master.listener instanceof Pocket.Events){
                        String original=((Pocket.Events)master.listener).failure();
                        if(watch.recoverable(master,original)){
                            client.disconnect();releasePending();switching=false;
                            if(watch.failed(master,original)){journal.toast(why);return;}
                        }
                    }
                    break;
            }
            if(watch.failed(client,reason))return;
            boolean changing=switching;
            int attempted=displayDestination();
            Handoff.Issue initial=!changing&&!online&&!client.parrot&&client.tg==attempted
                ?Handoff.Issue.login(groups.selected,attempted,why):null;
            String error=Handoff.connectionError(groups.selected,attempted,why);
            disconnect();
            if(changing)dial.failed(why);
            else{
                // cancel() invalidates the announcement worker, including its cleanup.
                dial.abort();cancel();dial.issue=initial;message(initial==null?error:initial.message);
            }
        });}
        Incoming liveOutput(){
            return client!=null&&!client.parrot&&master==client&&foreground&&online&&
                    !switching&&!watch.waiting()&&!journal.companion()&&!rx.tail.skipping()&&!calls.blocked()?rx:null;
        }
        public void audio(int from,byte[] data){audio(from,data,0);}
        Incoming.MuteGate muteGate(){return rx.muteGate;}
        CallPause.PressGuard audioGuard(){return calls.pressGuard();}
        public void audio(int from,byte[] data,int skipped){
            audio(from,data,skipped,audioGuard(),Long.MIN_VALUE,Long.MIN_VALUE);
        }
        void audio(int from,byte[] data,int skipped,CallPause.PressGuard queued,long arrived,long ready){
            ui(()->{
                if(master!=client||!online||switching&&joining==null)return;
                // Keep the old end marker for companion logging, but never start
                // a recording or a suggested contact from a skipped fragment.
                boolean pause=calls.blockedForAudio(rx.tail,data==null,queued,arrived);
                if(!rx.tail.accept(switching||pause,data==null)||pause)return;
                if(client.parrot && data!=null)echo.received();
                if(journal.companion()&&(client.el!=null||client.iax!=null))return;
                if(journal.companion())journal.observe(from,client.star==null&&client.m17==null&&client.ysf==null?null:rx.station,data==null);
                else {
                    boolean inCall=rx.receiving!=null;
                    rx.packet(from,data,skipped,arrived,ready);
                    // Skip can finish playback before the network end arrives.
                    if(inCall&&rx.receiving==null&&visible&&!held)update();
                }
            });
        }
    }
    void join(String call,int id,String host,int tg,byte[] secret,boolean remember,boolean parrot,String ref,String sealed,IaxNode node){
        Session session=new Session();session.record=sealed;
        Pocket.Events events=new Pocket.Events(session);
        session.client=ref!=null&&Destination.echoLink(ref)?ServiceRoute.echo(getApplicationContext(),call,tg,secret,events):node!=null?ServiceRoute.iax(getApplicationContext(),call,node,secret,events):ref!=null&&(Destination.nxdn(ref)||Destination.p25(ref))?new Master(call,id,tg,events):ref!=null&&Destination.ysf(ref)?new Master(call,tg,events):ref!=null&&Destination.m17(ref)?new Master(call,m17Entry(tg),Destination.module(tg),events,tg==Destination.M17_ECHO):ref==null?new Master(call,id,Destination.homebrew(tg)?LoginInput.endpointHost(host):host,Destination.homebrew(tg)?LoginInput.endpointPort(host):54006,tg,secret,events,parrot):new Master(call,ref,(char)tg,host,ref.startsWith("XRF")?DExtra.PORT:20001,events);
        ServiceRoute.guardSetup(getApplicationContext(),session.client);
        if(remember){
            try{session.pending=login.seal(call,id,host,secret);}
            catch(Exception e){
                Arrays.fill(session.client.key,(byte)0);
                throw new IllegalArgumentException("Encryption unavailable. Uncheck Save to connect once.");
            }
        }
        if(!switching&&watch.connecting())session.client.recoverFrom(master);
        if(master!=null&&switching&&master.el!=null&&session.client.el!=null){
            // A station cannot register twice. Release the old call before signing in again.
            watch.clear();master.disconnect();online=false;rx.clear();journal.clear();compass.reset();
        }
        if(master!=null&&switching){
            rx.pauseForSwitch();compass.dismissBearing();
            joining=session.client;
            watch.monitorSwitch();
            scheduleJoin(android.os.SystemClock.elapsedRealtime()+(joining.el!=null?170000:50000));
            notice();message("Joining "+joining.target());watch.startSwitch(joining);
            return;
        }
        master=session.client;
        // Start the login deadline on the first dial, including directory and proxy setup.
        // Pocket retains this same monitor and deadline across screen changes.
        if(!watch.connecting())watch.beginInitial(master,session.record);
        clips=null;notice();message(star()||master.el!=null||master.iax!=null||master.nxdn!=null||master.p25!=null||master.ysf!=null||master.m17!=null?"Linking "+master.target()+"…":"Connecting to master…");watch.startPrepared(master);
    }
    boolean nearbyDenied(){return getSharedPreferences("permissions",0).getBoolean("nearbyDenied",false);}
    boolean nearbyBlocked(){return nearbyDenied()&&!shouldShowRequestPermissionRationale("android.permission.BLUETOOTH_CONNECT");}
    void askNearby(){
        if(nearbyPending||!visible)return;
        nearbyPending=true;
        requestPermissions(new String[]{"android.permission.BLUETOOTH_CONNECT"},2);
    }
    String handsetAction(){
        return handsetIssue==HandsetIssue.PERMISSION&&nearbyBlocked()?"Open app settings":handsetIssue.action;
    }
    void bluetoothSettings(){
        try{startActivity(new android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));}
        catch(android.content.ActivityNotFoundException|SecurityException e){journal.toast("Open Android Settings → Bluetooth");}
    }
    void recoverHandset(){
        if(handsetIssue==null||link!=null||ready||busy||held||!visible)return;
        switch(handsetIssue){
            case PERMISSION:
                if(nearbyBlocked())openPermissions();else askNearby();
                break;
            case OTHER_MODE:RadioPages.open(this,RadioPages.KODIAK);break;
            case DISABLED:case MULTIPLE:case UNPAIRED:bluetoothSettings();break;
            case UNAVAILABLE:journal.openPage(SettingsPage.AUDIO);break;
            case UNSTABLE:case TIMEOUT:case SETUP:handsetRetry.reset();listen();break;
        }
    }
    AudioRecovery recovery(){
        return AudioRecovery.next(allowed(),ready,journal.companion(),phone,audioStopped,link!=null,handsetIssue!=null);
    }
    void resumeAudio(){
        if(!visible||master!=null||busy||held||switching||dial.active||joining!=null||diagnostic){
            journal.toast("Return to the idle radio first");return;
        }
        switch(recovery()){
            case MIC:audioStopped=false;askMic();break;
            case ISSUE:recoverHandset();break;
            case WAIT:case READY:update();break;
            default:listen();
        }
    }
    void listen(){
        serviceBlocked=false;audioStopped=false;handsetIssue=null;
        if(phone||journal.companion()){if(!ready){ready=true;notice();ble.start();message("Choose a favorite and connect");}else update();return;}
        if(Build.VERSION.SDK_INT>=31&&checkSelfPermission("android.permission.BLUETOOTH_CONNECT")!=PackageManager.PERMISSION_GRANTED){
            handsetIssue=HandsetIssue.PERMISSION;
            if(HandsetIssue.askAutomatically(nearbyDenied(),nearbyPending,visible))askNearby();
            message(handsetIssue.title);
            return;
        }
        if(link!=null)return;
        sessionClock.removeCallbacks(retryMotorola);
        int delay=handsetRetry.remaining(android.os.SystemClock.elapsedRealtime());
        if(delay<0){
            handsetIssue=HandsetIssue.UNSTABLE;
            message(handsetIssue.title);return;
        }
        if(delay>0){
            message("Motorola offline • retrying…");
            sessionClock.postDelayed(retryMotorola,delay);
            return;
        }
        if(nearbyDenied())getSharedPreferences("permissions",0).edit().remove("nearbyDenied").apply();
        link=new Handset(this);link.start();message("Starting handset…");
    }
    void disconnect(){
        watch.clear();
        journal.clear();if(compass!=null)compass.reset();
        if(joining!=null){joining.disconnect();releasePending();}
        echo.reset();
        if(master!=null)master.disconnect();
        master=null;online=false;switching=false;rx.clear();notice();
    }
    void stop(){stop(false);}
    private void stop(boolean kept){stop(kept,false);}
    private void stop(boolean kept,boolean keepButton){
        audioAction.clear();sessionClock.removeCallbacksAndMessages(null);serviceEpoch++;ble.changingAudio(keepButton);
        if(form!=null)form.dismiss();
        handsetIssue=null;ready=false;dial.abort();disconnect();if(!kept)Pocket.stop(this);
        controls.reset();
        if(link!=null){link.endHandshake();link.stopLink();}link=null;ready=false;clips=null;address=null;cancel();
    }
    private final Runnable retryMotorola=()->{
        if(!audioStopped&&foreground&&!phone&&!ready&&link==null&&handsetIssue==null)listen();
    };
    void lost(HandsetIssue issue){
        if(issue==null)handsetRetry.afterLoss(link.closedAt);
        stop();
        if(!foreground)return;
        if(issue!=null){
            handsetIssue=issue;
            if(issue==HandsetIssue.PERMISSION)getSharedPreferences("permissions",0).edit().putBoolean("nearbyDenied",true).apply();
            message(issue.title);return;
        }
        listen();
    }
    void event(String e){
        if(Handset.STOP_ONLY.equals(e)){
            if(echo.active)controls.orange(true);
            return;
        }
        if(e.equals("listen"))message("Power the Motorola off and on for physical PTT.");
        if(e.equals("100")){
            Audio.handsetVolume.connected();
            if(ready){controls.handsetRestart();return;}
            echo.reset();controls.reset();ready=true;notice();ble.start();
            message("Hold orange, then use volume + or −");
        }
        if(e.equals("102")||e.equals("103"))controls.motorola(e.equals("102"));
        if(e.equals("116")||e.equals("117"))controls.orange(e.equals("116"));
    }
    void cancel(){if(echo.active){echo.reset();notice();}if(rx.playing!=null)rx.skip();generation++;held=false;busy=false;source="";message("Stopped");}
    void down(String which){
        if(journal.companion())return;
        if(calls.active || !diagnostic || !visible || dial.active || dial.pressed || master!=null || busy || !foreground || !allowed() || !ready)return;
        source=which;held=true;clips=null;runAudio(true);
    }
    void up(String which){
        if(source.equals(which)){held=false;source="";update();}
    }
    private String playbackName(int choice){
        if(m17Test(choice))return labels[choice]+(testLighter?" · Lighter":" · Standard");
        if(choice!=1||filteredMode<2||clips==null)return labels[choice];
        return "Filtered · "+labels[filteredMode]+" "+TxGain.label(filteredDb);
    }
    void select(int i){
        if(!canCompare())return;
        mode=i;
        if(clips!=null)runAudio(false);
        else update();
    }
    void post(int g,Runnable r){runOnUiThread(()->{if(g==generation && foreground)r.run();});}
    void runAudio(boolean record){
        final int g=++generation,choice=mode;
        final boolean lighter=testLighter;
        final PttInput press=record&&"ble".equals(source)?ble.press():null;
        final short[][] previous=clips;
        final int reference=choice>=2?choice:record?1:filteredMode;
        final int priorGain=record?TxGain.DMR.read(this):filteredMode>=2?TxGain.preview(filteredMode).read(this):filteredDb;
        final int eq=testEQ;
        final boolean calibrate=record&&autoSetup;
        final int trial=!record&&previewGain.isChecked()&&measurement!=null?measurement.db:MicSetup.NONE;
        if(record){previewGain.setChecked(false);measurement=null;autoSaved=false;}
        if(!record)comparisonGeneration=g;
        busy=true;message(headset?"Opening Bluetooth audio…":phone?"Opening device audio…":"Opening Motorola audio…");
        worker.execute(()->{
            if(g!=generation)return;
            try(Audio a=new Audio(this,()->g==generation)){
                a.open();
                short[][] data=previous==null?null:previous.clone();
                if(record){
                    short[] raw=a.capture(()->held && g==generation,()->post(g,()->{if(held)message("Speak now  •  15 seconds max");}),press);
                    post(g,()->{held=false;source="";message("Processing audio…");});
                    data=new short[labels.length][];data[0]=raw;
                    if(g!=generation)return;
                    if(raw==null||raw.length==0)throw new IllegalStateException("Try a longer sample");
                }
                // Re-render from the same original when the user adjusts transmit gain.
                final MicSetup check=record?MicSetup.measure(data[0],eq,()->g==generation):null;
                if(g!=generation)return;
                final boolean apply=calibrate&&check.db!=MicSetup.NONE;
                final int gain=apply?check.db:trial!=MicSetup.NONE?trial:choice>=2?TxGain.preview(choice).read(this):priorGain;
                if(choice>=1)try(PcmFilter.Trim trim=MicSetup.trim(this,gain,eq,apply||trial!=MicSetup.NONE)){
                    short[] sample=choice==1?PcmFilter.preview(data[0],reference,()->g==generation)
                        :choice<=3?render(data[0],choice)
                        :choice==11?YsfVoice.compareNxdn(data[0],()->g==generation)
                        :choice==10?PcmFilter.compare(data[0],G711.ULAW,()->g==generation)
                        :choice==9?GsmVoice.compare(data[0],()->g==generation)
                        :choice==8?PcmFilter.compare(data[0],G711.ULAW,()->g==generation)
                        :choice==7?Imbe.compare(data[0],()->g==generation)
                        :choice==6?YsfVoice.compare(data[0],()->g==generation)
                        :Codec2.compare(data[0],choice==4,()->g==generation,lighter);
                    if(g!=generation)return;
                    if(sample==null)throw new IllegalStateException("Could not process the sample. Try again.");
                    data[choice]=sample;
                }
                final short[][] done=data;
                post(g,()->{
                    if(record)measurement=check;
                    if(apply&&diagnostic&&master==null){
                        check.save(this,eq);autoSaved=true;autoSetup=false;
                    }
                    clips=done;comparisonGeneration=g;
                    filteredMode=reference;filteredDb=gain;
                    message("Playing "+playbackName(choice));
                });
                a.play(Speaker.voice(done[choice],a.builtInSpeaker(),boost),choice==0?16000:8000,a.speaker);
            }catch(Exception ex){
                Log.w("RelayVoice","Local audio failed");
                post(g,()->{busy=held=false;source="";message(ex.getMessage()==null?"Check headset audio":ex.getMessage());});return;
            }
            post(g,()->{busy=false;message("Ready to compare");});
        });
    }
}
