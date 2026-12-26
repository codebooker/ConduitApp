package local.relay.voice;
import android.app.*;
import android.graphics.Typeface;
import android.view.*;
import android.widget.*;
import android.text.*;
import java.util.*;
import org.json.JSONArray;

final class RadioPages extends TabPage {
    static final int KODIAK=5,IDS=7,GO=8,HEARD=9;
    private static final String[] TYPES={"BrandMeister group","Direct contact","D-STAR","TGIF group","M17","FreeDMR group","System X group","ADN group","System Fusion","P25","IAX Direct","AllStarLink AppAuth","AllStarLink Node","EchoLink","NXDN"};
    final Main m;
    final Groups g;
    final ArrayList<Integer> order;
    final HashMap<Integer,String> names;
    final LinearLayout root,body,footer,tools;
    final LinearLayout nav;
    final TextView title;
    final Button back,refreshHeard,editAction;
    final ScrollView scroll;
    boolean editFirst,changed;
    int screen,kind,original,edited,editorY;
    EditText code,name;
    FavoriteDraft draft;
    final FavoriteOrder selection,returnTo;
    final int blue=0xff98d7ff;
    RadioPages(Main ui){this(ui,RadioTabs.FAVORITES);}
    private RadioPages(Main ui,int section){
        super(ui);
        m=ui;g=m.groups;selection=new FavoriteOrder(g.selected);returnTo=new FavoriteOrder(g.anchor);order=new ArrayList<>(g.numbers);names=new HashMap<>(g.names);
        root=new LinearLayout(m){
            @Override protected void onMeasure(int width,int height){
                int room=MeasureSpec.getSize(height)-getPaddingTop()-getPaddingBottom();
                WindowInsets insets=getRootWindowInsets();
                boolean keyboard=android.os.Build.VERSION.SDK_INT>=30&&insets!=null
                    ?insets.isVisible(WindowInsets.Type.ime())
                    :room<d(m.getResources().getConfiguration().screenHeightDp-100);
                boolean shortSearch=screen==0&&room<d(315);
                boolean typing=keyboard&&((screen==2||screen==4)&&room<d(315)||screen==GO&&room<d(230));

                if(screen==GO&&footer!=null)footer.setVisibility(typing&&room<d(163)?GONE:VISIBLE);
                if(getChildCount()>0)getChildAt(0).setVisibility(shortSearch||typing?GONE:VISIBLE);
                if(screen==2&&footer!=null)footer.setVisibility(typing?GONE:VISIBLE);
                if(screen==0&&footer!=null)footer.setVisibility(shortSearch||keyboard?GONE:VISIBLE);
                super.onMeasure(width,height);
            }
        };
        root.setOrientation(LinearLayout.VERTICAL);root.setGravity(Gravity.START);root.setPadding(d(14),0,d(14),d(4));root.setBackgroundColor(m.base);
        LinearLayout bar=m.box(true);root.addView(bar);back=button("‹ Back",this::leave);bar.addView(back);
        title=text("",22,m.white,true);title.setPadding(d(14),0,0,0);fill(bar,title);
        editAction=button("Edit",this::editSaved);
        editAction.setContentDescription("Edit favorites");editAction.setBackgroundColor(0);
        bar.addView(editAction,d(68),d(48));
        refreshHeard=button("↻",this::renderList);
        refreshHeard.setContentDescription("Refresh heard list");refreshHeard.setTooltipText("Refresh heard list");
        refreshHeard.setVisibility(View.GONE);refreshHeard.setPadding(0,0,0,0);m.fit(refreshHeard,18,26);
        bar.addView(refreshHeard,d(48),d(48));
        tools=col();root.addView(tools);
        scroll=new ScrollView(m);body=col();scroll.addView(body);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        footer=col();root.addView(footer);
        nav=RadioTabs.bar(m,section);RadioTabs.install(this,m,root,nav);
        onClose(()->{if(directory!=null)directory.dismiss();if(m.panel==this)m.panel=null;});
    }
    static void open(Main m,int mode){open(m,mode,0);}
    static void open(Main m,int mode,int retry){
        if(m.form!=null||m.panel!=null||m.held||m.dial.active||m.switching)return;
        int section=mode==0||mode==1?RadioTabs.FAVORITES:
            m.journal.page!=null?RadioTabs.SETTINGS:RadioTabs.HOME;
        RadioPages p=new RadioPages(m,section);m.panel=p;p.editFirst=mode==1;
        // The Direct Tune parser treats bare numbers as public groups.
        // Keep private retries scoped to the exact saved direct contact.
        if(mode==0&&Destination.direct(retry))p.focusSaved(Destination.target(retry));
        if(mode==HEARD){p.tab=1;p.editFirst=true;p.browse();}
        else if(mode==GO)p.quickTune(retry);else if(mode==3)p.help();else if(mode==KODIAK)p.kodiak();else p.favorites(mode==1);p.show();
    }
    int d(int v){return m.dp(v);}
    LinearLayout col(){LinearLayout l=m.box(false);l.setGravity(Gravity.START);return l;}
    void fill(LinearLayout l,View v){l.addView(v,new LinearLayout.LayoutParams(0,-2,1));}
    TextView text(String s,int size,int color,boolean bold){
        TextView t=m.label(s,size,color);t.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        if(bold)t.setTypeface(Typeface.DEFAULT_BOLD);t.setLineSpacing(d(2),1);return t;
    }
    Button button(String s,Runnable fn){
        Button b=m.button(s,m.card,m.mint);b.setTextSize(16);b.setPadding(d(10),0,d(10),0);b.setMinimumHeight(d(48));b.setMinHeight(d(48));b.setOnClickListener(v->fn.run());return b;
    }
    void gap(LinearLayout l){l.addView(new Space(m),d(9),d(10));}
    void primary(String s,Runnable fn){Button b=button(s,fn);b.setTextColor(m.base);b.setBackground(m.shape(m.mint,15));m.add(footer,b,52);}
    void page(int n,String heading){
        if(screen==0&&n!=0&&query!=null)rememberTab();
        refreshHeard.setVisibility(View.GONE);editAction.setVisibility(View.GONE);
        footer.setVisibility(View.VISIBLE);tools.setVisibility(View.GONE);screen=n;title.setText(heading);back.setText(n==0||n==3?"Done":"‹ Back");
        back.setVisibility(n==0?View.GONE:View.VISIBLE);
        title.setPadding(n==0?0:d(14),0,0,0);
        title.setMinHeight(d(48));
        tools.setPadding(0,0,0,n==0?d(6):0);
        body.removeAllViews();footer.removeAllViews();scroll.scrollTo(0,0);gap(body);
    }
    void note(String s){TextView t=text(s,16,m.muted,false);t.setPadding(0,d(6),0,d(12));body.addView(t);}
    void discard(String question,String explanation,Runnable accept){
        Dialog dialog=new Dialog(m,android.R.style.Theme_Material_Dialog_NoActionBar);
        dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        LinearLayout box=col();int pad=d(18);box.setPadding(pad,pad,pad,pad);box.setBackground(m.shape(m.card,20));
        box.addView(text(question,21,m.white,true));gap(box);
        box.addView(text(explanation,16,m.muted,false));gap(box);
        Button keep=button("Keep editing",dialog::dismiss);keep.setBackground(m.shape(m.mint,14));keep.setTextColor(m.base);
        box.addView(keep,-1,-2);gap(box);
        Button drop=button("Discard changes",()->{dialog.dismiss();accept.run();});
        drop.setTextColor(0xffffab98);box.addView(drop,-1,-2);
        ScrollView sc=new ScrollView(m);sc.addView(box);dialog.setContentView(sc);
        dialog.setTitle(question);dialog.show();
        dialog.getWindow().setLayout(Math.min(d(408),m.getResources().getDisplayMetrics().widthPixels-d(32)),-2);
    }
    void leaveTab(Runnable change){
        if(screen==2)rememberEntry();
        if(changed||draft!=null&&screen==2&&draft.changed()){
            discard("Leave without saving?","Your unsaved favorite changes will be lost.",change);
        }else change.run();
    }
    void leave(){
        if(screen==GO){hideKeyboard();dismiss();return;}
        if(screen==4&&chooser!=null){
            if(origin!=null&&!origin.matchesContact(chooser)){staleDirect();return;}
            showIds(chooser);return;
        }
        if(screen==4||screen==IDS){exitReview();return;}
        if(screen==2){
            rememberEntry();
            if(draft.changed()){
                discard("Discard this edit?","Only this form will be cleared. Other list changes will stay.",
                    this::returnToList);
            }else returnToList();
            return;
        }
        if(screen==1&&changed){
            discard("Discard list changes?","Your previously saved favorites will stay in place.",this::dismiss);return;
        }
        if(screen==1&&!editFirst)favorites(false);else dismiss();
    }
    public void onBackPressed(){leave();}
    int tab;
    final String[] queries={"",""};
    final int[] positions=new int[2];
    int listVersion;
    void rememberTab(){
        queries[tab]=search;positions[tab]=scroll.getScrollY();
    }
    void focusSaved(String value){
        tab=0;search=queries[0]=value;positions[0]=0;
    }
    void restoreScroll(int y){
        int version=listVersion;
        scroll.post(()->{if(isShowing()&&screen==0&&listVersion==version)scroll.scrollTo(0,y);});
    }
    EditText query;
    Button clear;
    String search="";
    void editSaved(){
        int target=0;
        if(!search.trim().isEmpty())for(int i=0;i<body.getChildCount();i++){
            Object tag=body.getChildAt(i).getTag();
            if(tag instanceof Integer){target=(Integer)tag;break;}
        }
        hideKeyboard();favorites(true);
        if(target!=0)reveal(target,0);
    }
    void browse(){
        page(0,tab==1?"Recently Heard":"Favorites");
        if(tab==1){back.setVisibility(View.VISIBLE);back.setText("‹ Back");}
        tools.setVisibility(View.VISIBLE);tools.removeAllViews();
        search=queries[tab];
        LinearLayout searchLine=m.box(true);searchLine.setBackground(m.shape(0xff112331,14));tools.addView(searchLine);
        query=new EditText(m);query.setSingleLine();query.setTextSize(16);query.setTextColor(m.white);
        query.setBackgroundColor(0);query.setPadding(d(13),0,d(2),0);query.setMinHeight(d(48));query.setHintTextColor(m.muted);
        query.setContentDescription(tab==1?"Search recently heard stations":"Search favorites");
        query.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        query.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        query.setOnEditorActionListener((v,id,e)->{hideKeyboard();return true;});
        query.setText(search);query.setSelection(search.length());fill(searchLine,query);
        clear=button("×",()->query.setText(""));clear.setTextSize(25);clear.setBackgroundColor(0);
        clear.setContentDescription("Clear search");searchLine.addView(clear,d(48),d(48));
        query.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void onTextChanged(CharSequence s,int a,int b,int c){}
            public void afterTextChanged(Editable s){
                if(screen!=0||s!=query.getText())return;
                queries[tab]=search=s.toString();positions[tab]=0;
                renderList();
            }
        });
        editAction.setVisibility(tab==0?View.VISIBLE:View.GONE);
        refreshHeard.setVisibility(tab==1?View.VISIBLE:View.GONE);
        query.setHint(tab==1?"Call sign, name or ID":"Search favorites");
        renderList();restoreScroll(positions[tab]);
    }
    void hideKeyboard(){
        m.getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(),0);
    }
    void renderList(){
        if(screen!=0)return;
        listVersion++;
        clear.setVisibility(search.isEmpty()?View.GONE:View.VISIBLE);
        body.removeAllViews();footer.removeAllViews();scroll.scrollTo(0,0);
        String q=search.trim();
        if(tab==0){
            List<Directory.Item> all=new ArrayList<>();
            for(int n:order)all.add(new Directory.Item(n,names.get(n)));
            List<Directory.Item> matches=Directory.find(all,q);
            if(matches.isEmpty())note("No saved match. Tap Edit to add a favorite.");
            for(Directory.Item item:matches){
                String target=Destination.target(item.n),detail=item.n<0&&item.name.equals(target)?(Destination.echoLink(item.n)?"EchoLink":Destination.node(item.n)?"AllStarLink Node":Destination.asl(item.n)?"AllStarLink":Destination.iax(item.n)?"IAX Direct":Destination.nxdn(item.n)?"NXDN48":Destination.p25(item.n)?"P25  ·  IMBE":Destination.ysf(item.n)?"System Fusion  ·  DN":Destination.m17(item.n)?"M17  ·  Codec2":Destination.xrf(item.n)?"XRF  ·  Listen only":"D-STAR  ·  Module "+Destination.module(item.n)):Directory.describe(item.n);
                for(Heard.Entry e:m.history.rows)if(target.equals(e.target)){
                    detail+="\n"+m.journal.heardCall(e)+"  ·  "+Contact.utc(e.time,"HH:mm")+" UTC";break;
                }
                int n=item.n;
                result(item.name,detail,n==g.selected?"Selected":"›",n<0,n==g.selected,()->pick(n)).setTag(Integer.valueOf(n));
            }

        }else{
            note("Last 30 station and destination pairs this session · UTC");
            int count=0;
            for(Heard.Entry e:m.history.rows){
                int number=0;
                for(int n:order)if(Destination.target(n).equals(e.target)){number=n;break;}
                final int n=number;
                String label=n==0?e.target:names.get(n);
                String who=m.journal.heardLabel(e);
                if(!Directory.fold(e.call+" "+e.ids+" "+label+" "+e.target+" "+who).contains(Directory.fold(q)))continue;
                count++;
                String sub=(label.equals(e.target)?"":label+"  ·  ")+e.target;
                if(Destination.nxdn(e.target)&&!e.call.equals(who))sub+="  ·  ID "+e.call;
                Button add=null;
                if(!directChoices(e).isEmpty()){
                    add=button("+  Direct contact",()->chooseDirect(e));
                    add.setContentDescription("Add a direct favorite for "+e.call+". "+DmrIdentity.label(e.ids));
                    add.setTextSize(15);add.setBackgroundColor(0);
                }
                result(who,sub+(e.id.isEmpty()||e.id.equals(e.call)?"":"  ·  "+DmrIdentity.label(e.ids)),Contact.utc(e.time,"HH:mm"),CallerName.byCall(e.target),n!=0&&n==g.selected,n==0?null:()->pick(n),add);
            }
            if(count==0)note(m.history.rows.isEmpty()?"No calls heard yet. Connect to a favorite to listen.":"No match in recent activity. Try the station’s numeric ID.");

        }
    }
    LinearLayout result(String main,String description,String end,boolean star,boolean selected,Runnable action){
        return result(main,description,end,star,selected,action,null);
    }
    LinearLayout result(String main,String description,String end,boolean star,boolean selected,Runnable action,Button extra){
        int accent=star?blue:m.mint;
        LinearLayout row=m.box(true);row.setBackground(m.shape(selected?(star?0xff19354c:0xff133c38):m.card,9));
        row.setMinimumHeight(d(48));row.setPadding(d(11),d(4),d(11),d(4));
        fill(row,CompactUi.pair(m,text(main,16,m.white,true),text(description,14,accent,false)));
        TextView tail=text(end.equals("Selected")?"✓":end,end.equals("›")?26:15,selected?accent:m.muted,true);
        tail.setPadding(d(7),0,0,0);row.addView(tail);
        if(action!=null){
            row.setFocusable(true);
            row.setContentDescription(main+". "+description+(end.equals("›")?"":". "+end));
            row.setOnClickListener(v->action.run());
        }
        if(extra==null)body.addView(row);
        else{
            LinearLayout group=col();
            android.graphics.drawable.Drawable surface=row.getBackground();
            row.setBackground(null);group.setBackground(surface);
            group.addView(row,-1,-2);
            View line=new View(m);line.setBackgroundColor(0x30ffffff);group.addView(line,-1,d(1));
            group.addView(extra,-1,-2);body.addView(group,-1,-2);
        }
        body.addView(new Space(m),1,d(2));return row;
    }
    private Library origin;
    private Heard.Entry chooser;
    private int idPosition;
    private void exitReview(){
        hideKeyboard();chooser=null;idPosition=0;
        if(origin!=null)dismiss();else browse();
    }
    private void staleDirect(){
        m.journal.toast("Contact changed. Open it again to check the ID.");exitReview();
    }
    static void fromContact(Library library,Heard.Entry e){
        Main m=library.m;
        if(!library.isShowing()||m.panel!=null||m.held||m.dial.active||m.switching){
            m.journal.toast("Finish the current operation first");return;
        }
        RadioPages p=new RadioPages(m);
        if(p.directChoices(e).isEmpty()){library.render();return;}
        p.origin=library;p.tab=1;p.editFirst=true;
        m.panel=p;p.show();p.chooseDirect(e);
    }
    List<Integer> directChoices(Heard.Entry e){
        return e.unsavedDirects(names,m.station(),m.master==null?0:m.master.id);
    }
    void chooseDirect(Heard.Entry e){
        if(!isShowing()||screen!=0||tab!=1)return;
        List<Integer> ids=directChoices(e);
        if(ids.isEmpty()){renderList();return;}
        if(ids.size()==1&&!e.ids.contains(" ")){reviewDirect(e,ids.get(0));return;}
        showIds(e);
    }
    private void showIds(Heard.Entry e){
        List<Integer> ids=directChoices(e);
        if(ids.isEmpty()){exitReview();return;}
        chooser=e;
        hideKeyboard();page(IDS,"Choose ID");
        scroll.post(()->{if(screen==IDS&&chooser==e)scroll.scrollTo(0,idPosition);});
        note("More than one DMR ID was heard for "+e.call+". Choose the one to save.");
        for(String value:e.ids.split(" ")){
            int target=Destination.PRIVATE+Integer.parseInt(value);
            boolean saved=names.containsKey(target);
            if(!saved&&!ids.contains(target))continue;
            Button option=button("ID "+value+(saved?"  ·  Saved":"  ›"),()->reviewDirect(e,target));
            if(saved){option.setEnabled(false);option.setTextColor(m.muted);}
            body.addView(option,-1,-2);gap(body);
        }
    }
    void reviewDirect(Heard.Entry e,int target){
        if(!isShowing()||tab!=1||!directChoices(e).contains(target))return;
        if(screen==IDS)idPosition=scroll.getScrollY();
        hideKeyboard();page(4,"Add direct contact");
        String number=String.valueOf(Destination.number(target));
        note("BrandMeister   ·   Heard on "+e.target);
        body.addView(text("DMR ID "+number,20,m.white,true));gap(body);
        TextView caption=text("Call sign",16,m.muted,false);body.addView(caption);
        EditText display=m.field(body,"Call sign",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        display.setId(View.generateViewId());caption.setLabelFor(display.getId());
        display.setFilters(new InputFilter[]{new InputFilter.LengthFilter(15)});
        if(Contact.valid(e.call))display.setText(e.call);
        else new DirectLookup(this,number,display);
        note("Check the ID and call sign. Saving adds a favorite and keeps the current destination selected.");
        primary("Save favorite",()->{
            if(!isShowing()||screen!=4||!display.isAttachedToWindow())return;
            String value=display.getText().toString().trim().toUpperCase(Locale.US);
            if(!Contact.valid(value)){invalid(display,"Check the call sign");return;}
            if(value.equalsIgnoreCase(m.station())){invalid(display,"Choose another operator");return;}
            if(!directChoices(e).contains(target)||g.names.containsKey(target)){
                m.journal.toast("Check your saved favorites");exitReview();return;
            }
            if(origin!=null&&!origin.matchesContact(e)){
                staleDirect();return;
            }
            hideKeyboard();names.put(target,value);order.add(target);
            chooser=null;idPosition=0;focusSaved("Direct "+number);save();
        });
    }
    // Consecutive removals are reversible until another list edit or Save.
    private final ArrayDeque<Runnable> undoRemovals=new ArrayDeque<>();
    private void removeFavorite(int n,int y){
        int i=order.indexOf(n);
        if(i<0)return;
        if(order.size()<2){m.journal.toast("Keep at least one favorite");return;}
        if(n==g.selected&&m.master!=null){m.journal.toast("Disconnect before removing the active destination");return;}
        String label=names.remove(n);
        int selected=selection.selected(),anchor=returnTo.selected(),prior=edited;
        boolean dirty=changed;
        undoRemovals.push(()->{
            order.add(i,n);names.put(n,label);
            selection.restore(selected);returnTo.restore(anchor);
            changed=dirty;edited=prior;favorites(true);reveal(n,y);
        });
        order.remove(i);selection.removed(n,order,i);returnTo.removed(n,order,i);
        edited=order.get(Math.min(i,order.size()-1));changed=true;
        hideKeyboard();favorites(true);reveal(edited,y);
        footer.announceForAccessibility(label+" removed. Undo available.");
    }
    void favorites(boolean edit){
        if(!edit){browse();return;}
        page(1,"Edit favorites");body.removeAllViews();
        note(changed?"Unsaved changes · Save when done":"Tap to edit · Swipe left to remove");
        for(int i=0;i<order.size();i++){
            int n=order.get(i);boolean selected=n==selection.selected();
            LinearLayout row=m.box(true);row.setBackground(m.shape(selected?0xff143b39:m.card,9));row.setPadding(d(11),0,d(4),0);
            LinearLayout label=col();label.setPadding(0,d(2),0,d(2));
            label.addView(text(names.get(n),16,m.white,true));
            String sub=n<0?(Destination.echoLink(n)?"EchoLink":Destination.node(n)?"AllStarLink Node":Destination.asl(n)?"AllStarLink":Destination.iax(n)?"IAX Direct":Destination.nxdn(n)?"NXDN48":Destination.p25(n)?"P25  ·  IMBE":Destination.ysf(n)?"System Fusion  ·  DN":Destination.m17(n)?"M17  ·  Codec2":Destination.xrf(n)?"XRF  ·  Listen only":"D-STAR  ·  Module "+Destination.module(n)):Destination.direct(n)?"Direct  ·  "+Destination.number(n):Directory.describe(n);
            label.addView(text(sub,14,n<0?blue:m.mint,false));fill(row,label);
            label.setFocusable(true);label.setMinimumHeight(d(48));
            label.setContentDescription("Edit "+names.get(n)+". "+sub+(selected?". Selected":"")+". Position "+(i+1)+" of "+order.size());
            label.setOnClickListener(v->entry(n));
            {
                for(int delta:new int[]{-1,1}){
                    Button b=button(delta<0?"↑":"↓",()->move(n,delta));b.setPadding(0,0,0,0);m.fit(b,18,23);
                    b.setContentDescription((delta<0?"Move up ":"Move down ")+names.get(n));
                    b.setEnabled(i+delta>=0&&i+delta<order.size());b.setAlpha(b.isEnabled()?1:.28f);
                    b.setBackgroundColor(0);row.addView(b,d(48),d(48));
                }
            }
            String lock=order.size()==1?"Keep one":n==g.selected&&m.master!=null?"Connected":null;
            FavoriteSwipe swipe=new FavoriteSwipe(m,row,lock==null?()->removeFavorite(n,scroll.getScrollY()):null,
                lock==null?"Remove":lock);
            swipe.setTag(Integer.valueOf(n));body.addView(swipe,-1,-2);body.addView(new Space(m),1,d(2));
        }
        LinearLayout actions=m.box(true);
        Button add=button(undoRemovals.isEmpty()?"＋  Add favorite":"＋ Add",()->entry(0));
        add.setContentDescription("Add favorite");add.setMaxLines(1);m.fit(add,11,16);
        add.setPadding(d(3),0,d(3),0);
        actions.addView(add,new LinearLayout.LayoutParams(0,-1,1));
        if(!undoRemovals.isEmpty()){
            Button undo=button("Undo",()->{if(!undoRemovals.isEmpty())undoRemovals.pop().run();});
            undo.setContentDescription("Undo last favorite removal");undo.setMaxLines(1);m.fit(undo,11,16);
            LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(d(100),-1);size.leftMargin=d(8);
            actions.addView(undo,size);
        }
        m.add(footer,actions,48);
        Button save=button("Save",this::save);save.setContentDescription("Save favorites");
        save.setTextColor(m.base);save.setBackground(m.shape(m.mint,10));save.setMaxLines(1);m.fit(save,11,16);
        LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(d(80),-1);size.leftMargin=d(6);
        actions.addView(save,size);
    }
    private ReflectorPicker directory;
    private void reflectors(EditText field){
        if(m.m17Hosts==null){m.journal.toast("M17 directory unavailable");return;}
        hideKeyboard();
        directory=new ReflectorPicker(this,field,QuickTune.Mode.M17);
        directory.show();
    }
    private QuickTune.Mode modeChoice;
    private boolean followCurrent;
    private void chooseMode(EditText entry,Runnable update){
        hideKeyboard();
        Dialog menu=new Dialog(m,android.R.style.Theme_Material_Dialog_NoActionBar);
        menu.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        menu.setTitle("Choose mode");
        LinearLayout box=col();box.setPadding(d(15),d(16),d(15),d(12));
        TextView heading=text("Choose mode",21,m.white,true);heading.setAccessibilityHeading(true);
        box.addView(heading);gap(box);
        ArrayList<QuickTune.Mode> modes=new ArrayList<>();modes.add(null);
        Collections.addAll(modes,QuickTune.Mode.values());
        for(QuickTune.Mode option:modes){
            boolean selected=option==modeChoice;
            String label=option==null?"Automatic":option.label;
            Button item=button((selected?"✓  ":"")+label,()->{
                followCurrent=false;modeChoice=option;update.run();menu.dismiss();
            });
            item.setSelected(selected);item.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            if(selected)item.setBackground(m.shape(0xff17493e,14));else item.setTextColor(m.white);
            box.addView(item,-1,-2);gap(box);
        }
        box.addView(button("Cancel",menu::dismiss),-1,-2);
        ScrollView options=new ScrollView(m);options.setBackground(m.shape(m.card,22));
        options.setClipToOutline(true);options.addView(box);menu.setContentView(options);
        menu.show();menu.getWindow().setLayout(Math.min(d(408),m.getResources().getDisplayMetrics().widthPixels-d(24)),-2);
    }
    void choseReflector(QuickTune.Mode mode){if(screen==GO){followCurrent=false;modeChoice=mode;}}
    void brandmeister(EditText field){
        hideKeyboard();directory=new ReflectorPicker(this,field,QuickTune.Mode.BRANDMEISTER);directory.show();
    }
    void nxdn(EditText field){
        hideKeyboard();directory=new ReflectorPicker(this,field,QuickTune.Mode.NXDN);directory.show();
    }
    void p25(EditText field){
        hideKeyboard();directory=new ReflectorPicker(this,field,QuickTune.Mode.P25);directory.show();
    }
    void fusion(EditText field){
        hideKeyboard();directory=new ReflectorPicker(this,field,QuickTune.Mode.YSF);directory.show();
    }
    void quickTune(int retry){
        page(GO,"Direct Tune");
        final int current=m.displayDestination();
        followCurrent=retry==0;
        back.setText("Cancel");
        tools.removeAllViews();tools.setVisibility(View.VISIBLE);
        EditText entry=m.field(tools,"31801 or REF030 C",InputType.TYPE_CLASS_TEXT|
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        entry.setContentDescription("Talkgroup, node number or reflector and module");
        entry.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_GO|
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        Button mode=button("",()->{});mode.setMaxLines(1);m.fit(mode,11,16);
        tools.addView(mode,-1,d(48));
        TextView preview=text("",16,m.white,true);
        preview.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(preview,-1,-2);
        Button m17=button("Browse M17 reflectors",()->reflectors(entry));
        Button ysf=button("Browse YSF reflectors",()->fusion(entry));
        Button p25List=button("Browse P25 talkgroups",()->p25(entry));
        Button nxList=button("Browse NXDN talkgroups",()->nxdn(entry));
        Button bmList=button("Browse BrandMeister talkgroups",()->brandmeister(entry));
        for(Button browseButton:new Button[]{bmList,m17,ysf,p25List,nxList}){
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
            lp.topMargin=d(8);body.addView(browseButton,lp);
        }
        TextView tip=text("",16,m.muted,false);tip.setPadding(0,d(10),0,d(6));body.addView(tip);
        if(!m.online)note("Tap Connect on the radio screen after selecting.");
        Runnable update=()->{
            String raw=entry.getText().toString();
            if(followCurrent)modeChoice=QuickTune.currentMode(current,raw);
            QuickTune.Mode resolved=modeChoice==null?QuickTune.suggest(raw):modeChoice;
            if(raw.isEmpty())entry.setHint(modeChoice==null?"31801 or REF030 C":
                resolved==QuickTune.Mode.DSTAR?"REF030 C or 30C":
                resolved==QuickTune.Mode.M17?"M17-M17 C":
                resolved==QuickTune.Mode.YSF?"Reflector number":
                resolved==QuickTune.Mode.ASL||resolved==QuickTune.Mode.NODE||
                resolved==QuickTune.Mode.ECHOLINK||resolved==QuickTune.Mode.IAX?"Node number":"Talkgroup number");
            int n=QuickTune.parse(raw,modeChoice);
            boolean browse=(followCurrent||modeChoice==null)&&raw.trim().isEmpty();
            bmList.setVisibility(resolved==QuickTune.Mode.BRANDMEISTER?View.VISIBLE:View.GONE);
            m17.setVisibility(browse||resolved==QuickTune.Mode.M17?View.VISIBLE:View.GONE);
            ysf.setVisibility(browse||resolved==QuickTune.Mode.YSF?View.VISIBLE:View.GONE);
            nxList.setVisibility(browse||resolved==QuickTune.Mode.NXDN?View.VISIBLE:View.GONE);
            p25List.setVisibility(browse||resolved==QuickTune.Mode.P25?View.VISIBLE:View.GONE);
            tip.setText(browse?"Tap the mode to change networks without retyping the destination.":
                resolved==QuickTune.Mode.ECHOLINK?(EchoSetup.record(m).isEmpty()?"Set up your station in Settings → EchoLink.":"Uses your saved EchoLink login."):
                resolved==QuickTune.Mode.NXDN&&m.nxdnId()==0?"Listen only. Add your NXDN ID in Settings to transmit.":
                resolved==QuickTune.Mode.YSF?"System Fusion supports DN voice.":"");
            tip.setVisibility(tip.length()==0?View.GONE:View.VISIBLE);
            String label=Destination.xrf(n)?"D-STAR · XRF listen only":resolved.label;
            mode.setText(label+"  ▾");
            mode.setContentDescription((modeChoice==null?"Suggested mode, ":"Selected mode, ")+label+". Change mode");
            String issue=m.checkModule(n);
            preview.setText(!issue.isEmpty()?issue:Destination.m17(n)?m.m17Entry(n).name+(m.listenOnly()||m.journal.companion()?" · Listen only":" · Codec2"):n==0?resolved.hint:Destination.homebrew(n)?"Selects a local filter and slot 2 group.":
                modeChoice==null?"Suggested mode · "+Destination.target(n):QuickTune.preview(n));
            scroll.scrollTo(0,0);
            preview.setTextColor(n==0?m.muted:m.white);
            if(footer.getChildCount()>0)((Button)footer.getChildAt(0)).setText((m.online?"Switch":"Select")+
                (n==0?"":" · "+Destination.target(n)));
        };
        mode.setOnClickListener(v->chooseMode(entry,update));
        Runnable submit=()->{
            if(!isShowing()||screen!=GO)return;
            String raw=entry.getText().toString();
            int n=QuickTune.parse(raw,modeChoice);
            if(n==0){
                hideKeyboard();
                preview.setTextColor(0xffffab98);
                preview.setText("Check destination. "+(modeChoice==null?QuickTune.suggest(raw):modeChoice).hint);
                scroll.scrollTo(0,0);preview.announceForAccessibility(preview.getText());return;
            }
            String problem=m.checkModule(n);
            if(!problem.isEmpty()){entry.setError(problem);return;}
            hideKeyboard();pick(n);
        };
        primary(m.online?"Switch":"Select",submit);
        m.fit((Button)footer.getChildAt(0),11,16);
        entry.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void onTextChanged(CharSequence s,int a,int b,int c){}
            public void afterTextChanged(Editable s){update.run();}
        });
        if(retry!=0){
            modeChoice=QuickTune.retryMode(retry);
            entry.setText(QuickTune.retryText(retry));entry.selectAll();
        }
        update.run();
        entry.setOnEditorActionListener((v,id,event)->{
            if(event==null||event.getAction()==KeyEvent.ACTION_DOWN&&event.getRepeatCount()==0)submit.run();
            return true;
        });

        entry.requestFocus();
    }
    void pick(int n){
        if(m.held||m.dial.active||m.switching||m.echo.session()){
            m.journal.toast("Finish the current operation before switching");return;
        }
        if(n!=g.selected&&m.master!=null&&!m.online){
            m.journal.toast("Still connecting. Wait for the connection or disconnect first.");return;
        }
        dismiss();
        if(n==g.selected)return;
        if(m.master==null){g.select(n);m.notice();m.message(m.ready?"Selected • "+g.title(n):m.status.getText().toString());}
        else if(m.online)m.dial.start(n,true);
    }
    void move(int n,int delta){
        if(!FavoriteOrder.move(order,n,delta))return;
        undoRemovals.clear();
        int y=scroll.getScrollY();edited=n;changed=true;favorites(true);reveal(n,y);
    }
    void reveal(int n,int oldY){
        int position=order.indexOf(n);
        scroll.post(()->{
            if(screen!=1||position<0||position>=order.size()||order.get(position)!=n)return;
            View row=body.findViewWithTag(Integer.valueOf(n));if(row==null)return;
            int target=Math.max(row.getBottom()-scroll.getHeight()+d(6),Math.min(oldY,row.getTop()));
            scroll.scrollTo(0,Math.min(target,row.getTop()));
            row.announceForAccessibility(names.get(n)+", position "+(position+1)+" of "+order.size());
        });
    }
    void save(){
        if(order.isEmpty()){m.journal.toast("Keep at least one favorite");return;}
        if(m.master!=null&&g.numbers.contains(g.selected)&&!order.contains(g.selected)){m.journal.toast("Disconnect before removing the active destination");return;}
        JSONArray a=new JSONArray();for(int n:order)a.put(new JSONArray().put(n).put(names.get(n)));
        int active=selection.afterEdit(order,g.selected,m.master!=null,g.numbers.contains(g.selected));
        int stored=order.contains(active)?active:returnTo.selected();
        if(!order.contains(stored))stored=order.get(0);
        g.prefs.edit().putBoolean("dual",true).putString("list",a.toString()).putInt("selected",stored).apply();
        g.numbers.clear();g.numbers.addAll(order);g.names.clear();g.names.putAll(names);
        g.selected=active;g.anchor=stored;
        g.synthesize();
        m.journal.rebuild();
        for(Heard.Entry row:new ArrayList<>(m.history.rows)){
            if(!LoginInput.id(row.call)||!row.call.equals(row.id))continue;
            String match=m.journal.display(row.id,"",m.groups.names);
            if(Contact.valid(match))m.journal.identify(row.id,match);
        }
        m.notice();m.update();changed=false;undoRemovals.clear();
        if(origin!=null&&origin.isShowing()){
            origin.render();m.journal.toast("Direct favorite saved");
        }
        if(editFirst){dismiss();return;}
        int focus=edited;edited=0;
        if(focus!=0&&names.containsKey(focus))
            focusSaved(Directory.afterEdit(focus,names.get(focus),queries[0]));
        favorites(false);
        if(focus!=0){
            int version=listVersion;
            scroll.post(()->{
                if(screen!=0||listVersion!=version||!isShowing())return;
                View row=body.findViewWithTag(Integer.valueOf(focus));
                if(row==null)return;
                scroll.scrollTo(0,row.getTop());
                row.announceForAccessibility("Saved "+names.get(focus)+", "+Destination.target(focus));
            });
        }
    }
    void returnToList(){
        hideKeyboard();favorites(true);
        if(original!=0)reveal(original,editorY);
        else scroll.post(()->{if(screen==1)scroll.scrollTo(0,editorY);});
    }
    void entry(int n){
        editorY=scroll.getScrollY();original=n;draft=new FavoriteDraft(n,names.get(n));kind=draft.initial;fields();
    }
    void rememberEntry(){
        draft.remember(kind,code==null?draft.code:code.getText().toString(),(kind==2||kind==4||kind>=8)?"":name.getText().toString());
    }
    Spinner typePicker(){
        Spinner picker=new Spinner(m,Spinner.MODE_DROPDOWN);
        picker.setBackground(m.shape(m.card,14));
        picker.setPadding(0,0,0,0);
        picker.setPopupBackgroundDrawable(m.shape(0xff203747,14));
        picker.setDropDownWidth(ViewGroup.LayoutParams.MATCH_PARENT);
        picker.setContentDescription("Destination type, "+TYPES[kind]);
        picker.setAdapter(new BaseAdapter(){
            public int getCount(){return TYPES.length;}
            public String getItem(int i){return TYPES[i];}
            public long getItemId(int i){return i;}
            public View getView(int i,View reuse,ViewGroup parent){return row(i,false);}
            public View getDropDownView(int i,View reuse,ViewGroup parent){return row(i,true);}
            private View row(int i,boolean open){
                boolean selected=i==kind;
                int color=!open||selected?m.mint:m.white;
                LinearLayout line=m.box(true);
                line.setGravity(Gravity.CENTER_VERTICAL);
                line.setMinimumHeight(d(48));
                line.setPadding(d(14),d(6),d(14),d(6));
                line.setContentDescription(TYPES[i]+(open&&selected?", selected":""));
                TextView label=text(TYPES[i],17,color,selected);
                line.addView(label,new LinearLayout.LayoutParams(0,-2,1));
                if(!open||selected)line.addView(text(open?"✓":"▾",20,m.mint,true));
                return line;
            }
        });
        picker.setSelection(kind,false);
        picker.setOnTouchListener((v,event)->{
            if(event.getActionMasked()==MotionEvent.ACTION_DOWN)hideKeyboard();
            return false;
        });
        picker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            public void onNothingSelected(AdapterView<?> parent){}
            public void onItemSelected(AdapterView<?> parent,View view,int i,long id){
                if(i==kind||!picker.isAttachedToWindow()||screen!=2)return;
                rememberEntry();hideKeyboard();kind=i;fields();
            }
        });
        return picker;
    }
    void fields(){
        boolean active=original!=0&&original==g.selected&&m.master!=null;
        page(2,active?"Active favorite":original==0?"Add favorite":"Edit favorite");
        if(active){
            TextView target=text(Directory.describe(original),19,m.mint,true);
            target.setAccessibilityHeading(true);body.addView(target,-1,-2);
            if(kind==2||kind==4||kind>=8){
                note("Disconnect before changing this destination or removing it from Favorites.");
                primary("Back to list",this::returnToList);
                code=null;return;
            }
            note("You can rename this favorite while connected. Disconnect to change its ID or remove it.");
            code=null;
        }else{
            body.addView(text("Destination type",16,m.white,true));
            body.addView(typePicker(),-1,-2);
            if(kind==4)note("Include the module, for example M17-M17 C.");
            if(kind==2)note("REF supports voice. XRF is listen only and uses the Pi-Star directory.");
            gap(body);
            TextView destination=text(kind==14?"NXDN talkgroup":kind==13?"EchoLink node":kind==12?"Destination node":kind==11?"AllStarLink node":kind==10?"IAX Direct node":kind==9?"P25 talkgroup":kind==8?"YSF reflector number":(kind==2||kind==4||kind>=8)?"Reflector and module":kind==1?"Seven-digit DMR ID":"Talkgroup number",16,m.white,true);
            body.addView(destination);
            code=m.field(body,kind==14?"NXDN 65000":kind==13?"EL 123456":kind==12?"NODE 12345":kind==11?"ASL 12345":kind==10?"IAX 12345":kind==9?"P25 12345":kind==8?"YSF 12345":kind==4?"M17-M17 C":kind==2?"REF030 C":kind==1?"1234567":kind==3?"31665":"3100",(kind==2||kind==4||kind>=8)?4097:2);
            code.setId(View.generateViewId());destination.setLabelFor(code.getId());
            if(kind==0)body.addView(button("Browse BrandMeister talkgroups",()->brandmeister(code)),-1,-2);
            if(kind==14)body.addView(button("Browse NXDN talkgroups",()->nxdn(code)),-1,-2);
            if(kind==9)body.addView(button("Browse P25 talkgroups",()->p25(code)),-1,-2);
            if(kind==8)body.addView(button("Browse YSF reflectors",()->fusion(code)),-1,-2);
            if(kind==4)body.addView(button("Browse M17 reflectors",()->reflectors(code)),-1,-2);
            code.setText(draft.codes[kind]);code.setSelection(code.length());
        }
        if(kind!=2&&kind!=4&&kind<8){
            gap(body);TextView label=text(kind==1?"Call sign":"Display name",16,m.white,true);
            body.addView(label);name=m.field(body,kind==1?"Call sign":kind==3||kind>=5&&kind<8?"Group name":"USA",kind==1?4097:1);
            name.setId(View.generateViewId());label.setLabelFor(name.getId());
            if(code!=null)code.setNextFocusForwardId(name.getId());
        }
        if(kind!=2&&kind!=4&&kind<8){name.setText(draft.labels[kind]);name.setSelection(name.length());}
        if(kind==1){
            if(active)new DirectLookup(this,draft.code,name);
            else new DirectLookup(this);
        }
        if(original!=0&&!active){
            gap(body);Button remove=button("Remove favorite",()->removeFavorite(original,editorY));remove.setTextColor(0xffffab98);m.add(body,remove,48);
        }
        primary(original==0?"Add to list":"Update favorite",this::apply);
    }
    void invalid(EditText field,String message){
        field.requestFocus();
        field.setError(message);
        field.post(()->{
            if((screen!=2&&screen!=4)||!field.isAttachedToWindow())return;
            scroll.scrollTo(0,Math.max(0,field.getTop()-d(58)));
            field.announceForAccessibility(message);
        });
    }
    void apply(){
        try{
            String s=code==null?draft.code:code.getText().toString().trim();
            int n=kind==14?Destination.nxdnCode(s):kind==13?Destination.echoCode(s):kind==12?Destination.nodeCode(s):kind==11?Destination.aslCode(s):kind==10?Destination.iaxCode(s):kind==9?Destination.p25Code(s):kind==8?Destination.ysfCode(s):kind==4?Destination.m17Code(s):kind==2?Destination.reflector(s):Integer.parseInt(s);
            if(kind==4&&code!=null&&!m.checkModule(n).isEmpty()){invalid(code,m.checkModule(n));return;}
            if(kind!=2&&kind!=4&&kind<8&&(n<1||n>=Destination.PRIVATE))throw new IllegalArgumentException();
            if(kind==3||kind>=5&&kind<8)n=Destination.Network.forKind(kind).group(n);
            if(kind==1){if(!s.matches("[1-9][0-9]{6}"))throw new IllegalArgumentException();n+=Destination.PRIVATE;}
            if(n!=original&&order.contains(n)){invalid(code,"Already in favorites");return;}
            if(original!=0&&original==g.selected&&n!=original&&m.master!=null){invalid(code,"Disconnect to change this destination");return;}
            String label=(kind==2||kind==4||kind>=8)?Destination.target(n):name.getText().toString().trim();
            if(kind==1)label=label.toUpperCase(Locale.US);
            if(label.isEmpty()||label.length()>26||kind==1&&!Contact.valid(label)){invalid(name,kind==1?"Check the call sign":"Use 1 to 26 characters");return;}
            if(n==original&&label.equals(names.get(n))){returnToList();return;}
            undoRemovals.clear();
            if(original==0)order.add(n);else{order.set(order.indexOf(original),n);names.remove(original);}
            selection.replace(original,n);returnTo.replace(original,n);names.put(n,label);edited=n;changed=true;hideKeyboard();favorites(true);reveal(n,0);
        }catch(IllegalArgumentException e){invalid(code,kind==14?"Use an NXDN talkgroup from 1 to 65535":kind==13?"Enter an EchoLink node number":kind>=11?"Enter a 4 to 7 digit AllStarLink node":kind==10?"Enter a node number from 1 to 9999999":kind==9?"Use a P25 talkgroup from 1 to 65535":kind==8?"Use a YSF number with up to five digits":kind==4?"Enter a reflector and module, such as M17-M17 C":kind==2?"Enter a reflector and module, such as REF001 C":kind==1?"Enter a seven-digit DMR ID":"Check talkgroup number");}
    }
    void helpShortcut(LinearLayout details,String target){
        int next=Arrays.asList(SettingsPage.TITLES).indexOf(target);
        if(next<0||m.journal.companion()&&(next==SettingsPage.AUDIO||next==SettingsPage.KEYS))return;
        Button link=button("Open "+target+"  ›",()->{
            hideKeyboard();dismiss();
            SettingsPage active=m.journal.page;
            if(active!=null)active.open(next);else m.journal.openPage(next);
        });
        link.setBackground(m.shape(m.mint,13));link.setTextColor(m.base);
        link.setPadding(d(10),d(8),d(10),d(8));details.addView(link,-1,-2);
    }
    void kodiak(){
        page(KODIAK,"Kodiak setup");
        back.setText("Done");title.setMaxLines(2);m.fit(title,13,22);
        root.setAccessibilityPaneTitle("Motorola Kodiak setup");
        note("Conduit needs OCW_RSM_KODIAK. If the handset is already in Kodiak mode, skip to pairing.");
        Button skip=button("Skip to pairing",()->{});
        body.addView(skip,-1,-2);gap(body);
        addGuide("1   Set the handset mode",Guide.PROGRAM);
        TextView pairing=addGuide("2   Pair with Android",Guide.PAIR);
        skip.setOnClickListener(v->{
            scroll.scrollTo(0,pairing.getTop());
            pairing.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,null);
        });
        Button settings=button("Open Bluetooth settings",()->{
            dismiss();
            if(m.journal.page!=null)m.journal.page.dismiss();
            m.bluetoothSettings();
        });
        settings.setTextColor(m.base);settings.setBackground(m.shape(m.mint,15));
        settings.setPadding(d(12),d(10),d(12),d(10));body.addView(settings,-1,-2);gap(body);
    }
    TextView addGuide(String title,String copy){
        TextView heading=text(title,19,m.mint,true);
        heading.setAccessibilityHeading(true);heading.setPadding(0,d(10),0,d(10));
        body.addView(heading,-1,-2);
        for(String part:copy.split("\n\n")){
            TextView step=text(part,17,m.white,false);step.setBackground(m.shape(m.card,16));
            step.setPadding(d(14),d(14),d(14),d(14));body.addView(step,-1,-2);gap(body);
        }
        return heading;
    }
    void help(){
        page(3,"Help");
        root.setAccessibilityPaneTitle("Help");
        LinearLayout header=(LinearLayout)title.getParent();
        title.setVisibility(View.GONE);
        LinearLayout line=m.box(true);line.setBackground(m.shape(m.card,15));
        header.addView(new Space(m),d(7),0);fill(header,line);
        EditText search=m.field(line,"Search help",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        search.setPadding(d(13),d(8),d(4),d(8));search.setBackgroundColor(0);
        search.setTextColor(m.white);search.setHintTextColor(m.muted);
        search.setContentDescription("Search help");search.setTextSize(15);
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        search.setOnEditorActionListener((v,id,e)->{hideKeyboard();return true;});
        Button reset=button("×",()->{
            search.setText("");search.requestFocus();
            m.getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(search,0);
        });
        reset.setContentDescription("Clear help search");reset.setTextSize(24);
        line.setGravity(Gravity.CENTER_VERTICAL);line.addView(reset,d(48),d(48));
        TextView count=text("",15,m.muted,false);body.addView(count);
        count.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        gap(body);LinearLayout results=col();body.addView(results);
        HelpIndex index=new HelpIndex(Guide.articles);
        search.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence t,int a,int b,int c){}
            public void onTextChanged(CharSequence t,int a,int b,int c){}
            public void afterTextChanged(Editable t){
                results.removeAllViews();scroll.scrollTo(0,0);
                reset.setVisibility(t.length()==0?View.GONE:View.VISIBLE);
                List<String[]> matches=index.find(t.toString());
                count.setText(matches.isEmpty()?"No matches. Try pairing, DMR or QRZ.":matches.size()+(matches.size()==1?" topic":" topics"));
                for(String[] pair:matches){
                    LinearLayout card=col();card.setBackground(m.shape(m.card,16));
                    TextView answer=text(pair[1],17,m.white,false);
                    LinearLayout details=col();details.setVisibility(View.GONE);details.setPadding(d(14),0,d(14),d(14));
                    answer.setPadding(0,0,0,d(12));details.addView(answer,-1,-2);
                    if(pair.length>3)helpShortcut(details,pair[3]);
                    if(Guide.NOTICES.equals(pair[0])){
                        noticeText(details,"P25 IMBE","notices/gpl.txt");
                        noticeText(details,"Codec2","Codec2-notices.txt");
                        noticeText(details,"Additional credits and data","Additional-notices.txt");
                        noticeText(details,"GSM","notices/gsm.txt");
                        noticeText(details,"Whisper.cpp","notices/whisper.txt");
                        noticeText(details,"ZXing","notices/zxing.txt");
                    }
                    if(RadioNotice.TITLE.equals(pair[0]))RadioNoticePage.references(m,details);
                    Button heading=button("+  "+pair[0],()->{
                        hideKeyboard();
                        boolean open=details.getVisibility()!=View.VISIBLE;
                        details.setVisibility(open?View.VISIBLE:View.GONE);
                        Button h=(Button)card.getChildAt(0);
                        h.setText((open?"−  ":"+  ")+pair[0]);
                        h.setContentDescription(pair[0]+(open?", expanded":", collapsed"));
                        if(open)card.post(()->{
                            if(card.isAttachedToWindow()&&details.getVisibility()==View.VISIBLE)
                                scroll.smoothScrollTo(0,results.getTop()+card.getTop());
                        });
                    });
                    heading.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);heading.setTextSize(17);
                    heading.setPadding(d(14),d(10),d(14),d(10));heading.setContentDescription(pair[0]+", collapsed");
                    heading.setAccessibilityHeading(true);
                    card.addView(heading,-1,-2);card.addView(details,-1,-2);
                    results.addView(card);gap(results);
                }
            }
        });search.setText("");
    }
    private void noticeText(LinearLayout details,String label,String asset){
        TextView content=text("",16,m.white,false);
        content.setVisibility(View.GONE);
        Button toggle=button("+  "+label,()->{});
        toggle.setOnClickListener(view->{
            boolean show=content.getVisibility()!=View.VISIBLE;
            if(show&&content.length()==0){
                try(java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(
                        m.getAssets().open(asset),java.nio.charset.StandardCharsets.UTF_8))){
                    StringBuilder lines=new StringBuilder();
                    if(asset.equals("notices/gpl.txt"))
                        lines.append("Pavel Yazev’s IMBE vocoder • GPL version 3 or later\n\n");
                    String line;
                    while((line=reader.readLine())!=null)lines.append(line).append('\n');
                    content.setText(lines);
                }catch(java.io.IOException e){content.setText("Could not open this notice.");}
            }
            content.setVisibility(show?View.VISIBLE:View.GONE);
            Button link=(Button)view;
            link.setText((show?"−  ":"+  ")+label);
            link.setContentDescription(label+(show?", expanded":", collapsed"));
        });
        toggle.setContentDescription(label+", collapsed");
        details.addView(toggle,-1,-2);
        details.addView(content,-1,-2);
    }
}
