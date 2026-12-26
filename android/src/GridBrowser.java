package local.relay.voice;

import android.app.Dialog;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.List;

/** Keep search and list position while a saved station is being edited. */
final class GridBrowser extends Dialog {
    final SettingsPage page;
    final Main m;
    final EditText query;
    final TextView count;
    final ListView list;
    final Rows adapter=new Rows();
    GridDirectory directory;
    List<String> results;
    final String home;
    final boolean miles;
    GridBrowser(SettingsPage page,GridDirectory directory,String home,boolean miles){
        this(page,directory,home,miles,false);
    }
    final boolean choosing;
    GridBrowser(SettingsPage page,GridDirectory directory,String home,boolean miles,boolean choosing){
        super(page.m,android.R.style.Theme_Material_NoActionBar);
        this.choosing=choosing;this.page=page;this.directory=directory;m=page.m;this.home=home;this.miles=miles;
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|
            WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        LinearLayout root=new LinearLayout(m){
            @Override protected void onMeasure(int w,int h){
                int available=MeasureSpec.getSize(h)-getPaddingTop()-getPaddingBottom();
                if(getChildCount()>0)getChildAt(0).setVisibility(available<m.dp(240)?GONE:VISIBLE);
                super.onMeasure(w,h);
            }
        };
        root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(m.base);
        LinearLayout bar=m.box(true);
        bar.setPadding(m.dp(12),m.dp(6),m.dp(12),m.dp(6));
        Button done=m.button(choosing?"Cancel":"Done",m.card,m.mint);done.setOnClickListener(v->dismiss());
        bar.addView(done,-2,m.dp(50));
        TextView title=page.text(choosing?"Preview station":"Saved grids",22,m.white,true);
        title.setPadding(m.dp(12),0,0,0);m.fit(title,14,22);title.setAccessibilityHeading(true);
        bar.addView(title,new LinearLayout.LayoutParams(0,-2,1));root.addView(bar);
        LinearLayout line=m.box(true);line.setPadding(m.dp(16),0,m.dp(16),0);
        query=new EditText(m);query.setSingleLine();query.setHint("Call sign or grid");
        query.setTextColor(m.white);query.setHintTextColor(m.muted);query.setTextSize(17);
        query.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        query.setSaveEnabled(false);query.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        query.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        line.addView(query,new LinearLayout.LayoutParams(0,m.dp(54),1));
        Button clear=m.button("×",m.card,m.mint);clear.setContentDescription("Clear grid search");
        clear.setOnClickListener(v->query.setText(""));line.addView(clear,m.dp(48),m.dp(48));root.addView(line);
        count=page.text("",15,m.muted,false);count.setPadding(m.dp(16),m.dp(2),m.dp(16),m.dp(4));
        count.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);root.addView(count);
        list=new ListView(m);root.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        filter();list.setAdapter(adapter);
        list.setOnItemClickListener((parent,v,pos,id)->{
            if(pos<0||pos>=results.size())return;
            if(choosing){
                String station=results.get(pos);
                dismiss();
                if(page.isShowing()&&page.page==SettingsPage.COMPASS){
                    page.previewStation=station;
                    page.render();
                }
                return;
            }
            GridEditor edit=new GridEditor(page,results.get(pos));
            edit.setOnDismissListener(d->{
                if(!isShowing())return;
                this.directory=new GridDirectory(page.j.prefs.getAll());filter();
            });
            edit.show();
        });
        query.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void onTextChanged(CharSequence s,int a,int b,int c){}
            public void afterTextChanged(Editable s){filter();list.setSelection(0);}
        });
        ScreenInsets.apply(root);setContentView(root);
    }
    void filter(){
        results=directory.find(query.getText().toString());
        count.setText(results.isEmpty()?"No matching stations":results.size()+" of "+directory.stations.size()+" stations");
        adapter.notifyDataSetChanged();
    }
    final class Rows extends BaseAdapter {
        public int getCount(){return results.size();}
        public String getItem(int position){return results.get(position);}
        public long getItemId(int position){return position;}
        public View getView(int position,View view,ViewGroup parent){
            LinearLayout row=(LinearLayout)view;
            if(row==null){
                row=page.col();row.setPadding(m.dp(18),m.dp(12),m.dp(18),m.dp(12));
                row.addView(page.text("",19,m.white,true));
                row.addView(page.text("",16,m.muted,false));
            }
            String call=getItem(position),grid=directory.stations.get(call);
            String summary=Bearing.valid(home)?grid+" · "+Bearing.summary(home,grid,miles).replace("   ·   "," · ").replace("≈ ","≈"):grid;
            boolean selected=choosing&&call.equals(page.previewStation);
            ((TextView)row.getChildAt(0)).setText(selected?"✓  "+call:call);
            row.setSelected(selected);
            ((TextView)row.getChildAt(1)).setText(summary);
            row.setContentDescription(call+". "+summary+(choosing?selected?". Current preview":". Preview station":". View or edit station grid"));
            return row;
        }
    }
}
