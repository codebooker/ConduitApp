package local.relay.voice;

import android.app.*;
import android.graphics.Typeface;
import android.view.*;
import android.widget.*;

/** Shared radio and logbook preferences. Dialog keeps the existing audio session alive. */
final class SettingsPage extends TabPage {
    final Main m;
    final Journal j;
    final LinearLayout body;
    final ScrollView scroll;
    final EditText query;
    final LinearLayout searchBar;
    final Button clearSearch;
    final TextView noMatches;
    final Button back,sizeButton;
    final TextView title;
    final int first;
    int page, offset;
    String previewStation="";
    LinearLayout group;
    static final int HOME=0, LOG=1, QRZ=2, AUDIO=3, KEYS=4, TEST=5, COMPASS=6, DEVICE=7, BOOST=8, RELEASE=9, SWITCH=10, TIMER=11, DISPLAY=12, BUTTONS=13, ASSIGN=14, RESET_KEYS=15, COMPASS_TIME=16, NOTIFICATIONS=17, BLE=18, NETWORKS=19, VOICE=20, TX_LEVELS=21, TX_GAIN=22, LOCAL=23, NAMES=24, SIZE=25, PERMIT=26, MOTOROLA=27, IDENTITY=28;
    private TxGain txMode=TxGain.P25;
    final ButtonSetup buttons;
    int timerPhase=1;
    boolean nextPhone,nextHeadset;
    private int outputOrigin=DEVICE,audioOrigin=AUDIO;
    static final String[] TITLES={"Settings","Recording & transcripts","QRZ Logbook","Sound","Push to talk","Audio tests","Caller compass","Audio device","Speaker boost","Stop audio","Switch audio","Transmit timer","On-screen PTT","Device buttons","Assign button","Reset buttons","Display time","Radio notifications","Bluetooth PTT","DMR networks","Favorite announcements","Transmit gain","Transmit level","Time & temperature","Preferred names","Interface size","Talk permit tone","Motorola handset","Call sign & radio IDs"};
    SettingsPage(Main ui,int start){
        super(ui);
        m=ui;j=ui.journal;first=page=start;
        if(start==BLE)m.ble.enterPanel();
        buttons=new ButtonSetup(this);
        LinearLayout root=col();root.setBackgroundColor(m.base);
        LinearLayout bar=m.box(true);bar.setPadding(d(10),0,d(14),0);
        back=m.button("‹ Back",m.card,m.mint);back.setTextSize(17);back.setOnClickListener(v->leave());
        bar.addView(back,new LinearLayout.LayoutParams(-2,d(50)));
        title=text("",22,m.white,true);title.setPadding(d(15),0,0,0);title.setMaxLines(2);m.fit(title,14,22);
        bar.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        sizeButton=m.button("Interface size",m.base,m.mint);sizeButton.setMaxLines(1);m.fit(sizeButton,12,15);
        sizeButton.setOnClickListener(v->open(SIZE));
        bar.addView(sizeButton,d(128),d(48));root.addView(bar);
        searchBar=m.box(true);
        searchBar.setBackground(m.shape(m.card,11));
        searchBar.setFocusableInTouchMode(true);
        query=new EditText(m);query.setHint("Search settings");query.setSingleLine();
        query.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        query.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        query.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH|android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        query.setTextSize(16);query.setTextColor(m.white);query.setHintTextColor(m.muted);
        query.setBackground(null);query.setPadding(d(12),0,d(8),0);
        query.setOnEditorActionListener((v,id,e)->{hideKeyboard();return true;});
        searchBar.addView(query,new LinearLayout.LayoutParams(0,d(48),1));
        clearSearch=m.button("×",m.card,m.mint);clearSearch.setContentDescription("Clear search");
        clearSearch.setOnClickListener(v->query.setText(""));searchBar.addView(clearSearch,d(48),d(48));
        LinearLayout.LayoutParams searchSize=new LinearLayout.LayoutParams(-1,-2);
        searchSize.setMargins(d(14),0,d(14),d(6));root.addView(searchBar,searchSize);
        noMatches=text("No matching settings",16,m.muted,false);
        noMatches.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        scroll=new ScrollView(m);body=col();body.setPadding(d(14),0,d(14),d(16));scroll.addView(body);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        RadioTabs.install(this,m,root,RadioTabs.bar(m,RadioTabs.SETTINGS));render();
        query.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(android.text.Editable s){
                if(page==HOME){filterHome();scroll.scrollTo(0,0);}
            }
        });
        onClose(()->{m.ble.leavePanel();buttons.clear();if(j.page==this)j.page=null;});
    }
    int d(int n){return m.dp(n);}
    LinearLayout col(){LinearLayout v=m.box(false);v.setGravity(Gravity.START);return v;}
    TextView text(String s,int size,int color,boolean bold){
        TextView t=m.label(s,size,color);t.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        if(bold)t.setTypeface(Typeface.DEFAULT_BOLD);return t;
    }
    void section(String label){
        TextView t=text(label,15,m.mint,true);t.setAccessibilityHeading(true);t.setPadding(d(4),d(body.getChildCount()==0?0:12),0,d(5));body.addView(t);
        group=col();group.setBackground(m.shape(m.card,11));body.addView(group);
    }
    TextView note(String s){
        TextView t=text(s,16,m.muted,false);t.setLineSpacing(d(2),1);t.setPadding(d(5),d(12),d(5),0);body.addView(t);return t;
    }
    private void targetControl(){
        LinearLayout row=m.box(true);
        row.setPadding(d(12),d(4),d(12),d(6));
        TextView value=text("",16,m.white,true);
        value.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        row.addView(value,new LinearLayout.LayoutParams(0,-2,1));
        Button less=m.button("−",m.base,m.mint),more=m.button("+",m.base,m.mint),auto=m.button("Auto",m.base,m.mint);
        less.setContentDescription("Lower target peak");more.setContentDescription("Raise target peak");
        for(Button b:new Button[]{less,more,auto}){
            b.setPadding(0,0,0,0);
            row.addView(b,new LinearLayout.LayoutParams(d(b==auto?64:48),d(48)));
        }
        Runnable refresh=()->{
            int db=m.rx.targetPeak;
            value.setText("Target peak\n"+(db==0?"Auto":db+" dBFS"));
            less.setEnabled(db!=ReceiveLevel.MIN_DB);more.setEnabled(db!=ReceiveLevel.MAX_DB);auto.setEnabled(db!=0);
        };
        View.OnClickListener change=v->{
            int db=m.rx.targetPeak==0?-13:m.rx.targetPeak;
            m.rx.targetPeak=v==auto?0:db+(v==more?1:-1);
            m.getSharedPreferences("audio",0).edit().putInt("targetPeak",m.rx.targetPeak).apply();
            refresh.run();
        };
        less.setOnClickListener(change);more.setOnClickListener(change);auto.setOnClickListener(change);
        refresh.run();group.addView(row);
        TextView hint=text("A fixed target bypasses speaker boost for calls. RX shows the original level.",14,m.muted,false);
        hint.setPadding(d(12),0,d(12),d(8));group.addView(hint);
    }
    void row(String label,String value,Runnable action){item(label,value,null,action);}
    void item(String label,String value,Boolean on,Runnable action){item(label,value,on,action,false);}
    void choice(String label,String value,boolean selected,Runnable action){item(label,value,selected,action,true);}
    private void item(String label,String value,Boolean on,Runnable action,boolean choice){
        if(group.getChildCount()>0){
            View divider=new View(m);divider.setBackgroundColor(0xff2b4050);
            LinearLayout.LayoutParams l=new LinearLayout.LayoutParams(-1,d(1));l.setMargins(d(16),0,d(16),0);group.addView(divider,l);
        }
        LinearLayout r=m.box(true);r.setPadding(d(12),d(6),d(12),d(6));r.setMinimumHeight(d(48));
        TextView name=text(label,16,m.white,true);
        View labels=value.isEmpty()?name:CompactUi.pair(m,name,text(value,14,m.muted,false));
        LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(0,-2,1);size.setMarginEnd(d(9));
        r.addView(labels,size);
        TextView end=text(choice?(on?"✓":"○"):on==null?"›":on?"On":"Off",on==null?22:15,on==null?m.mint:on?m.base:m.white,true);
        if(choice){r.setSelected(on);end.setTextColor(on?m.mint:m.muted);end.setTextSize(22);}
        else if(on!=null){end.setBackground(m.shape(on?m.mint:0xff364e60,16));end.setPadding(d(12),d(5),d(12),d(5));}
        r.addView(end);r.setFocusable(true);r.setContentDescription(label+". "+value+(choice?"":on==null?"":on?". On":". Off"));
        android.util.TypedValue ripple=new android.util.TypedValue();
        m.getTheme().resolveAttribute(android.R.attr.selectableItemBackground,ripple,true);
        if(ripple.resourceId!=0)r.setForeground(m.getDrawable(ripple.resourceId));
        r.setOnClickListener(v->{if(page==HOME)hideKeyboard();if(m.held||m.dial.active||m.switching){j.toast("Finish talking or switching first");return;}action.run();});
        if(page==HOME)r.setTag(label);
        group.addView(r);
    }
    private void hideKeyboard(){
        if(!query.hasFocus())return;
        m.getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(query.getWindowToken(),0);
        searchBar.requestFocus();
    }
    private void filterHome(){
        SettingsFilter filter=new SettingsFilter(query.getText().toString());
        clearSearch.setVisibility(query.length()==0?View.GONE:View.VISIBLE);
        boolean any=false;
        for(int i=0;i<body.getChildCount();i++){
            View child=body.getChildAt(i);
            if(child==noMatches)continue;
            if(child instanceof LinearLayout){
                LinearLayout section=(LinearLayout)child;
                boolean shown=false;
                for(int k=0;k<section.getChildCount();k+=2){
                    View row=section.getChildAt(k);
                    String label=(String)row.getTag();
                    boolean match=filter.matches(label)&&(!label.equals("Interface size")||query.length()>0);
                    row.setVisibility(match?View.VISIBLE:View.GONE);
                    if(k>0)section.getChildAt(k-1).setVisibility(match&&shown?View.VISIBLE:View.GONE);
                    shown|=match;
                }
                child.setVisibility(shown?View.VISIBLE:View.GONE);
                body.getChildAt(i-1).setVisibility(child.getVisibility());
                any|=shown;
            }else if(child.getTag()!=null){
                boolean show=filter.matches((String)child.getTag());
                child.setVisibility(show?View.VISIBLE:View.GONE);
                any|=show;
            }
        }
        noMatches.setVisibility(any?View.GONE:View.VISIBLE);
    }
    void open(int next){
        hideKeyboard();
        if(next==VOICE||next==PERMIT||next==RELEASE)
            audioOrigin=page==MOTOROLA?MOTOROLA:AUDIO;
        if(page==BLE)m.ble.leavePanel();
        else if(next==BLE)m.ble.enterPanel();
        buttons.clear();
        if(page==HOME)offset=scroll.getScrollY();
        if(next!=RELEASE)releaseLink=null;
        page=next;render();scroll.post(()->scroll.scrollTo(0,page==HOME?offset:0));
    }
    void leave(){
        if(page==HOME&&query.length()>0)query.setText("");
        else if(page==first)dismiss();
        else if(page==MOTOROLA||page==BLE||page==LOCAL||page==TIMER||page==DISPLAY||page==BUTTONS)open(KEYS);
        else if(page==ASSIGN||page==RESET_KEYS)open(BUTTONS);
        else if(page==SWITCH)open(outputOrigin);
        else if(page==COMPASS_TIME)open(COMPASS);
        else if(page==TX_GAIN)open(TX_LEVELS);
        else if(page==VOICE||page==PERMIT||page==RELEASE)open(audioOrigin);
        else if(page==TX_LEVELS||page==DEVICE||page==BOOST)open(AUDIO);
        else open(first);
    }
    @Override public boolean dispatchKeyEvent(KeyEvent e){
        if(buttons!=null&&buttons.key(e))return true;
        return super.dispatchKeyEvent(e);
    }
    @Override public void onBackPressed(){leave();}
    @Override public void onWindowFocusChanged(boolean focus){
        super.onWindowFocusChanged(focus);
        if(!focus&&buttons!=null&&buttons.listening)buttons.clear();
        if(focus&&body!=null&&isShowing())render();
    }
    void automaticQrz(){
        String station=m.station(),band=j.defaultBand();
        if(QrzJob.enabled(m,station)){
            QrzJob.disable(m);j.update();render();
            j.toast("Auto-send off. An upload in progress may finish.");return;
        }
        if(!QrzKey.has(m,station)){j.toast("Save your Logbook API key first.");return;}
        if(!Qrz.hasBand(band)){j.toast("A radio band is required. Check Logbook → Settings.");return;}
        Dialog dialog=new Dialog(m,android.R.style.Theme_Material_Dialog_NoActionBar);
        dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        ScrollView sc=new ScrollView(m);sc.setBackground(m.shape(m.card,22));
        LinearLayout box=col();box.setPadding(d(20),d(20),d(20),d(20));sc.addView(box);
        box.addView(text("Send when I log?",23,m.white,true));
        box.addView(text(station+"   ·   "+Bands.label(band),18,m.mint,true));
        TextView body=text("Each new Log caller tap will send both call signs, time, mode, band and destination to QRZ. Offline entries wait for a connection.\n\nUse only when transmitting on this band. Conduit cannot detect your RF band. Leave off for internet-only contacts.\n\nDrafts, previous saves, recordings and transcripts stay out. Turning this off cancels waiting uploads.",16,m.white,false);
        body.setPadding(0,d(14),0,d(15));box.addView(body);
        Button yes=m.button("Enable automatic uploads",m.mint,m.base);
        Button no=m.button("Cancel",0xff203747,m.white);
        m.add(box,yes,54);m.add(box,no,50);
        yes.setOnClickListener(v->{
            if(m.station().equals(station)&&band.equals(j.defaultBand()))QrzJob.enable(m,station);
            dialog.dismiss();j.update();render();
        });
        no.setOnClickListener(v->dialog.dismiss());dialog.setContentView(sc);dialog.show();
        dialog.getWindow().setLayout(Math.min(d(420),m.getResources().getDisplayMetrics().widthPixels-d(32)),-2);
    }
    AudioRecovery shownAudio;
    HandsetIssue shownIssue;
    Handset releaseLink;
    boolean shownChecking,releasePhone;
    boolean checking(){return m.link!=null&&m.link.checking;}
    boolean sameSession(){
        return releasePhone==m.phone&&releaseLink==m.link&&(m.ready||m.link!=null)&&!m.audioStopped;
    }
    void favoriteVoice(int value){
        m.dial.voice=value;
        m.groups.synthesize();
        m.getSharedPreferences("audio",0).edit().putInt("favoriteVoice",value).apply();
        open(audioOrigin);
    }
    void refreshAudio(){
        if(!isShowing())return;
        if(page==RELEASE&&!sameSession()){open(audioOrigin);return;}
        if(page!=HOME&&page!=AUDIO&&page!=KEYS&&page!=MOTOROLA)return;
        if(shownAudio!=m.recovery()||shownIssue!=m.handsetIssue||shownChecking!=checking()){
            render();
            if((page==AUDIO||page==MOTOROLA)&&shownAudio!=AudioRecovery.READY)scroll.scrollTo(0,0);
        }
    }
    String loginHint(){
        if(m.login.present())return m.login.hint(m.station());
        if(m.station().isEmpty())return "Set your call sign first";
        if(!m.allowed())return m.micBlocked()?"Open microphone settings":"Allow microphone first";
        if(m.recovery()!=AudioRecovery.READY)return m.recovery().label;
        return "Set up your login";
    }
    private void echoTarget(String title,int target){
        row(title,Destination.target(target)+"  ·  Select",()->offline(()->{
            m.diagnostic=false;m.groups.select(target);m.notice();
            m.message("Selected "+Destination.target(target)+" • tap Connect");
        }));
    }
    void offline(Runnable action){
        if(m.master!=null||m.busy){j.toast("Disconnect on the radio screen first");return;}
        dismiss();action.run();
    }
    void toggle(String key,boolean value){
        j.prefs.edit().putBoolean(key,value).apply();j.update();render();
    }
    void chooseOutput(boolean device){chooseOutput(device,false);}
    void chooseOutput(boolean device,boolean headset){
        if(m.phone==device&&m.headset==headset){open(AUDIO);return;}
        if(m.busy||m.held||m.switching||m.dial.active||m.joining!=null){
            j.toast("Finish the current call or playback first");return;
        }
        outputOrigin=page;
        nextPhone=device;nextHeadset=headset;
        if(m.master!=null||m.link!=null)open(SWITCH);
        else switchOutput();
    }
    void switchOutput(){
        if(m.busy||m.held||m.switching||m.dial.active||m.joining!=null||m.journal.companion()){
            j.toast("Finish the current activity first");return;
        }
        m.selectAudio(nextPhone,nextHeadset);open(outputOrigin==MOTOROLA?MOTOROLA:AUDIO);
    }
    private boolean headsetSaved(){
        return !m.controls.prefs.getString(HeadsetPort.SAVED,"").isEmpty();
    }
    @android.annotation.TargetApi(31)
    private void changeHeadset(){
        if(m.master!=null||m.busy||m.held||m.switching||m.dial.active||m.joining!=null){
            j.toast("Disconnect and finish playback first");return;
        }
        try{
            String address=headsetSaved()?"":HeadsetPort.onlyHeadset(m.getSystemService(android.media.AudioManager.class)).address;
            m.controls.prefs.edit().putString(HeadsetPort.SAVED,address).apply();
            render();
        }catch(java.io.IOException e){j.toast(e.getMessage());}
        catch(RuntimeException e){j.toast("Check Bluetooth access and headset call audio");}
    }
    void timerSettings(){
        android.content.SharedPreferences prefs=m.getSharedPreferences("tx",0);
        int limit=prefs.getInt("maximum",180);
        boolean flashing=prefs.getBoolean("flashWarning",true);
        section("One-minute reminder");
        item("Flash warning","From 50 to 60 seconds. Turn off for steady red.",flashing,()->{
            prefs.edit().putBoolean("flashWarning",!flashing).apply();render();
        });
        note("At 60 seconds the timer counts up in red. You can keep talking until the automatic stop.");
        int sample=TimerFace.preview(timerPhase,limit);
        section("Preview  ·  "+sample+" s elapsed");
        TextView face=text(TimerFace.text(sample,limit),18,sample<50?m.base:m.white,true);
        face.setGravity(Gravity.CENTER);face.setPadding(d(10),d(10),d(10),d(10));
        face.setBackground(m.shape(TimerFace.color(sample*1000L,flashing),16));
        face.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        group.addView(face,-1,-2);
        row("Next example","No transmission",()->{
            timerPhase=(timerPhase+1)%5;render();
        });
        section("Automatic stop");
        for(int seconds:new int[]{90,120,180}){
            choice(seconds+" seconds",seconds==180?"Default":"",seconds==limit,()->{
                prefs.edit().putInt("maximum",seconds).apply();render();
            });
        }
        note("Applies to regular network calls. Private echo has a separate 10-second limit.");
    }
    private void audioChoices(){
        row("Talk permit tone",Audio.toneStyle(j.prefs,m.phone,m.headset).label,()->open(PERMIT));
        row("Favorite announcements",Dial.VOICES[m.dial.voice],()->open(VOICE));
    }
    private void stopControl(){
        section("Connection");
        row(m.phone?"Stop audio":"Stop handset",m.phone?"Pause device audio for this session.":"Release the Bluetooth controls. Disconnect on the radio screen keeps the handset ready.",()->{
            if(m.master!=null||m.busy){j.toast("Disconnect and finish playback first");return;}
            if(!m.ready&&m.link==null){render();return;}
            releaseLink=m.link;releasePhone=m.phone;
            open(RELEASE);
        });
    }
    private String motorolaStatus(){
        if(m.phone)return "Set up audio and PTT";
        if(m.ready)return "Connected";
        if(shownAudio==AudioRecovery.ISSUE)return shownIssue.title;
        if(shownAudio==AudioRecovery.WAIT)return shownChecking?"Checking PTT":"Waiting for handset";
        return shownAudio.label;
    }
    private void connectionControls(boolean running){
        if(shownAudio==AudioRecovery.WAIT){
            section(shownChecking?"Checking handset…":"Waiting for Kodiak");
            note(shownChecking?"Bluetooth connected. Waiting for the Motorola button controls.":"Turn on the Motorola. If it’s already on, turn it off and back on.");
        }
        if(!running){
            section(shownAudio==AudioRecovery.ISSUE?shownIssue.title:"Connection");
            if(shownAudio==AudioRecovery.ISSUE){
                if(m.handsetIssue==HandsetIssue.UNAVAILABLE)row("Choose audio device",m.handsetIssue.detail,()->open(DEVICE));
                else row(m.handsetAction(),shownIssue==HandsetIssue.TIMEOUT?
                    "Restart the Motorola after tapping here.":shownIssue.detail,()->{dismiss();m.resumeAudio();});
            }else row(m.micBlocked()?"Open app settings":m.recovery().label,
                m.headset?"Resume Bluetooth headset audio.":m.phone?"Resume this device’s speaker and microphone.":"Use the paired Motorola. The phone speaker stays off.",
                ()->{dismiss();m.resumeAudio();});
        }
    }
    void render(){
        shownAudio=m.recovery();shownIssue=m.handsetIssue;shownChecking=checking();
        body.removeAllViews();
        boolean topLevel=page==HOME;
        searchBar.setVisibility(topLevel?View.VISIBLE:View.GONE);
        back.setVisibility(topLevel?View.GONE:View.VISIBLE);
        sizeButton.setVisibility(topLevel?View.VISIBLE:View.GONE);
        sizeButton.setContentDescription("Interface size, "+m.interfaceSize.label);
        title.setPadding(topLevel?d(4):d(15),0,0,0);title.setMinHeight(d(48));
        back.setText("‹ Back");
        title.setText(TITLES[page]);title.setAccessibilityHeading(true);
        switch(page){
        case NAMES:j.preferred.list(this);break;
        case NETWORKS:
            section("Network logins");
            for(Destination.Network network:Destination.Network.values()){
                Login account=m.logins.get(network);
                String hint=network==Destination.Network.BM?loginHint():account.present()?
                    account.hint(m.station())+"  ·  Slot 2":"Set up "+network.label;
                row(network.label,hint,()->offline(()->NetworkLogin.open(m,network)));
            }
            note(m.master!=null?"Disconnect on the radio screen to change logins.":
                "Choose a network to review its master, replace its login or forget it. Each network keeps its own encrypted login.");
            break;
        case SIZE:
            section("Text and controls");
            for(InterfaceSize size:InterfaceSize.values()){
                choice(size.label,size==InterfaceSize.COMPACT?"Default":"",size==m.interfaceSize,()->m.chooseSize(this,size));
            }
            note("Changes apply immediately in Conduit. Your Android text and display settings stay the same.");
            break;
        case IDENTITY:
            section("Operator");
            row("Call sign",m.station().isEmpty()?"Set up DMR, D-STAR, M17, System Fusion, P25 and NXDN":m.station(),()->{
                if(m.master!=null){j.toast("Disconnect before changing your call sign");return;}m.identity();
            });
            section("Radio IDs");
            int stationId=m.p25Id();
            row("DMR & P25 radio ID",m.station().isEmpty()?"Set your call sign first":stationId==0?"Choose an ID for "+m.station():m.station()+"  ·  "+stationId,
                ()->offline(()->P25Setup.show(m,this::render)));
            row("NXDN radio ID",m.nxdnId()==0?"Listen only":Integer.toString(m.nxdnId()),
                ()->offline(()->P25Setup.show(m,this::render,true)));
            break;
        case HOME:
            section("Station");
            row("Call sign & radio IDs",m.station().isEmpty()?"Set up station":m.station(),()->open(IDENTITY));
            row("Preferred names","By call sign",()->open(NAMES));
            long savedCount=m.logins.values().stream().filter(Login::present).count();
            row("DMR networks",savedCount==0?"Set up a network":savedCount+(savedCount==1?" saved login":" saved logins"),()->open(NETWORKS));
            String source=NodeRegistry.number(NodeRegistry.record(m,m.station()));
            row("AllStarLink Node",source.isEmpty()?"Set up node":"Registered mode • "+source,()->offline(()->NodeSetup.show(m,this::render)));
            row("AllStarLink AppAuth",AslPortal.record(m,m.station()).isEmpty()?"Set up":"Login saved for "+m.station(),()->offline(()->AslSetup.show(m,this::render)));
            row("EchoLink",EchoSetup.record(m).isEmpty()?"Set up":"Login saved for "+m.station(),()->offline(()->EchoSetup.show(m,this::render)));
            row("IAX Direct","Node login",()->offline(()->IaxSetup.show(m,m.groups.selected,this::render)));
            section("Radio");
            item("RadioID lookup","Send DMR and P25 IDs or D-STAR, System Fusion and M17 call signs to RadioID.net for caller names.",j.directory(),()->{
                toggle("liveDirectory",!j.directory());
                if(!j.directory())j.identities.clear();else j.refreshName();m.drawHistory();m.update();
            });
            item("NXDN lookup","Match IDs locally using the Pi-Star list.",j.nxDirectory(),()->{
                toggle("nxdnNames",!j.nxDirectory());m.drawHistory();m.update();
            });
            item("Radio meter","Audio level, packet loss, underruns and DMR ping",j.prefs.getBoolean("radioMeter",true),()->{
                toggle("radioMeter",!j.prefs.getBoolean("radioMeter",true));m.update();
            });
            row("Caller compass",j.prefs.getBoolean("bearing",false)?(j.prefs.getBoolean("callerGlobe",false)?"Globe":"Compass")+(j.prefs.getBoolean("callerEvery",false)?" · Every transmission":" · First call"):"Off  ·  Set up station grids",()->open(COMPASS));
            item("Radio companion","Use your own radio. Conduit listens silently and disables PTT.",j.companion(),()->{m.companionMode();render();});
            if(j.companion())note("Connect to the same channel. Conduit suggests contacts when it receives your call sign or DMR ID. Recording is paused.").setTag("Radio companion");
            if(!j.companion())row("Sound",m.audioLabel(),()->open(AUDIO));
            if(!j.companion())row("Push to talk",m.listenOnly()?"Listen only  ·  Network PTT locked":"Motorola, buttons and timer",()->open(KEYS));
            row("Radio notifications",RadioNotifications.summary(m),()->open(NOTIFICATIONS));
            section("Logbook");
            row("Recording & transcripts",j.rec()?"Recording on":"Recording off",()->open(LOG));
            row("QRZ Logbook","Check subscriber access",()->open(QRZ));
            row("DigiQSL",DigiPage.summary(m),()->new DigiPage(this).show());
            row("World Radio League Logbook",WrlSync.status(m),()->new WrlPage(this).show());
            row("Export logbook","CSV for spreadsheets, ADIF or LoTW",j::exports);
            section("Tools");
            row("Guided setup","Station, networks, location and sound",()->offline(()->StartupGuide.start(m,0)));
            row("Device sync","Set up your other device over Wi-Fi",()->new DeviceSync(m).open());
            if(!j.companion())row("Audio tests","Offline playback and network echo tests",()->open(TEST));
            row("Interface size",m.interfaceSize.label,()->open(SIZE));
            section("Support");row("Help","Setup and troubleshooting",()->RadioPages.open(m,3));
            row("Join Conduit Discord","Ask questions, report a bug or get help from the community.",()->{
                String invite="https://discord.gg/qA8uEFPEtJ";
                try{
                    m.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse(invite)));
                }catch(android.content.ActivityNotFoundException | SecurityException unavailable){
                    j.toast("Open "+invite+" in a browser.");
                }
            });
            try{
                String version=m.getPackageManager().getPackageInfo(m.getPackageName(),0).versionName;
                note(version==null?"Conduit":"Conduit "+version).setTag("Conduit");
            }catch(android.content.pm.PackageManager.NameNotFoundException unavailable){note("Conduit").setTag("Conduit");}
            body.addView(noMatches);filterHome();
            break;
        case NOTIFICATIONS:
            section("Privacy");
            boolean showGroup=j.prefs.getBoolean(NotificationText.SHOW,true);
            item("Show destination",showGroup?"Include the favorite name or number.":"Show radio status only.",showGroup,()->{
                j.prefs.edit().putBoolean(NotificationText.SHOW,!showGroup).apply();
                m.notice();render();
            });
            note("Stop Conduit stays available when the destination is hidden. Earlier notifications may remain in Android history.");
            section("Android");
            row("Notification settings",RadioNotifications.summary(m),()->RadioNotifications.open(m));
            note("During transmission, End PTT keeps you connected. Stop Conduit disconnects and stops audio. To leave only the network, tap Disconnect in Conduit.");
            break;
        case COMPASS: Compass.settings(this);break;
        case COMPASS_TIME:
            section("Show caller location for");
            for(int seconds:new int[]{2,4,8})choice(seconds+" seconds","",seconds==j.prefs.getInt("secondsCompass",4),()->{
                j.prefs.edit().putInt("secondsCompass",seconds).apply();open(COMPASS);
            });
            break;
        case AUDIO:
            boolean running=m.ready||m.link!=null;
            connectionControls(running);
            section("Microphone and speaker");
            row("Audio device",m.audioLabel(),()->open(DEVICE));
            if(m.headset&&android.os.Build.VERSION.SDK_INT>=31)
                item("Use only this headset",headsetSaved()?
                    "Audio waits for the saved headset. Turn off to forget it.":
                    "Connect just the headset you want, then turn this on to keep calls off your car speakers.",
                    headsetSaved(),this::changeHeadset);
            if(!m.phone&&m.handsetIssue!=HandsetIssue.OTHER_MODE)row("Kodiak setup","Programming and Bluetooth pairing",()->{
                dismiss();RadioPages.open(m,RadioPages.KODIAK);
            });
            row("Transmit EQ and mic test","Adjust frequency and gain for three bands and compare modes",()->offline(()->m.enterAudioTest()));
            row("Transmit gain","Adjust how loud you sound in each mode",()->open(TX_LEVELS));
            if(!m.phone)note("Motorola starts at half volume or lower. Use the handset rocker to adjust it.");
            audioChoices();
            item("P25 noise reduction","Reduces background noise during playback. Tap the P25 label on Home to turn it off for audio reports.",m.rx.p25Noise,()->{
                m.toggleP25Noise();
                render();
            });
            item("Level incoming voices","Balance quiet and loud callers, even during a call or replay",m.levelReceived,()->{
                m.levelReceived=!m.levelReceived;
                m.rx.levelPlayback=m.levelReceived;
                m.getSharedPreferences("audio",0).edit().putBoolean("levelReceived",m.levelReceived).apply();
                render();
            });
            if(m.levelReceived)targetControl();
            item("Lighter M17 voices","Reduce bass and soften sharp tones on the next call or replay",m.rx.lighterM17,()->{
                m.rx.lighterM17=!m.rx.lighterM17;
                m.getSharedPreferences("audio",0).edit().putBoolean("lighterM17",m.rx.lighterM17).apply();
                render();
            });
            if(m.builtIn())row("Speaker boost",m.gainTitle(),()->open(BOOST));
            note(m.headset&&headsetSaved()?"Connect your saved headset for call audio. PTT is set separately.":m.headset?"Connect just one Bluetooth headset with call audio. Start at low volume. Use the screen or assign a button under Push to talk.":m.phone?"Uses this device’s microphone and speaker.":"If the handset disconnects, Conduit stops audio and keeps the phone speaker silent.");
            if(running)stopControl();
            break;
        case DEVICE:
            section("Choose one audio device");
            choice("This device","Use the Android speaker and microphone.",m.builtIn(),()->chooseOutput(true));
            choice("Bluetooth headset","Use one connected Bluetooth call headset for mic and speaker. PTT is set separately.",m.headset,()->chooseOutput(true,true));
            choice("Motorola only","Use the paired Kodiak handset. No automatic switch to the phone.",!m.phone,()->chooseOutput(false));
            if(m.master!=null)note("Changing devices will disconnect the current network.");
            if(m.audioStopped)note("Audio will stay off until you start it in Sound.");
            break;
        case PERMIT:{
            boolean phone=m.phone;
            section(m.audioLabel());
            ReadyCue.Style current=Audio.toneStyle(j.prefs,phone,m.headset);
            for(ReadyCue.Style style:ReadyCue.Style.values()){
                choice(style.label,style.detail,current==style,()->{
                    j.prefs.edit().putBoolean(m.headset?"headsetPermit":ReadyCue.Style.permitKey(phone),style==ReadyCue.Style.MOTOROLA)
                        .putBoolean(m.headset?"headsetSilent":ReadyCue.Style.silentKey(phone),style==ReadyCue.Style.NONE).apply();
                    open(audioOrigin);
                });
            }
            note("Conduit remembers a separate tone for each audio device. This only changes the sound at the start of a transmission.");
            break;
        }
        case VOICE:
            section("Speak favorite names");
            choice("Motorola only","When using Motorola audio",m.dial.voice==Dial.MOTOROLA,()->favoriteVoice(Dial.MOTOROLA));
            choice("Always","On this device or the Motorola",m.dial.voice==Dial.ALWAYS,()->favoriteVoice(Dial.ALWAYS));
            choice("Off","No spoken names on either device",m.dial.voice==Dial.OFF,()->favoriteVoice(Dial.OFF));
            note(m.groups.hasVoice()?"Uses your device’s offline English voice. A tone plays while a name is loading.":"Install an offline English voice in Android text-to-speech settings and reopen Conduit. Until then you’ll hear a tone.");
            note("With names off, hold orange for about a second before using the volume buttons. A tone confirms your choice when you release orange.");
            break;
        case TX_LEVELS:
            section("What other people hear");
            note("Choose a mode to adjust your next transmission. Speaker volume stays the same.");
            for(TxGain mode:TxGain.values()){
                row(mode.title,TxGain.label(mode.read(m)),()->{txMode=mode;open(TX_GAIN);});
            }
            break;
        case TX_GAIN:
            section(txMode.title);
            note("Default −12 dB. The offline test targets −15 dBFS after gain. The live meter shows mic input. Positive gain can distort loud speech. Applies to both microphones.");
            int selectedDb=txMode.read(m);
            for(int db=-24;db<=6;db+=3){
                final int value=db;
                choice(TxGain.label(db),db==-12?"Default":db<0?"Quieter":"Louder",db==selectedDb,()->{
                    txMode.save(m,value);open(TX_LEVELS);
                });
            }
            break;
        case BOOST:
            section("Device speaker");
            note("Boost affects playback only. Start low and increase gradually.");
            section("Gain");
            for(int i=0;i<Speaker.DB.length;i++){
                final int level=i;
                choice(i==0?"Off":"+"+Speaker.DB[i]+" dB",i==Speaker.DEFAULT?"Default":"",m.boost==i,()->{
                    if(!m.phone||m.busy){j.toast("Wait for idle device audio");return;}
                    m.boost=level;m.getSharedPreferences("audio",0).edit().putInt("boost",level).apply();
                    m.message("Speaker boost • "+m.gainTitle());open(AUDIO);
                });
            }
            break;
        case RELEASE:
            note(m.phone?"Device audio will stop for this session. Restart it in Sound.":"This releases the handset buttons. You may need to restart your Motorola to reconnect.");
            section("Confirm");
            LinearLayout confirmation=group;
            row("Keep audio on","Return to "+TITLES[audioOrigin],()->open(audioOrigin));
            row(m.phone?"Stop audio":"Stop handset","",()->{
                if(m.master!=null||m.busy){j.toast("Finish the active session first");return;}
                if(page!=RELEASE||group!=confirmation||!isShowing())return;
                if(!sameSession()){open(audioOrigin);return;}
                m.audioStopped=true;m.stop();m.message("Audio off • Settings → Sound");open(audioOrigin);
            });
            break;
        case SWITCH:
            note(nextHeadset&&headsetSaved()?"Conduit will wait for the headset saved in Sound.":nextHeadset?"Conduit will use the only connected Bluetooth call headset. Disconnect other headsets first.":nextPhone?"This device will use its own microphone and speaker. The Motorola controls will disconnect.":"Conduit will wait for the Motorola. It won’t fall back to the phone speaker.");
            if(m.master!=null)note("Your current network session will disconnect.");
            section("Confirm");
            row("Keep current device",m.audioLabel(),()->open(outputOrigin==MOTOROLA?MOTOROLA:AUDIO));
            row(nextHeadset?"Use Bluetooth headset":nextPhone?"Use this device":"Use Motorola only","",this::switchOutput);
            break;
        case MOTOROLA:
            if(!m.phone)connectionControls(m.ready||m.link!=null);
            section(m.phone?"Audio and PTT":m.ready?"Motorola connected":"Audio and PTT");
            choice("Motorola only","Use the Kodiak handset for PTT, microphone and speaker.",!m.phone,()->{
                if(m.phone)chooseOutput(false);
            });
            choice("This device","Use the phone speaker and microphone.",m.builtIn(),()->{
                if(!m.builtIn())chooseOutput(true);
            });
            if(!m.phone){
                section("Handset sound");
                audioChoices();
                if(m.ready||m.link!=null)stopControl();
            }
            section("Setup");
            row("Kodiak setup","Programming and Bluetooth pairing",()->{
                dismiss();RadioPages.open(m,RadioPages.KODIAK);
            });
            if(m.listenOnly())note("Listen only blocks PTT. Turn it off in Push to talk while disconnected.");
            note("Hold the side button to talk. Hold orange and press volume up or down to change favorites.");
            break;
        case BLE: m.ble.settings(this);break;
        case KEYS:
            section("Controls");
            item("Listen only","Block all network PTT and private echo. Change while disconnected.",m.listenOnly(),()->{
                if(m.master!=null||m.busy||m.held||m.dial.active){j.toast("Disconnect first");return;}
                toggle("listenOnly",!m.listenOnly());m.update();
            });
            row("On-screen PTT",m.controls.displayModes[m.controls.displayMode()],()->open(DISPLAY));
            row("Motorola handset",motorolaStatus(),()->open(MOTOROLA));
            row("Bluetooth PTT","TID-MIC or AINA  ·  "+m.ble.status,()->open(BLE));
            if(m.phone)row("Device buttons","Assign push to talk, skip or favorites",()->open(BUTTONS));
            section("While transmitting");
            row("Time & temperature",!m.localInfo.enabled()?"Off":m.localInfo.weather()?"Local time and temperature":"Local time",()->open(LOCAL));
            row("Transmit timer","60 s reminder  ·  Auto stop at "+m.getSharedPreferences("tx",0).getInt("maximum",180)+" s",()->open(TIMER));
            break;
        case LOCAL: m.localInfo.settings(this);break;
        case DISPLAY:
            section("Show the talk button");
            String[] descriptions={"Hide when a Motorola or assigned PTT button is ready.","Keep the screen button alongside physical controls.","Use physical buttons only."};
            for(int i=0;i<descriptions.length;i++){
                int mode=i;
                choice(m.controls.displayModes[i],descriptions[i],m.controls.displayMode()==i,()->{
                    m.getSharedPreferences("display",0).edit().putInt("ptt",mode).apply();
                    m.update();open(KEYS);
                });
            }
            break;
        case BUTTONS: buttons.list();break;
        case ASSIGN: buttons.assign();break;
        case RESET_KEYS: buttons.reset();break;
        case TIMER:
            timerSettings();break;
        case LOG:
            section("Contacts");
            TextView bandTitle=text("Default radio band",17,m.white,true);
            bandTitle.setPadding(d(15),d(12),d(15),0);group.addView(bandTitle);
            group.addView(new BandPicker(m,"Default radio band",j.defaultBand(),m.card,value->{
                if(!value.equals(j.defaultBand()))QrzJob.disable(m);
                j.prefs.edit().putString("defaultBand",value).apply();j.update();
                j.toast("New contacts  ·  "+Bands.label(value));
            }),-1,-2);
            TextView bandTip=text("Applies to new contacts and drafts. Choose No RF band for internet-only calls.",14,m.muted,false);
            bandTip.setPadding(d(15),0,d(15),d(12));group.addView(bandTip);
            item("Automatic drafts","Suggest contacts after a two-way exchange",j.auto(),()->toggle("draft",!j.auto()));
            RecordingTools.storage(this);
            section("Recordings");
            if(j.companion()){note("Radio companion uses call information only. Turn it off to record or transcribe new calls.");break;}
            item("Record calls","Save incoming and outgoing audio on this device",j.rec(),()->{
                if(j.rec()){toggle("record",false);return;}
                RecordingPrompt.enable(this);
            });
            boolean auto=j.prefs.getBoolean("transcribe",false);
            item("Transcribe calls",!j.rec()?"Turn on recording first":Whisper.checking?"Verifying saved model…":!j.whisper.ready()?"Download Whisper English first":"Create text for new recordings on this device",auto&&j.rec()&&j.whisper.ready(),()->{
                if(!j.rec()){j.toast("Turn on Record calls first");return;}
                if(Whisper.checking){j.toast("Wait for model verification");return;}
                if(!j.whisper.ready()){j.toast("Download Whisper English below, then turn on transcription");return;}
                toggle("transcribe",!auto);
            });
            ModelPanel.add(this);
            break;
        case QRZ:
            section("Account");
            row("Logbook API key",QrzKey.has(m,m.station())?"Saved securely for "+m.station():"Check and save key",()->QrzSetup.open(this));
            item("Send on Log caller","New manual saves only  ·  "+Bands.label(j.defaultBand()),QrzJob.enabled(m,m.station()),this::automaticQrz);
            note("Changing the default band, station or key turns automatic uploads off. You can cancel a queued upload from its contact.");
            note("Direct uploads require a paid QRZ subscription. Check the current price for XML Logbook Data before buying.");
            row("QRZ subscription prices","Open the QRZ store",()->{
                try{m.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse("https://shop.qrz.com/products/xml-logbook-data-subscription-1-year")));}
                catch(Exception e){j.toast("No browser available");}
            });
            section("Logging a contact");
            row("QRZ developer guide","Open the official instructions",()->{
                try{m.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse("https://docs.qrz.com/development/logbook-api/")));}
                catch(Exception e){j.toast("No browser available");}
            });
            note("For internet-only contacts, choose No RF band. QRZ requires the radio band used for your transmission. Internet-only contacts can stay in Conduit and CSV exports.");
            note("If you used a radio band, open Logbook → Contacts, select the station and tap Edit contact. Check the details and select the band you used.");
            note("Manual uploads ask for confirmation. Audio and transcripts stay on the device.");break;
        case TEST:
            String timing=m.echo.timingReport();
            if(timing!=null){
                section("Last PTT timing");
                String recent=m.echo.recentTimings.report();
                if(recent!=null)note(recent);
                note(timing);
                note("Times start at the last PTT press that sent audio. Android may play the tone later. The first packet time excludes network and echo delays.");
            }
            if(m.master!=null&&m.master.p25!=null&&m.master.p25.stats!=null){
                section("P25 reception this session");
                P25Stream.Stats stats=m.master.p25.stats;
                note(stats.summary());
                if(stats.incomplete!=0)note(stats.detail());
                if(stats.shortEnds>0)note("Short endings left "+(20L*stats.shortFrames)+
                    " ms of unverified audio out of playback across this session. These packets arrived without a clear-voice marker and may include silence.");
                note("Each block carries up to 360 ms of voice. Incomplete blocks lack required station or channel data. Filtered blocks failed a voice or station check. Grouped arrivals count blocks with a long pause between consecutive frames.");
            }
            if(m.master!=null&&m.master.ysf!=null){
                String reports=m.master.ysf.reports;
                if(reports!=null){
                    section("YSF received this session");
                    note(reports);
                    note("Newest last. An end marker means the sender signaled a stop. Each missing block represents 100 ms.");
                }
            }
            if(m.rx.lastYsfReport!=null){
                section("Recent YSF playback");
                note((m.rx.previousYsfReport==null?"":m.rx.previousYsfReport+"\n")+m.rx.lastYsfReport);
                note("Newest last. Time written to Android includes filled gaps. Underruns mean the speaker buffer ran dry.");
            }
            if(m.rx.lastM17Report!=null){
                section("Last M17 playback");
                note(m.rx.lastM17Report);
                note("Each frame covers 40 ms. Missing counts gaps Conduit filled, up to three frames per loss. Underruns mean Android ran out of buffered audio. Conduit adjusts the next call’s buffer from 100 to 240 ms. Replay skips this wait.");
            }
            if(m.rx.last!=null&&m.rx.last.p25&&m.rx.last.playbackReport!=null){
                section("Last P25 playback");
                note(m.rx.last.playbackReport);
                note("Peak delivery delay shows how far the stream fell behind steady playback. Conduit adjusts the startup target from 100 to 240 ms for uneven delivery or playback underruns. Speaker setup counts toward it. Replay skips this wait.");
                note("Missing frames are gaps within verified voice blocks. Local drops happen when the playback queue fills. Replay may recover those frames. Underruns mean Android ran out of buffered audio. Entire missing blocks and problems at the other station may not appear here.");
            }
            section("On this device");
            if(j.companion()){note("Turn off Radio companion in Settings to test audio.");break;}
            row("Offline audio test","Compare modes using one recording",()->offline(()->{
                if(m.audioStopped){j.toast("Start audio in Settings → Sound first");return;}
                m.enterAudioTest();
            }));
            note("Nothing is transmitted. Original plays the mic input. Tap a mode, then Filtered to hear what went into its encoder at the same transmit gain. Compare DMR, D-STAR, YSF DN, P25, both M17 rates, AllStarLink, IAX and EchoLink. Each uses its transmit gain from Sound. AllStarLink and IAX preview use µ-law.");
            section("Over the network");
            row("Private echo","BrandMeister Parrot  ·  9990",()->{
                if(m.listenOnly()){j.toast("Listen only is enabled in Push to talk");return;}
                if(!m.login.present()||!m.ready){j.toast("Connect audio and save a BrandMeister login first");return;}
                offline(()->{m.diagnostic=false;m.echo.click();});
            });
            note("BrandMeister connects to private echo. Press PTT to send a short test.");
            section("Select a test destination");
            note("Disconnect first. Select a destination below, then tap Connect on the radio screen. Other stations may hear your test. Check the destination and listen before pressing PTT.");
            echoTarget("M17 · Parrot test (10 s)",Destination.M17_ECHO);
            echoTarget("EchoLink · ECHOTEST",Destination.echoCode("9999"));
            echoTarget("AllStarLink · AppAuth test",Destination.aslCode("2002"));
            echoTarget("AllStarLink · Node test",Destination.nodeCode("2002"));
            echoTarget("TGIF · Parrot",Destination.Network.TGIF_NET.group(9990));
            echoTarget("System X · Parrot",Destination.Network.SYSTEM_X.group(9990));
            echoTarget("System Fusion · US-PA Parrot",Destination.ysfCode("22022"));
            section("Other modes");
            note("M17 requires a reflector with #PARROT support. For P25, D-STAR, ADN and IAX Direct, use the offline test or an echo destination confirmed by your operator. FreeDMR echo requires a private call on slot 2 via TG 9. Conduit does not yet support that sequence.");
            break;
        }
    }
}
