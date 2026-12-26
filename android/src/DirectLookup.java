package local.relay.voice;

import android.text.*;
import android.view.View;
import android.widget.*;
import java.util.Locale;

/** A suggestion belongs to this editor and exact ID only. Applying it is explicit. */
final class DirectLookup implements TextWatcher {
    final RadioPages page;
    final Journal journal;
    final EditText id,call;
    final String fixed;
    final Button action;
    final TextView note;
    volatile int revision;
    String proposal="";
    DirectLookup(RadioPages page){
        this(page,null,page.name);
    }
    DirectLookup(RadioPages page,String number,EditText display){
        this.page=page;journal=page.m.journal;fixed=number;id=fixed==null?page.code:null;call=display;
        action=page.button("",this::press);
        note=page.text("",15,page.m.muted,false);
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        note.setPadding(0,page.d(6),0,page.d(10));
        page.gap(page.body);page.body.addView(action,-1,-2);page.body.addView(note,-1,-2);
        if(id!=null)id.addTextChangedListener(this);
        action.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            public void onViewAttachedToWindow(View v){}
            public void onViewDetachedFromWindow(View v){revision++;}
        });
        reset();
    }
    public void beforeTextChanged(CharSequence s,int start,int count,int after){}
    public void onTextChanged(CharSequence s,int start,int before,int count){}
    public void afterTextChanged(Editable value){
        if(page.draft.detachSuggestion(call.getText().toString()))call.setText("");
        reset();
    }
    String number(){return fixed!=null?fixed:id.getText().toString().trim();}
    void reset(){
        revision++;proposal="";
        boolean valid=LoginInput.id(number());
        String saved=valid?journal.prefs.getString("dmr."+number(),""):"";
        if(Contact.valid(saved)){suggest(saved,"Saved on this device");return;}
        boolean online=journal.directory();
        action.setText("Find call sign");action.setEnabled(valid&&online);
        action.setAlpha(action.isEnabled()?1f:.5f);
        note.setText(online?"Find call sign sends this ID to RadioID. You can also type a call sign.":"RadioID lookup is off in Settings. Enter the call sign manually.");
    }
    void suggest(String value,String source){
        proposal=value;
        action.setText("Use "+value);action.setEnabled(true);action.setAlpha(1f);
        note.setText(source+"  ·  "+number()+". Check the match before saving.");
    }
    void press(){
        if(!LoginInput.id(number())||!action.isEnabled())return;
        if(!proposal.isEmpty()){
            if(id!=null)page.draft.suggested=proposal;
            call.setText(proposal);call.setSelection(call.length());
            note.setText("Call sign filled. Review the ID before saving.");return;
        }
        if(!journal.directory()){reset();return;}
        String key=number();
        int request=++revision;
        page.hideKeyboard();
        action.setEnabled(false);action.setText("Looking up…");
        note.setText("Checking RadioID for "+key);
        Journal.network.execute(()->{
            if(request!=revision||!journal.directory())return;
            String answer;
            try{answer=Journal.lookup(key).trim().toUpperCase(Locale.ROOT);}
            catch(Exception unavailable){answer=null;}
            final String found=answer;
            page.m.runOnUiThread(()->{
                if(request!=revision||!page.isShowing()||!action.isAttachedToWindow()
                    ||!key.equals(number())||(id!=null&&page.code!=id)||page.m.isDestroyed())return;
                if(!journal.directory()){reset();return;}
                if(found!=null&&Contact.valid(found)){suggest(found,"RadioID");return;}
                action.setEnabled(true);action.setText("Try again");
                note.setText(found==null?"RadioID unavailable. Try again or type the call sign.":"No matching call sign. Check the ID or type the call sign.");
            });
        });
    }
}
