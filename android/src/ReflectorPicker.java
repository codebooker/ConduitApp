package local.relay.voice;

import android.app.Dialog;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.*;

/** Browse reflectors without joining a network or changing the selected favorite. */
final class ReflectorPicker extends Dialog {
    final RadioPages parent;
    final Main m;
    final EditText search,output;
    final TextView heading,detail;
    final ListView list;
    final Button back;
    static final class Row {
        final String ref,name,modules,country,key;
        Row(String ref,String name,String modules,String country){
            this.ref=ref;this.name=name;this.modules=modules;this.country=country;
            key=Directory.fold(ref+" "+name+" "+country);
        }
    }
    final boolean onlineDirectory,p25,nxdn,bm;
    final QuickTune.Mode mode;
    final List<Row> rows=new ArrayList<>();
    String status="";
    Row selected;
    final ArrayList<Row> matches=new ArrayList<>();
    ReflectorPicker(RadioPages page,EditText field,QuickTune.Mode mode){
        super(page.m,android.R.style.Theme_Material_NoActionBar);
        this.mode=mode;bm=mode==QuickTune.Mode.BRANDMEISTER;nxdn=mode==QuickTune.Mode.NXDN;p25=mode==QuickTune.Mode.P25;onlineDirectory=mode!=QuickTune.Mode.M17;parent=page;m=page.m;output=field;
        LinearLayout box=new LinearLayout(m){
            @Override protected void onMeasure(int width,int height){
                int room=MeasureSpec.getSize(height)-getPaddingTop()-getPaddingBottom();
                boolean compact=selected==null&&room<parent.d(315);
                if(getChildCount()>0)getChildAt(0).setVisibility(compact?GONE:VISIBLE);
                if(detail!=null)detail.setVisibility(compact&&!matches.isEmpty()?GONE:VISIBLE);
                super.onMeasure(width,height);
            }
        };
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.START);
        box.setBackgroundColor(m.base);
        LinearLayout bar=m.box(true);back=page.button("Cancel",this::onBackPressed);
        bar.addView(back,-2,page.d(48));heading=page.text("M17 reflectors",20,m.white,true);
        heading.setMaxLines(1);m.fit(heading,12,20);heading.setAccessibilityHeading(true);heading.setPadding(page.d(10),0,0,0);
        page.fill(bar,heading);
        if(bm){
            Button reload=page.button("↻",()->groups(true));reload.setContentDescription("Refresh directory");
            reload.setTextSize(23);reload.setPadding(0,0,0,0);bar.addView(reload,page.d(48),page.d(48));
        }
        box.addView(bar,-1,-2);
        search=m.field(box,bm?"Name or talkgroup number":"Search reflectors",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setSingleLine(true);
        search.setContentDescription(bm?"Search BrandMeister talkgroups":nxdn?"Search by NXDN number or host":p25?"Search by P25 number or host":onlineDirectory?"Search by name or YSF number":"Search by name, reflector ID or country code");
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE|
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        detail=page.text("",15,m.muted,false);
        detail.setPadding(0,page.d(10),0,page.d(10));box.addView(detail,-1,-2);
        list=new ListView(m);list.setDivider(new android.graphics.drawable.ColorDrawable(m.base));list.setDividerHeight(page.d(6));list.setCacheColorHint(0);
        box.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        box.setPadding(page.d(16),page.d(10),page.d(16),page.d(10));
        ScreenInsets.apply(box);setContentView(box);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        search.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void onTextChanged(CharSequence s,int a,int b,int c){}
            public void afterTextChanged(Editable s){refresh();}
        });
        list.setOnItemClickListener((p,v,i,id)->{
            if(selected==null){
                if(i>=matches.size())return;
                if(onlineDirectory){
                    if(!parent.isShowing())return;
                    String target=matches.get(i).ref;
                    if(bm){
                        target=target.substring(3);
                        if(parent.screen==2&&parent.kind==0&&parent.name.getText().toString().trim().isEmpty()){
                            String label=matches.get(i).name;
                            parent.name.setText(label.substring(0,label.offsetByCodePoints(0,Math.min(26,label.codePointCount(0,label.length())))));
                        }
                    }
                    parent.choseReflector(mode);output.setText(target);output.setSelection(target.length());dismiss();return;
                }
                selected=matches.get(i);
                m.getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(),0);
                refresh();
            }else if(parent.isShowing()&&i<selected.modules.length()){
                String target=selected.ref+" "+selected.modules.charAt(i);
                parent.choseReflector(QuickTune.Mode.M17);output.setText(target);output.setSelection(target.length());dismiss();
            }
        });
        if(onlineDirectory)status=bm?"Loading BrandMeister…":"Loading Pi-Star directory…";
        else for(M17Hosts.Entry e:m.m17Hosts.entries.values())rows.add(new Row(e.ref,e.name,e.modules,e.country));
        refresh();
    }
    private volatile int generation;
    private boolean fetching;
    private String source="";
    private List<Directory.Item> groups=Collections.emptyList();
    private final Map<Integer,Row> byNumber=new HashMap<>();
    private void groups(boolean force){
        if(fetching)return;
        int token=++generation;fetching=true;status="Loading BrandMeister…";refresh();
        Talkgroups.io.execute(()->{
            Talkgroups.Data data=Talkgroups.load(m.getApplicationContext(),force);
            List<Row> result=new ArrayList<>();
            for(Directory.Item item:data.items)result.add(new Row("TG "+item.n,item.name,"",""));
            m.runOnUiThread(()->{
                if(generation!=token||!isShowing()||!parent.isShowing()||m.isDestroyed())return;
                fetching=false;rows.clear();rows.addAll(result);
                groups=data.items;byNumber.clear();
                for(int i=0;i<groups.size();i++)byNumber.put(groups.get(i).n,result.get(i));
                source=(data.stale?"Saved copy · ":"")+Contact.utc(data.date,"MMM d, yyyy HH:mm")+" UTC";
                status=rows.isEmpty()?"Directory unavailable. Tap ↻ to retry.":"";
                refresh();
            });
        });
    }
    @Override protected void onStop(){generation++;fetching=false;super.onStop();}
    @Override protected void onStart(){
        super.onStart();
        if(!onlineDirectory||!rows.isEmpty())return;
        if(bm){groups(false);return;}
        int token=++generation;
        new Thread(()->{
            List<Row> result=new ArrayList<>();
            try{
                for(YsfHosts.Entry e:(nxdn?YsfHosts.nxdn(()->generation==token):YsfHosts.directory(p25,()->generation==token)).values()){
                    if(generation!=token)return;
                    result.add(new Row((nxdn?"NXDN ":p25?"P25 ":"YSF ")+e.id,nxdn||p25?e.host:e.name,"",""));
                }
            }catch(Exception ignored){result.clear();}
            if(generation!=token)return;
            m.runOnUiThread(()->{
                if(generation!=token||!isShowing()||!parent.isShowing()||m.isDestroyed())return;
                rows.clear();rows.addAll(result);
                status=rows.isEmpty()?"Directory unavailable. Check internet access and reopen this list.":"";
                refresh();
            });
        },"Relay "+mode.label+" directory").start();
    }
    @Override public void onBackPressed(){
        if(selected==null)dismiss();else{selected=null;refresh();}
    }
    void refresh(){
        boolean browse=selected==null;
        search.setVisibility(browse?View.VISIBLE:View.GONE);
        back.setText(browse?"Cancel":"‹ Back");
        heading.setText(browse?(bm?"BrandMeister":nxdn?"NXDN talkgroups":p25?"P25 talkgroups":onlineDirectory?"YSF reflectors":"M17 reflectors"):selected.ref);
        matches.clear();
        if(browse){
            String q=Directory.fold(search.getText().toString());
            if(bm){
                for(Directory.Item item:Directory.find(groups,search.getText().toString()))matches.add(byNumber.get(item.n));
            }else for(Row e:rows)if(e.key.contains(q))matches.add(e);
            if(bm)detail.setText(!status.isEmpty()?status:matches.isEmpty()?"No matching talkgroups":matches.size()+" groups · "+source);
            else detail.setText(!status.isEmpty()?status:matches.isEmpty()?"No match. Try a shorter name or ID.":matches.size()+(matches.size()==1?" reflector":" reflectors")+(nxdn?"  ·  NXDN48\nDVRef via Pi-Star":p25?"  ·  IMBE\nDVRef via Pi-Star":onlineDirectory?"  ·  DN\nDVRef via Pi-Star":"  ·  Codec2\nDVRef via M17 Project"));
        }else detail.setText(selected.name+"\nChoose a module  ·  Codec2");
        list.setAdapter(new BaseAdapter(){
            public int getCount(){return selected==null?matches.size():selected.modules.length();}
            public Object getItem(int i){return selected==null?matches.get(i):selected.modules.charAt(i);}
            public long getItemId(int i){return i;}
            public View getView(int i,View old,ViewGroup parentView){
                LinearLayout row;
                if(old==null){
                    row=parent.col();row.setBackground(m.shape(m.card,16));
                    row.setPadding(parent.d(12),parent.d(5),parent.d(12),parent.d(5));
                    row.setMinimumHeight(parent.d(48));
                    row.addView(parent.text("",16,m.mint,true));
                    row.addView(parent.text("",14,m.white,false));
                }else row=(LinearLayout)old;
                TextView title=(TextView)row.getChildAt(0),info=(TextView)row.getChildAt(1);
                if(selected==null){
                    Row e=matches.get(i);
                    title.setText(bm&&parent.names.containsKey(Integer.parseInt(e.ref.substring(3)))?e.ref+"  ·  Saved":onlineDirectory?e.ref:e.ref+"  ·  "+e.country);
                    info.setText(e.name);info.setVisibility(View.VISIBLE);
                }else{
                    title.setText("Module "+selected.modules.charAt(i));
                    info.setVisibility(View.GONE);
                }
                return row;
            }
        });
    }
}
