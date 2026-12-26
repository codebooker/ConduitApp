package local.relay.voice;

import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.util.Locale;
import org.json.JSONObject;

final class ContactPage {
    final Library l;
    final Journal j;
    final Main m;
    final JSONObject o;
    final String mine,peer,band,id;
    final int warn=0xffffc183,red=0xffff998d;
    ContactPage(Library lib,JSONObject entry){
        l=lib;j=l.j;m=l.m;o=entry;
        mine=o.optString("mine");peer=o.optString("peer");band=o.optString("band");id=o.optString("id");
    }
    int d(int v){return m.dp(v);}
    class Panel extends Dialog {
        final LinearLayout body=l.column();
        final boolean full;
        final ScrollView sc=new ScrollView(m);
        Panel(boolean full){
            super(m,full?android.R.style.Theme_Material_NoActionBar:android.R.style.Theme_Material_Dialog_NoActionBar);
            this.full=full;
            Window w=getWindow();
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            w.setBackgroundDrawable(new ColorDrawable(full?m.base:0));
            sc.setBackground(m.shape(full?m.base:m.card,full?0:24));
            body.setPadding(d(20),d(20),d(20),d(22));
            body.setFocusableInTouchMode(true);body.requestFocus();
            sc.addView(body);if(full)ScreenInsets.apply(sc);setContentView(sc);
        }
        void open(){
            show();
            if(!full){
                Window w=getWindow();w.setDimAmount(.72f);w.setGravity(Gravity.CENTER);
                w.setLayout(Math.min(d(420),m.getResources().getDisplayMetrics().widthPixels-d(32)),-2);
            }
        }
        void add(View v,int gap){
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
            lp.topMargin=d(gap);body.addView(v,lp);
        }
        void text(String s,int size,int color,int gap){add(l.txt(s,size,color,size>=20),gap);}
        TextView warning(){
            TextView message=l.txt("",16,warn,true);
            message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            message.setVisibility(View.GONE);add(message,14);
            return message;
        }
        void reveal(TextView warning,String message){
            body.requestFocus();
            m.getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(body.getWindowToken(),0);
            warning.setText(message);warning.setVisibility(View.VISIBLE);
            sc.post(()->sc.scrollTo(0,Math.max(0,warning.getTop()-d(12))));
        }
        EditText field(String label,String value,String hint,boolean secret){
            text(label,16,m.white,20);
            EditText e=new EditText(m);e.setSingleLine();e.setSaveEnabled(false);
            e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            e.setInputType(InputType.TYPE_CLASS_TEXT|(secret?InputType.TYPE_TEXT_VARIATION_PASSWORD:
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
            e.setTextSize(19);e.setTextColor(m.white);e.setHintTextColor(m.muted);e.setHint(hint);e.setText(value);
            e.setPadding(d(14),d(12),d(14),d(12));e.setMinHeight(d(54));
            e.setBackground(m.shape(full?m.card:m.base,13));e.setId(View.generateViewId());
            if(secret){
                e.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
                setOnDismissListener(unused->e.getText().clear());
            }
            body.getChildAt(body.getChildCount()-1).setLabelFor(e.getId());add(e,7);return e;
        }
        void actions(String title,int color,Runnable action){
            LinearLayout row=l.line();add(row,22);
            Button cancel=l.btn("Cancel",this::dismiss);cancel.setTextColor(m.white);
            if(l.compact){row.setOrientation(LinearLayout.VERTICAL);row.addView(cancel,-1,-2);}
            else l.fill(row,cancel);
            l.gap(row);
            Button yes=l.btn(title,action);yes.setBackground(m.shape(color,15));yes.setTextColor(m.base);
            for(Button b:new Button[]{yes,cancel}){b.setTextSize(16);b.setMinHeight(d(52));b.setPadding(d(3),d(6),d(3),d(6));}
            if(l.compact)row.addView(yes,-1,-2);else l.fill(row,yes);
        }
        void details(){
            LinearLayout box=l.column();box.setBackground(m.shape(full?m.card:m.base,16));
            box.setPadding(d(15),d(13),d(15),d(13));
            box.addView(l.txt(full?mine+"   ·   "+o.optString("target"):peer,full?19:25,m.mint,true));
            if(!full)box.addView(l.txt(mine+"   ·   "+o.optString("target"),16,m.white,false));
            box.addView(l.txt(Contact.utc(o.optLong("time"),"MMM d, yyyy   HH:mm:ss")+" UTC",15,m.muted,false));
            add(box,16);
        }
    }
    String adif(String other,String rf){
        return Contact.adif(mine,other,o.optString("target"),o.optLong("time"),rf,o.optBoolean("radio"));
    }
    boolean available(){
        if(Journal.processing.contains(id)){j.toast("Upload already in progress");return false;}
        if(!QrzDelivery.unchanged(o.toString(),j.contacts.getString(id,null))){
            j.toast(QrzDelivery.CHANGED);l.render();return false;
        }
        return true;
    }
    boolean editable(WrlState initial){
        if(WrlSync.sending.contains(id)){j.toast("WRL sync in progress. Try again shortly.");return false;}
        if(initial!=l.wrl(o)){
            j.toast("WRL status changed. Reopen the contact.");return false;
        }
        return available();
    }
    void identity(Panel panel,EditText call){
        String number=DmrIdentity.id(o.optString("target"),peer,o.optString("dmrId"));
        if(number.isEmpty())return;
        if(!DmrIdentity.mayResolve(number,o.optString("target"),peer,number)){
            panel.text("Received DMR "+DmrIdentity.label(Journal.receivedIds(o)),15,m.muted,9);
            return;
        }
        TextView hint=l.txt("",15,m.muted,false);
        hint.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.add(hint,9);
        String saved=l.peer(o);
        if(Contact.valid(saved)){
            hint.setText("DMR ID "+number+" matches "+saved+" on this device. Check the call sign before saving.");
            return;
        }
        if(!j.directory()){
            hint.setText("DMR ID "+number+"  ·  RadioID lookup is off. Enter the call sign manually or enable lookup in Settings.");
            return;
        }
        hint.setText("Find call sign sends DMR ID "+number+" to RadioID. You can also type it yourself.");
        Button find=l.btn("Find call sign",()->{});
        find.setTextSize(16);panel.add(find,8);
        java.util.concurrent.atomic.AtomicBoolean open=new java.util.concurrent.atomic.AtomicBoolean(true);
        panel.setOnDismissListener(d->open.set(false));
        find.setOnClickListener(v->{
            if(!find.isEnabled()||!j.directory()||!available())return;
            find.setEnabled(false);find.setText("Checking RadioID…");
            Journal.network.execute(()->{
                if(!open.get()||!j.directory())return;
                String result;
                try{result=Journal.lookup(number);}catch(Exception e){result=null;}
                final String answer=result;
                m.runOnUiThread(()->{
                    if(!panel.isShowing()||!open.get()||m.isDestroyed())return;
                    if(!j.directory()||!available()){
                        hint.setText("Reopen the contact to check the latest details.");
                        find.setVisibility(View.GONE);return;
                    }
                    find.setEnabled(true);
                    if(answer==null||!Contact.valid(answer)||answer.equals(mine)){
                        find.setText("Try again");
                        hint.setText(answer==null?"RadioID unavailable. Try again or type the call sign.":
                            "No matching remote station for "+number+". Check the ID and enter the call sign manually.");
                        return;
                    }
                    hint.setText("RadioID lists "+answer+" for "+number+". Check the match before saving.");
                    find.setText("Use "+answer);
                    find.setOnClickListener(use->{
                        call.setText(answer);call.setSelection(answer.length());call.setError(null);
                        find.setVisibility(View.GONE);
                        hint.setText("DMR ID "+number+"  ·  Tap Save contact to keep this call sign.");
                    });
                });
            });
        });
    }
    private JSONObject match(String key,String raw,String other){
        if(key.isEmpty()||key.equals(id)||raw==null)return null;
        try{
            JSONObject row=new JSONObject(raw);
            if(key.equals(row.optString("id"))&&(row.optBoolean("saved")||row.optBoolean("sent"))
                &&Contact.duplicate(mine,other,o.optString("target"),o.optBoolean("radio"),o.optLong("time"),
                    row.optString("mine"),l.peer(row),row.optString("target"),row.optBoolean("radio"),row.optLong("time")))return row;
        }catch(org.json.JSONException ignored){}
        return null;
    }
    JSONObject duplicate(String other){
        long time=o.optLong("time");
        ExchangeIndex index=l.index==null?null:l.index.exchanges;
        boolean fresh=index!=null&&index.usable();
        JSONObject result=null;
        String best="";
        long distance=Contact.DUPLICATE_WINDOW;
        if(fresh){
            String key=index.closest(id,mine,other,o.optString("target"),o.optBoolean("radio"),time);
            if(!key.isEmpty()){
                result=match(key,j.contacts.getString(key,null),other);
                if(result==null)fresh=false;
                else{best=key;distance=Math.abs(time-result.optLong("time"));}
            }
        }
        // A normal contact edit only needs the changed rows. Clearing the store
        // or changing the directory invalidates every resolved identity.
        java.util.Map<String,?> all=fresh?null:j.contacts.getAll();
        for(String key:fresh?index.updates():all.keySet()){
            Object raw=fresh?j.contacts.getString(key,null):all.get(key);
            if(!(raw instanceof String))continue;
            JSONObject row=match(key,(String)raw,other);
            if(row==null)continue;
            long delta=Math.abs(time-row.optLong("time"));
            if(ExchangeIndex.nearer(key,delta,best,distance)){
                result=row;best=key;distance=delta;
            }
        }
        return result;
    }
    static boolean sameDuplicate(JSONObject reviewed,JSONObject current){
        return reviewed==null?current==null:current!=null&&reviewed.toString().equals(current.toString());
    }
    String duplicateText(JSONObject existing){
        String status=existing.optBoolean("sent")?"Sent to QRZ":existing.optBoolean("qrzFound")?"Marked in QRZ":
            QrzJob.queued(m,existing)?"QRZ upload queued":existing.has("qrzIssue")?"Check QRZ before sending":"Saved in Conduit";
        long at=existing.optLong("time"),now=o.optLong("time");
        String format=at/86400000==now/86400000?"HH:mm:ss":"MMM d, yyyy  HH:mm:ss";
        return "Saved  ·  "+Contact.utc(at,format)+" UTC\n"+status;
    }
    String separation(JSONObject existing){
        return Contact.apart(o.optLong("time"),existing.optLong("time"));
    }
    void edit(){
        Panel p=new Panel(true);
        p.text("Edit contact",27,m.white,0);p.details();
        EditText call=p.field("Other station’s call sign",Contact.valid(l.peer(o))?l.peer(o):"",peer,false);
        WrlState initial=l.wrl(o);
        String suggested=initial==WrlState.MATCH?WrlState.suggestion(WrlSync.prefs(m),o):"";
        if(!suggested.isEmpty()){
            if(call.length()==0)call.setText(suggested);
            p.text("WRL lists "+suggested+" for this contact. Verify the call sign for ID "+peer+" before saving.",16,m.mint,9);
        }else identity(p,call);
        p.text("Radio band",16,m.white,20);
        BandPicker rf=new BandPicker(m,"Radio band",band,m.card,v->{});
        p.add(rf,7);
        p.text("Choose the band you transmitted on. For internet-only calls, select No RF band.",15,m.muted,9);
        if(o.optBoolean("qrzFound"))p.text("Marked in QRZ. Local edits do not change your online log.",15,warn,14);
        if(o.optBoolean("sent"))p.text("Already sent to QRZ. Local edits do not change the QRZ entry.",15,warn,14);
        if(initial==WrlState.SYNCED||initial.needsReview())
            p.text("Edits here do not update your WRL entry.",15,warn,14);
        if(initial==WrlState.WAITING)
            p.text("Saving a call sign starts the WRL duplicate check and sync.",15,warn,14);
        if(initial==WrlState.PENDING)
            p.text("Changing the other call sign pauses the WRL upload.",15,warn,14);
        TextView changed=p.warning();
        p.actions("Save contact",m.mint,()->{
            changed.setVisibility(View.GONE);
            String other=call.getText().toString().trim().toUpperCase(Locale.ROOT);
            String b=rf.value();
            if(!Contact.valid(other)||mine.equals(other)){call.setError("Enter the other station’s call sign");return;}
            try{adif(other,b);}catch(IllegalArgumentException ex){rf.setError("Check station call sign and radio band");return;}
            Runnable save=()->{
                synchronized(WrlSync.sending){
                    if(!editable(initial))return;
                    if(initial==WrlState.MATCH&&!suggested.equals(WrlState.suggestion(WrlSync.prefs(m),o))){
                        j.toast("WRL changed. Reopen this contact.");return;
                    }
                    try{
                        if(DmrIdentity.mayResolve(peer,o.optString("target"),peer,o.optString("dmrId"))){
                            o.put("dmrId",peer);
                            if(initial!=WrlState.MATCH){
                                j.prefs.edit().putString("dmr."+peer,other).apply();
                                j.identify(peer,j.peer(Integer.parseInt(peer),null));
                            }
                        }
                        j.put(j.contacts,o.put("peer",other).put("band",b).put("saved",true));
                        p.dismiss();j.toast("Contact saved");
                    }catch(Exception e){j.toast("Could not save contact");}
                }
            };
            JSONObject previous=duplicate(other);
            if(previous==null||other.equals(peer)&&(o.optBoolean("saved")||o.optBoolean("sent"))){
                save.run();return;
            }
            Panel check=new Panel(false);
            check.text("Already logged?",22,m.white,0);
            check.text(other+"  ·  "+o.optString("target"),18,m.mint,12);
            check.text(separation(previous),17,warn,8);
            check.text("This contact  ·  "+Contact.utc(o.optLong("time"),"MMM d, yyyy  HH:mm:ss")+" UTC",16,m.white,12);
            check.text(duplicateText(previous),16,m.white,10);
            check.text("Save both only if these were separate contacts.",15,m.muted,12);
            check.actions("Save both",m.mint,()->{
                if(!check.isShowing()||!p.isShowing()||l.closed)return;
                check.dismiss();
                if(!sameDuplicate(previous,duplicate(other))){
                    p.reveal(changed,"The match changed. Tap Save contact to check again.");return;
                }
                save.run();
            });
            check.open();
        });
        Button remove=l.btn("Delete contact",()->{
            Panel alert=new Panel(false);alert.text("Delete contact?",22,m.white,0);
            alert.text("Remove "+peer+" from this device. Recordings and online entries will stay.",16,m.muted,12);
            alert.actions("Delete",red,()->{
                synchronized(WrlSync.sending){
                    if(editable(initial)){
                        j.contacts.edit().remove(id).apply();
                        WrlSync.prefs(m).edit().remove("resolve."+id).remove("hint."+id).apply();
                    }
                }
                alert.dismiss();p.dismiss();
            });alert.open();
        });
        remove.setBackgroundColor(m.base);remove.setTextColor(red);p.add(remove,24);p.open();
    }
    void cancelQueued(){
        if(!Journal.processing.add(id))return;
        try{
            JSONObject latest=new JSONObject(j.contacts.getString(id,"{}"));
            if(!QrzJob.queued(m,latest))return;
            latest.remove("qrzQueue");j.put(j.contacts,latest);
            j.toast("Automatic upload canceled. Contact kept.");
        }catch(Exception ex){j.toast("Check the contact status");}
        finally{Journal.processing.remove(id);l.render();}
    }
    void wrl(){
        if(!available())return;
        android.content.SharedPreferences prefs=WrlSync.prefs(m);
        String session=prefs.getString("session","");
        WrlState state=l.wrl(o);
        if(state==WrlState.EXCLUDED)return;
        if(state==WrlState.WAITING||state==WrlState.MATCH){edit();return;}
        Panel p=new Panel(false);
        p.text(state==WrlState.PAST?"Send to World Radio League?":state.label(),22,m.white,0);
        p.details();
        if(state==WrlState.SYNCED||state==WrlState.CHANGED){
            p.text(state==WrlState.SYNCED?"Matched in WRL. Changes on this phone stay local.":"Compare this entry with WRL before making corrections. Local edits do not update the online log.",16,m.white,12);
            p.add(l.btn("Done",p::dismiss),16);
        }else if(state==WrlState.REVIEW){
            p.text("A nearby WRL contact may be the same conversation. Compare both calls and the UTC time. Mark it only if you found the same contact. No upload or remote edit.",16,warn,12);
            p.actions("Already in WRL",m.mint,()->{
                if(session.equals(prefs.getString("session",""))&&available()&&l.wrl(o)==state){
                    WrlSync.mark(prefs,session,id,StationCopy.key(o));j.toast("Marked in WRL on this device");
                }
                p.dismiss();l.render();
            });
        }else{
            p.text("Conduit checks WRL first. Missing internet contacts use 70 cm and 440 MHz as placeholders. Both calls, UTC time, destination, mode and contact ID go to "+prefs.getString("name","WRL")+".",16,m.white,14);
            p.actions(state==WrlState.PENDING?"Sync now":"Check and send",m.mint,()->{
                p.dismiss();
                if(session.equals(prefs.getString("session",""))&&available()&&l.wrl(o)==state){
                    WrlSync.queue(m,o);j.toast("WRL check requested");
                }else j.toast("Contact or logbook changed. Review again.");
            });
        }
        p.open();
    }
    void reviewQrz(){
        if(!available()||o.optBoolean("sent")||QrzJob.queued(m,o))return;
        boolean found=o.optBoolean("qrzFound");
        Panel p=new Panel(false);
        p.text(found?"Marked in QRZ":"Check your QRZ log",22,m.white,0);p.details();
        p.text(found?"You marked this contact as already in QRZ. You can undo that mark without changing the online log.":o.optString("qrzIssue"),16,warn,14);
        if(!found)p.text("Look for this call sign and UTC time in QRZ. If it is there, mark it here to avoid a duplicate.",16,m.white,12);
        Button mark=l.btn(found?"Undo local mark":"Already in QRZ",()->{
            if(!available()){p.dismiss();return;}
            try{
                JSONObject updated=new JSONObject(o.toString());
                if(found)updated.remove("qrzFound");else updated.put("qrzFound",true);
                j.put(j.contacts,updated);
                p.dismiss();l.render();j.toast("Local status updated. Nothing sent.");
            }catch(Exception e){j.toast("Could not update contact");}
        });
        p.add(mark,16);
        if(!found)p.add(l.btn("Review before resending",()->{p.dismiss();confirm();}),8);
        p.add(l.btn("Close",p::dismiss),8);p.open();
    }
    void confirm(){
        if(!available()||o.optBoolean("sent")||o.optBoolean("qrzFound"))return;
        if(!Qrz.hasBand(band)){
            Panel info=new Panel(false);
            info.text("QRZ needs a radio band",22,m.white,0);info.details();
            info.text("For internet-only calls, leave the band blank. Enter a band only if you used it to transmit.",16,m.white,12);
            String local=o.optBoolean("saved")?"Saved in Conduit":"Draft in Conduit";
            if(WrlSync.enabled(m)){
                WrlState state=l.wrl(o);
                if(state==WrlState.SYNCED)local+=" and WRL";
                if(state==WrlState.PENDING)local+=" · WRL sync pending";
            }
            info.text(local+". Nothing sent to QRZ.",15,m.mint,12);
            info.actions("Edit contact",m.mint,()->{info.dismiss();edit();});
            info.open();return;
        }
        final String data;
        try{data=adif(peer,band);}catch(IllegalArgumentException e){j.toast("Check the call sign and band before sending");edit();return;}
        Panel p=new Panel(false);p.text("Send to QRZ?",23,m.white,0);p.details();
        TextView warning=p.warning();
        class Review {
            JSONObject previous=duplicate(peer);
            void show(boolean changed){
                String text=changed?"Logbook changed. Nothing sent.":"";
                if(previous!=null)text+=(changed?"\n":"")+"Possible duplicate  ·  "+separation(previous)
                    +"\n"+duplicateText(previous)+"\nSend only if these were separate contacts.";
                else if(changed)text+=" The earlier match is gone. Review again.";
                if(changed)p.reveal(warning,text);
                else if(previous!=null){warning.setText(text);warning.setVisibility(View.VISIBLE);}
            }
            boolean current(){
                JSONObject latest=duplicate(peer);
                if(sameDuplicate(previous,latest))return true;
                previous=latest;show(true);return false;
            }
        }
        Review review=new Review();review.show(false);
        p.text("Radio band  ·  "+Bands.label(band),16,m.white,12);
        p.text("Check the transmit band before sending. Conduit can’t detect it.",15,m.muted,8);
        if(o.has("qrzIssue"))p.text("Check your QRZ log for an existing entry before sending again.",15,warn,12);
        if(!o.optBoolean("saved"))p.text("This will also save your draft.",15,m.white,10);
        EditText key=QrzKey.has(m,mine)?null:p.field("One-time Logbook API key","","Key for "+mine,true);
        if(key!=null)p.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        p.actions("Yes, send",m.mint,()->{
            if(!p.isShowing()||l.closed)return;
            if(!review.current())return;
            String typed=key==null?"":key.getText().toString().trim();
            if(key!=null&&typed.isEmpty()){key.setError("Enter a key or save one in Settings → QRZ Logbook");return;}
            if(!available()||o.optBoolean("sent")||o.optBoolean("qrzFound"))return;
            if(key!=null)key.setText("");
            if(!o.optBoolean("saved")){
                try{j.put(j.contacts,o.put("saved",true));}catch(Exception e){j.toast("Could not save draft");return;}
            }
            p.dismiss();j.submit(o,data,typed);
        });p.open();
    }
    void result(boolean ok,String message){
        Panel p=new Panel(false);p.text(ok?"Sent to QRZ":"QRZ upload result",22,ok?m.mint:warn,0);
        p.text(peer,19,m.white,12);
        p.text(ok?"QRZ accepted the contact. Confirmation from the other station is separate.":message,16,m.white,10);
        p.add(l.btn("Done",p::dismiss),18);p.open();
    }
}
