package local.relay.voice;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import org.json.JSONObject;

/** Browses app-private contacts and transmissions without modifying either collection. */
final class Library extends TabPage implements SharedPreferences.OnSharedPreferenceChangeListener {
    final Journal j;
    final Main m;
    final ScrollView controls;
    final LinearLayout detailTabs;
    final Button detailsTab,clipsTab;
    boolean showClips;
    int nearbyCount,detailsY,clipsY;
    boolean splitDetail(){return current!=null&&!reading&&nearbyCount>0;}
    final LinearLayout root,header,tools,player,find,belowSearch;
    final EditText search;
    final Button pinnedOnly,recordingFilterButton,clearQuery,dateButton;
    final boolean compact;
    RecordingIndex.Filter recordingFilter=RecordingIndex.Filter.ALL;
    final String station,operator;
    boolean onlyPins,reviewOnly;
    String beforeReview="";
    final Button review,resetClips;
    String savedQuery="";
    boolean innerSearch;
    boolean stationPage(){return !station.isEmpty();}
    final Button exportButton,globeButton;
    GlobePage globe;
    final LinearLayout filters;
    final Button[] statusChoices=new Button[3];
    int statusFilter;
    final ListView list;
    final BaseAdapter adapter;
    final TextView heading,summary,now,elapsed;
    final Button back,contacts,audio,options;
    final LinearLayout readerNav;
    final TextView hitLabel;
    final Button previousHit,nextHit;
    TranscriptHits hits=new TranscriptHits("");
    boolean reading,hasTranscript;
    int beforeReader,readerOffset,toolOffset;
    String readerAnchor="";
    final ProgressBar progress;
    final List<JSONObject> rows=new ArrayList<>();
    final Map<JSONObject,String> linkedById=new IdentityHashMap<>();
    boolean recordings;
    String contact="",expanded="",query="";
    int oldIndex,oldOffset;
    final int sky=0xff93ceff,amber=0xffffc183;
    Library(Journal journal,String scope){
        super(journal.ui);
        j=journal;m=j.ui;station=scope;operator=m.station();
        android.content.res.Configuration config=m.getResources().getConfiguration();
        compact=config.screenWidthDp<360||config.fontScale>1.25f;
        root=new LinearLayout(m){
            @Override protected void onMeasure(int width,int height){
                int room=MeasureSpec.getSize(height)-getPaddingTop()-getPaddingBottom();
                boolean typing=!reading&&search.hasFocus()&&find.getVisibility()==View.VISIBLE&&room<d(310);
                header.setVisibility(typing?GONE:VISIBLE);
                boolean split=splitDetail(),details=split&&!showClips;
                detailTabs.setVisibility(split&&!typing?VISIBLE:GONE);
                tools.setVisibility(typing||split&&showClips?GONE:VISIBLE);
                list.setVisibility(details?GONE:VISIBLE);
                belowSearch.setVisibility(details||typing&&!rows.isEmpty()?GONE:VISIBLE);
                controls.getLayoutParams().height=-2;
                super.onMeasure(width,height);
                // Keep the results reachable when text wraps or the keyboard opens.
                int available=getMeasuredHeight()-getPaddingTop()-getPaddingBottom()-(typing?0:header.getMeasuredHeight())
                    -(detailTabs.getVisibility()==GONE?0:detailTabs.getMeasuredHeight())
                    -(player.getVisibility()==View.GONE?0:player.getMeasuredHeight());
                int reserve=details||rows.isEmpty()?0:Math.min(d(116),Math.max(0,available/2));
                if(typing)reserve=Math.min(reserve,Math.max(0,available-d(56)));
                if(controls.getMeasuredHeight()>available-reserve && available>0){
                    controls.getLayoutParams().height=available-reserve;
                    super.onMeasure(width,height);
                }
            }
        };
        root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(m.base);root.setPadding(d(14),0,d(14),0);
        header=line();root.addView(header);
        back=btn("‹ Radio",this::leave);back.setBackgroundColor(m.base);
        if(compact){back.setTextSize(24);header.addView(back,d(48),d(48));}
        else header.addView(back);
        heading=txt("Logbook",22,m.white,true);heading.setGravity(Gravity.CENTER);heading.setMaxLines(1);heading.setEllipsize(TextUtils.TruncateAt.END);
        fill(header,heading);
        globeButton=btn("Globe",()->{
            if(globe==null){finishSearch();globe=new GlobePage(this);globe.show();}
        });
        globeButton.setMaxLines(1);m.fit(globeButton,12,16);globeButton.setPadding(0,0,0,0);
        globeButton.setBackgroundColor(0);header.addView(globeButton,d(64),d(48));
        options=btn("Log options",()->{if(reading||hasTranscript)toggleReader();else j.options();});options.setBackgroundColor(m.base);
        options.setContentDescription("Logbook settings");
        if(compact){
            options.setMaxLines(1);m.fit(options,11,15);
            header.addView(options,d(91),d(48));
        }else header.addView(options);
        heading.setAccessibilityHeading(true);
        for(Button b:new Button[]{back,options})b.setPadding(d(4),0,d(4),0);
        detailTabs=line();root.addView(detailTabs,-1,-2);
        detailsTab=btn("Contact",()->selectDetail(false));
        clipsTab=btn("Clips",()->selectDetail(true));
        for(Button b:new Button[]{detailsTab,clipsTab}){
            b.setPadding(d(3),0,d(3),0);b.setMaxLines(1);m.fit(b,11,15);
        }
        fill(detailTabs,detailsTab);gap(detailTabs);fill(detailTabs,clipsTab);
        controls=new ScrollView(m);
        LinearLayout panel=column();controls.addView(panel);root.addView(controls,-1,-2);
        tools=column();panel.addView(tools);
        contacts=btn("Contacts",()->tab(false));audio=btn("Recordings",()->tab(true));
        for(Button tab:new Button[]{contacts,audio}){
            tab.setPadding(d(3),0,d(3),0);tab.setMaxLines(1);m.fit(tab,10,14);
        }
        search=new EditText(m);search.setSingleLine();search.setTextSize(15);
        search.setTextColor(m.white);search.setHintTextColor(m.muted);
        search.setPadding(d(14),0,d(14),0);search.setBackground(m.shape(0xff101f2b,13));
        search.setSaveEnabled(false);
        search.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        search.setOnFocusChangeListener((v,focus)->root.requestLayout());
        search.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH|android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        clearQuery=btn("×",()->{
            search.setText("");root.removeCallbacks(filter);finishSearch();filtered();
        });
        clearQuery.setTextSize(23);clearQuery.setPadding(0,0,0,0);
        clearQuery.setContentDescription("Clear search");clearQuery.setTooltipText("Clear search");
        clearQuery.setVisibility(View.GONE);
        search.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void onTextChanged(CharSequence s,int a,int b,int c){}
            public void afterTextChanged(Editable s){
                clearQuery.setVisibility(s.length()>0?View.VISIBLE:View.GONE);
                query=s.toString().trim().toLowerCase(Locale.US);
                root.removeCallbacks(filter);root.postDelayed(filter,current==null&&!recordings?45:80);
            }
        });
        search.setOnEditorActionListener((v,id,e)->{
            finishSearch();
            return true;
        });
        find=line();find.setPadding(0,d(6),0,0);panel.addView(find);
        find.addView(search,new LinearLayout.LayoutParams(0,d(48),1));
        LinearLayout.LayoutParams clearSize=new LinearLayout.LayoutParams(d(48),d(48));
        clearSize.leftMargin=d(5);find.addView(clearQuery,clearSize);
        dateButton=btn("Date",this::pickDate);
        dateButton.setPadding(d(3),0,d(3),0);dateButton.setMaxLines(1);m.fit(dateButton,11,15);
        LinearLayout.LayoutParams dateLayout=new LinearLayout.LayoutParams(d(66),d(48));
        dateLayout.leftMargin=d(5);find.addView(dateButton,dateLayout);
        pinnedOnly=btn("Pinned",()->{onlyPins=!onlyPins;expanded="";render();listTop();});
        LinearLayout.LayoutParams pinLayout=new LinearLayout.LayoutParams(-2,d(48));pinLayout.leftMargin=d(7);
        if(compact){pinLayout.width=d(48);pinnedOnly.setTextSize(19);pinnedOnly.setPadding(0,0,0,0);}
        find.addView(pinnedOnly,pinLayout);
        belowSearch=column();panel.addView(belowSearch);
        filters=line();belowSearch.addView(filters);
        filters.setPadding(0,d(2),0,0);
        statusFilter=j.prefs.getInt("logbookFilter",Archive.ALL);
        String[] labels={"All","Saved","Drafts"};
        for(int i=0;i<labels.length;i++){
            final int value=i;
            if(i!=0)gap(filters);
            Button option=btn(labels[i],()->{
                if(statusFilter==value)return;
                statusFilter=value;
                j.prefs.edit().putInt("logbookFilter",value).apply();
                render();listTop();
            });
            option.setPadding(d(4),0,d(4),0);
            option.setContentDescription("Show "+labels[i].toLowerCase(Locale.US)+(i==2?"":" contacts"));
            statusChoices[i]=option;fill(filters,option);
        }
        summary=txt("",13,m.muted,false);summary.setPadding(d(2),d(3),0,d(3));
        LinearLayout countRow=line();belowSearch.addView(countRow);fill(countRow,summary);
        recordingFilterButton=btn("Filter",()->RecordingTools.filters(this));
        countRow.addView(recordingFilterButton);
        review=btn("Review",()->showReviews(!reviewOnly));
        review.setTextColor(amber);review.setMaxLines(2);review.setMaxWidth(Math.max(d(115),m.getResources().getDisplayMetrics().widthPixels/2));if(compact)belowSearch.addView(review,-1,-2);else countRow.addView(review);
        Button export=btn("Export saved contacts",this::exportContacts);
        export.setText("Export");export.setMaxLines(1);m.fit(export,11,14);
        export.setPadding(0,0,0,0);export.setBackgroundColor(m.base);
        filters.addView(export,d(74),d(48));
        export.setVisibility(View.GONE);exportButton=export;
        resetClips=btn("Show all recordings",this::resetClipFilters);
        resetClips.setVisibility(View.GONE);belowSearch.addView(resetClips,-1,-2);
        readerNav=line();root.addView(readerNav,-1,-2);
        readerNav.setPadding(0,0,0,d(6));
        previousHit=btn("↑",()->moveHit(-1));nextHit=btn("↓",()->moveHit(1));
        previousHit.setContentDescription("Previous transcript match");
        nextHit.setContentDescription("Next transcript match");
        readerNav.addView(previousHit,d(52),d(48));
        hitLabel=txt("",15,m.white,true);hitLabel.setGravity(Gravity.CENTER);
        hitLabel.setSingleLine();hitLabel.setEllipsize(TextUtils.TruncateAt.END);
        hitLabel.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        fill(readerNav,hitLabel);readerNav.addView(nextHit,d(52),d(48));
        list=new ListView(m);list.setDivider(null);list.setDividerHeight(d(3));list.setItemsCanFocus(true);
        list.setClipToPadding(true);list.setPadding(0,d(4),0,d(8));
        adapter=new BaseAdapter(){
            public int getCount(){return rows.size();}
            public Object getItem(int i){return rows.get(i);}
            public long getItemId(int i){return i>=0&&i<rows.size()?rows.get(i).optString("id").hashCode():AdapterView.INVALID_ROW_ID;}
            public boolean hasStableIds(){return true;}
            public View getView(int i,View old,ViewGroup parent){return reading?transcriptCard(rows.get(i),i):card(rows.get(i));}
        };
        list.setAdapter(adapter);root.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        player=column();player.setPadding(0,d(6),0,d(10));root.addView(player);
        LinearLayout bar=line();player.addView(bar);now=txt("",14,m.mint,true);LinearLayout info=column();fill(bar,info);
        now.setMaxLines(1);now.setEllipsize(TextUtils.TruncateAt.END);info.addView(now,-1,-2);
        elapsed=txt("",14,m.white,false);elapsed.setTypeface(Typeface.MONOSPACE);
        elapsed.setMaxLines(1);m.fit(elapsed,10,14);info.addView(elapsed,-1,-2);
        bar.addView(btn("Stop",j::stopPlayback));
        progress=new ProgressBar(m,null,android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);progress.setProgressTintList(android.content.res.ColorStateList.valueOf(m.mint));
        player.addView(progress,-1,d(6));player.setVisibility(View.GONE);
        RadioTabs.install(this,m,root,RadioTabs.bar(m,RadioTabs.LOGBOOK));
        root.setFocusableInTouchMode(true);root.requestFocus();
        onClose(()->{
            if(globe!=null)globe.dismiss();
            j.contacts.unregisterOnSharedPreferenceChangeListener(this);j.clips.unregisterOnSharedPreferenceChangeListener(this);
            for(SharedPreferences p:observed())p.unregisterOnSharedPreferenceChangeListener(this);
            closed=true;indexVersion++;clipVersion++;index=clipIndex=null;root.removeCallbacks(reindex);root.removeCallbacks(reloadClips);
            root.removeCallbacks(filter);root.removeCallbacks(refresh);root.removeCallbacks(tick);
            j.stopPlayback();if(j.library==this)j.library=null;
        });
        j.contacts.registerOnSharedPreferenceChangeListener(this);j.clips.registerOnSharedPreferenceChangeListener(this);
        for(SharedPreferences p:observed())p.registerOnSharedPreferenceChangeListener(this);
        buildIndex(false);
        render();
    }
    int d(int n){return m.dp(n);}
    LinearLayout column(){LinearLayout l=m.box(false);l.setGravity(Gravity.START);return l;}
    LinearLayout line(){LinearLayout l=m.box(true);l.setGravity(Gravity.CENTER_VERTICAL);return l;}
    TextView txt(String s,int size,int color,boolean bold){
        TextView t=m.label(s,size,color);t.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        if(bold)t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }
    Button btn(String s,Runnable fn){
        Button b=m.button(s,0xff203747,m.mint);b.setTextSize(14);b.setMinWidth(0);b.setMinimumWidth(0);
        b.setPadding(d(11),0,d(11),0);b.setMinHeight(d(48));b.setMinimumHeight(d(48));
        b.setOnClickListener(v->fn.run());return b;
    }
    void fill(LinearLayout l,View v){l.addView(v,new LinearLayout.LayoutParams(0,-2,1));}
    void gap(LinearLayout l){l.addView(new Space(m),d(8),d(8));}
    void showReviews(boolean active){
        if(active&&!reviewOnly)beforeReview=search.getText().toString();
        reviewOnly=active;
        search.setText(active?"":beforeReview);root.removeCallbacks(filter);
        render();listTop();
    }
    void finishSearch(){
        root.requestFocus();
        m.getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(),0);
    }
    // Only this open Logbook remembers searches. Contact details have a separate search.
    final class TabState {
        String text="",anchor="",open="";
        boolean pinned;
        int offset;
        void remember(){
            text=search.getText().toString();pinned=onlyPins;open=expanded;
            int first=list.getFirstVisiblePosition();
            boolean stable=root.getHandler()!=null&&!root.getHandler().hasCallbacks(filter)&&first>=0&&first<rows.size()&&list.getChildCount()>0;
            anchor=stable?rows.get(first).optString("id"):"";
            offset=stable?list.getChildAt(0).getTop():0;
        }
        void resume(){
            onlyPins=pinned;expanded=open;
            search.setText(text);root.removeCallbacks(filter);
            render();
            // Reset ListView's stable-ID sync from the other collection before restoring.
            list.setAdapter(adapter);
            if(!anchor.isEmpty())for(int i=0;i<rows.size();i++){
                if(anchor.equals(rows.get(i).optString("id"))){restore(i,offset);return;}
            }
            listTop();
        }
    }
    final TabState contactState=new TabState(),clipState=new TabState();
    void tab(boolean clips){
        if(closed||recordings==clips||current!=null||stationPage())return;
        finishSearch();
        (recordings?clipState:contactState).remember();
        controls.scrollTo(0,0);
        recordings=clips;
        (clips?clipState:contactState).resume();
    }
    void resetClipFilters(){
        if(closed||reading||current==null&&!recordings)return;
        finishSearch();expanded="";onlyPins=false;
        if(current==null){
            recordingFilter=RecordingIndex.Filter.ALL;
            recordingDay=null;
        }
        search.setText("");root.removeCallbacks(filter);
        render();listTop();controls.scrollTo(0,0);
        summary.announceForAccessibility(summary.getText());
    }
    void selectDetail(boolean clips){
        if(!splitDetail()||showClips==clips)return;
        finishSearch();root.removeCallbacks(filter);
        if(showClips)clipsY=controls.getScrollY();else detailsY=controls.getScrollY();
        showClips=clips;
        load();
        controls.post(()->{if(splitDetail()&&showClips==clips)controls.scrollTo(0,clips?clipsY:detailsY);});
    }
    void readerHeader(){
        if(splitDetail()){
            clipsTab.setText("Clips · "+nearbyCount);
            clipsTab.setContentDescription("Recordings for this contact, "+nearbyCount);
            for(Button b:new Button[]{detailsTab,clipsTab}){
                boolean active=b==(showClips?clipsTab:detailsTab);
                CompactUi.tab(m,b,active);
            }
        }
        root.requestLayout();
        if(current==null)reading=hasTranscript=false;
        TranscriptHits.Hit previous=hits.current();
        hits=new TranscriptHits(reading&&showClips?query:"");
        if(reading&&showClips&&!query.isEmpty())for(int i=0;i<rows.size();i++)hits.add(rows.get(i).optString("id"),i,RecordingTools.text(rows.get(i)));
        hits.resume(previous);
        readerNav.setVisibility(hits.count()>0?View.VISIBLE:View.GONE);
        previousHit.setVisibility(hits.count()>1?View.VISIBLE:View.GONE);
        nextHit.setVisibility(previousHit.getVisibility());
        updateHitLabel();
        controls.setVisibility(reading?View.GONE:View.VISIBLE);
        options.setText(reading?"Done":hasTranscript?"Read all":"Log options");
        options.setTextColor(reading||hasTranscript?m.mint:m.white);
        options.setContentDescription(reading?"Return to contact":hasTranscript?"Read all nearby clips in time order":"Logbook settings");
        if(reading){
            back.setContentDescription("Return to contact");
            back.setTooltipText("Return to contact");
        }
    }
    void updateHitLabel(){
        TranscriptHits.Hit hit=hits.current();
        String label="";
        if(hit!=null){
            String word=RecordingTools.text(rows.get(hit.row)).substring(hit.start,hit.end);
            label=hits.number()+" of "+hits.count()+"  ·  "+word;
        }
        hitLabel.setText(label);
    }
    void moveHit(int delta){
        hits.step(delta);
        TranscriptHits.Hit target=hits.current();
        if(target==null)return;
        updateHitLabel();
        adapter.notifyDataSetChanged();
        list.addOnLayoutChangeListener(new View.OnLayoutChangeListener(){
            public void onLayoutChange(View v,int a,int b,int c,int e,int f,int g,int h,int i){
                list.removeOnLayoutChangeListener(this);
                if(closed||hits.current()!=target)return;
                View card=list.getChildAt(target.row-list.getFirstVisiblePosition());
                TextView body=card==null?null:card.findViewWithTag("transcriptBody");
                if(body==null||body.getLayout()==null)return;
                Layout layout=body.getLayout();
                int y=body.getTop()+body.getTotalPaddingTop()+layout.getLineTop(layout.getLineForOffset(target.start));
                int offset=Math.min(0,list.getHeight()/3-y);
                if(offset<0)list.post(()->{
                    if(!closed&&hits.current()==target)restore(target.row,offset);
                });
            }
        });
        restore(target.row,0);
    }
    void toggleReader(){
        finishSearch();root.removeCallbacks(filter);
        if(!reading){
            if(current==null||!hasTranscript)return;
            beforeReader=list.getFirstVisiblePosition();
            readerAnchor=beforeReader>=0&&beforeReader<rows.size()?rows.get(beforeReader).optString("id"):"";
            readerOffset=list.getChildCount()>0?list.getChildAt(0).getTop():0;
            toolOffset=controls.getScrollY();
            reading=true;render();
            if(hits.count()==0){
                listTop();
                // A previously hidden ListView can restore an old row during its first layout.
                TranscriptHits opened=hits;
                list.post(()->{if(!closed&&reading&&opened==hits)listTop();});
            }else moveHit(0);
        }else{
            reading=false;render();
            int at=beforeReader;
            for(int i=0;i<rows.size();i++)if(rows.get(i).optString("id").equals(readerAnchor)){at=i;break;}
            restore(at,readerOffset);
            controls.post(()->{if(!reading&&current!=null)controls.scrollTo(0,toolOffset);});
        }
    }
    void leave(){
        if(reading){toggleReader();return;}
        if(contact.isEmpty()){dismiss();return;}
        finishSearch();contact="";expanded="";render();restore(oldIndex,oldOffset);
    }
    @Override public boolean dispatchKeyEvent(KeyEvent event){
        if(reading&&hits.count()>0&&event.getKeyCode()==KeyEvent.KEYCODE_F3
                &&(event.hasNoModifiers()||event.hasModifiers(KeyEvent.META_SHIFT_ON))){
            if(event.getAction()==KeyEvent.ACTION_DOWN&&event.getRepeatCount()==0)
                moveHit(event.isShiftPressed()?-1:1);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
    @Override public void onBackPressed(){leave();}
    void restore(int requested,int offset){
        int safe=Archive.position(requested,rows.size());
        if(safe>=0)list.setSelectionFromTop(safe,offset);
    }
    void listTop(){restore(0,0);}
    boolean inContactFilter(JSONObject row){
        if(reviewOnly)return index.delivery.get(row).needsReview();
        boolean saved=row.optBoolean("saved"),sent=row.optBoolean("sent");
        if(stationPage())return StationHistory.includes(operator,station,row.optString("mine"),
            index.resolved.get(row),saved,sent);
        return Archive.include(statusFilter,saved,sent);
    }
    java.time.LocalDate recordingDay;
    String searchable(LogIndex view,JSONObject row){
        String name=j.preferred.get(view.resolved.get(row));
        String text=view.searchable.get(row);
        return name.isEmpty()?text:text+" "+name.toLowerCase(Locale.US);
    }
    boolean matchesRecording(JSONObject row,String[] terms){
        return recordingFilter.accepts(row.optString("words"),row.optString("correction"),
                clipIndex.playable.contains(row),row.optBoolean("audioRemoved"))
            &&(!onlyPins||j.pinned(row.optString("id")))
            &&(terms.length==0||Archive.containsAll(searchable(clipIndex,row),terms));
    }
    void pickRecordingDay(){
        if(closed||current!=null||!recordings||clipIndex==null)return;
        finishSearch();
        ContactDate.Days days=new ContactDate.Days();
        String[] terms=Archive.terms(query);
        for(JSONObject row:clipIndex.items)if(matchesRecording(row,terms))days.add(row.optLong("time"));
        new DayPicker(this,search.getText().toString().trim(),days,day->Objects.equals(recordingDay,day),day->{
            if(closed||current!=null||!recordings)return;
            recordingDay=day;expanded="";filtered();
        },true).show();
    }
    void pickDate(){
        if(closed||current!=null||recordings||index==null)return;
        finishSearch();
        String typed=search.getText().toString();
        String[] terms=Archive.contactTerms(ContactDate.withoutDate(typed));
        ContactDate.Days days=new ContactDate.Days();
        for(JSONObject row:index.items){
            if(inContactFilter(row)&&Archive.containsAll(searchable(index,row),terms))days.add(row.optLong("time"));
        }
        new DayPicker(this,typed,days).show();
    }
    void chooseDate(String typed,java.time.LocalDate day){
        if(closed||current!=null||recordings||!typed.contentEquals(search.getText()))return;
        search.setText(ContactDate.select(typed,day));
        search.setSelection(0);root.removeCallbacks(filter);finishSearch();filtered();
    }
    void exportContacts(){
        if(closed||reviewOnly||stationPage()||recordings||current!=null||statusFilter==Archive.DRAFTS)return;
        if(query.isEmpty()){j.exports();return;}
        // Flush a pending search keystroke before taking the membership snapshot.
        root.removeCallbacks(filter);load();
        if(index==null||index.version!=indexVersion){j.toast("Updating contacts. Try Export again.");return;}
        new ExportPage(j,search.getText().toString().trim(),rows).open();
    }
    void filtered(){load();listTop();}
    final Runnable filter=this::filtered;
    final Runnable refresh=this::render;
    // The list is a display snapshot. Contact actions always re-read the stored record.
    static final class LogIndex {
        final GlobeModel world=new GlobeModel();
        final List<JSONObject> items;
        final int version;
        boolean hasSaved;
        final ExchangeIndex exchanges=new ExchangeIndex();
        final Map<JSONObject,WrlState> delivery=new IdentityHashMap<>();
        final Map<JSONObject,String> searchable=new IdentityHashMap<>();
        final Map<JSONObject,String> resolved=new IdentityHashMap<>();
        final Set<JSONObject> playable=Collections.newSetFromMap(new IdentityHashMap<>());
        LogIndex(List<JSONObject> rows,int version){items=rows;this.version=version;}
    }
    LogIndex index,clipIndex;
    volatile int indexVersion,clipVersion;
    boolean loadingClips;
    final Runnable reloadClips=()->buildIndex(true);
    volatile boolean closed;
    final Runnable reindex=()->buildIndex(false);
    SharedPreferences[] observed(){
        return new SharedPreferences[]{DigiPage.prefs(m),WrlSync.prefs(m),QrzJob.prefs(m),QrzKey.prefs(m),j.prefs,m.groups.prefs};
    }
    boolean stale(boolean clips,int version){
        return closed||version!=(clips?clipVersion:indexVersion)||Thread.currentThread().isInterrupted();
    }
    void buildIndex(boolean clips){
        if(closed||j.indexer.isShutdown())return;
        if(clips)loadingClips=true;
        int version=clips?++clipVersion:++indexVersion;
        Map<Integer,String> names=new HashMap<>(m.groups.names);
        j.indexer.execute(()->{
            if(stale(clips,version))return;
            LogIndex ready=new LogIndex(j.list(clips?j.clips:j.contacts),version);
            SharedPreferences prefs=WrlSync.prefs(m);

            for(JSONObject o:ready.items){
                if(stale(clips,version))return;
                String number=o.optString("peer"),resolved=number;
                resolved=j.display(o,names);
                String original=Journal.receivedIds(o);
                ready.resolved.put(o,resolved);
                if(clips){
                    if(!o.optBoolean("audioRemoved")&&RecordingTools.available(j,o))ready.playable.add(o);
                    ready.searchable.put(o,Archive.index(resolved,meta(o),RecordingTools.text(o),number,original,o.optString("mine")));
                    continue;
                }
                ready.world.add(operator,o.optString("mine"),resolved,o.optBoolean("saved"),o.optBoolean("sent"),o.optLong("time"));
                ready.hasSaved|=o.optBoolean("saved")||o.optBoolean("sent");
                ready.exchanges.add(o.optString("id"),o.optString("mine"),resolved,o.optString("target"),
                    o.optBoolean("radio"),o.optLong("time"),o.optBoolean("saved")||o.optBoolean("sent"));
                WrlState state=WrlState.of(prefs,operator,o);
                ready.delivery.put(o,state);
                ready.searchable.put(o,Archive.index(resolved,meta(o),RecordingTools.text(o),number,original,
                    status(o),state.label(),Archive.contactTags(o.optBoolean("radio"),o.optString("band")),Destination.displayMode(o.optString("target"))));
            }
            m.runOnUiThread(()->{
                if(stale(clips,version)||m.isDestroyed())return;
                if(clips){clipIndex=ready;loadingClips=false;}
                else {index=ready;if(globe!=null)globe.reload();}
                if(clips==(current!=null||recordings))render();
            });
        });
    }
    public void onSharedPreferenceChanged(SharedPreferences p,String k){
        if(closed)return;
        if(p==j.prefs&&k!=null&&!k.startsWith("dmr.")){
            if(current!=null&&(k.startsWith("grid.")||k.equals("bearing")||k.equals("miles")||k.equals("homeGrid"))){
                root.removeCallbacks(refresh);root.post(refresh);
            }
            return;
        }
        if(p==m.groups.prefs&&"selected".equals(k))return;
        if(p==WrlSync.prefs(m)&&("status".equals(k)||"last".equals(k)||"wait".equals(k)))return;
        if(p==j.clips||p==j.prefs||p==m.groups.prefs){
            clipVersion++;root.removeCallbacks(reloadClips);
            if(current!=null||recordings){
                loadingClips=true;root.postDelayed(reloadClips,80);
            }else{clipIndex=null;loadingClips=false;}
            if(p==j.clips)return;
        }
        if(index!=null){
            if(p==j.contacts)index.exchanges.changed(k);
            // A lookup or favorite rename can affect multiple resolved call signs.
            if(p==j.prefs||p==m.groups.prefs)index.exchanges.changed(null);
        }
        indexVersion++;
        root.removeCallbacks(reindex);root.postDelayed(reindex,80);
        if(current==null&&!recordings)return;
        root.removeCallbacks(refresh);root.postDelayed(refresh,100);
    }
    boolean matchesContact(Heard.Entry e){
        if(!isShowing()||contact.isEmpty())return false;
        try{
            JSONObject row=new JSONObject(j.contacts.getString(contact,""));
            return e.matchesSaved(row.optBoolean("saved")||row.optBoolean("sent"),peer(row),
                row.optString("target"),row.optLong("time"),Journal.receivedIds(row));
        }catch(org.json.JSONException ex){return false;}
    }
    void stationGrid(JSONObject row){
        String call=StationHistory.compassStation(j.prefs.getBoolean("bearing",false),m.station(),
            row.optString("mine"),row.optString("peer"),row.optBoolean("saved")||row.optBoolean("sent"));
        if(call.isEmpty())return;
        String home=m.localInfo.origin(),to=j.prefs.getString("grid."+call,"");
        boolean known=Bearing.valid(to);
        gap(tools);
        if(known&&Bearing.valid(home)){
            Compass path=new Compass(m);
            path.showPath(call,home,to,j.prefs.getBoolean("miles",true));
            tools.addView(txt("Bearing · From "+home,14,m.muted,false));
            tools.addView(path,-1,path.height());gap(tools);
        }
        Button grid=btn(known?"Edit grid · "+to:"Add grid for "+call,()->{
            if(!isShowing())return;
            new GridEditor(m,call,ignored->{}).show();
        });
        tools.addView(grid,-1,-2);
    }
    void directFavorite(JSONObject row){
        if(!row.optBoolean("saved")&&!row.optBoolean("sent"))return;
        String ids=Journal.receivedIds(row);
        if(ids.isEmpty())return;
        Heard.Entry e=new Heard.Entry(peer(row),row.optString("target"),row.optLong("time"),ids);
        if(e.unsavedDirects(m.groups.names,m.station(),m.master==null?0:m.master.id).isEmpty())return;
        Button add=btn("Add direct favorite",()->RadioPages.fromContact(this,e));
        add.setContentDescription("Add "+e.call+" as a BrandMeister direct favorite. "+DmrIdentity.label(ids));
        add.setMinHeight(d(48));add.setMinimumHeight(d(48));gap(tools);tools.addView(add,-1,-2);
    }
    JSONObject current;
    void render(){
        current=null;
        if(!contact.isEmpty()){
            try{current=new JSONObject(j.contacts.getString(contact,""));}catch(Exception e){contact="";}
        }
        boolean detail=current!=null;
        globeButton.setVisibility(!detail&&!stationPage()&&!recordings?View.VISIBLE:View.GONE);
        globeButton.setEnabled(index!=null&&!operator.isEmpty());
        if(!detail)reading=false;
        if(detail!=innerSearch){
            showClips=false;detailsY=clipsY=0;controls.scrollTo(0,0);innerSearch=detail;
            if(detail)savedQuery=search.getText().toString();
            search.setText(detail?"":savedQuery);root.removeCallbacks(filter);
            query=search.getText().toString().trim().toLowerCase(Locale.US);
            onlyPins=false;
        }
        filters.setVisibility(detail||recordings||reviewOnly||stationPage()?View.GONE:View.VISIBLE);
        pinnedOnly.setVisibility(detail||recordings?View.VISIBLE:View.GONE);
        pinnedOnly.setSelected(onlyPins);pinnedOnly.setText((onlyPins?"★":"☆")+(compact?"":" Pinned"));
        pinnedOnly.setTooltipText(onlyPins?"Show all recordings":"Only pinned recordings");
        pinnedOnly.setTextColor(onlyPins?m.base:m.white);pinnedOnly.setBackground(m.shape(onlyPins?amber:m.card,13));
        pinnedOnly.setContentDescription(onlyPins?"Show all recordings":"Only pinned recordings");
        for(int i=0;i<statusChoices.length;i++){
            Button option=statusChoices[i];boolean on=i==statusFilter;
            option.setSelected(on);option.setMaxLines(1);m.fit(option,11,14);
            option.setTextColor(on?m.mint:m.muted);
            android.graphics.drawable.InsetDrawable pill=new android.graphics.drawable.InsetDrawable(
                m.shape(on?0xff143c38:0x00000000,9),0,d(7),0,d(7));
            option.setBackground(pill);option.setPadding(d(2),0,d(2),0);
        }
        exportButton.setVisibility(!reviewOnly&&!stationPage()&&!detail&&!recordings&&statusFilter!=Archive.DRAFTS&&index!=null&&index.hasSaved?View.VISIBLE:View.GONE);
        heading.setText(detail?j.preferred.label(peer(current)):stationPage()?j.preferred.label(station):"Logbook");
        heading.setMaxLines(detail?2:1);
        m.fit(heading,11,22);
        back.setVisibility(detail||stationPage()?View.VISIBLE:View.GONE);
        heading.setGravity(detail?Gravity.CENTER:Gravity.START|Gravity.CENTER_VERTICAL);
        back.setText(compact?"←":detail?"‹ Back":"‹ Home");
        back.setContentDescription(detail?"Back to contacts":"Back to radio");
        back.setTooltipText(back.getContentDescription());
        {
            tools.removeAllViews();
            if(detail){
                String state=current.optBoolean("saved")||current.optBoolean("sent")?"Saved":"Draft";
                String band=current.optString("band");
                tools.addView(txt(state+" · "+current.optString("target")+" · "+Bands.compact(band)+(current.optBoolean("radio")?"  ·  Radio companion":""),15,m.mint,true));
                tools.addView(txt(Contact.utc(current.optLong("time"),compact?"yyyy-MM-dd HH:mm:ss":"MMM d, yyyy   ·   HH:mm:ss")+" UTC",14,m.muted,false));gap(tools);
                LinearLayout row=line();tools.addView(row);
                ContactPage page=new ContactPage(this,current);
                boolean busy=Journal.processing.contains(contact),sent=current.optBoolean("sent");
                boolean queued=QrzJob.queued(m,current);
                boolean marked=current.optBoolean("qrzFound");
                boolean reviewQrz=!sent&&!queued&&(marked||current.has("qrzIssue"));
                if(queued||(reviewQrz&&!busy&&!marked)){
                    TextView msg=txt(queued?"Waiting to upload to QRZ":current.optString("qrzIssue"),14,amber,false);
                    msg.setMaxLines(2);msg.setEllipsize(TextUtils.TruncateAt.END);
                    msg.setPadding(0,d(7),0,0);tools.addView(msg);
                }
                Button send=btn(queued&&!busy?"Cancel upload":sent?"QRZ sent":busy?"Sending…":reviewQrz?(marked?"In QRZ  ›":status(current)):"Send to QRZ",queued?page::cancelQueued:reviewQrz?page::reviewQrz:page::confirm);
                send.setEnabled(!busy&&!sent);
                if(marked&&!busy&&!sent&&!queued)send.setContentDescription("Marked in QRZ. Review local mark");
                if(send.isEnabled()){send.setBackground(m.shape(m.mint,15));send.setTextColor(m.base);}
                else send.setTextColor(m.muted);
                fill(row,send);gap(row);
                Button edit=btn(current.optBoolean("saved")||sent?"Edit contact":"Review draft",page::edit);edit.setEnabled(!busy&&!queued);fill(row,edit);
                if(current.optBoolean("saved")&&DigiPage.connected(m)&&m.station().equals(current.optString("mine"))){
                    String digiLabel=DigiPage.status(m,current);
                    tools.addView(btn("DigiQSL"+(digiLabel.isEmpty()?"":" · "+digiLabel)+" ›",()->DigiPage.manual(m,current)),-1,-2);
                }
                WrlState deliveryState=wrl(current);
                if(deliveryState!=WrlState.EXCLUDED){
                    Button delivery=btn(deliveryState==WrlState.PAST?"Send to WRL":deliveryState.label()+"   ›",page::wrl);
                    delivery.setEnabled(!busy);delivery.setMinHeight(d(48));delivery.setMinimumHeight(d(48));
                    delivery.setTextColor(deliveryState.pending()||deliveryState.needsReview()?amber:sky);delivery.setBackgroundColor(m.base);
                    tools.addView(delivery,-1,-2);
                }
                String call=peer(current);
                if(Contact.valid(call)){
                    Button name=btn(j.preferred.get(call).isEmpty()?"Preferred name":"Edit preferred name",()->j.preferred.edit(call,this::render));
                    name.setTextColor(m.mint);name.setBackgroundColor(m.base);
                    tools.addView(name,-1,-2);
                }
                directFavorite(current);
                stationGrid(current);
            }else if(stationPage()){
                tools.addView(txt("Saved exchanges with "+station,16,m.mint,true));
            }else{
                LinearLayout tabs=line();tools.addView(tabs);
                if(contacts.getParent()!=null)((ViewGroup)contacts.getParent()).removeAllViews();
                fill(tabs,contacts);gap(tabs);fill(tabs,audio);
            }
        }
        for(Button b:new Button[]{contacts,audio}){
            CompactUi.tab(m,b,(b==audio)==recordings);
        }
        search.setHint(detail||recordings?"Search":compact?"Search":"Call, channel or status");
        search.setContentDescription(detail?"Search this exchange’s transcripts":recordings?"Search call signs, channels or transcripts":"Search call signs, channels, dates and sync status");
        load();
    }
    WrlState wrl(JSONObject o){return WrlState.of(WrlSync.prefs(m),m.station(),o);}
    String status(JSONObject o){
        return o.optBoolean("sent")?"QRZ sent":QrzJob.queued(m,o)?"QRZ queued":o.optBoolean("qrzFound")?"In QRZ":o.has("qrzIssue")?"Check QRZ":o.optBoolean("saved")?"Saved":"Draft";
    }
    String meta(JSONObject o){return o.optString("target")+"   ·   "+Contact.utc(o.optLong("time"),"MMM d, yyyy  HH:mm:ss")+" UTC";}
    String peer(JSONObject o){
        return j.display(o,m.groups.names);
    }
    String idLabel(JSONObject o){
        String ids=Journal.receivedIds(o);
        return ids.isEmpty()||ids.equals(peer(o))?"":"  ·  "+DmrIdentity.label(ids);
    }
    void load(){
        resetClips.setVisibility(View.GONE);
        rows.clear();linkedById.clear();hasTranscript=false;nearbyCount=0;
        boolean filterClips=recordings&&current==null;
        boolean narrowed=filterClips&&(recordingFilter!=RecordingIndex.Filter.ALL||recordingDay!=null||onlyPins);
        String clipLabel=RecordingIndex.filters(recordingDay,recordingFilter,onlyPins);
        recordingFilterButton.setVisibility(filterClips?View.VISIBLE:View.GONE);
        recordingFilterButton.setSelected(narrowed);
        recordingFilterButton.setText(narrowed?"Filter •":"Filter");
        recordingFilterButton.setContentDescription("Filter recordings. "+clipLabel);
        recordingFilterButton.setTextColor(narrowed?amber:m.mint);
        boolean mainContacts=current==null&&!recordings&&!stationPage();
        if(mainContacts){
            exportButton.setText("Export");
            exportButton.setContentDescription(query.isEmpty()?"Export all saved contacts":"Export search results or all saved contacts");
        }
        int reviews=0;
        boolean contactsView=current==null&&!recordings;
        dateButton.setVisibility(contactsView?View.VISIBLE:View.GONE);
        dateButton.setEnabled(index!=null);
        LogIndex view=contactsView?index:clipIndex;
        if(view==null){
            if(!contactsView&&!loadingClips)buildIndex(true);
            find.setVisibility(View.VISIBLE);
            review.setVisibility(View.GONE);summary.setText(contactsView?"Loading contacts…":"Loading recordings…");
            readerHeader();adapter.notifyDataSetChanged();return;
        }
        ContactDate dates=contactsView?new ContactDate(query):null;
        if(contactsView){
            dateButton.setSelected(dates.selected());
            dateButton.setBackground(m.shape(dates.selected()?0xff164837:0xff203747,12));
            dateButton.setText(dates.selected()?"Date •":"Date");
            dateButton.setContentDescription(dates.selected()?"Change or remove UTC date":"Choose a UTC date");
        }
        String[] terms=contactsView?dates.terms:Archive.terms(query);
        String other=current==null?"":peer(current);
        String ids=current==null||current.optBoolean("radio")?"":Journal.receivedIds(current);
        for(JSONObject o:view.items){
            if(current==null&&!recordings){
                if(mainContacts&&index.delivery.get(o).needsReview())reviews++;
                if(!dates.includes(o.optLong("time"))||!inContactFilter(o))continue;
            }

            if(filterClips){
                if(!RecordingIndex.onDay(recordingDay,o.optLong("time"))||!matchesRecording(o,terms))continue;
                rows.add(o);continue;
            }
            if(current!=null){
                if(!Archive.nearby(current.optString("target"),current.optLong("time"),o.optString("target"),o.optLong("time")))continue;
                if(!Archive.participant(other,current.optString("mine"),view.resolved.get(o),o.optString("dir"),o.optString("mine"))){
                    String received=DmrIdentity.id(o.optString("target"),o.optString("peer"),o.optString("dmrId"));
                    if(!Archive.matchingId(ids,received,o.optString("dir"),current.optString("mine"),
                        o.optString("mine"),o.optString("target")))continue;
                    linkedById.put(o,received);
                }
            }
            if(current!=null)nearbyCount++;
            if(current!=null&&!hasTranscript&&!RecordingTools.text(o).isEmpty())hasTranscript=true;
            if(!reading){
                if(onlyPins&&!j.pinned(o.optString("id")))continue;
                if(terms.length>0){
                    String text=searchable(view,o);
                    if(linkedById.containsKey(o))text=other.toLowerCase(Locale.US)+" "+text;
                    if(!Archive.containsAll(text,terms))continue;
                }
            }
            rows.add(o);
        }
        if(current!=null)Collections.reverse(rows);
        if(reading&&!hasTranscript){reading=false;render();return;}
        readerHeader();
        find.setVisibility(current!=null&&(nearbyCount==0||splitDetail()&&!showClips)?View.GONE:View.VISIBLE);
        String unit=current!=null||recordings?"recording":"contact";
        String count=rows.size()+" "+unit+(rows.size()==1?"":"s");
        String caption;
        if(rows.isEmpty()){
            if(!query.isEmpty())caption=onlyPins?"No pinned matches. Clear the search or show all.":"No matches. Try another search.";
            else if(onlyPins)caption="No pinned recordings here.";
            else if(current!=null)caption="No recordings within three minutes of this contact.";
            else if(recordings)caption="No audio yet. Enable call recording in Settings.";
            else if(stationPage())caption="No saved contacts with "+station+".";
            else if(statusFilter==Archive.DRAFTS)caption="No suggested contacts yet.";
            else caption="No saved contacts yet. Tap Log caller or save a draft.";
        }else if(current!=null)caption=count+"   ·   ±3 min   ·   Oldest first";
        else caption=count+"   ·   Newest first";
        if(narrowed)caption=clipLabel+"  ·  "+rows.size()+(rows.isEmpty()?"\nChange filter or search.":"");
        if(compact&&!rows.isEmpty()&&!narrowed)caption=current!=null?count+"  ·  ±3 min":count;
        review.setVisibility(mainContacts&&(reviews>0||reviewOnly)?View.VISIBLE:View.GONE);
        review.setText(reviewOnly?"Done":"Review WRL ("+reviews+")");
        review.setContentDescription(reviewOnly?"Return to logbook filters":"Review WRL contacts, "+reviews+" contacts");
        if(mainContacts&&reviewOnly)caption=reviews==0?"No contacts need review":rows.isEmpty()?"No matches. Clear search.":"WRL review  ·  "+rows.size();
        if(current!=null&&nearbyCount==0)caption="No recordings within three minutes of this contact.";
        if(rows.isEmpty()&&!reading&&(narrowed||onlyPins||!query.isEmpty())){
            boolean local=current!=null&&nearbyCount>0;
            if(local||filterClips&&!view.items.isEmpty()){
                caption=narrowed?clipLabel+" · No matches.":onlyPins?"No pinned matches.":"No matching recordings.";
                resetClips.setText(local?"Show all clips":"Show all recordings");
                resetClips.setContentDescription(local?"Clear search and pinned filter for this contact":
                    "Clear recording search, date and filters");
                resetClips.setVisibility(View.VISIBLE);
            }
        }
        summary.setText(caption);
        adapter.notifyDataSetChanged();
    }
    void explainLink(LinearLayout card,JSONObject o){
        String number=linkedById.get(o);
        if(number==null)return;
        TextView label=txt("Matched by DMR ID "+number+" · Check speaker",14,amber,true);
        label.setPadding(0,d(5),0,d(4));card.addView(label);
    }
    View transcriptCard(JSONObject o,int row){
        boolean tx="TX".equals(o.optString("dir"));
        LinearLayout card=column();card.setBackground(m.shape(tx?0xff112e30:m.card,9));
        card.setPadding(d(11),d(7),d(11),d(9));
        if(!rows.isEmpty()&&rows.get(0)==o){
            TextView about=txt("Nearby clips  ·  ±3 min  ·  UTC",14,m.muted,false);
            about.setPadding(0,0,0,d(5));card.addView(about);
        }
        TextView speaker=txt((tx?"You  ·  ":"")+j.preferred.label(peer(o)),16,tx?m.mint:sky,true);
        speaker.setAccessibilityHeading(true);card.addView(speaker);explainLink(card,o);
        String time=Contact.utc(o.optLong("time"),"HH:mm:ss");
        if(!o.optString("correction").isEmpty())time+="  ·  Edited";
        if(o.optBoolean("audioRemoved"))time+="  ·  Text only";
        card.addView(txt(time,14,m.muted,false));
        String words=RecordingTools.text(o);
        TextView text=txt(words.isEmpty()?"No transcript yet":words,18,words.isEmpty()?m.muted:m.white,false);
        text.setPadding(0,d(8),0,0);text.setLineSpacing(d(3),1);
        text.setTextIsSelectable(!words.isEmpty());text.setTag("transcriptBody");
        if(!hits.row(row).isEmpty()){
            SpannableString marks=new SpannableString(words);
            for(TranscriptHits.Hit hit:hits.row(row)){
                boolean active=hit==hits.current();
                marks.setSpan(new android.text.style.BackgroundColorSpan(active?amber:0xff166957),hit.start,hit.end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if(active)marks.setSpan(new android.text.style.ForegroundColorSpan(m.base),hit.start,hit.end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            text.setText(marks);
        }
        card.addView(text);
        return card;
    }
    View card(JSONObject o){

        boolean clip=o.has("dir"),tx="TX".equals(o.optString("dir"));
        String id=o.optString("id");
        LinearLayout box=column();box.setBackground(m.shape(tx?0xff112e30:m.card,9));box.setPadding(d(11),d(6),d(11),d(6));
        LinearLayout top=line();box.addView(top);
        if(clip){
            TextView dir=txt(tx?"TX":"RX",12,tx?m.mint:sky,true);
            dir.setBackground(m.shape(tx?0xff1d4843:0xff213e57,7));dir.setPadding(d(7),d(4),d(7),d(4));
            top.addView(dir);gap(top);
        }
        boolean full=clip&&id.equals(expanded);
        boolean concise=clip&&current!=null&&!full;
        TextView caller=txt(j.preferred.label(peer(o)),16,m.white,true);caller.setIncludeFontPadding(false);
        fill(top,caller);
        String status=clip?"":status(o);
        long size=clip?RecordingIndex.size(j.folder,id,o.optInt("rate")):0;
        String duration=!clip||o.optBoolean("audioRemoved")?"":size>0?new PlaybackClock(size,o.optInt("rate")).duration:o.has("sec")?Archive.duration(o.optInt("sec")):"";
        if(!clip)top.addView(txt(status+"   ›",14,(status.equals("Draft")||status.equals("Check QRZ")||status.equals("QRZ queued"))?amber:m.mint,true));
        if(clip){
            boolean starred=j.pinned(id);
            Button star=btn(starred?"★":"☆",()->{
                j.togglePin(id);
                if(onlyPins&&id.equals(expanded))expanded="";
                load();
            });
            star.setPadding(0,0,0,0);star.setTextSize(25);star.setTextColor(starred?amber:m.muted);
            star.setBackgroundColor(0);star.setSelected(starred);
            star.setContentDescription((starred?"Unpin":"Pin")+" recording by "+peer(o)+" at "+Contact.utc(o.optLong("time"),"HH:mm:ss")+" UTC");
            top.addView(star,d(48),d(48));
        }
        explainLink(box,o);
        String description=meta(o)+(linkedById.containsKey(o)?"":idLabel(o));
        String label=concise?Archive.clipTime(current.optLong("time"),o.optLong("time"),duration):
            description+(duration.isEmpty()?"":"  ·  "+duration);
        TextView meta=txt(label,13,m.muted,false);
        if(concise)meta.setContentDescription(description+" "+duration);
        meta.setIncludeFontPadding(false);meta.setPadding(0,d(2),0,0);box.addView(meta);
        if(!clip){
            String channel=o.optString("target");
            String mode=Destination.displayMode(channel);
            meta.setText(mode+"  ·  "+channel+"  ·  "+Bands.compact(o.optString("band"))+idLabel(o)
                +(o.optBoolean("radio")?"  ·  Radio companion":""));
            TextView date=txt(Contact.utc(o.optLong("time"),"MMM d, yyyy  ·  HH:mm:ss")+" UTC",14,m.muted,false);
            date.setIncludeFontPadding(false);date.setPadding(0,d(2),0,0);
            meta.setTextColor(sky);meta.setTextSize(14);
            String digi=DigiPage.status(m,o);
            if(!digi.isEmpty())box.addView(txt("DigiQSL · "+digi,14,m.muted,false));
            WrlState sync=index==null?null:index.delivery.get(o);
            if(sync==null)sync=wrl(o);
            if(sync!=WrlState.EXCLUDED){
                TextView state=txt(sync.label(),14,sync.pending()||sync.needsReview()?amber:m.muted,false);
                box.addView(CompactUi.pair(m,date,state),-1,-2);
            }else box.addView(date);
            box.setOnClickListener(v->{
                oldIndex=list.getFirstVisiblePosition();oldOffset=list.getChildAt(0).getTop();
                finishSearch();contact=id;render();listTop();
            });return box;
        }
        boolean working=Journal.processing.contains(id);
        String words=RecordingTools.text(o);
        boolean ready=size>0,edited=!o.optString("correction").isEmpty();
        boolean textOnly=!ready&&o.optBoolean("audioRemoved");
        if(full&&!tx&&!o.optString("mine").isEmpty())
            box.addView(txt("Received by "+o.optString("mine"),15,sky,false));
        if(!ready)box.addView(txt(textOnly?"Text only  ·  Audio deleted":"Audio unavailable",14,textOnly?sky:amber,true));
        if(edited)box.addView(txt("Edited text",14,sky,true));
        String shown=full?words:Archive.excerpt(words,query);
        TextView text=txt(words.isEmpty()?(working?"Transcribing…":"No transcript yet"):shown,16,words.isEmpty()?m.muted:m.white,false);
        if(!words.isEmpty()&&!query.isEmpty()){
            SpannableString marked=new SpannableString(shown);
            for(String term:query.split("\\s+")){
                if(term.isEmpty())continue;
                java.util.regex.Matcher hits=java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(term),
                    java.util.regex.Pattern.CASE_INSENSITIVE|java.util.regex.Pattern.UNICODE_CASE).matcher(shown);
                while(hits.find())marked.setSpan(new android.text.style.BackgroundColorSpan(0xff166957),hits.start(),hits.end(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            text.setText(marked);
        }
        text.setLineSpacing(d(full?3:1),1);text.setPadding(0,d(5),0,d(3));box.addView(text);
        if(!full){text.setMaxLines(!query.isEmpty()||current!=null?5:2);text.setEllipsize(TextUtils.TruncateAt.END);}
        else text.setTextIsSelectable(true);
        Runnable toggle=()->{finishSearch();expanded=full?"":id;adapter.notifyDataSetChanged();};
        if(!full)text.setOnClickListener(v->toggle.run());
        LinearLayout actions=line();box.addView(actions,box.indexOfChild(text));
        boolean playing=id.equals(j.playingId);
        Button play=btn(playing?"■  Stop":"▶  Play",()->{if(playing)j.stopPlayback();else j.play(o);});
        play.setEnabled(playing||ready);play.setAlpha(play.isEnabled()?1:.42f);
        play.setContentDescription((playing?"Stop ":"Play ")+peer(o)+" "+meta(o));if(ready||playing)fill(actions,play);
        Button details=btn(full?"Less":"Details",toggle);
        String subject=peer(o)+" at "+Contact.utc(o.optLong("time"),"HH:mm:ss")+" UTC";
        details.setContentDescription((full?"Collapse":"Show")+" recording details for "+subject);
        if(full||compact){
            if(ready||playing)gap(actions);fill(actions,details);
        }else{
            box.removeView(actions);
            if(ready||playing){
                actions.removeView(play);
                play.setText(playing?"■":"▶");play.setTextSize(18);play.setPadding(0,0,0,0);
                play.setBackgroundColor(0);play.setTooltipText(playing?"Stop":"Play");
                top.addView(play,top.getChildCount()-1,new LinearLayout.LayoutParams(d(48),d(48)));
            }
            details.setText("›");details.setTextSize(24);details.setTextColor(m.muted);
            details.setPadding(0,0,0,0);details.setBackgroundColor(0);details.setTooltipText("Recording details");
            top.addView(details,d(48),d(48));box.setOnClickListener(v->toggle.run());
        }
        if(full){
            gap(box);
            Button change=btn(words.isEmpty()?"Add text":"Edit transcript",()->RecordingTools.edit(this,o));
            change.setContentDescription(change.getText()+" for "+subject);change.setEnabled(!working);box.addView(change,-1,-2);gap(box);
            LinearLayout more=line();box.addView(more);
            Button transcribe=btn(working?"Working…":words.isEmpty()?"Transcribe":"Transcribe again",()->{j.transcribe(o,true);adapter.notifyDataSetChanged();});
            transcribe.setEnabled(!working);
            boolean showTranscribe=ready&&!edited;
            transcribe.setContentDescription(transcribe.getText()+" for "+subject);
            int width=m.getResources().getConfiguration().screenWidthDp;
            boolean stack=width<360||m.getResources().getConfiguration().fontScale>1.15f;
            if(stack)more.setOrientation(LinearLayout.VERTICAL);
            if(showTranscribe){
                if(stack||j.pinned(id))more.addView(transcribe,-1,-2);
                else fill(more,transcribe);
                if(!j.pinned(id))gap(more);
            }
            if(!j.pinned(id)){
                Button del=btn("Delete…",()->RecordingPrompt.remove(this,o));del.setTextColor(0xffffac9a);del.setEnabled(!playing&&!working);
                del.setContentDescription((textOnly?"Delete transcript by ":"Delete recording by ")+subject);
                if(stack)more.addView(del,-1,-2);else fill(more,del);
            }else{
                TextView lock=txt("Unpin to delete this recording.",14,m.muted,false);lock.setPadding(0,d(8),0,0);box.addView(lock);
            }
        }
        return box;
    }
    final Runnable tick=new Runnable(){public void run(){
        if(j.clock==null){player.setVisibility(View.GONE);return;}
        if(closed||!m.visible||m.tabs.top()!=Library.this||!root.hasWindowFocus()||!root.isShown())return;
        String stamp=j.clock.label();
        if(!stamp.contentEquals(elapsed.getText()))elapsed.setText(stamp);
        progress.setProgress(j.clock.progress());root.postDelayed(this,160);
    }};
    // Only the progress display follows focus. The audio worker owns the
    // cursor and may have advanced while a dialog or another tab covered us.
    @Override public void onWindowFocusChanged(boolean focused){
        root.removeCallbacks(tick);
        if(focused&&j.clock!=null)tick.run();
    }
    void playback(String s){
        root.removeCallbacks(tick);now.setText(s);player.setVisibility(View.VISIBLE);tick.run();adapter.notifyDataSetChanged();
    }
}
