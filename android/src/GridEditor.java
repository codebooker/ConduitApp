package local.relay.voice;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.Locale;

/** Edit a local Maidenhead locator. Never infer a location from a call sign. */
final class GridEditor extends Dialog {
    final java.util.function.Consumer<String> changed;
    final Main m;
    final SharedPreferences prefs;
    final String station,key;
    final EditText call,grid;
    final TextView notice;
    final Button save,remove;
    final Compass preview;
    boolean replacing,removing;

    GridEditor(SettingsPage page,String station){
        this(page.m,station,who->{
            if(who!=null)page.previewStation=who;
            page.render();
        });
    }
    GridEditor(Main m,String station,java.util.function.Consumer<String> changed){
        super(m,android.R.style.Theme_Material_NoActionBar);
        this.changed=changed;this.station=station;this.m=m;prefs=m.journal.prefs;
        key=station==null?"homeGrid":"grid."+station;
        boolean adding="".equals(station);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LinearLayout root=column();root.setBackgroundColor(m.base);
        ScrollView scroll=new ScrollView(m);
        LinearLayout body=column();body.setPadding(m.dp(18),m.dp(16),m.dp(18),m.dp(24));
        root.addView(scroll,-1,-1);scroll.addView(body);
        TextView heading=text(station==null?"My grid":adding?"Add station grid":station,24,m.white,true);
        heading.setAccessibilityHeading(true);body.addView(heading);
        call=adding?field(body,"Call sign","N0ABC"):null;
        grid=field(body,"Maidenhead grid","FN31 or FN31PR");
        grid.setText(prefs.getString(key,""));grid.setSelectAllOnFocus(true);
        grid.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        notice=text("",16,m.muted,false);
        notice.setPadding(0,m.dp(12),0,m.dp(12));body.addView(notice,-1,-2);
        preview=new Compass(m);body.addView(preview,-1,preview.height());
        save=button(body,m.mint,m.base);save.setOnClickListener(v->save());
        Button cancel=button(body,m.card,m.white);cancel.setText("Cancel");cancel.setOnClickListener(v->dismiss());
        remove=button(body,m.base,0xffffad98);
        remove.setVisibility(!adding&&prefs.contains(key)?View.VISIBLE:View.GONE);
        remove.setOnClickListener(v->{
            if(!removing){removing=true;replacing=false;refresh();remove.announceForAccessibility(notice.getText());return;}
            prefs.edit().remove(key).apply();finishEdit();
        });
        TextWatcher watcher=new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void onTextChanged(CharSequence s,int a,int b,int c){}
            public void afterTextChanged(Editable text){removing=replacing=false;refresh();}
        };
        if(adding)call.addTextChangedListener(watcher);
        grid.addTextChangedListener(watcher);
        ScreenInsets.apply(root);setContentView(root);refresh();
    }
    LinearLayout column(){
        LinearLayout box=m.box(false);box.setGravity(Gravity.START);return box;
    }
    TextView text(String label,int size,int color,boolean bold){
        TextView view=m.label(label,size,color);view.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        if(bold)view.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        return view;
    }
    EditText field(LinearLayout parent,String label,String hint){
        EditText input=m.loginField(parent,label,hint,InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setTextColor(m.white);input.setHintTextColor(m.muted);input.setTextSize(19);
        input.setBackground(m.shape(m.card,12));input.setPadding(m.dp(12),m.dp(10),m.dp(12),m.dp(10));
        return input;
    }
    Button button(LinearLayout parent,int bg,int ink){
        Button b=m.button("",bg,ink);b.setMinimumHeight(m.dp(52));b.setPadding(m.dp(9),m.dp(10),m.dp(9),m.dp(10));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=m.dp(9);parent.addView(b,lp);return b;
    }
    String value(EditText field){return field.getText().toString().trim().toUpperCase(Locale.ROOT);}
    String who(){return call==null?station:value(call);}
    void refresh(){
        String who=who(),to=value(grid),home=m.localInfo.origin();
        String old=who==null?"":prefs.getString("grid."+who,"");
        boolean path=!removing&&who!=null&&Contact.valid(who)&&Bearing.valid(home)&&Bearing.valid(to);
        preview.setVisibility(path?View.VISIBLE:View.GONE);
        if(path)preview.showPath(who,home,to,prefs.getBoolean("miles",true));
        notice.setTextColor(removing||replacing?0xffffc183:m.muted);
        notice.setText(removing?(who==null?"Remove your manual grid? Bearings need a device location or a saved grid.":"Remove the saved grid for "+who+"?"):
            replacing?"Replace "+old+" with "+to+" for "+who+"?":
            path&&old.isEmpty()?"From "+home+"  ·  Approximate bearing":
            !old.isEmpty()?"Saved grid for "+who+"  ·  "+old:
            who==null?"Enter four or six characters. Conduit uses this grid as your starting point.":
            !Bearing.valid(home)?"Set My grid to preview bearings.":"Enter four or six characters to preview a bearing.");
        save.setText(replacing?"Replace grid":"Save grid");save.setVisibility(removing?View.GONE:View.VISIBLE);
        remove.setText(removing?"Yes, remove grid":"Remove grid…");
    }
    void save(){
        String who=who(),to=value(grid);
        if(call!=null&&!Contact.valid(who)){call.setError("Enter a call sign with letters and digits");call.requestFocus();return;}
        if(!Bearing.valid(to)){grid.setError("Use a grid such as FN31 or FN31PR");grid.requestFocus();return;}
        String target=who==null?key:"grid."+who;
        String old=prefs.getString(target,"");
        if(call!=null&&!old.isEmpty()&&!old.equals(to)&&!replacing){
            replacing=true;refresh();save.announceForAccessibility(notice.getText());return;
        }
        prefs.edit().putString(target,to).apply();
        finishEdit();
    }
    void finishEdit(){m.compass.dismissBearing();dismiss();changed.accept(removing?null:who());}
}
