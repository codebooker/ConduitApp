package local.relay.voice;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.*;

/** Local display labels only. Never substitute a label for a station identifier. */
final class PreferredNames {
    final Main m;
    final SharedPreferences store;
    PreferredNames(Main ui){
        m=ui;
        store=m.getSharedPreferences("preferredNames",0);
    }
    static String key(String raw){
        if(raw==null)return "";
        String call=raw.trim();
        if(!call.matches("[a-zA-Z0-9/]{3,15}"))return "";
        call=call.toUpperCase(Locale.ROOT);
        return Contact.valid(call)?call:"";
    }
    static String clean(String raw){
        String s=raw.trim().replaceAll("\\p{Zs}+"," ").trim();
        if(s.codePointCount(0,s.length())>32||!s.matches("[\\p{L}\\p{N}][\\p{L}\\p{N}\\p{M} ’'.-]*"))return "";
        return s;
    }
    String get(String call){
        return call==null||call.isEmpty()?"":store.getString(call,"");
    }
    String label(String call){
        String name=get(call);
        return name.isEmpty()?call:call+"  ·  "+name;
    }
    void list(SettingsPage p){
        p.section("Personal contacts");
        p.row("+  Add preferred name","Use the same name across all modes",()->edit("",p::render));
        Map<String,?> saved=new TreeMap<>(store.getAll());
        if(saved.isEmpty()){
            p.note("Tap a caller’s name on Home or open a logbook entry to save a preferred name. Only you see it.");
            return;
        }
        EditText query=m.field(p.body,"Search call sign or name",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        query.setTextColor(m.white);query.setHintTextColor(m.muted);
        p.section("Saved names  ·  "+saved.size());
        LinearLayout rows=p.group;
        Runnable filter=()->{
            rows.removeAllViews();
            String term=Directory.fold(query.getText().toString().trim());
            for(String call:saved.keySet()){
                String name=(String)saved.get(call);
                if(Directory.fold(call+" "+name).contains(term))
                    p.row(call,name,()->edit(call,p::render));
            }
            if(rows.getChildCount()==0){
                TextView empty=p.text("No matching names",16,m.muted,false);
                empty.setPadding(p.d(16),p.d(16),p.d(16),p.d(16));rows.addView(empty);
            }
        };
        query.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(Editable s){filter.run();}
        });
        filter.run();
        p.note("Tap a name to edit or remove it. Preferred names stay on this device and are left out of exports.");
    }
    void edit(String selected,Runnable updated){
        String fixed=key(selected);
        if(!selected.isEmpty()&&fixed.isEmpty())return;
        Dialog dialog=new Dialog(m,android.R.style.Theme_Material_Dialog_NoActionBar);
        Window w=dialog.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(0));
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        ScrollView scroll=new ScrollView(m);
        scroll.setBackground(m.shape(m.card,22));
        LinearLayout body=m.box(false);
        int pad=m.dp(20);body.setPadding(pad,pad,pad,pad);
        body.setFocusableInTouchMode(true);body.requestFocus();
        scroll.addView(body);dialog.setContentView(scroll);
        TextView title=m.label(fixed.isEmpty()?"Add preferred name":fixed,23,m.white);
        title.setTypeface(Typeface.DEFAULT_BOLD);title.setGravity(Gravity.START);body.addView(title,-1,-2);
        EditText station=fixed.isEmpty()?m.loginField(body,"Call sign","Call sign",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS):null;
        EditText name=m.loginField(body,"Preferred name","Name to show",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PERSON_NAME|InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        name.setText(get(fixed));name.setSelection(name.length());
        TextView note=m.label("Only on this device. Your log and uploads keep the original call sign.",15,m.muted);
        note.setGravity(Gravity.START);note.setPadding(0,m.dp(8),0,m.dp(16));body.addView(note,-1,-2);
        LinearLayout actions=m.box(true);
        Button cancel=m.button("Cancel",m.card,m.white),save=m.button("Save",m.mint,m.base);
        actions.addView(cancel,new LinearLayout.LayoutParams(0,m.dp(50),1));
        actions.addView(save,new LinearLayout.LayoutParams(0,m.dp(50),1));
        body.addView(actions,-1,-2);
        cancel.setOnClickListener(v->dialog.dismiss());
        Runnable finish=()->{
            dialog.dismiss();m.drawHistory();m.update();
            if(updated!=null)updated.run();
        };
        save.setOnClickListener(new View.OnClickListener(){
            String confirmed="";
            public void onClick(View v){
                String call=station==null?fixed:key(station.getText().toString());
                if(call.isEmpty()){station.setError("Enter a call sign with letters and numbers");station.requestFocus();return;}
                String value=clean(name.getText().toString());
                if(value.isEmpty()){name.setError("Enter a name up to 32 characters");name.requestFocus();return;}
                if(station!=null&&store.contains(call)&&!call.equals(confirmed)){
                    confirmed=call;
                    note.setText(call+" already has a saved name, "+get(call)+". Tap Save again to replace it.");
                    return;
                }
                store.edit().putString(call,value).apply();finish.run();
            }
        });
        if(!get(fixed).isEmpty()){
            Button remove=m.button("Remove preferred name",m.card,0xffffab9f);
            body.addView(remove,-1,m.dp(50));
            remove.setOnClickListener(v->{
                store.edit().remove(fixed).apply();finish.run();
            });
        }
        dialog.show();w.setDimAmount(.72f);
        w.setLayout(Math.min(m.dp(420),m.getResources().getDisplayMetrics().widthPixels-m.dp(32)),-2);
    }
}
